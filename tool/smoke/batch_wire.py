"""Private loopback contract driven by BatchBridgeTest, not a device runner."""
import contextlib
import json
import sys

from mcp_smoke import Client
from usb_session import Session, serve_offline


def main(port, mode):
    client = Client(port)
    client.headers["Origin"] = f"http://127.0.0.1:{port}"
    client.headers["Authorization"] = "Bearer " + input()
    grants = iter([client])
    profile = (dict(launch_only=True) if mode == "launch" else
               dict(private_scope=(frozenset(["org.example.reader"]), mode), batch=True))
    bridge = Session(lambda: next(grants), contextlib.nullcontext, private=True,
                     capabilities=True, **profile)

    def call(name, ident, **args):
        result = bridge.call({"name": "android_" + name, "arguments": args}, ident)
        if result.get("isError"):
            raise RuntimeError("bridge rejected " + name)
        return json.loads(result["content"][0]["text"])

    try:
        status = call("connect", 3)
        if mode == "launch":
            assert status["launchOnly"] and not status["canReadScreen"]
            assert call("current_app", 4) == {"inScope": False}
            assert len(call("list_apps", 5)["apps"]) == 2
            assert len(call("find_app", 6, query="reader")["apps"]) == 2
            match, = call("find_app", 7, query="example.home")["apps"]
            assert bridge.call({"name": "android_screen"}, 8)["isError"]
            assert bridge.call({"name": "android_open_app", "arguments": {"package": "other.app"}}, 9)["isError"]
            assert call("open_app", 10, package=match["package"])["outcome"] == "sent"
            assert call("current_app", 11)["package"] == match["package"]
            assert call("end_batch", 12)["outcome"] == "batch_revoked"
            return
        if mode == "collect":
            assert not status["canRequestImage"] and not status["canControl"]
            screen = call("screen", 4)
            node = next(n for n in screen["nodes"] if "scroll" in n["actions"])
            first = call("collect_text", 5, snapshotId=screen["snapshotId"], nodeId=node["id"],
                         direction="forward", maxScrolls=1)
            more = call("collect_next", 6, collectionId=first["collectionId"], cursor=first["cursor"])
            assert first["items"] + more["items"] == [f"row-{i}" for i in range(5)]
            assert "row-4" in call("observe", 7)["text"]
            assert call("end_batch", 8)["outcome"] == "batch_revoked"
            return
        assert status["repeatRead"] and not status["canRequestImage"]
        assert status["canScroll"] == (mode == "scroll")
        first = call("screen", 4)
        second = call("screen", 5)
        assert first["snapshotId"] != second["snapshotId"]
        assert bridge.call({"name": "android_frame"}, 6)["isError"]
        print("before-expiry", flush=True)
        if input() != "advance":
            raise RuntimeError("missing clock advance")
        bridge.next_read = 0
        assert call("screen", 7)["snapshotId"] != second["snapshotId"]
        if mode == "read":
            assert call("end_batch", 8)["outcome"] == "batch_revoked"
        else:
            # Kotlin closed stdin after advancing the clock: exercise actual stdio EOF.
            serve_offline(bridge)
        if bridge.client is not None:
            raise RuntimeError("client remained connected")
    finally:
        bridge.finish()


if __name__ == "__main__":
    main(int(sys.argv[1]), sys.argv[2])
