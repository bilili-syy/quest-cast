package com.questcast.app.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveBitrateControllerTest {

    @Test
    fun congestionRampsDownAndRespectsCooldownHysteresis() {
        val abr = AdaptiveBitrateController(
            initialBitrateKbps = 6000,
            cooldownMs = 2500L
        )

        // Moderate congestion at t=1000 -> ramps down
        val d1 = abr.evaluate(StreamMetricsPayload(fps = 28, rttMs = 40, droppedFrames = 3, queueDepth = 2), nowMs = 1000L)
        assertTrue(d1.changed)
        assertEquals(AdaptiveBitrateController.REASON_CONGESTION, d1.reason)
        assertTrue(d1.targetBitrateKbps < 6000)
        val afterFirstDrop = d1.targetBitrateKbps

        // Another congestion report inside cooldown (t=2000) -> no oscillation
        val d2 = abr.evaluate(StreamMetricsPayload(fps = 22, rttMs = 180, droppedFrames = 8, queueDepth = 8), nowMs = 2000L)
        assertFalse(d2.changed)
        assertEquals(AdaptiveBitrateController.REASON_STABLE, d2.reason)
        assertEquals(afterFirstDrop, d2.targetBitrateKbps)

        // Severe congestion after cooldown (t=4000) -> ramps down further
        val d3 = abr.evaluate(StreamMetricsPayload(fps = 20, rttMs = 200, droppedFrames = 7, queueDepth = 7), nowMs = 4000L)
        assertTrue(d3.changed)
        assertEquals(AdaptiveBitrateController.REASON_CONGESTION, d3.reason)
        assertTrue(d3.targetBitrateKbps < afterFirstDrop)
    }

    @Test
    fun recoveryRequiresHealthyStreakAndRespectsUpperBound() {
        val abr = AdaptiveBitrateController(
            initialBitrateKbps = 4000,
            cooldownMs = 2000L
        )
        val healthy = StreamMetricsPayload(fps = 30, rttMs = 15, droppedFrames = 0, queueDepth = 0)

        // First healthy sample builds streak, does not jump immediately
        val h1 = abr.evaluate(healthy, nowMs = 1000L)
        assertFalse(h1.changed)
        assertEquals(AdaptiveBitrateController.REASON_STABLE, h1.reason)
        assertEquals(4000, h1.targetBitrateKbps)

        // Second consecutive healthy sample triggers smooth recovery
        val h2 = abr.evaluate(healthy, nowMs = 3000L)
        assertTrue(h2.changed)
        assertEquals(AdaptiveBitrateController.REASON_RECOVERY, h2.reason)
        assertTrue(h2.targetBitrateKbps > 4000)

        // Repeated healthy cycles clamp cleanly at MAX_BITRATE_KBPS (12000)
        var t = 6000L
        repeat(40) {
            abr.evaluate(healthy, nowMs = t)
            t += 3000L
        }
        assertEquals(AdaptiveBitrateController.MAX_BITRATE_KBPS, abr.getCurrentBitrateKbps())
    }

    @Test
    fun severeCongestionClampsCleanlyAtMinimumBitrate() {
        val abr = AdaptiveBitrateController(initialBitrateKbps = 2000, cooldownMs = 1000L)
        val bad = StreamMetricsPayload(fps = 12, rttMs = 250, droppedFrames = 10, queueDepth = 9)

        var t = 1000L
        repeat(10) {
            abr.evaluate(bad, nowMs = t)
            t += 2000L
        }
        assertEquals(AdaptiveBitrateController.MIN_BITRATE_KBPS, abr.getCurrentBitrateKbps())

        // At floor, further congestion does not go below 1500
        val atFloor = abr.evaluate(bad, nowMs = t + 5000L)
        assertFalse(atFloor.changed)
        assertEquals(1500, atFloor.targetBitrateKbps)
    }
}
