package com.eandab0t.eanhost.runtime.provider

import java.util.concurrent.ConcurrentHashMap

/**
 * Real long-running-process supervision through Termux (phase2.4),
 * implementing [TermuxWorkloadRunnerContract]'s sketch: this talks
 * to a small companion script (`workload_runner.py`) over a local
 * control channel instead of trying to get process supervision out
 * of Termux's one-shot RUN_COMMAND Intent API directly.
 *
 * Unlike [LocalSubprocessProvider], which owns a live [Process]
 * handle directly, this provider's only view of the hosted
 * application is whatever the runner reports back over the socket —
 * so liveness/exit detection is POLLING-based (a watcher thread asks
 * "status" periodically) rather than event-driven. This is called
 * out explicitly rather than glossed over: a crash is detected on
 * the next poll, not the instant it happens.
 *
 * This provider's own correctness (start/stop/restart/crash-restart/
 * log retrieval against a REAL process on the other end of a REAL
 * socket) is fully testable without any Android device or Termux
 * install at all, by pointing it at [TermuxRunnerClient.launchForTesting]'s
 * locally-launched runner — which is exactly what this project's own
 * tests do. What a test run in THIS sandbox can never validate is
 * the runner actually running inside Termux's sandboxed userland on
 * a real Android device; that remains unverified, stated plainly
 * rather than claimed.
 */
class TermuxSupervisedProvider(
    private val client: TermuxRunnerClient,
    private val pollIntervalMs: Long = 300,
) : RuntimeProvider {
    override val runtime: AppRuntime = AppRuntime.PYTHON // the runner script itself is python3; the HOSTED app's own runtime is named by its manifest, checked in checkCompatibility

    private val locks = ConcurrentHashMap<String, Any>()
    private fun lockFor(id: String): Any = locks.getOrPut(id) { Any() }
    private val watchers = ConcurrentHashMap<String, Thread>()

    override fun discover(): Boolean = client.ping()

    override fun checkCompatibility(manifest: AppManifest): List<String> {
        val problems = mutableListOf<String>()
        if (manifest.runtime != AppRuntime.PYTHON && manifest.runtime != AppRuntime.NODE) {
            problems += "the Termux runner only hosts python/node applications, not ${manifest.runtime}"
        }
        val entry = java.io.File(manifest.workingDir, manifest.entryPoint)
        if (!entry.isFile) problems += "entry point ${manifest.entryPoint} not found under ${manifest.workingDir}"
        if (!isPathWithin(manifest.workingDir, entry)) problems += "entry point escapes its declared working directory"
        return problems
    }

    /** Dependency installation through the Termux runner is
     * deliberately NOT implemented this phase — it would need the
     * same per-app venv isolation LocalSubprocessProvider already
     * does, reimplemented against Termux's own python/pip, which is
     * real additional work left for when real device validation is
     * possible. An app with a dependency manifest is rejected here
     * rather than silently run without its declared dependencies. */
    override fun installDependencies(manifest: AppManifest, app: ManagedApp): Boolean {
        if (manifest.dependencyManifest == null) return true
        app.stderr.append("[termux-runner] dependency installation through the Termux runner is not yet implemented; app declares ${manifest.dependencyManifest}")
        return false
    }

    override fun start(app: ManagedApp): Unit = synchronized(lockFor(app.manifest.id)) {
        if (app.state == ProcessState.RUNNING || app.state == ProcessState.STARTING) return@synchronized
        app.state = ProcessState.STARTING
        app.desiredRunning = true
        val m = app.manifest
        val interpreter = when (m.runtime) { AppRuntime.NODE -> "node"; else -> "python3" }
        val result = client.start(m.id, interpreter, m.entryPoint, m.args, m.env, m.workingDir.absolutePath)
        when (result) {
            is TermuxRunnerClient.StartResult.Ok -> {
                app.pid = result.pid
                app.state = ProcessState.RUNNING
                startWatcher(app)
            }
            is TermuxRunnerClient.StartResult.Failed -> {
                app.state = ProcessState.CRASHED
                app.lastCrashReason = "failed to start via Termux runner: ${result.reason}"
                app.stderr.append("[termux-runner] failed to start: ${result.reason}")
            }
        }
    }

    override fun stop(app: ManagedApp): Unit = synchronized(lockFor(app.manifest.id)) {
        app.desiredRunning = false
        app.state = ProcessState.STOPPING
        watchers.remove(app.manifest.id)?.interrupt()
        client.stop(app.manifest.id)
        app.state = ProcessState.STOPPED
    }

    /** True only if the runner itself reports this app as actually
     * running right now — a real round trip, not cached state. */
    fun isAppRunning(appId: String): Boolean = try {
        client.status(appId).state == "running"
    } catch (_: Exception) { false }

    private fun startWatcher(app: ManagedApp) {
        val m = app.manifest
        val watcher = Thread {
            var lastStdoutCount = 0
            var lastStderrCount = 0
            try {
                while (!Thread.currentThread().isInterrupted) {
                    Thread.sleep(pollIntervalMs)
                    val newStdout = try { client.logs(m.id, "stdout", 1000) } catch (_: Exception) { emptyList() }
                    val newStderr = try { client.logs(m.id, "stderr", 1000) } catch (_: Exception) { emptyList() }
                    newStdout.drop(lastStdoutCount).forEach { app.stdout.append(it) }
                    newStderr.drop(lastStderrCount).forEach { app.stderr.append(it) }
                    lastStdoutCount = newStdout.size
                    lastStderrCount = newStderr.size

                    val status = try { client.status(m.id) } catch (_: Exception) { continue }
                    if (status.state == "stopped") {
                        synchronized(lockFor(m.id)) {
                            if (!app.desiredRunning) { app.state = ProcessState.STOPPED; return@synchronized }
                            app.lastExitCode = status.exitCode
                            if (status.exitCode == 0) { app.state = ProcessState.STOPPED; return@synchronized }
                            app.lastCrashReason = "exited with code ${status.exitCode}"
                            val n = app.restartCount.incrementAndGet()
                            if (n > m.maxRestarts) {
                                app.state = ProcessState.RESTART_LIMIT_REACHED
                            } else {
                                app.state = ProcessState.CRASHED
                                start(app)
                            }
                        }
                        return@Thread
                    }
                }
            } catch (_: InterruptedException) { /* app was stopped intentionally */ }
        }
        watcher.isDaemon = true
        watchers[m.id] = watcher
        watcher.start()
    }
}
