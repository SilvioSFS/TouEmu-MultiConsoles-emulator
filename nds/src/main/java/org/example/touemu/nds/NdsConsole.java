package org.example.touemu.nds;

import org.example.touemu.core.BootRom;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.ExperimentalConsole;
import org.example.touemu.core.RomImage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class NdsConsole extends ExperimentalConsole {
    private final BootRom bios7;
    private final BootRom bios9;
    private final BootRom firmware;

    public NdsConsole(RomImage rom, Path directory) throws IOException {
        super(rom, ConsoleType.NDS, 256, 384);
        bios7 = BootRom.load(firmwarePath(directory, "bios7.bin", "biosnds7.rom"), 16 * 1024);
        bios9 = BootRom.load(firmwarePath(directory, "bios9.bin", "biosnds9.rom"), 4 * 1024);
        firmware = BootRom.load(directory.resolve("firmware.bin"), 256 * 1024);
    }

    private static Path firmwarePath(Path directory, String preferred, String alternative) {
        Path path = directory.resolve(preferred);
        Path alternatePath = directory.resolve(alternative);
        return Files.notExists(path) && Files.exists(alternatePath) ? alternatePath : path;
    }

    @Override public BootRom bootRom() { return bios9; }
    public BootRom bios7() { return bios7; }
    public BootRom firmware() { return firmware; }

    @Override
    public String firmwareSummary() {
        boolean complete = bios7.status() == BootRom.Status.LOADED && bios9.status() == BootRom.Status.LOADED
                && firmware.status() == BootRom.Status.LOADED;
        return "BIOS ARM7: " + firmwareStatus(bios7) + "\nBIOS ARM9: " + firmwareStatus(bios9)
                + "\nFirmware: " + firmwareStatus(firmware)
                + (complete ? "" : "\nInicialização direta prevista para firmware indisponível.")
                + "\nA execução de cartuchos será implementada nas próximas fases.";
    }
}
