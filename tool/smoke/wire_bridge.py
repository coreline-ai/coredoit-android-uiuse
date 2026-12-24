"""Test side only: the stdio bridge as it is, talking to the stand-in device of network/wire on this computer.

The bridge accepts nothing but Tailscale's certificates, so the one place where it opens a connection is led to a
plain port here, and the number is replaced by a question to the stand-in. Everything else is the product's code.
"""
import http.client
import sys

import mcp_smoke
from codex_private import connected
from mcp_smoke import Client
from usb_session import ApprovalFailure, Session, serve_offline

PORT = int(sys.argv[1])


def opened(host, port, timeout, context):
    assert (host, port) == ("phone.tail.ts.net", 443)
    return http.client.HTTPConnection("127.0.0.1", PORT, timeout=timeout)


def grant():
    conn = http.client.HTTPConnection("127.0.0.1", PORT, timeout=5)
    try:
        conn.request("GET", "/lab/grant")
        token = conn.getresponse().read().decode()
    except OSError:
        raise ApprovalFailure("private_peer") from None
    finally:
        conn.close()
    if not token:
        raise ApprovalFailure("private_grant")
    client = Client(443, "https://phone.tail.ts.net/mcp")
    client.headers["Authorization"] = "Bearer " + token
    return client


mcp_smoke.http.client.HTTPSConnection = opened
serve_offline(Session(grant, connected, private=True, capabilities=True))
