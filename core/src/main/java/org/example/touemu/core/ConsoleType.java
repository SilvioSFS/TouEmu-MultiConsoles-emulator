package org.example.touemu.core;

public enum ConsoleType {
    GBA, GBC, NES, NDS, N64;

    public boolean experimental() {
        return this == NDS || this == N64;
    }
}
