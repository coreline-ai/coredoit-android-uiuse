"""Project-local stdio to K8 MCP bridge. No device access until android_connect."""
import contextlib
import json
import os
from pathlib import Path
import re
import select
import shutil
import subprocess
import sys

from mcp_smoke import Client, VERSIONS

SERIAL_FILE = Path(__file__).resolve().parents[2] / ".codex" / "k8-serial"
SERIAL = os.getenv("COREDOIT_K8_SERIAL") or (SERIAL_FILE.read_text().strip() if SERIAL_FILE.exists() else "")
if not re.fullmatch(r"[A-Za-z0-9_-]+", SERIAL):
    raise RuntimeError("Set COREDOIT_K8_SERIAL or .codex/k8-serial")

ADB = [shutil.which("adb") or os.path.expanduser("~/.local/bin/adb"),
       "-P", "5041", "-s", SERIAL]
FIX = ["run-as", "com.coredoit.fixture"]


def adb(*args, timeout=12):
    return subprocess.check_output(ADB + list(args), timeout=timeout, stdin=subprocess.DEVNULL,
                                   stderr=subprocess.DEVNULL).decode().strip()


def check_device():
    if adb("shell", "getprop", "ro.product.model") != "IM-H842":
        raise RuntimeError("K8 required")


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
    check_device()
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
                reply["error"] = dict(code=-32000, message="Check K8 session and permissions")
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
    cmd = ADB + ["shell", "am", "instrument", "-w", "-e", "class",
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
    if sys.argv[1:] == ["--verify-fixture"]:
        verify()
    elif len(sys.argv) == 1:
        if os.environ.get("COREDOIT_MCP_TOKEN"):
            serve(os.environ.pop("COREDOIT_MCP_TOKEN"))
        else:
            from usb_session import Session, request_grant, serve_offline

            def approve():
                check_device()
                return request_grant(adb)

            serve_offline(Session(approve, connect))
    else:
        sys.exit(2)
