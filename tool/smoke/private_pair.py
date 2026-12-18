"""Private Tailnet client. Pairing never reads Android credentials over USB."""
import http.client
import re
import ssl
from mcp_smoke import Client


def pair(client, show_number):
    if not client.host:
        raise ValueError("Tailnet HTTPS required")

    def post(value):
        connection = http.client.HTTPSConnection(client.host, 443, timeout=35,
                                                 context=ssl.create_default_context())
        try:
            connection.request("POST", "/pair", b"", {"X-Coredoit-Pair": value})
            with connection.getresponse() as response:
                if response.status != 200:
                    raise PermissionError(f"Private pairing HTTP {response.status}")
                return response.read(80).decode("ascii").strip()
        finally:
            connection.close()

    start = re.fullmatch(r"([A-Za-z0-9_-]{43}) ([0-9]{6})", post("begin"))
    if not start:
        raise ValueError("Invalid pairing challenge")
    show_number(start[2])
    token = post(start[1])
    if not re.fullmatch(r"[A-Za-z0-9_-]{22}", token):
        raise PermissionError("Invalid grant")
    client.headers["Authorization"] = "Bearer " + token


if __name__ == "__main__":
    import argparse
    parser = argparse.ArgumentParser()
    parser.add_argument("--tailnet", required=True)
    args = parser.parse_args()
    client = Client(443, args.tailnet)
    pair(client, lambda number: print("태블릿의 번호와 비교하세요", number, flush=True))
    print("MCP", client.run(), "OK")
