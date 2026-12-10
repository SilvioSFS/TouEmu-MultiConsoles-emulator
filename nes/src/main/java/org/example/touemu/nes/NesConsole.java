package org.example.touemu.nes;

import org.example.touemu.core.BlankVideo;
import org.example.touemu.core.BootRom;
import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.Input;
import org.example.touemu.core.InputState;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.Video;

public final class NesConsole implements Console {
    private final Input input = new InputState();
    private final RomImage rom;
    private final BootRom bootRom = BootRom.notRequired();
    private final BlankVideo video = new BlankVideo(256, 240);

    public NesConsole(RomImage rom) {
        if (rom.type() != ConsoleType.NES) {
            throw new IllegalArgumentException("O cartucho deve ser de NES.");
        }
        this.rom = rom;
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
    public Input input() {
        return input;
    }

    @Override
    public void reset() {
        video.clear();
    }
}
