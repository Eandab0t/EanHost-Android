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

/**
 * Durable, bounded ledger of app-op ids this device has already
 * EXECUTED — independent review finding (phase2.3): [AppOpPendingStore]
 * alone only protects a result already reported from being lost; it
 * does nothing to stop a RETRIED app.op.request (controller retry
 * after a missed ack, a stray replay, a reconnect racing a slow
 * response) from running start/stop/restart/remove a second time,
 * because [EanHubClient.handleAppOpRequest] previously executed
 * every incoming request unconditionally. This mirrors
 * [com.eandab0t.eanhost.workload.CompletedJobLedger] exactly — same
 * bounded-count retention, same "look up before executing, record
 * after" discipline — rather than inventing a second mechanism.
 */
class CompletedAppOpLedger(
    dir: File,
    private val maxEntries: Int = 200,
    private val retentionMs: Long = 24 * 60 * 60 * 1000L,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val file = File(dir, "completed_app_ops.json")

    data class Record(val opId: String, val appId: String, val op: String, val outcome: String, val reason: String, val recordedAtMs: Long = 0)

    @Synchronized
    fun lookup(opId: String): Record? = loadAll().find { it.opId == opId }

    /** Same time-primary/count-ceiling retention as
     * [com.eandab0t.eanhost.workload.CompletedJobLedger], and for the
     * identical reason: a pure count bound lets a retry storm evict
     * an op this device already executed, after which the SAME
     * op_id retried later would run start/stop/restart/remove a
     * second time instead of being recognized as a replay. */
    @Synchronized
    fun record(r: Record) {
        val now = clock()
        val stamped = if (r.recordedAtMs != 0L) r else r.copy(recordedAtMs = now)
        val current = loadAll().filterNot { it.opId == r.opId }
        val withinWindow = current.filter { now - it.recordedAtMs < retentionMs }
        save((withinWindow + stamped).takeLast(maxEntries))
    }

    @Synchronized
    private fun loadAll(): List<Record> {
        if (!file.exists()) return emptyList()
        val arr = JSONArray(file.readText())
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Record(o.getString("op_id"), o.getString("app_id"), o.getString("op"), o.getString("outcome"),
                o.optString("reason", ""), o.optLong("recorded_at_ms", 0))
        }
    }

    private fun save(records: List<Record>) {
        val arr = JSONArray()
        for (r in records) {
            arr.put(JSONObject().put("op_id", r.opId).put("app_id", r.appId).put("op", r.op)
                .put("outcome", r.outcome).put("reason", r.reason).put("recorded_at_ms", r.recordedAtMs))
        }
        file.parentFile?.mkdirs()
        atomicWriteText(file, arr.toString())
    }
}

/**
 * The device-local, operator-controlled staging area for the
 * "approved remote application artifact deployment" finding: a
 * directory an operator places app archives into through an
 * already-trusted, out-of-band channel (ADB push, physically
 * copying a file, a future authenticated upload endpoint — never
 * this store's own job) — an app.op.request naming "deploy" can only
 * ever trigger import/update of a file already sitting here, and
 * only after this device independently re-verifies the file's own
 * SHA-256 matches the digest the controller named. A remote op can
 * never cause bytes to be fetched or written here itself; it can
 * only point at something an operator already approved locally.
 */
class ApprovedArtifactStore(private val dir: File) {
    /** Finds the file in [dir] whose ACTUAL content hash — recomputed
     * here, never trusted from a filename or a cached value — equals
     * [sha256Hex] (case-insensitive). Returns null if none matches,
     * including when [dir] doesn't exist. */
    fun resolve(sha256Hex: String): File? {
        val wanted = sha256Hex.lowercase()
        val files = dir.listFiles() ?: return null
        for (f in files) {
            if (!f.isFile) continue
            if (sha256Of(f) == wanted) return f
        }
        return null
    }

    private fun sha256Of(f: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
