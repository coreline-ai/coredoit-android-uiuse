"""Run after adb forward tcp:8787 tcp:8787. Default checks tools and reads the
authorized foreground app without making inputs. Use --fixture only for an active test."""
import argparse
import contextlib
import copy
import errno
import getpass
import http.client
import json
import re
import select
import socket
import ssl
import sys
import time
import warnings

FIXTURE_PACKAGE = "com.coredoit.fixture"
TOOLS = ("status", "list_apps", "open_app", "home", "back", "find", "screen",
         "wait", "type", "click", "scroll", "long_click", "swipe")
VERSIONS = ("2025-11-25", "2025-06-18", "2025-03-26")
# Tools that only look. Asking twice does no harm, unlike anything that may act on the device.
READ_NAMES = {"android_status", "android_list_apps", "android_find", "android_screen", "android_wait",
              "android_observe", "android_text_read"}
# A private connection stays open between requests, so each one costs one round trip instead of three. The device
# closes it after 30 idle seconds; it is used again only well before that, and for an action only right after an
# answer, because an action lost on a dead connection may or may not have run.
KEEP_IDLE, ACT_IDLE = 20, 5
UNANSWERED = 10  # seconds a look may stay unacknowledged by the network before its connection counts as lost


def device_clock():
    """Seconds that also pass while this computer sleeps, as they do for the device's own deadlines."""
    if not hasattr(time, "clock_gettime"):
        return time.monotonic()
    return time.clock_gettime(getattr(time, "CLOCK_BOOTTIME", time.CLOCK_MONOTONIC))


def messages(response):
    mime = response.getheader("Content-Type", "").split(";")[0].strip().lower()
    if mime == "application/json":
        yield json.load(response)
    elif mime == "text/event-stream":
        # Stop reading on a matching response even if the server keeps SSE open.
        data = []
        for line in response:
            line = line.decode().rstrip("\r\n")
            if not line:
                if data and any(data):
                    yield json.loads("\n".join(data))
                data.clear()
            elif line.startswith("data:"):
                data.append(line[5:].lstrip(" "))
    else:
        raise ValueError(f"Unexpected response type {mime!r}")


# This computer has no way to the device right now, e.g. while it changes networks.
NO_ROUTE = {errno.EHOSTUNREACH, errno.ENETUNREACH, errno.ENETDOWN, errno.EHOSTDOWN, errno.EADDRNOTAVAIL}


def no_route(fault):
    """A certificate that fails its check is an OSError too, and never a lost network."""
    return not isinstance(fault, ssl.SSLError) and fault.errno in NO_ROUTE


class NotSent(ConnectionAbortedError):
    """The request never left this computer, so nothing can have run on the device."""


class ToolError(ValueError):
    def __init__(self, action, code):
        self.code = code
        super().__init__(f"{action}: {code}")


class Client:
    def __init__(self, port, tailnet=None):
        self.host = None
        self.check_peer = None
        self.spare = None  # (connection, when its last answer arrived)
        self.limit = None  # when whoever asked stops waiting, on time.monotonic()
        self.working = None  # the id of the tool call the device is working on
        if tailnet is not None:
            match = re.fullmatch(r"https://([a-z0-9-]{1,63}\.[a-z0-9-]{1,63}\.ts\.net)/mcp", tailnet)
            if not match:
                raise ValueError("Use the exact Tailnet HTTPS URL displayed by the phone")
            self.host = match.group(1)
        self.port = port
        self.headers = {
            "Origin": "http://127.0.0.1:8787",
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
        }

        if self.host:
            del self.headers["Origin"]

    def close(self):
        if self.spare is not None:
            self.spare[0].close()
            self.spare = None

    def kept(self, idle):
        """The open connection, if it was used within [idle] seconds and the device has not closed it."""
        if self.spare is None:
            return None
        conn, last = self.spare
        # Anything to read before a request was sent is the end of the connection.
        if device_clock() - last < idle and not select.select([conn.sock], [], [], 0)[0]:
            self.spare = None
            return conn
        self.close()

    def cancel(self):
        """Ask the device to stop its current call, on a connection of its own. What already ran is not undone."""
        ident = self.working
        if ident is None:
            return
        other = copy.copy(self)
        other.headers, other.spare, other.limit = dict(self.headers), None, None
        with contextlib.suppress(Exception):
            other.request("notifications/cancelled", {"requestId": ident})
        other.close()

    def request(self, method, params, request_id=None):
        self.working = request_id if method == "tools/call" else None
        try:
            return self.ask(method, params, request_id)
        finally:
            self.working = None

    def ask(self, method, params, request_id):
        tool = params.get("name") if method == "tools/call" else None
        look = tool in READ_NAMES or method == "tools/list"
        conn = self.kept(ACT_IDLE if tool and not look else KEEP_IDLE)
        if conn is not None:
            try:
                return self.exchange(conn, method, params, request_id, look)
            except ConnectionError:
                # Only a look is asked again. An action may have run: its result stays unknown.
                if not look:
                    raise
        return self.exchange(None, method, params, request_id, look)

    def exchange(self, conn, method, params, request_id, look):
        kept = conn is not None
        if self.check_peer is not None:
            try:
                # An open connection already ends at the approved device; its certificate was checked.
                self.check_peer(kept=True) if kept else self.check_peer()
            except ConnectionAbortedError as offline:
                raise NotSent(str(offline)) from None
            except BaseException:
                if kept:
                    conn.close()
                raise
        payload = {"jsonrpc": "2.0", "method": method, "params": params}
        if request_id is not None:
            payload["id"] = request_id
        tool = params.get("name") if method == "tools/call" else None
        # The owner may be asked on the device first, for up to 45 seconds.
        reviewed = tool in {"android_frame", "android_gesture", "android_text_select", "android_text_copy"}
        # android_screen waits up to 20 seconds while the owner holds the session.
        batch = tool in {"android_collect_next", "android_click_sequence", "android_switch_app", "android_screen"}
        budget = 55 if reviewed else 30 if self.host else 25 if batch else 10
        keep = False
        try:
            if not kept:
                # A short, separate limit: failing here is known to have sent nothing.
                if self.host:
                    conn = http.client.HTTPSConnection(self.host, 443, timeout=10, context=ssl.create_default_context())
                else:
                    conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
                conn.auto_open = 0
                try:
                    conn.connect()
                except OSError as unreachable:
                    if not (isinstance(unreachable, (TimeoutError, socket.timeout, ConnectionError, socket.gaierror, ssl.SSLEOFError))
                            or no_route(unreachable)):
                        raise
                    raise NotSent(type(unreachable).__name__) from None
            if self.limit is not None:
                budget = max(1, min(budget, self.limit - time.monotonic()))
            conn.sock.settimeout(budget)
            if self.host and sys.platform == "darwin":
                # TCP_RXT_CONNDROPTIME; 0 is the system's own, much longer limit. Does not limit how long the answer takes.
                conn.sock.setsockopt(socket.IPPROTO_TCP, 0x80, UNANSWERED if look else 0)
            conn.request("POST", "/mcp", json.dumps(payload), self.headers)
            with conn.getresponse() as response:
                if request_id is None and response.status == 202:
                    response.read()
                    keep = bool(self.host) and response.isclosed()
                    return
                if response.status != 200 or request_id is None:
                    raise ValueError(f"{method}: unexpected HTTP {response.status}")
                if method == "initialize":
                    session = response.getheader("Mcp-Session-Id")
                    if session:
                        self.headers["Mcp-Session-Id"] = session
                for msg in messages(response):
                    if msg.get("id") == request_id:
                        if msg.get("jsonrpc") != "2.0" or "error" in msg:
                            error = msg.get("error") if isinstance(msg.get("error"), dict) else {}
                            raise ValueError(f"{method}: invalid or failed RPC "
                                             f"code={error.get('code')} {str(error.get('message'))[:160]}")
                        # Read to its end; an event stream may still be open, and then the connection is not used again.
                        keep = bool(self.host) and response.isclosed()
                        return msg["result"]
                raise ValueError(f"{method}: missing response for id {request_id}")
        except (http.client.IncompleteRead, ssl.SSLEOFError):
            # Sent, but the answer broke off: what happened on the device is not known.
            raise ConnectionResetError("Answer broke off") from None
        except OSError as lost:
            if no_route(lost):
                raise ConnectionResetError("Network lost after sending") from None
            raise
        finally:
            if keep and self.host and conn.sock is not None:
                self.spare = conn, device_clock()
            elif conn is not None:
                conn.close()

    def run(self, fixture=False, rounds=1):
        init = self.request("initialize", {
            "protocolVersion": VERSIONS[0],
            "clientInfo": {"name": "coredoit-smoke", "version": "0.1.0"},
            "capabilities": {},
        }, 1)
        version = init["protocolVersion"]
        if version not in VERSIONS:
            raise ValueError(f"Unsupported negotiated version {version!r}")
        self.headers["MCP-Protocol-Version"] = version
        self.request("notifications/initialized", {})
        tools = self.request("tools/list", {}, 2)["tools"]
        names = ["android_" + action for action in TOOLS]
        if sorted(tool["name"] for tool in tools) != sorted(names):
            raise ValueError("Expected exactly thirteen Android tools")
        probe = Probe(self, fixture)
        self.screen_skipped = False
        if fixture:
            probe.run(rounds)
        else:
            # Only the server knows the active package. It must reject any
            # read outside the selected app before disclosing screen contents.
            try:
                probe.call("screen")
            except ToolError as exc:
                if exc.code not in ("blocked_app", "wrong_target"):
                    raise
                self.screen_skipped = True
        return version


class Probe:
    def __init__(self, client, fixture):
        self.client = client
        self.sequence = 2
        self.fixture = fixture
        status = self.call("status")
        self.package = status["package"]
        if not isinstance(self.package, str) or not self.package.strip():
            raise ValueError("No selected app")
        if self.call("list_apps")["apps"] != [{"package": self.package, "label": status["label"]}]:
            raise ValueError("Expected only the selected app")
        if fixture and (self.package != FIXTURE_PACKAGE or status["canControl"] is not True):
            raise ValueError("Fixture control requires a grant for com.coredoit.fixture")

    def call(self, action, **args):
        self.sequence += 1
        result = self.client.request("tools/call", {
            "name": "android_" + action, "arguments": args,
        }, self.sequence)
        texts = [item["text"] for item in result["content"] if item["type"] == "text"]
        if len(texts) != 1:
            raise ValueError(f"{action}: invalid tool response")
        data = json.loads(texts[0])
        if data.get("errorCode") or result.get("isError"):
            raise ToolError(action, data.get("errorCode") or "tool error")
        if action in ("status", "list_apps"):
            return data
        if action in ("screen", "wait"):
            if data["package"] != self.package or (self.fixture and data["truncated"]):
                raise ValueError("Unexpected package or incomplete screen")
            if not data["snapshotId"] or not isinstance(data["nodes"], list):
                raise ValueError("Malformed screen")
            if action == "wait" and not any(n["text"] == args["text"] for n in data["nodes"]):
                raise ValueError("Wait returned an unexpected screen")
        elif data.get("outcome") != "sent":
            raise ValueError(f"{action}: delivery not confirmed")
        return data

    def settled(self, before=None):
        # Only retry observations. Never replay a click, input or scroll.
        previous = None
        for _ in range(20):
            time.sleep(0.15)
            try:
                current = self.call("screen")
            except ToolError as exc:
                if exc.code != "stale_snapshot":
                    raise
                previous = None
                continue
            if (previous and current["revision"] == previous["revision"]
                    and current["nodes"] == previous["nodes"]
                    and (not before or current["nodes"] != before["nodes"])):
                return current
            previous = current
        raise ValueError("Screen did not settle or scroll made no progress")

    def act(self, screen, action, label=None, **args):
        if not self.fixture or self.package != FIXTURE_PACKAGE or screen["package"] != FIXTURE_PACKAGE:
            raise ValueError("Refusing input outside the fixture")
        targets = [n for n in screen["nodes"] if action in n["actions"]
                   and (label is None or n["text"] == label)]
        if len(targets) != 1:
            raise ValueError(f"{action}: missing or ambiguous target")
        self.call(action, snapshotId=screen["snapshotId"], nodeId=targets[0]["id"], **args)

    def wait_text(self, text):
        for attempt in range(4):
            try:
                return self.call("wait", text=text)
            except ToolError as exc:
                if exc.code != "stale_snapshot" or attempt == 3:
                    raise
                time.sleep(0.2)

    def run(self, rounds):
        target = "바다 연구소 · 부산"
        screen = self.settled()
        for count in range(rounds):
            if count:
                self.act(screen, "click", "다시 검색")
                screen = self.settled()
                orders = [n["text"] for n in screen["nodes"] if n["text"] in ("기본 순서", "역순")]
                if len(orders) != 1:
                    raise ValueError("Could not determine list order")
                self.act(screen, "click", "정렬 전환")
                self.wait_text("역순" if orders[0] == "기본 순서" else "기본 순서")
                screen = self.settled()
            self.act(screen, "type", text="바다")
            self.wait_text("검색 결과")
            screen = self.settled()
            for _ in range(32):
                if any(n["text"] == target and "click" in n["actions"] for n in screen["nodes"]):
                    break
                self.act(screen, "scroll", direction="forward")
                screen = self.settled(before=screen)
            self.act(screen, "click", target)
            self.wait_text("BUSAN-02")
            screen = self.settled()
            if not any(n["text"] == "BUSAN-02" for n in screen["nodes"]):
                raise ValueError("Incorrect detail screen")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    target = parser.add_mutually_exclusive_group()
    target.add_argument("--port", type=int, default=8787)
    target.add_argument("--tailnet", help="Exact https://device.tailnet.ts.net/mcp URL shown on phone")
    parser.add_argument("--auth", action="store_true", help="Prompt for the phone session token")
    parser.add_argument("--fixture", action="store_true", help="Operate the foreground test app")
    parser.add_argument("--rounds", type=int, default=1, help="Fixture iterations, alternating order")
    args = parser.parse_args()
    if not 1 <= args.port <= 65535:
        parser.error("Port must be in 1..65535")
    if not 1 <= args.rounds <= 10 or (args.rounds != 1 and not args.fixture):
        parser.error("Use --fixture with 1..10 rounds")
    try:
        client = Client(args.port, args.tailnet)
        if args.auth or args.tailnet:
            with warnings.catch_warnings():
                warnings.simplefilter("error", getpass.GetPassWarning)
                try:
                    token = getpass.getpass("Session token: ").strip()
                except (getpass.GetPassWarning, EOFError):
                    sys.exit("FAIL: --auth requires a terminal with hidden input")
            if not token or not all(c.isascii() and (c.isalnum() or c in "-_") for c in token):
                sys.exit("FAIL: invalid token format")
            client.headers["Authorization"] = f"Bearer {token}"
        version = client.run(args.fixture, args.rounds)
    except (http.client.HTTPException, OSError, ValueError, KeyError, TypeError, AttributeError) as exc:
        sys.exit(f"FAIL: {exc}")
    check = f"BUSAN-02 × {args.rounds}" if args.fixture else "android_screen (read only)"
    if client.screen_skipped:
        check = "SKIP android_screen (selected app not foreground)"
    print(f"PASS: MCP {version} · 13 tools · status · list_apps · {check}")


if __name__ == "__main__":
    main()
