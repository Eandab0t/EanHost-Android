import unittest

from panel import panel


class SafePathTests(unittest.TestCase):
    def test_under_sdcard_accepted(self):
        self.assertEqual(panel.safe_path("/sdcard/EanHost/foo"),
                         "/sdcard/EanHost/foo")
        self.assertEqual(panel.safe_path("/sdcard"), "/sdcard")
        self.assertEqual(panel.safe_path("/sdcard/EanHost/./termux/../bots"),
                         "/sdcard/EanHost/bots")

    def test_outside_sdcard_rejected(self):
        for bad in ("/etc/passwd", "/data/data/com.termux/files", "/", None, "",
                    "/sdcard/../../../system", "/sdcard/../etc/passwd",
                    "/sdcard/EanHost/../../../../mnt"):
            self.assertIsNone(panel.safe_path(bad))

    def test_relative_paths_are_rooted_and_rejected(self):
        self.assertIsNone(panel.safe_path("EanHost/foo"))


if __name__ == "__main__":
    unittest.main()
