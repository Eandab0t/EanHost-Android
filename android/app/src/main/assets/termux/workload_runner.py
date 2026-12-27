#!/usr/bin/env python3
"""EanHost Termux workload runner (phase2.4).

A small, explicitly-authorized companion script meant to be installed
into Termux's own home directory and run there as a persistent
process (e.g. under `termux-wake-lock`), so this app can supervise
real long-running applications inside Termux's userland without
needing anything from Termux's RUN_COMMAND beyond the one-time
installation step itself.

Listens on 127.0.0.1 only (never 0.0.0.0 — this is a local control
channel for this one device, not a network service) and speaks a
tiny line-delimited JSON protocol: one JSON object per line in, one
JSON object per line out. Supported commands:

  {"cmd":"start","app_id":...,"interpreter":...,"entry_point":...,
   "args":[...],"env":{...},"working_dir":...}
      -> {"ok":true,"pid":<int>} or {"ok":false,"error":"..."}

  {"cmd":"stop","app_id":...}
      -> {"ok":true}

  {"cmd":"status","app_id":...}
      -> {"ok":true,"state":"running"|"stopped"|"not_found",
          "pid":<int or null>,"exit_code":<int or null>}

  {"cmd":"logs","app_id":...,"stream":"stdout"|"stderr","max_lines":N}
      -> {"ok":true,"lines":[...]}

  {"cmd":"ping"}
      -> {"ok":true,"pong":true}

This script execs the interpreter/entry_point/args list exactly as
given — never through a shell string — and clears its own inherited
environment before applying only PATH/HOME plus the caller's
explicit env, mirroring LocalSubprocessProvider's own discipline on
the Android/JVM side of this project. It is NOT a security sandbox:
it runs with whatever permissions Termux's own userland process has,
same as anything else run directly in a Termux shell.
"""
import json
import os
import socket
import subprocess
import sys
import threading

HOST = "127.0.0.1"
MAX_LOG_LINES = 1000
MAX_LINE_CHARS = 4000

_lock = threading.Lock()
_procs = {}   # app_id -> subprocess.Popen
_exit_codes = {}  # app_id -> int
_logs = {}    # app_id -> {"stdout": [...], "stderr": [...]}


def _append_log(app_id, stream, line):
    with _lock:
        buf = _logs.setdefault(app_id, {"stdout": [], "stderr": []})[stream]
        if len(line) > MAX_LINE_CHARS:
            line = line[:MAX_LINE_CHARS] + "...[truncated]"
        buf.append(line)
        while len(buf) > MAX_LOG_LINES:
            buf.pop(0)


def _drain(app_id, stream_name, pipe):
    for raw in iter(pipe.readline, b""):
        try:
            line = raw.decode("utf-8", errors="replace").rstrip("\n")
        except Exception:
            continue
        _append_log(app_id, stream_name, line)
    pipe.close()


def _reap(app_id, proc):
    code = proc.wait()
    with _lock:
        _exit_codes[app_id] = code


def handle_start(req):
    app_id = req["app_id"]
    with _lock:
        existing = _procs.get(app_id)
        if existing is not None and existing.poll() is None:
            return {"ok": False, "error": "already running"}

    argv = [req["interpreter"], req["entry_point"]] + list(req.get("args", []))
    working_dir = req.get("working_dir") or "."
    env = {}
    if os.environ.get("PATH"):
        env["PATH"] = os.environ["PATH"]
    if os.environ.get("HOME"):
        env["HOME"] = os.environ["HOME"]
    env.update(req.get("env", {}))

    try:
        proc = subprocess.Popen(
            argv, cwd=working_dir, env=env,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
    except Exception as e:
        return {"ok": False, "error": "failed to start: %s" % e}

    with _lock:
        _procs[app_id] = proc
        _exit_codes.pop(app_id, None)
        _logs[app_id] = {"stdout": [], "stderr": []}

    threading.Thread(target=_drain, args=(app_id, "stdout", proc.stdout), daemon=True).start()
    threading.Thread(target=_drain, args=(app_id, "stderr", proc.stderr), daemon=True).start()
    threading.Thread(target=_reap, args=(app_id, proc), daemon=True).start()
    return {"ok": True, "pid": proc.pid}


def handle_stop(req):
    app_id = req["app_id"]
    with _lock:
        proc = _procs.get(app_id)
    if proc is None:
        return {"ok": True}  # nothing to stop is not an error
    try:
        proc.terminate()
        try:
            proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=3)
    except Exception as e:
        return {"ok": False, "error": str(e)}
    return {"ok": True}


def handle_status(req):
    app_id = req["app_id"]
    with _lock:
        proc = _procs.get(app_id)
        if proc is None:
            return {"ok": True, "state": "not_found", "pid": None, "exit_code": None}
        code = proc.poll()
        if code is None:
            return {"ok": True, "state": "running", "pid": proc.pid, "exit_code": None}
        return {"ok": True, "state": "stopped", "pid": proc.pid, "exit_code": code}


def handle_logs(req):
    app_id = req["app_id"]
    stream = req.get("stream", "stdout")
    max_lines = int(req.get("max_lines", 200))
    with _lock:
        lines = list(_logs.get(app_id, {}).get(stream, []))
    return {"ok": True, "lines": lines[-max_lines:] if max_lines > 0 else []}


def handle_ping(_req):
    return {"ok": True, "pong": True}


HANDLERS = {
    "start": handle_start,
    "stop": handle_stop,
    "status": handle_status,
    "logs": handle_logs,
    "ping": handle_ping,
}


def handle_connection(conn):
    with conn, conn.makefile("rwb") as f:
        for raw_line in f:
            line = raw_line.decode("utf-8", errors="replace").strip()
            if not line:
                continue
            try:
                req = json.loads(line)
                handler = HANDLERS.get(req.get("cmd"))
                resp = handler(req) if handler else {"ok": False, "error": "unknown command"}
            except Exception as e:
                resp = {"ok": False, "error": "bad request: %s" % e}
            f.write((json.dumps(resp) + "\n").encode("utf-8"))
            f.flush()


def main():
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 0
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((HOST, port))
    srv.listen(8)
    bound_port = srv.getsockname()[1]
    # The caller (this app's installer/client) reads this exact line
    # from the runner's own stdout to learn the bound port when 0 (an
    # ephemeral port) was requested.
    print("LISTENING %d" % bound_port, flush=True)
    while True:
        conn, _ = srv.accept()
        threading.Thread(target=handle_connection, args=(conn,), daemon=True).start()


if __name__ == "__main__":
    main()
