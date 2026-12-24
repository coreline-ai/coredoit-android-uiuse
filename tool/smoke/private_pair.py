"""Private Tailnet client. Pairing never reads Android credentials over USB."""
import base64
import hashlib
import hmac
import http.client
import re
import secrets
import ssl
import subprocess
import sys
from mcp_smoke import Client
from usb_session import ApprovalFailure

SECURITY = "/usr/bin/security"


class Registration:
    """This Mac's key for one device, in the login keychain. Losing it only brings the number back.

    Python has no public-key signatures in its standard library, so both sides hold one random key
    and prove it with HMAC. The key goes to the keychain tool on stdin: its arguments are visible to
    every program on this Mac. Never put it in an argument, environment variable, log or error."""
    SERVICE = "Coredoit remembered device"

    def __init__(self, device, service=SERVICE):
        # The tailnet node ID, so a device reusing the name never sees this registration.
        self.ready = bool(isinstance(device, str) and re.fullmatch(r"[A-Za-z0-9_-]{1,64}", device)
                          and sys.platform == "darwin")
        self.device, self.service = device, service

    @staticmethod
    def _run(*args, line=None):
        try:
            return subprocess.run([SECURITY, *args], input=line, capture_output=True, text=True, timeout=10)
        except (OSError, ValueError, subprocess.SubprocessError):
            return None

    def load(self):
        """(id, key) or None. A locked or refusing keychain also turns remembering off."""
        if not self.ready:
            return None
        done = self._run("find-generic-password", "-s", self.service, "-a", self.device, "-w")
        if done is None or done.returncode not in (0, 44):  # 44: no such item
            self.ready = False
            return None
        found = re.fullmatch(r"v1[.]([A-Za-z0-9_-]{22})[.]([A-Za-z0-9_-]{43})", done.stdout.strip())
        return (found[1], found[2]) if found else None

    def save(self, ident, key):
        self._run("-i", line=f'add-generic-password -U -s "{self.service}" -a "{self.device}" '
                             f'-w "v1.{ident}.{key}"\n')
        return self.load() == (ident, key)

    @classmethod
    def forget(cls, service=SERVICE):
        """Delete every remembered device on this Mac and count them."""
        for count in range(100):
            done = cls._run("delete-generic-password", "-s", service)
            if done is None or done.returncode not in (0, 44):
                raise ApprovalFailure("interrupted")
            if done.returncode == 44:
                return count
        raise ApprovalFailure("interrupted")


def _b64(data):
    return base64.urlsafe_b64encode(data).decode("ascii").rstrip("=")


def _proof(key, *parts):
    text = "\n".join(("coredoit-trust-v1", *parts)).encode("ascii")
    return _b64(hmac.new(base64.urlsafe_b64decode(key + "="), text, hashlib.sha256).digest())


def _trusted(host, post, ident, key):
    """A new credential, or None when the device wants a number. An old app answers None too."""
    question = post("trust")
    if question is None:
        return None
    if not re.fullmatch(r"[A-Za-z0-9_-]{43}", question):
        raise ApprovalFailure("invalid_response")
    # Tied to the host this TLS connection verified: a device in between cannot pass the answer on.
    nonce = _b64(secrets.token_bytes(32))
    said = (ident, question, nonce, host)
    reply = post("trust", f"{ident}.{nonce}.{_proof(key, 'client', *said)}")
    if reply is None:
        return None
    grant = re.fullmatch(r"([A-Za-z0-9_-]{22}) ([A-Za-z0-9_-]{43})", reply)
    if not grant or not hmac.compare_digest(grant[2], _proof(key, "device", *said, grant[1])):
        raise ApprovalFailure("invalid_response")
    return grant[1]


def pair(client, show_number, registration=None, name=""):
    """Connect with a remembered key when both sides have it, otherwise with an approved number."""
    if not client.host:
        raise ValueError("Tailnet HTTPS required")

    def post(value, trust=None):
        connection = http.client.HTTPSConnection(client.host, 443, timeout=35,
                                                 context=ssl.create_default_context())
        try:
            headers = {"X-Coredoit-Pair": value}
            if trust:
                headers["X-Coredoit-Trust"] = trust
            connection.request("POST", "/pair", b"", headers)
            with connection.getresponse() as response:
                if response.status != 200:
                    if value == "trust" and response.status != 429:
                        return None
                    code = {429: "private_busy", 502: "private_relay"}.get(
                        response.status, "private_challenge" if value == "begin" else "private_grant")
                    raise ApprovalFailure(code)
                return response.read(100).decode("ascii").strip()
        except ApprovalFailure:
            raise
        except ssl.SSLError:
            raise ApprovalFailure("private_tls") from None
        except (OSError, http.client.HTTPException):
            raise ApprovalFailure("private_transport") from None
        except UnicodeError:
            raise ApprovalFailure("invalid_response") from None
        finally:
            connection.close()

    known = registration.load() if registration else None
    token = _trusted(client.host, post, *known) if known else None
    if token is None:
        start = re.fullmatch(r"([A-Za-z0-9_-]{43}) ([0-9]{6})", post("begin"))
        if not start:
            raise ApprovalFailure("invalid_response")
        try:
            show_number(start[2])
        except OSError:
            raise ApprovalFailure("private_notice") from None
        # Only offers. The owner decides in the prompt, where this is off by default.
        join = None
        if registration and registration.ready:
            label = name.encode("utf-8")[:90].decode("utf-8", "ignore") or "Mac"
            join = "join." + _b64(label.encode("utf-8"))
        grant = re.fullmatch(r"([A-Za-z0-9_-]{22})(?: ([A-Za-z0-9_-]{22}) ([A-Za-z0-9_-]{43}))?",
                             post(start[1], join))
        if not grant or (grant[2] and not join):
            raise ApprovalFailure("invalid_response")
        token = grant[1]
        if grant[2] and not registration.save(grant[2], grant[3]):
            print("이 Mac의 키체인에 등록을 저장하지 못했습니다. 이번 연결은 그대로 쓸 수 있습니다. 다 쓴 뒤 기기의 기억한 컴퓨터 목록에서 이 컴퓨터를 지우세요.",
                  file=sys.stderr, flush=True)
    client.headers["Authorization"] = "Bearer " + token


if __name__ == "__main__":
    import argparse
    parser = argparse.ArgumentParser()
    parser.add_argument("--tailnet", required=True)
    args = parser.parse_args()
    client = Client(443, args.tailnet)
    pair(client, lambda number: print("태블릿의 번호와 비교하세요", number, flush=True))
    print("MCP", client.run(), "OK")
