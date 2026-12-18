import io
import json
import unittest
from unittest.mock import patch

from mcp_smoke import Client, VERSIONS


class Response(io.BytesIO):
    def __init__(self, body=b"", status=200, **headers):
        super().__init__(body)
        self.status = status
        self.getheader = headers.get


def rpc(index, result, sse=False, **headers):
    data = json.dumps({"jsonrpc": "2.0", "id": index, "result": result}).encode()
    if sse:
        headers["Content-Type"] = "text/event-stream; charset=UTF-8"
        data = b': keepalive\r\n\r\ndata: {"method":"notice"}\n\ndata: ' + data + b'\r\n\r\n'
    else:
        headers["Content-Type"] = "application/json"
    return Response(data, **headers)


class SmokeTest(unittest.TestCase):
    def test_rejects_untrusted_addresses_before_connect(self):
        for url in ("http://phone.tail.ts.net/mcp", "https://phone.tail.ts.net/mcp?token=abc",
                    "https://phone.tail.ts.net.attacker.org/mcp", "https://a@phone.tail.ts.net/mcp",
                    "https://phone.tail.ts.net:444/mcp", "https://phone.tail.ts.net/"):
            with self.assertRaises(ValueError):
                Client(8787, url)

    def test_private_https_never_redirects_or_forwards_origin(self):
        client = Client(8787, "https://phone.tail.ts.net/mcp")
        with patch("http.client.HTTPSConnection") as connect:
            conn = connect.return_value
            conn.getresponse.return_value = Response(status=302, Location="https://example.org")
            with self.assertRaises(ValueError):
                client.request("initialize", {}, 1)
            self.assertEqual(connect.call_args.args, ("phone.tail.ts.net", 443))
            self.assertTrue(connect.call_args.kwargs["context"].check_hostname)
            self.assertNotIn("Origin", conn.request.call_args.args[3])
            self.assertEqual(conn.request.call_count, 1)

    def exercise(self, version=VERSIONS[0], session=True, sse=False, data=None, skipped=False, extra=False):
        if data is None:
            data = {"snapshotId": "1", "nodes": [], "package": "com.selected", "truncated": False}
        actions = ["long_click", "swipe", "screen", "click", "type", "scroll", "wait", "find", "status",
                   "list_apps", "home", "back", "open_app"]
        app = {"package": "com.selected", "label": "Example"}
        status = dict(app, canControl=False)
        apps = {"apps": [app, app] if extra else [app]}
        headers = {"Mcp-Session-Id": "example"} if session else {}
        with patch("http.client.HTTPConnection") as connect:
            connection = connect.return_value
            calls = []

            def capture(verb, path, body, headers):
                self.assertEqual((verb, path), ("POST", "/mcp"))
                calls.append((json.loads(body), headers.copy()))

            connection.request.side_effect = capture
            connection.getresponse.side_effect = [
                rpc(1, {"protocolVersion": version}, sse, **headers),
                Response(status=202),
                rpc(2, {"tools": [{"name": "android_" + a} for a in actions]}, sse),
                rpc(3, {"content": [{"type": "text", "text": json.dumps(status)}]}, sse),
                rpc(4, {"content": [{"type": "text", "text": json.dumps(apps)}]}, sse),
                rpc(5, {"content": [{"type": "text", "text": json.dumps(data)}]}, sse),
            ]
            client = Client(9000)
            self.assertEqual(client.run(), version)
            self.assertEqual(client.screen_skipped, skipped)
            self.assertEqual(calls[-1][0]["params"], {"name": "android_screen", "arguments": {}})
            connect.assert_called_with("127.0.0.1", 9000, timeout=10)
            self.assertEqual([p["method"] for p, _ in calls], [
                "initialize", "notifications/initialized", "tools/list", "tools/call", "tools/call", "tools/call"
            ])
            self.assertEqual([p["params"]["name"] for p, _ in calls[3:]],
                             ["android_status", "android_list_apps", "android_screen"])
            self.assertNotIn("id", calls[1][0])
            self.assertEqual(calls[0][0]["params"]["protocolVersion"], VERSIONS[0])
            for _, h in calls[1:]:
                self.assertEqual(h.get("Mcp-Session-Id"), headers.get("Mcp-Session-Id"))
                self.assertEqual(h["MCP-Protocol-Version"], version)

    def test_json(self):
        self.exercise()

    def test_sessionless_sse(self):
        self.exercise(session=False, sse=True, version=VERSIONS[-1])

    def test_sse_session(self):
        self.exercise(sse=True, version=VERSIONS[1])

    def test_unsupported_version(self):
        with self.assertRaisesRegex(ValueError, "Unsupported"):
            self.exercise(version="invalid")

    def test_bad_result(self):
        with self.assertRaisesRegex(ValueError, "Unexpected package"):
            self.exercise(data={"package": "com.other"})

    def test_multiple_authorized_apps_rejected(self):
        with self.assertRaisesRegex(ValueError, "only the selected app"):
            self.exercise(extra=True)

    def test_non_foreground_read_is_skipped(self):
        self.exercise(data={"errorCode": "wrong_target"}, skipped=True)

    def test_authorization_failure_not_skipped(self):
        with self.assertRaisesRegex(ValueError, "unauthorized"):
            self.exercise(data={"errorCode": "unauthorized"})


if __name__ == "__main__":
    unittest.main()
