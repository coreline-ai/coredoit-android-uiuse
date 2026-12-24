#!/usr/bin/env python3
"""Prepares this Mac for the private connection: one command instead of building, copying and registering by hand.

python3 tool/setup_mac.py            install, or bring an earlier installation up to date
python3 tool/setup_mac.py --status   show what is installed and registered; changes nothing
python3 tool/setup_mac.py --remove   take it away again

It copies the bridge into this account, prepares the number window and registers the bridge as "coredoit" with the
AI programs it finds, through their own commands. It never connects to a device, approves anything or reads a key.
"""
import argparse
import functools
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

NAME = "coredoit"
MARK = "coredoit-bridge.json"
SOURCE = Path(__file__).resolve().parent / "smoke"
FILES = ("codex_private.py", "private_pair.py", "usb_session.py", "mcp_smoke.py",
         "android_tools.json", "text_tools.json", "visual_tools.json")
TAILSCALE = Path("/Applications/Tailscale.app/Contents/MacOS/Tailscale")
# Without Apple's compiler the number still has to be seen. It reaches osascript on stdin, never as an argument.
PLAIN_NOTICE = """#!/bin/sh
read -r n
case "$n" in [0-9][0-9][0-9][0-9][0-9][0-9]) ;; *) exit 1 ;; esac
exec /usr/bin/osascript - <<END
display dialog "$n" & return & "기기에 뜬 번호와 같을 때만 승인하세요." with title "Coredoit · 안드로이드 연결" buttons {"닫기"} giving up after 32
END
"""


class Problem(Exception):
    """Something the person can act on, in their words."""


def home():
    return Path(os.path.expanduser("~"))


def folder():
    return home() / "Library" / "Application Support" / "Coredoit" / "bridge"


def run(*args, **more):
    try:
        return subprocess.run([str(a) for a in args], capture_output=True, text=True, timeout=90,
                              stdin=subprocess.DEVNULL, **more)
    except (OSError, subprocess.SubprocessError) as fault:
        return subprocess.CompletedProcess(args, 127, "", type(fault).__name__)


def program(name):
    """A command as the person's shell would find it, also when this runs with a shorter PATH."""
    places = [home() / ".local/bin", Path("/opt/homebrew/bin"), Path("/usr/local/bin")]
    return shutil.which(name) or shutil.which(name, path=os.pathsep.join(map(str, places)))


@functools.lru_cache(maxsize=None)
def python():
    """The Mac's own Python stays when others are updated or removed. Without Apple's tools it only offers to install them."""
    system = "/usr/bin/python3"
    fits = Path(system).exists() and run("/usr/bin/xcode-select", "-p").returncode == 0 and run(
        system, "-c", "import sys; sys.exit(sys.version_info < (3, 9))").returncode == 0
    return system if fits else sys.executable


def command(where):
    return [python(), "-B", str(where / "codex_private.py"), "--notice", str(where / "PairNotice")]


def ours(text):
    """Whether an existing entry starts this bridge, from here or registered by hand from the project folder."""
    return "codex_private.py" in text


class Cli:
    """An AI program that keeps its own list and changes it by command."""

    def __init__(self, name, tool, add, show, remove):
        self.name, self.tool, self._add, self._show, self._remove = name, tool, add, show, remove

    def found(self):
        return program(self.tool) is not None

    def entry(self):
        done = run(program(self.tool), *self._show, cwd=home())
        if done.returncode != 0:
            return None
        text = done.stdout + done.stderr
        return next((part for part in self.pick(text)), None)

    def order(self, line):
        return ["--", *line]

    def pick(self, text):
        return [text] if NAME in text else []

    def add(self, line):
        done = run(program(self.tool), *self._add, NAME, *self.order(line), cwd=home())
        if done.returncode != 0:
            raise Problem(f"{self.name} 등록 명령이 실패했습니다.")

    def remove(self):
        done = run(program(self.tool), *self._remove, NAME, cwd=home())
        if done.returncode != 0:
            raise Problem(f"{self.name} 등록을 지우지 못했습니다.")


class Listed(Cli):
    """Its command prints every server, one per line."""

    def pick(self, text):
        plain = re.sub(r"\x1b\[[0-9;]*m", "", text)
        return [line for line in plain.splitlines() if re.match(rf"\W*{NAME}\b(?!-)", line)]


class Gemini(Listed):
    """Takes the command as a word of its own; only what follows it may start with a dash."""

    def order(self, line):
        return [line[0], "--", *line[1:]]


class Desktop:
    """The Claude app reads a file when it starts. Everything else in that file stays as it is."""
    name = "Claude 앱"

    def path(self):
        return home() / "Library" / "Application Support" / "Claude" / "claude_desktop_config.json"

    def found(self):
        return self.path().parent.is_dir()

    def read(self):
        if not self.path().exists():
            return {}
        try:
            data = json.loads(self.path().read_text("utf-8") or "{}")
        except ValueError:
            data = None
        if not isinstance(data, dict) or not isinstance(data.get("mcpServers", {}), dict):
            raise Problem("Claude 앱의 설정 파일을 읽을 수 없어 그대로 두었습니다.")
        return data

    def write(self, data):
        path = self.path().resolve()
        mode = path.stat().st_mode & 0o777 if path.exists() else 0o600
        handle, name = tempfile.mkstemp(dir=path.parent, prefix=".coredoit-")
        try:
            with os.fdopen(handle, "w", encoding="utf-8") as out:
                json.dump(data, out, ensure_ascii=False, indent=2)
                out.write("\n")
            os.chmod(name, mode)
            os.replace(name, path)
        except BaseException:
            os.unlink(name)
            raise

    def entry(self):
        found = self.read().get("mcpServers", {}).get(NAME)
        return None if found is None else json.dumps(found, ensure_ascii=False)

    def add(self, line):
        data = self.read()
        data.setdefault("mcpServers", {})[NAME] = {"command": line[0], "args": line[1:]}
        self.write(data)

    def remove(self):
        data = self.read()
        del data["mcpServers"][NAME]
        self.write(data)


CLIENTS = {
    "claude": Cli("Claude Code", "claude", ["mcp", "add", "--scope", "user"], ["mcp", "get", NAME],
                  ["mcp", "remove", "--scope", "user"]),
    "codex": Cli("Codex", "codex", ["mcp", "add"], ["mcp", "get", NAME], ["mcp", "remove"]),
    "grok": Listed("Grok", "grok", ["mcp", "add", "--scope", "user"], ["mcp", "list"], ["mcp", "remove"]),
    "gemini": Gemini("Gemini CLI", "gemini", ["mcp", "add", "--scope", "user"], ["mcp", "list"],
                     ["mcp", "remove", "--scope", "user"]),
    "claude-app": Desktop(),
}


def installed(where):
    """True for a folder this program made. Anything else of that name is left alone."""
    if not where.exists() and not where.is_symlink():
        return False
    if where.is_symlink() or not (where / MARK).is_file():
        raise Problem(f"{where} 폴더는 이 프로그램이 만든 것이 아니어서 건드리지 않았습니다. 확인한 뒤 옮겨 주세요.")
    return True


def notice(where):
    target = where / "PairNotice"
    compiler = "/usr/bin/swiftc"
    if run("/usr/bin/xcode-select", "-p").returncode == 0 and Path(compiler).exists():
        if run(compiler, SOURCE / "PairNotice.swift", "-o", target).returncode == 0 and target.exists():
            return "번호 창"
    target.write_text(PLAIN_NOTICE, "utf-8")
    target.chmod(0o755)
    return "기본 알림 창(Apple 개발 도구가 없어 간단한 창을 씁니다)"


def place():
    """Built beside the old copy and exchanged at the end, so a failure leaves the old one working."""
    where = folder()
    had = installed(where)
    missing = [name for name in FILES + ("PairNotice.swift",) if not (SOURCE / name).is_file()]
    if missing:
        raise Problem("Coredoit 폴더에 필요한 파일이 없습니다: " + ", ".join(missing))
    where.parent.mkdir(parents=True, exist_ok=True)
    fresh = Path(tempfile.mkdtemp(dir=where.parent, prefix=".bridge-"))
    try:
        for name in FILES:
            shutil.copyfile(SOURCE / name, fresh / name)
        kind = notice(fresh)
        (fresh / MARK).write_text(json.dumps({"madeBy": "tool/setup_mac.py", "files": list(FILES)}) + "\n")
        check = run(command(fresh)[0], "-B", fresh / "codex_private.py", "--help")
        if check.returncode != 0:
            raise Problem("연결 프로그램이 이 Mac의 Python에서 시작되지 않습니다.")
        if had:
            old = Path(tempfile.mkdtemp(dir=where.parent, prefix=".old-"))
            os.replace(where, old / "bridge")
            try:
                os.replace(fresh, where)
            except OSError:
                os.replace(old / "bridge", where)
                raise
            shutil.rmtree(old)
        else:
            os.replace(fresh, where)
    finally:
        if fresh.exists():
            shutil.rmtree(fresh)
    return kind, had


def chosen(only):
    names = [n.strip() for n in only.split(",")] if only else list(CLIENTS)
    unknown = [n for n in names if n not in CLIENTS]
    if unknown:
        raise Problem(f"모르는 이름입니다: {', '.join(unknown)}. 쓸 수 있는 이름: {', '.join(CLIENTS)}")
    return [CLIENTS[n] for n in names]


def register(client, line):
    had = client.entry()
    if had is not None and not ours(had):
        return "그대로 둠 · 같은 이름(coredoit)의 다른 설정이 이미 있습니다"
    if had is not None and line[0] in had and line[2] in had:
        # Kept as it is: the person may have added their own settings to it.
        return "이미 등록됨"
    if had is not None:
        client.remove()
    client.add(line)
    now = client.entry()
    if now is None or not ours(now):
        raise Problem(f"{client.name}에 등록했지만 목록에서 확인되지 않습니다.")
    return "다시 등록함" if had is not None else "등록함"


def each(clients, act):
    """One line per program. One that fails does not keep the others from being done."""
    good = True
    for client in clients:
        if not client.found():
            print(f"  – {client.name}: 이 Mac에 없음")
            continue
        try:
            print(f"  ✓ {client.name}: {act(client)}")
        except (Problem, OSError) as fault:
            good = False
            print(f"  ✗ {client.name}: {fault}")
    return good


def ready():
    if not TAILSCALE.exists():
        return "Tailscale이 없습니다. App Store에서 설치하고 기기와 같은 계정으로 로그인하세요."
    done = run(TAILSCALE, "status", "--json", env=dict(os.environ, TAILSCALE_BE_CLI="1"))
    try:
        state = json.loads(done.stdout).get("BackendState") if done.returncode == 0 else None
    except ValueError:
        state = None
    return None if state == "Running" else "Tailscale이 꺼져 있거나 로그인 전입니다. Tailscale을 열어 기기와 같은 계정으로 로그인하세요."


def install(clients):
    kind, had = place()
    print(f"연결 프로그램을 {'새로 바꿨습니다' if had else '설치했습니다'} · {kind}")
    print("AI 프로그램 등록")
    line = command(folder())
    good = each(clients, lambda client: register(client, line))
    todo = ready()
    print("\n다음에 할 일")
    steps = ([todo] if todo else []) + [
        "기기의 Coredoit에서 앱을 고르고 세션을 시작하세요.",
        "AI 프로그램을 새로 열고 “안드로이드에 연결해줘”라고 말하세요. 처음에는 번호를 비교해 기기에서 승인합니다.",
    ]
    for number, step in enumerate(steps, 1):
        print(f"  {number}. {step}")
    return good


def status(clients):
    where = folder()
    print("연결 프로그램:", "설치됨" if installed(where) else "없음")
    line = " ".join(command(where))

    def tell(client):
        entry = client.entry()
        if entry is None:
            return "등록 안 됨"
        if not ours(entry):
            return "같은 이름의 다른 설정이 있음"
        return "등록됨" if str(where) in entry else "등록됨 · 다른 폴더의 연결 프로그램을 씁니다. 설치 명령을 다시 실행하면 바뀝니다"
    good = each(clients, tell)
    print("Tailscale:", ready() or "연결됨")
    return good and bool(line)


def remove(clients, everything):
    def drop(client):
        entry = client.entry()
        if entry is None:
            return "등록 없음"
        if not ours(entry):
            return "그대로 둠 · 같은 이름의 다른 설정입니다"
        client.remove()
        return "등록을 지움"
    print("AI 프로그램 등록")
    good = each(clients, drop)
    where = folder()
    if not everything:
        print("고른 프로그램의 등록만 지웠습니다. 연결 프로그램은 남아 있습니다.")
    elif not good:
        print("지우지 못한 등록이 있어 연결 프로그램은 남겨 두었습니다.")
    elif installed(where):
        shutil.rmtree(where)
        print("연결 프로그램을 지웠습니다. 기억한 기기의 열쇠는 키체인에 남아 있으며 기기의 ‘기억한 컴퓨터’에서 지우면 쓸 수 없게 됩니다.")
    return good


def main(argv=None):
    parser = argparse.ArgumentParser(description="이 Mac의 AI 프로그램을 Coredoit에 연결할 준비를 합니다.")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--status", action="store_true", help="설치와 등록 상태만 봅니다. 아무것도 바꾸지 않습니다")
    mode.add_argument("--remove", action="store_true", help="등록과 연결 프로그램을 지웁니다")
    parser.add_argument("--only", metavar="이름,이름", help="이 프로그램에만 적용합니다: " + ", ".join(CLIENTS))
    args = parser.parse_args(argv)
    try:
        if sys.platform != "darwin":
            raise Problem("지금은 Mac에서만 쓸 수 있습니다.")
        if sys.version_info < (3, 9):
            raise Problem("Python 3.9 이상이 필요합니다.")
        clients = chosen(args.only)
        done = status(clients) if args.status else remove(clients, not args.only) if args.remove else install(clients)
    except Problem as fault:
        raise SystemExit(str(fault)) from None
    raise SystemExit(0 if done else 1)


if __name__ == "__main__":
    main()
