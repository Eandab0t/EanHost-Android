package com.eandab0t.eanhost.runtime.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase2.2 Stage3: proves the simulated fallback never claims real
 * execution — every result it returns is marked simulated, and
 * unauthorized/not-installed states are reported honestly, not
 * glossed over as success. */
class SimulatedTermuxBridgeTest {

    @Test
    fun unavailableBridgeReportsItselfHonestlyAndNeverClaimsSuccess() {
        val bridge = SimulatedTermuxBridge(termuxInstalled = false, authorized = false)
        assertTrue(!bridge.isAvailableAndAuthorized())
        val result = bridge.runDiagnostic("python3", listOf("--version"))
        assertEquals(-1, result.exitCode)
        assertTrue(result.simulated)
        assertTrue(result.stderr.contains("not installed or not authorized"))
    }

    @Test
    fun everyResultIsMarkedSimulatedEvenWhenAuthorized() {
        val bridge = SimulatedTermuxBridge(termuxInstalled = true, authorized = true)
        assertTrue(bridge.isAvailableAndAuthorized())
        val result = bridge.runDiagnostic("node", listOf("--version"))
        assertTrue("a simulated bridge must never return simulated=false — that would be an unsupported claim of real execution",
            result.simulated)
        assertTrue(result.stdout.contains("[SIMULATED]"))
    }
}
