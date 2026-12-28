package org.example.touemu.n3ds;

import org.example.touemu.core.DeveloperDiagnostics;
import org.example.touemu.core.StateCodec;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Clean-room Nintendo 3DS HLE Kernel (SVCs) and System Services (srv:, apt:u, gsp::Gpu,
 * hid:USER, fs:USER, dsp::DSP, cfg:u, am:app, ndm:u, ptm:u) per public 3dbrew specifications.
 */
public final class N3dsKernelHle implements Arm11Cpu.SvcHandler {
    private static final int RESULT_SUCCESS = 0;
    private static final int RESULT_NOT_FOUND = 0xC880_4478;
    private static final int RESULT_NOT_FORMATTED = 0xC8A0_4554;

    private enum HandleKind { PORT_SRV, SERVICE, EVENT, MUTEX, SEMAPHORE, SHARED_MEM, FILE, ARCHIVE, THREAD }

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
        int resetType;
        int semCount = 1;
        int semMax = 1;

        KernelHandle(int id, HandleKind kind, String name) {
            this.id = id;
            this.kind = kind;
            this.name = name;
        }
    }

    private final N3dsMemory mem;
    private final N3dsFileSystem fs;
    private final byte[] romFsScratch = new byte[65536];
    private final N3dsCroLoader croLoader;
    private Pica200Gpu gpu;
    private N3dsDspAudio dspAudio;
    private N3dsInput n3dsInput;
    private N3dsMvdVideoHle mvdVideo;
    private DeveloperDiagnostics.Collector diagnostics;
    private byte[] loadedSharedFontBytes;
    private final Map<Integer, KernelHandle> handles = new HashMap<>();
    private final List<Arm11Cpu> workerThreads = new ArrayList<>();
    private final List<String> debugLog = new ArrayList<>();
    private int nextHandle = 0x100;
    private int nextThreadId = 2;
    private int nextHeapAlloc = N3dsMemory.HEAP_BASE;
    private int nextLinearAlloc = N3dsMemory.LINEAR_BASE;
    private long systemTick;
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
    private final List<Integer> dspEventHandles = new ArrayList<>();
    private static final int SHARED_FONT_ADDR = 0x1880_0000;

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

    public void reset() {
        handles.clear();
        workerThreads.clear();
        dspEventHandles.clear();
        debugLog.clear();
        croLoader.reset();
        nextHandle = 0x100;
        nextThreadId = 2;
        nextHeapAlloc = N3dsMemory.HEAP_BASE;
        nextLinearAlloc = N3dsMemory.LINEAR_BASE;
        systemTick = 0;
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
            hev.signaled = true;
            hev.resetType = 1; // STICKY
            hidEventHandles[i] = hev.id;
        }

        KernelHandle gspMem = createHandle(HandleKind.SHARED_MEM, "gsp:shared");
        gspMem.intValue = N3dsMemory.GSP_SHARED_MEM;
        gspSharedHandle = gspMem.id;

        KernelHandle gspEv = createHandle(HandleKind.EVENT, "gsp:event");
        gspEv.signaled = true;
        gspEv.resetType = 0; // ONESHOT
        gspEventHandle = gspEv.id;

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

    private int gspSharedAddr() {
        KernelHandle h = handles.get(gspSharedHandle);
        return h != null && h.intValue != 0 ? h.intValue : N3dsMemory.GSP_SHARED_MEM;
    }

    /** Enqueues a GSP interrupt ID (0=PSC0,1=PSC1,2=PDC0,3=PDC1,4=P3D,5=DMA,6=PPF) in GSP shared memory. */
    private void pushGspInterrupt(int irqId) {
        int base = gspSharedAddr();
        int idx = mem.read8(base) & 0xFF;
        int cnt = mem.read8(base + 1) & 0xFF;
        if (cnt < 0x34) {
            int slot = (idx + cnt) % 0x34;
            mem.write8(base + 0x0C + slot, irqId);
            mem.write8(base + 1, cnt + 1);
        }
        KernelHandle ev = handles.get(gspEventHandle);
        if (ev != null) ev.signaled = true;
    }

    /** Latches dirty GSP shared-memory framebuffer info headers (Top +0x200, Bottom +0x240) on VBlank. */
    private void latchGspFramebuffers() {
        int base = gspSharedAddr();
        for (int screen = 0; screen < 2; screen++) {
            int hdr = base + 0x200 + screen * 0x40;
            int activeFb = mem.read8(hdr) & 1;
            int dirty = mem.read8(hdr + 1) & 0xFF;
            if (dirty != 0) {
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

    public void advanceTicks(long delta) {
        systemTick += delta;
        // Write uptime tick into SharedPage (0x1FF81000)
        mem.write64(N3dsMemory.SHARED_PAGE + 0x20, systemTick);
    }

    public void signalVBlank(org.example.touemu.core.Input digitalInput) {
        if (n3dsInput != null && digitalInput != null) {
            n3dsInput.writeToHidSharedMem(mem, systemTick, digitalInput);
            for (int hidEv : hidEventHandles) {
                KernelHandle ev = handles.get(hidEv);
                if (ev != null) ev.signaled = true;
            }
        }
        latchGspFramebuffers();
        pushGspInterrupt(2); // PDC0 (Top LCD VBlank)
        pushGspInterrupt(3); // PDC1 (Bottom LCD VBlank)
        signalDspEvents();
    }

    private void signalDspEvents() {
        for (int i = 0; i < dspEventHandles.size(); i++) {
            KernelHandle ev = handles.get(dspEventHandles.get(i));
            if (ev != null) ev.signaled = true;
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

    public int workerThreadCount() { return workerThreads.size(); }
    public Arm11Cpu workerThread(int index) { return workerThreads.get(index); }

    /** Executes one cooperative time slice on every active (non-halted) spawned ARM11 thread. */
    public void runWorkerThreads(int instructionsPerThread) {
        for (int i = 0; i < workerThreads.size(); i++) {
            Arm11Cpu th = workerThreads.get(i);
            if (!th.isHalted()) {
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
            Arm11Cpu th = new Arm11Cpu(i + 2, mem, this);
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
            case 0x03 -> cpu.setHalted(true); // ExitProcess
            case 0x08 -> { // CreateThread(prio=r0, entry=r1, arg=r2, stackTop=r3, procId=r4)
                int entry = cpu.reg(1);
                int arg = cpu.reg(2);
                int stackTop = cpu.reg(3);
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
                    if (slot >= 0) {
                        int tlsAddr = N3dsMemory.TLS_BASE + (slot + 2) * N3dsMemory.TLS_STRIDE;
                        mem.mapRange(tlsAddr, N3dsMemory.PAGE_SIZE);
                        Arm11Cpu worker = new Arm11Cpu(tid, mem, this);
                        worker.reset(entry, stackTop != 0 ? stackTop : (N3dsMemory.STACK_TOP - 0x8000 * (slot + 2)),
                                tlsAddr, false);
                        worker.setReg(0, arg);
                        th.intValue = tid;
                        workerThreads.set(slot, worker);
                    } else if (workerThreads.size() < 64) {
                        int idx = workerThreads.size();
                        int tlsAddr = N3dsMemory.TLS_BASE + (idx + 2) * N3dsMemory.TLS_STRIDE;
                        mem.mapRange(tlsAddr, N3dsMemory.PAGE_SIZE);
                        Arm11Cpu worker = new Arm11Cpu(tid, mem, this);
                        worker.reset(entry, stackTop != 0 ? stackTop : (N3dsMemory.STACK_TOP - 0x8000 * (idx + 2)),
                                tlsAddr, false);
                        worker.setReg(0, arg);
                        th.intValue = tid;
                        workerThreads.add(worker);
                    }
                }
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, th.id);
            }
            case 0x09 -> cpu.setHalted(true); // ExitThread
            case 0x0A -> { // SleepThread
                cpu.setSleeping(true);
                cpu.setReg(0, RESULT_SUCCESS);
            }
            case 0x0B -> { cpu.setReg(0, RESULT_SUCCESS); cpu.setReg(1, 0x30); } // GetThreadPriority
            case 0x0C -> cpu.setReg(0, RESULT_SUCCESS);                          // SetThreadPriority
            case 0x0F -> { cpu.setReg(0, RESULT_SUCCESS); cpu.setReg(1, cpu.coreId() + 1); } // GetThreadId
            case 0x13 -> { // CreateMutex
                KernelHandle m = createHandle(HandleKind.MUTEX, "mutex");
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, m.id);
            }
            case 0x14 -> cpu.setReg(0, RESULT_SUCCESS); // ReleaseMutex
            case 0x15 -> { // CreateSemaphore(initialCount=r1, maxCount=r2)
                KernelHandle s = createHandle(HandleKind.SEMAPHORE, "sem");
                s.semCount = Math.max(0, cpu.reg(1));
                s.semMax = Math.max(1, cpu.reg(2));
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, s.id);
            }
            case 0x16 -> { // ReleaseSemaphore(handle=r0, releaseCount=r1) -> r0=res, r1=prevCount
                KernelHandle s = handles.get(cpu.reg(0));
                int prev = s != null ? s.semCount : 0;
                if (s != null) {
                    s.semCount = Math.min(s.semMax, s.semCount + Math.max(1, cpu.reg(1)));
                }
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, prev);
            }
            case 0x17 -> { // CreateEvent(resetType=r1)
                KernelHandle e = createHandle(HandleKind.EVENT, "event");
                e.resetType = cpu.reg(1) & 3;
                e.signaled = false;
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, e.id);
            }
            case 0x18 -> { // SignalEvent
                KernelHandle ev = handles.get(cpu.reg(0));
                if (ev != null) ev.signaled = true;
                cpu.setReg(0, RESULT_SUCCESS);
            }
            case 0x19 -> { // ClearEvent
                KernelHandle ev = handles.get(cpu.reg(0));
                if (ev != null) ev.signaled = false;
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
                    if (hId == sharedFontHandle && addr != SHARED_FONT_ADDR) {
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
                KernelHandle arb = createHandle(HandleKind.MUTEX, "arbiter");
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, arb.id);
            }
            case 0x22 -> { // ArbitrateAddress(arbiter=r0, addr=r1, type=r2, value=r3, timeoutLo=r4, timeoutHi=r5)
                int addr = cpu.reg(1);
                int type = cpu.reg(2);
                int val = cpu.reg(3);
                if (type == 1 || type == 3) { // WAIT_IF_LESS_THAN / WAIT_IF_LESS_THAN_TIMEOUT
                    if (mem.read32(addr) < val) {
                        cpu.setSleeping(true);
                    }
                } else if (type == 2 || type == 4) { // DECREMENT_AND_WAIT_IF_LESS_THAN[_TIMEOUT]
                    int cur = mem.read32(addr);
                    if (cur < val) {
                        mem.write32(addr, cur - 1);
                        cpu.setSleeping(true);
                    }
                }
                cpu.setReg(0, RESULT_SUCCESS);
            }
            case 0x23 -> { // CloseHandle
                handles.remove(cpu.reg(0));
                cpu.setReg(0, RESULT_SUCCESS);
            }
            case 0x24 -> { // WaitSynchronization1(handle=r0, timeoutLo=r2, timeoutHi=r3)
                KernelHandle h = handles.get(cpu.reg(0));
                if (h != null && h.kind == HandleKind.EVENT) {
                    if (!h.signaled) {
                        boolean infinite = cpu.reg(3) < 0;
                        if (infinite) {
                            cpu.setReg(15, cpu.reg(15) - 4);
                        } else {
                            cpu.setReg(0, 0x0940_1BFE); // RESULT_TIMEOUT
                        }
                        cpu.setSleeping(true);
                    } else {
                        if (h.resetType == 0 || "apt:resume".equals(h.name)) {
                            h.signaled = false;
                        }
                        cpu.setReg(0, RESULT_SUCCESS);
                        if (h.id == gspEventHandle || h.name.startsWith("hid:")) {
                            cpu.setSleeping(true);
                        }
                    }
                } else if (h != null && h.kind == HandleKind.SEMAPHORE) {
                    if (h.semCount <= 0) {
                        boolean infinite = cpu.reg(3) < 0;
                        if (infinite) {
                            cpu.setReg(15, cpu.reg(15) - 4);
                        } else {
                            cpu.setReg(0, 0x0940_1BFE);
                        }
                        cpu.setSleeping(true);
                    } else {
                        h.semCount--;
                        cpu.setReg(0, RESULT_SUCCESS);
                    }
                } else {
                    cpu.setReg(0, RESULT_SUCCESS);
                }
            }
            case 0x25 -> { // WaitSynchronizationN(timeoutLo=r0, handlesPtr=r1, count=r2, waitAll=r3, timeoutHi=r4)
                int handlesPtr = cpu.reg(1);
                int count = Math.max(0, Math.min(32, cpu.reg(2)));
                int signaledIdx = -1;
                boolean wokeFromSync = false;
                boolean hasOnlyUnsignaledWaitables = count > 0;
                for (int i = 0; i < count; i++) {
                    int hid = mem.read32(handlesPtr + i * 4);
                    KernelHandle h = handles.get(hid);
                    if (h != null && h.kind == HandleKind.EVENT && h.signaled) {
                        signaledIdx = i;
                        if (h.resetType == 0 || "apt:resume".equals(h.name)) {
                            h.signaled = false;
                        }
                        wokeFromSync = (h.id == gspEventHandle || h.name.startsWith("hid:"));
                        break;
                    }
                    if (h != null && h.kind == HandleKind.SEMAPHORE && h.semCount > 0) {
                        signaledIdx = i;
                        h.semCount--;
                        break;
                    }
                    if (h == null || (h.kind != HandleKind.EVENT && h.kind != HandleKind.SEMAPHORE)) {
                        hasOnlyUnsignaledWaitables = false;
                    }
                }
                if (signaledIdx >= 0) {
                    cpu.setReg(0, RESULT_SUCCESS);
                    cpu.setReg(1, signaledIdx);
                    if (wokeFromSync) cpu.setSleeping(true);
                } else if (hasOnlyUnsignaledWaitables) {
                    if (cpu.reg(4) < 0) {
                        cpu.setReg(15, cpu.reg(15) - 4);
                    } else {
                        cpu.setReg(0, 0x0940_1BFE); // RESULT_TIMEOUT
                        cpu.setReg(1, -1);
                    }
                    cpu.setSleeping(true);
                } else {
                    cpu.setReg(0, RESULT_SUCCESS);
                    cpu.setReg(1, 0);
                }
            }
            case 0x27 -> { // DuplicateHandle
                KernelHandle src = handles.get(cpu.reg(1));
                KernelHandle dup = createHandle(src != null ? src.kind : HandleKind.EVENT,
                        src != null ? src.name : "dup");
                if (src != null) dup.intValue = src.intValue;
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, dup.id);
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
            default -> {
                if (diag != null && diag.isEnabled()) {
                    diag.recordUnsupported("3DS-SVC", String.format("0x%02X", svcNumber),
                            String.format("core=%d pc=0x%08X r0=0x%08X", cpu.coreId(), cpu.pc(), cpu.reg(0)));
                }
                cpu.setReg(0, RESULT_SUCCESS);
            }
        }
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
            case 0x13 -> "0x13 CreateMutex";
            case 0x14 -> "0x14 ReleaseMutex";
            case 0x15 -> "0x15 CreateSemaphore";
            case 0x16 -> "0x16 ReleaseSemaphore";
            case 0x17 -> "0x17 CreateEvent";
            case 0x18 -> "0x18 SignalEvent";
            case 0x19 -> "0x19 ClearEvent";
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
            diag.recordCall("3DS-IPC", target.name + "::" + String.format("0x%04X", cmdId),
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
                case "gsp::gpu" -> handleGspIpc(cmdBuf, cmdId);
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
                case "ndm:u", "am:u", "am:app", "boss:u", "cecd:u", "ir:rst", "ir:user" ->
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
                KernelHandle svc = createHandle(HandleKind.SERVICE, svcName);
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

    private void handleGspIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0001, 0x0002 -> { // WriteHWRegs / WriteHWRegsWithMask(regAddr, size, ..., srcPtr)
                int regAddr = mem.read32(cmdBuf + 4) & 0x00FF_FFFF;
                int size = Math.max(0, Math.min(256, mem.read32(cmdBuf + 8)));
                int srcPtr = mem.read32(cmdBuf + 16);
                if (srcPtr != 0 && size >= 4) {
                    for (int off = 0; off + 4 <= size; off += 4) {
                        applyGspHwRegWrite(regAddr + off, mem.read32(srcPtr + off));
                    }
                }
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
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
            case 0x0005 -> { // SetBufferSwap(screenId, fbInfo...)
                int screenId = mem.read32(cmdBuf + 4);
                int fbA = mem.read32(cmdBuf + 12);
                int fbB = mem.read32(cmdBuf + 16);
                int stride = mem.read32(cmdBuf + 20);
                int fmt = mem.read32(cmdBuf + 24) & 7;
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
            case 0x0008, 0x0009, 0x000B, 0x000E, 0x0016, 0x0017, 0x001E, 0x001F -> {
                // FlushDataCache, InvalidateDataCache, SetCommandListLast, UnregisterInterruptRelayQueue,
                // AcquireRight, ReleaseRight, SetInternalPriorities, StoreDataCache
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x000C -> { // TriggerCmdReqQueue -> dispatch PICA200 GPU command packets!
                if (gpu != null) {
                    int irqMask = gpu.processGspCommandQueue(gspSharedAddr(), 0);
                    for (int bit = 0; bit < 7; bit++) {
                        if ((irqMask & (1 << bit)) != 0) pushGspInterrupt(bit);
                    }
                }
                mem.write32(cmdBuf, 0x000C_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0010 -> { // SetLcdForceBlack(flags)
                lcdForceBlack = (mem.read32(cmdBuf + 4) & 0xFF) != 0;
                mem.write32(cmdBuf, 0x0010_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0013 -> { // RegisterInterruptRelayQueue(flags, handleDesc, eventHandle)
                int evHandle = mem.read32(cmdBuf + 12);
                if (evHandle != 0) gspEventHandle = evHandle;
                int base = gspSharedAddr();
                mem.write32(base, 0);
                mem.write32(cmdBuf, 0x0013_0082);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0); // threadId
                mem.write32(cmdBuf + 12, 0);
                mem.write32(cmdBuf + 16, gspSharedHandle);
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
            case 0x000E, 0x0010 -> { // ReadPipe / ReadPipeIfPossible(channel, peer, size) -> static buffer at TLS+0x184
                int ch = mem.read32(cmdBuf + 4);
                int size = Math.max(0, Math.min(256, mem.read32(cmdBuf + 12)));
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
                int evHandle = mem.read32(cmdBuf + 16);
                if (evHandle != 0 && !dspEventHandles.contains(evHandle)) {
                    dspEventHandles.add(evHandle);
                    KernelHandle ev = handles.get(evHandle);
                    if (ev != null && dspAudio != null && dspAudio.isComponentLoaded()) {
                        ev.signaled = true;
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
            case 0x0010 -> { // SetSendingY(src, imageSize, transferUnit, transferGap)
                y2rSrcY = mem.read32(cmdBuf + 4);
                y2rSrcYUnit = mem.read32(cmdBuf + 12);
                y2rSrcYGap = mem.read32(cmdBuf + 16);
                mem.write32(cmdBuf, 0x0010_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0011 -> { // SetSendingU
                y2rSrcU = mem.read32(cmdBuf + 4);
                y2rSrcUUnit = mem.read32(cmdBuf + 12);
                y2rSrcUGap = mem.read32(cmdBuf + 16);
                mem.write32(cmdBuf, 0x0011_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0012 -> { // SetSendingV
                y2rSrcV = mem.read32(cmdBuf + 4);
                y2rSrcVUnit = mem.read32(cmdBuf + 12);
                y2rSrcVGap = mem.read32(cmdBuf + 16);
                mem.write32(cmdBuf, 0x0012_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0013 -> { // SetSendingYuv
                y2rSrcYuv = mem.read32(cmdBuf + 4);
                y2rSrcYuvUnit = mem.read32(cmdBuf + 12);
                y2rSrcYuvGap = mem.read32(cmdBuf + 16);
                mem.write32(cmdBuf, 0x0013_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            case 0x0018 -> { // SetReceiving(dst, imageSize, transferUnit, transferGap)
                y2rDst = mem.read32(cmdBuf + 4);
                y2rDstSize = mem.read32(cmdBuf + 8);
                y2rDstUnit = mem.read32(cmdBuf + 12);
                y2rDstGap = mem.read32(cmdBuf + 16);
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
                executeY2rConversion();
                KernelHandle ev = handles.get(y2rEndEventHandle);
                if (ev != null) ev.signaled = true;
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

    /** Clean-room 3DS Y2R hardware YUV->RGB converter (supports YUV420/422, linear &amp; 8×8 Morton tiled, transferUnit/gap). */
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
        int outH = (y2rRotation == 1 || y2rRotation == 3) ? w : h;
        int tilesPerRow = Math.max(1, outW >>> 3);
        int dstUnit = y2rDstUnit;
        int dstStep = dstUnit + y2rDstGap;
        boolean hasDstGap = dstUnit > 0 && y2rDstGap > 0;

        for (int py = 0; py < h; py++) {
            int cy = yuv420 ? (py >>> 1) : py;
            for (int px = 0; px < w; px++) {
                int yVal, uVal, vVal;
                if (batch422) {
                    int pairIdx = (py * w + (px & ~1)) * 2;
                    int yOff = y2rPlaneAddr(y2rSrcYuv, y2rSrcYuvUnit, y2rSrcYuvGap, pairIdx + ((px & 1) == 0 ? 0 : 2));
                    int uOff = y2rPlaneAddr(y2rSrcYuv, y2rSrcYuvUnit, y2rSrcYuvGap, pairIdx + 1);
                    int vOff = y2rPlaneAddr(y2rSrcYuv, y2rSrcYuvUnit, y2rSrcYuvGap, pairIdx + 3);
                    yVal = mem.read8(yOff);
                    uVal = mem.read8(uOff) - 128;
                    vVal = mem.read8(vOff) - 128;
                } else {
                    int shift = bit16 ? 1 : 0;
                    int yIdx = (py * w + px) << shift;
                    int cIdx = (cy * cw + (px >>> 1)) << shift;
                    yVal = mem.read8(y2rPlaneAddr(y2rSrcY, y2rSrcYUnit, y2rSrcYGap, yIdx));
                    uVal = mem.read8(y2rPlaneAddr(y2rSrcU, y2rSrcUUnit, y2rSrcUGap, cIdx)) - 128;
                    vVal = mem.read8(y2rPlaneAddr(y2rSrcV, y2rSrcVUnit, y2rSrcVGap, cIdx)) - 128;
                }
                int c = yVal - 16;
                int r = clampByte((298 * c + 409 * vVal + 128) >> 8);
                int g = clampByte((298 * c - 100 * uVal - 208 * vVal + 128) >> 8);
                int b = clampByte((298 * c + 516 * uVal + 128) >> 8);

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
                    int inTile = (ox & 1) | ((oy & 1) << 1)
                            | ((ox & 2) << 1) | ((oy & 2) << 2)
                            | ((ox & 4) << 2) | ((oy & 4) << 3);
                    pixIdx = (tileIdx << 6) + inTile;
                } else {
                    pixIdx = oy * outW + ox;
                }
                int linByte = pixIdx * bpp;
                int dstAddr = hasDstGap
                        ? (y2rDst + (linByte / dstUnit) * dstStep + (linByte % dstUnit))
                        : (y2rDst + linByte);
                switch (y2rOutputFmt) {
                    case 0 -> { // RGBA8 (PICA200 little-endian: byte0=A, byte1=B, byte2=G, byte3=R)
                        mem.write32(dstAddr, (r << 24) | (g << 16) | (b << 8) | alpha);
                    }
                    case 1 -> { // RGB8 (BGR8)
                        mem.write8(dstAddr, b);
                        mem.write8(dstAddr + 1, g);
                        mem.write8(dstAddr + 2, r);
                    }
                    case 2 -> { // RGB5A1
                        int p = ((r >>> 3) << 11) | ((g >>> 3) << 6) | ((b >>> 3) << 1) | (alpha >= 128 ? 1 : 0);
                        mem.write16(dstAddr, p);
                    }
                    default -> { // RGB565
                        int p = ((r >>> 3) << 11) | ((g >>> 2) << 5) | (b >>> 3);
                        mem.write16(dstAddr, p);
                    }
                }
            }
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
