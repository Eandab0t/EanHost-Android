package com.eandab0t.eanhost.runtime.provider

import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Phase2.4's "selectable provider" gap, closed: [selectProviders]
 * is tested against a REAL running workload_runner.py (the same
 * process [TermuxSupervisedProviderTest] already exercises), not a
 * fake/mocked "discover() always true" stub — so this proves the
 * selection logic actually reacts to real liveness, not merely that
 * it compiles against the right types.
 */
class ProviderSelectionTest {
    private fun runnerScript(): File? {
        for (candidate in listOf(
            "app/src/main/assets/termux/workload_runner.py",
            "src/main/assets/termux/workload_runner.py",
        )) {
            val f = File(candidate)
            if (f.isFile) return f
        }
        return null
    }

    @Test
    fun `a real reachable Termux runner is preferred over local providers`() {
        val script = runnerScript()
        assumeTrue("workload_runner.py not found; skipping", script != null)
        assumeTrue("no python3 on PATH; skipping", LocalSubprocessProvider.python() != null)
        val (proc, port) = TermuxRunnerClient.launchForTesting(script!!)
        try {
            val termux = TermuxSupervisedProvider(TermuxRunnerClient(port = port))
            val localPython = LocalSubprocessProvider.python()
            val localNode = LocalSubprocessProvider.node()
            val result = selectProviders(termux, localPython, localNode)
            assertSame("a reachable Termux runner must be selected for PYTHON", termux, result[AppRuntime.PYTHON])
            assertSame("a reachable Termux runner must be selected for NODE too", termux, result[AppRuntime.NODE])
        } finally {
            proc.destroyForcibly()
        }
    }

    @Test
    fun `an unreachable Termux runner falls back to real local providers, never fabricated`() {
        val localPython = LocalSubprocessProvider.python()
        val termux = TermuxSupervisedProvider(TermuxRunnerClient(port = 1)) // nothing listens on port 1
        val result = selectProviders(termux, localPython, null)
        assertSame("must fall back to the real local python provider", localPython, result[AppRuntime.PYTHON])
        assertNull("must never claim a NODE provider that doesn't exist", result[AppRuntime.NODE])
    }

    @Test
    fun `no Termux provider at all still yields real local providers only`() {
        val localPython = LocalSubprocessProvider.python()
        val result = selectProviders(null, localPython, null)
        assertSame(localPython, result[AppRuntime.PYTHON])
        assertNull(result[AppRuntime.NODE])
    }
}
