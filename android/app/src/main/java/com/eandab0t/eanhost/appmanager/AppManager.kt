package com.eandab0t.eanhost.appmanager

import com.eandab0t.eanhost.deploy.AppDeployer
import com.eandab0t.eanhost.deploy.DeployResult
import com.eandab0t.eanhost.deploy.EnvironmentStore
import com.eandab0t.eanhost.deploy.ProjectManifest
import com.eandab0t.eanhost.deploy.isValidAppId
import com.eandab0t.eanhost.runtime.provider.AppManifest
import com.eandab0t.eanhost.runtime.provider.AppRuntime
import com.eandab0t.eanhost.runtime.provider.ManagedApp
import com.eandab0t.eanhost.runtime.provider.ProcessState
import com.eandab0t.eanhost.runtime.provider.RuntimeProvider
import com.eandab0t.eanhost.workload.atomicWriteText
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Phase2.3 §8.2 — the single authoritative local application manager
 * the spec asks for: ties together [AppDeployer] (import/update/
 * rollback), the per-runtime [RuntimeProvider]s (start/stop/restart),
 * and [EnvironmentStore] (operator-provided secrets) into one
 * component with one persisted record per application, instead of an
 * operator having to drive three separate pieces by hand.
 *
 * [AppRecord] is deliberately NOT the same kind of thing
 * [com.eandab0t.eanhost.workload.WorkloadStore.Record] is (phase2.2
 * Stage1 correction #4: "separate long-running workload definitions
 * from temporary remote jobs") — this manager only ever handles
 * persistent hosted applications. A one-shot `job.submit`-driven run
 * stays WorkloadSupervisor's business and is never represented here.
 */
class AppManager(
    private val appsRoot: File,
    dataRoot: File,
    envDir: File,
    stateDir: File,
    private val providers: Map<AppRuntime, RuntimeProvider>,
) {
    private val deployer = AppDeployer(appsRoot, dataRoot)
    private val envStore = EnvironmentStore(envDir)
    private val store = AppRecordStore(stateDir)

    // In-memory observed state. Rebuilt lazily: an app only gets a
    // ManagedApp once this process has actually touched it (imported,
    // started, or inspected after a restart), so "observed" never
    // claims a liveness fact this process instance hasn't itself seen.
    private val managed = java.util.concurrent.ConcurrentHashMap<String, ManagedApp>()
    private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private fun lockFor(id: String): Any = locks.computeIfAbsent(id) { Any() }

    sealed class Result {
        data class Ok(val status: AppStatus) : Result()
        data class Rejected(val reason: String) : Result()
    }

    data class CrashEntry(val atMillis: Long, val reason: String, val exitCode: Int?)

    data class AppStatus(
        val record: AppRecord,
        val observedState: ProcessState,
        val pid: Long?,
        val lastExitCode: Int?,
    )

    private fun provider(runtime: AppRuntime): RuntimeProvider? = providers[runtime]

    /** Runtimes this manager can actually confirm usable right now —
     * phase2.3 §8.3's RuntimeCapabilityReport source. Never a static
     * list: each provider's own [RuntimeProvider.discover] is asked
     * fresh, so a runtime that stops being available (e.g. python3
     * uninstalled) is honestly reported as gone, not cached as
     * permanently present. */
    fun availableRuntimes(): List<AppRuntime> = providers.filter { (_, p) -> p.discover() }.keys.toList()

    private fun toManifest(r: AppRecord, workingDir: File): AppManifest = AppManifest(
        id = r.id, runtime = r.runtime, workingDir = workingDir, entryPoint = r.entryPoint,
        args = r.args, env = envStore.load(r.id), dependencyManifest = r.dependencyManifest,
        maxRestarts = r.maxRestarts, timeoutSec = r.timeoutSec,
    )

    /** Marks the start of a mutating operation on [id] in the
     * DURABLE record, before anything that could crash mid-way
     * happens — and clears it only on a defined outcome (success or
     * a handled failure). If this process dies between the two, the
     * next load sees [AppRecord.pendingOperation] still set and
     * knows the last attempt's true outcome is UNKNOWN (phase2.3
     * §8.2: "do not blindly restart uncertain operations following a
     * crash" — see [recoverAfterRestart]). */
    private fun beginOperation(id: String, op: String): AppRecord {
        val r = store.get(id) ?: throw IllegalStateException("no such application: $id")
        val updated = r.copy(pendingOperation = op)
        store.put(updated)
        return updated
    }

    private fun endOperation(id: String, mutate: (AppRecord) -> AppRecord) {
        val r = store.get(id) ?: return
        store.put(mutate(r).copy(pendingOperation = null))
    }

    /** Imports a brand-new application: validates+extracts via
     * [AppDeployer], stores [env] via [EnvironmentStore], and
     * persists its first [AppRecord]. Does not start it — that is a
     * separate, explicit [start] call. */
    fun importApp(zip: File, appId: String, env: Map<String, String> = emptyMap(), maxRestarts: Int = 3, timeoutSec: Int = 0): Result {
        if (!isValidAppId(appId)) return Result.Rejected("invalid application id '$appId'")
        if (store.get(appId) != null) return Result.Rejected("application '$appId' is already registered; use update() to replace its code")
        return doDeploy(appId, zip, env, maxRestarts, timeoutSec, isUpdate = false)
    }

    /** Executes an approved remote "deploy" op (independent-review
     * finding): resolves [sha256Hex] against [approvedArtifacts], a
     * device-local staging area only an operator can place files
     * into — never this call, and never anything reachable from the
     * wire — then imports it as a new app or updates an existing one
     * depending on whether [appId] is already registered. Rejects
     * cleanly (never silently does nothing) if no approved artifact
     * matches that exact digest. */
    fun deployApproved(appId: String, sha256Hex: String, approvedArtifacts: ApprovedArtifactStore): Result {
        val artifact = approvedArtifacts.resolve(sha256Hex)
            ?: return Result.Rejected("no locally-approved artifact matches sha256 $sha256Hex — an operator must stage it first")
        return if (store.get(appId) != null) update(artifact, appId) else importApp(artifact, appId)
    }

    /** Updates an already-registered application's code, preserving
     * its environment values, restart policy and desired running
     * state (phase2.2 Stage5 / phase2.3 §8.2: "updating an existing
     * project while preserving configuration"). If it was running,
     * it is restarted on the new code once the update lands. */
    fun update(zip: File, appId: String): Result {
        val existing = store.get(appId) ?: return Result.Rejected("no such application: $appId")
        val wasRunning = existing.desiredRunning
        val result = doDeploy(appId, zip, envStore.load(appId), existing.maxRestarts, existing.timeoutSec, isUpdate = true)
        if (result is Result.Ok && wasRunning) start(appId)
        return result
    }

    private fun doDeploy(appId: String, zip: File, env: Map<String, String>, maxRestarts: Int, timeoutSec: Int, isUpdate: Boolean): Result = synchronized(lockFor(appId)) {
        if (!isUpdate) store.put(AppRecord(id = appId, runtime = AppRuntime.PYTHON, entryPoint = "", maxRestarts = maxRestarts, timeoutSec = timeoutSec, pendingOperation = "importing"))
        else beginOperation(appId, "updating")
        val deployResult = deployer.import(zip, appId)
        if (deployResult is DeployResult.Rejected) {
            if (!isUpdate) store.remove(appId) else endOperation(appId) { it } // leave the previous (still-valid) version's record alone
            return Result.Rejected(deployResult.reason)
        }
        val ok = deployResult as DeployResult.Ok
        if (env.isNotEmpty()) envStore.save(appId, env)
        val record = AppRecord(
            id = appId, runtime = ok.manifest.runtime, entryPoint = ok.manifest.entryPoint,
            dependencyManifest = ok.manifest.dependencyManifest, maxRestarts = maxRestarts, timeoutSec = timeoutSec,
            desiredRunning = store.get(appId)?.desiredRunning ?: false,
            version = System.currentTimeMillis(),
        )
        store.put(record)
        return Result.Ok(statusOf(record))
    }

    fun rollback(appId: String): Result = synchronized(lockFor(appId)) {
        val existing = store.get(appId) ?: return Result.Rejected("no such application: $appId")
        beginOperation(appId, "rolling_back")
        val result = deployer.rollback(appId)
        if (result is DeployResult.Rejected) {
            endOperation(appId) { it }
            return Result.Rejected(result.reason)
        }
        val ok = result as DeployResult.Ok
        val record = existing.copy(entryPoint = ok.manifest.entryPoint, dependencyManifest = ok.manifest.dependencyManifest, version = System.currentTimeMillis(), pendingOperation = null)
        store.put(record)
        return Result.Ok(statusOf(record))
    }

    /** Installs dependencies (if any declared), then starts the
     * application's real process. Marks the operation pending in the
     * durable record first, so a crash between "install started" and
     * "process actually running" is recoverable as UNCERTAIN, not
     * silently re-attempted as if it were a clean stopped state. */
    fun start(appId: String): Result = synchronized(lockFor(appId)) {
        val record = store.get(appId) ?: return Result.Rejected("no such application: $appId")
        if (record.pendingOperation != null) {
            return Result.Rejected("application '$appId' has an unresolved operation ('${record.pendingOperation}') from a previous run; call resolveUncertainOperation() first")
        }
        val rt = provider(record.runtime) ?: return Result.Rejected("no provider available for runtime ${record.runtime}")
        val manifest = toManifest(record, resolveAppDir(appId))
        val problems = rt.checkCompatibility(manifest)
        if (problems.isNotEmpty()) return Result.Rejected("incompatible: ${problems.joinToString("; ")}")

        beginOperation(appId, "starting")
        store.put(store.get(appId)!!.copy(desiredRunning = true))
        val app = managed.computeIfAbsent(appId) { ManagedApp(manifest) }

        if (manifest.dependencyManifest != null) {
            val installed = rt.installDependencies(manifest, app)
            if (!installed) {
                endOperation(appId) { it.copy(desiredRunning = false) }
                appendCrash(appId, "dependency installation failed", null)
                return Result.Rejected("dependency installation failed; see application logs")
            }
        }
        rt.start(app)
        endOperation(appId) { it } // the process is now started (or recorded as CRASHED by the provider itself); either way it's a KNOWN outcome, not an uncertain one
        return Result.Ok(statusOf(store.get(appId)!!, app))
    }

    fun stop(appId: String): Result = synchronized(lockFor(appId)) {
        val record = store.get(appId) ?: return Result.Rejected("no such application: $appId")
        val app = managed[appId] ?: run {
            store.put(record.copy(desiredRunning = false))
            return Result.Ok(statusOf(record.copy(desiredRunning = false)))
        }
        val rt = provider(record.runtime) ?: return Result.Rejected("no provider available for runtime ${record.runtime}")
        beginOperation(appId, "stopping")
        rt.stop(app)
        store.put(record.copy(desiredRunning = false))
        endOperation(appId) { it }
        return Result.Ok(statusOf(store.get(appId)!!, app))
    }

    fun restart(appId: String): Result {
        stop(appId)
        return start(appId)
    }

    /** Removes an application. [confirmed] must be explicitly true —
     * this is the one destructive operation in this class, and the
     * spec requires "safe removal with confirmation" at the UI layer;
     * this method is that confirmation's actual enforcement point. */
    fun remove(appId: String, confirmed: Boolean): Result {
        if (!confirmed) return Result.Rejected("removal of '$appId' requires explicit confirmation")
        val record = store.get(appId) ?: return Result.Rejected("no such application: $appId")
        stop(appId)
        resolveAppDir(appId).deleteRecursively()
        File(resolveAppDir(appId).parentFile, "$appId.previous").deleteRecursively()
        store.remove(appId)
        managed.remove(appId)
        return Result.Ok(statusOf(record.copy(desiredRunning = false)))
    }

    fun inspect(appId: String): AppStatus? {
        val record = store.get(appId) ?: return null
        val app = managed[appId]
        if (app != null) detectAndRecordNewCrash(appId, app)
        return statusOf(record, app)
    }

    fun listApps(): List<AppStatus> = store.loadAll().map { inspect(it.id) ?: statusOf(it) }

    /** The bounded log lines this process has actually observed for
     * [appId]'s [stream] ("stdout"/"stderr"), truncated to the last
     * [maxLines] — phase2.3 §8.3's "incremental stdout/stderr
     * retrieval" with its own explicit bound, on top of BoundedLog's
     * own size cap. Empty (never a guess) if this process instance
     * has no live ManagedApp for the id, e.g. right after a restart
     * before the app has been started or inspected. */
    fun logLines(appId: String, stream: String, maxLines: Int): List<String> {
        val app = managed[appId] ?: return emptyList()
        val log = if (stream == "stderr") app.stderr else app.stdout
        return log.snapshot().takeLast(maxLines.coerceAtLeast(0))
    }

    /** Called once, at process start, before anything else touches
     * this manager (phase2.3 §8.2: "do not blindly restart uncertain
     * operations following a crash"). Any application whose
     * persisted record still shows a [AppRecord.pendingOperation] —
     * meaning this process (or a previous one) died between
     * recording "I'm about to do X" and recording the real outcome —
     * is left alone: NOT auto-started, NOT assumed failed either,
     * just flagged for [resolveUncertainOperation]. Only apps with a
     * clean (null) pendingOperation and desiredRunning=true are
     * actually restarted. */
    fun recoverAfterRestart(): List<String> {
        val uncertain = mutableListOf<String>()
        for (record in store.loadAll()) {
            if (record.pendingOperation != null) {
                uncertain += record.id
                continue
            }
            if (record.desiredRunning) start(record.id)
        }
        return uncertain
    }

    /** Clears an uncertain operation flag left by a crash, WITHOUT
     * assuming anything about whether the interrupted operation
     * actually succeeded — the operator (or a higher-level policy)
     * decides what to do next; this only unblocks further calls. */
    fun resolveUncertainOperation(appId: String) {
        val r = store.get(appId) ?: return
        appendCrash(appId, "recovered from an uncertain operation ('${r.pendingOperation}') left by a previous crash", null)
        store.put(r.copy(pendingOperation = null))
    }

    private fun resolveAppDir(appId: String): File = File(appsRoot, appId)

    private fun detectAndRecordNewCrash(appId: String, app: ManagedApp) {
        val record = store.get(appId) ?: return
        if ((app.state == ProcessState.CRASHED || app.state == ProcessState.RESTART_LIMIT_REACHED || app.state == ProcessState.TIMED_OUT) &&
            app.restartCount.get() != record.lastRecordedRestartCount) {
            appendCrash(appId, app.lastCrashReason ?: "crashed", app.lastExitCode)
            store.put(store.get(appId)!!.copy(lastRecordedRestartCount = app.restartCount.get()))
        }
    }

    private fun appendCrash(appId: String, reason: String, exitCode: Int?) {
        val r = store.get(appId) ?: return
        val entry = CrashEntry(System.currentTimeMillis(), reason, exitCode)
        val bounded = (r.crashHistory + entry).takeLast(50)
        store.put(r.copy(crashHistory = bounded))
    }

    private fun statusOf(record: AppRecord, app: ManagedApp? = managed[record.id]): AppStatus =
        AppStatus(record, app?.state ?: ProcessState.NOT_STARTED, app?.pid, app?.lastExitCode)
}
