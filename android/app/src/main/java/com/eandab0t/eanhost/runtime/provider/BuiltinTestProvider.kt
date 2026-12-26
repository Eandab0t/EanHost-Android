package com.eandab0t.eanhost.runtime.provider

/**
 * Provider wrapper around the same whitelisted kinds WorkloadSupervisor
 * ran before Stage2 (echo/delay/counter) — not a real runtime, always
 * available, used to exercise the shared RuntimeProvider contract and
 * as a default for app flows in environments with no Python/Node
 * installed at all (phase2.2 Stage2 "built-in test workloads").
 */
class BuiltinTestProvider : RuntimeProvider {
    override val runtime = AppRuntime.TEST

    override fun discover(): Boolean = true

    override fun checkCompatibility(manifest: AppManifest): List<String> {
        val problems = mutableListOf<String>()
        if (manifest.entryPoint !in setOf("echo", "delay", "counter")) {
            problems += "unknown built-in test kind '${manifest.entryPoint}' (expected echo|delay|counter)"
        }
        return problems
    }

    override fun installDependencies(manifest: AppManifest, app: ManagedApp): Boolean = true // nothing to install

    override fun start(app: ManagedApp) {
        app.state = ProcessState.RUNNING
        app.stdout.append("[builtin] started ${app.manifest.entryPoint}")
        val thread = Thread {
            try {
                when (app.manifest.entryPoint) {
                    "echo" -> app.stdout.append(app.manifest.args.firstOrNull() ?: "")
                    "delay" -> {
                        val secs = app.manifest.args.firstOrNull()?.toIntOrNull() ?: 1
                        Thread.sleep(secs * 1000L)
                    }
                    "counter" -> {
                        var i = 0
                        while (app.desiredRunning && app.state == ProcessState.RUNNING) {
                            app.stdout.append("tick ${i++}")
                            Thread.sleep(500)
                        }
                    }
                }
                if (app.state == ProcessState.RUNNING) {
                    app.state = ProcessState.STOPPED
                    app.lastExitCode = 0
                }
            } catch (_: InterruptedException) {
                app.state = ProcessState.STOPPED
            }
        }
        thread.isDaemon = true
        thread.start()
    }

    override fun stop(app: ManagedApp) {
        app.desiredRunning = false
        app.state = ProcessState.STOPPED
    }
}
