import contextlib
import io
import json
import unittest
from unittest.mock import Mock
from codex_private import endpoint, connected
from usb_session import Session, serve_offline


class PrivateBridgeTests(unittest.TestCase):
    def setUp(self):
        self.peer = dict(HostName="coredoit-use", DNSName="coredoit-use.example.ts.net.",
                         OS="android", Online=True)
        self.status = dict(BackendState="Running", Self=dict(Online=True),
                           MagicDNSSuffix="example.ts.net", Peer={"1": self.peer})

    def test_private_only_and_cleanup(self):
        client = endpoint(self.status)
        self.assertEqual(client.host, "coredoit-use.example.ts.net")
        self.assertNotIn("Origin", client.headers)
        with connected(client):
            client.headers["Authorization"] = "test"
        self.assertFalse(client.headers)

    def test_no_fallback_or_ambiguous_peer(self):
        for other in (dict(Online=False), dict(OS="windows"), dict(HostName="other"),
                      dict(DNSName="coredoit-use.wrong.ts.net."), dict(DNSName="localhost")):
            with self.assertRaises(RuntimeError):
                endpoint(dict(self.status, Peer={"1": dict(self.peer, **other)}))
        with self.assertRaises(RuntimeError):
            endpoint(dict(self.status, Peer={"1": self.peer, "2": self.peer}))

    def test_private_name_reuse_never_sends_existing_authorization(self):
        from unittest.mock import patch
        from codex_private import pin_peer
        from usb_session import ApprovalFailure
        with self.assertRaises(ApprovalFailure):
            pin_peer(endpoint(self.status))
        self.status["Self"]["ID"] = "mac"
        self.peer["ID"] = "original"
        client = endpoint(self.status)
        pin_peer(client)
        self.peer["ID"] = "new"
        with patch("codex_private.discover",return_value=endpoint(self.status)), \
                patch("http.client.HTTPSConnection") as transport:
            with self.assertRaises(ApprovalFailure):
                client.request("tools/list", {}, 2)
            transport.assert_not_called()

    def test_only_original_offline_peer_can_recover(self):
        from unittest.mock import patch
        from codex_private import pin_peer
        from usb_session import ApprovalFailure
        self.status["Self"]["ID"] = "mac"
        self.peer["ID"] = "original"
        client = endpoint(self.status)
        pin_peer(client)
        self.peer["Online"] = False
        with patch("codex_private.discover", side_effect=lambda: endpoint(self.status)), patch(
                "http.client.HTTPSConnection") as transport:
            with self.assertRaises(ConnectionAbortedError):
                client.request("tools/list", {}, 1)
            self.peer["ID"] = "other"
            with self.assertRaises(ApprovalFailure):
                client.request("tools/list", {}, 2)
            transport.assert_not_called()

    def test_wireless_requires_device_absent_and_inventory_valid(self):
        import plistlib
        from unittest.mock import patch
        from codex_private import require_usb_absent
        from usb_session import ApprovalFailure
        with patch("pathlib.Path.read_text",return_value="test-1234"), patch("subprocess.run") as run:
            run.return_value.stdout = plistlib.dumps([])
            with self.assertRaisesRegex(ApprovalFailure,"usb_unknown"):
                require_usb_absent("device")
            for serial in ["test-1234","different"]:
                root = {"IORegistryEntryChildren":[{"USB Serial Number":serial}]}
                run.return_value.stdout = plistlib.dumps(root if serial == "test-1234" else [root])
                if serial == "different":
                    require_usb_absent("device")
                else:
                    with self.assertRaisesRegex(ApprovalFailure,"usb_present") as caught:
                        require_usb_absent("device")
                    self.assertNotIn(serial,str(caught.exception))

    def test_listing_does_not_connect(self):
        from unittest.mock import patch
        grant = Mock()
        req = json.dumps(dict(method="tools/list", id=1)) + "\n"
        with patch("sys.stdin", io.StringIO(req)), contextlib.redirect_stdout(io.StringIO()) as output:
            serve_offline(Session(grant, connected, private=True))
        tools = json.loads(output.getvalue())["result"]["tools"]
        self.assertIn("Tailnet", tools[0]["description"])
        self.assertEqual(len(tools), 16)
        grant.assert_not_called()

    def test_private_scope_rejects_mismatch_and_drops_headers(self):
        from usb_session import TOOLS, VERSIONS
        for package, control, actions in (("other.app", True, False), ("test.calc", False, False),
                                          ("test.calc", True, True)):
            client = Mock(headers={"Authorization": "test"})
            data = dict(package=package, canControl=control, canRequestActions=actions)
            client.request.side_effect = [{"protocolVersion": VERSIONS[0]}, None, {"tools": TOOLS},
                                          {"content": [{"text": json.dumps(data)}]}]
            session = Session(lambda: client, connected, private=True,
                              private_scope=(frozenset(["test.calc"]), "control"))
            self.assertTrue(session.call({"name": "android_connect"}, 3)["isError"])
            self.assertIsNone(session.client)
            self.assertFalse(client.headers)
            self.assertTrue(session.call({"name": "android_screen"}, 4)["isError"])
            self.assertEqual(client.request.call_count, 4)

    def test_scoped_private_read_revocation(self):
        from usb_session import TOOLS, VERSIONS
        client = Mock(headers={"Authorization": "test"})
        data = dict(package="test.calc", canControl=False, canRequestActions=False)
        response = {"content": [{"text": json.dumps(data)}]}
        client.request.side_effect = [{"protocolVersion": VERSIONS[0]}, None, {"tools": TOOLS},
                                      response, {"isError": True}]
        session = Session(lambda: client, connected, private=True,
                          private_scope=(frozenset(["test.calc"]), "read"))
        self.assertEqual(session.call({"name": "android_connect"}, 3), response)
        result = session.call({"name": "android_connection_status"}, 4)
        self.assertFalse(json.loads(result["content"][0]["text"])["connected"])
        self.assertFalse(client.headers)

    def test_pair_errors_are_distinct_and_do_not_expose_data_or_retry(self):
        from private_pair import pair
        from usb_session import ApprovalFailure
        from unittest.mock import MagicMock, patch
        for statuses, code in [([403], "private_challenge"), ([429], "private_busy"),
                               ([200, 403], "private_grant"), ([200, 502], "private_relay")]:
            with patch("private_pair.http.client.HTTPSConnection") as factory:
                replies = []
                for status in statuses:
                    reply = MagicMock()
                    reply.__enter__.return_value = reply
                    reply.status = status
                    reply.read.return_value = b"x" * 43 + b" 123456"
                    replies.append(reply)
                factory.return_value.getresponse.side_effect = replies
                client = endpoint(self.status)
                with self.assertRaises(ApprovalFailure) as caught:
                    pair(client, Mock())
                self.assertIn(code, str(caught.exception))
                self.assertNotIn("123456", str(caught.exception))
                self.assertNotIn("Authorization", client.headers)
                self.assertEqual(factory.return_value.request.call_count, len(statuses))

    def test_probe_never_pairs_or_sends_credentials(self):
        from codex_private import probe
        from unittest.mock import patch
        with patch("codex_private.discover", return_value=endpoint(self.status)), \
                patch("codex_private.http.client.HTTPSConnection") as factory, \
                patch("codex_private.pair") as pairing:
            conn = factory.return_value
            response = conn.getresponse.return_value.__enter__.return_value
            for status in (401, 200, 403):
                response.status = status
                self.assertEqual(probe(), {"https": True, "anonymous_status": status,
                                           "approval_requested": False})
                conn.request.assert_called_with("POST", "/mcp", b"{}", {"Content-Type": "application/json"})
            pairing.assert_not_called()
            self.assertEqual(conn.close.call_count, 3)
