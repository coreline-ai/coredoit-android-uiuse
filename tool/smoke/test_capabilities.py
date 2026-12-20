import contextlib
import json
import unittest
from unittest.mock import Mock, patch

from usb_session import Session, IMAGE, SWITCH, TOOLS, VERSIONS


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
        self.assertTrue(self.call("tap",frameId="a",x=40,y=50)["isError"])
        self.assertTrue(self.call("tap",frameId="a",x=40,y=50)["isError"])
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
    def test_second_break_drops_session(self, sleep):
        self.open(TOOLS)
        self.client.request.side_effect = [ConnectionRefusedError(), self.status, TimeoutError()]
        self.assertTrue(self.call("screen")["isError"])
        self.assertIsNone(self.session.client)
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
