import unittest
from p11_network_status import read_status


class StatusTests(unittest.TestCase):
    def test_only_fixed_states_and_no_ui_automation(self):
        def shell(command, *args):
            return {"pidof": "1234", "logcat": "starting\nlogin\nAUTH secret\n",
                    "ss": "LISTEN 0 50 127.0.0.1:8787 *:*",
                    "ps": "libcoredoit_tsnet", "dumpsys": "mCurrentFocus=other"}[command]
        self.assertEqual(read_status(shell), dict(last_debug_event="login",
                         local_listener=True, network_process=True, manager_focus=False))

    def test_fixture_events_exclude_values_and_unrelated_tools(self):
        def shell(command, *args):
            return {"pidof": "1234", "logcat": "FORM\ncode=123456\nTOKEN\nBearer secret\n"
                    "AUTHENTICATED\nother_OK\nscreen_OK\nscreen_OK private\nREVOKED",
                    "ss": "", "ps": "", "dumpsys": "mCurrentFocus=com.coredoit.fixture/.Main"}[command]
        result = read_status(shell, fixture_events=True)
        self.assertEqual(result["process_events"],
                         ["FORM", "TOKEN", "AUTHENTICATED", "screen_OK", "REVOKED"])
        self.assertTrue(result["fixture_focus"])
        self.assertFalse(result["network_process"])

    def test_fixture_prompt_is_current_focus_only_and_never_contains_a_code(self):
        def status(focus):
            return read_status(lambda cmd, *args: {
                "pidof": "1234", "logcat": "", "ss": "", "ps": "",
                "dumpsys": "Window #1 CoredoitFixture:REVIEW\nmCurrentFocus=Window{a u0 " + focus + "}",
            }[cmd], fixture_events=True)
        self.assertEqual(status("CoredoitFixture:CODE")["fixture_prompt"], "CODE")
        self.assertIsNone(status("CoredoitFixture:CODE123456")["fixture_prompt"])
        self.assertIsNone(status("other")["fixture_prompt"])

    def test_fail_closed_without_manager(self):
        with self.assertRaises(RuntimeError):
            read_status(lambda *args: "")
