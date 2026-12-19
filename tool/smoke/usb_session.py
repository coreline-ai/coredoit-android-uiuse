"""Expose tool descriptions offline. Only an explicit connection asks for approval."""
import contextlib
import time
import http.client
import json
from pathlib import Path
import re
import subprocess
import sys

from mcp_smoke import VERSIONS

TOOLS = json.loads(Path(__file__).with_name("android_tools.json").read_text())["tools"]
WORKFLOW = ("com.google.android.apps.nbu.files", "com.google.android.calendar",
            "com.google.android.calculator", "com.google.android.deskclock")
SWITCH = dict(next(t for t in TOOLS if t["name"] == "android_open_app"),
              name="android_switch_app", description="Only switch to packages listed with canSwitch by the device. Read a fresh screen.")
IMAGE = dict(next(t for t in TOOLS if t["name"] == "android_back"),
             name="android_screenshot", description="Optional JPEG. Use the latest snapshotId; on pending_approval poll with the same id after 2s. Read a new screen before acting.")

CONNECT = dict(name="android_connect",
               description="Only on user request: connect to an existing approved tablet session. Approve on the tablet before its deadline. Returns android_status.",
               inputSchema={"type": "object", "properties": {}, "additionalProperties": False})


DISCONNECT = dict(CONNECT, name="android_disconnect",
                  description="Close this Codex USB connection. Does not stop the tablet session.")
STATE = dict(CONNECT, name="android_connection_status",
             description="Check USB connection without opening a prompt or reading the screen.")
P11_CONNECT = dict(CONNECT,
    description="Only on explicit user request. Set fixtureScope to prepare just Coredoit Fixture, then approve on P11. Omit to connect an already prepared session.",
    inputSchema={"type": "object", "properties": {
        "fixtureScope": {"type": "string", "enum": ["read", "control"]}}, "additionalProperties": False})


def state(connected):
    return {"content": [{"type": "text", "text": json.dumps({"connected": connected})}]}


APPROVAL_FAILURES = {
    "private_peer": "Mac에서 같은 사설망의 Coredoit Android 기기 한 대를 확인하지 못했습니다.",
    "private_tls": "사설망 HTTPS 인증서 또는 TLS 연결을 확인하지 못했습니다.",
    "private_transport": "사설망 페어링 서버의 응답을 받지 못했습니다.",
    "private_busy": "다른 페어링이 진행 중이거나 요청 간격이 너무 짧습니다.",
    "private_challenge": "사설망 번호 발급에 실패했습니다.",
    "private_grant": "번호 발급 후 기기 승인이 성립하지 않았습니다. 거절·만료·전경 이탈은 구분할 수 없습니다.",
    "private_relay": "기기 내 페어링 중계에 실패했습니다.",
    "private_notice": "Mac 번호 비교 패널을 실행하지 못했습니다.",
    "no_foreground": "관리 앱이 전면에 없습니다.",
    "no_focus": "관리 앱 또는 승인창에 포커스가 없습니다.",
    "accessibility": "접근성 서비스가 연결되지 않았습니다.",
    "locked": "화면이 꺼졌거나 잠겨 있습니다.",
    "no_session": "세션 또는 일회성 준비 요청이 없습니다.",
    "session_active": "기존 기기 세션이 있어 새 세션을 시작하지 않습니다.",
    "busy": "다른 승인이 진행 중입니다.",
    "public_mode": "외부 공개 세션에서는 USB 승인을 사용할 수 없습니다.",
    "preparation_invalid": "준비가 만료됐거나 세션이 변경됐습니다.",
    "display_failed": "승인창을 열지 못했습니다.",
    "display_timeout": "승인창 표시 전에 시간이 만료됐습니다.",
    "focus_timeout": "승인창이 포커스를 얻지 못했습니다.",
    "approval_timeout": "승인창 포커스 확인 후 승인 없이 시간이 만료됐습니다.",
    "declined": "기기에서 거절했습니다.",
    "dismissed": "승인창이 닫혔습니다.",
    "foreground_lost": "승인 중 관리 앱이 전면에서 벗어났습니다.",
    "start_timeout": "승인 후 세션 시작 시간이 만료됐습니다.",
    "start_failed": "승인 후 세션 시작에 실패했습니다.",
    "session_changed": "승인 중 세션 또는 권한이 변경됐습니다.",
    "interrupted": "승인 처리가 중단됐습니다.",
    "transport_timeout": "ADB 승인 응답 대기가 만료됐습니다. 승인 여부는 미확인입니다.",
    "invalid_response": "승인 응답을 확인할 수 없습니다.",
}


class ApprovalFailure(PermissionError):
    def __init__(self, code):
        code = code if code in APPROVAL_FAILURES else "invalid_response"
        super().__init__(f"[{code}] {APPROVAL_FAILURES[code]}")


def request_grant(adb, *, p11=False):
    # P11: 45s for the user's choice + 4s for session creation, within the 60s MCP limit.
    options = ("--arg", "p11_window_45") if p11 else ()
    try:
        response = adb("exec-out", "content", "call", "--uri",
                       "content://com.coredoit.coredoit_android_use.usb",
                       "--method", "approve", *options, timeout=52 if p11 else 36)
    except subprocess.TimeoutExpired:
        raise ApprovalFailure("transport_timeout") from None
    match = re.fullmatch(r"Result: Bundle\[\{grant=([A-Za-z0-9_-]{22})\}\]", response)
    if not match:
        reason = re.fullmatch(r"Result: Bundle\[\{state=([a-z_]+)\}\]", response)
        raise ApprovalFailure(reason[1] if reason else "invalid_response")
    return match[1]


def failure(text):
    return {"isError": True, "content": [{"type": "text", "text": text}]}


class Session:
    def __init__(self, grant, connect, fixture_grant=None, *, private=False, private_scope=None, workflow=False, capabilities=False):
        if private_scope is not None and (
                not private or not isinstance(private_scope, tuple) or len(private_scope) != 2
                or not isinstance(private_scope[0], frozenset) or not private_scope[0]
                or private_scope[1] not in ("read", "control", "browse")):
            raise ValueError("Invalid private scope")
        if workflow and private_scope != (frozenset(WORKFLOW), "control"):
            raise ValueError("Workflow requires exact private scope")
        self.tools = TOOLS + [SWITCH] if workflow else TOOLS
        # Offline clients cache tool lists. Advertise known extensions; dispatch only
        # those actually negotiated. Never pass through arbitrary server tool names.
        self.optional = [IMAGE, SWITCH] if capabilities and not workflow else []
        self.resume_reads = bool(capabilities and private)
        self.enabled = set()
        self.bound_status = None
        self.workflow = workflow
        self.private_scope = private_scope
        self.private = private
        self.grant = grant
        self.fixture_grant = fixture_grant
        self.connect = connect
        self.stack = contextlib.ExitStack()
        self.client = None
        self.recover = None
        self.pinned = None

    def close(self):
        self.client = None
        self.recover = None
        self.pinned = None
        self.enabled.clear()
        self.bound_status = None
        self.stack.close()

    def call(self, params, ident):
        if not isinstance(params, dict) or not isinstance(params.get("name"), str):
            return failure("잘못된 도구 요청입니다.")
        name = params["name"]
        args = params.get("arguments", {})
        scope = None
        if name in (CONNECT["name"], STATE["name"], DISCONNECT["name"]) and args != {}:
            if (name != CONNECT["name"] or self.fixture_grant is None or not isinstance(args, dict)
                    or set(args) != {"fixtureScope"} or args["fixtureScope"] not in ("read", "control")):
                return failure("잘못된 연결 인자입니다.")
            if self.client:
                return failure("기존 연결은 교체하거나 권한을 변경하지 않습니다.")
            scope = args["fixtureScope"]
        stage = "MCP 요청"
        try:
            if name == DISCONNECT["name"]:
                self.close()
                return state(False)
            if name == STATE["name"] and not self.client:
                return state(False)
            if name == CONNECT["name"] and not self.client:
                stage = "Tailnet 기기 확인 및 번호 승인" if self.private else "USB 기기 확인 및 태블릿 승인"
                token = self.grant() if scope is None else self.fixture_grant(scope)
                stage = "승인 후 기기 재확인"
                client = self.stack.enter_context(self.connect(token))
                stage = "MCP 초기화"
                init = client.request("initialize", {
                    "protocolVersion": VERSIONS[0], "capabilities": {},
                    "clientInfo": {"name": "Coredoit Private" if self.private else "Coredoit USB", "version": "1.0"}}, 1)
                version = init["protocolVersion"]
                if version not in VERSIONS:
                    raise ValueError()
                client.headers["MCP-Protocol-Version"] = version
                client.request("notifications/initialized", {})
                stage = "도구 계약 확인"
                listed = client.request("tools/list", {}, 2)
                remote = listed["tools"]
                schemas = {t["name"]: t["inputSchema"] for t in remote}
                required = {t["name"]: t["inputSchema"] for t in self.tools}
                extra = {t["name"]: t["inputSchema"] for t in self.optional
                         if t["name"] in schemas and scope is None}
                if (listed.get("nextCursor") or len(remote) != len(schemas) or
                        schemas != {**required, **extra}):
                    self.close()
                    return failure("요청한 도구 규격이 다릅니다. 일반 세션으로 다시 연결하세요.")
                self.enabled = set(schemas)
                self.client = client
            if name in (CONNECT["name"], STATE["name"]):
                params = {"name": "android_status", "arguments": {}}
            elif self.client and name not in self.enabled:
                return failure("이 연결에서 허용되지 않은 도구입니다. android_status에서 지원 범위를 확인하세요.")
            elif not self.client:
                return failure("먼저 android_connect로 태블릿 연결을 요청하세요.")
            if self.recover:
                until, phase = self.recover
                if time.monotonic() >= until:
                    self.close()
                    return failure("복구 시간 만료. 새 연결 승인이 필요합니다.")
                # Only a caller requesting a new screen can complete recovery.
                # No pairing, cached response or blind retry of the interrupted command.
                if self.resume_reads and phase == "status" and name == "android_screen" and args == {}:
                    check = self.call(dict(name="android_status", arguments={}), ident)
                    if check.get("isError") or not self.client or not self.recover:
                        return failure("세션 확인 실패. 중단된 작업은 재전송하지 않았습니다.")
                    phase = self.recover[1]
                if params["name"] != "android_status" and not (
                        phase == "screen" and name == "android_screen" and args == {}):
                    return failure("동작 재전송 금지. android_connection_status 확인 후 android_screen을 요청하세요.")
            if name == "android_switch_app" and (
                    not isinstance(args, dict) or not isinstance(args.get("package"), str)
                    or (self.workflow and args["package"] not in WORKFLOW)
                    or (self.private_scope and args["package"] not in self.private_scope[0])):
                return failure("전환 범위 밖의 앱입니다.")
            stage = "MCP 도구 호출"
            response = self.client.request("tools/call", params, ident)
            if name == "android_switch_app" and not response.get("isError"):
                self.pinned = args["package"]
            if self.resume_reads and params["name"] == "android_status":
                status = json.loads(response["content"][0]["text"]) if not response.get("isError") else {}
                mode = tuple(status.get(k, False) for k in (
                    "canControl", "canRequestActions", "canScroll", "canSwitch", "canRequestImage"))
                package = status.get("package")
                if (not isinstance(package, str) or not package or any(type(v) is not bool for v in mode)
                        or not {"canControl", "canRequestActions"} <= status.keys()
                        or (self.bound_status is not None and (self.bound_status != mode or self.pinned != package))):
                    self.close()
                    return state(False) if name == STATE["name"] else failure("기기 앱 또는 권한이 달라 연결을 종료했습니다.")
                self.pinned, self.bound_status = package, mode
                if self.recover:
                    self.recover = (self.recover[0], "screen")
            if self.private_scope and params["name"] == "android_status":
                stage = "사설망 대상 앱 및 권한 검사"
                packages, mode = self.private_scope
                status = json.loads(response["content"][0]["text"]) if not response.get("isError") else {}
                if (status.get("package") not in packages or
                        (self.recover and status.get("package") != self.pinned) or
                        status.get("canControl") is not (mode == "control") or
                        status.get("canRequestActions") is not (mode == "browse") or
                        (mode == "browse" and status.get("canScroll") is not True)):
                    self.close()
                    return state(False) if name == STATE["name"] else failure(
                        "지정 앱 또는 권한이 일치하지 않아 사설망 연결을 닫았습니다.")
                self.pinned = status["package"]
                if self.recover:
                    self.recover = (self.recover[0], "screen")
            if self.recover and name == "android_screen" and not response.get("isError"):
                frame = json.loads(response["content"][0]["text"])
                if frame.get("package") != self.pinned or not frame.get("snapshotId"):
                    self.close()
                    return failure("복구 대상 불일치")
                self.recover = None
            if name in (STATE["name"], CONNECT["name"]) and response.get("isError"):
                self.close()
                return state(False) if name == STATE["name"] else response
            if scope is not None:
                stage = "Fixture 승인 범위 검사"
                status = json.loads(response["content"][0]["text"])
                if (status.get("package") != "com.coredoit.fixture" or
                        status.get("canControl") is not (scope == "control") or
                        status.get("canRequestActions") is not False):
                    self.close()
                    return failure("요청한 Fixture 또는 권한과 다릅니다. 브리지를 닫았습니다.")
            return state(True) if name == STATE["name"] else response
        except ApprovalFailure as failure_reason:
            self.close()
            return failure(str(failure_reason))
        except (TimeoutError, ConnectionResetError, http.client.RemoteDisconnected):
            # Only a previously authenticated scoped session can resume. Never replay any RPC.
            if ((self.private_scope or self.resume_reads) and self.pinned and self.client and not self.recover
                    and stage == "MCP 도구 호출" and name not in (CONNECT["name"], STATE["name"])):
                self.recover = (time.monotonic() + 60, "status")
                if self.resume_reads:
                    return failure("일시 단절 · 결과 미확인. 재전송 금지. 60초 내 android_screen으로 권한과 새 화면을 확인하세요.")
                return failure("일시 단절 · 결과 미확인. 재전송하지 말고 60초 내 android_connection_status → android_screen.")
            self.close()
            return state(False) if name == STATE["name"] else failure("통신 중단. 재전송하지 않습니다.")
        except Exception:
            self.close()
            if name == STATE["name"]:
                return state(False)
            return failure(f"{stage} 실패. 태블릿의 세션과 기기 승인을 확인하세요. 동작은 자동으로 재시도하지 않습니다.")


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
                                       serverInfo={"name": "coredoit-private" if session.private else "coredoit-usb", "version": "1.0"})
            elif method == "tools/list":
                entry = P11_CONNECT if session.fixture_grant is not None else CONNECT
                management = [entry, STATE, DISCONNECT]
                if session.private:
                    management = [dict(t, description=desc) for t, desc in zip(management, [
                        "Only on user request: pair over private Tailnet HTTPS. Compare numbers on both devices.",
                        "Check private connection without opening a prompt.",
                        "Drop private credentials. Does not stop the device session."])]
                reply["result"] = {"tools": management + session.tools + session.optional}
            elif method == "tools/call":
                reply["result"] = session.call(params, msg["id"])
            elif method == "ping":
                reply["result"] = {}
            else:
                reply["error"] = {"code": -32601, "message": "Unsupported method"}
            print(json.dumps(reply), flush=True)
