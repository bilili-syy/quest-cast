package protocol

import (
	"math"
	"sync"
	"time"
)

const (
	ABRMinBitrateKbps     = 1500
	ABRMaxBitrateKbps     = 12000
	ABRDefaultBitrateKbps = 6000

	abrDefaultDownCooldown = 2 * time.Second
	abrDefaultUpCooldown   = 5 * time.Second
	abrStableNeededForUp   = 2
)

// AdaptiveBitrateController adjusts target video bitrate within [1500, 12000] kbps
// using congestion ramp-down, gradual recovery ramp-up, and cooldown hysteresis.
// All methods are safe for concurrent use.
type AdaptiveBitrateController struct {
	mu               sync.Mutex
	minKbps          int
	maxKbps          int
	currentKbps      int
	downCooldown     time.Duration
	upCooldown       time.Duration
	lastAdjustAt     time.Time
	lastCongestionAt time.Time
	stableCount      int
	nowFn            func() time.Time
}

// NewAdaptiveBitrateController creates a thread-safe ABR controller initialized near initialKbps.
func NewAdaptiveBitrateController(initialKbps int) *AdaptiveBitrateController {
	if initialKbps <= 0 {
		initialKbps = ABRDefaultBitrateKbps
	}
	return &AdaptiveBitrateController{
		minKbps:      ABRMinBitrateKbps,
		maxKbps:      ABRMaxBitrateKbps,
		currentKbps:  clampBitrate(initialKbps, ABRMinBitrateKbps, ABRMaxBitrateKbps),
		downCooldown: abrDefaultDownCooldown,
		upCooldown:   abrDefaultUpCooldown,
		nowFn:        time.Now,
	}
}

// SetClock overrides the time source (primarily for deterministic unit tests).
func (c *AdaptiveBitrateController) SetClock(nowFn func() time.Time) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if nowFn == nil {
		c.nowFn = time.Now
		return
	}
	c.nowFn = nowFn
}

// CurrentBitrateKbps returns the current target bitrate in kbps.
func (c *AdaptiveBitrateController) CurrentBitrateKbps() int {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.currentKbps
}

// MaxBitrateKbps returns the active maximum bitrate ceiling in kbps.
func (c *AdaptiveBitrateController) MaxBitrateKbps() int {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.maxKbps
}

// SetMaxBitrateKbps updates the maximum bitrate ceiling,
// clamping the current bitrate immediately if it exceeds the new ceiling.
func (c *AdaptiveBitrateController) SetMaxBitrateKbps(maxKbps int) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if maxKbps < c.minKbps {
		maxKbps = c.minKbps
	}
	if maxKbps > ABRMaxBitrateKbps {
		maxKbps = ABRMaxBitrateKbps
	}
	c.maxKbps = maxKbps
	if c.currentKbps > c.maxKbps {
		c.currentKbps = c.maxKbps
	}
}

// Reset restores the controller bitrate and clears hysteresis timers.
func (c *AdaptiveBitrateController) Reset(initialKbps int) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if initialKbps <= 0 {
		initialKbps = ABRDefaultBitrateKbps
	}
	c.currentKbps = clampBitrate(initialKbps, c.minKbps, c.maxKbps)
	c.lastAdjustAt = time.Time{}
	c.lastCongestionAt = time.Time{}
	c.stableCount = 0
}

// Evaluate inspects viewer stream metrics and returns a StreamAdjustPayload when the
// target bitrate changes. Cooldown hysteresis prevents rapid oscillation.
func (c *AdaptiveBitrateController) Evaluate(m StreamMetricsPayload) (StreamAdjustPayload, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()

	now := c.nowFn()

	severe := m.DroppedFrames >= 5 || m.QueueDepth >= 8 || m.RTTMs >= 180
	moderate := !severe && (m.DroppedFrames >= 2 || m.QueueDepth >= 4 || m.RTTMs >= 100)

	if severe || moderate {
		c.stableCount = 0
		c.lastCongestionAt = now
		if !c.lastAdjustAt.IsZero() && now.Sub(c.lastAdjustAt) < c.downCooldown {
			return StreamAdjustPayload{}, false
		}

		factor := 0.85
		reason := "moderate_congestion"
		if severe {
			factor = 0.75
			reason = "severe_congestion"
		}
		next := roundToStep100(float64(c.currentKbps) * factor)
		if next >= c.currentKbps {
			next = c.currentKbps - 500
		}
		next = clampBitrate(next, c.minKbps, c.maxKbps)
		if next == c.currentKbps {
			return StreamAdjustPayload{}, false
		}
		c.currentKbps = next
		c.lastAdjustAt = now
		return StreamAdjustPayload{
			TargetBitrateKbps: next,
			Reason:            reason,
		}, true
	}

	healthy := m.DroppedFrames == 0 &&
		m.QueueDepth <= 1 &&
		(m.RTTMs <= 0 || m.RTTMs <= 45) &&
		(m.FPS <= 0 || m.FPS >= 20)

	if !healthy {
		c.stableCount = 0
		return StreamAdjustPayload{}, false
	}

	c.stableCount++
	if c.stableCount < abrStableNeededForUp {
		return StreamAdjustPayload{}, false
	}
	if !c.lastAdjustAt.IsZero() && now.Sub(c.lastAdjustAt) < c.upCooldown {
		return StreamAdjustPayload{}, false
	}
	if !c.lastCongestionAt.IsZero() && now.Sub(c.lastCongestionAt) < c.upCooldown {
		return StreamAdjustPayload{}, false
	}
	if c.currentKbps >= c.maxKbps {
		return StreamAdjustPayload{}, false
	}

	step := roundToStep100(float64(c.currentKbps) * 0.12)
	if step < 500 {
		step = 500
	}
	next := clampBitrate(c.currentKbps+step, c.minKbps, c.maxKbps)
	if next == c.currentKbps {
		return StreamAdjustPayload{}, false
	}

	c.currentKbps = next
	c.lastAdjustAt = now
	c.stableCount = 0
	return StreamAdjustPayload{
		TargetBitrateKbps: next,
		Reason:            "network_recovery",
	}, true
}

func clampBitrate(v, minV, maxV int) int {
	if v < minV {
		return minV
	}
	if v > maxV {
		return maxV
	}
	return v
}

func roundToStep100(v float64) int {
	return int(math.Round(v/100.0)) * 100
}
