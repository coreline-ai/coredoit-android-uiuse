import contextlib
import io
import json
import unittest
from unittest.mock import Mock
from usb_session import Session, request_grant, TOOLS, VERSIONS


class UsbTests(unittest.TestCase):
    def setUp(self):
        self.grant = Mock(return_value="x" * 22)
        self.client = Mock(headers={})
        self.client.request.side_effect = [
            {"protocolVersion": VERSIONS[0]}, None, {"tools": TOOLS}, {"content": []}, OSError()]
        self.connect = Mock(return_value=contextlib.nullcontext(self.client))
        self.session = Session(self.grant, self.connect)
        self.addCleanup(self.session.close)

    def test_device_401_is_reported_as_ended_grant(self):
        status = {"content": [{"text": json.dumps({"package": "a", "canControl": False})}]}
        self.client.request.side_effect = [{"protocolVersion": VERSIONS[0]}, None, {"tools": TOOLS}, status,
                                           ValueError("tools/call: unexpected HTTP 401")]
        self.assertEqual(self.session.call({"name": "android_connect"}, 1), status)
        with contextlib.redirect_stderr(io.StringIO()):
            ended = self.session.call({"name": "android_screen", "arguments": {}}, 2)
        self.assertTrue(ended["isError"])
        self.assertIn("기기 권한이 종료", ended["content"][0]["text"])
        again = self.session.call({"name": "android_screen", "arguments": {}}, 3)
        self.assertIn("android_connect", again["content"][0]["text"])

    def test_locked(self):
        self.assertEqual(len(TOOLS), 13)
        for tool in TOOLS:
            self.assertTrue(self.session.call({"name": tool["name"]}, 2)["isError"])
        self.grant.assert_not_called()

    def test_scoped_connect_then_device_revocation(self):
        scope = Mock(return_value="x" * 22)
        self.session.fixture_grant = scope
        status = {"content": [{"text": json.dumps({"package": "com.coredoit.fixture",
                    "canControl": False, "canRequestActions": False})}]}
        self.client.request.side_effect = [{"protocolVersion": VERSIONS[0]}, None, {"tools": TOOLS},
                                           status, {"isError": True}]
        def connect(mode):
            return self.session.call({"name": "android_connect", "arguments": {"fixtureScope": mode}}, 1)
        for bad in ("all", "", None, True, ["read"]):
            self.assertTrue(connect(bad)["isError"])
        self.assertEqual(connect("read"), status)
        self.assertTrue(connect("control")["isError"])
        self.assertTrue(self.session.call({"name": "android_status"}, 2)["isError"])
        state = self.session.call({"name": "android_connection_status"}, 3)
        self.assertFalse(json.loads(state["content"][0]["text"])["connected"])
        self.assertTrue(self.session.call({"name": "android_screen"}, 4)["isError"])
        scope.assert_called_once_with("read")
        self.grant.assert_not_called()

    def test_scoped_connect_refuses_grant_mismatch(self):
        self.session.fixture_grant = Mock(return_value="x" * 22)
        for package, control, actions in (("other", False, False), ("com.coredoit.fixture", True, False),
                                          ("com.coredoit.fixture", False, True)):
            status = {"package": package, "canControl": control, "canRequestActions": actions}
            self.client.request.side_effect = [{"protocolVersion": VERSIONS[0]}, None, {"tools": TOOLS},
                                               {"content": [{"text": json.dumps(status)}]}]
            reply = self.session.call({"name": "android_connect", "arguments": {"fixtureScope": "read"}}, 1)
            self.assertTrue(reply["isError"])
            self.assertIsNone(self.session.client)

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
        self.assertEqual(self.client.request.call_count, 5)
        self.grant.assert_called_once()

    def test_shell_result(self):
        secret = "x" * 22
        self.assertEqual(request_grant(Mock(return_value="Result: Bundle[{grant=" + secret + "}]")), secret)
        for response in ("", "Result: Bundle[{}]", "Result: Bundle[{grant=x}]"):
            with self.assertRaises(PermissionError):
                request_grant(Mock(return_value=response))

    def test_extended_wait_is_explicit_and_p11_only(self):
        adb = Mock(return_value="Result: Bundle[{state=declined}]")
        for p11, timeout in ((True, 52), (False, 36)):
            with self.assertRaises(PermissionError):
                request_grant(adb, p11=p11)
            self.assertEqual("p11_window_45" in adb.call_args.args, p11)
            self.assertEqual(adb.call_args.kwargs["timeout"], timeout)

    def test_approval_reason_redaction_and_transport_timeout(self):
        import subprocess
        for code in ("approval_timeout", "no_focus", "declined", "start_failed", "start_timeout",
                     "transport_timeout", "unknown_sensitive_value"):
            adb = Mock(return_value="Result: Bundle[{state=" + code + "}]")
            if code == "transport_timeout":
                adb.side_effect = subprocess.TimeoutExpired("private", 40)
            session = Session(lambda: request_grant(adb), self.connect)
            result = session.call({"name": "android_connect"}, 2)
            self.assertTrue(result["isError"])
            expected = "invalid_response" if code == "unknown_sensitive_value" else code
            self.assertIn("[" + expected + "]", result["content"][0]["text"])
            self.assertNotIn("sensitive", str(result))
            self.assertNotIn("private", str(result))
            self.connect.assert_not_called()
            adb.assert_called_once()

    def test_status_never_reaches_approve_or_discloses_tokens(self):
        import codex_usb as usb
        from unittest.mock import patch
        with patch.dict("os.environ", COREDOIT_DEVICE="p11"), patch.object(usb, "check_device"), \
                patch.object(usb, "adb", side_effect=["Result: Bundle[{state=waiting}]",
                    "Result: Bundle[{grant=hidden}]", "Result: Bundle[{state=private}]"]) as adb:
            self.assertEqual(usb.approval_status(), "waiting")
            self.assertEqual(usb.approval_status(), "invalid_response")
            self.assertEqual(usb.approval_status(), "invalid_response")
            self.assertTrue(all(call.args[-1] == "approval_status" for call in adb.call_args_list))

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
            {"protocolVersion": VERSIONS[0]}, None, {"tools": TOOLS}, {"content": []},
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

    def test_malformed_management_calls_do_not_prompt(self):
        for args in (None, [], {"wrong": True}):
            self.assertTrue(self.session.call({"name": "android_connect", "arguments": args}, 4)["isError"])
        self.grant.assert_not_called()

    def test_timeout_or_schema_drift_disconnects(self):
        for listing in (TimeoutError(), {"tools": TOOLS[:-1]},
                        {"tools": [dict(TOOLS[0], inputSchema={})] + TOOLS[1:]}):
            self.client.request.side_effect = [{"protocolVersion": VERSIONS[0]}, None, listing]
            self.assertTrue(self.session.call({"name": "android_connect"}, 4)["isError"])
            self.assertIsNone(self.session.client)

    def test_device_binding(self):
        import codex_usb
        from unittest.mock import patch
        row = "FAKE device usb:1 transport_id:9"
        with patch.dict("os.environ", {"COREDOIT_DEVICE": "p11", "COREDOIT_P11_SERIAL": "FAKE",
                                      "COREDOIT_ADB": "/sdk/adb"}, clear=True):
            for response in ([""], [row + "\n" + row], [row, "IM-H842"], ["FAKE unauthorized"]):
                with patch.object(codex_usb, "output", side_effect=response):
                    with self.assertRaises(RuntimeError):
                        codex_usb.resolve_device()
            with patch.object(codex_usb, "output", side_effect=[row, "Lenovo TB-J606F"]):
                self.assertEqual(codex_usb.resolve_device(), ["/sdk/adb", "-P", "5037", "-t", "9"])
            with patch.dict("os.environ", {"COREDOIT_P11_ADB_PORT": "5041"}):
                with patch.object(codex_usb, "output", side_effect=[row, "Lenovo TB-J606F"]):
                    self.assertEqual(codex_usb.resolve_device(), ["/sdk/adb", "-P", "5041", "-t", "9"])
                with patch.object(codex_usb, "output", side_effect=[row, "IM-H842"]):
                    with self.assertRaises(RuntimeError):
                        codex_usb.resolve_device()
            with patch.dict("os.environ", {"COREDOIT_P11_ADB_PORT": "5555"}):
                with self.assertRaises(RuntimeError):
                    codex_usb.resolve_device()

    def test_missing_configuration_is_offline_until_requested(self):
        import codex_usb
        from unittest.mock import patch
        from tempfile import TemporaryDirectory
        from pathlib import Path
        with TemporaryDirectory() as home, patch.object(codex_usb, "LOCAL", Path(home)), \
                patch.dict("os.environ", {}, clear=True), patch.object(codex_usb, "output") as run:
            with self.assertRaises(RuntimeError):
                codex_usb.resolve_device()
            run.assert_not_called()

    def test_unavailable_or_wrong_p11_never_prompts(self):
        import io
        import runpy
        import codex_usb
        from unittest.mock import patch

        request = dict(jsonrpc="2.0", id=1, method="tools/call",
                       params={"name": "android_connect", "arguments": {}})
        row = b"FAKE device usb:1 transport_id:9"
        env = {"COREDOIT_DEVICE": "p11", "COREDOIT_P11_SERIAL": "FAKE",
               "COREDOIT_ADB": "/sdk/adb"}
        for replies in ([b""], [b"FAKE unauthorized"], [b"FAKE device transport_id:9"],
                        [row + b"\n" + row], [row, b"IM-H842"]):
            with self.subTest(replies=replies), patch.dict("os.environ", env, clear=True), \
                    patch("sys.argv", [codex_usb.__file__]), \
                    patch("sys.stdin", io.StringIO(json.dumps(request) + "\n")), \
                    patch("sys.stdout", new_callable=io.StringIO) as out, \
                    patch("subprocess.check_output", side_effect=replies) as adb, \
                    patch("usb_session.request_grant") as prompt:
                runpy.run_path(codex_usb.__file__, run_name="__main__")
                self.assertTrue(json.loads(out.getvalue())["result"]["isError"])
                self.assertEqual(adb.call_count, len(replies))
                prompt.assert_not_called()

    def test_fixture_setup_only_opens_manager_and_never_approves(self):
        import codex_usb as usb
        from unittest.mock import patch
        with patch.dict("os.environ", COREDOIT_DEVICE="p11"), patch.object(usb, "BOUND", None), \
                patch.object(usb, "resolve_device", return_value=["adb", "-t", "1"]), \
                patch.object(usb, "adb", side_effect=["package:m", "package:f", "Status: ok",
                    "Result: Bundle[{state=ready}]", "Result: Bundle[{state=stopped}]"]) as adb:
            self.assertEqual(usb.fixture_setup("read"), "ready")
            self.assertEqual(usb.fixture_setup("finish-read"), "stopped")
            self.assertEqual(adb.call_args_list[2].args[-1], "com.coredoit.coredoit_android_use/.MainActivity")
            self.assertEqual(adb.call_args_list[3].args[-3:], ("prepare_fixture", "--arg", "read"))
            self.assertEqual(adb.call_args_list[4].args[-1], "finish_fixture_read")

    def test_prepare_recovers_only_when_fixture_covers_manager(self):
        import codex_usb as usb
        from unittest.mock import patch
        for front, expected in (("com.coredoit.fixture", "ready"), ("example.other", "no_focus")):
            responses = ["package:m", "package:f", "Status: ok",
                         "Result: Bundle[{state=no_focus}]",
                         f"mCurrentFocus=Window{{test u0 {front}/.MainActivity}}",
                         "Status: ok", "Result: Bundle[{state=ready}]"]
            with patch.dict("os.environ", COREDOIT_DEVICE="p11"), patch.object(usb, "BOUND", None), \
                    patch.object(usb, "resolve_device", return_value=["adb", "-t", "1"]), \
                    patch.object(usb.time, "monotonic", side_effect=[0, 6, 7]), \
                    patch.object(usb, "adb", side_effect=responses) as adb:
                self.assertEqual(usb.fixture_setup("control"), expected)
                calls = [c.args for c in adb.call_args_list]
                self.assertEqual(sum("0x18000000" in c for c in calls), int(expected == "ready"))
                self.assertFalse(any("approve" in c for c in calls))

    def test_fixture_setup_stops_on_wrong_profile_or_device_change(self):
        import codex_usb as usb
        from unittest.mock import patch
        with patch.dict("os.environ", COREDOIT_DEVICE="k8"), patch.object(usb, "BOUND", None), \
                patch.object(usb, "resolve_device", side_effect=[["adb", "-t", "1"], ["adb", "-t", "2"]]), \
                patch.object(usb, "adb") as adb:
            with self.assertRaises(RuntimeError):
                usb.fixture_setup("read")
            with patch.dict("os.environ", COREDOIT_DEVICE="p11"):
                with self.assertRaises(RuntimeError):
                    usb.fixture_setup("finish-read")
            adb.assert_not_called()

    def test_approval_bound_to_same_transport(self):
        import codex_usb
        from unittest.mock import patch
        with patch.object(codex_usb, "BOUND", ["adb", "-t", "1"]), \
                patch.object(codex_usb, "resolve_device", return_value=["adb", "-t", "2"]):
            with self.assertRaises(RuntimeError):
                with codex_usb.connect("a" * 22):
                    self.fail("transport changed")
