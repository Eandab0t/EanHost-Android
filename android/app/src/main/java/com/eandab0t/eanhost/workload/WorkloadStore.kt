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
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(file) // atomic on the same filesystem: never a half-written workloads.json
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
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(file)
    }
}
