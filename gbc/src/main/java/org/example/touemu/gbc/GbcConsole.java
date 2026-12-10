package org.example.touemu.gbc;

import java.io.IOException;
import java.nio.file.Path;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.MgbaConsole;
import org.example.touemu.core.RomImage;

public final class GbcConsole extends MgbaConsole {
    public GbcConsole(RomImage rom, Path biosPath) throws IOException {
        super(rom, ConsoleType.GBC, biosPath, "gbc_bios.bin", 2_304);
    }
}
