package com.eandab0t.eanhost.net

import com.eandab0t.eanhost.workload.WorkloadSupervisor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * A simple six-node mixed Go/Kotlin simulated Eanhost network
 * (phase2.1 review Part2 item 12): one real compiled endehubd
 * controller, four real compiled ende-agent Go processes (SIM-03,
 * SIM-04, SIM-05, SIM-06 profiles), and two real EanHubClient Kotlin
 * instances running on the JVM (SIM-01, SIM-02 — Android profiles,
 * using real Kotlin code rather than a fifth/sixth Go agent
 * pretending to be a phone, per the brief's stated preference).
 *
 * All six enroll, get approved through the real HTTP API exactly as
 * an operator would, and are asserted Connected:true. This is a
 * smaller, always-run companion to scripts/sim-network.sh in EAN-Hub
 * (the "one command starts the whole isolated environment" deliverable);
 * this test is the automated, CI-checkable version of the same idea,
 * kept to a handful of seconds instead of running indefinitely.
 *
 * Same opt-in/opt-out-of-skip rule as InteropTest (correction #10).
 */
class SixNodeSimTest {
    @Test
    fun sixMixedNodesAllConnect() {
        val repoDir = GoProcessHarness.repoDir()
        GoProcessHarness.assumeOrRequire(repoDir, "EAN-Hub repo/Go toolchain")
        val controllerBin = GoProcessHarness.build(repoDir!!, "endehubd")
        val agentBin = GoProcessHarness.build(repoDir, "ende-agent")
        GoProcessHarness.assumeOrRequire(controllerBin, "a compiled endehubd binary")
        GoProcessHarness.assumeOrRequire(agentBin, "a compiled ende-agent binary")

        val agentPort = 19800 + (System.nanoTime() % 100).toInt()
        val httpPort = agentPort + 1000
        val runDir = File.createTempFile("sim-network", "").also { it.delete(); it.mkdirs() }
        val procs = mutableListOf<Process>()
        try {
            procs += ProcessBuilder(
                controllerBin!!.absolutePath,
                "-data-dir", "$runDir/controller",
                "-agent-addr", "127.0.0.1:$agentPort",
                "-http-addr", "127.0.0.1:$httpPort",
                "-heartbeat-interval", "2s",
            ).redirectErrorStream(true).start()
            Thread.sleep(1500)

            val base = "http://127.0.0.1:$httpPort"
            TestHttp.post(base, "/api/setup", """{"username":"sim","password":"sim-network-pw-1"}""")
            val token = JSONObject(TestHttp.post(base, "/api/login", """{"username":"sim","password":"sim-network-pw-1"}""")).getString("token")
            val fingerprint = EanHubClient.probeFingerprint("127.0.0.1", agentPort)

            // SIM-03..06: real Go agents, each honestly labeled with
            // the hardware profile it stands in for (none of this is
            // measured — it's the operator-chosen display name only).
            val goProfiles = listOf(
                "SIM-03-xeon-x58-debian-24gb" to "SIM-03",
                "SIM-04-android-tablet-2gb-stand-in" to "SIM-04",
                "SIM-05-arm64-mobile-4gb-stand-in" to "SIM-05",
                "SIM-06-modern-debian-48gb" to "SIM-06",
            )
            for ((displayName, _) in goProfiles) {
                val dir = File(runDir, displayName).also { it.mkdirs() }
                procs += ProcessBuilder(
                    agentBin!!.absolutePath,
                    "-controller", "127.0.0.1:$agentPort",
                    "-controller-fingerprint", fingerprint,
                    "-data-dir", dir.absolutePath,
                    "-display-name", displayName,
                    "-heartbeat-interval", "2s",
                ).redirectErrorStream(true).start()
            }

            // SIM-01/SIM-02: real Kotlin EanHubClient instances on the
            // JVM — the brief's preferred stand-in for Android
            // simulation over a fifth/sixth Go process.
            val kotlinClients = listOf("SIM-01-arm32-tablet-600mb", "SIM-02-lowend-phone-1gb").map { displayName ->
                val identity = TestAgentIdentity(displayName)
                val supervisor = WorkloadSupervisor()
                val cfg = ClientConfig("127.0.0.1", agentPort, fingerprint, heartbeatIntervalMs = 2000)
                val client = EanHubClient(cfg, identity, supervisor) { _, _ -> }
                val thread = Thread { client.run() }.also { it.isDaemon = true; it.start() }
                Triple(displayName, client, thread)
            }

            // Approve every pending enrollment (all 6: 4 Go + 2 Kotlin)
            // through the real operator API.
            val approvedNodeIds = mutableListOf<String>()
            for (i in 0 until 60) {
                val pending = JSONArray(TestHttp.get(base, "/api/pending", token))
                for (j in 0 until pending.length()) {
                    val p = pending.getJSONObject(j)
                    val tok = p.getString("Token")
                    val displayName = p.optString("DisplayName", "node")
                    val nodeId = "SIM-NET-${displayName.take(20).replace(Regex("[^A-Za-z0-9]"), "-")}-$j-$i"
                    TestHttp.post(base, "/api/pending/$tok/approve", """{"NodeID":"$nodeId"}""", token)
                    approvedNodeIds += nodeId
                }
                if (approvedNodeIds.size >= 6) break
                Thread.sleep(300)
            }
            assertTrue("expected all 6 simulated nodes to request enrollment, saw ${approvedNodeIds.size}", approvedNodeIds.size >= 6)

            var allConnected = false
            for (i in 0 until 40) {
                val nodes = JSONArray(TestHttp.get(base, "/api/nodes", token))
                val connectedCount = (0 until nodes.length()).count { nodes.getJSONObject(it).optBoolean("Connected") }
                if (connectedCount >= 6) { allConnected = true; break }
                Thread.sleep(300)
            }
            assertTrue("not all 6 simulated nodes (4 Go + 2 Kotlin) reached Connected:true", allConnected)

            kotlinClients.forEach { (_, client, thread) -> client.stop(); thread.join(2000) }
        } finally {
            procs.forEach { it.destroy() }
            procs.forEach { it.waitFor(5, TimeUnit.SECONDS) }
            runDir.deleteRecursively()
        }
    }
}
