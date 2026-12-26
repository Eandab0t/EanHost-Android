# Termux licensing & integration review (read before any Termux code lands)

Done before writing any Termux-touching code, per the Part 2 instruction
to review this first.

## Licensing facts

- The Termux app, and most of its core infrastructure (`termux-app`,
  `termux-api`, `termux-boot`, `termux-services`, `termux-tasker`), are
  **GPLv3**.
- `termux-packages` (the apt-style package repo Termux ships) is a
  collection of independently-licensed upstream projects, re-packaged;
  licenses vary per package (many MIT/BSD/Apache, some GPL, a few with
  redistribution restrictions). Any specific package would need its own
  license check before being bundled.
- EanHost-Android (this repo) is **MIT**.

## What this means for EanHost-Android 2.0

GPLv3 is copyleft: incorporating GPLv3 source (even a modified fragment)
into this APK would require the incorporating work to also be
GPLv3-licensed, which is incompatible with keeping this repo MIT. So:

- **Do not vendor, fork, or statically link Termux app/API source** into
  this app.
- **Do not bundle Termux packages** inside this APK's assets as a
  private package manager.
- **Do** treat Termux as an independent, separately-installed app and
  integrate through its public, documented IPC surface only:
  - `RUN_COMMAND` intent to `com.termux.app.RunCommandService` (requires
    the user to explicitly allow-list the calling app's package name in
    Termux's own `allow-external-apps` property — a Termux-side
    permission model added after Android tightened background-execution
    rules; EanHost-Android cannot run Termux commands without the user
    doing this once in Termux's own config).
  - Termux:API's broadcast-based commands, for devices that also have
    the Termux:API add-on installed.
  - Reading/writing files under Termux's `files/home` **only** through
    Android's Storage Access Framework / `content://` if the OS version
    requires it — never by assuming a raw filesystem path is reachable,
    which varies by Android version and Termux's own storage model.
- This IPC-only approach is exactly "supported permission-gated
  interfaces" from the brief, and keeps EanHost-Android's own code
  entirely separate from (not derived from) Termux's GPLv3 code.

## Consequence for Part 3 (Runtime manager)

The initial milestone's runtime manager **detects** whether Termux is
installed and whether the user has allow-listed EanHost-Android in it;
it does not ship, patch, or re-host any Termux code. If Termux isn't
installed or isn't allow-listed, the UI says so explicitly rather than
pretending a workload ran — this is also the Part 3 instruction ("do
not pretend a workload is running if the runtime is unavailable").

## Longer-term (architecture B/C from the brief)

A self-contained runtime (bypassing Termux entirely, e.g. bundling a
statically-built Python/Node via Chaquopy or a from-scratch sandboxed
exec environment) avoids the GPLv3 question altogether, at the cost of
reimplementing what Termux's package ecosystem already solves. This
review's recommendation: stay on architecture A (native APK + optional
Termux IPC) for Phase "v2 native-hosting", and revisit a self-contained
runtime only once the whitelisted-job model (same one EAN-Hub's agent
already uses: echo/resource_report/delay-equivalent, no arbitrary exec)
has proven the supervision/reliability story end-to-end.
