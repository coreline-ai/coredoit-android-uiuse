"""Project-local USB MCP bridge. Offline until android_connect or explicit CLI setup."""
import contextlib
import json
import os
from pathlib import Path
import re
import select
import shutil
import subprocess
import sys
import time

from mcp_smoke import Client, VERSIONS

LOCAL = Path(__file__).resolve().parents[2] / ".codex"
PROFILES = {"p11": ("5037", "Lenovo TB-J606F"), "k8": ("5041", "IM-H842")}
BOUND = None


def adb_binary():
    explicit = os.getenv("COREDOIT_ADB")
    if explicit:
        return explicit
    sdk = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT") or "~/Library/Android/sdk"
    for path in (shutil.which("adb"), Path(sdk).expanduser() / "platform-tools/adb",
                 Path.home() / ".local/bin/adb"):
        if path and os.access(path, os.X_OK):
            return str(path)
    raise RuntimeError("Set COREDOIT_ADB to the Android SDK adb executable")


def resolve_device():
    profile = os.getenv("COREDOIT_DEVICE")
    if not profile and (os.getenv("COREDOIT_K8_SERIAL") or (LOCAL / "k8-serial").is_file()):
        profile = "k8"
    if profile == "custom":
        port, expected = "5037", os.getenv("COREDOIT_CUSTOM_MODEL", "")
        if not expected.strip() or len(expected) > 120:
            raise RuntimeError("Specify an exact model for the selected USB device")
    elif profile in PROFILES:
        port, expected = PROFILES[profile]
    else:
        raise RuntimeError("Select a device profile")
    if profile == "p11":
        port = os.getenv("COREDOIT_P11_ADB_PORT", port)
        if port not in ("5037", "5041"):
            raise RuntimeError("Unknown P11 ADB server")
    serial = os.getenv(f"COREDOIT_{profile.upper()}_SERIAL")
    if not serial:
        serial = (LOCAL / (profile + "-serial")).read_text().strip()
    if not re.fullmatch(r"[A-Za-z0-9_-]+", serial):
        raise RuntimeError("Invalid device configuration")
    base = [adb_binary(), "-P", port]
    rows = [line.split() for line in output(base + ["devices", "-l"]).splitlines()
            if line.split()[:1] == [serial]]
    if len(rows) != 1 or rows[0][1:2] != ["device"]:
        raise RuntimeError("Selected device is not uniquely available")
    ids = [item.split(":")[1] for item in rows[0] if re.fullmatch(r"transport_id:[0-9]+", item)]
    if len(ids) != 1 or not any(item.startswith("usb:") for item in rows[0]):
        raise RuntimeError("USB transport required")
    cmd = base + ["-t", ids[0]]
    if output(cmd + ["shell", "getprop", "ro.product.model"]) != expected:
        raise RuntimeError("Unexpected device")
    return cmd


def output(cmd, timeout=12):
    return subprocess.check_output(cmd, timeout=timeout, stdin=subprocess.DEVNULL,
                                   stderr=subprocess.DEVNULL).decode().strip()


def check_device():
    global BOUND
    BOUND = resolve_device()


def adb(*args, timeout=12):
    if not BOUND:
        raise RuntimeError("No verified device")
    return output(BOUND + list(args), timeout)


FIX = ["run-as", "com.coredoit.fixture"]


def approval_status():
    """P11 diagnostic only; never consume preparation or print a grant."""
    from usb_session import APPROVAL_FAILURES
    if os.getenv("COREDOIT_DEVICE") != "p11":
        raise RuntimeError("P11 profile required")
    check_device()
    response = adb("exec-out", "content", "call", "--uri",
                   "content://com.coredoit.coredoit_android_use.usb", "--method", "approval_status")
    match = re.fullmatch(r"Result: Bundle\[\{state=([a-z_]+)\}\]", response)
    if match and (match[1] in APPROVAL_FAILURES or match[1] in {
            "idle", "prepared", "requested", "shown", "waiting", "starting", "granted"}):
        return match[1]
    return "invalid_response"


def fixture_setup(scope):
    """Prepare only the bundled Fixture. No input injection, prompts or credentials."""
    if os.getenv("COREDOIT_DEVICE") != "p11" or scope not in ("read", "control", "finish-read"):
        raise RuntimeError("P11 Fixture profile required")
    check_device()
    pkg = "com.coredoit.coredoit_android_use"
    call = ["exec-out", "content", "call", "--uri", f"content://{pkg}.usb", "--method"]
    if scope == "finish-read":
        call += ["finish_fixture_read"]
    else:
        call += ["prepare_fixture", "--arg", scope]
        for name in (pkg, "com.coredoit.fixture"):
            if not adb("shell", "pm", "path", name).startswith("package:"):
                raise RuntimeError("Management app or Fixture missing")
        launch = adb("shell", "am", "start", "-W", "-n", f"{pkg}/.MainActivity")
        if "Status: ok" not in launch.splitlines():
            raise RuntimeError("Management app unavailable")
    deadline = time.monotonic() + 5
    separate_task = False
    while True:
        if resolve_device() != BOUND:
            raise RuntimeError("Device changed")
        response = adb(*call)
        match = re.fullmatch(r"Result: Bundle\[\{state=([a-z_]+)\}\]", response)
        if not match:
            raise RuntimeError("P11 Fixture preparation not available")
        state = match[1]
        # A read approval may have opened Fixture on top of MainActivity in
        # the same task. A successful am start then restores Fixture instead.
        if (state == "no_focus" and scope != "finish-read" and not separate_task
                and time.monotonic() >= deadline):
            windows = adb("shell", "dumpsys", "window")
            if not any("mCurrentFocus=" in line and " com.coredoit.fixture/" in line
                       for line in windows.splitlines()):
                return state
            if resolve_device() != BOUND:
                raise RuntimeError("Device changed")
            # NEW_TASK | MULTIPLE_TASK: preserve the target screen. Never retry approval.
            launch = adb("shell", "am", "start", "-W", "-f", "0x18000000",
                         "-n", f"{pkg}/.MainActivity")
            if "Status: ok" not in launch.splitlines():
                return state
            separate_task = True
            deadline = time.monotonic() + 5
            continue
        if state not in ("no_focus", "accessibility") or time.monotonic() >= deadline:
            return state
        time.sleep(0.35)


class UsbClient(Client):
    """Keep the MCP session across calls, never an idle forwarding socket."""

    def request(self, method, params, request_id=None):
        port = int(adb("forward", "tcp:0", "tcp:8787"))
        try:
            self.port = port
            return super().request(method, params, request_id)
        finally:
            self.port = 0
            adb("forward", "--remove", f"tcp:{port}")


@contextlib.contextmanager
def connect(token):
    if not re.fullmatch(r"[A-Za-z0-9_-]{22}", token):
        raise RuntimeError("Invalid USB grant")
    if resolve_device() != BOUND:
        raise RuntimeError("Device changed during approval")
    client = UsbClient(0)
    client.headers.update(Host="127.0.0.1:8787", Authorization="Bearer " + token)
    try:
        yield client
    finally:
        client.headers.clear()


def serve(token):
    with connect(token) as client:
        for line in sys.stdin:
            msg = json.loads(line)
            method = msg["method"]
            if method.startswith("notifications/") and method != "notifications/initialized":
                continue
            ident = msg.get("id")
            reply = dict(jsonrpc="2.0", id=ident)
            try:
                if method == "ping":
                    result = {}
                elif method in ("initialize", "notifications/initialized", "tools/list", "tools/call"):
                    result = client.request(method, msg.get("params", {}), ident)
                    if method == "initialize":
                        version = result["protocolVersion"]
                        if version not in VERSIONS:
                            raise ValueError()
                        client.headers["MCP-Protocol-Version"] = version
                else:
                    raise KeyError()
                reply["result"] = result
            except KeyError:
                reply["error"] = dict(code=-32601, message="Unsupported method")
            except Exception:
                reply["error"] = dict(code=-32000, message="Check device session and permissions")
            if ident is not None:
                print(json.dumps(reply), flush=True)


class StdioProbe(Client):
    def __init__(self, proc):
        super().__init__(0)
        self.proc = proc

    def request(self, method, params, request_id=None):
        msg = dict(jsonrpc="2.0", method=method, params=params)
        if request_id is not None:
            msg["id"] = request_id
        print(json.dumps(msg), file=self.proc.stdin, flush=True)
        if request_id is not None:
            if not select.select([self.proc.stdout], [], [], 15)[0]:
                raise TimeoutError(method)
            reply = json.loads(self.proc.stdout.readline())
            if reply["id"] != request_id or "error" in reply:
                raise RuntimeError(method)
            return reply["result"]


def verify():
    check_device()
    if os.getenv("COREDOIT_DEVICE", "k8") != "k8":
        raise RuntimeError("Legacy fixture verify supports K8 only")
    cmd = BOUND + ["shell", "am", "instrument", "-w", "-e", "class",
                 "com.coredoit.fixture.LiveServiceTest#usbFixture", "-e", "usbFixture",
                 "once", "com.coredoit.fixture.test/androidx.test.runner.AndroidJUnitRunner"]
    with subprocess.Popen(cmd, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, text=True) as test:
        for line in test.stdout:
            if "usb-ready" in line:
                break
        else:
            raise RuntimeError("fixture setup")
        try:
            token = adb("exec-out", *FIX, "cat", "cache/usb-fixture.key")
            adb("shell", *FIX, "rm", "-f", "cache/usb-fixture.key")
            with subprocess.Popen([sys.executable, "-B", __file__], stdin=subprocess.PIPE,
                                  stdout=subprocess.PIPE, text=True,
                                  env=dict(os.environ, COREDOIT_MCP_TOKEN=token)) as bridge:
                try:
                    version = StdioProbe(bridge).run(fixture=True)
                finally:
                    bridge.stdin.close()
                if bridge.wait(timeout=20):
                    raise RuntimeError("bridge exit")
        finally:
            adb("shell", *FIX, "touch", "cache/usb-fixture.done")
            output = test.stdout.read()
            if test.wait() or "OK (1 test)" not in output:
                raise RuntimeError("fixture cleanup")
    print(version, "13 tools, BUSAN-02, fixture cleanup OK")


if __name__ == "__main__":
    if sys.argv[1:] == ["--approval-status"]:
        try:
            print(approval_status())
        except (OSError, subprocess.SubprocessError, RuntimeError):
            sys.exit("P11 approval status unavailable")
    elif len(sys.argv) == 3 and sys.argv[1] == "--prepare-fixture":
        try:
            state = fixture_setup(sys.argv[2])
        except (OSError, subprocess.SubprocessError, RuntimeError) as error:
            sys.exit(str(error) if isinstance(error, RuntimeError) else "P11 setup unavailable")
        print(state)
        sys.exit(0 if state in ("ready", "stopped") else 1)
    elif sys.argv[1:] == ["--verify-fixture"]:
        verify()
    elif len(sys.argv) == 1:
        if os.environ.get("COREDOIT_MCP_TOKEN"):
            check_device()
            serve(os.environ.pop("COREDOIT_MCP_TOKEN"))
        else:
            from usb_session import ApprovalFailure, Session, request_grant, serve_offline

            def approve():
                check_device()
                return request_grant(adb, p11=os.getenv("COREDOIT_DEVICE") == "p11")

            def approve_fixture(scope):
                state = fixture_setup(scope)
                if state != "ready":
                    raise ApprovalFailure(state)
                if resolve_device() != BOUND:
                    raise ApprovalFailure("session_changed")
                return request_grant(adb, p11=True)

            fixture = approve_fixture if os.getenv("COREDOIT_DEVICE") == "p11" else None
            serve_offline(Session(approve, connect, fixture, capabilities=True))
    else:
        sys.exit(2)
