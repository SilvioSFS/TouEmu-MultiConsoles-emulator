// SPDX-License-Identifier: MIT
package org.emu.n3ds;

import org.emu.core.DeveloperDiagnostics;
import org.emu.core.StateCodec;

import java.util.Arrays;

/**
 * Clean-room Nintendo 3DS DMP PICA200 GPU software renderer and GSP command processor,
 * built strictly from public 3dbrew GPU/GSP/TEV/Morton specifications.
 * Supports GSP DMA/MemoryFill/DisplayTransfer/SubmitCmdList, PICA200 vertex attributes,
 * 8×8 Morton tiled textures, 6-stage TEV color/alpha combiners, depth testing, alpha blending,
 * dual LCD presentation and optional Stereoscopic 3D (Off, Anaglyph, Side-by-Side).
 */
public final class Pica200Gpu {
    public enum Stereo3DMode {
        OFF("Desligado"),
        ANAGLYPH("Anaglifo (vermelho/ciano)"),
        SIDE_BY_SIDE("Lado a lado (SBS)");

        private final String label;
        Stereo3DMode(String label) { this.label = label; }
        public String label() { return label; }
    }

    // PICA200 internal register indices (0x000..0x3FF)
    private static final int REG_VIEWPORT_WIDTH = 0x041;
    private static final int REG_VIEWPORT_HEIGHT = 0x043;
    private static final int REG_VIEWPORT_DEPTH_RANGE = 0x04D;
    private static final int REG_VIEWPORT_DEPTH_NEAR = 0x04E;
    private static final int REG_VIEWPORT_XY = 0x068;

    private static final int REG_TEXUNIT_CFG = 0x080;
    private static final int REG_TEX0_DIM = 0x082;
    private static final int REG_TEX0_PARAM = 0x083;
    private static final int REG_TEX0_ADDR1 = 0x085;
    private static final int REG_TEX0_TYPE = 0x08E;

    private static final int REG_COLOR_OP = 0x101;
    private static final int REG_DEPTH_TEST = 0x107;
    private static final int REG_COLOR_FORMAT = 0x117;
    private static final int REG_DEPTH_LOC = 0x11C;
    private static final int REG_COLOR_LOC = 0x11D;
    private static final int REG_FB_DIM = 0x11E;

    private static final int REG_VTX_BASE = 0x200;
    private static final int REG_VTX_FMT_LO = 0x201;
    private static final int REG_VTX_FMT_HI = 0x202;
    private static final int REG_VTX_BUF0_OFF = 0x203;
    private static final int REG_VTX_BUF0_ATTR_LO = 0x204;
    private static final int REG_VTX_BUF0_ATTR_HI = 0x205;
    private static final int REG_INDEX_BUF = 0x227;
    private static final int REG_NUM_VERTICES = 0x228;
    private static final int REG_VERTEX_OFFSET = 0x22A;
    private static final int REG_DRAW_ARRAYS = 0x22E;
    private static final int REG_DRAW_ELEMENTS = 0x22F;
    private static final int REG_PRIM_CONFIG = 0x25E;

    // 8×8 Morton Z-order lookup table (x,y in 0..7 -> tile index 0..63)
    private static final int[] MORTON_LUT = new int[64];
    static {
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                int m = ((x & 1)) | ((y & 1) << 1)
                        | ((x & 2) << 1) | ((y & 2) << 2)
                        | ((x & 4) << 2) | ((y & 4) << 3);
                MORTON_LUT[(y << 3) | x] = m;
            }
        }
    }

    private final N3dsMemory mem;
    private final int[] regs = new int[0x400];
    private final Pica200VertexShader vsh = new Pica200VertexShader();
    private final float[][] fixedAttrs = new float[16][4];
    private final float[][] attrScratch = new float[16][4];
    private final float[][] immAttrScratch = new float[16][4];
    private int fixedAttrIdx;
    private final int[] fixedAttrBuf = new int[3];
    private int fixedAttrWordPos;
    private int immAttrIdx;
    private int immVertCount;
    // Internal 24-bit depth buffer sized up to 512×512 (reused with zero allocations)
    private final int[] depthBuf = new int[512 * 512];
    // Scratch vertex arrays for triangle assembly (max 4096 vertices per draw call)
    private static final int MAX_VERTS = 4096;
    private final float[] vx = new float[MAX_VERTS];
    private final float[] vy = new float[MAX_VERTS];
    private final float[] vz = new float[MAX_VERTS];
    private final float[] vw = new float[MAX_VERTS];
    private final float[] vr = new float[MAX_VERTS];
    private final float[] vg = new float[MAX_VERTS];
    private final float[] vb = new float[MAX_VERTS];
    private final float[] va = new float[MAX_VERTS];
    private final float[] vu = new float[MAX_VERTS];
    private final float[] vv = new float[MAX_VERTS];

    private Stereo3DMode stereoMode = Stereo3DMode.OFF;
    private int drawCallCount;
    private int trianglesDrawn;
    private int cmdListsProcessed;
    private int memFillCount;
    private int displayTransferCount;
    private boolean timingEnabled;
    private long renderNanos;
    private long v2RenderNanos;
    private long displayTransferNanos;
    // Reusable scratch buffer for GSP RequestDma / SetTextureCopy (zero per-frame GC allocations)
    private byte[] dmaScratch = new byte[0];
    private Pica200GlBackend glBackend;
    private DeveloperDiagnostics.Collector diagnostics;
    private int[] diagTexPreview = new int[256 * 256];

    public void attachDiagnostics(DeveloperDiagnostics.Collector diagnostics) {
        this.diagnostics = diagnostics;
    }

    public static String picaTexFormatName(int fmt) {
        return switch (fmt & 0xF) {
            case 0 -> "RGBA8";
            case 1 -> "RGB8";
            case 2 -> "RGBA5551";
            case 3 -> "RGB565";
            case 4 -> "RGBA4";
            case 5 -> "LA8";
            case 6 -> "HILO8";
            case 7 -> "L8";
            case 8 -> "A8";
            case 9 -> "LA4";
            case 10 -> "L4";
            case 11 -> "A4";
            case 12 -> "ETC1";
            case 13 -> "ETC1A4";
            default -> String.format("UNK(0x%X)", fmt & 0xF);
        };
    }

    public Pica200Gpu(N3dsMemory mem) {
        this.mem = mem;
        reset();
    }

    public void reset() {
        Arrays.fill(regs, 0);
        vsh.reset();
        for (float[] fa : fixedAttrs) {
            fa[0] = fa[1] = fa[2] = 0.0f;
            fa[3] = 1.0f;
        }
        fixedAttrIdx = 0;
        fixedAttrWordPos = 0;
        immAttrIdx = 0;
        immVertCount = 0;
        Arrays.fill(depthBuf, 0x00FF_FFFF);
        drawCallCount = 0;
        trianglesDrawn = 0;
        cmdListsProcessed = 0;
        memFillCount = 0;
        displayTransferCount = 0;
        v2RenderNanos = 0L;
        displayTransferNanos = 0L;
        if (glBackend != null) {
            glBackend.reset();
        }
    }

    public void attachGlBackend(Pica200GlBackend backend) {
        if (this.glBackend != null && this.glBackend != backend) {
            this.glBackend.close();
        }
        this.glBackend = backend;
    }

    public Pica200GlBackend glBackend() { return glBackend; }

    public Stereo3DMode stereoMode() { return stereoMode; }
    public void setStereoMode(Stereo3DMode mode) {
        this.stereoMode = mode == null ? Stereo3DMode.OFF : mode;
    }
    public int drawCallCount() { return drawCallCount; }
    public int trianglesDrawn() { return trianglesDrawn; }
    public int cmdListsProcessed() { return cmdListsProcessed; }
    public int memFillCount() { return memFillCount; }
    public int displayTransferCount() { return displayTransferCount; }
    public void setTimingEnabled(boolean enabled) {
        this.timingEnabled = enabled;
        this.renderNanos = 0;
        this.v2RenderNanos = 0;
        this.displayTransferNanos = 0;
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
    public long takeDisplayTransferNanos() {
        long nanos = displayTransferNanos;
        displayTransferNanos = 0;
        return nanos;
    }

    /** Captures the active PICA200 internal color buffer (GPU surface or RAM fallback) with mean luminance. */
    public DeveloperDiagnostics.FramebufferSnapshot captureInternalColorBufferSnapshot() {
        int colorAddr = colorBufferAddress();
        int fbW = Math.max(1, Math.min(512, regs[REG_FB_DIM] & 0x7FF));
        int fbH = Math.max(1, Math.min(512, ((regs[REG_FB_DIM] >>> 12) & 0x3FF) + 1));
        if (colorAddr == 0 || fbW < 8 || fbH < 8) {
            int[] empty = new int[240 * 400];
            return new DeveloperDiagnostics.FramebufferSnapshot(
                    "Framebuffer interno (PICA200)", "framebuffer_interno.png", 240, 400, empty, 0.0);
        }
        int[] argb = new int[fbW * fbH];
        boolean readFromGpu = glBackend != null && glBackend.hasSurface(colorAddr)
                && glBackend.readSurfaceArgb(colorAddr, argb, fbW, fbH);
        if (!readFromGpu) {
            int fmt = (regs[REG_COLOR_FORMAT] >>> 16) & 7;
            int bpp = formatBpp(fmt);
            for (int y = 0; y < fbH; y++) {
                int row = y * fbW;
                for (int x = 0; x < fbW; x++) {
                    argb[row + x] = readPixel(colorAddr + (row + x) * bpp, fmt);
                }
            }
        }
        double luma = DeveloperDiagnostics.meanLuminance(argb, fbW, fbH);
        return new DeveloperDiagnostics.FramebufferSnapshot(
                "Framebuffer interno (PICA200)", "framebuffer_interno.png", fbW, fbH, argb, luma);
    }

    void saveState(StateCodec.Writer w) {
        w.writeInts(regs);
        w.writeInt(drawCallCount);
        w.writeInt(trianglesDrawn);
        w.writeInt(cmdListsProcessed);
        w.writeInt(memFillCount);
        w.writeInt(displayTransferCount);
    }

    void loadState(StateCodec.Reader rd) {
        rd.readInts(regs);
        drawCallCount = rd.readInt();
        trianglesDrawn = rd.readInt();
        cmdListsProcessed = rd.readInt();
        memFillCount = rd.readInt();
        displayTransferCount = rd.readInt();
    }

    // 3dbrew GSP Interrupt IDs (GSP Shared Memory Interrupt Queue +0x0C..+0x3F)
    public static final int GSP_IRQ_PSC0 = 0;
    public static final int GSP_IRQ_PSC1 = 1;
    public static final int GSP_IRQ_PDC0 = 2;
    public static final int GSP_IRQ_PDC1 = 3;
    public static final int GSP_IRQ_PPF = 4;
    public static final int GSP_IRQ_P3D = 5;
    public static final int GSP_IRQ_DMA = 6;

    /**
     * Processes pending GSP commands in GSP shared memory (called on TriggerCmdReqQueue).
     * Returns a bitmask of completed GSP interrupt IDs (0=PSC0, 1=PSC1, 4=PPF, 5=P3D, 6=DMA).
     */
    public int processGspCommandQueue(int sharedMemBase, int threadId) {
        return processGspCommandQueue(sharedMemBase, threadId, null);
    }

    /**
     * Processes pending GSP commands in exact FIFO order per 3dbrew GSP Shared Memory (+0x800 + threadId*0x200),
     * advancing index, decrementing count, clearing status/processing flags after each command, and emitting
     * each completion interrupt (0=PSC0, 1=PSC1, 4=PPF, 5=P3D, 6=DMA) in exact execution order to {@code irqSink}.
     */
    public int processGspCommandQueue(int sharedMemBase, int threadId, java.util.function.IntConsumer irqSink) {
        long t0 = timingEnabled ? System.nanoTime() : 0L;
        int queueBase = sharedMemBase + 0x800 + (threadId & 3) * 0x200;
        int header = mem.read32(queueBase);
        int index = (header & 0xFF) % 15;
        int count = (header >>> 8) & 0xFF;
        if (count == 0) {
            // Ensure status/processing/stop flags are cleared even on an empty trigger
            mem.write32(queueBase, index);
            mem.write32(queueBase + 4, 0);
            if (timingEnabled) renderNanos += System.nanoTime() - t0;
            return 0;
        }
        int maxCmds = Math.min(count, 15);
        int remaining = count;
        int irqMask = 0;
        for (int i = 0; i < maxCmds; i++) {
            int slot = index % 15;
            int cmdAddr = queueBase + 0x20 + slot * 0x20;
            // Per 3dbrew: advance index and decrement total commands, clearing status/processing flags
            index = (slot + 1) % 15;
            remaining = Math.max(0, remaining - 1);
            mem.write32(queueBase, index | (remaining << 8));
            mem.write32(queueBase + 4, 0);
            irqMask |= executeGspCommand(cmdAddr, irqSink);
        }
        // Finalize queue header cleanly (count=0, status=0, processing/halt flags=0)
        mem.write32(queueBase, index);
        mem.write32(queueBase + 4, 0);
        if (timingEnabled) {
            long dt = System.nanoTime() - t0;
            renderNanos += dt;
            v2RenderNanos += dt;
        }
        return irqMask;
    }

    private int executeGspCommand(int cmdAddr, java.util.function.IntConsumer irqSink) {
        int cmdId = mem.read32(cmdAddr) & 0xFF;
        return switch (cmdId) {
            case 0x00 -> { // RequestDma(src, dst, size) -> GSP_IRQ_DMA (6)
                int src = picaPhysToVirtual(mem.read32(cmdAddr + 4));
                int dst = picaPhysToVirtual(mem.read32(cmdAddr + 8));
                int size = Math.min(4 * 1024 * 1024, Math.max(0, mem.read32(cmdAddr + 12)));
                boolean gpuSurfaceCopy = glBackend != null && glBackend.hasSurface(src);
                if (gpuSurfaceCopy) {
                    int fbW = Math.max(1, Math.min(512, regs[REG_FB_DIM] & 0x7FF));
                    int fbH = Math.max(1, Math.min(512, ((regs[REG_FB_DIM] >>> 12) & 0x3FF) + 1));
                    glBackend.displayTransfer(src, dst, fbW, fbH, fbW, fbH, false);
                } else if (size > 0) {
                    mem.copyBytesFast(src, dst, size);
                    if (glBackend != null) {
                        glBackend.invalidateSurface(dst);
                    }
                }
                if (irqSink != null) irqSink.accept(GSP_IRQ_DMA);
                yield 1 << GSP_IRQ_DMA;
            }
            case 0x01 -> { // SubmitCmdList(addr, size) -> GSP_IRQ_P3D (5)
                int listAddr = picaPhysToVirtual(mem.read32(cmdAddr + 4));
                int listSize = mem.read32(cmdAddr + 8);
                submitCommandList(listAddr, listSize);
                if (irqSink != null) irqSink.accept(GSP_IRQ_P3D);
                yield 1 << GSP_IRQ_P3D;
            }
            case 0x02 -> { // SetMemoryFill -> GSP_IRQ_PSC0 (0) and/or GSP_IRQ_PSC1 (1)
                int w1 = mem.read32(cmdAddr + 4);
                int w2 = mem.read32(cmdAddr + 8);
                int w3 = mem.read32(cmdAddr + 12);
                int w4 = mem.read32(cmdAddr + 16);
                int w5 = mem.read32(cmdAddr + 20);
                int w6 = mem.read32(cmdAddr + 24);
                int w7 = mem.read32(cmdAddr + 28);
                int mask = 0;
                // 3dbrew layout: +4=start0, +8=val0, +C=end0, +10=start1, +14=val1, +18=end1, +1C=ctrl
                // Also remain compatible with legacy (start0, end0, val0, ctrl) test packets when w2 > w1 && w2 - w1 <= 8 MiB
                boolean legacyEndFirst = w1 != 0 && w2 > w1 && (w2 - w1) <= 8 * 1024 * 1024 && (w3 <= w1 || w7 == 0);
                if (w1 != 0) {
                    int s0 = picaPhysToVirtual(w1);
                    int e0 = picaPhysToVirtual(legacyEndFirst ? w2 : w3);
                    int v0 = legacyEndFirst ? w3 : w2;
                    int c0 = legacyEndFirst ? w4 : (w7 & 0xFFFF);
                    fillMemoryRegion(s0, v0, e0, c0);
                    mask |= 1 << GSP_IRQ_PSC0;
                    if (irqSink != null) irqSink.accept(GSP_IRQ_PSC0);
                }
                if (w4 != 0 && !legacyEndFirst) {
                    fillMemoryRegion(picaPhysToVirtual(w4), w5, picaPhysToVirtual(w6), w7 >>> 16);
                    mask |= 1 << GSP_IRQ_PSC1;
                    if (irqSink != null) irqSink.accept(GSP_IRQ_PSC1);
                } else if (legacyEndFirst && w5 != 0 && w6 > w5) {
                    fillMemoryRegion(picaPhysToVirtual(w5), w7, picaPhysToVirtual(w6), w4 >>> 16);
                    mask |= 1 << GSP_IRQ_PSC1;
                    if (irqSink != null) irqSink.accept(GSP_IRQ_PSC1);
                }
                memFillCount++;
                if (mask == 0) {
                    mask = 1 << GSP_IRQ_PSC0;
                    if (irqSink != null) irqSink.accept(GSP_IRQ_PSC0);
                }
                yield mask;
            }
            case 0x03 -> { // SetDisplayTransfer(inAddr, outAddr, inDim, outDim, flags) -> GSP_IRQ_PPF (4)
                int inAddr = picaPhysToVirtual(mem.read32(cmdAddr + 4));
                int outAddr = picaPhysToVirtual(mem.read32(cmdAddr + 8));
                int inDim = mem.read32(cmdAddr + 12);
                int outDim = mem.read32(cmdAddr + 16);
                int flags = mem.read32(cmdAddr + 20);
                DeveloperDiagnostics.Collector d = diagnostics;
                if (d != null && d.isEnabled()) {
                    long dt0 = System.nanoTime();
                    d.recordCall("PICA-GSP", "DisplayTransfer",
                            String.format("in=0x%08X out=0x%08X inDim=%dx%d outDim=%dx%d flags=0x%08X",
                                    inAddr, outAddr, inDim & 0xFFFF, (inDim >>> 16) & 0xFFFF,
                                    outDim & 0xFFFF, (outDim >>> 16) & 0xFFFF, flags), false);
                    d.addOverheadNanos(System.nanoTime() - dt0);
                }
                long xferT0 = System.nanoTime();
                displayTransfer(inAddr, outAddr, inDim, outDim, flags);
                displayTransferNanos += System.nanoTime() - xferT0;
                displayTransferCount++;
                if (irqSink != null) irqSink.accept(GSP_IRQ_PPF);
                yield 1 << GSP_IRQ_PPF;
            }
            case 0x04 -> { // SetTextureCopy(inAddr, outAddr, size, inDim, outDim, flags) -> GSP_IRQ_PPF (4)
                int inAddr = picaPhysToVirtual(mem.read32(cmdAddr + 4));
                int outAddr = picaPhysToVirtual(mem.read32(cmdAddr + 8));
                int size = Math.min(4 * 1024 * 1024, Math.max(0, mem.read32(cmdAddr + 12)));
                int inDim = mem.read32(cmdAddr + 16);
                int outDim = mem.read32(cmdAddr + 20);
                int inWidth = (inDim & 0xFFFF) * 16;
                int inGap = ((inDim >>> 16) & 0xFFFF) * 16;
                int outWidth = (outDim & 0xFFFF) * 16;
                int outGap = ((outDim >>> 16) & 0xFFFF) * 16;
                boolean hasGap = (inWidth > 0 && inGap > 0) || (outWidth > 0 && outGap > 0);
                long tcT0 = System.nanoTime();
                boolean gpuSurfaceCopy = !hasGap && glBackend != null && glBackend.hasSurface(inAddr);
                if (gpuSurfaceCopy) {
                    int fbW = Math.max(1, Math.min(512, regs[REG_FB_DIM] & 0x7FF));
                    int fbH = Math.max(1, Math.min(512, ((regs[REG_FB_DIM] >>> 12) & 0x3FF) + 1));
                    glBackend.displayTransfer(inAddr, outAddr, fbW, fbH, fbW, fbH, false);
                } else {
                    if (size > 0) {
                        if (hasGap) {
                            int inW = inWidth > 0 ? inWidth : size;
                            int outW = outWidth > 0 ? outWidth : size;
                            int srcOff = 0, dstOff = 0, copied = 0;
                            int inRem = inW, outRem = outW;
                            while (copied < size) {
                                int chunk = Math.min(size - copied, Math.min(inRem, outRem));
                                mem.copyBytesFast(inAddr + srcOff, outAddr + dstOff, chunk);
                                srcOff += chunk;
                                dstOff += chunk;
                                copied += chunk;
                                inRem -= chunk;
                                outRem -= chunk;
                                if (inRem == 0) { srcOff += inGap; inRem = inW; }
                                if (outRem == 0) { dstOff += outGap; outRem = outW; }
                            }
                        } else {
                            mem.copyBytesFast(inAddr, outAddr, size);
                        }
                    }
                    if (glBackend != null && size > 0) {
                        glBackend.invalidateSurface(outAddr);
                    }
                }
                displayTransferNanos += System.nanoTime() - tcT0;
                if (irqSink != null) irqSink.accept(GSP_IRQ_PPF);
                yield 1 << GSP_IRQ_PPF;
            }
            case 0x05 -> { // FlushCacheRegions(addr0, size0, addr1, size1, addr2, size2) -> coherent RAM, no IRQ per 3dbrew
                yield 0;
            }
            default -> {
                DeveloperDiagnostics.Collector d = diagnostics;
                if (d != null && d.isEnabled()) {
                    d.recordUnsupported("PICA-GX", String.format("0x%02X", cmdId),
                            String.format("addr=0x%08X w1=0x%08X", cmdAddr, mem.read32(cmdAddr + 4)));
                }
                yield 0;
            }
        };
    }

    private byte[] ensureDmaScratch(int size) {
        if (dmaScratch.length < size) {
            dmaScratch = new byte[size];
        }
        return dmaScratch;
    }

    /** Executes a PICA200 GPU command list from ARM11 memory (including CMDBUF_JUMP0/1 chaining). */
    public void submitCommandList(int listAddr, int sizeBytes) {
        submitCommandList(listAddr, sizeBytes, 0);
    }

    private void submitCommandList(int listAddr, int sizeBytes, int depth) {
        if (listAddr == 0 || sizeBytes < 8 || depth > 8) return;
        cmdListsProcessed++;
        int pos = listAddr;
        int end = listAddr + Math.min(sizeBytes, 2 * 1024 * 1024);
        while (pos + 8 <= end) {
            int firstParam = mem.read32(pos);
            int header = mem.read32(pos + 4);
            pos += 8;
            int regId = header & 0xFFFF;
            int mask = (header >>> 16) & 0xF;
            int extra = (header >>> 20) & 0x7FF;
            boolean consecutive = (header & 0x8000_0000) != 0;

            writeRegister(regId, firstParam, mask, depth);
            for (int i = 0; i < extra && pos + 4 <= end; i++) {
                int param = mem.read32(pos);
                pos += 4;
                int targetReg = consecutive ? (regId + 1 + i) : regId;
                writeRegister(targetReg, param, mask, depth);
            }
            // PICA200 command packets are 8-byte aligned when extra is odd.
            if ((extra & 1) != 0) pos += 4;
        }
        flushImmediateDraw();
    }

    public void writeRegister(int regId, int value, int byteMask) {
        writeRegister(regId, value, byteMask, 0);
    }

    private void writeRegister(int regId, int value, int byteMask, int depth) {
        if (regId < 0 || regId >= regs.length) return;
        int bitMask = ((byteMask & 1) != 0 ? 0x0000_00FF : 0)
                | ((byteMask & 2) != 0 ? 0x0000_FF00 : 0)
                | ((byteMask & 4) != 0 ? 0x00FF_0000 : 0)
                | ((byteMask & 8) != 0 ? 0xFF00_0000 : 0);
        regs[regId] = (regs[regId] & ~bitMask) | (value & bitMask);

        if (regId >= 0x2B0 && regId <= 0x2DF) {
            vsh.writeRegister(regId, value);
        } else if (regId == 0x232) { // VSH_FIXED_ATTR_IDX (0..11 = fixed attr, 0xF = immediate vertex stream)
            flushImmediateDraw();
            fixedAttrIdx = value & 0xF;
            fixedAttrWordPos = 0;
            immAttrIdx = 0;
        } else if (regId >= 0x233 && regId <= 0x235) { // VSH_FIXED_ATTR_DATA (3x32 -> 4x float24 W,Z,Y,X)
            fixedAttrBuf[fixedAttrWordPos++] = value;
            if (fixedAttrWordPos == 3) {
                int w0 = fixedAttrBuf[0], w1 = fixedAttrBuf[1], w2 = fixedAttrBuf[2];
                float fw = decodeFloat24(w0 >>> 8);
                float fz = decodeFloat24(((w0 & 0xFF) << 16) | (w1 >>> 16));
                float fy = decodeFloat24(((w1 & 0xFFFF) << 8) | (w2 >>> 24));
                float fx = decodeFloat24(w2 & 0x00FF_FFFF);
                if (fixedAttrIdx < 12) {
                    fixedAttrs[fixedAttrIdx][0] = fx;
                    fixedAttrs[fixedAttrIdx][1] = fy;
                    fixedAttrs[fixedAttrIdx][2] = fz;
                    fixedAttrs[fixedAttrIdx][3] = fw;
                } else if (fixedAttrIdx == 0xF) {
                    submitImmediateAttr(fx, fy, fz, fw);
                }
                fixedAttrWordPos = 0;
            }
        } else if (regId == 0x25F || regId == 0x231 || regId == 0x111 || regId == 0x010
                || (regId == 0x245 && (value & 1) != 0)
                || (regId == 0x253 && (value & 1) == 0)) {
            flushImmediateDraw();
        } else if (regId == REG_DRAW_ARRAYS) {
            flushImmediateDraw();
            drawPrimitives(false);
        } else if (regId == REG_DRAW_ELEMENTS) {
            flushImmediateDraw();
            drawPrimitives(true);
        } else if (regId == 0x23C) { // GPUREG_CMDBUF_JUMP0
            flushImmediateDraw();
            int addr = picaPhysToVirtual(regs[0x23A] << 3);
            int size = (regs[0x238] & 0xFFFFF) << 3;
            submitCommandList(addr, size, depth + 1);
        } else if (regId == 0x23D) { // GPUREG_CMDBUF_JUMP1
            flushImmediateDraw();
            int addr = picaPhysToVirtual(regs[0x23B] << 3);
            int size = (regs[0x239] & 0xFFFFF) << 3;
            submitCommandList(addr, size, depth + 1);
        }
    }

    /**
     * Handles PICA200 immediate-mode vertex attribute submission ({@code GPUREG_FIXEDATTRIB_INDEX == 0xF}).
     * Every {@code numImmAttrs} vec4 attributes complete one vertex, run the active VSH, and append to
     * the immediate vertex buffer until flushed by {@code START_DRAW_FUNC0}, {@code RESTART_PRIMITIVE},
     * {@code VTXFUNC}, or command-list end.
     */
    private void submitImmediateAttr(float fx, float fy, float fz, float fw) {
        int numImmAttrs = (regs[0x242] & 0xF) + 1;
        if (numImmAttrs <= 0 || numImmAttrs > 12) {
            numImmAttrs = Math.max(1, Math.min(12, (regs[0x2B9] & 0xF) + 1));
        }
        if (immAttrIdx < 12) {
            immAttrScratch[immAttrIdx][0] = fx;
            immAttrScratch[immAttrIdx][1] = fy;
            immAttrScratch[immAttrIdx][2] = fz;
            immAttrScratch[immAttrIdx][3] = fw;
        }
        immAttrIdx++;
        if (immAttrIdx < numImmAttrs) return;
        immAttrIdx = 0;

        if (immVertCount >= MAX_VERTS - 6) {
            flushImmediateDraw();
        }
        int fbW = Math.max(1, Math.min(512, regs[REG_FB_DIM] & 0x7FF));
        int fbH = Math.max(1, Math.min(512, ((regs[REG_FB_DIM] >>> 12) & 0x3FF) + 1));
        float vpHalfW = decodeFloat24(regs[REG_VIEWPORT_WIDTH]);
        float vpHalfH = decodeFloat24(regs[REG_VIEWPORT_HEIGHT]);
        if (vpHalfW <= 0.0f) vpHalfW = fbW * 0.5f;
        if (vpHalfH <= 0.0f) vpHalfH = fbH * 0.5f;
        int vpX = regs[REG_VIEWPORT_XY] & 0x3FF;
        int vpY = (regs[REG_VIEWPORT_XY] >>> 16) & 0x3FF;

        int idx = immVertCount++;
        if (vsh.isLoaded()) {
            int fixedMask = (regs[REG_VTX_FMT_HI] >>> 16) & 0xFFF;
            for (int a = 0; a < 12; a++) {
                if (a < numImmAttrs) {
                    attrScratch[a][0] = immAttrScratch[a][0];
                    attrScratch[a][1] = immAttrScratch[a][1];
                    attrScratch[a][2] = immAttrScratch[a][2];
                    attrScratch[a][3] = immAttrScratch[a][3];
                } else if ((fixedMask & (1 << a)) != 0) {
                    attrScratch[a][0] = fixedAttrs[a][0];
                    attrScratch[a][1] = fixedAttrs[a][1];
                    attrScratch[a][2] = fixedAttrs[a][2];
                    attrScratch[a][3] = fixedAttrs[a][3];
                } else {
                    attrScratch[a][0] = 0.0f;
                    attrScratch[a][1] = 0.0f;
                    attrScratch[a][2] = 0.0f;
                    attrScratch[a][3] = 1.0f;
                }
            }
            int permLo = regs[0x2BB];
            int permHi = regs[0x2BC];
            int numVshAttrs = Math.min(12, (regs[0x2B9] & 0xF) + 1);
            for (int vReg = 0; vReg < numVshAttrs; vReg++) {
                int attrSlot = vReg < 8 ? ((permLo >>> (vReg * 4)) & 0xF) : ((permHi >>> ((vReg - 8) * 4)) & 0xF);
                if (attrSlot < 12) {
                    vsh.setInput(vReg, attrScratch[attrSlot][0], attrScratch[attrSlot][1],
                            attrScratch[attrSlot][2], attrScratch[attrSlot][3]);
                }
            }
            vsh.run();
            storeVshOutputVertex(idx, vpX, vpY, vpHalfW, vpHalfH);
        } else {
            vx[idx] = vpX + (immAttrScratch[0][0] + 1.0f) * vpHalfW;
            vy[idx] = vpY + (immAttrScratch[0][1] + 1.0f) * vpHalfH;
            vz[idx] = Math.max(0.0f, Math.min(1.0f, (immAttrScratch[0][2] + 1.0f) * 0.5f));
            vw[idx] = 1.0f;
            vr[idx] = numImmAttrs >= 2 ? clamp01(immAttrScratch[1][0]) : 1.0f;
            vg[idx] = numImmAttrs >= 2 ? clamp01(immAttrScratch[1][1]) : 1.0f;
            vb[idx] = numImmAttrs >= 2 ? clamp01(immAttrScratch[1][2]) : 1.0f;
            va[idx] = numImmAttrs >= 2 ? clamp01(immAttrScratch[1][3]) : 1.0f;
            vu[idx] = numImmAttrs >= 3 ? immAttrScratch[2][0] : 0.0f;
            vv[idx] = numImmAttrs >= 3 ? immAttrScratch[2][1] : 0.0f;
        }
    }

    private void storeVshOutputVertex(int i, int vpX, int vpY, float vpHalfW, float vpHalfH) {
        int outTotal = Math.max(1, Math.min(7, regs[0x04F] & 0xF));
        float[][] outs = vsh.outputs();
        float px = 0, py = 0, pz = 0, pw = 1.0f;
        float cr = 1.0f, cg = 1.0f, cb = 1.0f, ca = 1.0f;
        float u = 0.0f, vCoord = 0.0f;
        for (int rIdx = 0; rIdx < outTotal; rIdx++) {
            int map = regs[0x050 + rIdx];
            for (int comp = 0; comp < 4; comp++) {
                int sem = (map >>> (comp * 8)) & 0xFF;
                float val = outs[rIdx][comp];
                switch (sem) {
                    case 0x00 -> px = val;
                    case 0x01 -> py = val;
                    case 0x02 -> pz = val;
                    case 0x03 -> pw = val;
                    case 0x08 -> cr = val;
                    case 0x09 -> cg = val;
                    case 0x0A -> cb = val;
                    case 0x0B -> ca = val;
                    case 0x0C -> u = val;
                    case 0x0D -> vCoord = val;
                    default -> { }
                }
            }
        }
        float invW = Math.abs(pw) > 1e-6f ? (1.0f / pw) : 1.0f;
        vx[i] = vpX + (px * invW + 1.0f) * vpHalfW;
        vy[i] = vpY + (py * invW + 1.0f) * vpHalfH;
        vz[i] = Math.max(0.0f, Math.min(1.0f, (pz * invW + 1.0f) * 0.5f));
        vw[i] = invW;
        vr[i] = clamp01(cr);
        vg[i] = clamp01(cg);
        vb[i] = clamp01(cb);
        va[i] = clamp01(ca);
        vu[i] = u;
        vv[i] = vCoord;
    }

    private void flushImmediateDraw() {
        int count = immVertCount;
        immVertCount = 0;
        immAttrIdx = 0;
        if (count < 2) return;
        int primMode = (regs[REG_PRIM_CONFIG] >>> 8) & 3;
        if (primMode != 3 && count < 3) return;
        int colorAddr = colorBufferAddress();
        if (colorAddr == 0) return;
        drawCallCount++;
        if (!recordDiagnosticsAndAllowDraw(colorAddr, primMode, count, false)) return;
        int fbW = Math.max(1, Math.min(512, regs[REG_FB_DIM] & 0x7FF));
        int fbH = Math.max(1, Math.min(512, ((regs[REG_FB_DIM] >>> 12) & 0x3FF) + 1));
        int colorFmt = (regs[REG_COLOR_FORMAT] >>> 16) & 7;
        int colorBpp = formatBpp(colorFmt);
        emitAssembledPrimitives(colorAddr, fbW, fbH, colorFmt, colorBpp, primMode, count);
    }

    public int readRegister(int regId) {
        return (regId >= 0 && regId < regs.length) ? regs[regId] : 0;
    }

    private void fillMemoryRegion(int startAddr, int fillVal, int endAddr, int ctrl) {
        if (startAddr == 0 || endAddr <= startAddr) return;
        int len = Math.min(4 * 1024 * 1024, endAddr - startAddr);
        int widthBits = (ctrl >>> 8) & 3; // 0=16-bit, 1=24-bit, 2=32-bit
        if (startAddr == depthBufferAddress()) {
            Arrays.fill(depthBuf, fillVal & 0x00FF_FFFF);
        }
        if (glBackend != null && (glBackend.hasSurface(startAddr) || startAddr == colorBufferAddress())) {
            int fbW = Math.max(1, Math.min(512, regs[REG_FB_DIM] & 0x7FF));
            int fbH = Math.max(1, Math.min(512, ((regs[REG_FB_DIM] >>> 12) & 0x3FF) + 1));
            int clearArgb = decodeClearFillValue(fillVal, widthBits);
            glBackend.clearSurface(startAddr, fbW, fbH, clearArgb, true);
            return;
        }
        mem.fillMemoryFast(startAddr, fillVal, len, widthBits);
    }

    private static int decodeClearFillValue(int fillVal, int widthBits) {
        if (widthBits == 0) {
            int p = fillVal & 0xFFFF;
            int r = ((p >>> 11) & 31) * 255 / 31;
            int g = ((p >>> 5) & 63) * 255 / 63;
            int b = (p & 31) * 255 / 31;
            return 0xFF00_0000 | (r << 16) | (g << 8) | b;
        }
        if (widthBits == 1) {
            int b = fillVal & 0xFF;
            int g = (fillVal >>> 8) & 0xFF;
            int r = (fillVal >>> 16) & 0xFF;
            return 0xFF00_0000 | (r << 16) | (g << 8) | b;
        }
        int a = fillVal & 0xFF;
        int b = (fillVal >>> 8) & 0xFF;
        int g = (fillVal >>> 16) & 0xFF;
        int r = (fillVal >>> 24) & 0xFF;
        return ((a == 0 ? 0xFF : a) << 24) | (r << 16) | (g << 8) | b;
    }

    private void displayTransfer(int inAddr, int outAddr, int inDim, int outDim, int flags) {
        if (inAddr == 0 || outAddr == 0) return;
        int inW = Math.max(1, inDim & 0xFFFF);
        int inH = Math.max(1, (inDim >>> 16) & 0xFFFF);
        int outW = Math.max(1, outDim & 0xFFFF);
        int outH = Math.max(1, (outDim >>> 16) & 0xFFFF);
        boolean flipY = (flags & 1) != 0;
        if (glBackend != null && glBackend.hasSurface(inAddr)
                && glBackend.displayTransfer(inAddr, outAddr, inW, inH, outW, outH, flipY)) {
            return;
        }
        if (glBackend != null) {
            glBackend.invalidateSurface(outAddr);
        }
        int inFmt = (flags >>> 8) & 7;
        int outFmt = (flags >>> 12) & 7;
        int inBpp = formatBpp(inFmt);
        int outBpp = formatBpp(outFmt);
        int copyW = Math.min(inW, outW);
        int copyH = Math.min(inH, outH);
        for (int y = 0; y < copyH; y++) {
            int sy = flipY ? (copyH - 1 - y) : y;
            for (int x = 0; x < copyW; x++) {
                int argb = readPixel(inAddr + (sy * inW + x) * inBpp, inFmt);
                writePixel(outAddr + (y * outW + x) * outBpp, outFmt, argb);
            }
        }
    }

    // =========================================================================
    // PICA200 Vertex Assembly + 6-Stage TEV + Scanline Triangle Rasterizer
    // =========================================================================

    private void drawPrimitives(boolean indexed) {
        drawCallCount++;
        int primMode = (regs[REG_PRIM_CONFIG] >>> 8) & 3; // 0=Triangles, 1=Strip, 2=Fan, 3=GeoPrim
        int count = Math.min(MAX_VERTS, regs[REG_NUM_VERTICES]);
        if (count < 2 || (primMode != 3 && count < 3)) return;
        int colorAddr = colorBufferAddress();
        if (colorAddr == 0) return;

        if (!recordDiagnosticsAndAllowDraw(colorAddr, primMode, count, indexed)) return;

        int fbW = Math.max(1, Math.min(512, regs[REG_FB_DIM] & 0x7FF));
        int fbH = Math.max(1, Math.min(512, ((regs[REG_FB_DIM] >>> 12) & 0x3FF) + 1));
        int colorFmt = (regs[REG_COLOR_FORMAT] >>> 16) & 7;
        int colorBpp = formatBpp(colorFmt);

        // Viewport parameters (PICA200 uses 24-bit floats in viewport registers)
        float vpHalfW = decodeFloat24(regs[REG_VIEWPORT_WIDTH]);
        float vpHalfH = decodeFloat24(regs[REG_VIEWPORT_HEIGHT]);
        if (vpHalfW <= 0.0f) vpHalfW = fbW * 0.5f;
        if (vpHalfH <= 0.0f) vpHalfH = fbH * 0.5f;
        int vpX = regs[REG_VIEWPORT_XY] & 0x3FF;
        int vpY = (regs[REG_VIEWPORT_XY] >>> 16) & 0x3FF;

        // Vertex buffer 0 configuration + multi-buffer + PICA200 VSH path
        int vtxBase = picaPhysToVirtual(regs[REG_VTX_BASE] << 3);
        int vtxFmtLo = regs[REG_VTX_FMT_LO];
        int vtxFmtHi = regs[REG_VTX_FMT_HI];
        int fixedMask = (vtxFmtHi >>> 16) & 0xFFF;
        int firstVtx = regs[REG_VERTEX_OFFSET];

        int idxBase = vtxBase + (regs[REG_INDEX_BUF] & 0x0FFF_FFFF);
        boolean idx16 = (regs[REG_INDEX_BUF] & 0x8000_0000) != 0;

        if (vsh.isLoaded()) {
            int permLo = regs[0x2BB];
            int permHi = regs[0x2BC];
            int outTotal = Math.max(1, Math.min(7, regs[0x04F] & 0xF));
            for (int i = 0; i < count; i++) {
                int vi = firstVtx + (indexed
                        ? (idx16 ? mem.read16(idxBase + i * 2) : mem.read8(idxBase + i))
                        : i);
                // Initialize all 12 attribute slots from fixed attributes or defaults
                for (int a = 0; a < 12; a++) {
                    if ((fixedMask & (1 << a)) != 0) {
                        attrScratch[a][0] = fixedAttrs[a][0];
                        attrScratch[a][1] = fixedAttrs[a][1];
                        attrScratch[a][2] = fixedAttrs[a][2];
                        attrScratch[a][3] = fixedAttrs[a][3];
                    } else {
                        attrScratch[a][0] = 0.0f;
                        attrScratch[a][1] = 0.0f;
                        attrScratch[a][2] = 0.0f;
                        attrScratch[a][3] = 1.0f;
                    }
                }
                // Load vertex attributes from all configured vertex buffers (0..11)
                for (int b = 0; b < 12; b++) {
                    int bHi = regs[0x205 + b * 3];
                    int bNum = (bHi >>> 28) & 0xF;
                    if (bNum == 0) continue;
                    int bStride = (bHi >>> 16) & 0xFF;
                    int bLo = regs[0x204 + b * 3];
                    int bAddr = vtxBase + regs[0x203 + b * 3] + vi * bStride;
                    int cur = bAddr;
                    for (int s = 0; s < bNum; s++) {
                        int slot = s < 8 ? ((bLo >>> (s * 4)) & 0xF) : ((bHi >>> ((s - 8) * 4)) & 0xF);
                        if (slot >= 12) {
                            cur += (slot - 11) * 4;
                        } else {
                            int cfg = slot < 8 ? ((vtxFmtLo >>> (slot * 4)) & 0xF) : ((vtxFmtHi >>> ((slot - 8) * 4)) & 0xF);
                            int fmt = cfg & 3;
                            int elems = (cfg >>> 2) + 1;
                            if ((fixedMask & (1 << slot)) == 0) {
                                attrScratch[slot][0] = readAttrFloat(cur, fmt, 0);
                                attrScratch[slot][1] = elems >= 2 ? readAttrFloat(cur, fmt, 1) : 0.0f;
                                attrScratch[slot][2] = elems >= 3 ? readAttrFloat(cur, fmt, 2) : 0.0f;
                                attrScratch[slot][3] = elems >= 4 ? readAttrFloat(cur, fmt, 3) : 1.0f;
                            }
                            cur += elems * attrTypeSize(fmt);
                        }
                    }
                }
                // Permute attributes into VSH input registers v0..(numAttrs-1) per 3dbrew 0x2B9/0x2BB/0x2BC
                int numAttrs = Math.min(12, (regs[0x2B9] & 0xF) + 1);
                for (int vReg = 0; vReg < numAttrs; vReg++) {
                    int attrSlot = vReg < 8 ? ((permLo >>> (vReg * 4)) & 0xF) : ((permHi >>> ((vReg - 8) * 4)) & 0xF);
                    if (attrSlot < 12) {
                        vsh.setInput(vReg, attrScratch[attrSlot][0], attrScratch[attrSlot][1],
                                attrScratch[attrSlot][2], attrScratch[attrSlot][3]);
                    }
                }
                vsh.run();
                float[][] outs = vsh.outputs();
                float px = 0, py = 0, pz = 0, pw = 1.0f;
                float cr = 1.0f, cg = 1.0f, cb = 1.0f, ca = 1.0f;
                float u = 0.0f, vCoord = 0.0f;
                for (int rIdx = 0; rIdx < outTotal; rIdx++) {
                    int map = regs[0x050 + rIdx];
                    for (int comp = 0; comp < 4; comp++) {
                        int sem = (map >>> (comp * 8)) & 0xFF;
                        float val = outs[rIdx][comp];
                        switch (sem) {
                            case 0x00 -> px = val;
                            case 0x01 -> py = val;
                            case 0x02 -> pz = val;
                            case 0x03 -> pw = val;
                            case 0x08 -> cr = val;
                            case 0x09 -> cg = val;
                            case 0x0A -> cb = val;
                            case 0x0B -> ca = val;
                            case 0x0C -> u = val;
                            case 0x0D -> vCoord = val;
                            default -> { }
                        }
                    }
                }
                float invW = Math.abs(pw) > 1e-6f ? (1.0f / pw) : 1.0f;
                vx[i] = vpX + (px * invW + 1.0f) * vpHalfW;
                vy[i] = vpY + (py * invW + 1.0f) * vpHalfH;
                vz[i] = Math.max(0.0f, Math.min(1.0f, (pz * invW + 1.0f) * 0.5f));
                vw[i] = invW;
                vr[i] = clamp01(cr);
                vg[i] = clamp01(cg);
                vb[i] = clamp01(cb);
                va[i] = clamp01(ca);
                vu[i] = u;
                vv[i] = vCoord;
            }
        } else {
            int buf0Off = regs[REG_VTX_BUF0_OFF];
            int attrHi = regs[REG_VTX_BUF0_ATTR_HI];
            int stride = (attrHi >>> 16) & 0xFF;
            int numComp = (attrHi >>> 28) & 0xF;
            if (stride == 0) stride = 36; // fallback: pos(3f) + col(4f) + uv(2f)
            for (int i = 0; i < count; i++) {
                int vi = firstVtx + (indexed
                        ? (idx16 ? mem.read16(idxBase + i * 2) : mem.read8(idxBase + i))
                        : i);
                int addr = vtxBase + buf0Off + vi * stride;
                // Attribute 0: Position (x, y, z) in NDC [-1, 1]
                int posFmt = vtxFmtLo & 3;
                int posElems = ((vtxFmtLo >>> 2) & 3) + 1;
                float px = readAttrFloat(addr, posFmt, 0);
                float py = posElems >= 2 ? readAttrFloat(addr, posFmt, 1) : 0.0f;
                float pz = posElems >= 3 ? readAttrFloat(addr, posFmt, 2) : 0.0f;
                int attrOff = posElems * attrTypeSize(posFmt);

                // Attribute 1: Vertex color (r, g, b, a)
                float cr = 1.0f, cg = 1.0f, cb = 1.0f, ca = 1.0f;
                if (numComp >= 2) {
                    int colFmt = (vtxFmtLo >>> 4) & 3;
                    int colElems = ((vtxFmtLo >>> 6) & 3) + 1;
                    float scale = colFmt == 1 ? (1.0f / 255.0f) : 1.0f;
                    cr = readAttrFloat(addr + attrOff, colFmt, 0) * scale;
                    cg = colElems >= 2 ? readAttrFloat(addr + attrOff, colFmt, 1) * scale : cr;
                    cb = colElems >= 3 ? readAttrFloat(addr + attrOff, colFmt, 2) * scale : cr;
                    ca = colElems >= 4 ? readAttrFloat(addr + attrOff, colFmt, 3) * scale : 1.0f;
                    attrOff += colElems * attrTypeSize(colFmt);
                }

                // Attribute 2: UV0 (u, v)
                float u = 0.0f, v = 0.0f;
                if (numComp >= 3) {
                    int uvFmt = (vtxFmtLo >>> 8) & 3;
                    int uvElems = ((vtxFmtLo >>> 10) & 3) + 1;
                    u = readAttrFloat(addr + attrOff, uvFmt, 0);
                    v = uvElems >= 2 ? readAttrFloat(addr + attrOff, uvFmt, 1) : 0.0f;
                }

                vx[i] = vpX + (px + 1.0f) * vpHalfW;
                vy[i] = vpY + (py + 1.0f) * vpHalfH;
                vz[i] = Math.max(0.0f, Math.min(1.0f, (pz + 1.0f) * 0.5f));
                vw[i] = 1.0f;
                vr[i] = clamp01(cr);
                vg[i] = clamp01(cg);
                vb[i] = clamp01(cb);
                va[i] = clamp01(ca);
                vu[i] = u;
                vv[i] = v;
            }
        }

        emitAssembledPrimitives(colorAddr, fbW, fbH, colorFmt, colorBpp, primMode, count);
    }

    private boolean recordDiagnosticsAndAllowDraw(int colorAddr, int primMode, int count, boolean indexed) {
        DeveloperDiagnostics.Collector diag = diagnostics;
        if (diag == null || (!diag.isEnabled() && diag.drawCallLimit() < 0)) return true;
        boolean allow = diag.shouldExecuteDrawCall();
        int callIdx = diag.nextDrawCallIndex();
        if (diag.isEnabled()) {
            long diagT0 = System.nanoTime();
            boolean tex0On = (regs[REG_TEXUNIT_CFG] & 1) != 0 && regs[REG_TEX0_ADDR1] != 0;
            int texAddr = tex0On ? picaPhysToVirtual(regs[REG_TEX0_ADDR1] << 3) : 0;
            int texW = tex0On ? Math.max(1, (regs[REG_TEX0_DIM] >>> 16) & 0x7FF) : 0;
            int texH = tex0On ? Math.max(1, regs[REG_TEX0_DIM] & 0x7FF) : 0;
            int texFmt = tex0On ? (regs[REG_TEX0_TYPE] & 0xF) : -1;
            if (tex0On && texFmt > 13) {
                diag.recordUnsupported("PICA-TEX", picaTexFormatName(texFmt),
                        String.format("addr=0x%08X %dx%d", texAddr, texW, texH));
            }
            if (diag.wantsDrawCallDetails()) {
                String primName = switch (primMode & 3) {
                    case 1 -> "TRI_STRIP";
                    case 2 -> "TRI_FAN";
                    case 3 -> "GEO_PRIM";
                    default -> "TRIANGLES";
                };
                String fmtName = tex0On ? picaTexFormatName(texFmt) : "NONE";
                diag.recordDrawCall(callIdx, indexed ? (primName + "(idx)") : primName, count,
                        texAddr, fmtName, texW, texH,
                        String.format("fb=0x%08X blend=%s alphaTest=%s",
                                colorAddr,
                                (regs[0x100] & 0x100) != 0 ? String.format("ON(0x%08X)", regs[0x101]) : "OFF",
                                (regs[0x104] & 1) != 0 ? String.format("ON(0x%04X)", regs[0x104] & 0xFFFF) : "OFF"));
            }
            if (tex0On && texW <= 512 && texH <= 512) {
                long key = (((long) texAddr) << 24) ^ (((long) texW) << 12) ^ texH ^ ((long) texFmt << 56);
                long hashTag = textureContentHash(texAddr, texW, texH, texFmt) | 1L;
                if (diag.needsTextureCapture(key, hashTag)) {
                    String fmtName = picaTexFormatName(texFmt);
                    int needed = texW * texH;
                    if (diagTexPreview.length < needed) diagTexPreview = new int[needed];
                    decodeTextureMortonToArgb(texAddr, texW, texH, texFmt, diagTexPreview);
                    int[] exact = Arrays.copyOf(diagTexPreview, needed);
                    diag.captureTextureOwned(key, hashTag, fmtName, texFmt, texAddr, texW, texH, 0, "Direto (PICA200)", exact);
                }
            }
            diag.addOverheadNanos(System.nanoTime() - diagT0);
        }
        return allow;
    }

    private void emitAssembledPrimitives(int colorAddr, int fbW, int fbH, int colorFmt, int colorBpp,
                                         int primMode, int count) {
        // Expand PICA200 2-vertex Geometry Shader quads/rectangles (primMode == 3, e.g. 2D video/UI overlays)
        // where each vertex pair (2k, 2k+1) encodes opposite corners (x0,y0,u0,v0) and (x1,y1,u1,v1).
        if (primMode == 3 && (count & 1) == 0 && count * 3 <= MAX_VERTS) {
            int pairs = count >>> 1;
            // Expand in-place from back to front so we need zero temporary arrays
            for (int p = pairs - 1; p >= 0; p--) {
                int a = p * 2;
                int b = a + 1;
                float x0 = vx[a], y0 = vy[a], z0 = vz[a], w0 = vw[a];
                float r0 = vr[a], g0 = vg[a], b0 = vb[a], al0 = va[a], u0 = vu[a], v0 = vv[a];
                float x1 = vx[b], y1 = vy[b], z1 = vz[b], w1 = vw[b];
                float r1 = vr[b], g1 = vg[b], b1 = vb[b], al1 = va[b], u1 = vu[b], v1 = vv[b];
                int dst = p * 6;
                // Triangle 1: (x0,y0), (x1,y0), (x1,y1)
                vx[dst] = x0; vy[dst] = y0; vz[dst] = z0; vw[dst] = w0; vr[dst] = r0; vg[dst] = g0; vb[dst] = b0; va[dst] = al0; vu[dst] = u0; vv[dst] = v0;
                vx[dst + 1] = x1; vy[dst + 1] = y0; vz[dst + 1] = z0; vw[dst + 1] = w0; vr[dst + 1] = r1; vg[dst + 1] = g1; vb[dst + 1] = b1; va[dst + 1] = al1; vu[dst + 1] = u1; vv[dst + 1] = v0;
                vx[dst + 2] = x1; vy[dst + 2] = y1; vz[dst + 2] = z1; vw[dst + 2] = w1; vr[dst + 2] = r1; vg[dst + 2] = g1; vb[dst + 2] = b1; va[dst + 2] = al1; vu[dst + 2] = u1; vv[dst + 2] = v1;
                // Triangle 2: (x0,y0), (x1,y1), (x0,y1)
                vx[dst + 3] = x0; vy[dst + 3] = y0; vz[dst + 3] = z0; vw[dst + 3] = w0; vr[dst + 3] = r0; vg[dst + 3] = g0; vb[dst + 3] = b0; va[dst + 3] = al0; vu[dst + 3] = u0; vv[dst + 3] = v0;
                vx[dst + 4] = x1; vy[dst + 4] = y1; vz[dst + 4] = z1; vw[dst + 4] = w1; vr[dst + 4] = r1; vg[dst + 4] = g1; vb[dst + 4] = b1; va[dst + 4] = al1; vu[dst + 4] = u1; vv[dst + 4] = v1;
                vx[dst + 5] = x0; vy[dst + 5] = y1; vz[dst + 5] = z1; vw[dst + 5] = w1; vr[dst + 5] = r0; vg[dst + 5] = g0; vb[dst + 5] = b0; va[dst + 5] = al0; vu[dst + 5] = u0; vv[dst + 5] = v1;
            }
            count = pairs * 6;
            primMode = 0; // Expanded into triangle list
        }
        if (count < 3) return;
        if (glBackend != null) {
            glBackend.drawPrimitives(colorAddr, fbW, fbH, primMode, count,
                    vx, vy, vz, vw, vr, vg, vb, va, vu, vv, regs, this);
            trianglesDrawn += switch (primMode) {
                case 1, 2 -> Math.max(0, count - 2);
                default -> count / 3;
            };
            return;
        }
        boolean tex0Enabled = (regs[REG_TEXUNIT_CFG] & 1) != 0 && regs[REG_TEX0_ADDR1] != 0;
        boolean depthTest = (regs[REG_DEPTH_TEST] & 1) != 0;
        boolean depthWrite = (regs[REG_DEPTH_TEST] & (1 << 12)) != 0;
        int depthFunc = (regs[REG_DEPTH_TEST] >>> 4) & 7;
        boolean alphaBlend = (regs[REG_COLOR_OP] & 0x100) != 0;

        if (primMode == 1) { // Triangle Strip
            for (int i = 0; i + 2 < count; i++) {
                rasterizeTriangle(i, i + 1, i + 2, colorAddr, fbW, fbH, colorFmt, colorBpp,
                        tex0Enabled, depthTest, depthWrite, depthFunc, alphaBlend);
            }
        } else if (primMode == 2) { // Triangle Fan
            for (int i = 1; i + 1 < count; i++) {
                rasterizeTriangle(0, i, i + 1, colorAddr, fbW, fbH, colorFmt, colorBpp,
                        tex0Enabled, depthTest, depthWrite, depthFunc, alphaBlend);
            }
        } else { // Triangle List
            for (int i = 0; i + 2 < count; i += 3) {
                rasterizeTriangle(i, i + 1, i + 2, colorAddr, fbW, fbH, colorFmt, colorBpp,
                        tex0Enabled, depthTest, depthWrite, depthFunc, alphaBlend);
            }
        }
    }

    private void rasterizeTriangle(int i0, int i1, int i2, int colorAddr, int fbW, int fbH,
                                   int colorFmt, int colorBpp, boolean tex0Enabled,
                                   boolean depthTest, boolean depthWrite, int depthFunc, boolean alphaBlend) {
        float x0 = vx[i0], y0 = vy[i0];
        float x1 = vx[i1], y1 = vy[i1];
        float x2 = vx[i2], y2 = vy[i2];
        float area = (x1 - x0) * (y2 - y0) - (x2 - x0) * (y1 - y0);
        if (Math.abs(area) < 1e-4f) return;
        float invArea = 1.0f / area;

        int minX = Math.max(0, (int) Math.floor(Math.min(x0, Math.min(x1, x2))));
        int maxX = Math.min(fbW - 1, (int) Math.ceil(Math.max(x0, Math.max(x1, x2))));
        int minY = Math.max(0, (int) Math.floor(Math.min(y0, Math.min(y1, y2))));
        int maxY = Math.min(fbH - 1, (int) Math.ceil(Math.max(y0, Math.max(y1, y2))));
        if (minX > maxX || minY > maxY) return;
        trianglesDrawn++;

        int texAddr = tex0Enabled ? picaPhysToVirtual(regs[REG_TEX0_ADDR1] << 3) : 0;
        int texW = Math.max(1, (regs[REG_TEX0_DIM] >>> 16) & 0x7FF);
        int texH = Math.max(1, regs[REG_TEX0_DIM] & 0x7FF);
        int texFmt = regs[REG_TEX0_TYPE] & 0xF;

        for (int py = minY; py <= maxY; py++) {
            float cy = py + 0.5f;
            for (int px = minX; px <= maxX; px++) {
                float cx = px + 0.5f;
                float w0 = ((x1 - cx) * (y2 - cy) - (x2 - cx) * (y1 - cy)) * invArea;
                float w1 = ((x2 - cx) * (y0 - cy) - (x0 - cx) * (y2 - cy)) * invArea;
                float w2 = 1.0f - w0 - w1;
                if (w0 < 0.0f || w1 < 0.0f || w2 < 0.0f) continue;

                int zVal = (int) ((w0 * vz[i0] + w1 * vz[i1] + w2 * vz[i2]) * 0x00FF_FFFF);
                int dIdx = py * fbW + px;
                if (depthTest && !compareDepth(zVal, depthBuf[dIdx], depthFunc)) continue;
                if (depthTest && depthWrite) depthBuf[dIdx] = zVal;

                int pr = clamp255((int) ((w0 * vr[i0] + w1 * vr[i1] + w2 * vr[i2]) * 255.0f));
                int pg = clamp255((int) ((w0 * vg[i0] + w1 * vg[i1] + w2 * vg[i2]) * 255.0f));
                int pb = clamp255((int) ((w0 * vb[i0] + w1 * vb[i1] + w2 * vb[i2]) * 255.0f));
                int pa = clamp255((int) ((w0 * va[i0] + w1 * va[i1] + w2 * va[i2]) * 255.0f));
                int primary = (pa << 24) | (pr << 16) | (pg << 8) | pb;

                int texColor = 0xFFFF_FFFF;
                if (tex0Enabled) {
                    float u = w0 * vu[i0] + w1 * vu[i1] + w2 * vu[i2];
                    float v = w0 * vv[i0] + w1 * vv[i1] + w2 * vv[i2];
                    texColor = sampleTextureMorton(texAddr, texW, texH, texFmt, u, v);
                }

                int outArgb = evaluateTev(primary, texColor);
                // PICA200 framebuffer origin (y=0) is at the bottom of the surface (memory row fbH - 1)
                int memY = fbH - 1 - py;
                int dstOff = colorAddr + (memY * fbW + px) * colorBpp;
                if (alphaBlend) {
                    int dst = readPixel(dstOff, colorFmt);
                    outArgb = blendAlpha(outArgb, dst);
                }
                writePixel(dstOff, colorFmt, outArgb);
            }
        }
    }

    /** Evaluates PICA200's 6 TEV color + alpha combiner stages (0x0C0..0x0FF). */
    private int evaluateTev(int primaryArgb, int tex0Argb) {
        int prev = primaryArgb;
        boolean anyConfigured = false;
        for (int stage = 0; stage < 6; stage++) {
            int base = stage < 4 ? (0x0C0 + stage * 8) : (0x0F0 + (stage - 4) * 8);
            int srcReg = regs[base];
            int combReg = regs[base + 2];
            int constReg = regs[base + 3];
            if (srcReg == 0 && combReg == 0) continue;
            anyConfigured = true;
            int src0 = tevSource(srcReg & 0xF, primaryArgb, tex0Argb, constReg, prev);
            int src1 = tevSource((srcReg >>> 4) & 0xF, primaryArgb, tex0Argb, constReg, prev);
            int src2 = tevSource((srcReg >>> 8) & 0xF, primaryArgb, tex0Argb, constReg, prev);
            int rgbRes = combineColors(combReg & 0xF, src0, src1, src2);

            int aSrc0 = tevSource((srcReg >>> 16) & 0xF, primaryArgb, tex0Argb, constReg, prev);
            int aSrc1 = tevSource((srcReg >>> 20) & 0xF, primaryArgb, tex0Argb, constReg, prev);
            int aSrc2 = tevSource((srcReg >>> 24) & 0xF, primaryArgb, tex0Argb, constReg, prev);
            int aRes = combineColors((combReg >>> 16) & 0xF, aSrc0, aSrc1, aSrc2);
            prev = (aRes & 0xFF00_0000) | (rgbRes & 0x00FF_FFFF);
        }
        return anyConfigured ? prev : modulateColors(primaryArgb, tex0Argb);
    }

    private static int tevSource(int id, int primary, int tex0, int constant, int prev) {
        return switch (id) {
            case 0 -> primary;
            case 3 -> tex0;
            case 14 -> ((constant & 0xFF) << 16) | (constant & 0xFF00) | ((constant >>> 16) & 0xFF)
                    | (constant & 0xFF00_0000);
            case 15 -> prev;
            default -> primary;
        };
    }

    private static int combineColors(int op, int c0, int c1, int c2) {
        return switch (op) {
            case 0 -> c0; // REPLACE
            case 1 -> modulateColors(c0, c1); // MODULATE
            case 2 -> addColors(c0, c1); // ADD
            case 4 -> interpolateColors(c0, c1, c2); // INTERPOLATE
            case 5 -> subColors(c0, c1); // SUBTRACT
            default -> c0;
        };
    }

    /** Decodes an 8×8 Morton-tiled PICA200 texture into a linear ARGB8888 buffer for OpenGL upload. */
    // Public Khronos OES_compressed_ETC1_RGB8_texture modifier table
    private static final int[][] ETC1_MODIFIERS = {
            {  2,   8,  -2,   -8 },
            {  5,  17,  -5,  -17 },
            {  9,  29,  -9,  -29 },
            { 13,  42, -13,  -42 },
            { 18,  60, -18,  -60 },
            { 24,  80, -24,  -80 },
            { 33, 106, -33, -106 },
            { 47, 183, -47, -183 }
    };

    public void decodeTextureMortonToArgb(int baseAddr, int w, int h, int fmt, int[] outArgb) {
        if (fmt == 0xC || fmt == 0xD) {
            decodeTextureEtc1ToArgb(baseAddr, w, h, fmt == 0xD, outArgb);
            return;
        }
        int tilesPerRow = Math.max(1, w >>> 3);
        for (int ty = 0; ty < h; ty++) {
            int tileY = ty >>> 3;
            int localY = (ty & 7) << 3;
            int dstRow = ty * w;
            for (int tx = 0; tx < w; tx++) {
                int tileIdx = tileY * tilesPerRow + (tx >>> 3);
                int pixelIdx = (tileIdx << 6) + MORTON_LUT[localY | (tx & 7)];
                outArgb[dstRow + tx] = decodeMortonTexel(baseAddr, fmt, pixelIdx);
            }
        }
    }

    /** Clean-room PICA200 tiled ETC1 (0xC) and ETC1A4 (0xD) texture decoder (8×8 tiles of four 4×4 blocks). */
    private void decodeTextureEtc1ToArgb(int baseAddr, int w, int h, boolean hasAlpha, int[] outArgb) {
        int blockStride = hasAlpha ? 16 : 8;
        int tilesX = Math.max(1, (w + 7) >>> 3);
        int tilesY = Math.max(1, (h + 7) >>> 3);
        for (int ty = 0; ty < tilesY; ty++) {
            for (int tx = 0; tx < tilesX; tx++) {
                int tileBase = baseAddr + (ty * tilesX + tx) * (4 * blockStride);
                for (int sub = 0; sub < 4; sub++) {
                    int bx = (tx << 3) + ((sub & 1) << 2);
                    int by = (ty << 3) + ((sub & 2) << 1);
                    int blkAddr = tileBase + sub * blockStride;
                    long alphaBits = hasAlpha ? readLe64(blkAddr) : -1L;
                    long colorBits = readLe64(hasAlpha ? blkAddr + 8 : blkAddr);
                    decodeEtc1Block(colorBits, alphaBits, hasAlpha, outArgb, w, h, bx, by);
                }
            }
        }
    }

    private long readLe64(int addr) {
        long lo = Integer.toUnsignedLong(mem.read32Concurrent(addr));
        long hi = Integer.toUnsignedLong(mem.read32Concurrent(addr + 4));
        return lo | (hi << 32);
    }

    private static void decodeEtc1Block(long color, long alpha, boolean hasAlpha,
                                        int[] out, int w, int h, int bx, int by) {
        boolean flip = ((color >>> 32) & 1L) != 0L;
        boolean diff = ((color >>> 33) & 1L) != 0L;
        int table1 = (int) ((color >>> 37) & 7L);
        int table2 = (int) ((color >>> 34) & 7L);

        int r1, g1, b1, r2, g2, b2;
        if (diff) {
            int rBase = (int) ((color >>> 59) & 0x1FL);
            int gBase = (int) ((color >>> 51) & 0x1FL);
            int bBase = (int) ((color >>> 43) & 0x1FL);
            int dr = signExtend3((int) ((color >>> 56) & 7L));
            int dg = signExtend3((int) ((color >>> 48) & 7L));
            int db = signExtend3((int) ((color >>> 40) & 7L));
            r1 = (rBase << 3) | (rBase >>> 2);
            g1 = (gBase << 3) | (gBase >>> 2);
            b1 = (bBase << 3) | (bBase >>> 2);
            int r2c = Math.max(0, Math.min(31, rBase + dr));
            int g2c = Math.max(0, Math.min(31, gBase + dg));
            int b2c = Math.max(0, Math.min(31, bBase + db));
            r2 = (r2c << 3) | (r2c >>> 2);
            g2 = (g2c << 3) | (g2c >>> 2);
            b2 = (b2c << 3) | (b2c >>> 2);
        } else {
            r1 = ((int) ((color >>> 60) & 0xFL)) * 17;
            r2 = ((int) ((color >>> 56) & 0xFL)) * 17;
            g1 = ((int) ((color >>> 52) & 0xFL)) * 17;
            g2 = ((int) ((color >>> 48) & 0xFL)) * 17;
            b1 = ((int) ((color >>> 44) & 0xFL)) * 17;
            b2 = ((int) ((color >>> 40) & 0xFL)) * 17;
        }

        int lsb = (int) (color & 0xFFFFL);
        int msb = (int) ((color >>> 16) & 0xFFFFL);
        for (int lx = 0; lx < 4; lx++) {
            int px = bx + lx;
            if (px >= w) continue;
            for (int ly = 0; ly < 4; ly++) {
                int py = by + ly;
                if (py >= h) continue;
                int bitIdx = lx * 4 + ly; // ETC1 column-major pixel order
                boolean secondSub = flip ? (ly >= 2) : (lx >= 2);
                int modIdx = (((msb >>> bitIdx) & 1) << 1) | ((lsb >>> bitIdx) & 1);
                int delta = ETC1_MODIFIERS[secondSub ? table2 : table1][modIdx];
                int r = clamp255((secondSub ? r2 : r1) + delta);
                int g = clamp255((secondSub ? g2 : g1) + delta);
                int b = clamp255((secondSub ? b2 : b1) + delta);
                int a = hasAlpha ? (((int) ((alpha >>> (bitIdx * 4)) & 0xFL)) * 17) : 255;
                out[py * w + px] = (a << 24) | (r << 16) | (g << 8) | b;
            }
        }
    }

    private static int signExtend3(int v) {
        return (v & 4) != 0 ? (v | ~7) : v;
    }

    /** Fast sampled content hash of a PICA200 texture for GPU cache invalidation. */
    public long textureContentHash(int baseAddr, int w, int h, int fmt) {
        int pixels = Math.max(1, w * h);
        int bytes = switch (fmt) {
            case 0 -> pixels * 4;
            case 1 -> pixels * 3;
            case 2, 3, 4, 5, 6 -> pixels * 2;
            case 7, 8, 9, 13 -> pixels;
            case 10, 11, 12 -> Math.max(4, pixels >>> 1);
            default -> pixels;
        };
        bytes = Math.min(512 * 1024, bytes);
        int step = Math.max(4, bytes / 32);
        long hash = 0xcbf29ce484222325L ^ ((long) baseAddr << 16) ^ ((long) w << 4) ^ h ^ (fmt * 31L);
        for (int off = 0; off < bytes; off += step) {
            hash ^= mem.read32Concurrent(baseAddr + off);
            hash *= 0x100000001b3L;
        }
        return hash;
    }

    public int tex0VirtualAddress() {
        return picaPhysToVirtual(regs[REG_TEX0_ADDR1] << 3);
    }

    private int decodeMortonTexel(int baseAddr, int fmt, int pixelIdx) {
        return switch (fmt) {
            case 0 -> {
                int off = baseAddr + pixelIdx * 4;
                int a = mem.read8Concurrent(off);
                int b = mem.read8Concurrent(off + 1);
                int g = mem.read8Concurrent(off + 2);
                int r = mem.read8Concurrent(off + 3);
                yield (a << 24) | (r << 16) | (g << 8) | b;
            }
            case 1 -> {
                int off = baseAddr + pixelIdx * 3;
                int b = mem.read8Concurrent(off);
                int g = mem.read8Concurrent(off + 1);
                int r = mem.read8Concurrent(off + 2);
                yield 0xFF00_0000 | (r << 16) | (g << 8) | b;
            }
            case 2 -> {
                int p = mem.read16Concurrent(baseAddr + pixelIdx * 2);
                int r = ((p >>> 11) & 31) * 255 / 31;
                int g = ((p >>> 6) & 31) * 255 / 31;
                int b = ((p >>> 1) & 31) * 255 / 31;
                int a = (p & 1) != 0 ? 0xFF : 0x00;
                yield (a << 24) | (r << 16) | (g << 8) | b;
            }
            case 3 -> { // RGB565
                int p = mem.read16Concurrent(baseAddr + pixelIdx * 2);
                int r = ((p >>> 11) & 31) * 255 / 31;
                int g = ((p >>> 5) & 63) * 255 / 63;
                int b = (p & 31) * 255 / 31;
                yield 0xFF00_0000 | (r << 16) | (g << 8) | b;
            }
            case 4 -> { // RGBA4
                int p = mem.read16Concurrent(baseAddr + pixelIdx * 2);
                int r = ((p >>> 12) & 15) * 17;
                int g = ((p >>> 8) & 15) * 17;
                int b = ((p >>> 4) & 15) * 17;
                int a = (p & 15) * 17;
                yield (a << 24) | (r << 16) | (g << 8) | b;
            }
            case 5 -> { // LA8
                int off = baseAddr + pixelIdx * 2;
                int a = mem.read8Concurrent(off);
                int lum = mem.read8Concurrent(off + 1);
                yield (a << 24) | (lum << 16) | (lum << 8) | lum;
            }
            case 6 -> { // HILO8
                int off = baseAddr + pixelIdx * 2;
                int g = mem.read8Concurrent(off);
                int r = mem.read8Concurrent(off + 1);
                yield 0xFF00_0000 | (r << 16) | (g << 8);
            }
            case 7 -> { // L8
                int lum = mem.read8Concurrent(baseAddr + pixelIdx);
                yield 0xFF00_0000 | (lum << 16) | (lum << 8) | lum;
            }
            case 8 -> { // A8 (PICA200 sets RGB=0, A=a)
                int a = mem.read8Concurrent(baseAddr + pixelIdx);
                yield (a << 24);
            }
            case 9 -> { // LA4
                int v8 = mem.read8Concurrent(baseAddr + pixelIdx);
                int lum = ((v8 >>> 4) & 15) * 17;
                int a = (v8 & 15) * 17;
                yield (a << 24) | (lum << 16) | (lum << 8) | lum;
            }
            case 10 -> { // L4
                int b8 = mem.read8Concurrent(baseAddr + (pixelIdx >>> 1));
                int lum = (((pixelIdx & 1) == 0 ? (b8 & 15) : ((b8 >>> 4) & 15)) * 17);
                yield 0xFF00_0000 | (lum << 16) | (lum << 8) | lum;
            }
            case 11 -> { // A4 (PICA200 sets RGB=0, A=a)
                int b8 = mem.read8Concurrent(baseAddr + (pixelIdx >>> 1));
                int a = (((pixelIdx & 1) == 0 ? (b8 & 15) : ((b8 >>> 4) & 15)) * 17);
                yield (a << 24);
            }
            default -> 0xFFFF_FFFF;
        };
    }

    /** Samples a PICA200 8×8 Morton Z-order tiled texture. */
    private int sampleTextureMorton(int baseAddr, int w, int h, int fmt, float u, float v) {
        int tx = Math.floorMod((int) (u * w), w);
        int ty = Math.floorMod((int) ((1.0f - v) * h), h);
        int tileX = tx >>> 3;
        int tileY = ty >>> 3;
        int tilesPerRow = Math.max(1, w >>> 3);
        int tileIdx = tileY * tilesPerRow + tileX;
        int pixelInTile = MORTON_LUT[((ty & 7) << 3) | (tx & 7)];
        int pixelIdx = (tileIdx << 6) + pixelInTile;
        return decodeMortonTexel(baseAddr, fmt, pixelIdx);
    }

    // =========================================================================
    // Dual-Screen Presentation with Optional Stereoscopic 3D
    // =========================================================================

    public void presentScreens(int[] outArgb, int outWidth,
                               int topLeftAddr, int topRightAddr, int topStride, int topFmt,
                               int botAddr, int botStride, int botFmt) {
        Arrays.fill(outArgb, 0xFF000000);
        int tl = picaPhysToVirtual(topLeftAddr);
        int tr = picaPhysToVirtual(topRightAddr);
        int bot = picaPhysToVirtual(botAddr);
        int gpuMask = 0;
        if (glBackend != null && (glBackend.hasSurface(tl) || glBackend.hasSurface(bot))) {
            gpuMask = glBackend.presentScreens(outArgb, outWidth, tl, tr, bot, stereoMode.ordinal());
        }
        if (tl != 0 && (gpuMask & 1) == 0) {
            switch (stereoMode) {
                case OFF -> blitGspScreen(outArgb, outWidth, tl, topStride, topFmt, 0, 0, 400, 240);
                case ANAGLYPH -> blitAnaglyph(outArgb, outWidth, tl, tr, topStride, topFmt);
                case SIDE_BY_SIDE -> blitSideBySide(outArgb, outWidth, tl, tr, topStride, topFmt);
            }
        }
        if (bot != 0 && (gpuMask & 2) == 0) {
            blitGspScreen(outArgb, outWidth, bot, botStride, botFmt, 40, 240, 320, 240);
        }
    }

    private void blitGspScreen(int[] out, int outW, int baseAddr, int stride, int fmt,
                               int dstX, int dstY, int w, int h) {
        int bpp = formatBpp(fmt);
        int colStride = stride > 0 ? stride : h * bpp;
        for (int x = 0; x < w; x++) {
            int colAddr = baseAddr + x * colStride;
            for (int y = 0; y < h; y++) {
                int srcOff = colAddr + (h - 1 - y) * bpp;
                out[(dstY + y) * outW + (dstX + x)] = readPixel(srcOff, fmt);
            }
        }
    }

    private void blitAnaglyph(int[] out, int outW, int leftAddr, int rightAddr, int stride, int fmt) {
        int bpp = formatBpp(fmt);
        int colStride = stride > 0 ? stride : 240 * bpp;
        boolean separateRight = rightAddr != 0 && rightAddr != leftAddr;
        for (int x = 0; x < 400; x++) {
            int colL = leftAddr + x * colStride;
            int rx = separateRight ? x : Math.min(399, x + 4);
            int colR = (separateRight ? rightAddr : leftAddr) + rx * colStride;
            for (int y = 0; y < 240; y++) {
                int rowOff = (239 - y) * bpp;
                int left = readPixel(colL + rowOff, fmt);
                int right = readPixel(colR + rowOff, fmt);
                int r = (left >>> 16) & 0xFF;
                int g = (right >>> 8) & 0xFF;
                int b = right & 0xFF;
                out[y * outW + x] = 0xFF00_0000 | (r << 16) | (g << 8) | b;
            }
        }
    }

    private void blitSideBySide(int[] out, int outW, int leftAddr, int rightAddr, int stride, int fmt) {
        int bpp = formatBpp(fmt);
        int colStride = stride > 0 ? stride : 240 * bpp;
        int effRight = (rightAddr != 0) ? rightAddr : leftAddr;
        for (int x = 0; x < 200; x++) {
            int sx = x * 2;
            int colL = leftAddr + sx * colStride;
            int colR = effRight + sx * colStride;
            for (int y = 0; y < 240; y++) {
                int rowOff = (239 - y) * bpp;
                out[y * outW + x] = readPixel(colL + rowOff, fmt);
                out[y * outW + 200 + x] = readPixel(colR + rowOff, fmt);
            }
        }
    }

    // ---- Low-level pixel/format/math helpers ----

    private int colorBufferAddress() {
        int loc = regs[REG_COLOR_LOC];
        return loc == 0 ? 0 : picaPhysToVirtual(loc << 3);
    }

    private int depthBufferAddress() {
        int loc = regs[REG_DEPTH_LOC];
        return loc == 0 ? 0 : picaPhysToVirtual(loc << 3);
    }

    public static int picaPhysToVirtual(int phys) {
        if ((phys & 0xF000_0000) == 0x2000_0000) return N3dsMemory.LINEAR_BASE + (phys - 0x2000_0000);
        if ((phys & 0xFF00_0000) == 0x1F00_0000 && (phys & 0x00FF_FFFF) < 0x0060_0000) {
            return 0x1800_0000 + (phys - 0x1F00_0000);
        }
        return phys;
    }

    private static int formatBpp(int fmt) {
        return switch (fmt) {
            case 0 -> 4; // RGBA8
            case 2, 3, 4 -> 2; // RGB565 / RGB5A1 / RGBA4
            default -> 3; // BGR8
        };
    }

    private int readPixel(int addr, int fmt) {
        return switch (fmt) {
            case 0 -> { // PICA200 RGBA8: byte0=A, byte1=B, byte2=G, byte3=R (0xRRGGBBAA little-endian)
                int a = mem.read8(addr);
                int b = mem.read8(addr + 1);
                int g = mem.read8(addr + 2);
                int r = mem.read8(addr + 3);
                yield ((a == 0 ? 0xFF : a) << 24) | (r << 16) | (g << 8) | b;
            }
            case 2 -> { // RGB565
                int p = mem.read16(addr);
                int r = ((p >>> 11) & 31) * 255 / 31;
                int g = ((p >>> 5) & 63) * 255 / 63;
                int b = (p & 31) * 255 / 31;
                yield 0xFF00_0000 | (r << 16) | (g << 8) | b;
            }
            default -> { // BGR8
                int b = mem.read8(addr);
                int g = mem.read8(addr + 1);
                int r = mem.read8(addr + 2);
                yield 0xFF00_0000 | (r << 16) | (g << 8) | b;
            }
        };
    }

    private void writePixel(int addr, int fmt, int argb) {
        int a = (argb >>> 24) & 0xFF;
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        switch (fmt) {
            case 0 -> { // PICA200 RGBA8: byte0=A, byte1=B, byte2=G, byte3=R (0xRRGGBBAA little-endian)
                mem.write8(addr, a);
                mem.write8(addr + 1, b);
                mem.write8(addr + 2, g);
                mem.write8(addr + 3, r);
            }
            case 2 -> {
                int p = ((r >> 3) << 11) | ((g >> 2) << 5) | (b >> 3);
                mem.write16(addr, p);
            }
            default -> {
                mem.write8(addr, b);
                mem.write8(addr + 1, g);
                mem.write8(addr + 2, r);
            }
        }
    }

    private float readAttrFloat(int base, int fmt, int idx) {
        return switch (fmt) {
            case 0 -> (byte) mem.read8(base + idx);
            case 1 -> mem.read8(base + idx) & 0xFF;
            case 2 -> (short) mem.read16(base + idx * 2);
            default -> Float.intBitsToFloat(mem.read32(base + idx * 4));
        };
    }

    private static int attrTypeSize(int fmt) {
        return switch (fmt) {
            case 0, 1 -> 1;
            case 2 -> 2;
            default -> 4;
        };
    }

    /** Decodes PICA200 24-bit floating-point format (1 sign, 7 exp bias 63, 16 mantissa). */
    public static float decodeFloat24(int raw) {
        int v = raw & 0x00FF_FFFF;
        if ((v & 0x7F_FFFF) == 0) return 0.0f;
        int sign = (v >>> 23) & 1;
        int exp = ((v >>> 16) & 0x7F) - 63 + 127;
        int mant = (v & 0xFFFF) << 7;
        return Float.intBitsToFloat((sign << 31) | ((exp & 0xFF) << 23) | mant);
    }

    /** Encodes a float into PICA200 24-bit format (useful for unit tests). */
    public static int encodeFloat24(float f) {
        if (f == 0.0f) return 0;
        int bits = Float.floatToRawIntBits(f);
        int sign = (bits >>> 31) & 1;
        int exp = ((bits >>> 23) & 0xFF) - 127 + 63;
        int mant = (bits >>> 7) & 0xFFFF;
        return (sign << 23) | ((Math.max(0, Math.min(127, exp))) << 16) | mant;
    }

    private static boolean compareDepth(int src, int dst, int func) {
        return switch (func) {
            case 0 -> false;
            case 1 -> true;
            case 2 -> src == dst;
            case 3 -> src != dst;
            case 4 -> src < dst;
            case 5 -> src <= dst;
            case 6 -> src > dst;
            case 7 -> src >= dst;
            default -> src <= dst;
        };
    }

    private static int modulateColors(int c0, int c1) {
        int a = (((c0 >>> 24) & 0xFF) * ((c1 >>> 24) & 0xFF)) / 255;
        int r = (((c0 >>> 16) & 0xFF) * ((c1 >>> 16) & 0xFF)) / 255;
        int g = (((c0 >>> 8) & 0xFF) * ((c1 >>> 8) & 0xFF)) / 255;
        int b = ((c0 & 0xFF) * (c1 & 0xFF)) / 255;
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static int addColors(int c0, int c1) {
        int a = clamp255(((c0 >>> 24) & 0xFF) + ((c1 >>> 24) & 0xFF));
        int r = clamp255(((c0 >>> 16) & 0xFF) + ((c1 >>> 16) & 0xFF));
        int g = clamp255(((c0 >>> 8) & 0xFF) + ((c1 >>> 8) & 0xFF));
        int b = clamp255((c0 & 0xFF) + (c1 & 0xFF));
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static int subColors(int c0, int c1) {
        int a = clamp255(((c0 >>> 24) & 0xFF) - ((c1 >>> 24) & 0xFF));
        int r = clamp255(((c0 >>> 16) & 0xFF) - ((c1 >>> 16) & 0xFF));
        int g = clamp255(((c0 >>> 8) & 0xFF) - ((c1 >>> 8) & 0xFF));
        int b = clamp255((c0 & 0xFF) - (c1 & 0xFF));
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static int interpolateColors(int c0, int c1, int f) {
        int fa = (f >>> 24) & 0xFF;
        int fr = (f >>> 16) & 0xFF;
        int fg = (f >>> 8) & 0xFF;
        int fb = f & 0xFF;
        int a = (((c0 >>> 24) & 0xFF) * fa + ((c1 >>> 24) & 0xFF) * (255 - fa)) / 255;
        int r = (((c0 >>> 16) & 0xFF) * fr + ((c1 >>> 16) & 0xFF) * (255 - fr)) / 255;
        int g = (((c0 >>> 8) & 0xFF) * fg + ((c1 >>> 8) & 0xFF) * (255 - fg)) / 255;
        int b = ((c0 & 0xFF) * fb + (c1 & 0xFF) * (255 - fb)) / 255;
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static int blendAlpha(int src, int dst) {
        int a = (src >>> 24) & 0xFF;
        int inv = 255 - a;
        int r = (((src >>> 16) & 0xFF) * a + ((dst >>> 16) & 0xFF) * inv) / 255;
        int g = (((src >>> 8) & 0xFF) * a + ((dst >>> 8) & 0xFF) * inv) / 255;
        int b = ((src & 0xFF) * a + (dst & 0xFF) * inv) / 255;
        return 0xFF00_0000 | (r << 16) | (g << 8) | b;
    }

    private static float clamp01(float v) { return v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v); }
    private static int clamp255(int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }
}
