"""Run after adb forward tcp:8787 tcp:8787. Default checks tools and reads the
authorized foreground app without making inputs. Use --fixture only for an active test."""
import argparse
import getpass
import http.client
import json
import re
import ssl
import sys
import time
import warnings

FIXTURE_PACKAGE = "com.coredoit.fixture"
TOOLS = ("status", "list_apps", "open_app", "home", "back", "find", "screen",
         "wait", "type", "click", "scroll", "long_click", "swipe")
VERSIONS = ("2025-11-25", "2025-06-18", "2025-03-26")


def messages(response):
    mime = response.getheader("Content-Type", "").split(";")[0].strip().lower()
    if mime == "application/json":
        yield json.load(response)
    elif mime == "text/event-stream":
        # Stop reading on a matching response even if the server keeps SSE open.
        data = []
        for line in response:
            line = line.decode().rstrip("\r\n")
            if not line:
                if data and any(data):
                    yield json.loads("\n".join(data))
                data.clear()
            elif line.startswith("data:"):
                data.append(line[5:].lstrip(" "))
    else:
        raise ValueError(f"Unexpected response type {mime!r}")


class ToolError(ValueError):
    def __init__(self, action, code):
        self.code = code
        super().__init__(f"{action}: {code}")


class Client:
    def __init__(self, port, tailnet=None):
        self.host = None
        self.check_peer = None
        if tailnet is not None:
            match = re.fullmatch(r"https://([a-z0-9-]{1,63}\.[a-z0-9-]{1,63}\.ts\.net)/mcp", tailnet)
            if not match:
                raise ValueError("Use the exact Tailnet HTTPS URL displayed by the phone")
            self.host = match.group(1)
        self.port = port
        self.headers = {
            "Origin": "http://127.0.0.1:8787",
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
        }

        if self.host:
            del self.headers["Origin"]

    def request(self, method, params, request_id=None):
        if self.check_peer is not None:
            self.check_peer()
        payload = {"jsonrpc": "2.0", "method": method, "params": params}
        if request_id is not None:
            payload["id"] = request_id
        tool = params.get("name") if method == "tools/call" else None
        reviewed = tool in {"android_frame", "android_tap", "android_long_press", "android_swipe_at",
                            "android_drag", "android_scroll_at", "android_text_select", "android_text_copy"}
        if self.host:
            conn = http.client.HTTPSConnection(self.host, 443, timeout=80 if reviewed else 30, context=ssl.create_default_context())
        else:
            batch = method == "tools/call" and params.get("name") == "android_collect_next"
            conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=80 if reviewed else 25 if batch else 10)
        try:
            conn.request("POST", "/mcp", json.dumps(payload), self.headers)
            with conn.getresponse() as response:
                if request_id is None and response.status == 202:
                    return
                if response.status != 200 or request_id is None:
                    raise ValueError(f"{method}: unexpected HTTP {response.status}")
                if method == "initialize":
                    session = response.getheader("Mcp-Session-Id")
                    if session:
                        self.headers["Mcp-Session-Id"] = session
                for msg in messages(response):
                    if msg.get("id") == request_id:
                        if msg.get("jsonrpc") != "2.0" or "error" in msg:
                            error = msg.get("error") if isinstance(msg.get("error"), dict) else {}
                            raise ValueError(f"{method}: invalid or failed RPC "
                                             f"code={error.get('code')} {str(error.get('message'))[:160]}")
                        return msg["result"]
                raise ValueError(f"{method}: missing response for id {request_id}")
        finally:
            conn.close()

    def run(self, fixture=False, rounds=1):
        init = self.request("initialize", {
            "protocolVersion": VERSIONS[0],
            "clientInfo": {"name": "coredoit-smoke", "version": "0.1.0"},
            "capabilities": {},
        }, 1)
        version = init["protocolVersion"]
        if version not in VERSIONS:
            raise ValueError(f"Unsupported negotiated version {version!r}")
        self.headers["MCP-Protocol-Version"] = version
        self.request("notifications/initialized", {})
        tools = self.request("tools/list", {}, 2)["tools"]
        names = ["android_" + action for action in TOOLS]
        if sorted(tool["name"] for tool in tools) != sorted(names):
            raise ValueError("Expected exactly thirteen Android tools")
        probe = Probe(self, fixture)
        self.screen_skipped = False
        if fixture:
            probe.run(rounds)
        else:
            # Only the server knows the active package. It must reject any
            # read outside the selected app before disclosing screen contents.
            try:
                probe.call("screen")
            except ToolError as exc:
                if exc.code not in ("blocked_app", "wrong_target"):
                    raise
                self.screen_skipped = True
        return version


class Probe:
    def __init__(self, client, fixture):
        self.client = client
        self.sequence = 2
        self.fixture = fixture
        status = self.call("status")
        self.package = status["package"]
        if not isinstance(self.package, str) or not self.package.strip():
            raise ValueError("No selected app")
        if self.call("list_apps")["apps"] != [{"package": self.package, "label": status["label"]}]:
            raise ValueError("Expected only the selected app")
        if fixture and (self.package != FIXTURE_PACKAGE or status["canControl"] is not True):
            raise ValueError("Fixture control requires a grant for com.coredoit.fixture")

    def call(self, action, **args):
        self.sequence += 1
        result = self.client.request("tools/call", {
            "name": "android_" + action, "arguments": args,
        }, self.sequence)
        texts = [item["text"] for item in result["content"] if item["type"] == "text"]
        if len(texts) != 1:
            raise ValueError(f"{action}: invalid tool response")
        data = json.loads(texts[0])
        if data.get("errorCode") or result.get("isError"):
            raise ToolError(action, data.get("errorCode") or "tool error")
        if action in ("status", "list_apps"):
            return data
        if action in ("screen", "wait"):
            if data["package"] != self.package or (self.fixture and data["truncated"]):
                raise ValueError("Unexpected package or incomplete screen")
            if not data["snapshotId"] or not isinstance(data["nodes"], list):
                raise ValueError("Malformed screen")
            if action == "wait" and not any(n["text"] == args["text"] for n in data["nodes"]):
                raise ValueError("Wait returned an unexpected screen")
        elif data.get("outcome") != "sent":
            raise ValueError(f"{action}: delivery not confirmed")
        return data

    def settled(self, before=None):
        # Only retry observations. Never replay a click, input or scroll.
        previous = None
        for _ in range(20):
            time.sleep(0.15)
            try:
                current = self.call("screen")
            except ToolError as exc:
                if exc.code != "stale_snapshot":
                    raise
                previous = None
                continue
            if (previous and current["revision"] == previous["revision"]
                    and current["nodes"] == previous["nodes"]
                    and (not before or current["nodes"] != before["nodes"])):
                return current
            previous = current
        raise ValueError("Screen did not settle or scroll made no progress")

    def act(self, screen, action, label=None, **args):
        if not self.fixture or self.package != FIXTURE_PACKAGE or screen["package"] != FIXTURE_PACKAGE:
            raise ValueError("Refusing input outside the fixture")
        targets = [n for n in screen["nodes"] if action in n["actions"]
                   and (label is None or n["text"] == label)]
        if len(targets) != 1:
            raise ValueError(f"{action}: missing or ambiguous target")
        self.call(action, snapshotId=screen["snapshotId"], nodeId=targets[0]["id"], **args)

    def wait_text(self, text):
        for attempt in range(4):
            try:
                return self.call("wait", text=text)
            except ToolError as exc:
                if exc.code != "stale_snapshot" or attempt == 3:
                    raise
                time.sleep(0.2)

    def run(self, rounds):
        target = "바다 연구소 · 부산"
        screen = self.settled()
        for count in range(rounds):
            if count:
                self.act(screen, "click", "다시 검색")
                screen = self.settled()
                orders = [n["text"] for n in screen["nodes"] if n["text"] in ("기본 순서", "역순")]
                if len(orders) != 1:
                    raise ValueError("Could not determine list order")
                self.act(screen, "click", "정렬 전환")
                self.wait_text("역순" if orders[0] == "기본 순서" else "기본 순서")
                screen = self.settled()
            self.act(screen, "type", text="바다")
            self.wait_text("검색 결과")
            screen = self.settled()
            for _ in range(32):
                if any(n["text"] == target and "click" in n["actions"] for n in screen["nodes"]):
                    break
                self.act(screen, "scroll", direction="forward")
                screen = self.settled(before=screen)
            self.act(screen, "click", target)
            self.wait_text("BUSAN-02")
            screen = self.settled()
            if not any(n["text"] == "BUSAN-02" for n in screen["nodes"]):
                raise ValueError("Incorrect detail screen")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    target = parser.add_mutually_exclusive_group()
    target.add_argument("--port", type=int, default=8787)
    target.add_argument("--tailnet", help="Exact https://device.tailnet.ts.net/mcp URL shown on phone")
    parser.add_argument("--auth", action="store_true", help="Prompt for the phone session token")
    parser.add_argument("--fixture", action="store_true", help="Operate the foreground test app")
    parser.add_argument("--rounds", type=int, default=1, help="Fixture iterations, alternating order")
    args = parser.parse_args()
    if not 1 <= args.port <= 65535:
        parser.error("Port must be in 1..65535")
    if not 1 <= args.rounds <= 10 or (args.rounds != 1 and not args.fixture):
        parser.error("Use --fixture with 1..10 rounds")
    try:
        client = Client(args.port, args.tailnet)
        if args.auth or args.tailnet:
            with warnings.catch_warnings():
                warnings.simplefilter("error", getpass.GetPassWarning)
                try:
                    token = getpass.getpass("Session token: ").strip()
                except (getpass.GetPassWarning, EOFError):
                    sys.exit("FAIL: --auth requires a terminal with hidden input")
            if not token or not all(c.isascii() and (c.isalnum() or c in "-_") for c in token):
                sys.exit("FAIL: invalid token format")
            client.headers["Authorization"] = f"Bearer {token}"
        version = client.run(args.fixture, args.rounds)
    except (http.client.HTTPException, OSError, ValueError, KeyError, TypeError, AttributeError) as exc:
        sys.exit(f"FAIL: {exc}")
    check = f"BUSAN-02 × {args.rounds}" if args.fixture else "android_screen (read only)"
    if client.screen_skipped:
        check = "SKIP android_screen (selected app not foreground)"
    print(f"PASS: MCP {version} · 13 tools · status · list_apps · {check}")


if __name__ == "__main__":
    main()
