package org.example.touemu.nds;

import org.example.touemu.core.BootRom;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.ExperimentalConsole;
import org.example.touemu.core.ExperimentalAudio;
import org.example.touemu.core.RomImage;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

public final class NdsConsole extends ExperimentalConsole {
    private final DsMemory memory;
    private ArmCpu arm9;
    private ArmCpu arm7;
    private boolean initialized;
    private int arm9Wait;
    private long sampleFraction;
    private static final int LINES = 263;
    private static final int CLOCKS_PER_LINE = 2130;
    private static final int BUS_RATE = 33_513_982;

    public enum Layout { VERTICAL, HORIZONTAL, SINGLE }
    private final DsFirmware files;
    private final String bootDescription;

    @FunctionalInterface
    public interface FirmwareArchive {
        Optional<BootRom> read(String name, int expectedBytes) throws IOException;
    }

    public NdsConsole(RomImage rom, Path directory) throws IOException {
        this(rom, directory, (name, size) -> Optional.empty());
    }

    public NdsConsole(RomImage rom, Path directory, FirmwareArchive archive) throws IOException {
        this(rom, directory, archive, 0);
    }

    public NdsConsole(RomImage rom, Path directory, FirmwareArchive archive, int capacity) throws IOException {
        this(rom, DsFirmware.load(directory.toAbsolutePath(), archive), capacity);
    }

    private NdsConsole(RomImage rom, DsFirmware files, int capacity) throws IOException {
        super(rom, ConsoleType.NDS, 256, 384);
        this.files = files;
        byte[] cart = rom.bytes();
        bootDescription = DsSecureArea.prepare(cart, files.arm7());
        memory = new DsMemory(cart, input(), files, capacity != 0 ? capacity : cart.length >= 1048576 ? 65536 : 512);
    }

    @Override public BootRom bootRom() { return files.arm9(); }
    public BootRom bios7() { return files.arm7(); }
    public BootRom firmware() { return files.flash(); }

    /** Copy both prepared cartridge sections into their target memory on each reset. */
    @Override
    public void reset() {
        initialized = false;
        if (arm9 == null) {
            arm9 = new ArmCpu(memory, 0);
            arm7 = new ArmCpu(memory, 1);
        }
        int[] entries = memory.reset();
        arm9.reset(entries[0]);
        arm7.reset(entries[1]);
        arm9Wait = 0;
        sampleFraction = 0;
        initialized = true;
    }

    @Override public double frameRate() { return (double) BUS_RATE / (CLOCKS_PER_LINE * LINES); }

    @Override
    public void runFrame() {
        if (!initialized) reset();
        memory.video.invalidate();
        for (int y = 0; y < LINES; y++) {
            for (int clock = 0; clock < CLOCKS_PER_LINE;) {
                boolean idle9 = (memory.halted[0] && !memory.pending[0]) || arm9.canFastForward();
                boolean idle7 = (memory.halted[1] && !memory.pending[1]) || arm7.canFastForward();
                if (idle9 && idle7) {
                    int remaining = CLOCKS_PER_LINE - clock;
                    int skip = memory.idle(remaining);
                    arm9Wait = Math.max(0, arm9Wait - 2 * skip);
                    clock += skip;
                    continue;
                }
                clock++;
                if (arm9Wait >= 2) arm9Wait -= 2;
                else if (!idle9) {
                    arm9Wait += arm9.step() + memory.cacheStalls();
                    if (arm9Wait < 2) arm9Wait += arm9.step() + memory.cacheStalls();
                    arm9Wait -= 2;
                }
                if (!idle7) arm7.step();
                memory.clock();
            }
            sampleFraction += (long) CLOCKS_PER_LINE * audio().sampleRate();
            audio().advance((int) (sampleFraction / BUS_RATE));
            sampleFraction %= BUS_RATE;
        }
    }

    /** Prepare the latest image on the emulation thread before handing it to the UI. */
    public void prepareVideoFrame() { memory.video.render(); }

    @Override
    public int step() {
        if (!initialized) reset();
        memory.video.invalidate();
        int cycles = arm9.step() + memory.cacheStalls();
        arm9Wait += cycles;
        while (arm9Wait >= 2) {
            arm9Wait -= 2;
            arm7.step();
            memory.clock();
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
        memory.video.invalidate();
        memory.write(0, address, 1, value);
    }

    @Override public int width() { return memory.video.width(); }
    @Override public int height() { return memory.video.height(); }
    @Override public void copyArgbTo(int[] destination) { memory.video.copyArgbTo(destination); }

    public void setLayout(Layout layout, boolean inverted) {
        memory.video.layout(layout, inverted);
    }

    public void setTouch(int x, int y, boolean pressed) {
        memory.touch(x, y, pressed);
    }

    public NdsConsole openLocalPeer(RomImage image) throws IOException {
        NdsConsole peer = new NdsConsole(image, files, 0);
        peer.reset();
        linkLocal(peer);
        return peer;
    }

    public void linkLocal(NdsConsole peer) {
        memory.wireless.link(peer.memory.wireless);
    }

    @Override public void close() {
        memory.wireless.unlink();
    }

    @Override public byte[] batteryData() { return memory.eeprom.contents(); }
    @Override public void restoreBatteryData(byte[] data) { memory.eeprom.restore(data); }
    @Override protected int batterySize() { return Eeprom.MAX_SIZE; }
    @Override protected boolean validBatterySize(int size) { return Eeprom.supported(size); }

    @Override public ExperimentalAudio audio() { return memory.audio; }

    @Override
    public String firmwareSummary() {
        return files.report() + "\n" + bootDescription;
    }
}
