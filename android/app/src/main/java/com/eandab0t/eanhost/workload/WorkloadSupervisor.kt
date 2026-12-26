package com.eandab0t.eanhost.workload

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

enum class WorkloadState { STOPPED, STARTING, RUNNING, CRASHED, RESTART_LIMIT_REACHED }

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
    // Set for a one-shot job.submit-driven run (see EanHubClient):
    // called exactly once when the body finishes, crashes, or is
    // cancelled, so the caller can report job.result back to the
    // controller. Left null for an operator-registered, persistent
    // workload, which has no single "result" to report.
    val onJobDone: ((outcome: String, output: String, exitCode: Int) -> Unit)? = null,
)

class WorkloadInstance(val spec: WorkloadSpec) {
    @Volatile var state: WorkloadState = WorkloadState.STOPPED
    val restartCount = AtomicInteger(0)
    val logLines = ArrayDeque<String>()
    private val logLock = Object()
    @Volatile var thread: Thread? = null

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
 * with a bounded restart count (not an infinite crash loop), and
 * per-workload logs. Runs each workload's trivial body on its own
 * thread rather than a real process — Phase 1's job kinds (echo/delay)
 * are intentionally this simple; see WorkloadSpec's doc.
 *
 * Lifecycle transitions (start/stop/restart) for a given id are
 * serialized per-instance (correction #9, phase2.1 review): the
 * previous version read-then-wrote `inst.state` with no lock, so two
 * concurrent calls for the same id — e.g. a duplicate job.submit
 * retry arriving while the first is still STARTING — could both pass
 * the "already running" check and both spawn a thread.
 */
class WorkloadSupervisor {
    private val workloads = ConcurrentHashMap<String, WorkloadInstance>()
    private val locks = ConcurrentHashMap<String, Any>()
    private fun lockFor(id: String): Any = locks.computeIfAbsent(id) { Any() }

    fun register(spec: WorkloadSpec): WorkloadInstance {
        val inst = WorkloadInstance(spec)
        workloads[spec.id] = inst
        return inst
    }

    fun list(): List<WorkloadInstance> = workloads.values.toList()
    fun get(id: String): WorkloadInstance? = workloads[id]

    fun remove(id: String) {
        stop(id)
        workloads[id]?.thread?.join(2000)
        workloads.remove(id)
        locks.remove(id)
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
            val t = Thread {
                inst.state = WorkloadState.RUNNING
                inst.appendLog("started: kind=${inst.spec.kind} arg=${inst.spec.arg}")
                try {
                    val output = runBody(inst)
                    inst.state = WorkloadState.STOPPED
                    inst.appendLog("exited cleanly")
                    inst.spec.onJobDone?.invoke("succeeded", output, 0)
                } catch (_: InterruptedException) {
                    inst.state = WorkloadState.STOPPED
                    inst.appendLog("stopped by request")
                    inst.spec.onJobDone?.invoke("failed", "canceled before completion", 1)
                } catch (e: Exception) {
                    inst.state = WorkloadState.CRASHED
                    inst.appendLog("crashed: ${e.message}")
                    val n = inst.restartCount.incrementAndGet()
                    // A one-shot job never auto-restarts itself — the
                    // controller decides whether to resubmit — so report
                    // the failure immediately rather than retrying silently.
                    if (inst.spec.onJobDone != null) {
                        inst.spec.onJobDone.invoke("failed", e.message ?: "unknown error", 1)
                    } else if (n <= inst.spec.maxRestarts) {
                        inst.appendLog("auto-restarting (attempt $n of ${inst.spec.maxRestarts})")
                        start(id)
                    } else {
                        inst.state = WorkloadState.RESTART_LIMIT_REACHED
                        inst.appendLog("restart limit reached; giving up")
                    }
                }
            }
            inst.thread = t
            t.isDaemon = true
            t.start()
        }
    }

    fun stop(id: String) {
        synchronized(lockFor(id)) {
            workloads[id]?.thread?.interrupt()
        }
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
