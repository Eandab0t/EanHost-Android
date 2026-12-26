package com.eandab0t.eanhost.net

import com.eandab0t.eanhost.identity.AgentIdentity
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
 */
class EanHubClient(
    private val cfg: ClientConfig,
    private val identity: AgentIdentity,
    private val supervisor: WorkloadSupervisor,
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
        ssl.soTimeout = 15_000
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
        if (negotiatedSec > 0) negotiatedIntervalSec = negotiatedSec.toLong()
        onStateChange(ConnState.CONNECTED, null)
    }

    @Volatile private var negotiatedIntervalSec: Long = 0

    private fun serve(ssl: SSLSocket) {
        var seq = 0L
        val writeLock = Object() // same single-writer discipline as the Go agent's writeMu
        val hb = Thread {
            try {
                while (running && !ssl.isClosed) {
                    val intervalMs = if (negotiatedIntervalSec > 0) negotiatedIntervalSec * 1000 else cfg.heartbeatIntervalMs
                    Thread.sleep(intervalMs)
                    seq++
                    val body = JSONObject()
                    body.put("seq", seq)
                    body.put("uptime_sec", 0)
                    body.put("cpu_pct", 0.0)
                    val rt = Runtime.getRuntime()
                    body.put("mem_used_mb", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024))
                    body.put("mem_total_mb", rt.maxMemory() / (1024 * 1024))
                    body.put("disk_free_mb", 0)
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
                    if (negotiated > 0) negotiatedIntervalSec = negotiated.toLong()
                }
                else -> { /* unknown/unhandled types are ignored, same forward-compatibility rule as the Go side */ }
            }
        }
    }

    /**
     * Dispatches job.submit into [WorkloadSupervisor] (this was the
     * one unfinished piece called out explicitly in the v2/native-
     * hosting milestone 1 commit). A job runs as an ordinary,
     * one-shot workload whose [WorkloadSpec.onJobDone] callback
     * reports job.result back to the controller — reusing the same
     * supervised-thread machinery operator-registered workloads use,
     * not a separate code path.
     */
    private fun handleJobSubmit(ssl: SSLSocket, writeLock: Any, env: Envelope) {
        val jobId = env.body.optString("job_id", "")
        val kind = env.body.optString("kind", "")
        val arg = env.body.optString("arg", "")
        if (jobId.isEmpty()) return

        sendSigned(ssl, writeLock, Types.JOB_STATUS, JSONObject().put("job_id", jobId).put("state", "running"))

        val start = System.nanoTime()
        supervisor.register(WorkloadSpec(id = jobId, kind = kind, arg = arg, onJobDone = { outcome, output, exitCode ->
            val durationMs = (System.nanoTime() - start) / 1_000_000
            val result = JSONObject()
                .put("job_id", jobId)
                .put("outcome", outcome)
                .put("output", output)
                .put("exit_code", exitCode)
                .put("duration_ms", durationMs)
            sendSigned(ssl, writeLock, Types.JOB_RESULT, result)
        }))
        supervisor.start(jobId)
    }

    private fun sendSigned(ssl: SSLSocket, writeLock: Any, type: String, body: JSONObject) {
        val env = Envelope(PROTOCOL_VERSION, UUID.randomUUID().toString(), identity.nodeId, type,
            epochNanos(), UUID.randomUUID().toString(), body)
        env.sign(identity.privateKey)
        try {
            synchronized(writeLock) { writeFrame(ssl.outputStream, env) }
        } catch (_: IOException) {
            // connection already gone; the outer reconnect loop will notice and retry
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
