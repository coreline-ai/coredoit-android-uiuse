"""Read-only P11 debug diagnostics; never attach UI automation or request a grant."""
import argparse
import json
import os
import re
import subprocess

import codex_usb as usb

STATES = frozenset("""
idle starting login login_timeout login_error approval approval_timeout
verifying connected error https_error certificate_error setup funnel_policy
""".split())

FIXTURE_EVENTS = frozenset("""
FORM CODE_READY PAIRED APPROVED REDIRECT TOKEN AUTHENTICATED REVOKED
AUTHORIZE_REJECTED EXCHANGE_REJECTED status_OK status_DENIED status_FAILED
screen_OK screen_DENIED screen_FAILED
type_SENT click_SENT type_NOT_CONFIRMED click_NOT_CONFIRMED
type_PENDING click_PENDING type_DENIED click_DENIED
""".split())


def read_status(shell, fixture_events=False):
    package = "com.coredoit.coredoit_android_use"
    pid = shell("pidof", package).strip()
    if not pid.isdigit():
        raise RuntimeError("No unique P11 management process")
    lines = shell("logcat", "-d", "--pid=" + pid, "-s", "CoredoitNet:I", "-v", "raw")
    stages = [s for s in lines.splitlines() if s in STATES]
    windows = shell("dumpsys", "window").splitlines()
    result = {
        "last_debug_event": stages[-1] if stages else "unknown",
        "local_listener": any(part.endswith(":8787") for line in shell("ss", "-ltn").splitlines()
                              for part in line.split()[3:4]),
        "network_process": "libcoredoit_tsnet" in shell("ps", "-A", "-o", "NAME"),
        "manager_focus": any(package in line and "mCurrentFocus=" in line
                             for line in windows),
    }
    if fixture_events:
        # Process history only. Never infer a live grant from a previous event.
        events = shell("logcat", "-d", "--pid=" + pid, "-s", "CoredoitOAuth:I",
                       "CoredoitRead:I", "-v", "raw")
        result["process_events"] = [s for s in events.splitlines() if s in FIXTURE_EVENTS][-40:]
        prompt = re.search(r"CoredoitFixture:(CONSENT|CONNECTING|CODE|REVIEW|EXCHANGE|ACTION)(?=[}\s]|$)",
                           next((s for s in windows if "mCurrentFocus=" in s), ""))
        result["fixture_prompt"] = prompt[1] if prompt else None
        result["manager_focus"] |= prompt is not None
        result["fixture_focus"] = any("com.coredoit.fixture/" in line and "mCurrentFocus=" in line
                                      for line in windows)
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--fixture-events", action="store_true")
    args = parser.parse_args()
    os.environ["COREDOIT_DEVICE"] = "p11"
    os.environ.pop("COREDOIT_P11_SERIAL", None)
    try:
        usb.check_device()
        print(json.dumps(read_status(lambda *parts: usb.adb("shell", *parts), args.fixture_events)))
    except (OSError, RuntimeError, subprocess.SubprocessError):
        raise SystemExit("P11 diagnostic unavailable")
