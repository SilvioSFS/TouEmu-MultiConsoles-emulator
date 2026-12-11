package org.example.touemu.core;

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
