"""Expose tool descriptions offline. Only an explicit connection asks for approval."""
import collections
import contextlib
import threading
import time
import socket
import json
from pathlib import Path
import queue
import re
import subprocess
import sys

from mcp_smoke import NotSent, READ_NAMES, VERSIONS, device_clock

TOOLS = json.loads(Path(__file__).with_name("android_tools.json").read_text())["tools"]
READ_ONLY = {"annotations": {"readOnlyHint": True}}  # the app is not touched; the device may still ask first
END = dict({k: v for k, v in next(t for t in TOOLS if t["name"] == "android_status").items() if k != "annotations"},
           name="android_end_batch",
           description="End the WHOLE private batch only after the last check. Revoke standby, session and projection.")
LAUNCH_TOOLS = [
    dict(END, **READ_ONLY, name="android_status", description="Check launch-only permission and remaining time."),
    dict(END, **READ_ONLY, name="android_list_apps", description="List only locally approved launch targets."),
    dict(END, **READ_ONLY, name="android_current_app", description="Check foreground package; outside the grant only inScope=false."),
    dict(next(t for t in TOOLS if t["name"] == "android_open_app"),
         description="Open the exact approved package once. Verify with android_current_app, never replay."),
    dict(READ_ONLY, name="android_find_app", description="Search the approved labels and packages. Resolve ambiguous matches first.",
         inputSchema={"properties": {"query": {"type": "string"}}, "required": ["query"], "type": "object"}),
    END,
]
VISUAL_TOOLS = json.loads(Path(__file__).with_name("visual_tools.json").read_text())
TEXT_TOOLS = json.loads(Path(__file__).with_name("text_tools.json").read_text())
COLLECT_NAMES = READ_NAMES | {"android_scroll", "android_collect_text", "android_collect_next", "android_collect_stop"}
VISUAL_NAMES = READ_NAMES | {"android_open_app"} | {t["name"] for t in VISUAL_TOOLS}
WORKFLOW = ("com.google.android.apps.nbu.files", "com.google.android.calendar",
            "com.google.android.calculator", "com.google.android.deskclock")
SWITCH = dict(next(t for t in TOOLS if t["name"] == "android_open_app"),
              name="android_switch_app", description="Switch to another approved app (canSwitch). Answers like android_open_app. already_active: use android_open_app. still_opening: launched but not in front yet, the app in use is unchanged; call this again.")
SEQUENCE = dict(name="android_click_sequence",
                description="Click up to 20 nodes of one screen in this order; ids may repeat. For buttons whose effect you know, like keypad keys; not for one that sends, pays or deletes. Before each click the device checks that the window, the button and the other controls are still those you saw. outcome=partial: only the first clicked were sent, stopped=why; never resend them, go on from the answer. Answers like android_click.",
                inputSchema={"properties": {"snapshotId": {"type": "string"},
                    "nodeIds": {"type": "array", "items": {"type": "string"}, "minItems": 1, "maxItems": 20}},
                    "required": ["snapshotId", "nodeIds"], "type": "object"})
IMAGE = dict(next(t for t in TOOLS if t["name"] == "android_back"), **READ_ONLY,
             name="android_screenshot", description="Optional JPEG. Use the latest snapshotId; on pending_approval poll with the same id after 2s. Read a new screen before acting.")

CONNECT = dict(name="android_connect",
               description="Only on user request: connect to an existing approved tablet session. Approve on the tablet before its deadline. Returns android_status.",
               inputSchema={"type": "object", "properties": {}, "additionalProperties": False})


DISCONNECT = dict(CONNECT, name="android_disconnect",
                  description="Close this Codex USB connection. Does not stop the tablet session.")
STATE = dict(CONNECT, **READ_ONLY, name="android_connection_status",
             description="Check USB connection without opening a prompt or reading the screen.")
P11_CONNECT = dict(CONNECT,
    description="Only on explicit user request. Set fixtureScope to prepare just Coredoit Fixture, then approve on P11. Omit to connect an already prepared session.",
    inputSchema={"type": "object", "properties": {
        "fixtureScope": {"type": "string", "enum": ["read", "control"]}}, "additionalProperties": False})

FRAME = "android_frame"


def state(connected):
    return {"content": [{"type": "text", "text": json.dumps({"connected": connected})}]}


APPROVAL_FAILURES = {
    "usb_present": "지정한 기기가 Mac USB 목록에 있습니다. 무선 전용 검증을 중단했습니다.",
    "usb_unknown": "USB 장치 목록을 안전하게 확인하지 못해 검증을 중단했습니다.",
    "private_peer": "Mac에서 같은 사설망의 Coredoit Android 기기 한 대를 확인하지 못했습니다. 기기가 잠겼거나 Coredoit 세션이 시작되지 않아도 이렇게 나옵니다. 사용자가 잠금을 풀고 Coredoit에서 세션을 시작해야 합니다. 새 버전의 앱이면 첫 화면의 ‘이전 방식’에서 ‘이전 방식으로 연결’도 켜야 합니다.",
    "private_tls": "사설망 HTTPS 인증서 또는 TLS 연결을 확인하지 못했습니다.",
    "private_transport": "사설망 페어링 서버의 응답을 받지 못했습니다.",
    "private_busy": "다른 페어링이 진행 중이거나 앞 요청 뒤 10초가 지나지 않았습니다. 10초 뒤 다시 요청하세요.",
    "private_challenge": "사설망 번호 발급에 실패했습니다.",
    "private_grant": "번호 발급 후 기기 승인이 성립하지 않았습니다. 거절·만료·전경 이탈은 구분할 수 없습니다. 기기에서 Coredoit 앱을 연 상태로 다시 요청하고, 번호가 뜨면 30초 안에 승인하세요.",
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


# An approved private connection survives a lost network this long; the device still checks
# every request and ends the session itself. Within it, one screen request waits RESUME_WAIT.
RECOVERY, RESUME_WAIT = 60, 25
# MCP clients usually give up on a call after 60 seconds, so every call answers before that.
CALL_LIMIT = 55
LAST_TRY = 20  # what one attempt may take when nothing answers: the peer check and connecting, 10 seconds each
FIRST_WAIT = 15  # a connection just approved may need this long until its first request gets through
EXPIRY_SLACK = 5
RENEWAL = "반복 읽기 작업 초기화"
EXPIRED = "이전 작업이 만료됐습니다. android_screen으로 새 화면을 먼저 읽으세요."
LOST = "망이 끊겼거나, 기기 화면이 꺼지거나 잠겼거나, 기기에서 세션이 끝났을 수 있습니다."


def failure(text):
    return {"isError": True, "content": [{"type": "text", "text": text}]}


class Session:
    def __init__(self, grant, connect, fixture_grant=None, *, private=False, private_scope=None, workflow=False, capabilities=False, batch=False, launch_only=False):
        if private_scope is not None and (
                not private or not isinstance(private_scope, tuple) or len(private_scope) != 2
                or not isinstance(private_scope[0], frozenset) or not private_scope[0]
                or private_scope[1] not in ("read", "control", "browse", "scroll", "collect")
                or (private_scope[1] == "collect" and not batch)):
            raise ValueError("Invalid private scope")
        if workflow and private_scope != (frozenset(WORKFLOW), "control"):
            raise ValueError("Workflow requires exact private scope")
        self.tools = TOOLS + [SWITCH] if workflow else TOOLS
        # Offline clients cache tool lists. Advertise known extensions; dispatch only
        # those actually negotiated. Never pass through arbitrary server tool names.
        self.optional = [IMAGE, SWITCH, SEQUENCE] + TEXT_TOOLS + VISUAL_TOOLS if capabilities and not workflow else []
        if capabilities and private and not workflow:
            self.optional.append(END)
        if batch and (END not in self.optional or not private_scope or len(private_scope[0]) != 1
                      or private_scope[1] not in ("read", "scroll", "browse", "collect")):
            raise ValueError("Requires a single private batch scope")
        self.launch_only = launch_only
        if launch_only:
            if not private or private_scope or workflow or fixture_grant or batch:
                raise ValueError("Launch-only is a separate private profile")
            self.tools, self.optional = LAUNCH_TOOLS, []
        self.batch = batch or launch_only
        self.batch_started = False
        self.resume_reads = bool(capabilities and private and not launch_only)
        self.enabled = set()
        self.bound_status = None
        self.bound_repeat = None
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
        self.next_read = None
        self.faulted = False
        self.until = None  # when the current call has to be answered
        # The client's cancellations arrive on another thread while a call runs.
        self.turn = threading.Lock()
        self.running = None
        self.halt = threading.Event()
        self.dropped = collections.deque(maxlen=64)

    def serve(self, params, ident):
        """One tool call of the client, or None when the client took it back."""
        with self.turn:
            if ident in self.dropped:
                return None
            self.running = ident
        try:
            result = self.call(params, ident)
        finally:
            with self.turn:
                self.running = None
                self.halt.clear()
        return None if ident in self.dropped else result

    def cancel(self, ident):
        """The client no longer waits for this request. What already reached the app stays done."""
        with self.turn:
            self.dropped.append(ident)
            if ident != self.running:
                return
            self.halt.set()
            client = self.client
        if client is not None:
            client.cancel()

    def close(self):
        self.client = None
        self.recover = None
        self.pinned = None
        self.next_read = None
        self.enabled.clear()
        self.bound_status = None
        self.bound_repeat = None
        self.stack.close()

    def allows(self, name):
        if self.launch_only:
            return any(t["name"] == name for t in LAUNCH_TOOLS)
        if not self.batch or name == END["name"]:
            return True
        mode = self.private_scope[1]
        if mode == "browse":
            return name in VISUAL_NAMES
        if mode == "collect":
            return name in COLLECT_NAMES
        return name in READ_NAMES or (mode == "scroll" and name == "android_scroll")

    def finish(self):
        try:
            if self.batch and self.client and END["name"] in self.enabled:
                result = self.call({"name": END["name"]}, "batch-final")
                if result.get("isError"):
                    print("기기 종료 미확인 · 기기에서 세션 중지 필요", file=sys.stderr)
        finally:
            self.close()

    def call(self, params, ident):
        self.until = time.monotonic() + CALL_LIMIT
        if self.client:
            self.client.limit = self.until
        reply = self.attempt(params, ident)
        # Only a new screen may wait for the network. It changes nothing on the device, and
        # recovery first checks the original device, package and permissions every time.
        if self.resume_reads and self.faulted and params["name"] == "android_screen":
            stop, turn = min(time.monotonic() + RESUME_WAIT, self.until - LAST_TRY), 0
            while self.faulted and self.client and self.recover and time.monotonic() < min(stop, self.recover[0]):
                time.sleep(2 if turn else 0.5)
                if self.halt.is_set():
                    break
                turn += 1
                reply = self.attempt(params, f"{ident}-fresh-{turn}")
        return reply

    def first(self, client, *request):
        """The start of an approved connection. Only what never left this computer is asked again."""
        stop = min(time.monotonic() + FIRST_WAIT, self.until - LAST_TRY)
        while True:
            try:
                return client.request(*request)
            except NotSent:
                if not self.private or self.halt.is_set() or time.monotonic() >= stop:
                    raise
                time.sleep(1)

    def attempt(self, params, ident):
        self.faulted = False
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
                if self.batch and self.client:
                    return self.call({"name": END["name"]}, ident)
                self.close()
                return state(False)
            if name == STATE["name"] and not self.client:
                return state(False)
            # A private reader explicitly approved for the standby window may
            # initialize a fresh, read-only MCP task. Never replay a previous RPC.
            if (self.next_read is not None and device_clock() >= self.next_read
                    and self.client and (not self.recover or time.monotonic() < self.recover[0])):
                # The format only shapes the answer; anything else would come from the old task.
                plain = args == {} or (name == "android_screen" and isinstance(args, dict) and set(args) == {"format"})
                if not plain or name not in ("android_screen", "android_status", CONNECT["name"],
                                             STATE["name"], END["name"]):
                    return failure(EXPIRED)
                stage = RENEWAL
                client = self.client
                self.next_read = None
                client.headers.pop("Mcp-Session-Id", None)
                client.headers.pop("MCP-Protocol-Version", None)
                init = client.request("initialize", {"protocolVersion": VERSIONS[0], "capabilities": {},
                    "clientInfo": {"name": "Coredoit Private", "version": "1.0"}}, 1)
                if init["protocolVersion"] not in VERSIONS or not client.headers.get("Mcp-Session-Id"):
                    raise ValueError()
                client.headers["MCP-Protocol-Version"] = init["protocolVersion"]
                client.request("notifications/initialized", {})
                listed = client.request("tools/list", {}, 2)
                expected = {t["name"]: t["inputSchema"] for t in self.tools + self.optional
                            if t["name"] in self.enabled}
                if (listed.get("nextCursor") or len(listed["tools"]) != len(expected) or
                        {t["name"]: t["inputSchema"] for t in listed["tools"]} != expected):
                    raise ValueError()
                check = self.attempt(dict(name="android_status", arguments={}), ident)
                if self.faulted and self.client and self.recover:
                    self.next_read = 0
                    return check
                if check.get("isError") or self.next_read is None:
                    self.close()
                    return failure("반복 읽기 권한 확인 실패")
                if name not in ("android_screen", END["name"]):
                    return state(True) if name == STATE["name"] else check
            if name == CONNECT["name"] and not self.client:
                if self.batch and self.batch_started and not self.launch_only:
                    return failure("종료된 묶음입니다. 연결 승인을 다시 요청하지 않습니다.")
                self.batch_started = self.batch
                stage = "Tailnet 기기 확인 및 번호 승인" if self.private else "USB 기기 확인 및 태블릿 승인"
                token = self.grant() if scope is None else self.fixture_grant(scope)
                stage = "승인 후 기기 재확인"
                # The owner took part of the time to answer; an approval is not wasted for that.
                self.until = max(self.until, time.monotonic() + FIRST_WAIT + LAST_TRY)
                client = self.stack.enter_context(self.connect(token))
                client.limit = self.until
                stage = "MCP 초기화"
                init = self.first(client, "initialize", {
                    "protocolVersion": VERSIONS[0], "capabilities": {},
                    "clientInfo": {"name": "Coredoit Private" if self.private else "Coredoit USB", "version": "1.0"}}, 1)
                version = init["protocolVersion"]
                if version not in VERSIONS:
                    raise ValueError()
                client.headers["MCP-Protocol-Version"] = version
                self.first(client, "notifications/initialized", {})
                stage = "도구 계약 확인"
                listed = self.first(client, "tools/list", {}, 2)
                remote = listed["tools"]
                schemas = {t["name"]: t["inputSchema"] for t in remote}
                required = {t["name"]: t["inputSchema"] for t in self.tools}
                extra = {t["name"]: t["inputSchema"] for t in self.optional
                         if t["name"] in schemas and scope is None}
                if (listed.get("nextCursor") or len(remote) != len(schemas) or
                        schemas != {**required, **extra}):
                    self.close()
                    return failure("기기 앱과 이 컴퓨터의 연결 프로그램이 서로 다른 버전이거나 세션 종류가 다릅니다. 둘을 같은 버전으로 맞추고 일반 세션으로 다시 연결하세요.")
                self.enabled = set(schemas)
                self.client = client
            if name in (CONNECT["name"], STATE["name"]):
                params = {"name": "android_status", "arguments": {}}
            elif (name == FRAME and FRAME not in self.enabled and IMAGE["name"] in self.enabled
                    and isinstance(args, dict) and set(args) == {"snapshotId"}):
                # A session without touch only has the plain picture; it is asked for under the one name shown.
                name = IMAGE["name"]
                params = {"name": name, "arguments": args}
            elif self.client and (name not in self.enabled or not self.allows(name)):
                return failure("이 연결에서 허용되지 않은 도구입니다. android_status에서 지원 범위를 확인하세요.")
            elif not self.client:
                return failure("먼저 android_connect로 태블릿 연결을 요청하세요.")
            if self.recover and name != END["name"]:
                until, phase = self.recover
                if time.monotonic() >= until:
                    self.close()
                    return failure("복구 시간 만료. " + LOST + " 잠겨 있으면 사용자가 풀어야 합니다. 세션이 남아 있으면 android_connect로 다시 연결합니다(새 연결 승인이 필요할 수 있음).")
                # Only a caller requesting a new screen can complete recovery.
                # No pairing, cached response or blind retry of the interrupted command.
                if self.resume_reads and phase == "status" and name == "android_screen" and isinstance(args, dict) and set(args) <= {"format"}:
                    check = self.attempt(dict(name="android_status", arguments={}), ident)
                    if self.faulted and self.client and self.recover:
                        return check
                    if check.get("isError") or not self.client or not self.recover or time.monotonic() >= until:
                        self.close()
                        return failure("세션 확인 실패. 중단된 작업은 재전송하지 않았습니다.")
                    phase = self.recover[1]
                if params["name"] != "android_status" and not (
                        phase == "screen" and name == "android_screen" and isinstance(args, dict) and set(args) <= {"format"}):
                    return failure("동작 재전송 금지. android_connection_status 확인 후 android_screen을 요청하세요.")
            if name == "android_switch_app" and (
                    not isinstance(args, dict) or not isinstance(args.get("package"), str)
                    or (self.workflow and args["package"] not in WORKFLOW)
                    or (self.private_scope and args["package"] not in self.private_scope[0])):
                return failure("전환 범위 밖의 앱입니다.")
            stage = "MCP 도구 호출"
            response = (self.first(self.client, "tools/call", params, ident) if name == CONNECT["name"] and self.pinned is None
                        else self.client.request("tools/call", params, ident))
            if name == END["name"]:
                self.close()
                if response.get("isError") or json.loads(response["content"][0]["text"]).get("outcome") != "batch_revoked":
                    return failure("기기 종료 미확인 · 재전송하지 않고 연결을 닫았습니다.")
                return response
            if name == "android_screenshot" and name in self.enabled and isinstance(args, dict):
                poll = 0
                while not self.halt.is_set() and time.monotonic() + 2 < self.until:
                    parts = response.get("content", [])
                    if response.get("isError") or len(parts) != 1 or parts[0].get("type") != "text":
                        break
                    meta = json.loads(parts[0]["text"])
                    if (meta.get("outcome") != "pending_approval" or not args.get("snapshotId")
                            or meta.get("frameId") != args["snapshotId"]):
                        break
                    time.sleep(2)
                    response = self.client.request("tools/call", params, ident + poll + 1 if type(ident) is int else str(ident)+"-poll-"+str(poll))
                    poll += 1
            if name == "android_switch_app" and not response.get("isError"):
                self.pinned = args["package"]
            if self.launch_only and params["name"] == "android_status":
                status = json.loads(response["content"][0]["text"]) if not response.get("isError") else {}
                if (status.get("launchOnly") is not True or status.get("launchProtocol") != 1
                        or status.get("batchProtocol") != 1 or any(status.get(k) is not False for k in (
                            "canReadScreen", "canControl", "canScroll", "canRequestImage", "canSwitch", "canRequestActions"))):
                    self.close()
                    return failure("실행 전용 권한이 아닙니다. 연결을 종료했습니다.")
            if self.resume_reads and params["name"] == "android_status":
                status = json.loads(response["content"][0]["text"]) if not response.get("isError") else {}
                mode = tuple(status.get(k, False) for k in (
                    "canControl", "canRequestActions", "canScroll", "canSwitch", "canRequestImage"))
                package = status.get("package")
                repeat = status.get("repeatRead", False)
                if (type(repeat) is not bool or (self.bound_repeat is not None and self.bound_repeat != repeat)
                        or not isinstance(package, str) or not package or any(type(v) is not bool for v in mode)
                        or not {"canControl", "canRequestActions"} <= status.keys()
                        or (self.bound_status is not None and (self.bound_status != mode or self.pinned != package))):
                    self.close()
                    return state(False) if name == STATE["name"] else failure("기기 앱 또는 권한이 달라 연결을 종료했습니다.")
                self.pinned, self.bound_status, self.bound_repeat = package, mode, repeat
                if repeat:
                    remaining = status.get("taskRemainingMs")
                    scroll_scope = bool(self.private_scope and self.private_scope[1] == "scroll")
                    if mode != (False, False, scroll_scope, False, False) or type(remaining) is not int or not 0 < remaining <= 600000 or self.enabled - {END["name"]} != {t["name"] for t in self.tools}:
                        raise ValueError()
                    self.next_read = device_clock() + remaining / 1000
                else:
                    self.next_read = None
                if self.recover:
                    self.recover = (self.recover[0], "screen")
            if self.private_scope and params["name"] == "android_status":
                stage = "사설망 대상 앱 및 권한 검사"
                packages, mode = self.private_scope
                status = json.loads(response["content"][0]["text"]) if not response.get("isError") else {}
                if self.batch and (END["name"] not in self.enabled or type(status.get("batchProtocol")) is not int
                                   or status.get("batchProtocol") != 1
                                   or status.get("canSwitch") or bool(status.get("canRequestImage")) != (mode == "browse")
                                   or (mode == "collect" and (status.get("textProtocol") != 1
                                       or not COLLECT_NAMES <= self.enabled or IMAGE["name"] in self.enabled
                                       or "android_frame" in self.enabled))
                                   or (mode == "browse" and (status.get("visualProtocol") != 1
                                       or "android_frame" not in self.enabled))):
                    self.close()
                    return failure("묶음 종료 또는 화면 공유 범위 불일치 · 기기에서 세션을 중지하세요.")
                if (status.get("package") not in packages or
                        (self.recover and status.get("package") != self.pinned) or
                        status.get("canControl") is not (mode == "control") or
                        status.get("canRequestActions") is not (mode in ("browse","collect")) or
                        (mode in ("browse","scroll","collect") and status.get("canScroll") is not True) or
                        (mode == "read" and status.get("canScroll",False) is not False) or
                        (mode == "scroll" and (status.get("canRequestImage") or status.get("canSwitch")))):
                    self.close()
                    return state(False) if name == STATE["name"] else failure(
                        "지정 앱 또는 권한이 일치하지 않아 사설망 연결을 닫았습니다.")
                self.pinned = status["package"]
                if self.recover:
                    self.recover = (self.recover[0], "screen")
            if self.resume_reads and self.recover and name == "android_screen" and response.get("isError"):
                # The device itself says the app is not the one in front, or is held. That is a fresh look too,
                # and only opening an app leads on from it. Its permissions were just checked again.
                with contextlib.suppress(ValueError, KeyError, IndexError, TypeError, AttributeError):
                    if json.loads(response["content"][0]["text"]).get("errorCode") in (
                            "wrong_target", "blocked_app", "obscured_window", "paused"):
                        self.recover = None
            if self.recover and name == "android_screen" and not response.get("isError"):
                frame = json.loads(response["content"][0]["text"])
                if (time.monotonic() >= self.recover[0] or frame.get("package") != self.pinned
                        or not isinstance(frame.get("snapshotId"), str) or not frame["snapshotId"]):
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
        except (TimeoutError, socket.timeout, ConnectionError, socket.gaierror) as fault:  # Two names before Python 3.10.
            unsent = isinstance(fault, NotSent)
            if name == END["name"]:
                self.close()
                return failure("통신 중단 · 기기 종료 미확인. 재전송하지 않습니다.")
            # A network that drops twice is still the same approved connection until the limit.
            if (self.resume_reads and self.pinned and self.client and stage in ("MCP 도구 호출", RENEWAL)
                    and (not self.recover or time.monotonic() < self.recover[0])):
                self.faulted = True
                if stage == RENEWAL:
                    # Nothing but a new read-only task was asked for. The next look starts that again.
                    self.next_read = 0
                first = not self.recover
                until = time.monotonic() + RECOVERY if first else self.recover[0]
                self.recover = (until, "status")
                left = max(0, int(until - time.monotonic()))
                if name == STATE["name"]:
                    return {"content": [{"type": "text", "text": json.dumps(
                        {"connected": False, "recoverableSeconds": left, "next": "android_screen"})}]}
                if name in ("android_screen", "android_status", CONNECT["name"]):
                    return failure(f"아직 연결되지 않습니다. {LOST} 망만 끊겼다면 {left}초 안에 android_screen을 다시 요청해 승인 없이 이어갑니다. 잠겼거나 세션이 끝났다면 사용자가 다시 시작해야 합니다.")
                if unsent:
                    return failure(f"기기에 연결되지 않아 보내지 않았습니다(실행 안 됨). {LOST} {left}초 안에 android_screen으로 새 화면을 확인하세요.")
                return failure(f"일시 단절 · 결과 미확인. 재전송 금지. {left}초 안에 android_screen으로 권한과 새 화면을 확인하세요.")
            # Only a previously authenticated scoped session can resume. Never replay any RPC.
            if (self.private_scope and not self.resume_reads and self.pinned and self.client and not self.recover
                    and stage == "MCP 도구 호출" and name not in (CONNECT["name"], STATE["name"])):
                # The fixed lab profile keeps its original contract: a second fault closes it.
                self.recover = (time.monotonic() + RECOVERY, "status")
                return failure("일시 단절 · 결과 미확인. 재전송하지 말고 60초 내 android_connection_status → android_screen.")
            self.close()
            return state(False) if name == STATE["name"] else failure("통신 중단. 재전송하지 않습니다.")
        except Exception as error:
            # The device's clock decides when a task ends, and ours runs up to one answer behind. A 401 around that
            # moment is that end: the device refused before running anything. Ask it for a new read-only task the
            # usual way, or be refused there; a 401 at any other time still closes the connection below.
            if ("unexpected HTTP 401" in str(error) and stage == "MCP 도구 호출" and self.client
                    and self.next_read is not None and device_clock() >= self.next_read - EXPIRY_SLACK):
                self.next_read = 0
                return self.attempt(params, ident)
            # Diagnostics only: the class and message, never request headers or tokens.
            print(f"[bridge] {stage} {name}: {type(error).__name__}: {str(error)[:200]}", file=sys.stderr, flush=True)
            self.close()
            if "unexpected HTTP 401" in str(error) and name not in (END["name"], STATE["name"]):
                return failure("기기 권한이 종료됐습니다(잠금·화면 꺼짐·만료·철회). 재전송하지 않았습니다. 기기 상태를 확인한 뒤 새로 연결하세요.")
            if name == END["name"]:
                return failure("기기 종료 미확인 · 재전송하지 않고 연결을 닫았습니다.")
            if name == STATE["name"]:
                return state(False)
            return failure(f"{stage} 실패. 연결을 닫았고 동작은 다시 보내지 않았습니다. 세션이 남아 있으면 android_connect로 다시 연결합니다(새 연결 승인이 필요할 수 있음).")


def rejected(ident, code, message):
    return dict(jsonrpc="2.0", id=ident, error={"code": code, "message": message})


def answers(session, line):
    """One line from the client. A malformed one is answered as such: it must not cost an approved connection."""
    if not line.strip():
        return []
    try:
        msg = json.loads(line)
    except ValueError:
        return [rejected(None, -32700, "Parse error")]
    if isinstance(msg, list):
        asked = [m["id"] for m in msg if isinstance(m, dict) and "id" in m]
        return [rejected(i, -32600, "Send one message per line") for i in asked or [None]]
    if not isinstance(msg, dict):
        return [rejected(None, -32600, "Invalid request")]
    if "id" not in msg or "method" not in msg and ("result" in msg or "error" in msg):
        return []
    if not isinstance(msg.get("method"), str):
        return [rejected(msg["id"], -32600, "Invalid request")]
    params = {} if msg.get("params") is None else msg["params"]
    if not isinstance(params, dict):
        return [rejected(msg["id"], -32602, "Invalid params")]
    reply = answer(session, msg["method"], params, msg["id"])
    return [] if reply is None else [reply]


def answer(session, method, params, ident):
    reply = dict(jsonrpc="2.0", id=ident)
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
                "Only on user request: pair over private Tailnet HTTPS. Compare numbers on both devices, unless the device remembers this Mac.",
                "Check private connection without opening a prompt.",
                "Drop private credentials. Does not stop the device session."])]
        if session.batch:
            management[-1]["description"] = END["description"]
        reply["result"] = {"tools": management + [t for t in session.tools + session.optional
                                                  if session.allows(t["name"]) and t is not IMAGE]}
    elif method == "tools/call":
        result = session.serve(params, ident)
        if result is None:
            return None
        reply["result"] = result
    elif method == "ping":
        reply["result"] = {}
    else:
        reply["error"] = {"code": -32601, "message": "Unsupported method"}
    return reply


def cancelled(line):
    """The request a line takes back, as (id,), or None for any other line."""
    if "notifications/cancelled" not in line:
        return None
    with contextlib.suppress(ValueError, KeyError, TypeError):
        msg = json.loads(line)
        if msg["method"] == "notifications/cancelled":
            return (msg["params"]["requestId"],)
    return None


def serve_offline(session):
    """Calls run here, one after another. Input is read on a thread of its own, so that a call can be taken back."""
    lines = queue.SimpleQueue()

    def read():
        try:
            for line in sys.stdin:
                taken = cancelled(line)
                if taken is None:
                    lines.put(line)
                else:
                    session.cancel(*taken)
        except BaseException as fault:
            lines.put(fault)
        else:
            lines.put(None)

    with contextlib.ExitStack() as stack:
        stack.callback(session.finish)
        threading.Thread(target=read, daemon=True).start()
        while (line := lines.get()) is not None:
            if isinstance(line, BaseException):
                raise line
            for reply in answers(session, line):
                print(json.dumps(reply), flush=True)
