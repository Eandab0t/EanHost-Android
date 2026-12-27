package com.eandab0t.eanhost.net

import com.eandab0t.eanhost.appmanager.AppManager
import com.eandab0t.eanhost.appmanager.AppOpPendingStore
import com.eandab0t.eanhost.appmanager.ApprovedArtifactStore
import com.eandab0t.eanhost.appmanager.CompletedAppOpLedger
import com.eandab0t.eanhost.identity.AgentIdentity
import com.eandab0t.eanhost.runtime.provider.AppRuntime
import com.eandab0t.eanhost.workload.CompletedJobLedger
import com.eandab0t.eanhost.workload.PendingResultStore
import com.eandab0t.eanhost.workload.WorkloadSpec
import com.eandab0t.eanhost.workload.WorkloadSupervisor
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.math.min
import kotlin.random.Random

enum class ConnState { DISCONNECTED, CONNECTING, ENROLLING_PENDING, CONNECTED, ERROR }

data class ClientConfig(
    val controllerHost: String,
    val controllerPort: Int,
    var pinnedFingerprint: String, // sha256 hex; empty + allowTOFU=false means "refuse to connect" (see correction #2)
    val heartbeatIntervalMs: Long = 15_000,
    // Default false: correction #2 (phase2.1 review) — phase "v2
    // native-hosting"'s TOFU was silent, trusting whatever certificate
    // answered on first connect with no explicit signal. An unpinned
    // config now refuses to connect at all unless this is explicitly
    // set, mirroring the Go agent's AllowTOFU/-insecure-trust-on-first-use.
    val allowTOFU: Boolean = false,
)

/**
 * A single heartbeat sample. Nullable fields are metrics this
 * platform cannot measure right now — the phase2.1 review's explicit
 * instruction is to represent that honestly rather than send a zero
 * that reads as "measured and idle." The current wire protocol has no
 * "unavailable" marker of its own (Go's Heartbeat fields are plain
 * numbers), so an unavailable field is sent as 0 with that limitation
 * documented, while the Home UI itself — which is what a human reads —
 * shows "unavailable" rather than "0%". Fixing the wire protocol to
 * carry real unavailability is future work, not this milestone's.
 */
data class HeartbeatTelemetry(
    val cpuPct: Double? = null,
    val memUsedMb: Long? = null,
    val memTotalMb: Long? = null,
    val diskFreeMb: Long? = null,
)

/**
 * Android counterpart to internal/agent/transport.go: dials the
 * controller (the app always initiates — no ADB, no inbound listener),
 * performs the same signed-Hello handshake, and keeps a heartbeat going
 * with bounded exponential backoff + jitter on reconnect.
 *
 * Takes [AgentIdentity] rather than the concrete Android `NodeIdentity`
 * so this class can be exercised in a plain JVM test against a real
 * compiled EAN-Hub controller (see src/test/java's InteropTest) — the
 * phase2.1 review's point that this networking code had been compiled
 * but never actually run against the Go side.
 *
 * [pendingResults], when given, makes job.result delivery durable
 * (correction #5, phase2.1 review Part2): a result is recorded before
 * the send is even attempted, and removed only once the send
 * succeeds; [reconcilePendingResults] resends any backlog right after
 * reaching CONNECTED, so a result produced while disconnected (or
 * lost mid-send) is never silently dropped.
 */
class EanHubClient(
    private val cfg: ClientConfig,
    private val identity: AgentIdentity,
    private val supervisor: WorkloadSupervisor,
    private val pendingResults: PendingResultStore? = null,
    private val completedJobs: CompletedJobLedger? = null,
    // phase2.3 §8.3: when given, this client also drives AppManager
    // over the wire — reports its inventory/runtime capability on
    // connect, executes incoming app.op.request/app.log.request, and
    // keeps its own durable app-op-result queue (appOpPending) until
    // each is actually acked, same discipline as job.result above.
    private val appManager: AppManager? = null,
    private val appOpPending: AppOpPendingStore? = null,
    private val completedAppOps: CompletedAppOpLedger? = null,
    private val approvedArtifacts: ApprovedArtifactStore? = null,
    private val telemetry: (() -> HeartbeatTelemetry)? = null,
    private val onStateChange: (ConnState, String?) -> Unit,
) {
    @Volatile private var running = false
    @Volatile private var socket: Socket? = null
    @Volatile private var heartbeatThread: Thread? = null

    /** Stops the reconnect loop and reliably tears down the current
     * connection's socket and heartbeat thread (correction #5,
     * phase2.1 review: the previous version only closed the socket,
     * leaving the heartbeat thread to notice on its own up to a full
     * heartbeat interval later, and never joined it — repeated
     * stop/start cycles, e.g. from Settings "disconnect", could leak
     * threads). */
    fun stop() {
        running = false
        try { socket?.close() } catch (_: IOException) {}
        heartbeatThread?.interrupt()
        heartbeatThread?.join(2000)
        onStateChange(ConnState.DISCONNECTED, null)
    }

    /** Runs the reconnect loop on the calling thread; call this from a
     * dedicated background thread (see HostingForegroundService). */
    fun run() {
        running = true
        var backoffMs = 1000L
        val maxBackoffMs = 120_000L
        while (running) {
            try {
                onStateChange(ConnState.CONNECTING, null)
                connectOnce()
                backoffMs = 1000L // a clean session resets backoff
            } catch (e: Exception) {
                // An intentional stop() closes the socket to unblock the
                // read loop; that surfaces here as an IOException too,
                // but it's not a real connection error and must not be
                // reported as one.
                if (running) onStateChange(ConnState.ERROR, e.message)
            }
            if (!running) return
            val jitter = Random.nextLong(0, backoffMs / 2 + 1)
            Thread.sleep(backoffMs / 2 + jitter)
            backoffMs = min(backoffMs * 2, maxBackoffMs)
        }
    }

    private fun connectOnce() {
        var seenFingerprint: String? = null
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val cert = chain?.firstOrNull() ?: throw IOException("no server certificate presented")
                val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                val hex = digest.joinToString("") { "%02x".format(it) }
                seenFingerprint = hex
                val pinned = cfg.pinnedFingerprint
                if (pinned.isEmpty()) {
                    if (!cfg.allowTOFU) {
                        throw IOException("no trusted controller fingerprint configured (controller offers $hex) — set it explicitly, or opt into trust-on-first-use")
                    }
                    return // explicit opt-in TOFU; persisted below on success
                }
                if (hex != pinned) {
                    throw IOException("controller certificate fingerprint mismatch: got $hex want $pinned")
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(tm), SecureRandom())
        val raw = Socket()
        raw.connect(InetSocketAddress(cfg.controllerHost, cfg.controllerPort), 10_000)
        val ssl = ctx.socketFactory.createSocket(raw, cfg.controllerHost, cfg.controllerPort, true) as SSLSocket
        // Correction #6 (phase2.1 review Part2): the read deadline must
        // be derived from the actual heartbeat cadence, not a fixed
        // constant — a negotiated interval longer than a hardcoded
        // timeout would make every idle period past that constant look
        // like a dead connection and force a needless reconnect. Start
        // generous (handshake hasn't negotiated anything yet) and
        // tighten it in handshake()/serve() once a real interval is known.
        ssl.soTimeout = 30_000
        ssl.startHandshake()
        socket = ssl

        if (cfg.pinnedFingerprint.isEmpty() && cfg.allowTOFU && seenFingerprint != null) {
            cfg.pinnedFingerprint = seenFingerprint!!
        }

        handshake(ssl)
        try {
            serve(ssl)
        } finally {
            try { ssl.close() } catch (_: IOException) {}
            heartbeatThread?.interrupt()
            heartbeatThread = null
        }
    }

    /** Sets the socket read deadline to comfortably outlast the given
     * heartbeat interval (3 missed heartbeats before giving up) —
     * correction #6. Called whenever the negotiated interval changes,
     * from the Hello ack and from a later heartbeat.ack. */
    private fun applySocketDeadline(ssl: SSLSocket, intervalSec: Long) {
        if (intervalSec <= 0) return
        ssl.soTimeout = ((intervalSec * 3) * 1000).toInt().coerceAtLeast(5_000)
    }

    private fun handshake(ssl: SSLSocket) {
        val body = JSONObject()
        body.put("node_id", identity.nodeId)
        body.put("display_name", identity.displayName)
        body.put("pub_key", B64.encode(identity.publicKey.encoded))
        body.put("agent_version", "android-2.1.0-dev")
        body.put("os", "android")
        body.put("arch", System.getProperty("os.arch") ?: "unknown")
        body.put("simulated", false)

        val env = Envelope(PROTOCOL_VERSION, UUID.randomUUID().toString(), identity.nodeId, Types.HELLO,
            epochNanos(), UUID.randomUUID().toString(), body)
        env.sign(identity.privateKey) // always signed — same correction #1 (phase1.1) fix as the Go agent
        writeFrame(ssl.outputStream, env)

        val ack = readFrame(ssl.inputStream)
        val ok = ack.body.optBoolean("ok", false)
        if (!ok) {
            val reason = ack.body.optString("reason", "")
            if (identity.nodeId.isEmpty()) {
                onStateChange(ConnState.ENROLLING_PENDING, reason)
            }
            throw IOException("handshake refused: $reason")
        }
        if (identity.nodeId.isEmpty()) {
            identity.nodeId = ack.body.optString("node_id", "")
            identity.save()
        }
        val negotiatedSec = ack.body.optInt("heartbeat_interval_sec", 0)
        if (negotiatedSec > 0) {
            negotiatedIntervalSec = negotiatedSec.toLong()
            applySocketDeadline(ssl, negotiatedIntervalSec)
        }
        onStateChange(ConnState.CONNECTED, null)
    }

    @Volatile private var negotiatedIntervalSec: Long = 0

    private fun serve(ssl: SSLSocket) {
        var seq = 0L
        val writeLock = Object() // same single-writer discipline as the Go agent's writeMu

        reconcilePendingResults(ssl, writeLock)
        reportAppManagerStateOnConnect(ssl, writeLock)

        val hb = Thread {
            try {
                while (running && !ssl.isClosed) {
                    val intervalMs = if (negotiatedIntervalSec > 0) negotiatedIntervalSec * 1000 else cfg.heartbeatIntervalMs
                    Thread.sleep(intervalMs)
                    seq++
                    val sample = telemetry?.invoke()
                    val body = JSONObject()
                    body.put("seq", seq)
                    body.put("uptime_sec", 0)
                    body.put("cpu_pct", sample?.cpuPct ?: 0.0)
                    val rt = Runtime.getRuntime()
                    body.put("mem_used_mb", sample?.memUsedMb ?: ((rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)))
                    body.put("mem_total_mb", sample?.memTotalMb ?: (rt.maxMemory() / (1024 * 1024)))
                    body.put("disk_free_mb", sample?.diskFreeMb ?: 0)
                    val env = Envelope(PROTOCOL_VERSION, UUID.randomUUID().toString(), identity.nodeId,
                        Types.HEARTBEAT, epochNanos(), UUID.randomUUID().toString(), body)
                    env.sign(identity.privateKey)
                    synchronized(writeLock) { writeFrame(ssl.outputStream, env) }
                }
            } catch (_: InterruptedException) {
                // stop()/reconnect asked us to exit; not an error
            } catch (_: Exception) {
                try { ssl.close() } catch (_: IOException) {}
            }
        }
        hb.isDaemon = true
        heartbeatThread = hb
        hb.start()

        while (running) {
            val env = readFrame(ssl.inputStream) // blocks; throws and exits the loop on disconnect
            when (env.type) {
                Types.JOB_SUBMIT -> handleJobSubmit(ssl, writeLock, env)
                Types.JOB_CANCEL -> {
                    val jobId = env.body.optString("job_id", "")
                    if (jobId.isNotEmpty()) supervisor.stop(jobId)
                }
                Types.HEARTBEAT_ACK -> {
                    val negotiated = env.body.optInt("heartbeat_interval_sec", 0)
                    if (negotiated > 0) {
                        negotiatedIntervalSec = negotiated.toLong()
                        applySocketDeadline(ssl, negotiatedIntervalSec)
                    }
                }
                Types.JOB_RESULT_ACK -> {
                    // Only now — the controller's own confirmation that
                    // it durably committed this result, not merely that
                    // our socket write succeeded — is it safe to drop
                    // the durable local copy (correction #1).
                    val jobId = env.body.optString("job_id", "")
                    if (jobId.isNotEmpty()) pendingResults?.remove(jobId)
                }
                Types.APP_OP_REQUEST -> handleAppOpRequest(ssl, writeLock, env)
                Types.APP_OP_ACK -> {
                    val opId = env.body.optString("op_id", "")
                    if (opId.isNotEmpty()) appOpPending?.remove(opId)
                }
                Types.APP_LOG_REQUEST -> handleAppLogRequest(ssl, writeLock, env)
                else -> { /* unknown/unhandled types are ignored, same forward-compatibility rule as the Go side */ }
            }
        }
    }

    /** Resends any job.result the controller never acknowledged,
     * right after a (re)connection is established — correction #5.
     * These can have accumulated from a job that finished while
     * disconnected, or whose send attempt failed mid-flight, or one
     * whose job.result.ack never arrived (correction #1) even though
     * the write itself succeeded. Removal happens only when the
     * ack actually arrives (see the JOB_RESULT_ACK case in [serve]),
     * never here on a merely-successful write. */
    private fun reconcilePendingResults(ssl: SSLSocket, writeLock: Any) {
        val backlog = pendingResults?.loadAll() ?: return
        for (r in backlog) {
            val body = JSONObject()
                .put("job_id", r.jobId).put("outcome", r.outcome)
                .put("output", r.output).put("exit_code", r.exitCode).put("duration_ms", r.durationMs)
            sendSigned(ssl, writeLock, Types.JOB_RESULT, body)
        }
    }

    /** Sent once per (re)connection: what runtimes are usable right
     * now, and the full current application inventory — so the
     * controller's own records self-heal after any disconnect
     * without a separate reconcile message type (phase2.3 §8.3). Any
     * app-op results still awaiting their ack are resent here too,
     * exactly like [reconcilePendingResults] does for jobs. */
    private fun reportAppManagerStateOnConnect(ssl: SSLSocket, writeLock: Any) {
        val am = appManager ?: return
        val runtimesBody = JSONObject().put("runtimes", org.json.JSONArray(am.availableRuntimes().map { it.name.lowercase() }))
        sendSigned(ssl, writeLock, Types.RUNTIME_CAPABILITY, runtimesBody)

        val apps = org.json.JSONArray()
        for (status in am.listApps()) {
            apps.put(appStatusToJson(status))
        }
        sendSigned(ssl, writeLock, Types.APP_INVENTORY, JSONObject().put("apps", apps))

        for (r in appOpPending?.loadAll() ?: emptyList()) {
            val body = JSONObject().put("op_id", r.opId).put("app_id", r.appId).put("op", r.op)
                .put("outcome", r.outcome).put("reason", r.reason)
            sendSigned(ssl, writeLock, Types.APP_OP_RESULT, body)
        }
    }

    private fun appStatusToJson(status: AppManager.AppStatus): JSONObject {
        val o = JSONObject()
        o.put("app_id", status.record.id)
        o.put("runtime", status.record.runtime.name.lowercase())
        o.put("version", status.record.version)
        o.put("desired_running", status.record.desiredRunning)
        o.put("observed_state", status.observedState.name)
        status.pid?.let { o.put("pid", it) }
        status.lastExitCode?.let { o.put("last_exit_code", it) }
        status.record.pendingOperation?.let { o.put("pending_operation", it) }
        return o
    }

    /** Executes a controller-requested start/stop/restart/remove
     * against the local [AppManager] — never a free-form command, a
     * closed four-value enum exactly matching protocol.AppOp on the
     * Go side (phase2.3 §8.3: "never introduce a general unrestricted
     * remote shell"). The result is recorded durably BEFORE the send
     * is attempted and only removed once the matching app.op.ack
     * arrives — the exact same correction #1 pattern job.result uses. */
    private fun handleAppOpRequest(ssl: SSLSocket, writeLock: Any, env: Envelope) {
        val am = appManager ?: return
        val opId = env.body.optString("op_id", "")
        val appId = env.body.optString("app_id", "")
        val op = env.body.optString("op", "")
        val confirmed = env.body.optBoolean("confirmed", false)
        if (opId.isEmpty() || appId.isEmpty()) return

        // Durable dedup (independent review finding): a RETRIED
        // app.op.request — the controller resending after a missed
        // ack, a stray replay, a reconnect racing a slow response —
        // must never execute start/stop/restart/remove a second
        // time. Look up the stored outcome and just resend it,
        // exactly like handleJobSubmit already does for jobs.
        completedAppOps?.lookup(opId)?.let { done ->
            appOpPending?.add(AppOpPendingStore.Record(opId, done.appId, done.op, done.outcome, done.reason))
            val body = JSONObject().put("op_id", opId).put("app_id", done.appId).put("op", done.op)
                .put("outcome", done.outcome).put("reason", done.reason)
            sendSigned(ssl, writeLock, Types.APP_OP_RESULT, body)
            return
        }

        val result = when (op) {
            "start" -> am.start(appId)
            "stop" -> am.stop(appId)
            "restart" -> am.restart(appId)
            "remove" -> am.remove(appId, confirmed)
            "deploy" -> {
                val approved = approvedArtifacts
                val sha256 = env.body.optString("artifact_sha256", "")
                when {
                    approved == null -> AppManager.Result.Rejected("this device has no approved-artifacts store configured")
                    sha256.isEmpty() -> AppManager.Result.Rejected("deploy requires artifact_sha256")
                    else -> am.deployApproved(appId, sha256, approved)
                }
            }
            else -> AppManager.Result.Rejected("unknown operation '$op'")
        }
        val outcome: String
        val reason: String
        when (result) {
            is AppManager.Result.Ok -> { outcome = "succeeded"; reason = "" }
            is AppManager.Result.Rejected -> { outcome = "failed"; reason = result.reason }
        }
        completedAppOps?.record(CompletedAppOpLedger.Record(opId, appId, op, outcome, reason))
        appOpPending?.add(AppOpPendingStore.Record(opId, appId, op, outcome, reason))
        val body = JSONObject().put("op_id", opId).put("app_id", appId).put("op", op)
            .put("outcome", outcome).put("reason", reason)
        // Not removed from appOpPending here even on a successful
        // write: only a real app.op.ack does that — see APP_OP_ACK
        // in [serve].
        sendSigned(ssl, writeLock, Types.APP_OP_RESULT, body)
    }

    /** Answers a bounded log request directly from AppManager's own
     * in-memory, already-bounded log — fire-and-forget, no ack
     * machinery (phase2.3 §8.3's AppLogChunk is read-only convenience
     * data, not a durable operation). */
    private fun handleAppLogRequest(ssl: SSLSocket, writeLock: Any, env: Envelope) {
        val am = appManager ?: return
        val appId = env.body.optString("app_id", "")
        val stream = env.body.optString("stream", "stdout")
        val maxLines = env.body.optInt("max_lines", 200)
        if (appId.isEmpty()) return
        val lines = am.logLines(appId, stream, maxLines)
        val body = JSONObject().put("app_id", appId).put("stream", stream).put("lines", org.json.JSONArray(lines))
        sendSigned(ssl, writeLock, Types.APP_LOG_CHUNK, body)
    }

    /**
     * Dispatches job.submit into [WorkloadSupervisor] (this was the
     * one unfinished piece called out explicitly in the v2/native-
     * hosting milestone 1 commit). A job runs as an ordinary,
     * one-shot workload whose [WorkloadSpec.onJobDone] callback
     * reports job.result back to the controller — reusing the same
     * supervised-thread machinery operator-registered workloads use,
     * not a separate code path. The job's timeout_sec (correction #7)
     * is handed straight to the supervisor, which enforces it
     * independently of whatever enforcement the controller is also
     * doing on its own side.
     */
    private fun handleJobSubmit(ssl: SSLSocket, writeLock: Any, env: Envelope) {
        val jobId = env.body.optString("job_id", "")
        val kind = env.body.optString("kind", "")
        val arg = env.body.optString("arg", "")
        val timeoutSec = env.body.optInt("timeout_sec", 0)
        if (jobId.isEmpty()) return

        // Duplicate-delivery protection (correction #2): a job id this
        // node already finished must never execute again, whatever
        // triggered the resend — a controller retry after a missed
        // ack, a stray replay, anything. Resend the stored real result
        // instead of running it a second time.
        completedJobs?.lookup(jobId)?.let { done ->
            pendingResults?.add(PendingResultStore.Record(jobId, done.outcome, done.output, done.exitCode, done.durationMs))
            val result = JSONObject().put("job_id", jobId).put("outcome", done.outcome)
                .put("output", done.output).put("exit_code", done.exitCode).put("duration_ms", done.durationMs)
            sendSigned(ssl, writeLock, Types.JOB_RESULT, result)
            return
        }

        sendSigned(ssl, writeLock, Types.JOB_STATUS, JSONObject().put("job_id", jobId).put("state", "running"))

        val start = System.nanoTime()
        supervisor.register(WorkloadSpec(id = jobId, kind = kind, arg = arg, timeoutSec = timeoutSec, onJobDone = { outcome, output, exitCode ->
            val durationMs = (System.nanoTime() - start) / 1_000_000
            completedJobs?.record(CompletedJobLedger.Record(jobId, outcome, output, exitCode, durationMs))
            pendingResults?.add(PendingResultStore.Record(jobId, outcome, output, exitCode, durationMs))
            val result = JSONObject()
                .put("job_id", jobId)
                .put("outcome", outcome)
                .put("output", output)
                .put("exit_code", exitCode)
                .put("duration_ms", durationMs)
            // Not removed from pendingResults here even on a
            // successful write: only a real job.result.ack does that
            // (correction #1) — see the JOB_RESULT_ACK case in [serve].
            sendSigned(ssl, writeLock, Types.JOB_RESULT, result)
        }))
        supervisor.start(jobId)
    }

    /** Returns true if the frame was actually written. A failed send
     * leaves the caller's durable record in place (correction #5) so
     * [reconcilePendingResults] retries it on the next connection. */
    private fun sendSigned(ssl: SSLSocket, writeLock: Any, type: String, body: JSONObject): Boolean {
        val env = Envelope(PROTOCOL_VERSION, UUID.randomUUID().toString(), identity.nodeId, type,
            epochNanos(), UUID.randomUUID().toString(), body)
        env.sign(identity.privateKey)
        return try {
            synchronized(writeLock) { writeFrame(ssl.outputStream, env) }
            true
        } catch (_: IOException) {
            // connection already gone; the outer reconnect loop will notice and retry
            false
        }
    }

    companion object {
        /**
         * Reads the controller's certificate fingerprint without
         * establishing any trust and without sending a Hello — pure
         * TLS handshake, immediately closed. For the Hub tab's "show
         * me the fingerprint to confirm" step: an operator reviews it
         * out of band (matching it against endehubd's own startup
         * log line) before it is ever saved as trusted. This is the
         * explicit alternative to silent TOFU (correction #2).
         */
        fun probeFingerprint(host: String, port: Int, timeoutMs: Int = 10_000): String {
            var fp = ""
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val cert = chain?.firstOrNull() ?: return
                    val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                    fp = digest.joinToString("") { "%02x".format(it) }
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            }
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf(tm), SecureRandom())
            Socket().use { raw ->
                raw.connect(InetSocketAddress(host, port), timeoutMs)
                (ctx.socketFactory.createSocket(raw, host, port, false) as SSLSocket).use { ssl ->
                    ssl.soTimeout = timeoutMs
                    ssl.startHandshake()
                }
            }
            return fp
        }
    }
}
