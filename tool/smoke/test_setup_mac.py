"""The one-command Mac setup, always in a home folder of its own with stand-ins for the AI programs."""
import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import setup_mac

# Keeps its list in one file and answers like the real programs: get/list, add, remove.
STAND_IN = '''#!/usr/bin/python3 -IS
import json, os, sys
name = os.path.basename(sys.argv[0]); path = os.path.expanduser("~/" + name + ".json")
data = json.load(open(path)) if os.path.exists(path) else {}
words = sys.argv[2:]; act = words.pop(0)
if words[:1] == ["--scope"]: words = words[2:]
if act == "get":
    if words[0] not in data: sys.exit(1)
    print(words[0], " ".join(data[words[0]]))
elif act == "list":
    for key in data: print("\\x1b[32m\\u25cb\\x1b[0m " + key + ": " + " ".join(data[key]))
elif act == "add":
    if os.path.exists(os.path.expanduser("~/" + name + ".broken")): sys.exit(1)
    if name == "gemini":
        if words[1] == "--" or words[2] != "--": sys.exit(1)
        words = [words[0]] + [words[1]] + words[3:]
    elif words[1] != "--": sys.exit(1)
    else: words = [words[0]] + words[2:]
    if words[0] in data: sys.exit(1)
    data[words[0]] = words[1:]; json.dump(data, open(path, "w"))
elif act == "remove":
    del data[words[0]]; json.dump(data, open(path, "w"))
'''


@unittest.skipUnless(sys.platform == "darwin", "Mac only")
class SetupMac(unittest.TestCase):
    def setUp(self):
        box = tempfile.TemporaryDirectory()
        self.addCleanup(box.cleanup)
        self.home = Path(box.name).resolve() / "홈 폴더"
        self.bin = self.home / ".local/bin"
        self.bin.mkdir(parents=True)
        env = patch.dict(os.environ, {"HOME": str(self.home), "PATH": f"{self.bin}:/usr/bin:/bin"})
        env.start()
        self.addCleanup(env.stop)
        # The compiler is slow and its result is not what these tests are about.
        built = patch.object(setup_mac, "notice", side_effect=self.panel)
        built.start()
        self.addCleanup(built.stop)

    @staticmethod
    def panel(where):
        (where / "PairNotice").write_text(setup_mac.PLAIN_NOTICE)
        (where / "PairNotice").chmod(0o755)
        return "번호 창"

    def have(self, *names):
        for name in names:
            (self.bin / name).write_text(STAND_IN)
            (self.bin / name).chmod(0o755)

    def kept(self, name):
        path = self.home / f"{name}.json"
        return json.loads(path.read_text()) if path.exists() else {}

    def go(self, *args):
        out = io.StringIO()
        with contextlib.redirect_stdout(out), self.assertRaises(SystemExit) as end:
            setup_mac.main(list(args))
        return end.exception.code, out.getvalue()

    def test_installs_registers_and_takes_away_again(self):
        self.have("claude", "codex", "grok", "gemini")
        code, said = self.go()
        self.assertEqual(code, 0, said)
        self.assertEqual(said.count("등록함"), 4)
        self.assertIn("Claude 앱: 이 Mac에 없음", said)
        where = setup_mac.folder()
        for name in ("claude", "codex", "grok", "gemini"):
            line = self.kept(name)["coredoit"]
            self.assertEqual(line, setup_mac.command(where))
            self.assertTrue(Path(line[2]).is_file() and os.access(line[4], os.X_OK))
        self.assertEqual(self.go("--status")[1].count("✓"), 4)
        code, said = self.go("--remove")
        self.assertEqual((code, where.exists()), (0, False), said)
        self.assertEqual([self.kept(n) for n in ("claude", "codex", "grok", "gemini")], [{}] * 4)

    def test_the_copy_answers_an_ai_program_without_the_project_folder(self):
        self.go()
        line = setup_mac.command(setup_mac.folder())
        asked = [{"jsonrpc": "2.0", "id": 1, "method": "initialize",
                  "params": {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "t", "version": "1"}}},
                 {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}}]
        done = subprocess.run(line, input="".join(json.dumps(a) + "\n" for a in asked), capture_output=True, text=True,
                              timeout=20, cwd="/")
        said = [json.loads(row) for row in done.stdout.splitlines()]
        self.assertEqual([m["id"] for m in said if "result" in m], [1, 2], done.stderr)
        self.assertIn("android_connect", {t["name"] for t in said[-1]["result"]["tools"]})

    def test_a_second_run_leaves_the_entry_of_the_person_alone(self):
        self.have("codex")
        self.go()
        path = self.home / "codex.json"
        before = path.stat().st_mtime_ns
        code, said = self.go()
        self.assertEqual((code, path.stat().st_mtime_ns), (0, before))
        self.assertIn("이미 등록됨", said)
        self.assertIn("새로 바꿨습니다", said)

    def test_an_entry_made_by_hand_from_the_project_folder_is_moved(self):
        self.have("claude")
        (self.home / "claude.json").write_text(json.dumps({"coredoit": ["python3.11", "/x/tool/smoke/codex_private.py"]}))
        self.assertIn("다른 폴더", self.go("--status")[1])
        self.assertIn("다시 등록함", self.go()[1])
        self.assertEqual(self.kept("claude")["coredoit"], setup_mac.command(setup_mac.folder()))

    def test_another_server_of_that_name_is_never_touched(self):
        self.have("claude", "gemini")
        other = {"coredoit": ["npx", "something-else"], "coredoit-old": ["x"]}
        for name in ("claude", "gemini"):
            (self.home / f"{name}.json").write_text(json.dumps(other))
        for args in ((), ("--remove",)):
            self.assertEqual(self.go(*args)[1].count("그대로 둠"), 2)
            self.assertEqual((self.kept("claude"), self.kept("gemini")), (other, other))

    def test_one_failure_neither_stops_the_others_nor_looks_like_success(self):
        self.have("claude", "codex")
        (self.home / "claude.broken").touch()
        code, said = self.go()
        self.assertEqual(code, 1)
        self.assertIn("✗ Claude Code", said)
        self.assertIn("coredoit", self.kept("codex"))

    def test_the_claude_app_keeps_everything_else(self):
        path = setup_mac.CLIENTS["claude-app"].path()
        path.parent.mkdir(parents=True)
        before = {"mcpServers": {"other": {"command": "x"}}, "theme": "한글"}
        path.write_text(json.dumps(before))
        path.chmod(0o600)
        self.go()
        data = json.loads(path.read_text("utf-8"))
        self.assertEqual(data["mcpServers"].pop("coredoit")["args"], setup_mac.command(setup_mac.folder())[1:])
        self.assertEqual((data, path.stat().st_mode & 0o777), (before, 0o600))
        self.go("--remove")
        self.assertEqual(json.loads(path.read_text("utf-8")), before)
        path.write_text("{ not json")
        code, said = self.go()
        self.assertEqual((code, path.read_text()), (1, "{ not json"), said)
        self.assertEqual([p.name for p in path.parent.iterdir()], [path.name])

    def test_a_folder_it_did_not_make_is_left_alone(self):
        where = setup_mac.folder()
        where.mkdir(parents=True)
        (where / "mine.txt").write_text("x")
        for args in ((), ("--status",), ("--remove",)):
            self.assertIn("건드리지 않았습니다", str(self.go(*args)[0]))
        self.assertEqual((where / "mine.txt").read_text(), "x")

    def test_a_failed_update_leaves_the_working_copy(self):
        self.go()
        where = setup_mac.folder()
        (where / "still-here").touch()
        with patch.object(setup_mac, "notice", side_effect=setup_mac.Problem("x")):
            self.assertEqual(self.go()[0], "x")
        self.assertTrue((where / "still-here").exists())
        self.assertEqual([p.name for p in where.parent.iterdir()], [where.name])

    def test_asks_tailscale_as_a_command_also_without_a_terminal(self):
        fake = self.home / "Tailscale"
        fake.write_text('#!/bin/sh\n[ "$TAILSCALE_BE_CLI" = 1 ] || exit 3\necho \'{"BackendState": "Running"}\'\n')
        fake.chmod(0o755)
        with patch.object(setup_mac, "TAILSCALE", fake):
            self.assertIsNone(setup_mac.ready())
            fake.write_text('#!/bin/sh\necho \'{"BackendState": "NeedsLogin"}\'\n')
            self.assertIn("로그인", setup_mac.ready())
        with patch.object(setup_mac, "TAILSCALE", self.home / "none"):
            self.assertIn("App Store", setup_mac.ready())

    def test_only_the_named_program_and_no_unknown_one(self):
        self.have("claude", "codex")
        self.go("--only", "codex")
        self.assertEqual((self.kept("claude"), "coredoit" in self.kept("codex")), ({}, True))
        self.assertIn("모르는 이름", self.go("--only", "codx")[0])
        self.go("--remove", "--only", "codex")
        self.assertTrue(setup_mac.folder().exists())
        self.assertEqual(self.kept("codex"), {})

    def test_the_plain_window_takes_six_digits_only(self):
        self.panel(self.home)
        for said in ("12345\n", '1"&x\n', "1234567\n", "\n"):
            self.assertEqual(subprocess.run([self.home / "PairNotice"], input=said, text=True, timeout=5).returncode, 1)


if __name__ == "__main__":
    unittest.main()
