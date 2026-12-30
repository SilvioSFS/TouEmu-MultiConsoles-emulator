// SPDX-License-Identifier: MIT
package org.emu.ui;

enum EmulationSpeed {
    NORMAL("1×", 1),
    SLOW("0,5×", 0.5),
    FAST_2("2×", 2),
    FAST_4("4×", 4),
    FAST_8("8×", 8),
    UNLIMITED("Sem limite", 0),
    REWIND("Rebobinando", 0);

    private final String label;
    private final double multiplier;

    EmulationSpeed(String label, double multiplier) {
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
        return multiplier > 1 || this == UNLIMITED;
    }

    long period(long framePeriod) {
        return switch (this) {
            case UNLIMITED -> 0;
            case REWIND -> framePeriod * RewindHistory.FRAME_INTERVAL;
            default -> Math.round(framePeriod / multiplier);
        };
    }
}
