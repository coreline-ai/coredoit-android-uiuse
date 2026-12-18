"""Expose tool descriptions offline. Only an explicit connection asks for approval."""
import contextlib
import json
from pathlib import Path
import re
import sys

from mcp_smoke import VERSIONS

TOOLS = json.loads(Path(__file__).with_name("android_tools.json").read_text())["tools"]
CONNECT = dict(name="android_connect",
               description="Only on user request: connect to K8. Start a session in Coredoit and approve on the tablet within 30 seconds. Returns android_status.",
               inputSchema={"type": "object", "properties": {}, "additionalProperties": False})


DISCONNECT = dict(CONNECT, name="android_disconnect",
                  description="Close this Codex USB connection. Does not stop the tablet session.")
STATE = dict(CONNECT, name="android_connection_status",
             description="Check USB connection without opening a prompt or reading the screen.")


def state(connected):
    return {"content": [{"type": "text", "text": json.dumps({"connected": connected})}]}


def request_grant(adb):
    response = adb("exec-out", "content", "call", "--uri",
                   "content://com.coredoit.coredoit_android_use.usb",
                   "--method", "approve", timeout=36)
    match = re.fullmatch(r"Result: Bundle\[\{grant=([A-Za-z0-9_-]{22})\}\]", response)
    if not match:
        raise PermissionError("Approval required")
    return match[1]


def failure(text):
    return {"isError": True, "content": [{"type": "text", "text": text}]}


class Session:
    def __init__(self, grant, connect):
        self.grant = grant
        self.connect = connect
        self.stack = contextlib.ExitStack()
        self.client = None

    def close(self):
        self.client = None
        self.stack.close()

    def call(self, params, ident):
        name = params.get("name")
        try:
            if name == DISCONNECT["name"]:
                self.close()
                return state(False)
            if name == STATE["name"] and not self.client:
                return state(False)
            if name == CONNECT["name"] and not self.client:
                token = self.grant()
                client = self.stack.enter_context(self.connect(token))
                init = client.request("initialize", {
                    "protocolVersion": VERSIONS[0], "capabilities": {},
                    "clientInfo": {"name": "Coredoit USB", "version": "1.0"}}, 1)
                version = init["protocolVersion"]
                if version not in VERSIONS:
                    raise ValueError()
                client.headers["MCP-Protocol-Version"] = version
                client.request("notifications/initialized", {})
                self.client = client
            if name in (CONNECT["name"], STATE["name"]):
                if params.get("arguments"):
                    return failure("이 도구는 인자를 받지 않습니다.")
                params = {"name": "android_status", "arguments": {}}
            elif not self.client or name not in {t["name"] for t in TOOLS}:
                return failure("먼저 android_connect로 태블릿 연결을 요청하세요.")
            response = self.client.request("tools/call", params, ident)
            if name in (STATE["name"], CONNECT["name"]) and response.get("isError"):
                self.close()
                return state(False) if name == STATE["name"] else response
            return state(True) if name == STATE["name"] else response
        except Exception:
            self.close()
            if name == STATE["name"]:
                return state(False)
            return failure("연결을 확인하세요. 태블릿에서 Coredoit 세션을 시작하고 연결 요청을 승인하세요. 동작은 자동으로 재시도하지 않습니다.")


def serve_offline(session):
    with contextlib.closing(session):
        for line in sys.stdin:
            msg = json.loads(line)
            if "id" not in msg:
                continue
            reply = dict(jsonrpc="2.0", id=msg["id"])
            method = msg["method"]
            params = msg.get("params", {})
            if method == "initialize":
                version = params.get("protocolVersion")
                reply["result"] = dict(protocolVersion=version if version in VERSIONS else VERSIONS[0],
                                       capabilities={"tools": {"listChanged": False}},
                                       serverInfo={"name": "coredoit-usb", "version": "1.0"})
            elif method == "tools/list":
                reply["result"] = {"tools": [CONNECT, STATE, DISCONNECT] + TOOLS}
            elif method == "tools/call":
                reply["result"] = session.call(params, msg["id"])
            elif method == "ping":
                reply["result"] = {}
            else:
                reply["error"] = {"code": -32601, "message": "Unsupported method"}
            print(json.dumps(reply), flush=True)
