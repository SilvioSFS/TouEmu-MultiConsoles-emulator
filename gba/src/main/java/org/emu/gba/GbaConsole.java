// SPDX-License-Identifier: MIT
package org.emu.gba;

import java.io.IOException;
import java.nio.file.Path;
import org.emu.core.ConsoleType;
import org.emu.core.MgbaConsole;
import org.emu.core.RomImage;

public final class GbaConsole extends MgbaConsole {
    public GbaConsole(RomImage rom, Path biosPath) throws IOException {
        super(rom, ConsoleType.GBA, biosPath, "gba_bios.bin", 16_384);
    }
}
