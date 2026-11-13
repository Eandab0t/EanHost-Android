import hashlib
import importlib.util
import json
import os
import socket
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

from panel import panel


def load_runner():
    path = os.path.abspath(
        os.path.join(os.path.dirname(__file__), "..", "termux-bots",
                     "runner.py"))
    spec = importlib.util.spec_from_file_location("runner_security_mod", path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class FakeHandler:
    """Just enough Handler surface for the auth/login helpers."""

    _REJECTED = panel.Handler._REJECTED
    _cookie = panel.Handler._cookie
    _is_https = panel.Handler._is_https
    _request_token = panel.Handler._request_token

    def __init__(self, body=None, headers=None, ip="203.0.113.5"):
        self.headers = headers or {}
        self.client_address = (ip, 1234)
        self.body = {} if body is None else body
        self.sent = None
        self.sent_headers = {}
        self.path = "/"

    def read_json(self):
        return self.body

    def _json(self, code, payload, **headers):
        self.sent = (code, payload)
        self.sent_headers = headers


class PasswordHashTests(unittest.TestCase):
    def test_new_hash_is_salted_and_verifies(self):
        a = panel.hash_pw("hunter2")
        b = panel.hash_pw("hunter2")
        self.assertTrue(a.startswith("pbkdf2_sha256$"))
        self.assertNotEqual(a, b)
        self.assertTrue(panel.verify_pw("hunter2", a))
        self.assertFalse(panel.verify_pw("wrong", a))
        self.assertFalse(panel.pw_needs_upgrade(a))

    def test_legacy_sha256_still_verifies_and_is_upgradeable(self):
        legacy = hashlib.sha256(b"hunter2").hexdigest()
        self.assertTrue(panel.verify_pw("hunter2", legacy))
        self.assertFalse(panel.verify_pw("nope", legacy))
        self.assertTrue(panel.pw_needs_upgrade(legacy))

    def test_malformed_hashes_are_rejected(self):
        for value in ("", None, "pbkdf2_sha256$bad",
                      "pbkdf2_sha256$x$y$z", "not-a-hash"):
            self.assertFalse(panel.verify_pw("x", value))


class ThrottleTests(unittest.TestCase):
    def setUp(self):
        panel.LOGIN_FAILS.clear()

    def tearDown(self):
        panel.LOGIN_FAILS.clear()

    def test_blocks_after_max_failures_then_clears(self):
        ip = "198.51.100.7"
        for _ in range(panel.LOGIN_MAX_FAILS):
            self.assertEqual(panel.login_block_remaining(ip), 0)
            panel.record_login_failure(ip)
        self.assertGreater(panel.login_block_remaining(ip), 0)
        panel.clear_login_failures(ip)
        self.assertEqual(panel.login_block_remaining(ip), 0)

    def test_failures_outside_the_window_expire(self):
        ip = "198.51.100.8"
        old = time.monotonic() - panel.LOGIN_WINDOW - 1
        panel.LOGIN_FAILS[ip] = [old] * panel.LOGIN_MAX_FAILS
        self.assertEqual(panel.login_block_remaining(ip), 0)


class LoginEndpointTests(unittest.TestCase):
    def setUp(self):
        panel.LOGIN_FAILS.clear()
        panel.SESSIONS.clear()

    def tearDown(self):
        panel.LOGIN_FAILS.clear()
        panel.SESSIONS.clear()

    def test_wrong_password_is_401_and_recorded(self):
        with patch.object(panel, "cfg_load",
                          return_value={"password_hash": panel.hash_pw("right")}):
            h = FakeHandler({"password": "wrong"})
            panel.Handler.api_login(h)
        self.assertEqual(h.sent[0], 401)
        self.assertEqual(len(panel.LOGIN_FAILS["203.0.113.5"]), 1)

    def test_blocked_ip_is_rejected_before_checking_password(self):
        for _ in range(panel.LOGIN_MAX_FAILS):
            panel.record_login_failure("203.0.113.5")
        with patch.object(panel, "cfg_load") as load:
            h = FakeHandler({"password": "right"})
            panel.Handler.api_login(h)
        self.assertEqual(h.sent[0], 429)
        self.assertIn("Retry-After", h.sent_headers)
        load.assert_not_called()

    def test_success_sets_httponly_cookie_and_no_upgrade_for_pbkdf2(self):
        stored = panel.hash_pw("right")
        with patch.object(panel, "cfg_load",
                          return_value={"password_hash": stored}), \
                patch.object(panel, "cfg_update") as update:
            h = FakeHandler({"password": "right"})
            panel.Handler.api_login(h)
        self.assertEqual(h.sent[0], 200)
        cookie = h.sent_headers["Set-Cookie"]
        self.assertIn("HttpOnly", cookie)
        self.assertNotIn("Secure", cookie)
        self.assertIn("ean_sess=", cookie)
        update.assert_not_called()

    def test_legacy_hash_is_upgraded_on_success(self):
        legacy = hashlib.sha256(b"right").hexdigest()
        with patch.object(panel, "cfg_load",
                          return_value={"password_hash": legacy}), \
                patch.object(panel, "cfg_update") as update:
            h = FakeHandler({"password": "right"})
            panel.Handler.api_login(h)
        self.assertEqual(h.sent[0], 200)
        update.assert_called_once()
        new_hash = update.call_args.kwargs["password_hash"]
        self.assertTrue(new_hash.startswith("pbkdf2_sha256$"))
        self.assertTrue(panel.verify_pw("right", new_hash))


class CookieAndTokenTests(unittest.TestCase):
    def test_cookie_is_secure_only_behind_tls(self):
        h = FakeHandler(headers={})
        plain = panel.Handler._cookie(h, "abc")
        self.assertIn("HttpOnly", plain)
        self.assertNotIn("Secure", plain)
        h.headers = {"X-Forwarded-Proto": "https"}
        with patch.object(panel, "TRUST_PROXY_TLS", True):
            tls = panel.Handler._cookie(h, "abc")
        self.assertIn("Secure", tls)

    def test_cleared_cookie_expires(self):
        h = FakeHandler(headers={})
        cookie = panel.Handler._cookie(h, "", clear=True)
        self.assertIn("Max-Age=0", cookie)
        self.assertIn("Expires=Thu, 01 Jan 1970", cookie)

    def test_query_token_is_not_accepted(self):
        h = FakeHandler(headers={})
        h.path = "/api/status?t=deadbeef"
        self.assertIsNone(panel.Handler._request_token(h))

    def test_header_and_cookie_tokens(self):
        h = FakeHandler(headers={"X-Token": "aa"})
        self.assertEqual(panel.Handler._request_token(h), "aa")
        h = FakeHandler(headers={"Cookie": "x=1; ean_sess=bb; y=2"})
        self.assertEqual(panel.Handler._request_token(h), "bb")


class FastCallAuthTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.cfg_path = os.path.join(self.tmp.name, "config.json")
        self.calls = []
        self.patches = [
            patch.object(panel, "CONFIG", self.cfg_path),
            patch.object(panel, "SERIALS", [("N1", "one")]),
            patch.object(panel, "fast_enabled", return_value=True),
            patch.object(panel, "ensure_forward", return_value=True),
            patch.object(panel, "tcp_endpoint",
                         return_value=("127.0.0.1", 19000)),
            patch.object(panel.tcp_pool, "call", side_effect=self._capture),
        ]
        for p in self.patches:
            p.start()

    def tearDown(self):
        for p in self.patches:
            p.stop()
        self.tmp.cleanup()

    def write_cfg(self, obj):
        with open(self.cfg_path, "w") as f:
            json.dump(obj, f)

    def _capture(self, addr, port, payload, timeout=None):
        self.calls.append((addr, port, payload, timeout))
        return {"ok": True}, None

    def test_secret_is_attached_without_mutating_caller_payload(self):
        self.write_cfg({"fast_mode": True, "runner_secrets": {"N1": "s3cret"}})
        payload = {"cmd": "ping"}
        panel.fast_call("N1", payload)
        self.assertEqual(self.calls[0][2]["auth"], "s3cret")
        self.assertNotIn("auth", payload)

    def test_no_secret_means_no_auth_field(self):
        self.write_cfg({"fast_mode": True})
        panel.fast_call("N1", {"cmd": "ping"})
        self.assertNotIn("auth", self.calls[0][2])


class RunnerAuthTests(unittest.TestCase):
    def setUp(self):
        self.runner = load_runner()

    def test_open_when_no_secret_configured(self):
        with patch.object(self.runner, "TCP_SECRET", ""):
            self.assertTrue(self.runner._auth_ok({}))

    def test_rejects_missing_or_wrong_secret(self):
        with patch.object(self.runner, "TCP_SECRET", "abc"):
            self.assertFalse(self.runner._auth_ok({}))
            self.assertFalse(self.runner._auth_ok({"auth": "abd"}))
            self.assertTrue(self.runner._auth_ok({"auth": "abc"}))

    def test_non_loopback_bind_needs_explicit_opt_in(self):
        self.assertEqual(self.runner.safe_bind("0.0.0.0", False),
                         "127.0.0.1")
        self.assertEqual(self.runner.safe_bind("::1", False), "::1")
        self.assertEqual(self.runner.safe_bind("0.0.0.0", True), "0.0.0.0")


class RunnerSocketAuthTests(unittest.TestCase):
    def setUp(self):
        self.runner = load_runner()

    def roundtrip(self, payload):
        a, b = socket.socketpair()
        thread = threading.Thread(target=self.runner._handle_conn,
                                  args=(a,), daemon=True)
        thread.start()
        try:
            b.sendall(json.dumps(payload).encode("utf-8") + b"\n")
            data = b.recv(65536)
        finally:
            b.close()
            thread.join(2)
        return json.loads(data.decode("utf-8").splitlines()[0])

    def test_reject_without_credential(self):
        with patch.object(self.runner, "TCP_SECRET", "s3cret"):
            res = self.roundtrip({"cmd": "ping"})
        self.assertFalse(res.get("ok"))
        self.assertEqual(res.get("error"), "unauthorized")

    def test_accept_with_correct_credential(self):
        with patch.object(self.runner, "TCP_SECRET", "s3cret"):
            res = self.roundtrip({"cmd": "ping", "auth": "s3cret"})
        self.assertTrue(res.get("ok"))
        self.assertTrue(res.get("pong"))


if __name__ == "__main__":
    unittest.main()
