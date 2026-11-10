import io
import zipfile
import unittest
from unittest.mock import patch

from panel import panel


def make_zip(member_names):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        for name in member_names:
            zf.writestr(name, b"x")
    return buf.getvalue()


class FakeAdb:
    def __init__(self, stdout=b"N", returncode=0):
        self.stdout = stdout
        self.returncode = returncode


class EzMemberCapTests(unittest.TestCase):
    def setUp(self):
        self.p_adb = patch.object(panel, "adb",
                                  return_value=FakeAdb())
        self.p_rm = patch.object(panel, "read_remote", return_value=None)
        self.p_wr = patch.object(panel, "write_remote", return_value=True)
        self.p_adb.start()
        self.p_rm.start()
        self.p_wr.start()

    def tearDown(self):
        for p in (self.p_adb, self.p_rm, self.p_wr):
            p.stop()

    def test_under_cap_is_not_rejected_by_member_count(self):
        data = make_zip(["bot.py"])
        try:
            panel._ez_install("serial", "bot", data, None, None)
        except ValueError as e:
            self.assertNotIn("too many files", str(e))

    def test_over_cap_rejected_before_expansion(self):
        names = ["file-%d.txt" % i for i in range(panel.EZ_MEMBERS + 1)]
        data = make_zip(names)
        with self.assertRaises(ValueError) as ctx:
            panel._ez_install("serial", "bot", data, None, None)
        self.assertIn("too many files", str(ctx.exception))


if __name__ == "__main__":
    unittest.main()
