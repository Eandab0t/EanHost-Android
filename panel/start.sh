#!/usr/bin/env bash
# Start the EanHost web panel (port 8443). Idempotent.
#
# The panel binds loopback by default; expose it through an SSH tunnel or a
# TLS-terminating reverse proxy (see docs/SECURITY.md). Set EANHOST_BIND only
# when that network path is already trusted.
cd "$(dirname "$0")"
if pgrep -f "panel.py --port 8443" >/dev/null; then
  echo "panel: already running (pid $(pgrep -f 'panel.py --port 8443'))"
  exit 0
fi
BIND="${EANHOST_BIND:-127.0.0.1}"
ARGS=(--port 8443 --bind "$BIND")
if [ -n "${EANHOST_TLS_CERT:-}" ] && [ -n "${EANHOST_TLS_KEY:-}" ]; then
  ARGS+=(--tls-cert "$EANHOST_TLS_CERT" --tls-key "$EANHOST_TLS_KEY")
fi
if [ "${EANHOST_BEHIND_TLS_PROXY:-0}" = "1" ]; then
  ARGS+=(--behind-tls-proxy)
fi
setsid nohup python3 panel.py "${ARGS[@]}" </dev/null >>/tmp/eanhost-panel.log 2>&1 &
disown
echo "panel: started on ${BIND} (pid $!)"
