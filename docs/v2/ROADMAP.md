# EanHost Android v2 roadmap

**Baseline:** `v2/full-android-ui` at `dbf67459906cb9a602c3832debf6d873733f0dfb` (2026-12-27).  
**Scope:** native Kotlin Android host and its EAN-Hub / Termux integration. The older Python/ADB web panel on `main` remains a separate product line.  
**Rule:** a milestone is complete only when its evidence is recorded. A compiled APK or a JVM simulation does not count as running on Android hardware.

## Current state

The v2 history records these milestones:

- **2.1 — Native host and controller interop:** Android app scaffold, identity/settings, durable workload state, telemetry, job dispatch, and a real Go↔Kotlin protocol test.
- **2.2 — Application hosting:** runtime providers, ZIP deployment and rollback, supervised Python/Node subprocesses, and sanitized compatibility fixtures.
- **2.3 — App manager protocol:** unified application manager and an 18-step acceptance demonstration. The commit history reports that demonstration passing.
- **2.4 — Termux control channel:** native Termux hosting/control protocol. Actual device-side Termux behavior still needs hardware validation.
- **2.5 — Functional UI:** Terminal, Files, and Applications screens replaced placeholders. The latest commit reports 63 JVM tests passing and a rebuilt debug APK. These results are commit-reported, not rerun in this workspace.

The current workspace did not contain a repository checkout. GitHub reports no status checks for the Phase 2.5 commit. No Android device or emulator run is evidenced by the latest commit. The v2 README and release badge still describe the older web-panel setup.

## Remaining milestones

### 2.6 — Reproducible build and CI artifact

**Priority: first; can be completed without a physical tablet.**

- Add and check in the Gradle Wrapper, with the Gradle version pinned.
- Update CI to use the wrapper for unit tests and debug APK assembly.
- Upload the APK as a workflow artifact and publish its SHA-256 in the job summary.
- Verify the workflow on the v2 branch and record its run URL, test count, artifact name, and checksum.

**Done when:** a clean checkout builds and tests through `./gradlew`; CI passes and exposes the exact APK artifact and checksum. Do not use a local Gradle installation as the only reproducibility evidence.

### 2.7 — Android runtime acceptance

**Requires an emulator or physical Android device.**

- Install and launch the debug APK; verify navigation and state across Home, Hub, Servers, Terminal, and Files.
- Exercise Hub connect, fingerprint verification, disconnect, and reconnect against a real EAN-Hub controller.
- Import a harmless sample app; verify start, stop, restart, logs, rollback, and removal.
- Check SAF import cancellation and invalid ZIP handling.
- Verify Files stays inside app-private storage, including attempts to navigate through parent or symlink paths.
- Run each diagnostic command on-device; confirm unsupported binaries and timeouts show honest errors.
- Background and force-stop the app, reboot the device, and verify foreground-service and boot-recovery behavior.
- Record Android version, device model/RAM, APK checksum, steps, and results. Keep simulated and hardware results clearly separate.

**Done when:** every listed flow passes on at least one low-RAM target device and one supported emulator/device profile, with no unexplained crash or data loss. Resolve any failures before moving on.

### 2.8 — Termux and multi-node acceptance

**Requires real Android devices with Termux plus the controller checkout.**

- Verify Termux installation/authorization detection and the actual control-channel round trip.
- Deploy and supervise a harmless test app through the controller; verify logs, stop, crash recovery, and reconnect behavior.
- Run a mixed six-node scenario for at least ten minutes, including a deployed app and one controller disconnect/reconnect.
- Capture CPU, RSS, network volume, and controller database/WAL growth at the beginning and end; report device/runtime versions and any simulated nodes.

**Done when:** the same run proves connectivity, app control, recovery, and bounded resource use. A six-node JVM connectivity test alone does not satisfy this gate.

### 2.9 — Docs and release candidate

- Update the v2 README so installation, architecture, screenshots, limitations, and supported Android/Termux versions describe the native app.
- Link the verified CI artifact and checksum; do not advertise unverified device support.
- Open a reviewable PR from the completed v2 work to the intended integration branch. Keep the current v2 feature branch and `main` separate until CI and runtime acceptance pass.
- Prepare a release candidate with the exact APK checksum and known limitations.

**Done when:** the docs match the tested build, CI and Android acceptance evidence are linked, and the release candidate is reproducible.

## Execution order and boundaries

1. Finish 2.6 in code and CI.
2. Run 2.7 on available Android hardware; fix findings before proceeding.
3. Run 2.8 with real Termux devices and keep measurements with the report.
4. Complete 2.9 only after the acceptance gates pass.

Do not claim physical-device behavior from JVM tests, do not silently count simulated nodes as real devices, and do not merge or deploy the v2 line as part of these milestones without an explicit release decision.
