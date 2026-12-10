package org.example.touemu.core;

public interface Console extends AutoCloseable {
    default ConsoleType type() {
        return rom().type();
    }

    RomImage rom();

    BootRom bootRom();

    Video video();

    Audio audio();

    Input input();

    /** Hardware frame rate, or zero for a console without an execution core. */
    default double frameRate() {
        return 0;
    }

    default void runFrame() {
    }

    void reset();

    @Override
    default void close() {
    }
}
