package org.example.touemu.n3ds;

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
        boolean signaled;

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
    private final Map<Integer, KernelHandle> handles = new HashMap<>();
    private final List<Arm11Cpu> workerThreads = new ArrayList<>();
    private final List<String> debugLog = new ArrayList<>();
    private int nextHandle = 0x100;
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
    private boolean saveFormatted;
    private int saveFormatTotalSize = 0x0010_0000;
    private int saveFormatDirs = 1;
    private int saveFormatFiles = 1;
    private int saveFormatDuplicate = 1;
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

    public void reset() {
        handles.clear();
        workerThreads.clear();
        dspEventHandles.clear();
        debugLog.clear();
        croLoader.reset();
        nextHandle = 0x100;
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
        saveFormatted = false;
        extDataCreated = false;

        KernelHandle hidMem = createHandle(HandleKind.SHARED_MEM, "hid:shared");
        hidMem.intValue = N3dsMemory.HID_SHARED_MEM;
        hidSharedHandle = hidMem.id;
        String[] hidEventNames = { "hid:pad0", "hid:pad1", "hid:accel", "hid:gyro", "hid:debug" };
        for (int i = 0; i < hidEventHandles.length; i++) {
            KernelHandle hev = createHandle(HandleKind.EVENT, hidEventNames[i]);
            hev.signaled = true;
            hidEventHandles[i] = hev.id;
        }

        KernelHandle gspMem = createHandle(HandleKind.SHARED_MEM, "gsp:shared");
        gspMem.intValue = N3dsMemory.GSP_SHARED_MEM;
        gspSharedHandle = gspMem.id;

        KernelHandle gspEv = createHandle(HandleKind.EVENT, "gsp:event");
        gspEv.signaled = true;
        gspEventHandle = gspEv.id;

        KernelHandle fontMem = createHandle(HandleKind.SHARED_MEM, "apt:font");
        fontMem.intValue = SHARED_FONT_ADDR;
        sharedFontHandle = fontMem.id;
        initMinimalSharedFont(SHARED_FONT_ADDR);
    }

    /** Loads user-supplied 3DS shared_font.bin into SHARED_FONT_ADDR when available. */
    public void loadSharedFont(byte[] fontBytes) {
        if (fontBytes == null || fontBytes.length < 0x100) return;
        int len = Math.min(fontBytes.length, 4 * 1024 * 1024);
        mem.mapRange(SHARED_FONT_ADDR, (len + 0xFFF) & ~0xFFF);
        // Check if file already has the 0x80 shared-font header or starts with raw CFNT
        if (fontBytes[0] == 'C' && fontBytes[1] == 'F' && fontBytes[2] == 'N' && fontBytes[3] == 'T') {
            mem.write32(SHARED_FONT_ADDR + 0x00, 0x0000_0002);
            mem.write32(SHARED_FONT_ADDR + 0x04, 0x0000_0001);
            mem.write32(SHARED_FONT_ADDR + 0x08, len);
            mem.writeBytes(SHARED_FONT_ADDR + 0x80, fontBytes, 0, len);
        } else {
            mem.writeBytes(SHARED_FONT_ADDR, fontBytes, 0, len);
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
                int activeIdx = mem.read32(info) & 1;
                int fbA = mem.read32(info + 4);
                int fbB = mem.read32(info + 8);
                int stride = mem.read32(info + 12);
                int fmt = mem.read32(info + 16) & 7;
                int chosen = activeIdx == 0 ? fbA : (fbB != 0 ? fbB : fbA);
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
        switch (svcNumber) {
            case 0x01 -> svcControlMemory(cpu);
            case 0x02 -> svcQueryMemory(cpu);
            case 0x03 -> cpu.setHalted(true); // ExitProcess
            case 0x08 -> { // CreateThread(prio=r0, entry=r1, arg=r2, stackTop=r3, procId=r4)
                int entry = cpu.reg(1);
                int arg = cpu.reg(2);
                int stackTop = cpu.reg(3);
                KernelHandle th = createHandle(HandleKind.THREAD, "thread");
                if (entry != 0 && workerThreads.size() < 24) {
                    int idx = workerThreads.size();
                    int tlsAddr = N3dsMemory.TLS_BASE + (idx + 2) * N3dsMemory.TLS_STRIDE;
                    mem.mapRange(tlsAddr, N3dsMemory.PAGE_SIZE);
                    Arm11Cpu worker = new Arm11Cpu(idx + 2, mem, this);
                    worker.reset(entry, stackTop != 0 ? stackTop : (N3dsMemory.STACK_TOP - 0x8000 * (idx + 2)),
                            tlsAddr, false);
                    worker.setReg(0, arg);
                    th.intValue = idx + 2;
                    workerThreads.add(worker);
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
            case 0x0F -> { cpu.setReg(0, RESULT_SUCCESS); cpu.setReg(1, 1); }    // GetThreadId
            case 0x13 -> { // CreateMutex
                KernelHandle m = createHandle(HandleKind.MUTEX, "mutex");
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, m.id);
            }
            case 0x14, 0x16 -> cpu.setReg(0, RESULT_SUCCESS); // ReleaseMutex / ReleaseSemaphore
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
            case 0x15 -> { // CreateSemaphore
                KernelHandle s = createHandle(HandleKind.SEMAPHORE, "sem");
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, s.id);
            }
            case 0x17 -> { // CreateEvent(resetType=r1)
                KernelHandle e = createHandle(HandleKind.EVENT, "event");
                e.signaled = false;
                cpu.setReg(0, RESULT_SUCCESS);
                cpu.setReg(1, e.id);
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
                        initMinimalSharedFont(addr);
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
                if (h != null && h.kind == HandleKind.EVENT && !h.signaled) {
                    boolean infinite = cpu.reg(3) < 0;
                    if (infinite) {
                        // Cooperative wait: re-run this SVC next slice until the event is signaled
                        cpu.setReg(15, cpu.reg(15) - 4);
                    } else {
                        cpu.setReg(0, 0x0940_1BFE); // RESULT_TIMEOUT
                    }
                    cpu.setSleeping(true);
                } else {
                    cpu.setReg(0, RESULT_SUCCESS);
                    cpu.setSleeping(true);
                }
            }
            case 0x25 -> { // WaitSynchronizationN(timeoutLo=r0, handlesPtr=r1, count=r2, waitAll=r3, timeoutHi=r4)
                int handlesPtr = cpu.reg(1);
                int count = Math.max(0, Math.min(32, cpu.reg(2)));
                int signaledIdx = -1;
                boolean hasOnlyUnsignaledEvents = count > 0;
                for (int i = 0; i < count; i++) {
                    int hid = mem.read32(handlesPtr + i * 4);
                    KernelHandle h = handles.get(hid);
                    if (h != null && h.signaled) {
                        signaledIdx = i;
                        if ("apt:resume".equals(h.name)) {
                            h.signaled = false; // One-shot initial resume wake
                        }
                        break;
                    }
                    if (h == null || h.kind != HandleKind.EVENT) {
                        hasOnlyUnsignaledEvents = false;
                    }
                }
                if (signaledIdx >= 0) {
                    cpu.setReg(0, RESULT_SUCCESS);
                    cpu.setReg(1, signaledIdx);
                } else if (hasOnlyUnsignaledEvents) {
                    if (cpu.reg(4) < 0) {
                        cpu.setReg(15, cpu.reg(15) - 4);
                    } else {
                        cpu.setReg(0, 0x0940_1BFE); // RESULT_TIMEOUT
                        cpu.setReg(1, -1);
                    }
                } else {
                    cpu.setReg(0, RESULT_SUCCESS);
                    cpu.setReg(1, 0);
                }
                cpu.setSleeping(true);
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
            case 0x2D -> svcConnectToPort(cpu);
            case 0x32 -> svcSendSyncRequest(cpu);
            case 0x35 -> { cpu.setReg(0, RESULT_SUCCESS); cpu.setReg(1, 0x10); } // GetProcessId
            case 0x3D -> svcOutputDebugString(cpu);
            default -> cpu.setReg(0, RESULT_SUCCESS);
        }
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
        cpu.setReg(0, RESULT_SUCCESS);
        cpu.setReg(1, addr & ~N3dsMemory.PAGE_MASK);
        cpu.setReg(2, N3dsMemory.PAGE_SIZE);
        cpu.setReg(3, 3); // RW
        cpu.setReg(4, mem.isMapped(addr) ? 1 : 0);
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
            mem.write32(cmdBuf + 4, RESULT_NOT_FOUND);
            cpu.setReg(0, RESULT_SUCCESS);
            return;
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
                default -> {
                    mem.write32(cmdBuf, (cmdId << 16) | 0x40);
                    mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                }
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
            default -> {
                mem.write32(cmdBuf, (cmdId << 16) | 0x40);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
        }
    }

    private void handleGspIpc(int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0005 -> { // SetBufferSwap(screenId, fbInfo...)
                int screenId = mem.read32(cmdBuf + 4);
                int activeIdx = mem.read32(cmdBuf + 8) & 1;
                int fbA = mem.read32(cmdBuf + 12);
                int fbB = mem.read32(cmdBuf + 16);
                int stride = mem.read32(cmdBuf + 20);
                int fmt = mem.read32(cmdBuf + 24) & 7;
                int chosen = activeIdx == 0 ? fbA : (fbB != 0 ? fbB : fbA);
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
                mem.write32(cmdBuf, 0x0005_0040);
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
            default -> { // AcquireRight (0x16), ReleaseRight (0x17), etc.
                mem.write32(cmdBuf, (cmdId << 16) | 0x40);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
        }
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
            default -> {
                mem.write32(cmdBuf, (cmdId << 16) | 0x40);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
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
            default -> {
                mem.write32(cmdBuf, (cmdId << 16) | 0x40);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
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
            default -> {
                mem.write32(cmdBuf, (cmdId << 16) | 0x40);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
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
            default -> {
                mem.write32(cmdBuf, (cmdId << 16) | 0x40);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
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
            default -> {
                mem.write32(cmdBuf, (cmdId << 16) | 0x40);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
        }
    }

    private void handleFsFileIpc(KernelHandle file, int cmdBuf, int cmdId) {
        switch (cmdId) {
            case 0x0802 -> { // Read(offsetLo, offsetHi, size, ..., dstPtr)
                long offset = Integer.toUnsignedLong(mem.read32(cmdBuf + 4))
                        | (Integer.toUnsignedLong(mem.read32(cmdBuf + 8)) << 32);
                int size = Math.max(0, Math.min(16 * 1024 * 1024, mem.read32(cmdBuf + 12)));
                int dstPtr = mem.read32(cmdBuf + 20);
                int avail;
                if (file.streamedRomFs) {
                    avail = 0;
                    int remaining = size;
                    long curOff = offset;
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
                    avail = offset >= src.length ? 0 : (int) Math.min(size, src.length - offset);
                    if (avail > 0 && dstPtr != 0) {
                        mem.writeBytes(dstPtr, src, (int) offset, avail);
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
                int written = fs.writeFile(file.intValue, file.filePath, offset, buf);
                if (written > 0) file.fileData = fs.readFile(file.intValue, file.filePath);
                mem.write32(cmdBuf, 0x0803_0080);
                mem.write32(cmdBuf + 4, written >= 0 ? RESULT_SUCCESS : RESULT_NOT_FOUND);
                mem.write32(cmdBuf + 8, Math.max(0, written));
            }
            case 0x0804 -> { // GetSize
                long len = file.streamedRomFs ? fs.romFsTotalSize()
                        : (file.fileData == null ? 0 : file.fileData.length);
                mem.write32(cmdBuf, 0x0804_00C0);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, (int) len);
                mem.write32(cmdBuf + 12, (int) (len >>> 32));
            }
            case 0x0808 -> { // Close
                handles.remove(file.id);
                mem.write32(cmdBuf, 0x0808_0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
            default -> {
                mem.write32(cmdBuf, (cmdId << 16) | 0x40);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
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
            default -> {
                mem.write32(cmdBuf, (cmdId << 16) | 0x40);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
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
            case 0x0005 -> { // GetSystemModel -> 0 (Old 3DS)
                mem.write32(cmdBuf, 0x0005_0080);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
                mem.write32(cmdBuf + 8, 0);
            }
            default -> {
                mem.write32(cmdBuf, (cmdId << 16) | 0x40);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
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
            default -> { // LoadCRR (0x0002), UnloadCRR (0x0003), LinkCRO (0x0006), etc.
                mem.write32(cmdBuf, (cmdId << 16) | 0x0040);
                mem.write32(cmdBuf + 4, RESULT_SUCCESS);
            }
        }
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
