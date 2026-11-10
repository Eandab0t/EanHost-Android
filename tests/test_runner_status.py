import importlib.util
import os
import tempfile
import unittest


def load_runner():
    path = os.path.abspath(
        os.path.join(os.path.dirname(__file__), "..", "termux-bots",
                     "runner.py"))
    spec = importlib.util.spec_from_file_location("runner_mod", path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class FakeAtomicWrite:
    def __init__(self):
        self.calls = 0
        self.contents = {}

    def __call__(self, path, text):
        self.calls += 1
        self.contents[path] = text
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)


class WriteStatusTests(unittest.TestCase):
    def setUp(self):
        self.runner = load_runner()
        self.tmp = tempfile.NamedTemporaryFile(delete=False, suffix=".status")
        self.tmp.close()
        self.runner.STATUS = self.tmp.name
        self.runner.STATUS_RAM = None
        self.writer = FakeAtomicWrite()
        self.runner._atomic_write = self.writer

    def tearDown(self):
        try:
            os.unlink(self.tmp.name)
        except OSError:
            pass

    def test_writes_when_file_absent(self):
        self.writer.calls = 0
        self.runner.write_status(["bot1 UP pid=1"])
        self.assertEqual(self.writer.calls, 1)

    def test_skips_when_unchanged(self):
        self.runner.write_status(["bot1 UP pid=1"])
        self.writer.calls = 0
        self.runner.write_status(["bot1 UP pid=1"])
        self.assertEqual(self.writer.calls, 0)

    def test_writes_when_content_changes(self):
        self.runner.write_status(["bot1 UP pid=1"])
        self.writer.calls = 0
        self.runner.write_status(["bot2 UP pid=2"])
        self.assertEqual(self.writer.calls, 1)

    def test_writes_again_after_file_removed(self):
        self.runner.write_status(["bot1 UP pid=1"])
        self.writer.calls = 0
        os.unlink(self.runner.STATUS)
        self.runner.write_status(["bot1 UP pid=1"])
        self.assertEqual(self.writer.calls, 1)


if __name__ == "__main__":
    unittest.main()
