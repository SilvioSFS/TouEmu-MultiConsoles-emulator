package org.example.touemu.gba;

import java.io.IOException;
import java.nio.file.Path;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.MgbaConsole;
import org.example.touemu.core.RomImage;

public final class GbaConsole extends MgbaConsole {
    public GbaConsole(RomImage rom, Path biosPath) throws IOException {
        super(rom, ConsoleType.GBA, biosPath, "gba_bios.bin", 16_384);
    }
}
