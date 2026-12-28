package com.eandab0t.eanhost.runtime.provider

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Phase2.2 Stage6: a sanitized compatibility fixture modeled on the
 * ACTUAL EanXP repository's real structure (audited directly from
 * the local EanXP checkout's requirements.txt and main.py, not guessed):
 *
 *   - Python 3.10+ (main.py uses `X | None` union syntax).
 *   - Dependencies: discord.py, aiosqlite, python-dotenv, flask,
 *     aiohttp (see requirements.txt). This fixture deliberately
 *     drops discord.py/aiohttp and uses the stdlib sqlite3 + http
 *     server instead of aiosqlite/flask, so the test needs no network
 *     access to PyPI and makes no Discord connection whatsoever —
 *     "test the installation and supervision of the sanitized
 *     fixture" never requires actually talking to Discord's API, and
 *     the task explicitly forbids connecting a real bot with real
 *     credentials. What IS preserved, honestly, is the real
 *     structural shape: an .env-style DISCORD_TOKEN read (but never
 *     used to connect anything), a sqlite database file created next
 *     to the script (mirroring EanXP's own exp_data.db next to
 *     main.py, not the CWD), a keep-alive HTTP endpoint on a PORT env
 *     var, and E_XP_DEBUG-style env-gated logging.
 *   - Entry point: main.py.
 *   - No external database server requirement (sqlite file only).
 *   - Persistent storage requirement: one file next to the script.
 *   - Network requirement: one inbound HTTP port (keep-alive/health),
 *     outbound Discord Gateway in the real app (never exercised here).
 *
 * This is a stand-in for structure/compatibility testing, clearly
 * labeled as such — not the real EanXP application, and no production
 * secret or real Discord credential is read, sent, or referenced
 * anywhere in this file.
 */
class EanXpCompatibilityFixtureTest {

    private val fixtureMainPy = """
        import os, sqlite3, http.server, threading, sys, time

        # Sanitized stand-in for EanXP's real pattern (main.py): the DB
        # lives next to this script, not the CWD.
        ROOT = os.path.dirname(os.path.abspath(__file__))
        DB_PATH = os.path.join(ROOT, "exp_data.db")

        DEBUG = os.getenv("E_XP_DEBUG", "").lower() in ("1", "true", "yes")
        TOKEN = os.getenv("DISCORD_TOKEN")  # read, exactly like the real app — never connected to anything here
        PORT = int(os.getenv("PORT", "8080"))

        conn = sqlite3.connect(DB_PATH)
        conn.execute("CREATE TABLE IF NOT EXISTS xp (user_id TEXT PRIMARY KEY, xp INTEGER)")
        conn.commit()

        class Health(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(b'{"status": "ok", "token_present": ' + (b'true' if TOKEN else b'false') + b'}')
            def log_message(self, *args):
                pass  # keep stdout clean for the test's own log assertions

        server = http.server.HTTPServer(("127.0.0.1", PORT), Health)
        print(f"EANXP-FIXTURE: ready on port {PORT}, debug={DEBUG}, db={DB_PATH}")
        sys.stdout.flush()
        threading.Thread(target=server.serve_forever, daemon=True).start()
        time.sleep(float(sys.argv[1]) if len(sys.argv) > 1 else 3600)
    """.trimIndent()

    @Test
    fun sanitizedFixtureInstallsAndRunsAsARealSupervisedSubprocess() {
        val python = LocalSubprocessProvider.python()
        assumeTrue("python3 not on PATH in this environment; skipping", python != null)
        val dir = File.createTempFile("eanxp-fixture", "").also { it.delete(); it.mkdirs() }
        val port = 18200 + (System.nanoTime() % 300).toInt()
        try {
            File(dir, "main.py").writeText(fixtureMainPy)
            val manifest = AppManifest(
                id = "eanxp-fixture", runtime = AppRuntime.PYTHON, workingDir = dir, entryPoint = "main.py",
                args = listOf("30"),
                env = mapOf("PORT" to port.toString(), "E_XP_DEBUG" to "1"), // no DISCORD_TOKEN: absence must be handled, not crash
            )
            assertTrue(python!!.checkCompatibility(manifest).isEmpty())
            val app = ManagedApp(manifest)
            python.start(app)

            val startDeadline = System.currentTimeMillis() + 5000
            while (app.stdout.snapshot().none { it.contains("EANXP-FIXTURE: ready") } && System.currentTimeMillis() < startDeadline) {
                Thread.sleep(100)
            }
            assertTrue("the real subprocess must have logged its own readiness line",
                app.stdout.snapshot().any { it.contains("EANXP-FIXTURE: ready on port $port") })
            assertEquals(ProcessState.RUNNING, app.state)

            // Real HTTP call against the real subprocess's real socket —
            // not a simulated status indicator.
            val conn = URL("http://127.0.0.1:$port/").openConnection() as HttpURLConnection
            conn.connectTimeout = 3000
            val body = conn.inputStream.bufferedReader().readText()
            val json = JSONObject(body)
            assertEquals("ok", json.getString("status"))
            assertEquals("no DISCORD_TOKEN was set, and the real app's own pattern (read, don't require) must not crash without it",
                false, json.getBoolean("token_present"))

            assertTrue(File(dir, "exp_data.db").exists()) // the sqlite file was really created by the real process

            python.stop(app)
            assertEquals(ProcessState.STOPPED, app.state)
            assertTrue(!python.isChildProcessAlive("eanxp-fixture"))
        } finally {
            dir.deleteRecursively()
        }
    }

    /** Stage6's explicit second half: a small Node.js test application,
     * to demonstrate the runtime architecture isn't Python-specific —
     * a real running subprocess, not a status indicator, same as the
     * Python fixture above. */
    @Test
    fun smallNodeAppProvesTheArchitectureIsNotPythonSpecific() {
        val node = LocalSubprocessProvider.node()
        assumeTrue("node not on PATH in this environment; skipping", node != null)
        val dir = File.createTempFile("node-fixture", "").also { it.delete(); it.mkdirs() }
        try {
            File(dir, "index.js").writeText(
                """
                console.log('NODE-FIXTURE: ready, env check = ' + (process.env.EANHOST_NODE_TEST || 'missing'));
                setInterval(() => {}, 1000);
                """.trimIndent()
            )
            val manifest = AppManifest(
                id = "node-fixture", runtime = AppRuntime.NODE, workingDir = dir, entryPoint = "index.js",
                env = mapOf("EANHOST_NODE_TEST" to "present"),
            )
            val app = ManagedApp(manifest)
            node!!.start(app)
            val deadline = System.currentTimeMillis() + 5000
            while (app.stdout.snapshot().none { it.contains("NODE-FIXTURE: ready") } && System.currentTimeMillis() < deadline) {
                Thread.sleep(100)
            }
            assertTrue(app.stdout.snapshot().any { it.contains("NODE-FIXTURE: ready, env check = present") })
            assertTrue("the real OS process must actually be alive", node.isChildProcessAlive("node-fixture"))
            node.stop(app)
            assertTrue(!node.isChildProcessAlive("node-fixture"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
