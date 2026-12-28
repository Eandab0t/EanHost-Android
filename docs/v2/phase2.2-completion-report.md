# Phase 2.2 completion report — Real Application Hosting

Branches (neither merged to main): EAN-Hub `phase1.3/workload-hosting`
(from `phase1.2/android-interoperability`), EanHost-Android
`v2/runtime-hosting` (from `v2/functional-hosting`). EanXP was read
only, never modified, never run with real credentials, never
connected to Discord.

- EAN-Hub: https://github.com/Eandab0t/EAN-Hub/tree/phase1.3/workload-hosting
- EanHost-Android: https://github.com/Eandab0t/EanHost-Android/tree/v2/runtime-hosting

## What was prioritized, and why

Stages 1, 2, 4, 5, 6 and 3 (contract-only) are complete with real,
passing tests. Stage 7 (UI extension) and the full Stage 8 (mixed
six-node network running a deployed app through disconnect/crash/
restart for ≥10 minutes with resource measurement) were not built
this phase. Given the time available, functional hosting correctness
— the thing the milestone's acceptance criteria actually hinge on —
was prioritized over UI and over a long-running demonstration of
capabilities already proven at the unit level. This is a deliberate
tradeoff, not an oversight, and is called out explicitly below rather
than claimed as done.

## Stage 1 — Durability corrections (EAN-Hub + EanHost-Android)

1. **Application-level job-result ack.** New `job.result.ack`
   (controller→agent), sent only after `CompleteJobForNode` actually
   commits. The Kotlin client's `PendingResultStore` now removes a
   record only on receiving this ack — a successful socket write
   alone no longer retires it.
2. **Duplicate-delivery idempotency.** New `CompletedJobLedger`
   (bounded, 200 entries): `handleJobSubmit` checks it before
   dispatching anything; a duplicate `job.submit` for an id already
   run resends the stored real result instead of re-executing. (The
   Go agent's existing `DedupeStore` already gave this on the Go
   side, durably and atomically, since phase1.1.)
3. **Explicit fsync/rename failure handling.** `atomicWriteText()`
   fsyncs before renaming and checks (rather than ignores) both the
   fsync and the rename's own boolean — a failure now throws instead
   of silently leaving the old file in place.
4. **One-shot jobs never persisted as services.** Found and fixed a
   real bug this correction's own test caught: `persist()` was saving
   every workload, including one-shot `job.submit`-driven runs, even
   though its own doc comment claimed otherwise. Now excluded
   entirely.
5. **Results produced while disconnected are delivered on reconnect.**
   Found and fixed a real bug this correction's own test caught:
   `CompleteJobForNode`'s guard blocked a late, real result from ever
   overwriting the `"unknown"` placeholder `onDisconnect` writes —
   so a result that finished while disconnected was silently dropped
   forever once delivered. Fixed: `"unknown"` (a controller-written
   placeholder, never an agent-reported outcome) can be overwritten
   once by a real outcome; a real outcome can never be overwritten.
6. **Controller-crash-between-commit-and-ack.** Regression test
   resends the same result after the first ack is deliberately never
   read (indistinguishable from one lost to a crash) and asserts the
   retry is idempotent and still gets acked.

Evidence: `internal/controller/phase2_2_stage1_test.go` (Go, 3 raw-
protocol tests, hand-crafted TLS clients, no mocking) +
`DurabilityCorrectionsTest.kt` (Kotlin, 4 tests). Full Go suite:
`go test ./... -short -race` — all packages pass. Full Kotlin suite
below.

## Stage 2 — Runtime-provider architecture (EanHost-Android)

`RuntimeProvider` interface (discover / checkCompatibility /
installDependencies / start / stop / restart) with `AppManifest` and
`ManagedApp` (observed state kept explicitly separate from
`desiredRunning`, per the review's instruction). Providers:
`BuiltinTestProvider` (the existing safe echo/delay/counter kinds,
wrapped behind the same contract) and `LocalSubprocessProvider` (real
OS subprocess hosting — see Stage 4). Provider code never touches
`WorkloadSupervisor` or `EanHubClient` directly.

## Stage 3 — Termux integration (contract only, labeled simulated)

This entire dev sandbox has **no Android runtime of any kind** — not
"Termux isn't installed," there is no Android OS here at all. Per the
task's own fallback instruction, this implements and tests the
**adapter contract** rather than claiming real execution:
`TermuxRunCommandBridge` (install/auth detection,
`runDiagnostic` for short harmless commands) and
`SimulatedTermuxBridge`, whose every result carries
`simulated = true` and a `[SIMULATED]`-prefixed message, verified by
`SimulatedTermuxBridgeTest` (2 cases) to never claim real execution
even in its "authorized" branch. `TermuxWorkloadRunnerContract` is a
documented sketch, not implemented: RUN_COMMAND is a fire-a-command-
and-get-a-result API, not a process handle, so reliable long-running
supervision needs a small authorized Termux-side runner script this
app talks to over its own channel — this is designed but not built.

## Stage 4 — Real application supervision (EanHost-Android)

`LocalSubprocessProvider` runs **real Python and Node.js
subprocesses** on whatever Linux/JVM host this code executes on.
Every argv passed to `ProcessBuilder` is a structured list built from
individual `AppManifest` fields — never a shell string, so there is
no injection path from an application's own name/entry point/
dependency list into an arbitrary command. Supports per-project
working directories, dependency manifests (`pip install -r` /
`npm install`), environment variables, bounded crash-restart with
exponential backoff, per-app timeouts that actually kill the process,
path-traversal rejection on the entry point, and a `stop()` that
`destroy()`s then `destroyForcibly()`s so no child is left orphaned.

`LocalSubprocessProviderTest` — **7 tests, every one against a real
`python3`/`node` subprocess**, not a simulated status indicator:
real stdout from a real interpreter (Python and Node separately), a
crash-loop that stops retrying exactly at `maxRestarts`, `stop()`
verified to actually kill the OS process (`Process.isAlive`, not just
in-memory state), a hung process actually killed by its own timeout,
a path-traversing entry point rejected before anything starts, and an
environment variable actually reaching the process.

## Stage 5 — Application deployment (EanHost-Android)

`AppDeployer`: local ZIP import → validated `app.json` manifest →
runtime selection → ready to run. Every named hazard is handled
during extraction itself, not checked afterward: zip-slip/path-
traversal (every entry's resolved path checked against the
extraction root before any write; any `".."` component rejected
outright), archive size bombs (both per-entry and running total bytes
bounded mid-extraction), and secrets (environment **values** are
never read from inside an archive at all — `EnvironmentStore` lives
in a directory entirely separate from any app's files, so a code
update or rollback can never touch configured values). Updates
preserve the previous version for `rollback()`. No GitHub repository
import was built — left as a documented future extension exactly as
the task allowed, rather than risk weakening security this phase.

`AppDeployerTest` — 6 tests: zip-slip entry rejected and never
written outside the target directory, an oversized archive rejected,
a missing manifest rejected, a validly imported Python app **actually
runs** through `LocalSubprocessProvider`, an update preserves a
previously configured environment value untouched, rollback restores
the previous version's real code.

## Stage 6 — EanXP compatibility target (EanHost-Android, read-only audit of EanXP)

Audited a local EanXP checkout's real `requirements.txt` and `main.py`:
Python 3.10+ (uses `X | None` union syntax), dependencies
`discord.py`/`aiosqlite`/`python-dotenv`/`flask`/`aiohttp`, entry
point `main.py`, no external database server (a single sqlite file
kept next to the script, not the CWD — EanXP's own `exp_data.db`
pattern), env vars `DISCORD_TOKEN`/`E_XP_DEBUG`/`E_XP_TESTMODE`/
`PORT`, one inbound HTTP port (its keep-alive endpoint), and an
outbound Discord Gateway connection in the real app only.

`EanXpCompatibilityFixtureTest` builds a **sanitized** fixture
mirroring that real structure — sqlite file next to the script, a
`PORT`-based HTTP endpoint, a `DISCORD_TOKEN` read but **never
connected to anything** — using stdlib `sqlite3`/`http.server`
instead of `aiosqlite`/`flask` so the test needs no PyPI access and
makes zero Discord calls. No production secret or real Discord
credential is read, sent, or referenced anywhere in the fixture or
the test. It runs as a real `LocalSubprocessProvider`-managed
subprocess, is queried over a real HTTP request against its real
socket, and is confirmed to have really created its sqlite file.

A second test, `smallNodeAppProvesTheArchitectureIsNotPythonSpecific`,
runs a small real Node.js app the same way. Both are real running
subprocesses, never simulated status indicators.

## Stage 7, 8, 9 — not built this phase; stated plainly

- **Stage 7 (UI extension)**: not started. The existing Servers
  fragment from phase2.1 still only knows the built-in test kinds;
  it is not yet wired to `RuntimeProvider`/`AppDeployer`. This is the
  most visible remaining gap and the natural next increment.
- **Stage 8 (mixed six-node network with a deployed app)**: not
  built. `SixNodeSimTest` (phase2.1) still exercises connectivity
  only, not a deployed Python/Node application running through the
  wire protocol with disconnect/crash/restart/reconnect. The ten-
  minute soak with CPU/RSS/DB/WAL/network measurement was not
  attempted. Everything Stage 8 would demonstrate end-to-end (deploy,
  start, real logs, crash, bounded restart, remote stop, real
  termination) **is individually proven** by Stage 4/5's tests above,
  just not strung together into one live six-node session.
- **Stage 9 (native Android validation)**: no software emulator or
  CI-based Android runtime was attempted or available in this
  container. Robolectric was not investigated this phase either.
  What *is* done, per the task's own fallback instructions: real Go/
  Kotlin interoperability testing continued (Stage 1's tests), every
  runtime-provider test runs against isolated real Linux processes,
  and the real debug APK compiles and is attached below with its
  checksum.

## Full test evidence

```
$ go test ./... -short -race -timeout 120s   (EAN-Hub)
ok  github.com/Eandab0t/EAN-Hub/internal/agent
ok  github.com/Eandab0t/EAN-Hub/internal/controller
ok  github.com/Eandab0t/EAN-Hub/internal/identity
ok  github.com/Eandab0t/EAN-Hub/internal/protocol
ok  github.com/Eandab0t/EAN-Hub/internal/store

$ EAN_HUB_REPO=/path/to/ean-hub ./gradlew testDebugUnitTest -Deanhub.interop.required=true
com.eandab0t.eanhost.deploy.AppDeployerTest                          tests=6
com.eandab0t.eanhost.net.InteropTest                                 tests=1
com.eandab0t.eanhost.net.ProtocolTest                                tests=6
com.eandab0t.eanhost.net.SixNodeSimTest                              tests=1
com.eandab0t.eanhost.runtime.provider.EanXpCompatibilityFixtureTest  tests=2
com.eandab0t.eanhost.runtime.provider.LocalSubprocessProviderTest    tests=7
com.eandab0t.eanhost.runtime.provider.SimulatedTermuxBridgeTest      tests=2
com.eandab0t.eanhost.workload.DurabilityCorrectionsTest              tests=4
com.eandab0t.eanhost.workload.WorkloadSupervisorTest                 tests=5
--- total: 34 tests, 0 failures, 0 skipped ---
BUILD SUCCESSFUL

$ ./gradlew assembleDebug
BUILD SUCCESSFUL
app-debug.apk sha256: 461371cf0ada6781097bbb83d1d5af781cc7c1f963b46268fed8af01b0dda891
```

The `-Deanhub.interop.required=true` flag is the correction #10 gate
from phase2.1: with the Go repo unreachable, the same command fails
the build instead of silently skipping (re-verified this phase, not
just inherited).

## Validation levels (repeated from phase2.1, still the honest line)

- **Real-subprocess-validated**: every Stage 4/5/6 test launches an
  actual `python3`/`node` process on this machine and inspects its
  actual stdout, actual exit code, actual liveness, and (Stage 6)
  actual HTTP responses from an actual socket.
- **JVM-protocol-validated**: Stage 1's wire-level corrections, driven
  by hand-crafted raw TLS clients against the real compiled
  `endehubd` binary.
- **Compiled but not Android-runtime-validated**: the deployment and
  runtime-provider code compiles against the real Android SDK and the
  debug APK builds, but none of it has run on an emulator or device.
- **Contract-only, explicitly simulated**: Stage 3's Termux bridge.

## Security findings

- Confirmed `LocalSubprocessProvider` never builds a shell string from
  manifest fields — `ProcessBuilder(argv)`, not `sh -c`.
- Confirmed `AppDeployer` rejects zip-slip and path-traversal entries
  before any byte is written outside the destination, and bounds
  archive size during extraction, not after.
- Confirmed environment secrets for a deployed app are stored outside
  that app's own directory tree, so a code update/rollback cannot
  touch them.
- The Stage 1 fix to `CompleteJobForNode`'s overwrite guard is a
  deliberate, narrow widening (only `"unknown"` can be overwritten,
  only once, only by a real outcome) — reviewed for the risk of
  reopening the original "stray late result" problem phase1.1 closed;
  it does not, because `"unknown"` is never an agent-reported value,
  only a controller-written placeholder.

## Remaining limitations (explicit)

1. No UI wiring from `RuntimeProvider`/`AppDeployer` to the Servers
   screen yet (Stage 7).
2. No live six-node deployed-application demonstration or ten-minute
   resource-measurement soak (Stage 8).
3. No Android emulator, device, or Robolectric validation of any kind
   this phase (Stage 9) — everything Android-specific is compile-
   verified only.
4. Termux integration is contract + simulated-adapter only; no real
   RUN_COMMAND round trip has ever been attempted, because no Termux
   or Android runtime exists in this environment.
5. No GitHub repository import for deployment (left as a documented
   future extension, as the task allowed).
6. The Go agent still has no ack-gated resend queue of its own (only
   the Kotlin client does) — noted already in phase2.1's report,
   still true.
7. `LocalSubprocessProvider`'s dependency installers (`pip install
   --user`, `npm install`) were implemented and exercised by code
   path but not exercised by a test that actually installs a real
   package (to avoid depending on PyPI/npm registry reachability in
   CI); they are untested beyond "the command is built correctly."

Co-Authored-By: Claude Sonnet 5 <noreply@anthropic.com>
