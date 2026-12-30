// SPDX-License-Identifier: MIT
package org.emu.core;

/**
 * Clean-room Dynamic Rate Control (DRC) controller for glitch-free audio synchronization.
 * Continuously computes a tiny, inaudible resampling ratio adjustment (default +/-0.5%, below
 * human pitch JND) from the audio ring buffer fill level to absorb clock skew between console
 * refresh rates (59.73/59.83/59.94/60.00 Hz) and host audio devices with zero underruns or crackles.
 */
public final class DynamicRateControl {
    public static final double DEFAULT_MAX_SKEW = 0.005; // +/-0.5% max pitch/rate skew
    private static final double SMOOTHING_ALPHA = 0.08;

    private final int capacityFrames;
    private final int targetFillFrames;
    private final double maxSkew;

    private double smoothedRatio = 1.0;
    private long underrunCount;
    private long overrunCount;

    public DynamicRateControl(int capacityFrames, int targetFillFrames) {
        this(capacityFrames, targetFillFrames, DEFAULT_MAX_SKEW);
    }

    public DynamicRateControl(int capacityFrames, int targetFillFrames, double maxSkew) {
        this.capacityFrames = Math.max(64, capacityFrames);
        this.targetFillFrames = Math.max(16, Math.min(this.capacityFrames - 16, targetFillFrames));
        this.maxSkew = Math.max(0.0005, Math.min(0.05, maxSkew));
    }

    public void reset() {
        smoothedRatio = 1.0;
        underrunCount = 0;
        overrunCount = 0;
    }

    /**
     * Updates the smooth resampling step ratio ({@code inputFrames / outputFrames}) from the
     * current buffer fill level:
     * <ul>
     *   <li>Buffer emptier than target ({@code fill < target}): {@code ratio < 1.0} (gently stretches
     *       output so the producer catches up without an underrun).</li>
     *   <li>Buffer fuller than target ({@code fill > target}): {@code ratio > 1.0} (gently drains
     *       faster to keep latency low without an overrun).</li>
     * </ul>
     */
    public double update(int currentFillFrames) {
        double halfRange = Math.max(1.0, Math.min(targetFillFrames, capacityFrames - targetFillFrames));
        double normalizedError = (currentFillFrames - targetFillFrames) / halfRange;
        if (normalizedError > 1.0) normalizedError = 1.0;
        else if (normalizedError < -1.0) normalizedError = -1.0;
        // Gently widen protective skew up to 1.5x when cutscene spikes push buffer below 25% of target
        double effectiveSkew = (currentFillFrames < targetFillFrames / 4) ? Math.min(0.015, maxSkew * 1.5) : maxSkew;
        double desired = 1.0 + effectiveSkew * normalizedError;
        smoothedRatio += (desired - smoothedRatio) * SMOOTHING_ALPHA;
        return smoothedRatio;
    }

    public double currentRatio() {
        return smoothedRatio;
    }

    public int targetFillFrames() {
        return targetFillFrames;
    }

    public int capacityFrames() {
        return capacityFrames;
    }

    public void recordUnderrun() {
        underrunCount++;
    }

    public void recordOverrun() {
        overrunCount++;
    }

    public long underrunCount() {
        return underrunCount;
    }

    public long overrunCount() {
        return overrunCount;
    }
}
