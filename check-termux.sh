#!/usr/bin/env bash
set -u
DEV="${1:-}"
PID="${2:-}"
if [ -z "$DEV" ] || [ -z "$PID" ]; then
  echo "Usage: bash check-termux.sh <device-serial> <termux-pid>" >&2
  exit 2
fi

echo "=== TERMUX STATUS (uids/gids) ==="
adb -s "$DEV" shell "cat /proc/$PID/status" | grep -E 'Uid:|Gid:|Groups:'

echo "=== GRANTED EXT STORAGE ==="
adb -s "$DEV" shell "dumpsys package com.termux" | grep -i -A1 'EXTERNAL_STORAGE'

echo "=== STORAGE SYMLINKS ==="
adb -s "$DEV" shell "ls -ld /data/data/com.termux/files/home/storage"
adb -s "$DEV" shell "ls -ld /data/data/com.termux/files/home/storage/shared"
adb -s "$DEV" shell "readlink /data/data/com.termux/files/home/storage/shared"

echo "=== EMULATED EanHost ==="
adb -s "$DEV" shell "ls -ld /storage/emulated/0/EanHost"
adb -s "$DEV" shell "ls -la /storage/emulated/0/EanHost"
