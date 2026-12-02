package com.questcast.app.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppDiagnosticsLogTest {

    @Test
    fun ringBufferCapsAt500EntriesAndEvictsOldest() {
        val logger = AppDiagnosticsLog()
        for (i in 1..650) {
            logger.log("TestTag", "event-number-$i", timestampMs = 1_700_000_000_000L + i)
        }
        assertEquals(500, logger.entryCount())
        val entries = logger.getEntries()
        assertEquals(500, entries.size)
        assertTrue(entries.first().contains("event-number-151"))
        assertTrue(entries.last().contains("event-number-650"))
    }

    @Test
    fun redactsSessionTokensPinsAndHeaders() {
        val logger = AppDiagnosticsLog()
        logger.log("Auth", "Issued token qc_tok_0123456789abcdefABCDEF99 for client")
        logger.log("Pair", "User entered PIN 482910 on device")
        logger.log("Http", """Request X-Cast-Token: secret_hdr_val payload={"token":"abc123","pin":"654321"}""")
        logger.log("Net", "Listening on 192.168.1.42:18765")

        val snapshot = logger.exportSnapshot(
            appVersion = "1.0.0",
            versionCode = 100,
            deviceProfile = "Quest 3 (192.168.1.42)",
            buildCommit = "abc1234"
        )

        assertFalse(snapshot.contains("qc_tok_0123456789abcdefABCDEF99"))
        assertTrue(snapshot.contains("qc_tok_***REDACTED***"))

        assertFalse(snapshot.contains("482910"))
        assertFalse(snapshot.contains("654321"))
        assertTrue(snapshot.contains("******"))

        assertFalse(snapshot.contains("secret_hdr_val"))

        // Non-sensitive IP and 5-digit port remain intact
        assertTrue(snapshot.contains("192.168.1.42:18765"))
        assertTrue(snapshot.contains("App Version: 1.0.0 (100) (abc1234)"))
    }
}
