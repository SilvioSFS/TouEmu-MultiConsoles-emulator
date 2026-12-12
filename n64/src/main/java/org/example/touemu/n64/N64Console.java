package org.example.touemu.n64;

import org.example.touemu.core.BootRom;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.ExperimentalConsole;
import org.example.touemu.core.RomImage;

import java.io.IOException;
import java.nio.file.Path;

public final class N64Console extends ExperimentalConsole {
    private final BootRom pifRom;

    public N64Console(RomImage rom, Path directory) throws IOException {
        super(rom, ConsoleType.N64, 320, 240);
        pifRom = BootRom.load(directory.resolve("pif.rom"), 1984);
    }

    @Override public BootRom bootRom() { return pifRom; }

    @Override
    public String firmwareSummary() {
        return "PIF ROM opcional: " + firmwareStatus(pifRom)
                + "\nInicialização HLE prevista como modo padrão."
                + "\nA execução de cartuchos será implementada nas próximas fases.";
    }
}
