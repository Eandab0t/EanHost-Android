package com.eandab0t.eanhost.net

import com.eandab0t.eanhost.identity.AgentIdentity
import com.eandab0t.eanhost.workload.WorkloadSupervisor
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * Real Go<->Kotlin interoperability, as the phase2.1 review asked for:
 * a real compiled endehubd controller, this module's real
 * EanHubClient, real TLS, real operator enrollment approval over the
 * real HTTP API, a real signed heartbeat round trip, and a real
 * job.submit -> WorkloadSupervisor -> job.result round trip. No
 * mocked controller responses anywhere in this test.
 *
 * Requires a Go toolchain and the EAN-Hub repo checked out locally —
 * neither is available in every environment this module might be
 * built in (a plain Android contributor's machine has no reason to
 * have the Go repo), so by default this test skips itself (not a
 * failure) via Assume when EAN_HUB_REPO isn't set or doesn't resolve.
 *
 * Correction #10 (phase2.1 review Part2): a CI job whose entire
 * purpose is running this test must not get to report green by
 * silently skipping it — that would make "the interop job passed"
 * mean nothing. Setting the system property
 * eanhub.interop.required=true (the CI workflow does this) turns a
 * missing prerequisite into a hard test failure instead of a skip.
 */
class InteropTest {
    private fun findOrBuildController(): File? {
        val repoDir = System.getenv("EAN_HUB_REPO")?.takeIf { it.isNotBlank() }?.let(::File) ?: return null
        if (!repoDir.isDirectory) return null
        val bin = File.createTempFile("endehubd", "")
        bin.delete()
        val build = ProcessBuilder("go", "build", "-o", bin.absolutePath, "./cmd/endehubd")
            .directory(repoDir).inheritIO().start()
        if (!build.waitFor(120, TimeUnit.SECONDS) || build.exitValue() != 0) return null
        return bin.takeIf { it.canExecute() }
    }

    private class FileAgentIdentity(private val dir: File) : AgentIdentity {
        override var nodeId: String = ""
        override val displayName: String = "jvm-interop-test"
        override val publicKey: Ed25519PublicKeyParameters
        override val privateKey: Ed25519PrivateKeyParameters

        init {
            val gen = Ed25519KeyPairGenerator()
            gen.init(Ed25519KeyGenerationParameters(SecureRandom()))
            val kp = gen.generateKeyPair()
            publicKey = kp.public as Ed25519PublicKeyParameters
            privateKey = kp.private as Ed25519PrivateKeyParameters
        }

        override fun save() { /* kept in memory only; this identity lives one test run */ }
    }

    private fun post(base: String, path: String, body: String, token: String? = null): String {
        val conn = URL("$base$path").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        token?.let { conn.setRequestProperty("X-Token", it) }
        conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
        return readBody(conn)
    }

    private fun get(base: String, path: String, token: String): String {
        val conn = URL("$base$path").openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.setRequestProperty("X-Token", token)
        return readBody(conn)
    }

    private fun readBody(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        return stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }

    @Test
    fun realEnrollmentHeartbeatAndJobRoundTrip() {
        val bin = findOrBuildController()
        val required = System.getProperty("eanhub.interop.required") == "true"
        if (required) {
            org.junit.Assert.assertTrue(
                "eanhub.interop.required=true but the EAN-Hub repo/Go toolchain is unavailable — " +
                    "this CI job's prerequisites are broken, which must fail the job, not be skipped silently",
                bin != null)
        } else {
            assumeTrue("EAN-Hub repo/Go toolchain not available in this environment; skipping real interop test", bin != null)
        }

        val agentPort = 19600 + (System.nanoTime() % 100).toInt()
        val httpPort = agentPort + 1000
        val dataDir = File.createTempFile("ean-hub-data", "").also { it.delete(); it.mkdirs() }
        val proc = ProcessBuilder(
            bin!!.absolutePath,
            "-data-dir", dataDir.absolutePath,
            "-agent-addr", "127.0.0.1:$agentPort",
            "-http-addr", "127.0.0.1:$httpPort",
            "-heartbeat-interval", "2s",
        ).redirectErrorStream(true).start()
        try {
            Thread.sleep(1500) // let the controller bind its sockets

            val base = "http://127.0.0.1:$httpPort"
            post(base, "/api/setup", """{"username":"it","password":"interop-test-pw-1"}""")
            val loginResp = post(base, "/api/login", """{"username":"it","password":"interop-test-pw-1"}""")
            val token = JSONObject(loginResp).getString("token")

            val fingerprint = EanHubClient.probeFingerprint("127.0.0.1", agentPort)
            assertTrue("expected a 64-hex-char sha256 fingerprint, got '$fingerprint'", fingerprint.length == 64)

            val identity = FileAgentIdentity(dataDir)
            val supervisor = WorkloadSupervisor()
            val connectedLatch = CountDownLatch(1)
            val lastState = java.util.concurrent.atomic.AtomicReference(ConnState.DISCONNECTED)
            val cfg = ClientConfig("127.0.0.1", agentPort, fingerprint, heartbeatIntervalMs = 2000)
            val client = EanHubClient(cfg, identity, supervisor) { state, _ ->
                lastState.set(state)
                if (state == ConnState.CONNECTED) connectedLatch.countDown()
            }
            val clientThread = Thread { client.run() }.also { it.isDaemon = true; it.start() }

            // Wait for the real enrollment pending row, approve it
            // through the real API, exactly as an operator would.
            var approved = false
            for (i in 0 until 50) {
                val pendingResp = get(base, "/api/pending", token)
                val arr = org.json.JSONArray(pendingResp)
                if (arr.length() > 0) {
                    val tok = arr.getJSONObject(0).getString("Token")
                    post(base, "/api/pending/$tok/approve", """{"NodeID":"ENDE-JVM-INTEROP"}""", token)
                    approved = true
                    break
                }
                Thread.sleep(200)
            }
            assertTrue("controller never saw a pending enrollment from the real Kotlin client", approved)
            assertTrue("client never reached CONNECTED after approval (last state: ${lastState.get()})", connectedLatch.await(15, TimeUnit.SECONDS))

            // Real signed heartbeat round trip: wait for the node's
            // LastSeq to actually advance past 0 with a real,
            // non-placeholder LastMemUsedMB (proves the controller
            // accepted and stored a real, Ed25519-verified heartbeat
            // body — not merely that Connected:true flipped, which
            // only proves the TCP/TLS session is open).
            var sawRealHeartbeat = false
            for (i in 0 until 30) {
                val nodesResp = get(base, "/api/nodes", token)
                val nodes = org.json.JSONArray(nodesResp)
                for (j in 0 until nodes.length()) {
                    val node = nodes.getJSONObject(j)
                    if (node.optString("ID") == "ENDE-JVM-INTEROP" && node.optBoolean("Connected") &&
                        node.optLong("LastSeq") >= 1L && node.optLong("LastMemUsedMB") > 0L) {
                        sawRealHeartbeat = true
                        break
                    }
                }
                if (sawRealHeartbeat) break
                Thread.sleep(300)
            }
            assertTrue("controller never recorded a real heartbeat (LastSeq>=1, LastMemUsedMB>0) from the Kotlin client", sawRealHeartbeat)

            // Real job round trip: submit an echo job through the real
            // API, which the real controller sends over the wire as
            // job.submit; the Kotlin client dispatches it into
            // WorkloadSupervisor and reports job.result back for real.
            val submitResp = post(base, "/api/nodes/ENDE-JVM-INTEROP/jobs",
                """{"kind":"echo","arg":"hello from the JVM interop test","idempotency_key":"jvm-it-1"}""", token)
            val jobId = JSONObject(submitResp).getString("JobID")

            var done = false
            for (i in 0 until 50) {
                val jobsResp = get(base, "/api/jobs", token)
                val jobs = org.json.JSONArray(jobsResp)
                for (j in 0 until jobs.length()) {
                    val job = jobs.getJSONObject(j)
                    if (job.getString("JobID") == jobId && job.getString("State") == "done") {
                        assertEquals("succeeded", job.getString("Outcome"))
                        assertTrue(job.getString("Output").contains("hello from the JVM interop test"))
                        done = true
                        break
                    }
                }
                if (done) break
                Thread.sleep(200)
            }
            assertTrue("job never completed: controller->Kotlin client->WorkloadSupervisor->job.result round trip failed", done)

            client.stop()
            clientThread.join(3000)
        } finally {
            proc.destroy()
            proc.waitFor(5, TimeUnit.SECONDS)
            dataDir.deleteRecursively()
        }
    }
}
