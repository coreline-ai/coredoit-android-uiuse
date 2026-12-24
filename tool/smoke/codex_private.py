"""Private-only MCP stdio transport. No ADB, USB credentials, or public fallback."""
import argparse
import contextlib
import http.client
import json
import os
import re
import plistlib
from pathlib import Path
import socket
import ssl
import subprocess
import sys

from mcp_smoke import Client
from private_pair import Registration, pair
from usb_session import WORKFLOW, ApprovalFailure, Session, serve_offline

TAILSCALE = "/Applications/Tailscale.app/Contents/MacOS/Tailscale"


class OfflinePeers(RuntimeError):
    """No online candidate. Only a pinned connection may treat this as transient."""

    def __init__(self, status):
        super().__init__("No online Coredoit Android peer")
        suffix = status.get("MagicDNSSuffix")
        self.known = {(status["Self"].get("ID"), p.get("ID"), p["DNSName"].rstrip("."))
                      for p in (status.get("Peer") or {}).values()
                      if p.get("OS") == "android" and p.get("Online") is False and
                      re.fullmatch(r"coredoit-use(-[0-9]+)?", p.get("HostName", "")) and
                      p.get("DNSName", "").rstrip(".").partition(".")[2] == suffix}


class MacOffline(RuntimeError):
    """This Mac itself has no tailnet right now, which says nothing about the peer."""


def endpoint(status, pinned=None):
    """The one Coredoit device online. For an approved connection [pinned] names it: other devices do not matter."""
    if status.get("BackendState") != "Running" or not status.get("Self", {}).get("Online"):
        raise MacOffline("Mac not connected")
    peers = [p for p in (status.get("Peer") or {}).values()
             if p.get("Online") and p.get("OS") == "android" and
             re.fullmatch(r"coredoit-use(-[0-9]+)?", p.get("HostName", ""))]
    if pinned is not None:
        peers = [p for p in peers if (p.get("ID"), p.get("DNSName", "").rstrip(".")) == tuple(pinned[1:])]
    if not peers:
        raise OfflinePeers(status)
    if len(peers) != 1:
        raise RuntimeError("Expected one online Coredoit Android peer")
    name = peers[0]["DNSName"].rstrip(".")
    suffix = status.get("MagicDNSSuffix", "")
    if not suffix or not re.fullmatch(r"coredoit-use(-[0-9]+)?", name.split(".")[0]) or name.partition(".")[2] != suffix:
        raise RuntimeError("Wrong tailnet")
    client = Client(443, "https://" + name + "/mcp")
    client.peer_identity = (status["Self"].get("ID"), peers[0].get("ID"), name)
    return client


def require_usb_absent(serial_file):
    """macOS test-only precondition. Never invoke ADB or emit a serial number."""
    if not serial_file:
        return
    try:
        serial = Path(serial_file).read_text().strip()
        if not re.fullmatch(r"[a-zA-Z0-9_.:-]{4,128}", serial):
            raise ValueError()
        raw = subprocess.run(["/usr/sbin/ioreg", "-p", "IOUSB", "-a", "-l"],
                             capture_output=True, check=True, timeout=5).stdout
        nodes = plistlib.loads(raw)
        if isinstance(nodes, dict):
            nodes = [nodes]
        if not isinstance(nodes, list) or not nodes or not nodes[0].get("IORegistryEntryChildren"):
            raise ValueError()
        while nodes:
            node = nodes.pop()
            if serial in (node.get("USB Serial Number"), node.get("kUSBSerialNumberString")):
                raise ApprovalFailure("usb_present")
            nodes.extend(node.get("IORegistryEntryChildren", []))
    except ApprovalFailure:
        raise
    except (ValueError, AttributeError, TypeError, OSError, subprocess.SubprocessError, plistlib.InvalidFileException):
        raise ApprovalFailure("usb_unknown") from None


def pin_peer(client, serial_file=None):
    # Never send the approved bearer to a different machine reusing a DNS label.
    identity = client.peer_identity
    if not all(isinstance(value, str) and value for value in identity):
        raise ApprovalFailure("private_peer")

    def check(kept=False):
        require_usb_absent(serial_file)
        if kept:
            return
        try:
            current = discover(timeout=10, pinned=identity).peer_identity
        except (MacOffline, OSError, subprocess.SubprocessError):
            # The check itself could not run: nothing was sent, and no other machine was seen.
            raise ConnectionAbortedError("Peer check unavailable") from None
        except OfflinePeers as exc:
            if identity in exc.known:
                raise ConnectionAbortedError("Pinned peer offline") from None
            raise ApprovalFailure("private_peer") from None
        if current != identity:
            raise ApprovalFailure("private_peer")
    client.check_peer = check


def discover(timeout=20, pinned=None):
    # A busy Mac has taken over 6 seconds; giving up here would waste a number the owner just approved.
    # Started by an AI program outside a terminal, Tailscale would open as an app and never answer.
    data = subprocess.run([TAILSCALE, "status", "--json"], capture_output=True, check=True, timeout=timeout,
                          stdin=subprocess.DEVNULL, env=dict(os.environ, TAILSCALE_BE_CLI="1")).stdout
    return endpoint(json.loads(data), pinned)


def private_client():
    try:
        return discover()
    except (OSError, subprocess.SubprocessError, RuntimeError, ValueError, KeyError):
        raise ApprovalFailure("private_peer") from None


def probe():
    """Check the transport only. A 401 cannot prove a grant or a focused dialog."""
    client = private_client()
    conn = http.client.HTTPSConnection(client.host, 443, timeout=5,
                                      context=ssl.create_default_context())
    try:
        conn.request("POST", "/mcp", b"{}", {"Content-Type": "application/json"})
        with conn.getresponse() as response:
            return {"https": True, "anonymous_status": response.status,
                    "approval_requested": False}
    except ssl.SSLError:
        raise ApprovalFailure("private_tls") from None
    except (OSError, http.client.HTTPException):
        raise ApprovalFailure("private_transport") from None
    finally:
        conn.close()


def paired_client(notice, serial_file=None):
    require_usb_absent(serial_file)
    client = private_client()
    pin_peer(client, serial_file)
    with contextlib.ExitStack() as stack:
        def show(number):
            proc = stack.enter_context(subprocess.Popen([notice], stdin=subprocess.PIPE,
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, text=True))
            stack.callback(proc.terminate)
            proc.stdin.write(number + "\n")
            proc.stdin.close()
        pair(client, show, Registration(client.peer_identity[1]), socket.gethostname().split(".")[0])
    return client


@contextlib.contextmanager
def connected(client):
    try:
        yield client
    finally:
        client.headers.clear()
        client.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--notice")
    mode.add_argument("--probe", action="store_true", help="Check HTTPS, never request pairing")
    mode.add_argument("--forget", action="store_true",
                      help="Delete the remembered devices of this Mac. The next connection asks for a number.")
    parser.add_argument("--require-usb-absent", metavar="SERIAL_FILE", help="macOS hardware precondition; no ADB")
    parser.add_argument("--workflow", action="store_true", help="Require the exact private four-app switch contract")
    parser.add_argument("--package", action="append", help="Allowed package, repeat for OEM variants")
    parser.add_argument("--scope", choices=("read", "control", "browse", "scroll", "collect"))
    parser.add_argument("--batch", action="store_true",
                        help="One private app for the stdio lifetime. Default read; disconnect/EOF revokes the device session.")
    parser.add_argument("--launch-only", action="store_true", help="Search and open only device-approved apps. No screen access.")
    args = parser.parse_args()
    if args.forget:
        if len(sys.argv) != 2:
            parser.error("--forget takes no other option")
        try:
            print(f"이 Mac에서 기억한 기기 {Registration.forget()}대를 지웠습니다. 기기의 기억한 컴퓨터 목록에서도 이 컴퓨터를 지우세요.")
        except ApprovalFailure:
            raise SystemExit("키체인에서 지우지 못했습니다. 키체인을 잠금 해제한 뒤 다시 실행하세요.") from None
        raise SystemExit(0)
    if args.launch_only and (args.probe or args.package or args.scope or args.workflow or args.batch):
        parser.error("--launch-only uses a separate device-approved list and no screen scope")
    if args.scope == "collect" and not args.batch:
        parser.error("Text collection requires --batch")
    if args.batch:
        if args.probe or args.workflow or len(args.package or []) != 1 or args.scope == "control":
            parser.error("--batch needs one --package and read, scroll, collect or visual browse")
        args.scope = args.scope or "read"
    if args.workflow:
        if args.probe or args.package or args.scope:
            parser.error("Workflow is a fixed package and control scope")
        args.package, args.scope = WORKFLOW, "control"
    if args.probe:
        if args.package or args.scope:
            parser.error("Transport probe cannot inspect apps or grants")
        try:
            require_usb_absent(args.require_usb_absent)
            report = probe()
            if args.require_usb_absent:
                report["usbEnumerated"] = False
        except ApprovalFailure as failure:
            raise SystemExit(str(failure)) from None
        print(json.dumps(report))
        raise SystemExit(0 if report["anonymous_status"] == 401 else 1)
    if bool(args.package) != bool(args.scope) or any(
            not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(?:[.][A-Za-z][A-Za-z0-9_]*)+", p)
            for p in args.package or []):
        parser.error("Use --package and --scope together with exact Android package names")
    scope = (frozenset(args.package), args.scope) if args.package else None
    serve_offline(Session(lambda: paired_client(args.notice, args.require_usb_absent), connected, private=True,
                          private_scope=scope, workflow=args.workflow, capabilities=True, batch=args.batch, launch_only=args.launch_only))
