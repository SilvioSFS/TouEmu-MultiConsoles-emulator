package org.example.touemu.nds;

import org.example.touemu.core.BootRom;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.ExperimentalConsole;
import org.example.touemu.core.ExperimentalAudio;
import org.example.touemu.core.RomImage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class NdsConsole extends ExperimentalConsole {
    private DsMemory memory;
    private ArmCpu arm9;
    private ArmCpu arm7;
    private boolean initialized;
    private int steps;

    public enum Layout { VERTICAL, HORIZONTAL, SINGLE }
    private final Path firmwareDirectory;
    private final BootRom bios7;
    private final BootRom bios9;
    private final BootRom firmware;

    public NdsConsole(RomImage rom, Path directory) throws IOException {
        super(rom, ConsoleType.NDS, 256, 384);
        firmwareDirectory = directory;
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

    /** Loads the two unencrypted cartridge sections into supported memory regions. */
    @Override
    public void reset() {
        initialized = false;
        DsMemory bus = memory();
        if (arm9 == null) {
            arm9 = new ArmCpu(bus, 0);
            arm7 = new ArmCpu(bus, 1);
        }
        int[] entries = bus.reset();
        arm9.reset(entries[0]);
        arm7.reset(entries[1]);
        steps = 0;
        initialized = true;
    }

    @Override
    public int step() {
        if (!initialized) reset();
        int cycles = arm9.step();
        if (++steps % 2 == 0) {
            arm7.step();
            memory.tick(0);
            memory.tick(1);
        }
        return cycles;
    }

    @Override
    public int read8(int address) {
        if (!initialized) reset();
        return memory.read(0, address, 1);
    }

    @Override
    public void write8(int address, int value) {
        if (!initialized) reset();
        memory.write(0, address, 1, value);
    }

    private DsMemory memory() {
        if (memory == null) memory = new DsMemory(rom().bytes(), input());
        return memory;
    }

    @Override public int width() { return memory().video.width(); }
    @Override public int height() { return memory().video.height(); }
    @Override public void copyArgbTo(int[] destination) { memory().video.copyArgbTo(destination); }

    public void setLayout(Layout layout, boolean inverted) {
        memory().video.layout(layout, inverted);
    }

    public void setTouch(int x, int y, boolean pressed) {
        memory().touch(x, y, pressed);
    }

    public NdsConsole openLocalPeer(RomImage image) throws IOException {
        NdsConsole peer = new NdsConsole(image, firmwareDirectory);
        peer.reset();
        linkLocal(peer);
        return peer;
    }

    public void linkLocal(NdsConsole peer) {
        memory().wireless.link(peer.memory().wireless);
    }

    @Override public void close() {
        if (memory != null) memory.wireless.unlink();
    }

    @Override public byte[] batteryData() { return memory().eeprom.contents(); }
    @Override public void restoreBatteryData(byte[] data) { memory().eeprom.restore(data); }
    @Override protected int batterySize() { return Eeprom.SIZE; }

    @Override public ExperimentalAudio audio() { return memory().audio; }

    @Override
    public String firmwareSummary() {
        boolean complete = bios7.status() == BootRom.Status.LOADED && bios9.status() == BootRom.Status.LOADED
                && firmware.status() == BootRom.Status.LOADED;
        return "BIOS ARM7: " + firmwareStatus(bios7) + "\nBIOS ARM9: " + firmwareStatus(bios9)
                + "\nFirmware: " + firmwareStatus(firmware)
                + (complete ? "" : "\nInicialização direta experimental disponível para seções sem criptografia.")
                + "\nA prévia de vídeo permite avançar instruções manualmente.";
    }
}
