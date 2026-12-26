package com.eandab0t.eanhost.workload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Behavioral regression tests for the phase2.1 corrections: duplicate
 * registration, job timeouts, and persistence across a fresh
 * WorkloadSupervisor instance (simulating a process restart). Per the
 * review's instruction, these exercise observable behavior, not just
 * "it compiles." */
class WorkloadSupervisorTest {

    @Test
    fun duplicateRegisterWhileRunningReusesTheSameInstanceAndDoesNotRestartIt() {
        val sup = WorkloadSupervisor()
        sup.register(WorkloadSpec(id = "w1", kind = "counter", arg = "", onJobDone = null))
        sup.start("w1")
        Thread.sleep(200) // let it actually reach RUNNING

        val before = sup.get("w1")
        val again = sup.register(WorkloadSpec(id = "w1", kind = "counter", arg = "ignored-duplicate"))
        assertEquals("duplicate register() while running must return the live instance unchanged", before, again)
        assertEquals("the original spec must not be replaced out from under the running thread", "", again.spec.arg)

        sup.stop("w1")
    }

    @Test
    fun jobTimeoutStopsTheWorkloadAndReportsFailure() {
        val sup = WorkloadSupervisor()
        val latch = CountDownLatch(1)
        var outcome: String? = null
        var output: String? = null
        sup.register(WorkloadSpec(id = "slow", kind = "delay", arg = "30", timeoutSec = 1, onJobDone = { o, out, _ ->
            outcome = o; output = out; latch.countDown()
        }))
        sup.start("slow")

        assertTrue("timeout must fire and report the job done within a few seconds", latch.await(5, TimeUnit.SECONDS))
        assertEquals("failed", outcome)
        assertTrue("the failure reason must mention the timeout", output!!.contains("timed out"))
    }

    @Test
    fun registeredWorkloadsSurviveAFreshSupervisorInstance() {
        val dir = File.createTempFile("workload-store-test", "").also { it.delete(); it.mkdirs() }
        try {
            val store1 = WorkloadStore(dir)
            val sup1 = WorkloadSupervisor(store1)
            sup1.register(WorkloadSpec(id = "persisted", kind = "echo", arg = "hello"))
            sup1.start("persisted")
            Thread.sleep(200)

            // Simulate a process restart: a brand new store + supervisor
            // reading the same directory, exactly as HostingForegroundService
            // does across onCreate() calls.
            val store2 = WorkloadStore(dir)
            val sup2 = WorkloadSupervisor(store2)
            sup2.restoreFrom()

            val restored = sup2.get("persisted")
            assertTrue("the workload record must survive a fresh supervisor instance", restored != null)
            assertEquals("echo", restored!!.spec.kind)
            assertEquals("hello", restored.spec.arg)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pendingResultSurvivesUntilRemoved() {
        val dir = File.createTempFile("pending-result-test", "").also { it.delete(); it.mkdirs() }
        try {
            val store = PendingResultStore(dir)
            store.add(PendingResultStore.Record("job-1", "succeeded", "out", 0, 42))
            assertEquals(1, store.loadAll().size)

            // A fresh instance reading the same directory sees the
            // same backlog — this is exactly what EanHubClient's
            // reconcilePendingResults() does after reconnecting.
            val store2 = PendingResultStore(dir)
            assertEquals(1, store2.loadAll().size)
            assertEquals("job-1", store2.loadAll().first().jobId)

            store2.remove("job-1")
            assertTrue(store.loadAll().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun workloadKeepsRunningIndependentlyOfAnyControllerConnection() {
        // There is no EanHubClient in this test at all — WorkloadSupervisor
        // has no reference to, or dependency on, connection state. This is
        // the structural proof behind Part4's requirement that a controller
        // outage must not interrupt an already-running, independently
        // supervised workload (item 9, phase2.1 review Part2): the
        // supervisor's start/stop/restart surface takes no connection
        // object and never checks one.
        val sup = WorkloadSupervisor()
        sup.register(WorkloadSpec(id = "counter", kind = "counter", arg = ""))
        sup.start("counter")
        Thread.sleep(300)
        assertEquals(WorkloadState.RUNNING, sup.get("counter")!!.state)
        Thread.sleep(2500) // well past one "tick" interval with nothing else touching it
        assertTrue("the workload must still be alive with no controller involved", sup.get("counter")!!.thread?.isAlive == true)
        sup.stop("counter")
    }
}
