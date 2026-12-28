package org.example.touemu.gamecube;

import org.example.touemu.core.BootRom;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.DeveloperDiagnostics;
import org.example.touemu.core.EventScheduler;
import org.example.touemu.core.ExperimentalAudio;
import org.example.touemu.core.ExperimentalConsole;
import org.example.touemu.core.Input;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.StateCodec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Nintendo GameCube experimental console — Milestone 2 (PowerPC Gekko CPU + FPU/Paired Singles,
 * MEM1 24 MiB + ARAM 16 MiB, DSP mailboxes/DMA, DVD DI/DOL loader and EXI Slot A Memory Card).
 * Flipper 3D GPU (TEV/EFB) and DSP/AI audio follow in Milestones 3-4.
 */
public final class GameCubeConsole extends ExperimentalConsole implements DeveloperDiagnostics.Target {
    public static final int WIDTH = 640;
    public static final int HEIGHT = 480;
    private static final int STATE_MAGIC = 0x5447_4353; // "TGCS"
    private static final int STATE_VERSION = 1;
    private static final int INSTRUCTIONS_PER_FRAME = 500_000;
    private static final int EVENT_VI_AUDIO_SLICE = 0;
    private static final int FRAME_SLICES = 15;

    private final EventScheduler scheduler = new EventScheduler(8);
    private final EventScheduler.Handler eventHandler = this::onScheduledEvent;
    private long schedulerCycle;
    private int currentSliceIndex;
    private int currentTotalHalfLines;
    private int currentSliceCycles;

    private final GameCubeFirmware firmware;
    private final GameCubeDisc disc;
    private final GameCubeDsp dsp = new GameCubeDsp();
    private final GameCubeThpHle thpVideo = new GameCubeThpHle();
    private final GameCubeDvd dvd;
    private final GameCubeMemoryCard memoryCard = new GameCubeMemoryCard(0);
    private final GameCubeMemoryCard memoryCardB = new GameCubeMemoryCard(1);
    private final GameCubeMemory memory;
    private final FlipperGpu gpu;
    private final GekkoCpu cpu;
    private final GameCubeAudio audio;
    private final DeveloperDiagnostics.Collector diagnostics = new DeveloperDiagnostics.Collector();
    private final int[] framebuffer = new int[WIDTH * HEIGHT];
    private GameCubeDvd.DolLoadResult loadResult = new GameCubeDvd.DolLoadResult(false, 0, 0, "");
    private int frameCounter;
    private boolean componentTiming;
    private long audioAdvanceNanos;
    private long videoPresentNanos;

    public GameCubeConsole(RomImage rom, Path firmwareDirectory) throws IOException {
        super(rom, ConsoleType.GAMECUBE, WIDTH, HEIGHT);
        this.firmware = GameCubeFirmware.inspect(firmwareDirectory);
        this.disc = GameCubeDisc.parse(rom);
        this.dvd = new GameCubeDvd(rom, disc);
        this.memory = new GameCubeMemory(dsp, dvd, memoryCard, memoryCardB);
        this.gpu = new FlipperGpu(memory);
        this.gpu.attachDiagnostics(diagnostics);
        this.memory.attachGpu(gpu);
        this.audio = new GameCubeAudio(memory, dsp);
        this.dsp.attachAudio(audio);
        this.memory.attachAudio(audio);
        this.cpu = new GekkoCpu(memory);
        reset();
    }

    public GameCubeFirmware firmware() { return firmware; }
    public GameCubeDisc disc() { return disc; }
    public GameCubeMemory memory() { return memory; }
    public FlipperGpu gpu() { return gpu; }
    public GameCubeAudio gcAudio() { return audio; }
    public GekkoCpu cpu() { return cpu; }
    public org.example.touemu.core.JitStats.Snapshot jitStats() { return cpu.jitStats(); }
    public GameCubeDsp dsp() { return dsp; }
    public GameCubeThpHle thpVideo() { return thpVideo; }
    public GameCubeDvd dvd() { return dvd; }
    public GameCubeMemoryCard memoryCard() { return memoryCard; }
    public GameCubeMemoryCard memoryCardB() { return memoryCardB; }
    public GameCubeDvd.DolLoadResult loadResult() { return loadResult; }
    public GameCubeController port(int portOneBased) { return memory.controller(portOneBased); }

    public void setGraphicsQuality(int internalScale, boolean textureFiltering, boolean antiAliasing) {
        FlipperGlBackend gl = gpu.glBackend();
        if (gl != null) {
            gl.setQuality(internalScale, textureFiltering, antiAliasing);
        }
    }

    @Override
    public void close() {
        gpu.attachGlBackend(null);
        thpVideo.close();
        dvd.close();
    }

    @Override public Input input() { return memory.controller(1); }
    @Override public Input secondInput() { return memory.controller(2); }

    @Override public BootRom bootRom() { return BootRom.notRequired(); }

    @Override
    public double frameRate() {
        return disc.region() == GameCubeFirmware.Region.EUR ? 50.0 : 60_000.0 / 1001.0;
    }

    @Override public ExperimentalAudio audio() { return audio; }
    @Override protected int batterySize() { return memoryCard.size(); }
    @Override public byte[] batteryData() { return memoryCard.snapshot(); }
    @Override public void restoreBatteryData(byte[] data) { memoryCard.restore(data); }
    @Override public boolean supportsSnapshots() { return true; }

    @Override
    public byte[] captureState() {
        StateCodec.Writer w = new StateCodec.Writer(STATE_MAGIC, STATE_VERSION, 131_072);
        w.writeInt(frameCounter);
        cpu.saveState(w);
        memory.saveState(w);
        dsp.saveState(w);
        w.writeSparseBytes(memoryCard.snapshot());
        w.writeSparseInts(framebuffer, 0xFF000000);
        return w.toByteArray();
    }

    @Override
    public void restoreState(byte[] data) {
        StateCodec.Reader rd = new StateCodec.Reader(data, STATE_MAGIC, STATE_VERSION);
        frameCounter = rd.readInt();
        cpu.loadState(rd);
        memory.loadState(rd);
        dsp.loadState(rd);
        byte[] card = new byte[memoryCard.size()];
        rd.readSparseBytes(card);
        memoryCard.restore(card);
        rd.readSparseInts(framebuffer, 0xFF000000);
        audio.resetAudio();
        rd.finish();
    }

    @Override
    public void reset() {
        frameCounter = 0;
        scheduler.clear();
        schedulerCycle = 0;
        audio.resetAudio();
        memory.reset();
        gpu.reset();
        thpVideo.reset();
        memory.setIplRom(firmware.iplBytes(disc.region()));
        try {
            loadResult = dvd.bootIntoMemory(memory);
        } catch (IOException e) {
            loadResult = new GameCubeDvd.DolLoadResult(false, 0, 0, "Erro ao carregar DOL: " + e.getMessage());
        }
        cpu.reset(loadResult.loaded() ? loadResult.entryPoint() : 0x8000_3100, !loadResult.loaded());
        renderDiagnosticScreen();
    }

    @Override
    public int step() {
        return cpu.step();
    }

    public void setComponentTiming(boolean enabled) {
        componentTiming = enabled;
        audioAdvanceNanos = 0;
        videoPresentNanos = 0;
        gpu.setTimingEnabled(enabled);
    }

    public long takeAudioAdvanceNanos() {
        long nanos = audioAdvanceNanos;
        audioAdvanceNanos = 0;
        return nanos;
    }

    public long takeVideoRenderNanos() {
        long nanos = videoPresentNanos + gpu.takeRenderNanos();
        videoPresentNanos = 0;
        return nanos;
    }

    public long cpuStateHash() {
        return cpu.stateHash();
    }

    private void onScheduledEvent(int eventId, long ts) {
        if (eventId == EVENT_VI_AUDIO_SLICE) {
            dvd.tickSlice(memory);
            dsp.tickSlice(memory);
            memory.tickExiSlice();
            memory.advanceViLine((currentSliceIndex * currentTotalHalfLines) / FRAME_SLICES, currentTotalHalfLines);
            if (currentSliceIndex + 1 < FRAME_SLICES) {
                scheduler.schedule(EVENT_VI_AUDIO_SLICE, ts + currentSliceCycles);
            }
        }
    }

    @Override
    public void runFrame() {
        frameCounter++;
        diagnostics.beginFrame(frameCounter);
        memory.pollControllers();
        int totalHalfLines = disc.region() == GameCubeFirmware.Region.EUR ? 625 : 525;
        if (!cpu.isHalted()) {
            int perSlice = INSTRUCTIONS_PER_FRAME / FRAME_SLICES;
            currentTotalHalfLines = totalHalfLines;
            currentSliceCycles = perSlice;
            scheduler.clear();
            long frameStartCycle = schedulerCycle;
            scheduler.schedule(EVENT_VI_AUDIO_SLICE, frameStartCycle);
            for (int s = 0; s < FRAME_SLICES && !cpu.isHalted(); s++) {
                currentSliceIndex = s;
                schedulerCycle = frameStartCycle + (long) s * perSlice;
                scheduler.dispatchDue(schedulerCycle, eventHandler);
                cpu.runSlice(perSlice);
                if (componentTiming) {
                    long ta = System.nanoTime();
                    audio.tickSlice(frameRate(), FRAME_SLICES);
                    audioAdvanceNanos += System.nanoTime() - ta;
                } else {
                    audio.tickSlice(frameRate(), FRAME_SLICES);
                }
            }
            schedulerCycle = frameStartCycle + (long) FRAME_SLICES * perSlice;
        } else {
            memory.advanceViLine(0, totalHalfLines);
            if (componentTiming) {
                long ta = System.nanoTime();
                audio.tickFrame(frameRate());
                audioAdvanceNanos += System.nanoTime() - ta;
            } else {
                audio.tickFrame(frameRate());
            }
        }
        int xfb = memory.xfbPhysicalAddress();
        if (xfb != 0) {
            if (componentTiming) {
                long tv = System.nanoTime();
                if (!gpu.presentGpuXfb(xfb, framebuffer, WIDTH, HEIGHT)) {
                    FlipperGlBackend gl = gpu.glBackend();
                    if (gl == null || !gl.presentXfbYuy2Gpu(memory.mem1Raw(), xfb, framebuffer, WIDTH, HEIGHT)) {
                        presentXfbYuy2(xfb);
                    }
                }
                videoPresentNanos += System.nanoTime() - tv;
            } else {
                if (!gpu.presentGpuXfb(xfb, framebuffer, WIDTH, HEIGHT)) {
                    FlipperGlBackend gl = gpu.glBackend();
                    if (gl == null || !gl.presentXfbYuy2Gpu(memory.mem1Raw(), xfb, framebuffer, WIDTH, HEIGHT)) {
                        presentXfbYuy2(xfb);
                    }
                }
            }
        } else if (frameCounter == 1) {
            renderDiagnosticScreen();
        }
    }

    @Override public int read8(int address) { return memory.read8(address); }
    @Override public void write8(int address, int value) { memory.write8(address, value); }

    @Override
    public void copyArgbTo(int[] destination) {
        System.arraycopy(framebuffer, 0, destination, 0, Math.min(framebuffer.length, destination.length));
    }

    @Override public boolean isDeveloperDiagnosticsEnabled() { return diagnostics.isEnabled(); }
    @Override public void setDeveloperDiagnosticsEnabled(boolean enabled) { diagnostics.setEnabled(enabled); }
    @Override public java.util.List<DeveloperDiagnostics.LogEntry> recentDiagnosticLog() { return diagnostics.recentLog(); }
    @Override public java.util.List<DeveloperDiagnostics.UnsupportedStat> unsupportedCounters() { return diagnostics.unsupportedStats(); }
    @Override public java.util.List<DeveloperDiagnostics.TextureInfo> capturedTextures() { return diagnostics.capturedTextures(); }
    @Override public java.util.List<DeveloperDiagnostics.DrawCallInfo> frameDrawCalls() { return diagnostics.frameDrawCalls(); }
    @Override public int drawCallDebugLimit() { return diagnostics.drawCallLimit(); }
    @Override public void setDrawCallDebugLimit(int limit) { diagnostics.setDrawCallLimit(limit); }
    @Override public void clearDiagnosticCounters() { diagnostics.clear(); }

    @Override
    public DeveloperDiagnostics.BootStatus diagnosticBootStatus() {
        String stage;
        if (!loadResult.loaded()) {
            stage = "Falha/aguardando carga do DOL (" + loadResult.note() + ")";
        } else if (cpu.isHalted()) {
            stage = "CPU parada (halted / OSPanic)";
        } else if (memory.xfbPhysicalAddress() != 0 && gpu.efbCopies() > 0) {
            stage = "Vídeo ativo em tela (GX + EFB→XFB + VI)";
        } else if (gpu.drawCallCount() > 0) {
            stage = "GX FIFO desenhando (aguardando EFB→XFB)";
        } else if (dvd.dmaReadCount() > 0) {
            stage = "Carregando arquivos do disco via DVD DMA";
        } else {
            stage = "Boot inicial PowerPC Gekko";
        }
        String cpuState = cpu.isHalted() ? "Parada (halted)" : "Executando";
        String extra = String.format(
                "Formato=%s | DVD DMAs=%d | ARAM DMAs=%d | Draws=%d | Tris=%d | EFB→XFB=%d | XFB=0x%08X | DSP ROM=%s",
                disc.format(), dvd.dmaReadCount(), dsp.arDmaTransfers(), gpu.drawCallCount(),
                gpu.trianglesDrawn(), gpu.efbCopies(), memory.xfbPhysicalAddress(),
                firmware.hasDspRoms() ? "presente" : "HLE");
        return new DeveloperDiagnostics.BootStatus(
                "Nintendo GameCube", stage, cpuState,
                String.format("0x%08X", cpu.pc()),
                String.format("0x%08X", cpu.lr()),
                diagnostics.lastCall(),
                cpu.executedInstructions(),
                1,
                extra);
    }

    @Override
    public String firmwareSummary() {
        GameCubeFirmware.Entry matched = firmware.entry(disc.region());
        String warnLine = disc.formatWarning().isEmpty() ? "" : (disc.formatWarning() + "\n");
        return "Nintendo GameCube (Experimental — Marco 3: Gekko PowerPC/FPU, Memória, DVD, MemCard A/B e GPU Flipper)\n"
                + "Formato: " + disc.format()
                + " | Game ID: " + disc.gameId()
                + " | Região: " + disc.region()
                + " | Título: " + disc.title() + "\n"
                + warnLine
                + "Offsets: DOL=0x" + Long.toHexString(disc.dolOffset())
                + " | FST=0x" + Long.toHexString(disc.fstOffset()) + " (" + disc.fstSize() + " B)\n"
                + "Carregamento: " + loadResult.note() + "\n"
                + "Execução: Gekko=" + cpu.executedInstructions() + " instr (PC=0x"
                + Integer.toHexString(cpu.pc()) + ") | DVD DMAs=" + dvd.dmaReadCount()
                + " | ARAM DMAs=" + dsp.arDmaTransfers() + " | MemCard 512 KiB (Slots A e B)\n"
                + "Flipper: draws=" + gpu.drawCallCount() + " | tris=" + gpu.trianglesDrawn()
                + " | EFB→XFB=" + gpu.efbCopies() + "\n"
                + "Áudio DSP/AI: " + audio.aiSampleRate() + " Hz | AI DMAs=" + audio.dmaCompletedTransfers() + "\n"
                + "Controles: 4 portas Joybus (P1 conectado) | MemCard 512 KiB (Slots A e B)\n"
                + "IPL da região (" + disc.region() + "): " + matched.detail() + "\n"
                + firmware.summary();
    }

    /** Converts GameCube External Framebuffer (XFB, YCbYCr / YUY2 4:2:2) into ARGB8888. */
    private void presentXfbYuy2(int xfbPhys) {
        byte[] mem1 = memory.mem1Raw();
        int rowBytes = WIDTH * 2;
        if (xfbPhys + rowBytes * HEIGHT > mem1.length) return;
        for (int y = 0; y < HEIGHT; y++) {
            int rowOff = xfbPhys + y * rowBytes;
            int dstRow = y * WIDTH;
            for (int x = 0; x < WIDTH; x += 2) {
                int off = rowOff + x * 2;
                int y0 = mem1[off] & 0xFF;
                int cb = (mem1[off + 1] & 0xFF) - 128;
                int y1 = mem1[off + 2] & 0xFF;
                int cr = (mem1[off + 3] & 0xFF) - 128;
                framebuffer[dstRow + x] = yuvToArgb(y0, cb, cr);
                framebuffer[dstRow + x + 1] = yuvToArgb(y1, cb, cr);
            }
        }
    }

    private static int yuvToArgb(int y, int cb, int cr) {
        int c = y - 16;
        int r = clamp8((298 * c + 409 * cr + 128) >> 8);
        int g = clamp8((298 * c - 100 * cb - 208 * cr + 128) >> 8);
        int b = clamp8((298 * c + 516 * cb + 128) >> 8);
        return 0xFF00_0000 | (r << 16) | (g << 8) | b;
    }

    private static int clamp8(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    private void renderDiagnosticScreen() {
        Arrays.fill(framebuffer, 0xFF16142A);
        fillRect(24, 24, 592, 432, 0xFF231F44);
        fillRect(24, 24, 592, 56, 0xFF6A5ACD);
        int badgeColor = loadResult.loaded() ? 0xFF4CAF50
                : (firmware.hasRegion(disc.region()) ? 0xFF66BB6A : 0xFFFFCA28);
        fillRect(64, 220, 512, 24, badgeColor);
    }

    private void fillRect(int x, int y, int w, int h, int argb) {
        int x1 = Math.min(WIDTH, x + w);
        int y1 = Math.min(HEIGHT, y + h);
        for (int py = Math.max(0, y); py < y1; py++) {
            Arrays.fill(framebuffer, py * WIDTH + Math.max(0, x), py * WIDTH + x1, argb);
        }
    }
}
