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
    val kind: String, // "echo" | "delay" | "counter" — the Android-side whitelist
    val arg: String,
    val maxRestarts: Int = 3,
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
 */
class WorkloadSupervisor {
    private val workloads = ConcurrentHashMap<String, WorkloadInstance>()

    fun register(spec: WorkloadSpec): WorkloadInstance {
        val inst = WorkloadInstance(spec)
        workloads[spec.id] = inst
        return inst
    }

    fun list(): List<WorkloadInstance> = workloads.values.toList()
    fun get(id: String): WorkloadInstance? = workloads[id]

    fun start(id: String) {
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
                runBody(inst)
                inst.state = WorkloadState.STOPPED
                inst.appendLog("exited cleanly")
            } catch (_: InterruptedException) {
                inst.state = WorkloadState.STOPPED
                inst.appendLog("stopped by request")
            } catch (e: Exception) {
                inst.state = WorkloadState.CRASHED
                inst.appendLog("crashed: ${e.message}")
                val n = inst.restartCount.incrementAndGet()
                if (n <= inst.spec.maxRestarts) {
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

    fun stop(id: String) {
        val inst = workloads[id] ?: return
        inst.thread?.interrupt()
    }

    fun restart(id: String) {
        stop(id)
        workloads[id]?.thread?.join(2000)
        workloads[id]?.restartCount?.set(0)
        start(id)
    }

    private fun runBody(inst: WorkloadInstance) {
        when (inst.spec.kind) {
            "echo" -> inst.appendLog("echo: ${inst.spec.arg}")
            "delay" -> {
                val secs = inst.spec.arg.toLongOrNull() ?: 1L
                Thread.sleep(secs * 1000)
                inst.appendLog("delay of ${secs}s complete")
            }
            "counter" -> {
                var i = 0
                while (!Thread.currentThread().isInterrupted) {
                    inst.appendLog("tick $i")
                    i++
                    Thread.sleep(2000)
                }
            }
            else -> throw IllegalArgumentException("unsupported workload kind: ${inst.spec.kind}")
        }
    }
}
