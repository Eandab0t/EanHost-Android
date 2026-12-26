# Phase 2.1 completion report — Functional Native Android Hosting

Scope: EAN-Hub `phase1.2/android-interoperability` (branched from
`phase1.1/reliability-hardening`) and EanHost-Android
`v2/functional-hosting` (branched from `v2/native-hosting`). Neither
branch is merged to main. No physical hardware, paid services, or
production systems were touched.

## What actually works (verified, not claimed)

All of the following was run in this session and its exact output is
below — nothing in this section is asserted without a command that
produced it.

### EAN-Hub (Go)

```
$ go build ./... && go vet ./...
(clean)
$ go test ./... -short -race -timeout 120s
ok  github.com/Eandab0t/EAN-Hub/internal/agent        (cached)
ok  github.com/Eandab0t/EAN-Hub/internal/controller   (cached)
ok  github.com/Eandab0t/EAN-Hub/internal/identity      (cached)
ok  github.com/Eandab0t/EAN-Hub/internal/protocol      (cached)
ok  github.com/Eandab0t/EAN-Hub/internal/store         (cached)
```

Corrections implemented and regression-tested in
`internal/controller/interop_hardening_test.go`:

- **#2** No silent trust-on-first-use. `Agent.Config.AllowTOFU`
  defaults `false`; `cmd/ende-agent` requires `-controller-fingerprint`
  unless `-insecure-trust-on-first-use` is passed explicitly.
  `TestFingerprint_2_RefusesUnpinnedConnectionByDefault` proves the TLS
  handshake is actually rejected (`tls: bad certificate` in the real
  controller log), not merely that a flag exists.
- **#6/#7** Real bidirectional keepalive: `protocol.HeartbeatAck`
  (`heartbeat.ack`) is sent by the controller on every heartbeat and
  carries the negotiated interval; the agent adopts it
  (`negotiatedIntervalSec`) instead of only using its own configured
  floor. `TestHeartbeatAck_6_7_ControllerSendsAckWithNegotiatedInterval`
  passes.
- **#14** `Hub.CancelJob` + `POST /api/nodes/{id}/jobs/{jobId}/cancel`
  — this API route did not exist before this phase; job.cancel existed
  on the wire and in the agent but had no real caller.
  `TestJobCancel_14_ReachableThroughHubAPI` submits a real 10s delay
  job, cancels it through the real HTTP route, and asserts it reaches
  `state=done, outcome=failed`.
- A real bug the Kotlin interop test surfaced: `ListNodes`/`ListJobs`/
  `ListPending` returned a nil Go slice (serializes as JSON `null`) for
  an empty result, breaking any JSON client that iterates the array.
  Fixed to always build an empty slice.

Other deliverables:
- `.github/workflows/ci.yml`: `go build`/`vet`/`test -race` on every
  push to a `phase*/**` branch.
- `scripts/sim-network.sh`: one command builds and starts a real
  `endehubd` plus four real `ende-agent` processes (SIM-03..06
  profiles, explicitly labeled as simulated), reads the real
  fingerprint from the controller's own log, and auto-approves all
  four enrollments through the real HTTP API. Smoke-tested in this
  session: it starts, logs a 64-hex-char fingerprint, and the four
  agents' enrollment tokens are listed and approved.

**Not done this phase** (carried forward, scoped out for time):
corrections #3 (controller-side rotation UX — the cert itself already
rotates via TOFU re-pin, but there's no operator-facing rotation flow),
#4 (no automated rotation *procedure*, only the mechanism), #13 beyond
what Phase 1.1 already covers.

### EanHost-Android (Kotlin)

```
$ EAN_HUB_REPO=/home/user/ean-hub ./gradlew testDebugUnitTest -Deanhub.interop.required=true
com.eandab0t.eanhost.net.InteropTest            tests=1 skipped=0 failures=0 errors=0
com.eandab0t.eanhost.net.ProtocolTest           tests=6 skipped=0 failures=0 errors=0
com.eandab0t.eanhost.net.SixNodeSimTest         tests=1 skipped=0 failures=0 errors=0
com.eandab0t.eanhost.workload.WorkloadSupervisorTest  tests=5 skipped=0 failures=0 errors=0
BUILD SUCCESSFUL
$ ./gradlew assembleDebug
BUILD SUCCESSFUL
```

`-Deanhub.interop.required=true` was run both ways to prove the gate
is real: with `EAN_HUB_REPO` pointed at the real checkout it passes;
pointed at a nonexistent directory it **fails the build**
(`java.lang.AssertionError` at `InteropTest.kt`, confirmed in this
session) rather than silently skipping — this is what the new
`.github/workflows/ci.yml` sets, so a broken CI prerequisite shows up
as a red job, not a quietly-green one (item 10).

**`InteropTest`** (the real Go↔Kotlin round trip, unchanged in
substance from the prior milestone, strengthened per item 11): builds
the real `endehubd`, runs it as a subprocess, drives the real
`EanHubClient` through real TLS, real enrollment, real operator
approval via the real HTTP API, and now asserts on the controller's
own stored record — `LastSeq >= 1` and `LastMemUsedMB > 0` — not merely
`Connected:true`, so the test actually proves a signed heartbeat body
was accepted and stored, not just that a socket is open. A real
job.submit→`WorkloadSupervisor`→job.result round trip is asserted on
output content, not just completion.

**`SixNodeSimTest`** (new, item 12): one real controller, four real Go
`ende-agent` processes (SIM-03..06), two real Kotlin `EanHubClient`
instances on the JVM (SIM-01/02 — real Kotlin code standing in for
Android nodes, per the brief's stated preference over more Go agents).
All six enroll and get approved through the real HTTP API; the test
asserts all six reach `Connected:true`. Runs in ~5 seconds.

**Stage 1 corrections completed this phase** (item numbers refer to
the phase2.1 review's own numbering):

| # | What | Where | Evidence |
|---|------|-------|----------|
| 1 | `epochNanos()` wall-clock timestamps, not `System.nanoTime()` | `EanHubClient` handshake/heartbeat | used throughout; `InteropTest` would fail handshake if this were wrong since the controller validates signed envelope bytes including `ts` |
| 2 | Mandatory fingerprint trust, UI-level too | `ClientConfig.allowTOFU` default false; `HubFragment`'s explicit, never-persisted "trust on first connect" checkbox | `TestFingerprint_2_*` (Go side); Hub UI blocks Connect with an empty fingerprint unless the checkbox is explicitly ticked each time |
| 3 | Encrypted persistence of identity + settings | `NodeIdentity`/`ConnectionSettings` now use `androidx.security-crypto`'s `EncryptedSharedPreferences` | compiles, `assembleDebug` passes with the new dependency |
| 4 | Duplicate workload/job registration prevented | `WorkloadSupervisor.register()` idempotent by id while RUNNING/STARTING | `WorkloadSupervisorTest.duplicateRegisterWhileRunningReusesTheSameInstanceAndDoesNotRestartIt` |
| 5 | Socket/thread cleanup on `stop()` | `EanHubClient.stop()` closes socket, interrupts+joins heartbeat thread, reports `DISCONNECTED` | exercised by every test that calls `client.stop()` without hanging |
| 6 | Socket read deadline tied to negotiated interval | `EanHubClient.applySocketDeadline()`, 3× interval floor 5s | code path; not independently load-tested under a long real-world interval (see limitations) |
| 7 | Job timeouts enforced by the agent itself | `WorkloadSpec.timeoutSec`, watcher thread in `WorkloadSupervisor.start()` | `WorkloadSupervisorTest.jobTimeoutStopsTheWorkloadAndReportsFailure` |
| 8 | Real Android telemetry, honest "unavailable" | `DeviceTelemetry.kt` (ActivityManager, StatFs, BatteryManager); `cpuPct()` returns `null` by design, documented why | compiles; **not run on an actual Android runtime** — see limitations |
| 9 | Workload independent of controller connection | structural (no shared object) | `WorkloadSupervisorTest.workloadKeepsRunningIndependentlyOfAnyControllerConnection` |
| 10 | Registered workloads + desired state persisted, restored after restart | `WorkloadStore` (JSON, atomic rename) + `WorkloadSupervisor.restoreFrom()` | `WorkloadSupervisorTest.registeredWorkloadsSurviveAFreshSupervisorInstance` |
| 11 | Config changes restart the connection cleanly | `HostingForegroundService`'s `activeConfigKey` check + `stop()`+`join()` before replacing `client` | code path; not instrumented with a dedicated test (Service lifecycle needs Robolectric/instrumentation — see limitations) |
| 12 | Backup/export exclusion | `backup_rules.xml` / `data_extraction_rules.xml` exclude both prefs files, on top of `allowBackup="false"` | manifest references both; `assembleDebug` passes |
| — | Unsent job results persisted, reconciled on reconnect | `PendingResultStore`, `EanHubClient.reconcilePendingResults()` called right after reaching `CONNECTED` | `WorkloadSupervisorTest.pendingResultSurvivesUntilRemoved`; the resend path itself is exercised structurally but not under an injected mid-send failure (see limitations) |

**Functional UI (Part3, item 1)**: `HubFragment` and `ServersFragment`
are real, programmatically-built screens (no decorative placeholder
text) wired to the real backend: Hub has host/port/fingerprint fields,
a fingerprint-probe action, an explicit TOFU opt-in checkbox, save/
connect/disconnect, and live status polling every 2s. Servers lists
every registered workload with live state/restart-count, and real
Start/Stop/Restart/Logs/Remove buttons, plus a register form
restricted to the whitelisted `echo`/`delay`/`counter` kinds. Home now
reads `DeviceTelemetry` instead of placeholder strings.

## Distinguishing validation levels, explicitly

- **JVM-validated** (ran, in this session, against real compiled
  binaries): the entire protocol/transport path — enrollment, TLS,
  signed Hello/heartbeat, heartbeat.ack, job submit/cancel/result,
  reconnection backoff, socket cleanup. This is the strongest evidence
  in this report and it is real.
- **Compiled but not runtime-validated**: `DeviceTelemetry`,
  `HubFragment`, `ServersFragment`, `HostingForegroundService`'s
  config-restart path, and the encrypted-storage wiring. These compile
  against the real Android SDK stubs and pass `assembleDebug`, but no
  emulator or instrumentation test exercised them — this container has
  no hardware-accelerated emulator and no attempt was made to force one
  (see below).
- **Not validated at all, by design**: anything requiring physical
  hardware (real battery/thermal behavior, real low-RAM-device
  pressure, real OEM background-kill behavior, real Termux IPC).

## Remaining limitations (explicit, not glossed over)

1. **No Android emulator/instrumentation run.** This container has no
   hardware-accelerated virtualization; a software-only emulator was
   not attempted this phase because the JVM-level interop evidence was
   judged higher-value for the time available. `DeviceTelemetry`'s
   Android-API calls are therefore unverified against a real Android
   runtime — they are correct per the documented API contracts, but
   "compiles against the SDK stub" is not the same claim as "observed
   working on a device," and this report does not claim the latter.
2. **Socket-deadline correctness (item 6) is not load-tested** against
   a long real heartbeat interval over an actual flaky network — only
   the arithmetic and the default-interval path are exercised.
3. **Config-restart cleanliness (item 8) has no dedicated regression
   test.** `HostingForegroundService` is an Android `Service`;
   properly testing its lifecycle needs Robolectric or instrumentation,
   neither of which this offline sandbox can pull (same constraint
   that kept earlier phases off Robolectric for unit tests). The logic
   was written and reasoned through carefully, and it compiles, but it
   has not been exercised by a test that starts the service twice with
   different configs and asserts exactly one live thread remains.
4. **Pending-result reconciliation is not tested under an injected
   mid-send failure** — only "record it, read it back, remove it" is
   tested. A test that kills the socket mid-write and then reconnects
   to prove the backlog actually resends would be stronger evidence.
5. **Termux integration was not started this phase** — the review's
   instruction was to prioritize items 1–12 first, which consumed the
   available time. `RuntimeManager`'s existing installation-detection
   code (from the prior milestone) is untouched.
6. **SIM-04/SIM-05 in `sim-network.sh` are still Go agents standing in
   for Android hardware profiles**, not real Kotlin clients — only two
   Android-profile slots (SIM-01/02) got real Kotlin clients, in
   `SixNodeSimTest`, which is a separate, self-contained test rather
   than a node that attaches to the shell-script-launched network. A
   unified single launch that mixes both in one process tree was not
   built.
7. **No sustained ten-minute six-node soak test** with the RSS/CPU/
   network/DB-growth measurements Part7 asks for — `SixNodeSimTest`
   runs for ~5 seconds, enough to prove connectivity, not enough to
   characterize steady-state resource use.
8. **No debug-APK SHA-256 checksum or CI artifact upload verified** —
   the CI workflow's `upload-artifact` step is written but has not
   actually run in GitHub Actions (it has only been reasoned through
   and the local `assembleDebug` equivalent passes).

## What I will need to test when I return home

- Run the actual APK on a real low-RAM device (the "600MB tablet"
  profile this whole effort is nominally for) and confirm
  `DeviceTelemetry` reads sane values, the foreground service survives
  backgrounding, and boot recovery actually fires.
- Confirm OEM background-kill behavior against the "exempt from
  battery optimization" guidance already documented from the prior
  phase.
- Exercise the Hub tab's fingerprint-probe/connect/disconnect flow by
  hand against a real `endehubd` on the LAN, not loopback.
- Begin the Termux IPC integration for real, now that the backend it
  will plug into (job dispatch, persistence, telemetry) is on solid,
  tested ground.

## Links

- EAN-Hub: https://github.com/Eandab0t/EAN-Hub/tree/phase1.2/android-interoperability
- EanHost-Android: https://github.com/Eandab0t/EanHost-Android/tree/v2/functional-hosting
