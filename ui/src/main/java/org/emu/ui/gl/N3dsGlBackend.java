// SPDX-License-Identifier: MIT
package org.emu.ui.gl;

import org.emu.core.GraphicsBackend;
import org.emu.n3ds.Pica200GlBackend;
import org.emu.n3ds.Pica200Gpu;
import org.emu.n3ds.PicaShaderGen;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * OpenGL 3.3 Core backend for Nintendo 3DS DMP PICA200 GPU.
 * Implements cached GPU framebuffers keyed by PICA color address, 6-stage TEV GLSL shaders
 * (immediate uber-shader + async specialized shaders cached on disk), Morton 8×8 texture cache,
 * GPU-to-GPU DisplayTransfer, and GLSL Stereoscopic 3D (Off / Anaglyph / Side-by-Side) composition.
 */
public final class N3dsGlBackend implements Pica200GlBackend, GraphicsBackend {
    private static final int MAX_VERTS = 4096;
    private static final int FLOATS_PER_VERTEX = 10; // x, y, z, w, r, g, b, a, u, v
    private static final int MAX_SURFACES = 16;
    private static final int ASYNC_SLOTS = 16;

    private static final class PicaPacket {
        float[] verts = new float[2048];
        final int[] regs = new int[0x300];
    }

    private static final class Surface {
        final int baseAddr;
        final GlFramebuffer fbo;
        int width;
        int height;
        int bpp = 4;

        Surface(int baseAddr, int w, int h, int scale, boolean msaa) {
            this.baseAddr = baseAddr;
            this.width = w;
            this.height = h;
            this.fbo = new GlFramebuffer(w, h, scale, msaa);
        }

        int byteSize() {
            return Math.max(1, width) * Math.max(1, height) * bpp;
        }
    }

    private final GlContext ctx;
    private final GlShaderLibrary shaders;
    private final GlPipelineState pipelineState = new GlPipelineState();
    private final GlTextureCache texCache = new GlTextureCache(512);
    private final Map<Integer, Surface> surfaces = new ConcurrentHashMap<>();
    private final GlFramebuffer presentTopFbo;
    private final GlFramebuffer presentBotFbo;

    private final int vao;
    private final GlPersistentRingBuffer vertexRing;
    private final int quadVao;
    private final int quadVbo;
    private final PicaPacket[] asyncPackets = new PicaPacket[ASYNC_SLOTS];
    private int asyncSlotCursor;
    private int inFlightAsync;
    private final int[] tevSrcUniform = new int[6 * 4];
    private final float[] tevConstUniform = new float[6 * 4];
    private final int[] topScratch = new int[400 * 240];
    private final int[] botScratch = new int[320 * 240];
    private int[] texScratch = new int[256 * 256];

    private final int uberProgram;
    private final int blitProgram;
    private final int stereoProgram;
    private final String vertexSrc;

    private volatile int internalScale = 1;
    private volatile boolean textureFiltering = false;
    private volatile boolean antiAliasing = false;
    private volatile boolean closed;

    public N3dsGlBackend(GlContext ctx) {
        this.ctx = ctx;
        this.vertexSrc = PicaShaderGen.vertexShader();
        GlShaderLibrary[] libBox = new GlShaderLibrary[1];
        GlFramebuffer[] fboBox = new GlFramebuffer[2];
        GlPersistentRingBuffer[] ringBox = new GlPersistentRingBuffer[1];
        int[] handles = new int[6]; // uber, blit, stereo, vao, quadVao, quadVbo
        ctx.runSync(() -> {
            GlShaderLibrary lib = new GlShaderLibrary(ctx, "3ds");
            int uber = lib.compileOrLoad("pica_uber_v2", vertexSrc, PicaShaderGen.uberFragmentShader());
            String blitVs = PicaShaderGen.blitVertexShader();
            int blit = lib.compileOrLoad("pica_blit_v2", blitVs, PicaShaderGen.blitFragmentShader());
            int stereo = lib.compileOrLoad("pica_stereo_v2", blitVs, PicaShaderGen.stereoFragmentShader());

            GlFramebuffer topFbo = new GlFramebuffer(400, 240, 1, false);
            GlFramebuffer botFbo = new GlFramebuffer(320, 240, 1, false);

            GlPersistentRingBuffer ring = new GlPersistentRingBuffer(GL15.GL_ARRAY_BUFFER,
                    MAX_VERTS * FLOATS_PER_VERTEX * Float.BYTES);
            int genVao = GL30.glGenVertexArrays();
            GL30.glBindVertexArray(genVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, ring.bufferId());
            int stride = FLOATS_PER_VERTEX * Float.BYTES;
            GL20.glEnableVertexAttribArray(0);
            GL20.glVertexAttribPointer(0, 4, GL11.GL_FLOAT, false, stride, 0);
            GL20.glEnableVertexAttribArray(1);
            GL20.glVertexAttribPointer(1, 4, GL11.GL_FLOAT, false, stride, 4L * Float.BYTES);
            GL20.glEnableVertexAttribArray(2);
            GL20.glVertexAttribPointer(2, 2, GL11.GL_FLOAT, false, stride, 8L * Float.BYTES);
            GL30.glBindVertexArray(0);

            float[] quad = {
                    -1f, -1f, 0f, 0f,
                     1f, -1f, 1f, 0f,
                    -1f,  1f, 0f, 1f,
                     1f,  1f, 1f, 1f
            };
            int genQuadVao = GL30.glGenVertexArrays();
            int genQuadVbo = GL15.glGenBuffers();
            GL30.glBindVertexArray(genQuadVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, genQuadVbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, quad, GL15.GL_STATIC_DRAW);
            GL20.glEnableVertexAttribArray(0);
            GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, 4 * Float.BYTES, 0);
            GL20.glEnableVertexAttribArray(1);
            GL20.glVertexAttribPointer(1, 2, GL11.GL_FLOAT, false, 4 * Float.BYTES, 2L * Float.BYTES);
            GL30.glBindVertexArray(0);

            libBox[0] = lib;
            fboBox[0] = topFbo;
            fboBox[1] = botFbo;
            ringBox[0] = ring;
            handles[0] = uber;
            handles[1] = blit;
            handles[2] = stereo;
            handles[3] = genVao;
            handles[4] = genQuadVao;
            handles[5] = genQuadVbo;
        });
        this.shaders = libBox[0];
        this.presentTopFbo = fboBox[0];
        this.presentBotFbo = fboBox[1];
        this.vertexRing = ringBox[0];
        this.uberProgram = handles[0];
        this.blitProgram = handles[1];
        this.stereoProgram = handles[2];
        this.vao = handles[3];
        this.quadVao = handles[4];
        this.quadVbo = handles[5];
        for (int i = 0; i < ASYNC_SLOTS; i++) asyncPackets[i] = new PicaPacket();
        precompileCommonShaders();
    }

    /** Pre-compiles predictable PICA200 TEV variants asynchronously on game open. */
    private void precompileCommonShaders() {
        int[] primaryOnly = new int[0x300];
        primaryOnly[0x0C0] = 0x0000_0000; // primary
        primaryOnly[0x0C2] = 0x0000_0000; // replace
        int[] texReplace = new int[0x300];
        texReplace[0x080] = 1;
        texReplace[0x0C0] = 0x0003_0003; // tex0
        texReplace[0x0C2] = 0x0000_0000; // replace
        int[] texModPrimary = new int[0x300];
        texModPrimary[0x080] = 1;
        texModPrimary[0x0C0] = 0x0003_0003; // src0=tex0, src1=primary
        texModPrimary[0x0C2] = 0x0001_0001; // modulate rgb & alpha

        shaders.precompilePredictableAsync("3ds", vertexSrc, java.util.List.of(
                new GlShaderLibrary.PredictableVariant(PicaShaderGen.stateKey(primaryOnly),
                        () -> PicaShaderGen.specializedFragmentShader(primaryOnly)),
                new GlShaderLibrary.PredictableVariant(PicaShaderGen.stateKey(texReplace),
                        () -> PicaShaderGen.specializedFragmentShader(texReplace)),
                new GlShaderLibrary.PredictableVariant(PicaShaderGen.stateKey(texModPrimary),
                        () -> PicaShaderGen.specializedFragmentShader(texModPrimary))
        ));
    }

    public static N3dsGlBackend tryCreate() {
        GlContext ctx = GlContext.tryCreate();
        if (ctx == null) return null;
        try {
            return new N3dsGlBackend(ctx);
        } catch (RuntimeException e) {
            ctx.close();
            return null;
        }
    }

    @Override
    public void reset() {
        if (closed) return;
        inFlightAsync = 0;
        ctx.runSync(() -> {
            for (Surface s : surfaces.values()) {
                s.fbo.close();
            }
            surfaces.clear();
            texCache.clear();
            pipelineState.invalidate();
        });
    }

    @Override
    public void setQuality(int internalScale, boolean textureFiltering, boolean antiAliasing) {
        if (closed) return;
        this.internalScale = Math.max(1, Math.min(2, internalScale));
        this.textureFiltering = textureFiltering;
        this.antiAliasing = antiAliasing;
        ctx.runSync(() -> {
            for (Surface s : surfaces.values()) {
                s.fbo.resize(s.width, s.height, this.internalScale, this.antiAliasing);
            }
        });
    }

    @Override
    public boolean hasSurface(int colorAddr) {
        if (closed || colorAddr == 0) return false;
        if (findContainingSurface(colorAddr) != null) return true;
        if (inFlightAsync > 0) {
            ctx.drainAsync();
            inFlightAsync = 0;
            return findContainingSurface(colorAddr) != null;
        }
        return false;
    }

    private Surface findContainingSurface(int addr) {
        Surface exact = surfaces.get(addr);
        if (exact != null) return exact;
        long target = Integer.toUnsignedLong(addr);
        for (Surface s : surfaces.values()) {
            long base = Integer.toUnsignedLong(s.baseAddr);
            if (target >= base && target < base + s.byteSize()) {
                return s;
            }
        }
        return null;
    }

    @Override
    public void clearSurface(int colorAddr, int width, int height, int clearArgb, boolean clearDepth) {
        if (closed || colorAddr == 0) return;
        inFlightAsync++;
        ctx.submitAsync(() -> {
            Surface s = getOrCreateSurface(colorAddr, Math.max(1, width), Math.max(1, height));
            s.fbo.bindForDraw();
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glColorMask(true, true, true, true);
            float a = ((clearArgb >>> 24) & 0xFF) / 255.0f;
            float r = ((clearArgb >>> 16) & 0xFF) / 255.0f;
            float g = ((clearArgb >>> 8) & 0xFF) / 255.0f;
            float b = (clearArgb & 0xFF) / 255.0f;
            GL11.glClearColor(r, g, b, a);
            GL11.glClearDepth(1.0);
            pipelineState.setDepth(false, GL11.GL_LEQUAL, true);
            GL11.glClear(clearDepth ? (GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT) : GL11.GL_COLOR_BUFFER_BIT);
        });
    }

    @Override
    public void invalidateSurface(int colorAddr) {
        if (closed || colorAddr == 0 || !surfaces.containsKey(colorAddr)) return;
        ctx.runSync(() -> {
            Surface removed = surfaces.remove(colorAddr);
            if (removed != null) {
                removed.fbo.close();
            }
        });
    }

    @Override
    public void drawPrimitives(int colorAddr, int fbW, int fbH, int primMode, int vertexCount,
                               float[] vx, float[] vy, float[] vz, float[] vw,
                               float[] vr, float[] vg, float[] vb, float[] va,
                               float[] vu, float[] vv,
                               int[] picaRegs, Pica200Gpu gpu) {
        if (closed || vertexCount < 3 || colorAddr == 0) return;
        int n = Math.min(MAX_VERTS, vertexCount);
        if (inFlightAsync >= ASYNC_SLOTS) {
            ctx.drainAsync();
            inFlightAsync = 0;
        }
        PicaPacket pkt = asyncPackets[(asyncSlotCursor++) & (ASYNC_SLOTS - 1)];
        int floatCount = n * FLOATS_PER_VERTEX;
        if (pkt.verts.length < floatCount) {
            pkt.verts = new float[floatCount];
        }
        float[] dst = pkt.verts;
        for (int i = 0; i < n; i++) {
            int p = i * FLOATS_PER_VERTEX;
            dst[p]     = vx[i]; dst[p + 1] = vy[i]; dst[p + 2] = vz[i]; dst[p + 3] = vw[i];
            dst[p + 4] = vr[i]; dst[p + 5] = vg[i]; dst[p + 6] = vb[i]; dst[p + 7] = va[i];
            dst[p + 8] = vu[i]; dst[p + 9] = vv[i];
        }
        System.arraycopy(picaRegs, 0, pkt.regs, 0, Math.min(picaRegs.length, pkt.regs.length));
        inFlightAsync++;
        ctx.submitAsync(() -> drawPrimitivesOnGlThread(dst, colorAddr, fbW, fbH, primMode, n, pkt.regs, gpu));
    }

    private void drawPrimitivesOnGlThread(float[] vertsData, int colorAddr, int fbW, int fbH, int primMode, int n,
                                          int[] picaRegs, Pica200Gpu gpu) {
        Surface s = getOrCreateSurface(colorAddr, fbW, fbH);
        s.fbo.bindForDraw();

        // Depth & blend state via pipeline cache
        int depthReg = picaRegs[0x107];
        boolean depthTest = (depthReg & 1) != 0;
        boolean depthWrite = (depthReg & (1 << 12)) != 0;
        int depthFunc = (depthReg >>> 4) & 7;
        pipelineState.setDepth(depthTest, depthTest ? mapDepthFunc(depthFunc) : GL11.GL_LEQUAL, depthTest && depthWrite);
        // PICA200 0x0100 = GPUREG_COLOR_OPERATION (bit 8 = blend vs logic op), 0x0101 = GPUREG_BLEND_FUNC
        boolean alphaBlend = (picaRegs[0x100] & 0x100) != 0;
        if (alphaBlend) {
            int bf = picaRegs[0x101];
            int eqRgb = bf == 0 ? GL14.GL_FUNC_ADD : mapBlendEq(bf & 7);
            int eqA = bf == 0 ? GL14.GL_FUNC_ADD : mapBlendEq((bf >>> 8) & 7);
            int srcRgb = bf == 0 ? GL11.GL_SRC_ALPHA : mapBlendFactor((bf >>> 16) & 15);
            int dstRgb = bf == 0 ? GL11.GL_ONE_MINUS_SRC_ALPHA : mapBlendFactor((bf >>> 20) & 15);
            int srcA = bf == 0 ? GL11.GL_ONE : mapBlendFactor((bf >>> 24) & 15);
            int dstA = bf == 0 ? GL11.GL_ONE_MINUS_SRC_ALPHA : mapBlendFactor((bf >>> 28) & 15);
            pipelineState.setBlend(true, srcRgb, dstRgb, eqRgb);
            GL14.glBlendFuncSeparate(srcRgb, dstRgb, srcA, dstA);
            GL20.glBlendEquationSeparate(eqRgb, eqA);
        } else {
            pipelineState.setBlend(false, GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL14.GL_FUNC_ADD);
        }
        pipelineState.setCullFace(false);

        // Texture unit 0 (Morton 8×8 / ETC1 cached with PICA200 wrap modes from 0x083)
        boolean tex0On = (picaRegs[0x080] & 1) != 0 && picaRegs[0x085] != 0;
        if (tex0On) {
            int texAddr = Pica200Gpu.picaPhysToVirtual(picaRegs[0x085] << 3);
            int texW = Math.max(1, (picaRegs[0x082] >>> 16) & 0x7FF);
            int texH = Math.max(1, picaRegs[0x082] & 0x7FF);
            int texFmt = picaRegs[0x08E] & 0xF;
            int texParam = picaRegs[0x083];
            int wrapT = mapPicaWrap((texParam >>> 8) & 7);
            int wrapS = mapPicaWrap((texParam >>> 12) & 7);
            boolean texLinear = textureFiltering || ((texParam & 0x06) != 0);
            long key = (((long) texAddr) << 24) ^ (((long) texW) << 12) ^ texH ^ ((long) texFmt << 56);
            long contentHash = gpu.textureContentHash(texAddr, texW, texH, texFmt);
            long missesBefore = texCache.misses();
            int texId = texCache.getOrUpload(key, texW, texH, contentHash, texLinear, wrapS, wrapT, () -> {
                int needed = texW * texH;
                if (texScratch.length < needed) texScratch = new int[needed];
                gpu.decodeTextureMortonToArgb(texAddr, texW, texH, texFmt, texScratch);
                return texScratch;
            });
            if (texCache.misses() != missesBefore) {
                pipelineState.markTextureUnitDirty(0);
            }
            pipelineState.bindTexture2D(0, texId);
        }

        // Shader selection: zero-allocation fast-path on cache hit, immediate uber-shader on miss
        String stateKey = PicaShaderGen.stateKey(picaRegs);
        int prog = shaders.lookupCached(stateKey);
        if (prog == 0) {
            int[] regsCopy = picaRegs.clone();
            prog = shaders.getSpecializedOrUber(stateKey, uberProgram, vertexSrc,
                    () -> PicaShaderGen.specializedFragmentShader(regsCopy));
        }
        boolean isUber = (prog == uberProgram);
        pipelineState.useProgram(prog);
        int locFb = shaders.uniformLocation(prog, "uFbSize");
        if (locFb >= 0) GL20.glUniform2f(locFb, fbW, fbH);
        int locTex = shaders.uniformLocation(prog, "uTex0");
        if (locTex >= 0) GL20.glUniform1i(locTex, 0);

        for (int i = 0; i < 6; i++) {
            int base = i < 4 ? (0x0C0 + i * 8) : (0x0F0 + (i - 4) * 8);
            int constReg = picaRegs[base + 3];
            tevConstUniform[i * 4]     = (constReg & 0xFF) / 255.0f;
            tevConstUniform[i * 4 + 1] = ((constReg >>> 8) & 0xFF) / 255.0f;
            tevConstUniform[i * 4 + 2] = ((constReg >>> 16) & 0xFF) / 255.0f;
            tevConstUniform[i * 4 + 3] = ((constReg >>> 24) & 0xFF) / 255.0f;
            if (isUber) {
                tevSrcUniform[i * 4] = picaRegs[base];
                tevSrcUniform[i * 4 + 1] = picaRegs[base + 2];
                tevSrcUniform[i * 4 + 2] = picaRegs[base + 1];
                tevSrcUniform[i * 4 + 3] = picaRegs[base + 4];
            }
        }
        int locConst = shaders.uniformLocation(prog, "uTevConst");
        if (locConst >= 0) GL20.glUniform4fv(locConst, tevConstUniform);
        int locAlphaTest = shaders.uniformLocation(prog, "uAlphaTest");
        if (locAlphaTest >= 0) GL20.glUniform1i(locAlphaTest, picaRegs[0x104]);
        if (isUber) {
            int locTexOn = shaders.uniformLocation(prog, "uTex0Enabled");
            if (locTexOn >= 0) GL20.glUniform1i(locTexOn, tex0On ? 1 : 0);
            int locSrc = shaders.uniformLocation(prog, "uTevSrc");
            if (locSrc >= 0) GL20.glUniform4iv(locSrc, tevSrcUniform);
        }

        int strideBytes = FLOATS_PER_VERTEX * Float.BYTES;
        int byteOffset = vertexRing.writeFloats(vertsData, n * FLOATS_PER_VERTEX, strideBytes);
        int firstVertex = byteOffset / strideBytes;
        pipelineState.bindVertexArray(vao);
        int glMode = switch (primMode) {
            case 1 -> GL11.GL_TRIANGLE_STRIP;
            case 2 -> GL11.GL_TRIANGLE_FAN;
            default -> GL11.GL_TRIANGLES;
        };
        GL11.glDrawArrays(glMode, firstVertex, n);
    }

    @Override
    public boolean displayTransfer(int inAddr, int outAddr, int inW, int inH, int outW, int outH, boolean flipY) {
        if (closed) return false;
        if (findContainingSurface(inAddr) == null) {
            if (inFlightAsync == 0) return false;
            ctx.drainAsync();
            inFlightAsync = 0;
            if (findContainingSurface(inAddr) == null) return false;
        }
        inFlightAsync = 0;
        return ctx.callSyncBoolean(() -> {
            Surface src = findContainingSurface(inAddr);
            if (src == null) return false;
            int srcTex = src.fbo.resolveToColorTexture();
            int dstW = Math.max(1, outW);
            int dstH = Math.max(1, outH);
            Surface dst = getOrCreateSurface(outAddr, dstW, dstH);
            dst.fbo.bindForDraw();
            pipelineState.setDepth(false, GL11.GL_LEQUAL, false);
            pipelineState.setBlend(false, GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL14.GL_FUNC_ADD);
            pipelineState.setCullFace(false);

            int byteOffset = Math.max(0, inAddr - src.baseAddr);
            int rowStride = Math.max(1, src.width) * src.bpp;
            int rowOffset = byteOffset / rowStride;
            int copyW = Math.min(inW, dstW);
            int copyH = Math.min(inH, dstH);
            float u0 = 0.0f;
            float uScale = Math.min(1.0f, (float) copyW / Math.max(1, src.width));
            float vScale = Math.min(1.0f, (float) copyH / Math.max(1, src.height));
            // PICA200 FBO stores y=0 at bottom (memory row src.height-1); memory rowOffset..rowOffset+copyH maps to bottom-up v0..v0+vScale
            float v0 = Math.max(0.0f, Math.min(1.0f - vScale,
                    (float) (src.height - rowOffset - copyH) / Math.max(1, src.height)));

            pipelineState.useProgram(blitProgram);
            pipelineState.bindTexture2D(0, srcTex);
            int locTex = shaders.uniformLocation(blitProgram, "uTex");
            if (locTex >= 0) GL20.glUniform1i(locTex, 0);
            int locFlip = shaders.uniformLocation(blitProgram, "uFlipY");
            if (locFlip >= 0) GL20.glUniform1i(locFlip, flipY ? 1 : 0);
            int locRect = shaders.uniformLocation(blitProgram, "uUvRect");
            if (locRect >= 0) GL20.glUniform4f(locRect, u0, v0, uScale, vScale);

            pipelineState.bindVertexArray(quadVao);
            GL11.glDrawArrays(GL11.GL_TRIANGLE_STRIP, 0, 4);
            return true;
        });
    }

    @Override
    public int presentScreens(int[] outArgb, int outWidth,
                              int topLeftAddr, int topRightAddr, int botAddr, int stereoModeOrdinal) {
        if (closed) return 0;
        if (inFlightAsync > 0) {
            ctx.drainAsync();
            inFlightAsync = 0;
        }
        if (!surfaces.containsKey(topLeftAddr) && !surfaces.containsKey(botAddr)) return 0;
        int[] maskOut = new int[1];
        ctx.runSync(() -> {
            int mask = 0;
            Surface topL = surfaces.get(topLeftAddr);
            Surface topR = topRightAddr != 0 ? surfaces.get(topRightAddr) : null;
            Surface bot = surfaces.get(botAddr);
            if (topL == null && bot == null) return;

            pipelineState.setDepth(false, GL11.GL_LEQUAL, false);
            pipelineState.setBlend(false, GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL14.GL_FUNC_ADD);
            pipelineState.setCullFace(false);

            if (topL != null) {
                int texL = topL.fbo.resolveToColorTexture();
                int texR = topR != null ? topR.fbo.resolveToColorTexture() : 0;
                presentTopFbo.bindForDraw();
                pipelineState.useProgram(stereoProgram);
                pipelineState.bindTexture2D(0, texL);
                int locL = shaders.uniformLocation(stereoProgram, "uLeftTex");
                if (locL >= 0) GL20.glUniform1i(locL, 0);
                if (texR != 0) {
                    pipelineState.bindTexture2D(1, texR);
                }
                int locR = shaders.uniformLocation(stereoProgram, "uRightTex");
                if (locR >= 0) GL20.glUniform1i(locR, 1);
                int locMode = shaders.uniformLocation(stereoProgram, "uStereoMode");
                if (locMode >= 0) GL20.glUniform1i(locMode, stereoModeOrdinal);
                int locHasR = shaders.uniformLocation(stereoProgram, "uHasRight");
                if (locHasR >= 0) GL20.glUniform1i(locHasR, texR != 0 ? 1 : 0);
                boolean rotate = topL.width == 240 && topL.height >= 400;
                int locRot = shaders.uniformLocation(stereoProgram, "uRotate");
                if (locRot >= 0) GL20.glUniform1i(locRot, rotate ? 1 : 0);

                pipelineState.bindVertexArray(quadVao);
                GL11.glDrawArrays(GL11.GL_TRIANGLE_STRIP, 0, 4);

                presentTopFbo.readPixelsTopDownArgbAsync(topScratch);
                for (int y = 0; y < 240; y++) {
                    System.arraycopy(topScratch, y * 400, outArgb, y * outWidth, 400);
                }
                mask |= 1;
            }

            if (bot != null) {
                int texB = bot.fbo.resolveToColorTexture();
                presentBotFbo.bindForDraw();
                pipelineState.useProgram(stereoProgram);
                pipelineState.bindTexture2D(0, texB);
                int locL = shaders.uniformLocation(stereoProgram, "uLeftTex");
                if (locL >= 0) GL20.glUniform1i(locL, 0);
                int locMode = shaders.uniformLocation(stereoProgram, "uStereoMode");
                if (locMode >= 0) GL20.glUniform1i(locMode, 0);
                int locHasR = shaders.uniformLocation(stereoProgram, "uHasRight");
                if (locHasR >= 0) GL20.glUniform1i(locHasR, 0);
                boolean rotate = bot.width == 240 && bot.height >= 320;
                int locRot = shaders.uniformLocation(stereoProgram, "uRotate");
                if (locRot >= 0) GL20.glUniform1i(locRot, rotate ? 1 : 0);

                pipelineState.bindVertexArray(quadVao);
                GL11.glDrawArrays(GL11.GL_TRIANGLE_STRIP, 0, 4);

                presentBotFbo.readPixelsTopDownArgbAsync(botScratch);
                for (int y = 0; y < 240; y++) {
                    System.arraycopy(botScratch, y * 320, outArgb, (240 + y) * outWidth + 40, 320);
                }
                mask |= 2;
            }
            maskOut[0] = mask;
        });
        return maskOut[0];
    }

    @Override
    public boolean readSurfaceArgb(int colorAddr, int[] dstArgb, int width, int height) {
        if (closed || !surfaces.containsKey(colorAddr)) return false;
        return ctx.callSyncBoolean(() -> {
            Surface s = surfaces.get(colorAddr);
            if (s == null || s.width != width || s.height != height) return false;
            s.fbo.readPixelsTopDownArgb(dstArgb);
            return true;
        });
    }

    GlContext glContext() { return ctx; }

    @Override
    public String backendInfo() {
        return "OpenGL 3.3+ PICA200 (" + ctx.renderer() + ", " + internalScale + "x"
                + (antiAliasing ? ", MSAA" : "")
                + ", shaders=" + shaders.compiledCount()
                + ", cacheHits=" + shaders.diskCacheHits()
                + ", tex=" + texCache.size() + ")";
    }

    private Surface getOrCreateSurface(int addr, int w, int h) {
        Surface s = surfaces.get(addr);
        if (s != null) {
            if (s.width != w || s.height != h) {
                s.width = w;
                s.height = h;
                s.fbo.resize(w, h, internalScale, antiAliasing);
            }
            return s;
        }
        if (surfaces.size() >= MAX_SURFACES) {
            Integer oldest = surfaces.keySet().iterator().next();
            Surface evicted = surfaces.remove(oldest);
            if (evicted != null) evicted.fbo.close();
        }
        s = new Surface(addr, w, h, internalScale, antiAliasing);
        surfaces.put(addr, s);
        return s;
    }

    private static int mapPicaWrap(int mode) {
        return switch (mode & 3) {
            case 0 -> GL12.GL_CLAMP_TO_EDGE;
            case 1 -> GL12.GL_CLAMP_TO_EDGE;
            case 2 -> GL11.GL_REPEAT;
            default -> GL14.GL_MIRRORED_REPEAT;
        };
    }

    private static int mapBlendEq(int eq) {
        return switch (eq) {
            case 1 -> GL14.GL_FUNC_SUBTRACT;
            case 2 -> GL14.GL_FUNC_REVERSE_SUBTRACT;
            case 3 -> GL14.GL_MIN;
            case 4 -> GL14.GL_MAX;
            default -> GL14.GL_FUNC_ADD;
        };
    }

    private static int mapBlendFactor(int f) {
        return switch (f) {
            case 0 -> GL11.GL_ZERO;
            case 1 -> GL11.GL_ONE;
            case 2 -> GL11.GL_SRC_COLOR;
            case 3 -> GL11.GL_ONE_MINUS_SRC_COLOR;
            case 4 -> GL11.GL_DST_COLOR;
            case 5 -> GL11.GL_ONE_MINUS_DST_COLOR;
            case 6 -> GL11.GL_SRC_ALPHA;
            case 7 -> GL11.GL_ONE_MINUS_SRC_ALPHA;
            case 8 -> GL11.GL_DST_ALPHA;
            case 9 -> GL11.GL_ONE_MINUS_DST_ALPHA;
            case 14 -> GL11.GL_SRC_ALPHA_SATURATE;
            default -> GL11.GL_ONE;
        };
    }

    private static int mapDepthFunc(int func) {
        return switch (func) {
            case 0 -> GL11.GL_NEVER;
            case 1 -> GL11.GL_ALWAYS;
            case 2 -> GL11.GL_EQUAL;
            case 3 -> GL11.GL_NOTEQUAL;
            case 4 -> GL11.GL_LESS;
            case 5 -> GL11.GL_LEQUAL;
            case 6 -> GL11.GL_GREATER;
            case 7 -> GL11.GL_GEQUAL;
            default -> GL11.GL_LEQUAL;
        };
    }

    @Override
    public Api api() { return Api.OPENGL; }

    @Override
    public String deviceName() { return ctx.renderer(); }

    @Override
    public String apiVersion() { return ctx.version(); }

    @Override
    public TimingSource timingSource() { return ctx; }

    @Override
    public CacheStats cacheStats() {
        int progs = shaders.cachedProgramCount();
        return new CacheStats(texCache.size(), progs, progs,
                "glComp=" + shaders.compiledCount() + ", diskHits=" + shaders.diskCacheHits()
                        + ", surf=" + surfaces.size());
    }

    @Override
    public GpuError lastGpuError() { return ctx.lastGlError(); }

    @Override
    public String queueLockStateSummary() { return ctx.queueLockStateSummary(); }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            ctx.runSync(() -> {
                for (Surface s : surfaces.values()) s.fbo.close();
                surfaces.clear();
                presentTopFbo.close();
                presentBotFbo.close();
                texCache.clear();
                shaders.close();
                vertexRing.close();
                GL30.glDeleteVertexArrays(vao);
                GL15.glDeleteBuffers(quadVbo);
                GL30.glDeleteVertexArrays(quadVao);
            });
            ctx.close();
        } catch (Throwable ignored) { }
    }
}
