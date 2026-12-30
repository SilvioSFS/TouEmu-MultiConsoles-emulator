// SPDX-License-Identifier: MIT
package org.emu.gamecube;

import org.emu.core.DeveloperDiagnostics;
import org.emu.core.FastHash;
import java.util.Arrays;

/**
 * Clean-room Nintendo GameCube Flipper GPU software renderer (GX FIFO, CP/XF/BP registers,
 * 16-stage TEV combiner, Flipper tiled textures, 640×528 EFB with 24-bit Z-buffer and
 * EFB→XFB YUY2 copy) implemented strictly from public YAGCD specifications.
 */
public final class FlipperGpu {
    public static final int EFB_WIDTH = 640;
    public static final int EFB_HEIGHT = 528;

    private final GameCubeMemory mem;

    // 640×528 Embedded Framebuffer (ARGB8888 color + 24-bit depth)
    private final int[] efbColor = new int[EFB_WIDTH * EFB_HEIGHT];
    private final int[] efbDepth = new int[EFB_WIDTH * EFB_HEIGHT];

    // GX FIFO byte queue (reused with zero allocations per frame)
    private byte[] fifo = new byte[256 * 1024];
    private int fifoRead;
    private int fifoWrite;

    // CP (Command Processor) state: VCD, VAT, array base & stride
    private int vcdLo;
    private int vcdHi;
    private final int[] vatA = new int[8];
    private final int[] vatB = new int[8];
    private final int[] vatC = new int[8];
    private final int[] arrayBase = new int[16];
    private final int[] arrayStride = new int[16];

    // XF (Transform Unit) state: matrix RAM (256 floats), normal matrices (0x0400..0x04FF),
    // dual-tex post-transform matrices (0x0500..0x05FF), light RAM (0x0600..0x067F), and control regs (0x1000..0x105F)
    private final float[] xfMatMem = new float[256];
    private final float[] xfNormalMatMem = new float[256];
    private final float[] xfDualTexMatMem = new float[256];
    private final int[] xfLightMem = new int[128];
    private final int[] xfRegs = new int[96];

    // BP (Blitting Processor) 24-bit registers (0x00..0xFF) + BP_MASK (0xFE) + 512 KiB TMEM TLUT
    private final int[] bpRegs = new int[256];
    private int bpMask = 0x00FF_FFFF;
    private final byte[] tmemTlut = new byte[512 * 1024];
    private final boolean[] suSizeWritten = new boolean[8];
    private boolean cmode0Written;
    private final int[] kselPairWriteMask = new int[4];
    private int texInvalidationGen;
    private int tlutGen;
    // TEV color registers PREV(0), C0(1), C1(2), C2(3) (clamped ARGB + exact signed 11-bit RGBA) and KONST K0..K3
    private final int[] tevRegArgb = new int[4];
    private final int[] tevRegSigned = new int[16]; // [reg*4 + {0=R,1=G,2=B,3=A}] in [-1024, +1023]
    private final int[] tevKonstArgb = new int[4];

    // Scratch vertex assembly buffers
    private static final int MAX_VERTS = 4096;
    private final float[] vx = new float[MAX_VERTS];
    private final float[] vy = new float[MAX_VERTS];
    private final float[] vz = new float[MAX_VERTS];
    private final int[] vcol = new int[MAX_VERTS];
    private final int[] vcol1 = new int[MAX_VERTS];
    private final float[] vu = new float[MAX_VERTS];
    private final float[] vv = new float[MAX_VERTS];

    private int drawCallCount;
    private int trianglesDrawn;
    private int efbCopies;
    private boolean timingEnabled;
    private long renderNanos;
    private FlipperGlBackend glBackend;
    private boolean glEfbDirty;
    private DeveloperDiagnostics.Collector diagnostics;
    private int[] diagTexPreview = new int[256 * 256];

    public void attachDiagnostics(DeveloperDiagnostics.Collector diagnostics) {
        this.diagnostics = diagnostics;
    }

    public void recordExiCardTrace(String op, int rw, int len, int word) {
        DeveloperDiagnostics.Collector diag = diagnostics;
        if (diag != null && diag.isEnabled()) {
            diag.recordCall("GC-EXI", op, String.format("rw=%d len=%d val=0x%08X", rw, len, word), false);
        }
    }

    public static String flipperTexFormatName(int fmt) {
        return switch (fmt & 0xF) {
            case 0x0 -> "I4";
            case 0x1 -> "I8";
            case 0x2 -> "IA4";
            case 0x3 -> "IA8";
            case 0x4 -> "RGB565";
            case 0x5 -> "RGB5A3";
            case 0x6 -> "RGBA8";
            case 0x8 -> "CI4";
            case 0x9 -> "CI8";
            case 0xA -> "CI14X2";
            case 0xE -> "CMPR";
            default -> String.format("UNK(0x%X)", fmt & 0xF);
        };
    }

    private static String tlutFormatName(int fmt) {
        return switch (fmt & 3) {
            case 0 -> "IA8";
            case 1 -> "RGB565";
            case 2 -> "RGB5A3";
            default -> "UNK(" + (fmt & 3) + ")";
        };
    }

    private static boolean isHandledBpReg(int reg) {
        // Implemented & harmless BP registers per YAGCD:
        // GENMODE(0x00), MSAA/copy-filter taps(0x01-0x04, harmless), IND_IMASK(0x0F),
        // SCISSOR(0x20-0x21), SU_LPSIZE(0x22), IREF(0x27), TREF(0x28-0x2F), SU_SSIZE/TSIZE(0x30-0x3F),
        // PE_ZMODE(0x40), PE_CMODE0/1(0x41-0x42), PE_CONTROL/FIELD_MASK(0x43-0x44), PE_DONE/TOKEN(0x45,0x47-0x48),
        // COPY(0x49-0x52), COPY_FILTER_0/1(0x53-0x54, harmless), SCISSOR_OFF(0x59), TLUT/INVAL(0x64-0x66),
        // TX0..7(0x80-0xBB), TEV color/alpha(0xC0-0xDF), TEV regs/KONST(0xE0-0xE7),
        // FOG_RANGE_ADJ/FOG(0xE8-0xF2), ALPHACOMP(0xF3), KSEL(0xF6-0xFD), MASK(0xFE)
        return (reg >= 0x00 && reg <= 0x04) || reg == 0x0F || (reg >= 0x20 && reg <= 0x22)
                || (reg >= 0x27 && reg <= 0x3F)
                || (reg >= 0x40 && reg <= 0x54)
                || reg == 0x59
                || (reg >= 0x64 && reg <= 0x66)
                || (reg >= 0x80 && reg <= 0xBB)
                || (reg >= 0xC0 && reg <= 0xF3)
                || (reg >= 0xF6 && reg <= 0xFE);
    }

    public static int texMode0Reg(int map)  { return (map < 4 ? 0x80 : 0xA0) + (map & 3); }
    public static int texMode1Reg(int map)  { return (map < 4 ? 0x84 : 0xA4) + (map & 3); }
    public static int texImage0Reg(int map) { return (map < 4 ? 0x88 : 0xA8) + (map & 3); }
    public static int texImage3Reg(int map) { return (map < 4 ? 0x94 : 0xB4) + (map & 3); }
    public static int texTlutReg(int map)   { return (map < 4 ? 0x98 : 0xB8) + (map & 3); }

    public FlipperGpu(GameCubeMemory mem) {
        this.mem = mem;
        reset();
    }

    public void attachGlBackend(FlipperGlBackend backend) {
        if (this.glBackend != null && this.glBackend != backend) {
            try { this.glBackend.close(); } catch (Throwable ignored) { }
        }
        this.glBackend = backend;
        this.glEfbDirty = false;
        if (backend != null) {
            backend.reset();
        }
    }

    public FlipperGlBackend glBackend() { return glBackend; }
    public boolean isGlActive() { return glBackend != null; }

    public boolean presentGpuXfb(int xfbPhys, int[] dstArgb, int dstW, int dstH) {
        return glBackend != null && glBackend.presentXfbArgb(xfbPhys, dstArgb, dstW, dstH);
    }

    public void reset() {
        Arrays.fill(efbColor, 0xFF000000);
        Arrays.fill(efbDepth, 0x00FF_FFFF);
        fifoRead = fifoWrite = 0;
        vcdLo = vcdHi = 0;
        Arrays.fill(vatA, 0);
        Arrays.fill(vatB, 0);
        Arrays.fill(vatC, 0);
        Arrays.fill(arrayBase, 0);
        Arrays.fill(arrayStride, 0);
        Arrays.fill(xfMatMem, 0.0f);
        // Identity 4×3 modelview at matrix slot 0 and slot 60 (GX_IDENTITY = 0x3C -> index 240)
        xfMatMem[0] = 1.0f;
        xfMatMem[5] = 1.0f;
        xfMatMem[10] = 1.0f;
        xfMatMem[240] = 1.0f;
        xfMatMem[245] = 1.0f;
        xfMatMem[250] = 1.0f;
        Arrays.fill(xfNormalMatMem, 0.0f);
        Arrays.fill(xfDualTexMatMem, 0.0f);
        Arrays.fill(xfLightMem, 0);
        Arrays.fill(xfRegs, 0);
        // Default MATIDX_REG_A/B: pos=0, tex0..7 = GX_IDENTITY (60)
        xfRegs[0x18] = (60 << 6) | (60 << 12) | (60 << 18) | (60 << 24);
        xfRegs[0x19] = 60 | (60 << 6) | (60 << 12) | (60 << 18);
        // Default XF color/alpha channels: vertex color source (matSrc = 1), white material/ambient
        xfRegs[0x0A] = 0xFFFF_FFFF; // AMBIENT0
        xfRegs[0x0B] = 0xFFFF_FFFF; // AMBIENT1
        xfRegs[0x0C] = 0xFFFF_FFFF; // MATERIAL0
        xfRegs[0x0D] = 0xFFFF_FFFF; // MATERIAL1
        xfRegs[0x0E] = 0x0000_0001; // COLOR0CNTRL: matSrc = vertex, lighting off
        xfRegs[0x0F] = 0x0000_0001; // COLOR1CNTRL
        xfRegs[0x10] = 0x0000_0001; // ALPHA0CNTRL: matSrc = vertex, lighting off
        xfRegs[0x11] = 0x0000_0001; // ALPHA1CNTRL
        // Default viewport 640×480
        setXfFloat(0x1A, 320.0f);  // scaleX
        setXfFloat(0x1B, -240.0f); // scaleY
        setXfFloat(0x1C, 16777215.0f); // scaleZ
        setXfFloat(0x1D, 320.0f);  // offsetX
        setXfFloat(0x1E, 240.0f);  // offsetY
        setXfFloat(0x1F, 16777215.0f); // offsetZ
        // Default orthographic identity projection
        setXfFloat(0x20, 1.0f);
        setXfFloat(0x21, 0.0f);
        setXfFloat(0x22, 1.0f);
        setXfFloat(0x23, 0.0f);
        setXfFloat(0x24, 1.0f);
        setXfFloat(0x25, 0.0f);
        xfRegs[0x26] = 1; // 1 = orthographic, 0 = perspective
        Arrays.fill(bpRegs, 0);
        bpRegs[0x41] = 0x0000_0018; // PE_CMODE0: COLOR_UPDATE=1, ALPHA_UPDATE=1
        bpRegs[0x43] = 0x0000_0040; // PE_CONTROL: ZCOMPLOC=1 (early Z default)
        bpRegs[0xF3] = (7 << 16) | (7 << 19); // ALPHACOMPARE: ALWAYS AND ALWAYS
        // Initialize all 4 TEV swap tables (BP 0xF6..0xFD) to identity RGBA (R=0,G=1,B=2,A=3)
        for (int t = 0; t < 4; t++) {
            bpRegs[0xF6 + t * 2] = 0x04;     // R=0, G=1
            bpRegs[0xF6 + t * 2 + 1] = 0x0E; // B=2, A=3
        }
        bpMask = 0x00FF_FFFF;
        Arrays.fill(tmemTlut, (byte) 0);
        Arrays.fill(suSizeWritten, false);
        cmode0Written = false;
        Arrays.fill(kselPairWriteMask, 0);
        texInvalidationGen = 0;
        tlutGen = 0;
        Arrays.fill(tevRegArgb, 0xFFFF_FFFF);
        Arrays.fill(tevRegSigned, 255);
        Arrays.fill(tevKonstArgb, 0xFFFF_FFFF);
        drawCallCount = 0;
        trianglesDrawn = 0;
        efbCopies = 0;
        efbToTexCopies = 0;
        efbCopyNanos = 0L;
        glEfbDirty = false;
        if (glBackend != null) {
            glBackend.reset();
        }
    }

    private int efbToTexCopies;
    private long efbCopyNanos;
    private long v2RenderNanos;

    public int drawCallCount() { return drawCallCount; }
    public int trianglesDrawn() { return trianglesDrawn; }
    public int efbCopies() { return efbCopies; }
    public int efbToTexCopies() { return efbToTexCopies; }
    public void setTimingEnabled(boolean enabled) {
        this.timingEnabled = enabled;
        this.renderNanos = 0;
        this.v2RenderNanos = 0;
        this.efbCopyNanos = 0;
    }
    public long takeRenderNanos() {
        long nanos = renderNanos;
        renderNanos = 0;
        return nanos;
    }
    public long takeV2RenderNanos() {
        long nanos = v2RenderNanos;
        v2RenderNanos = 0;
        return nanos;
    }
    public long takeEfbCopyNanos() {
        long nanos = efbCopyNanos;
        efbCopyNanos = 0;
        return nanos;
    }

    /** Captures the current internal EFB (640x480 ARGB8888) from GPU or software buffer for diagnostics. */
    public int[] captureInternalEfbArgb() {
        int[] out = new int[EFB_WIDTH * EFB_HEIGHT];
        if (glBackend != null) {
            glBackend.readEfbArgb(out, EFB_WIDTH, EFB_HEIGHT);
        } else {
            System.arraycopy(efbColor, 0, out, 0, out.length);
        }
        return out;
    }
    public int fifoPendingBytes() { return fifoWrite - fifoRead; }
    public int fifoPeekCmd() { return fifoRead < fifoWrite ? (fifo[fifoRead] & 0xFF) : -1; }
    public int vcdLo() { return vcdLo; }
    public int vcdHi() { return vcdHi; }
    public int efbPixel(int x, int y) {
        if (x < 0 || x >= EFB_WIDTH || y < 0 || y >= EFB_HEIGHT) return 0;
        return efbColor[y * EFB_WIDTH + x];
    }

    // ---- GX Write-Gather Pipe (0xCC008000) ----

    public void pushFifo8(int value) {
        ensureFifoCapacity(1);
        fifo[fifoWrite++] = (byte) value;
        processFifo();
    }

    public void pushFifo16(int value) {
        ensureFifoCapacity(2);
        fifo[fifoWrite++] = (byte) (value >>> 8);
        fifo[fifoWrite++] = (byte) value;
        processFifo();
    }

    public void pushFifo32(int value) {
        ensureFifoCapacity(4);
        fifo[fifoWrite++] = (byte) (value >>> 24);
        fifo[fifoWrite++] = (byte) (value >>> 16);
        fifo[fifoWrite++] = (byte) (value >>> 8);
        fifo[fifoWrite++] = (byte) value;
        processFifo();
    }

    private void ensureFifoCapacity(int needed) {
        if (fifoWrite + needed <= fifo.length) return;
        int avail = fifoWrite - fifoRead;
        if (fifoRead > 0) {
            System.arraycopy(fifo, fifoRead, fifo, 0, avail);
            fifoRead = 0;
            fifoWrite = avail;
        }
        if (fifoWrite + needed > fifo.length) {
            fifo = Arrays.copyOf(fifo, Math.max(fifo.length * 2, fifoWrite + needed));
        }
    }

    private void processFifo() {
        long t0 = timingEnabled ? System.nanoTime() : 0L;
        fifoRead = parseCommandBuffer(fifo, fifoRead, fifoWrite, 0);
        if (fifoRead == fifoWrite) {
            fifoRead = fifoWrite = 0;
        }
        if (timingEnabled) {
            long dt = System.nanoTime() - t0;
            renderNanos += dt;
            v2RenderNanos += dt;
        }
    }

    /** Parses GX FIFO / Display List commands cleanly without desynchronizing on 0x20..0x48 opcodes. */
    private int parseCommandBuffer(byte[] buf, int pos, int end, int depth) {
        while (pos < end) {
            int avail = end - pos;
            int cmd = buf[pos] & 0xFF;
            if (cmd == 0x00 || cmd == 0x48) { // GX_NOP / GX_INVAL_VERTEX_CACHE
                pos++;
            } else if (cmd == 0x08) { // GX_LOAD_CP_REG (1 + 1 + 4 = 6 bytes)
                if (avail < 6) break;
                int reg = buf[pos + 1] & 0xFF;
                int val = readBe32(buf, pos + 2);
                pos += 6;
                writeCpReg(reg, val);
            } else if (cmd == 0x10) { // GX_LOAD_XF_REG (1 + 2 + 2 + count*4)
                if (avail < 5) break;
                int count = (readBe16(buf, pos + 1) & 0xFFFF) + 1;
                int addr = readBe16(buf, pos + 3) & 0xFFFF;
                int total = 5 + count * 4;
                if (avail < total) break;
                int p = pos + 5;
                for (int i = 0; i < count; i++, p += 4) {
                    writeXfReg(addr + i, readBe32(buf, p));
                }
                pos += total;
            } else if (cmd == 0x20 || cmd == 0x28 || cmd == 0x30 || cmd == 0x38) { // GX_LOAD_INDX_A/B/C/D (5 bytes)
                if (avail < 5) break;
                int arrayIdx = 12 + ((cmd - 0x20) >>> 3);
                int idx = readBe16(buf, pos + 1) & 0xFFFF;
                int lenAddr = readBe16(buf, pos + 3) & 0xFFFF;
                int count = ((lenAddr >>> 12) & 0xF) + 1;
                int xfAddr = lenAddr & 0x0FFF;
                pos += 5;
                int base = arrayBase[arrayIdx] & 0x01FF_FFFF;
                int stride = arrayStride[arrayIdx] & 0xFF;
                if (base > 0 && stride > 0) {
                    int src = base + idx * stride;
                    for (int i = 0; i < count; i++) {
                        writeXfReg(xfAddr + i, mem.read32(0x8000_0000 | (src + i * 4)));
                    }
                }
            } else if (cmd == 0x40) { // GX_CALL_DISPLAY_LIST (1 + 4 addr + 4 size = 9 bytes)
                if (avail < 9) break;
                int dlAddr = readBe32(buf, pos + 1) & 0x01FF_FFFF;
                int dlSize = readBe32(buf, pos + 5);
                pos += 9;
                if (depth < 4 && dlSize > 0 && dlAddr + dlSize <= GameCubeMemory.MEM1_SIZE) {
                    parseCommandBuffer(mem.mem1Raw(), dlAddr, dlAddr + dlSize, depth + 1);
                }
            } else if (cmd == 0x61) { // GX_LOAD_BP_REG (1 + 4 = 5 bytes)
                if (avail < 5) break;
                int word = readBe32(buf, pos + 1);
                pos += 5;
                writeBpReg((word >>> 24) & 0xFF, word & 0x00FF_FFFF);
            } else if ((cmd & 0xC0) == 0x80) { // GX_DRAW_PRIMITIVES (0x80..0xBF)
                if (avail < 3) break;
                int vat = cmd & 7;
                int primType = cmd & 0xF8;
                int vtxCount = readBe16(buf, pos + 1) & 0xFFFF;
                int vtxBytes = vertexStreamStride(vat);
                int total = 3 + vtxCount * vtxBytes;
                if (avail < total) break;
                int start = pos + 3;
                pos += total;
                if (vtxCount > 0 && vtxBytes > 0) {
                    drawPrimitives(buf, primType, vat, vtxCount, start, vtxBytes);
                }
            } else {
                // Unknown GX opcode: consume 1 byte safely.
                DeveloperDiagnostics.Collector diag = diagnostics;
                if (diag != null && diag.isEnabled()) {
                    diag.recordUnsupported("GC-GX", String.format("0x%02X", cmd),
                            String.format("avail=%d depth=%d", avail, depth));
                }
                pos++;
            }
        }
        return pos;
    }

    private static int readBe16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static int readBe32(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    // ---- CP / XF / BP register handlers ----

    private void writeCpReg(int reg, int val) {
        if (reg == 0x30) xfRegs[0x18] = val;      // MATIDX_REG_A (mirrors XF 0x1018)
        else if (reg == 0x40) xfRegs[0x19] = val; // MATIDX_REG_B (mirrors XF 0x1019)
        else if (reg == 0x50) vcdLo = val;
        else if (reg == 0x60) vcdHi = val;
        else if (reg >= 0x70 && reg <= 0x77) vatA[reg - 0x70] = val;
        else if (reg >= 0x80 && reg <= 0x87) vatB[reg - 0x80] = val;
        else if (reg >= 0x90 && reg <= 0x97) vatC[reg - 0x90] = val;
        else if (reg >= 0xA0 && reg <= 0xAF) arrayBase[reg - 0xA0] = val;
        else if (reg >= 0xB0 && reg <= 0xBF) arrayStride[reg - 0xB0] = val;
        else {
            DeveloperDiagnostics.Collector diag = diagnostics;
            if (diag != null && diag.isEnabled()) {
                diag.recordUnsupported("GC-CP", String.format("0x%02X", reg), String.format("val=0x%08X", val));
            }
        }
    }

    private void writeXfReg(int addr, int val) {
        if (addr >= 0 && addr < xfMatMem.length) {
            xfMatMem[addr] = Float.intBitsToFloat(val);
        } else if (addr >= 0x0400 && addr < 0x0400 + xfNormalMatMem.length) {
            xfNormalMatMem[addr - 0x0400] = Float.intBitsToFloat(val);
        } else if (addr >= 0x0500 && addr < 0x0500 + xfDualTexMatMem.length) {
            xfDualTexMatMem[addr - 0x0500] = Float.intBitsToFloat(val);
        } else if (addr >= 0x0600 && addr < 0x0600 + xfLightMem.length) {
            xfLightMem[addr - 0x0600] = val;
        } else if (addr >= 0x1000 && addr < 0x1000 + xfRegs.length) {
            xfRegs[addr - 0x1000] = val;
        } else {
            DeveloperDiagnostics.Collector diag = diagnostics;
            if (diag != null && diag.isEnabled()) {
                diag.recordUnsupported("GC-XF", String.format("0x%04X", addr), String.format("val=0x%08X", val));
            }
        }
    }

    private void writeBpReg(int reg, int val24) {
        if (reg == 0xFE) { // BP_MASK: masks the very next BP register write, then auto-resets
            bpMask = val24 & 0x00FF_FFFF;
            bpRegs[0xFE] = bpMask;
            return;
        }
        int usedMask = bpMask;
        int masked = (bpRegs[reg] & ~bpMask) | (val24 & bpMask);
        bpMask = 0x00FF_FFFF;
        bpRegs[reg] = masked;
        val24 = masked;

        DeveloperDiagnostics.Collector diag = diagnostics;
        if (diag != null && diag.isEnabled() && !isHandledBpReg(reg)) {
            diag.recordUnsupported("GC-BP", String.format("0x%02X", reg), String.format("val=0x%06X", val24));
        }
        if (reg >= 0x30 && reg <= 0x3F) {
            suSizeWritten[(reg - 0x30) >>> 1] = true;
        } else if (reg == 0x41) {
            cmode0Written = true;
        } else if (reg >= 0xF6 && reg <= 0xFD) {
            int pair = (reg - 0xF6) >>> 1;
            int halfBit = 1 << ((reg - 0xF6) & 1);
            if ((usedMask & 0xF) != 0) {
                kselPairWriteMask[pair] |= halfBit;
                if (usedMask == 0x0000_000F) {
                    kselPairWriteMask[pair] = 3; // Explicit masked GXSetTevSwapModeTable write
                }
            }
        } else if (reg == 0x45) { // PE_DONE -> signal PE finish interrupt
            mem.signalPeFinish();
        } else if (reg == 0x47) { // PE_TOKEN (no interrupt)
            mem.setPeToken(val24 & 0xFFFF, false);
        } else if (reg == 0x48) { // PE_TOKEN_INT (sets token and raises PE_TOKEN IRQ)
            mem.setPeToken(val24 & 0xFFFF, true);
        } else if (reg == 0x52) { // COPY_EXECUTE -> EFB to XFB or EFB to Texture copy
            executeEfbCopy(val24);
        } else if (reg == 0x65) { // TX_LOADTLUT1 -> DMA palette from MEM1 into TMEM TLUT bank
            loadTlutFromMem1(val24);
        } else if (reg == 0x66) { // TX_INVALIDATE -> invalidate texture caches
            texInvalidationGen++;
            if (glBackend != null) glBackend.invalidateTextureCache();
        } else if (reg >= 0xE0 && reg <= 0xE7) { // TEV_REGISTER_L/H (bit 23: 0=TEV Reg, 1=KONST)
            int idx = (reg - 0xE0) >>> 1;
            boolean isKonst = (val24 & 0x80_0000) != 0;
            int[] target = isKonst ? tevKonstArgb : tevRegArgb;
            if ((reg & 1) == 0) { // L: R (bits 0..10), A (bits 12..22)
                int rRaw = isKonst ? (val24 & 0xFF) : signExtend11(val24 & 0x7FF);
                int aRaw = isKonst ? ((val24 >>> 12) & 0xFF) : signExtend11((val24 >>> 12) & 0x7FF);
                if (!isKonst) {
                    tevRegSigned[idx * 4] = rRaw;
                    tevRegSigned[idx * 4 + 3] = aRaw;
                }
                int r = clamp255(rRaw);
                int a = clamp255(aRaw);
                target[idx] = (target[idx] & 0x0000_FFFF) | (a << 24) | (r << 16);
            } else { // H: B (bits 0..10), G (bits 12..22)
                int bRaw = isKonst ? (val24 & 0xFF) : signExtend11(val24 & 0x7FF);
                int gRaw = isKonst ? ((val24 >>> 12) & 0xFF) : signExtend11((val24 >>> 12) & 0x7FF);
                if (!isKonst) {
                    tevRegSigned[idx * 4 + 2] = bRaw;
                    tevRegSigned[idx * 4 + 1] = gRaw;
                }
                int b = clamp255(bRaw);
                int g = clamp255(gRaw);
                target[idx] = (target[idx] & 0xFFFF_0000) | (g << 8) | b;
            }
        }
    }

    private void loadTlutFromMem1(int loadTlut1) {
        int srcPhys = (bpRegs[0x64] & 0x00FF_FFFF) << 5;
        int tmemOff = (loadTlut1 & 0x3FF) << 9; // 512-byte TLUT bank blocks
        int countBlocks = (loadTlut1 >>> 10) & 0x7FF; // 11-bit count (up to 1024 blocks = 16384 CI14X2 entries)
        int byteLen = countBlocks * 32;
        byte[] mem1 = mem.mem1Raw();
        if (srcPhys < 0 || srcPhys >= mem1.length || byteLen <= 0 || tmemOff >= tmemTlut.length) return;
        int copyLen = Math.min(byteLen, Math.min(mem1.length - srcPhys, tmemTlut.length - tmemOff));
        System.arraycopy(mem1, srcPhys, tmemTlut, tmemOff, copyLen);
        texInvalidationGen++;
        tlutGen++;
    }

    public int texInvalidationGen() { return texInvalidationGen; }
    public int texMemWriteGen() { return mem.texMemWriteGen(); }
    public int tlutGen() { return tlutGen; }
    public boolean hasWrittenCmode0() { return cmode0Written; }
    public boolean hasWrittenKsel() {
        return kselPairWriteMask[0] == 3 || kselPairWriteMask[1] == 3
                || kselPairWriteMask[2] == 3 || kselPairWriteMask[3] == 3;
    }
    public int[] tevRegSigned() { return tevRegSigned; }

    /** Normalizes any unconfigured TEV swap table pair in {@code bp} to identity RGBA (0x04 / 0x0E). */
    public void normalizeKselSwaps(int[] bp) {
        for (int t = 0; t < 4; t++) {
            if (kselPairWriteMask[t] != 3) {
                int i0 = 0xF6 + t * 2;
                int i1 = i0 + 1;
                bp[i0] = (bp[i0] & ~0xF) | 0x04;
                bp[i1] = (bp[i1] & ~0xF) | 0x0E;
            }
        }
    }

    /** Ensures uninitialized swap nibbles in raw test BP snapshots default to identity RGBA (0x04 / 0x0E). */
    public static void normalizeKselSwaps(int[] bp, boolean kselExplicitlyWritten) {
        if (kselExplicitlyWritten) return;
        for (int t = 0; t < 4; t++) {
            int i0 = 0xF6 + t * 2;
            int i1 = i0 + 1;
            if ((bp[i0] & 0xF) == 0 && (bp[i1] & 0xF) == 0) {
                bp[i0] |= 0x04;
                bp[i1] |= 0x0E;
            }
        }
    }

    /** Returns active mipmap level count (1..11) for Flipper texture unit {@code map} from TX_SETMODE0/1. */
    public static int mipLevelCount(int map, int[] bpSnapshot) {
        int m = map & 7;
        int img0 = bpSnapshot[texImage0Reg(m)];
        int w = (img0 & 0x3FF) + 1;
        int h = ((img0 >>> 10) & 0x3FF) + 1;
        int mode0 = bpSnapshot[texMode0Reg(m)];
        int minFilter = (mode0 >>> 5) & 7;
        boolean mipFilter = minFilter == 1 || minFilter == 2 || minFilter == 5 || minFilter == 6;
        if (!mipFilter) return 1;
        int mode1 = bpSnapshot[texMode1Reg(m)];
        int maxLodFixed = (mode1 >>> 8) & 0xFF; // u4.4
        if (maxLodFixed == 0) return 1;
        int requestedLevels = Math.min(11, ((maxLodFixed + 15) >>> 4) + 1);
        int maxDim = Math.max(w, h);
        int maxGeomLevels = 1;
        while ((maxDim >>> maxGeomLevels) > 0 && maxGeomLevels < 11) maxGeomLevels++;
        return Math.max(1, Math.min(requestedLevels, maxGeomLevels));
    }

    /** Returns byte offset from base texture address to mipmap level {@code level} (0 = base). */
    public static int mipLevelOffset(int w, int h, int fmt, int level) {
        int off = 0;
        for (int l = 0; l < level; l++) {
            off += textureByteLength(Math.max(1, w >>> l), Math.max(1, h >>> l), fmt);
        }
        return off;
    }

    /** Returns total tile-aligned byte length across {@code levels} consecutive Flipper mipmap levels. */
    public static int textureChainByteLength(int w, int h, int fmt, int levels) {
        int total = 0;
        int lvls = Math.max(1, levels);
        for (int l = 0; l < lvls; l++) {
            total += textureByteLength(Math.max(1, w >>> l), Math.max(1, h >>> l), fmt);
        }
        return total;
    }

    /** Tracks MEM1 pages of texture {@code map} (all active mip levels) and returns a fast O(pages) version tag. */
    public long textureMemoryVersion(int map, int[] bpSnapshot) {
        int m = map & 7;
        int img0 = bpSnapshot[texImage0Reg(m)];
        int img3 = bpSnapshot[texImage3Reg(m)];
        if (img3 == 0) return 0L;
        int w = (img0 & 0x3FF) + 1;
        int h = ((img0 >>> 10) & 0x3FF) + 1;
        int fmt = (img0 >>> 20) & 0xF;
        int phys = (img3 & 0x00FF_FFFF) << 5;
        int levels = mipLevelCount(m, bpSnapshot);
        int byteLen = textureChainByteLength(w, h, fmt, levels);
        long ver = mem.textureRangeVersion(phys, byteLen);
        if (fmt == 0x8 || fmt == 0x9 || fmt == 0xA) {
            ver ^= ((long) tlutGen << 40) ^ ((long) bpSnapshot[texTlutReg(m)] << 16);
        }
        ver ^= ((long) levels << 56);
        return ver == 0L ? 1L : ver;
    }

    public float uvScaleS(int map, int coord, int[] bp) {
        int c = coord & 7;
        if (!suSizeWritten[c]) return 1.0f;
        int img0 = bp[texImage0Reg(map & 7)];
        int w = (img0 & 0x3FF) + 1;
        int suS = (bp[0x30 + c * 2] & 0xFFFF) + 1;
        return w > 0 ? (suS / (float) w) : 1.0f;
    }

    public float uvScaleT(int map, int coord, int[] bp) {
        int c = coord & 7;
        if (!suSizeWritten[c]) return 1.0f;
        int img0 = bp[texImage0Reg(map & 7)];
        int h = ((img0 >>> 10) & 0x3FF) + 1;
        int suT = (bp[0x31 + c * 2] & 0xFFFF) + 1;
        return h > 0 ? (suT / (float) h) : 1.0f;
    }

    /** Computes EFB scissor rectangle [x0, y0, x1, y1] (exclusive x1/y1) from BP 0x20/0x21/0x59. */
    public static boolean computeScissorRect(int[] bp, int[] outRect4) {
        int br = bp[0x21];
        if (br == 0) return false;
        int tl = bp[0x20];
        int off = bp[0x59];
        int offX = off != 0 ? ((off & 0x3FF) << 1) : 342;
        int offY = off != 0 ? (((off >>> 10) & 0x3FF) << 1) : 342;
        int rawX0 = (tl >>> 12) & 0x7FF;
        int rawY0 = tl & 0x7FF;
        int rawX1 = (br >>> 12) & 0x7FF;
        int rawY1 = br & 0x7FF;
        int x0 = Math.max(0, Math.min(EFB_WIDTH, rawX0 - offX));
        int y0 = Math.max(0, Math.min(EFB_HEIGHT, rawY0 - offY));
        int x1 = Math.max(x0, Math.min(EFB_WIDTH, rawX1 - offX + 1));
        int y1 = Math.max(y0, Math.min(EFB_HEIGHT, rawY1 - offY + 1));
        outRect4[0] = x0;
        outRect4[1] = y0;
        outRect4[2] = x1;
        outRect4[3] = y1;
        return true;
    }

    public int[] tevKonstArgb() { return tevKonstArgb; }

    private static int signExtend11(int v) {
        return (v & 0x400) != 0 ? (v | 0xFFFF_F800) : v;
    }

    // ---- Vertex Decoding, XF Transform & EFB Rasterization ----

    private int vertexStreamStride(int vat) {
        int bytes = Integer.bitCount(vcdLo & 0x1FF); // PNMTXIDX + TEX0..7MTXIDX (1 byte each when present)
        // Position (vcdLo bits 9..10)
        bytes += attrStreamBytes((vcdLo >>> 9) & 3, ((vatA[vat] & 1) == 0 ? 2 : 3), (vatA[vat] >>> 1) & 7);
        // Normal (vcdLo bits 11..12)
        int nrmDesc = (vcdLo >>> 11) & 3;
        boolean nbt = ((vatA[vat] >>> 9) & 1) != 0;
        boolean idx3 = ((vatA[vat] >>> 31) & 1) != 0;
        if (nrmDesc == 1) {
            bytes += attrStreamBytes(1, nbt ? 9 : 3, (vatA[vat] >>> 10) & 7);
        } else if (nrmDesc == 2 || nrmDesc == 3) {
            bytes += (nrmDesc == 2 ? 1 : 2) * (nbt && idx3 ? 3 : 1);
        }
        // Color0 (vcdLo bits 13..14)
        bytes += colorStreamBytes((vcdLo >>> 13) & 3, (vatA[vat] >>> 14) & 7);
        // Color1 (vcdLo bits 15..16)
        bytes += colorStreamBytes((vcdLo >>> 15) & 3, (vatA[vat] >>> 18) & 7);
        // TexCoord0..7 (vcdHi bits 0..15)
        for (int t = 0; t < 8; t++) {
            int desc = (vcdHi >>> (t * 2)) & 3;
            if (desc == 0) continue;
            bytes += attrStreamBytes(desc, texCoordElems(vat, t), texCoordFmt(vat, t));
        }
        return bytes;
    }

    private int texCoordElems(int vat, int t) {
        return switch (t) {
            case 0 -> ((vatA[vat] >>> 21) & 1) == 0 ? 1 : 2;
            case 1 -> (vatB[vat] & 1) == 0 ? 1 : 2;
            case 2 -> ((vatB[vat] >>> 9) & 1) == 0 ? 1 : 2;
            case 3 -> ((vatB[vat] >>> 18) & 1) == 0 ? 1 : 2;
            case 4 -> ((vatB[vat] >>> 27) & 1) == 0 ? 1 : 2;
            case 5 -> ((vatC[vat] >>> 5) & 1) == 0 ? 1 : 2;
            case 6 -> ((vatC[vat] >>> 14) & 1) == 0 ? 1 : 2;
            case 7 -> ((vatC[vat] >>> 23) & 1) == 0 ? 1 : 2;
            default -> 2;
        };
    }

    private int texCoordFmt(int vat, int t) {
        return switch (t) {
            case 0 -> (vatA[vat] >>> 22) & 7;
            case 1 -> (vatB[vat] >>> 1) & 7;
            case 2 -> (vatB[vat] >>> 10) & 7;
            case 3 -> (vatB[vat] >>> 19) & 7;
            case 4 -> (vatB[vat] >>> 28) & 7;
            case 5 -> (vatC[vat] >>> 6) & 7;
            case 6 -> (vatC[vat] >>> 15) & 7;
            case 7 -> (vatC[vat] >>> 24) & 7;
            default -> 4;
        };
    }

    private static int attrStreamBytes(int desc, int elems, int fmt) {
        return switch (desc) {
            case 1 -> elems * switch (fmt) { case 0, 1 -> 1; case 2, 3 -> 2; default -> 4; };
            case 2 -> 1;
            case 3 -> 2;
            default -> 0;
        };
    }

    private static int colorStreamBytes(int desc, int fmt) {
        return switch (desc) {
            case 1 -> switch (fmt) { case 0, 3 -> 2; case 1, 4 -> 3; default -> 4; };
            case 2 -> 1;
            case 3 -> 2;
            default -> 0;
        };
    }

    private void drawPrimitives(byte[] buf, int primType, int vat, int count, int startOff, int vtxStride) {
        drawCallCount++;
        DeveloperDiagnostics.Collector diag = diagnostics;
        if (diag != null && (diag.isEnabled() || diag.drawCallLimit() >= 0)) {
            long diagT0 = diag.isEnabled() ? System.nanoTime() : 0L;
            boolean allow = diag.shouldExecuteDrawCall();
            int callIdx = diag.nextDrawCallIndex();
            if (diag.isEnabled()) {
                int img0 = bpRegs[0x88];
                int img3 = bpRegs[0x94];
                int tlutReg = bpRegs[0x98];
                boolean hasTex = img3 != 0;
                int texAddr = hasTex ? (0x8000_0000 | ((img3 & 0x00FF_FFFF) << 5)) : 0;
                int texW = hasTex ? ((img0 & 0x3FF) + 1) : 0;
                int texH = hasTex ? (((img0 >>> 10) & 0x3FF) + 1) : 0;
                int texFmt = hasTex ? ((img0 >>> 20) & 0xF) : -1;
                if (hasTex && (texFmt == 0x7 || texFmt == 0xB || texFmt == 0xC || texFmt == 0xD || texFmt > 0xE)) {
                    String fmtName = flipperTexFormatName(texFmt);
                    diag.recordUnsupported("GC-TEX", fmtName,
                            String.format("addr=0x%08X %dx%d", texAddr, texW, texH));
                }
                if (diag.wantsDrawCallDetails()) {
                    String fmtName = hasTex ? flipperTexFormatName(texFmt) : "NONE";
                    String primName = switch (primType) {
                        case 0x80 -> "QUADS";
                        case 0x90 -> "TRIANGLES";
                        case 0x98 -> "TRI_STRIP";
                        case 0xA0 -> "TRI_FAN";
                        case 0xA8 -> "LINES";
                        case 0xB0 -> "LINE_STRIP";
                        case 0xB8 -> "POINTS";
                        default -> String.format("PRIM(0x%02X)", primType);
                    };
                    int numStages = ((bpRegs[0x00] >>> 10) & 0xF) + 1;
                    String state = "vat=" + vat + " tev=" + numStages
                            + " blend=" + ((bpRegs[0x41] & 1) != 0 ? "ON" : "OFF")
                            + " z=" + ((bpRegs[0x40] & 1) != 0 ? "ON" : "OFF");
                    if ((callIdx & 15) == 0) {
                        diag.recordCall("GC-GX", "DRAW_" + primName,
                                "vtx=" + count + " tex=" + fmtName + "(" + texW + "x" + texH + ") " + state, false);
                    }
                    diag.recordDrawCall(callIdx, primName, count, texAddr, fmtName, texW, texH, state);
                }
                if (hasTex && texW <= 512 && texH <= 512) {
                    int tlutAddr = (tlutReg & 0x3FF) << 9;
                    long key = (((long) texAddr) << 24) ^ (((long) texW) << 12) ^ texH ^ ((long) texFmt << 56) ^ ((long) tlutAddr << 40);
                    int contentHash = textureContentHash(0, bpRegs);
                    long hashTag = (((long) contentHash) << 1) | 1L;
                    if (diag.needsTextureCapture(key, hashTag)) {
                        String fmtName = flipperTexFormatName(texFmt);
                        String palFmt = (texFmt == 0x8 || texFmt == 0x9 || texFmt == 0xA)
                                ? ("TLUT " + tlutFormatName((tlutReg >>> 10) & 3) + " @TMEM+0x" + Integer.toHexString(tlutAddr))
                                : "Direto";
                        int needed = texW * texH;
                        if (diagTexPreview.length < needed) diagTexPreview = new int[needed];
                        decodeTextureToArgb(0, diagTexPreview);
                        int[] exact = Arrays.copyOf(diagTexPreview, needed);
                        diag.captureTextureOwned(key, hashTag, fmtName, texFmt, texAddr, texW, texH, tlutAddr, palFmt, exact);
                    }
                }
                diag.addOverheadNanos(System.nanoTime() - diagT0);
            }
            if (!allow) return;
        }
        int n = Math.min(MAX_VERTS, count);
        boolean hasPnMtx = (vcdLo & 1) != 0;
        boolean hasTex0Mtx = (vcdLo & 2) != 0;
        int extraMtxAfterTex0 = Integer.bitCount(vcdLo & 0x1FC);
        int posDesc = (vcdLo >>> 9) & 3;
        int nrmDesc = (vcdLo >>> 11) & 3;
        boolean nbt = ((vatA[vat] >>> 9) & 1) != 0;
        boolean idx3 = ((vatA[vat] >>> 31) & 1) != 0;
        int nrmSkip = nrmDesc == 1 ? attrStreamBytes(1, nbt ? 9 : 3, (vatA[vat] >>> 10) & 7)
                : (nrmDesc == 2 || nrmDesc == 3 ? (nrmDesc == 2 ? 1 : 2) * (nbt && idx3 ? 3 : 1) : 0);
        int col0Desc = (vcdLo >>> 13) & 3;
        int col1Desc = (vcdLo >>> 15) & 3;
        int tex0Desc = vcdHi & 3;

        int posElems = (vatA[vat] & 1) == 0 ? 2 : 3;
        int posFmt = (vatA[vat] >>> 1) & 7;
        int posFrac = (vatA[vat] >>> 4) & 31;
        int col0Fmt = (vatA[vat] >>> 14) & 7;
        int col1Fmt = (vatA[vat] >>> 18) & 7;
        int tex0Elems = ((vatA[vat] >>> 21) & 1) == 0 ? 1 : 2;
        int tex0Fmt = (vatA[vat] >>> 22) & 7;
        int tex0Frac = (vatA[vat] >>> 25) & 31;

        float vpScaleX = xfFloat(0x1A);
        float vpScaleY = xfFloat(0x1B);
        float vpScaleZ = xfFloat(0x1C);
        float vpOffX = xfFloat(0x1D);
        float vpOffY = xfFloat(0x1E);
        float vpOffZ = xfFloat(0x1F);

        int defaultMvIdx = (xfRegs[0x18] & 0x3F) * 4;
        int defaultTex0MtxSlot = (xfRegs[0x18] >>> 6) & 0x3F;
        int xfTex0Info = xfRegs[0x40]; // XF_TEX0 (0x1040)
        float p0 = xfFloat(0x20), p1 = xfFloat(0x21), p2 = xfFloat(0x22), p3 = xfFloat(0x23), p4 = xfFloat(0x24), p5 = xfFloat(0x25);
        boolean ortho = xfRegs[0x26] == 1;

        for (int i = 0; i < n; i++) {
            int p = startOff + i * vtxStride;
            int mvIdx = defaultMvIdx;
            if (hasPnMtx) {
                mvIdx = (buf[p++] & 0x3F) * 4;
            }
            int tex0MtxSlot = defaultTex0MtxSlot;
            if (hasTex0Mtx) {
                tex0MtxSlot = buf[p++] & 0x3F;
            }
            p += extraMtxAfterTex0;
            if (mvIdx + 11 >= xfMatMem.length) mvIdx = 0;
            float m00 = xfMatMem[mvIdx], m01 = xfMatMem[mvIdx + 1], m02 = xfMatMem[mvIdx + 2], m03 = xfMatMem[mvIdx + 3];
            float m10 = xfMatMem[mvIdx + 4], m11 = xfMatMem[mvIdx + 5], m12 = xfMatMem[mvIdx + 6], m13 = xfMatMem[mvIdx + 7];
            float m20 = xfMatMem[mvIdx + 8], m21 = xfMatMem[mvIdx + 9], m22 = xfMatMem[mvIdx + 10], m23 = xfMatMem[mvIdx + 11];
            // Position
            float px = 0, py = 0, pz = 0;
            if (posDesc == 1) {
                px = readBufAttr(buf, p, posFmt, posFrac, 0);
                py = readBufAttr(buf, p, posFmt, posFrac, 1);
                pz = posElems >= 3 ? readBufAttr(buf, p, posFmt, posFrac, 2) : 0.0f;
                p += attrStreamBytes(1, posElems, posFmt);
            } else if (posDesc == 2 || posDesc == 3) {
                int idx = posDesc == 2 ? (buf[p++] & 0xFF) : (readBe16(buf, p) & 0xFFFF);
                if (posDesc == 3) p += 2;
                int addr = 0x8000_0000 | (arrayBase[0] + idx * Math.max(1, arrayStride[0]));
                px = readMemAttr(addr, posFmt, posFrac, 0);
                py = readMemAttr(addr, posFmt, posFrac, 1);
                pz = posElems >= 3 ? readMemAttr(addr, posFmt, posFrac, 2) : 0.0f;
            }
            // Skip Normal
            p += nrmSkip;
            // Color0 -> apply XF_COLOR0CNTRL (0x100E) / XF_ALPHA0CNTRL (0x1010) + XF_MATERIAL0 (0x100C)
            int vtxArgb = 0xFFFF_FFFF;
            if (col0Desc == 1) {
                vtxArgb = readBufColor(buf, p, col0Fmt);
                p += colorStreamBytes(1, col0Fmt);
            } else if (col0Desc == 2 || col0Desc == 3) {
                int idx = col0Desc == 2 ? (buf[p++] & 0xFF) : (readBe16(buf, p) & 0xFFFF);
                if (col0Desc == 3) p += 2;
                int addr = 0x8000_0000 | (arrayBase[2] + idx * Math.max(1, arrayStride[2]));
                vtxArgb = readMemColor(addr, col0Fmt);
            }
            int argb = evaluateXfChannel(0, vtxArgb);
            // Color1
            int vtxArgb1 = 0xFFFF_FFFF;
            if (col1Desc == 1) {
                vtxArgb1 = readBufColor(buf, p, col1Fmt);
                p += colorStreamBytes(1, col1Fmt);
            } else if (col1Desc == 2 || col1Desc == 3) {
                int idx = col1Desc == 2 ? (buf[p++] & 0xFF) : (readBe16(buf, p) & 0xFFFF);
                if (col1Desc == 3) p += 2;
                int addr = 0x8000_0000 | (arrayBase[3] + idx * Math.max(1, arrayStride[3]));
                vtxArgb1 = readMemColor(addr, col1Fmt);
            }
            int argb1 = evaluateXfChannel(1, vtxArgb1);
            // TexCoord0
            float u = 0, v = 0;
            if (tex0Desc == 1) {
                u = readBufAttr(buf, p, tex0Fmt, tex0Frac, 0);
                v = tex0Elems >= 2 ? readBufAttr(buf, p, tex0Fmt, tex0Frac, 1) : 0.0f;
            } else if (tex0Desc == 2 || tex0Desc == 3) {
                int idx = tex0Desc == 2 ? (buf[p] & 0xFF) : (readBe16(buf, p) & 0xFFFF);
                int addr = 0x8000_0000 | (arrayBase[4] + idx * Math.max(1, arrayStride[4]));
                u = readMemAttr(addr, tex0Fmt, tex0Frac, 0);
                v = tex0Elems >= 2 ? readMemAttr(addr, tex0Fmt, tex0Frac, 1) : 0.0f;
            }
            // Optional XF TexCoord0 matrix transform (XF 0x1040) when non-identity matrix is bound
            if (xfTex0Info != 0 && ((xfTex0Info >>> 4) & 7) == 0 && tex0MtxSlot != 60) {
                int srcRow = (xfTex0Info >>> 7) & 0x1F;
                float txIn, tyIn, tzIn;
                if (srcRow == 0) { // Geom position
                    txIn = px; tyIn = py; tzIn = pz;
                } else {
                    txIn = u; tyIn = v; tzIn = 1.0f;
                }
                int tmIdx = tex0MtxSlot * 4;
                boolean stq = ((xfTex0Info >>> 1) & 1) != 0;
                if (tmIdx >= 0 && tmIdx + (stq ? 11 : 7) < xfMatMem.length) {
                    float tu = xfMatMem[tmIdx] * txIn + xfMatMem[tmIdx + 1] * tyIn + xfMatMem[tmIdx + 2] * tzIn + xfMatMem[tmIdx + 3];
                    float tv = xfMatMem[tmIdx + 4] * txIn + xfMatMem[tmIdx + 5] * tyIn + xfMatMem[tmIdx + 6] * tzIn + xfMatMem[tmIdx + 7];
                    if (stq) {
                        float tq = xfMatMem[tmIdx + 8] * txIn + xfMatMem[tmIdx + 9] * tyIn + xfMatMem[tmIdx + 10] * tzIn + xfMatMem[tmIdx + 11];
                        if (Math.abs(tq) > 1e-6f) {
                            tu /= tq;
                            tv /= tq;
                        }
                    }
                    u = tu;
                    v = tv;
                }
            }

            // XF ModelView + Projection
            float ex = m00 * px + m01 * py + m02 * pz + m03;
            float ey = m10 * px + m11 * py + m12 * pz + m13;
            float ez = m20 * px + m21 * py + m22 * pz + m23;
            float cx, cy, cz, cw;
            if (ortho) {
                cx = ex * p0 + p1;
                cy = ey * p2 + p3;
                cz = ez * p4 + p5;
                cw = 1.0f;
            } else {
                cx = ex * p0 + ez * p1;
                cy = ey * p2 + ez * p3;
                cz = ez * p4 + p5;
                cw = -ez;
                if (cw < 1e-4f) cw = 1e-4f; // Prevent behind-camera sign flip stretching across viewport
            }
            float invW = 1.0f / cw;
            // Per YAGCD XF_VIEWPORT (0x101D/0x101E), Flipper hardware adds a +342.0 pixel origin bias to viewport offsets.
            float ox = vpOffX >= 342.0f ? (vpOffX - 342.0f) : vpOffX;
            float oy = vpOffY >= 342.0f ? (vpOffY - 342.0f) : vpOffY;
            vx[i] = ox + cx * invW * vpScaleX;
            vy[i] = oy + cy * invW * vpScaleY;
            vz[i] = Math.max(0.0f, Math.min(1.0f, (vpOffZ + cz * invW * vpScaleZ) / 16777215.0f));
            vcol[i] = argb;
            vcol1[i] = argb1;
            vu[i] = u;
            vv[i] = v;
        }

        if (glBackend != null) {
            glBackend.drawPrimitive(primType, n, vx, vy, vz, vcol, vu, vv, bpRegs, tevRegArgb, this);
            glEfbDirty = true;
            trianglesDrawn += switch (primType) {
                case 0x80 -> (n / 4) * 2;
                case 0x90 -> n / 3;
                case 0x98, 0xA0 -> Math.max(0, n - 2);
                default -> 0;
            };
            return;
        }
        switch (primType) {
            case 0x80 -> { // GX_QUADS
                for (int i = 0; i + 3 < n; i += 4) {
                    rasterizeTriangle(i, i + 1, i + 2);
                    rasterizeTriangle(i, i + 2, i + 3);
                }
            }
            case 0x90 -> { // GX_TRIANGLES
                for (int i = 0; i + 2 < n; i += 3) rasterizeTriangle(i, i + 1, i + 2);
            }
            case 0x98 -> { // GX_TRIANGLE_STRIP
                for (int i = 0; i + 2 < n; i++) rasterizeTriangle(i, i + 1, i + 2);
            }
            case 0xA0 -> { // GX_TRIANGLE_FAN
                for (int i = 1; i + 1 < n; i++) rasterizeTriangle(0, i, i + 1);
            }
            default -> { }
        }
    }

    private int evaluateXfChannel(int ch, int vtxArgb) {
        int colCtrl = xfRegs[0x0E + (ch & 1)];
        int alpCtrl = xfRegs[0x10 + (ch & 1)];
        int mat = xfRegs[0x0C + (ch & 1)]; // RGBA8 big-endian: R[31:24] G[23:16] B[15:8] A[7:0]
        int matR = (mat >>> 24) & 0xFF, matG = (mat >>> 16) & 0xFF, matB = (mat >>> 8) & 0xFF, matA = mat & 0xFF;

        int r, g, b;
        if ((colCtrl & 1) != 0) {
            r = (vtxArgb >>> 16) & 0xFF;
            g = (vtxArgb >>> 8) & 0xFF;
            b = vtxArgb & 0xFF;
        } else {
            r = matR;
            g = matG;
            b = matB;
        }
        if ((colCtrl & 2) != 0) { // Lighting enabled on RGB
            int amb = xfRegs[0x0A + (ch & 1)];
            int ar = (colCtrl & 0x40) != 0 ? ((vtxArgb >>> 16) & 0xFF) : ((amb >>> 24) & 0xFF);
            int ag = (colCtrl & 0x40) != 0 ? ((vtxArgb >>> 8) & 0xFF) : ((amb >>> 16) & 0xFF);
            int ab = (colCtrl & 0x40) != 0 ? (vtxArgb & 0xFF) : ((amb >>> 8) & 0xFF);
            int lightMask = ((colCtrl >>> 2) & 0xF) | (((colCtrl >>> 11) & 0xF) << 4);
            int lr = ar, lg = ag, lb = ab;
            if (lightMask != 0) {
                for (int l = 0; l < 8; l++) {
                    if ((lightMask & (1 << l)) == 0) continue;
                    int lc = xfLightMem[l * 16 + 3]; // Light color RGBA8 at light+3
                    int cr = (lc >>> 24) & 0xFF, cg = (lc >>> 16) & 0xFF, cb = (lc >>> 8) & 0xFF;
                    if ((cr | cg | cb) == 0) {
                        lr += 180; lg += 180; lb += 180;
                    } else {
                        lr += cr; lg += cg; lb += cb;
                    }
                }
            }
            r = (r * clamp255(lr)) / 255;
            g = (g * clamp255(lg)) / 255;
            b = (b * clamp255(lb)) / 255;
        }

        int a = (alpCtrl & 1) != 0 ? ((vtxArgb >>> 24) & 0xFF) : matA;
        if ((alpCtrl & 2) != 0) { // Lighting enabled on Alpha
            int amb = xfRegs[0x0A + (ch & 1)];
            int aa = (alpCtrl & 0x40) != 0 ? ((vtxArgb >>> 24) & 0xFF) : (amb & 0xFF);
            int lightMask = ((alpCtrl >>> 2) & 0xF) | (((alpCtrl >>> 11) & 0xF) << 4);
            int la = aa;
            for (int l = 0; l < 8; l++) {
                if ((lightMask & (1 << l)) == 0) continue;
                int lc = xfLightMem[l * 16 + 3];
                la += (lc & 0xFF);
            }
            a = (a * clamp255(la)) / 255;
        }
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private final int[] scissorScratch = new int[4];

    private void rasterizeTriangle(int i0, int i1, int i2) {
        float x0 = vx[i0], y0 = vy[i0];
        float x1 = vx[i1], y1 = vy[i1];
        float x2 = vx[i2], y2 = vy[i2];
        float area = (x1 - x0) * (y2 - y0) - (x2 - x0) * (y1 - y0);
        if (Math.abs(area) < 1e-4f) return;
        // Canonicalize to positive signed area so top-left fill rule guarantees water-tight edges (no double-blend seams)
        if (area < 0.0f) {
            int tmp = i1; i1 = i2; i2 = tmp;
            float tx = x1; x1 = x2; x2 = tx;
            float ty = y1; y1 = y2; y2 = ty;
            area = -area;
        }
        float invArea = 1.0f / area;
        boolean tl0 = (y2 < y1) || (y2 == y1 && x2 < x1);
        boolean tl1 = (y0 < y2) || (y0 == y2 && x0 < x2);
        boolean tl2 = (y1 < y0) || (y1 == y0 && x1 < x0);

        int clipX0 = 0, clipY0 = 0, clipX1 = EFB_WIDTH, clipY1 = EFB_HEIGHT;
        if (computeScissorRect(bpRegs, scissorScratch)) {
            clipX0 = scissorScratch[0];
            clipY0 = scissorScratch[1];
            clipX1 = scissorScratch[2];
            clipY1 = scissorScratch[3];
        }
        int minX = Math.max(clipX0, (int) Math.floor(Math.min(x0, Math.min(x1, x2))));
        int maxX = Math.min(clipX1 - 1, (int) Math.ceil(Math.max(x0, Math.max(x1, x2))));
        int minY = Math.max(clipY0, (int) Math.floor(Math.min(y0, Math.min(y1, y2))));
        int maxY = Math.min(clipY1 - 1, (int) Math.ceil(Math.max(y0, Math.max(y1, y2))));
        if (minX > maxX || minY > maxY) return;
        trianglesDrawn++;

        int zMode = bpRegs[0x40];
        boolean zEnable = (zMode & 1) != 0;
        int zFunc = (zMode >>> 1) & 7;
        boolean zUpdate = (zMode & 16) != 0;
        boolean earlyZ = (bpRegs[0x43] & 0x40) != 0; // PE_CONTROL.ZCOMPLOC
        int cmode0 = bpRegs[0x41];
        boolean blendEnable = (cmode0 & 1) != 0;
        boolean colorUpdate = !cmode0Written || (cmode0 & 8) != 0;
        boolean alphaUpdate = !cmode0Written || (cmode0 & 16) != 0;
        int srcFactor = (cmode0 >>> 8) & 7;
        int dstFactor = (cmode0 >>> 5) & 7;
        boolean blendSub = (cmode0 & (1 << 11)) != 0;
        int alphaComp = bpRegs[0xF3];
        int numStages = Math.max(1, Math.min(16, ((bpRegs[0x00] >>> 10) & 0xF) + 1));

        int c0 = vcol[i0], c1 = vcol[i1], c2 = vcol[i2];
        int a0 = (c0 >>> 24) & 0xFF, r0 = (c0 >>> 16) & 0xFF, g0 = (c0 >>> 8) & 0xFF, b0 = c0 & 0xFF;
        int a1 = (c1 >>> 24) & 0xFF, r1 = (c1 >>> 16) & 0xFF, g1 = (c1 >>> 8) & 0xFF, b1 = c1 & 0xFF;
        int a2 = (c2 >>> 24) & 0xFF, r2 = (c2 >>> 16) & 0xFF, g2 = (c2 >>> 8) & 0xFF, b2 = c2 & 0xFF;

        for (int py = minY; py <= maxY; py++) {
            float cy = py + 0.5f;
            int rowOff = py * EFB_WIDTH;
            for (int px = minX; px <= maxX; px++) {
                float cx = px + 0.5f;
                float w0 = ((x1 - cx) * (y2 - cy) - (x2 - cx) * (y1 - cy)) * invArea;
                float w1 = ((x2 - cx) * (y0 - cy) - (x0 - cx) * (y2 - cy)) * invArea;
                float w2 = 1.0f - w0 - w1;
                if ((tl0 ? (w0 < 0.0f) : (w0 <= 0.0f))
                        || (tl1 ? (w1 < 0.0f) : (w1 <= 0.0f))
                        || (tl2 ? (w2 < 0.0f) : (w2 <= 0.0f))) continue;

                int idx = rowOff + px;
                int zVal = (int) ((w0 * vz[i0] + w1 * vz[i1] + w2 * vz[i2]) * 0x00FF_FFFF);
                if (zEnable && earlyZ) {
                    if (!compareDepth(zVal, efbDepth[idx], zFunc)) continue;
                }

                int ra = clamp255((int) (w0 * a0 + w1 * a1 + w2 * a2));
                int rr = clamp255((int) (w0 * r0 + w1 * r1 + w2 * r2));
                int rg = clamp255((int) (w0 * g0 + w1 * g1 + w2 * g2));
                int rb = clamp255((int) (w0 * b0 + w1 * b1 + w2 * b2));
                int rasColor = (ra << 24) | (rr << 16) | (rg << 8) | rb;

                float u = w0 * vu[i0] + w1 * vu[i1] + w2 * vu[i2];
                float v = w0 * vv[i0] + w1 * vv[i1] + w2 * vv[i2];
                int outArgb = evaluateTevStages(numStages, rasColor, vcol1[i0], u, v);
                if (!passAlphaCompare((outArgb >>> 24) & 0xFF, alphaComp)) continue;
                if (zEnable && !earlyZ && !compareDepth(zVal, efbDepth[idx], zFunc)) continue;
                if (zEnable && zUpdate) efbDepth[idx] = zVal;
                int dst = efbColor[idx];
                if (blendEnable) {
                    outArgb = blendFlipper(outArgb, dst, srcFactor, dstFactor, blendSub);
                }
                int finalRgb = colorUpdate ? (outArgb & 0x00FF_FFFF) : (dst & 0x00FF_FFFF);
                int finalA = alphaUpdate ? (outArgb & 0xFF00_0000) : (dst & 0xFF00_0000);
                efbColor[idx] = finalA | finalRgb;
            }
        }
    }

    /** Evaluates BP 0xF3 ALPHACOMPARE (comp0, ref0, comp1, ref1, logic: AND/OR/XOR/XNOR). */
    public static boolean passAlphaCompare(int alpha8, int bpF3) {
        int c0 = (bpF3 >>> 16) & 7;
        int c1 = (bpF3 >>> 19) & 7;
        int logic = (bpF3 >>> 22) & 3;
        if (c0 == 7 && c1 == 7 && logic == 0) return true;
        boolean r0 = compareDepth(alpha8, bpF3 & 0xFF, c0);
        boolean r1 = compareDepth(alpha8, (bpF3 >>> 8) & 0xFF, c1);
        return switch (logic) {
            case 0 -> r0 && r1;
            case 1 -> r0 || r1;
            case 2 -> r0 != r1;
            default -> r0 == r1;
        };
    }

    private final int[] tevStageRegs = new int[16]; // signed 11-bit scratch [reg*4 + {R,G,B,A}]

    /** Evaluates Flipper's programmable 16-stage TEV pipeline (BP 0xC0..0xDF) with signed 11-bit registers & swap tables. */
    private int evaluateTevStages(int numStages, int vtxRas0, int vtxRas1, float u, float v) {
        System.arraycopy(tevRegSigned, 0, tevStageRegs, 0, 16);
        boolean anyConfigured = false;
        for (int s = 0; s < numStages; s++) {
            int colEnv = bpRegs[0xC0 + s * 2];
            int alpEnv = bpRegs[0xC1 + s * 2];
            if (colEnv == 0 && alpEnv == 0) continue;
            anyConfigured = true;

            int tref = bpRegs[0x28 + (s >>> 1)];
            int trefHalf = (s & 1) == 0 ? (tref & 0xFFF) : ((tref >>> 12) & 0xFFF);
            int rasChan = (trefHalf >>> 7) & 7;
            int rasColor = rasChan == 7 ? 0 : (rasChan == 1 ? vtxRas1 : vtxRas0);
            boolean texEnabled = (trefHalf & 0x40) != 0;
            int texMap = trefHalf & 7;
            int texCoord = (trefHalf >>> 3) & 7;
            int texColor = texEnabled
                    ? sampleFlipperTexture(texMap, u * uvScaleS(texMap, texCoord, bpRegs), v * uvScaleT(texMap, texCoord, bpRegs))
                    : 0xFFFF_FFFF;
            rasColor = applyTevSwapArgb(rasColor, alpEnv & 3);
            texColor = applyTevSwapArgb(texColor, (alpEnv >>> 2) & 3);

            int inD = colEnv & 0xF;
            int inC = (colEnv >>> 4) & 0xF;
            int inB = (colEnv >>> 8) & 0xF;
            int inA = (colEnv >>> 12) & 0xF;
            int bias = (colEnv >>> 16) & 3;
            boolean sub = ((colEnv >>> 18) & 1) != 0;
            boolean clamp = ((colEnv >>> 19) & 1) != 0;
            int shift = (colEnv >>> 20) & 3;
            int dest = (colEnv >>> 22) & 3;

            int ar = tevColorComp(inA, 0, texColor, rasColor, s);
            int ag = tevColorComp(inA, 1, texColor, rasColor, s);
            int ab = tevColorComp(inA, 2, texColor, rasColor, s);
            int br = tevColorComp(inB, 0, texColor, rasColor, s);
            int bg = tevColorComp(inB, 1, texColor, rasColor, s);
            int bb = tevColorComp(inB, 2, texColor, rasColor, s);
            int cr = tevColorComp(inC, 0, texColor, rasColor, s);
            int cg = tevColorComp(inC, 1, texColor, rasColor, s);
            int cb = tevColorComp(inC, 2, texColor, rasColor, s);
            int dr = tevColorComp(inD, 0, texColor, rasColor, s);
            int dg = tevColorComp(inD, 1, texColor, rasColor, s);
            int db = tevColorComp(inD, 2, texColor, rasColor, s);

            int outR, outG, outB;
            if (bias == 3) {
                if (shift == 3) {
                    int air = clamp255(ar), aig = clamp255(ag), aib = clamp255(ab);
                    int bir = clamp255(br), big = clamp255(bg), bib = clamp255(bb);
                    outR = clampTev(dr + ((sub ? (air == bir) : (air > bir)) ? cr : 0), clamp);
                    outG = clampTev(dg + ((sub ? (aig == big) : (aig > big)) ? cg : 0), clamp);
                    outB = clampTev(db + ((sub ? (aib == bib) : (aib > bib)) ? cb : 0), clamp);
                } else {
                    boolean pass = evalTevCompare(ar, ag, ab, br, bg, bb, shift, sub);
                    outR = clampTev(dr + (pass ? cr : 0), clamp);
                    outG = clampTev(dg + (pass ? cg : 0), clamp);
                    outB = clampTev(db + (pass ? cb : 0), clamp);
                }
            } else {
                outR = tevFormula(ar, br, cr, dr, bias, sub, shift, clamp);
                outG = tevFormula(ag, bg, cg, dg, bias, sub, shift, clamp);
                outB = tevFormula(ab, bb, cb, db, bias, sub, shift, clamp);
            }

            int aInD = (alpEnv >>> 4) & 7;
            int aInC = (alpEnv >>> 7) & 7;
            int aInB = (alpEnv >>> 10) & 7;
            int aInA = (alpEnv >>> 13) & 7;
            int aBias = (alpEnv >>> 16) & 3;
            boolean aSub = ((alpEnv >>> 18) & 1) != 0;
            boolean aClamp = ((alpEnv >>> 19) & 1) != 0;
            int aShift = (alpEnv >>> 20) & 3;
            int aDest = (alpEnv >>> 22) & 3;

            int outA;
            if (alpEnv != 0) {
                int aa = tevAlphaInputSigned(aInA, texColor, rasColor, s);
                int abv = tevAlphaInputSigned(aInB, texColor, rasColor, s);
                int ac = tevAlphaInputSigned(aInC, texColor, rasColor, s);
                int ad = tevAlphaInputSigned(aInD, texColor, rasColor, s);
                if (aBias == 3) {
                    boolean pass;
                    if (aShift == 3) {
                        int aai = clamp255(aa), abi = clamp255(abv);
                        pass = aSub ? (aai == abi) : (aai > abi);
                    } else {
                        pass = evalTevCompare(ar, ag, ab, br, bg, bb, aShift, aSub);
                    }
                    outA = clampTev(ad + (pass ? ac : 0), aClamp);
                } else {
                    outA = tevFormula(aa, abv, ac, ad, aBias, aSub, aShift, aClamp);
                }
            } else {
                outA = (rasColor >>> 24) & 0xFF;
            }

            tevStageRegs[dest * 4] = outR;
            tevStageRegs[dest * 4 + 1] = outG;
            tevStageRegs[dest * 4 + 2] = outB;
            tevStageRegs[aDest * 4 + 3] = outA;
        }
        if (!anyConfigured) return vtxRas0;
        return (clamp255(tevStageRegs[3]) << 24)
                | (clamp255(tevStageRegs[0]) << 16)
                | (clamp255(tevStageRegs[1]) << 8)
                | clamp255(tevStageRegs[2]);
    }

    private int applyTevSwapArgb(int argb, int tableIdx) {
        if (kselPairWriteMask[tableIdx] != 3) return argb;
        int k0 = bpRegs[0xF6 + tableIdx * 2];
        int k1 = bpRegs[0xF6 + tableIdx * 2 + 1];
        int sr = k0 & 3;
        int sg = (k0 >>> 2) & 3;
        int sb = k1 & 3;
        int sa = (k1 >>> 2) & 3;
        if (sr == 0 && sg == 1 && sb == 2 && sa == 3) return argb;
        int r = (argb >>> 16) & 0xFF, g = (argb >>> 8) & 0xFF, b = argb & 0xFF, a = (argb >>> 24) & 0xFF;
        int nr = sr == 0 ? r : (sr == 1 ? g : (sr == 2 ? b : a));
        int ng = sg == 0 ? r : (sg == 1 ? g : (sg == 2 ? b : a));
        int nb = sb == 0 ? r : (sb == 1 ? g : (sb == 2 ? b : a));
        int na = sa == 0 ? r : (sa == 1 ? g : (sa == 2 ? b : a));
        return (na << 24) | (nr << 16) | (ng << 8) | nb;
    }

    private static boolean evalTevCompare(int ar, int ag, int ab, int br, int bg, int bb, int cmpMode, boolean eq) {
        int air = clamp255(ar), aig = clamp255(ag), aib = clamp255(ab);
        int bir = clamp255(br), big = clamp255(bg), bib = clamp255(bb);
        return switch (cmpMode) {
            case 0 -> eq ? (air == bir) : (air > bir);
            case 1 -> {
                int av = (aig << 8) | air;
                int bv = (big << 8) | bir;
                yield eq ? (av == bv) : (av > bv);
            }
            default -> {
                int av = (aib << 16) | (aig << 8) | air;
                int bv = (bib << 16) | (big << 8) | bir;
                yield eq ? (av == bv) : (av > bv);
            }
        };
    }

    private int tevColorComp(int sel, int comp, int tex, int ras, int stage) {
        return switch (sel) {
            case 0 -> tevStageRegs[comp];
            case 1 -> tevStageRegs[3];
            case 2 -> tevStageRegs[4 + comp];
            case 3 -> tevStageRegs[7];
            case 4 -> tevStageRegs[8 + comp];
            case 5 -> tevStageRegs[11];
            case 6 -> tevStageRegs[12 + comp];
            case 7 -> tevStageRegs[15];
            case 8 -> comp == 0 ? ((tex >>> 16) & 0xFF) : (comp == 1 ? ((tex >>> 8) & 0xFF) : (tex & 0xFF));
            case 9 -> (tex >>> 24) & 0xFF;
            case 10 -> comp == 0 ? ((ras >>> 16) & 0xFF) : (comp == 1 ? ((ras >>> 8) & 0xFF) : (ras & 0xFF));
            case 11 -> (ras >>> 24) & 0xFF;
            case 12 -> 255; // ONE
            case 13 -> 128; // HALF
            case 14 -> {
                int kc = konstColorForStage(stage);
                yield comp == 0 ? ((kc >>> 16) & 0xFF) : (comp == 1 ? ((kc >>> 8) & 0xFF) : (kc & 0xFF));
            }
            default -> 0; // ZERO
        };
    }

    private int tevAlphaInputSigned(int sel, int tex, int ras, int stage) {
        return switch (sel) {
            case 0 -> tevStageRegs[3];
            case 1 -> tevStageRegs[7];
            case 2 -> tevStageRegs[11];
            case 3 -> tevStageRegs[15];
            case 4 -> (tex >>> 24) & 0xFF;
            case 5 -> (ras >>> 24) & 0xFF;
            case 6 -> konstAlphaForStage(stage);
            default -> 0;
        };
    }

    private static int clampTev(int val, boolean clamp) {
        if (clamp) return clamp255(val);
        return Math.max(-1024, Math.min(1023, val));
    }

    private int konstColorForStage(int stage) {
        int ksel = bpRegs[0xF6 + (stage >>> 1)];
        int kc = (stage & 1) == 0 ? ((ksel >>> 4) & 0x1F) : ((ksel >>> 14) & 0x1F);
        if (kc < 8) {
            int v = clamp255(((8 - kc) * 255) / 8);
            return 0xFF00_0000 | (v << 16) | (v << 8) | v;
        }
        if (kc >= 12 && kc <= 15) return tevKonstArgb[kc - 12];
        if (kc >= 16 && kc <= 19) { int c = (tevKonstArgb[kc - 16] >>> 16) & 0xFF; return 0xFF00_0000 | (c << 16) | (c << 8) | c; }
        if (kc >= 20 && kc <= 23) { int c = (tevKonstArgb[kc - 20] >>> 8) & 0xFF; return 0xFF00_0000 | (c << 16) | (c << 8) | c; }
        if (kc >= 24 && kc <= 27) { int c = tevKonstArgb[kc - 24] & 0xFF; return 0xFF00_0000 | (c << 16) | (c << 8) | c; }
        if (kc >= 28 && kc <= 31) { int c = (tevKonstArgb[kc - 28] >>> 24) & 0xFF; return 0xFF00_0000 | (c << 16) | (c << 8) | c; }
        return 0xFFFF_FFFF;
    }

    private int konstAlphaForStage(int stage) {
        int ksel = bpRegs[0xF6 + (stage >>> 1)];
        int ka = (stage & 1) == 0 ? ((ksel >>> 9) & 0x1F) : ((ksel >>> 19) & 0x1F);
        if (ka < 8) return clamp255(((8 - ka) * 255) / 8);
        if (ka >= 16 && ka <= 19) return (tevKonstArgb[ka - 16] >>> 16) & 0xFF;
        if (ka >= 20 && ka <= 23) return (tevKonstArgb[ka - 20] >>> 8) & 0xFF;
        if (ka >= 24 && ka <= 27) return tevKonstArgb[ka - 24] & 0xFF;
        if (ka >= 28 && ka <= 31) return (tevKonstArgb[ka - 28] >>> 24) & 0xFF;
        return 255;
    }

    private static int expandAlpha(int argb) {
        int a = (argb >>> 24) & 0xFF;
        return (a << 24) | (a << 16) | (a << 8) | a;
    }

    private static int tevFormula(int a, int b, int c, int d, int bias, boolean sub, int scaleCode, boolean clamp) {
        int val;
        if (bias == 3) {
            boolean pass = sub ? (a == b) : (a > b);
            val = d + (pass ? c : 0);
        } else {
            int blend = (a * (255 - c) + b * c + 127) / 255;
            val = sub ? (d - blend) : (d + blend);
            if (bias == 1) val += 128;
            else if (bias == 2) val -= 128;
            val = switch (scaleCode) {
                case 1 -> val << 1;
                case 2 -> val << 2;
                case 3 -> val >> 1;
                default -> val;
            };
        }
        return clampTev(val, clamp);
    }

    /** Exact tile-aligned byte size of a Flipper base-level texture for every format per YAGCD. */
    public static int textureByteLength(int w, int h, int fmt) {
        return switch (fmt & 0xF) {
            case 0x0, 0x8, 0xE -> ((w + 7) / 8) * ((h + 7) / 8) * 32; // I4, CI4, CMPR (8×8 tiles, 32 B)
            case 0x1, 0x2, 0x9 -> ((w + 7) / 8) * ((h + 3) / 4) * 32; // I8, IA4, CI8 (8×4 tiles, 32 B)
            case 0x3, 0x4, 0x5, 0xA -> ((w + 3) / 4) * ((h + 3) / 4) * 32; // IA8, RGB565, RGB5A3, CI14X2 (4×4, 32 B)
            case 0x6 -> ((w + 3) / 4) * ((h + 3) / 4) * 64;           // RGBA8 (4×4 tiles, 64 B)
            default -> ((w + 3) / 4) * ((h + 3) / 4) * 32;
        };
    }

    /** Decodes a complete Flipper tiled texture (maps 0..7, all 11 formats incl. CI4/CI8/CI14X2) into linear ARGB8888. */
    public int decodeTextureToArgb(int map, int[] outArgb) {
        return decodeTextureToArgb(map, bpRegs, outArgb);
    }

    public int decodeTextureToArgb(int map, int[] bpSnapshot, int[] outArgb) {
        return decodeTextureMipLevel(map, 0, bpSnapshot, outArgb);
    }

    /** Decodes a single Flipper mipmap level ({@code level = 0} for base) into linear ARGB8888. */
    public int decodeTextureMipLevel(int map, int level, int[] bpSnapshot, int[] outArgb) {
        int m = map & 7;
        int img0 = bpSnapshot[texImage0Reg(m)];
        int img3 = bpSnapshot[texImage3Reg(m)];
        if (img3 == 0) return 0;
        int baseW = (img0 & 0x3FF) + 1;
        int baseH = ((img0 >>> 10) & 0x3FF) + 1;
        int fmt = (img0 >>> 20) & 0xF;
        int phys = ((img3 & 0x00FF_FFFF) << 5) + mipLevelOffset(baseW, baseH, fmt, level);
        int w = Math.max(1, baseW >>> level);
        int h = Math.max(1, baseH >>> level);
        int tlutReg = bpSnapshot[texTlutReg(m)];
        int tlutOff = (tlutReg & 0x3FF) << 9;
        int tlutFmt = (tlutReg >>> 10) & 3;
        return decodeTextureBytes(mem.mem1Raw(), phys, w, h, fmt, tmemTlut, tlutOff, tlutFmt, outArgb);
    }

    /**
     * Independent clean-room CPU reference decoder for all 11 Flipper texture formats
     * ({@code I4, I8, IA4, IA8, RGB565, RGB5A3, RGBA8, CI4, CI8, CI14X2, CMPR}) + 3 TLUT formats
     * ({@code IA8, RGB565, RGB5A3}), computing every texel directly from YAGCD addressing equations.
     */
    public static int decodeTextureReferenceCpu(byte[] src, int srcPhys, int w, int h, int fmt,
                                                byte[] tlutMem, int tlutOff, int tlutFmt, int[] outArgb) {
        if (src == null || w <= 0 || h <= 0 || srcPhys < 0 || srcPhys >= src.length) return 0;
        int count = w * h;
        if (outArgb == null || outArgb.length < count) return 0;
        for (int ty = 0; ty < h; ty++) {
            int row = ty * w;
            for (int tx = 0; tx < w; tx++) {
                outArgb[row + tx] = sampleFlipperTexelBytes(src, srcPhys, w, fmt, tx, ty, tlutMem, tlutOff, tlutFmt);
            }
        }
        return count;
    }

    private static final int[] LUT5 = new int[32];
    private static final int[] LUT6 = new int[64];
    private static final int[] LUT3 = new int[8];
    static {
        for (int i = 0; i < 32; i++) LUT5[i] = (i * 255) / 31;
        for (int i = 0; i < 64; i++) LUT6[i] = (i * 255) / 63;
        for (int i = 0; i < 8; i++) LUT3[i] = (i * 255) / 7;
    }

    /**
     * Clean-room reference CPU decoder for all 11 Nintendo GameCube Flipper tiled texture formats
     * ({@code I4, I8, IA4, IA8, RGB565, RGB5A3, RGBA8, CI4, CI8, CI14X2, CMPR}) per public YAGCD specs.
     * Uses bit-exact tile-by-tile loops and lookup tables (zero allocations).
     */
    public static int decodeTextureBytes(byte[] src, int srcPhys, int w, int h, int fmt,
                                         byte[] tlutMem, int tlutOff, int tlutFmt, int[] outArgb) {
        if (src == null || w <= 0 || h <= 0 || srcPhys < 0 || srcPhys >= src.length) return 0;
        int count = w * h;
        if (outArgb == null || outArgb.length < count) return 0;
        int byteLen = textureByteLength(w, h, fmt);
        if (srcPhys + byteLen <= src.length) {
            switch (fmt) {
                case 0x4 -> { decodeRgb565Tiled(src, srcPhys, w, h, outArgb); return count; }
                case 0x5 -> { decodeRgb5a3Tiled(src, srcPhys, w, h, outArgb); return count; }
                case 0x6 -> { decodeRgba8Tiled(src, srcPhys, w, h, outArgb); return count; }
                case 0xE -> { decodeCmprTiled(src, srcPhys, w, h, outArgb); return count; }
                case 0x0 -> { decodeI4Tiled(src, srcPhys, w, h, outArgb); return count; }
                case 0x1 -> { decodeI8Tiled(src, srcPhys, w, h, outArgb); return count; }
                case 0x2 -> { decodeIa4Tiled(src, srcPhys, w, h, outArgb); return count; }
                case 0x3 -> { decodeIa8Tiled(src, srcPhys, w, h, outArgb); return count; }
                case 0x8 -> { decodeCi4Tiled(src, srcPhys, w, h, tlutMem, tlutOff, tlutFmt, outArgb); return count; }
                case 0x9 -> { decodeCi8Tiled(src, srcPhys, w, h, tlutMem, tlutOff, tlutFmt, outArgb); return count; }
                case 0xA -> { decodeCi14x2Tiled(src, srcPhys, w, h, tlutMem, tlutOff, tlutFmt, outArgb); return count; }
                default -> { }
            }
        }
        for (int ty = 0; ty < h; ty++) {
            int row = ty * w;
            for (int tx = 0; tx < w; tx++) {
                outArgb[row + tx] = sampleFlipperTexelBytes(src, srcPhys, w, fmt, tx, ty, tlutMem, tlutOff, tlutFmt);
            }
        }
        return count;
    }

    private static void decodeI4Tiled(byte[] src, int base, int w, int h, int[] out) {
        int tilesX = (w + 7) >>> 3;
        int tilesY = (h + 7) >>> 3;
        int off = base;
        for (int ty = 0; ty < tilesY; ty++) {
            int py0 = ty << 3;
            int maxY = Math.min(8, h - py0);
            for (int tx = 0; tx < tilesX; tx++) {
                int px0 = tx << 3;
                int maxX = Math.min(8, w - px0);
                for (int ly = 0; ly < maxY; ly++) {
                    int dstRow = (py0 + ly) * w + px0;
                    int rOff = off + (ly << 2);
                    for (int lx = 0; lx < maxX; lx += 2) {
                        int b = src[rOff + (lx >>> 1)] & 0xFF;
                        int lum0 = (b >>> 4) * 17;
                        out[dstRow + lx] = (lum0 << 24) | (lum0 << 16) | (lum0 << 8) | lum0;
                        if (lx + 1 < maxX) {
                            int lum1 = (b & 0xF) * 17;
                            out[dstRow + lx + 1] = (lum1 << 24) | (lum1 << 16) | (lum1 << 8) | lum1;
                        }
                    }
                }
                off += 32;
            }
        }
    }

    private static void decodeI8Tiled(byte[] src, int base, int w, int h, int[] out) {
        int tilesX = (w + 7) >>> 3;
        int tilesY = (h + 3) >>> 2;
        int off = base;
        for (int ty = 0; ty < tilesY; ty++) {
            int py0 = ty << 2;
            int maxY = Math.min(4, h - py0);
            for (int tx = 0; tx < tilesX; tx++) {
                int px0 = tx << 3;
                int maxX = Math.min(8, w - px0);
                for (int ly = 0; ly < maxY; ly++) {
                    int dstRow = (py0 + ly) * w + px0;
                    int rOff = off + (ly << 3);
                    for (int lx = 0; lx < maxX; lx++) {
                        int lum = src[rOff + lx] & 0xFF;
                        out[dstRow + lx] = (lum << 24) | (lum << 16) | (lum << 8) | lum;
                    }
                }
                off += 32;
            }
        }
    }

    private static void decodeIa4Tiled(byte[] src, int base, int w, int h, int[] out) {
        int tilesX = (w + 7) >>> 3;
        int tilesY = (h + 3) >>> 2;
        int off = base;
        for (int ty = 0; ty < tilesY; ty++) {
            int py0 = ty << 2;
            int maxY = Math.min(4, h - py0);
            for (int tx = 0; tx < tilesX; tx++) {
                int px0 = tx << 3;
                int maxX = Math.min(8, w - px0);
                for (int ly = 0; ly < maxY; ly++) {
                    int dstRow = (py0 + ly) * w + px0;
                    int rOff = off + (ly << 3);
                    for (int lx = 0; lx < maxX; lx++) {
                        int v8 = src[rOff + lx] & 0xFF;
                        int a = (v8 >>> 4) * 17;
                        int lum = (v8 & 0xF) * 17;
                        out[dstRow + lx] = (a << 24) | (lum << 16) | (lum << 8) | lum;
                    }
                }
                off += 32;
            }
        }
    }

    private static void decodeIa8Tiled(byte[] src, int base, int w, int h, int[] out) {
        int tilesX = (w + 3) >>> 2;
        int tilesY = (h + 3) >>> 2;
        int off = base;
        for (int ty = 0; ty < tilesY; ty++) {
            int py0 = ty << 2;
            int maxY = Math.min(4, h - py0);
            for (int tx = 0; tx < tilesX; tx++) {
                int px0 = tx << 2;
                int maxX = Math.min(4, w - px0);
                for (int ly = 0; ly < maxY; ly++) {
                    int dstRow = (py0 + ly) * w + px0;
                    int rOff = off + (ly << 3);
                    for (int lx = 0; lx < maxX; lx++) {
                        int a = src[rOff + (lx << 1)] & 0xFF;
                        int lum = src[rOff + (lx << 1) + 1] & 0xFF;
                        out[dstRow + lx] = (a << 24) | (lum << 16) | (lum << 8) | lum;
                    }
                }
                off += 32;
            }
        }
    }

    private static void decodeRgb565Tiled(byte[] src, int base, int w, int h, int[] out) {
        int tilesX = (w + 3) >>> 2;
        int tilesY = (h + 3) >>> 2;
        int off = base;
        for (int ty = 0; ty < tilesY; ty++) {
            int py0 = ty << 2;
            int maxY = Math.min(4, h - py0);
            for (int tx = 0; tx < tilesX; tx++) {
                int px0 = tx << 2;
                int maxX = Math.min(4, w - px0);
                for (int ly = 0; ly < maxY; ly++) {
                    int dstRow = (py0 + ly) * w + px0;
                    int rOff = off + (ly << 3);
                    for (int lx = 0; lx < maxX; lx++) {
                        int p = ((src[rOff + (lx << 1)] & 0xFF) << 8) | (src[rOff + (lx << 1) + 1] & 0xFF);
                        out[dstRow + lx] = 0xFF00_0000 | (LUT5[(p >>> 11) & 31] << 16)
                                | (LUT6[(p >>> 5) & 63] << 8) | LUT5[p & 31];
                    }
                }
                off += 32;
            }
        }
    }

    private static void decodeRgb5a3Tiled(byte[] src, int base, int w, int h, int[] out) {
        int tilesX = (w + 3) >>> 2;
        int tilesY = (h + 3) >>> 2;
        int off = base;
        for (int ty = 0; ty < tilesY; ty++) {
            int py0 = ty << 2;
            int maxY = Math.min(4, h - py0);
            for (int tx = 0; tx < tilesX; tx++) {
                int px0 = tx << 2;
                int maxX = Math.min(4, w - px0);
                for (int ly = 0; ly < maxY; ly++) {
                    int dstRow = (py0 + ly) * w + px0;
                    int rOff = off + (ly << 3);
                    for (int lx = 0; lx < maxX; lx++) {
                        int p = ((src[rOff + (lx << 1)] & 0xFF) << 8) | (src[rOff + (lx << 1) + 1] & 0xFF);
                        if ((p & 0x8000) != 0) {
                            out[dstRow + lx] = 0xFF00_0000 | (LUT5[(p >>> 10) & 31] << 16)
                                    | (LUT5[(p >>> 5) & 31] << 8) | LUT5[p & 31];
                        } else {
                            out[dstRow + lx] = (LUT3[(p >>> 12) & 7] << 24)
                                    | (((p >>> 8) & 15) * 17 << 16)
                                    | (((p >>> 4) & 15) * 17 << 8)
                                    | ((p & 15) * 17);
                        }
                    }
                }
                off += 32;
            }
        }
    }

    private static void decodeRgba8Tiled(byte[] src, int base, int w, int h, int[] out) {
        int tilesX = (w + 3) >>> 2;
        int tilesY = (h + 3) >>> 2;
        int off = base;
        for (int ty = 0; ty < tilesY; ty++) {
            int py0 = ty << 2;
            int maxY = Math.min(4, h - py0);
            for (int tx = 0; tx < tilesX; tx++) {
                int px0 = tx << 2;
                int maxX = Math.min(4, w - px0);
                for (int ly = 0; ly < maxY; ly++) {
                    int dstRow = (py0 + ly) * w + px0;
                    int arOff = off + (ly << 3);
                    int gbOff = arOff + 32;
                    for (int lx = 0; lx < maxX; lx++) {
                        int lx2 = lx << 1;
                        out[dstRow + lx] = ((src[arOff + lx2] & 0xFF) << 24)
                                | ((src[arOff + lx2 + 1] & 0xFF) << 16)
                                | ((src[gbOff + lx2] & 0xFF) << 8)
                                | (src[gbOff + lx2 + 1] & 0xFF);
                    }
                }
                off += 64;
            }
        }
    }

    private static void decodeCi4Tiled(byte[] src, int base, int w, int h,
                                       byte[] tlutMem, int tlutOff, int tlutFmt, int[] out) {
        int tilesX = (w + 7) >>> 3;
        int tilesY = (h + 7) >>> 3;
        int off = base;
        for (int ty = 0; ty < tilesY; ty++) {
            int py0 = ty << 3;
            int maxY = Math.min(8, h - py0);
            for (int tx = 0; tx < tilesX; tx++) {
                int px0 = tx << 3;
                int maxX = Math.min(8, w - px0);
                for (int ly = 0; ly < maxY; ly++) {
                    int dstRow = (py0 + ly) * w + px0;
                    int rOff = off + (ly << 2);
                    for (int lx = 0; lx < maxX; lx += 2) {
                        int b = src[rOff + (lx >>> 1)] & 0xFF;
                        out[dstRow + lx] = decodeTlutEntry(tlutMem, tlutOff, tlutFmt, (b >>> 4) & 0xF);
                        if (lx + 1 < maxX) {
                            out[dstRow + lx + 1] = decodeTlutEntry(tlutMem, tlutOff, tlutFmt, b & 0xF);
                        }
                    }
                }
                off += 32;
            }
        }
    }

    private static void decodeCi8Tiled(byte[] src, int base, int w, int h,
                                       byte[] tlutMem, int tlutOff, int tlutFmt, int[] out) {
        int tilesX = (w + 7) >>> 3;
        int tilesY = (h + 3) >>> 2;
        int off = base;
        for (int ty = 0; ty < tilesY; ty++) {
            int py0 = ty << 2;
            int maxY = Math.min(4, h - py0);
            for (int tx = 0; tx < tilesX; tx++) {
                int px0 = tx << 3;
                int maxX = Math.min(8, w - px0);
                for (int ly = 0; ly < maxY; ly++) {
                    int dstRow = (py0 + ly) * w + px0;
                    int rOff = off + (ly << 3);
                    for (int lx = 0; lx < maxX; lx++) {
                        out[dstRow + lx] = decodeTlutEntry(tlutMem, tlutOff, tlutFmt, src[rOff + lx] & 0xFF);
                    }
                }
                off += 32;
            }
        }
    }

    private static void decodeCi14x2Tiled(byte[] src, int base, int w, int h,
                                          byte[] tlutMem, int tlutOff, int tlutFmt, int[] out) {
        int tilesX = (w + 3) >>> 2;
        int tilesY = (h + 3) >>> 2;
        int off = base;
        for (int ty = 0; ty < tilesY; ty++) {
            int py0 = ty << 2;
            int maxY = Math.min(4, h - py0);
            for (int tx = 0; tx < tilesX; tx++) {
                int px0 = tx << 2;
                int maxX = Math.min(4, w - px0);
                for (int ly = 0; ly < maxY; ly++) {
                    int dstRow = (py0 + ly) * w + px0;
                    int rOff = off + (ly << 3);
                    for (int lx = 0; lx < maxX; lx++) {
                        int idx = (((src[rOff + (lx << 1)] & 0xFF) << 8) | (src[rOff + (lx << 1) + 1] & 0xFF)) & 0x3FFF;
                        out[dstRow + lx] = decodeTlutEntry(tlutMem, tlutOff, tlutFmt, idx);
                    }
                }
                off += 32;
            }
        }
    }

    private static void decodeCmprTiled(byte[] src, int base, int w, int h, int[] out) {
        int tilesX = (w + 7) >>> 3;
        int tilesY = (h + 7) >>> 3;
        int tileOff = base;
        for (int ty = 0; ty < tilesY; ty++) {
            int pyTile = ty << 3;
            for (int tx = 0; tx < tilesX; tx++) {
                int pxTile = tx << 3;
                for (int sub = 0; sub < 4; sub++) {
                    int bx = pxTile + ((sub & 1) << 2);
                    int by = pyTile + ((sub & 2) << 1);
                    if (bx >= w || by >= h) continue;
                    int blkOff = tileOff + (sub << 3);
                    int c0 = ((src[blkOff] & 0xFF) << 8) | (src[blkOff + 1] & 0xFF);
                    int c1 = ((src[blkOff + 2] & 0xFF) << 8) | (src[blkOff + 3] & 0xFF);
                    int r0 = LUT5[(c0 >>> 11) & 31], g0 = LUT6[(c0 >>> 5) & 63], b0 = LUT5[c0 & 31];
                    int r1 = LUT5[(c1 >>> 11) & 31], g1 = LUT6[(c1 >>> 5) & 63], b1 = LUT5[c1 & 31];
                    int p0 = 0xFF00_0000 | (r0 << 16) | (g0 << 8) | b0;
                    int p1 = 0xFF00_0000 | (r1 << 16) | (g1 << 8) | b1;
                    int p2, p3;
                    if (c0 > c1) {
                        p2 = 0xFF00_0000 | (((2 * r0 + r1) / 3) << 16) | (((2 * g0 + g1) / 3) << 8) | ((2 * b0 + b1) / 3);
                        p3 = 0xFF00_0000 | (((r0 + 2 * r1) / 3) << 16) | (((g0 + 2 * g1) / 3) << 8) | ((b0 + 2 * b1) / 3);
                    } else {
                        p2 = 0xFF00_0000 | (((r0 + r1) >>> 1) << 16) | (((g0 + g1) >>> 1) << 8) | ((b0 + b1) >>> 1);
                        p3 = 0x0000_0000;
                    }
                    int maxY = Math.min(4, h - by);
                    int maxX = Math.min(4, w - bx);
                    for (int ly = 0; ly < maxY; ly++) {
                        int rowByte = src[blkOff + 4 + ly] & 0xFF;
                        int dstRow = (by + ly) * w + bx;
                        for (int lx = 0; lx < maxX; lx++) {
                            int code = (rowByte >>> (6 - (lx << 1))) & 3;
                            out[dstRow + lx] = switch (code) {
                                case 0 -> p0;
                                case 1 -> p1;
                                case 2 -> p2;
                                default -> p3;
                            };
                        }
                    }
                }
                tileOff += 32;
            }
        }
    }

    /** Computes a fast tile-aligned content hash (including TLUT palette for CI4/CI8/CI14X2) for GPU cache invalidation. */
    public int textureContentHash(int map) {
        return textureContentHash(map, bpRegs);
    }

    public int textureContentHash(int map, int[] bpSnapshot) {
        int m = map & 7;
        int img0 = bpSnapshot[texImage0Reg(m)];
        int img3 = bpSnapshot[texImage3Reg(m)];
        if (img3 == 0) return 0;
        int w = (img0 & 0x3FF) + 1;
        int h = ((img0 >>> 10) & 0x3FF) + 1;
        int fmt = (img0 >>> 20) & 0xF;
        int phys = (img3 & 0x00FF_FFFF) << 5;
        byte[] mem1 = mem.mem1Raw();
        if (phys < 0 || phys >= mem1.length) return 0;
        int levels = mipLevelCount(m, bpSnapshot);
        int chainBytes = textureChainByteLength(w, h, fmt, levels);
        int byteLen = Math.min(mem1.length - phys, Math.max(32, chainBytes));
        long seed = ((long) img0 << 32) ^ Integer.toUnsignedLong(img3) ^ ((long) levels << 56);
        int hash = FastHash.hashBytes32(mem1, phys, byteLen, seed);
        if (fmt == 0x8 || fmt == 0x9 || fmt == 0xA) {
            int tlutReg = bpSnapshot[texTlutReg(m)];
            int tlutOff = (tlutReg & 0x3FF) << 9;
            int palBytes = fmt == 0x8 ? 32 : (fmt == 0x9 ? 512 : 32768);
            if (tlutOff >= 0 && tlutOff < tmemTlut.length) {
                int avail = Math.min(palBytes, tmemTlut.length - tlutOff);
                hash ^= FastHash.hashBytes32(tmemTlut, tlutOff, avail, ((long) tlutReg << 32) ^ hash);
            }
        }
        return hash;
    }

    /** Samples Flipper tiled textures (TX0..TX7) honoring TX_SETMODE0 wrapS/wrapT (CLAMP/REPEAT/MIRROR). */
    private int sampleFlipperTexture(int map, float u, float v) {
        int m = map & 7;
        int img0 = bpRegs[texImage0Reg(m)];
        int img3 = bpRegs[texImage3Reg(m)];
        if (img3 == 0) return 0xFFFF_FFFF;
        int w = (img0 & 0x3FF) + 1;
        int h = ((img0 >>> 10) & 0x3FF) + 1;
        int fmt = (img0 >>> 20) & 0xF;
        int phys = (img3 & 0x00FF_FFFF) << 5;
        int mode0 = bpRegs[texMode0Reg(m)];
        int wrapS = mode0 & 3;
        int wrapT = (mode0 >>> 2) & 3;
        int tx = applyWrapCoord((int) Math.floor(u * w), w, wrapS);
        int ty = applyWrapCoord((int) Math.floor(v * h), h, wrapT);
        int tlutReg = bpRegs[texTlutReg(m)];
        int tlutOff = (tlutReg & 0x3FF) << 9;
        int tlutFmt = (tlutReg >>> 10) & 3;
        return sampleFlipperTexelBytes(mem.mem1Raw(), phys, w, fmt, tx, ty, tmemTlut, tlutOff, tlutFmt);
    }

    private static int applyWrapCoord(int coord, int size, int wrapMode) {
        if (size <= 1) return 0;
        return switch (wrapMode) {
            case 0 -> Math.max(0, Math.min(size - 1, coord)); // CLAMP
            case 2 -> { // MIRROR
                int period = size * 2;
                int m = Math.floorMod(coord, period);
                yield m < size ? m : (period - 1 - m);
            }
            default -> Math.floorMod(coord, size); // REPEAT
        };
    }

    private static int readU8Safe(byte[] buf, int off) {
        return (off >= 0 && off < buf.length) ? (buf[off] & 0xFF) : 0;
    }

    private static int readBe16Safe(byte[] buf, int off) {
        if (off < 0 || off + 1 >= buf.length) return 0;
        return ((buf[off] & 0xFF) << 8) | (buf[off + 1] & 0xFF);
    }

    private static int decodeTlutEntry(byte[] tlutMem, int tlutOff, int tlutFmt, int index) {
        if (tlutMem == null) return 0xFFFF_FFFF;
        int entry = readBe16Safe(tlutMem, tlutOff + (index << 1));
        return switch (tlutFmt & 3) {
            case 0 -> { // IA8: hi=A, lo=I
                int a = (entry >>> 8) & 0xFF;
                int lum = entry & 0xFF;
                yield (a << 24) | (lum << 16) | (lum << 8) | lum;
            }
            case 1 -> { // RGB565
                int r = ((entry >>> 11) & 31) * 255 / 31;
                int g = ((entry >>> 5) & 63) * 255 / 63;
                int b = (entry & 31) * 255 / 31;
                yield 0xFF00_0000 | (r << 16) | (g << 8) | b;
            }
            case 2 -> { // RGB5A3
                if ((entry & 0x8000) != 0) {
                    int r = ((entry >>> 10) & 31) * 255 / 31;
                    int g = ((entry >>> 5) & 31) * 255 / 31;
                    int b = (entry & 31) * 255 / 31;
                    yield 0xFF00_0000 | (r << 16) | (g << 8) | b;
                } else {
                    int a = ((entry >>> 12) & 7) * 255 / 7;
                    int r = ((entry >>> 8) & 15) * 17;
                    int g = ((entry >>> 4) & 15) * 17;
                    int b = (entry & 15) * 17;
                    yield (a << 24) | (r << 16) | (g << 8) | b;
                }
            }
            default -> 0xFFFF_FFFF;
        };
    }

    private static int sampleFlipperTexelBytes(byte[] src, int basePhys, int w, int fmt, int tx, int ty,
                                               byte[] tlutMem, int tlutOff, int tlutFmt) {
        return switch (fmt) {
            case 0x0 -> { // I4 (8×8 tiles, 32 B/tile, 4-bit intensity replicated to RGBA per YAGCD)
                int tile = (ty / 8) * ((w + 7) / 8) + (tx / 8);
                int off = basePhys + tile * 32 + (ty & 7) * 4 + ((tx & 7) >>> 1);
                int b = readU8Safe(src, off);
                int lum = (((tx & 1) == 0 ? (b >>> 4) : (b & 0xF)) * 17) & 0xFF;
                yield (lum << 24) | (lum << 16) | (lum << 8) | lum;
            }
            case 0x1 -> { // I8 (8×4 tiles, 32 B/tile, 8-bit intensity replicated to RGBA per YAGCD)
                int tile = (ty / 4) * ((w + 7) / 8) + (tx / 8);
                int off = basePhys + tile * 32 + (ty & 3) * 8 + (tx & 7);
                int lum = readU8Safe(src, off);
                yield (lum << 24) | (lum << 16) | (lum << 8) | lum;
            }
            case 0x2 -> { // IA4 (8×4 tiles, 32 B/tile: hi nibble alpha, lo nibble intensity)
                int tile = (ty / 4) * ((w + 7) / 8) + (tx / 8);
                int off = basePhys + tile * 32 + (ty & 3) * 8 + (tx & 7);
                int v8 = readU8Safe(src, off);
                int a = ((v8 >>> 4) & 0xF) * 17;
                int lum = (v8 & 0xF) * 17;
                yield (a << 24) | (lum << 16) | (lum << 8) | lum;
            }
            case 0x3 -> { // IA8 (4×4 tiles, 32 B/tile: byte0=A, byte1=I)
                int tile = (ty / 4) * ((w + 3) / 4) + (tx / 4);
                int off = basePhys + tile * 32 + ((ty & 3) * 4 + (tx & 3)) * 2;
                int a = readU8Safe(src, off);
                int lum = readU8Safe(src, off + 1);
                yield (a << 24) | (lum << 16) | (lum << 8) | lum;
            }
            case 0x4 -> { // RGB565 (4×4 tiles, 32 B/tile)
                int tile = (ty / 4) * ((w + 3) / 4) + (tx / 4);
                int off = basePhys + tile * 32 + ((ty & 3) * 4 + (tx & 3)) * 2;
                int p = readBe16Safe(src, off);
                int r = ((p >>> 11) & 31) * 255 / 31;
                int g = ((p >>> 5) & 63) * 255 / 63;
                int b = (p & 31) * 255 / 31;
                yield 0xFF00_0000 | (r << 16) | (g << 8) | b;
            }
            case 0x5 -> { // RGB5A3 (4×4 tiles, 32 B/tile)
                int tile = (ty / 4) * ((w + 3) / 4) + (tx / 4);
                int off = basePhys + tile * 32 + ((ty & 3) * 4 + (tx & 3)) * 2;
                int p = readBe16Safe(src, off);
                if ((p & 0x8000) != 0) {
                    int r = ((p >>> 10) & 31) * 255 / 31;
                    int g = ((p >>> 5) & 31) * 255 / 31;
                    int b = (p & 31) * 255 / 31;
                    yield 0xFF00_0000 | (r << 16) | (g << 8) | b;
                } else {
                    int a = ((p >>> 12) & 7) * 255 / 7;
                    int r = ((p >>> 8) & 15) * 17;
                    int g = ((p >>> 4) & 15) * 17;
                    int b = (p & 15) * 17;
                    yield (a << 24) | (r << 16) | (g << 8) | b;
                }
            }
            case 0x6 -> { // RGBA8 (4×4 tiles, 64 B/tile: 32 B AR + 32 B GB)
                int tile = (ty / 4) * ((w + 3) / 4) + (tx / 4);
                int tileOff = basePhys + tile * 64;
                int inTile = ((ty & 3) * 4 + (tx & 3)) * 2;
                int a = readU8Safe(src, tileOff + inTile);
                int r = readU8Safe(src, tileOff + inTile + 1);
                int g = readU8Safe(src, tileOff + 32 + inTile);
                int b = readU8Safe(src, tileOff + 32 + inTile + 1);
                yield (a << 24) | (r << 16) | (g << 8) | b;
            }
            case 0x8 -> { // CI4 (8×8 tiles, 32 B/tile, 4-bit palette index into TLUT)
                int tile = (ty / 8) * ((w + 7) / 8) + (tx / 8);
                int off = basePhys + tile * 32 + (ty & 7) * 4 + ((tx & 7) >>> 1);
                int b = readU8Safe(src, off);
                int idx = (tx & 1) == 0 ? ((b >>> 4) & 0xF) : (b & 0xF);
                yield decodeTlutEntry(tlutMem, tlutOff, tlutFmt, idx);
            }
            case 0x9 -> { // CI8 (8×4 tiles, 32 B/tile, 8-bit palette index into TLUT)
                int tile = (ty / 4) * ((w + 7) / 8) + (tx / 8);
                int off = basePhys + tile * 32 + (ty & 3) * 8 + (tx & 7);
                int idx = readU8Safe(src, off);
                yield decodeTlutEntry(tlutMem, tlutOff, tlutFmt, idx);
            }
            case 0xA -> { // CI14X2 (4×4 tiles, 32 B/tile, 14-bit palette index into TLUT)
                int tile = (ty / 4) * ((w + 3) / 4) + (tx / 4);
                int off = basePhys + tile * 32 + ((ty & 3) * 4 + (tx & 3)) * 2;
                int idx = readBe16Safe(src, off) & 0x3FFF;
                yield decodeTlutEntry(tlutMem, tlutOff, tlutFmt, idx);
            }
            case 0xE -> { // CMPR / S3TC DXT1 (8×8 tiles of four 4×4 sub-blocks, 32 B/tile)
                int tile = (ty / 8) * ((w + 7) / 8) + (tx / 8);
                int sub = (((ty & 4) >>> 2) << 1) | ((tx & 4) >>> 2);
                int blkOff = basePhys + tile * 32 + sub * 8;
                int c0 = readBe16Safe(src, blkOff);
                int c1 = readBe16Safe(src, blkOff + 2);
                int rowByte = readU8Safe(src, blkOff + 4 + (ty & 3));
                int code = (rowByte >>> (6 - (tx & 3) * 2)) & 3;
                int r0 = ((c0 >>> 11) & 31) * 255 / 31, g0 = ((c0 >>> 5) & 63) * 255 / 63, b0 = (c0 & 31) * 255 / 31;
                int r1 = ((c1 >>> 11) & 31) * 255 / 31, g1 = ((c1 >>> 5) & 63) * 255 / 63, b1 = (c1 & 31) * 255 / 31;
                yield switch (code) {
                    case 0 -> 0xFF00_0000 | (r0 << 16) | (g0 << 8) | b0;
                    case 1 -> 0xFF00_0000 | (r1 << 16) | (g1 << 8) | b1;
                    case 2 -> c0 > c1
                            ? (0xFF00_0000 | (((2 * r0 + r1) / 3) << 16) | (((2 * g0 + g1) / 3) << 8) | ((2 * b0 + b1) / 3))
                            : (0xFF00_0000 | (((r0 + r1) >>> 1) << 16) | (((g0 + g1) >>> 1) << 8) | ((b0 + b1) >>> 1));
                    default -> c0 > c1
                            ? (0xFF00_0000 | (((r0 + 2 * r1) / 3) << 16) | (((g0 + 2 * g1) / 3) << 8) | ((b0 + 2 * b1) / 3))
                            : 0x0000_0000;
                };
            }
            default -> 0xFFFF_FFFF;
        };
    }

    // ---- EFB -> XFB and EFB -> Texture Copy (BP 0x52) ----

    private void executeEfbCopy(int copyCtrl) {
        long copyStartNs = System.nanoTime();
        boolean copyToXfb = (copyCtrl & (1 << 14)) != 0;
        boolean clearEfb = (copyCtrl & (1 << 11)) != 0;
        boolean halfScale = (copyCtrl & (1 << 10)) != 0;
        int copyFmt = ((copyCtrl >>> 4) & 7) | (((copyCtrl >>> 3) & 1) << 3);
        int srcTL = bpRegs[0x49];
        int srcWH = bpRegs[0x4A];
        int sx = srcTL & 0x3FF;
        int sy = (srcTL >>> 10) & 0x3FF;
        int sw = Math.min(EFB_WIDTH - sx, (srcWH & 0x3FF) + 1);
        int sh = Math.min(EFB_HEIGHT - sy, ((srcWH >>> 10) & 0x3FF) + 1);
        int dstPhys = (bpRegs[0x4B] & 0x00FF_FFFF) << 5;

        DeveloperDiagnostics.Collector diag = diagnostics;
        if (diag != null && diag.isEnabled()) {
            diag.recordCall("GC-BP", copyToXfb ? "EFB_TO_XFB(0x52)" : "EFB_TO_TEX(0x52)",
                    String.format("dst=0x%08X %dx%d fmt=%d half=%b clear=%b",
                            dstPhys, sw, sh, copyFmt, halfScale, clearEfb),
                    false);
        }

        if (copyToXfb && dstPhys > 0 && dstPhys < GameCubeMemory.MEM1_SIZE && sw > 1 && sh > 0) {
            if (glBackend != null && glBackend.copyEfbToXfbGpu(dstPhys, sx, sy, sw, sh)) {
                glEfbDirty = false;
                efbCopies++;
            } else {
                if (glBackend != null && glEfbDirty) {
                    glBackend.readEfbArgb(efbColor, EFB_WIDTH, EFB_HEIGHT);
                    glEfbDirty = false;
                }
                int strideBytes = Math.max(sw * 2, (bpRegs[0x4D] & 0x3FF) * 32);
                byte[] mem1 = mem.mem1Raw();
                for (int y = 0; y < sh; y++) {
                    int srcRow = (sy + y) * EFB_WIDTH + sx;
                    int dstRow = dstPhys + y * strideBytes;
                    if (dstRow + sw * 2 > mem1.length) break;
                    for (int x = 0; x + 1 < sw; x += 2) {
                        int p0 = efbColor[srcRow + x];
                        int p1 = efbColor[srcRow + x + 1];
                        int r0 = (p0 >>> 16) & 0xFF, g0 = (p0 >>> 8) & 0xFF, b0 = p0 & 0xFF;
                        int r1 = (p1 >>> 16) & 0xFF, g1 = (p1 >>> 8) & 0xFF, b1 = p1 & 0xFF;
                        int y0 = clamp255(((66 * r0 + 129 * g0 + 25 * b0 + 128) >> 8) + 16);
                        int y1 = clamp255(((66 * r1 + 129 * g1 + 25 * b1 + 128) >> 8) + 16);
                        int rAvg = (r0 + r1) >> 1, gAvg = (g0 + g1) >> 1, bAvg = (b0 + b1) >> 1;
                        int cb = clamp255(((-38 * rAvg - 74 * gAvg + 112 * bAvg + 128) >> 8) + 128);
                        int cr = clamp255(((112 * rAvg - 94 * gAvg - 18 * bAvg + 128) >> 8) + 128);
                        int off = dstRow + x * 2;
                        mem1[off] = (byte) y0;
                        mem1[off + 1] = (byte) cb;
                        mem1[off + 2] = (byte) y1;
                        mem1[off + 3] = (byte) cr;
                    }
                }
                efbCopies++;
            }
        } else if (!copyToXfb && dstPhys > 0 && dstPhys < GameCubeMemory.MEM1_SIZE && sw > 0 && sh > 0) {
            // EFB -> Texture copy: capture current EFB pixels and encode in Flipper tiled format into MEM1
            if (glBackend != null && glEfbDirty) {
                glBackend.readEfbArgb(efbColor, EFB_WIDTH, EFB_HEIGHT);
                glEfbDirty = false;
            }
            boolean intensityFmt = (copyCtrl & (1 << 15)) != 0;
            int writtenBytes = encodeEfbToTexture(dstPhys, sx, sy, sw, sh, copyFmt, intensityFmt, halfScale);
            if (writtenBytes > 0) {
                mem.notifyBulkMem1Write(dstPhys, writtenBytes);
            }
            efbToTexCopies++;
            texInvalidationGen++;
        }

        if (clearEfb) {
            int clearAr = bpRegs[0x4F];
            int clearGb = bpRegs[0x50];
            int clearZ = bpRegs[0x51] & 0x00FF_FFFF;
            int clearArgb = (((clearAr >>> 8) & 0xFF) << 24) | ((clearAr & 0xFF) << 16)
                    | (((clearGb >>> 8) & 0xFF) << 8) | (clearGb & 0xFF);
            if (glBackend != null) {
                if (copyToXfb || (sx == 0 && sy == 0 && sw >= EFB_WIDTH && sh >= 480)) {
                    glBackend.clearEfb(clearArgb, clearZ);
                } else {
                    glBackend.clearEfbRect(clearArgb, clearZ, sx, sy, sw, sh);
                }
                glEfbDirty = true;
            } else {
                if (copyToXfb || (sx == 0 && sy == 0 && sw >= EFB_WIDTH && sh >= 480)) {
                    Arrays.fill(efbColor, clearArgb);
                    Arrays.fill(efbDepth, clearZ);
                } else {
                    for (int y = sy; y < Math.min(EFB_HEIGHT, sy + sh); y++) {
                        int rowStart = y * EFB_WIDTH + sx;
                        int rowEnd = Math.min(y * EFB_WIDTH + EFB_WIDTH, rowStart + sw);
                        Arrays.fill(efbColor, rowStart, rowEnd, clearArgb);
                        Arrays.fill(efbDepth, rowStart, rowEnd, clearZ);
                    }
                }
            }
        }
        efbCopyNanos += System.nanoTime() - copyStartNs;
    }

    /**
     * Encodes a rectangular EFB region into Flipper tiled texture layout in MEM1 (BP 0x52 EFB_TO_TEX),
     * supporting all 13 GX_TF/GX_CTF formats (0x0..0xC), intensity conversion (bit 15), 2×2 box downscale
     * (bit 10), and custom destination tile-row stride (BP 0x4D). Returns bytes spanned in MEM1.
     */
    private int encodeEfbToTexture(int dstPhys, int sx, int sy, int sw, int sh,
                                   int copyFmt, boolean intensityFmt, boolean halfScale) {
        int outW = halfScale ? Math.max(1, sw >>> 1) : sw;
        int outH = halfScale ? Math.max(1, sh >>> 1) : sh;
        int step = halfScale ? 2 : 1;
        byte[] mem1 = mem.mem1Raw();
        int tileW, tileH, tileBytes;
        switch (copyFmt) {
            case 0x0 -> { tileW = 8; tileH = 8; tileBytes = 32; } // R4 / I4
            case 0x1, 0x2, 0x7, 0x8, 0x9, 0xA -> { tileW = 8; tileH = 4; tileBytes = 32; } // I8, IA4, A8, R8, G8, B8
            case 0x6 -> { tileW = 4; tileH = 4; tileBytes = 64; } // RGBA8
            default -> { tileW = 4; tileH = 4; tileBytes = 32; }  // IA8, RGB565, RGB5A3, RG8, GB8
        }
        int tilesX = (outW + tileW - 1) / tileW;
        int tilesY = (outH + tileH - 1) / tileH;
        int minRowStride = tilesX * tileBytes;
        int bpStride = (bpRegs[0x4D] & 0x3FF) * 32;
        int rowStride = bpStride >= minRowStride ? bpStride : minRowStride;

        for (int ty = 0; ty < outH; ty++) {
            int ey0 = Math.min(EFB_HEIGHT - 1, sy + ty * step);
            int ey1 = halfScale ? Math.min(EFB_HEIGHT - 1, ey0 + 1) : ey0;
            int efbRow0 = ey0 * EFB_WIDTH;
            int efbRow1 = ey1 * EFB_WIDTH;
            int tileRowBase = dstPhys + (ty / tileH) * rowStride;
            int ly = ty & (tileH - 1);
            for (int tx = 0; tx < outW; tx++) {
                int ex0 = Math.min(EFB_WIDTH - 1, sx + tx * step);
                int a, r, g, b;
                if (halfScale) {
                    int ex1 = Math.min(EFB_WIDTH - 1, ex0 + 1);
                    int p00 = efbColor[efbRow0 + ex0];
                    int p10 = efbColor[efbRow0 + ex1];
                    int p01 = efbColor[efbRow1 + ex0];
                    int p11 = efbColor[efbRow1 + ex1];
                    a = (((p00 >>> 24) & 0xFF) + ((p10 >>> 24) & 0xFF) + ((p01 >>> 24) & 0xFF) + ((p11 >>> 24) & 0xFF) + 2) >>> 2;
                    r = (((p00 >>> 16) & 0xFF) + ((p10 >>> 16) & 0xFF) + ((p01 >>> 16) & 0xFF) + ((p11 >>> 16) & 0xFF) + 2) >>> 2;
                    g = (((p00 >>> 8) & 0xFF) + ((p10 >>> 8) & 0xFF) + ((p01 >>> 8) & 0xFF) + ((p11 >>> 8) & 0xFF) + 2) >>> 2;
                    b = ((p00 & 0xFF) + (p10 & 0xFF) + (p01 & 0xFF) + (p11 & 0xFF) + 2) >>> 2;
                } else {
                    int argb = efbColor[efbRow0 + ex0];
                    a = (argb >>> 24) & 0xFF;
                    r = (argb >>> 16) & 0xFF;
                    g = (argb >>> 8) & 0xFF;
                    b = argb & 0xFF;
                }
                int lum = (66 * r + 129 * g + 25 * b + 128) >>> 8;
                int tileOff = tileRowBase + (tx / tileW) * tileBytes;
                int lx = tx & (tileW - 1);
                switch (copyFmt) {
                    case 0x0 -> { // R4 / I4 (8×8, 32 B)
                        int v = ((intensityFmt ? lum : r) >>> 4) & 0xF;
                        int off = tileOff + (ly << 2) + (lx >>> 1);
                        if (off < mem1.length) {
                            int cur = mem1[off] & 0xFF;
                            mem1[off] = (byte) ((lx & 1) == 0 ? ((v << 4) | (cur & 0xF)) : ((cur & 0xF0) | v));
                        }
                    }
                    case 0x1 -> { // R8_1 / I8 (8×4, 32 B)
                        int off = tileOff + (ly << 3) + lx;
                        if (off < mem1.length) mem1[off] = (byte) (intensityFmt ? lum : r);
                    }
                    case 0x2 -> { // RA4 / IA4 (8×4, 32 B)
                        int off = tileOff + (ly << 3) + lx;
                        if (off < mem1.length) mem1[off] = (byte) (((a >>> 4) << 4) | (((intensityFmt ? lum : r) >>> 4) & 0xF));
                    }
                    case 0x3 -> { // RA8 / IA8 (4×4, 32 B)
                        int off = tileOff + ((ly << 2) + lx) * 2;
                        if (off + 1 < mem1.length) {
                            mem1[off] = (byte) a;
                            mem1[off + 1] = (byte) (intensityFmt ? lum : r);
                        }
                    }
                    case 0x4 -> { // RGB565 (4×4, 32 B)
                        int off = tileOff + ((ly << 2) + lx) * 2;
                        int p = ((r >>> 3) << 11) | ((g >>> 2) << 5) | (b >>> 3);
                        if (off + 1 < mem1.length) {
                            mem1[off] = (byte) (p >>> 8);
                            mem1[off + 1] = (byte) p;
                        }
                    }
                    case 0x5 -> { // RGB5A3 (4×4, 32 B)
                        int off = tileOff + ((ly << 2) + lx) * 2;
                        int p = (a >= 0xE0)
                                ? (0x8000 | ((r >>> 3) << 10) | ((g >>> 3) << 5) | (b >>> 3))
                                : (((a >>> 5) << 12) | ((r >>> 4) << 8) | ((g >>> 4) << 4) | (b >>> 4));
                        if (off + 1 < mem1.length) {
                            mem1[off] = (byte) (p >>> 8);
                            mem1[off + 1] = (byte) p;
                        }
                    }
                    case 0x6 -> { // RGBA8 (4×4, 64 B: 32 B AR + 32 B GB)
                        int inTile = ((ly << 2) + lx) * 2;
                        if (tileOff + 32 + inTile + 1 < mem1.length) {
                            mem1[tileOff + inTile] = (byte) a;
                            mem1[tileOff + inTile + 1] = (byte) r;
                            mem1[tileOff + 32 + inTile] = (byte) g;
                            mem1[tileOff + 32 + inTile + 1] = (byte) b;
                        }
                    }
                    case 0x7 -> { // A8 (8×4, 32 B)
                        int off = tileOff + (ly << 3) + lx;
                        if (off < mem1.length) mem1[off] = (byte) a;
                    }
                    case 0x8 -> { // R8 (8×4, 32 B)
                        int off = tileOff + (ly << 3) + lx;
                        if (off < mem1.length) mem1[off] = (byte) r;
                    }
                    case 0x9 -> { // G8 (8×4, 32 B)
                        int off = tileOff + (ly << 3) + lx;
                        if (off < mem1.length) mem1[off] = (byte) g;
                    }
                    case 0xA -> { // B8 (8×4, 32 B)
                        int off = tileOff + (ly << 3) + lx;
                        if (off < mem1.length) mem1[off] = (byte) b;
                    }
                    case 0xB -> { // RG8 (4×4, 32 B: byte0=R, byte1=G)
                        int off = tileOff + ((ly << 2) + lx) * 2;
                        if (off + 1 < mem1.length) {
                            mem1[off] = (byte) r;
                            mem1[off + 1] = (byte) g;
                        }
                    }
                    case 0xC -> { // GB8 (4×4, 32 B: byte0=G, byte1=B)
                        int off = tileOff + ((ly << 2) + lx) * 2;
                        if (off + 1 < mem1.length) {
                            mem1[off] = (byte) g;
                            mem1[off + 1] = (byte) b;
                        }
                    }
                    default -> { // Fallback RGBA8
                        int inTile = ((ly << 2) + lx) * 2;
                        if (tileOff + 32 + inTile + 1 < mem1.length) {
                            mem1[tileOff + inTile] = (byte) a;
                            mem1[tileOff + inTile + 1] = (byte) r;
                            mem1[tileOff + 32 + inTile] = (byte) g;
                            mem1[tileOff + 32 + inTile + 1] = (byte) b;
                        }
                    }
                }
            }
        }
        return tilesY * rowStride;
    }

    // ---- Low-level decoding helpers ----

    private static float readBufAttr(byte[] buf, int base, int fmt, int frac, int elem) {
        float scale = frac == 0 ? 1.0f : (float) Math.scalb(1.0, -frac);
        return switch (fmt) {
            case 0 -> (buf[base + elem] & 0xFF) * scale;
            case 1 -> buf[base + elem] * scale;
            case 2 -> (readBe16(buf, base + elem * 2) & 0xFFFF) * scale;
            case 3 -> ((short) readBe16(buf, base + elem * 2)) * scale;
            default -> Float.intBitsToFloat(readBe32(buf, base + elem * 4));
        };
    }

    private float readMemAttr(int addr, int fmt, int frac, int elem) {
        float scale = frac == 0 ? 1.0f : (float) Math.scalb(1.0, -frac);
        return switch (fmt) {
            case 0 -> (mem.read8(addr + elem) & 0xFF) * scale;
            case 1 -> ((byte) mem.read8(addr + elem)) * scale;
            case 2 -> (mem.read16(addr + elem * 2) & 0xFFFF) * scale;
            case 3 -> ((short) mem.read16(addr + elem * 2)) * scale;
            default -> Float.intBitsToFloat(mem.read32(addr + elem * 4));
        };
    }

    private static int readBufColor(byte[] buf, int p, int fmt) {
        return switch (fmt) {
            case 0 -> { // RGB565
                int v = readBe16(buf, p) & 0xFFFF;
                yield 0xFF00_0000 | (((v >>> 11) & 31) * 255 / 31 << 16)
                        | (((v >>> 5) & 63) * 255 / 63 << 8) | ((v & 31) * 255 / 31);
            }
            case 1 -> 0xFF00_0000 | ((buf[p] & 0xFF) << 16) | ((buf[p + 1] & 0xFF) << 8) | (buf[p + 2] & 0xFF); // RGB8
            case 3 -> { // RGBA4
                int v = readBe16(buf, p) & 0xFFFF;
                yield (((v & 15) * 17) << 24) | ((((v >>> 12) & 15) * 17) << 16)
                        | ((((v >>> 8) & 15) * 17) << 8) | (((v >>> 4) & 15) * 17);
            }
            default -> { // RGBA8 / RGBX8
                int r = buf[p] & 0xFF, g = buf[p + 1] & 0xFF, b = buf[p + 2] & 0xFF, a = buf[p + 3] & 0xFF;
                yield ((fmt == 2 ? 0xFF : a) << 24) | (r << 16) | (g << 8) | b;
            }
        };
    }

    private int readMemColor(int addr, int fmt) {
        int r = mem.read8(addr), g = mem.read8(addr + 1), b = mem.read8(addr + 2), a = mem.read8(addr + 3);
        return ((fmt == 1 || fmt == 2 ? 0xFF : a) << 24) | (r << 16) | (g << 8) | b;
    }

    private int readFifoBe16(int pos) {
        return ((fifo[pos] & 0xFF) << 8) | (fifo[pos + 1] & 0xFF);
    }

    private int readFifoBe32(int pos) {
        return ((fifo[pos] & 0xFF) << 24) | ((fifo[pos + 1] & 0xFF) << 16)
                | ((fifo[pos + 2] & 0xFF) << 8) | (fifo[pos + 3] & 0xFF);
    }

    private float xfFloat(int idx) { return Float.intBitsToFloat(xfRegs[idx]); }
    private void setXfFloat(int idx, float v) { xfRegs[idx] = Float.floatToRawIntBits(v); }

    private static boolean compareDepth(int src, int dst, int func) {
        return switch (func) {
            case 0 -> false;
            case 1 -> src < dst;
            case 2 -> src == dst;
            case 3 -> src <= dst;
            case 4 -> src > dst;
            case 5 -> src != dst;
            case 6 -> src >= dst;
            default -> true;
        };
    }

    private static int blendFlipper(int src, int dst, int srcFactor, int dstFactor, boolean subtract) {
        int sa = (src >>> 24) & 0xFF, sr = (src >>> 16) & 0xFF, sg = (src >>> 8) & 0xFF, sb = src & 0xFF;
        int da = (dst >>> 24) & 0xFF, dr = (dst >>> 16) & 0xFF, dg = (dst >>> 8) & 0xFF, db = dst & 0xFF;
        int sfr = blendFactorComp(srcFactor, true, sr, sg, sb, sa, dr, dg, db, da, 0);
        int sfg = blendFactorComp(srcFactor, true, sr, sg, sb, sa, dr, dg, db, da, 1);
        int sfb = blendFactorComp(srcFactor, true, sr, sg, sb, sa, dr, dg, db, da, 2);
        int dfr = blendFactorComp(dstFactor, false, sr, sg, sb, sa, dr, dg, db, da, 0);
        int dfg = blendFactorComp(dstFactor, false, sr, sg, sb, sa, dr, dg, db, da, 1);
        int dfb = blendFactorComp(dstFactor, false, sr, sg, sb, sa, dr, dg, db, da, 2);
        int tr = (sr * sfr) / 255, tg = (sg * sfg) / 255, tb = (sb * sfb) / 255;
        int ur = (dr * dfr) / 255, ug = (dg * dfg) / 255, ub = (db * dfb) / 255;
        int r = clamp255(subtract ? (ur - tr) : (tr + ur));
        int g = clamp255(subtract ? (ug - tg) : (tg + ug));
        int b = clamp255(subtract ? (ub - tb) : (tb + ub));
        return (sa << 24) | (r << 16) | (g << 8) | b;
    }

    private static int blendFactorComp(int code, boolean isSrc,
                                       int sr, int sg, int sb, int sa,
                                       int dr, int dg, int db, int da, int ch) {
        return switch (code & 7) {
            case 0 -> 0;
            case 1 -> 255;
            case 2 -> isSrc ? (ch == 0 ? dr : (ch == 1 ? dg : db)) : (ch == 0 ? sr : (ch == 1 ? sg : sb));
            case 3 -> 255 - (isSrc ? (ch == 0 ? dr : (ch == 1 ? dg : db)) : (ch == 0 ? sr : (ch == 1 ? sg : sb)));
            case 4 -> sa;
            case 5 -> 255 - sa;
            case 6 -> da;
            default -> 255 - da;
        };
    }

    private static int clamp255(int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }
}
