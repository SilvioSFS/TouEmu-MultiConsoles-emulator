// SPDX-License-Identifier: MIT
package org.emu.android;

import org.emu.core.Input.Button;

/** Speed modes and 12 Hz turbo-button generator matching desktop EmulationSpeed and TurboButtons. */
enum AndroidSpeed {
    SLOW("0,5×", 0.5),
    NORMAL("1×", 1.0),
    FAST_2("2×", 2.0),
    FAST_4("4×", 4.0),
    FAST_8("8×", 8.0),
    UNLIMITED("Sem limite", 0.0),
    REWIND("Rebobinando", 0.0);

    static final long TURBO_HALF_PERIOD_NANOS = 41_666_667L;

    private final String label;
    private final double multiplier;

    AndroidSpeed(String label, double multiplier) {
        this.label = label;
        this.multiplier = multiplier;
    }

    String label() {
        return label;
    }

    double multiplier() {
        return multiplier;
    }

    boolean isFast() {
        return multiplier > 1.0 || this == UNLIMITED;
    }

    long period(long framePeriod, int rewindInterval) {
        return switch (this) {
            case UNLIMITED -> 0;
            case REWIND -> framePeriod * Math.max(1, rewindInterval);
            default -> Math.round(framePeriod / multiplier);
        };
    }

    /** Applies 12 Hz turbo pulsing for A and/or B on top of an existing button bitmask. */
    static int applyTurbo(int baseMask, boolean turboA, boolean turboB, long nowNanos) {
        boolean high = ((nowNanos / TURBO_HALF_PERIOD_NANOS) & 1L) == 0L;
        int mask = baseMask;
        if (turboA && high) mask |= AndroidGamepadMapper.bit(Button.A);
        if (turboB && high) mask |= AndroidGamepadMapper.bit(Button.B);
        return mask;
    }
}
