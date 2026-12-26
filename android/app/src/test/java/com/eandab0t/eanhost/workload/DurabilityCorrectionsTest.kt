package com.eandab0t.eanhost.workload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Behavioral regression tests for Eanhost Phase 2.2's Stage1
 * durability corrections (independent source review, following
 * phase2.1). */
class DurabilityCorrectionsTest {

    @Test
    fun completedJobLedgerRemembersAJobAcrossAFreshInstance_correction2() {
        val dir = File.createTempFile("completed-ledger-test", "").also { it.delete(); it.mkdirs() }
        try {
            val ledger1 = CompletedJobLedger(dir)
            assertNull("an unknown job id must not be found", ledger1.lookup("job-x"))
            ledger1.record(CompletedJobLedger.Record("job-x", "succeeded", "out-x", 0, 10))

            // A fresh instance over the same directory — exactly what
            // happens across a process restart — must still refuse to
            // treat job-x as unrun.
            val ledger2 = CompletedJobLedger(dir)
            val found = ledger2.lookup("job-x")
            assertTrue("a completed job id must be found by a fresh ledger instance", found != null)
            assertEquals("succeeded", found!!.outcome)
            assertEquals("out-x", found.output)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun completedJobLedgerIsBoundedAndDropsOldestFirst_correction2() {
        val dir = File.createTempFile("completed-ledger-bound-test", "").also { it.delete(); it.mkdirs() }
        try {
            val ledger = CompletedJobLedger(dir, maxEntries = 3)
            for (i in 1..5) {
                ledger.record(CompletedJobLedger.Record("job-$i", "succeeded", "", 0, 1))
            }
            assertNull("the oldest entries must be evicted once the bound is exceeded", ledger.lookup("job-1"))
            assertNull(ledger.lookup("job-2"))
            assertTrue("the most recent entries must still be present", ledger.lookup("job-5") != null)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun atomicWriteFailureIsLoudNotSilent_correction3() {
        // A target whose parent directory doesn't exist can never be
        // written or renamed into — the old code (bare writeText +
        // ignored renameTo's boolean) would have returned normally
        // having silently done nothing. The new helper must instead
        // surface the failure.
        val missingParent = File(File.createTempFile("atomic-write-test", "").also { it.delete() }, "sub/workloads.json")
        var threw = false
        try {
            atomicWriteText(missingParent, "{}")
        } catch (e: IllegalStateException) {
            threw = true
        }
        assertTrue("a write/rename failure must raise, not disappear silently", threw)
    }

    @Test
    fun oneShotJobsAreNeverPersistedAsWorkloadRecords_correction4() {
        val dir = File.createTempFile("one-shot-not-persisted-test", "").also { it.delete(); it.mkdirs() }
        try {
            val store = WorkloadStore(dir)
            val sup = WorkloadSupervisor(store)

            // A real, operator-registered, long-running workload.
            sup.register(WorkloadSpec(id = "persistent-echo", kind = "echo", arg = "hi"))
            sup.start("persistent-echo")

            // A one-shot job.submit-driven run — note onJobDone is set,
            // exactly like EanHubClient.handleJobSubmit's real call.
            sup.register(WorkloadSpec(id = "one-shot-job-abc", kind = "delay", arg = "5", onJobDone = { _, _, _ -> }))
            sup.start("one-shot-job-abc")
            Thread.sleep(150)

            val saved = store.loadAll()
            assertTrue("the persistent workload must be saved", saved.any { it.id == "persistent-echo" })
            assertFalse("a one-shot job.submit-driven run must never be saved as a restorable workload record — " +
                "restoring an uncertain in-flight remote job as a persistent service after a restart would " +
                "silently duplicate work the controller already knows it never got a result for",
                saved.any { it.id == "one-shot-job-abc" })

            sup.stop("persistent-echo")
            sup.stop("one-shot-job-abc")
        } finally {
            dir.deleteRecursively()
        }
    }
}
