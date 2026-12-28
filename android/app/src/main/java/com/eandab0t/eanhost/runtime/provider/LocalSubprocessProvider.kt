package com.eandab0t.eanhost.runtime.provider

import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Runs real Python/Node.js applications as isolated OS subprocesses
 * (phase2.2 Stage2/Stage4; hardened in phase2.3 Stage8.1). This is
 * the "isolated Linux process" provider the review explicitly asked
 * NOT to be misrepresented as Android execution, nor as a security
 * sandbox: an ordinary OS subprocess with a restricted environment
 * and structured argv is process ISOLATION (separate address space,
 * controllable lifecycle), not a security BOUNDARY against a hostile
 * application — it still runs as this app's own user, with whatever
 * filesystem/network access that user has. See the completion
 * report's security findings for the actual boundary this provides.
 *
 * Every argv passed to [ProcessBuilder] is a structured list built
 * from [AppManifest] fields individually — never a shell string built
 * by concatenating manifest fields together, so there is no injection
 * path from an application's own declared name, entry point or
 * dependency list into an arbitrary shell command (Stage4's explicit
 * requirement).
 */
class LocalSubprocessProvider(
    appRuntime: AppRuntime,
    private val interpreterPath: String,   // e.g. "python3" or "node" — resolved once at construction, not per-launch
    private val dependencyInstallTimeoutSec: Long = 120,
    private val installerArgv: (workingDir: File) -> List<String>,
) : RuntimeProvider {
    override val runtime: AppRuntime = appRuntime

    private val processes = java.util.concurrent.ConcurrentHashMap<String, Process>()
    private val timeoutWatchers = java.util.concurrent.ConcurrentHashMap<String, Thread>()
    // One lock per app id: start/stop/restart for the SAME id are
    // serialized (phase2.3 Stage8.1 "duplicate process creation under
    // concurrent operations" / "restart and shutdown races") — two
    // concurrent start() calls for the same id (e.g. a retried API
    // request racing the original) can no longer both pass "nothing
    // running yet" and both spawn a process.
    private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private fun lockFor(id: String): Any = locks.computeIfAbsent(id) { Any() }

    companion object {
        /** Finds an interpreter on PATH without shelling out to `which`
         * via a string — ProcessBuilder itself resolves a bare command
         * name against PATH when no path separator is present, so this
         * just confirms that resolution actually works. */
        fun locate(vararg candidates: String): String? {
            for (c in candidates) {
                try {
                    val p = ProcessBuilder(c, "--version").redirectErrorStream(true).start()
                    if (p.waitFor(5, TimeUnit.SECONDS)) return c
                    p.destroyForcibly()
                } catch (_: Exception) { /* not found or not runnable; try the next candidate */ }
            }
            return null
        }

        /** Per-app virtual environment path — isolated from the
         * system/user-wide Python site-packages (phase2.3 Stage8.1:
         * "Python dependency installation using global or user-wide
         * environments" must not happen). Lives inside the app's own
         * code directory for now; a known limitation (see completion
         * report) is that this means it is recreated on every
         * redeploy rather than surviving independently like
         * AppDeployer's data directory does. */
        private fun venvDir(workingDir: File) = File(workingDir, ".eanhost-venv")
        private fun venvPython(workingDir: File) = File(venvDir(workingDir), "bin/python3")

        fun python(): LocalSubprocessProvider? {
            val interp = locate("python3", "python") ?: return null
            return LocalSubprocessProvider(AppRuntime.PYTHON, interp) { workingDir ->
                // Create the venv (idempotent — `venv` leaves an
                // existing one alone) then install into it, never
                // into the system or user site-packages.
                listOf(interp, "-c",
                    "import venv, subprocess, sys; " +
                        "venv.EnvBuilder(with_pip=True).create(r'${venvDir(workingDir).absolutePath}'); " +
                        "subprocess.check_call([r'${venvPython(workingDir).absolutePath}', '-m', 'pip', 'install', '-r', 'requirements.txt'])")
            }
        }

        fun node(): LocalSubprocessProvider? {
            val interp = locate("node") ?: return null
            val npm = locate("npm") ?: "npm"
            return LocalSubprocessProvider(AppRuntime.NODE, interp) { _ ->
                // npm install is already application-scoped by nature
                // (node_modules lives under the project's own
                // workingDir, never a global/shared location) as long
                // as --global is never passed, which it never is here.
                listOf(npm, "install", "--no-audit", "--no-fund")
            }
        }
    }

    /** The interpreter actually used to run an app with [workingDir]:
     * the per-app venv's own python if one was created there,
     * otherwise this provider's system interpreter (an app with no
     * dependency manifest never gets a venv, and still has to run). */
    private fun resolvedInterpreter(workingDir: File): String {
        val venvPy = venvPython(workingDir)
        return if (runtime == AppRuntime.PYTHON && venvPy.isFile) venvPy.absolutePath else interpreterPath
    }

    override fun discover(): Boolean = locate(interpreterPath) != null

    override fun checkCompatibility(manifest: AppManifest): List<String> {
        val problems = mutableListOf<String>()
        if (manifest.runtime != runtime) problems += "provider is for $runtime, manifest asks for ${manifest.runtime}"
        if (!manifest.workingDir.isDirectory) problems += "working directory ${manifest.workingDir} does not exist"
        val entry = File(manifest.workingDir, manifest.entryPoint)
        if (!entry.isFile) problems += "entry point ${manifest.entryPoint} not found under ${manifest.workingDir}"
        // Reject any entry point that escapes workingDir (path traversal) —
        // the same protection AppDeployer's import needs, applied here
        // too since a manifest can in principle come from an import.
        // isPathWithin, not a naive startsWith (Stage8.1 finding).
        if (!isPathWithin(manifest.workingDir, entry)) {
            problems += "entry point escapes its declared working directory"
        }
        return problems
    }

    override fun installDependencies(manifest: AppManifest, app: ManagedApp): Boolean {
        val manifestFile = manifest.dependencyManifest ?: return true
        val f = File(manifest.workingDir, manifestFile)
        if (!f.isFile) {
            app.stderr.append("[provider] dependency manifest $manifestFile not found; skipping install")
            return true // no declared dependencies to install is not a failure
        }
        app.state = ProcessState.INSTALLING_DEPENDENCIES
        val argv = installerArgv(manifest.workingDir)
        app.stdout.append("[provider] installing dependencies (isolated per-app environment)")
        val proc = try {
            ProcessBuilder(argv).directory(manifest.workingDir).redirectErrorStream(true).start()
        } catch (e: Exception) {
            app.stderr.append("[provider] dependency install error: ${e.message}")
            return false
        }
        // Drain concurrently: reading to EOF first would block here
        // until the installer exits, so the deadline below could never
        // fire for a hung dependency command.
        val outputDrainer = Thread({ drainInto(proc.inputStream, app.stdout) }, "install-output-${manifest.id}")
            .apply { isDaemon = true; start() }
        val finished = proc.waitFor(dependencyInstallTimeoutSec, TimeUnit.SECONDS)
        if (!finished) {
            // A timed-out install is a DEFINITE failure, not an
            // uncertain one left running (Stage8.1: "dependency
            // installation without reliable execution deadlines" /
            // "uncertain operations retried without sufficient
            // evidence") — the process is killed here, so a caller
            // that later retries knows for certain nothing from this
            // attempt is still running in the background.
            proc.destroyForcibly()
            proc.waitFor(5, TimeUnit.SECONDS)
            proc.inputStream.close()
            outputDrainer.join(1000)
            app.stderr.append("[provider] dependency install timed out after ${dependencyInstallTimeoutSec}s and was killed")
            return false
        }
        outputDrainer.join(1000)
        val ok = proc.exitValue() == 0
        if (!ok) app.stderr.append("[provider] dependency install failed with exit code ${proc.exitValue()}")
        return ok
    }

    override fun start(app: ManagedApp): Unit = synchronized(lockFor(app.manifest.id)) {
        val m = app.manifest
        if (app.state == ProcessState.RUNNING || app.state == ProcessState.STARTING) {
            return@synchronized // already running/starting under this same lock; a concurrent duplicate start is a no-op
        }
        app.state = ProcessState.STARTING
        app.desiredRunning = true
        val interp = resolvedInterpreter(m.workingDir)
        val argv = listOf(interp, m.entryPoint) + m.args
        val pb = ProcessBuilder(argv).directory(m.workingDir)
        // Start from a MINIMAL environment, not this app's own full
        // process environment (Stage8.1: "application inheritance of
        // unrelated environment variables" — ProcessBuilder.environment()
        // otherwise hands the child this app's complete env, which can
        // include things the hosted application has no business
        // seeing). Only PATH/HOME (needed for the interpreter and any
        // tool it shells out to) plus the manifest's own declared
        // variables are passed through.
        val env = pb.environment()
        env.clear()
        System.getenv("PATH")?.let { env["PATH"] = it }
        System.getenv("HOME")?.let { env["HOME"] = it }
        env.putAll(m.env) // preserved independently of application code
        pb.redirectErrorStream(false)
        val proc = try {
            pb.start()
        } catch (e: Exception) {
            app.state = ProcessState.CRASHED
            app.lastCrashReason = "failed to start: ${e.message}"
            app.stderr.append("[provider] failed to start: ${e.message}")
            return@synchronized
        }
        processes[m.id] = proc
        app.pid = processPid(proc)
        app.state = ProcessState.RUNNING

        Thread({ drainInto(proc.inputStream, app.stdout) }, "stdout-${m.id}").also { it.isDaemon = true; it.start() }
        Thread({ drainInto(proc.errorStream, app.stderr) }, "stderr-${m.id}").also { it.isDaemon = true; it.start() }

        if (m.timeoutSec > 0) {
            val tw = Thread {
                try {
                    Thread.sleep(m.timeoutSec * 1000L)
                    if (proc.isAlive) {
                        app.state = ProcessState.TIMED_OUT
                        destroyTree(proc, app.pid)
                    }
                } catch (_: InterruptedException) { /* app finished or was stopped in time */ }
            }
            tw.isDaemon = true
            timeoutWatchers[m.id] = tw
            tw.start()
        }

        val watcher = Thread {
            val exit = try { proc.waitFor() } catch (_: InterruptedException) { -1 }
            timeoutWatchers.remove(m.id)?.interrupt()
            processes.remove(m.id)
            app.lastExitCode = exit
            synchronized(lockFor(m.id)) {
                if (!app.desiredRunning) {
                    app.state = ProcessState.STOPPED
                    return@synchronized
                }
                if (app.state == ProcessState.TIMED_OUT) {
                    app.lastCrashReason = "timed out after ${m.timeoutSec}s"
                    return@synchronized
                }
                if (exit == 0) {
                    app.state = ProcessState.STOPPED
                    return@synchronized
                }
                // A desired-running app that exited nonzero on its own is
                // a crash, bounded restart policy with backoff (Stage4):
                app.lastCrashReason = "exited with code $exit"
                val attempt = app.restartCount.incrementAndGet()
                if (attempt > m.maxRestarts) {
                    app.state = ProcessState.RESTART_LIMIT_REACHED
                    return@synchronized
                }
                app.state = ProcessState.CRASHED
                val backoffMs = minOf(1000L * (1L shl (attempt - 1)), 30_000L)
                Thread.sleep(backoffMs)
                if (app.desiredRunning) start(app)
            }
        }
        watcher.isDaemon = true
        watcher.start()
    }

    /** Stopping a workload must terminate its managed child process
     * (Stage4's explicit test requirement) — destroy(), then
     * destroyForcibly() if it doesn't exit promptly, never leaving an
     * orphan. [destroyTree] additionally makes a best-effort attempt
     * at the whole process tree (Stage8.1: "incomplete process-tree
     * termination" — a plain destroy() only signals the direct JVM
     * child, not grandchildren a Python/Node script may have spawned
     * itself). */
    override fun stop(app: ManagedApp) = synchronized(lockFor(app.manifest.id)) {
        app.desiredRunning = false
        app.state = ProcessState.STOPPING
        timeoutWatchers.remove(app.manifest.id)?.interrupt()
        val proc = processes[app.manifest.id] ?: run { app.state = ProcessState.STOPPED; return@synchronized }
        destroyTree(proc, app.pid)
        processes.remove(app.manifest.id)
        app.state = ProcessState.STOPPED
    }

    /** True only if the OS process this provider started for [appId]
     * is actually still alive right now — used by tests and by the
     * "stopping a workload terminates its child process" check,
     * rather than trusting [ManagedApp.state] alone. */
    fun isChildProcessAlive(appId: String): Boolean = processes[appId]?.isAlive == true

    /** `Process.pid()` is a Java 9+/Android API 26+ method; resolved
     * via reflection so this still compiles against older Android
     * API stubs. Returns null (never a guessed value) if unavailable
     * at runtime. */
    private fun processPid(proc: Process): Long? = try {
        // Reflect against the PUBLIC java.lang.Process class itself,
        // never proc.javaClass: the real runtime type is usually
        // java.lang.ProcessImpl, an internal, non-exported JDK class
        // — getMethod() on it still succeeds (the method itself is
        // public), but invoke() then throws IllegalAccessException
        // because the DECLARING CLASS isn't accessible across the
        // module boundary. Process.pid() has existed on the public
        // Process class itself since Java 9, so this resolves cleanly
        // while still not requiring this file to call proc.pid()
        // directly against Android's older compiled API level.
        val m = Process::class.java.getMethod("pid")
        m.invoke(proc) as? Long
    } catch (_: Exception) { null }

    /** Best-effort process-TREE termination: destroy()/destroyForcibly()
     * the direct child always; additionally, on a Linux host where a
     * pid is known, ask `pkill` to also terminate anything that child
     * spawned. This is explicitly best-effort and Linux-specific — it
     * depends on `pkill` being installed and on the pid resolving at
     * all (see [processPid]); a provider on a host without either
     * still terminates the direct child, just not any grandchildren.
     * Structured argv throughout, never a shell string. */
    private fun destroyTree(proc: Process, pid: Long?) {
        if (pid != null) killDescendants(pid, forcibly = false)
        proc.destroy()
        if (!proc.waitFor(3, TimeUnit.SECONDS)) {
            if (pid != null) killDescendants(pid, forcibly = true)
            proc.destroyForcibly()
            proc.waitFor(3, TimeUnit.SECONDS)
        }
    }

    /** Reliability fix (independent review finding: process-tree
     * termination was solely `pkill -P`, which does nothing at all
     * when `pkill` isn't installed — common on a minimal container
     * or Termux userland — silently leaving every grandchild
     * running). This instead walks `/proc` itself to find every
     * descendant of [rootPid], recursively, by parsing each
     * process's own ppid out of `/proc/<pid>/stat` — available on
     * essentially any Linux kernel, no extra binary required — and
     * signals each one directly with the much more commonly present
     * `kill` command, as structured argv (never a shell string).
     * `pkill -P` is kept as a second, independent attempt afterward:
     * belt-and-suspenders, not a replacement, since a process this
     * walk cannot see (one that re-parented before the scan ran) may
     * still be it's own `-P` pkill target on a system that does have
     * it installed. */
    private fun killDescendants(rootPid: Long, forcibly: Boolean) {
        val signal = if (forcibly) "-KILL" else "-TERM"
        for (childPid in findDescendantPids(rootPid)) {
            try {
                ProcessBuilder("kill", signal, childPid.toString()).start().waitFor(1, TimeUnit.SECONDS)
            } catch (_: Exception) { /* no /proc, no `kill` binary, or the process already exited; try the next one */ }
        }
        try {
            ProcessBuilder("pkill", signal, "-P", rootPid.toString()).start().waitFor(1, TimeUnit.SECONDS)
        } catch (_: Exception) { /* pkill not available; the /proc walk above is the primary mechanism now */ }
    }

    /** Every living process whose ppid chain leads back to [rootPid],
     * found by reading every numeric entry under `/proc` once and
     * building a parent->children map — O(processes on the system),
     * not recursive per-pid /proc reads, so this stays cheap even
     * with many descendants. Returns an empty set (never throws) on
     * any platform without a `/proc` filesystem. */
    private fun findDescendantPids(rootPid: Long): Set<Long> {
        val procDir = File("/proc")
        if (!procDir.isDirectory) return emptySet()
        val childrenOf = HashMap<Long, MutableList<Long>>()
        for (entry in procDir.listFiles() ?: emptyArray()) {
            val pid = entry.name.toLongOrNull() ?: continue
            val stat = File(entry, "stat")
            val text = try { stat.readText() } catch (_: Exception) { continue }
            // Format: "pid (comm) state ppid ...". comm can itself
            // contain spaces/parens, so split on the LAST ')' rather
            // than on whitespace naively.
            val afterComm = text.substringAfterLast(')').trim()
            val fields = afterComm.split(" ")
            if (fields.size < 2) continue
            val ppid = fields[1].toLongOrNull() ?: continue
            childrenOf.getOrPut(ppid) { mutableListOf() }.add(pid)
        }
        val result = mutableSetOf<Long>()
        val queue = ArrayDeque<Long>()
        queue.add(rootPid)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (child in childrenOf[current] ?: emptyList()) {
                if (result.add(child)) queue.add(child)
            }
        }
        return result
    }

    private fun drainInto(stream: java.io.InputStream, log: BoundedLog) {
        try {
            InputStreamReader(stream).use { reader ->
                val buffer = CharArray(4096)
                val line = StringBuilder()
                var truncated = false
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    for (i in 0 until count) {
                        val char = buffer[i]
                        if (char == '\n') {
                            log.append(line.toString() + if (truncated) "...[truncated]" else "")
                            line.setLength(0)
                            truncated = false
                        } else if (char != '\r') {
                            if (line.length < MAX_LOG_LINE_CHARS - "...[truncated]".length) line.append(char) else truncated = true
                        }
                    }
                }
                if (line.isNotEmpty() || truncated) log.append(line.toString() + if (truncated) "...[truncated]" else "")
            }
        } catch (_: Exception) { /* stream closed when the process exits/is destroyed */ }
    }
}
