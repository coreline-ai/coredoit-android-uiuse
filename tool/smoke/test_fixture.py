import json
import unittest
from unittest.mock import patch
from mcp_smoke import Client


class FixtureTest(unittest.TestCase):
    actions = ["long_click", "swipe", "screen", "type", "scroll", "click", "wait", "find",
               "open_app", "home", "back", "status", "list_apps"]

    def setUp(self):
        self.package = "com.coredoit.fixture"
        self.control = True
        self.foreground = self.package
        self.inputs = []
        self.order = False
        self.stage = "search"
        self.counter = 0
        self.scrolls = 0
        self.clicks = 0
        self.interrupt = False
        self.client = Client(8787)
        self.client.request = self.request

    def request(self, method, params, request_id=None):
        if method == "initialize":
            return {"protocolVersion": "2025-11-25"}
        if method == "notifications/initialized":
            return
        if method == "tools/list":
            return {"tools": [{"name": "android_" + a} for a in self.actions]}
        action = params["name"].removeprefix("android_")
        args = params["arguments"]
        data = {"outcome": "sent"}
        app = {"package": self.package, "label": "Example"}
        if action == "status":
            data = dict(app, canControl=self.control)
        elif action == "list_apps":
            data = {"apps": [app]}
        elif action in ("wait", "screen"):
            self.counter += 1
            rows = {
                "search": [("검색어 입력", "type"), ("정렬 전환", "click"),
                           ("역순" if self.order else "기본 순서", "")],
                "results": [("검색 결과", ""), ("", "scroll")],
                "target": [("바다 연구소 · 서울", "click"), ("바다 연구소 · 부산", "click")],
                "detail": [("BUSAN-02", ""), ("다시 검색", "click")],
            }[self.stage]
            self.rows = [{"id": str(i), "text": t, "actions": [a]} for i, (t, a) in enumerate(rows)]
            data = {"nodes": self.rows, "package": self.foreground, "truncated": False,
                    "revision": 1, "snapshotId": str(self.counter)}
        else:
            self.inputs.append(action)
            self.assertEqual(args["snapshotId"], str(self.counter))
            row = self.rows[int(args["nodeId"])]
            self.assertIn(action, row["actions"])
            if action == "type":
                self.assertEqual(args["text"], "바다")
                self.stage = "results"
            elif action == "scroll":
                self.assertEqual(args["direction"], "forward")
                self.scrolls += 1
                self.stage = "target"
                if self.interrupt:
                    data = {"outcome": "unknown"}
            elif row["text"] == "다시 검색":
                self.stage = "search"
            elif row["text"] == "정렬 전환":
                self.order = not self.order
            else:
                self.assertEqual(row["text"], "바다 연구소 · 부산")
                self.clicks += 1
                self.stage = "detail"
        return {"content": [{"type": "text", "text": json.dumps(data)}]}

    @patch("mcp_smoke.time.sleep")
    def test_alternates(self, _):
        self.client.run(True, 10)
        self.assertTrue(self.order)
        self.assertEqual(self.scrolls, 10)
        self.assertEqual(self.clicks, 10)

    @patch("mcp_smoke.time.sleep")
    def test_unknown_not_repeated(self, _):
        self.interrupt = True
        with self.assertRaisesRegex(ValueError, "delivery not confirmed"):
            self.client.run(True)
        self.assertEqual(self.scrolls, 1)
        self.assertEqual(self.clicks, 0)

    def test_other_grant_refused(self):
        self.package = "com.other"
        with self.assertRaisesRegex(ValueError, "Fixture control"):
            self.client.run(True)
        self.assertEqual(self.inputs, [])

    def test_read_only_refused(self):
        self.control = False
        with self.assertRaisesRegex(ValueError, "Fixture control"):
            self.client.run(True)
        self.assertEqual(self.inputs, [])

    @patch("mcp_smoke.time.sleep")
    def test_foreground_changed(self, _):
        self.foreground = "com.other"
        with self.assertRaisesRegex(ValueError, "Unexpected package"):
            self.client.run(True)
        self.assertEqual(self.inputs, [])

    def test_unexpected_tool(self):
        self.actions = self.actions + ["extra"]
        with self.assertRaisesRegex(ValueError, "exactly thirteen"):
            self.client.run(True)
