// SPDX-License-Identifier: MIT
package org.emu.gamecube;

import org.emu.core.CodePageInvalidator;
import org.emu.core.StateCodec;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Clean-room Nintendo GameCube physical/virtual memory bus (MEM1 24 MiB, Locked L1 Cache 16 KiB,
 * Flipper MMIO CP/PE/VI/PI/MI/DSP/DI/SI/EXI/AI and GX write-gather pipe) per public YAGCD specs.
 */
public final class GameCubeMemory {
    public static final int MEM1_SIZE = 24 * 1024 * 1024; // 0x01800000
    public static final int MEM1_MASK = 0x01FF_FFFF;

    // PI interrupt bits (0xCC003000 PI_INTSR / 0xCC003004 PI_INTMR)
    public static final int PI_IRQ_ERR = 1 << 0;
    public static final int PI_IRQ_RSW = 1 << 1;
    public static final int PI_IRQ_DI  = 1 << 2;
    public static final int PI_IRQ_SI  = 1 << 3;
    public static final int PI_IRQ_EXI = 1 << 4;
    public static final int PI_IRQ_AI  = 1 << 5;
    public static final int PI_IRQ_DSP = 1 << 6;
    public static final int PI_IRQ_MI  = 1 << 7;
    public static final int PI_IRQ_VI  = 1 << 8;
    public static final int PI_IRQ_PE_TOKEN = 1 << 9;
    public static final int PI_IRQ_PE_FINISH = 1 << 10;
    public static final int PI_IRQ_CP  = 1 << 11;

    private static final VarHandle BE_SHORT = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle BE_INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);

    private final byte[] mem1 = new byte[MEM1_SIZE];
    private final byte[] lockedCache = new byte[16 * 1024];
    private final CodePageInvalidator codePages = new CodePageInvalidator(MEM1_SIZE);
    private static final int MEM1_PAGES = MEM1_SIZE >>> 12; // 6144 pages of 4 KiB
    private final long[] texTrackedPages = new long[MEM1_PAGES >>> 6]; // 768 B L1-resident bitset
    private final int[] texPageVersions = new int[MEM1_PAGES];
    private int texMemWriteGen;
    private long texCacheInvalidationsByCpuDma;
    private final GameCubeDsp dsp;
    private final GameCubeDvd dvd;
    private final GameCubeMemoryCard memCard;
    private final GameCubeMemoryCard memCardB;
    private FlipperGpu gpu;
    private GameCubeAudio audio;

    // PI registers
    private int piIntsr;
    private int piIntmr;
    private int piFifoBase;
    private int piFifoEnd;
    private int piFifoWp;

    // VI registers (Video Interface 0xCC002000)
    private final short[] viRegs = new short[64];
    private int viHalfLine;

    // EXI registers (3 channels × 5 registers at 0xCC006800, stride 0x14)
    private final int[] exiCsr = new int[3];
    private final int[] exiMar = new int[3];
    private final int[] exiLen = new int[3];
    private final int[] exiCr = new int[3];
    private final int[] exiData = new int[3];
    private final int[] exiPendingIrqSlices = new int[2];

    // EXI Channel 0 Device 1 (Macronix IPL Mask ROM + RTC + 64-byte SRAM)
    private final byte[] sram = new byte[64];
    private boolean iplCmdPending = true;
    private int iplCmd;
    private int iplCursor;
    private int rtcLatchedSecs;

    // SI (Serial Interface 0xCC006400..0xCC0064FF — 4 controller ports + Joybus buffer)
    private final GameCubeController[] controllers = {
            new GameCubeController(true),
            new GameCubeController(false),
            new GameCubeController(false),
            new GameCubeController(false)
    };
    private final int[] siOutBuf = new int[4];
    private final int[] siInBufH = new int[4];
    private final int[] siInBufL = new int[4];
    private int siPoll;
    private int siComCsr;
    private int siSr;
    private final byte[] siBuffer = new byte[128];

    // AI / PE / CP minimal registers
    private final short[] cpRegs = new short[32];
    private final short[] peRegs = new short[16];
    private int aiControl;
    private int aiVolume = 0xFFFF;
    private int aiSampleCounter;
    private int aiInterruptTiming;
    private int gxFifoWrites;
    private byte[] iplRom;
    private boolean hasDecHandler;

    // Diagnostic counters (low-frequency events only: zero hot-path overhead)
    private final long[] piIrqGenerated = new long[12];
    private final long[] piIrqServiced = new long[12];
    private long siPollCount;
    private long siGameReadInBufHCount;
    private long siGameReadInBufLCount;
    private long siJoybusPollCount;
    private long siBufferReadCount;
    private int lastGameReadSiInBufH;
    private int lastGameReadSiInBufL;
    private boolean hasGameReadSi;

    public GameCubeMemory(GameCubeDsp dsp, GameCubeDvd dvd, GameCubeMemoryCard memCard) {
        this(dsp, dvd, memCard, new GameCubeMemoryCard(1));
    }

    public GameCubeMemory(GameCubeDsp dsp, GameCubeDvd dvd,
                          GameCubeMemoryCard memCardA, GameCubeMemoryCard memCardB) {
        this.dsp = dsp;
        this.dvd = dvd;
        this.memCard = memCardA;
        this.memCardB = memCardB;
    }

    public void attachGpu(FlipperGpu gpu) {
        this.gpu = gpu;
    }

    public void attachAudio(GameCubeAudio audio) {
        this.audio = audio;
    }

    public GameCubeController controller(int portOneBased) {
        int idx = Math.max(0, Math.min(3, portOneBased - 1));
        return controllers[idx];
    }

    public void pollControllers() {
        // YAGCD §5.7.7 SI_SR: per-channel byte = [7:0] = {0, 0, RDST(0x20), WRST(0x10), NOREP(0x08), COLL(0x04), OVR(0x02), UND(0x01)}
        int sr = siSr & ~0x3030_3030;
        boolean anyReady = false;
        for (int i = 0; i < 4; i++) {
            if (controllers[i].isConnected()) {
                siInBufH[i] = controllers[i].pollWordHigh();
                siInBufL[i] = controllers[i].pollWordLow();
                sr |= (0x2000_0000 >>> (i * 8)); // RDSTi (bit 29 - i*8) = new response ready
                sr &= ~(0x0800_0000 >>> (i * 8)); // clear NOREP for connected port
                anyReady = true;
            } else {
                siInBufH[i] = 0;
                siInBufL[i] = 0;
            }
        }
        siSr = sr;
        siPollCount++;
        if (anyReady && (siPoll & 0xF0) != 0) {
            siComCsr |= 0x1000_0000; // RDSTINT (bit 28 per YAGCD §5.7.6)
            updateSiPiIrq();
        }
    }

    public void setIplRom(byte[] iplRom) {
        this.iplRom = iplRom;
    }

    public void reset() {
        Arrays.fill(mem1, (byte) 0);
        Arrays.fill(lockedCache, (byte) 0);
        codePages.invalidateAll();
        Arrays.fill(texTrackedPages, 0L);
        Arrays.fill(texPageVersions, 0);
        texMemWriteGen++;
        texCacheInvalidationsByCpuDma = 0L;
        piIntsr = 0;
        piIntmr = 0;
        piFifoBase = piFifoEnd = piFifoWp = 0;
        Arrays.fill(viRegs, (short) 0);
        viHalfLine = 0;
        Arrays.fill(exiCsr, 0);
        Arrays.fill(exiMar, 0);
        Arrays.fill(exiLen, 0);
        Arrays.fill(exiCr, 0);
        Arrays.fill(exiData, 0);
        Arrays.fill(exiPendingIrqSlices, 0);
        initDefaultSram();
        iplCmdPending = true;
        iplCmd = 0;
        iplCursor = 0;
        Arrays.fill(siOutBuf, 0);
        Arrays.fill(siInBufH, 0);
        Arrays.fill(siInBufL, 0);
        Arrays.fill(siBuffer, (byte) 0);
        siPoll = siComCsr = siSr = 0;
        for (GameCubeController c : controllers) c.reset();
        Arrays.fill(cpRegs, (short) 0);
        cpRegs[0] = 0x000C; // CP_SR: GP idle for reading + GP idle for commands
        Arrays.fill(peRegs, (short) 0);
        aiControl = 0;
        aiVolume = 0xFFFF;
        aiSampleCounter = 0;
        aiInterruptTiming = 0;
        gxFifoWrites = 0;
        hasDecHandler = false;
        Arrays.fill(piIrqGenerated, 0L);
        Arrays.fill(piIrqServiced, 0L);
        siPollCount = 0;
        siGameReadInBufHCount = 0;
        siGameReadInBufLCount = 0;
        siJoybusPollCount = 0;
        siBufferReadCount = 0;
        lastGameReadSiInBufH = 0;
        lastGameReadSiInBufL = 0;
        hasGameReadSi = false;
        dsp.reset();
        dvd.reset();
    }

    public void raisePiInterrupt(int mask) {
        int rising = mask & ~piIntsr;
        piIntsr |= mask;
        if (rising != 0) countRisingBits(rising);
    }

    public void setPiInterrupt(int mask, boolean active) {
        if (active) {
            int rising = mask & ~piIntsr;
            piIntsr |= mask;
            if (rising != 0) countRisingBits(rising);
        } else {
            piIntsr &= ~mask;
        }
    }

    private void countRisingBits(int bits) {
        int m = bits & 0xFFF;
        while (m != 0) {
            int bit = Integer.numberOfTrailingZeros(m);
            piIrqGenerated[bit]++;
            m &= m - 1;
        }
    }

    public void recordPiIrqServiced(int activeMask) {
        int m = activeMask & 0xFFF;
        while (m != 0) {
            int bit = Integer.numberOfTrailingZeros(m);
            piIrqServiced[bit]++;
            m &= m - 1;
        }
    }

    public long piIrqGenerated(int bit) { return bit >= 0 && bit < 12 ? piIrqGenerated[bit] : 0L; }
    public long piIrqServiced(int bit) { return bit >= 0 && bit < 12 ? piIrqServiced[bit] : 0L; }
    public int piIntmr() { return piIntmr; }
    public long siPollCount() { return siPollCount; }
    public long siGameReadInBufHCount() { return siGameReadInBufHCount; }
    public long siGameReadInBufLCount() { return siGameReadInBufLCount; }
    public long siJoybusPollCount() { return siJoybusPollCount; }
    public long siBufferReadCount() { return siBufferReadCount; }
    public long siTotalGameReadCount() { return siGameReadInBufHCount + siGameReadInBufLCount + siJoybusPollCount; }
    public boolean hasGameReadSi() { return hasGameReadSi; }
    public int lastGameReadSiInBufH() { return lastGameReadSiInBufH; }
    public int lastGameReadSiInBufL() { return lastGameReadSiInBufL; }
    public int siPollReg() { return siPoll; }
    public int siComCsrReg() { return siComCsr; }
    public int siSrReg() { return siSr; }

    public static String decodeSiButtons(int inBufH, int inBufL) {
        int b0 = (inBufH >>> 24) & 0xFF;
        int b1 = (inBufH >>> 16) & 0xFF;
        int sx = (inBufH >>> 8) & 0xFF;
        int sy = inBufH & 0xFF;
        int cx = (inBufL >>> 24) & 0xFF;
        int cy = (inBufL >>> 16) & 0xFF;
        int tl = (inBufL >>> 8) & 0xFF;
        int tr = inBufL & 0xFF;
        StringBuilder sb = new StringBuilder();
        if ((b0 & 0x10) != 0) sb.append("START ");
        if ((b0 & 0x01) != 0) sb.append("A ");
        if ((b0 & 0x02) != 0) sb.append("B ");
        if ((b0 & 0x04) != 0) sb.append("X ");
        if ((b0 & 0x08) != 0) sb.append("Y ");
        if ((b1 & 0x10) != 0) sb.append("Z ");
        if ((b1 & 0x40) != 0) sb.append("L ");
        if ((b1 & 0x20) != 0) sb.append("R ");
        if ((b1 & 0x08) != 0) sb.append("D-UP ");
        if ((b1 & 0x04) != 0) sb.append("D-DOWN ");
        if ((b1 & 0x01) != 0) sb.append("D-LEFT ");
        if ((b1 & 0x02) != 0) sb.append("D-RIGHT ");
        String btns = sb.length() == 0 ? "(nenhum)" : sb.toString().trim();
        return String.format(java.util.Locale.ROOT,
                "botões=[%s] Stick=(%d,%d) C=(%d,%d) L=%d R=%d [H=0x%08X L=0x%08X]",
                btns, sx, sy, cx, cy, tl, tr, inBufH, inBufL);
    }

    public static String describeAddress(int addr) {
        int hi = addr & 0xFFFF_0000;
        if (hi == 0xCC00_0000) {
            int sub = (addr >>> 12) & 0xF;
            int reg = addr & 0xFFF;
            return switch (sub) {
                case 0x0 -> String.format(java.util.Locale.ROOT, "CP+0x%03X", reg);
                case 0x1 -> switch (reg) {
                    case 0x0A -> "PE_SR";
                    case 0x0E -> "PE_TOKEN";
                    default -> String.format(java.util.Locale.ROOT, "PE+0x%03X", reg);
                };
                case 0x2 -> switch (reg) {
                    case 0x2C -> "VI_DISP_POS_Y";
                    case 0x2E -> "VI_DISP_POS_X";
                    case 0x30, 0x34, 0x38, 0x3C -> "VI_DI";
                    default -> String.format(java.util.Locale.ROOT, "VI+0x%03X", reg);
                };
                case 0x3 -> switch (reg) {
                    case 0x00 -> "PI_INTSR";
                    case 0x04 -> "PI_INTMR";
                    default -> String.format(java.util.Locale.ROOT, "PI+0x%03X", reg);
                };
                case 0x5 -> switch (reg) {
                    case 0x00, 0x02 -> "DSP_MAILBOX_OUT";
                    case 0x04, 0x06 -> "DSP_MAILBOX_IN";
                    case 0x0A -> "DSP_CSR";
                    default -> String.format(java.util.Locale.ROOT, "DSP+0x%03X", reg);
                };
                case 0x6 -> {
                    if (reg < 0x400) yield switch (reg) {
                        case 0x00 -> "DI_SR";
                        case 0x04 -> "DI_CVR";
                        case 0x1C -> "DI_CR";
                        default -> String.format(java.util.Locale.ROOT, "DI+0x%03X", reg);
                    };
                    if (reg < 0x800) {
                        int s = reg - 0x400;
                        yield switch (s) {
                            case 0x04 -> "SI_C0INBUFH";
                            case 0x08 -> "SI_C0INBUFL";
                            case 0x30 -> "SI_POLL";
                            case 0x34 -> "SI_COMCSR";
                            case 0x38 -> "SI_SR";
                            default -> String.format(java.util.Locale.ROOT, "SI+0x%03X", s);
                        };
                    }
                    if (reg < 0xC00) yield String.format(java.util.Locale.ROOT, "EXI+0x%03X", reg - 0x800);
                    yield String.format(java.util.Locale.ROOT, "AI+0x%03X", reg - 0xC00);
                }
                case 0x8 -> "GX_FIFO";
                default -> String.format(java.util.Locale.ROOT, "MMIO_0x%08X", addr);
            };
        }
        int top = addr & 0xFE00_0000;
        if (top == 0x8000_0000 || top == 0xC000_0000 || top == 0x0000_0000) return "MEM1";
        if ((addr & 0xFFFF_C000) == 0xE000_0000) return "LCACHE";
        return "BUS";
    }

    public boolean hasPendingExternalInterrupt() {
        return (piIntsr & piIntmr) != 0;
    }

    public int piIntsr() { return piIntsr; }
    public int gxFifoWrites() { return gxFifoWrites; }
    public boolean hasDecHandler() { return hasDecHandler; }

    private void refreshDecHandlerFlag() {
        hasDecHandler = ((int) BE_INT.get(mem1, 0x0900)) != 0;
    }

    /** Advances VI raster position (in half-lines, 1..525 NTSC / 1..625 PAL) and triggers VI_DI0..DI3. */
    public void advanceViLine(int halfLine, int totalHalfLines) {
        int prevLine = (this.viHalfLine & 0x3FF) + 1;
        this.viHalfLine = halfLine;
        int line = (halfLine & 0x3FF) + 1;
        viRegs[0x2C >> 1] = (short) line; // VI_DISP_POS_Y (half-line 1..totalHalfLines)
        viRegs[0x2E >> 1] = (short) 1;    // VI_DISP_POS_X
        // Check all 4 VI Display Interrupts (0x30, 0x34, 0x38, 0x3C)
        for (int i = 0; i < 4; i++) {
            int idx = (0x30 + i * 4) >> 1;
            int hi = viRegs[idx] & 0xFFFF;
            if ((hi & 0x1000) != 0) { // ENB
                int targetV = hi & 0x03FF;
                boolean crossed = (halfLine == 0 && (targetV <= 1 || (prevLine > 1 && targetV > prevLine)))
                        || (line >= targetV && prevLine < targetV);
                if (crossed) {
                    viRegs[idx] = (short) (hi | 0x8000);
                }
            }
        }
        updateViPiIrq();
    }

    private void updateViPiIrq() {
        boolean active = false;
        for (int i = 0; i < 4; i++) {
            int hi = viRegs[(0x30 + i * 4) >> 1] & 0xFFFF;
            if ((hi & 0x9000) == 0x9000) { // INT && ENB
                active = true;
                break;
            }
        }
        setPiInterrupt(PI_IRQ_VI, active);
    }

    /** Fires deferred Memory Card EXIINT completion interrupts after erase/program deselect. */
    public void tickExiSlice() {
        boolean changed = false;
        for (int ch = 0; ch < 2; ch++) {
            if (exiPendingIrqSlices[ch] > 0) {
                exiPendingIrqSlices[ch]--;
                if (exiPendingIrqSlices[ch] == 0) {
                    exiCsr[ch] |= 0x02; // EXIINT
                    changed = true;
                }
            }
        }
        if (changed) updateExiPiIrq();
    }

    private void updateExiPiIrq() {
        boolean active = false;
        for (int ch = 0; ch < 3; ch++) {
            int c = exiCsr[ch];
            if (((c & 0x0002) != 0 && (c & 0x0001) != 0)
                    || ((c & 0x0008) != 0 && (c & 0x0004) != 0)
                    || ((c & 0x0800) != 0 && (c & 0x0400) != 0)) {
                active = true;
                break;
            }
        }
        setPiInterrupt(PI_IRQ_EXI, active);
    }

    private void updateSiPiIrq() {
        boolean tc = (siComCsr & 0x8000_0000) != 0 && (siComCsr & 0x4000_0000) != 0;
        boolean rdst = (siComCsr & 0x1000_0000) != 0 && (siComCsr & 0x0800_0000) != 0;
        setPiInterrupt(PI_IRQ_SI, tc || rdst);
    }

    private void updatePePiIrq() {
        int sr = peRegs[0x0A >> 1] & 0xFFFF;
        setPiInterrupt(PI_IRQ_PE_TOKEN, (sr & 0x0004) != 0 && (sr & 0x0001) != 0);
        setPiInterrupt(PI_IRQ_PE_FINISH, (sr & 0x0008) != 0 && (sr & 0x0002) != 0);
    }

    /** Signals PE_FINISH (BP 0x45) in PE_SR (0xCC00100A) and updates PI_INTSR. */
    public void signalPeFinish() {
        peRegs[0x0A >> 1] = (short) ((peRegs[0x0A >> 1] & 0xFFFF) | 0x0008);
        updatePePiIrq();
    }

    /** Updates PE_TOKEN (0xCC00100E) from BP 0x47/0x48 and optionally signals PE_TOKEN IRQ. */
    public void setPeToken(int token, boolean raiseInterrupt) {
        peRegs[0x0E >> 1] = (short) (token & 0xFFFF);
        if (raiseInterrupt) {
            peRegs[0x0A >> 1] = (short) ((peRegs[0x0A >> 1] & 0xFFFF) | 0x0004);
            updatePePiIrq();
        }
    }

    private void advanceGatherPipe(int bytes) {
        gxFifoWrites += bytes;
        if (piFifoEnd > piFifoBase) {
            int wp = (piFifoWp & 0x01FF_FFFF) + bytes;
            int base = piFifoBase & 0x01FF_FFFF;
            int end = piFifoEnd & 0x01FF_FFFF;
            if (wp > end) wp = base + (wp - end - 1);
            piFifoWp = (piFifoWp & ~0x01FF_FFFF) | (wp & 0x01FF_FFFF);
            // Keep CP FIFO WP/RP synced (instant GP consumption -> RW_DIST = 0)
            cpRegs[0x28 >> 1] = (short) (wp & 0xFFE0);
            cpRegs[0x2A >> 1] = (short) ((wp >>> 16) & 0xFFFF);
            cpRegs[0x2C >> 1] = (short) (wp & 0xFFE0);
            cpRegs[0x2E >> 1] = (short) ((wp >>> 16) & 0xFFFF);
            cpRegs[0x32 >> 1] = 0;
            cpRegs[0x34 >> 1] = 0;
        }
    }

    /** Returns the physical MEM1 address of the External Framebuffer (XFB) configured in VI_TFBL. */
    public int xfbPhysicalAddress() {
        int hi = viRegs[0x1C >> 1] & 0xFFFF;
        int lo = viRegs[0x1E >> 1] & 0xFFFF;
        int raw = (hi << 16) | lo;
        int addr = (raw & 0x1000_0000) != 0 ? ((raw & 0x00FF_FFFF) << 5) : (raw & 0x01FF_FFE0);
        return addr > 0 && addr < MEM1_SIZE ? addr : 0;
    }

    public byte[] mem1Raw() { return mem1; }
    public CodePageInvalidator codePages() { return codePages; }

    /** Registers a physical MEM1 texture byte range so subsequent CPU or DMA writes bump its page version. */
    public void trackTextureRange(int physOff, int byteLen) {
        if (byteLen <= 0 || physOff < 0 || physOff >= MEM1_SIZE) return;
        int end = Math.min(MEM1_SIZE - 1, physOff + byteLen - 1);
        int p0 = physOff >>> 12;
        int p1 = end >>> 12;
        for (int p = p0; p <= p1; p++) {
            texTrackedPages[p >>> 6] |= (1L << p);
        }
    }

    /** Computes a fast O(pages) version fingerprint over all 4 KiB pages overlapping a MEM1 texture range. */
    public long textureRangeVersion(int physOff, int byteLen) {
        if (byteLen <= 0 || physOff < 0 || physOff >= MEM1_SIZE) return 0L;
        int end = Math.min(MEM1_SIZE - 1, physOff + byteLen - 1);
        int p0 = physOff >>> 12;
        int p1 = end >>> 12;
        long h = 0x9E37_79B9_7F4A_7C15L ^ ((long) p0 << 32) ^ p1;
        for (int p = p0; p <= p1; p++) {
            texTrackedPages[p >>> 6] |= (1L << p);
            h = (h ^ Integer.toUnsignedLong(texPageVersions[p])) * 0xBF58_476D_1CE4_E5B9L;
        }
        return h == 0L ? 1L : h;
    }

    public int texMemWriteGen() { return texMemWriteGen; }
    public long texCacheInvalidationsByCpuDma() { return texCacheInvalidationsByCpuDma; }

    private void onMem1WritePage(int physOff) {
        int p = physOff >>> 12;
        if ((texTrackedPages[p >>> 6] & (1L << p)) != 0L) {
            texPageVersions[p]++;
            texMemWriteGen++;
            texCacheInvalidationsByCpuDma++;
        }
    }

    private void onMem1WriteRange(int physOff, int byteLen) {
        if (byteLen <= 0 || physOff < 0 || physOff >= MEM1_SIZE) return;
        int end = Math.min(MEM1_SIZE - 1, physOff + byteLen - 1);
        int p0 = physOff >>> 12;
        int p1 = end >>> 12;
        boolean hit = false;
        for (int p = p0; p <= p1; p++) {
            if ((texTrackedPages[p >>> 6] & (1L << p)) != 0L) {
                texPageVersions[p]++;
                hit = true;
            }
        }
        if (hit) {
            texMemWriteGen++;
            texCacheInvalidationsByCpuDma++;
        }
    }

    void saveState(StateCodec.Writer w) {
        w.writeSparseBytes(mem1);
        w.writeSparseBytes(lockedCache);
        w.writeInt(piIntsr); w.writeInt(piIntmr);
        w.writeInt(piFifoBase); w.writeInt(piFifoEnd); w.writeInt(piFifoWp);
        w.writeShorts(viRegs);
        w.writeInt(viHalfLine);
        w.writeInts(exiCsr); w.writeInts(exiMar); w.writeInts(exiLen); w.writeInts(exiCr); w.writeInts(exiData);
        w.writeInts(siOutBuf); w.writeInts(siInBufH); w.writeInts(siInBufL);
        w.writeInt(siPoll); w.writeInt(siComCsr); w.writeInt(siSr);
        w.writeInt(gxFifoWrites);
    }

    void loadState(StateCodec.Reader rd) {
        rd.readSparseBytes(mem1);
        rd.readSparseBytes(lockedCache);
        codePages.invalidateAll();
        Arrays.fill(texTrackedPages, 0L);
        Arrays.fill(texPageVersions, 0);
        texMemWriteGen++;
        piIntsr = rd.readInt(); piIntmr = rd.readInt();
        piFifoBase = rd.readInt(); piFifoEnd = rd.readInt(); piFifoWp = rd.readInt();
        rd.readShorts(viRegs);
        viHalfLine = rd.readInt();
        rd.readInts(exiCsr); rd.readInts(exiMar); rd.readInts(exiLen); rd.readInts(exiCr); rd.readInts(exiData);
        rd.readInts(siOutBuf); rd.readInts(siInBufH); rd.readInts(siInBufL);
        siPoll = rd.readInt(); siComCsr = rd.readInt(); siSr = rd.readInt();
        gxFifoWrites = rd.readInt();
        refreshDecHandlerFlag();
    }

    // ---- Bulk helpers ----

    public void writeBytes(int address, byte[] src, int srcOff, int length) {
        int phys = toMem1Offset(address);
        if (phys >= 0 && phys < MEM1_SIZE) {
            int count = Math.min(length, MEM1_SIZE - phys);
            System.arraycopy(src, srcOff, mem1, phys, count);
            if (phys <= 0x0903 && phys + count > 0x0900) refreshDecHandlerFlag();
            if (count >= 4096) {
                codePages.onOverlayWriteRange(mem1, phys, count);
            } else {
                codePages.onWriteRange(phys, count);
            }
            onMem1WriteRange(phys, count);
            return;
        }
        for (int i = 0; i < length; i++) write8(address + i, src[srcOff + i]);
    }

    byte[] rawMem1() { return mem1; }

    int toMem1Phys(int addr) { return toMem1Offset(addr); }

    void notifyBulkMem1Write(int physOff, int byteLen) {
        if (physOff <= 0x0903 && physOff + byteLen > 0x0900) {
            refreshDecHandlerFlag();
        }
        codePages.onWriteRange(physOff, byteLen);
        onMem1WriteRange(physOff, byteLen);
    }

    public void zeroRange(int address, int length) {
        int phys = toMem1Offset(address);
        if (phys >= 0 && phys < MEM1_SIZE) {
            int count = Math.min(length, MEM1_SIZE - phys);
            Arrays.fill(mem1, phys, phys + count, (byte) 0);
            if (phys <= 0x0903 && phys + count > 0x0900) refreshDecHandlerFlag();
            codePages.onWriteRange(phys, count);
            onMem1WriteRange(phys, count);
            return;
        }
        if ((address & 0xFFFF_C000) == 0xE000_0000) {
            int off = address & 0x3FFF;
            int count = Math.min(length, lockedCache.length - off);
            if (count > 0) {
                Arrays.fill(lockedCache, off, off + count, (byte) 0);
            }
            return;
        }
        for (int i = 0; i < length; i++) write8(address + i, 0);
    }

    // ---- Big-endian CPU bus accessors (with inlineable fastmem MEM1 paths for GekkoJit) ----

    public int fastRead8(int addr) {
        int off = addr ^ 0x8000_0000;
        if (Integer.compareUnsigned(off, MEM1_SIZE) < 0) {
            return mem1[off] & 0xFF;
        }
        return read8Slow(addr);
    }

    public int fastRead16(int addr) {
        int off = addr ^ 0x8000_0000;
        if (Integer.compareUnsigned(off, MEM1_SIZE - 1) < 0) {
            return (short) BE_SHORT.get(mem1, off) & 0xFFFF;
        }
        return read16Slow(addr);
    }

    public int fastRead32(int addr) {
        int off = addr ^ 0x8000_0000;
        if (Integer.compareUnsigned(off, MEM1_SIZE - 3) < 0) {
            return (int) BE_INT.get(mem1, off);
        }
        return read32Slow(addr);
    }

    public void fastWrite8(int addr, int value) {
        int off = addr ^ 0x8000_0000;
        if (Integer.compareUnsigned(off, MEM1_SIZE) < 0) {
            mem1[off] = (byte) value;
            if ((off & ~3) == 0x0900) refreshDecHandlerFlag();
            codePages.onWriteFast(off);
            onMem1WritePage(off);
            return;
        }
        write8Slow(addr, value);
    }

    public void fastWrite16(int addr, int value) {
        int off = addr ^ 0x8000_0000;
        if (Integer.compareUnsigned(off, MEM1_SIZE - 1) < 0) {
            BE_SHORT.set(mem1, off, (short) value);
            if (Integer.compareUnsigned(off - 0x08FF, 5) < 0) refreshDecHandlerFlag();
            codePages.onWriteFast(off);
            onMem1WritePage(off);
            if (((off + 1) ^ off) >= 4096) onMem1WritePage(off + 1);
            return;
        }
        write16Slow(addr, value);
    }

    public void fastWrite32(int addr, int value) {
        int off = addr ^ 0x8000_0000;
        if (Integer.compareUnsigned(off, MEM1_SIZE - 3) < 0) {
            BE_INT.set(mem1, off, value);
            if (Integer.compareUnsigned(off - 0x08FD, 7) < 0) refreshDecHandlerFlag();
            codePages.onWriteFast(off);
            onMem1WritePage(off);
            if (((off + 3) ^ off) >= 4096) onMem1WritePage(off + 3);
            return;
        }
        write32Slow(addr, value);
    }

    public int read8(int addr) {
        return fastRead8(addr);
    }

    private int read8Slow(int addr) {
        int phys = toMem1Offset(addr);
        if (phys >= 0) return phys < MEM1_SIZE ? (mem1[phys] & 0xFF) : 0;
        if ((addr & 0xFFFF_C000) == 0xE000_0000) return lockedCache[addr & 0x3FFF] & 0xFF;
        if ((addr & 0xFFFF_0000) == 0xCC00_0000) {
            int w = readMmio32(addr & ~3);
            return (w >>> (24 - (addr & 3) * 8)) & 0xFF;
        }
        return 0;
    }

    public int read16(int addr) {
        return fastRead16(addr);
    }

    private int read16Slow(int addr) {
        int phys = toMem1Offset(addr);
        if (phys >= 0) {
            if (phys + 1 < MEM1_SIZE) return (short) BE_SHORT.get(mem1, phys) & 0xFFFF;
            return 0;
        }
        if ((addr & 0xFFFF_C000) == 0xE000_0000) {
            return (short) BE_SHORT.get(lockedCache, addr & 0x3FFE) & 0xFFFF;
        }
        if ((addr & 0xFFFF_0000) == 0xCC00_0000) return readMmio16(addr);
        return 0;
    }

    public int read32(int addr) {
        return fastRead32(addr);
    }

    private int read32Slow(int addr) {
        int phys = toMem1Offset(addr);
        if (phys >= 0) {
            if (phys + 3 < MEM1_SIZE) return (int) BE_INT.get(mem1, phys);
            return 0;
        }
        if ((addr & 0xFFFF_C000) == 0xE000_0000) {
            return (int) BE_INT.get(lockedCache, addr & 0x3FFC);
        }
        if ((addr & 0xFFFF_0000) == 0xCC00_0000) return readMmio32(addr);
        return 0;
    }

    public long read64(int addr) {
        long hi = Integer.toUnsignedLong(read32(addr));
        long lo = Integer.toUnsignedLong(read32(addr + 4));
        return (hi << 32) | lo;
    }

    public void write8(int addr, int value) {
        fastWrite8(addr, value);
    }

    private void write8Slow(int addr, int value) {
        int phys = toMem1Offset(addr);
        if (phys >= 0) {
            if (phys < MEM1_SIZE) {
                mem1[phys] = (byte) value;
                if ((phys & ~3) == 0x0900) refreshDecHandlerFlag();
                codePages.onWriteFast(phys);
                onMem1WritePage(phys);
            }
            return;
        }
        if ((addr & 0xFFFF_C000) == 0xE000_0000) {
            lockedCache[addr & 0x3FFF] = (byte) value;
            return;
        }
        if ((addr & 0xFFFF_FF00) == 0xCC00_8000) {
            advanceGatherPipe(1);
            if (gpu != null) gpu.pushFifo8(value);
            return;
        }
        if ((addr & 0xFFFF_0000) == 0xCC00_0000) {
            writeMmio32(addr & ~3, (value & 0xFF) << (24 - (addr & 3) * 8));
        }
    }

    public void write16(int addr, int value) {
        fastWrite16(addr, value);
    }

    private void write16Slow(int addr, int value) {
        int phys = toMem1Offset(addr);
        if (phys >= 0) {
            if (phys + 1 < MEM1_SIZE) {
                BE_SHORT.set(mem1, phys, (short) value);
                if (phys <= 0x0903 && phys + 1 >= 0x0900) refreshDecHandlerFlag();
                codePages.onWriteFast(phys);
                onMem1WritePage(phys);
                if (((phys + 1) ^ phys) >= 4096) onMem1WritePage(phys + 1);
            }
            return;
        }
        if ((addr & 0xFFFF_C000) == 0xE000_0000) {
            BE_SHORT.set(lockedCache, addr & 0x3FFE, (short) value);
            return;
        }
        if ((addr & 0xFFFF_FF00) == 0xCC00_8000) {
            advanceGatherPipe(2);
            if (gpu != null) gpu.pushFifo16(value);
            return;
        }
        if ((addr & 0xFFFF_0000) == 0xCC00_0000) writeMmio16(addr, value);
    }

    public void write32(int addr, int value) {
        fastWrite32(addr, value);
    }

    private void write32Slow(int addr, int value) {
        int phys = toMem1Offset(addr);
        if (phys >= 0) {
            if (phys + 3 < MEM1_SIZE) {
                BE_INT.set(mem1, phys, value);
                if (phys <= 0x0903 && phys + 3 >= 0x0900) refreshDecHandlerFlag();
                codePages.onWriteFast(phys);
                onMem1WritePage(phys);
                if (((phys + 3) ^ phys) >= 4096) onMem1WritePage(phys + 3);
            }
            return;
        }
        if ((addr & 0xFFFF_C000) == 0xE000_0000) {
            BE_INT.set(lockedCache, addr & 0x3FFC, value);
            return;
        }
        if ((addr & 0xFFFF_FF00) == 0xCC00_8000) {
            advanceGatherPipe(4);
            if (gpu != null) gpu.pushFifo32(value);
            return;
        }
        if ((addr & 0xFFFF_0000) == 0xCC00_0000) writeMmio32(addr, value);
    }

    public void write64(int addr, long value) {
        write32(addr, (int) (value >>> 32));
        write32(addr + 4, (int) value);
    }

    private static int toMem1Offset(int addr) {
        int top = addr & 0xFE00_0000;
        if (top == 0x8000_0000 || top == 0xC000_0000 || top == 0x0000_0000) {
            int off = addr & MEM1_MASK;
            return off < MEM1_SIZE ? off : -1;
        }
        return -1;
    }

    // ---- MMIO dispatch (0xCC000000..0xCC00FFFF) ----

    private int readMmio16(int addr) {
        int sub = (addr >>> 12) & 0xF;
        int reg = addr & 0xFFF;
        return switch (sub) {
            case 0x0 -> cpRegs[(reg >> 1) & 31] & 0xFFFF;  // CP (Command Processor)
            case 0x1 -> peRegs[(reg >> 1) & 15] & 0xFFFF;  // PE (Pixel Engine)
            case 0x2 -> viRegs[(reg >> 1) & 63] & 0xFFFF;  // VI
            case 0x5 -> dsp.read16(reg);                   // DSP / ARAM
            default -> {
                int w = readMmio32(addr & ~3);
                yield (addr & 2) == 0 ? (w >>> 16) : (w & 0xFFFF);
            }
        };
    }

    private void writeMmio16(int addr, int value) {
        int sub = (addr >>> 12) & 0xF;
        int reg = addr & 0xFFF;
        switch (sub) {
            case 0x0 -> { // CP
                int idx = (reg >> 1) & 31;
                if (idx == 0) {
                    cpRegs[0] = (short) ((cpRegs[0] & ~(value & 0x0003)) | 0x000C);
                } else {
                    cpRegs[idx] = (short) value;
                }
            }
            case 0x1 -> { // PE
                int idx = (reg >> 1) & 15;
                if (idx == (0x0A >> 1)) {
                    // PE_SR: bits 2 & 3 ack TOKEN/FINISH; bits 0 & 1 enable masks
                    int cur = peRegs[idx] & 0xFFFF;
                    int next = (cur & ~(value & 0x000C) & ~0x0003) | (value & 0x0003);
                    peRegs[idx] = (short) next;
                    updatePePiIrq();
                } else {
                    peRegs[idx] = (short) value;
                }
            }
            case 0x2 -> { // VI
                int idx = (reg >> 1) & 63;
                viRegs[idx] = (short) value;
                if (idx >= (0x30 >> 1) && idx <= (0x3E >> 1)) {
                    updateViPiIrq();
                }
            }
            case 0x5 -> dsp.write16(reg, value, this);
            default -> {
                int aligned = addr & ~3;
                int cur = readMmio32(aligned);
                int updated = (addr & 2) == 0
                        ? ((value & 0xFFFF) << 16) | (cur & 0xFFFF)
                        : (cur & 0xFFFF_0000) | (value & 0xFFFF);
                writeMmio32(aligned, updated);
            }
        }
    }

    private int readMmio32(int addr) {
        int sub = (addr >>> 12) & 0xF;
        int reg = addr & 0xFFF;
        return switch (sub) {
            case 0x2 -> ((viRegs[(reg >> 1) & 63] & 0xFFFF) << 16) | (viRegs[((reg >> 1) + 1) & 63] & 0xFFFF);
            case 0x3 -> switch (reg) { // PI
                case 0x00 -> piIntsr;
                case 0x04 -> piIntmr;
                case 0x0C -> piFifoBase;
                case 0x10 -> piFifoEnd;
                case 0x14 -> piFifoWp;
                case 0x2C -> 0x2465_00B1; // Flipper HW revision
                default -> 0;
            };
            case 0x5 -> (dsp.read16(reg) << 16) | dsp.read16(reg + 2);
            case 0x6 -> {
                if (reg < 0x400) yield dvd.read32(reg);             // DI 0xCC006000
                if (reg < 0x800) yield readSi(reg - 0x400);         // SI 0xCC006400
                if (reg < 0xC00) yield readExi(reg - 0x800);        // EXI 0xCC006800
                yield switch (reg - 0xC00) {                        // AI 0xCC006C00
                    case 0x00 -> audio != null ? audio.aiControl() : aiControl;
                    case 0x04 -> audio != null ? audio.aiVolume() : aiVolume;
                    case 0x08 -> audio != null ? audio.aiSampleCounter() : aiSampleCounter;
                    case 0x0C -> audio != null ? audio.aiInterruptTiming() : aiInterruptTiming;
                    default -> 0;
                };
            }
            default -> 0;
        };
    }

    private void writeMmio32(int addr, int value) {
        int sub = (addr >>> 12) & 0xF;
        int reg = addr & 0xFFF;
        switch (sub) {
            case 0x2 -> {
                writeMmio16(addr, value >>> 16);
                writeMmio16(addr + 2, value & 0xFFFF);
            }
            case 0x3 -> { // PI
                switch (reg) {
                    case 0x00 -> piIntsr &= ~value;
                    case 0x04 -> piIntmr = value;
                    case 0x0C -> piFifoBase = value;
                    case 0x10 -> piFifoEnd = value;
                    case 0x14 -> piFifoWp = value;
                    default -> { }
                }
            }
            case 0x5 -> {
                dsp.write16(reg, value >>> 16, this);
                dsp.write16(reg + 2, value & 0xFFFF, this);
            }
            case 0x6 -> {
                if (reg < 0x400) dvd.write32(reg, value, this);
                else if (reg < 0x800) writeSi(reg - 0x400, value);
                else if (reg < 0xC00) writeExi(reg - 0x800, value);
                else {
                    switch (reg - 0xC00) {
                        case 0x00 -> { aiControl = value; if (audio != null) audio.writeAiControl(value); }
                        case 0x04 -> { aiVolume = value; if (audio != null) audio.writeAiVolume(value); }
                        case 0x08 -> { aiSampleCounter = 0; if (audio != null) audio.resetSampleCounter(); }
                        case 0x0C -> { aiInterruptTiming = value; if (audio != null) audio.writeAiInterruptTiming(value); }
                        default -> { }
                    }
                }
            }
            default -> { }
        }
    }

    // ---- SI (Serial Interface: 4 GameCube Controller Ports + Joybus) ----

    private int readSi(int off) {
        if (off < 0x30) {
            int ch = off / 12;
            int sub = off % 12;
            return switch (sub) {
                case 0 -> siOutBuf[ch];
                case 4 -> {
                    if (ch == 0) {
                        siGameReadInBufHCount++;
                        lastGameReadSiInBufH = siInBufH[0];
                        hasGameReadSi = true;
                    }
                    yield siInBufH[ch];
                }
                case 8 -> {
                    if (ch == 0) {
                        siGameReadInBufLCount++;
                        lastGameReadSiInBufL = siInBufL[0];
                        hasGameReadSi = true;
                    }
                    siSr &= ~(0x2000_0000 >>> (ch * 8)); // Clear RDSTi (bit 29 - ch*8) on INBUFL read
                    if ((siSr & 0x2020_2020) == 0 && (siComCsr & 0x1000_0000) != 0) {
                        siComCsr &= ~0x1000_0000; // Clear RDSTINT once all ready statuses are read
                        updateSiPiIrq();
                    }
                    yield siInBufL[ch];
                }
                default -> 0;
            };
        }
        if (off == 0x30) return siPoll;
        if (off == 0x34) return siComCsr;
        if (off == 0x38) return siSr;
        if (off >= 0x80 && off + 4 <= 0x100) {
            siBufferReadCount++;
            return (int) BE_INT.get(siBuffer, off - 0x80);
        }
        return 0;
    }

    private void writeSi(int off, int value) {
        if (off < 0x30) {
            int ch = off / 12;
            int sub = off % 12;
            if (sub == 0) {
                siOutBuf[ch] = value;
                if ((value >>> 16) == 0x40) {
                    controllers[ch].setRumble((value & 1) != 0);
                }
            }
            return;
        }
        if (off == 0x30) {
            siPoll = value;
            pollControllers();
        } else if (off == 0x34) {
            // YAGCD §5.7.6 SICOMCSR: bit 31 TCINT (W1C), bit 30 TCINTMSK, bit 29 COMERR (RO),
            // bit 28 RDSTINT (W1C), bit 27 RDSTINTMSK, bits 22..16 OUTLNGTH, bits 14..8 INLNGTH, bits 2..1 CH, bit 0 TSTART
            if ((value & 0x8000_0000) != 0) siComCsr &= ~0x8000_0000;
            if ((value & 0x1000_0000) != 0) siComCsr &= ~0x1000_0000;
            siComCsr = (siComCsr & 0xB000_0000) | (value & 0x4FFF_FFFE);
            if ((value & 1) != 0) {
                executeJoybusTransfer((value >>> 1) & 3);
                siComCsr |= 0x8000_0000; // TCINT
            }
            updateSiPiIrq();
        } else if (off == 0x38) {
            // Bits 0x0F0F_0F0F are write-1-to-clear error flags (NOREP/COLL/OVR/UND)
            siSr &= ~(value & 0x0F0F_0F0F);
            if ((value & 0x8000_0000) != 0) pollControllers();
        } else if (off >= 0x80 && off + 4 <= 0x100) {
            BE_INT.set(siBuffer, off - 0x80, value);
        }
    }

    private void executeJoybusTransfer(int channel) {
        GameCubeController c = controllers[channel & 3];
        if (!c.isConnected()) {
            siComCsr |= (1 << 29); // COMERR (no response)
            siSr |= (0x0800_0000 >>> ((channel & 3) * 8)); // NOREP
            return;
        }
        siComCsr &= ~(1 << 29);
        siSr &= ~(0x0800_0000 >>> ((channel & 3) * 8));
        int cmd = siBuffer[0] & 0xFF;
        switch (cmd) {
            case 0x00, 0xFF -> { // Get ID / Reset -> standard GameCube controller 0x09000000
                BE_INT.set(siBuffer, 0, GameCubeController.STANDARD_CONTROLLER_ID);
            }
            case 0x40 -> { // Poll controller (and optional rumble bit in byte 2)
                c.setRumble((siBuffer[2] & 1) != 0);
                int hi = c.pollWordHigh();
                int lo = c.pollWordLow();
                if ((channel & 3) == 0) {
                    siJoybusPollCount++;
                    lastGameReadSiInBufH = hi;
                    lastGameReadSiInBufL = lo;
                    hasGameReadSi = true;
                }
                BE_INT.set(siBuffer, 0, hi);
                BE_INT.set(siBuffer, 4, lo);
            }
            case 0x41, 0x42 -> { // Get Origins / Recalibrate (neutral 128,128,128,128,0,0)
                BE_INT.set(siBuffer, 0, 0x0080_8080);
                BE_INT.set(siBuffer, 4, 0x8080_0000);
                BE_INT.set(siBuffer, 8, 0x0000_0000);
            }
            default -> { }
        }
    }

    // ---- EXI (External Interface: Slot A on ch0 dev0, IPL/RTC/SRAM on ch0 dev1, Slot B on ch1 dev0) ----

    private int readExi(int off) {
        int ch = off / 0x14;
        int reg = off % 0x14;
        if (ch < 0 || ch >= 3) return 0;
        return switch (reg) {
            case 0x00 -> {
                int extBit = 0;
                if (ch == 0 && memCard != null && memCard.isInserted()) extBit = 0x1000;
                else if (ch == 1 && memCardB != null && memCardB.isInserted()) extBit = 0x1000;
                yield exiCsr[ch] | extBit; // Bit 12 = Memory Card inserted in Slot A / Slot B
            }
            case 0x04 -> exiMar[ch];
            case 0x08 -> exiLen[ch];
            case 0x0C -> exiCr[ch];
            case 0x10 -> exiData[ch];
            default -> 0;
        };
    }

    private void writeExi(int off, int value) {
        int ch = off / 0x14;
        int reg = off % 0x14;
        if (ch < 0 || ch >= 3) return;
        switch (reg) {
            case 0x00 -> {
                int prevCs = (exiCsr[ch] >>> 7) & 7;
                // Clear interrupt flags bits 1, 3, 11 when written as 1
                exiCsr[ch] = (exiCsr[ch] & ~(value & 0x080A) & ~0x07F5) | (value & 0x07F5);
                int newCs = (exiCsr[ch] >>> 7) & 7;
                if (prevCs != 0 && newCs == 0) {
                    if (ch == 0) {
                        if (memCard != null && memCard.deselect()) {
                            exiPendingIrqSlices[0] = 1; // Defer EXIINT by 1 slice so CARD SDK registers EXI callback first
                        }
                        iplCmdPending = true;
                        iplCursor = 0;
                    } else if (ch == 1) {
                        if (memCardB != null && memCardB.deselect()) {
                            exiPendingIrqSlices[1] = 1;
                        }
                    }
                }
                updateExiPiIrq();
            }
            case 0x04 -> exiMar[ch] = value & 0x03FF_FFE0;
            case 0x08 -> exiLen[ch] = value & 0x03FF_FFE0;
            case 0x0C -> {
                exiCr[ch] = value & 0x3F;
                if ((value & 1) != 0) { // TSTART
                    boolean dma = (value & 2) != 0;
                    int rw = (value >>> 2) & 3;
                    int tlen = ((value >>> 4) & 3) + 1;
                    int cs = (exiCsr[ch] >>> 7) & 7;
                    if (ch == 0 && cs == 1 && memCard != null && memCard.isInserted()) { // Slot A Memory Card
                        if (dma) {
                            memCard.transferDma(this, 0x8000_0000 | exiMar[0], exiLen[0], rw == 1);
                            if (gpu != null) gpu.recordExiCardTrace("SLOT_A_DMA", rw, exiLen[0], exiMar[0]);
                            exiLen[0] = 0;
                        } else {
                            int inW = exiData[0];
                            exiData[0] = memCard.transferImm(inW, tlen, rw);
                            if (gpu != null) gpu.recordExiCardTrace("SLOT_A_IMM", rw, tlen, rw == 0 ? exiData[0] : inW);
                        }
                    } else if (ch == 1 && cs == 1 && memCardB != null && memCardB.isInserted()) { // Slot B Memory Card
                        if (dma) {
                            memCardB.transferDma(this, 0x8000_0000 | exiMar[1], exiLen[1], rw == 1);
                            exiLen[1] = 0;
                        } else {
                            exiData[1] = memCardB.transferImm(exiData[1], tlen, rw);
                        }
                    } else if (ch == 0 && cs == 2) { // EXI Channel 0 Device 1: IPL Mask ROM / RTC / SRAM
                        transferIplDevice(dma, rw, tlen);
                    }
                    exiCr[ch] &= ~1;
                    exiCsr[ch] |= 0x08; // TCINT
                    updateExiPiIrq();
                }
            }
            case 0x10 -> exiData[ch] = value;
            default -> { }
        }
    }

    /** Clean-room EXI Channel 0 Device 1 handler (IPL Mask ROM 2 MiB, RTC and 64-byte SRAM per YAGCD §10.2). */
    private void transferIplDevice(boolean dma, int rw, int tlen) {
        if (!dma && rw == 1 && iplCmdPending) {
            iplCmdPending = false;
            iplCmd = exiData[0];
            iplCursor = 0;
            rtcLatchedSecs = (int) ((System.currentTimeMillis() / 1000L) - 946_684_800L);
            return;
        }
        int maskedCmd = iplCmd & 0x7FFF_FFFF;
        int baseAddr = (iplCmd >>> 6) & 0x00FF_FFFF;
        boolean isRtc = maskedCmd == 0x2000_0000;
        boolean isSram = maskedCmd >= 0x2000_0100 && maskedCmd < 0x2000_1100;
        int sramBase = isSram ? (((maskedCmd - 0x2000_0100) >>> 6) & 0x3F) : 0;
        if (dma) {
            int memAddr = 0x8000_0000 | exiMar[0];
            int len = exiLen[0];
            if (rw == 0) { // Device -> MEM1
                for (int i = 0; i < len; i++) {
                    write8(memAddr + i, readIplDeviceByte(baseAddr, isRtc, isSram, sramBase, iplCursor++));
                }
            } else if (rw == 1 && isSram) { // MEM1 -> SRAM
                for (int i = 0; i < len; i++) {
                    int idx = (sramBase + iplCursor++) & 0x3F;
                    sram[idx] = (byte) read8(memAddr + i);
                }
            }
            exiLen[0] = 0;
        } else {
            if (rw == 0) { // IMM Read (1..4 bytes, big-endian aligned to MSB of exiData[0])
                int word = 0;
                for (int i = 0; i < tlen; i++) {
                    int b = readIplDeviceByte(baseAddr, isRtc, isSram, sramBase, iplCursor++) & 0xFF;
                    word |= b << (24 - i * 8);
                }
                exiData[0] = word;
            } else if (rw == 1 && isSram) { // IMM Write to SRAM
                int word = exiData[0];
                for (int i = 0; i < tlen; i++) {
                    int idx = (sramBase + iplCursor++) & 0x3F;
                    sram[idx] = (byte) ((word >>> (24 - i * 8)) & 0xFF);
                }
            }
        }
    }

    private int readIplDeviceByte(int baseAddr, boolean isRtc, boolean isSram, int sramBase, int offset) {
        if (isRtc) {
            return (rtcLatchedSecs >>> (24 - (offset & 3) * 8)) & 0xFF;
        }
        if (isSram) {
            return sram[(sramBase + offset) & 0x3F] & 0xFF;
        }
        if (iplRom != null) {
            int idx = baseAddr + offset;
            if (idx >= 0 && idx < iplRom.length) {
                return iplRom[idx] & 0xFF;
            }
        }
        return 0;
    }

    private void initDefaultSram() {
        Arrays.fill(sram, (byte) 0);
        // Flags at byte 0x10: bit 2 = stereo audio, language at 0x12 = 0 (English)
        sram[0x10] = 0x04;
        sram[0x11] = 0x00;
        sram[0x12] = 0x00;
        int sum = 0;
        int inv = 0;
        for (int i = 4; i < 20; i += 2) {
            int w = ((sram[i] & 0xFF) << 8) | (sram[i + 1] & 0xFF);
            sum = (sum + w) & 0xFFFF;
            inv = (inv + (w ^ 0xFFFF)) & 0xFFFF;
        }
        sram[0] = (byte) (sum >>> 8);
        sram[1] = (byte) sum;
        sram[2] = (byte) (inv >>> 8);
        sram[3] = (byte) inv;
        // OSSramEx (bytes 0x14..0x3F): Slot A & Slot B Memory Card flashIDs (0x14/0x20)
        // and their ~sum checksums at sramEx+0x26/0x27 = sram[0x3A]/sram[0x3B] per YAGCD §10.2
        if (memCard != null) {
            byte[] fidA = memCard.flashId();
            System.arraycopy(fidA, 0, sram, 0x14, Math.min(12, fidA.length));
            sram[0x3A] = memCard.flashIdChecksum();
        } else {
            sram[0x3A] = (byte) 0xFF;
        }
        if (memCardB != null) {
            byte[] fidB = memCardB.flashId();
            System.arraycopy(fidB, 0, sram, 0x20, Math.min(12, fidB.length));
            sram[0x3B] = memCardB.flashIdChecksum();
        } else {
            sram[0x3B] = (byte) 0xFF;
        }
    }
}
