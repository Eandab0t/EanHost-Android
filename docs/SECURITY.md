# EanHost security notes

Scope: the host web panel (`panel/panel.py`), its launcher (`panel/start.sh`),
and the optional Fast Mode command socket in `termux-bots/runner.py`.

The panel is an administrative control plane. Anyone who reaches the login form
or a device lane can run commands on the tablets, so the defaults below assume
the host is on an untrusted network and that access must be granted explicitly.

## Panel transport

The panel binds **loopback only** by default:

```
python3 panel/panel.py --port 8443 --bind 127.0.0.1
```

That is what `panel/start.sh` starts. There are three supported ways to reach
it from another machine.

### 1. SSH tunnel (default, no certificate required)

```bash
ssh -N -L 8443:127.0.0.1:8443 ean@<host>
```

Then open `http://127.0.0.1:8443` locally. The traffic is protected by SSH, and
the panel socket never leaves the host.

### 2. TLS-terminating reverse proxy

Run a proxy such as Caddy/nginx on the host, have it terminate HTTPS with a
trusted certificate, and forward to `127.0.0.1:8443`. Because the panel cannot
see TLS itself, tell it to trust the proxy's scheme header:

```bash
EANHOST_BEHIND_TLS_PROXY=1 bash panel/start.sh
```

Only enable `--behind-tls-proxy` when the proxy is on the same host or another
trusted hop. Otherwise a client can spoof `X-Forwarded-Proto` and receive a
`Secure` cookie over a plaintext connection.

### 3. Native HTTPS

The panel can terminate TLS itself with a PEM certificate and key:

```bash
EANHOST_TLS_CERT=/etc/ssl/eanhost/fullchain.pem \
EANHOST_TLS_KEY=/etc/ssl/eanhost/privkey.pem \
bash panel/start.sh
```

Or directly:

```bash
python3 panel/panel.py --port 8443 --bind 0.0.0.0 \
  --tls-cert fullchain.pem --tls-key privkey.pem
```

Native TLS requires TLS 1.2 or newer. Binding a non-loopback address is only
reasonable in this mode; the panel does not enforce that, so set `--bind`
deliberately.

Environment overrides understood by `start.sh`:

| Variable | Meaning |
| --- | --- |
| `EANHOST_BIND` | listen address (default `127.0.0.1`) |
| `EANHOST_TLS_CERT` | certificate path; enables HTTPS with the key |
| `EANHOST_TLS_KEY` | private key path; enables HTTPS with the cert |
| `EANHOST_BEHIND_TLS_PROXY` | `1` to trust `X-Forwarded-Proto` |

## Sessions and cookies

- Login returns a random 128-bit session token in the JSON body and in an
  `ean_sess` cookie.
- Cookie flags are always `HttpOnly; SameSite=Lax; Path=/` with
  `Max-Age=604800`.
- `Secure` is added only when the panel sees TLS directly or
  `--behind-tls-proxy` is enabled and the request says `https`. Without that,
  a `Secure` cookie would be dropped over plain HTTP and lock the operator out.
- The UI stores the token in `localStorage` and sends it as `X-Token`. The
  cookie is accepted as a fallback.
- **Query-string tokens (`?t=...`) are no longer accepted.** They leaked
  through browser history, proxy logs, and `Referer` headers. The shipped UI
  never used them.
- Sessions live in memory and expire after seven days; restarting the panel
  clears all sessions and login-throttle counters.

## Password storage

`--set-pass` stores a PBKDF2-HMAC-SHA256 hash with 200,000 iterations and a
16-byte random salt:

```
pbkdf2_sha256$<iterations>$<salt-hex>$<derived-key-hex>
```

Legacy unsalted SHA-256 hashes still verify. On the first successful login with
a legacy hash, the panel rewrites it to PBKDF2 in `panel/config.json`, so no
operator action is needed and nobody is locked out. Comparison uses
`secrets.compare_digest`.

`panel/config.json` is local state; keep it private and never commit it.

## Login throttling

Failed logins are tracked per client IP in memory:

- 5 failures within a 300-second window block that IP for 300 seconds.
- A blocked attempt returns HTTP 429 with `Retry-After` **before** the password
  is checked.
- A successful login clears the counter for that IP.

This slows online guessing. It is not a substitute for a strong password, since
a restart resets the counters.

## Fast Mode command socket

Fast Mode talks to `runner.py` over a plain TCP socket that ADB forwards to
loopback on the host. The socket can start and stop bots, so it is a
code-execution interface.

Defaults and opt-ins:

- `runner.py` forces `tcp_bind` back to `127.0.0.1` unless `runner.json`
  contains `"allow_remote": true`. Non-loopback binds are never implicit.
- Set `"secret": "<random-value>"` in `runner.json` on the device to require a
  credential. Requests without it are answered
  `{"ok": false, "error": "unauthorized"}`.
- The panel reads matching secrets from `panel/config.json`:

  ```json
  "runner_secrets": {"<serial>": "<random-value>"}
  ```

  and adds them to each Fast Mode request. Older runners ignore the extra
  `auth` key, so upgrading the panel first is safe.
- With no `secret` configured the runner stays open, preserving existing
  deployments. Configure a secret on any host that is not single-operator.

Generate a value with `python3 -c 'import secrets; print(secrets.token_urlsafe(32))'`
and keep `runner.json` out of version control.

## Rollout checklist

1. Deploy the panel with loopback binding; verify
   `ss -ltnp | grep 8443` shows `127.0.0.1`.
2. Reach the panel through an SSH tunnel (or a TLS proxy) and log in once so a
   legacy password hash is upgraded.
3. Confirm `Set-Cookie` carries `HttpOnly` and gains `Secure` only when the
   connection is HTTPS.
4. Only then add `runner_secrets` to the panel and `secret` to each device's
   `runner.json`, restarting runners one at a time.

## Reporting

Security issues in this project should be reported privately to the repository
owner rather than opened as a public issue with exploit details.
