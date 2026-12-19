"""One P11 preparation step per invocation. Never answer a prompt or read a code."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess

import codex_usb as usb

PKG = "com.coredoit.coredoit_android_use"
APK = Path(__file__).resolve().parents[2] / "build/p11-network/app/outputs/apk/debug/app-debug.apk"


def require_idle(shell):
    windows = shell("dumpsys", "window")
    if "mCurrentFocus=" not in windows or "CoredoitFixture:" in windows:
        raise RuntimeError("Unknown focus or pending Fixture dialog")
    if sum("Window #" in line and PKG in line for line in windows.splitlines()) > 1:
        raise RuntimeError("Management dialog already open")
    sockets = shell("ss", "-ltn")
    names = shell("ps", "-A", "-o", "NAME")
    if not sockets or not names or ":8787" in sockets or "libcoredoit_tsnet" in names:
        raise RuntimeError("Network session active or unavailable")


def installed(shell):
    path = shell("pm", "path", PKG).strip()
    if not re.fullmatch(r"package:/data/app/[a-zA-Z0-9_./=~-]+/base\.apk", path):
        raise RuntimeError("Unexpected package path")
    return shell("sha256sum", path[8:]).split()[0]


def setup(adb, step, sha, previous=None):
    def shell(*args):
        return adb("shell", *args)

    if step not in ("install", "prompt", "search-prompt") or not re.fullmatch("[a-f0-9]{64}", sha):
        raise RuntimeError("Invalid preparation request")
    if installed(shell) != (previous if step == "install" else sha):
        raise RuntimeError("Unexpected installed APK")
    require_idle(shell)
    if step == "install":
        if "Success" not in adb("install", "-r", str(APK), timeout=120) or installed(shell) != sha:
            raise RuntimeError("APK update not verified")
        return "installed"  # Never fall through to an activity launch.
    action = "com.coredoit.PREPARE_PUBLIC_FIXTURE"
    if step == "search-prompt":
        action += "_SEARCH"
    result = shell("am", "start", "-W", "-n", PKG + "/.MainActivity", "-a", action)
    if "Status: ok" not in result:
        raise RuntimeError("Activity unavailable")
    return "requested"  # Not evidence of consent, a session or a token.


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("step", choices=["install", "prompt", "search-prompt"])
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--previous")
    args = parser.parse_args()
    os.environ["COREDOIT_DEVICE"] = "p11"
    os.environ.pop("COREDOIT_P11_SERIAL", None)
    try:
        if hashlib.sha256(APK.read_bytes()).hexdigest() != args.sha256:
            raise RuntimeError("Build hash mismatch")
        usb.check_device()
        print(setup(usb.adb, args.step, args.sha256, args.previous))
    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
        raise SystemExit(str(error) if isinstance(error, RuntimeError) else "Preparation failed")
