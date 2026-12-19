import json
import unittest
from unittest.mock import Mock, patch
from codex_private import connected
from usb_session import Session, WORKFLOW, VERSIONS


def result(**fields):
    return {"content": [{"type": "text", "text": json.dumps(fields)}]}


class ResumeTests(unittest.TestCase):
    def setUp(self):
        self.client = Mock(headers={"Authorization": "test"})
        self.session = Session(lambda: self.client, connected, private=True,
                               private_scope=(frozenset(WORKFLOW), "control"), workflow=True)
        self.addCleanup(self.session.close)
        self.status = result(package=WORKFLOW[0], canControl=True, canRequestActions=False)
        self.client.request.side_effect = [{"protocolVersion": VERSIONS[0]}, None,
                                           {"tools": self.session.tools}, self.status, TimeoutError()]
        self.assertEqual(self.call("connect"), self.status)
        self.assertTrue(self.call("click")["isError"])
        self.assertEqual(self.client.request.call_count, 5)

    def call(self, action):
        return self.session.call(dict(name="android_" + action, arguments={}), 7)

    def test_recovery_needs_status_then_screen(self):
        self.assertTrue(self.call("screen")["isError"])
        self.assertTrue(self.call("click")["isError"])
        frame = result(package=WORKFLOW[0], snapshotId="fresh")
        self.client.request.side_effect = [self.status, frame]
        self.call("connection_status")
        self.assertTrue(self.call("type")["isError"])
        self.assertEqual(self.call("screen"), frame)
        self.assertIsNone(self.session.recover)
        self.assertEqual(self.client.request.call_count, 7)

    def test_expired(self):
        with patch("usb_session.time.monotonic", return_value=1e14):
            self.assertTrue(self.call("status")["isError"])
        self.assertFalse(self.client.headers)

    def test_changed_target(self):
        self.client.request.side_effect = [result(package=WORKFLOW[1], canControl=True, canRequestActions=False)]
        self.call("connection_status")
        self.assertFalse(self.client.headers)

    def test_second_timeout_closes(self):
        self.client.request.side_effect = TimeoutError()
        self.call("connection_status")
        self.assertFalse(self.client.headers)

    def test_protocol_error_does_not_resume(self):
        self.client.request.side_effect = ValueError("unauthorized")
        self.call("connection_status")
        self.assertIsNone(self.session.recover)
        self.assertFalse(self.client.headers)

    def test_recovery_screen_wrong_target(self):
        self.client.request.side_effect = [self.status, result(package=WORKFLOW[1], snapshotId="bad")]
        self.call("connection_status")
        self.assertTrue(self.call("screen")["isError"])
        self.assertFalse(self.client.headers)

    def test_non_workflow_scope_disallowed(self):
        with self.assertRaises(ValueError):
            Session(Mock(), connected, private=True, private_scope=(frozenset(WORKFLOW[:1]), "control"),
                    workflow=True)
