package com.eandab0t.eanhost.runtime.provider

/**
 * Contract for Termux's documented, permission-gated RUN_COMMAND
 * interface (phase2.2 Stage3). This interface is deliberately
 * narrower than [RuntimeProvider]'s start/stop/restart: RUN_COMMAND is
 * a fire-a-command-and-get-a-result Intent API, not a process
 * supervision API — Termux does not hand back a live process handle
 * this app can poll or kill, so a provider built only on RUN_COMMAND
 * cannot promise reliable supervision of an arbitrary long-running
 * process (this is explicitly called out, not glossed over: see
 * [TermuxRunCommandBridge]'s class doc and the completion report's
 * limitations). A real "stop a hosted app" or "restart it on crash"
 * guarantee needs a small, authorized Termux-side workload runner
 * script that this app talks to over its own channel — sketched in
 * [TermuxWorkloadRunnerContract] below, not implemented this phase.
 */
interface TermuxRunCommandBridge {
    /** True if the Termux app is installed AND has granted this app's
     * package permission to invoke RUN_COMMAND (Termux's own
     * `allow-external-apps` property plus the RUN_COMMAND permission)
     * — never true just because the Termux package exists. */
    fun isAvailableAndAuthorized(): Boolean

    /** Runs one short, harmless diagnostic command (e.g. `python3
     * --version`, `node --version`, `pkg list-installed`) and returns
     * its result. Never a supervised long-running process — see the
     * class doc. */
    fun runDiagnostic(command: String, args: List<String>): TermuxCommandResult
}

data class TermuxCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    /** True if this result came from the real Termux RUN_COMMAND
     * Intent/service round trip. False means it was synthesized by
     * [SimulatedTermuxBridge] because no real Android/Termux runtime
     * was reachable — callers (and any UI built on this) MUST
     * surface [simulated] rather than silently presenting a
     * simulated result as a real device measurement (the review's
     * explicit "do not claim actual Android or Termux execution
     * based on JVM tests" rule, applied here). */
    val simulated: Boolean,
)

/**
 * Fallback used whenever the real Android/Termux RUN_COMMAND path is
 * unreachable (this entire dev sandbox: no Android runtime of any
 * kind exists here, so this is the ONLY bridge this phase could ever
 * exercise). Every result it returns has [TermuxCommandResult.simulated]
 * = true, and every stdout line is prefixed so it can never be
 * mistaken for genuine Termux output if it leaks into a log anywhere.
 */
class SimulatedTermuxBridge(
    private val termuxInstalled: Boolean = false,
    private val authorized: Boolean = false,
) : TermuxRunCommandBridge {
    override fun isAvailableAndAuthorized(): Boolean = termuxInstalled && authorized

    override fun runDiagnostic(command: String, args: List<String>): TermuxCommandResult {
        if (!isAvailableAndAuthorized()) {
            return TermuxCommandResult(
                exitCode = -1,
                stdout = "",
                stderr = "[SIMULATED] Termux is not installed or not authorized for RUN_COMMAND " +
                    "(this app has no way to invoke it without a real Android device/emulator " +
                    "with Termux installed and its allow-external-apps property enabled).",
                simulated = true,
            )
        }
        // Even in the "authorized" simulated branch, this never claims
        // a version number or real tool output it hasn't observed —
        // it reports that it WOULD have run the command, nothing more.
        return TermuxCommandResult(
            exitCode = 0,
            stdout = "[SIMULATED] would run: $command ${args.joinToString(" ")} " +
                "(no real Termux RUN_COMMAND round trip occurred; this environment has no Android runtime)",
            stderr = "",
            simulated = true,
        )
    }
}

/**
 * Sketch, not implemented this phase: reliable long-running process
 * supervision through Termux needs more than RUN_COMMAND's one-shot
 * fire-and-result model. The intended design is a small, explicitly
 * authorized shell script installed into Termux's own home directory
 * (via one RUN_COMMAND invocation, with the operator's explicit
 * confirmation) that itself runs as a persistent Termux process
 * (e.g. under `termux-wake-lock` + a simple supervisor loop) and
 * exposes a narrow local control channel (a Unix domain socket or a
 * loopback TCP port) that this app's [RuntimeProvider] side talks to
 * for start/stop/restart/stdout-stderr, instead of trying to get that
 * out of RUN_COMMAND directly. This keeps the actual process
 * management logic symmetric with [LocalSubprocessProvider] while
 * respecting that Termux is a separate, sandboxed Android app this
 * one must never read the private files of or bypass permissions on.
 */
interface TermuxWorkloadRunnerContract {
    fun installRunnerScript(): Boolean
    fun startViaRunner(manifest: AppManifest): Boolean
    fun stopViaRunner(appId: String): Boolean
}
