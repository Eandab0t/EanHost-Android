import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "app/src/main/python"))
from host_probe import tick


class ProbeTest(unittest.TestCase):
    def test_real_sqlite_counter_persists(self):
        with tempfile.TemporaryDirectory() as directory:
            one = json.loads(tick(directory))
            two = json.loads(tick(directory))
            self.assertEqual(one["implementation"], "CPython")
            self.assertEqual(one["ticks"], 1)
            self.assertEqual(two["ticks"], 2)
            self.assertTrue(Path(directory, "probe.sqlite3").is_file())
            self.assertTrue(two["sqlite"])
            self.assertTrue(two["openssl"])
            self.assertIn(two["bits"], (32, 64))

    def test_independent_data_roots(self):
        with tempfile.TemporaryDirectory() as left, tempfile.TemporaryDirectory() as right:
            self.assertEqual(json.loads(tick(left))["ticks"], 1)
            self.assertEqual(json.loads(tick(right))["ticks"], 1)
            self.assertEqual(json.loads(tick(left))["ticks"], 2)


if __name__ == "__main__":
    unittest.main()
