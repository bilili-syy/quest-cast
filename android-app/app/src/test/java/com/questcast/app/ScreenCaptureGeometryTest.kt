package com.questcast.app.streaming

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ScreenCaptureGeometryTest {

    @Test
    fun singleAppCapturePreservesAspectRatio16AlignedAndMinimumLongEdge() {
        // Portrait phone single-app window reported smaller (e.g. 540x1200) on 1080p preset (maxLongEdge=1920)
        val (w1, h1) = ScreenCaptureService.computeSingleAppCaptureSize(540, 1200, 1920)
        assertEquals(0, w1 % 16)
        assertEquals(0, h1 % 16)
        assertTrue("Long edge must be >= 1920 on HD/Ultra preset, got ${w1}x${h1}", maxOf(w1, h1) >= 1920)
        assertEquals(1920, h1)
        val ratioOrig1 = 540.0 / 1200.0
        val ratioOut1 = w1.toDouble() / h1.toDouble()
        assertTrue("Aspect ratio must be preserved within 2%", abs(ratioOrig1 - ratioOut1) < 0.02)

        // Landscape single-app window (e.g. 960x540) on 1080p preset -> crisp 1920x1088 (16-aligned)
        val (w2, h2) = ScreenCaptureService.computeSingleAppCaptureSize(960, 540, 1920)
        assertEquals(0, w2 % 16)
        assertEquals(0, h2 % 16)
        assertEquals(1920, w2)
        val ratioOrig2 = 960.0 / 540.0
        val ratioOut2 = w2.toDouble() / h2.toDouble()
        assertTrue("Landscape aspect ratio preserved", abs(ratioOrig2 - ratioOut2) < 0.03)

        // High-res native portrait window (1080x2400) on 1080p preset -> 864x1920 exact
        val (w3, h3) = ScreenCaptureService.computeSingleAppCaptureSize(1080, 2400, 1920)
        assertEquals(864, w3)
        assertEquals(1920, h3)

        // Smooth 720p preset (maxLongEdge=1280) on 800x600 window -> 1280x960
        val (w4, h4) = ScreenCaptureService.computeSingleAppCaptureSize(800, 600, 1280)
        assertEquals(1280, w4)
        assertEquals(960, h4)
    }

    @Test
    fun scaledDpiIsProportionalAndClampedToValidRange() {
        // 1080x2400 @ 440dpi scaled to 864x1920 -> 440 * 1920 / 2400 = 352dpi
        val dpi1 = ScreenCaptureService.computeScaledDpi(440, 1080, 2400, 864, 1920)
        assertEquals(352, dpi1)

        // Small single-app window 540x1200 @ 320dpi upscaled to 864x1920 -> 320 * 1920 / 1200 = 512dpi
        val dpi2 = ScreenCaptureService.computeScaledDpi(320, 540, 1200, 864, 1920)
        assertEquals(512, dpi2)

        // Clamped within [120, 640]
        val dpiHigh = ScreenCaptureService.computeScaledDpi(480, 300, 400, 1440, 1920)
        assertEquals(640, dpiHigh)
        val dpiLow = ScreenCaptureService.computeScaledDpi(160, 4000, 3000, 1280, 960)
        assertEquals(120, dpiLow)
    }
}
