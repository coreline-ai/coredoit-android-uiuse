"""Private-only MCP stdio transport. No ADB, USB credentials, or public fallback."""
import argparse
import contextlib
import http.client
import json
import re
import ssl
import subprocess

from mcp_smoke import Client
from private_pair import pair
from usb_session import WORKFLOW, ApprovalFailure, Session, serve_offline

TAILSCALE = "/Applications/Tailscale.app/Contents/MacOS/Tailscale"


def endpoint(status):
    if status.get("BackendState") != "Running" or not status.get("Self", {}).get("Online"):
        raise RuntimeError("Mac not connected")
    peers = [p for p in (status.get("Peer") or {}).values()
             if p.get("Online") and p.get("OS") == "android" and
             re.fullmatch(r"coredoit-use(-[0-9]+)?", p.get("HostName", ""))]
    if len(peers) != 1:
        raise RuntimeError("Expected one online Coredoit Android peer")
    name = peers[0]["DNSName"].rstrip(".")
    suffix = status.get("MagicDNSSuffix", "")
    if not suffix or not re.fullmatch(r"coredoit-use(-[0-9]+)?", name.split(".")[0]) or name.partition(".")[2] != suffix:
        raise RuntimeError("Wrong tailnet")
    return Client(443, "https://" + name + "/mcp")


def discover():
    data = subprocess.run([TAILSCALE, "status", "--json"], capture_output=True,
                          check=True, timeout=6).stdout
    return endpoint(json.loads(data))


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


def paired_client(notice):
    client = private_client()
    with contextlib.ExitStack() as stack:
        def show(number):
            proc = stack.enter_context(subprocess.Popen([notice], stdin=subprocess.PIPE,
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, text=True))
            stack.callback(proc.terminate)
            proc.stdin.write(number + "\n")
            proc.stdin.close()
        pair(client, show)
    return client


@contextlib.contextmanager
def connected(client):
    try:
        yield client
    finally:
        client.headers.clear()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--notice")
    mode.add_argument("--probe", action="store_true", help="Check HTTPS, never request pairing")
    parser.add_argument("--workflow", action="store_true", help="Require the exact private four-app switch contract")
    parser.add_argument("--package", action="append", help="Allowed package, repeat for OEM variants")
    parser.add_argument("--scope", choices=("read", "control", "browse"))
    args = parser.parse_args()
    if args.workflow:
        if args.probe or args.package or args.scope:
            parser.error("Workflow is a fixed package and control scope")
        args.package, args.scope = WORKFLOW, "control"
    if args.probe:
        if args.package or args.scope:
            parser.error("Transport probe cannot inspect apps or grants")
        try:
            report = probe()
        except ApprovalFailure as failure:
            raise SystemExit(str(failure)) from None
        print(json.dumps(report))
        raise SystemExit(0 if report["anonymous_status"] == 401 else 1)
    if bool(args.package) != bool(args.scope) or any(
            not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(?:[.][A-Za-z][A-Za-z0-9_]*)+", p)
            for p in args.package or []):
        parser.error("Use --package and --scope together with exact Android package names")
    scope = (frozenset(args.package), args.scope) if args.package else None
    serve_offline(Session(lambda: paired_client(args.notice), connected, private=True,
                          private_scope=scope, workflow=args.workflow, capabilities=True))
