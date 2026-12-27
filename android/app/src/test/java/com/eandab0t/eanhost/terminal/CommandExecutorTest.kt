package com.eandab0t.eanhost.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandExecutorTest {
    @Test
    fun everyWhitelistedCommandIsAStructuredArgvNeverAShellString() {
        for ((label, argv) in CommandExecutor.WHITELIST) {
            assertTrue("'$label' must be a non-empty argv list", argv.isNotEmpty())
            assertFalse("'$label' must never invoke a shell directly", argv[0] in setOf("sh", "bash", "/bin/sh", "/bin/bash"))
        }
    }

    @Test
    fun runningARealWhitelistedCommandReturnsItsRealOutput() {
        val index = CommandExecutor.WHITELIST.indexOfFirst { it.first == "uptime" }
        val result = CommandExecutor.run(index)
        assertFalse("uptime must not time out", result.timedOut)
        assertEquals(0, result.exitCode)
        assertTrue("uptime's real output must actually be captured", result.output.isNotBlank())
    }

    @Test
    fun anOutOfRangeIndexIsRejectedCleanly() {
        val result = CommandExecutor.run(999)
        assertEquals(-1, result.exitCode)
        assertFalse(result.timedOut)
    }
}
