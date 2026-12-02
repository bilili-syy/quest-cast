package com.questcast.app.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QrCodeEncoderTest {

    private fun assertFinderPattern(matrix: QrMatrix, topRow: Int, topCol: Int) {
        for (r in 0..6) {
            for (c in 0..6) {
                val expectedDark = r == 0 || r == 6 || c == 0 || c == 6 || (r in 2..4 && c in 2..4)
                assertEquals(
                    "Finder mismatch at (${topRow + r}, ${topCol + c})",
                    expectedDark,
                    matrix.isDark(topRow + r, topCol + c)
                )
            }
        }
    }

    @Test
    fun encodesShortAndTypicalLanUrlsWithValidFinderAndTimingPatterns() {
        val shortQr = QrCodeEncoder.encode("http://10.0.0.5:18765")
        assertEquals(2, shortQr.version)
        assertEquals(25, shortQr.size)
        assertEquals(25 * 25, shortQr.modules.size)
        assertFinderPattern(shortQr, 0, 0)
        assertFinderPattern(shortQr, 0, shortQr.size - 7)
        assertFinderPattern(shortQr, shortQr.size - 7, 0)
        // Dark module at (4*version + 9, 8) == (size - 8, 8)
        assertTrue(shortQr.isDark(shortQr.size - 8, 8))

        val lanUrl = "http://192.168.100.128:18765"
        val lanQr = QrCodeEncoder.encode(lanUrl)
        assertEquals(2, lanQr.version)
        assertEquals(25, lanQr.size)
        assertFinderPattern(lanQr, 0, 0)
        assertFinderPattern(lanQr, 0, lanQr.size - 7)
        assertFinderPattern(lanQr, lanQr.size - 7, 0)
        // Timing pattern along row 6 and col 6
        for (i in 8 until lanQr.size - 8) {
            assertEquals(i % 2 == 0, lanQr.isDark(6, i))
            assertEquals(i % 2 == 0, lanQr.isDark(i, 6))
        }
        // Separator around top-left finder must be white
        for (i in 0..7) {
            assertFalse(lanQr.isDark(7, i))
            assertFalse(lanQr.isDark(i, 7))
        }
    }

    @Test
    fun scalesAcrossVersionsForShortAndLongPayloads() {
        val v1 = QrCodeEncoder.encode("http://1.1.1.1")
        assertEquals(1, v1.version)
        assertEquals(21, v1.size)

        val v3 = QrCodeEncoder.encode("http://192.168.123.234:18765/?page=cast&control=1")
        assertEquals(3, v3.version)
        assertEquals(29, v3.size)
        assertFinderPattern(v3, 0, 0)
        assertFinderPattern(v3, 0, 22)
        assertFinderPattern(v3, 22, 0)

        val v4 = QrCodeEncoder.encode("http://192.168.123.234:18765/receiver?device=Quest3&session=verify-long-url")
        assertEquals(4, v4.version)
        assertEquals(33, v4.size)
        assertFinderPattern(v4, 0, 0)
        assertFinderPattern(v4, 0, 26)
        assertFinderPattern(v4, 26, 0)
    }
}
