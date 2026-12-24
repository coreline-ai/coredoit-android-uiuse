"""Exercise the real CLI against an isolated repository, without an Android device."""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

GUARD = Path(__file__).with_name("engine_guard.py").resolve()
ENGINE = "android/app/src/main/kotlin/Engine.kt"
OLD = 'val legacy = "com.coredoit.fixture"\n'


class EngineGuardTest(unittest.TestCase):
    def setUp(self):
        repo = tempfile.TemporaryDirectory()
        self.addCleanup(repo.cleanup)
        self.root = Path(repo.name)
        self.git("init", "-q")
        self.write("AGENTS.md", "policy")
        self.write("docs/engine-state.md", "handoff")
        self.write(ENGINE, OLD)
        self.commit()

    def git(self, *args):
        subprocess.run(["git", "-c", "core.hooksPath=/dev/null", "-c", "user.name=Guard",
                        "-c", "user.email=guard@example.invalid", *args], cwd=self.root, check=True)

    def commit(self):
        self.git("add", ".")
        self.git("commit", "--no-gpg-sign", "-qm", "baseline")

    def write(self, path, value):
        file = self.root / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(value, encoding="utf-8")

    def guard(self, expected, *args):
        proc = subprocess.run([sys.executable, "-B", str(GUARD), *args], cwd=self.root,
                              capture_output=True, text=True)
        self.assertEqual(proc.returncode, expected, proc.stdout + proc.stderr)
        return proc.stdout

    def test_cleanup_and_generic_observation_allowed(self):
        self.write(ENGINE, OLD + "return ImageContent(frame)\n")
        self.guard(0)
        self.write(ENGINE, "return ImageContent(frame)\n")
        self.write("android/app/src/debug/kotlin/Trial.kt", OLD)
        self.write("android/app/src/test/kotlin/Check.kt", OLD)
        self.write("network/main_test.go", OLD)
        self.guard(0)

    def test_untracked_product_code_and_duplicate(self):
        self.write("lib/new.dart", 'const result = "BUSAN-02";')
        self.write("network/main.go", 'const path = "--fixture-oauth"')
        self.write("network/engine/hub.go", 'const app = "com.coredoit.fixture"')
        self.write("mac/Sources/App.swift", 'let model = LocalModel.shared')
        self.write(ENGINE, OLD * 2)
        result = self.guard(1)
        for hit in ("lib/new.dart:1", "network/main.go:1", "network/engine/hub.go:1", "App.swift:1", "Engine.kt:2"):
            self.assertIn(hit, result)

    def test_staged_and_working_tree_are_distinct(self):
        self.write(ENGINE, 'LocalModel.propose(frame)')
        self.git("add", ENGINE)
        self.write(ENGINE, "return frame")
        self.guard(0)
        self.assertIn("기기 내 AI", self.guard(1, "--staged"))

    def test_committed_range_detects_policy_added_inside_existing_file(self):
        self.write(ENGINE, OLD + 'if (node.text == "부산") click()\n')
        self.commit()
        self.assertIn("Engine.kt:2", self.guard(1, "--base", "HEAD~1"))

    def test_missing_handoff(self):
        (self.root / "docs/engine-state.md").unlink()
        self.assertIn("engine-state.md", self.guard(1))


if __name__ == "__main__":
    unittest.main()
