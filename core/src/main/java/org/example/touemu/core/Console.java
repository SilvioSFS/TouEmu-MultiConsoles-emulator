package org.example.touemu.core;

public interface Console {
    default ConsoleType type() {
        return rom().type();
    }

    RomImage rom();

    BootRom bootRom();

    Video video();

    void reset();
}
