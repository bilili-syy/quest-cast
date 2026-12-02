package com.questcast.app.protocol

data class BitrateDecision(
    val targetBitrateKbps: Int,
    val reason: String,
    val changed: Boolean
) {
    fun toPayload(): StreamAdjustPayload = StreamAdjustPayload(
        targetBitrateKbps = targetBitrateKbps,
        reason = reason
    )
}

/**
 * Pure adaptive bitrate controller with cooldown hysteresis.
 * Clamps target bitrate cleanly to [1500, 12000] kbps and avoids oscillation.
 */
class AdaptiveBitrateController(
    initialBitrateKbps: Int = DEFAULT_BITRATE_KBPS,
    private val minBitrateKbps: Int = MIN_BITRATE_KBPS,
    private val maxBitrateKbps: Int = MAX_BITRATE_KBPS,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS
) {
    private val lock = Any()
    private var currentBitrateKbps: Int = initialBitrateKbps.coerceIn(minBitrateKbps, maxBitrateKbps)
    private var lastAdjustMs: Long = Long.MIN_VALUE
    private var healthyStreak: Int = 0

    fun getCurrentBitrateKbps(): Int = synchronized(lock) { currentBitrateKbps }

    fun reset(bitrateKbps: Int = DEFAULT_BITRATE_KBPS) {
        synchronized(lock) {
            currentBitrateKbps = bitrateKbps.coerceIn(minBitrateKbps, maxBitrateKbps)
            lastAdjustMs = Long.MIN_VALUE
            healthyStreak = 0
        }
    }

    fun evaluate(
        metrics: StreamMetricsPayload,
        nowMs: Long = System.currentTimeMillis()
    ): BitrateDecision = synchronized(lock) {
        val severeCongestion = metrics.droppedFrames >= 5 || metrics.queueDepth >= 6 || metrics.rttMs >= 160
        val moderateCongestion = metrics.droppedFrames >= 2 || metrics.queueDepth >= 3 || metrics.rttMs >= 90
        val healthy = metrics.droppedFrames == 0 && metrics.queueDepth <= 1 && metrics.rttMs in 0..45

        val inCooldown = lastAdjustMs != Long.MIN_VALUE && (nowMs - lastAdjustMs) < cooldownMs

        if (severeCongestion || moderateCongestion) {
            healthyStreak = 0
            if (inCooldown) {
                return@synchronized BitrateDecision(
                    targetBitrateKbps = currentBitrateKbps,
                    reason = REASON_STABLE,
                    changed = false
                )
            }
            val factor = if (severeCongestion) 0.72 else 0.85
            val candidate = (currentBitrateKbps * factor).toInt().coerceIn(minBitrateKbps, maxBitrateKbps)
            val stepped = if (candidate == currentBitrateKbps && currentBitrateKbps > minBitrateKbps) {
                (currentBitrateKbps - 300).coerceAtLeast(minBitrateKbps)
            } else {
                candidate
            }
            return@synchronized if (stepped < currentBitrateKbps) {
                currentBitrateKbps = stepped
                lastAdjustMs = nowMs
                BitrateDecision(
                    targetBitrateKbps = currentBitrateKbps,
                    reason = REASON_CONGESTION,
                    changed = true
                )
            } else {
                BitrateDecision(
                    targetBitrateKbps = currentBitrateKbps,
                    reason = REASON_STABLE,
                    changed = false
                )
            }
        }

        if (healthy) {
            healthyStreak++
            if (inCooldown || healthyStreak < RECOVERY_STREAK_REQUIRED) {
                return@synchronized BitrateDecision(
                    targetBitrateKbps = currentBitrateKbps,
                    reason = REASON_STABLE,
                    changed = false
                )
            }
            val step = maxOf(500, (currentBitrateKbps * 0.12).toInt())
            val candidate = (currentBitrateKbps + step).coerceIn(minBitrateKbps, maxBitrateKbps)
            return@synchronized if (candidate > currentBitrateKbps) {
                currentBitrateKbps = candidate
                lastAdjustMs = nowMs
                healthyStreak = 0
                BitrateDecision(
                    targetBitrateKbps = currentBitrateKbps,
                    reason = REASON_RECOVERY,
                    changed = true
                )
            } else {
                BitrateDecision(
                    targetBitrateKbps = currentBitrateKbps,
                    reason = REASON_STABLE,
                    changed = false
                )
            }
        }

        // Neutral zone: do not ramp up or down
        healthyStreak = 0
        BitrateDecision(
            targetBitrateKbps = currentBitrateKbps,
            reason = REASON_STABLE,
            changed = false
        )
    }

    companion object {
        const val MIN_BITRATE_KBPS = 1500
        const val MAX_BITRATE_KBPS = 12000
        const val DEFAULT_BITRATE_KBPS = 4000
        const val DEFAULT_COOLDOWN_MS = 2500L
        const val RECOVERY_STREAK_REQUIRED = 2

        const val REASON_CONGESTION = "CONGESTION"
        const val REASON_RECOVERY = "RECOVERY"
        const val REASON_STABLE = "STABLE"
    }
}
