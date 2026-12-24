import contextlib
import io
import json
import unittest
from unittest.mock import Mock, patch

from usb_session import END, IMAGE, LAUNCH_TOOLS, TOOLS, TEXT_TOOLS, VISUAL_TOOLS, VERSIONS, Session, serve_offline


def reply(**fields):
    return {"content": [{"type": "text", "text": json.dumps(fields)}]}


class BatchTest(unittest.TestCase):
    def setUp(self):
        self.client = Mock(headers={})
        self.pair = Mock()
        self.session = Session(self.pair, lambda _: contextlib.nullcontext(self.client),
                               private=True, capabilities=True, batch=True,
                               private_scope=(frozenset(["org.example.reader"]), "read"))
        self.addCleanup(self.session.close)
        self.status = reply(package="org.example.reader", canControl=False, canRequestActions=False,
                            repeatRead=True, taskRemainingMs=500000, batchProtocol=1)
        self.end = reply(outcome="batch_revoked")
        self.init = [{"protocolVersion": VERSIONS[0]}, None, {"tools": TOOLS + [END]}]

    def call(self, name):
        return self.session.call({"name": "android_" + name}, 10)

    def test_launch_only_never_dispatches_screen_or_control(self):
        self.session = Session(self.pair, lambda _: contextlib.nullcontext(self.client),
                               private=True, launch_only=True)
        status = reply(launchOnly=True, launchProtocol=1, batchProtocol=1, canControl=False,
                       canRequestActions=False, canReadScreen=False, canScroll=False,
                       canSwitch=False, canRequestImage=False)
        sequence = self.init[:2] + [{"tools": LAUNCH_TOOLS}, status, self.end]
        self.client.request.side_effect = sequence + sequence
        for _ in range(2):
            self.assertEqual(self.call("connect"), status)
            for name in ("screen", "click", "gesture", "type", "switch_app", "frame"):
                self.assertTrue(self.call(name)["isError"])
            self.assertEqual(self.call("end_batch"), self.end)
        self.assertEqual(self.client.request.call_count, 10)
        self.assertEqual(self.pair.call_count, 2)

    def test_launch_only_rejects_broader_server(self):
        self.session = Session(self.pair, lambda _: contextlib.nullcontext(self.client),
                               private=True, launch_only=True)
        self.client.request.side_effect = self.init[:2] + [{"tools": LAUNCH_TOOLS + [IMAGE]}]
        self.assertTrue(self.call("connect")["isError"])
        self.assertIsNone(self.session.client)
        with self.assertRaises(ValueError):
            Session(self.pair, None, private=False, launch_only=True)

    def test_one_pair_two_checks_no_image_end_at_eof(self):
        self.client.request.side_effect = self.init + [self.status, reply(), reply(), self.end]
        lines = [json.dumps(dict(id=i, method="tools/call", params={"name": "android_" + name}))
                 for i, name in enumerate(("connect", "screen", "frame", "scroll", "screen"))]
        with patch("sys.stdin", lines), patch("sys.stdout", io.StringIO()) as stream:
            serve_offline(self.session)
            replies = [json.loads(line)["result"] for line in stream.getvalue().splitlines()]
            self.assertTrue(all(r["isError"] for r in replies[2:4]))
        self.pair.assert_called_once()
        self.assertEqual([c.args[1]["name"] for c in self.client.request.call_args_list[3:]],
                         ["android_status", "android_screen", "android_screen", "android_end_batch"])
        self.assertIsNone(self.session.client)

    def test_old_server_does_not_claim_device_cleanup(self):
        self.client.request.side_effect = self.init[:2] + [{"tools": TOOLS}, self.status]
        self.assertTrue(self.call("connect")["isError"])
        self.assertIsNone(self.session.client)

    def test_scroll_renewal_can_finish_without_pairing_again(self):
        self.session.private_scope = (self.session.private_scope[0], "scroll")
        status = reply(package="org.example.reader", canControl=False, canRequestActions=False,
                       canScroll=True, repeatRead=True, taskRemainingMs=500000, batchProtocol=1)
        self.client.request.side_effect = self.init + [status]
        self.assertEqual(self.call("connect"), status)
        self.session.next_read = 0
        self.assertTrue(self.call("scroll")["isError"])
        self.assertEqual(self.client.request.call_count, 4)
        responses = iter(self.init + [status, self.end])
        def renewed(method, *args):
            if method == "initialize":
                self.client.headers["Mcp-Session-Id"] = "new"
            return next(responses)
        self.client.request.side_effect = renewed
        self.assertEqual(self.call("disconnect"), self.end)
        self.assertTrue(self.call("connect")["isError"])
        self.pair.assert_called_once()

    def test_exception_in_runner_still_closes_batch(self):
        self.client.request.side_effect = self.init + [self.status, self.end]
        self.call("connect")
        def broken():
            raise ValueError("input failed")
            yield
        with patch("sys.stdin", broken()), self.assertRaises(ValueError):
            serve_offline(self.session)
        self.assertEqual(self.client.request.call_args.args[1]["name"], END["name"])

    def test_a_held_session_or_an_app_behind_is_still_the_approved_connection(self):
        now = json.loads(self.status["content"][0]["text"])
        held = reply(**now, paused=True, appInFront=False)
        refused = dict(reply(errorCode="paused", next="android_screen"), isError=True)
        self.client.request.side_effect = self.init + [held, refused, held, reply(), self.end]
        self.assertEqual(self.call("connect"), held)
        self.assertEqual(self.call("screen"), refused)
        self.assertEqual(self.call("status"), held)
        self.assertEqual(self.call("screen"), reply())
        self.assertEqual(self.call("end_batch"), self.end)
        self.pair.assert_called_once()

    def test_no_retry_after_lost_end_reply(self):
        self.client.request.side_effect = self.init + [self.status, TimeoutError()]
        self.call("connect")
        self.assertTrue(self.call("end_batch")["isError"])
        self.session.finish()
        self.assertEqual(self.client.request.call_count, 5)

    def test_collection_batch_read_scroll_observe_and_finish_without_images(self):
        self.session.private_scope = (self.session.private_scope[0], "collect")
        status = reply(package="org.example.reader", canControl=False, canRequestActions=True,
                       canScroll=True, canRequestImage=False, batchProtocol=1, textProtocol=1)
        self.client.request.side_effect = self.init[:2] + [
            {"tools": TOOLS + TEXT_TOOLS + [END]}, status, reply(), reply(), reply(), self.end]
        self.assertEqual(self.call("connect"), status)
        for name in ("type", "click", "text_copy", "text_select", "screenshot", "frame", "switch_app"):
            self.assertTrue(self.call(name)["isError"])
        for name in ("observe", "collect_text", "collect_next"):
            self.assertEqual(self.call(name), reply())
        self.assertEqual(self.call("end_batch"), self.end)
        self.pair.assert_called_once()

    def test_collection_rejects_image_session(self):
        self.session.private_scope = (self.session.private_scope[0], "collect")
        status = reply(package="org.example.reader", canControl=False, canRequestActions=True,
                       canScroll=True, canRequestImage=True, batchProtocol=1, textProtocol=1)
        self.client.request.side_effect = self.init[:2] + [
            {"tools": TOOLS + TEXT_TOOLS + [END, IMAGE]}, status]
        self.assertTrue(self.call("connect")["isError"])
        self.assertIsNone(self.session.client)

    def test_image_contract_requires_explicit_visual_mode(self):
        status = reply(package="org.example.reader", canControl=False, canRequestActions=True,
                       canScroll=True, canRequestImage=True, visualProtocol=1, batchProtocol=1)
        setup = self.init[:2] + [{"tools": TOOLS + [IMAGE, END] + VISUAL_TOOLS}, status]
        self.client.request.side_effect = setup
        self.assertTrue(self.call("connect")["isError"])
        self.session = Session(self.pair, lambda _: contextlib.nullcontext(self.client),
                               private=True, capabilities=True, batch=True,
                               private_scope=(self.session.private_scope[0], "browse"))
        self.client.request.side_effect = setup + [self.end]
        self.assertEqual(self.call("connect"), status)
        for name in ("switch_app", "type", "text_copy", "screenshot"):
            self.assertTrue(self.call(name)["isError"])
        self.assertEqual(self.call("end_batch"), self.end)
