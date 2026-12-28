package com.eandab0t.eanhost.runtime.provider

import java.io.File

/**
 * What kind of thing a provider hosts. "TEST" is the predefined
 * whitelisted kinds WorkloadSupervisor already ran before this
 * milestone (echo/delay/counter/resource_report); PYTHON/NODE are
 * real application runtimes (phase2.2 Stage2/Stage4).
 */
enum class AppRuntime { TEST, PYTHON, NODE }

/**
 * Everything one hosted application needs to run, independent of
 * which provider actually runs it. No field here is ever
 * string-concatenated into a shell command (phase2.2 Stage4): a
 * provider that execs a process passes [entryPoint]/[args] as a
 * structured argv list, never through `sh -c`.
 */
data class AppManifest(
    val id: String,
    val runtime: AppRuntime,
    val workingDir: File,
    val entryPoint: String,       // e.g. "main.py" or "index.js" — a relative path under workingDir, validated by the provider
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val dependencyManifest: String? = null, // e.g. "requirements.txt" or "package.json", relative to workingDir
    val maxRestarts: Int = 3,
    val timeoutSec: Int = 0,      // 0 = no timeout; long-running apps normally leave this unset
)

enum class ProcessState { NOT_STARTED, INSTALLING_DEPENDENCIES, STARTING, RUNNING, STOPPING, STOPPED, CRASHED, RESTART_LIMIT_REACHED, TIMED_OUT }

/** A bounded, thread-safe ring buffer for one stream's lines — used
 * for both stdout and stderr, kept separate per phase2.2 Stage4.
 * Bounding the line COUNT alone is not a byte bound (phase2.3
 * Stage8.1 finding: "unbounded log bytes despite bounded line
 * counts") — a single pathological line with no newline could still
 * grow this without limit, so each line is itself truncated before
 * it is stored. */
internal const val MAX_LOG_LINE_CHARS = 4000

class BoundedLog(private val maxLines: Int = 1000, private val maxLineChars: Int = MAX_LOG_LINE_CHARS) {
    private val lines = ArrayDeque<String>()
    private val lock = Object()
    fun append(line: String) = synchronized(lock) {
        val bounded = if (line.length > maxLineChars) line.take(maxLineChars) + "...[truncated]" else line
        lines.addLast(bounded)
        while (lines.size > maxLines) lines.removeFirst()
    }
    fun snapshot(): List<String> = synchronized(lock) { lines.toList() }
    fun clear() = synchronized(lock) { lines.clear() }
}

/** True if [candidate]'s real, resolved path is [root] itself or
 * genuinely nested under it. A bare `startsWith(root.canonicalPath)`
 * string comparison is wrong (phase2.3 Stage8.1: "incorrect
 * string-prefix path containment checks") — e.g. `/tmp/app12` passes
 * a naive `startsWith("/tmp/app1")` check despite being a sibling,
 * not a child. Shared with AppDeployer's own containment checks so
 * the fix lives in exactly one place. */
fun isPathWithin(root: File, candidate: File): Boolean {
    val rootPath = root.canonicalPath
    val candidatePath = candidate.canonicalPath
    return candidatePath == rootPath || candidatePath.startsWith(rootPath + File.separator)
}

/** Observed, live state of one hosted application — distinct from the
 * operator's *desired* state (phase2.2 Stage4's explicit requirement):
 * [desiredRunning] is what the operator asked for; [state] is what the
 * provider has actually observed happen. The two can disagree, e.g.
 * right after a crash, until the supervisor reconciles them. */
class ManagedApp(val manifest: AppManifest) {
    @Volatile var state: ProcessState = ProcessState.NOT_STARTED
    @Volatile var desiredRunning: Boolean = false
    @Volatile var pid: Long? = null
    @Volatile var lastExitCode: Int? = null
    @Volatile var lastCrashReason: String? = null
    val restartCount = java.util.concurrent.atomic.AtomicInteger(0)
    val stdout = BoundedLog()
    val stderr = BoundedLog()
}

/**
 * Shared contract every runtime provider implements (phase2.2 Stage2).
 * A provider is purely about running one kind of application
 * somewhere; it never touches WorkloadSupervisor or EanHubClient
 * directly — those stay provider-agnostic, exactly as the review asks
 * ("keep provider-specific functionality separate from the workload
 * supervisor").
 */
interface RuntimeProvider {
    val runtime: AppRuntime

    /** True if this provider believes it can run [runtime] applications
     * on this device right now (a runtime binary found, an IPC channel
     * reachable, etc.) — never a guess, never true "because it usually
     * works." */
    fun discover(): Boolean

    /** Checks [manifest] against whatever this provider actually
     * requires (entry point exists, runtime version compatible, etc.)
     * before anything is started. Returns a human-readable list of
     * problems; empty means compatible. */
    fun checkCompatibility(manifest: AppManifest): List<String>

    /** Installs [manifest]'s declared dependencies, if any, through an
     * explicitly authorized, structured command — never a raw shell
     * string built from manifest fields. */
    fun installDependencies(manifest: AppManifest, app: ManagedApp): Boolean

    fun start(app: ManagedApp)
    fun stop(app: ManagedApp)
    fun restart(app: ManagedApp) {
        stop(app)
        start(app)
    }
}
