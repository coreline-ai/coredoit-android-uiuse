import base64
import contextlib
import hashlib
import hmac
import io
import os
import secrets
import subprocess
import sys
import unittest
from unittest.mock import Mock, patch

import private_pair
from mcp_smoke import Client
from private_pair import Registration, pair
from usb_session import ApprovalFailure

HOST = "coredoit-use.example.ts.net"


def text(size):
    return base64.urlsafe_b64encode(secrets.token_bytes(size)).decode().rstrip("=")


class Device:
    """The app's side of POST /pair with the same refusals: a status and an empty body."""

    def __init__(self, host=HOST, old=False, remember=True):
        self.host, self.old, self.remember = host, old, remember
        self.known, self.requests, self.tokens = {}, [], []
        self.question = self.handle = None
        self.session, self.forge, self.busy = True, None, False

    def answer(self, value, trust):
        self.requests.append((value, trust))
        if value == "begin":
            self.handle = text(32)
            return 200, f"{self.handle} 123456\n"
        if value == "trust" and not self.old:
            if self.busy:
                return 429, ""
            if not self.session:
                return 403, ""
            if trust is None:
                self.question = text(32)
                return 200, self.question
            question, self.question = self.question, None
            ident, nonce, proof = trust.split(".")
            key = self.known.get(ident)
            if key is None or question is None or not hmac.compare_digest(
                    proof, self.sign(key, "client", ident, question, nonce)):
                return 403, ""
            token = self.token()
            return 200, token + " " + self.sign(self.forge or key, "device", ident, question, nonce, token)
        if value != self.handle:
            return 403, ""
        self.handle = None
        if self.old or trust is None or not self.remember:
            return 200, self.token()
        ident, key = text(16), text(32)
        self.known = {ident: key}
        return 200, f"{self.token()} {ident} {key}"

    def token(self):
        self.tokens.append(text(16))
        return self.tokens[-1]

    def sign(self, key, role, ident, question, nonce, *more):
        said = "\n".join(["coredoit-trust-v1", role, ident, question, nonce, self.host, *more])
        raw = hmac.new(base64.urlsafe_b64decode(key + "="), said.encode(), hashlib.sha256).digest()
        return base64.urlsafe_b64encode(raw).decode().rstrip("=")

    def connection(self, *_, **__):
        reply = {}

        def request(method, path, body, headers):
            assert (method, path, body) == ("POST", "/pair", b"")
            reply["status"], reply["body"] = self.answer(headers["X-Coredoit-Pair"], headers.get("X-Coredoit-Trust"))

        response = Mock(read=lambda limit: reply["body"].encode()[:limit])
        conn = Mock(request=request)
        conn.getresponse.side_effect = lambda: contextlib.nullcontext(Mock(status=reply["status"], read=response.read))
        return conn


class Memory:
    """A keychain that works, or is locked."""

    def __init__(self, ready=True):
        self.ready, self.item = ready, None

    def load(self):
        return self.item

    def save(self, *item):
        self.item = item
        return True


class TrustedPairTests(unittest.TestCase):
    def connect(self, device, registration=None):
        client = Client(443, f"https://{HOST}/mcp")
        numbers = Mock()
        with patch("private_pair.http.client.HTTPSConnection", device.connection):
            try:
                pair(client, numbers, registration, "Office Mac")
            except ApprovalFailure:
                self.assertNotIn("Authorization", client.headers)
                raise
        self.assertEqual(client.headers["Authorization"], "Bearer " + device.tokens[-1])
        return numbers.call_count

    def test_remembered_computer_needs_no_number_and_gets_a_new_credential_each_time(self):
        device, memory = Device(), Memory()
        self.assertEqual(self.connect(device, memory), 1)
        self.assertEqual([self.connect(device, memory) for _ in range(3)], [0, 0, 0])
        self.assertEqual(len(set(device.tokens)), 4)
        answers = [trust for value, trust in device.requests if value == "trust" and trust]
        self.assertEqual(len(set(answers)), 3)
        self.assertFalse(any(memory.item[1] in str(sent) for sent in device.requests))

    def test_nothing_is_remembered_unless_the_owner_chose_it(self):
        device, memory = Device(remember=False), Memory()
        self.assertEqual([self.connect(device, memory) for _ in range(2)], [1, 1])
        self.assertIsNone(memory.item)
        self.assertNotIn("trust", [value for value, _ in device.requests])

    def test_every_refusal_goes_back_to_a_number(self):
        device, memory = Device(), Memory()
        self.connect(device, memory)
        old_key = memory.item
        device.known = {}
        self.assertEqual(self.connect(device, memory), 1)
        self.assertNotEqual(memory.item, old_key)
        device.session = False
        self.assertEqual(self.connect(device, memory), 1)

    def test_old_app_and_old_bridge_keep_the_number(self):
        memory = Memory()
        memory.item = (text(16), text(32))
        self.assertEqual(self.connect(Device(old=True), memory), 1)
        device = Device()
        self.assertEqual(self.connect(device), 1)
        self.assertEqual([trust for _, trust in device.requests], [None, None])
        self.assertEqual(self.connect(device, Memory(ready=False)), 1)
        self.assertEqual({trust for _, trust in device.requests}, {None})

    def test_a_device_without_the_key_is_not_used(self):
        device, memory = Device(), Memory()
        self.connect(device, memory)
        device.forge = text(32)
        with self.assertRaises(ApprovalFailure) as caught:
            self.connect(device, memory)
        self.assertIn("invalid_response", str(caught.exception))
        self.assertFalse(any(part in str(caught.exception) for part in memory.item))

    def test_answer_passed_on_to_another_device_is_refused(self):
        # A device in between shows its own host name in the TLS certificate this Mac checked.
        device, memory = Device(), Memory()
        self.connect(device, memory)
        device.host = "coredoit-use-1.example.ts.net"
        self.assertEqual(self.connect(device, memory), 1)

    def test_busy_is_not_a_reason_to_ask_the_owner(self):
        device, memory = Device(), Memory()
        self.connect(device, memory)
        device.busy = True
        with self.assertRaisesRegex(ApprovalFailure, "private_busy"):
            self.connect(device, memory)
        self.assertEqual([value for value, _ in device.requests].count("begin"), 1)

    def test_unrequested_or_malformed_registration_is_refused(self):
        for reply in (f"{text(16)} {text(16)} {text(32)}", f"{text(16)} {text(16)}", "x" * 23):
            device = Device()
            answer = device.answer
            device.answer = lambda value, trust: (200, reply) if value not in ("begin", "trust") else answer(value, trust)
            with self.assertRaises(ApprovalFailure):
                self.connect(device)

    def test_failed_save_keeps_the_connection_and_hides_the_key(self):
        device, memory = Device(), Memory()
        memory.save = lambda *item: False
        with contextlib.redirect_stderr(io.StringIO()) as shown:
            self.assertEqual(self.connect(device, memory), 1)
        (ident, key), = device.known.items()
        self.assertIn("기억한 컴퓨터", shown.getvalue())
        self.assertFalse(ident in shown.getvalue() or key in shown.getvalue())


class RegistrationTests(unittest.TestCase):
    def test_key_only_travels_on_standard_input(self):
        ident, key, calls = text(16), text(32), []

        def run(args, **options):
            calls.append((args, options))
            return Mock(returncode=0, stdout=f"v1.{ident}.{key}\n")
        with patch("private_pair.subprocess.run", run), patch("private_pair.sys.platform", "darwin"):
            self.assertTrue(Registration("node1").save(ident, key))
        self.assertIn(key, calls[0][1]["input"])
        for args, options in calls:
            self.assertFalse(any(key in arg for arg in args))
            self.assertNotIn("env", options)
        self.assertFalse(any(key in value for value in os.environ.values()))

    def test_unusable_device_or_keychain_turns_remembering_off(self):
        with patch("private_pair.subprocess.run") as run, patch("private_pair.sys.platform", "darwin"):
            for device in (None, "", 'a" -A "b', "a\nb", "x" * 65):
                item = Registration(device)
                self.assertIsNone(item.load())
                self.assertFalse(item.ready)
            run.assert_not_called()
            for fault in (OSError(), subprocess.TimeoutExpired("security", 10)):
                run.side_effect = fault
                item = Registration("node1")
                self.assertIsNone(item.load())
                self.assertFalse(item.ready)
            run.side_effect = None
            run.return_value = Mock(returncode=36, stdout="")  # keychain locked
            item = Registration("node1")
            self.assertIsNone(item.load())
            self.assertFalse(item.ready)
            with self.assertRaises(ApprovalFailure):
                Registration.forget()

    @unittest.skipUnless(sys.platform == "darwin" and os.path.exists(private_pair.SECURITY), "macOS keychain")
    def test_real_keychain_with_a_temporary_item(self):
        service = "coredoit-test-" + secrets.token_hex(8)
        self.addCleanup(Registration.forget, service)
        one, two = Registration("node1", service), Registration("node2", service)
        if one.load() is None and not one.ready:
            self.skipTest("login keychain unavailable")
        first, second = (text(16), text(32)), (text(16), text(32))
        self.assertTrue(one.save(*first))
        self.assertIsNone(two.load())  # the same host name on another device has no key
        self.assertTrue(two.ready)
        self.assertTrue(one.save(*second))
        self.assertEqual(Registration("node1", service).load(), second)
        self.assertTrue(two.save(*first))
        self.assertEqual(Registration.forget(service), 2)
        self.assertIsNone(one.load())
        self.assertEqual(Registration.forget(service), 0)


if __name__ == "__main__":
    unittest.main()
