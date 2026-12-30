// SPDX-License-Identifier: MIT
package org.emu.gamecube;

import org.emu.core.BootRom;
import org.emu.core.ConsoleClock;
import org.emu.core.ConsoleType;
import org.emu.core.DeveloperDiagnostics;
import org.emu.core.EventScheduler;
import org.emu.core.ExperimentalAudio;
import org.emu.core.ExperimentalConsole;
import org.emu.core.Input;
import org.emu.core.RomImage;
import org.emu.core.StateCodec;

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
    private static final int STATE_VERSION = 3;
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
    private final DeveloperDiagnostics.StallDetector stallDetector = new DeveloperDiagnostics.StallDetector();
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
        this.audio.attachDvd(dvd);
        this.dsp.attachAudio(audio);
        this.memory.attachAudio(audio);
        this.cpu = new GekkoCpu(memory);
        this.cpu.setStallDetector(stallDetector);
        reset();
    }

    public GameCubeFirmware firmware() { return firmware; }
    public GameCubeDisc disc() { return disc; }
    public GameCubeMemory memory() { return memory; }
    public FlipperGpu gpu() { return gpu; }
    public GameCubeAudio gcAudio() { return audio; }
    public GekkoCpu cpu() { return cpu; }
    public org.emu.core.JitStats.Snapshot jitStats() { return cpu.jitStats(); }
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
        cpu.closeJit();
        gpu.attachGlBackend(null);
        thpVideo.close();
        dvd.close();
    }

    @Override public Input input() { return memory.controller(1); }
    @Override public Input secondInput() { return memory.controller(2); }

    @Override public BootRom bootRom() { return BootRom.notRequired(); }

    @Override
    public double frameRate() {
        return disc.region() == GameCubeFirmware.Region.EUR
                ? ConsoleClock.GAMECUBE_PAL_FPS : ConsoleClock.GAMECUBE_NTSC_FPS;
    }

    private volatile int emulatedCpuClockPercent = ConsoleClock.DEFAULT_CLOCK_PERCENT;

    @Override
    public long effectiveCycleCount() {
        return cpu.totalCpuCycles();
    }

    @Override
    public boolean supportsEmulatedCpuClockOverride() {
        return true;
    }

    @Override
    public int emulatedCpuClockPercent() {
        return emulatedCpuClockPercent;
    }

    @Override
    public void setEmulatedCpuClockPercent(int percent) {
        this.emulatedCpuClockPercent = ConsoleClock.clampClockPercent(percent);
    }

    @Override
    public double configuredCpi() {
        return ConsoleClock.gameCubeCpi();
    }

    public ConsoleClock.Spec clockSpec() {
        return ConsoleClock.gameCube(disc.region() == GameCubeFirmware.Region.EUR, emulatedCpuClockPercent);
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

    // Cumulative per-frame timing breakdown for Diagnostic Report v2 (Marco A4)
    private long v2FramesSampled;
    private long v2PresentedFrames;
    private long v2CpuJitNanos;
    private long v2CpuInterpNanos;
    private long v2GpuCmdNanos;
    private long v2EfbCopyNanos;
    private long v2PresentNanos;
    private long v2AudioNanos;
    private long v2DevModeNanos;
    private long v2TotalFrameNanos;

    @Override
    public void reset() {
        frameCounter = 0;
        v2FramesSampled = 0;
        v2PresentedFrames = 0;
        v2CpuJitNanos = v2CpuInterpNanos = v2GpuCmdNanos = v2EfbCopyNanos = 0L;
        v2PresentNanos = v2AudioNanos = v2DevModeNanos = v2TotalFrameNanos = 0L;
        diagnostics.markSessionStart();
        stallDetector.reset();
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
        long frameT0 = System.nanoTime();
        frameCounter++;
        long devT0 = diagnostics.isEnabled() ? System.nanoTime() : 0L;
        diagnostics.beginFrame(frameCounter);
        if (devT0 != 0L) diagnostics.addOverheadNanos(System.nanoTime() - devT0);
        memory.pollControllers();
        boolean pal = disc.region() == GameCubeFirmware.Region.EUR;
        ConsoleClock.Spec clock = clockSpec();
        cpu.setCpi(clock.cpi());
        int totalHalfLines = pal ? 625 : 525;
        int frameInstructions = clock.instructionsPerFrame();
        long frameAudioNs = 0L;
        if (!cpu.isHalted()) {
            int baseSlice = frameInstructions / FRAME_SLICES;
            int remainder = frameInstructions - baseSlice * FRAME_SLICES;
            currentTotalHalfLines = totalHalfLines;
            currentSliceCycles = baseSlice;
            scheduler.clear();
            long frameStartCycle = schedulerCycle;
            scheduler.schedule(EVENT_VI_AUDIO_SLICE, frameStartCycle);
            for (int s = 0; s < FRAME_SLICES && !cpu.isHalted(); s++) {
                currentSliceIndex = s;
                schedulerCycle = frameStartCycle + (long) s * baseSlice;
                scheduler.dispatchDue(schedulerCycle, eventHandler);
                int sliceInsns = (s == FRAME_SLICES - 1) ? (baseSlice + remainder) : baseSlice;
                cpu.runSlice(sliceInsns, s == FRAME_SLICES - 1);
                long ta = System.nanoTime();
                audio.tickSlice(frameRate(), FRAME_SLICES);
                long dta = System.nanoTime() - ta;
                frameAudioNs += dta;
                if (componentTiming) audioAdvanceNanos += dta;
            }
            schedulerCycle = frameStartCycle + frameInstructions;
        } else {
            cpu.advanceIdleCycles(clock.cyclesPerFrame());
            memory.advanceViLine(0, totalHalfLines);
            long ta = System.nanoTime();
            audio.tickFrame(frameRate());
            long dta = System.nanoTime() - ta;
            frameAudioNs += dta;
            if (componentTiming) audioAdvanceNanos += dta;
        }
        int xfb = memory.xfbPhysicalAddress();
        long framePresentNs = 0L;
        if (xfb != 0) {
            long tv = System.nanoTime();
            if (!gpu.presentGpuXfb(xfb, framebuffer, WIDTH, HEIGHT)) {
                FlipperGlBackend gl = gpu.glBackend();
                if (gl == null || !gl.presentXfbYuy2Gpu(memory.mem1Raw(), xfb, framebuffer, WIDTH, HEIGHT)) {
                    presentXfbYuy2(xfb);
                }
            }
            framePresentNs = System.nanoTime() - tv;
            if (componentTiming) videoPresentNanos += framePresentNs;
            v2PresentedFrames++;
        } else if (frameCounter == 1) {
            renderDiagnosticScreen();
            v2PresentedFrames++;
        }
        if (diagnostics.isEnabled()) {
            long td = System.nanoTime();
            stallDetector.observeFrame(
                    cpu.recentPcs(), cpu.pc(), frameRate(),
                    cpu.isHalted(), cpu.isHalted() ? "CPU parada (halted / OSPanic)" : "",
                    GameCubeMemory::describeAddress);
            diagnostics.addOverheadNanos(System.nanoTime() - td);
        }
        long frameTotalNs = System.nanoTime() - frameT0;
        long cJit = cpu.takeCpuJitNanos();
        long cInt = cpu.takeCpuInterpNanos();
        long efbCopy = gpu.takeEfbCopyNanos();
        long gpuRender = gpu.takeV2RenderNanos();
        long devOv = diagnostics.takeOverheadNanos();
        long gpuCmd = Math.max(0L, gpuRender - efbCopy - devOv);
        long nestedInCpu = gpuCmd + efbCopy + devOv;
        long cpuSum = cJit + cInt;
        if (cpuSum > 0L && nestedInCpu > 0L) {
            long ded = Math.min(cpuSum, nestedInCpu);
            long dedJit = (cJit * ded) / cpuSum;
            cJit = Math.max(0L, cJit - dedJit);
            cInt = Math.max(0L, cInt - (ded - dedJit));
        }
        v2FramesSampled++;
        v2CpuJitNanos += cJit;
        v2CpuInterpNanos += cInt;
        v2GpuCmdNanos += gpuCmd;
        v2EfbCopyNanos += efbCopy;
        v2PresentNanos += framePresentNs;
        v2AudioNanos += frameAudioNs;
        v2DevModeNanos += devOv;
        v2TotalFrameNanos += frameTotalNs;
    }

    @Override public int read8(int address) { return memory.read8(address); }
    @Override public void write8(int address, int value) { memory.write8(address, value); }

    @Override
    public void copyArgbTo(int[] destination) {
        int n = Math.min(framebuffer.length, destination.length);
        for (int i = 0; i < n; i++) {
            destination[i] = framebuffer[i] | 0xFF00_0000;
        }
    }

    @Override public boolean isDeveloperDiagnosticsEnabled() { return diagnostics.isEnabled(); }
    @Override
    public void setDeveloperDiagnosticsEnabled(boolean enabled) {
        diagnostics.setEnabled(enabled);
        cpu.setDiagnosticTracing(enabled);
        if (!enabled) {
            stallDetector.reset();
        }
    }
    @Override public java.util.List<DeveloperDiagnostics.LogEntry> recentDiagnosticLog() { return diagnostics.recentLog(); }
    @Override public java.util.List<DeveloperDiagnostics.UnsupportedStat> unsupportedCounters() { return diagnostics.unsupportedStats(); }
    @Override public java.util.List<DeveloperDiagnostics.TextureInfo> capturedTextures() { return diagnostics.capturedTextures(); }
    @Override public java.util.List<DeveloperDiagnostics.DrawCallInfo> frameDrawCalls() { return diagnostics.frameDrawCalls(); }
    @Override public int drawCallDebugLimit() { return diagnostics.drawCallLimit(); }
    @Override public void setDrawCallDebugLimit(int limit) { diagnostics.setDrawCallLimit(limit); }
    @Override
    public void clearDiagnosticCounters() {
        diagnostics.clear();
        cpu.clearDiagnosticTrace();
        stallDetector.reset();
    }

    @Override
    public DeveloperDiagnostics.StallInfo diagnosticStallInfo() {
        return stallDetector.latest();
    }

    @Override
    public DeveloperDiagnostics.InputDeviceState diagnosticInputDeviceState() {
        GameCubeController p1 = memory.controller(1);
        String gameSeen = memory.hasGameReadSi()
                ? GameCubeMemory.decodeSiButtons(memory.lastGameReadSiInBufH(), memory.lastGameReadSiInBufL())
                : "(jogo ainda não leu SI_C0INBUF nem enviou Joybus 0x40)";
        String extra = String.format(java.util.Locale.ROOT,
                "INBUFH=%d | INBUFL=%d | Joybus0x40=%d | SiBuf=%d | SI_POLL=0x%08X | SI_COMCSR=0x%08X | SI_SR=0x%08X",
                memory.siGameReadInBufHCount(), memory.siGameReadInBufLCount(),
                memory.siJoybusPollCount(), memory.siBufferReadCount(),
                memory.siPollReg(), memory.siComCsrReg(), memory.siSrReg());
        return new DeveloperDiagnostics.InputDeviceState(
                memory.siTotalGameReadCount(),
                memory.siPollCount(),
                p1.describeLogicalButtons(),
                gameSeen,
                p1.describeAnalogs(),
                extra);
    }

    @Override
    public DeveloperDiagnostics.ReportSnapshot diagnosticReportSnapshot() {
        int[] pcs = cpu.recentPcs();
        String cpuState = cpu.isHalted() ? "Parada" : "Executando";
        var pcHist = java.util.List.of(new DeveloperDiagnostics.PcHistory(
                "Gekko CPU (Principal)", 0, cpuState, cpu.pc(), pcs));
        int sr = memory.piIntsr();
        int mr = memory.piIntmr();
        boolean ee = (cpu.msr() & (1 << 15)) != 0;
        java.util.List<DeveloperDiagnostics.InterruptCounter> irqs = java.util.List.of(
                gcIrq("VI", 8, sr, mr, ee),
                gcIrq("SI", 3, sr, mr, ee),
                gcIrq("EXI", 4, sr, mr, ee),
                gcIrq("DI", 2, sr, mr, ee),
                gcIrq("AI", 5, sr, mr, ee),
                gcIrq("DSP", 6, sr, mr, ee),
                gcIrq("PE_TOKEN", 9, sr, mr, ee),
                gcIrq("PE_FINISH", 10, sr, mr, ee),
                gcIrq("CP", 11, sr, mr, ee),
                new DeveloperDiagnostics.InterruptCounter(
                        "DEC (0x900)", cpu.decIrqGenerated(), cpu.decIrqServiced(),
                        cpu.isDecPending(), ee && memory.read32(0x8000_0900) != 0)
        );
        var threads = java.util.List.of(new DeveloperDiagnostics.ThreadWaitInfo(
                0, "Gekko Main", cpuState, cpu.pc(), cpu.lr(), cpu.executedInstructions(),
                cpu.isHalted() ? "CPU parada (halted)" : (ee ? "MSR_EE=1 (IRQs ativas)" : "MSR_EE=0 (IRQs mascaradas)"),
                pcs));
        return new DeveloperDiagnostics.ReportSnapshot(
                diagnostics.uptimeMillis(),
                frameCounter,
                frameRate(),
                diagnosticBootStatus(),
                pcHist,
                cpu.instructionHistogram(),
                irqs,
                diagnosticInputDeviceState(),
                dvd.diagnosticStatus(),
                true,
                cpu.timeBase(),
                cpu.dec(),
                0L,
                threads,
                diagnostics.servicesCalledStats(),
                diagnostics.unsupportedStats(),
                stallDetector.latest(),
                diagnostics.recentLog());
    }

    @Override
    public java.util.List<DeveloperDiagnostics.FramebufferSnapshot> captureDiagnosticFramebuffers() {
        int[] xfbCopy = framebuffer.clone();
        double xfbLuma = DeveloperDiagnostics.meanLuminance(xfbCopy, WIDTH, HEIGHT);
        int[] efbCopy = gpu.captureInternalEfbArgb();
        double efbLuma = DeveloperDiagnostics.meanLuminance(efbCopy, FlipperGpu.EFB_WIDTH, FlipperGpu.EFB_HEIGHT);
        return java.util.List.of(
                new DeveloperDiagnostics.FramebufferSnapshot(
                        "XFB (saída VI)", "xfb.png", WIDTH, HEIGHT, xfbCopy, xfbLuma),
                new DeveloperDiagnostics.FramebufferSnapshot(
                        "Framebuffer interno (EFB)", "framebuffer_interno.png",
                        FlipperGpu.EFB_WIDTH, FlipperGpu.EFB_HEIGHT, efbCopy, efbLuma));
    }

    @Override
    public DeveloperDiagnostics.ReportV2Extras diagnosticV2Extras() {
        long f = Math.max(1L, v2FramesSampled);
        double div = f * 1_000_000.0;
        var breakdown = new DeveloperDiagnostics.FrameTimeBreakdown(
                v2CpuJitNanos / div,
                v2CpuInterpNanos / div,
                v2GpuCmdNanos / div,
                0.0,
                0.0,
                v2EfbCopyNanos / div,
                v2PresentNanos / div,
                v2AudioNanos / div,
                v2DevModeNanos / div,
                v2TotalFrameNanos / div,
                v2FramesSampled);
        var jitMetrics = DeveloperDiagnostics.JitReportMetrics.from(
                cpu.jitStats(),
                org.emu.core.HleMemOpsConfig.gcMemOps(),
                org.emu.core.HleMemOpsConfig.gcMemBytes(),
                org.emu.core.HleMemOpsConfig.gcCacheOps());
        double ipf = frameCounter > 0 ? ((double) cpu.executedInstructions() / frameCounter) : 0.0;
        String cpuState = cpu.isHalted() ? "Parada" : "Executando";
        boolean ee = (cpu.msr() & (1 << 15)) != 0;
        var threadProfiles = java.util.List.of(new DeveloperDiagnostics.ThreadPerfProfile(
                0, "Gekko Main", cpuState, ipf, cpu.executedInstructions(),
                cpu.isHalted() ? 100.0 : 0.0, 0.0,
                cpu.isHalted() ? "halted" : (ee ? "IRQs ativas" : "IRQs mascaradas"),
                cpu.topPcRegions(20)));
        double upSec = Math.max(0.001, diagnostics.uptimeMillis() / 1000.0);
        double effMips = (cpu.totalCpuCycles() / 1_000_000.0) / upSec;
        double presFps = v2PresentedFrames / upSec;
        double speedPct = (frameCounter / upSec) * 100.0 / Math.max(1.0, frameRate());
        var videoCounters = new DeveloperDiagnostics.VideoCounters(
                gpu.efbCopies(), gpu.efbToTexCopies(), v2PresentedFrames,
                presFps, speedPct, effMips);
        return new DeveloperDiagnostics.ReportV2Extras(
                diagnostics.isEnabled(), breakdown, jitMetrics, threadProfiles,
                videoCounters, java.util.List.of(), java.util.List.of(),
                emulatedCpuClockPercent, configuredCpi());
    }

    private DeveloperDiagnostics.InterruptCounter gcIrq(String name, int bit, int sr, int mr, boolean ee) {
        int mask = 1 << bit;
        return new DeveloperDiagnostics.InterruptCounter(
                name,
                memory.piIrqGenerated(bit),
                memory.piIrqServiced(bit),
                (sr & mask) != 0,
                ee && (mr & mask) != 0);
    }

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
        org.emu.core.JitStats.Snapshot js = cpu.jitStats();
        String clockTag = emulatedCpuClockPercent < ConsoleClock.DEFAULT_CLOCK_PERCENT
                ? (" | RelógioCPU=" + emulatedCpuClockPercent + "%") : "";
        String extra = String.format(java.util.Locale.ROOT,
                "Formato=%s | DVD DMAs=%d | ARAM DMAs=%d | Draws=%d | Tris=%d | EFB→XFB=%d | XFB=0x%08X | DSP ROM=%s | JIT[blk=%d, comp=%d, evict=%d, col=%d, super=%d, %.1f/%.0fMiB]%s",
                disc.format(), dvd.dmaReadCount(), dsp.arDmaTransfers(), gpu.drawCallCount(),
                gpu.trianglesDrawn(), gpu.efbCopies(), memory.xfbPhysicalAddress(),
                firmware.hasDspRoms() ? "presente" : "HLE",
                js.compiledBlocks(), js.asyncCompletedCompiles(), js.evictedBlocks(),
                js.cacheCollisions(), js.superblocksCompiled(),
                js.codeBudgetUsedMiB(), js.codeBudgetMaxMiB(), clockTag);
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
