package com.questcast.app.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class H264NalParserTest {

    @Test
    fun splits4ByteAnd3ByteAnnexBStartCodesIntoSeparateCsd0AndCsd1() {
        val sps4 = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E, 0x9A.toByte())
        val pps3 = byteArrayOf(0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val combined = sps4 + pps3

        val units = H264NalParser.parseAnnexB(combined)
        assertEquals(2, units.size)
        assertEquals(H264NalParser.NAL_TYPE_SPS, units[0].type)
        assertEquals(H264NalParser.NAL_TYPE_PPS, units[1].type)

        val (csd0, csd1) = H264NalParser.extractSpsPps(combined)
        assertNotNull(csd0)
        assertNotNull(csd1)
        assertArrayEquals(sps4, csd0)
        assertArrayEquals(pps3, csd1)
    }

    @Test
    fun detectsIdrVersusNonIdrFrames() {
        val sps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1F)
        val pps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x06)
        val idr = byteArrayOf(0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
        val pSlice = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x02, 0x03)

        val keyframePacket = sps + pps + idr
        val parsedKey = H264NalParser.parseFrame(keyframePacket)
        assertTrue(parsedKey.hasIdr)
        assertTrue(parsedKey.hasConfig)
        assertArrayEquals(sps, parsedKey.sps)
        assertArrayEquals(pps, parsedKey.pps)
        assertTrue(H264NalParser.containsIdr(keyframePacket))

        val parsedP = H264NalParser.parseFrame(pSlice)
        assertFalse(parsedP.hasIdr)
        assertFalse(parsedP.hasConfig)
        assertNull(parsedP.sps)
        assertNull(parsedP.pps)
        assertFalse(H264NalParser.containsIdr(pSlice))
    }

    @Test
    fun configChangedReturnsFalseForIdenticalSpsPpsAndTrueOnChange() {
        val sps1 = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E)
        val sps2 = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x28)
        val pps1 = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C)
        val pps2 = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3F)

        // Initial config arrival -> changed
        assertTrue(H264NalParser.configChanged(null, null, sps1, pps1))

        // Identical SPS/PPS on periodic keyframe -> NO decoder rebuild
        assertFalse(H264NalParser.configChanged(sps1, pps1, sps1.copyOf(), pps1.copyOf()))

        // Frame without SPS/PPS -> NO decoder rebuild
        assertFalse(H264NalParser.configChanged(sps1, pps1, null, null))

        // Changed SPS (e.g. resolution / rotation change) -> rebuild
        assertTrue(H264NalParser.configChanged(sps1, pps1, sps2, pps1.copyOf()))

        // Changed PPS -> rebuild
        assertTrue(H264NalParser.configChanged(sps1, pps1, sps1.copyOf(), pps2))
    }
}
