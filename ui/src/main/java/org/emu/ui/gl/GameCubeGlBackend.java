// SPDX-License-Identifier: MIT
package org.emu.ui.gl;

import org.emu.core.GraphicsBackend;
import org.emu.core.ShaderDiskCache;
import org.emu.gamecube.FlipperGlBackend;
import org.emu.gamecube.FlipperGpu;
import org.emu.gamecube.FlipperShaderGen;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Hardware OpenGL 3.3 Core renderer for the Nintendo GameCube Flipper GPU:
 * <ul>
 *   <li>Immediate 16-stage TEV uber-shader for zero first-time compilation stutter;</li>
 *   <li>Asynchronous specialized TEV GLSL shader generation + binary disk cache ({@link ShaderDiskCache});</li>
 *   <li>Race-free emulation-thread texture hashing/decoding + LRU texture cache ({@link GlTextureCache})
 *       covering all 11 Flipper texture formats (including TLUT CI4/CI8/CI14X2) and 8 texture units;</li>
 *   <li>Hardware scissor ({@code BP 0x20/0x21/0x59}), wrap modes, UV scaling ({@code BP 0x30..0x3F})
 *       and Alpha Compare ({@code BP 0xF3});</li>
 *   <li>Offscreen FBO ({@link GlFramebuffer}) supporting 1x/2x internal resolution and optional 4x MSAA.</li>
 * </ul>
 */
public final class GameCubeGlBackend implements FlipperGlBackend, GraphicsBackend {
    private static final int FLOATS_PER_VERTEX = 9; // x, y, z, r, g, b, a, u, v
    private static final int MAX_TRIANGLES = 8192;
    private static final int ASYNC_SLOTS = 16;
    private static final int TEX_CACHE_CAP = 512;

    private static final class GcPacket {
        float[] verts = new float[2048];
        final int[] bpRegs = new int[256];
        final int[] tevReg = new int[4];
        final float[] tevRegFloat = new float[16];
        final int[] konst = new int[4];
        boolean cmode0Written;
        int texMask;
        final long[] texKey = new long[8];
        final int[] texW = new int[8];
        final int[] texH = new int[8];
        final int[] texMipLevels = new int[8];
        final int[] texHash = new int[8];
        final int[] texWrapS = new int[8];
        final int[] texWrapT = new int[8];
        final boolean[] texMagLinear = new boolean[8];
        final boolean[] texMinLinear = new boolean[8];
        final boolean[] texMipLinear = new boolean[8];
        final float[] texMinLod = new float[8];
        final float[] texMaxLod = new float[8];
        final boolean[] texUploadNeeded = new boolean[8];
        final int[][][] texMipPixels = new int[8][11][];
        final float[] uvScale = new float[16];
    }

    private final GlContext context;
    private final boolean ownsContext;
    private final GlShaderLibrary shaders;
    private final GlPipelineState pipelineState = new GlPipelineState();
    private final GlYuvConverter yuvConverter;
    private final GlFramebuffer framebuffer = new GlFramebuffer();
    private final GlFramebuffer xfbFramebuffer = new GlFramebuffer();
    private final GlTextureCache textureCache = new GlTextureCache(TEX_CACHE_CAP);
    private volatile boolean xfbHasContent;

    // Emulation-thread shadow of uploaded texture hashes to avoid decoding on cache hits
    // while guaranteeing zero MEM1/BP race conditions with the async GL thread.
    private final LinkedHashMap<Long, Long> emulTexState = new LinkedHashMap<>(128, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Long> eldest) {
            return size() > TEX_CACHE_CAP - 32;
        }
    };

    private static final String[] U_TEX_NAMES = {
            "uTex0", "uTex1", "uTex2", "uTex3", "uTex4", "uTex5", "uTex6", "uTex7"
    };
    private static final int MAX_BATCH_FLOATS = MAX_TRIANGLES * 3 * FLOATS_PER_VERTEX;

    private final int uberProgram;
    private final int vao;
    private final GlPersistentRingBuffer vertexRing;
    private final GcPacket[] asyncPackets = new GcPacket[ASYNC_SLOTS];
    private int asyncSlotCursor;
    private int inFlightAsync;
    private GcPacket batchPkt;
    private int batchFloatPos;
    private int batchNumStages;
    private int batchTexGen = -1;
    private int batchMemWriteGen = -1;
    private long batchedDrawMerges;

    private final int[] colEnvScratch = new int[16];
    private final int[] alpEnvScratch = new int[16];
    private final int[] trefScratch = new int[16];
    private final int[] kselScratch = new int[8];
    private final float[] tevRegFloat = new float[16];
    private final float[] tevKonstFloat = new float[16];
    private final int[] scissorScratch = new int[4];

    private volatile int internalScale = 1;
    private volatile boolean textureFiltering = false;
    private volatile boolean antiAliasing = false;
    private volatile boolean closed;

    public GameCubeGlBackend(GlContext context, boolean ownsContext, ShaderDiskCache diskCache) {
        this.context = context;
        this.ownsContext = ownsContext;
        GlShaderLibrary[] libBox = new GlShaderLibrary[1];
        GlYuvConverter[] yuvBox = new GlYuvConverter[1];
        GlPersistentRingBuffer[] ringBox = new GlPersistentRingBuffer[1];
        int[] handles = new int[2]; // uberProgram, vao
        context.runSync(() -> {
            GlShaderLibrary lib = new GlShaderLibrary(context, diskCache);
            int uber = lib.getOrCompileSync("gc", "tev_uber_v6",
                    FlipperShaderGen.VERTEX_SHADER, FlipperShaderGen.UBER_FRAGMENT_SHADER);
            if (uber == 0) {
                lib.close();
                throw new IllegalStateException("Falha ao compilar uber-shader TEV do GameCube.");
            }
            yuvBox[0] = new GlYuvConverter(lib);
            GlPersistentRingBuffer ring = new GlPersistentRingBuffer(GL15.GL_ARRAY_BUFFER,
                    MAX_TRIANGLES * 3 * FLOATS_PER_VERTEX * Float.BYTES);
            int genVao = GL30.glGenVertexArrays();
            GL30.glBindVertexArray(genVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, ring.bufferId());
            int stride = FLOATS_PER_VERTEX * 4;
            GL20.glEnableVertexAttribArray(0);
            GL20.glVertexAttribPointer(0, 3, GL11.GL_FLOAT, false, stride, 0L);
            GL20.glEnableVertexAttribArray(1);
            GL20.glVertexAttribPointer(1, 4, GL11.GL_FLOAT, false, stride, 12L);
            GL20.glEnableVertexAttribArray(2);
            GL20.glVertexAttribPointer(2, 2, GL11.GL_FLOAT, false, stride, 28L);
            GL30.glBindVertexArray(0);

            framebuffer.ensureSize(FlipperGpu.EFB_WIDTH, FlipperGpu.EFB_HEIGHT, false);
            libBox[0] = lib;
            ringBox[0] = ring;
            handles[0] = uber;
            handles[1] = genVao;
        });
        this.shaders = libBox[0];
        this.yuvConverter = yuvBox[0];
        this.vertexRing = ringBox[0];
        this.uberProgram = handles[0];
        this.vao = handles[1];
        for (int i = 0; i < ASYNC_SLOTS; i++) asyncPackets[i] = new GcPacket();
        precompileCommonShaders();
        clearEfb(0xFF000000, 0x00FF_FFFF);
    }

    /** Pre-compiles predictable Flipper TEV variants asynchronously on game open (low-priority pool). */
    private void precompileCommonShaders() {
        int[] texReplaceBp = new int[256];
        texReplaceBp[0xC0] = 0x08_FFF8; // d=tex, a=0, b=0, c=0, clamp=1
        texReplaceBp[0xC1] = 0x08_0040; // d=tex.a, clamp=1
        texReplaceBp[0x28] = 0x040;     // tex0 enabled
        int[] modBp = new int[256];
        modBp[0xC0] = 0x08_F8AF; // a=0, b=tex, c=ras, d=0, clamp=1
        modBp[0xC1] = 0x08_E970; // a=0, b=tex.a, c=ras.a, d=0, clamp=1
        modBp[0x28] = 0x040;
        int[] rasOnlyBp = new int[256];
        rasOnlyBp[0xC0] = 0x08_FFFA; // d=ras, clamp=1
        rasOnlyBp[0xC1] = 0x08_0050; // d=ras.a, clamp=1
        int[] konstFadeBp = new int[256];
        konstFadeBp[0xC0] = 0x08_FFFE; // d=konst, clamp=1 (cutscene fade/fill overlay)
        konstFadeBp[0xC1] = 0x08_0060; // d=konst.a, clamp=1
        int[] fogModBp = modBp.clone();
        fogModBp[0xEE] = (2 << 21);    // Linear cutscene fog

        shaders.precompilePredictableAsync("gc", FlipperShaderGen.VERTEX_SHADER, java.util.List.of(
                makeVariant(1, texReplaceBp, 1),
                makeVariant(1, modBp, 1),
                makeVariant(1, rasOnlyBp, 0),
                makeVariant(1, konstFadeBp, 0),
                makeVariant(1, fogModBp, 1)
        ));
    }

    private static GlShaderLibrary.PredictableVariant makeVariant(int stages, int[] bp, int texMask) {
        FlipperGpu.normalizeKselSwaps(bp, false);
        String key = FlipperShaderGen.stateKey(stages, bp, texMask);
        int[] col = new int[stages];
        int[] alp = new int[stages];
        int[] tref = new int[stages];
        int[] ksel = new int[8];
        System.arraycopy(bp, 0xF6, ksel, 0, 8);
        for (int s = 0; s < stages; s++) {
            col[s] = bp[0xC0 + s * 2];
            alp[s] = bp[0xC1 + s * 2];
            int tr = bp[0x28 + (s >>> 1)];
            tref[s] = (s & 1) == 0 ? (tr & 0xFFF) : ((tr >>> 12) & 0xFFF);
        }
        return new GlShaderLibrary.PredictableVariant(key,
                () -> FlipperShaderGen.generateSpecializedFragment(stages, col, alp, tref, ksel, texMask));
    }

    public static GameCubeGlBackend tryCreate() {
        GlContext ctx = GlContext.tryCreate();
        if (ctx == null) return null;
        try {
            ShaderDiskCache cache = new ShaderDiskCache(ShaderDiskCache.defaultDirectory(), ctx.driverCacheKey());
            return new GameCubeGlBackend(ctx, true, cache);
        } catch (Throwable t) {
            ctx.close();
            return null;
        }
    }

    @Override
    public void reset() {
        if (closed) return;
        batchPkt = null;
        batchFloatPos = 0;
        batchTexGen = -1;
        batchMemWriteGen = -1;
        inFlightAsync = 0;
        emulTexState.clear();
        context.runSync(() -> {
            textureCache.clear();
            xfbHasContent = false;
            xfbFramebuffer.resetPboPipeline();
            pipelineState.invalidate();
            clearEfbOnGlThread(0xFF000000, 0x00FF_FFFF);
        });
    }

    @Override
    public void invalidateTextureCache() {
        flushBatch();
        batchTexGen = -1;
        batchMemWriteGen = -1;
        emulTexState.clear();
    }

    @Override
    public void setQuality(int internalScale, boolean textureFiltering, boolean antiAliasing) {
        flushBatch();
        this.internalScale = Math.max(1, Math.min(2, internalScale));
        this.textureFiltering = textureFiltering;
        this.antiAliasing = antiAliasing;
    }

    @Override
    public void clearEfb(int clearArgb, int clearZ) {
        if (closed) return;
        flushBatch();
        inFlightAsync++;
        context.submitAsync(() -> clearEfbOnGlThread(clearArgb, clearZ));
    }

    @Override
    public void clearEfbRect(int clearArgb, int clearZ, int sx, int sy, int sw, int sh) {
        if (closed) return;
        flushBatch();
        inFlightAsync++;
        context.submitAsync(() -> {
            framebuffer.ensureSize(FlipperGpu.EFB_WIDTH * internalScale, FlipperGpu.EFB_HEIGHT * internalScale, antiAliasing);
            framebuffer.bindForDraw();
            int scale = internalScale;
            int glX = Math.max(0, sx * scale);
            int glY = Math.max(0, (FlipperGpu.EFB_HEIGHT - sy - sh) * scale);
            int glW = Math.max(0, sw * scale);
            int glH = Math.max(0, sh * scale);
            GL11.glEnable(GL11.GL_SCISSOR_TEST);
            GL11.glScissor(glX, glY, glW, glH);
            GL11.glColorMask(true, true, true, true);
            float a = ((clearArgb >>> 24) & 0xFF) / 255.0f;
            float r = ((clearArgb >>> 16) & 0xFF) / 255.0f;
            float g = ((clearArgb >>> 8) & 0xFF) / 255.0f;
            float b = (clearArgb & 0xFF) / 255.0f;
            pipelineState.setDepth(false, GL11.GL_LEQUAL, true);
            GL11.glClearColor(r, g, b, a);
            GL11.glClearDepth((clearZ & 0x00FF_FFFF) / 16777215.0);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
        });
    }

    private void clearEfbOnGlThread(int clearArgb, int clearZ) {
        framebuffer.ensureSize(FlipperGpu.EFB_WIDTH * internalScale, FlipperGpu.EFB_HEIGHT * internalScale, antiAliasing);
        framebuffer.bindForDraw();
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GL11.glColorMask(true, true, true, true);
        float a = ((clearArgb >>> 24) & 0xFF) / 255.0f;
        float r = ((clearArgb >>> 16) & 0xFF) / 255.0f;
        float g = ((clearArgb >>> 8) & 0xFF) / 255.0f;
        float b = (clearArgb & 0xFF) / 255.0f;
        pipelineState.setDepth(false, GL11.GL_LEQUAL, true);
        GL11.glClearColor(r, g, b, a);
        GL11.glClearDepth((clearZ & 0x00FF_FFFF) / 16777215.0);
        GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);
    }

    private void flushBatch() {
        if (batchPkt == null || batchFloatPos <= 0) {
            batchPkt = null;
            batchFloatPos = 0;
            return;
        }
        final GcPacket pkt = batchPkt;
        final int finalVerts = batchFloatPos / FLOATS_PER_VERTEX;
        batchPkt = null;
        batchFloatPos = 0;
        inFlightAsync++;
        context.submitAsync(() -> drawPrimitiveOnGlThread(pkt, finalVerts));
    }

    private boolean canMergeIntoBatch(int numStages, int[] bpRegs, int[] tevRegArgb, int[] kSrc,
                                      FlipperGpu gpu, int neededFloats) {
        if (batchPkt == null || batchFloatPos + neededFloats > MAX_BATCH_FLOATS) return false;
        if (numStages != batchNumStages || gpu.texInvalidationGen() != batchTexGen
                || gpu.texMemWriteGen() != batchMemWriteGen || gpu.hasWrittenCmode0() != batchPkt.cmode0Written) return false;
        int[] prev = batchPkt.bpRegs;
        if (bpRegs[0x00] != prev[0x00] || bpRegs[0x40] != prev[0x40] || bpRegs[0x41] != prev[0x41]
                || bpRegs[0x20] != prev[0x20] || bpRegs[0x21] != prev[0x21] || bpRegs[0x59] != prev[0x59]
                || bpRegs[0xF3] != prev[0xF3]
                || bpRegs[0xEE] != prev[0xEE] || bpRegs[0xF1] != prev[0xF1] || bpRegs[0xF2] != prev[0xF2]) {
            return false;
        }
        for (int r = 0; r < 4; r++) {
            if (tevRegArgb[r] != batchPkt.tevReg[r] || kSrc[r] != batchPkt.konst[r]) return false;
        }
        for (int k = 0; k < 8; k++) {
            int curK = bpRegs[0xF6 + k];
            if (!gpu.hasWrittenKsel() && (curK & 0xF) == 0 && (bpRegs[0xF6 + (k ^ 1)] & 0xF) == 0) {
                curK |= ((k & 1) == 0 ? 0x04 : 0x0E);
            }
            if (curK != prev[0xF6 + k]) return false;
        }
        for (int s = 0; s < numStages; s++) {
            if (bpRegs[0xC0 + s * 2] != prev[0xC0 + s * 2]
                    || bpRegs[0xC1 + s * 2] != prev[0xC1 + s * 2]) return false;
            if ((s & 1) == 0 && bpRegs[0x28 + (s >>> 1)] != prev[0x28 + (s >>> 1)]) return false;
        }
        int mask = batchPkt.texMask;
        for (int m = 0; m < 8; m++) {
            if ((mask & (1 << m)) == 0) continue;
            if (bpRegs[FlipperGpu.texImage0Reg(m)] != prev[FlipperGpu.texImage0Reg(m)]
                    || bpRegs[FlipperGpu.texImage3Reg(m)] != prev[FlipperGpu.texImage3Reg(m)]
                    || bpRegs[FlipperGpu.texTlutReg(m)] != prev[FlipperGpu.texTlutReg(m)]
                    || bpRegs[FlipperGpu.texMode0Reg(m)] != prev[FlipperGpu.texMode0Reg(m)]
                    || bpRegs[FlipperGpu.texMode1Reg(m)] != prev[FlipperGpu.texMode1Reg(m)]
                    || bpRegs[0x30 + m * 2] != prev[0x30 + m * 2]
                    || bpRegs[0x31 + m * 2] != prev[0x31 + m * 2]) {
                return false;
            }
        }
        return true;
    }

    private static int primitiveTriangleCount(int primType, int n) {
        return switch (primType) {
            case 0x80 -> (n / 4) * 2;
            case 0x90 -> n / 3;
            case 0x98, 0xA0 -> Math.max(0, n - 2);
            default -> 0;
        };
    }

    @Override
    public void drawPrimitive(int primType, int n,
                              float[] vx, float[] vy, float[] vz, int[] vcol, float[] vu, float[] vv,
                              int[] bpRegs, int[] tevRegArgb, FlipperGpu gpu) {
        if (closed || n < 3) return;
        int tris = primitiveTriangleCount(primType, n);
        if (tris <= 0) return;
        int neededFloats = tris * 3 * FLOATS_PER_VERTEX;
        int numStages = Math.max(1, Math.min(16, ((bpRegs[0x00] >>> 10) & 0xF) + 1));
        int[] kSrc = gpu.tevKonstArgb();

        if (canMergeIntoBatch(numStages, bpRegs, tevRegArgb, kSrc, gpu, neededFloats)) {
            GcPacket pkt = batchPkt;
            if (pkt.verts.length < batchFloatPos + neededFloats) {
                pkt.verts = java.util.Arrays.copyOf(pkt.verts, Math.min(MAX_BATCH_FLOATS,
                        Math.max(pkt.verts.length * 2, batchFloatPos + neededFloats)));
            }
            batchFloatPos = emitPrimitive(pkt.verts, batchFloatPos, primType, n, vx, vy, vz, vcol, vu, vv);
            batchedDrawMerges++;
            return;
        }

        flushBatch();
        if (inFlightAsync >= ASYNC_SLOTS - 1) {
            context.drainAsync();
            inFlightAsync = 0;
        }
        GcPacket pkt = asyncPackets[(asyncSlotCursor++) & (ASYNC_SLOTS - 1)];
        int cap = Math.min(MAX_BATCH_FLOATS, Math.max(2048, neededFloats));
        if (pkt.verts.length < cap) {
            pkt.verts = new float[cap];
        }
        int floatPos = emitPrimitive(pkt.verts, 0, primType, n, vx, vy, vz, vcol, vu, vv);
        if (floatPos == 0) return;

        System.arraycopy(bpRegs, 0, pkt.bpRegs, 0, Math.min(bpRegs.length, pkt.bpRegs.length));
        gpu.normalizeKselSwaps(pkt.bpRegs);
        System.arraycopy(tevRegArgb, 0, pkt.tevReg, 0, Math.min(tevRegArgb.length, pkt.tevReg.length));
        int[] signedRegs = gpu.tevRegSigned();
        for (int r = 0; r < 4; r++) {
            int argb = tevRegArgb[r];
            int sr = signedRegs[r * 4], sg = signedRegs[r * 4 + 1], sb = signedRegs[r * 4 + 2], sa = signedRegs[r * 4 + 3];
            int packed = (clamp255(sa) << 24) | (clamp255(sr) << 16) | (clamp255(sg) << 8) | clamp255(sb);
            if (packed == argb) {
                pkt.tevRegFloat[r * 4]     = sr * (1.0f / 255.0f);
                pkt.tevRegFloat[r * 4 + 1] = sg * (1.0f / 255.0f);
                pkt.tevRegFloat[r * 4 + 2] = sb * (1.0f / 255.0f);
                pkt.tevRegFloat[r * 4 + 3] = sa * (1.0f / 255.0f);
            } else {
                pkt.tevRegFloat[r * 4]     = ((argb >>> 16) & 0xFF) * (1.0f / 255.0f);
                pkt.tevRegFloat[r * 4 + 1] = ((argb >>> 8) & 0xFF) * (1.0f / 255.0f);
                pkt.tevRegFloat[r * 4 + 2] = (argb & 0xFF) * (1.0f / 255.0f);
                pkt.tevRegFloat[r * 4 + 3] = ((argb >>> 24) & 0xFF) * (1.0f / 255.0f);
            }
        }
        System.arraycopy(kSrc, 0, pkt.konst, 0, Math.min(kSrc.length, pkt.konst.length));
        pkt.cmode0Written = gpu.hasWrittenCmode0();

        // Capture & decode any dirty/new textures deterministically on the emulation thread
        // (prevents MEM1/BP/TLUT writes from racing with async GL execution).
        int texMask = 0;
        for (int m = 0; m < 8; m++) {
            pkt.texUploadNeeded[m] = false;
            pkt.uvScale[m * 2] = 1.0f;
            pkt.uvScale[m * 2 + 1] = 1.0f;
        }
        for (int s = 0; s < numStages; s++) {
            int tref = bpRegs[0x28 + (s >>> 1)];
            int trefHalf = (s & 1) == 0 ? (tref & 0xFFF) : ((tref >>> 12) & 0xFFF);
            if ((trefHalf & 0x40) == 0) continue;
            int m = trefHalf & 7;
            int coord = (trefHalf >>> 3) & 7;
            if ((texMask & (1 << m)) != 0) continue;
            int img0 = bpRegs[FlipperGpu.texImage0Reg(m)];
            int img3 = bpRegs[FlipperGpu.texImage3Reg(m)];
            if (img3 == 0) continue;
            int w = (img0 & 0x3FF) + 1;
            int h = ((img0 >>> 10) & 0x3FF) + 1;
            if (w <= 0 || h <= 0 || w > 1024 || h > 1024) continue;
            int tlut = bpRegs[FlipperGpu.texTlutReg(m)];
            int mode0 = bpRegs[FlipperGpu.texMode0Reg(m)];
            int mode1 = bpRegs[FlipperGpu.texMode1Reg(m)];
            int mipLevels = FlipperGpu.mipLevelCount(m, bpRegs);
            long key = ((long) img3 << 32) ^ Integer.toUnsignedLong(img0) ^ ((long) (tlut & 0xFFF) << 52);
            gpu.textureMemoryVersion(m, bpRegs);
            int hash = gpu.textureContentHash(m, bpRegs);
            long stateTag = ((long) w << 48) | ((long) h << 36) | ((long) mipLevels << 32) | Integer.toUnsignedLong(hash);
            Long prevTag = emulTexState.get(key);
            if (prevTag == null || prevTag != stateTag) {
                boolean ok = true;
                for (int l = 0; l < mipLevels; l++) {
                    int mw = Math.max(1, w >>> l);
                    int mh = Math.max(1, h >>> l);
                    int needed = mw * mh;
                    if (pkt.texMipPixels[m][l] == null || pkt.texMipPixels[m][l].length < needed) {
                        pkt.texMipPixels[m][l] = new int[needed];
                    }
                    if (gpu.decodeTextureMipLevel(m, l, bpRegs, pkt.texMipPixels[m][l]) == 0) {
                        ok = false;
                        break;
                    }
                }
                if (!ok) continue;
                pkt.texUploadNeeded[m] = true;
                emulTexState.put(key, stateTag);
            }
            int minF = (mode0 >>> 5) & 7;
            boolean hwMagLin = (mode0 & 0x10) != 0;
            boolean hwMinLin = (minF >= 4);
            boolean hwMipLin = (minF == 2 || minF == 6);
            float minLod = mipLevels > 1 ? Math.min(mipLevels - 1, (mode1 & 0xFF) / 16.0f) : 0.0f;
            float maxLod = mipLevels > 1 ? Math.min(mipLevels - 1, ((mode1 >>> 8) & 0xFF) / 16.0f) : 0.0f;
            pkt.texKey[m] = key;
            pkt.texW[m] = w;
            pkt.texH[m] = h;
            pkt.texMipLevels[m] = mipLevels;
            pkt.texHash[m] = hash;
            pkt.texWrapS[m] = mapWrapMode(mode0 & 3);
            pkt.texWrapT[m] = mapWrapMode((mode0 >>> 2) & 3);
            pkt.texMagLinear[m] = textureFiltering || hwMagLin;
            pkt.texMinLinear[m] = textureFiltering || hwMinLin;
            pkt.texMipLinear[m] = hwMipLin;
            pkt.texMinLod[m] = minLod;
            pkt.texMaxLod[m] = Math.max(minLod, maxLod);
            pkt.uvScale[m * 2] = gpu.uvScaleS(m, coord, bpRegs);
            pkt.uvScale[m * 2 + 1] = gpu.uvScaleT(m, coord, bpRegs);
            texMask |= (1 << m);
        }
        pkt.texMask = texMask;
        batchPkt = pkt;
        batchFloatPos = floatPos;
        batchNumStages = numStages;
        batchTexGen = gpu.texInvalidationGen();
        batchMemWriteGen = gpu.texMemWriteGen();
    }

    private static int emitPrimitive(float[] dst, int pos, int primType, int n,
                                     float[] vx, float[] vy, float[] vz, int[] vcol, float[] vu, float[] vv) {
        switch (primType) {
            case 0x80 -> { // GX_QUADS
                for (int i = 0; i + 3 < n && pos + 6 * FLOATS_PER_VERTEX <= dst.length; i += 4) {
                    pos = putVert(dst, pos, vx, vy, vz, vcol, vu, vv, i);
                    pos = putVert(dst, pos, vx, vy, vz, vcol, vu, vv, i + 1);
                    pos = putVert(dst, pos, vx, vy, vz, vcol, vu, vv, i + 2);
                    pos = putVert(dst, pos, vx, vy, vz, vcol, vu, vv, i);
                    pos = putVert(dst, pos, vx, vy, vz, vcol, vu, vv, i + 2);
                    pos = putVert(dst, pos, vx, vy, vz, vcol, vu, vv, i + 3);
                }
            }
            case 0x90 -> { // GX_TRIANGLES
                for (int i = 0; i + 2 < n && pos + 3 * FLOATS_PER_VERTEX <= dst.length; i += 3) {
                    pos = putVert(dst, pos, vx, vy, vz, vcol, vu, vv, i);
                    pos = putVert(dst, pos, vx, vy, vz, vcol, vu, vv, i + 1);
                    pos = putVert(dst, pos, vx, vy, vz, vcol, vu, vv, i + 2);
                }
            }
            case 0x98 -> { // GX_TRIANGLE_STRIP
                for (int i = 0; i + 2 < n && pos + 3 * FLOATS_PER_VERTEX <= dst.length; i++) {
                    pos = putVert(dst, pos, vx, vy, vz, vcol, vu, vv, i);
                    pos = putVert(dst, pos, vx, vy, vz, vcol, vu, vv, i + 1);
                    pos = putVert(dst, pos, vx, vy, vz, vcol, vu, vv, i + 2);
                }
            }
            case 0xA0 -> { // GX_TRIANGLE_FAN
                for (int i = 1; i + 1 < n && pos + 3 * FLOATS_PER_VERTEX <= dst.length; i++) {
                    pos = putVert(dst, pos, vx, vy, vz, vcol, vu, vv, 0);
                    pos = putVert(dst, pos, vx, vy, vz, vcol, vu, vv, i);
                    pos = putVert(dst, pos, vx, vy, vz, vcol, vu, vv, i + 1);
                }
            }
            default -> { }
        }
        return pos;
    }

    private void drawPrimitiveOnGlThread(GcPacket pkt, int vertsWritten) {
        int[] bpRegs = pkt.bpRegs;
        int[] tevRegArgb = pkt.tevReg;
        int[] konstArgb = pkt.konst;

        framebuffer.ensureSize(FlipperGpu.EFB_WIDTH * internalScale, FlipperGpu.EFB_HEIGHT * internalScale, antiAliasing);
        framebuffer.bindForDraw();

        // Hardware scissor test (BP 0x20/0x21/0x59)
        if (FlipperGpu.computeScissorRect(bpRegs, scissorScratch)) {
            int scale = internalScale;
            int sx0 = scissorScratch[0];
            int sy0 = scissorScratch[1];
            int sx1 = scissorScratch[2];
            int sy1 = scissorScratch[3];
            GL11.glEnable(GL11.GL_SCISSOR_TEST);
            GL11.glScissor(sx0 * scale, (FlipperGpu.EFB_HEIGHT - sy1) * scale,
                    Math.max(0, (sx1 - sx0) * scale), Math.max(0, (sy1 - sy0) * scale));
        } else {
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
        }

        // Depth & blend state via pipeline state cache (eliminates redundant GL driver calls)
        int zMode = bpRegs[0x40];
        boolean zEnable = (zMode & 1) != 0;
        if (zEnable) {
            pipelineState.setDepth(true, mapDepthFunc((zMode >>> 1) & 7), (zMode & 16) != 0);
        } else {
            pipelineState.setDepth(false, GL11.GL_LEQUAL, false);
        }
        int blendMode = bpRegs[0x41];
        boolean colorUpdate = !pkt.cmode0Written || (blendMode & 8) != 0;
        boolean alphaUpdate = !pkt.cmode0Written || (blendMode & 16) != 0;
        GL11.glColorMask(colorUpdate, colorUpdate, colorUpdate, alphaUpdate);
        if ((blendMode & 1) != 0) {
            boolean subtract = (blendMode & (1 << 11)) != 0;
            int srcFactor = mapBlendFactor((blendMode >>> 8) & 7, true);
            int dstFactor = mapBlendFactor((blendMode >>> 5) & 7, false);
            pipelineState.setBlend(true, srcFactor, dstFactor,
                    subtract ? GL14.GL_FUNC_REVERSE_SUBTRACT : GL14.GL_FUNC_ADD);
        } else {
            pipelineState.setBlend(false, GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL14.GL_FUNC_ADD);
        }
        pipelineState.setCullFace(false);

        // Bind active Flipper texture maps (TX0..TX7) from pre-validated packet snapshot
        int numStages = Math.max(1, Math.min(16, ((bpRegs[0x00] >>> 10) & 0xF) + 1));
        for (int k = 0; k < 8; k++) {
            kselScratch[k] = bpRegs[0xF6 + k];
        }
        for (int s = 0; s < numStages; s++) {
            colEnvScratch[s] = bpRegs[0xC0 + s * 2];
            alpEnvScratch[s] = bpRegs[0xC1 + s * 2];
            int tref = bpRegs[0x28 + (s >>> 1)];
            trefScratch[s] = (s & 1) == 0 ? (tref & 0xFFF) : ((tref >>> 12) & 0xFFF);
        }
        int texPresentMask = 0;
        int requestedMask = pkt.texMask;
        for (int m = 0; m < 8; m++) {
            if ((requestedMask & (1 << m)) == 0) continue;
            if (bindPacketTexture(m, pkt)) {
                texPresentMask |= (1 << m);
            }
        }

        // Select specialized cached shader or immediate uber-shader (zero allocations on cache hit!)
        String key = FlipperShaderGen.stateKey(numStages, bpRegs, texPresentMask);
        int prog = shaders.lookupCached("gc", key);
        if (prog == 0) {
            final int stagesCopy = numStages;
            final int[] colCopy = colEnvScratch.clone();
            final int[] alpCopy = alpEnvScratch.clone();
            final int[] trefCopy = trefScratch.clone();
            final int[] kselCopy = kselScratch.clone();
            final int texMaskCopy = texPresentMask;
            prog = shaders.getSpecializedOrFallback("gc", key, uberProgram, FlipperShaderGen.VERTEX_SHADER,
                    () -> FlipperShaderGen.generateSpecializedFragment(stagesCopy, colCopy, alpCopy, trefCopy, kselCopy, texMaskCopy));
        }

        pipelineState.useProgram(prog);
        int locGpuXform = shaders.uniformLocation(prog, "uUseGpuTransform");
        if (locGpuXform >= 0) GL20.glUniform1i(locGpuXform, 0);
        System.arraycopy(pkt.tevRegFloat, 0, tevRegFloat, 0, 16);
        for (int r = 0; r < 4; r++) {
            int kargb = konstArgb[r];
            tevKonstFloat[r * 4] = ((kargb >>> 16) & 0xFF) / 255.0f;
            tevKonstFloat[r * 4 + 1] = ((kargb >>> 8) & 0xFF) / 255.0f;
            tevKonstFloat[r * 4 + 2] = (kargb & 0xFF) / 255.0f;
            tevKonstFloat[r * 4 + 3] = ((kargb >>> 24) & 0xFF) / 255.0f;
        }
        int locTevReg = shaders.uniformLocation(prog, "uTevReg");
        if (locTevReg >= 0) GL20.glUniform4fv(locTevReg, tevRegFloat);
        int locKonst = shaders.uniformLocation(prog, "uKonst");
        if (locKonst >= 0) GL20.glUniform4fv(locKonst, tevKonstFloat);
        int locUvScale = shaders.uniformLocation(prog, "uUvScale");
        if (locUvScale >= 0) GL20.glUniform2fv(locUvScale, pkt.uvScale);
        int locAlphaComp = shaders.uniformLocation(prog, "uAlphaComp");
        if (locAlphaComp >= 0) GL20.glUniform1i(locAlphaComp, bpRegs[0xF3]);

        int fogParam3 = bpRegs[0xEE];
        int fogType = (fogParam3 >>> 21) & 7;
        int locFogType = shaders.uniformLocation(prog, "uFogType");
        if (locFogType >= 0) GL20.glUniform1i(locFogType, fogType);
        if (fogType != 0) {
            int fogCol = bpRegs[0xF2];
            int locFogCol = shaders.uniformLocation(prog, "uFogColor");
            if (locFogCol >= 0) {
                GL20.glUniform3f(locFogCol,
                        ((fogCol >>> 16) & 0xFF) / 255.0f,
                        ((fogCol >>> 8) & 0xFF) / 255.0f,
                        (fogCol & 0xFF) / 255.0f);
            }
            float aScale = decodeFlipperFogFloat(bpRegs[0xEE]);
            float cOff = decodeFlipperFogFloat(bpRegs[0xF1]);
            int locFogP = shaders.uniformLocation(prog, "uFogParams");
            if (locFogP >= 0) GL20.glUniform2f(locFogP, aScale, cOff);
        }
        for (int m = 0; m < 8; m++) {
            int loc = shaders.uniformLocation(prog, U_TEX_NAMES[m]);
            if (loc >= 0) GL20.glUniform1i(loc, m);
        }
        if (prog == uberProgram) {
            GL20.glUniform1i(shaders.uniformLocation(prog, "uNumStages"), numStages);
            GL20.glUniform1iv(shaders.uniformLocation(prog, "uColEnv"), colEnvScratch);
            GL20.glUniform1iv(shaders.uniformLocation(prog, "uAlpEnv"), alpEnvScratch);
            GL20.glUniform1iv(shaders.uniformLocation(prog, "uTref"), trefScratch);
            GL20.glUniform1iv(shaders.uniformLocation(prog, "uKsel"), kselScratch);
            GL20.glUniform1i(shaders.uniformLocation(prog, "uTexPresent"), texPresentMask);
        }

        int strideBytes = FLOATS_PER_VERTEX * Float.BYTES;
        int byteOffset = vertexRing.writeFloats(pkt.verts, vertsWritten * FLOATS_PER_VERTEX, strideBytes);
        int firstVertex = byteOffset / strideBytes;
        pipelineState.bindVertexArray(vao);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, firstVertex, vertsWritten);
    }

    private boolean bindPacketTexture(int map, GcPacket pkt) {
        long key = pkt.texKey[map];
        int w = pkt.texW[map];
        int h = pkt.texH[map];
        int mipLevels = pkt.texMipLevels[map];
        int hash = pkt.texHash[map];
        int wrapS = pkt.texWrapS[map];
        int wrapT = pkt.texWrapT[map];
        if (!pkt.texUploadNeeded[map]) {
            int texId = textureCache.lookup(key, w, h, mipLevels, hash);
            if (texId != 0) {
                pipelineState.bindTexture2D(map, texId);
                textureCache.updateSamplerParams(texId, mipLevels, pkt.texMagLinear[map], pkt.texMinLinear[map],
                        pkt.texMipLinear[map], wrapS, wrapT, pkt.texMinLod[map], pkt.texMaxLod[map]);
                return true;
            }
            if (pkt.texMipPixels[map][0] == null || pkt.texMipPixels[map][0].length < w * h) {
                return false;
            }
        }
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + map);
        int uploaded = textureCache.uploadArgbMipmaps(key, w, h, mipLevels, hash, pkt.texMipPixels[map],
                pkt.texMagLinear[map], pkt.texMinLinear[map], pkt.texMipLinear[map],
                wrapS, wrapT, pkt.texMinLod[map], pkt.texMaxLod[map]);
        pipelineState.markTextureUnitDirty(map);
        pipelineState.bindTexture2D(map, uploaded);
        return true;
    }

    private static int clamp255(int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }

    private static int mapWrapMode(int flipperWrap) {
        return switch (flipperWrap & 3) {
            case 0 -> GL12.GL_CLAMP_TO_EDGE;
            case 2 -> GL14.GL_MIRRORED_REPEAT;
            default -> GL11.GL_REPEAT;
        };
    }

    private static int putVert(float[] dst, int p, float[] vx, float[] vy, float[] vz, int[] vcol, float[] vu, float[] vv, int idx) {
        int c = vcol[idx];
        dst[p]     = vx[idx];
        dst[p + 1] = vy[idx];
        dst[p + 2] = vz[idx];
        dst[p + 3] = ((c >>> 16) & 0xFF) * (1.0f / 255.0f);
        dst[p + 4] = ((c >>> 8) & 0xFF) * (1.0f / 255.0f);
        dst[p + 5] = (c & 0xFF) * (1.0f / 255.0f);
        dst[p + 6] = ((c >>> 24) & 0xFF) * (1.0f / 255.0f);
        dst[p + 7] = vu[idx];
        dst[p + 8] = vv[idx];
        return p + FLOATS_PER_VERTEX;
    }

    private static int mapBlendFactor(int code, boolean isSrc) {
        return switch (code) {
            case 0 -> GL11.GL_ZERO;
            case 1 -> GL11.GL_ONE;
            case 2 -> isSrc ? GL11.GL_DST_COLOR : GL11.GL_SRC_COLOR;
            case 3 -> isSrc ? GL11.GL_ONE_MINUS_DST_COLOR : GL11.GL_ONE_MINUS_SRC_COLOR;
            case 4 -> GL11.GL_SRC_ALPHA;
            case 5 -> GL11.GL_ONE_MINUS_SRC_ALPHA;
            case 6 -> GL11.GL_DST_ALPHA;
            default -> GL11.GL_ONE_MINUS_DST_ALPHA;
        };
    }

    private static int mapDepthFunc(int func) {
        return switch (func) {
            case 0 -> GL11.GL_NEVER;
            case 1 -> GL11.GL_LESS;
            case 2 -> GL11.GL_EQUAL;
            case 3 -> GL11.GL_LEQUAL;
            case 4 -> GL11.GL_GREATER;
            case 5 -> GL11.GL_NOTEQUAL;
            case 6 -> GL11.GL_GEQUAL;
            default -> GL11.GL_ALWAYS;
        };
    }

    @Override
    public void readEfbArgb(int[] efbColor, int width, int height) {
        if (closed) return;
        flushBatch();
        context.runSync(() -> {
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            framebuffer.readArgb(efbColor, width, height, true);
        });
        inFlightAsync = 0;
    }

    @Override
    public boolean copyEfbToXfbGpu(int dstPhys, int sx, int sy, int sw, int sh) {
        if (closed || dstPhys <= 0 || sw <= 0 || sh <= 0) return false;
        flushBatch();
        xfbHasContent = true;
        inFlightAsync++;
        context.submitAsync(() -> {
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glColorMask(true, true, true, true);
            framebuffer.resolveToColorTexture();
            xfbFramebuffer.ensureSize(640, 480, false);
            int scale = internalScale;
            int srcX0 = Math.max(0, sx * scale);
            int srcX1 = Math.min(framebuffer.width(), (sx + sw) * scale);
            int srcY1 = Math.min(framebuffer.height(), (FlipperGpu.EFB_HEIGHT - sy) * scale);
            int srcY0 = Math.max(0, (FlipperGpu.EFB_HEIGHT - sy - sh) * scale);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, framebuffer.fboHandle());
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, xfbFramebuffer.fboHandle());
            GL30.glBlitFramebuffer(srcX0, srcY0, srcX1, srcY1,
                    0, 0, 640, 480,
                    GL11.GL_COLOR_BUFFER_BIT, GL11.GL_LINEAR);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
        });
        return true;
    }

    @Override
    public boolean presentXfbArgb(int xfbPhys, int[] dstArgb, int dstW, int dstH) {
        if (closed || !xfbHasContent) return false;
        flushBatch();
        context.runSync(() -> {
            xfbFramebuffer.readArgbAsyncPbo(dstArgb, dstW, dstH, true);
            int total = Math.min(dstArgb.length, dstW * dstH);
            for (int i = 0; i < total; i++) {
                dstArgb[i] |= 0xFF00_0000;
            }
        });
        inFlightAsync = 0;
        return true;
    }

    @Override
    public boolean presentXfbYuy2Gpu(byte[] mem1, int xfbPhys, int[] dstArgb, int dstW, int dstH) {
        if (closed || mem1 == null || xfbPhys < 0 || xfbPhys + dstW * dstH * 2 > mem1.length) return false;
        flushBatch();
        context.runSync(() -> {
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            yuvConverter.renderYuy2ToFbo(mem1, xfbPhys, dstW, dstH, xfbFramebuffer);
            pipelineState.invalidate();
            xfbFramebuffer.readArgbAsyncPbo(dstArgb, dstW, dstH, true);
        });
        inFlightAsync = 0;
        return true;
    }

    private static float decodeFlipperFogFloat(int bpVal) {
        int mant = bpVal & 0x7FF;
        int exp = (bpVal >>> 11) & 0xFF;
        int sign = (bpVal >>> 19) & 1;
        if (exp == 0 && mant == 0) return 0.0f;
        int bits = (sign << 31) | (exp << 23) | (mant << 12);
        return Float.intBitsToFloat(bits);
    }

    @Override
    public int specializedShaderCount() {
        return Math.max(0, shaders.cachedProgramCount() - 1);
    }

    @Override
    public long textureCacheHits() {
        return textureCache.hits();
    }

    GlContext glContext() { return context; }

    @Override
    public Api api() { return Api.OPENGL; }

    @Override
    public String deviceName() { return context.renderer(); }

    @Override
    public String apiVersion() { return context.version(); }

    @Override
    public TimingSource timingSource() { return context; }

    @Override
    public CacheStats cacheStats() {
        int progs = shaders.cachedProgramCount();
        return new CacheStats(textureCache.size(), progs, progs,
                "glComp=" + shaders.compiledCount() + ", diskHits=" + shaders.diskCacheHits());
    }

    @Override
    public GpuError lastGpuError() { return context.lastGlError(); }

    @Override
    public String queueLockStateSummary() { return context.queueLockStateSummary(); }

    @Override
    public String backendInfo() {
        return "OpenGL 3.3+ Flipper TEV (" + context.renderer() + ", " + internalScale + "x"
                + (antiAliasing ? ", MSAA" : "")
                + ", shaders=" + shaders.compiledCount()
                + ", cacheHits=" + shaders.diskCacheHits()
                + ", tex=" + textureCache.size() + ")";
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            context.runSync(() -> {
                GL30.glDeleteVertexArrays(vao);
                vertexRing.close();
                yuvConverter.close();
                textureCache.close();
                framebuffer.close();
                xfbFramebuffer.close();
                shaders.close();
            });
            if (ownsContext) context.close();
        } catch (Throwable ignored) { }
    }
}
