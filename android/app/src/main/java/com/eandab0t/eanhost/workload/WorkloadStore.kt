package com.eandab0t.eanhost.workload

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Durable record of registered workloads and their desired state
 * (correction #10/#11, phase2.1 review Part2 #3): a plain-file JSON
 * store rather than a database, because the whole record is small
 * (a handful of specs) and is read back only once, at process start.
 *
 * Takes a directory rather than an Android Context so it can be
 * exercised from a plain JVM test with no Android runtime, same
 * reasoning as AgentIdentity.
 */
class WorkloadStore(dir: File) {
    private val file = File(dir, "workloads.json")

    data class Record(
        val id: String,
        val kind: String,
        val arg: String,
        val maxRestarts: Int,
        val timeoutSec: Int,
        val desiredRunning: Boolean,
    )

    @Synchronized
    fun loadAll(): List<Record> {
        if (!file.exists()) return emptyList()
        val arr = JSONArray(file.readText())
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Record(
                id = o.getString("id"), kind = o.getString("kind"), arg = o.optString("arg", ""),
                maxRestarts = o.optInt("max_restarts", 3), timeoutSec = o.optInt("timeout_sec", 0),
                desiredRunning = o.optBoolean("desired_running", false),
            )
        }
    }

    @Synchronized
    fun saveAll(records: Collection<Record>) {
        val arr = JSONArray()
        for (r in records) {
            arr.put(JSONObject()
                .put("id", r.id).put("kind", r.kind).put("arg", r.arg)
                .put("max_restarts", r.maxRestarts).put("timeout_sec", r.timeoutSec)
                .put("desired_running", r.desiredRunning))
        }
        atomicWriteText(file, arr.toString())
    }
}

/**
 * Durable record of job results the controller hasn't yet
 * acknowledged (correction #5, phase2.1 review Part2): a job can
 * finish while disconnected, or the send can fail mid-flight. Kept
 * until EanHubClient confirms delivery, then removed — reconciled on
 * every reconnect so a result is never silently dropped.
 */
class PendingResultStore(dir: File) {
    private val file = File(dir, "pending_job_results.json")

    data class Record(val jobId: String, val outcome: String, val output: String, val exitCode: Int, val durationMs: Long)

    @Synchronized
    fun loadAll(): List<Record> {
        if (!file.exists()) return emptyList()
        val arr = JSONArray(file.readText())
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Record(o.getString("job_id"), o.getString("outcome"), o.optString("output", ""),
                o.optInt("exit_code", 0), o.optLong("duration_ms", 0))
        }
    }

    @Synchronized
    fun add(r: Record) {
        val current = loadAll().filterNot { it.jobId == r.jobId }
        save(current + r)
    }

    @Synchronized
    fun remove(jobId: String) {
        save(loadAll().filterNot { it.jobId == jobId })
    }

    @Synchronized
    private fun save(records: List<Record>) {
        val arr = JSONArray()
        for (r in records) {
            arr.put(JSONObject().put("job_id", r.jobId).put("outcome", r.outcome)
                .put("output", r.output).put("exit_code", r.exitCode).put("duration_ms", r.durationMs))
        }
        atomicWriteText(file, arr.toString())
    }
}

/**
 * Durable, bounded ledger of job ids this node has already completed
 * (correction #2, phase2.2 Stage1): a duplicate job.submit — the
 * controller retrying a send it never saw acked, or a stray replay —
 * must never re-execute a job it already ran. [PendingResultStore]
 * alone isn't enough for this: once a result is acked it's removed
 * from there, so a very late duplicate after that point would find
 * nothing to compare against and would re-run. This ledger is kept
 * (bounded to [maxEntries], oldest dropped first) independently of
 * acknowledgment, purely to answer "have I already run this job id".
 */
class CompletedJobLedger(
    dir: File,
    private val maxEntries: Int = 200,
    private val retentionMs: Long = 24 * 60 * 60 * 1000L,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val file = File(dir, "completed_jobs.json")

    data class Record(val jobId: String, val outcome: String, val output: String, val exitCode: Int, val durationMs: Long, val recordedAtMs: Long = 0)

    @Synchronized
    fun lookup(jobId: String): Record? = loadAll().find { it.jobId == jobId }

    /**
     * Independent review finding: a purely count-bounded ledger (the
     * last 200 entries, full stop) meant a burst of more than
     * [maxEntries] completed jobs silently evicted an OLDER job's
     * dedup record — after which a retried job.submit for that same
     * job_id would be executed a SECOND time, not recognized as a
     * replay, because nothing here remembered it had already run.
     * Retention is now primarily time-based ([retentionMs], default
     * 24h — long enough to outlast any realistic ack-retry window):
     * an entry is kept as long as it's within that window, with
     * [maxEntries] only as a hard ceiling against unbounded growth
     * under a pathological retry storm (oldest evicted first once
     * over the ceiling, never silently below the time window).
     */
    @Synchronized
    fun record(r: Record) {
        val now = clock()
        val stamped = if (r.recordedAtMs != 0L) r else r.copy(recordedAtMs = now)
        val current = loadAll().filterNot { it.jobId == r.jobId }
        val withinWindow = current.filter { now - it.recordedAtMs < retentionMs }
        val bounded = (withinWindow + stamped).takeLast(maxEntries)
        save(bounded)
    }

    @Synchronized
    private fun loadAll(): List<Record> {
        if (!file.exists()) return emptyList()
        val arr = JSONArray(file.readText())
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Record(o.getString("job_id"), o.getString("outcome"), o.optString("output", ""),
                o.optInt("exit_code", 0), o.optLong("duration_ms", 0), o.optLong("recorded_at_ms", 0))
        }
    }

    private fun save(records: List<Record>) {
        val arr = JSONArray()
        for (r in records) {
            arr.put(JSONObject().put("job_id", r.jobId).put("outcome", r.outcome)
                .put("output", r.output).put("exit_code", r.exitCode).put("duration_ms", r.durationMs)
                .put("recorded_at_ms", r.recordedAtMs))
        }
        atomicWriteText(file, arr.toString())
    }
}

/**
 * Writes [text] to [target] durably: fsync the temp file's contents
 * to stable storage before the rename, and check (rather than ignore)
 * both the fsync and the rename's own success (correction #3,
 * phase2.2 Stage1) — a silently-ignored `renameTo` returning false
 * previously meant "saved" could actually mean "still holding the
 * old file," with no error anywhere to say so.
 */
internal fun atomicWriteText(target: File, text: String) {
    val tmp = File(target.parentFile, target.name + ".tmp")
    try {
        java.io.FileOutputStream(tmp).use { fos ->
            fos.write(text.toByteArray(Charsets.UTF_8))
            fos.flush()
            fos.fd.sync() // durable on disk before the rename makes it visible
        }
    } catch (e: java.io.IOException) {
        tmp.delete()
        throw IllegalStateException("failed to durably write ${target.name}: ${e.message}", e)
    }
    if (!tmp.renameTo(target)) {
        tmp.delete()
        throw IllegalStateException("failed to atomically rename ${tmp.name} to ${target.name} (filesystem rename refused)")
    }
}
