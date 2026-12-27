package com.eandab0t.eanhost.runtime.provider

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Low-level client for the companion Termux workload runner script's
 * local control channel (phase2.4; see
 * `app/src/main/assets/termux/workload_runner.py` for the protocol
 * and the server side this talks to). Connects fresh for every
 * request — this is a local, low-traffic control channel, not a
 * high-throughput RPC link, so a persistent connection isn't worth
 * the added failure modes (a half-open socket surviving a runner
 * restart, etc.).
 */
class TermuxRunnerClient(private val host: String = "127.0.0.1", private val port: Int) {
    private fun request(body: JSONObject): JSONObject {
        Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress(host, port), 5000)
            socket.soTimeout = 10000
            val out: OutputStream = socket.getOutputStream()
            out.write((body.toString() + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val line = reader.readLine() ?: throw java.io.IOException("runner closed the connection without a response")
            return JSONObject(line)
        }
    }

    fun ping(): Boolean = try {
        request(JSONObject().put("cmd", "ping")).optBoolean("ok", false)
    } catch (_: Exception) { false }

    fun start(appId: String, interpreter: String, entryPoint: String, args: List<String>, env: Map<String, String>, workingDir: String): StartResult {
        val req = JSONObject().put("cmd", "start").put("app_id", appId).put("interpreter", interpreter)
            .put("entry_point", entryPoint).put("args", JSONArray(args)).put("working_dir", workingDir)
        val envObj = JSONObject(); for ((k, v) in env) envObj.put(k, v)
        req.put("env", envObj)
        val resp = request(req)
        return if (resp.optBoolean("ok", false)) StartResult.Ok(resp.optLong("pid"))
        else StartResult.Failed(resp.optString("error", "unknown error"))
    }

    fun stop(appId: String): Boolean = request(JSONObject().put("cmd", "stop").put("app_id", appId)).optBoolean("ok", false)

    fun status(appId: String): StatusResult {
        val resp = request(JSONObject().put("cmd", "status").put("app_id", appId))
        val state = resp.optString("state", "not_found")
        val pid = if (resp.isNull("pid")) null else resp.optLong("pid")
        val exitCode = if (resp.isNull("exit_code")) null else resp.optInt("exit_code")
        return StatusResult(state, pid, exitCode)
    }

    fun logs(appId: String, stream: String, maxLines: Int): List<String> {
        val resp = request(JSONObject().put("cmd", "logs").put("app_id", appId).put("stream", stream).put("max_lines", maxLines))
        val arr = resp.optJSONArray("lines") ?: return emptyList()
        return (0 until arr.length()).map { arr.getString(it) }
    }

    sealed class StartResult {
        data class Ok(val pid: Long) : StartResult()
        data class Failed(val reason: String) : StartResult()
    }

    data class StatusResult(val state: String, val pid: Long?, val exitCode: Int?)

    companion object {
        /** Launches the runner script as a real local process for
         * development/testing on any platform with python3 — in
         * production this script runs INSIDE Termux instead,
         * started via one RUN_COMMAND invocation; this helper is
         * what this sandbox's own tests use to exercise the real
         * protocol end to end without a Termux install. Returns the
         * started process plus the port it actually bound (0 asks
         * for an ephemeral one). */
        fun launchForTesting(scriptFile: java.io.File, pythonInterpreter: String = "python3"): Pair<Process, Int> {
            val proc = ProcessBuilder(pythonInterpreter, scriptFile.absolutePath, "0")
                .redirectErrorStream(false).start()
            val reader = BufferedReader(InputStreamReader(proc.inputStream))
            val deadline = System.currentTimeMillis() + 5000
            var port = -1
            while (System.currentTimeMillis() < deadline) {
                if (!reader.ready()) { Thread.sleep(20); continue }
                val line = reader.readLine() ?: break
                if (line.startsWith("LISTENING ")) { port = line.removePrefix("LISTENING ").trim().toInt(); break }
            }
            if (port < 0) { proc.destroyForcibly(); throw java.io.IOException("runner never reported a listening port") }
            return proc to port
        }
    }
}
