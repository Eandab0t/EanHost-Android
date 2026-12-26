package com.eandab0t.eanhost.net

import com.eandab0t.eanhost.identity.NodeIdentity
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
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.math.min
import kotlin.random.Random

enum class ConnState { DISCONNECTED, CONNECTING, ENROLLING_PENDING, CONNECTED, ERROR }

data class ClientConfig(
    val controllerHost: String,
    val controllerPort: Int,
    var pinnedFingerprint: String, // sha256 hex, empty until learned (TOFU) — same model as the Go agent
    val heartbeatIntervalMs: Long = 15_000,
)

/**
 * Android counterpart to internal/agent/transport.go: dials the
 * controller (the app always initiates — no ADB, no inbound listener),
 * performs the same signed-Hello handshake, and keeps a heartbeat going
 * with bounded exponential backoff + jitter on reconnect. A predefined
 * test workload continues regardless of this connection's state; see
 * WorkloadSupervisor, which does not depend on EanHubClient at all.
 */
class EanHubClient(
    private val cfg: ClientConfig,
    private val identity: NodeIdentity,
    private val onStateChange: (ConnState, String?) -> Unit,
) {
    @Volatile private var running = false
    @Volatile private var socket: Socket? = null

    fun stop() {
        running = false
        try { socket?.close() } catch (_: IOException) {}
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
                onStateChange(ConnState.ERROR, e.message)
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
                if (pinned.isNotEmpty() && hex != pinned) {
                    throw IOException("controller certificate fingerprint mismatch: got $hex want $pinned")
                }
                // pinned == "" : first-ever connect, trust-on-first-use;
                // the caller must persist cfg.pinnedFingerprint = hex
                // after this succeeds, same as the Go agent's pin file —
                // see EanHostViewModel for where that persistence happens.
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

        if (cfg.pinnedFingerprint.isEmpty() && seenFingerprint != null) {
            cfg.pinnedFingerprint = seenFingerprint!!
        }

        handshake(ssl)
        serve(ssl)
    }

    private fun handshake(ssl: SSLSocket) {
        val body = JSONObject()
        body.put("node_id", identity.nodeId)
        body.put("display_name", identity.displayName)
        body.put("pub_key", com.eandab0t.eanhost.net.B64.encode(identity.publicKey.encoded))
        body.put("agent_version", "android-2.0.0-dev")
        body.put("os", "android")
        body.put("arch", System.getProperty("os.arch") ?: "unknown")
        body.put("simulated", false)

        val env = Envelope(PROTOCOL_VERSION, UUID.randomUUID().toString(), identity.nodeId, Types.HELLO,
            System.nanoTime(), UUID.randomUUID().toString(), body)
        env.sign(identity.privateKey) // always signed — same correction #1 fix as the Go agent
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
        onStateChange(ConnState.CONNECTED, null)
    }

    private fun serve(ssl: SSLSocket) {
        var seq = 0L
        val writeLock = Object() // same single-writer discipline as the Go agent's writeMu
        val heartbeatThread = Thread {
            try {
                while (running && !ssl.isClosed) {
                    Thread.sleep(cfg.heartbeatIntervalMs)
                    seq++
                    val hb = JSONObject()
                    hb.put("seq", seq)
                    hb.put("uptime_sec", 0)
                    hb.put("cpu_pct", 0.0)
                    hb.put("mem_used_mb", 0)
                    hb.put("mem_total_mb", 0)
                    hb.put("disk_free_mb", 0)
                    val env = Envelope(PROTOCOL_VERSION, UUID.randomUUID().toString(), identity.nodeId,
                        Types.HEARTBEAT, System.nanoTime(), UUID.randomUUID().toString(), hb)
                    env.sign(identity.privateKey)
                    synchronized(writeLock) { writeFrame(ssl.outputStream, env) }
                }
            } catch (_: Exception) {
                try { ssl.close() } catch (_: IOException) {}
            }
        }
        heartbeatThread.isDaemon = true
        heartbeatThread.start()

        while (running) {
            val env = readFrame(ssl.inputStream) // blocks; throws and exits the loop on disconnect
            // Phase "v2 native-hosting" milestone 1 does not yet dispatch
            // job.submit into WorkloadSupervisor — see docs/v2 compat
            // matrix "unfinished" section. Unknown/unhandled types are
            // ignored, same forward-compatibility rule as the Go side.
            if (env.type == Types.JOB_SUBMIT) {
                // acknowledged but not executed yet in this milestone
            }
        }
    }
}
