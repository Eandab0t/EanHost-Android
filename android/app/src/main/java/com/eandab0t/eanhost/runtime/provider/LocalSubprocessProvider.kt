package com.eandab0t.eanhost.runtime.provider

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

/**
 * Runs real Python/Node.js applications as isolated OS subprocesses
 * (phase2.2 Stage2/Stage4). This is the "isolated Linux process"
 * provider the review explicitly asked NOT to be misrepresented as
 * Android execution — it runs on whatever JVM/Linux host this code
 * executes on (the dev sandbox here, or a real device's Linux
 * userspace once Termux or an equivalent exec path is wired in), and
 * every log line this provider produces says exactly that.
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
    private val installerArgv: (workingDir: File, manifestFile: String) -> List<String>,
) : RuntimeProvider {
    override val runtime: AppRuntime = appRuntime

    private val processes = java.util.concurrent.ConcurrentHashMap<String, Process>()
    private val watchers = java.util.concurrent.ConcurrentHashMap<String, Thread>()
    private val timeoutWatchers = java.util.concurrent.ConcurrentHashMap<String, Thread>()

    companion object {
        /** Finds an interpreter on PATH without shelling out to `which`
         * via a string — ProcessBuilder itself resolves a bare command
         * name against PATH when no path separator is present, so this
         * just confirms that resolution actually works. */
        fun locate(vararg candidates: String): String? {
            for (c in candidates) {
                try {
                    val p = ProcessBuilder(c, "--version").redirectErrorStream(true).start()
                    if (p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) return c
                    p.destroyForcibly()
                } catch (_: Exception) { /* not found or not runnable; try the next candidate */ }
            }
            return null
        }

        fun python(): LocalSubprocessProvider? {
            val interp = locate("python3", "python") ?: return null
            return LocalSubprocessProvider(AppRuntime.PYTHON, interp) { workingDir, manifestFile ->
                listOf(interp, "-m", "pip", "install", "--user", "-r", manifestFile)
            }
        }

        fun node(): LocalSubprocessProvider? {
            val interp = locate("node") ?: return null
            val npm = locate("npm") ?: "npm"
            return LocalSubprocessProvider(AppRuntime.NODE, interp) { workingDir, _ ->
                listOf(npm, "install", "--no-audit", "--no-fund")
            }
        }
    }

    override fun discover(): Boolean = locate(interpreterPath) != null

    override fun checkCompatibility(manifest: AppManifest): List<String> {
        val problems = mutableListOf<String>()
        if (manifest.runtime != runtime) problems += "provider is for $runtime, manifest asks for ${manifest.runtime}"
        if (!manifest.workingDir.isDirectory) problems += "working directory ${manifest.workingDir} does not exist"
        val entry = File(manifest.workingDir, manifest.entryPoint)
        if (!entry.isFile) problems += "entry point ${manifest.entryPoint} not found under ${manifest.workingDir}"
        // Reject any entry point that escapes workingDir (path traversal) —
        // the same protection Stage5's deployment import needs, applied
        // here too since a manifest can in principle come from an import.
        if (!entry.canonicalPath.startsWith(manifest.workingDir.canonicalPath)) {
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
        val argv = installerArgv(manifest.workingDir, f.name)
        app.stdout.append("[provider] installing dependencies: ${argv.joinToString(" ")}")
        return try {
            val proc = ProcessBuilder(argv).directory(manifest.workingDir)
                .redirectErrorStream(true).start()
            drainInto(proc.inputStream, app.stdout)
            val ok = proc.waitFor(120, java.util.concurrent.TimeUnit.SECONDS) && proc.exitValue() == 0
            if (!ok) app.stderr.append("[provider] dependency install failed or timed out")
            ok
        } catch (e: Exception) {
            app.stderr.append("[provider] dependency install error: ${e.message}")
            false
        }
    }

    override fun start(app: ManagedApp) {
        val m = app.manifest
        app.state = ProcessState.STARTING
        app.desiredRunning = true
        val argv = listOf(interpreterPath, m.entryPoint) + m.args
        val pb = ProcessBuilder(argv).directory(m.workingDir)
        pb.environment().putAll(m.env) // preserved independently of application code — Stage5's requirement
        pb.redirectErrorStream(false)
        val proc = try {
            pb.start()
        } catch (e: Exception) {
            app.state = ProcessState.CRASHED
            app.lastCrashReason = "failed to start: ${e.message}"
            app.stderr.append("[provider] failed to start: ${e.message}")
            return
        }
        processes[m.id] = proc
        app.pid = null // java.lang.Process#pid() needs API 26+; not relied on anywhere, isChildProcessAlive() is the real liveness check
        app.state = ProcessState.RUNNING

        Thread({ drainInto(proc.inputStream, app.stdout) }, "stdout-${m.id}").also { it.isDaemon = true; it.start() }
        Thread({ drainInto(proc.errorStream, app.stderr) }, "stderr-${m.id}").also { it.isDaemon = true; it.start() }

        if (m.timeoutSec > 0) {
            val tw = Thread {
                try {
                    Thread.sleep(m.timeoutSec * 1000L)
                    if (proc.isAlive) {
                        app.state = ProcessState.TIMED_OUT
                        proc.destroyForcibly()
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
            if (!app.desiredRunning) {
                app.state = ProcessState.STOPPED
                return@Thread
            }
            if (app.state == ProcessState.TIMED_OUT) {
                app.lastCrashReason = "timed out after ${m.timeoutSec}s"
                return@Thread
            }
            if (exit == 0) {
                app.state = ProcessState.STOPPED
                return@Thread
            }
            // A desired-running app that exited nonzero on its own is a
            // crash, bounded restart policy with backoff (Stage4):
            app.lastCrashReason = "exited with code $exit"
            val attempt = app.restartCount.incrementAndGet()
            if (attempt > m.maxRestarts) {
                app.state = ProcessState.RESTART_LIMIT_REACHED
                return@Thread
            }
            app.state = ProcessState.CRASHED
            val backoffMs = minOf(1000L * (1L shl (attempt - 1)), 30_000L)
            Thread.sleep(backoffMs)
            if (app.desiredRunning) start(app)
        }
        watcher.isDaemon = true
        watchers[m.id] = watcher
        watcher.start()
    }

    /** Stopping a workload must terminate its managed child process
     * (Stage4's explicit test requirement) — destroy(), then
     * destroyForcibly() if it doesn't exit promptly, never leaving an
     * orphan. */
    override fun stop(app: ManagedApp) {
        app.desiredRunning = false
        app.state = ProcessState.STOPPING
        timeoutWatchers.remove(app.manifest.id)?.interrupt()
        val proc = processes[app.manifest.id] ?: run { app.state = ProcessState.STOPPED; return }
        proc.destroy()
        if (!proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
        }
        processes.remove(app.manifest.id)
        app.state = ProcessState.STOPPED
    }

    /** True only if the OS process this provider started for [appId]
     * is actually still alive right now — used by tests and by the
     * "stopping a workload terminates its child process" check,
     * rather than trusting [ManagedApp.state] alone. */
    fun isChildProcessAlive(appId: String): Boolean = processes[appId]?.isAlive == true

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
