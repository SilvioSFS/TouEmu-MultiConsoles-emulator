package org.example.touemu.gbc;

import java.io.IOException;
import java.nio.file.Path;
import org.example.touemu.core.BlankVideo;
import org.example.touemu.core.BootRom;
import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.Video;

public final class GbcConsole implements Console {
    private final RomImage rom;
    private final BootRom bootRom;
    private final BlankVideo video = new BlankVideo(160, 144);

    public GbcConsole(RomImage rom, Path biosPath) throws IOException {
        if (rom.type() != ConsoleType.GBC) {
            throw new IllegalArgumentException("O cartucho deve ser de Game Boy ou Game Boy Color.");
        }
        this.rom = rom;
        this.bootRom = BootRom.load(biosPath, "gbc_bios.bin", 2_304);
    }

    @Override
    public RomImage rom() {
        return rom;
    }

    @Override
    public BootRom bootRom() {
        return bootRom;
    }

    @Override
    public Video video() {
        return video;
    }

    @Override
    public void reset() {
        video.clear();
    }
}
