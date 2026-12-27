package com.eandab0t.eanhost.appmanager

import com.eandab0t.eanhost.runtime.provider.AppRuntime
import com.eandab0t.eanhost.runtime.provider.LocalSubprocessProvider
import com.eandab0t.eanhost.runtime.provider.ProcessState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Phase2.3 §8.2 regression tests for the unified application
 * manager: register/import, real start/stop against an actual
 * python3 subprocess, update preserving config, rollback, removal
 * requiring confirmation, and the crash-recovery contract (an
 * operation left pending by a simulated crash is never blindly
 * retried).
 */
class AppManagerTest {

    private fun buildZip(entries: Map<String, ByteArray>): File {
        val f = File.createTempFile("appmanager-test", ".zip")
        ZipOutputStream(f.outputStream()).use { zout ->
            for ((name, bytes) in entries) {
                zout.putNextEntry(ZipEntry(name)); zout.write(bytes); zout.closeEntry()
            }
        }
        return f
    }

    private fun validZip(id: String, code: String = "pass") = buildZip(mapOf(
        "app.json" to """{"id":"$id","runtime":"python","entry_point":"main.py"}""".toByteArray(),
        "main.py" to code.toByteArray(),
    ))

    private class Fixture {
        val root = File.createTempFile("appmgr-root", "").also { it.delete(); it.mkdirs() }
        val python = LocalSubprocessProvider.python()
        val manager = AppManager(
            appsRoot = File(root, "apps"), dataRoot = File(root, "data"),
            envDir = File(root, "env"), stateDir = File(root, "state"),
            providers = if (python != null) mapOf(AppRuntime.PYTHON to python) else emptyMap(),
        )
        fun cleanup() = root.deleteRecursively()
    }

    @Test
    fun importThenStartRunsARealSubprocessAndStopActuallyTerminatesIt() {
        val fx = Fixture()
        assumeTrue("python3 not on PATH; skipping", fx.python != null)
        try {
            val imported = fx.manager.importApp(validZip("echo-app", "print('managed app ran')\nimport time\ntime.sleep(5)\n"), "echo-app")
            assertTrue(imported is AppManager.Result.Ok)

            val started = fx.manager.start("echo-app")
            assertTrue(started is AppManager.Result.Ok)
            val deadline = System.currentTimeMillis() + 3000
            while (fx.manager.inspect("echo-app")?.observedState != ProcessState.RUNNING && System.currentTimeMillis() < deadline) Thread.sleep(50)
            assertEquals(ProcessState.RUNNING, fx.manager.inspect("echo-app")?.observedState)

            fx.manager.stop("echo-app")
            assertEquals(ProcessState.STOPPED, fx.manager.inspect("echo-app")?.observedState)
            assertFalse("desired state must reflect the explicit stop", fx.manager.inspect("echo-app")!!.record.desiredRunning)
        } finally {
            fx.cleanup()
        }
    }

    @Test
    fun importingTheSameAppIdTwiceIsRejected() {
        val fx = Fixture()
        try {
            val first = fx.manager.importApp(validZip("dup-app"), "dup-app")
            assertTrue(first is AppManager.Result.Ok)
            val second = fx.manager.importApp(validZip("dup-app"), "dup-app")
            assertTrue("importApp must not silently replace an existing registration; update() does that", second is AppManager.Result.Rejected)
        } finally {
            fx.cleanup()
        }
    }

    @Test
    fun updatePreservesEnvironmentAndRestartsAnAlreadyRunningApp() {
        val fx = Fixture()
        assumeTrue("python3 not on PATH; skipping", fx.python != null)
        try {
            fx.manager.importApp(validZip("upd-app", "import time\ntime.sleep(5)\n"), "upd-app", env = mapOf("API_KEY" to "keep-me"))
            fx.manager.start("upd-app")
            val deadline1 = System.currentTimeMillis() + 3000
            while (fx.manager.inspect("upd-app")?.observedState != ProcessState.RUNNING && System.currentTimeMillis() < deadline1) Thread.sleep(50)
            assertEquals(ProcessState.RUNNING, fx.manager.inspect("upd-app")?.observedState)

            val updated = fx.manager.update(validZip("upd-app", "print('v2')\nimport time\ntime.sleep(5)\n"), "upd-app")
            assertTrue(updated is AppManager.Result.Ok)

            val deadline2 = System.currentTimeMillis() + 3000
            while (fx.manager.inspect("upd-app")?.observedState != ProcessState.RUNNING && System.currentTimeMillis() < deadline2) Thread.sleep(50)
            assertEquals("update() must restart an app that was running before the update", ProcessState.RUNNING, fx.manager.inspect("upd-app")?.observedState)
            fx.manager.stop("upd-app")
        } finally {
            fx.cleanup()
        }
    }

    @Test
    fun rollbackRestoresThePreviousCodeVersion() {
        val fx = Fixture()
        try {
            fx.manager.importApp(validZip("rb-app", "print('v1')"), "rb-app")
            fx.manager.update(validZip("rb-app", "print('v2')"), "rb-app")
            val rolledBack = fx.manager.rollback("rb-app")
            assertTrue(rolledBack is AppManager.Result.Ok)
            val code = File(fx.root, "apps/rb-app/main.py").readText()
            assertTrue("rollback must restore v1's actual code", "v1" in code)
        } finally {
            fx.cleanup()
        }
    }

    @Test
    fun removalWithoutConfirmationIsRejectedAndNothingIsDeleted() {
        val fx = Fixture()
        try {
            fx.manager.importApp(validZip("rm-app"), "rm-app")
            val rejected = fx.manager.remove("rm-app", confirmed = false)
            assertTrue(rejected is AppManager.Result.Rejected)
            assertTrue("an unconfirmed removal must not delete the application", fx.manager.inspect("rm-app") != null)

            val confirmed = fx.manager.remove("rm-app", confirmed = true)
            assertTrue(confirmed is AppManager.Result.Ok)
            assertTrue("a confirmed removal must actually remove the application's record", fx.manager.inspect("rm-app") == null)
        } finally {
            fx.cleanup()
        }
    }

    @Test
    fun anOperationLeftPendingByASimulatedCrashIsNeverBlindlyRetriedOnRecovery() {
        // Simulates a process crash between "I'm about to start X" and
        // "X actually started": beginOperation's write lands durably,
        // but the matching endOperation never runs because this
        // process (standing in for the crashed one) just stops here
        // without calling start(). A FRESH AppManager instance over
        // the same state directory — standing in for the next process
        // launch — must not auto-start this app on recovery; it must
        // flag it as needing resolution instead (phase2.3 §8.2: "do
        // not blindly restart uncertain operations following a
        // crash").
        val root = File.createTempFile("appmgr-crash-root", "").also { it.delete(); it.mkdirs() }
        try {
            val stateDir = File(root, "state")
            val store = AppRecordStore(stateDir)
            store.put(AppRecord(id = "crashed-app", runtime = AppRuntime.PYTHON, entryPoint = "main.py", desiredRunning = true, pendingOperation = "starting"))

            val python = LocalSubprocessProvider.python()
            val manager2 = AppManager(
                appsRoot = File(root, "apps"), dataRoot = File(root, "data"), envDir = File(root, "env"), stateDir = stateDir,
                providers = if (python != null) mapOf(AppRuntime.PYTHON to python) else emptyMap(),
            )
            val uncertain = manager2.recoverAfterRestart()
            assertTrue("the app with a leftover pendingOperation must be reported as uncertain, not silently restarted", "crashed-app" in uncertain)
            assertEquals(ProcessState.NOT_STARTED, manager2.inspect("crashed-app")?.observedState)

            // Starting it directly must also be refused until resolved.
            val startAttempt = manager2.start("crashed-app")
            assertTrue(startAttempt is AppManager.Result.Rejected)

            manager2.resolveUncertainOperation("crashed-app")
            assertTrue("after resolution the record must no longer have a pending operation", manager2.inspect("crashed-app")?.record?.pendingOperation == null)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun crashHistoryRecordsARealCrashOfARealSubprocess() {
        val fx = Fixture()
        assumeTrue("python3 not on PATH; skipping", fx.python != null)
        try {
            fx.manager.importApp(validZip("crash-app", "import sys; sys.exit(9)"), "crash-app", maxRestarts = 0)
            fx.manager.start("crash-app")
            val deadline = System.currentTimeMillis() + 5000
            while (fx.manager.inspect("crash-app")?.observedState !in setOf(ProcessState.RESTART_LIMIT_REACHED, ProcessState.CRASHED) && System.currentTimeMillis() < deadline) Thread.sleep(50)
            val status = fx.manager.inspect("crash-app")
            assertTrue("a real crash must be recorded in the app's durable crash history", status!!.record.crashHistory.isNotEmpty())
        } finally {
            fx.cleanup()
        }
    }

    // Independent-review finding: "approved remote application
    // artifact deployment" — a remote deploy op must only ever act
    // on a file an operator already placed in the device's own
    // approved-artifacts directory, verified by its ACTUAL content
    // hash, never a filename or a hash the request merely claims.
    @Test
    fun deployApprovedOnlyAcceptsAnArtifactWhoseRealHashMatchesExactly() {
        val fx = Fixture()
        assumeTrue("python3 not on PATH; skipping", fx.python != null)
        val approvedDir = File.createTempFile("approved-artifacts", "").also { it.delete(); it.mkdirs() }
        try {
            val zip = validZip("deployed-app", "print('deployed via approved artifact')")
            val staged = File(approvedDir, "whatever-name.zip")
            zip.copyTo(staged)
            val realHash = java.security.MessageDigest.getInstance("SHA-256").digest(staged.readBytes())
                .joinToString("") { "%02x".format(it) }

            val store = ApprovedArtifactStore(approvedDir)
            val wrongHashResult = fx.manager.deployApproved("deployed-app", "0".repeat(64), store)
            assertTrue("a digest that matches nothing staged must be rejected, not silently ignored", wrongHashResult is AppManager.Result.Rejected)
            assertEquals(null, fx.manager.inspect("deployed-app"))

            val result = fx.manager.deployApproved("deployed-app", realHash, store)
            assertTrue("the real matching artifact must actually be imported: $result", result is AppManager.Result.Ok)
            assertEquals(AppRuntime.PYTHON, fx.manager.inspect("deployed-app")?.record?.runtime)
        } finally {
            fx.cleanup()
            approvedDir.deleteRecursively()
        }
    }
}
