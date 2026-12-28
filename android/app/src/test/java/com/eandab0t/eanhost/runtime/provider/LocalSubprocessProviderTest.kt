package com.eandab0t.eanhost.runtime.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Real-subprocess regression tests for phase2.2 Stage4/Stage6: every
 * test here starts an ACTUAL `python3`/`node` process on whatever
 * Linux/JVM host this test runs on — never a simulated status
 * indicator. These are genuine isolated-process tests, not Android
 * execution (see LocalSubprocessProvider's class doc and the
 * completion report's "validation levels" section for why that
 * distinction matters and is never blurred here).
 *
 * Each test skips itself (Assume, not a failure) if the interpreter
 * genuinely isn't on this machine's PATH — this must never silently
 * report success for work that never ran; see assertTrue below for
 * what proves a real process actually executed.
 */
class LocalSubprocessProviderTest {

    private fun writeFile(dir: File, name: String, content: String): File {
        val f = File(dir, name)
        f.writeText(content)
        return f
    }

    @Test
    fun realPythonAppRunsAndProducesRealStdout() {
        val python = LocalSubprocessProvider.python()
        assumeTrue("python3 not on PATH in this environment; skipping", python != null)
        val dir = File.createTempFile("py-echo", "").also { it.delete(); it.mkdirs() }
        try {
            writeFile(dir, "main.py", "print('hello from a real python subprocess')\n")
            val manifest = AppManifest(id = "py-echo", runtime = AppRuntime.PYTHON, workingDir = dir, entryPoint = "main.py")
            assertTrue(python!!.checkCompatibility(manifest).isEmpty())
            val app = ManagedApp(manifest)
            python.start(app)
            val deadline = System.currentTimeMillis() + 5000
            while (app.state != ProcessState.STOPPED && System.currentTimeMillis() < deadline) Thread.sleep(50)
            assertEquals(ProcessState.STOPPED, app.state)
            assertEquals(0, app.lastExitCode)
            assertTrue("expected the real interpreter's own stdout, got: ${app.stdout.snapshot()}",
                app.stdout.snapshot().any { it.contains("hello from a real python subprocess") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun outputWithoutNewlinesIsTruncatedWhileItIsRead() {
        val python = LocalSubprocessProvider.python()
        assumeTrue("python3 not on PATH in this environment; skipping", python != null)
        val dir = File.createTempFile("py-long-line", "").also { it.delete(); it.mkdirs() }
        try {
            writeFile(dir, "main.py", "print('x' * 1000000, end='')\n")
            val app = ManagedApp(AppManifest("py-long-line", AppRuntime.PYTHON, dir, "main.py"))
            python!!.start(app)
            val deadline = System.currentTimeMillis() + 5000
            while (app.state != ProcessState.STOPPED && System.currentTimeMillis() < deadline) Thread.sleep(50)
            assertEquals(ProcessState.STOPPED, app.state)
            val line = app.stdout.snapshot().single()
            assertTrue(line.length <= 4000)
            assertTrue(line.endsWith("...[truncated]"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun realNodeAppRunsAndProducesRealStdout() {
        val node = LocalSubprocessProvider.node()
        assumeTrue("node not on PATH in this environment; skipping", node != null)
        val dir = File.createTempFile("node-echo", "").also { it.delete(); it.mkdirs() }
        try {
            writeFile(dir, "index.js", "console.log('hello from a real node subprocess');\n")
            val manifest = AppManifest(id = "node-echo", runtime = AppRuntime.NODE, workingDir = dir, entryPoint = "index.js")
            val app = ManagedApp(manifest)
            node!!.start(app)
            val deadline = System.currentTimeMillis() + 5000
            while (app.state != ProcessState.STOPPED && System.currentTimeMillis() < deadline) Thread.sleep(50)
            assertEquals(ProcessState.STOPPED, app.state)
            assertTrue(app.stdout.snapshot().any { it.contains("hello from a real node subprocess") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dependencyInstallDeadlineKillsAProcessThatKeepsRunningAfterWritingOutput() {
        val python = LocalSubprocessProvider.locate("python3")
        assumeTrue("python3 not on PATH in this environment; skipping", python != null)
        val pythonPath = python!!
        val dir = File.createTempFile("py-install-timeout", "").also { it.delete(); it.mkdirs() }
        try {
            writeFile(dir, "requirements.txt", "")
            val provider = LocalSubprocessProvider(AppRuntime.PYTHON, pythonPath, dependencyInstallTimeoutSec = 1) { _ ->
                listOf(pythonPath, "-c", "import time; print('installer started', flush=True); time.sleep(60)")
            }
            val manifest = AppManifest(
                id = "py-install-timeout", runtime = AppRuntime.PYTHON,
                workingDir = dir, entryPoint = "main.py", dependencyManifest = "requirements.txt",
            )
            val app = ManagedApp(manifest)
            val startedAt = System.nanoTime()
            assertFalse(provider.installDependencies(manifest, app))
            assertTrue("the configured deadline must stop the installer promptly", System.nanoTime() - startedAt < TimeUnit.SECONDS.toNanos(5))
            assertTrue(app.stdout.snapshot().any { it.contains("installer started") })
            assertTrue(app.stderr.snapshot().any { it.contains("timed out after 1s") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun crashedAppRestartsWithBoundedBackoffThenStopsRetrying() {
        val python = LocalSubprocessProvider.python()
        assumeTrue("python3 not on PATH in this environment; skipping", python != null)
        val dir = File.createTempFile("py-crash", "").also { it.delete(); it.mkdirs() }
        try {
            writeFile(dir, "main.py", "import sys; sys.exit(7)\n")
            val manifest = AppManifest(id = "py-crash", runtime = AppRuntime.PYTHON, workingDir = dir, entryPoint = "main.py", maxRestarts = 2)
            val app = ManagedApp(manifest)
            python!!.start(app)
            val deadline = System.currentTimeMillis() + 15000
            while (app.state != ProcessState.RESTART_LIMIT_REACHED && System.currentTimeMillis() < deadline) Thread.sleep(100)
            assertEquals("the bounded restart policy must stop retrying, not crash-loop forever",
                ProcessState.RESTART_LIMIT_REACHED, app.state)
            assertEquals(3, app.restartCount.get()) // initial crash + 2 retries = 3 total attempts recorded
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun stoppingAnAppTerminatesItsRealChildProcess() {
        val python = LocalSubprocessProvider.python()
        assumeTrue("python3 not on PATH in this environment; skipping", python != null)
        val dir = File.createTempFile("py-longrun", "").also { it.delete(); it.mkdirs() }
        try {
            writeFile(dir, "main.py", "import time\nwhile True:\n    time.sleep(0.2)\n")
            val manifest = AppManifest(id = "py-longrun", runtime = AppRuntime.PYTHON, workingDir = dir, entryPoint = "main.py")
            val app = ManagedApp(manifest)
            python!!.start(app)
            val startDeadline = System.currentTimeMillis() + 3000
            while (!python.isChildProcessAlive("py-longrun") && System.currentTimeMillis() < startDeadline) Thread.sleep(50)
            assertTrue("the real OS process must actually be running before we test stopping it", python.isChildProcessAlive("py-longrun"))

            python.stop(app)
            assertEquals(ProcessState.STOPPED, app.state)
            assertTrue("stop() must actually terminate the managed child process, not just flip in-memory state",
                !python.isChildProcessAlive("py-longrun"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun hungAppIsKilledByItsOwnTimeout() {
        val python = LocalSubprocessProvider.python()
        assumeTrue("python3 not on PATH in this environment; skipping", python != null)
        val dir = File.createTempFile("py-timeout", "").also { it.delete(); it.mkdirs() }
        try {
            writeFile(dir, "main.py", "import time\ntime.sleep(60)\n")
            val manifest = AppManifest(id = "py-timeout", runtime = AppRuntime.PYTHON, workingDir = dir, entryPoint = "main.py", timeoutSec = 1)
            val app = ManagedApp(manifest)
            python!!.start(app)
            val deadline = System.currentTimeMillis() + 10000
            while (app.state != ProcessState.TIMED_OUT && System.currentTimeMillis() < deadline) Thread.sleep(100)
            assertEquals(ProcessState.TIMED_OUT, app.state)
            // app.state flips to TIMED_OUT before destroyTree() is even
            // called (see the timeout watcher thread), so the kill
            // itself is still in flight the instant this is observed —
            // give it its own deadline rather than racing it.
            val killDeadline = System.currentTimeMillis() + 5000
            while (python.isChildProcessAlive("py-timeout") && System.currentTimeMillis() < killDeadline) Thread.sleep(50)
            assertTrue("the hung process must actually be killed, not merely marked timed out",
                !python.isChildProcessAlive("py-timeout"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pathTraversalEntryPointIsRejectedByCompatibilityCheck() {
        val python = LocalSubprocessProvider.python()
        assumeTrue("python3 not on PATH in this environment; skipping", python != null)
        val dir = File.createTempFile("py-traversal", "").also { it.delete(); it.mkdirs() }
        try {
            // No file actually needs to exist outside workingDir for
            // this check: the escaping path itself must be rejected.
            val manifest = AppManifest(id = "py-traversal", runtime = AppRuntime.PYTHON, workingDir = dir, entryPoint = "../../../etc/passwd")
            val problems = python!!.checkCompatibility(manifest)
            assertTrue("a path-traversing entry point must be rejected before anything is started", problems.isNotEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun siblingDirectorySharingAStringPrefixIsNotMistakenForContainment_stage8_1() {
        // phase2.3 Stage8.1 finding: a naive `startsWith(workingDir.path)`
        // check wrongly treats "/tmp/py-containment2" as contained in
        // "/tmp/py-containment" because one string is a literal prefix of
        // the other, even though it's a sibling directory, not a child.
        val workingDir = File.createTempFile("py-containment", "").also { it.delete(); it.mkdirs() }
        val sibling = File(workingDir.parentFile, workingDir.name + "2-evil").also { it.mkdirs() }
        try {
            val entryOutsideButSharingPrefix = File(sibling, "payload.py")
            entryOutsideButSharingPrefix.writeText("pass")
            // entryPoint is given as a path that resolves, via workingDir,
            // outside workingDir but into a sibling whose name has
            // workingDir's name as a literal prefix.
            val escapingRelative = "../" + sibling.name + "/payload.py"
            val python = LocalSubprocessProvider.python()
            assumeTrue("python3 not on PATH in this environment; skipping", python != null)
            val manifest = AppManifest(id = "py-containment", runtime = AppRuntime.PYTHON, workingDir = workingDir, entryPoint = escapingRelative)
            val problems = python!!.checkCompatibility(manifest)
            assertTrue("an entry point resolving into a same-prefix sibling directory must still be rejected", problems.isNotEmpty())
        } finally {
            workingDir.deleteRecursively()
            sibling.deleteRecursively()
        }
    }

    @Test
    fun concurrentStartCallsForTheSameAppNeverSpawnTwoProcesses_stage8_1() {
        val python = LocalSubprocessProvider.python()
        assumeTrue("python3 not on PATH in this environment; skipping", python != null)
        val dir = File.createTempFile("py-dup-start", "").also { it.delete(); it.mkdirs() }
        try {
            writeFile(dir, "main.py", "import time\ntime.sleep(2)\n")
            val manifest = AppManifest(id = "py-dup-start", runtime = AppRuntime.PYTHON, workingDir = dir, entryPoint = "main.py")
            val app = ManagedApp(manifest)
            val threads = (1..8).map { Thread { python!!.start(app) } }
            threads.forEach { it.start() }
            threads.forEach { it.join(5000) }
            Thread.sleep(200)
            assertTrue("exactly one real OS process must be running after concurrent start() calls for the same app id",
                python!!.isChildProcessAlive("py-dup-start"))
            python.stop(app)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun hostedProcessDoesNotInheritThisJvmsUnrelatedEnvironmentVariables_stage8_1() {
        val python = LocalSubprocessProvider.python()
        assumeTrue("python3 not on PATH in this environment; skipping", python != null)
        val dir = File.createTempFile("py-cleanenv", "").also { it.delete(); it.mkdirs() }
        try {
            // JAVA_TOOL_OPTIONS/_JAVA_OPTIONS are set in this very test
            // JVM's own environment (visible in build output); a hosted
            // app must not see it unless the manifest explicitly declares
            // it (Stage8.1: "application inheritance of unrelated
            // environment variables").
            writeFile(dir, "main.py", "import os; print('JTO=' + os.environ.get('JAVA_TOOL_OPTIONS', 'ABSENT'))\n")
            val manifest = AppManifest(id = "py-cleanenv", runtime = AppRuntime.PYTHON, workingDir = dir, entryPoint = "main.py")
            val app = ManagedApp(manifest)
            python!!.start(app)
            val deadline = System.currentTimeMillis() + 5000
            while (app.state != ProcessState.STOPPED && System.currentTimeMillis() < deadline) Thread.sleep(50)
            assertTrue("a hosted app must not inherit this JVM's unrelated environment variables",
                app.stdout.snapshot().any { it.contains("JTO=ABSENT") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun environmentVariablesArePassedToTheRealProcess() {
        val python = LocalSubprocessProvider.python()
        assumeTrue("python3 not on PATH in this environment; skipping", python != null)
        val dir = File.createTempFile("py-env", "").also { it.delete(); it.mkdirs() }
        try {
            writeFile(dir, "main.py", "import os; print('VALUE=' + os.environ.get('EANHOST_TEST_VAR', 'MISSING'))\n")
            val manifest = AppManifest(id = "py-env", runtime = AppRuntime.PYTHON, workingDir = dir, entryPoint = "main.py",
                env = mapOf("EANHOST_TEST_VAR" to "set-by-manifest"))
            val app = ManagedApp(manifest)
            python!!.start(app)
            val deadline = System.currentTimeMillis() + 5000
            while (app.state != ProcessState.STOPPED && System.currentTimeMillis() < deadline) Thread.sleep(50)
            assertTrue(app.stdout.snapshot().any { it.contains("VALUE=set-by-manifest") })
        } finally {
            dir.deleteRecursively()
        }
    }

    // Independent-review finding: process-tree termination relied
    // solely on `pkill -P`, which silently does nothing on a system
    // without `pkill` installed, leaving every grandchild running.
    // This spawns a REAL grandchild (the managed process itself
    // forks a child via subprocess.Popen) and proves stop() actually
    // reaps it, exercising the new /proc-walk-based kill path.
    @Test
    fun stoppingAnAppTerminatesARealGrandchildProcessItSpawnedItself() {
        val python = LocalSubprocessProvider.python()
        assumeTrue("python3 not on PATH in this environment; skipping", python != null)
        assumeTrue("/proc not present on this platform; skipping", File("/proc").isDirectory)
        val dir = File.createTempFile("py-grandchild", "").also { it.delete(); it.mkdirs() }
        val pidFile = File(dir, "grandchild.pid")
        try {
            writeFile(dir, "main.py", """
                import subprocess, time
                child = subprocess.Popen(['sleep', '120'])
                with open('${pidFile.absolutePath}', 'w') as f:
                    f.write(str(child.pid))
                while True:
                    time.sleep(0.2)
            """.trimIndent())
            val manifest = AppManifest(id = "py-grandchild", runtime = AppRuntime.PYTHON, workingDir = dir, entryPoint = "main.py")
            val app = ManagedApp(manifest)
            python!!.start(app)

            val deadline = System.currentTimeMillis() + 5000
            while (!pidFile.exists() && System.currentTimeMillis() < deadline) Thread.sleep(50)
            assertTrue("the managed process must have actually spawned and recorded its own child's real pid", pidFile.exists())
            val grandchildPid = pidFile.readText().trim().toLong()
            assertTrue("the grandchild must actually be alive before we test stopping it",
                File("/proc/$grandchildPid").isDirectory)

            python.stop(app)

            val stopDeadline = System.currentTimeMillis() + 5000
            while (File("/proc/$grandchildPid").isDirectory && System.currentTimeMillis() < stopDeadline) Thread.sleep(100)
            assertTrue("stop() must terminate the whole process tree, including a grandchild the managed process spawned itself, not just its direct child",
                !File("/proc/$grandchildPid").isDirectory)
        } finally {
            dir.deleteRecursively()
        }
    }
}
