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
        val (_, argv) = WHITELIST[index]
        val proc = try {
            ProcessBuilder(argv).redirectErrorStream(true).start()
        } catch (e: Exception) {
            return Result(-1, "failed to run ${argv.joinToString(" ")}: ${e.message}", false)
        }
        val output = proc.inputStream.bufferedReader().use { it.readText() }
        val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            return Result(-1, output, timedOut = true)
        }
        return Result(proc.exitValue(), output, timedOut = false)
    }
}
