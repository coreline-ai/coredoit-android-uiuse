import contextlib
import json
import unittest
from unittest.mock import Mock
from usb_session import Session, request_grant, TOOLS, VERSIONS


class UsbTests(unittest.TestCase):
    def setUp(self):
        self.grant = Mock(return_value="x" * 22)
        self.client = Mock(headers={})
        self.client.request.side_effect = [
            {"protocolVersion": VERSIONS[0]}, None, {"content": []}, OSError()]
        self.connect = Mock(return_value=contextlib.nullcontext(self.client))
        self.session = Session(self.grant, self.connect)
        self.addCleanup(self.session.close)

    def test_locked(self):
        self.assertEqual(len(TOOLS), 13)
        for tool in TOOLS:
            self.assertTrue(self.session.call({"name": tool["name"]}, 2)["isError"])
        self.grant.assert_not_called()

    def test_rejected(self):
        self.grant.side_effect = PermissionError()
        self.assertTrue(self.session.call({"name": "android_connect"}, 2)["isError"])
        self.connect.assert_not_called()

    def test_disconnect_never_replays(self):
        self.assertEqual(self.session.call({"name": "android_connect"}, 2), {"content": []})
        for i in range(2):
            response = self.session.call({"name": "android_click"}, 3+i)
            self.assertTrue(response["isError"])
            self.assertNotIn(self.grant.return_value, json.dumps(response))
        self.assertEqual(self.client.request.call_count, 4)
        self.grant.assert_called_once()

    def test_shell_result(self):
        secret = "x" * 22
        self.assertEqual(request_grant(Mock(return_value="Result: Bundle[{grant=" + secret + "}]")), secret)
        for response in ("", "Result: Bundle[{}]", "Result: Bundle[{grant=x}]"):
            with self.assertRaises(PermissionError):
                request_grant(Mock(return_value=response))

    def test_stdio_without_token(self):
        import io
        from unittest.mock import patch
        from usb_session import serve_offline
        messages = [
            dict(method="initialize", id=1, params={"protocolVersion": VERSIONS[1]}),
            dict(method="notifications/initialized"),
            dict(method="tools/list", id=2),
            dict(method="tools/call", id=3, params={"name": "android_screen"}),
        ]
        stream = io.StringIO("\n".join(map(json.dumps, messages)))
        with patch("sys.stdin", stream), patch("sys.stdout", io.StringIO()) as output:
            serve_offline(self.session)
        init, tools, blocked = [json.loads(line)["result"] for line in output.getvalue().splitlines()]
        self.assertEqual(init["protocolVersion"], VERSIONS[1])
        self.assertEqual(len(tools["tools"]), 16)
        self.assertEqual(tools["tools"][0]["name"], "android_connect")
        self.assertTrue(blocked["isError"])
        self.grant.assert_not_called()

    def test_state_disconnect_reconnect(self):
        self.client.request.side_effect = [
            {"protocolVersion": VERSIONS[0]}, None, {"content": []},
            {"content": []}, {"content": []}] * 2
        def call(name):
            return self.session.call({"name": "android_" + name}, 6)
        def connected():
            return json.loads(call("connection_status")["content"][0]["text"])["connected"]
        self.assertFalse(connected())
        for attempt in range(2):
            call("connect")
            call("connect")
            self.assertTrue(connected())
            call("disconnect")
            self.assertFalse(connected())
            self.assertTrue(call("click")["isError"])
        self.assertEqual(self.grant.call_count, 2)

    def test_forward_cleanup_on_failure(self):
        from unittest.mock import patch, call
        with patch.dict("os.environ", COREDOIT_K8_SERIAL="TEST"):
            import codex_usb
        with patch.object(codex_usb, "adb", return_value="4567") as adb, \
                patch.object(codex_usb.Client, "request", side_effect=OSError):
            client = codex_usb.UsbClient(0)
            with self.assertRaises(OSError):
                client.request("tools/call", {}, 1)
            self.assertEqual(client.port, 0)
            self.assertEqual(adb.call_args_list, [
                call("forward", "tcp:0", "tcp:8787"),
                call("forward", "--remove", "tcp:4567")])
