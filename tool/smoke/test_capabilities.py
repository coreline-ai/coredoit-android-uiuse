import contextlib
import json
import unittest
from unittest.mock import Mock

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

    def test_recovery_never_upgrades_permissions(self):
        self.open(TOOLS)
        self.client.request.side_effect = [TimeoutError(), response(
            package="org.acme.notes", canControl=True, canRequestActions=False)]
        self.assertTrue(self.call("scroll")["isError"])
        self.assertTrue(self.call("screen")["isError"])
        self.assertIsNone(self.session.client)
        self.grant.assert_called_once()
