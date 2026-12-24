"""One private connection for many requests: when it is used again, and what a broken one means."""
import contextlib
import http.client
import json
import socket
import threading
import time
import unittest
from unittest.mock import patch

import mcp_smoke
from mcp_smoke import Client, NotSent


class Device:
    """A plain HTTP/1.1 server on this computer. [plan] says what to do with each request it receives."""

    def __init__(self):
        self.server = socket.create_server(("127.0.0.1", 0))
        self.port = self.server.getsockname()[1]
        self.received, self.connections, self.plan, self.open = [], 0, [], []
        self.cancelled, self.stopped = [], threading.Event()
        threading.Thread(target=self.accept, daemon=True).start()

    def accept(self):
        while True:
            try:
                sock, _ = self.server.accept()
            except OSError:
                return
            self.connections += 1
            self.open.append(sock)
            threading.Thread(target=self.serve, args=(sock, self.connections), daemon=True).start()

    def serve(self, sock, number):
        # A client that gave up has closed its side; that is no error of this server.
        with contextlib.suppress(ConnectionError), sock, sock.makefile("rb") as stream:
            while True:
                size = 0
                for line in stream:
                    if line.lower().startswith(b"content-length:"):
                        size = int(line.split(b":")[1])
                    if line == b"\r\n":
                        break
                else:
                    return
                message = json.loads(stream.read(size))
                name = message["params"].get("name", message["method"])
                self.received.append((name, number))
                step = self.plan.pop(0) if self.plan else "answer"
                if step == "wait":
                    self.stopped.wait(5)
                if message["method"] == "notifications/cancelled":
                    self.cancelled.append(message["params"]["requestId"])
                    self.stopped.set()
                if step == "drop":
                    sock.shutdown(socket.SHUT_RDWR)
                    return
                if step == "refuse":
                    sock.sendall(b"HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n")
                    continue
                if "id" not in message:
                    sock.sendall(b"HTTP/1.1 202 Accepted\r\nContent-Length: 0\r\n\r\n")
                    continue
                body = json.dumps({"jsonrpc": "2.0", "id": message["id"], "result": {"on": number}}).encode()
                if step == "stream":
                    sock.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n\r\ndata: " + body + b"\n\n")
                    continue
                sock.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                             + str(len(body)).encode() + b"\r\n\r\n" + body)
                if step == "then_close":
                    sock.shutdown(socket.SHUT_RDWR)
                    return

    def close(self):
        self.server.close()
        for sock in self.open:
            sock.close()


class KeptConnection(unittest.TestCase):
    def setUp(self):
        self.device = Device()
        self.addCleanup(self.device.close)
        port = self.device.port
        opened = patch("http.client.HTTPSConnection",
                       lambda host, _, timeout, context: http.client.HTTPConnection("127.0.0.1", port, timeout=timeout))
        opened.start()
        self.addCleanup(opened.stop)
        self.now = 1000.0
        clock = patch("mcp_smoke.device_clock", lambda: self.now)
        clock.start()
        self.addCleanup(clock.stop)
        self.client = Client(443, "https://phone.tail.ts.net/mcp")
        self.addCleanup(self.client.close)
        self.checks = []
        self.client.check_peer = lambda kept=False: self.checks.append(kept)
        self.ident = 0

    def call(self, name):
        self.ident += 1
        return self.client.request("tools/call", {"name": name, "arguments": {}}, self.ident)["on"]

    def test_requests_share_a_connection_and_the_device_is_checked_when_it_opens(self):
        self.client.request("initialize", {}, 90)
        self.client.request("notifications/initialized", {})
        self.client.request("tools/list", {}, 91)
        self.assertEqual([self.call(n) for n in ("android_screen", "android_click", "android_screen")], [1, 1, 1])
        # The cheap check still runs before every request; the full one belongs to a new connection.
        self.assertEqual(self.checks, [False] + [True] * 5)

    def test_a_connection_is_not_trusted_for_long_and_least_for_an_action(self):
        self.call("android_screen")
        self.now += 6
        self.assertEqual(self.call("android_screen"), 1)
        self.now += 6
        self.assertEqual(self.call("android_click"), 2)
        self.now += 21
        self.assertEqual(self.call("android_screen"), 3)
        # An unknown tool may act.
        self.now += 6
        self.assertEqual(self.call("android_new"), 4)

    def test_a_connection_the_device_closed_is_never_written_to(self):
        self.device.plan = ["then_close"]
        self.call("android_screen")
        self.client.spare[0].sock.settimeout(5)
        self.client.spare[0].sock.recv(1, socket.MSG_PEEK)  # until the end has arrived here
        self.assertEqual(self.call("android_click"), 2)
        self.assertEqual(self.device.received, [("android_screen", 1), ("android_click", 2)])

    def test_an_action_lost_on_an_open_connection_is_unknown_and_never_repeated(self):
        self.device.plan = ["answer", "drop"]
        self.call("android_screen")
        with self.assertRaises(ConnectionError) as raised:
            self.call("android_click")
        self.assertNotIsInstance(raised.exception, NotSent)
        self.assertEqual(self.device.received, [("android_screen", 1), ("android_click", 1)])
        self.assertEqual(self.call("android_screen"), 2)

    def test_a_look_lost_on_an_open_connection_is_asked_once_more(self):
        self.device.plan = ["answer", "drop", "answer", "drop", "drop"]
        self.call("android_screen")
        self.assertEqual(self.call("android_screen"), 2)
        with self.assertRaises(ConnectionError):
            self.call("android_find")
        self.assertEqual([number for _, number in self.device.received], [1, 1, 2, 2, 3])

    def test_a_refusal_an_open_stream_or_the_end_of_the_session_closes_it(self):
        self.call("android_screen")
        self.device.plan = ["refuse", "stream"]
        with self.assertRaises(ValueError):
            self.call("android_screen")
        self.assertIsNone(self.client.spare)
        self.assertEqual(self.call("android_screen"), 2)
        self.assertIsNone(self.client.spare)
        self.call("android_screen")
        from codex_private import connected
        with connected(self.client):
            sock = self.client.spare[0].sock
        self.assertIsNone(self.client.spare)
        self.assertEqual(sock.fileno(), -1)

    def test_a_failed_check_or_connection_sends_nothing(self):
        self.call("android_screen")

        def wrong(kept=False):
            raise PermissionError("other machine")
        self.client.check_peer = wrong
        with self.assertRaises(PermissionError):
            self.call("android_click")
        self.assertIsNone(self.client.spare)
        self.client.check_peer = None
        self.device.close()
        with self.assertRaises(NotSent):
            self.call("android_click")
        self.assertEqual(len(self.device.received), 1)

    def test_a_running_call_is_stopped_over_another_connection(self):
        self.client.headers["Mcp-Session-Id"] = "s"
        self.client.cancel()  # nothing runs: nothing is asked
        self.device.plan = ["wait"]
        timer = threading.Timer(0.2, self.client.cancel)
        timer.start()
        self.assertEqual(self.call("android_wait"), 1)
        timer.join()
        self.assertEqual(self.device.cancelled, [1])
        self.assertEqual([number for _, number in self.device.received], [1, 2])
        self.assertIsNone(self.client.working)

    def test_an_answer_is_not_awaited_past_the_limit_of_the_call(self):
        self.device.plan = ["wait"]
        self.client.limit = time.monotonic() + 1
        start = time.monotonic()
        with self.assertRaises((TimeoutError, socket.timeout)):
            self.call("android_click")
        self.assertLess(time.monotonic() - start, 3)
        self.device.stopped.set()

    def test_the_network_limit_is_for_looks_only(self):
        self.call("android_screen")
        sock = self.client.spare[0].sock
        if mcp_smoke.sys.platform == "darwin":
            self.assertEqual(sock.getsockopt(socket.IPPROTO_TCP, 0x80), mcp_smoke.UNANSWERED)
            self.call("android_click")
            self.assertEqual(sock.getsockopt(socket.IPPROTO_TCP, 0x80), 0)


class ToolText(unittest.TestCase):
    def test_the_bridge_and_the_app_describe_a_tool_in_the_same_words(self):
        from pathlib import Path
        root = Path(__file__).resolve().parents[2]
        source = (root / "android/app/src/main/kotlin/com/coredoit/coredoit_android_use/mcp/ScreenTools.kt").read_text()
        for name in ("android_tools", "text_tools", "visual_tools"):
            tools = json.loads((root / f"tool/smoke/{name}.json").read_text())
            for tool in tools["tools"] if isinstance(tools, dict) else tools:
                self.assertIn(json.dumps(tool["description"], ensure_ascii=False), source, tool["name"])
        from usb_session import SEQUENCE, SWITCH
        for tool in (SEQUENCE, SWITCH):
            self.assertIn(json.dumps(tool["description"], ensure_ascii=False), source, tool["name"])


if __name__ == "__main__":
    unittest.main()
