// SPDX-License-Identifier: MIT
package org.emu.gbc;

import java.io.IOException;
import java.nio.file.Path;
import org.emu.core.ConsoleType;
import org.emu.core.MgbaConsole;
import org.emu.core.RomImage;

public final class GbcConsole extends MgbaConsole {
    public GbcConsole(RomImage rom, Path biosPath) throws IOException {
        super(rom, ConsoleType.GBC, biosPath, "gbc_bios.bin", 2_304);
    }
}
