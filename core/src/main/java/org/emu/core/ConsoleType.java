// SPDX-License-Identifier: MIT
package org.emu.core;

public enum ConsoleType {
    GBA, GBC, NES, NDS, N64, GAMECUBE, N3DS;

    public boolean experimental() {
        return this == NDS || this == N64 || this == GAMECUBE || this == N3DS;
    }

    public String displayName() {
        return switch (this) {
            case GBA -> "GBA";
            case GBC -> "GB/GBC";
            case NES -> "NES";
            case NDS -> "DS";
            case N64 -> "N64";
            case GAMECUBE -> "GameCube";
            case N3DS -> "3DS";
        };
    }
}
