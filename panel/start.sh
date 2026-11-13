#!/usr/bin/env bash
# Start the EanHost web panel (port 8443). Idempotent.
# Binds loopback by default; expose it through an SSH tunnel or TLS proxy (see
# docs/SECURITY.md). Extra arguments are passed straight to panel.py.
cd "$(dirname "$0")"
if pgrep -f "panel.py --port 8443" >/dev/null; then
  echo "panel: already running (pid $(pgrep -f 'panel.py --port 8443'))"
  exit 0
fi
BIND="${EANHOST_BIND:-127.0.0.1}"
setsid nohup python3 panel.py --port 8443 --bind "$BIND" "$@" \
  </dev/null >>/tmp/eanhost-panel.log 2>&1 &
disown
echo "panel: started on ${BIND} (pid $!)"
