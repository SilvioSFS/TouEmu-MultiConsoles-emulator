// SPDX-License-Identifier: MIT
package org.emu.n3ds;

import org.emu.core.ConsoleClock;
import org.emu.core.DeveloperDiagnostics;
import org.emu.core.StateCodec;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Clean-room Nintendo 3DS HLE Kernel (SVCs) and System Services (srv:, apt:u, gsp::Gpu,
 * hid:USER, fs:USER, dsp::DSP, cfg:u, am:app, ndm:u, ptm:u) per public 3dbrew specifications.
 */
public final class N3dsKernelHle implements Arm11Cpu.SvcHandler {
    public static final int RESULT_SUCCESS = 0;
    public static final int RESULT_TIMEOUT = 0x0940_1BFE;
    private static final int RESULT_NOT_FOUND = 0xC880_4478;
    private static final int RESULT_NOT_FORMATTED = 0xC8A0_4554;
    private static final int RESULT_INVALID_HANDLE = 0xD8E0_07F7;
    private static final int RESULT_NO_HANDLES = 0xC920_181A;
    private static final int CUR_THREAD_HANDLE = 0xFFFF_8000;
    private static final int SCHEDULER_QUANTUM_INSNS = 24_000;

    private enum HandleKind {
        PORT_SRV, SERVICE, EVENT, TIMER, MUTEX, SEMAPHORE, ARBITER, SHARED_MEM, FILE, ARCHIVE, THREAD
    }

    private static final class KernelHandle {
        final int id;
        final HandleKind kind;
        final String name;
        int intValue;
        String filePath;
        byte[] fileData;
        boolean streamedRomFs;
        long subOffset;
        long subSize = -1L;
        boolean signaled;
        boolean irqPendingAccounted;
        int resetType; // 0 = ONESHOT, 1 = STICKY, 2 = PULSE
        int semCount = 1;
        int semMax = 1;
        Arm11Cpu mutexOwner;
        int mutexLockCount;
        boolean timerActive;
        long timerNextFireTick;
        long timerIntervalTicks;
        Arm11Cpu threadRef;

        KernelHandle(int id, HandleKind kind, String name) {
            this.id = id;
            this.kind = kind;
            this.name = name;
        }
    }

    private static final Comparator<Arm11Cpu> WAITER_PRIORITY_ORDER =
            Comparator.comparingInt(Arm11Cpu::priority).thenComparingLong(Arm11Cpu::waitEnqueueOrder);

    private final N3dsMemory mem;
    private final N3dsFileSystem fs;
    private final byte[] romFsScratch = new byte[65536];
    private final N3dsCroLoader croLoader;
    private Pica200Gpu gpu;
    private N3dsDspAudio dspAudio;
    private N3dsInput n3dsInput;
    private N3dsMvdVideoHle mvdVideo;
    private Arm11Jit sharedJit;
    private Arm11Cpu mainCore;
    private DeveloperDiagnostics.Collector diagnostics;
    private byte[] loadedSharedFontBytes;
    private final Map<Integer, KernelHandle> handles = new HashMap<>();
    private final List<Arm11Cpu> workerThreads = new ArrayList<>();
    private final List<KernelHandle> activeTimers = new ArrayList<>();
    private final List<Arm11Cpu> waiterScratch = new ArrayList<>(16);
    private final List<String> debugLog = new ArrayList<>();
    private int nextHandle = 0x100;
    private int nextThreadId = 2;
    private int nextHeapAlloc = N3dsMemory.HEAP_BASE;
    private int nextLinearAlloc = N3dsMemory.LINEAR_BASE;
    private long systemTick;
    private long waitSequence;
    private long rrSequence;
    private long nextKernelDeadlineTick = Long.MAX_VALUE;
    private Arm11Cpu currentRunningCore0;
    private Arm11Cpu currentRunningCore1;
    private int svcCount;
    private int ipcCount;

    // GSP framebuffer state updated via gsp::Gpu SetBufferSwap / WriteHWRegs
    private int topFbAddr;
    private int topRightFbAddr;
    private int topFbStride = 240 * 3;
    private int topFbFormat = 1; // 0=RGBA8, 1=BGR8(RGB8), 2=RGB565
    private int bottomFbAddr;
    private int bottomFbStride = 240 * 3;
    private int bottomFbFormat = 1;
    private boolean gspFramebufferActive;
    private int hidSharedHandle;
    private final int[] hidEventHandles = new int[5];
    private int gspEventHandle;
    private int gspSharedHandle;
    private int sharedFontHandle;
    private static final int[] Y2R_MORTON_LUT = new int[64];
    static {
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                Y2R_MORTON_LUT[(y << 3) | x] = (x & 1) | ((y & 1) << 1)
                        | ((x & 2) << 1) | ((y & 2) << 2)
                        | ((x & 4) << 2) | ((y & 4) << 3);
            }
        }
    }

    private final Arm11Cpu.TickSink tickSink = this::advanceTicks;
    private int y2rEndEventHandle;
    private int y2rInputFmt = 1;    // 0=YUV422_INDIV_8, 1=YUV420_INDIV_8, 2=YUV422_16, 3=YUV420_16, 4=YUV422_BATCH
    private int y2rOutputFmt = 0;   // 0=RGBA8, 1=RGB8, 2=RGB5A1, 3=RGB565
    private int y2rRotation = 0;    // 0=0, 1=90, 2=180, 3=270
    private int y2rBlockAlign = 0;  // 0=LINEAR, 1=BLOCK_8X8
    private int y2rLineWidth = 320;
    private int y2rLines = 240;
    private int y2rAlpha = 0xFF;
    private int y2rSrcY, y2rSrcYUnit, y2rSrcYGap;
    private int y2rSrcU, y2rSrcUUnit, y2rSrcUGap;
    private int y2rSrcV, y2rSrcVUnit, y2rSrcVGap;
    private int y2rSrcYuv, y2rSrcYuvUnit, y2rSrcYuvGap;
    private int y2rDst, y2rDstSize, y2rDstUnit, y2rDstGap;
    private long y2rConversionCount;
    private long y2rFrameNanos;
    private boolean lcdForceBlack;
    private boolean saveFormatted;
    private int saveFormatTotalSize = 0x0010_0000;
    private int saveFormatDirs = 1;
    private int saveFormatFiles = 1;
    private int saveFormatDuplicate = 1;
    private int appCpuTimeLimit = 30;
    private boolean extDataCreated;
    private int extDataTotalSize = 0x0040_0000;
    private int extDataDirs = 100;
    private int extDataFiles = 100;
    // Registered DSP interrupt events indexed by [interrupt 0..2][channel 0..3] per 3dbrew DSP:RegisterInterruptEvents
    private final int[][] dspInterruptEvents = new int[3][4];
    private int csndSharedHandle;
    private int csndSharedAddr;
    private int csndMutexHandle;
    private int micEventHandle;
    private boolean micSampling;
    private int micGain = 0x3F;
    private boolean micPower;
    private boolean micClamp;
    private int udsEventHandle;
    private int nextHttpContextId = 1;
    private int psRngState = 0x544F_5533;
    private static final int SHARED_FONT_ADDR = 0x1880_0000;

    // 3dbrew GSP Shared Memory constants (4 client slots, 0x40 IRQ queue, 0x80 FB info, 0x200 GX cmd queue)
    public static final int MAX_GSP_THREADS = 4;
    public static final int GSP_IRQ_QUEUE_STRIDE = 0x40;
    public static final int GSP_IRQ_QUEUE_CAPACITY = 0x34; // 52 interrupt entries (+0x0C..+0x3F)
    public static final int GSP_IRQ_PDC_MAX_COUNT = 0x20;  // 32 cap for PDC0/PDC1 per 3dbrew

    private final boolean[] gspThreadRegistered = new boolean[MAX_GSP_THREADS];
    private final int[] gspThreadEventHandle = new int[MAX_GSP_THREADS];
    private final int[] gspThreadFlags = new int[MAX_GSP_THREADS];
    private final int[] gspShadowIndex = new int[MAX_GSP_THREADS];
    private final int[] gspShadowCount = new int[MAX_GSP_THREADS];
    private final byte[][] gspShadowEntries = new byte[MAX_GSP_THREADS][GSP_IRQ_QUEUE_CAPACITY];
    private final long[] gspConsumedByIrq = new long[7];
    private long gspTotalConsumed;
    private long gspTotalMissedOther;
    private long gspTotalMissedPdc0;
    private long gspTotalMissedPdc1;
    private int gspActiveRightThread;

    // 3DS interrupt telemetry (3dbrew exact order: 0=PSC0, 1=PSC1, 2=PDC0, 3=PDC1, 4=PPF, 5=P3D, 6=DMA; 7=HID; 8=DSP)
    private static final String[] IRQ_NAMES = {
            "GSP:PSC0", "GSP:PSC1", "GSP:PDC0(TopVB)", "GSP:PDC1(BotVB)",
            "GSP:PPF", "GSP:P3D", "GSP:DMA", "HID:Pad", "DSP:Event"
    };
    private final long[] irqGenerated = new long[IRQ_NAMES.length];
    private final long[] irqServiced = new long[IRQ_NAMES.length];
    private volatile boolean diagTraceEnabled;

    public N3dsKernelHle(N3dsMemory mem, N3dsFileSystem fs) {
        this.mem = mem;
        this.fs = fs;
        this.croLoader = new N3dsCroLoader(mem);
        reset();
    }

    public void attachGpu(Pica200Gpu gpu) {
        this.gpu = gpu;
    }

    public void attachDspAudio(N3dsDspAudio dspAudio) {
        this.dspAudio = dspAudio;
    }

    public void attachInput(N3dsInput n3dsInput) {
        this.n3dsInput = n3dsInput;
    }

    public void attachMvdVideo(N3dsMvdVideoHle mvdVideo) {
        this.mvdVideo = mvdVideo;
    }

    public void attachDiagnostics(DeveloperDiagnostics.Collector diagnostics) {
        this.diagnostics = diagnostics;
    }

    void attachSharedJit(Arm11Jit sharedJit) {
        this.sharedJit = sharedJit;
    }

    public void attachMainCore(Arm11Cpu mainCore) {
        this.mainCore = mainCore;
    }

    public boolean isLcdForceBlack() {
        return lcdForceBlack;
    }

    public void reset() {
        handles.clear();
        workerThreads.clear();
        activeTimers.clear();
        waiterScratch.clear();
        for (int[] row : dspInterruptEvents) java.util.Arrays.fill(row, 0);
        csndSharedHandle = 0;
        csndSharedAddr = 0;
        csndMutexHandle = 0;
        micEventHandle = 0;
        micSampling = false;
        micGain = 0x3F;
        micPower = false;
        micClamp = false;
        udsEventHandle = 0;
        nextHttpContextId = 1;
        psRngState = 0x544F_5533;
        debugLog.clear();
        java.util.Arrays.fill(irqGenerated, 0L);
        java.util.Arrays.fill(irqServiced, 0L);
        java.util.Arrays.fill(gspThreadRegistered, false);
        java.util.Arrays.fill(gspThreadEventHandle, 0);
        java.util.Arrays.fill(gspThreadFlags, 0);
        java.util.Arrays.fill(gspShadowIndex, 0);
        java.util.Arrays.fill(gspShadowCount, 0);
        for (byte[] ring : gspShadowEntries) java.util.Arrays.fill(ring, (byte) 0);
        java.util.Arrays.fill(gspConsumedByIrq, 0L);
        gspTotalConsumed = 0L;
        gspTotalMissedOther = 0L;
        gspTotalMissedPdc0 = 0L;
        gspTotalMissedPdc1 = 0L;
        gspActiveRightThread = 0;
        croLoader.reset();
        nextHandle = 0x100;
        nextThreadId = 2;
        nextHeapAlloc = N3dsMemory.HEAP_BASE;
        nextLinearAlloc = N3dsMemory.LINEAR_BASE;
        systemTick = 0;
        waitSequence = 0;
        rrSequence = 0;
        nextKernelDeadlineTick = Long.MAX_VALUE;
        currentRunningCore0 = null;
        currentRunningCore1 = null;
        svcCount = 0;
        ipcCount = 0;
        topFbAddr = 0;
        topRightFbAddr = 0;
        bottomFbAddr = 0;
        topFbStride = 240 * 3;
        bottomFbStride = 240 * 3;
        topFbFormat = 1;
        bottomFbFormat = 1;
        gspFramebufferActive = false;
        y2rConversionCount = 0L;
        y2rFrameNanos = 0L;
        lcdForceBlack = false;
        saveFormatted = false;
        extDataCreated = false;
        appCpuTimeLimit = 30;

        KernelHandle hidMem = createHandle(HandleKind.SHARED_MEM, "hid:shared");
        hidMem.intValue = N3dsMemory.HID_SHARED_MEM;
        hidSharedHandle = hidMem.id;
        String[] hidEventNames = { "hid:pad0", "hid:pad1", "hid:accel", "hid:gyro", "hid:debug" };
        for (int i = 0; i < hidEventHandles.length; i++) {
            KernelHandle hev = createHandle(HandleKind.EVENT, hidEventNames[i]);
            hev.signaled = false;
            hev.resetType = 0; // ONESHOT per 3dbrew HID:GetIPCHandles
            hidEventHandles[i] = hev.id;
        }

        KernelHandle gspMem = createHandle(HandleKind.SHARED_MEM, "gsp:shared");
        gspMem.intValue = N3dsMemory.GSP_SHARED_MEM;
        gspSharedHandle = gspMem.id;

        KernelHandle gspEv = createHandle(HandleKind.EVENT, "gsp:event");
        gspEv.signaled = false;
        gspEv.resetType = 0; // ONESHOT
        gspEventHandle = gspEv.id;
        gspThreadEventHandle[0] = gspEv.id;

        KernelHandle y2rEv = createHandle(HandleKind.EVENT, "y2r:end");
        y2rEv.signaled = true;
        y2rEv.resetType = 0;
        y2rEndEventHandle = y2rEv.id;

        KernelHandle fontMem = createHandle(HandleKind.SHARED_MEM, "apt:font");
        fontMem.intValue = SHARED_FONT_ADDR;
        sharedFontHandle = fontMem.id;
        initMinimalSharedFont(SHARED_FONT_ADDR);
    }

    /** Configures default SaveData format size from the cartridge ExHeader metadata. */
    public void configureSaveFormatSize(long declaredSaveBytes) {
        if (declaredSaveBytes > 0 && declaredSaveBytes <= 16L * 1024 * 1024) {
            this.saveFormatTotalSize = (int) declaredSaveBytes;
        } else {
            this.saveFormatTotalSize = 0x0010_0000;
        }
    }

    /** Loads user-supplied 3DS shared_font.bin into SHARED_FONT_ADDR when available. */
    public void loadSharedFont(byte[] fontBytes) {
        this.loadedSharedFontBytes = fontBytes;
        if (fontBytes == null || fontBytes.length < 0x100) return;
        writeSharedFontTo(SHARED_FONT_ADDR, fontBytes);
    }

    private void writeSharedFontTo(int baseAddr, byte[] fontBytes) {
        int len = Math.min(fontBytes.length, 4 * 1024 * 1024);
        boolean rawCfnt = fontBytes[0] == 'C' && fontBytes[1] == 'F' && fontBytes[2] == 'N'
                && (fontBytes[3] == 'T' || fontBytes[3] == 'U');
        int mapSize = ((rawCfnt ? len + 0x80 : len) + 0xFFF) & ~0xFFF;
        mem.mapRange(baseAddr, mapSize);
        if (rawCfnt) {
            mem.write32(baseAddr + 0x00, 0x0000_0002);
            mem.write32(baseAddr + 0x04, 0x0000_0001);
            mem.write32(baseAddr + 0x08, len);
            mem.writeBytes(baseAddr + 0x80, fontBytes, 0, len);
        } else {
            mem.writeBytes(baseAddr, fontBytes, 0, len);
        }
    }

    /** Populates a minimal valid 3DS shared font header (CFNT) for APT:GetSharedFont. */
    private void initMinimalSharedFont(int base) {
        mem.mapRange(base, 0x8000);
        // 0x80-byte shared font header followed by minimal CFNT header
        mem.write32(base + 0x00, 0x0000_0002); // loaded flag
        mem.write32(base + 0x04, 0x0000_0001); // region USA
        mem.write32(base + 0x08, 0x0000_4000); // decompressed size
        // Minimal CFNT magic at +0x80
        mem.write32(base + 0x80, 0x544E_4643); // "CFNT"
        mem.write16(base + 0x84, 0xFEFF);      // BOM little-endian
        mem.write16(base + 0x86, 0x0014);      // header size
        mem.write32(base + 0x88, 0x0300_0000); // version 3.0
        mem.write32(base + 0x8C, 0x0000_4000); // file size
        mem.write32(base + 0x90, 0x0000_0001); // 1 block (FINF)
        // FINF block at +0x94
        mem.write32(base + 0x94, 0x464E_4946); // "FINF"
        mem.write32(base + 0x98, 0x0000_0020); // block size
        mem.write8(base + 0x9C, 1);            // type
        mem.write8(base + 0x9D, 16);           // linefeed
        mem.write8(base + 0xA0, 12);           // default width
        mem.write8(base + 0xA3, 1);            // encoding UTF-16
        mem.write8(base + 0xB0, 16);           // height
        mem.write8(base + 0xB1, 12);           // width
        mem.write8(base + 0xB2, 12);           // ascent
    }

    public int gspSharedAddr() {
        KernelHandle h = handles.get(gspSharedHandle);
        return h != null && h.intValue != 0 ? h.intValue : N3dsMemory.GSP_SHARED_MEM;
    }

    public int hidSharedAddr() {
        KernelHandle h = handles.get(hidSharedHandle);
        return h != null && h.intValue != 0 ? h.intValue : N3dsMemory.HID_SHARED_MEM;
    }

    public void setDiagnosticTracing(boolean enabled) {
        this.diagTraceEnabled = enabled;
        for (Arm11Cpu w : workerThreads) {
            w.setDiagnosticTracing(enabled);
        }
    }

    public long systemTick() { return systemTick; }

    private boolean isGspEventHandle(int handleId) {
        if (handleId == 0) return false;
        if (handleId == gspEventHandle) return true;
        for (int i = 0; i < MAX_GSP_THREADS; i++) {
            if (gspThreadRegistered[i] && gspThreadEventHandle[i] == handleId) return true;
        }
        return false;
    }

    private void signalEventHandle(int handleId) {
        if (handleId == 0) return;
        KernelHandle ev = handles.get(handleId);
        if (ev == null) return;
        ev.signaled = true;
        clearStickyWakeGuardFor(ev);
        notifyObjectSignaled(ev);
    }

    private void clearStickyWakeGuardFor(KernelHandle target) {
        if (mainCore != null && handles.get(mainCore.lastStickyWakeHandle()) == target) {
            mainCore.setLastStickyWakeHandle(0);
        }
        for (int i = 0; i < workerThreads.size(); i++) {
            Arm11Cpu w = workerThreads.get(i);
            if (handles.get(w.lastStickyWakeHandle()) == target) {
                w.setLastStickyWakeHandle(0);
            }
        }
    }

    private final int[] waitHandlesScratch = new int[32];

    /** Converts a nanosecond duration to 3DS SystemTick ticks (268.123480 MHz, overflow-safe). */
    public static long nsToTicks(long nanoseconds) {
        if (nanoseconds <= 0L) return 0L;
        if (nanoseconds > 30_000_000_000L) {
            double ticks = (nanoseconds / 1_000_000_000.0) * ConsoleClock.N3DS_CPU_HZ;
            return ticks >= (Long.MAX_VALUE / 2.0) ? (Long.MAX_VALUE / 4L) : Math.max(1L, (long) ticks);
        }
        long ticks = (nanoseconds * ConsoleClock.N3DS_CPU_HZ + 999_999_999L) / 1_000_000_000L;
        return Math.max(1L, ticks);
    }

    private boolean isHandleReadyFor(KernelHandle h, Arm11Cpu cpu) {
        if (h == null) return true;
        return switch (h.kind) {
            case EVENT, TIMER -> h.signaled;
            case SEMAPHORE -> h.semCount > 0;
            case MUTEX -> h.mutexOwner == null || h.mutexOwner == cpu;
            case THREAD -> h.signaled || h.threadRef == null || h.threadRef.isHalted();
            default -> true;
        };
    }

    private boolean isWaitableHandle(KernelHandle h) {
        if (h == null) return false;
        return h.kind == HandleKind.EVENT || h.kind == HandleKind.TIMER
                || h.kind == HandleKind.SEMAPHORE || h.kind == HandleKind.MUTEX
                || h.kind == HandleKind.THREAD;
    }

    private void acquireHandleFor(KernelHandle h, Arm11Cpu cpu) {
        if (h == null) return;
        switch (h.kind) {
            case EVENT, TIMER -> {
                if (isGspEventHandle(h.id)) syncAllGspQueues();
                recordEventServiced(h);
                if (h.resetType == 0 || h.resetType == 2 || "apt:resume".equals(h.name)) {
                    h.signaled = false;
                    cpu.setLastStickyWakeHandle(0);
                }
            }
            case SEMAPHORE -> {
                if (h.semCount > 0) h.semCount--;
            }
            case MUTEX -> {
                h.mutexOwner = cpu;
                h.mutexLockCount++;
            }
            default -> { }
        }
    }

    private boolean isThreadWaitingOnObject(Arm11Cpu th, KernelHandle target) {
        if (th.threadState() != Arm11Cpu.ThreadState.WAITING_SYNC) return false;
        int n = th.waitHandleCount();
        for (int i = 0; i < n; i++) {
            if (handles.get(th.waitHandleAt(i)) == target) return true;
        }
        return false;
    }

    /**
     * Wakes blocked threads waiting on {@code target} in strict Horizon OS priority order
     * (lowest priority number first, FIFO tie-breaker), handling OneShot, Sticky, Pulse,
     * Semaphore counts, Mutex ownership transfer, Thread join, and WaitAll semantics.
     */
    private void notifyObjectSignaled(KernelHandle target) {
        if (target == null) return;
        waiterScratch.clear();
        if (mainCore != null && isThreadWaitingOnObject(mainCore, target)) {
            waiterScratch.add(mainCore);
        }
        for (int i = 0; i < workerThreads.size(); i++) {
            Arm11Cpu w = workerThreads.get(i);
            if (isThreadWaitingOnObject(w, target)) {
                waiterScratch.add(w);
            }
        }
        boolean wokeAny = false;
        if (!waiterScratch.isEmpty()) {
            waiterScratch.sort(WAITER_PRIORITY_ORDER);
            for (int i = 0; i < waiterScratch.size(); i++) {
                Arm11Cpu w = waiterScratch.get(i);
                if (!isHandleReadyFor(target, w)) break;
                if (w.waitAll()) {
                    int n = w.waitHandleCount();
                    boolean allReady = true;
                    for (int j = 0; j < n; j++) {
                        KernelHandle hj = handles.get(w.waitHandleAt(j));
                        if (isWaitableHandle(hj) && !isHandleReadyFor(hj, w)) {
                            allReady = false;
                            break;
                        }
                    }
                    if (!allReady) continue;
                    for (int j = 0; j < n; j++) {
                        KernelHandle hj = handles.get(w.waitHandleAt(j));
                        if (hj != null) acquireHandleFor(hj, w);
                    }
                    w.setReg(0, RESULT_SUCCESS);
                    if (w.waitIsMulti()) w.setReg(1, 0);
                    w.wakeToReady(++rrSequence);
                    maybePreemptFor(w);
                    wokeAny = true;
                } else {
                    int matchedIdx = 0;
                    int n = w.waitHandleCount();
                    for (int j = 0; j < n; j++) {
                        if (handles.get(w.waitHandleAt(j)) == target) {
                            matchedIdx = j;
                            break;
                        }
                    }
                    acquireHandleFor(target, w);
                    w.setReg(0, RESULT_SUCCESS);
                    if (w.waitIsMulti()) w.setReg(1, matchedIdx);
                    w.wakeToReady(++rrSequence);
                    maybePreemptFor(w);
                    wokeAny = true;
                }
            }
            waiterScratch.clear();
        }
        if ((target.kind == HandleKind.EVENT || target.kind == HandleKind.TIMER) && target.resetType == 2) {
            // RESET_PULSE: signal only currently waiting threads, never latch
            target.signaled = false;
        }
        if (wokeAny) {
            recomputeNextDeadline();
        }
    }

    private void maybePreemptFor(Arm11Cpu woken) {
        if (woken == null || !woken.isRunnable()) return;
        if (currentRunningCore0 != null && currentRunningCore0 != woken
                && woken.canRunOnCore(0) && woken.priority() < currentRunningCore0.priority()) {
            currentRunningCore0.requestYield();
        }
        if (currentRunningCore1 != null && currentRunningCore1 != woken
                && woken.canRunOnCore(1) && woken.priority() < currentRunningCore1.priority()) {
            currentRunningCore1.requestYield();
        }
    }

    private void invalidateExclusivesAt(int addr) {
        if (mainCore != null) mainCore.invalidateExclusiveAt(addr);
        for (int i = 0; i < workerThreads.size(); i++) {
            workerThreads.get(i).invalidateExclusiveAt(addr);
        }
    }

    private void recomputeNextDeadline() {
        long min = Long.MAX_VALUE;
        for (int i = 0; i < activeTimers.size(); i++) {
            KernelHandle t = activeTimers.get(i);
            if (t.timerActive && t.timerNextFireTick < min) {
                min = t.timerNextFireTick;
            }
        }
        if (mainCore != null && mainCore.isBlocked()) {
            long d = mainCore.wakeupTick();
            if (d >= 0L && d < min) min = d;
        }
        for (int i = 0; i < workerThreads.size(); i++) {
            Arm11Cpu w = workerThreads.get(i);
            if (w.isBlocked()) {
                long d = w.wakeupTick();
                if (d >= 0L && d < min) min = d;
            }
        }
        nextKernelDeadlineTick = min;
    }

    private void processKernelDeadlines() {
        // 1) Fire all due kernel timers
        for (int i = activeTimers.size() - 1; i >= 0; i--) {
            KernelHandle t = activeTimers.get(i);
            if (!t.timerActive) {
                activeTimers.remove(i);
                continue;
            }
            if (t.timerNextFireTick <= systemTick) {
                t.signaled = true;
                clearStickyWakeGuardFor(t);
                if (t.timerIntervalTicks > 0L) {
                    long elapsed = systemTick - t.timerNextFireTick;
                    long steps = (elapsed / t.timerIntervalTicks) + 1L;
                    t.timerNextFireTick += steps * t.timerIntervalTicks;
                } else {
                    t.timerActive = false;
                    activeTimers.remove(i);
                }
                notifyObjectSignaled(t);
            }
        }
        // 2) Wake all timed-out threads (SleepThread, WaitSync1/N, ArbitrateAddress timeout)
        checkThreadDeadline(mainCore);
        for (int i = 0; i < workerThreads.size(); i++) {
            checkThreadDeadline(workerThreads.get(i));
        }
        recomputeNextDeadline();
    }

    private void checkThreadDeadline(Arm11Cpu th) {
        if (th == null || !th.isBlocked()) return;
        long deadline = th.wakeupTick();
        if (deadline < 0L || systemTick < deadline) return;
        Arm11Cpu.ThreadState st = th.threadState();
        if (st == Arm11Cpu.ThreadState.SLEEPING) {
            th.wakeToReady(++rrSequence);
            maybePreemptFor(th);
        } else if (st == Arm11Cpu.ThreadState.WAITING_ARBITER) {
            th.setReg(0, RESULT_TIMEOUT);
            th.wakeToReady(++rrSequence);
            maybePreemptFor(th);
        } else if (st == Arm11Cpu.ThreadState.WAITING_SYNC) {
            th.setReg(0, RESULT_TIMEOUT);
            if (th.waitIsMulti()) th.setReg(1, -1);
            th.wakeToReady(++rrSequence);
            maybePreemptFor(th);
        }
    }

    private Arm11Cpu findThreadByHandle(Arm11Cpu caller, int handleId) {
        if (handleId == CUR_THREAD_HANDLE || handleId == 0) return caller;
        KernelHandle h = handles.get(handleId);
        return (h != null && h.kind == HandleKind.THREAD) ? h.threadRef : null;
    }

    private void releaseAllMutexesOwnedBy(Arm11Cpu owner) {
        if (owner == null) return;
        List<KernelHandle> toNotify = null;
        for (KernelHandle h : handles.values()) {
            if (h.kind == HandleKind.MUTEX && h.mutexOwner == owner) {
                h.mutexOwner = null;
                h.mutexLockCount = 0;
                if (toNotify == null) toNotify = new ArrayList<>(4);
                toNotify.add(h);
            }
        }
        if (toNotify != null) {
            for (int i = 0; i < toNotify.size(); i++) {
                notifyObjectSignaled(toNotify.get(i));
            }
        }
    }

    private void signalThreadExit(Arm11Cpu exited) {
        releaseAllMutexesOwnedBy(exited);
        List<KernelHandle> threadHandles = null;
        for (KernelHandle h : handles.values()) {
            if (h.kind == HandleKind.THREAD && h.threadRef == exited) {
                h.signaled = true;
                if (threadHandles == null) threadHandles = new ArrayList<>(2);
                threadHandles.add(h);
            }
        }
        if (threadHandles != null) {
            for (int i = 0; i < threadHandles.size(); i++) {
                notifyObjectSignaled(threadHandles.get(i));
            }
        }
    }

    /**
     * Reconciles the guest-visible GSP interrupt queue header (updated atomically by the game
     * via LDREX/STREX) against our shadow ring so we accurately count every interrupt type
     * actually read/consumed by the game.
     */
    private void syncGspQueueConsumption(int threadId) {
        int t = threadId & 3;
        int q = gspSharedAddr() + t * GSP_IRQ_QUEUE_STRIDE;
        int hdr = mem.read32(q);
        int rawIdx = hdr & 0xFF;
        int rawCnt = (hdr >>> 8) & 0xFF;
        int curIdx = rawIdx % GSP_IRQ_QUEUE_CAPACITY;
        int curCnt = Math.min(rawCnt, GSP_IRQ_QUEUE_CAPACITY);
        int prevIdx = gspShadowIndex[t];
        int prevCnt = gspShadowCount[t];
        if (prevCnt > 0) {
            int consumed;
            if (curCnt < prevCnt) {
                consumed = prevCnt - curCnt;
            } else if (curIdx != prevIdx) {
                consumed = Math.min(prevCnt, (curIdx - prevIdx + GSP_IRQ_QUEUE_CAPACITY) % GSP_IRQ_QUEUE_CAPACITY);
            } else {
                consumed = 0;
            }
            byte[] ring = gspShadowEntries[t];
            for (int k = 0; k < consumed; k++) {
                int slot = (prevIdx + k) % GSP_IRQ_QUEUE_CAPACITY;
                int id = ring[slot] & 0xFF;
                if (id < 7) {
                    irqServiced[id]++;
                    gspConsumedByIrq[id]++;
                    gspTotalConsumed++;
                }
            }
        }
        gspShadowIndex[t] = curIdx;
        gspShadowCount[t] = curCnt;
    }

    private void syncAllGspQueues() {
        boolean any = false;
        for (int t = 0; t < MAX_GSP_THREADS; t++) {
            if (gspThreadRegistered[t]) {
                syncGspQueueConsumption(t);
                any = true;
            }
        }
        if (!any) {
            syncGspQueueConsumption(0);
        }
    }

    public List<DeveloperDiagnostics.InterruptCounter> interruptCounters() {
        syncAllGspQueues();
        List<DeveloperDiagnostics.InterruptCounter> out = new ArrayList<>(IRQ_NAMES.length);
        int activeT = gspActiveRightThread & 3;
        int q = gspSharedAddr() + activeT * GSP_IRQ_QUEUE_STRIDE;
        int qHdr = mem.read32(q);
        int qIdx = (qHdr & 0xFF) % GSP_IRQ_QUEUE_CAPACITY;
        int qCnt = Math.min((qHdr >>> 8) & 0xFF, GSP_IRQ_QUEUE_CAPACITY);
        int gspPendingMask = 0;
        for (int k = 0; k < qCnt; k++) {
            int id = mem.read8(q + 0x0C + ((qIdx + k) % GSP_IRQ_QUEUE_CAPACITY)) & 0xFF;
            if (id < 7) gspPendingMask |= (1 << id);
        }
        KernelHandle hidEv0 = handles.get(hidEventHandles[0]);
        boolean hidSig = hidEv0 != null && hidEv0.irqPendingAccounted;
        boolean dspSig = false;
        outerDsp:
        for (int[] row : dspInterruptEvents) {
            for (int hid : row) {
                if (hid == 0) continue;
                KernelHandle ev = handles.get(hid);
                if (ev != null && ev.signaled) { dspSig = true; break outerDsp; }
            }
        }
        for (int i = 0; i < IRQ_NAMES.length; i++) {
            boolean pending = i <= 6 ? ((gspPendingMask & (1 << i)) != 0) : (i == 7 ? hidSig : dspSig);
            out.add(new DeveloperDiagnostics.InterruptCounter(
                    IRQ_NAMES[i], irqGenerated[i], irqServiced[i], pending, true));
        }
        return out;
    }

    /** Returns a live snapshot of 3DS GSP interrupt &amp; GX command queues for Developer Mode diagnostics. */
    public DeveloperDiagnostics.GspQueueStatus gspQueueStatus() {
        syncAllGspQueues();
        int base = gspSharedAddr();
        int activeT = gspActiveRightThread & 3;
        int q = base + activeT * GSP_IRQ_QUEUE_STRIDE;
        int irqHdr = mem.read32(q);
        int irqIdx = irqHdr & 0xFF;
        int irqCnt = (irqHdr >>> 8) & 0xFF;
        int irqErr = (irqHdr >>> 16) & 0xFF;
        int irqFlags = (irqHdr >>> 24) & 0xFF;
        int missedPdc0Word = mem.read32(q + 4);
        int missedPdc1Word = mem.read32(q + 8);

        int cmdQ = base + 0x800 + activeT * 0x200;
        int cmdHdr = mem.read32(cmdQ);
        int cmdIdx = cmdHdr & 0xFF;
        int cmdCnt = (cmdHdr >>> 8) & 0xFF;
        int cmdStatus = (cmdHdr >>> 16) & 0xFF;
        int cmdFlags = (cmdHdr >>> 24) & 0xFF;

        StringBuilder regSb = new StringBuilder();
        for (int t = 0; t < MAX_GSP_THREADS; t++) {
            if (!gspThreadRegistered[t]) continue;
            if (regSb.length() > 0) regSb.append(", ");
            int tq = base + t * GSP_IRQ_QUEUE_STRIDE;
            int th = mem.read32(tq);
            regSb.append(String.format(Locale.ROOT,
                    "T%d(ev=0x%X, idx=%d, cnt=%d, err=%d, flags=0x%02X)",
                    t, gspThreadEventHandle[t], th & 0xFF, (th >>> 8) & 0xFF,
                    (th >>> 16) & 0xFF, (th >>> 24) & 0xFF));
        }
        if (regSb.length() == 0) regSb.append("(nenhuma registrada ainda — slot 0 padrão)");

        return new DeveloperDiagnostics.GspQueueStatus(
                activeT, base, irqIdx, irqCnt, irqErr, irqFlags,
                gspTotalMissedOther,
                Math.max(gspTotalMissedPdc0, Integer.toUnsignedLong(missedPdc0Word)),
                Math.max(gspTotalMissedPdc1, Integer.toUnsignedLong(missedPdc1Word)),
                gspTotalConsumed,
                gspConsumedByIrq.clone(),
                cmdIdx, cmdCnt, cmdStatus, cmdFlags,
                regSb.toString());
    }

    /**
     * Enqueues a GSP interrupt ID (3dbrew: 0=PSC0, 1=PSC1, 2=PDC0, 3=PDC1, 4=PPF, 5=P3D, 6=DMA)
     * into the appropriate per-thread GSP shared memory queue(s) at {@code base + threadIdx * 0x40},
     * marking overflow/missed flags instead of silently dropping, and signaling the registered event.
     */
    public void pushGspInterrupt(int irqId) {
        if (irqId < 0 || irqId >= 7) return;
        irqGenerated[irqId]++;
        if (irqId == Pica200Gpu.GSP_IRQ_PDC0 || irqId == Pica200Gpu.GSP_IRQ_PDC1) {
            boolean delivered = false;
            for (int t = 0; t < MAX_GSP_THREADS; t++) {
                if (gspThreadRegistered[t]) {
                    enqueueGspInterruptForThread(t, irqId);
                    delivered = true;
                }
            }
            if (!delivered) {
                enqueueGspInterruptForThread(0, irqId);
            }
        } else {
            enqueueGspInterruptForThread(gspActiveRightThread & 3, irqId);
        }
    }

    private void pushGspInterruptForThread(int threadId, int irqId) {
        if (irqId < 0 || irqId >= 7) return;
        irqGenerated[irqId]++;
        enqueueGspInterruptForThread(threadId & 3, irqId);
    }

    private void enqueueGspInterruptForThread(int threadId, int irqId) {
        int t = threadId & 3;
        syncGspQueueConsumption(t);
        int q = gspSharedAddr() + t * GSP_IRQ_QUEUE_STRIDE;
        int hdr = mem.read32(q);
        int idx = (hdr & 0xFF) % GSP_IRQ_QUEUE_CAPACITY;
        int cnt = (hdr >>> 8) & 0xFF;
        int err = (hdr >>> 16) & 0xFF;
        int flags = (hdr >>> 24) & 0xFF;
        int evId = gspThreadEventHandle[t] != 0 ? gspThreadEventHandle[t] : gspEventHandle;

        boolean isPdc = (irqId == Pica200Gpu.GSP_IRQ_PDC0 || irqId == Pica200Gpu.GSP_IRQ_PDC1);
        if (isPdc) {
            // Per 3dbrew GSP Shared Memory: flags.bit0 = skip PDC interrupts
            if ((flags & 1) != 0) return;
            // Per 3dbrew: max 0x20 for PDC interrupts so VBlanks never starve P3D/PPF/DMA/PSC
            if (cnt >= GSP_IRQ_PDC_MAX_COUNT) {
                if (irqId == Pica200Gpu.GSP_IRQ_PDC0) {
                    mem.write32(q + 4, mem.read32(q + 4) + 1);
                    gspTotalMissedPdc0++;
                } else {
                    mem.write32(q + 8, mem.read32(q + 8) + 1);
                    gspTotalMissedPdc1++;
                }
                signalEventHandle(evId);
                return;
            }
        } else if (cnt >= GSP_IRQ_QUEUE_CAPACITY) {
            // Per 3dbrew: set byte +0x02 (missed other interrupts) to 1 when count >= 0x34
            if (err == 0) {
                int errHdr = (idx & 0xFF) | ((cnt & 0xFF) << 8) | (1 << 16) | ((flags & 0xFF) << 24);
                mem.write32(q, errHdr);
            }
            gspTotalMissedOther++;
            signalEventHandle(evId);
            return;
        }

        int slot = (idx + cnt) % GSP_IRQ_QUEUE_CAPACITY;
        mem.write8(q + 0x0C + slot, irqId);
        gspShadowEntries[t][slot] = (byte) irqId;
        int newCnt = cnt + 1;
        // Write full 32-bit header atomically so guest LDREX/STREX sees a single coherent update
        int newHdr = (idx & 0xFF) | ((newCnt & 0xFF) << 8) | ((err & 0xFF) << 16) | ((flags & 0xFF) << 24);
        mem.write32(q, newHdr);
        gspShadowIndex[t] = idx;
        gspShadowCount[t] = newCnt;
        signalEventHandle(evId);
    }

    /** Latches dirty GSP shared-memory framebuffer info headers (Top +0x200+t*0x80, Bottom +0x240+t*0x80) on VBlank. */
    private void latchGspFramebuffers() {
        int base = gspSharedAddr();
        for (int t = 0; t < MAX_GSP_THREADS; t++) {
            if (t != 0 && !gspThreadRegistered[t]) continue;
            for (int screen = 0; screen < 2; screen++) {
                int hdr = base + 0x200 + t * 0x80 + screen * 0x40;
                int activeFb = mem.read8(hdr) & 1;
                int dirty = mem.read8(hdr + 1) & 0xFF;
                if ((dirty & 1) != 0) {
                    mem.write8(hdr + 1, 0);
                    int info = hdr + 4 + activeFb * 0x1C;
                    int fbA = mem.read32(info + 4);
                    int fbB = mem.read32(info + 8);
                    int stride = mem.read32(info + 12);
                    int fmt = mem.read32(info + 16) & 7;
                    // Per 3dbrew GSP FrameBufferInfo: framebuf0_vaddr (fbA) is ALWAYS Left Eye (2D main),
                    // framebuf1_vaddr (fbB) is Right Eye (optional 3D); double-buffering selects fb_info[activeFb].
                    int chosen = fbA != 0 ? fbA : fbB;
                    if (chosen != 0) {
                        if (screen == 0) {
                            topFbAddr = chosen;
                            topRightFbAddr = (fbB != 0 && fbB != fbA) ? fbB : chosen;
                            if (stride > 0) topFbStride = stride;
                            topFbFormat = fmt;
                        } else {
                            bottomFbAddr = chosen;
                            if (stride > 0) bottomFbStride = stride;
                            bottomFbFormat = fmt;
                        }
                        gspFramebufferActive = true;
                    }
                }
            }
        }
    }

    public void advanceTicks(long delta) {
        if (delta <= 0L) return;
        systemTick += delta;
        // Write uptime tick into SharedPage (0x1FF81000)
        mem.writeSharedPageTick(systemTick);
        if (systemTick >= nextKernelDeadlineTick) {
            processKernelDeadlines();
        }
    }

    /** Updates HID shared memory and signals pad events immediately if live input changed. */
    public void updateHidIfInputChanged(org.emu.core.Input digitalInput) {
        if (n3dsInput != null && digitalInput != null && n3dsInput.hasInputStateChanged(digitalInput)) {
            updateHidState(digitalInput);
        }
    }

    /** Writes HID shared memory at its mapped address and signals the HID synchronization events. */
    public void updateHidState(org.emu.core.Input digitalInput) {
        if (n3dsInput == null || digitalInput == null) return;
        n3dsInput.writeToHidSharedMem(mem, hidSharedAddr(), systemTick, digitalInput);
        // ONESHOT coalescing semantics per 3dbrew HID:GetIPCHandles: count a new generated HID:Pad
        // interrupt only when pad0 transitions from unconsumed to signaled (so polling-only titles
        // accurately report 1 coalesced pending signal rather than phantom unserviced counts).
        KernelHandle pad0 = handles.get(hidEventHandles[0]);
        if (pad0 != null && !pad0.irqPendingAccounted) {
            pad0.irqPendingAccounted = true;
            irqGenerated[7]++;
        }
        signalEventHandle(hidEventHandles[0]);
        signalEventHandle(hidEventHandles[1]);
        if (n3dsInput.isAccelerometerEnabled()) signalEventHandle(hidEventHandles[2]);
        if (n3dsInput.isGyroscopeEnabled()) signalEventHandle(hidEventHandles[3]);
        signalEventHandle(hidEventHandles[4]);
    }

    public void signalVBlank(org.emu.core.Input digitalInput) {
        updateHidState(digitalInput);
        latchGspFramebuffers();
        pushGspInterrupt(Pica200Gpu.GSP_IRQ_PDC0); // PDC0 (Top LCD VBlank)
        pushGspInterrupt(Pica200Gpu.GSP_IRQ_PDC1); // PDC1 (Bottom LCD VBlank)
        signalDspEvents();
    }

    private boolean isDspEventHandle(int handleId) {
        if (handleId == 0) return false;
        for (int i = 0; i < dspInterruptEvents.length; i++) {
            int[] row = dspInterruptEvents[i];
            for (int c = 0; c < row.length; c++) {
                if (row[c] == handleId) return true;
            }
        }
        return false;
    }

    private void signalDspEventHandle(int handleId) {
        if (handleId == 0) return;
        KernelHandle ev = handles.get(handleId);
        if (ev == null) return;
        if (!ev.irqPendingAccounted) {
            ev.irqPendingAccounted = true;
            irqGenerated[8]++;
        }
        signalEventHandle(handleId);
    }

    private void signalDspEvents() {
        // Signal each unique registered DSP interrupt handle once per DSP tick/event.
        for (int i = 0; i < dspInterruptEvents.length; i++) {
            int[] row = dspInterruptEvents[i];
            for (int c = 0; c < row.length; c++) {
                int h = row[c];
                if (h == 0) continue;
                boolean duplicate = false;
                dupCheck:
                for (int pi = 0; pi <= i; pi++) {
                    int maxC = (pi == i) ? c : dspInterruptEvents[pi].length;
                    for (int pc = 0; pc < maxC; pc++) {
                        if (dspInterruptEvents[pi][pc] == h) {
                            duplicate = true;
                            break dupCheck;
                        }
                    }
                }
                if (!duplicate) {
                    signalDspEventHandle(h);
                }
            }
        }
    }

    public boolean hasGspFramebuffer() { return gspFramebufferActive && (topFbAddr != 0 || bottomFbAddr != 0); }
    public int topFbAddr() { return topFbAddr; }
    public int topRightFbAddr() { return topRightFbAddr; }
    public int topFbFormat() { return topFbFormat; }
    public int topFbStride() { return topFbStride; }
    public int bottomFbAddr() { return bottomFbAddr; }
    public int bottomFbFormat() { return bottomFbFormat; }
    public int bottomFbStride() { return bottomFbStride; }
    public int svcCount() { return svcCount; }
    public int ipcCount() { return ipcCount; }
    public List<String> debugLog() { return List.copyOf(debugLog); }

    public long y2rConversionCount() { return y2rConversionCount; }
    public long takeY2rNanos() { long v = y2rFrameNanos; y2rFrameNanos = 0L; return v; }

    public int workerThreadCount() { return workerThreads.size(); }
    public Arm11Cpu workerThread(int index) { return workerThreads.get(index); }

    /**
     * Priority-preemptive, core-affinity-aware ARM11 frame scheduler locked to the exact
     * 268.123480 MHz SystemTick budget for the frame (Core 0 App Core + Core 1 Sys/Aux Core).
     * Blocked threads consume 0 CPU cycles and wake only on kernel signals, arbiter SIGNAL,
     * mutex/semaphore release, thread exit, timer expiry, or explicit timeout deadlines.
     */
    public void runFrameScheduler(Arm11Cpu core0Main, long targetEndTick, double cpi) {
        if (core0Main != null) core0Main.setCpi(cpi);
        for (int i = 0; i < workerThreads.size(); i++) {
            workerThreads.get(i).setCpi(cpi);
        }
        if (systemTick >= nextKernelDeadlineTick) {
            processKernelDeadlines();
        }

        int guard = 0;
        while (systemTick < targetEndTick && guard++ < 4096) {
            Arm11Cpu pick0 = selectBestReadyThread(core0Main, 0, null);
            Arm11Cpu pick1 = selectBestReadyThread(core0Main, 1, pick0);

            if (pick0 == null && pick1 == null) {
                // Every thread is blocked/halted: fast-forward directly to the next timer/timeout or VBlank!
                long nextTick = Math.min(targetEndTick, nextKernelDeadlineTick);
                if (nextTick > systemTick) {
                    long delta = nextTick - systemTick;
                    advanceTicks(delta);
                    if (core0Main != null) core0Main.recordKernelIdleSkip(delta);
                } else {
                    break;
                }
                continue;
            }

            long nextStop = Math.min(targetEndTick, nextKernelDeadlineTick);
            long remainingCycles = Math.max(1L, nextStop - systemTick);
            int remainingInsns = (int) Math.min(Integer.MAX_VALUE / 2, Math.max(1L, Math.round(remainingCycles / cpi)));

            boolean singleReadyOnly = (pick1 == null) && !hasOtherReadyThread(core0Main, pick0);
            int quantum = singleReadyOnly ? remainingInsns : Math.min(remainingInsns, SCHEDULER_QUANTUM_INSNS);
            boolean sampleDiag = (remainingInsns <= quantum);

            long tickBefore = systemTick;
            if (pick0 != null) {
                pick0.setRunningCore(0);
                pick0.setTickSink(tickSink);
                currentRunningCore0 = pick0;
                int ran0 = pick0.runSlice(quantum, sampleDiag);
                currentRunningCore0 = null;
                pick0.setTickSink(null);
                if (pick0.isRunnable()) {
                    pick0.setRrOrder(++rrSequence);
                }

                // Concurrent Core 1 execution alongside Core 0 (does not double-advance SystemTick)
                if (pick1 != null && pick1.isRunnable()) {
                    int q1 = Math.max(1, Math.min(quantum, Math.max(ran0, 4096)));
                    pick1.setRunningCore(1);
                    pick1.setTickSink(null);
                    currentRunningCore1 = pick1;
                    pick1.runSlice(q1, sampleDiag);
                    currentRunningCore1 = null;
                    if (pick1.isRunnable()) {
                        pick1.setRrOrder(++rrSequence);
                    }
                }
            } else {
                // Core 0 is idle while Core 1 has a ready thread: Core 1 drives SystemTick
                pick1.setRunningCore(1);
                pick1.setTickSink(tickSink);
                currentRunningCore1 = pick1;
                pick1.runSlice(quantum, sampleDiag);
                currentRunningCore1 = null;
                pick1.setTickSink(null);
                if (pick1.isRunnable()) {
                    pick1.setRrOrder(++rrSequence);
                }
            }

            if (systemTick == tickBefore) {
                // Thread blocked/yielded on first instruction without advancing clock: nudge safely
                advanceTicks(Math.min(16L, Math.max(1L, targetEndTick - systemTick)));
            }
        }

        if (core0Main != null) {
            core0Main.setTickSink(tickSink);
        }
        if (targetEndTick > systemTick) {
            advanceTicks(targetEndTick - systemTick);
        }
    }

    private Arm11Cpu selectBestReadyThread(Arm11Cpu core0Main, int coreSlot, Arm11Cpu exclude) {
        Arm11Cpu best = null;
        if (core0Main != null && core0Main != exclude && core0Main.isRunnable() && core0Main.canRunOnCore(coreSlot)) {
            best = core0Main;
        }
        for (int i = 0; i < workerThreads.size(); i++) {
            Arm11Cpu th = workerThreads.get(i);
            if (th == exclude || !th.isRunnable() || !th.canRunOnCore(coreSlot)) continue;
            if (best == null || th.priority() < best.priority()
                    || (th.priority() == best.priority() && th.rrOrder() < best.rrOrder())) {
                best = th;
            }
        }
        return best;
    }

    private boolean hasOtherReadyThread(Arm11Cpu core0Main, Arm11Cpu chosen) {
        if (core0Main != null && core0Main != chosen && core0Main.isRunnable()) return true;
        for (int i = 0; i < workerThreads.size(); i++) {
            Arm11Cpu th = workerThreads.get(i);
            if (th != chosen && th.isRunnable()) return true;
        }
        return false;
    }

    /** Executes one cooperative time slice on every runnable spawned ARM11 thread (legacy helper). */
    public void runWorkerThreads(int instructionsPerThread) {
        for (int i = 0; i < workerThreads.size(); i++) {
            Arm11Cpu th = workerThreads.get(i);
            if (th.isRunnable()) {
                th.runSlice(instructionsPerThread);
            }
        }
    }

    void saveState(StateCodec.Writer w) {
        w.writeInt(nextHeapAlloc);
        w.writeInt(nextLinearAlloc);
        w.writeLong(systemTick);
        w.writeInt(svcCount);
        w.writeInt(ipcCount);
        w.writeInt(topFbAddr);
        w.writeInt(topRightFbAddr);
        w.writeInt(topFbStride);
        w.writeInt(topFbFormat);
        w.writeInt(bottomFbAddr);
        w.writeInt(bottomFbStride);
        w.writeInt(bottomFbFormat);
        w.writeBoolean(gspFramebufferActive);
        w.writeInt(workerThreads.size());
        for (Arm11Cpu th : workerThreads) {
            th.saveState(w);
        }
    }

    void loadState(StateCodec.Reader rd) {
        nextHeapAlloc = rd.readInt();
        nextLinearAlloc = rd.readInt();
        systemTick = rd.readLong();
        svcCount = rd.readInt();
        ipcCount = rd.readInt();
        topFbAddr = rd.readInt();
        topRightFbAddr = rd.readInt();
        topFbStride = rd.readInt();
        topFbFormat = rd.readInt();
        bottomFbAddr = rd.readInt();
        bottomFbStride = rd.readInt();
        bottomFbFormat = rd.readInt();
        gspFramebufferActive = rd.readBoolean();
        int count = rd.readInt();
        workerThreads.clear();
        for (int i = 0; i < count; i++) {
            Arm11Cpu th = new Arm11Cpu(i + 2, mem, this, sharedJit);
            th.loadState(rd);
            workerThreads.add(th);
        }
    }

    @Override
    public void handleSvc(Arm11Cpu cpu, int svcNumber) {
        svcCount++;
        DeveloperDiagnostics.Collector diag = diagnostics;
        if (diag != null && diag.isEnabled() && svcNumber != 0x32) {
            diag.recordCall("3DS-SVC", svcName(svcNumber),
                    String.format("core=%d pc=0x%08X r0=0x%08X", cpu.coreId(), cpu.pc(), cpu.reg(0)), false);
        }
        switch (svcNumber) {
            case 0x01 -> svcControlMemory(cpu);
            case 0x02 -> svcQueryMemory(cpu);
            case 0x03 -> {
                cpu.setWaitReason("Finalizada (ExitProcess)");
                cpu.setHalted(true); // ExitProcess
            }
            case 0x08 -> { // CreateThread(prio=r0, entry=r1, arg=r2, stackTop=r3, procId=r4)
                int rawPrio = cpu.reg(0);
                int prio = (rawPrio >= 0 && rawPrio <= 63) ? rawPrio : cpu.priority();
                int entry = cpu.reg(1);
                int arg = cpu.reg(2);
                int stackTop = cpu.reg(3);
                int procId = cpu.reg(4);
                KernelHandle th = createHandle(HandleKind.THREAD, "thread");
                if (entry != 0) {
                    // Reuse any exited (halted) worker thread slot before appending, preventing
                    // games that spawn many short-lived async loader threads (e.g. Pokemon X)
                    // from hitting the pool cap and stalling forever waiting for a dropped thread.
                    int slot = -1;
                    for (int i = 0; i < workerThreads.size(); i++) {
                        if (workerThreads.get(i).isHalted()) {
                            slot = i;
                            break;
                        }
                    }
                    int tid = nextThreadId++;
                    int tlsIdx = slot >= 0 ? (slot + 2) : (workerThreads.size() + 2);
                    if (slot >= 0 || workerThreads.size() < 64) {
                        int tlsAddr = N3dsMemory.TLS_BASE + tlsIdx * N3dsMemory.TLS_STRIDE;
                        mem.mapRange(tlsAddr, N3dsMemory.PAGE_SIZE);
                        Arm11Cpu worker = new Arm11Cpu(tid, mem, this, sharedJit);
                        worker.setThreadName(String.format(Locale.ROOT, "Worker #%d (0x%08X)", tid, entry));
                        worker.setDiagnosticTracing(diagTraceEnabled);
                        worker.setPriority(prio);
                        worker.setProcessorId(procId);
                        worker.setRrOrder(++rrSequence);
                        worker.reset(entry, stackTop != 0 ? stackTop : (N3dsMemory.STACK_TOP - 0x8000 * tlsIdx),
                                tlsAddr, false);
                        worker.setReg(0, arg);
                        th.intValue = tid;
                        th.threadRef = worker;
                        if (slot >= 0) {
                            workerThreads.set(slot, worker);
                        } else {
                            workerThreads.add(worker);
                        }
                        maybePreemptFor(worker);
                    }
                }
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, th.id);
            }
            case 0x09 -> { // ExitThread
                cpu.setWaitReason("Finalizada (ExitThread)");
                cpu.setHalted(true);
                signalThreadExit(cpu);
            }
            case 0x0A -> { // SleepThread(nsLo=r0, nsHi=r1)
                long ns = Integer.toUnsignedLong(cpu.reg(0)) | ((long) cpu.reg(1) << 32);
                cpu.setReg(0, RESULT_SUCCESS);
                if (ns <= 0L) {
                    // Per 3dbrew: 0, -1, -2 yield the current time slice without blocking
                    cpu.setRrOrder(++rrSequence);
                    cpu.requestYield();
                } else {
                    long deadline = systemTick + nsToTicks(ns);
                    cpu.blockOnSleep(deadline, String.format(Locale.ROOT, "SleepThread(ns=%d)", ns));
                    if (deadline < nextKernelDeadlineTick) nextKernelDeadlineTick = deadline;
                }
            }
            case 0x0B -> { // GetThreadPriority(threadHandle=r1) -> r0=res, r1=priority
                Arm11Cpu target = findThreadByHandle(cpu, cpu.reg(1));
                if (target != null) {
                    cpu.setReg(0, RESULT_SUCCESS);
                    cpu.setReg(1, target.priority());
                } else {
                    cpu.setReg(0, RESULT_INVALID_HANDLE);
                    cpu.setReg(1, 0x30);
                }
            }
            case 0x0C -> { // SetThreadPriority(threadHandle=r0, prio=r1)
                Arm11Cpu target = findThreadByHandle(cpu, cpu.reg(0));
                int newPrio = cpu.reg(1);
                if (target == null) {
                    cpu.setReg(0, RESULT_INVALID_HANDLE);
                } else if (newPrio < 0 || newPrio > 63) {
                    cpu.setReg(0, 0xE0E0_1BFD); // Invalid priority
                } else {
                    target.setPriority(newPrio);
                    cpu.setReg(0, RESULT_SUCCESS);
                    maybePreemptFor(target);
                }
            }
            case 0x0D -> { // GetThreadAffinityMask(outPtr=r0, threadHandle=r1, procCount=r2)
                Arm11Cpu target = findThreadByHandle(cpu, cpu.reg(1));
                int outPtr = cpu.reg(0);
                if (target != null && outPtr != 0) {
                    mem.write8(outPtr, target.affinityMask());
                }
                cpu.setReg(0, target != null ? RESULT_SUCCESS : RESULT_INVALID_HANDLE);
            }
            case 0x0E -> { // SetThreadAffinityMask(threadHandle=r0, maskPtr=r1, procCount=r2)
                Arm11Cpu target = findThreadByHandle(cpu, cpu.reg(0));
                int maskPtr = cpu.reg(1);
                if (target != null && maskPtr != 0) {
                    target.setAffinityMask(mem.read8(maskPtr));
                }
                cpu.setReg(0, target != null ? RESULT_SUCCESS : RESULT_INVALID_HANDLE);
            }
            case 0x0F -> { // GetThreadIdealProcessor(threadHandle=r1) -> r0=res, r1=processorId
                Arm11Cpu target = findThreadByHandle(cpu, cpu.reg(1));
                cpu.setReg(0, target != null ? RESULT_SUCCESS : RESULT_INVALID_HANDLE);
                cpu.setReg(1, target != null ? target.processorId() : 0);
            }
            case 0x10 -> { // SetThreadIdealProcessor(threadHandle=r0, procId=r1)
                Arm11Cpu target = findThreadByHandle(cpu, cpu.reg(0));
                if (target != null) {
                    target.setProcessorId(cpu.reg(1));
                    cpu.setReg(0, RESULT_SUCCESS);
                } else {
                    cpu.setReg(0, RESULT_INVALID_HANDLE);
                }
            }
            case 0x11 -> cpu.setReg(0, cpu.runningCore()); // GetProcessorID
            case 0x13 -> { // CreateMutex(initialLocked=r1) -> r0=res, r1=handle
                KernelHandle m = createHandle(HandleKind.MUTEX, "mutex");
                if (cpu.reg(1) != 0) {
                    m.mutexOwner = cpu;
                    m.mutexLockCount = 1;
                }
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, m.id);
            }
            case 0x14 -> { // ReleaseMutex(handle=r0)
                KernelHandle m = handles.get(cpu.reg(0));
                if (m != null && m.kind == HandleKind.MUTEX) {
                    if (m.mutexOwner == cpu) {
                        m.mutexLockCount--;
                        if (m.mutexLockCount <= 0) {
                            m.mutexLockCount = 0;
                            m.mutexOwner = null;
                            notifyObjectSignaled(m);
                        }
                    } else if (m.mutexOwner == null) {
                        notifyObjectSignaled(m);
                    }
                }
                cpu.setReg(0, RESULT_SUCCESS);
            }
            case 0x15 -> { // CreateSemaphore(initialCount=r1, maxCount=r2)
                KernelHandle s = createHandle(HandleKind.SEMAPHORE, "sem");
                s.semMax = Math.max(1, cpu.reg(2));
                s.semCount = Math.max(0, Math.min(s.semMax, cpu.reg(1)));
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, s.id);
            }
            case 0x16 -> { // ReleaseSemaphore(outPrev=r0, handle=r1, releaseCount=r2) -> r0=res, r1=prevCount
                KernelHandle s = handles.get(cpu.reg(1));
                int releaseCount = cpu.reg(2);
                if (s == null || s.kind != HandleKind.SEMAPHORE) {
                    cpu.setReg(0, RESULT_INVALID_HANDLE);
                    cpu.setReg(1, 0);
                } else {
                    int prev = s.semCount;
                    if (releaseCount < 0 || (long) s.semCount + (long) releaseCount > s.semMax) {
                        cpu.setReg(0, 0xD900_1BFA); // Out of range
                        cpu.setReg(1, prev);
                    } else {
                        s.semCount += releaseCount;
                        cpu.setReg(0, RESULT_SUCCESS);
                        cpu.setReg(1, prev);
                        if (releaseCount > 0) {
                            notifyObjectSignaled(s);
                        }
                    }
                }
            }
            case 0x17 -> { // CreateEvent(resetType=r1)
                KernelHandle e = createHandle(HandleKind.EVENT, "event");
                e.resetType = cpu.reg(1) & 3;
                e.signaled = false;
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, e.id);
            }
            case 0x18 -> { // SignalEvent
                signalEventHandle(cpu.reg(0));
                cpu.setReg(0, RESULT_SUCCESS);
            }
            case 0x19 -> { // ClearEvent
                int evId = cpu.reg(0);
                KernelHandle ev = handles.get(evId);
                if (ev != null) {
                    ev.signaled = false;
                    ev.irqPendingAccounted = false;
                    if (isGspEventHandle(evId)) {
                        syncAllGspQueues();
                    }
                    clearStickyWakeGuardFor(ev);
                }
                cpu.setReg(0, RESULT_SUCCESS);
            }
            case 0x1A -> { // CreateTimer(resetType=r1) -> r0=res, r1=handle
                KernelHandle t = createHandle(HandleKind.TIMER, "timer");
                t.resetType = cpu.reg(1) & 3;
                t.signaled = false;
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, t.id);
            }
            case 0x1B -> { // SetTimer(timer=r0, initial=r2:r3, interval=r1:r4)
                KernelHandle t = handles.get(cpu.reg(0));
                if (t == null || t.kind != HandleKind.TIMER) {
                    cpu.setReg(0, RESULT_INVALID_HANDLE);
                } else {
                    long initialNs = Integer.toUnsignedLong(cpu.reg(2)) | ((long) cpu.reg(3) << 32);
                    long intervalNs = Integer.toUnsignedLong(cpu.reg(1)) | ((long) cpu.reg(4) << 32);
                    t.timerIntervalTicks = intervalNs > 0L ? nsToTicks(intervalNs) : 0L;
                    if (initialNs <= 0L) {
                        t.signaled = true;
                        clearStickyWakeGuardFor(t);
                        if (t.timerIntervalTicks > 0L) {
                            t.timerActive = true;
                            t.timerNextFireTick = systemTick + t.timerIntervalTicks;
                            if (!activeTimers.contains(t)) activeTimers.add(t);
                            if (t.timerNextFireTick < nextKernelDeadlineTick) {
                                nextKernelDeadlineTick = t.timerNextFireTick;
                            }
                        } else {
                            t.timerActive = false;
                            activeTimers.remove(t);
                        }
                        notifyObjectSignaled(t);
                    } else {
                        t.timerActive = true;
                        t.timerNextFireTick = systemTick + nsToTicks(initialNs);
                        if (!activeTimers.contains(t)) activeTimers.add(t);
                        if (t.timerNextFireTick < nextKernelDeadlineTick) {
                            nextKernelDeadlineTick = t.timerNextFireTick;
                        }
                    }
                    cpu.setReg(0, RESULT_SUCCESS);
                }
            }
            case 0x1C -> { // CancelTimer(timer=r0)
                KernelHandle t = handles.get(cpu.reg(0));
                if (t != null && t.kind == HandleKind.TIMER) {
                    t.timerActive = false;
                    activeTimers.remove(t);
                    recomputeNextDeadline();
                }
                cpu.setReg(0, RESULT_SUCCESS);
            }
            case 0x1D -> { // ClearTimer(timer=r0)
                KernelHandle t = handles.get(cpu.reg(0));
                if (t != null && t.kind == HandleKind.TIMER) {
                    t.signaled = false;
                    clearStickyWakeGuardFor(t);
                }
                cpu.setReg(0, RESULT_SUCCESS);
            }
            case 0x1E -> { // CreateMemoryBlock
                int addr = cpu.reg(1);
                int size = cpu.reg(2);
                if (addr == 0) addr = allocHeap(size, false);
                mem.mapRange(addr, Math.max(N3dsMemory.PAGE_SIZE, size));
                KernelHandle sh = createHandle(HandleKind.SHARED_MEM, "memblock");
                sh.intValue = addr;
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, sh.id);
            }
            case 0x1F -> { // MapMemoryBlock
                int hId = cpu.reg(0);
                int addr = cpu.reg(1);
                KernelHandle sh = handles.get(hId);
                if (sh != null && addr != 0) {
                    mem.mapRange(addr, hId == sharedFontHandle ? 0x8000 : 0x2000);
                    sh.intValue = addr;
                    if (hId == hidSharedHandle) {
                        mem.setHidSharedMemAddress(addr);
                    } else if (hId == sharedFontHandle && addr != SHARED_FONT_ADDR) {
                        if (loadedSharedFontBytes != null && loadedSharedFontBytes.length >= 0x100) {
                            writeSharedFontTo(addr, loadedSharedFontBytes);
                        } else {
                            initMinimalSharedFont(addr);
                        }
                    }
                }
                cpu.setReg(0, RESULT_SUCCESS);
            }
            case 0x20 -> cpu.setReg(0, RESULT_SUCCESS); // UnmapMemoryBlock
            case 0x21 -> { // CreateAddressArbiter
                KernelHandle arb = createHandle(HandleKind.ARBITER, "arbiter");
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, arb.id);
            }
            case 0x22 -> svcArbitrateAddress(cpu);
            case 0x23 -> { // CloseHandle
                KernelHandle removed = handles.remove(cpu.reg(0));
                if (removed != null && removed.kind == HandleKind.TIMER) {
                    removed.timerActive = false;
                    activeTimers.remove(removed);
                    recomputeNextDeadline();
                }
                cpu.setReg(0, RESULT_SUCCESS);
            }
            case 0x24 -> svcWaitSynchronization1(cpu);
            case 0x25 -> svcWaitSynchronizationN(cpu);
            case 0x27 -> { // DuplicateHandle(handle=r1) -> aliases the underlying kernel object
                int srcId = cpu.reg(1);
                KernelHandle src = handles.get(srcId);
                int dupId = nextHandle++;
                if (src != null) {
                    handles.put(dupId, src);
                } else {
                    handles.put(dupId, new KernelHandle(dupId, HandleKind.EVENT, "dup"));
                }
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, dupId);
            }
            case 0x28 -> { // GetSystemTick (returns 64-bit in r0:r1)
                cpu.setReg(0, (int) systemTick);
                cpu.setReg(1, (int) (systemTick >>> 32));
            }
            case 0x2A -> { // GetSystemInfo(type=r1, param=r2) -> r0=res, r1:r2=value
                int type = cpu.reg(1);
                int param = cpu.reg(2);
                long val = (type == 0 && param == 0) ? (64L * 1024 * 1024) : 0L;
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, (int) val);
                cpu.setReg(2, (int) (val >>> 32));
            }
            case 0x2B -> { // GetProcessInfo(proc=r1, type=r2)
                int type = cpu.reg(2);
                long val = switch (type) {
                    case 2 -> 64L * 1024 * 1024; // private memory used/limit
                    case 20 -> 0x0400_0000L;     // linear memory size (64 MiB)
                    default -> 0L;
                };
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, (int) val);
                cpu.setReg(2, (int) (val >>> 32));
            }
            case 0x2D -> svcConnectToPort(cpu);
            case 0x32 -> svcSendSyncRequest(cpu);
            case 0x35 -> { cpu.setReg(0, RESULT_SUCCESS); cpu.setReg(1, 0x10); } // GetProcessId
            case 0x36 -> { cpu.setReg(0, RESULT_SUCCESS); cpu.setReg(1, 0x10); } // GetProcessIdOfThread
            case 0x37 -> { // GetThreadId(threadHandle=r1) -> r0=res, r1=threadId
                int tid = cpu.coreId() + 1;
                int thHandle = cpu.reg(1);
                if (thHandle != 0xFFFF_8000 && thHandle != 0) {
                    KernelHandle h = handles.get(thHandle);
                    if (h != null && h.intValue > 0) tid = h.intValue;
                }
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, tid);
            }
            case 0x38 -> { // GetResourceLimit(proc=r1)
                KernelHandle rl = createHandle(HandleKind.SERVICE, "reslimit");
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, rl.id);
            }
            case 0x39, 0x3A -> { // GetResourceLimitLimitValues / CurrentValues(outPtr=r0, rl=r1, namesPtr=r2, count=r3)
                int outPtr = cpu.reg(0);
                int namesPtr = cpu.reg(2);
                int count = Math.max(0, Math.min(16, cpu.reg(3)));
                boolean isLimit = (svcNumber == 0x39);
                for (int i = 0; i < count; i++) {
                    int name = mem.read32(namesPtr + i * 4);
                    long val = (isLimit && name == 1) ? (64L * 1024 * 1024)
                            : (isLimit && name == 2) ? 32L : (isLimit ? 100L : 0L);
                    mem.write64(outPtr + i * 8, val);
                }
                cpu.setReg(0, RESULT_SUCCESS);
            }
            case 0x3D -> svcOutputDebugString(cpu);
            case 0x4F -> svcReplyAndReceive(cpu);
            default -> {
                if (diag != null && diag.isEnabled()) {
                    diag.recordUnsupported("3DS-SVC", String.format("0x%02X", svcNumber),
                            String.format("core=%d pc=0x%08X r0=0x%08X", cpu.coreId(), cpu.pc(), cpu.reg(0)));
                }
                cpu.setReg(0, RESULT_SUCCESS);
            }
        }
    }

    /**
     * Full 3dbrew ArbitrateAddress (SVC 0x22) supporting all 5 types (0..4):
     * 0=SIGNAL (priority-ordered wake, negative count wakes all),
     * 1=WAIT_IF_LESS_THAN, 2=DECREMENT_AND_WAIT_IF_LESS_THAN (atomic decrement before compare),
     * 3=WAIT_IF_LESS_THAN_TIMEOUT, 4=DECREMENT_AND_WAIT_IF_LESS_THAN_TIMEOUT.
     */
    private void svcArbitrateAddress(Arm11Cpu cpu) {
        int arbiter = cpu.reg(0);
        int addr = cpu.reg(1);
        int type = cpu.reg(2);
        int value = cpu.reg(3);

        switch (type) {
            case 0 -> { // SIGNAL
                KernelHandle arbObj = handles.get(arbiter);
                waiterScratch.clear();
                if (mainCore != null && isWaitingOnArbiter(mainCore, arbiter, arbObj, addr)) {
                    waiterScratch.add(mainCore);
                }
                for (int i = 0; i < workerThreads.size(); i++) {
                    Arm11Cpu w = workerThreads.get(i);
                    if (isWaitingOnArbiter(w, arbiter, arbObj, addr)) {
                        waiterScratch.add(w);
                    }
                }
                if (!waiterScratch.isEmpty() && value != 0) {
                    waiterScratch.sort(WAITER_PRIORITY_ORDER);
                    int toWake = value < 0 ? waiterScratch.size() : Math.min(value, waiterScratch.size());
                    for (int i = 0; i < toWake; i++) {
                        Arm11Cpu w = waiterScratch.get(i);
                        w.setReg(0, RESULT_SUCCESS);
                        w.wakeToReady(++rrSequence);
                        maybePreemptFor(w);
                    }
                    recomputeNextDeadline();
                }
                waiterScratch.clear();
                cpu.setReg(0, RESULT_SUCCESS);
            }
            case 1, 3 -> { // WAIT_IF_LESS_THAN / WAIT_IF_LESS_THAN_TIMEOUT
                int cur = mem.read32(addr);
                if (cur < value) {
                    long deadline = -1L;
                    if (type == 3) {
                        long ns = Integer.toUnsignedLong(cpu.reg(4)) | ((long) cpu.reg(5) << 32);
                        if (ns == 0L) {
                            cpu.setReg(0, RESULT_TIMEOUT);
                            return;
                        }
                        if (ns > 0L) deadline = systemTick + nsToTicks(ns);
                    }
                    cpu.blockOnArbiter(arbiter, addr, deadline, ++waitSequence, String.format(Locale.ROOT,
                            "ArbitrateAddress(addr=0x%08X, type=%d, cur=%d < val=%d)", addr, type, cur, value));
                    if (deadline >= 0L && deadline < nextKernelDeadlineTick) {
                        nextKernelDeadlineTick = deadline;
                    }
                } else {
                    cpu.setReg(0, RESULT_SUCCESS);
                }
            }
            case 2, 4 -> { // DECREMENT_AND_WAIT_IF_LESS_THAN[_TIMEOUT] (atomic decrement BEFORE compare per 3dbrew)
                int updated = mem.read32(addr) - 1;
                mem.write32(addr, updated);
                invalidateExclusivesAt(addr);
                if (updated < value) {
                    long deadline = -1L;
                    if (type == 4) {
                        long ns = Integer.toUnsignedLong(cpu.reg(4)) | ((long) cpu.reg(5) << 32);
                        if (ns == 0L) {
                            cpu.setReg(0, RESULT_TIMEOUT);
                            return;
                        }
                        if (ns > 0L) deadline = systemTick + nsToTicks(ns);
                    }
                    cpu.blockOnArbiter(arbiter, addr, deadline, ++waitSequence, String.format(Locale.ROOT,
                            "ArbitrateAddress(addr=0x%08X, dec, val=%d < %d)", addr, updated, value));
                    if (deadline >= 0L && deadline < nextKernelDeadlineTick) {
                        nextKernelDeadlineTick = deadline;
                    }
                } else {
                    cpu.setReg(0, RESULT_SUCCESS);
                }
            }
            default -> cpu.setReg(0, 0xD8E0_07ED); // Invalid enum value
        }
    }

    private boolean isWaitingOnArbiter(Arm11Cpu th, int arbiterId, KernelHandle arbObj, int addr) {
        if (th.threadState() != Arm11Cpu.ThreadState.WAITING_ARBITER) return false;
        if (th.waitArbiterAddress() != addr) return false;
        if (th.waitArbiterHandle() == arbiterId) return true;
        return arbObj != null && handles.get(th.waitArbiterHandle()) == arbObj;
    }

    /** True blocking WaitSynchronization1 (SVC 0x24) for EVENT, TIMER, SEMAPHORE, MUTEX and THREAD handles. */
    private void svcWaitSynchronization1(Arm11Cpu cpu) {
        int hid = cpu.reg(0);
        KernelHandle h = handles.get(hid);
        if (h != null && isGspEventHandle(hid)) {
            syncAllGspQueues();
        }
        if (!isWaitableHandle(h)) {
            cpu.setReg(0, RESULT_SUCCESS);
            return;
        }
        if (isHandleReadyFor(h, cpu)) {
            acquireHandleFor(h, cpu);
            cpu.setReg(0, RESULT_SUCCESS);
            if ((h.kind == HandleKind.EVENT || h.kind == HandleKind.TIMER)
                    && h.resetType == 1 && !"apt:resume".equals(h.name)) {
                if (cpu.lastStickyWakeHandle() == hid) {
                    // Guard against tight spin if guest waits repeatedly on sticky event without ClearEvent
                    cpu.setRrOrder(++rrSequence);
                    cpu.requestYield();
                } else {
                    cpu.setLastStickyWakeHandle(hid);
                }
            }
            return;
        }
        long ns = Integer.toUnsignedLong(cpu.reg(2)) | ((long) cpu.reg(3) << 32);
        if (ns == 0L) {
            cpu.setReg(0, RESULT_TIMEOUT);
            return;
        }
        long deadline = ns < 0L ? -1L : (systemTick + nsToTicks(ns));
        waitHandlesScratch[0] = hid;
        cpu.blockOnSync(waitHandlesScratch, 1, false, false, deadline, ++waitSequence,
                String.format(Locale.ROOT, "WaitSync1(%s 0x%X:%s, signaled=false)", h.kind, hid, h.name));
        if (deadline >= 0L && deadline < nextKernelDeadlineTick) {
            nextKernelDeadlineTick = deadline;
        }
    }

    /** True blocking WaitSynchronizationN (SVC 0x25) supporting waitAll=false and waitAll=true with real queues. */
    private void svcWaitSynchronizationN(Arm11Cpu cpu) {
        int handlesPtr = cpu.reg(1);
        int count = Math.max(0, Math.min(waitHandlesScratch.length, cpu.reg(2)));
        boolean waitAll = cpu.reg(3) != 0;
        long ns = Integer.toUnsignedLong(cpu.reg(0)) | ((long) cpu.reg(4) << 32);
        if (count == 0) {
            if (ns == 0L) {
                cpu.setReg(0, RESULT_TIMEOUT);
                cpu.setReg(1, -1);
            } else {
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, 0);
            }
            return;
        }
        for (int i = 0; i < count; i++) {
            int hid = mem.read32(handlesPtr + i * 4);
            waitHandlesScratch[i] = hid;
            if (isGspEventHandle(hid)) syncAllGspQueues();
        }
        if (waitAll) {
            boolean allReady = true;
            for (int i = 0; i < count; i++) {
                KernelHandle h = handles.get(waitHandlesScratch[i]);
                if (isWaitableHandle(h) && !isHandleReadyFor(h, cpu)) {
                    allReady = false;
                    break;
                }
            }
            if (allReady) {
                for (int i = 0; i < count; i++) {
                    acquireHandleFor(handles.get(waitHandlesScratch[i]), cpu);
                }
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, 0);
                return;
            }
        } else {
            for (int i = 0; i < count; i++) {
                int hid = waitHandlesScratch[i];
                KernelHandle h = handles.get(hid);
                if (!isWaitableHandle(h) || isHandleReadyFor(h, cpu)) {
                    if (h != null) acquireHandleFor(h, cpu);
                    cpu.setReg(0, RESULT_SUCCESS);
                    cpu.setReg(1, i);
                    if (h != null && (h.kind == HandleKind.EVENT || h.kind == HandleKind.TIMER)
                            && h.resetType == 1 && !"apt:resume".equals(h.name)) {
                        if (cpu.lastStickyWakeHandle() == hid) {
                            cpu.setRrOrder(++rrSequence);
                            cpu.requestYield();
                        } else {
                            cpu.setLastStickyWakeHandle(hid);
                        }
                    }
                    return;
                }
            }
        }
        if (ns == 0L) {
            cpu.setReg(0, RESULT_TIMEOUT);
            cpu.setReg(1, -1);
            return;
        }
        long deadline = ns < 0L ? -1L : (systemTick + nsToTicks(ns));
        cpu.blockOnSync(waitHandlesScratch, count, waitAll, true, deadline, ++waitSequence,
                describeWaitHandles(handlesPtr, count));
        if (deadline >= 0L && deadline < nextKernelDeadlineTick) {
            nextKernelDeadlineTick = deadline;
        }
    }

    /** True blocking ReplyAndReceive (SVC 0x4F: r1=handlesPtr, r2=handleCount, r3=replyTarget). */
    private void svcReplyAndReceive(Arm11Cpu cpu) {
        int handlesPtr = cpu.reg(1);
        int count = Math.max(0, Math.min(waitHandlesScratch.length, cpu.reg(2)));
        int replyTarget = cpu.reg(3);
        if (replyTarget != 0) {
            KernelHandle reply = handles.get(replyTarget);
            if (reply != null && reply.kind == HandleKind.EVENT) {
                reply.signaled = true;
                notifyObjectSignaled(reply);
            }
        }
        if (count == 0) {
            cpu.setReg(0, RESULT_NO_HANDLES);
            cpu.setReg(1, -1);
            return;
        }
        for (int i = 0; i < count; i++) {
            int hid = mem.read32(handlesPtr + i * 4);
            waitHandlesScratch[i] = hid;
            KernelHandle h = handles.get(hid);
            if (isWaitableHandle(h) && isHandleReadyFor(h, cpu)) {
                acquireHandleFor(h, cpu);
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, i);
                return;
            }
        }
        cpu.blockOnSync(waitHandlesScratch, count, false, true, -1L, ++waitSequence,
                "ReplyAndReceive(" + describeWaitHandles(handlesPtr, count) + ")");
    }

    private static String svcName(int svc) {
        return switch (svc) {
            case 0x01 -> "0x01 ControlMemory";
            case 0x02 -> "0x02 QueryMemory";
            case 0x03 -> "0x03 ExitProcess";
            case 0x08 -> "0x08 CreateThread";
            case 0x09 -> "0x09 ExitThread";
            case 0x0A -> "0x0A SleepThread";
            case 0x0B -> "0x0B GetThreadPriority";
            case 0x0C -> "0x0C SetThreadPriority";
            case 0x0D -> "0x0D GetThreadAffinityMask";
            case 0x0E -> "0x0E SetThreadAffinityMask";
            case 0x0F -> "0x0F GetThreadIdealProcessor";
            case 0x10 -> "0x10 SetThreadIdealProcessor";
            case 0x11 -> "0x11 GetProcessorID";
            case 0x13 -> "0x13 CreateMutex";
            case 0x14 -> "0x14 ReleaseMutex";
            case 0x15 -> "0x15 CreateSemaphore";
            case 0x16 -> "0x16 ReleaseSemaphore";
            case 0x17 -> "0x17 CreateEvent";
            case 0x18 -> "0x18 SignalEvent";
            case 0x19 -> "0x19 ClearEvent";
            case 0x1A -> "0x1A CreateTimer";
            case 0x1B -> "0x1B SetTimer";
            case 0x1C -> "0x1C CancelTimer";
            case 0x1D -> "0x1D ClearTimer";
            case 0x1E -> "0x1E CreateMemoryBlock";
            case 0x1F -> "0x1F MapMemoryBlock";
            case 0x20 -> "0x20 UnmapMemoryBlock";
            case 0x21 -> "0x21 CreateAddressArbiter";
            case 0x22 -> "0x22 ArbitrateAddress";
            case 0x23 -> "0x23 CloseHandle";
            case 0x24 -> "0x24 WaitSynchronization1";
            case 0x25 -> "0x25 WaitSynchronizationN";
            case 0x27 -> "0x27 DuplicateHandle";
            case 0x28 -> "0x28 GetSystemTick";
            case 0x2A -> "0x2A GetSystemInfo";
            case 0x2B -> "0x2B GetProcessInfo";
            case 0x2D -> "0x2D ConnectToPort";
            case 0x32 -> "0x32 SendSyncRequest";
            case 0x35 -> "0x35 GetProcessId";
            case 0x36 -> "0x36 GetProcessIdOfThread";
            case 0x37 -> "0x37 GetThreadId";
            case 0x38 -> "0x38 GetResourceLimit";
            case 0x39 -> "0x39 GetResourceLimitLimitValues";
            case 0x3A -> "0x3A GetResourceLimitCurrentValues";
            case 0x3D -> "0x3D OutputDebugString";
            case 0x4F -> "0x4F ReplyAndReceive";
            default -> String.format("0x%02X", svc);
        };
    }

    private void stubUnsupportedIpc(String service, int cmdBuf, int cmdId) {
        DeveloperDiagnostics.Collector diag = diagnostics;
        if (diag != null && diag.isEnabled()) {
            diag.recordUnsupported("3DS-IPC", service + "::" + String.format("0x%04X", cmdId),
                    String.format("w1=0x%08X w2=0x%08X", mem.read32(cmdBuf + 4), mem.read32(cmdBuf + 8)));
        }
        mem.write32(cmdBuf, (cmdId << 16) | 0x40);
        mem.write32(cmdBuf + 4, RESULT_SUCCESS);
    }

    private void recordEventServiced(KernelHandle h) {
        if (h == null) return;
        // GSP interrupts (0..6) are counted accurately per-ID in syncGspQueueConsumption() as the game pops them.
        if (h.id == hidEventHandles[0] || h.id == hidEventHandles[1]) {
            KernelHandle pad0 = handles.get(hidEventHandles[0]);
            if (pad0 != null && pad0.irqPendingAccounted) {
                pad0.irqPendingAccounted = false;
                irqServiced[7]++;
            }
        } else if (isDspEventHandle(h.id) && h.irqPendingAccounted) {
            h.irqPendingAccounted = false;
            irqServiced[8]++;
        }
    }

    private String describeWaitHandles(int handlesPtr, int count) {
        StringBuilder sb = new StringBuilder("WaitSyncN(").append(count).append(": ");
        int shown = Math.min(count, 4);
        for (int i = 0; i < shown; i++) {
            if (i > 0) sb.append(", ");
            int hid = mem.read32(handlesPtr + i * 4);
            KernelHandle h = handles.get(hid);
            if (h != null) {
                sb.append(String.format(Locale.ROOT, "0x%X[%s:%s]", hid, h.kind, h.name));
            } else {
                sb.append(String.format(Locale.ROOT, "0x%X[?]", hid));
            }
        }
        if (count > shown) sb.append(", ...");
        sb.append(')');
        return sb.toString();
    }

    private void svcControlMemory(Arm11Cpu cpu) {
        // r0 = op, r1 = addr0, r2 = addr1, r3 = size, r4 = perm
        int op = cpu.reg(0);
        int addr0 = cpu.reg(1);
        int size = cpu.reg(3);
        int opType = op & 0xFF;
        boolean linear = (op & 0x10000) != 0;
        if (opType == 1) { // FREE
            if (addr0 != 0 && size > 0) mem.unmapRange(addr0, size);
            cpu.setReg(0, RESULT_SUCCESS);
            cpu.setReg(1, addr0);
        } else { // COMMIT / ALLOC
            int base = addr0 != 0 ? addr0 : allocHeap(size, linear);
            mem.mapRange(base, Math.max(N3dsMemory.PAGE_SIZE, size));
            cpu.setReg(0, RESULT_SUCCESS);
            cpu.setReg(1, base);
        }
    }

    private void svcQueryMemory(Arm11Cpu cpu) {
        int addr = cpu.reg(2);
        int base = addr & ~N3dsMemory.PAGE_MASK;
        int state;
        if (!mem.isMapped(addr)) {
            state = 0; // FREE
        } else if (base >= N3dsMemory.CODE_BASE && base < 0x0800_0000) {
            state = 4; // CODE
        } else if (base >= 0x1000_0000 && base < 0x1400_0000) {
            state = 6; // SHARED
        } else {
            state = 5; // PRIVATE
        }
        cpu.setReg(0, RESULT_SUCCESS);
        cpu.setReg(1, base);
        cpu.setReg(2, N3dsMemory.PAGE_SIZE);
        cpu.setReg(3, 3); // RW
        cpu.setReg(4, state);
        cpu.setReg(5, 0);
    }

    private void svcConnectToPort(Arm11Cpu cpu) {
        String portName = readCString(cpu.reg(1), 16);
        KernelHandle h = createHandle(
                "srv:".equals(portName) ? HandleKind.PORT_SRV : HandleKind.SERVICE,
                portName);
        cpu.setReg(0, RESULT_SUCCESS);
        cpu.setReg(1, h.id);
    }

    private void svcOutputDebugString(Arm11Cpu cpu) {
        int ptr = cpu.reg(0);
        int len = Math.max(0, Math.min(256, cpu.reg(1)));
        byte[] buf = new byte[len];
        mem.readBytes(ptr, buf, 0, len);
        String msg = new String(buf, StandardCharsets.UTF_8);
        if (debugLog.size() < 64) debugLog.add(msg);
        cpu.setReg(0, RESULT_SUCCESS);
    }

    private void svcSendSyncRequest(Arm11Cpu cpu) {
        ipcCount++;
        int handleId = cpu.reg(0);
        KernelHandle target = handles.get(handleId);
        int cmdBuf = cpu.tlsAddress() + 0x80;
        int header = mem.read32(cmdBuf);
        int cmdId = header >>> 16;

        if (target == null) {
            DeveloperDiagnostics.Collector diag = diagnostics;
            if (diag != null && diag.isEnabled()) {
                diag.recordUnsupported("3DS-IPC", String.format("invalidHandle(0x%X)::0x%04X", handleId, cmdId),
                        String.format("pc=0x%08X", cpu.pc()));
            }
            mem.write32(cmdBuf + 4, RESULT_NOT_FOUND);
            cpu.setReg(0, RESULT_SUCCESS);
            return;
        }
        DeveloperDiagnostics.Collector diag = diagnostics;
        if (diag != null && diag.isEnabled()) {
            String cmdHex = String.format("0x%04X", cmdId);
            diag.recordServiceCall(target.name, cmdHex);
            diag.recordCall("3DS-IPC", target.name + "::" + cmdHex,
                    String.format("hdr=0x%08X w1=0x%08X", header, mem.read32(cmdBuf + 4)), false);
        }
        if (target.kind == HandleKind.PORT_SRV) {
            handleSrvIpc(cmdBuf, cmdId);
        } else if (target.kind == HandleKind.FILE) {
            if ("fs:dir".equals(target.name)) {
                handleFsDirIpc(target, cmdBuf, cmdId);
            } else {
                handleFsFileIpc(target, cmdBuf, cmdId);
            }
        } else {
            switch (target.name.toLowerCase(Locale.ROOT)) {
                case "gsp::gpu" -> handleGspIpc(target, cmdBuf, cmdId);
                case "hid:user", "hid:spvr" -> handleHidIpc(cmdBuf, cmdId);
                case "apt:u", "apt:s", "apt:a" -> handleAptIpc(cmdBuf, cmdId);
                case "fs:user" -> handleFsUserIpc(cmdBuf, cmdId);
                case "dsp::dsp" -> handleDspIpc(cmdBuf, cmdId);
                case "cfg:u", "cfg:s", "cfg:i" -> handleCfgIpc(cmdBuf, cmdId);
                case "ldr:ro" -> handleLdrRoIpc(cmdBuf, cmdId);
                case "mvd:std" -> handleMvdIpc(cmdBuf, cmdId);
                case "ptm:u", "ptm:sysm", "ptm:play" -> handlePtmIpc(cmdBuf, cmdId);
                case "ac:u", "ac:i" -> handleAcIpc(cmdBuf, cmdId);
                case "frd:u", "frd:a" -> handleFrdIpc(cmdBuf, cmdId);
                case "y2r:u" -> handleY2rIpc(cmdBuf, cmdId);
                case "ps:ps" -> handlePsIpc(cmdBuf, cmdId);
                case "pm:app" -> handlePmAppIpc(cmdBuf, cmdId);
                case "ns:s" -> handleNsIpc(cmdBuf, cmdId);
                case "csnd:snd" -> handleCsndIpc(cmdBuf, cmdId);
                case "mic:u" -> handleMicIpc(cmdBuf, cmdId);
                case "soc:u" -> handleSocIpc(cmdBuf, cmdId);
                case "http:c" -> handleHttpIpc(cmdBuf, cmdId);
                case "nwm::uds" -> handleNwmUdsIpc(cmdBuf, cmdId);
                case "err:f" -> handleErrFIpc(cmdBuf, cmdId);
                case "gsp::lcd" -> handleGspLcdIpc(cmdBuf, cmdId);
                case "news:u" -> handleNewsIpc(cmdBuf, cmdId);
                case "ndm:u", "am:u", "am:app", "boss:u", "cecd:u", "ir:rst", "ir:user",
                     "cam:u", "nim:s", "qtm:u", "nfc:u", "nfc:m" ->
                        handleCommonStubIpc(target.name, cmdBuf, cmdId);
                default -> stubUnsupportedIpc(target.name, cmdBuf, cmdId);
            }
        }
        cpu.setReg(0, RESULT_SUCCESS);
    }

    private void handleSrvIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0001 -> { // RegisterClient
                mem.write32(cmdBuf, 0x0001_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0002 -> { // EnableNotification
                KernelHandle sem = createHandle(HandleKind.SEMAPHORE, "srv:notif");
                mem.write32(cmdBuf, 0x0002_0042);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
                mem.write32(cmdBuf + 12, sem.id);
            }
            case 0x0005 -> { // GetServiceHandle
                byte[] nameBytes = new byte[8];
                mem.readBytes(cmdBuf + 4, nameBytes, 0, 8);
                int nameLen = Math.min(8, Math.max(0, mem.read32(cmdBuf + 12)));
                String svcName = new String(nameBytes, 0, nameLen, StandardCharsets.US_ASCII);
                DeveloperDiagnostics.Collector diag = diagnostics;
                if (diag != null && diag.isEnabled()) {
                    diag.recordServiceCall("srv:GetServiceHandle", svcName);
                }
                KernelHandle svc = createHandle(HandleKind.SERVICE, svcName);
                if ("gsp::gpu".equalsIgnoreCase(svcName)) {
                    svc.intValue = -1; // unregistered thread slot until RegisterInterruptRelayQueue
                }
                mem.write32(cmdBuf, 0x0005_0042);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
                mem.write32(cmdBuf + 12, svc.id);
            }
            case 0x0009 -> { // Subscribe(notificationId)
                mem.write32(cmdBuf, 0x0009_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x000B -> { // ReceiveNotification -> 0 (none)
                mem.write32(cmdBuf, 0x000B_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            default -> stubUnsupportedIpc("srv:", cmdBuf, cmdId);
        }
    }

    private void handleGspIpc(KernelHandle session, int cmdBuf, int cmdId) {
        int sessionThread = (session != null && session.intValue >= 0 && session.intValue < MAX_GSP_THREADS)
                ? session.intValue : (gspActiveRightThread & 3);
        switch (cmdId) {
            case 0x0001 -> { // WriteHWRegs(regAddr, size, staticBufDesc, srcPtr)
                int regAddr = mem.read32(cmdBuf + 4) & 0x00FF_FFFF;
                int size = Math.max(0, Math.min(256, mem.read32(cmdBuf + 8)));
                int srcPtr = mem.read32(cmdBuf + 16);
                if (srcPtr != 0 && size >= 4) {
                    for (int off = 0; off + 4 <= size; off += 4) {
                        applyGspHwRegWrite(regAddr + off, mem.read32(srcPtr + off));
                    }
                }
                mem.write32(cmdBuf, 0x0001_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0002 -> { // WriteHWRegsWithMask(regAddr, size, dataDesc, dataPtr, maskDesc, maskPtr)
                int regAddr = mem.read32(cmdBuf + 4) & 0x00FF_FFFF;
                int size = Math.max(0, Math.min(256, mem.read32(cmdBuf + 8)));
                int dataPtr = mem.read32(cmdBuf + 16);
                int maskPtr = mem.read32(cmdBuf + 24);
                if (dataPtr != 0 && size >= 4) {
                    for (int off = 0; off + 4 <= size; off += 4) {
                        int data = mem.read32(dataPtr + off);
                        int mask = maskPtr != 0 ? mem.read32(maskPtr + off) : 0xFFFF_FFFF;
                        int cur = readGspHwReg(regAddr + off);
                        applyGspHwRegWrite(regAddr + off, (cur & ~mask) | (data & mask));
                    }
                }
                mem.write32(cmdBuf, 0x0002_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0003 -> { // WriteHWRegRepeat(regAddr, size, staticBufDesc, srcPtr)
                int regAddr = mem.read32(cmdBuf + 4) & 0x00FF_FFFF;
                int size = Math.max(0, Math.min(256, mem.read32(cmdBuf + 8)));
                int srcPtr = mem.read32(cmdBuf + 16);
                if (srcPtr != 0 && size >= 4) {
                    for (int off = 0; off + 4 <= size; off += 4) {
                        applyGspHwRegWrite(regAddr, mem.read32(srcPtr + off));
                    }
                }
                mem.write32(cmdBuf, 0x0003_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0004 -> { // ReadHWRegs(regAddr, size) -> writes into TLS static receive buffer at cmdBuf + 0x104
                int regAddr = mem.read32(cmdBuf + 4) & 0x00FF_FFFF;
                int size = Math.max(0, Math.min(256, mem.read32(cmdBuf + 8)));
                int dstPtr = mem.read32(cmdBuf + 0x104);
                if (dstPtr == 0) dstPtr = mem.read32(cmdBuf + 16);
                if (dstPtr != 0 && size > 0) {
                    for (int off = 0; off + 4 <= size; off += 4) {
                        mem.write32(dstPtr + off, readGspHwReg(regAddr + off));
                    }
                }
                mem.write32(cmdBuf, 0x0004_0042);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, (size << 14) | 2);
                mem.write32(cmdBuf + 12, dstPtr);
            }
            case 0x0005 -> { // SetBufferSwap(screenId, FrameBufferInfo[7])
                int screenId = mem.read32(cmdBuf + 4);
                int fbA = mem.read32(cmdBuf + 12);
                int fbB = mem.read32(cmdBuf + 16);
                int stride = mem.read32(cmdBuf + 20);
                int fmt = mem.read32(cmdBuf + 24) & 7;
                if (fbA != 0) fbA = Pica200Gpu.picaPhysToVirtual(fbA);
                if (fbB != 0) fbB = Pica200Gpu.picaPhysToVirtual(fbB);
                int chosen = fbA != 0 ? fbA : fbB;
                if (chosen != 0) {
                    if (screenId == 0) {
                        topFbAddr = chosen;
                        topRightFbAddr = (fbB != 0 && fbB != fbA) ? fbB : chosen;
                        if (stride > 0) topFbStride = stride;
                        topFbFormat = fmt;
                    } else {
                        bottomFbAddr = chosen;
                        if (stride > 0) bottomFbStride = stride;
                        bottomFbFormat = fmt;
                    }
                    gspFramebufferActive = true;
                }
                mem.write32(cmdBuf, 0x0005_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0008, 0x0009, 0x000B, 0x000E, 0x000F, 0x0019, 0x001A, 0x001B, 0x001C, 0x001E, 0x001F -> {
                // FlushDataCache, InvalidateDataCache, SetCommandListLast, SetLedForceOff/AxiQoS,
                // SaveVramSysArea, RestoreVramSysArea, ResetGpuCore, SetInternalPriorities, StoreDataCache
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x000C -> { // TriggerCmdReqQueue -> dispatch PICA200 GX commands in exact FIFO order for sessionThread
                if (gpu != null) {
                    final int targetThread = sessionThread;
                    gpu.processGspCommandQueue(gspSharedAddr(), targetThread,
                            irqId -> pushGspInterruptForThread(targetThread, irqId));
                }
                mem.write32(cmdBuf, 0x000C_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0010 -> { // SetLcdForceBlack(flags)
                lcdForceBlack = (mem.read32(cmdBuf + 4) & 0xFF) != 0;
                mem.write32(cmdBuf, 0x0010_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0013 -> { // RegisterInterruptRelayQueue(flags, handleDesc, eventHandle) -> (res, threadId, sharedMem)
                int flags = mem.read32(cmdBuf + 4);
                int evHandle = mem.read32(cmdBuf + 12);
                int slot = (session != null && session.intValue >= 0 && session.intValue < MAX_GSP_THREADS)
                        ? session.intValue : -1;
                if (slot < 0) {
                    for (int t = 0; t < MAX_GSP_THREADS; t++) {
                        if (!gspThreadRegistered[t]) {
                            slot = t;
                            break;
                        }
                    }
                    if (slot < 0) slot = 0;
                }
                if (session != null) session.intValue = slot;
                gspThreadRegistered[slot] = true;
                gspThreadFlags[slot] = flags;
                if (evHandle != 0) {
                    gspThreadEventHandle[slot] = evHandle;
                    if (slot == 0) gspEventHandle = evHandle;
                } else if (gspThreadEventHandle[slot] == 0) {
                    gspThreadEventHandle[slot] = gspEventHandle;
                }
                gspActiveRightThread = slot;
                int base = gspSharedAddr();
                mem.zeroRange(base + slot * GSP_IRQ_QUEUE_STRIDE, GSP_IRQ_QUEUE_STRIDE);
                int cmdQ = base + 0x800 + slot * 0x200;
                mem.write32(cmdQ, 0);
                mem.write32(cmdQ + 4, 0);
                gspShadowIndex[slot] = 0;
                gspShadowCount[slot] = 0;
                java.util.Arrays.fill(gspShadowEntries[slot], (byte) 0);
                mem.write32(cmdBuf, 0x0013_0082);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, slot); // threadId (0..3)
                mem.write32(cmdBuf + 12, 0);
                mem.write32(cmdBuf + 16, gspSharedHandle);
            }
            case 0x0014 -> { // UnregisterInterruptRelayQueue
                int slot = (session != null && session.intValue >= 0 && session.intValue < MAX_GSP_THREADS)
                        ? session.intValue : (gspActiveRightThread & 3);
                syncGspQueueConsumption(slot);
                gspThreadRegistered[slot] = false;
                gspThreadEventHandle[slot] = 0;
                gspThreadFlags[slot] = 0;
                gspShadowIndex[slot] = 0;
                gspShadowCount[slot] = 0;
                if (session != null) session.intValue = -1;
                if (gspActiveRightThread == slot) {
                    gspActiveRightThread = 0;
                    for (int t = 0; t < MAX_GSP_THREADS; t++) {
                        if (gspThreadRegistered[t]) { gspActiveRightThread = t; break; }
                    }
                }
                mem.write32(cmdBuf, 0x0014_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0016 -> { // AcquireRight(flags)
                if (session != null && session.intValue >= 0 && session.intValue < MAX_GSP_THREADS) {
                    gspActiveRightThread = session.intValue;
                }
                mem.write32(cmdBuf, 0x0016_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0017 -> { // ReleaseRight
                mem.write32(cmdBuf, 0x0017_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0018 -> { // ImportDisplayCaptureInfo -> 8 words (top + bottom capture info)
                mem.write32(cmdBuf, 0x0018_0240);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, topFbAddr);
                mem.write32(cmdBuf + 12, topRightFbAddr);
                mem.write32(cmdBuf + 16, topFbFormat);
                mem.write32(cmdBuf + 20, topFbStride);
                mem.write32(cmdBuf + 24, bottomFbAddr);
                mem.write32(cmdBuf + 28, bottomFbAddr);
                mem.write32(cmdBuf + 32, bottomFbFormat);
                mem.write32(cmdBuf + 36, bottomFbStride);
            }
            default -> stubUnsupportedIpc("gsp::Gpu", cmdBuf, cmdId);
        }
    }

    private void applyGspHwRegWrite(int regOff, int val) {
        // Per 3dbrew GPU External Registers (PDC0 top = 0x400400, PDC1 bottom = 0x400500)
        int physVirt = (gpu != null && val != 0) ? gpu.picaPhysToVirtual(val) : val;
        switch (regOff) {
            case 0x400468, 0x40046C -> { // PDC0_FB_A1 / A2 (Top Left)
                if (physVirt != 0) { topFbAddr = physVirt; gspFramebufferActive = true; }
            }
            case 0x400494, 0x400498 -> { // PDC0_FB_B1 / B2 (Top Right)
                if (physVirt != 0) topRightFbAddr = physVirt;
            }
            case 0x400470 -> topFbFormat = val & 7;
            case 0x400490 -> { if (val > 0) topFbStride = val & 0xFFFF; }
            case 0x400568, 0x40056C -> { // PDC1_FB_A1 / A2 (Bottom)
                if (physVirt != 0) { bottomFbAddr = physVirt; gspFramebufferActive = true; }
            }
            case 0x400570 -> bottomFbFormat = val & 7;
            case 0x400590 -> { if (val > 0) bottomFbStride = val & 0xFFFF; }
            default -> { }
        }
    }

    private int readGspHwReg(int regOff) {
        return switch (regOff) {
            case 0x400468, 0x40046C -> topFbAddr;
            case 0x400494, 0x400498 -> topRightFbAddr;
            case 0x400470 -> topFbFormat;
            case 0x400490 -> topFbStride;
            case 0x400568, 0x40056C -> bottomFbAddr;
            case 0x400570 -> bottomFbFormat;
            case 0x400590 -> bottomFbStride;
            default -> 0;
        };
    }

    private void handleMvdIpc(int cmdBuf, int cmdId) {
        if (mvdVideo == null) {
            mem.write32(cmdBuf, (cmdId << 16) | 0x40);
            mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            return;
        }
        switch (cmdId) {
            case 0x0001 -> { // Initialize(mode, inputType, outputType, workBufSize, workBufAddr)
                int mode = mem.read32(cmdBuf + 4);
                int workSize = mem.read32(cmdBuf + 16);
                int workAddr = mem.read32(cmdBuf + 20);
                mvdVideo.initialize(mode, workAddr, workSize);
                mem.write32(cmdBuf, 0x0001_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0002 -> { // Shutdown
                mvdVideo.shutdown();
                mem.write32(cmdBuf, 0x0002_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0003 -> { // CalculateWorkBufSize
                int w = mem.read32(cmdBuf + 4);
                int h = mem.read32(cmdBuf + 8);
                mem.write32(cmdBuf, 0x0003_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, mvdVideo.calculateWorkBufSize(w, h));
            }
            case 0x0004 -> { // CalculateImageSize
                int w = mem.read32(cmdBuf + 4);
                int h = mem.read32(cmdBuf + 8);
                int fmt = mem.read32(cmdBuf + 12);
                mem.write32(cmdBuf, 0x0004_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, mvdVideo.calculateImageSize(w, h, fmt));
            }
            case 0x0008 -> { // ProcessNALUnit(vaddr, size, flag, ...)
                int vaddr = mem.read32(cmdBuf + 4);
                int size = mem.read32(cmdBuf + 8);
                int status = mvdVideo.processNalUnit(mem, vaddr, size, systemTick * 3L);
                mem.write32(cmdBuf, 0x0008_0080);
                mem.write32(cmdBuf + 4, status);
                mem.write32(cmdBuf + 8, 0);
            }
            case 0x0009, 0x001D -> { // ControlFrameRendering / RenderVideoFrame
                int dstAddr = mem.read32(cmdBuf + 4);
                mvdVideo.renderVideoFrameToMemory(mem, dstAddr, systemTick * 3L);
                mem.write32(cmdBuf, (cmdId << 16) | 0x40);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x000A -> { // GetStatus
                mem.write32(cmdBuf, 0x000A_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, mvdVideo.status());
            }
            case 0x000B, 0x001E -> { // OverrideOutputBuffers / SetConfig
                int w = mem.read32(cmdBuf + 4);
                int h = mem.read32(cmdBuf + 8);
                int outAddr = mem.read32(cmdBuf + 12);
                int outFmt = mem.read32(cmdBuf + 16);
                mvdVideo.setConfig(w, h, outAddr, outFmt);
                mem.write32(cmdBuf, (cmdId << 16) | 0x40);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            default -> stubUnsupportedIpc("mvd:STD", cmdBuf, cmdId);
        }
    }

    private void handleHidIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x000A -> { // GetIPCHandles
                mem.write32(cmdBuf, 0x000A_0047);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0x1400_0000);
                mem.write32(cmdBuf + 12, hidSharedHandle);
                for (int i = 0; i < 5; i++) {
                    mem.write32(cmdBuf + 16 + i * 4, hidEventHandles[i]);
                }
            }
            case 0x0011 -> { // EnableAccelerometer
                if (n3dsInput != null) n3dsInput.setAccelerometerEnabled(true);
                mem.write32(cmdBuf, 0x0011_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0012 -> { // DisableAccelerometer
                if (n3dsInput != null) n3dsInput.setAccelerometerEnabled(false);
                mem.write32(cmdBuf, 0x0012_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0013 -> { // EnableGyroscopeLow
                if (n3dsInput != null) n3dsInput.setGyroscopeEnabled(true);
                mem.write32(cmdBuf, 0x0013_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0014 -> { // DisableGyroscopeLow
                if (n3dsInput != null) n3dsInput.setGyroscopeEnabled(false);
                mem.write32(cmdBuf, 0x0014_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            default -> stubUnsupportedIpc("hid:USER", cmdBuf, cmdId);
        }
    }

    private void handleAptIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0001 -> { // GetLockHandle
                KernelHandle lock = createHandle(HandleKind.MUTEX, "apt:lock");
                mem.write32(cmdBuf, 0x0001_00C2);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0x300); // AppId
                mem.write32(cmdBuf + 12, 0);
                mem.write32(cmdBuf + 16, 0);
                mem.write32(cmdBuf + 20, lock.id);
            }
            case 0x0002 -> { // Initialize
                KernelHandle notif = createHandle(HandleKind.EVENT, "apt:notif");
                KernelHandle resume = createHandle(HandleKind.EVENT, "apt:resume");
                resume.signaled = true;
                mem.write32(cmdBuf, 0x0002_0043);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0x0400_0000);
                mem.write32(cmdBuf + 12, notif.id);
                mem.write32(cmdBuf + 16, resume.id);
            }
            case 0x0003, 0x0043 -> { // Enable / NotifyToWait
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0004 -> { // GetAppletInfo -> registered & loaded
                mem.write32(cmdBuf, 0x0004_01C0);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
                mem.write32(cmdBuf + 12, 0);
                mem.write32(cmdBuf + 16, 1); // mediaType = SD/GameCard
                mem.write32(cmdBuf + 20, 1); // registered = true
                mem.write32(cmdBuf + 24, 1); // loaded = true
                mem.write32(cmdBuf + 28, 0);
            }
            case 0x0005 -> { // GetAppletManInfo
                mem.write32(cmdBuf, 0x0005_0140);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
                mem.write32(cmdBuf + 12, 0x300); // Active AppId
                mem.write32(cmdBuf + 16, 0x101); // Home Menu AppId
                mem.write32(cmdBuf + 20, 0x300); // Requested AppId
            }
            case 0x0009 -> { // IsRegistered -> true
                mem.write32(cmdBuf, 0x0009_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 1);
            }
            case 0x000B -> { // InquireNotification -> 0 (none)
                mem.write32(cmdBuf, 0x000B_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            case 0x000D, 0x000E -> { // ReceiveParameter / GlanceParameter -> Signal=1 (Wakeup)
                mem.write32(cmdBuf, (cmdId << 16) | 0x0104);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0x101); // Home Menu
                mem.write32(cmdBuf + 12, 1);    // Signal: Wakeup
                mem.write32(cmdBuf + 16, 0);    // Actual size
                mem.write32(cmdBuf + 20, 0x10); // Handle descriptor
                mem.write32(cmdBuf + 24, 0);    // Handle
                mem.write32(cmdBuf + 28, 0x0000_0002); // Static buffer descriptor
                mem.write32(cmdBuf + 32, 0);
            }
            case 0x0044 -> { // GetSharedFont
                mem.write32(cmdBuf, 0x0044_0082);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, SHARED_FONT_ADDR);
                mem.write32(cmdBuf + 12, 0x0000_0000); // Copy 1 handle
                mem.write32(cmdBuf + 16, sharedFontHandle);
            }
            case 0x004B -> { // AppletUtility -> success + zeroed output
                mem.write32(cmdBuf, 0x004B_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, RESULT_SUCCESS);
            }
            case 0x004E -> { // SetAppCpuTimeLimit
                appCpuTimeLimit = Math.max(5, Math.min(80, mem.read32(cmdBuf + 8)));
                mem.write32(cmdBuf, 0x004E_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x004F -> { // GetAppCpuTimeLimit
                mem.write32(cmdBuf, 0x004F_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, appCpuTimeLimit);
            }
            case 0x0050 -> { // CheckNew3DSApp -> false (Old 3DS)
                mem.write32(cmdBuf, 0x0050_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            default -> stubUnsupportedIpc("apt:U", cmdBuf, cmdId);
        }
    }

    private void handleFsUserIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0802 -> { // OpenFile(transaction, archiveHandleLo, archiveHandleHi, pathType, pathSize, openFlags, attrs, ..., pathPtr)
                int archHandleId = mem.read32(cmdBuf + 8);
                KernelHandle arch = handles.get(archHandleId);
                int archiveId = arch != null ? arch.intValue : N3dsFileSystem.ARCHIVE_SAVEDATA;
                int pathType = mem.read32(cmdBuf + 16);
                int pathSize = mem.read32(cmdBuf + 20);
                int openFlags = mem.read32(cmdBuf + 24);
                int pathPtr = mem.read32(cmdBuf + 36);
                openFsFileResponse(cmdBuf, cmdId, archiveId, pathType, pathPtr, pathSize, openFlags);
            }
            case 0x0803 -> { // OpenFileDirectly(transaction, archiveId, archPathType, archPathSize, filePathType, filePathSize, openFlags, attrs, ..., filePathPtr)
                int archiveId = mem.read32(cmdBuf + 8);
                int filePathType = mem.read32(cmdBuf + 20);
                int filePathSize = mem.read32(cmdBuf + 24);
                int openFlags = mem.read32(cmdBuf + 28);
                int filePathPtr = mem.read32(cmdBuf + 48);
                openFsFileResponse(cmdBuf, cmdId, archiveId, filePathType, filePathPtr, filePathSize, openFlags);
            }
            case 0x0804 -> { // DeleteFile(transaction, archLo, archHi, pathType, pathSize, ..., pathPtr)
                int archHandleId = mem.read32(cmdBuf + 8);
                KernelHandle arch = handles.get(archHandleId);
                int archiveId = arch != null ? arch.intValue : N3dsFileSystem.ARCHIVE_SAVEDATA;
                int pathType = mem.read32(cmdBuf + 16);
                int pathSize = mem.read32(cmdBuf + 20);
                int pathPtr = mem.read32(cmdBuf + 28);
                String path = readFsPath(pathType, pathPtr, pathSize);
                fs.deleteFile(archiveId, path);
                mem.write32(cmdBuf, 0x0804_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0808 -> { // CreateFile(transaction, archLo, archHi, pathType, pathSize, attrs, fileSizeLo, fileSizeHi, ..., pathPtr)
                int archHandleId = mem.read32(cmdBuf + 8);
                KernelHandle arch = handles.get(archHandleId);
                int archiveId = arch != null ? arch.intValue : N3dsFileSystem.ARCHIVE_SAVEDATA;
                int pathType = mem.read32(cmdBuf + 16);
                int pathSize = mem.read32(cmdBuf + 20);
                int fileSize = Math.max(0, Math.min(4 * 1024 * 1024, mem.read32(cmdBuf + 28)));
                int pathPtr = mem.read32(cmdBuf + 40);
                String path = readFsPath(pathType, pathPtr, pathSize);
                if (fs.readFile(archiveId, path) == null) {
                    fs.writeFile(archiveId, path, 0, new byte[fileSize]);
                }
                mem.write32(cmdBuf, 0x0808_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0809 -> { // CreateDirectory
                mem.write32(cmdBuf, 0x0809_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x080B -> { // OpenDirectory(archiveHandleLo, archiveHandleHi, pathType, pathSize, ..., pathPtr)
                int archHandleId = mem.read32(cmdBuf + 4);
                KernelHandle arch = handles.get(archHandleId);
                KernelHandle dir = createHandle(HandleKind.FILE, "fs:dir");
                dir.intValue = arch != null ? arch.intValue : N3dsFileSystem.ARCHIVE_SAVEDATA;
                mem.write32(cmdBuf, 0x080B_0042);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0x10);
                mem.write32(cmdBuf + 12, dir.id);
            }
            case 0x080C -> { // OpenArchive(archiveId, pathType, pathSize, ..., pathPtr)
                int archiveId = mem.read32(cmdBuf + 4);
                if (archiveId == 0x0000_0006 && !extDataCreated) {
                    mem.write32(cmdBuf, 0x080C_00C0);
                    mem.write32(cmdBuf + 4, RESULT_NOT_FOUND);
                    mem.write32(cmdBuf + 8, 0);
                    mem.write32(cmdBuf + 12, 0);
                } else {
                    KernelHandle a = createHandle(HandleKind.ARCHIVE, "fs:archive");
                    a.intValue = archiveId;
                    mem.write32(cmdBuf, 0x080C_00C0);
                    mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                    mem.write32(cmdBuf + 8, a.id);
                    mem.write32(cmdBuf + 12, 0);
                }
            }
            case 0x080D -> { // ControlArchive(archLo, archHi, action, inSize, outSize, ...)
                mem.write32(cmdBuf, 0x080D_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x080E -> { // CloseArchive
                handles.remove(mem.read32(cmdBuf + 4));
                mem.write32(cmdBuf, 0x080E_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x081C, 0x081D -> { // IsSdmcDetected / IsSdmcWritable
                mem.write32(cmdBuf, (cmdId << 16) | 0x0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 1);
            }
            case 0x0830 -> { // CreateExtSaveDataLegacy
                extDataCreated = true;
                mem.write32(cmdBuf, 0x0830_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0835, 0x0852 -> { // DeleteExtSaveDataLegacy / DeleteExtSaveData
                extDataCreated = false;
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0851 -> { // CreateExtSaveData(info[4], dirs, files, sizeLimitLo, sizeLimitHi, smdhSize, ...)
                int dirs = mem.read32(cmdBuf + 20);
                int files = mem.read32(cmdBuf + 24);
                int sizeLo = mem.read32(cmdBuf + 28);
                if (dirs > 0) extDataDirs = dirs;
                if (files > 0) extDataFiles = files;
                if (sizeLo > 0) extDataTotalSize = sizeLo;
                extDataCreated = true;
                mem.write32(cmdBuf, 0x0851_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0845 -> { // GetFormatInfo(archiveId, pathType, pathSize, ...)
                int archiveId = mem.read32(cmdBuf + 4);
                mem.write32(cmdBuf, 0x0845_0140);
                if (archiveId == N3dsFileSystem.ARCHIVE_SAVEDATA) {
                    if (saveFormatted || fs.saveFileCount() > 0) {
                        mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                        mem.write32(cmdBuf + 8, saveFormatTotalSize);
                        mem.write32(cmdBuf + 12, saveFormatDirs);
                        mem.write32(cmdBuf + 16, saveFormatFiles);
                        mem.write32(cmdBuf + 20, saveFormatDuplicate);
                    } else {
                        mem.write32(cmdBuf + 4, RESULT_NOT_FORMATTED);
                        mem.write32(cmdBuf + 8, 0);
                        mem.write32(cmdBuf + 12, 0);
                        mem.write32(cmdBuf + 16, 0);
                        mem.write32(cmdBuf + 20, 0);
                    }
                } else if (archiveId == 0x0000_0006) {
                    if (extDataCreated) {
                        mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                        mem.write32(cmdBuf + 8, extDataTotalSize);
                        mem.write32(cmdBuf + 12, extDataDirs);
                        mem.write32(cmdBuf + 16, extDataFiles);
                        mem.write32(cmdBuf + 20, 0);
                    } else {
                        mem.write32(cmdBuf + 4, RESULT_NOT_FOUND);
                        mem.write32(cmdBuf + 8, 0);
                        mem.write32(cmdBuf + 12, 0);
                        mem.write32(cmdBuf + 16, 0);
                        mem.write32(cmdBuf + 20, 0);
                    }
                } else if (archiveId == N3dsFileSystem.ARCHIVE_SDMC) {
                    mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                    mem.write32(cmdBuf + 8, saveFormatTotalSize);
                    mem.write32(cmdBuf + 12, saveFormatDirs);
                    mem.write32(cmdBuf + 16, saveFormatFiles);
                    mem.write32(cmdBuf + 20, saveFormatDuplicate);
                } else {
                    mem.write32(cmdBuf + 4, RESULT_NOT_FOUND);
                    mem.write32(cmdBuf + 8, 0);
                    mem.write32(cmdBuf + 12, 0);
                    mem.write32(cmdBuf + 16, 0);
                    mem.write32(cmdBuf + 20, 0);
                }
            }
            case 0x080F -> { // FormatThisUserSaveData(totalSize, blockSize, numDirs, numFiles, ..., duplicateData)
                int totalSize = mem.read32(cmdBuf + 4);
                int dirs = mem.read32(cmdBuf + 12);
                int files = mem.read32(cmdBuf + 16);
                int dup = mem.read32(cmdBuf + 28) & 1;
                if (totalSize > 0) saveFormatTotalSize = totalSize;
                if (dirs > 0) saveFormatDirs = dirs;
                if (files > 0) saveFormatFiles = files;
                saveFormatDuplicate = dup;
                saveFormatted = true;
                mem.write32(cmdBuf, 0x080F_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x084C -> { // FormatSaveData(archiveId, pathType, pathSize, blocks, dirs, files, ..., dup)
                int dirs = mem.read32(cmdBuf + 20);
                int files = mem.read32(cmdBuf + 24);
                int dup = mem.read32(cmdBuf + 36) & 1;
                if (dirs > 0) saveFormatDirs = dirs;
                if (files > 0) saveFormatFiles = files;
                saveFormatDuplicate = dup;
                saveFormatted = true;
                mem.write32(cmdBuf, 0x084C_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0849 -> { // GetArchiveResource(mediaType)
                mem.write32(cmdBuf, 0x0849_0140);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0x200);   // sectorSize
                mem.write32(cmdBuf + 12, 0x1000); // clusterSize
                mem.write32(cmdBuf + 16, 0x400);  // totalClusters
                mem.write32(cmdBuf + 20, 0x200);  // freeClusters
            }
            case 0x0801, 0x0861, 0x0862 -> { // Initialize / SetPriority
                mem.write32(cmdBuf, (cmdId << 16) | 0x40);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0863 -> { // GetPriority
                mem.write32(cmdBuf, 0x0863_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            default -> stubUnsupportedIpc("fs:USER", cmdBuf, cmdId);
        }
    }

    private void openFsFileResponse(int cmdBuf, int cmdId, int archiveId, int pathType, int pathPtr, int pathSize,
                                    int openFlags) {
        // Per 3dbrew FS:RomFS, retail titles open the raw Level 3 RomFS stream with EMPTY (1) or BINARY (2) pathType.
        boolean rawRomFsOpen = pathType == 1 || pathType == 2 || pathSize <= 1 || pathPtr == 0;
        if (archiveId == N3dsFileSystem.ARCHIVE_ROMFS && rawRomFsOpen && fs.romFsTotalSize() > 0) {
            KernelHandle f = createHandle(HandleKind.FILE, "fs:romfs");
            f.intValue = archiveId;
            f.filePath = "/";
            f.streamedRomFs = true;
            mem.write32(cmdBuf, (cmdId << 16) | 0x0042);
            mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            mem.write32(cmdBuf + 8, 0x10);
            mem.write32(cmdBuf + 12, f.id);
            return;
        }
        String path = rawRomFsOpen ? "/" : readFsPath(pathType, pathPtr, pathSize);
        byte[] data = fs.readFile(archiveId, path);
        boolean openCreate = (openFlags & 4) != 0;
        if (data == null && (archiveId == N3dsFileSystem.ARCHIVE_ROMFS || !openCreate)) {
            mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
            mem.write32(cmdBuf + 4, RESULT_NOT_FOUND);
            return;
        }
        if (data == null) {
            data = new byte[0];
            fs.writeFile(archiveId, path, 0, data);
        }
        KernelHandle f = createHandle(HandleKind.FILE, "fs:file");
        f.intValue = archiveId;
        f.filePath = path;
        f.fileData = data;
        mem.write32(cmdBuf, (cmdId << 16) | 0x0042);
        mem.write32(cmdBuf + 4, RESULT_SUCCESS);
        mem.write32(cmdBuf + 8, 0x10);
        mem.write32(cmdBuf + 12, f.id);
    }

    private void handleFsDirIpc(KernelHandle dir, int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0801 -> { // Read(entryCount, ...) -> 0 entries read
                mem.write32(cmdBuf, 0x0801_0082);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            case 0x0802 -> { // Close
                handles.remove(dir.id);
                mem.write32(cmdBuf, 0x0802_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            default -> stubUnsupportedIpc("fs:dir", cmdBuf, cmdId);
        }
    }

    private void handleFsFileIpc(KernelHandle file, int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0801 -> { // OpenSubFile(offsetLo, offsetHi, sizeLo, sizeHi) -> returns sub-file handle
                long subOff = Integer.toUnsignedLong(mem.read32(cmdBuf + 4))
                        | (Integer.toUnsignedLong(mem.read32(cmdBuf + 8)) << 32);
                long subLen = Integer.toUnsignedLong(mem.read32(cmdBuf + 12))
                        | (Integer.toUnsignedLong(mem.read32(cmdBuf + 16)) << 32);
                KernelHandle sub = createHandle(HandleKind.FILE, file.name);
                sub.intValue = file.intValue;
                sub.filePath = file.filePath;
                sub.fileData = file.fileData;
                sub.streamedRomFs = file.streamedRomFs;
                sub.subOffset = file.subOffset + subOff;
                sub.subSize = subLen;
                mem.write32(cmdBuf, 0x0801_0042);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0x10);
                mem.write32(cmdBuf + 12, sub.id);
            }
            case 0x0802 -> { // Read(offsetLo, offsetHi, size, ..., dstPtr)
                long offset = Integer.toUnsignedLong(mem.read32(cmdBuf + 4))
                        | (Integer.toUnsignedLong(mem.read32(cmdBuf + 8)) << 32);
                int size = Math.max(0, Math.min(16 * 1024 * 1024, mem.read32(cmdBuf + 12)));
                int dstPtr = mem.read32(cmdBuf + 20);
                if (file.subSize >= 0) {
                    if (offset >= file.subSize) {
                        size = 0;
                    } else {
                        size = (int) Math.min(size, file.subSize - offset);
                    }
                }
                long absOff = file.subOffset + offset;
                int avail;
                if (file.streamedRomFs) {
                    avail = 0;
                    int remaining = size;
                    long curOff = absOff;
                    int curDst = dstPtr;
                    while (remaining > 0) {
                        int chunk = Math.min(remaining, romFsScratch.length);
                        int got = fs.readRomFsRange(curOff, romFsScratch, 0, chunk);
                        if (got <= 0) break;
                        if (dstPtr != 0) mem.writeBytes(curDst, romFsScratch, 0, got);
                        avail += got;
                        remaining -= got;
                        curOff += got;
                        curDst += got;
                        if (got < chunk) break;
                    }
                } else {
                    byte[] src = file.fileData == null ? new byte[0] : file.fileData;
                    avail = absOff >= src.length ? 0 : (int) Math.min(size, src.length - absOff);
                    if (avail > 0 && dstPtr != 0) {
                        mem.writeBytes(dstPtr, src, (int) absOff, avail);
                    }
                }
                mem.write32(cmdBuf, 0x0802_0082);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, avail);
            }
            case 0x0803 -> { // Write(offsetLo, offsetHi, size, flush, ..., srcPtr)
                long offset = Integer.toUnsignedLong(mem.read32(cmdBuf + 4))
                        | (Integer.toUnsignedLong(mem.read32(cmdBuf + 8)) << 32);
                int size = Math.max(0, Math.min(1024 * 1024, mem.read32(cmdBuf + 12)));
                int srcPtr = mem.read32(cmdBuf + 24);
                byte[] buf = new byte[size];
                mem.readBytes(srcPtr, buf, 0, size);
                int written = fs.writeFile(file.intValue, file.filePath, file.subOffset + offset, buf);
                if (written > 0) file.fileData = fs.readFile(file.intValue, file.filePath);
                mem.write32(cmdBuf, 0x0803_0080);
                mem.write32(cmdBuf + 4, written >= 0 ? RESULT_SUCCESS : RESULT_NOT_FOUND);
                mem.write32(cmdBuf + 8, Math.max(0, written));
            }
            case 0x0804 -> { // GetSize
                long len = file.subSize >= 0 ? file.subSize
                        : (file.streamedRomFs ? fs.romFsTotalSize()
                        : (file.fileData == null ? 0 : file.fileData.length));
                mem.write32(cmdBuf, 0x0804_00C0);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, (int) len);
                mem.write32(cmdBuf + 12, (int) (len >>> 32));
            }
            case 0x0805 -> { // SetSize(sizeLo, sizeHi)
                int newSize = Math.max(0, Math.min(16 * 1024 * 1024, mem.read32(cmdBuf + 4)));
                if (!file.streamedRomFs && file.filePath != null) {
                    byte[] cur = fs.readFile(file.intValue, file.filePath);
                    byte[] resized = cur == null ? new byte[newSize] : java.util.Arrays.copyOf(cur, newSize);
                    fs.putVirtualFile(file.intValue, file.filePath, resized);
                    file.fileData = resized;
                }
                mem.write32(cmdBuf, 0x0805_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0808 -> { // Close
                handles.remove(file.id);
                mem.write32(cmdBuf, 0x0808_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0809, 0x080A -> { // Flush / SetPriority
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x080B -> { // GetPriority
                mem.write32(cmdBuf, 0x080B_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            case 0x080C -> { // OpenLinkFile -> returns a new handle to the same underlying file
                KernelHandle link = createHandle(HandleKind.FILE, file.name);
                link.intValue = file.intValue;
                link.filePath = file.filePath;
                link.fileData = file.fileData;
                link.streamedRomFs = file.streamedRomFs;
                link.subOffset = file.subOffset;
                link.subSize = file.subSize;
                mem.write32(cmdBuf, 0x080C_0042);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0x10);
                mem.write32(cmdBuf + 12, link.id);
            }
            default -> stubUnsupportedIpc("fs:file", cmdBuf, cmdId);
        }
    }

    private void handleDspIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0002 -> { // RecvDataIsReady -> true
                mem.write32(cmdBuf, 0x0002_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 1);
            }
            case 0x0004 -> { // SendDataIsEmpty -> true
                mem.write32(cmdBuf, 0x0004_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 1);
            }
            case 0x0007 -> { // SetSemaphore(value)
                signalDspEvents();
                mem.write32(cmdBuf, 0x0007_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x000C -> { // ConvertProcessAddressFromDspDram(dspWordAddr)
                int dspAddr = mem.read32(cmdBuf + 4) & 0x3FFFF;
                int armAddr = N3dsDspAudio.DSP_SHARED_REGION0 + (dspAddr << 1);
                mem.mapRange(N3dsDspAudio.DSP_SHARED_REGION0, 0x8000);
                mem.mapRange(N3dsDspAudio.DSP_SHARED_REGION1, 0x8000);
                mem.mapRange(armAddr & ~0xFFF, 0x2000);
                mem.write32(cmdBuf, 0x000C_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, armAddr);
            }
            case 0x000D -> { // WriteProcessPipe(channel, size, ..., srcPtr)
                int ch = mem.read32(cmdBuf + 4);
                int size = Math.max(0, Math.min(256, mem.read32(cmdBuf + 8)));
                int srcPtr = mem.read32(cmdBuf + 16);
                if (dspAudio != null && size > 0) {
                    byte[] buf = new byte[size];
                    mem.readBytes(srcPtr, buf, 0, size);
                    dspAudio.writePipe(ch, buf);
                }
                signalDspEvents();
                mem.write32(cmdBuf, 0x000D_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x000E, 0x0010 -> { // ReadPipe / ReadPipeIfPossible(channel, peer, u16 size) -> static buffer at TLS+0x184
                int ch = mem.read32(cmdBuf + 4);
                int size = Math.min(256, mem.read32(cmdBuf + 12) & 0xFFFF);
                // 3DS IPC static-buffer receive pointer is at TLS+0x184 (cmdBuf + 0x104); fall back to cmdBuf+20 for direct tests
                int dstPtr = mem.read32(cmdBuf + 0x104);
                if (dstPtr == 0) dstPtr = mem.read32(cmdBuf + 20);
                int read = 0;
                if (dspAudio != null && size > 0) {
                    byte[] buf = new byte[size];
                    read = dspAudio.readPipe(ch, buf, size);
                    if (read > 0 && dstPtr != 0) mem.writeBytes(dstPtr, buf, 0, read);
                }
                mem.write32(cmdBuf, (cmdId << 16) | 0x0082);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, read);
                mem.write32(cmdBuf + 12, (read << 14) | 2);
                mem.write32(cmdBuf + 16, dstPtr);
            }
            case 0x000F -> { // GetPipeReadableSize(channel)
                int ch = mem.read32(cmdBuf + 4);
                int avail = dspAudio == null ? 0 : dspAudio.readablePipeSize(ch);
                mem.write32(cmdBuf, 0x000F_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, avail);
            }
            case 0x0011 -> { // LoadComponent
                if (dspAudio != null) dspAudio.setComponentLoaded(true);
                signalDspEvents();
                mem.write32(cmdBuf, 0x0011_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 1); // loaded = true
            }
            case 0x0012 -> { // UnloadComponent
                if (dspAudio != null) dspAudio.setComponentLoaded(false);
                mem.write32(cmdBuf, 0x0012_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0013, 0x0014, 0x0017 -> { // FlushDataCache / InvalidateDataCache / SetSemaphoreMask
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0015 -> { // RegisterInterruptEvents(interrupt, channel, handleDesc, eventHandle)
                int interrupt = mem.read32(cmdBuf + 4);
                int channel = mem.read32(cmdBuf + 8);
                int evHandle = mem.read32(cmdBuf + 16);
                if (interrupt >= 0 && interrupt < dspInterruptEvents.length
                        && channel >= 0 && channel < dspInterruptEvents[interrupt].length) {
                    if (evHandle == 0) {
                        // Unregister per 3dbrew DSP:RegisterInterruptEvents
                        dspInterruptEvents[interrupt][channel] = 0;
                    } else {
                        dspInterruptEvents[interrupt][channel] = evHandle;
                        if (dspAudio != null && dspAudio.isComponentLoaded()) {
                            signalDspEventHandle(evHandle);
                        }
                    }
                }
                mem.write32(cmdBuf, 0x0015_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0016 -> { // GetSemaphoreEventHandle
                KernelHandle ev = createHandle(HandleKind.EVENT, "dsp:sem");
                ev.signaled = true;
                mem.write32(cmdBuf, 0x0016_0042);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
                mem.write32(cmdBuf + 12, ev.id);
            }
            case 0x001F -> { // GetHeadphoneStatus -> false (speakers)
                mem.write32(cmdBuf, 0x001F_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            default -> stubUnsupportedIpc("dsp::DSP", cmdBuf, cmdId);
        }
    }

    private void handleCfgIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0001 -> { // GetConfigInfoBlk2(size, blkId, ..., outBufPtr)
                int size = Math.max(0, Math.min(0x1000, mem.read32(cmdBuf + 4)));
                int blkId = mem.read32(cmdBuf + 8);
                int outPtr = mem.read32(cmdBuf + 16);
                if (outPtr != 0 && size > 0) {
                    mem.zeroRange(outPtr, size);
                    if (blkId == 0x000A_0002 && size >= 1) {
                        mem.write8(outPtr, 1); // Language: 1 = English
                    } else if (blkId == 0x000B_0000 && size >= 4) {
                        mem.write8(outPtr + 3, 49); // Country: USA (49)
                    } else if (blkId == 0x000A_0000 && size >= 12) {
                        // UTF-16LE username "TouEmu"
                        String u = "TouEmu";
                        for (int i = 0; i < u.length() && i * 2 + 1 < size; i++) {
                            mem.write16(outPtr + i * 2, u.charAt(i));
                        }
                    }
                }
                mem.write32(cmdBuf, 0x0001_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0002 -> { // SecureInfoGetRegion -> 1 (USA)
                mem.write32(cmdBuf, 0x0002_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 1);
            }
            case 0x0003 -> { // GenHashConsoleUnique(salt) -> deterministic 64-bit hash
                int salt = mem.read32(cmdBuf + 4) & 0xFFFFF;
                long h = 0x544F_5545_4D55_0000L ^ ((long) salt * 0x9E37_79B9_7F4A_7C15L);
                mem.write32(cmdBuf, 0x0003_00C0);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, (int) h);
                mem.write32(cmdBuf + 12, (int) (h >>> 32));
            }
            case 0x0004 -> { // GetRegionCanadaUSA -> 1 (true)
                mem.write32(cmdBuf, 0x0004_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 1);
            }
            case 0x0005 -> { // GetSystemModel -> 0 (Old 3DS)
                mem.write32(cmdBuf, 0x0005_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            default -> stubUnsupportedIpc("cfg:u", cmdBuf, cmdId);
        }
    }

    private void handleLdrRoIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0001 -> { // Initialize(crsBuf, crsSize, crsAddr)
                int crsBuf = mem.read32(cmdBuf + 4);
                int crsSize = mem.read32(cmdBuf + 8);
                int crsAddr = mem.read32(cmdBuf + 12);
                croLoader.initializeCrs(crsBuf, crsSize, crsAddr);
                mem.write32(cmdBuf, 0x0001_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0002, 0x0003 -> { // LoadCRR / UnloadCRR (CRO SHA-256 registry accepted in HLE)
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0004, 0x0009 -> { // LoadCRO / LoadCRO_New
                int croBuf = mem.read32(cmdBuf + 4);
                int croAddr = mem.read32(cmdBuf + 8);
                int croSize = mem.read32(cmdBuf + 12);
                int dataBuf = mem.read32(cmdBuf + 16);
                int dataSize = mem.read32(cmdBuf + 24);
                int bssBuf = mem.read32(cmdBuf + 28);
                int bssSize = mem.read32(cmdBuf + 32);
                boolean autoLink = mem.read32(cmdBuf + 36) != 0;
                int fixedSize = croLoader.loadCro(croBuf, croAddr, croSize, dataBuf, dataSize, bssBuf, bssSize, autoLink);
                mem.write32(cmdBuf, (cmdId << 16) | 0x0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, fixedSize);
            }
            case 0x0005 -> { // UnloadCRO(croAddr)
                croLoader.unloadCro(mem.read32(cmdBuf + 4));
                mem.write32(cmdBuf, 0x0005_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            default -> stubUnsupportedIpc("ldr:ro", cmdBuf, cmdId);
        }
    }

    private void handlePtmIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0006 -> { // GetShellState -> 1 (open)
                mem.write32(cmdBuf, 0x0006_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 1);
            }
            case 0x0007 -> { // GetBatteryLevel -> 5 (full)
                mem.write32(cmdBuf, 0x0007_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 5);
            }
            case 0x0008 -> { // GetBatteryChargeState -> 1 (charging)
                mem.write32(cmdBuf, 0x0008_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 1);
            }
            case 0x0009, 0x000C -> { // GetPedometerState / GetTotalStepCount
                mem.write32(cmdBuf, (cmdId << 16) | 0x0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            case 0x000B -> { // GetStepHistory(hours, startTimeLo, startTimeHi, ..., dstPtr)
                int hours = Math.max(0, Math.min(256, mem.read32(cmdBuf + 4)));
                int dstPtr = mem.read32(cmdBuf + 20);
                if (dstPtr != 0 && hours > 0) {
                    mem.zeroRange(dstPtr, hours * 2);
                }
                mem.write32(cmdBuf, 0x000B_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            default -> stubUnsupportedIpc("ptm:u", cmdBuf, cmdId);
        }
    }

    private void handleAcIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x000D, 0x0027, 0x0030, 0x003E -> { // GetWifiStatus / GetStatus / IsConnected -> offline (0)
                mem.write32(cmdBuf, (cmdId << 16) | 0x0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            case 0x0001, 0x0004, 0x0005, 0x0008 -> { // CreateDefaultConfig / Connect / Close
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            default -> stubUnsupportedIpc("ac:u", cmdBuf, cmdId);
        }
    }

    private void handleFrdIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0001, 0x0002 -> { // HasLoggedIn / IsOnline -> false
                mem.write32(cmdBuf, (cmdId << 16) | 0x0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            case 0x0005 -> { // GetMyFriendKey (16 bytes)
                mem.write32(cmdBuf, 0x0005_0140);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 1);
                mem.write32(cmdBuf + 12, 0);
                mem.write32(cmdBuf + 16, 0);
                mem.write32(cmdBuf + 20, 0);
            }
            case 0x0006, 0x0007, 0x0008 -> { // GetMyPreference / Profile / Presence
                mem.write32(cmdBuf, (cmdId << 16) | 0x0100);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
                mem.write32(cmdBuf + 12, 0);
                mem.write32(cmdBuf + 16, 0);
            }
            case 0x0011 -> { // GetFriendKeyList(offset, count, ..., outBufPtr) -> 0 friends
                mem.write32(cmdBuf, 0x0011_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            case 0x0017 -> { // GetFriendProfile(count, ..., outBufPtr)
                mem.write32(cmdBuf, 0x0017_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0032 -> { // SetClientSdkVersion
                mem.write32(cmdBuf, 0x0032_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            default -> stubUnsupportedIpc("frd:u", cmdBuf, cmdId);
        }
    }

    private void handleY2rIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0001 -> { // SetInputFormat
                y2rInputFmt = mem.read32(cmdBuf + 4) & 7;
                mem.write32(cmdBuf, 0x0001_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0003 -> { // SetOutputFormat
                y2rOutputFmt = mem.read32(cmdBuf + 4) & 3;
                mem.write32(cmdBuf, 0x0003_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0005 -> { // SetRotation
                y2rRotation = mem.read32(cmdBuf + 4) & 3;
                mem.write32(cmdBuf, 0x0005_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0007 -> { // SetBlockAlignment
                y2rBlockAlign = mem.read32(cmdBuf + 4) & 1;
                mem.write32(cmdBuf, 0x0007_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x000F -> { // GetTransferEndEvent
                mem.write32(cmdBuf, 0x000F_0042);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
                mem.write32(cmdBuf + 12, y2rEndEventHandle);
            }
            case 0x0010 -> { // SetSendingY(src, imageSize, u16 transferUnit, u16 transferGap)
                y2rSrcY = mem.read32(cmdBuf + 4);
                y2rSrcYUnit = mem.read32(cmdBuf + 12) & 0xFFFF;
                y2rSrcYGap = mem.read32(cmdBuf + 16) & 0xFFFF;
                mem.write32(cmdBuf, 0x0010_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0011 -> { // SetSendingU
                y2rSrcU = mem.read32(cmdBuf + 4);
                y2rSrcUUnit = mem.read32(cmdBuf + 12) & 0xFFFF;
                y2rSrcUGap = mem.read32(cmdBuf + 16) & 0xFFFF;
                mem.write32(cmdBuf, 0x0011_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0012 -> { // SetSendingV
                y2rSrcV = mem.read32(cmdBuf + 4);
                y2rSrcVUnit = mem.read32(cmdBuf + 12) & 0xFFFF;
                y2rSrcVGap = mem.read32(cmdBuf + 16) & 0xFFFF;
                mem.write32(cmdBuf, 0x0012_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0013 -> { // SetSendingYuv
                y2rSrcYuv = mem.read32(cmdBuf + 4);
                y2rSrcYuvUnit = mem.read32(cmdBuf + 12) & 0xFFFF;
                y2rSrcYuvGap = mem.read32(cmdBuf + 16) & 0xFFFF;
                mem.write32(cmdBuf, 0x0013_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0018 -> { // SetReceiving(dst, imageSize, u16 transferUnit, u16 transferGap)
                y2rDst = mem.read32(cmdBuf + 4);
                y2rDstSize = mem.read32(cmdBuf + 8);
                y2rDstUnit = mem.read32(cmdBuf + 12) & 0xFFFF;
                y2rDstGap = mem.read32(cmdBuf + 16) & 0xFFFF;
                mem.write32(cmdBuf, 0x0018_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x001A -> { // SetInputLineWidth
                y2rLineWidth = Math.max(8, Math.min(1024, mem.read32(cmdBuf + 4) & 0x7FF));
                mem.write32(cmdBuf, 0x001A_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x001C -> { // SetInputLines
                y2rLines = Math.max(8, Math.min(1024, mem.read32(cmdBuf + 4) & 0x7FF));
                mem.write32(cmdBuf, 0x001C_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0022 -> { // SetAlpha
                y2rAlpha = mem.read32(cmdBuf + 4) & 0xFF;
                mem.write32(cmdBuf, 0x0022_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0026 -> { // StartConversion -> perform YUV->RGB conversion and signal completion event
                long ty = System.nanoTime();
                executeY2rConversion();
                y2rFrameNanos += System.nanoTime() - ty;
                y2rConversionCount++;
                signalEventHandle(y2rEndEventHandle);
                mem.write32(cmdBuf, 0x0026_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0028 -> { // IsBusyConversion -> false (done)
                mem.write32(cmdBuf, 0x0028_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            case 0x0029 -> { // SetPackageParameter (packed 7-word params per 3dbrew Y2RU)
                int p0 = mem.read32(cmdBuf + 4);
                int p1 = mem.read32(cmdBuf + 8);
                int p2 = mem.read32(cmdBuf + 12);
                y2rInputFmt = p0 & 0xFF;
                y2rOutputFmt = (p0 >>> 8) & 0xFF;
                y2rRotation = (p0 >>> 16) & 0xFF;
                y2rBlockAlign = (p0 >>> 24) & 0xFF;
                int lw = p1 & 0xFFFF;
                int lh = (p1 >>> 16) & 0xFFFF;
                if (lw >= 8 && lw <= 1024) y2rLineWidth = lw;
                if (lh >= 8 && lh <= 1024) y2rLines = lh;
                y2rAlpha = (p2 >>> 16) & 0xFF;
                mem.write32(cmdBuf, 0x0029_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x002A -> { // PingProcess -> returns connected=1
                mem.write32(cmdBuf, 0x002A_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 1);
            }
            case 0x0002, 0x0004, 0x0006, 0x0008, 0x0009, 0x000A, 0x000B, 0x000C, 0x000D, 0x000E,
                    0x0014, 0x0015, 0x0016, 0x0017, 0x0019, 0x001B, 0x001D, 0x001E, 0x001F,
                    0x0020, 0x0021, 0x0023, 0x0024, 0x0025, 0x0027, 0x002B, 0x002C -> {
                // Standard Y2R getters/config, StopConversion, DriverInitialize(0x2B), DriverFinalize(0x2C)
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            default -> stubUnsupportedIpc("y2r:u", cmdBuf, cmdId);
        }
    }

    /**
     * Clean-room, zero-allocation 3DS Y2R hardware YUV->RGB converter (YUV420/422, linear &amp; 8×8 Morton tiled,
     * rotation, transferUnit/gap) using direct 4 KiB page caching and hoisted strip/gap arithmetic.
     */
    private void executeY2rConversion() {
        if (y2rDst == 0 || y2rLineWidth <= 0 || y2rLines <= 0) return;
        int w = y2rLineWidth;
        int h = y2rLines;
        int bpp = switch (y2rOutputFmt) {
            case 0 -> 4; // RGBA8
            case 1 -> 3; // RGB8
            default -> 2; // RGB5A1 / RGB565
        };
        boolean yuv420 = (y2rInputFmt == 1 || y2rInputFmt == 3);
        boolean batch422 = (y2rInputFmt == 4);
        boolean bit16 = (y2rInputFmt == 2 || y2rInputFmt == 3);
        int cw = w >>> 1;
        int alpha = y2rAlpha & 0xFF;
        int outW = (y2rRotation == 1 || y2rRotation == 3) ? h : w;
        int tilesPerRow = Math.max(1, outW >>> 3);
        int dstUnit = y2rDstUnit;
        int dstStep = dstUnit + y2rDstGap;
        boolean hasDstGap = dstUnit > 0 && y2rDstGap > 0;

        // Ultra-fast direct-page path for the dominant 3DS FMV case: 8-bit planar YUV420/YUV422 -> RGBA8/RGB565/RGB8, rot=0
        if (!batch422 && !bit16 && y2rRotation == 0
                && y2rSrcYGap == 0 && y2rSrcUGap == 0 && y2rSrcVGap == 0) {
            executeY2rFastPlanar8(w, h, cw, bpp, yuv420, alpha, tilesPerRow, dstUnit, dstStep, hasDstGap);
            return;
        }

        // General zero-allocation path (handles YUV422 batch, 16-bit, rotations 90/180/270, and arbitrary source gaps)
        int yPageIdx = -1, uPageIdx = -1, vPageIdx = -1, dPageIdx = -1;
        byte[] yPage = null, uPage = null, vPage = null, dPage = null;
        int srcShift = bit16 ? 1 : 0;
        boolean hasYGap = y2rSrcYUnit > 0 && y2rSrcYGap > 0;
        boolean hasUGap = y2rSrcUUnit > 0 && y2rSrcUGap > 0;
        boolean hasVGap = y2rSrcVUnit > 0 && y2rSrcVGap > 0;
        int yStep = y2rSrcYUnit + y2rSrcYGap;
        int uStep = y2rSrcUUnit + y2rSrcUGap;
        int vStep = y2rSrcVUnit + y2rSrcVGap;
        int minDst = Integer.MAX_VALUE, maxDst = Integer.MIN_VALUE;

        for (int py = 0; py < h; py++) {
            int cy = yuv420 ? (py >>> 1) : py;
            int yRowBase = py * w;
            int cRowBase = cy * cw;
            for (int px = 0; px < w; px++) {
                int yVal, uVal, vVal;
                if (batch422) {
                    int pairIdx = (yRowBase + (px & ~1)) * 2;
                    int yOff = y2rPlaneAddr(y2rSrcYuv, y2rSrcYuvUnit, y2rSrcYuvGap, pairIdx + ((px & 1) == 0 ? 0 : 2));
                    int uOff = y2rPlaneAddr(y2rSrcYuv, y2rSrcYuvUnit, y2rSrcYuvGap, pairIdx + 1);
                    int vOff = y2rPlaneAddr(y2rSrcYuv, y2rSrcYuvUnit, y2rSrcYuvGap, pairIdx + 3);
                    yVal = mem.fastRead8(yOff);
                    uVal = mem.fastRead8(uOff) - 128;
                    vVal = mem.fastRead8(vOff) - 128;
                } else {
                    int yIdx = (yRowBase + px) << srcShift;
                    int cIdx = (cRowBase + (px >>> 1)) << srcShift;
                    int yA = hasYGap ? (y2rSrcY + (yIdx / y2rSrcYUnit) * yStep + (yIdx % y2rSrcYUnit)) : (y2rSrcY + yIdx);
                    int uA = hasUGap ? (y2rSrcU + (cIdx / y2rSrcUUnit) * uStep + (cIdx % y2rSrcUUnit)) : (y2rSrcU + cIdx);
                    int vA = hasVGap ? (y2rSrcV + (cIdx / y2rSrcVUnit) * vStep + (cIdx % y2rSrcVUnit)) : (y2rSrcV + cIdx);
                    int yp = yA >>> N3dsMemory.PAGE_SHIFT;
                    if (yp != yPageIdx) { yPageIdx = yp; yPage = mem.fastPageForRead(yp); }
                    int up = uA >>> N3dsMemory.PAGE_SHIFT;
                    if (up != uPageIdx) { uPageIdx = up; uPage = mem.fastPageForRead(up); }
                    int vp = vA >>> N3dsMemory.PAGE_SHIFT;
                    if (vp != vPageIdx) { vPageIdx = vp; vPage = mem.fastPageForRead(vp); }
                    yVal = yPage != null ? (yPage[yA & N3dsMemory.PAGE_MASK] & 0xFF) : 0;
                    uVal = (uPage != null ? (uPage[uA & N3dsMemory.PAGE_MASK] & 0xFF) : 0) - 128;
                    vVal = (vPage != null ? (vPage[vA & N3dsMemory.PAGE_MASK] & 0xFF) : 0) - 128;
                }
                int c = yVal - 16;
                int c298 = 298 * c + 128;
                int r = clampByte((c298 + 409 * vVal) >> 8);
                int g = clampByte((c298 - 100 * uVal - 208 * vVal) >> 8);
                int b = clampByte((c298 + 516 * uVal) >> 8);

                int ox, oy;
                switch (y2rRotation) {
                    case 1 -> { ox = h - 1 - py; oy = px; }
                    case 2 -> { ox = w - 1 - px; oy = h - 1 - py; }
                    case 3 -> { ox = py; oy = w - 1 - px; }
                    default -> { ox = px; oy = py; }
                }
                int pixIdx;
                if (y2rBlockAlign == 1) { // PICA200 8×8 Morton tiled
                    int tileIdx = (oy >>> 3) * tilesPerRow + (ox >>> 3);
                    pixIdx = (tileIdx << 6) + Y2R_MORTON_LUT[((oy & 7) << 3) | (ox & 7)];
                } else {
                    pixIdx = oy * outW + ox;
                }
                int linByte = pixIdx * bpp;
                int dstAddr = hasDstGap
                        ? (y2rDst + (linByte / dstUnit) * dstStep + (linByte % dstUnit))
                        : (y2rDst + linByte);
                if (dstAddr < minDst) minDst = dstAddr;
                if (dstAddr + bpp > maxDst) maxDst = dstAddr + bpp;
                int dp = dstAddr >>> N3dsMemory.PAGE_SHIFT;
                int doff = dstAddr & N3dsMemory.PAGE_MASK;
                if (doff <= N3dsMemory.PAGE_SIZE - bpp) {
                    if (dp != dPageIdx) { dPageIdx = dp; dPage = mem.fastPageForWrite(dp); }
                    writeY2rPixelToPage(dPage, doff, y2rOutputFmt, r, g, b, alpha);
                } else {
                    writeY2rPixelSlow(dstAddr, y2rOutputFmt, r, g, b, alpha);
                }
            }
        }
        if (maxDst > minDst && (minDst >>> N3dsMemory.PAGE_SHIFT) < mem.codePages().pageCount()) {
            mem.codePages().onWriteRange(minDst, maxDst - minDst);
        }
    }

    private void executeY2rFastPlanar8(int w, int h, int cw, int bpp, boolean yuv420, int alpha,
                                       int tilesPerRow, int dstUnit, int dstStep, boolean hasDstGap) {
        int outFmt = y2rOutputFmt;
        boolean morton = (y2rBlockAlign == 1);
        int yPageIdx = -1, uPageIdx = -1, vPageIdx = -1, dPageIdx = -1;
        byte[] yPage = null, uPage = null, vPage = null, dPage = null;
        int minDst = y2rDst;
        int maxDst = y2rDst;
        int tileRowBytes = tilesPerRow * 64 * bpp;
        boolean fastMortonRowGap = morton && hasDstGap && (dstUnit == tileRowBytes);

        for (int py = 0; py < h; py++) {
            int yRowAddr = y2rSrcY + py * w;
            int cy = yuv420 ? (py >>> 1) : py;
            int uRowAddr = y2rSrcU + cy * cw;
            int vRowAddr = y2rSrcV + cy * cw;
            int tileY = py >>> 3;
            int tileYBase = tileY * tilesPerRow;
            int mortonRowOff = (py & 7) << 3;
            int mortonRowDstBase = fastMortonRowGap ? (y2rDst + tileY * dstStep) : (y2rDst + tileY * tileRowBytes);
            int linRowPix = py * w;

            for (int px = 0; px < w; px += 2) {
                int yA0 = yRowAddr + px;
                int yp0 = yA0 >>> N3dsMemory.PAGE_SHIFT;
                if (yp0 != yPageIdx) { yPageIdx = yp0; yPage = mem.fastPageForRead(yp0); }
                int yOff0 = yA0 & N3dsMemory.PAGE_MASK;
                int y0 = yPage != null ? (yPage[yOff0] & 0xFF) : 0;
                int y1;
                if (px + 1 < w) {
                    if (yOff0 + 1 < N3dsMemory.PAGE_SIZE) {
                        y1 = yPage != null ? (yPage[yOff0 + 1] & 0xFF) : 0;
                    } else {
                        yPageIdx = (yA0 + 1) >>> N3dsMemory.PAGE_SHIFT;
                        yPage = mem.fastPageForRead(yPageIdx);
                        y1 = yPage != null ? (yPage[0] & 0xFF) : 0;
                    }
                } else {
                    y1 = y0;
                }

                int cx = px >>> 1;
                int uA = uRowAddr + cx;
                int up = uA >>> N3dsMemory.PAGE_SHIFT;
                if (up != uPageIdx) { uPageIdx = up; uPage = mem.fastPageForRead(up); }
                int vA = vRowAddr + cx;
                int vp = vA >>> N3dsMemory.PAGE_SHIFT;
                if (vp != vPageIdx) { vPageIdx = vp; vPage = mem.fastPageForRead(vp); }

                int uVal = (uPage != null ? (uPage[uA & N3dsMemory.PAGE_MASK] & 0xFF) : 0) - 128;
                int vVal = (vPage != null ? (vPage[vA & N3dsMemory.PAGE_MASK] & 0xFF) : 0) - 128;
                int rAdd = 409 * vVal + 128;
                int gAdd = -100 * uVal - 208 * vVal + 128;
                int bAdd = 516 * uVal + 128;

                // Pixel 0 (even px)
                int c0 = 298 * (y0 - 16);
                int r0 = clampByte((c0 + rAdd) >> 8);
                int g0 = clampByte((c0 + gAdd) >> 8);
                int b0 = clampByte((c0 + bAdd) >> 8);

                int dstAddr0;
                if (morton) {
                    int inRowByte0 = (((px >>> 3) << 6) + Y2R_MORTON_LUT[mortonRowOff | (px & 7)]) * bpp;
                    if (!hasDstGap || fastMortonRowGap) {
                        dstAddr0 = mortonRowDstBase + inRowByte0;
                    } else {
                        int linByte = (((tileYBase + (px >>> 3)) << 6) + Y2R_MORTON_LUT[mortonRowOff | (px & 7)]) * bpp;
                        dstAddr0 = y2rDst + (linByte / dstUnit) * dstStep + (linByte % dstUnit);
                    }
                } else {
                    int linByte = (linRowPix + px) * bpp;
                    dstAddr0 = hasDstGap ? (y2rDst + (linByte / dstUnit) * dstStep + (linByte % dstUnit)) : (y2rDst + linByte);
                }
                if (dstAddr0 + bpp > maxDst) maxDst = dstAddr0 + bpp;
                int dp0 = dstAddr0 >>> N3dsMemory.PAGE_SHIFT;
                int doff0 = dstAddr0 & N3dsMemory.PAGE_MASK;
                if (doff0 <= N3dsMemory.PAGE_SIZE - bpp) {
                    if (dp0 != dPageIdx) { dPageIdx = dp0; dPage = mem.fastPageForWrite(dp0); }
                    writeY2rPixelToPage(dPage, doff0, outFmt, r0, g0, b0, alpha);
                } else {
                    writeY2rPixelSlow(dstAddr0, outFmt, r0, g0, b0, alpha);
                }

                // Pixel 1 (odd px + 1, shares exact same U/V chroma sample!)
                if (px + 1 < w) {
                    int c1 = 298 * (y1 - 16);
                    int r1 = clampByte((c1 + rAdd) >> 8);
                    int g1 = clampByte((c1 + gAdd) >> 8);
                    int b1 = clampByte((c1 + bAdd) >> 8);
                    int dstAddr1;
                    if (!hasDstGap || fastMortonRowGap) {
                        // In both linear and Morton 8x8, pixel (even+1) is IMMEDIATELY adjacent (+bpp bytes) to (even)!
                        dstAddr1 = dstAddr0 + bpp;
                    } else {
                        int px1 = px + 1;
                        int linByte = morton
                                ? ((((tileYBase + (px1 >>> 3)) << 6) + Y2R_MORTON_LUT[mortonRowOff | (px1 & 7)]) * bpp)
                                : ((linRowPix + px1) * bpp);
                        dstAddr1 = y2rDst + (linByte / dstUnit) * dstStep + (linByte % dstUnit);
                    }
                    if (dstAddr1 + bpp > maxDst) maxDst = dstAddr1 + bpp;
                    int dp1 = dstAddr1 >>> N3dsMemory.PAGE_SHIFT;
                    int doff1 = dstAddr1 & N3dsMemory.PAGE_MASK;
                    if (doff1 <= N3dsMemory.PAGE_SIZE - bpp) {
                        if (dp1 != dPageIdx) { dPageIdx = dp1; dPage = mem.fastPageForWrite(dp1); }
                        writeY2rPixelToPage(dPage, doff1, outFmt, r1, g1, b1, alpha);
                    } else {
                        writeY2rPixelSlow(dstAddr1, outFmt, r1, g1, b1, alpha);
                    }
                }
            }
        }
        if (maxDst > minDst && (minDst >>> N3dsMemory.PAGE_SHIFT) < mem.codePages().pageCount()) {
            mem.codePages().onWriteRange(minDst, maxDst - minDst);
        }
    }

    private static void writeY2rPixelToPage(byte[] page, int off, int fmt, int r, int g, int b, int alpha) {
        switch (fmt) {
            case 0 -> { // RGBA8 little-endian: byte0=A, byte1=B, byte2=G, byte3=R
                page[off] = (byte) alpha;
                page[off + 1] = (byte) b;
                page[off + 2] = (byte) g;
                page[off + 3] = (byte) r;
            }
            case 1 -> { // RGB8 (BGR8)
                page[off] = (byte) b;
                page[off + 1] = (byte) g;
                page[off + 2] = (byte) r;
            }
            case 2 -> { // RGB5A1
                int p = ((r >>> 3) << 11) | ((g >>> 3) << 6) | ((b >>> 3) << 1) | (alpha >= 128 ? 1 : 0);
                page[off] = (byte) p;
                page[off + 1] = (byte) (p >>> 8);
            }
            default -> { // RGB565
                int p = ((r >>> 3) << 11) | ((g >>> 2) << 5) | (b >>> 3);
                page[off] = (byte) p;
                page[off + 1] = (byte) (p >>> 8);
            }
        }
    }

    private void writeY2rPixelSlow(int dstAddr, int fmt, int r, int g, int b, int alpha) {
        switch (fmt) {
            case 0 -> mem.write32(dstAddr, (r << 24) | (g << 16) | (b << 8) | alpha);
            case 1 -> { mem.write8(dstAddr, b); mem.write8(dstAddr + 1, g); mem.write8(dstAddr + 2, r); }
            case 2 -> mem.write16(dstAddr, ((r >>> 3) << 11) | ((g >>> 3) << 6) | ((b >>> 3) << 1) | (alpha >= 128 ? 1 : 0));
            default -> mem.write16(dstAddr, ((r >>> 3) << 11) | ((g >>> 2) << 5) | (b >>> 3));
        }
    }

    private static int y2rPlaneAddr(int base, int unit, int gap, int byteIndex) {
        if (unit > 0 && gap > 0) {
            return base + (byteIndex / unit) * (unit + gap) + (byteIndex % unit);
        }
        return base + byteIndex;
    }

    private static int clampByte(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    // ---- Marco A5: Clean-room HLE System Services per public 3dbrew specs ----

    private int nextPsRandomWord() {
        int x = psRngState;
        x ^= (x << 13);
        x ^= (x >>> 17);
        x ^= (x << 5);
        psRngState = (x == 0) ? 0x544F_5533 : x;
        return psRngState;
    }

    private void handlePsIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0001, 0x0002 -> { // SignRsaSha256 / VerifyRsaSha256
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0004 -> { // EncryptDecryptAes
                int size = Math.max(0, Math.min(0x10000, mem.read32(cmdBuf + 4)));
                int srcPtr = mem.read32(cmdBuf + 24);
                int dstPtr = mem.read32(cmdBuf + 32);
                if (size > 0 && srcPtr != 0 && dstPtr != 0) {
                    byte[] buf = new byte[size];
                    mem.readBytes(srcPtr, buf, 0, size);
                    mem.writeBytes(dstPtr, buf, 0, size);
                }
                mem.write32(cmdBuf, 0x0004_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0006, 0x0007 -> { // GetRomId / GetRomId2 (16 bytes)
                mem.write32(cmdBuf, (cmdId << 16) | 0x0140);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0x544F_5545);
                mem.write32(cmdBuf + 12, 0x4D55_3344);
                mem.write32(cmdBuf + 16, 0x5352_4F4D);
                mem.write32(cmdBuf + 20, 0x0000_0001);
            }
            case 0x0008 -> { // GetRomMakerCode
                mem.write32(cmdBuf, 0x0008_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0x3031); // "01" (Nintendo)
            }
            case 0x0009 -> { // GetCTRCardAutoDetect
                mem.write32(cmdBuf, 0x0009_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 1);
            }
            case 0x000A -> { // GetLocalFriendCodeSeed (u64)
                mem.write32(cmdBuf, 0x000A_00C0);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0x544F_5545);
                mem.write32(cmdBuf + 12, 0x0000_0001);
            }
            case 0x000B -> { // GetDeviceId (u32)
                mem.write32(cmdBuf, 0x000B_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0x544F_5533);
            }
            case 0x000D -> { // GenerateRandomBytes(size, desc, dstPtr)
                int size = Math.max(0, Math.min(0x10000, mem.read32(cmdBuf + 4)));
                int dstPtr = mem.read32(cmdBuf + 12);
                if (dstPtr != 0 && size > 0) {
                    byte[] out = new byte[size];
                    int off = 0;
                    while (off < size) {
                        int w = nextPsRandomWord();
                        for (int b = 0; b < 4 && off < size; b++) {
                            out[off++] = (byte) (w >>> (b * 8));
                        }
                    }
                    mem.writeBytes(dstPtr, out, 0, size);
                }
                mem.write32(cmdBuf, 0x000D_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            default -> handleCommonStubIpc("ps:ps", cmdBuf, cmdId);
        }
    }

    private void handlePmAppIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0001, 0x0002, 0x0003, 0x0004, 0x0008, 0x000A -> {
                if (cmdId == 0x0008) {
                    int limit = mem.read32(cmdBuf + 4);
                    if (limit > 0 && limit <= 80) appCpuTimeLimit = limit;
                }
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0007 -> { // GetTitleExheaderFlags
                mem.write32(cmdBuf, 0x0007_00C0);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
                mem.write32(cmdBuf + 12, 0);
            }
            case 0x0009 -> { // GetAppResourceLimit
                mem.write32(cmdBuf, 0x0009_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, appCpuTimeLimit);
            }
            default -> handleCommonStubIpc("pm:app", cmdBuf, cmdId);
        }
    }

    private void handleNsIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0002 -> { // LaunchTitle -> returns PID = 0
                mem.write32(cmdBuf, 0x0002_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            case 0x0010, 0x0016 -> { // RebootToTitle / LaunchApplicationFIRM
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            default -> handleCommonStubIpc("ns:s", cmdBuf, cmdId);
        }
    }

    private void handleCsndIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0001 -> { // Initialize(sharedMemSize, ...) -> copy 2 handles: mutex + sharedMem (3dbrew CSND:Initialize)
                int reqSize = Math.max(0x4000, Math.min(0x0010_0000, mem.read32(cmdBuf + 4)));
                if (csndSharedHandle == 0 || !handles.containsKey(csndSharedHandle)) {
                    csndSharedAddr = allocHeap(reqSize, false);
                    mem.mapRange(csndSharedAddr, reqSize);
                    KernelHandle shm = createHandle(HandleKind.SHARED_MEM, "csnd:shared");
                    shm.intValue = csndSharedAddr;
                    csndSharedHandle = shm.id;
                }
                if (csndMutexHandle == 0 || !handles.containsKey(csndMutexHandle)) {
                    KernelHandle mtx = createHandle(HandleKind.MUTEX, "csnd:mutex");
                    csndMutexHandle = mtx.id;
                }
                mem.write32(cmdBuf, 0x0001_0043);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0x0004_0000); // Copy 2 handles
                mem.write32(cmdBuf + 12, csndMutexHandle);
                mem.write32(cmdBuf + 16, csndSharedHandle);
            }
            case 0x0003, 0x0004 -> { // ExecuteCommands(offset) / ExecuteType1Commands(offset)
                int offset = mem.read32(cmdBuf + 4);
                if (csndSharedAddr != 0 && offset >= 0 && offset <= 0x000F_FFF0) {
                    // Mark command finished (byte +4 = 1 per 3dbrew CSND command header) so polling loops never stall
                    mem.write8(csndSharedAddr + offset + 4, 1);
                }
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0005 -> { // AcquireSoundChannels -> bitmask of channels 8..31 available
                mem.write32(cmdBuf, 0x0005_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0xFFFF_FF00);
            }
            case 0x0002, 0x0006, 0x0007, 0x0008, 0x0009, 0x000A, 0x000B, 0x000C -> {
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            default -> handleCommonStubIpc("csnd:SND", cmdBuf, cmdId);
        }
    }

    private void handleMicIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0001, 0x0002, 0x000D -> { // MapSharedMem / UnmapSharedMem / SetAllowShellClosed
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0003 -> { // StartSampling
                micSampling = true;
                mem.write32(cmdBuf, 0x0003_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0004 -> { // StopSampling
                micSampling = false;
                mem.write32(cmdBuf, 0x0004_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0005 -> { // GetSampleDataSize
                mem.write32(cmdBuf, 0x0005_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0x1000);
            }
            case 0x0006 -> { // GetLastSampleOffset
                mem.write32(cmdBuf, 0x0006_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            case 0x0007 -> { // SetGain
                micGain = mem.read32(cmdBuf + 4) & 0xFF;
                mem.write32(cmdBuf, 0x0007_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0008 -> { // GetGain
                mem.write32(cmdBuf, 0x0008_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, micGain);
            }
            case 0x0009 -> { // SetPower
                micPower = (mem.read32(cmdBuf + 4) & 0xFF) != 0;
                mem.write32(cmdBuf, 0x0009_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x000A -> { // GetPower
                mem.write32(cmdBuf, 0x000A_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, micPower ? 1 : 0);
            }
            case 0x000B -> { // SetClamp
                micClamp = (mem.read32(cmdBuf + 4) & 0xFF) != 0;
                mem.write32(cmdBuf, 0x000B_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x000C -> { // GetClamp
                mem.write32(cmdBuf, 0x000C_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, micClamp ? 1 : 0);
            }
            case 0x000E -> { // IsSampling
                mem.write32(cmdBuf, 0x000E_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, micSampling ? 1 : 0);
            }
            case 0x000F -> { // GetEventHandle
                if (micEventHandle == 0 || !handles.containsKey(micEventHandle)) {
                    KernelHandle ev = createHandle(HandleKind.EVENT, "mic:event");
                    ev.resetType = 0;
                    ev.signaled = false;
                    micEventHandle = ev.id;
                }
                mem.write32(cmdBuf, 0x000F_0042);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
                mem.write32(cmdBuf + 12, micEventHandle);
            }
            default -> handleCommonStubIpc("mic:u", cmdBuf, cmdId);
        }
    }

    private void handleSocIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0001, 0x0019 -> { // InitializeSockets / ShutdownSockets
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0015 -> { // GetHostId -> 127.0.0.1
                mem.write32(cmdBuf, 0x0015_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0x7F00_0001);
            }
            default -> {
                // Offline socket operations return non-blocking -1 / 0 so games take offline branch cleanly
                mem.write32(cmdBuf, (cmdId << 16) | 0x0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, -1);
            }
        }
    }

    private void handleHttpIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0001, 0x0003, 0x0004, 0x0009, 0x0039, 0x003A -> {
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0002 -> { // CreateContext
                mem.write32(cmdBuf, 0x0002_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, nextHttpContextId++);
            }
            case 0x0005 -> { // GetRequestState -> 5 (ready/complete)
                mem.write32(cmdBuf, 0x0005_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 5);
            }
            case 0x0006 -> { // GetDownloadSizeState -> (0 downloaded, 0 total)
                mem.write32(cmdBuf, 0x0006_00C0);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
                mem.write32(cmdBuf + 12, 0);
            }
            case 0x0022 -> { // GetResponseStatusCode
                mem.write32(cmdBuf, 0x0022_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 200);
            }
            default -> handleCommonStubIpc("http:C", cmdBuf, cmdId);
        }
    }

    private void handleNwmUdsIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0001 -> { // Shutdown
                mem.write32(cmdBuf, 0x0001_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x000B -> { // GetConnectionStatus -> idle (status = 3)
                mem.write32(cmdBuf, 0x000B_0340);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 3);
                for (int i = 1; i < 12; i++) {
                    mem.write32(cmdBuf + 8 + i * 4, 0);
                }
            }
            case 0x000E -> { // RecvBeaconBroadcastData -> 0 packets
                mem.write32(cmdBuf, 0x000E_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            case 0x0010, 0x001B -> { // Initialize / InitializeWithVersion -> return recvEvent handle
                if (udsEventHandle == 0 || !handles.containsKey(udsEventHandle)) {
                    KernelHandle ev = createHandle(HandleKind.EVENT, "nwm:uds_recv");
                    ev.resetType = 0;
                    ev.signaled = false;
                    udsEventHandle = ev.id;
                }
                mem.write32(cmdBuf, (cmdId << 16) | 0x0042);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
                mem.write32(cmdBuf + 12, udsEventHandle);
            }
            default -> handleCommonStubIpc("nwm::UDS", cmdBuf, cmdId);
        }
    }

    private void handleErrFIpc(int cmdBuf, int cmdId) {
        if (cmdId == 0x0001) { // ThrowFatalError
            int errType = mem.read32(cmdBuf + 4);
            int errCode = mem.read32(cmdBuf + 8);
            int errPc = mem.read32(cmdBuf + 12);
            String detail = String.format(Locale.ROOT, "type=%d code=0x%08X pc=0x%08X", errType, errCode, errPc);
            if (debugLog.size() < 64) debugLog.add("err:f ThrowFatalError " + detail);
            DeveloperDiagnostics.Collector diag = diagnostics;
            if (diag != null && diag.isEnabled()) {
                diag.recordUnsupported("3DS-ERRF", "ThrowFatalError", detail);
            }
            mem.write32(cmdBuf, 0x0001_0040);
            mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            return;
        }
        handleCommonStubIpc("err:f", cmdBuf, cmdId);
    }

    private void handleGspLcdIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x000F, 0x0011 -> { // PowerOnAllBacklights / PowerOnBacklight
                lcdForceBlack = false;
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0010, 0x0012 -> { // PowerOffAllBacklights / PowerOffBacklight
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x000A, 0x000B, 0x0013 -> { // SetBrightnessRaw / SetBrightness / SetLedForceOff
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0014 -> { // GetVendors -> 1 (Sharp)
                mem.write32(cmdBuf, 0x0014_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 1);
            }
            default -> handleCommonStubIpc("gsp::Lcd", cmdBuf, cmdId);
        }
    }

    private void handleNewsIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0005 -> { // GetTotalNotifications -> 0
                mem.write32(cmdBuf, 0x0005_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            case 0x0001, 0x0006, 0x0007, 0x0008, 0x000C -> {
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            default -> handleCommonStubIpc("news:u", cmdBuf, cmdId);
        }
    }

    private void handleCommonStubIpc(String service, int cmdBuf, int cmdId) {
        DeveloperDiagnostics.Collector diag = diagnostics;
        if (diag != null && diag.isEnabled()) {
            diag.recordCall("3DS-IPC", service + "::" + String.format("0x%04X", cmdId), "HLE-stub-OK", false);
        }
        mem.write32(cmdBuf, (cmdId << 16) | 0x0080);
        mem.write32(cmdBuf + 4, RESULT_SUCCESS);
        mem.write32(cmdBuf + 8, 0);
    }

    private int allocHeap(int size, boolean linear) {
        int aligned = (Math.max(N3dsMemory.PAGE_SIZE, size) + N3dsMemory.PAGE_MASK) & ~N3dsMemory.PAGE_MASK;
        if (linear) {
            int out = nextLinearAlloc;
            nextLinearAlloc += aligned;
            return out;
        }
        int out = nextHeapAlloc;
        nextHeapAlloc += aligned;
        return out;
    }

    private KernelHandle createHandle(HandleKind kind, String name) {
        int id = nextHandle++;
        KernelHandle h = new KernelHandle(id, kind, name);
        handles.put(id, h);
        return h;
    }

    private String readCString(int addr, int maxLen) {
        byte[] buf = new byte[maxLen];
        int len = 0;
        while (len < maxLen) {
            int b = mem.read8(addr + len);
            if (b == 0) break;
            buf[len++] = (byte) b;
        }
        return new String(buf, 0, len, StandardCharsets.US_ASCII);
    }

    private String readFsPath(int pathType, int ptr, int size) {
        if (ptr == 0 || size <= 0) return "/";
        int clamped = Math.min(512, size);
        byte[] buf = new byte[clamped];
        mem.readBytes(ptr, buf, 0, clamped);
        if (pathType == 4) { // UTF-16LE
            int end = clamped & ~1;
            while (end >= 2 && buf[end - 2] == 0 && buf[end - 1] == 0) end -= 2;
            return new String(buf, 0, end, StandardCharsets.UTF_16LE);
        }
        int end = clamped;
        while (end > 0 && buf[end - 1] == 0) end--;
        return new String(buf, 0, end, StandardCharsets.UTF_8);
    }
}
