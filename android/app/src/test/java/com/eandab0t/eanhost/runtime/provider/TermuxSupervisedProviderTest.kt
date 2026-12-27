package com.eandab0t.eanhost.runtime.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Phase2.4 regression tests for the Termux workload runner protocol
 * and [TermuxSupervisedProvider]: a REAL `workload_runner.py`
 * process, launched exactly the way
 * [TermuxRunnerClient.launchForTesting] launches it, talked to over
 * a REAL loopback socket — proving the protocol and both sides'
 * actual behavior (start/stop/restart/crash-restart/log retrieval
 * against a real OS subprocess on the other end).
 *
 * What this does NOT and cannot prove, stated plainly rather than
 * glossed over: that `workload_runner.py` behaves the same way when
 * it is actually running inside Termux's sandboxed Android userland,
 * on a real device, started via a real RUN_COMMAND round trip. No
 * Android runtime of any kind exists in this environment (see
 * TermuxRunCommandBridgeAndroid's own class doc).
 */
class TermuxSupervisedProviderTest {
    private fun runnerScript(): File? {
        for (candidate in listOf(
            "app/src/main/assets/termux/workload_runner.py",
            "src/main/assets/termux/workload_runner.py",
        )) {
            val f = File(candidate)
            if (f.isFile) return f
        }
        return null
    }

    private fun python(): String? = LocalSubprocessProvider.python()?.let { "python3" }

    private fun writeApp(dir: File, code: String): AppManifest {
        File(dir, "main.py").writeText(code)
        return AppManifest(id = "termux-app", runtime = AppRuntime.PYTHON, workingDir = dir, entryPoint = "main.py")
    }

    @Test
    fun realRunnerStartsAndStopsARealSubprocessOverTheRealSocketProtocol() {
        val script = runnerScript()
        assumeTrue("workload_runner.py asset not found at expected path; skipping", script != null)
        val py = python()
        assumeTrue("python3 not on PATH; skipping", py != null)

        val (runnerProc, port) = TermuxRunnerClient.launchForTesting(script!!, py!!)
        val client = TermuxRunnerClient(port = port)
        val dir = File.createTempFile("termux-app", "").also { it.delete(); it.mkdirs() }
        try {
            assertTrue("the runner must answer a real ping over the real socket", client.ping())

            val manifest = writeApp(dir, "print('hello from inside the termux runner', flush=True)\nimport time\ntime.sleep(5)\n")
            val app = ManagedApp(manifest)
            val provider = TermuxSupervisedProvider(client, pollIntervalMs = 100)
            provider.start(app)

            val startDeadline = System.currentTimeMillis() + 3000
            while (!provider.isAppRunning("termux-app") && System.currentTimeMillis() < startDeadline) Thread.sleep(50)
            assertTrue("the runner must have actually started a real OS process", provider.isAppRunning("termux-app"))
            assertEquals(ProcessState.RUNNING, app.state)

            var sawOutput = false
            for (i in 0 until 30) {
                if (app.stdout.snapshot().any { it.contains("hello from inside the termux runner") }) { sawOutput = true; break }
                Thread.sleep(100)
            }
            assertTrue("real stdout from the real subprocess must be relayed through the runner's logs command", sawOutput)

            provider.stop(app)
            val stopDeadline = System.currentTimeMillis() + 3000
            while (provider.isAppRunning("termux-app") && System.currentTimeMillis() < stopDeadline) Thread.sleep(50)
            assertTrue("stop() must actually terminate the real process, not just mark it stopped locally",
                !provider.isAppRunning("termux-app"))
        } finally {
            dir.deleteRecursively()
            runnerProc.destroyForcibly()
            runnerProc.waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun aRealCrashIsDetectedByPollingAndTriggersABoundedRestart() {
        val script = runnerScript()
        assumeTrue("workload_runner.py asset not found at expected path; skipping", script != null)
        val py = python()
        assumeTrue("python3 not on PATH; skipping", py != null)

        val (runnerProc, port) = TermuxRunnerClient.launchForTesting(script!!, py!!)
        val client = TermuxRunnerClient(port = port)
        val dir = File.createTempFile("termux-crash-app", "").also { it.delete(); it.mkdirs() }
        try {
            val manifest = writeApp(dir, "import sys; sys.exit(9)").copy(maxRestarts = 2)
            val app = ManagedApp(manifest)
            val provider = TermuxSupervisedProvider(client, pollIntervalMs = 100)
            provider.start(app)

            val deadline = System.currentTimeMillis() + 10000
            while (app.state != ProcessState.RESTART_LIMIT_REACHED && System.currentTimeMillis() < deadline) Thread.sleep(100)
            assertEquals("a repeatedly-crashing app must eventually hit its restart limit, not restart forever",
                ProcessState.RESTART_LIMIT_REACHED, app.state)
            assertTrue("the restart count must actually have advanced, proving real restarts happened",
                app.restartCount.get() > 0)
        } finally {
            dir.deleteRecursively()
            runnerProc.destroyForcibly()
            runnerProc.waitFor(5, TimeUnit.SECONDS)
        }
    }
}
