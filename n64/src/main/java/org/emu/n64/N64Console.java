// SPDX-License-Identifier: MIT
package org.emu.n64;

import org.emu.core.BootRom;
import org.emu.core.ConsoleType;
import org.emu.core.ExperimentalConsole;
import org.emu.core.ExperimentalAudio;
import org.emu.core.Input;
import org.emu.core.RomImage;
import org.emu.core.StateCodec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class N64Console extends ExperimentalConsole {
    public enum Resolution { NATIVE, DOUBLE }

    public enum SaveType {
        AUTO(0), SRAM(32768), EEPROM_4K(512), EEPROM_16K(2048), FLASHRAM(131072);
        final int capacity;
        SaveType(int capacity) { this.capacity = capacity; }
    }

    private final N64Memory memory;
    private final MipsCpu cpu;
    private final BootRom pifRom;
    private final SaveType activeSaveType;
    private final boolean hasZ64Archive;
    private boolean directBoot;
    private long audioClock;
    private boolean componentTiming;
    private long audioAdvanceNanos;
    private static final int STATE_MAGIC = 0x3134364E; // "N641"
    private static final int STATE_VERSION = 1;
    private static final int COUNT_HZ = 46_875_000;
    private static final long NTSC_FRAME_TICKS = (long) COUNT_HZ * 1001;
    private long frameTickRemainder;

    public N64Console(RomImage rom, Path directory) throws IOException {
        this(rom, directory, SaveType.AUTO);
    }

    public N64Console(RomImage rom, Path directory, SaveType saveType) throws IOException {
        super(rom, ConsoleType.N64, 320, 240);
        pifRom = BootRom.load(directory.resolve("pif.rom"), 1984);
        hasZ64Archive = pifRom.status() == BootRom.Status.MISSING
                && Files.isRegularFile(directory.resolve("Z64 BIOS.7z"));
        activeSaveType = saveType == null || saveType == SaveType.AUTO
                ? N64SaveDetector.detect(rom.bytes())
                : saveType;
        memory = new N64Memory(rom.bytes(), activeSaveType);
        cpu = new MipsCpu(memory);
        try {
            reset();
        } catch (UnsupportedOperationException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    public SaveType activeSaveType() {
        return activeSaveType;
    }

    public void setResolution(Resolution resolution) {
        memory.video.setDoubleResolution(resolution == Resolution.DOUBLE);
    }

    public void setTextureFiltering(boolean enabled) {
        memory.setTextureFiltering(enabled);
    }

    public void attachGlBackend(RdpGlBackend backend) {
        memory.attachGlBackend(backend);
    }

    public RdpGlBackend glBackend() {
        return memory.glBackend();
    }

    public void setGraphicsQuality(int internalScale, boolean textureFiltering, boolean antiAliasing, boolean widescreen) {
        memory.setTextureFiltering(textureFiltering);
        RdpGlBackend gl = memory.glBackend();
        if (gl != null) {
            gl.setQuality(internalScale, textureFiltering, antiAliasing, widescreen);
        } else {
            memory.video.setDoubleResolution(internalScale > 1);
        }
    }

    @Override
    public void close() {
        cpu.closeJit();
        memory.attachGlBackend(null);
    }

    public boolean isJitEnabled() { return cpu.isJitEnabled(); }
    public void setJitEnabled(boolean enabled) { cpu.setJitEnabled(enabled); }
    public void setBlockCacheEnabled(boolean enabled) { cpu.setBlockCacheEnabled(enabled); }
    public int jitCompiledBlocks() { return cpu.jitCompiledBlocks(); }
    public long jitExecutions() { return cpu.jitExecutions(); }
    public void setJitCodeBudgetBytes(long maxBytes) { cpu.setJitCodeBudgetBytes(maxBytes); }
    public void setJitAsyncEnabled(boolean enabled) { cpu.setJitAsyncEnabled(enabled); }
    public void setJitCompileThreshold(int threshold) { cpu.setJitCompileThreshold(threshold); }
    public boolean awaitJitIdle(long timeoutMs) { return cpu.awaitJitIdle(timeoutMs); }
    public String lastJitCompileThreadName() { return cpu.lastJitCompileThreadName(); }
    public org.emu.core.JitStats.Snapshot jitStats() { return cpu.jitStats(); }

    @Override
    public long effectiveCycleCount() {
        return cpu.executedCycles();
    }

    @Override public int width() { return memory.video.width(); }
    @Override public int height() { return memory.video.height(); }

    public N64Controller port(int number) {
        if (number < 1 || number > 4) throw new IllegalArgumentException("Porta de controle inválida.");
        return memory.pif.port(number - 1);
    }

    @Override public Input input() { return port(1); }
    @Override public Input secondInput() { return port(2); }
    @Override public boolean rumbleActive() { return port(1).rumbling(); }
    @Override public boolean supportsSnapshots() { return true; }

    @Override
    public byte[] captureState() {
        StateCodec.Writer out = new StateCodec.Writer(STATE_MAGIC, STATE_VERSION, 262144);
        out.writeBoolean(directBoot);
        out.writeLong(audioClock);
        out.writeLong(frameTickRemainder);
        cpu.saveState(out);
        memory.saveState(out);
        return out.toByteArray();
    }

    @Override
    public void restoreState(byte[] snapshot) {
        StateCodec.Reader in = new StateCodec.Reader(snapshot, STATE_MAGIC, STATE_VERSION);
        directBoot = in.readBoolean();
        audioClock = in.readLong();
        frameTickRemainder = in.readLong();
        cpu.loadState(in);
        memory.loadState(in);
        in.finish();
    }

    @Override public byte[] batteryData() {
        return memory.batteryData();
    }
    @Override public void restoreBatteryData(byte[] data) {
        if (!validBatterySize(data.length)) throw new IllegalArgumentException("Tamanho inválido para o save do N64.");
        memory.restoreBatteryData(data);
    }
    @Override protected int batterySize() { return SaveType.FLASHRAM.capacity + N64Memory.PAKS; }
    @Override protected boolean validBatterySize(int size) {
        for (SaveType type : SaveType.values()) if (type.capacity > 0 && size == type.capacity + N64Memory.PAKS) return true;
        return false;
    }

    @Override public BootRom bootRom() { return pifRom; }

    /** Start the program or the cartridge's custom bootstrap without executing the PIF ROM. */
    @Override
    public void reset() {
        int entry = memory.reset();
        directBoot = entry != N64Memory.BOOTSTRAP;
        cpu.reset(entry);
        audioClock = 0;
        frameTickRemainder = 0;
    }

    @Override
    public int step() {
        return cpu.step();
    }

    @Override public double frameRate() { return memory.tv == 0 ? 50 : 60_000.0 / 1001.0; }

    public void setComponentTiming(boolean enabled) {
        componentTiming = enabled;
        audioAdvanceNanos = 0;
        memory.setComponentTiming(enabled);
    }

    public long takeAudioAdvanceNanos() {
        long nanos = audioAdvanceNanos;
        audioAdvanceNanos = 0;
        return nanos;
    }

    public long takeVideoRenderNanos() {
        return memory.takeRdpRenderNanos();
    }

    public long cpuStateHash() {
        return cpu.stateHash();
    }

    public long register(int index) {
        return cpu.register(index);
    }

    public int pc() {
        return cpu.pc();
    }

    /** Clock AI from Count in short bursts so DMA interrupts can wake the CPU within a field. */
    @Override
    public void runFrame() {
        int denominator = memory.tv == 0 ? 50 : 60_000;
        long frameTicks = (memory.tv == 0 ? COUNT_HZ : NTSC_FRAME_TICKS) + frameTickRemainder;
        int remaining = (int) (frameTicks / denominator);
        frameTickRemainder = frameTicks % denominator;
        while (remaining > 0) {
            int ticks = Math.min(4096, remaining);
            cpu.run(ticks);
            remaining -= ticks;
            audioClock += (long) ticks * memory.audio.sampleRate();
            int samples = (int) (audioClock / COUNT_HZ);
            audioClock %= COUNT_HZ;
            if (componentTiming) {
                long t0 = System.nanoTime();
                memory.audio.advance(samples);
                audioAdvanceNanos += System.nanoTime() - t0;
            } else {
                memory.audio.advance(samples);
            }
        }
    }

    /** Run at most 1/30 s of Count ticks. Keep time for input and painting on slower hosts. */
    public int advancePreview(boolean fast) {
        int multiplier = fast ? 2 : 1;
        int limit = (directBoot ? 1_562_500 : 256) * multiplier;
        long start = System.nanoTime();
        int count = 0;
        do {
            int chunk = Math.min(4096, limit - count);
            cpu.run(chunk);
            count += chunk;
        } while (count < limit && System.nanoTime() - start < 12_000_000L * multiplier);
        return count;
    }

    @Override
    public int read8(int address) {
        return (int) cpu.read(address, 1);
    }

    @Override
    public void write8(int address, int value) {
        cpu.write(address, 1, value);
    }

    @Override
    public void copyArgbTo(int[] destination) {
        memory.video.copyArgbTo(destination);
    }

    @Override
    public ExperimentalAudio audio() {
        return memory.audio;
    }

    @Override
    public String firmwareSummary() {
        String pif = hasZ64Archive
                ? "PIF opcional ausente. Z64 BIOS.7z é do acessório Z64."
                : "PIF ROM opcional: " + firmwareStatus(pifRom);
        return pif
                + (directBoot ? "\nBoot HLE experimental com entrada direta na RAM."
                              : "\nBoot HLE experimental com inicialização própria do cartucho.")
                + "\nA compatibilidade de vídeo e áudio ainda é parcial.";
    }
}
