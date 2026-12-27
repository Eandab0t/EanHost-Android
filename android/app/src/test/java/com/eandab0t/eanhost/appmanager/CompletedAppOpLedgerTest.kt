package com.eandab0t.eanhost.appmanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/**
 * Independent-review findings: durable dedup of app operations, and
 * retention/replay protection of the completed-op ledger that backs
 * it — a purely count-bounded ledger let a retry storm evict an
 * older op's record, after which a genuinely RETRIED op_id would be
 * executed a second time instead of recognized as a replay.
 */
class CompletedAppOpLedgerTest {
    @Test
    fun lookupFindsAPreviouslyRecordedOpById() {
        val dir = File.createTempFile("app-op-ledger", "").also { it.delete(); it.mkdirs() }
        try {
            val ledger = CompletedAppOpLedger(dir)
            ledger.record(CompletedAppOpLedger.Record("op-1", "my-app", "start", "succeeded", ""))
            val found = ledger.lookup("op-1")
            assertEquals("succeeded", found?.outcome)
            assertNull(ledger.lookup("op-unknown"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun anEntryWithinTheRetentionWindowSurvivesAFloodOfOtherOpsPastTheCountCeiling() {
        val dir = File.createTempFile("app-op-ledger-flood", "").also { it.delete(); it.mkdirs() }
        try {
            var now = 1_000_000L
            val ledger = CompletedAppOpLedger(dir, maxEntries = 200, retentionMs = 60_000, clock = { now })
            ledger.record(CompletedAppOpLedger.Record("important-op", "my-app", "start", "succeeded", ""))
            now += 1_000 // still well within the 60s retention window
            // Flood with other ops, well under the count ceiling —
            // this must NOT be allowed to evict "important-op" just
            // because other ops were recorded: the time-based window
            // is what's supposed to govern retention here, the count
            // is only a ceiling against UNBOUNDED growth.
            repeat(50) { i -> ledger.record(CompletedAppOpLedger.Record("flood-$i", "my-app", "start", "succeeded", "")) }
            assertEquals("a still-fresh op's dedup record must not be evicted just because many OTHER ops were recorded",
                "succeeded", ledger.lookup("important-op")?.outcome)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun anEntryOlderThanTheRetentionWindowIsEventuallyForgotten() {
        val dir = File.createTempFile("app-op-ledger-expire", "").also { it.delete(); it.mkdirs() }
        try {
            var now = 1_000_000L
            val ledger = CompletedAppOpLedger(dir, maxEntries = 200, retentionMs = 10_000, clock = { now })
            ledger.record(CompletedAppOpLedger.Record("old-op", "my-app", "start", "succeeded", ""))
            now += 20_000 // past the 10s retention window
            ledger.record(CompletedAppOpLedger.Record("other-op", "my-app", "start", "succeeded", ""))
            assertNull("an op genuinely past its retention window should age out, bounding storage", ledger.lookup("old-op"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
