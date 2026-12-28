package org.example.touemu.n3ds;

import org.example.touemu.core.BootRom;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.DeveloperDiagnostics;
import org.example.touemu.core.ExperimentalAudio;
import org.example.touemu.core.ExperimentalConsole;
import org.example.touemu.core.Input;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.StateCodec;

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
    private static final int INSTRUCTIONS_PER_FRAME = 400_000;
    private static final long TICKS_PER_FRAME = 268_123_480L / 60L;

    private final N3dsFirmware firmware;
    private final N3dsCartridge cartridge;
    private final N3dsMemory memory = new N3dsMemory();
    private final N3dsFileSystem fileSystem = new N3dsFileSystem();
    private final Pica200Gpu gpu = new Pica200Gpu(memory);
    private final N3dsInput n3dsInput = new N3dsInput();
    private final N3dsMvdVideoHle mvdVideo = new N3dsMvdVideoHle();
    private final N3dsKernelHle kernel = new N3dsKernelHle(memory, fileSystem);
    private final DeveloperDiagnostics.Collector diagnostics = new DeveloperDiagnostics.Collector();
    private final Arm11Cpu[] arm11Cores = {
            new Arm11Cpu(0, memory, kernel),
            new Arm11Cpu(1, memory, kernel)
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
        this.gpu.attachDiagnostics(diagnostics);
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
    public org.example.touemu.core.JitStats.Snapshot jitStats() { return arm11Cores[0].jitStats(); }
    public N3dsLoader.LoadResult loadResult() { return loadResult; }

    public void setGraphicsQuality(int internalScale, boolean textureFiltering, boolean antiAliasing) {
        Pica200GlBackend gl = gpu.glBackend();
        if (gl != null) {
            gl.setQuality(internalScale, textureFiltering, antiAliasing);
        }
    }

    @Override
    public void close() {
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

    @Override public BootRom bootRom() { return BootRom.notRequired(); }
    @Override public double frameRate() { return 60.0; }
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

    @Override
    public void reset() {
        frameCounter = 0;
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
        frameCounter++;
        diagnostics.beginFrame(frameCounter);
        // Cooperative round-robin slices across main ARM11 core and any spawned worker threads
        int rounds = kernel.workerThreadCount() > 0 ? 6 : 1;
        int mainSlice = INSTRUCTIONS_PER_FRAME / rounds;
        int workerSlice = Math.max(4000, mainSlice / 2);
        for (int r = 0; r < rounds; r++) {
            if (!arm11Cores[0].isHalted()) {
                arm11Cores[0].runSlice(mainSlice);
            }
            if (kernel.workerThreadCount() > 0) {
                kernel.runWorkerThreads(workerSlice);
            }
        }
        if (!arm11Cores[1].isHalted()) {
            arm11Cores[1].runSlice(INSTRUCTIONS_PER_FRAME / 4);
        }
        if (!arm9.isHalted()) {
            for (int i = 0; i < 4096 && !arm9.isHalted(); i++) arm9.step();
        }
        kernel.advanceTicks(TICKS_PER_FRAME);
        kernel.signalVBlank(input());
        if (componentTiming) {
            long ta = System.nanoTime();
            audio.tickFrame();
            audioAdvanceNanos += System.nanoTime() - ta;
        } else {
            audio.tickFrame();
        }
        if (kernel.hasGspFramebuffer()) {
            if (componentTiming) {
                long tv = System.nanoTime();
                presentGspFramebuffers();
                videoPresentNanos += System.nanoTime() - tv;
            } else {
                presentGspFramebuffers();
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
        String extra = String.format(
                "SVCs=%d | IPCs=%d | Draws=%d | Tris=%d | Xfers=%d | SaveFiles=%d | Workers=%d (at=%d, esp=%d, fim=%d) | Font=%s",
                kernel.svcCount(), kernel.ipcCount(), gpu.drawCallCount(), gpu.trianglesDrawn(),
                gpu.displayTransferCount(), fileSystem.saveFileCount(), kernel.workerThreadCount(),
                runningWorkers, sleepingWorkers, haltedWorkers, firmware.sharedFontItem().status());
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
