package org.example.touemu.gba;

import java.io.IOException;
import java.nio.file.Path;
import org.example.touemu.core.BlankVideo;
import org.example.touemu.core.BootRom;
import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.Video;

public final class GbaConsole implements Console {
    private final RomImage rom;
    private final BootRom bootRom;
    private final BlankVideo video = new BlankVideo(240, 160);

    public GbaConsole(RomImage rom, Path biosPath) throws IOException {
        if (rom.type() != ConsoleType.GBA) {
            throw new IllegalArgumentException("O cartucho deve ser de Game Boy Advance.");
        }
        this.rom = rom;
        this.bootRom = BootRom.load(biosPath, "gba_bios.bin", 16_384);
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
