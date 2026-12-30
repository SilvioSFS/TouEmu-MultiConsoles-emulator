// SPDX-License-Identifier: MIT
package org.emu.core;

import java.util.List;

public interface Console extends AutoCloseable {
    default ConsoleType type() {
        return rom().type();
    }

    RomImage rom();

    BootRom bootRom();

    Video video();

    Audio audio();

    Input input();

    default Input secondInput() {
        return null;
    }

    default boolean supportsSnapshots() {
        return true;
    }

    default void setCheats(List<String> codes) {
        throw new UnsupportedOperationException("Códigos de trapaça indisponíveis nesta sessão.");
    }

    /** Hardware frame rate, or zero for a console without an execution core. */
    default double frameRate() {
        return 0;
    }

    /** Cumulative emulated CPU cycles (or hardware ticks) for live effective-MIPS calculation. */
    default long effectiveCycleCount() {
        return 0L;
    }

    /** True for consoles supporting the optional Marco A6 emulated CPU clock override (GC and 3DS). */
    default boolean supportsEmulatedCpuClockOverride() {
        return false;
    }

    /** Active emulated CPU clock percentage (25..100; 100 = hardware-faithful default / override OFF). */
    default int emulatedCpuClockPercent() {
        return ConsoleClock.DEFAULT_CLOCK_PERCENT;
    }

    /** Sets the optional emulated CPU clock percentage (25..100; no-op on consoles that do not support it). */
    default void setEmulatedCpuClockPercent(int percent) {
    }

    /** Active CPI (cycles per instruction, default 1.0) for diagnostic reporting. */
    default double configuredCpi() {
        return ConsoleClock.DEFAULT_CPI;
    }

    default void runFrame() {
    }

    /** Captures the running state and displayed frame for this live console instance. */
    byte[] captureState();

    /** Restores a snapshot from this instance and discards pending audio. */
    void restoreState(byte[] snapshot);

    default boolean rumbleActive() {
        return false;
    }

    void reset();

    @Override
    default void close() {
    }
}
