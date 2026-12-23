import importlib.util
import os
import sys
import tempfile
import unittest


def load_runner():
    path = os.path.abspath(
        os.path.join(os.path.dirname(__file__), "..", "termux-bots",
                     "runner.py"))
    spec = importlib.util.spec_from_file_location("runner_adopt_mod", path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


@unittest.skipUnless(os.path.isdir("/proc"), "needs /proc")
class AdoptPidTests(unittest.TestCase):
    def setUp(self):
        self.runner = load_runner()

    def test_a_recycled_pid_does_not_match_another_command(self):
        # This test process is alive, but it is not bot.py. A stale run-*.pid
        # that now points at an unrelated program must not be adopted (and must
        # not be killed by stop/restart).
        self.assertTrue(self.runner.alive(os.getpid()))
        self.assertFalse(self.runner.cmdline_matches(os.getpid(), ["python", "bot.py"]))
        self.assertFalse(self.runner.cmdline_matches(os.getpid(), [sys.executable, "some-other-bot.py"]))

    def test_the_bot_command_matches_its_own_process(self):
        import subprocess
        proc = subprocess.Popen(
            [sys.executable, "-c", "import time; time.sleep(30)", "fake-bot-entry.py"])
        try:
            # Wait for the child to exec its own command line (before exec it
            # still shows the test process's cmdline).
            import time
            deadline = time.time() + 5
            while time.time() < deadline and not self.runner.cmdline_matches(
                    proc.pid, ["python", "fake-bot-entry.py"]):
                time.sleep(0.02)
            self.assertTrue(self.runner.cmdline_matches(proc.pid, ["python", "fake-bot-entry.py"]))
            self.assertFalse(self.runner.cmdline_matches(proc.pid, ["python", "bot.py"]))
        finally:
            proc.kill()
            proc.wait()

    def test_a_gone_pid_does_not_match(self):
        # Spawn a short-lived process, wait for it, then check its old pid.
        import subprocess
        proc = subprocess.Popen([sys.executable, "-c", "pass"])
        proc.wait()
        self.assertFalse(self.runner.cmdline_matches(proc.pid, ["python", "bot.py"]))

    def test_empty_command_never_matches(self):
        self.assertFalse(self.runner.cmdline_matches(os.getpid(), []))


if __name__ == "__main__":
    unittest.main()
