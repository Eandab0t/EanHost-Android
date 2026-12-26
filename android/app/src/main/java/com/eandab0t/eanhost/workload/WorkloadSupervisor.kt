package com.eandab0t.eanhost.workload

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

enum class WorkloadState { STOPPED, STARTING, RUNNING, CRASHED, RESTART_LIMIT_REACHED, TIMED_OUT }

/**
 * A workload is one registered, independently supervised task running
 * inside this node. Phase "v2 native-hosting" milestone 1 ships only
 * predefined, safe test workloads (mirroring EAN-Hub's own
 * echo/resource_report/delay whitelist) — there is no code path here
 * that runs an arbitrary command; real Termux-hosted workloads are a
 * later increment gated on the Termux IPC review in
 * docs/v2/termux-licensing-review.md.
 */
data class WorkloadSpec(
    val id: String,
    val kind: String, // "echo" | "delay" | "counter" | "resource_report" — same kind strings EAN-Hub's job.submit uses, so a job can be run as a workload with no translation layer
    val arg: String,
    val maxRestarts: Int = 3,
    // 0 means no timeout. For a job.submit-driven run this is the
    // controller's negotiated JobSubmit.TimeoutSec (correction #7,
    // phase2.1 review Part2): the controller already enforces this on
    // its own side, but the agent must enforce it too so a hung job
    // doesn't tie up a supervisor slot forever if the controller's own
    // enforcement message is lost.
    val timeoutSec: Int = 0,
    // Set for a one-shot job.submit-driven run (see EanHubClient):
    // called exactly once when the body finishes, crashes, or is
    // cancelled, so the caller can report job.result back to the
    // controller. Left null for an operator-registered, persistent
    // workload, which has no single "result" to report.
    val onJobDone: ((outcome: String, output: String, exitCode: Int) -> Unit)? = null,
)

class WorkloadInstance(@Volatile var spec: WorkloadSpec) {
    @Volatile var state: WorkloadState = WorkloadState.STOPPED
    @Volatile var desiredRunning: Boolean = false
    val restartCount = AtomicInteger(0)
    val logLines = ArrayDeque<String>()
    private val logLock = Object()
    @Volatile var thread: Thread? = null
    @Volatile var timeoutWatcher: Thread? = null

    // Bounded log storage: a workload that logs forever must not grow
    // this process's memory without bound. 500 lines per workload is a
    // deliberately simple fixed cap (ponytail: simplification with a
    // known ceiling — raise it or move to a ring-buffered file if a
    // real workload needs more history).
    fun appendLog(line: String) {
        synchronized(logLock) {
            logLines.addLast(line)
            while (logLines.size > 500) logLines.removeFirst()
        }
    }

    fun snapshotLog(): List<String> = synchronized(logLock) { logLines.toList() }
    fun clearDisplayedLog() = synchronized(logLock) { logLines.clear() } // display-only; see class doc
}

/**
 * Supervises registered workloads: start/stop/restart, crash recovery
 * with a bounded restart count (not an infinite crash loop), job
 * timeouts, and per-workload logs. Runs each workload's trivial body
 * on its own thread rather than a real process — Phase 1's job kinds
 * (echo/delay) are intentionally this simple; see WorkloadSpec's doc.
 *
 * Lifecycle transitions (start/stop/restart) for a given id are
 * serialized per-instance (correction #9, phase2.1 review): the
 * previous version read-then-wrote `inst.state` with no lock, so two
 * concurrent calls for the same id — e.g. a duplicate job.submit
 * retry arriving while the first is still STARTING — could both pass
 * the "already running" check and both spawn a thread.
 *
 * [store], when given, makes registration and desired-state changes
 * durable (correction #10/#11, phase2.1 review Part2): [restoreFrom]
 * replays the saved records on process start so workloads survive a
 * restart, and every [register]/[start]/[stop]/[remove] call that
 * changes desired state re-saves it.
 */
class WorkloadSupervisor(private val store: WorkloadStore? = null) {
    private val workloads = ConcurrentHashMap<String, WorkloadInstance>()
    private val locks = ConcurrentHashMap<String, Any>()
    private fun lockFor(id: String): Any = locks.computeIfAbsent(id) { Any() }

    /** Persists only long-running, operator-registered workloads —
     * never a one-shot job.submit-driven run (`onJobDone != null`),
     * per correction #4 (phase2.2 Stage1): a remote job is temporary
     * by nature and the controller already knows whether it got a
     * result, so restoring an uncertain one-shot job as if it were a
     * persistent service would duplicate work after every restart and
     * blur exactly the distinction this correction asks for. A write
     * failure here is logged, not silently swallowed (correction #3):
     * [WorkloadStore.saveAll] now throws on a failed fsync/rename, and
     * callers of [persist] are in-memory-supervisor code paths where
     * crashing the whole process over a failed save would be worse
     * than losing this one persistence attempt, so it's caught and
     * logged loudly instead. */
    private fun persist() {
        val store = store ?: return
        try {
            store.saveAll(workloads.values.filter { it.spec.onJobDone == null }.map { inst ->
                WorkloadStore.Record(inst.spec.id, inst.spec.kind, inst.spec.arg,
                    inst.spec.maxRestarts, inst.spec.timeoutSec, inst.desiredRunning)
            })
        } catch (e: IllegalStateException) {
            System.err.println("WorkloadSupervisor: failed to durably persist workload state: ${e.message}")
        }
    }

    /** Replays workloads saved by an earlier process and restarts the
     * ones whose desired state was "running" (correction #11). A
     * one-shot job (onJobDone != null) is never persisted as a record
     * worth restoring verbatim here — the controller already knows it
     * never got a result and will resubmit; restoring it would just
     * duplicate work after every restart. */
    fun restoreFrom() {
        val records = store?.loadAll() ?: return
        for (r in records) {
            val inst = register(WorkloadSpec(r.id, r.kind, r.arg, r.maxRestarts, r.timeoutSec))
            inst.desiredRunning = r.desiredRunning
            if (r.desiredRunning) start(r.id)
        }
    }

    /** Registers [spec]. Idempotent by id (correction #4, phase2.1
     * review Part2): registering the same id twice while it is
     * already running or starting is a no-op that returns the
     * existing instance untouched, rather than silently replacing its
     * spec out from under a live thread — the previous version
     * overwrote `workloads[id]` unconditionally, which a duplicate
     * job.submit retry (the controller resending because its first ack
     * was lost) would have hit exactly. */
    fun register(spec: WorkloadSpec): WorkloadInstance {
        workloads[spec.id]?.let { existing ->
            if (existing.state == WorkloadState.RUNNING || existing.state == WorkloadState.STARTING) {
                return existing
            }
        }
        val inst = WorkloadInstance(spec)
        workloads[spec.id] = inst
        persist()
        return inst
    }

    fun list(): List<WorkloadInstance> = workloads.values.toList()
    fun get(id: String): WorkloadInstance? = workloads[id]

    fun remove(id: String) {
        stop(id)
        workloads[id]?.thread?.join(2000)
        workloads.remove(id)
        locks.remove(id)
        persist()
    }

    fun start(id: String) {
        synchronized(lockFor(id)) {
            val inst = workloads[id] ?: return
            if (inst.state == WorkloadState.RUNNING || inst.state == WorkloadState.STARTING) return
            if (inst.restartCount.get() > inst.spec.maxRestarts) {
                inst.state = WorkloadState.RESTART_LIMIT_REACHED
                inst.appendLog("restart limit (${inst.spec.maxRestarts}) reached; not restarting automatically")
                return
            }
            inst.state = WorkloadState.STARTING
            inst.desiredRunning = true
            val t = Thread {
                inst.state = WorkloadState.RUNNING
                inst.appendLog("started: kind=${inst.spec.kind} arg=${inst.spec.arg}")
                try {
                    val output = runBody(inst)
                    inst.state = WorkloadState.STOPPED
                    inst.desiredRunning = false
                    inst.appendLog("exited cleanly")
                    inst.spec.onJobDone?.invoke("succeeded", output, 0)
                } catch (_: InterruptedException) {
                    val timedOut = inst.state == WorkloadState.TIMED_OUT
                    inst.state = if (timedOut) WorkloadState.TIMED_OUT else WorkloadState.STOPPED
                    if (!timedOut) inst.desiredRunning = false
                    inst.appendLog(if (timedOut) "timed out after ${inst.spec.timeoutSec}s" else "stopped by request")
                    inst.spec.onJobDone?.invoke("failed",
                        if (timedOut) "timed out after ${inst.spec.timeoutSec}s" else "canceled before completion", 1)
                } catch (e: Exception) {
                    inst.state = WorkloadState.CRASHED
                    inst.appendLog("crashed: ${e.message}")
                    val n = inst.restartCount.incrementAndGet()
                    // A one-shot job never auto-restarts itself — the
                    // controller decides whether to resubmit — so report
                    // the failure immediately rather than retrying silently.
                    val onDone = inst.spec.onJobDone
                    if (onDone != null) {
                        inst.desiredRunning = false
                        onDone.invoke("failed", e.message ?: "unknown error", 1)
                    } else if (n <= inst.spec.maxRestarts) {
                        inst.appendLog("auto-restarting (attempt $n of ${inst.spec.maxRestarts})")
                        start(id)
                    } else {
                        inst.state = WorkloadState.RESTART_LIMIT_REACHED
                        inst.desiredRunning = false
                        inst.appendLog("restart limit reached; giving up")
                    }
                } finally {
                    inst.timeoutWatcher?.interrupt()
                    persist()
                }
            }
            inst.thread = t
            t.isDaemon = true
            t.start()

            if (inst.spec.timeoutSec > 0) {
                val watcher = Thread {
                    try {
                        Thread.sleep(inst.spec.timeoutSec * 1000L)
                        if (t.isAlive) {
                            inst.state = WorkloadState.TIMED_OUT
                            t.interrupt()
                        }
                    } catch (_: InterruptedException) { /* workload finished on its own first */ }
                }
                watcher.isDaemon = true
                inst.timeoutWatcher = watcher
                watcher.start()
            }
            persist()
        }
    }

    fun stop(id: String) {
        synchronized(lockFor(id)) {
            workloads[id]?.let { it.desiredRunning = false; it.thread?.interrupt() }
        }
        persist()
    }

    fun restart(id: String) {
        stop(id)
        workloads[id]?.thread?.join(2000)
        synchronized(lockFor(id)) {
            workloads[id]?.restartCount?.set(0)
        }
        start(id)
    }

    private fun runBody(inst: WorkloadInstance): String {
        return when (inst.spec.kind) {
            "echo" -> "echo: ${inst.spec.arg}".also { inst.appendLog(it) }
            "delay" -> {
                val secs = inst.spec.arg.toLongOrNull() ?: 1L
                Thread.sleep(secs * 1000)
                "delay of ${secs}s complete".also { inst.appendLog(it) }
            }
            "resource_report" -> {
                val rt = Runtime.getRuntime()
                val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
                val maxMb = rt.maxMemory() / (1024 * 1024)
                "jvm_heap_used_mb=$usedMb jvm_heap_max_mb=$maxMb".also { inst.appendLog(it) }
            }
            "counter" -> {
                var i = 0
                while (!Thread.currentThread().isInterrupted) {
                    inst.appendLog("tick $i")
                    i++
                    Thread.sleep(2000)
                }
                "counter stopped at tick $i"
            }
            else -> throw IllegalArgumentException("unsupported workload kind: ${inst.spec.kind}")
        }
    }
}
