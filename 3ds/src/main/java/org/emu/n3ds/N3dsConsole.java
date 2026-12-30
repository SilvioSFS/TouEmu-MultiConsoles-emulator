// SPDX-License-Identifier: MIT
package org.emu.n3ds;

import org.emu.core.BootRom;
import org.emu.core.ConsoleClock;
import org.emu.core.ConsoleType;
import org.emu.core.DeveloperDiagnostics;
import org.emu.core.ExperimentalAudio;
import org.emu.core.ExperimentalConsole;
import org.emu.core.Input;
import org.emu.core.RomImage;
import org.emu.core.StateCodec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Nintendo 3DS experimental console — Milestone 2 (ARM11 MPCore ARMv6K+VFPv2, ARM946E-S,
 * virtual/physical memory, HLE Kernel/SVCs/Services and RomFS/SDMC/SaveData filesystem).
 * PICA200 3D GPU and DSP audio follow in Milestones 3-4.
 */
public final class N3dsConsole extends ExperimentalConsole implements DeveloperDiagnostics.Target {
    public static final int WIDTH = 400;
    public static final int HEIGHT = 480;
    private static final int STATE_MAGIC = 0x5433_4453; // "T3DS"
    private static final int STATE_VERSION = 1;
    private double frameCycleFracRemainder;

    private final N3dsFirmware firmware;
    private final N3dsCartridge cartridge;
    private final N3dsMemory memory = new N3dsMemory();
    private final N3dsFileSystem fileSystem = new N3dsFileSystem();
    private final Pica200Gpu gpu = new Pica200Gpu(memory);
    private final N3dsInput n3dsInput = new N3dsInput();
    private final N3dsMvdVideoHle mvdVideo = new N3dsMvdVideoHle();
    private final N3dsKernelHle kernel = new N3dsKernelHle(memory, fileSystem);
    private final Arm11Jit sharedJit = new Arm11Jit(memory);
    private final DeveloperDiagnostics.Collector diagnostics = new DeveloperDiagnostics.Collector();
    private final DeveloperDiagnostics.StallDetector stallDetector = new DeveloperDiagnostics.StallDetector();
    private final Arm11Cpu[] arm11Cores = {
            new Arm11Cpu(0, memory, kernel, sharedJit),
            new Arm11Cpu(1, memory, kernel, sharedJit)
    };
    private final Arm9Cpu arm9 = new Arm9Cpu(memory);
    private final N3dsDspAudio audio = new N3dsDspAudio(memory);
    private final int[] framebuffer = new int[WIDTH * HEIGHT];
    private N3dsLoader.LoadResult loadResult = new N3dsLoader.LoadResult(false, 0, 0, "");
    private int frameCounter;
    private boolean componentTiming;
    private long audioAdvanceNanos;
    private long videoPresentNanos;

    public N3dsConsole(RomImage rom, Path firmwareDirectory) throws IOException {
        super(rom, ConsoleType.N3DS, WIDTH, HEIGHT);
        this.firmware = N3dsFirmware.inspect(firmwareDirectory);
        this.cartridge = N3dsCartridge.parse(rom, firmware.keys());
        this.kernel.attachGpu(gpu);
        this.kernel.attachDspAudio(audio);
        this.kernel.attachInput(n3dsInput);
        this.kernel.attachMvdVideo(mvdVideo);
        this.kernel.attachDiagnostics(diagnostics);
        this.kernel.attachSharedJit(sharedJit);
        this.kernel.attachMainCore(arm11Cores[0]);
        this.gpu.attachDiagnostics(diagnostics);
        this.arm11Cores[0].setStallDetector(stallDetector);
        this.arm11Cores[0].setTickSink(kernel::advanceTicks);
        reset();
    }

    public N3dsFirmware firmware() { return firmware; }
    public N3dsCartridge cartridge() { return cartridge; }
    public N3dsMemory memory() { return memory; }
    public N3dsFileSystem fileSystem() { return fileSystem; }
    public Pica200Gpu gpu() { return gpu; }
    public N3dsDspAudio dspAudio() { return audio; }
    public N3dsInput n3dsInput() { return n3dsInput; }
    public N3dsMvdVideoHle mvdVideo() { return mvdVideo; }
    public N3dsKernelHle kernel() { return kernel; }
    public Arm11Cpu arm11(int core) { return arm11Cores[core]; }
    public Arm9Cpu arm9() { return arm9; }
    public org.emu.core.JitStats.Snapshot jitStats() { return arm11Cores[0].jitStats(); }
    public N3dsLoader.LoadResult loadResult() { return loadResult; }

    public void setGraphicsQuality(int internalScale, boolean textureFiltering, boolean antiAliasing) {
        Pica200GlBackend gl = gpu.glBackend();
        if (gl != null) {
            gl.setQuality(internalScale, textureFiltering, antiAliasing);
        }
    }

    @Override
    public void close() {
        sharedJit.close();
        gpu.attachGlBackend(null);
        mvdVideo.close();
        fileSystem.close();
    }

    public Pica200Gpu.Stereo3DMode stereo3DMode() { return gpu.stereoMode(); }
    public void setStereo3DMode(Pica200Gpu.Stereo3DMode mode) {
        gpu.setStereoMode(mode);
        float slider = gpu.stereoMode() == Pica200Gpu.Stereo3DMode.OFF ? 0.0f : 1.0f;
        memory.write32(N3dsMemory.SHARED_PAGE + 0x80, Float.floatToRawIntBits(slider));
        if (kernel.hasGspFramebuffer()) {
            presentGspFramebuffers();
        }
    }

    private volatile int emulatedCpuClockPercent = ConsoleClock.DEFAULT_CLOCK_PERCENT;

    @Override public BootRom bootRom() { return BootRom.notRequired(); }
    @Override public double frameRate() { return ConsoleClock.N3DS_FPS; }
    @Override public long effectiveCycleCount() { return kernel.systemTick(); }
    @Override public boolean supportsEmulatedCpuClockOverride() { return true; }
    @Override public int emulatedCpuClockPercent() { return emulatedCpuClockPercent; }
    @Override public void setEmulatedCpuClockPercent(int percent) {
        this.emulatedCpuClockPercent = ConsoleClock.clampClockPercent(percent);
    }
    @Override public double configuredCpi() { return ConsoleClock.n3dsCpi(); }
    public ConsoleClock.Spec clockSpec() { return ConsoleClock.n3ds(emulatedCpuClockPercent); }
    @Override public ExperimentalAudio audio() { return audio; }

    @Override
    protected int batterySize() {
        long declared = cartridge.saveDataSize();
        if (declared > 0) {
            return (int) Math.min(16L * 1024 * 1024, declared);
        }
        return 128 * 1024;
    }

    @Override
    protected int maxLoadBatteryBytes() {
        return Math.min(32 * 1024 * 1024, Math.max(batterySize(), 512 * 1024) + 512 * 1024);
    }

    @Override
    protected boolean validBatterySize(int size) {
        return size >= 0 && size <= maxLoadBatteryBytes();
    }

    /** Creates an initial save container sized to the cartridge's declared ExHeader SaveDataSize. */
    public byte[] initialSaveData() {
        int declared = cartridge.saveDataSize() > 0 ? batterySize() : 0;
        return fileSystem.serializeSaveData(declared);
    }

    @Override
    public byte[] batteryData() {
        if (fileSystem.saveFileCount() == 0) {
            return new byte[0];
        }
        int padTo = cartridge.saveDataSize() > 0 ? batterySize() : 0;
        return fileSystem.serializeSaveData(padTo);
    }

    @Override public void restoreBatteryData(byte[] data) { fileSystem.restoreSaveData(data); }
    @Override public boolean supportsSnapshots() { return true; }

    @Override
    public byte[] captureState() {
        StateCodec.Writer w = new StateCodec.Writer(STATE_MAGIC, STATE_VERSION, 131_072);
        w.writeInt(frameCounter);
        arm11Cores[0].saveState(w);
        arm11Cores[1].saveState(w);
        arm9.saveState(w);
        memory.saveState(w);
        kernel.saveState(w);
        gpu.saveState(w);
        byte[] saveBlob = fileSystem.serializeSaveData();
        w.writeInt(saveBlob.length);
        w.writeBytes(saveBlob);
        w.writeSparseInts(framebuffer, 0xFF000000);
        return w.toByteArray();
    }

    @Override
    public void restoreState(byte[] data) {
        StateCodec.Reader rd = new StateCodec.Reader(data, STATE_MAGIC, STATE_VERSION);
        // Validate completely by staging into a dry pass or relying on Reader's upfront CRC32 check!
        frameCounter = rd.readInt();
        arm11Cores[0].loadState(rd);
        arm11Cores[1].loadState(rd);
        arm9.loadState(rd);
        memory.loadState(rd);
        kernel.loadState(rd);
        gpu.loadState(rd);
        int saveLen = rd.readInt();
        if (saveLen > 0) {
            byte[] saveBlob = new byte[saveLen];
            rd.readBytes(saveBlob);
            fileSystem.restoreSaveData(saveBlob);
        }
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
    private long v2Y2rNanos;
    private long v2DisplayTransferNanos;
    private long v2PresentNanos;
    private long v2AudioNanos;
    private long v2DevModeNanos;
    private long v2TotalFrameNanos;

    @Override
    public void reset() {
        frameCounter = 0;
        frameCycleFracRemainder = 0.0;
        v2FramesSampled = 0;
        v2PresentedFrames = 0;
        v2CpuJitNanos = v2CpuInterpNanos = v2GpuCmdNanos = v2Y2rNanos = 0L;
        v2DisplayTransferNanos = v2PresentNanos = v2AudioNanos = v2DevModeNanos = v2TotalFrameNanos = 0L;
        diagnostics.markSessionStart();
        stallDetector.reset();
        audio.resetAudio();
        memory.reset();
        memory.loadBoot9(firmware.boot9Bytes());
        fileSystem.reset();
        gpu.reset();
        n3dsInput.reset();
        mvdVideo.reset();
        kernel.reset();
        kernel.configureSaveFormatSize(cartridge.saveDataSize());
        kernel.loadSharedFont(firmware.sharedFontBytes());
        float slider = gpu.stereoMode() == Pica200Gpu.Stereo3DMode.OFF ? 0.0f : 1.0f;
        memory.write32(N3dsMemory.SHARED_PAGE + 0x80, Float.floatToRawIntBits(slider));
        try {
            loadResult = N3dsLoader.load(rom(), cartridge, firmware.keys(), memory, fileSystem);
        } catch (IOException e) {
            loadResult = new N3dsLoader.LoadResult(false, 0, 0, "Erro ao carregar executável: " + e.getMessage());
        }
        arm11Cores[0].reset(loadResult.loaded() ? loadResult.entryPoint() : N3dsMemory.CODE_BASE,
                N3dsMemory.STACK_TOP - 0x100, N3dsMemory.TLS_BASE, !loadResult.loaded());
        arm11Cores[1].reset(N3dsMemory.CODE_BASE,
                N3dsMemory.STACK_TOP - 0x4000, N3dsMemory.TLS_BASE + N3dsMemory.TLS_STRIDE, true);
        arm9.reset(N3dsMemory.ARM9_RAM_BASE, true);
        renderDiagnosticScreen();
    }

    @Override
    public int step() {
        int cycles = arm11Cores[0].step();
        if (!arm11Cores[1].isHalted()) arm11Cores[1].step();
        if (!arm9.isHalted()) arm9.step();
        return cycles;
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
        long h = 0xcbf29ce484222325L;
        h = (h ^ arm11Cores[0].stateHash()) * 0x100000001b3L;
        h = (h ^ arm11Cores[1].stateHash()) * 0x100000001b3L;
        return h;
    }

    @Override
    public void runFrame() {
        long frameT0 = System.nanoTime();
        frameCounter++;
        long devT0 = diagnostics.isEnabled() ? System.nanoTime() : 0L;
        diagnostics.beginFrame(frameCounter);
        if (devT0 != 0L) diagnostics.addOverheadNanos(System.nanoTime() - devT0);
        ConsoleClock.Spec clock = clockSpec();
        arm11Cores[0].setCpi(clock.cpi());
        arm11Cores[1].setCpi(clock.cpi());
        double exactCycles = clock.exactCyclesPerFrame() + frameCycleFracRemainder;
        long targetFrameCycles = (long) exactCycles;
        frameCycleFracRemainder = exactCycles - targetFrameCycles;
        long startTick = kernel.systemTick();
        long targetEndTick = startTick + targetFrameCycles;
        int frameInstructions = (int) Math.max(1L, Math.round(targetFrameCycles / clock.cpi()));

        // Push immediate HID update + signal pad events when live user input changed since last frame
        kernel.updateHidIfInputChanged(input());

        long c0InsnsBefore = arm11Cores[0].executedInstructions();
        // Priority-preemptive, core-affinity ARM11 scheduler locked to the exact 268.123480 MHz
        // hardware cycle budget (blocked threads consume zero cycles until signaled or timed out).
        kernel.runFrameScheduler(arm11Cores[0], targetEndTick, clock.cpi());

        if (!arm11Cores[1].isHalted()) {
            arm11Cores[1].runSlice(Math.max(1, frameInstructions / 4), true);
        }
        if (!arm9.isHalted()) {
            for (int i = 0; i < 4096 && !arm9.isHalted(); i++) arm9.step();
        }
        long tailTicks = targetEndTick - kernel.systemTick();
        if (tailTicks > 0L) {
            kernel.advanceTicks(tailTicks);
        }
        kernel.signalVBlank(input());
        long ta = System.nanoTime();
        audio.tickFrame();
        long frameAudioNs = System.nanoTime() - ta;
        if (componentTiming) audioAdvanceNanos += frameAudioNs;

        long framePresentNs = 0L;
        if (kernel.hasGspFramebuffer()) {
            long tv = System.nanoTime();
            presentGspFramebuffers();
            framePresentNs = System.nanoTime() - tv;
            if (componentTiming) videoPresentNanos += framePresentNs;
            v2PresentedFrames++;
        } else if (frameCounter == 1) {
            renderDiagnosticScreen();
            v2PresentedFrames++;
        }
        if (diagnostics.isEnabled()) {
            long td = System.nanoTime();
            Arm11Cpu c0 = arm11Cores[0];
            boolean waiting = c0.isHalted() || (c0.isSleeping() && c0.executedInstructions() == c0InsnsBefore);
            stallDetector.observeFrame(
                    c0.recentPcs(), c0.pc(), frameRate(),
                    waiting, c0.waitReason(),
                    N3dsMemory::describeAddress);
            diagnostics.addOverheadNanos(System.nanoTime() - td);
        }
        // Accumulate non-overlapping Marco A4 per-frame breakdown across Core 0, Core 1 & all worker threads
        long frameTotalNs = System.nanoTime() - frameT0;
        long cJit = arm11Cores[0].takeCpuJitNanos() + arm11Cores[1].takeCpuJitNanos();
        long cInt = arm11Cores[0].takeCpuInterpNanos() + arm11Cores[1].takeCpuInterpNanos();
        for (int i = 0; i < kernel.workerThreadCount(); i++) {
            Arm11Cpu w = kernel.workerThread(i);
            cJit += w.takeCpuJitNanos();
            cInt += w.takeCpuInterpNanos();
        }
        long y2rNs = kernel.takeY2rNanos();
        long xferNs = gpu.takeDisplayTransferNanos();
        long gpuRender = gpu.takeV2RenderNanos();
        long devOv = diagnostics.takeOverheadNanos();
        long gpuCmd = Math.max(0L, gpuRender - xferNs - devOv);
        // Subtract nested SVC work (Y2R, GSP/PICA200, DevMode) from CPU slice wall time
        long nestedInCpu = y2rNs + xferNs + gpuCmd + devOv;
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
        v2Y2rNanos += y2rNs;
        v2DisplayTransferNanos += xferNs;
        v2PresentNanos += framePresentNs;
        v2AudioNanos += frameAudioNs;
        v2DevModeNanos += devOv;
        v2TotalFrameNanos += frameTotalNs;
    }

    @Override public int read8(int address) { return memory.read8(address); }
    @Override public void write8(int address, int value) { memory.write8(address, value); }

    @Override
    public void copyArgbTo(int[] destination) {
        System.arraycopy(framebuffer, 0, destination, 0, Math.min(framebuffer.length, destination.length));
    }

    @Override public boolean isDeveloperDiagnosticsEnabled() { return diagnostics.isEnabled(); }
    @Override
    public void setDeveloperDiagnosticsEnabled(boolean enabled) {
        diagnostics.setEnabled(enabled);
        arm11Cores[0].setDiagnosticTracing(enabled);
        arm11Cores[1].setDiagnosticTracing(enabled);
        memory.setDiagnosticTracing(enabled);
        kernel.setDiagnosticTracing(enabled);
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
        arm11Cores[0].clearDiagnosticTrace();
        arm11Cores[1].clearDiagnosticTrace();
        for (int i = 0; i < kernel.workerThreadCount(); i++) {
            kernel.workerThread(i).clearDiagnosticTrace();
        }
        memory.clearHidReadCounters();
        stallDetector.reset();
    }

    @Override
    public DeveloperDiagnostics.StallInfo diagnosticStallInfo() {
        return stallDetector.latest();
    }

    @Override
    public DeveloperDiagnostics.InputDeviceState diagnosticInputDeviceState() {
        int currentLogicalPad = n3dsInput.buildHidPadWord(input());
        String logical = N3dsInput.decodeHidPadWord(currentLogicalPad);
        String gameSeen = memory.hasGameReadHid()
                ? N3dsInput.decodeHidPadWord(memory.lastGameReadHidPadWord())
                : (n3dsInput.hidWriteCount() > 0
                        ? "(HID escrito " + n3dsInput.hidWriteCount() + "x, mas CPU do jogo ainda não leu 0x10000000)"
                        : "(sem leitura HID ainda)");
        String extra = String.format(java.util.Locale.ROOT,
                "Leituras CPU em HID_SHARED=0x%X (%d) | Escritas HID=%d (idx=%d) | Último pad gravado=0x%08X",
                memory.hidSharedMemAddress(), memory.hidGameReadCount(),
                n3dsInput.hidWriteCount(), n3dsInput.lastWrittenIndex(), n3dsInput.lastWrittenPadWord());
        return new DeveloperDiagnostics.InputDeviceState(
                memory.hidGameReadCount(),
                n3dsInput.hidWriteCount(),
                logical,
                gameSeen,
                n3dsInput.describeAnalogs(),
                extra);
    }

    @Override
    public DeveloperDiagnostics.ReportSnapshot diagnosticReportSnapshot() {
        java.util.List<DeveloperDiagnostics.PcHistory> pcHistories = new java.util.ArrayList<>();
        java.util.List<DeveloperDiagnostics.ThreadWaitInfo> threads = new java.util.ArrayList<>();
        long[] mergedHist = new long[16];

        add3dsThreadSnapshot(arm11Cores[0], pcHistories, threads, mergedHist);
        if (!arm11Cores[1].isHalted() || arm11Cores[1].executedInstructions() > 0) {
            add3dsThreadSnapshot(arm11Cores[1], pcHistories, threads, mergedHist);
        }
        for (int i = 0; i < kernel.workerThreadCount(); i++) {
            add3dsThreadSnapshot(kernel.workerThread(i), pcHistories, threads, mergedHist);
        }

        java.util.List<DeveloperDiagnostics.InstructionFreq> hist = new java.util.ArrayList<>();
        for (int i = 0; i < mergedHist.length; i++) {
            if (mergedHist[i] > 0) {
                hist.add(new DeveloperDiagnostics.InstructionFreq(Arm11Cpu.armBucketLabel(i), mergedHist[i]));
            }
        }
        hist.sort(java.util.Comparator.comparingLong(DeveloperDiagnostics.InstructionFreq::count).reversed());

        return new DeveloperDiagnostics.ReportSnapshot(
                diagnostics.uptimeMillis(),
                frameCounter,
                frameRate(),
                diagnosticBootStatus(),
                pcHistories,
                hist,
                kernel.interruptCounters(),
                diagnosticInputDeviceState(),
                DeveloperDiagnostics.DvdStatus.NONE,
                false,
                0L,
                0,
                kernel.systemTick(),
                threads,
                diagnostics.servicesCalledStats(),
                diagnostics.unsupportedStats(),
                stallDetector.latest(),
                diagnostics.recentLog(),
                kernel.gspQueueStatus());
    }

    @Override
    public java.util.List<DeveloperDiagnostics.FramebufferSnapshot> captureDiagnosticFramebuffers() {
        // 1) Top LCD (400x240) from rows 0..239
        int[] topArgb = new int[400 * 240];
        System.arraycopy(framebuffer, 0, topArgb, 0, topArgb.length);
        double topLuma = DeveloperDiagnostics.meanLuminance(topArgb, 400, 240);

        // 2) Bottom LCD (320x240) from rows 240..479, cols 40..359
        int[] botArgb = new int[320 * 240];
        for (int y = 0; y < 240; y++) {
            System.arraycopy(framebuffer, (240 + y) * WIDTH + 40, botArgb, y * 320, 320);
        }
        double botLuma = DeveloperDiagnostics.meanLuminance(botArgb, 320, 240);

        // 3) PICA200 internal color buffer
        DeveloperDiagnostics.FramebufferSnapshot internalSnap = gpu.captureInternalColorBufferSnapshot();
        return java.util.List.of(
                new DeveloperDiagnostics.FramebufferSnapshot(
                        "Tela superior (LCD 3DS)", "tela_superior.png", 400, 240, topArgb, topLuma),
                new DeveloperDiagnostics.FramebufferSnapshot(
                        "Tela inferior (LCD 3DS)", "tela_inferior.png", 320, 240, botArgb, botLuma),
                internalSnap);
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
                v2Y2rNanos / div,
                v2DisplayTransferNanos / div,
                v2PresentNanos / div,
                v2AudioNanos / div,
                v2DevModeNanos / div,
                v2TotalFrameNanos / div,
                v2FramesSampled);
        var jitMetrics = DeveloperDiagnostics.JitReportMetrics.from(
                arm11Cores[0].jitStats(),
                org.emu.core.HleMemOpsConfig.n3dsMemOps(),
                org.emu.core.HleMemOpsConfig.n3dsMemBytes(),
                0L);
        long nowTick = kernel.systemTick();
        java.util.List<DeveloperDiagnostics.ThreadPerfProfile> profiles = new java.util.ArrayList<>();
        profiles.add(buildThreadProfile(arm11Cores[0], frameCounter, nowTick));
        if (!arm11Cores[1].isHalted() || arm11Cores[1].executedInstructions() > 0) {
            profiles.add(buildThreadProfile(arm11Cores[1], frameCounter, nowTick));
        }
        for (int i = 0; i < kernel.workerThreadCount(); i++) {
            profiles.add(buildThreadProfile(kernel.workerThread(i), frameCounter, nowTick));
        }
        double upSec = Math.max(0.001, diagnostics.uptimeMillis() / 1000.0);
        double effMips = (nowTick / 1_000_000.0) / upSec;
        double presFps = v2PresentedFrames / upSec;
        double speedPct = (frameCounter / upSec) * 100.0 / Math.max(1.0, frameRate());
        var videoCounters = new DeveloperDiagnostics.VideoCounters(
                kernel.y2rConversionCount(), gpu.displayTransferCount(), v2PresentedFrames,
                presFps, speedPct, effMips);
        return new DeveloperDiagnostics.ReportV2Extras(
                diagnostics.isEnabled(), breakdown, jitMetrics, profiles,
                videoCounters, java.util.List.of(), java.util.List.of(),
                emulatedCpuClockPercent, configuredCpi());
    }

    private static DeveloperDiagnostics.ThreadPerfProfile buildThreadProfile(Arm11Cpu cpu, int frames, long nowTick) {
        String state = cpu.isHalted() ? "Parada" : (cpu.isSleeping() ? "Esperando" : "Executando");
        double ipf = frames > 0 ? ((double) cpu.executedInstructions() / frames) : 0.0;
        long lifeTicks = Math.max(1L, nowTick - cpu.createdAtTick());
        long blockedTicks = Math.min(lifeTicks, cpu.totalBlockedTicks(nowTick));
        double blockedPct = (blockedTicks * 100.0) / lifeTicks;
        double blockedMs = blockedTicks / (ConsoleClock.N3DS_CPU_HZ / 1000.0);
        return new DeveloperDiagnostics.ThreadPerfProfile(
                cpu.coreId(), cpu.threadName(), state, ipf, cpu.executedInstructions(),
                blockedPct, blockedMs, cpu.lastBlockedReason(), cpu.topPcRegions(20));
    }

    private static void add3dsThreadSnapshot(
            Arm11Cpu cpu,
            java.util.List<DeveloperDiagnostics.PcHistory> pcHistories,
            java.util.List<DeveloperDiagnostics.ThreadWaitInfo> threads,
            long[] mergedHist) {
        String state = cpu.isHalted() ? "Parada" : (cpu.isSleeping() ? "Esperando" : "Executando");
        int[] pcs = cpu.recentPcs();
        pcHistories.add(new DeveloperDiagnostics.PcHistory(
                cpu.threadName(), cpu.coreId(), state, cpu.pc(), pcs));
        threads.add(new DeveloperDiagnostics.ThreadWaitInfo(
                cpu.coreId(), cpu.threadName(), state, cpu.pc(), cpu.reg(14),
                cpu.executedInstructions(), cpu.waitReason(), pcs));
        long[] h = cpu.rawOpHistogram();
        for (int i = 0; i < Math.min(mergedHist.length, h.length); i++) {
            mergedHist[i] += h[i];
        }
    }

    @Override
    public DeveloperDiagnostics.BootStatus diagnosticBootStatus() {
        Arm11Cpu c0 = arm11Cores[0];
        String stage;
        if (!loadResult.loaded()) {
            stage = "Falha/aguardando carga do cartucho (" + loadResult.note() + ")";
        } else if (kernel.hasGspFramebuffer() && gpu.displayTransferCount() > 0) {
            stage = "Vídeo ativo nas telas (GSP + DisplayTransfer)";
        } else if (gpu.drawCallCount() > 0) {
            stage = "PICA200 desenhando (aguardando DisplayTransfer/Swap)";
        } else if (kernel.ipcCount() > 0) {
            stage = "Serviços HLE/FS inicializando (sem vídeo ainda)";
        } else {
            stage = "Boot inicial ARM11";
        }
        String cpuState;
        if (c0.isHalted()) cpuState = "Parada (halted)";
        else if (c0.isSleeping()) cpuState = "Esperando (sleep / WaitSync)";
        else cpuState = "Executando";

        int runningWorkers = 0, sleepingWorkers = 0, haltedWorkers = 0;
        for (int i = 0; i < kernel.workerThreadCount(); i++) {
            Arm11Cpu w = kernel.workerThread(i);
            if (w.isHalted()) haltedWorkers++;
            else if (w.isSleeping()) sleepingWorkers++;
            else runningWorkers++;
        }
        org.emu.core.JitStats.Snapshot js = arm11Cores[0].jitStats();
        String clockTag = emulatedCpuClockPercent < ConsoleClock.DEFAULT_CLOCK_PERCENT
                ? (" | RelógioCPU=" + emulatedCpuClockPercent + "%") : "";
        String extra = String.format(java.util.Locale.ROOT,
                "SVCs=%d | IPCs=%d | Draws=%d | Tris=%d | Xfers=%d | SaveFiles=%d | Workers=%d (at=%d, esp=%d, fim=%d) | Font=%s | JIT[blk=%d, comp=%d, evict=%d, col=%d, super=%d, %.1f/%.0fMiB]%s",
                kernel.svcCount(), kernel.ipcCount(), gpu.drawCallCount(), gpu.trianglesDrawn(),
                gpu.displayTransferCount(), fileSystem.saveFileCount(), kernel.workerThreadCount(),
                runningWorkers, sleepingWorkers, haltedWorkers, firmware.sharedFontItem().status(),
                js.compiledBlocks(), js.asyncCompletedCompiles(), js.evictedBlocks(),
                js.cacheCollisions(), js.superblocksCompiled(),
                js.codeBudgetUsedMiB(), js.codeBudgetMaxMiB(), clockTag);
        return new DeveloperDiagnostics.BootStatus(
                "Nintendo 3DS", stage, cpuState,
                String.format("0x%08X", c0.pc()),
                String.format("0x%08X", c0.reg(14)),
                diagnostics.lastCall(),
                c0.executedInstructions(),
                1 + runningWorkers,
                extra);
    }

    @Override
    public String firmwareSummary() {
        return "Nintendo 3DS (Experimental — Marco 3: CPUs ARM11/ARM9, HLE, FS e GPU PICA200)\n"
                + "Formato: " + cartridge.format()
                + " | Produto: " + cartridge.productCode()
                + " | App: " + cartridge.appName()
                + " | Title ID: " + String.format("%016X", cartridge.titleId()) + "\n"
                + "Criptografia: " + cartridge.cryptoStatus().label() + "\n"
                + "Carregamento: " + loadResult.note() + "\n"
                + "Execução: ARM11=" + arm11Cores[0].executedInstructions() + " instr (PC=0x"
                + Integer.toHexString(arm11Cores[0].pc()) + ") | SVCs=" + kernel.svcCount()
                + " | IPCs=" + kernel.ipcCount() + " | RomFS=" + fileSystem.romFsFileCount() + " arq.\n"
                + "PICA200: cmdLists=" + gpu.cmdListsProcessed() + " | draws=" + gpu.drawCallCount()
                + " | tris=" + gpu.trianglesDrawn() + " | 3D=" + gpu.stereoMode().label() + "\n"
                + "DSP Áudio: vozes=" + audio.activeVoiceCount() + "/24 | comp=" + (audio.isComponentLoaded() ? "sim" : "não") + "\n"
                + "Entrada: Circle Pad (" + n3dsInput.circleX() + "," + n3dsInput.circleY()
                + ") | C-stick (" + n3dsInput.cStickX() + "," + n3dsInput.cStickY() + ") | SaveData="
                + fileSystem.saveFileCount() + " arq. (" + cartridge.saveMediaType().label()
                + ", " + (batterySize() / 1024) + " KiB)\n"
                + firmware.summary();
    }

    /** Presents 3DS dual screens through PICA200 (supporting Off, Anaglyph and Side-by-Side 3D). */
    private void presentGspFramebuffers() {
        if (kernel.isLcdForceBlack()) {
            Arrays.fill(framebuffer, 0xFF000000);
            return;
        }
        gpu.presentScreens(framebuffer, WIDTH,
                kernel.topFbAddr(), kernel.topRightFbAddr(), kernel.topFbStride(), kernel.topFbFormat(),
                kernel.bottomFbAddr(), kernel.bottomFbStride(), kernel.bottomFbFormat());
    }

    private void renderDiagnosticScreen() {
        Arrays.fill(framebuffer, 0xFF0A0F1A);
        fillRect(0, 0, 400, 240, 0xFF101C2E);
        fillRect(10, 10, 380, 220, 0xFF172740);
        fillRect(10, 10, 380, 34, 0xFF1E88E5);
        fillRect(40, 240, 320, 240, 0xFF0E1624);
        fillRect(48, 248, 304, 224, 0xFF152236);
        int barColor = cartridge.cryptoStatus() == N3dsCartridge.CryptoStatus.KEYS_MISSING
                ? 0xFFFFB300 : (loadResult.loaded() ? 0xFF4CAF50 : 0xFF26C6DA);
        fillRect(64, 340, 272, 18, barColor);
    }

    private void fillRect(int x, int y, int w, int h, int argb) {
        int x1 = Math.min(WIDTH, x + w);
        int y1 = Math.min(HEIGHT, y + h);
        for (int py = Math.max(0, y); py < y1; py++) {
            Arrays.fill(framebuffer, py * WIDTH + Math.max(0, x), py * WIDTH + x1, argb);
        }
    }
}
