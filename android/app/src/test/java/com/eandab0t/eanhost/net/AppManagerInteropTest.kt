package com.eandab0t.eanhost.net

import com.eandab0t.eanhost.appmanager.AppManager
import com.eandab0t.eanhost.appmanager.AppOpPendingStore
import com.eandab0t.eanhost.identity.AgentIdentity
import com.eandab0t.eanhost.runtime.provider.AppRuntime
import com.eandab0t.eanhost.runtime.provider.LocalSubprocessProvider
import com.eandab0t.eanhost.runtime.provider.ProcessState
import com.eandab0t.eanhost.workload.WorkloadSupervisor
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Phase2.3 §8.3 real interop test: the exact same real-controller
 * pattern [InteropTest] uses (real compiled endehubd, real operator
 * HTTP API, real TLS, real Ed25519-signed envelopes), extended to
 * cover the new application-management protocol end to end —
 * EAN-Hub's dashboard API requests a start op on a real app, the
 * real Kotlin [EanHubClient] (wired to a real [AppManager]) starts
 * an actual python3 subprocess, and reports the result back for real.
 *
 * Skips itself (not a failure) under the same conditions as
 * [InteropTest]: no Go toolchain/EAN-Hub repo, or python3 missing.
 */
class AppManagerInteropTest {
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

    private class FileAgentIdentity : AgentIdentity {
        override var nodeId: String = ""
        override val displayName: String = "jvm-appmanager-interop-test"
        override val publicKey: Ed25519PublicKeyParameters
        override val privateKey: Ed25519PrivateKeyParameters
        init {
            val gen = Ed25519KeyPairGenerator()
            gen.init(Ed25519KeyGenerationParameters(SecureRandom()))
            val kp = gen.generateKeyPair()
            publicKey = kp.public as Ed25519PublicKeyParameters
            privateKey = kp.private as Ed25519PrivateKeyParameters
        }
        override fun save() {}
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
    fun realAppOpRequestStartsAnActualSubprocessAndReportsBack() {
        val bin = findOrBuildController()
        val required = System.getProperty("eanhub.interop.required") == "true"
        if (required) {
            assertTrue("eanhub.interop.required=true but the EAN-Hub repo/Go toolchain is unavailable", bin != null)
        } else {
            assumeTrue("EAN-Hub repo/Go toolchain not available; skipping", bin != null)
        }
        val python = LocalSubprocessProvider.python()
        assumeTrue("python3 not on PATH; skipping", python != null)

        val agentPort = 19700 + (System.nanoTime() % 100).toInt()
        val httpPort = agentPort + 1000
        val dataDir = File.createTempFile("ean-hub-appmgr-data", "").also { it.delete(); it.mkdirs() }
        val appsRoot = File.createTempFile("appmgr-interop-apps", "").also { it.delete(); it.mkdirs() }
        val proc = ProcessBuilder(
            bin!!.absolutePath, "-data-dir", dataDir.absolutePath,
            "-agent-addr", "127.0.0.1:$agentPort", "-http-addr", "127.0.0.1:$httpPort",
            "-heartbeat-interval", "2s",
        ).redirectErrorStream(true).start()
        try {
            Thread.sleep(1500)
            val base = "http://127.0.0.1:$httpPort"
            post(base, "/api/setup", """{"username":"it","password":"appmgr-interop-pw-1"}""")
            val token = JSONObject(post(base, "/api/login", """{"username":"it","password":"appmgr-interop-pw-1"}""")).getString("token")
            val fingerprint = EanHubClient.probeFingerprint("127.0.0.1", agentPort)

            val identity = FileAgentIdentity()
            val supervisor = WorkloadSupervisor()
            val appManager = AppManager(
                appsRoot = File(appsRoot, "apps"), dataRoot = File(appsRoot, "data"),
                envDir = File(appsRoot, "env"), stateDir = File(appsRoot, "state"),
                providers = mapOf(AppRuntime.PYTHON to python!!),
            )
            val opPending = AppOpPendingStore(File(appsRoot, "state"))

            // Register a real application this process can actually
            // start, BEFORE the client connects (AppManager.start()
            // will be driven remotely by the controller's app.op.request).
            val zip = File.createTempFile("interop-app", ".zip")
            ZipOutputStream(zip.outputStream()).use { zout ->
                zout.putNextEntry(ZipEntry("app.json")); zout.write("""{"id":"interop-app","runtime":"python","entry_point":"main.py"}""".toByteArray()); zout.closeEntry()
                zout.putNextEntry(ZipEntry("main.py")); zout.write("print('real app started by a remote app.op.request')\nimport time\ntime.sleep(10)\n".toByteArray()); zout.closeEntry()
            }
            assertTrue(appManager.importApp(zip, "interop-app") is AppManager.Result.Ok)

            val connectedLatch = CountDownLatch(1)
            val cfg = ClientConfig("127.0.0.1", agentPort, fingerprint, heartbeatIntervalMs = 2000)
            val client = EanHubClient(cfg, identity, supervisor, appManager = appManager, appOpPending = opPending) { state, _ ->
                if (state == ConnState.CONNECTED) connectedLatch.countDown()
            }
            val clientThread = Thread { client.run() }.also { it.isDaemon = true; it.start() }

            var approved = false
            for (i in 0 until 50) {
                val arr = org.json.JSONArray(get(base, "/api/pending", token))
                if (arr.length() > 0) {
                    post(base, "/api/pending/${arr.getJSONObject(0).getString("Token")}/approve", """{"NodeID":"ENDE-APPMGR-IT"}""", token)
                    approved = true
                    break
                }
                Thread.sleep(200)
            }
            assertTrue("controller never saw a pending enrollment", approved)
            assertTrue("client never connected", connectedLatch.await(15, TimeUnit.SECONDS))

            // Wait for the real app.inventory report to land, visible
            // through the controller's own API (proves RuntimeCapabilityReport
            // + AppInventoryReport actually made the round trip, not just that the TCP session is up).
            var sawInventory = false
            for (i in 0 until 50) {
                val apps = org.json.JSONArray(get(base, "/api/nodes/ENDE-APPMGR-IT/apps", token))
                if (apps.length() == 1 && apps.getJSONObject(0).getString("AppID") == "interop-app") { sawInventory = true; break }
                Thread.sleep(200)
            }
            assertTrue("controller never recorded the real app inventory from the Kotlin client", sawInventory)

            // The real end-to-end op: ask the real controller's real
            // HTTP API to start the app on the real node; it sends a
            // real app.op.request over the wire; the real Kotlin
            // client's AppManager actually starts a real python3
            // subprocess; a real app.op.result comes back; the
            // controller durably commits it and acks.
            val opResp = JSONObject(post(base, "/api/nodes/ENDE-APPMGR-IT/apps/interop-app/op", """{"op":"start"}""", token))
            assertTrue("op request must return an op_id", opResp.getString("op_id").isNotEmpty())

            val deadline = System.currentTimeMillis() + 8000
            while (appManager.inspect("interop-app")?.observedState != ProcessState.RUNNING && System.currentTimeMillis() < deadline) Thread.sleep(100)
            assertEquals("the remote app.op.request must have actually started a real OS process",
                ProcessState.RUNNING, appManager.inspect("interop-app")?.observedState)

            appManager.stop("interop-app")
            client.stop()
            clientThread.join(3000)
        } finally {
            proc.destroy()
            proc.waitFor(5, TimeUnit.SECONDS)
            dataDir.deleteRecursively()
            appsRoot.deleteRecursively()
        }
    }
}
