package com.eandab0t.eanhost.terminal

import java.util.concurrent.TimeUnit

/**
 * Phase2.5's "Terminal" tab: a local administration console limited
 * to a fixed whitelist of safe, read-only diagnostic commands — NOT
 * unrestricted shell access, per the master spec's explicit
 * constraint ("Do not introduce unrestricted remote shell execution"
 * applies locally too: this app never execs an arbitrary string the
 * operator typed, only a command this whitelist names, with
 * structured argv it itself builds).
 *
 * Kept Android-free (no Context, no View) so it is fully unit-
 * testable in a plain JVM test, unlike the Fragment that uses it.
 */
object CommandExecutor {
    private const val MAX_OUTPUT_CHARS = 64 * 1024

    /** (label, argv) — argv is exactly what [ProcessBuilder] receives;
     * never a shell string built from operator input. Every command
     * here is read-only: nothing that writes, deletes, or starts a
     * background process. */
    val WHITELIST: List<Pair<String, List<String>>> = listOf(
        "uptime" to listOf("uptime"),
        "disk usage (df -h)" to listOf("df", "-h"),
        "process list (ps)" to listOf("ps", "-A"),
        "memory (free -m)" to listOf("free", "-m"),
        "python3 --version" to listOf("python3", "--version"),
        "node --version" to listOf("node", "--version"),
        "network interfaces (ip addr)" to listOf("ip", "addr"),
    )

    data class Result(val exitCode: Int, val output: String, val timedOut: Boolean)

    /** Runs the whitelisted command at [index]. A command whose binary
     * isn't present on this device fails cleanly (a real, honest
     * error) rather than claiming output it never produced. */
    fun run(index: Int, timeoutSec: Long = 10): Result {
        if (index !in WHITELIST.indices) return Result(-1, "unknown command", false)
        return runArgv(WHITELIST[index].second, timeoutSec)
    }

    internal fun runArgv(argv: List<String>, timeoutSec: Long): Result {
        val proc = try {
            ProcessBuilder(argv).redirectErrorStream(true).start()
        } catch (e: Exception) {
            return Result(-1, "failed to run ${argv.joinToString(" ")}: ${e.message}", false)
        }
        val output = StringBuilder()
        var truncated = false
        val reader = Thread {
            try {
                proc.inputStream.bufferedReader().use { input ->
                    val buffer = CharArray(4096)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        synchronized(output) {
                            val room = MAX_OUTPUT_CHARS - output.length
                            if (room > 0) output.append(buffer, 0, minOf(room, count))
                            if (count > room) truncated = true
                        }
                    }
                }
            } catch (_: Exception) { /* process was killed or its stream closed on timeout */ }
        }.apply { isDaemon = true; start() }
        val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            proc.waitFor(1, TimeUnit.SECONDS)
        }
        reader.join(1000)
        if (reader.isAlive) {
            proc.inputStream.close()
            reader.join(1000)
        }
        val captured = synchronized(output) {
            output.toString() + if (truncated) "\n(output truncated at 64 KiB)" else ""
        }
        if (!finished) return Result(-1, captured, timedOut = true)
        return Result(proc.exitValue(), captured, timedOut = false)
    }
}
