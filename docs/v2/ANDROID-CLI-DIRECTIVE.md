# EanHost Android development directive — official Android CLI

Use the official Google Android CLI as an optional development/build/test tool for Claude Code, Codex and human developers. It is **not** an APK runtime dependency. Preserve Kotlin/Java native views, the existing Gradle projects, API 24 baseline, Go/Kotlin protocol, offline hosting and optional Termux. Do not scaffold a replacement application or raise minSdk just to use a new development tool.

## Agent setup (network-enabled Linux x86_64 development host)

Download the installer from Google's official instructions, inspect it and run it as the current user. Ensure the installed executable is on PATH; use `android -V` to record the tested version. Use `android --no-metrics init` to install the official agent skill into detected agent environments. Use `android skills --help` and `android docs --help` to discover relevant guidance. Disable metrics on subsequent commands or set --no-metrics in the user's local .androidrc if desired. Do not commit machine-specific settings or agent credentials.

## Build and inspect

```sh
android --no-metrics sdk install platforms/android-34 build-tools/34.0.0 platform-tools
cd android
android --no-metrics build :app:assembleDebug
android --no-metrics build :app:testDebugUnitTest
android --no-metrics analyze --format=json app/build/outputs/apk/debug/app-debug.apk
```

Use the correct pinned EAN-Hub checkout and existing required interop test flag when validating the main v2 app. For the separate Python Lab, use `cd android-runtime-prototype` instead, and pass `-- -PprobeAbi=armeabi-v7a` (or arm64-v8a/x86_64) after the build task. Keep the original Gradle commands as a fallback; no build system migration is necessary.

## Validation order

1. Build the existing app and Python Lab without changing runtime behavior.
2. Inspect APK sizes, declared permissions and optimization metadata. Compare by ABI against the existing baseline; do not equate APK bytes with memory use.
3. Use `android emulator create --list-profiles`, `android emulator create medium_phone`, `android emulator list`, and `android emulator start <actual-avd-name>` on an isolated machine. In CI use a headless emulator when available. Record actual API/ABI; a modern x86_64 emulator is not evidence for old ARM tablets.
4. Run existing instrumentation, then exercise enrollment against an isolated EAN-Hub, Hub configuration, Servers controls, offline workload survival, boot/foreground service recovery and the standalone Python SQLite probe. Use `android run`, `android screen`, `android layout` and `android input` as documented for the installed CLI; use explicit isolated device targets.
5. Use `android profiler --help` to select supported tracing and heap capture. Collect idle/active PSS, CPU, log growth and ANRs, and preserve raw measurements. Compare Termux and embedded runtime on the same hardware before selecting defaults. No synthetic measurements.
6. Use real-device streaming only after confirming account permissions and free quota and receiving any necessary authorization; never enable billing, link production Firebase, deploy to personal devices, or upload secrets. Physical ARM32/ARM64 testing remains a release gate.

## Current experiment

The Python Lab branch uses the CLI in its isolated GitHub Actions workflow for SDK provisioning, Gradle build dispatch, artifact inspection and AVD creation. Earlier runs failed before compilation: sdkmanager was missing, then the old setup action attempted to install the removed tools package. A local download attempt for the official CLI was blocked by DNS in the chat execution environment. The new workflow is an experiment, not proof of Android execution. Check the latest actual job output; fix failures without concealing them. Existing production branches remain unchanged.

Official documentation:
- https://developer.android.com/tools/agents/android-cli
- https://developer.android.com/tools/agents/android-cli/download
- https://developer.android.com/tools/agents/android-cli/commands
- https://developer.android.com/tools/agents/android-cli/release-notes
