package org.example.touemu.nds;

import org.example.touemu.core.BootRom;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.ExperimentalConsole;
import org.example.touemu.core.ExperimentalAudio;
import org.example.touemu.core.GameDatabase;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.StateCodec;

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
    private boolean componentTiming;
    private long audioAdvanceNanos;
    private static final int STATE_MAGIC = 0x3153444E; // "NDS1"
    private static final int STATE_VERSION = 3;
    private static final int LINES = 263;
    private static final int CLOCKS_PER_LINE = 2130;
    private static final int BUS_RATE = 33_513_982;

    public enum Layout { VERTICAL, HORIZONTAL, SINGLE }
    private final DsFirmware files;
    private final String bootDescription;
    private final boolean databaseSaveCapacity;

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
        int resolvedCapacity = capacity;
        boolean fromDb = false;
        if (resolvedCapacity == 0) {
            int dbCap = GameDatabase.lookupDsRom(cart, rom.fileName())
                    .map(GameDatabase.Entry::dsSaveCapacity)
                    .orElse(0);
            if (dbCap > 0 && Eeprom.supported(dbCap)) {
                resolvedCapacity = dbCap;
                fromDb = true;
            } else {
                resolvedCapacity = cart.length >= 1048576 ? 65536 : 512;
            }
        }
        this.databaseSaveCapacity = fromDb;
        memory = new DsMemory(cart, input(), files, resolvedCapacity);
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

    public void setTextureFiltering(boolean enabled) {
        memory.video.setTextureFiltering(enabled);
    }

    public void attachGlBackend(DsGlBackend backend) {
        memory.video.attachGlBackend(backend);
    }

    public DsGlBackend glBackend() {
        return memory.video.glBackend();
    }

    public void setGraphicsQuality(int internalScale, boolean textureFiltering, boolean antiAliasing) {
        memory.video.setTextureFiltering(textureFiltering);
        DsGlBackend gl = memory.video.glBackend();
        if (gl != null) {
            gl.setQuality(internalScale, textureFiltering, antiAliasing);
        }
    }

    public boolean isJitEnabled() {
        return arm9 != null && arm9.isJitEnabled();
    }

    public void setJitEnabled(boolean enabled) {
        if (!initialized) reset();
        arm9.setJitEnabled(enabled);
        arm7.setJitEnabled(enabled);
    }

    public org.example.touemu.core.JitStats.Snapshot jitStats() {
        if (arm9 == null) return null;
        return arm9.jitStats();
    }

    public void setBlockCacheEnabled(boolean enabled) {
        if (!initialized) reset();
        arm9.setBlockCacheEnabled(enabled);
        arm7.setBlockCacheEnabled(enabled);
    }

    public int jitCompiledBlocks() {
        return initialized ? (arm9.jitCompiledBlocks() + arm7.jitCompiledBlocks()) : 0;
    }

    public long jitExecutions() {
        return initialized ? (arm9.jitExecutions() + arm7.jitExecutions()) : 0;
    }

    public void setComponentTiming(boolean enabled) {
        componentTiming = enabled;
        audioAdvanceNanos = 0;
        memory.video.setTimingEnabled(enabled);
    }

    public long takeAudioAdvanceNanos() {
        long nanos = audioAdvanceNanos;
        audioAdvanceNanos = 0;
        return nanos;
    }

    public long takeVideoRenderNanos() {
        return memory.video.takeRenderNanos();
    }

    public long cpuStateHash() {
        if (!initialized) return 0;
        long h = 0xcbf29ce484222325L;
        h = (h ^ arm9.stateHash()) * 0x100000001b3L;
        h = (h ^ arm7.stateHash()) * 0x100000001b3L;
        return h;
    }

    @Override
    public void runFrame() {
        if (!initialized) reset();
        memory.video.invalidate();
        boolean[] halted = memory.halted;
        boolean[] pending = memory.pending;
        ArmCpu cpu9 = arm9;
        ArmCpu cpu7 = arm7;
        for (int y = 0; y < LINES; y++) {
            for (int clock = 0; clock < CLOCKS_PER_LINE;) {
                boolean idle9 = (halted[0] && !pending[0]) || cpu9.canFastForward();
                boolean idle7 = (halted[1] && !pending[1]) || cpu7.canFastForward();
                if (idle9 && idle7) {
                    int remaining = CLOCKS_PER_LINE - clock;
                    int skip = memory.idle(remaining);
                    arm9Wait = Math.max(0, arm9Wait - 2 * skip);
                    clock += skip;
                    continue;
                }
                // Run ARM9 and ARM7 in event-bounded slices up to the next timer/HBlank/VBlank deadline,
                // amortizing scheduler overhead while breaking immediately on IPC/IRQ/halt/timer I/O.
                int limit = memory.clocksUntilEvent(CLOCKS_PER_LINE - clock);
                int slice = Math.min(limit, idle7 ? 256 : 32);
                if (slice >= 4) {
                    int avail9 = slice * 2 - arm9Wait;
                    int ranBus;
                    if (idle9) {
                        ranBus = slice;
                        arm9Wait = Math.max(0, arm9Wait - slice * 2);
                    } else if (avail9 <= 0) {
                        ranBus = slice;
                        arm9Wait -= slice * 2;
                    } else {
                        memory.syncEvent = false;
                        int ran9 = cpu9.runSlice(avail9);
                        int total9 = ran9 + arm9Wait;
                        ranBus = Math.min(slice, total9 >>> 1);
                        arm9Wait = total9 - (ranBus << 1);
                    }
                    if (ranBus > 0) {
                        if (!idle7) {
                            memory.syncEvent = false;
                            int ran7 = cpu7.runSlice(ranBus);
                            if (ran7 < ranBus) {
                                int extra = ranBus - ran7;
                                for (int k = 0; k < extra; k++) {
                                    if (!(halted[1] && !pending[1]) && !cpu7.canFastForward()) cpu7.step();
                                }
                            }
                        }
                        memory.advanceClocks(ranBus);
                        clock += ranBus;
                        continue;
                    }
                }
                clock++;
                if (arm9Wait >= 2) arm9Wait -= 2;
                else if (!idle9) {
                    arm9Wait += cpu9.step() + (memory.hasCacheStalls() ? memory.cacheStalls() : 0);
                    if (arm9Wait < 2) arm9Wait += cpu9.step() + (memory.hasCacheStalls() ? memory.cacheStalls() : 0);
                    arm9Wait -= 2;
                }
                if (!idle7) cpu7.step();
                memory.clock();
            }
            sampleFraction += (long) CLOCKS_PER_LINE * audio().sampleRate();
            int samples = (int) (sampleFraction / BUS_RATE);
            sampleFraction %= BUS_RATE;
            if (componentTiming) {
                long t0 = System.nanoTime();
                audio().advance(samples);
                audioAdvanceNanos += System.nanoTime() - t0;
            } else {
                audio().advance(samples);
            }
        }
    }

    /** Prepare the latest image on the emulation thread before handing it to the UI. */
    public void prepareVideoFrame() { memory.video.ensureRendered(); }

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
        memory.video.attachGlBackend(null);
        memory.wireless.unlink();
    }

    @Override public boolean supportsSnapshots() { return true; }

    @Override
    public byte[] captureState() {
        if (!initialized) reset();
        StateCodec.Writer out = new StateCodec.Writer(STATE_MAGIC, STATE_VERSION, 262144);
        out.writeInt(arm9Wait);
        out.writeLong(sampleFraction);
        arm9.saveState(out);
        arm7.saveState(out);
        memory.saveState(out);
        return out.toByteArray();
    }

    @Override
    public void restoreState(byte[] snapshot) {
        StateCodec.Reader in = new StateCodec.Reader(snapshot, STATE_MAGIC, STATE_VERSION);
        if (!initialized) reset();
        arm9Wait = in.readInt();
        sampleFraction = in.readLong();
        arm9.loadState(in);
        arm7.loadState(in);
        memory.loadState(in);
        in.finish();
    }

    @Override public byte[] batteryData() { return memory.eeprom.contents(); }
    @Override public void restoreBatteryData(byte[] data) { memory.eeprom.restore(data, databaseSaveCapacity); }
    @Override protected int batterySize() { return Eeprom.MAX_SIZE; }
    @Override protected boolean validBatterySize(int size) { return Eeprom.supported(size); }

    @Override public ExperimentalAudio audio() { return memory.audio; }

    @Override
    public String firmwareSummary() {
        return files.report() + "\n" + bootDescription;
    }
}
