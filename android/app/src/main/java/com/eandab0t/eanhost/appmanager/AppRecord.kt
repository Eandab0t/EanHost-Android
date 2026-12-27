package com.eandab0t.eanhost.appmanager

import com.eandab0t.eanhost.runtime.provider.AppRuntime
import com.eandab0t.eanhost.workload.atomicWriteText
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The durable record [AppManager] persists per hosted application —
 * phase2.3 §8.2's explicit list: identity, deployment version,
 * runtime requirements, desired state, restart policy, environment
 * configuration (names only — see [com.eandab0t.eanhost.deploy.EnvironmentStore]
 * for the actual values, kept in a separate store on purpose),
 * crash history, and pending operations.
 *
 * [pendingOperation] is the field that makes "do not blindly restart
 * uncertain operations following a crash" enforceable: it is written
 * BEFORE a mutating call to a provider, and cleared only once that
 * call returns with a known outcome. If this process dies in
 * between, the field survives in the next load and [AppManager]
 * refuses to guess what happened.
 *
 * Deliberately NOT the observed process state (pid, live stdout, …)
 * — that is [com.eandab0t.eanhost.runtime.provider.ManagedApp],
 * rebuilt in memory each run, never persisted as if it were still
 * true after a restart.
 */
data class AppRecord(
    val id: String,
    val runtime: AppRuntime,
    val entryPoint: String,
    val args: List<String> = emptyList(),
    val dependencyManifest: String? = null,
    val maxRestarts: Int = 3,
    val timeoutSec: Int = 0,
    val desiredRunning: Boolean = false,
    val version: Long = 0L,
    val pendingOperation: String? = null,
    val crashHistory: List<AppManager.CrashEntry> = emptyList(),
    val lastRecordedRestartCount: Int = 0,
)

/** JSON-file-backed, atomically-written persistence for [AppRecord],
 * same durability pattern as [com.eandab0t.eanhost.workload.WorkloadStore]. */
class AppRecordStore(private val dir: File) {
    private val file = File(dir, "apps.json")

    @Synchronized
    fun get(id: String): AppRecord? = loadAll().find { it.id == id }

    @Synchronized
    fun put(record: AppRecord) {
        val current = loadAll().filterNot { it.id == record.id }
        saveAll(current + record)
    }

    @Synchronized
    fun remove(id: String) {
        saveAll(loadAll().filterNot { it.id == id })
    }

    @Synchronized
    fun loadAll(): List<AppRecord> {
        if (!file.exists()) return emptyList()
        val arr = JSONArray(file.readText())
        return (0 until arr.length()).map { i -> fromJson(arr.getJSONObject(i)) }
    }

    @Synchronized
    private fun saveAll(records: Collection<AppRecord>) {
        val arr = JSONArray()
        records.forEach { arr.put(toJson(it)) }
        dir.mkdirs()
        atomicWriteText(file, arr.toString())
    }

    private fun toJson(r: AppRecord): JSONObject {
        val o = JSONObject()
        o.put("id", r.id).put("runtime", r.runtime.name).put("entry_point", r.entryPoint)
            .put("args", JSONArray(r.args)).put("dependency_manifest", r.dependencyManifest ?: JSONObject.NULL)
            .put("max_restarts", r.maxRestarts).put("timeout_sec", r.timeoutSec)
            .put("desired_running", r.desiredRunning).put("version", r.version)
            .put("pending_operation", r.pendingOperation ?: JSONObject.NULL)
            .put("last_recorded_restart_count", r.lastRecordedRestartCount)
        val crashes = JSONArray()
        r.crashHistory.forEach { c ->
            crashes.put(JSONObject().put("at", c.atMillis).put("reason", c.reason).put("exit_code", c.exitCode ?: JSONObject.NULL))
        }
        o.put("crash_history", crashes)
        return o
    }

    private fun fromJson(o: JSONObject): AppRecord {
        val args = o.optJSONArray("args")?.let { arr -> (0 until arr.length()).map { arr.getString(it) } } ?: emptyList()
        val crashArr = o.optJSONArray("crash_history")
        val crashes = if (crashArr != null) (0 until crashArr.length()).map { i ->
            val c = crashArr.getJSONObject(i)
            AppManager.CrashEntry(c.getLong("at"), c.getString("reason"), c.optInt("exit_code", -1).takeIf { !c.isNull("exit_code") })
        } else emptyList()
        return AppRecord(
            id = o.getString("id"), runtime = AppRuntime.valueOf(o.getString("runtime")), entryPoint = o.getString("entry_point"),
            args = args, dependencyManifest = o.optString("dependency_manifest", null.toString()).takeIf { it != "null" },
            maxRestarts = o.optInt("max_restarts", 3), timeoutSec = o.optInt("timeout_sec", 0),
            desiredRunning = o.optBoolean("desired_running", false), version = o.optLong("version", 0L),
            pendingOperation = o.optString("pending_operation", null.toString()).takeIf { it != "null" },
            crashHistory = crashes, lastRecordedRestartCount = o.optInt("last_recorded_restart_count", 0),
        )
    }
}

/**
 * Durable record of app-op results this device has sent but the
 * controller hasn't yet acknowledged — the AppOp equivalent of
 * [com.eandab0t.eanhost.workload.PendingResultStore], same reasoning
 * (phase2.2 Stage1 correction #1, reused rather than re-invented for
 * phase2.3 §8.3): a successful socket write proves the bytes left
 * this device, not that the controller's store ever saw them.
 * Removed only when the matching app.op.ack actually arrives.
 */
class AppOpPendingStore(private val dir: File) {
    private val file = File(dir, "pending_app_ops.json")

    data class Record(val opId: String, val appId: String, val op: String, val outcome: String, val reason: String)

    @Synchronized
    fun loadAll(): List<Record> {
        if (!file.exists()) return emptyList()
        val arr = JSONArray(file.readText())
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Record(o.getString("op_id"), o.getString("app_id"), o.getString("op"), o.getString("outcome"), o.optString("reason", ""))
        }
    }

    @Synchronized
    fun add(r: Record) {
        val current = loadAll().filterNot { it.opId == r.opId }
        save(current + r)
    }

    @Synchronized
    fun remove(opId: String) {
        save(loadAll().filterNot { it.opId == opId })
    }

    @Synchronized
    private fun save(records: List<Record>) {
        val arr = JSONArray()
        for (r in records) {
            arr.put(JSONObject().put("op_id", r.opId).put("app_id", r.appId).put("op", r.op)
                .put("outcome", r.outcome).put("reason", r.reason))
        }
        dir.mkdirs()
        atomicWriteText(file, arr.toString())
    }
}
