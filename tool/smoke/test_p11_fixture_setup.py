import unittest

from p11_fixture_setup import PKG, setup


class SetupTests(unittest.TestCase):
    def setUp(self):
        self.mutations = []
        self.sha = "a" * 64
        self.windows = "mCurrentFocus=Window{a u0 " + PKG + "}"
        self.sockets = "LISTEN 0 1 127.0.0.1:443"
        self.processes = "NAME\nsystem"

    def adb(self, command, *args, **kwargs):
        if command == "install":
            self.mutations.append("install")
            self.sha = "b" * 64
            return "Success"
        if args[0] == "am":
            self.mutations.append("prompt")
            return "Status: ok"
        return {"pm": "package:/data/app/app-123/base.apk", "sha256sum": self.sha,
                "dumpsys": self.windows, "ss": self.sockets, "ps": self.processes}[args[0]]

    def check_blocked(self):
        for step in ("install", "prompt", "search-prompt"):
            with self.assertRaises(RuntimeError):
                setup(self.adb, step, self.sha, self.sha)
        self.assertEqual([], self.mutations)

    def test_block_active_or_pending(self):
        self.windows += "\nCoredoitFixture:CODE"
        self.check_blocked()
        self.windows = "mCurrentFocus=manager"
        self.processes += "\nlibcoredoit_tsnet"
        self.check_blocked()
        self.processes = "NAME"
        self.sockets += "\nLISTEN 0 1 127.0.0.1:8787"
        self.check_blocked()

    def test_failed_install_never_opens_manager(self):
        with self.assertRaises(RuntimeError):
            setup(self.adb, "install", "b" * 64, "c" * 64)
        self.assertEqual([], self.mutations)

    def test_search_requires_distinct_intent(self):
        def adb(cmd, *args):
            if args[0] == "am":
                self.assertEqual(args[-1], "com.coredoit.PREPARE_PUBLIC_FIXTURE_SEARCH")
            return self.adb(cmd, *args)
        self.assertEqual("requested", setup(adb, "search-prompt", self.sha))
        self.assertEqual(["prompt"], self.mutations)

    def test_successful_install_never_opens_manager(self):
        self.assertEqual("installed", setup(self.adb, "install", "b" * 64, self.sha))
        self.assertEqual(["install"], self.mutations)
        self.assertEqual("requested", setup(self.adb, "prompt", "b" * 64))
        self.assertEqual(["install", "prompt"], self.mutations)
