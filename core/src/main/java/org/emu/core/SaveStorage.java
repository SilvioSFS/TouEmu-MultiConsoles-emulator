// SPDX-License-Identifier: MIT
package org.emu.core;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Optional;

public interface SaveStorage {
    Optional<byte[]> load() throws IOException;

    void store(byte[] data) throws IOException;

    static Path batteryPath(RomImage rom) {
        return pathFor(rom, ".sav");
    }

    static Path statePath(RomImage rom, int slot) {
        if (slot < 0) {
            throw new IllegalArgumentException("O slot do save state deve ser não negativo.");
        }
        return pathFor(rom, ".state" + slot);
    }

    private static Path pathFor(RomImage rom, String suffix) {
        String filename = rom.fileName();
        String name = filename.substring(0, filename.lastIndexOf('.'))
                .replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_")
                .strip();
        if (name.isEmpty()) {
            name = "cartucho";
        }
        if (name.matches("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?")) {
            name = "_" + name;
        }
        return Paths.get(System.getProperty("user.home"), ".emulador", "saves", name + suffix);
    }
}
