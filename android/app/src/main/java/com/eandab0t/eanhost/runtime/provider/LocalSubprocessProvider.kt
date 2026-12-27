package com.eandab0t.eanhost.runtime.provider

import java.io.BufferedReader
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
        drainInto(proc.inputStream, app.stdout)
        val finished = proc.waitFor(120, TimeUnit.SECONDS)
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
            app.stderr.append("[provider] dependency install timed out after 120s and was killed")
            return false
        }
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
        val m = proc.javaClass.getMethod("pid")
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
        if (pid != null) {
            try {
                val pkill = ProcessBuilder("pkill", "-TERM", "-P", pid.toString()).start()
                pkill.waitFor(3, TimeUnit.SECONDS)
            } catch (_: Exception) { /* pkill not available; direct-child destroy below still applies */ }
        }
        proc.destroy()
        if (!proc.waitFor(3, TimeUnit.SECONDS)) {
            if (pid != null) {
                try {
                    val pkillForce = ProcessBuilder("pkill", "-KILL", "-P", pid.toString()).start()
                    pkillForce.waitFor(3, TimeUnit.SECONDS)
                } catch (_: Exception) { }
            }
            proc.destroyForcibly()
            proc.waitFor(3, TimeUnit.SECONDS)
        }
    }

    private fun drainInto(stream: java.io.InputStream, log: BoundedLog) {
        try {
            BufferedReader(InputStreamReader(stream)).use { r ->
                var line: String?
                while (true) {
                    line = r.readLine() ?: break
                    log.append(line!!)
                }
            }
        } catch (_: Exception) { /* stream closed when the process exits/is destroyed */ }
    }
}
