#!/usr/bin/env bash
# Disposable x86_64 Linux CI only; no account linking or remote-device reservations.
set -euo pipefail
test "$(uname -m)" = x86_64
: "${GITHUB_PATH:?Run on a GitHub Actions runner}"
: "${GITHUB_ENV:?Run on a GitHub Actions runner}"
: "${RUNNER_TEMP:?Run on a GitHub Actions runner}"
installer="$RUNNER_TEMP/android-cli-install.sh"
curl -fsSL --retry 2 --connect-timeout 15 --max-time 90 \
  https://dl.google.com/android/cli/latest/linux_x86_64/install.sh -o "$installer"
bash "$installer"
export PATH="$HOME/.local/bin:$HOME/.android/bin:$HOME/bin:$HOME/.android/cli/bin:$PATH"
if ! command -v android >/dev/null; then
  candidate="$(find "$HOME" -maxdepth 6 -type f -name android -executable -print -quit 2>/dev/null || true)"
  test -n "$candidate" || { echo "Official installer ran but CLI executable was not located"; exit 1; }
  export PATH="$(dirname "$candidate"):$PATH"
fi
cli="$(command -v android)"
dirname "$cli" >> "$GITHUB_PATH"
android --no-metrics -V
export ANDROID_HOME="$RUNNER_TEMP/ean-android-sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
mkdir -p "$ANDROID_HOME"
printf 'ANDROID_HOME=%s\nANDROID_SDK_ROOT=%s\n' "$ANDROID_HOME" "$ANDROID_HOME" >> "$GITHUB_ENV"
android --no-metrics --sdk="$ANDROID_HOME" info
android --no-metrics --sdk="$ANDROID_HOME" sdk install platforms/android-34 build-tools/34.0.0 platform-tools
test -f "$ANDROID_HOME/platforms/android-34/android.jar"
test -x "$ANDROID_HOME/platform-tools/adb"
printf '%s\n' "$ANDROID_HOME/platform-tools" >> "$GITHUB_PATH"
