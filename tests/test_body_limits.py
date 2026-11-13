import io
import unittest

from panel import panel


class FakeHandler:
    _REJECTED = panel.Handler._REJECTED
    read_body = panel.Handler.read_body
    read_json = panel.Handler.read_json

    def __init__(self, headers, body=b""):
        self.headers = headers
        self.rfile = io.BytesIO(body)
        self.client_address = ("127.0.0.1", 0)
        self.sent = None

    def _json(self, code, payload):
        self.sent = (code, payload)


class ReadBodyTests(unittest.TestCase):
    def handler(self, headers, body=b""):
        return FakeHandler(headers, body)

    def test_missing_length_returns_empty_body(self):
        h = self.handler({})
        self.assertEqual(panel.Handler.read_body(h, 8 * 1024 * 1024), b"")
        self.assertIsNone(h.sent)

    def test_zero_length_returns_empty_body(self):
        h = self.handler({"Content-Length": "0"})
        self.assertEqual(panel.Handler.read_body(h, 8 * 1024 * 1024), b"")

    def test_valid_body_is_read(self):
        h = self.handler({"Content-Length": "5"}, b"hello")
        self.assertEqual(panel.Handler.read_body(h, 8 * 1024 * 1024), b"hello")

    def test_malformed_length_returns_400(self):
        h = self.handler({"Content-Length": "not-a-number"})
        self.assertIs(panel.Handler.read_body(h, 8 * 1024 * 1024),
                      panel.Handler._REJECTED)
        self.assertEqual(h.sent[0], 400)

    def test_negative_length_returns_400(self):
        h = self.handler({"Content-Length": "-1"})
        self.assertIs(panel.Handler.read_body(h, 8 * 1024 * 1024),
                      panel.Handler._REJECTED)
        self.assertEqual(h.sent[0], 400)

    def test_over_limit_returns_413(self):
        h = self.handler({"Content-Length": "10"}, b"hello")
        self.assertIs(panel.Handler.read_body(h, 4), panel.Handler._REJECTED)
        self.assertEqual(h.sent[0], 413)

    def test_read_json_propagates_rejection(self):
        h = self.handler({"Content-Length": "-1"})
        self.assertIs(panel.Handler.read_json(h), panel.Handler._REJECTED)
        self.assertEqual(h.sent[0], 400)

    def test_login_stops_after_rejected_body(self):
        h = self.handler({"Content-Length": "invalid"})
        panel.Handler.api_login(h)
        self.assertEqual(h.sent[0], 400)


if __name__ == "__main__":
    unittest.main()
