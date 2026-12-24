import contextlib
import io
import json
import threading
import time
import unittest
from unittest.mock import Mock, patch

from mcp_smoke import NotSent
from usb_session import (CONNECT, DISCONNECT, END, IMAGE, LAUNCH_TOOLS, STATE, SWITCH, TEXT_TOOLS, TOOLS,
                         VERSIONS, VISUAL_TOOLS, Session, answer, device_clock, serve_offline)


def response(**value):
    return {"content": [{"type": "text", "text": json.dumps(value)}]}


class CapabilityTest(unittest.TestCase):
    def setUp(self):
        self.status = response(package="org.acme.notes", canControl=False, canRequestActions=True, canScroll=True)
        self.client = Mock(headers={})
        self.grant = Mock(return_value="ignored")
        self.session = Session(self.grant, lambda _: contextlib.nullcontext(self.client),
                               capabilities=True, private=True)
        self.addCleanup(self.session.close)

    def call(self, name, **args):
        return self.session.call(dict(name="android_" + name, arguments=args), 10)

    def open(self, tools):
        self.client.request.side_effect = [{"protocolVersion": VERSIONS[0]}, None,
                                          {"tools": tools}, self.status]
        return self.call("connect")

    def test_optional_jpeg_and_switch_do_not_depend_on_named_apps(self):
        self.assertEqual(self.open(TOOLS + [IMAGE, SWITCH]), self.status)
        picture = {"content": [{"type": "image", "mimeType": "image/jpeg", "data": "/9j/2Q=="}]}
        self.client.request.side_effect = [picture, response(outcome="sent")]
        self.assertEqual(self.call("screenshot", snapshotId="a"), picture)
        self.assertNotIn("isError", self.call("switch_app", package="org.acme.other"))

    def test_only_tools_that_leave_the_app_alone_are_marked_read_only(self):
        every = TOOLS + TEXT_TOOLS + VISUAL_TOOLS + LAUNCH_TOOLS + [CONNECT, DISCONNECT, END, IMAGE, STATE, SWITCH]
        self.assertEqual({t["name"][8:] for t in every if (t.get("annotations") or {}).get("readOnlyHint")}, {
            "status", "list_apps", "screen", "find", "wait", "observe", "text_read", "collect_text",
            "frame", "screenshot", "current_app", "find_app", "connection_status"})

    def test_one_picture_tool_is_shown_and_serves_both_kinds_of_session(self):
        shown = {t["name"] for t in answer(self.session, "tools/list", {}, 1)["result"]["tools"]}
        self.assertLessEqual({"android_frame", "android_gesture"}, shown)
        self.assertFalse(shown & {"android_screenshot", "android_launcher", "android_tap"})
        self.open(TOOLS + [IMAGE])
        self.client.request.side_effect = [{"content": [{"type": "image"}]}]
        self.call("frame", snapshotId="a")
        self.assertEqual(self.client.request.call_args.args[1],
                         {"name": "android_screenshot", "arguments": {"snapshotId": "a"}})
        count = self.client.request.call_count
        self.assertTrue(self.call("frame", snapshotId="a", region="0 0 9 9")["isError"])
        self.assertEqual(count, self.client.request.call_count)

    @patch("usb_session.time.sleep")
    def test_a_preview_nobody_answers_is_handed_back_before_the_client_gives_up(self, sleep):
        self.open(TOOLS + [IMAGE])
        waiting = response(outcome="pending_approval", frameId="a")
        self.client.request.side_effect = lambda *args: waiting
        clock = [time.monotonic()]
        sleep.side_effect = lambda seconds: clock.__setitem__(0, clock[0] + seconds)
        with patch("usb_session.time.monotonic", side_effect=lambda: clock[0]):
            start = clock[0]
            self.assertEqual(self.call("screenshot", snapshotId="a"), waiting)
        self.assertTrue(50 <= clock[0] - start < 60)

    def lines(self, *steps):
        """Input as a client sends it: each step is a line, or something to wait for first."""
        for step in steps:
            if callable(step):
                step()
            else:
                yield json.dumps(step)

    def test_a_call_taken_back_is_stopped_and_not_answered(self):
        self.open(TOOLS)
        running, stopped = threading.Event(), threading.Event()
        frame = response(package="org.acme.notes", snapshotId="next")
        def rpc(method, params, ident=None):
            if params["name"] == "android_wait":
                running.set()
                self.assertTrue(stopped.wait(5))
                return response(errorCode="cancelled")
            return frame
        self.client.request.side_effect = rpc
        self.client.cancel.side_effect = stopped.set
        count = self.client.request.call_count
        def ask(ident, name):
            return dict(id=ident, method="tools/call", params={"name": "android_" + name})
        def cancel(ident):
            return dict(method="notifications/cancelled", params={"requestId": ident})
        # 21 runs when it is taken back, 22 still waits its turn, and 99 was never asked.
        with patch("sys.stdin", self.lines(ask(21, "wait"), ask(22, "click"), running.wait, cancel(99), cancel(22),
                                           cancel(21), ask(23, "screen"))), \
                patch.object(self.session, "finish"), contextlib.redirect_stdout(io.StringIO()) as output:
            serve_offline(self.session)
        self.assertEqual([json.loads(line)["id"] for line in output.getvalue().splitlines()], [23])
        self.assertEqual([c.args[1]["name"] for c in self.client.request.call_args_list[count:]],
                         ["android_wait", "android_screen"])
        self.client.cancel.assert_called_once()
        self.assertFalse(self.session.halt.is_set())

    @patch("usb_session.time.sleep")
    def test_a_call_taken_back_does_not_go_on_waiting_for_the_network(self, sleep):
        self.open(TOOLS)
        self.client.request.side_effect = ConnectionResetError()
        self.session.running = 30
        sleep.side_effect = lambda _: self.session.cancel(30)
        self.assertTrue(self.session.call(dict(name="android_screen", arguments={}), 30)["isError"])
        sleep.assert_called_once()
        self.assertIsNotNone(self.session.client)

    @patch("usb_session.time.sleep")
    def test_poll_only_same_preview(self, sleep):
        self.open(TOOLS + [IMAGE])
        picture = {"content": [{"type":"image"}]}
        self.client.request.side_effect = [response(outcome="pending_approval",frameId="a"),picture]
        self.assertEqual(self.call("screenshot",snapshotId="a"),picture)
        sleep.assert_called_once_with(2)
        self.assertEqual(self.client.request.call_args_list[-1].args[1],self.client.request.call_args_list[-2].args[1])

    def test_renew_only_explicit_read_task_without_pair(self):
        self.status = response(package="org.acme.notes",canControl=False,canRequestActions=False,
                               repeatRead=True,taskRemainingMs=500000)
        self.open(TOOLS)
        self.session.next_read = 0
        picture = response(package="org.acme.notes",snapshotId="fresh")
        replies = iter([{"protocolVersion": VERSIONS[0]},None,{"tools":TOOLS},self.status,picture])
        def rpc(method,*args):
            if method == "initialize":
                self.client.headers["Mcp-Session-Id"] = "new"
            return next(replies)
        self.client.request.side_effect = rpc
        self.assertEqual(self.call("screen"),picture)
        self.grant.assert_called_once()

    def test_renewal_accepts_the_compact_screen_and_nothing_from_the_old_task(self):
        self.status = response(package="org.acme.notes",canControl=False,canRequestActions=False,
                               repeatRead=True,taskRemainingMs=500000)
        self.open(TOOLS)
        self.session.next_read = 0
        count = self.client.request.call_count
        for name, args in (("find", dict(text="a")), ("wait", dict(snapshotId="old")), ("screen", dict(snapshotId="old")),
                           ("screen", dict(format="compact", snapshotId="old"))):
            self.assertTrue(self.call(name, **args)["isError"])
        self.assertEqual(count, self.client.request.call_count)
        picture = response(package="org.acme.notes",snapshotId="fresh")
        replies = iter([{"protocolVersion": VERSIONS[0]},None,{"tools":TOOLS},self.status,picture])
        def rpc(method,*args):
            if method == "initialize":
                self.client.headers["Mcp-Session-Id"] = "new"
            return next(replies)
        self.client.request.side_effect = rpc
        self.assertEqual(self.call("screen", format="compact"), picture)
        self.assertEqual(self.client.request.call_args.args[1], dict(name="android_screen", arguments=dict(format="compact")))
        self.grant.assert_called_once()

    def test_a_task_that_ends_just_before_our_clock_says_so_is_renewed(self):
        self.status = response(package="org.acme.notes",canControl=False,canRequestActions=False,
                               repeatRead=True,taskRemainingMs=500000)
        picture = response(package="org.acme.notes",snapshotId="fresh")
        refused = ValueError("tools/call: unexpected HTTP 401")
        def play(*steps):
            replies = iter(steps)
            def rpc(method,*args):
                if method == "initialize":
                    self.client.headers["Mcp-Session-Id"] = "new"
                step = next(replies)
                if isinstance(step, Exception):
                    raise step
                return step
            self.client.request.side_effect = rpc
        renewal = ({"protocolVersion": VERSIONS[0]},None,{"tools":TOOLS},self.status)
        self.open(TOOLS)
        self.session.next_read = device_clock() + 1
        play(refused, *renewal, picture)
        self.assertEqual(self.call("screen", format="compact"), picture)
        # Anything that leans on the old screen is refused, not sent again.
        self.session.next_read = device_clock() + 1
        count = self.client.request.call_count
        play(refused)
        self.assertIn("만료", self.call("find", text="a")["content"][0]["text"])
        self.assertEqual(count + 1, self.client.request.call_count)
        play(*renewal, picture)
        self.assertEqual(self.call("screen"), picture)
        # The device has the last word, and a 401 in the middle of a task still ends the connection.
        with patch("sys.stderr"):
            play(refused)
            self.assertTrue(self.call("screen")["isError"])
            self.assertIsNone(self.session.client)
            self.open(TOOLS)
            self.session.next_read = device_clock() + 1
            count = self.client.request.call_count
            play(refused, ValueError("initialize: unexpected HTTP 401"))
            self.assertTrue(self.call("screen")["isError"])
        self.assertIsNone(self.session.client)
        self.assertEqual(count + 2, self.client.request.call_count)

    def play(self, *steps):
        """Answers in order; an exception in the list is raised instead."""
        replies = iter(steps)
        def rpc(method, *args):
            if method == "initialize":
                self.client.headers["Mcp-Session-Id"] = "new"
            step = next(replies)
            if isinstance(step, Exception):
                raise step
            return step
        self.client.request.side_effect = rpc

    @patch("usb_session.time.sleep")
    def test_a_break_while_a_task_is_renewed_keeps_the_approved_connection(self, sleep):
        self.status = response(package="org.acme.notes", canControl=False, canRequestActions=False,
                               repeatRead=True, taskRemainingMs=500000)
        picture = response(package="org.acme.notes", snapshotId="fresh")
        start = {"protocolVersion": VERSIONS[0]}
        for broken in ([NotSent()], [ConnectionResetError()], [start, NotSent()], [start, None, TimeoutError()],
                       [start, None, {"tools": TOOLS}, NotSent()]):
            with self.subTest(step=len(broken)):
                self.open(TOOLS)
                self.grant.reset_mock()
                self.session.next_read = 0
                self.play(*broken, start, None, {"tools": TOOLS}, self.status, picture)
                self.assertEqual(self.call("screen", format="compact"), picture)
                self.assertIsNone(self.session.recover)
                self.assertGreater(self.session.next_read, device_clock())
                self.grant.assert_not_called()
                self.session.close()

    def test_a_break_while_renewing_still_ends_at_the_limit(self):
        self.status = response(package="org.acme.notes", canControl=False, canRequestActions=False,
                               repeatRead=True, taskRemainingMs=500000)
        self.open(TOOLS)
        self.session.next_read = 0
        now = [1000.0]
        with patch("usb_session.time.monotonic", side_effect=lambda: now[0]), \
                patch("usb_session.time.sleep", side_effect=lambda s: now.__setitem__(0, now[0] + s)):
            self.client.request.side_effect = NotSent()
            for _ in range(3):
                self.assertTrue(self.call("screen")["isError"])
            self.assertGreaterEqual(now[0], 1060)
        self.assertIsNone(self.session.client)

    def test_time_asleep_counts_towards_the_end_of_a_task(self):
        self.status = response(package="org.acme.notes", canControl=False, canRequestActions=False,
                               repeatRead=True, taskRemainingMs=420000)
        self.open(TOOLS)
        picture = response(package="org.acme.notes", snapshotId="fresh")
        self.play({"protocolVersion": VERSIONS[0]}, None, {"tools": TOOLS}, self.status, picture)
        with patch("usb_session.device_clock", return_value=device_clock() + 720):
            self.assertEqual(self.call("screen"), picture)
        self.assertEqual([c.args[0] for c in self.client.request.call_args_list[4:]],
                         ["initialize", "notifications/initialized", "tools/list", "tools/call", "tools/call"])
        self.grant.assert_called_once()

    @patch("usb_session.time.sleep")
    def test_a_break_across_the_end_of_a_task_is_followed_by_a_new_task(self, sleep):
        self.status = response(package="org.acme.notes", canControl=False, canRequestActions=False,
                               repeatRead=True, taskRemainingMs=500000)
        picture = response(package="org.acme.notes", snapshotId="fresh")
        self.open(TOOLS)
        self.session.next_read = device_clock() + 1
        self.play(TimeoutError(), ValueError("tools/call: unexpected HTTP 401"),
                  {"protocolVersion": VERSIONS[0]}, None, {"tools": TOOLS}, self.status, picture)
        self.assertEqual(self.call("screen"), picture)
        self.assertIsNone(self.session.recover)
        self.grant.assert_called_once()
        # Another app or permission found on the way still ends the connection.
        self.session.next_read = device_clock() + 1
        self.play(TimeoutError(), ValueError("tools/call: unexpected HTTP 401"), {"protocolVersion": VERSIONS[0]}, None,
                  {"tools": TOOLS}, response(package="org.acme.other", canControl=False, canRequestActions=False,
                                             repeatRead=True, taskRemainingMs=500000))
        self.assertTrue(self.call("screen")["isError"])
        self.assertIsNone(self.session.client)

    @patch("usb_session.time.sleep")
    def test_an_approval_survives_a_first_request_that_could_not_leave(self, sleep):
        start = {"protocolVersion": VERSIONS[0]}
        self.play(NotSent(), start, NotSent(), None, NotSent(), {"tools": TOOLS}, NotSent(), self.status)
        self.assertEqual(self.call("connect"), self.status)
        self.grant.assert_called_once()
        self.session.close()
        # Anything that may have arrived is not asked again, and trying ends after a while.
        self.play(TimeoutError(), start)
        self.assertTrue(self.call("connect")["isError"])
        self.assertIsNone(self.session.client)
        now = [0.0]
        with patch("usb_session.time.monotonic", side_effect=lambda: now[0]), \
                patch("usb_session.time.sleep", side_effect=lambda s: now.__setitem__(0, now[0] + s)):
            self.client.request.side_effect = NotSent()
            self.assertTrue(self.call("connect")["isError"])
        self.assertLess(now[0], 20)
        self.assertIsNone(self.session.client)

    def test_every_way_an_answer_can_break_off_keeps_the_connection(self):
        self.open(TOOLS)
        for fault in (BrokenPipeError(), ConnectionResetError(), TimeoutError()):
            self.session.recover = None
            self.client.request.side_effect = fault
            self.assertIn("결과 미확인", self.call("click")["content"][0]["text"])
            self.assertIsNotNone(self.session.client)

    def test_a_malformed_line_is_answered_and_costs_nothing(self):
        self.open(TOOLS)
        count = self.client.request.call_count
        lines = ["\n", "{\n", "3\n", '{"jsonrpc":"2.0","id":5}\n', '{"id":6,"method":"tools/call","params":[]}\n',
                 '[{"id":7,"method":"ping"},{"id":8,"method":"ping"}]\n', '{"id":9,"result":{}}\n',
                 '{"method":"notifications/cancelled","params":null}\n', '{"id":10,"method":"initialize","params":null}\n',
                 '{"id":11,"method":"ping"}\n']
        with patch("sys.stdin", lines), patch.object(self.session, "finish"), \
                contextlib.redirect_stdout(io.StringIO()) as output:
            serve_offline(self.session)
        replies = [json.loads(line) for line in output.getvalue().splitlines()]
        self.assertEqual([(r["id"], r.get("error", {}).get("code")) for r in replies],
                         [(None, -32700), (None, -32600), (5, -32600), (6, -32602), (7, -32600), (8, -32600),
                          (10, None), (11, None)])
        self.assertIsNotNone(self.session.client)
        self.assertEqual(count, self.client.request.call_count)

    def test_scroll_grant_is_not_a_read_or_control_grant(self):
        self.status = response(package="org.acme.notes",canControl=False,canRequestActions=False,
                               canScroll=True,repeatRead=True,taskRemainingMs=500000)
        self.session.private_scope = (frozenset(["org.acme.notes"]), "read")
        self.assertTrue(self.open(TOOLS)["isError"])
        self.session.private_scope = (frozenset(["org.acme.notes"]), "scroll")
        self.assertEqual(self.open(TOOLS),self.status)
        self.assertIsNotNone(self.session.next_read)
        self.session.close()
        self.status = response(package="org.acme.notes",canControl=False,canRequestActions=True,canScroll=True)
        self.assertTrue(self.open(TOOLS)["isError"])

    def test_visual_actions_never_replayed(self):
        from usb_session import VISUAL_TOOLS
        self.open(TOOLS+[IMAGE]+VISUAL_TOOLS)
        count = self.client.request.call_count
        self.client.request.side_effect = TimeoutError()
        self.assertTrue(self.call("gesture",frameId="a",kind="tap",x=40,y=50)["isError"])
        self.assertTrue(self.call("gesture",frameId="a",kind="tap",x=40,y=50)["isError"])
        self.assertEqual(count+1,self.client.request.call_count)

    def test_text_schema_negotiation(self):
        from usb_session import TEXT_TOOLS
        self.assertEqual(self.open(TOOLS + TEXT_TOOLS), self.status)
        self.assertIn("android_observe", self.session.enabled)
        self.session.close()
        self.assertTrue(self.open(TOOLS + [dict(TEXT_TOOLS[0], inputSchema={})])["isError"])

    def test_unknown_duplicate_and_changed_schema_fail_closed(self):
        for extra in ([dict(IMAGE, name="android_mystery")], [IMAGE, IMAGE], [dict(SWITCH, inputSchema={})]):
            self.assertTrue(self.open(TOOLS + extra)["isError"])
            self.assertIsNone(self.session.client)

    def test_not_enabled_means_no_transport(self):
        self.open(TOOLS)
        count = self.client.request.call_count
        self.assertTrue(self.call("screenshot", snapshotId="a")["isError"])
        self.assertTrue(self.call("switch_app", package="org.acme.other")["isError"])
        self.assertEqual(count, self.client.request.call_count)

    def test_recovery_reads_anew_and_never_replays(self):
        self.open(TOOLS)
        frame = response(package="org.acme.notes", snapshotId="fresh")
        self.client.request.side_effect = [TimeoutError(), self.status, frame]
        self.assertTrue(self.call("type")["isError"])
        self.assertTrue(self.call("click")["isError"])
        self.assertEqual(self.call("screen"), frame)
        self.grant.assert_called_once()
        self.assertEqual([c.args[1]["name"] for c in self.client.request.call_args_list[-3:]],
                         ["android_type", "android_status", "android_screen"])

    @patch("usb_session.time.sleep")
    def test_screen_recovers_once_without_repair_or_action(self, sleep):
        self.open(TOOLS)
        frame = response(package="org.acme.notes", snapshotId="new")
        self.client.request.side_effect = [ConnectionResetError(), self.status, frame]
        self.assertEqual(self.call("screen"), frame)
        self.assertEqual([c.args[1]["name"] for c in self.client.request.call_args_list[-3:]],
                         ["android_screen", "android_status", "android_screen"])
        self.grant.assert_called_once()
        self.assertIsNone(self.session.recover)

    @patch("usb_session.time.sleep")
    def test_repeated_breaks_keep_the_approved_connection_until_the_limit(self, sleep):
        self.open(TOOLS)
        frame = response(package="org.acme.notes", snapshotId="new")
        self.client.request.side_effect = [ConnectionRefusedError(), NotSent(), self.status, TimeoutError(),
                                           self.status, frame]
        self.assertEqual(self.call("screen", format="compact"), frame)
        self.assertIsNone(self.session.recover)
        sent = [c.args[1] for c in self.client.request.call_args_list[4:]]
        self.assertEqual([c["name"] for c in sent], ["android_screen", "android_status", "android_status",
                         "android_screen", "android_status", "android_screen"])
        self.assertEqual(sent[-1]["arguments"], {"format": "compact"})
        self.grant.assert_called_once()

    def test_an_app_that_is_not_in_front_can_be_opened_after_a_break(self):
        self.open(TOOLS)
        for code, ready in (("wrong_target", True), ("blocked_app", True), ("obscured_window", True), ("no_screen", False)):
            with self.subTest(code=code):
                away = dict(response(errorCode=code), isError=True)
                opened = response(outcome="sent")
                self.client.request.side_effect = [NotSent(), self.status, away] + ([opened] if ready else [])
                self.assertTrue(self.call("click")["isError"])
                # Not before a new look, and never the interrupted command itself.
                self.assertTrue(self.call("open_app", package="org.acme.notes")["isError"])
                self.assertEqual(self.call("screen"), away)
                result = self.call("open_app", package="org.acme.notes")
                self.assertEqual(result == opened, ready)
                self.assertEqual(self.session.recover is None, ready)
        self.grant.assert_called_once()

    def test_limit_is_counted_from_the_first_break_and_then_closes(self):
        self.open(TOOLS)
        now = [1000.0]
        with patch("usb_session.time.monotonic", side_effect=lambda: now[0]), \
                patch("usb_session.time.sleep", side_effect=lambda s: now.__setitem__(0, now[0] + s)):
            self.client.request.side_effect = NotSent()
            for _ in range(2):
                self.assertTrue(self.call("screen")["isError"])
                self.assertIsNotNone(self.session.client)
            self.assertLess(now[0], 1060)
            self.assertEqual(self.session.recover[0], 1060)
            self.assertIn("새 연결 승인", self.call("screen")["content"][0]["text"])
            self.assertGreaterEqual(now[0], 1060)
        self.assertIsNone(self.session.client)

    def test_unsent_and_unknown_actions_are_told_apart(self):
        self.open(TOOLS)
        self.client.request.side_effect = NotSent()
        self.assertIn("실행 안 됨", self.call("click")["content"][0]["text"])
        self.session.recover = None
        self.client.request.side_effect = TimeoutError()
        text = self.call("click")["content"][0]["text"]
        self.assertIn("결과 미확인", text)
        self.assertNotIn("실행 안 됨", text)

    def test_status_check_during_a_break_keeps_the_connection(self):
        self.open(TOOLS)
        self.client.request.side_effect = NotSent()
        state = json.loads(self.call("connection_status")["content"][0]["text"])
        self.assertIs(state["connected"], False)
        self.assertGreater(state["recoverableSeconds"], 50)
        frame = response(package="org.acme.notes", snapshotId="new")
        self.client.request.side_effect = [self.status, frame]
        self.assertEqual(self.call("screen"), frame)
        self.grant.assert_called_once()

    @patch("usb_session.time.sleep")
    def test_repeat_read_change_at_recovery_closes_before_screen(self, sleep):
        self.status = response(package="org.acme.notes", canControl=False, canRequestActions=False,
                               repeatRead=True, taskRemainingMs=500000)
        self.open(TOOLS)
        self.client.request.side_effect = [TimeoutError(), response(
            package="org.acme.notes", canControl=False, canRequestActions=False)]
        self.assertTrue(self.call("screen")["isError"])
        self.assertEqual(self.client.request.call_args.args[1]["name"], "android_status")
        self.assertIsNone(self.session.client)

    def test_recovery_never_upgrades_permissions(self):
        self.open(TOOLS)
        self.client.request.side_effect = [TimeoutError(), response(
            package="org.acme.notes", canControl=True, canRequestActions=False)]
        self.assertTrue(self.call("scroll")["isError"])
        self.assertTrue(self.call("screen")["isError"])
        self.assertIsNone(self.session.client)
        self.grant.assert_called_once()
