package org.example.touemu.ui.gl;

import org.example.touemu.core.ShaderDiskCache;
import org.example.touemu.gamecube.FlipperGlBackend;
import org.example.touemu.gamecube.FlipperGpu;
import org.example.touemu.gamecube.FlipperShaderGen;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

/**
 * Hardware OpenGL 3.3 Core renderer for the Nintendo GameCube Flipper GPU:
 * <ul>
 *   <li>Immediate 16-stage TEV uber-shader for zero first-time compilation stutter;</li>
 *   <li>Asynchronous specialized TEV GLSL shader generation + binary disk cache ({@link ShaderDiskCache});</li>
 *   <li>LRU texture cache ({@link GlTextureCache}) for decoded Flipper tiled textures;</li>
 *   <li>Offscreen FBO ({@link GlFramebuffer}) supporting 1x/2x internal resolution and optional 4x MSAA.</li>
 * </ul>
 */
public final class GameCubeGlBackend implements FlipperGlBackend {
    private static final int FLOATS_PER_VERTEX = 9; // x, y, z, r, g, b, a, u, v
    private static final int MAX_TRIANGLES = 8192;
    private static final int ASYNC_SLOTS = 16;

    private static final class GcPacket {
        float[] verts = new float[2048];
        final int[] bpRegs = new int[256];
        final int[] tevReg = new int[4];
        final int[] konst = new int[4];
    }

    private final GlContext context;
    private final boolean ownsContext;
    private final GlShaderLibrary shaders;
    private final GlPipelineState pipelineState = new GlPipelineState();
    private final GlYuvConverter yuvConverter;
    private final GlFramebuffer framebuffer = new GlFramebuffer();
    private final GlFramebuffer xfbFramebuffer = new GlFramebuffer();
    private final GlTextureCache textureCache = new GlTextureCache(512);
    private volatile boolean xfbHasContent;

    private final int uberProgram;
    private final int vao;
    private final GlPersistentRingBuffer vertexRing;
    private final float[] vertexScratch = new float[MAX_TRIANGLES * 3 * FLOATS_PER_VERTEX];
    private final GcPacket[] asyncPackets = new GcPacket[ASYNC_SLOTS];
    private int asyncSlotCursor;
    private int inFlightAsync;
    private int vertexFloatPos;

    private final int[] colEnvScratch = new int[16];
    private final int[] alpEnvScratch = new int[16];
    private final int[] trefScratch = new int[16];
    private final int[] kselScratch = new int[8];
    private final float[] tevRegFloat = new float[16];
    private final float[] tevKonstFloat = new float[16];
    private int[] texDecodeScratch = new int[256 * 256];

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
            int uber = lib.getOrCompileSync("gc", "tev_uber_v4",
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
        String key = FlipperShaderGen.stateKey(stages, bp, texMask);
        int[] col = new int[stages];
        int[] alp = new int[stages];
        int[] tref = new int[stages];
        int[] ksel = new int[8];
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
        inFlightAsync = 0;
        context.runSync(() -> {
            textureCache.clear();
            xfbHasContent = false;
            xfbFramebuffer.resetPboPipeline();
            pipelineState.invalidate();
            clearEfbOnGlThread(0xFF000000, 0x00FF_FFFF);
        });
    }

    @Override
    public void setQuality(int internalScale, boolean textureFiltering, boolean antiAliasing) {
        this.internalScale = Math.max(1, Math.min(2, internalScale));
        this.textureFiltering = textureFiltering;
        this.antiAliasing = antiAliasing;
    }

    @Override
    public void clearEfb(int clearArgb, int clearZ) {
        if (closed) return;
        inFlightAsync++;
        context.submitAsync(() -> clearEfbOnGlThread(clearArgb, clearZ));
    }

    private void clearEfbOnGlThread(int clearArgb, int clearZ) {
        framebuffer.ensureSize(FlipperGpu.EFB_WIDTH * internalScale, FlipperGpu.EFB_HEIGHT * internalScale, antiAliasing);
        framebuffer.bindForDraw();
        float a = ((clearArgb >>> 24) & 0xFF) / 255.0f;
        float r = ((clearArgb >>> 16) & 0xFF) / 255.0f;
        float g = ((clearArgb >>> 8) & 0xFF) / 255.0f;
        float b = (clearArgb & 0xFF) / 255.0f;
        pipelineState.setDepth(false, GL11.GL_LEQUAL, true);
        GL11.glClearColor(r, g, b, a);
        GL11.glClearDepth((clearZ & 0x00FF_FFFF) / 16777215.0);
        GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);
    }

    @Override
    public void drawPrimitive(int primType, int n,
                              float[] vx, float[] vy, float[] vz, int[] vcol, float[] vu, float[] vv,
                              int[] bpRegs, int[] tevRegArgb, FlipperGpu gpu) {
        if (closed || n < 3) return;
        // Pack primitive into triangle list on caller thread before GL handoff
        vertexFloatPos = 0;
        int vertsWritten = 0;
        int maxVerts = MAX_TRIANGLES * 3;
        switch (primType) {
            case 0x80 -> { // GX_QUADS
                for (int i = 0; i + 3 < n && vertsWritten + 6 <= maxVerts; i += 4) {
                    putVert(vx, vy, vz, vcol, vu, vv, i);
                    putVert(vx, vy, vz, vcol, vu, vv, i + 1);
                    putVert(vx, vy, vz, vcol, vu, vv, i + 2);
                    putVert(vx, vy, vz, vcol, vu, vv, i);
                    putVert(vx, vy, vz, vcol, vu, vv, i + 2);
                    putVert(vx, vy, vz, vcol, vu, vv, i + 3);
                    vertsWritten += 6;
                }
            }
            case 0x90 -> { // GX_TRIANGLES
                for (int i = 0; i + 2 < n && vertsWritten + 3 <= maxVerts; i += 3) {
                    putVert(vx, vy, vz, vcol, vu, vv, i);
                    putVert(vx, vy, vz, vcol, vu, vv, i + 1);
                    putVert(vx, vy, vz, vcol, vu, vv, i + 2);
                    vertsWritten += 3;
                }
            }
            case 0x98 -> { // GX_TRIANGLE_STRIP
                for (int i = 0; i + 2 < n && vertsWritten + 3 <= maxVerts; i++) {
                    putVert(vx, vy, vz, vcol, vu, vv, i);
                    putVert(vx, vy, vz, vcol, vu, vv, i + 1);
                    putVert(vx, vy, vz, vcol, vu, vv, i + 2);
                    vertsWritten += 3;
                }
            }
            case 0xA0 -> { // GX_TRIANGLE_FAN
                for (int i = 1; i + 1 < n && vertsWritten + 3 <= maxVerts; i++) {
                    putVert(vx, vy, vz, vcol, vu, vv, 0);
                    putVert(vx, vy, vz, vcol, vu, vv, i);
                    putVert(vx, vy, vz, vcol, vu, vv, i + 1);
                    vertsWritten += 3;
                }
            }
            default -> { return; }
        }
        if (vertsWritten == 0) return;
        if (inFlightAsync >= ASYNC_SLOTS) {
            context.drainAsync();
            inFlightAsync = 0;
        }
        GcPacket pkt = asyncPackets[(asyncSlotCursor++) & (ASYNC_SLOTS - 1)];
        int floatCount = vertsWritten * FLOATS_PER_VERTEX;
        if (pkt.verts.length < floatCount) {
            pkt.verts = new float[floatCount];
        }
        System.arraycopy(vertexScratch, 0, pkt.verts, 0, floatCount);
        System.arraycopy(bpRegs, 0, pkt.bpRegs, 0, Math.min(bpRegs.length, pkt.bpRegs.length));
        System.arraycopy(tevRegArgb, 0, pkt.tevReg, 0, Math.min(tevRegArgb.length, pkt.tevReg.length));
        int[] kSrc = gpu.tevKonstArgb();
        System.arraycopy(kSrc, 0, pkt.konst, 0, Math.min(kSrc.length, pkt.konst.length));
        final int finalVerts = vertsWritten;
        inFlightAsync++;
        context.submitAsync(() -> drawPrimitiveOnGlThread(pkt.verts, finalVerts, pkt.bpRegs, pkt.tevReg, pkt.konst, gpu));
    }

    private void drawPrimitiveOnGlThread(float[] vertsData, int vertsWritten,
                                         int[] bpRegs, int[] tevRegArgb, int[] konstArgb, FlipperGpu gpu) {
        framebuffer.ensureSize(FlipperGpu.EFB_WIDTH * internalScale, FlipperGpu.EFB_HEIGHT * internalScale, antiAliasing);
        framebuffer.bindForDraw();

        // Depth & blend state via pipeline state cache (eliminates redundant GL driver calls)
        int zMode = bpRegs[0x40];
        boolean zEnable = (zMode & 1) != 0;
        if (zEnable) {
            pipelineState.setDepth(true, mapDepthFunc((zMode >>> 1) & 7), (zMode & 16) != 0);
        } else {
            pipelineState.setDepth(false, GL11.GL_LEQUAL, false);
        }
        int blendMode = bpRegs[0x41];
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

        // Bind active Flipper texture maps (TX0..TX3); BP 0x00 is GENMODE (bits 10..13 = numtevstages - 1)
        int numStages = Math.max(1, Math.min(16, ((bpRegs[0x00] >>> 10) & 0xF) + 1));
        for (int k = 0; k < 8; k++) {
            kselScratch[k] = bpRegs[0xF6 + k];
        }
        int texPresentMask = 0;
        for (int s = 0; s < numStages; s++) {
            colEnvScratch[s] = bpRegs[0xC0 + s * 2];
            alpEnvScratch[s] = bpRegs[0xC1 + s * 2];
            int tref = bpRegs[0x28 + (s >>> 1)];
            int trefHalf = (s & 1) == 0 ? (tref & 0xFFF) : ((tref >>> 12) & 0xFFF);
            trefScratch[s] = trefHalf;
            if ((trefHalf & 0x40) != 0) {
                int m = trefHalf & 3;
                if ((texPresentMask & (1 << m)) == 0 && bindFlipperTexture(m, bpRegs, gpu)) {
                    texPresentMask |= (1 << m);
                }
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
        for (int r = 0; r < 4; r++) {
            int argb = tevRegArgb[r];
            tevRegFloat[r * 4] = ((argb >>> 16) & 0xFF) / 255.0f;
            tevRegFloat[r * 4 + 1] = ((argb >>> 8) & 0xFF) / 255.0f;
            tevRegFloat[r * 4 + 2] = (argb & 0xFF) / 255.0f;
            tevRegFloat[r * 4 + 3] = ((argb >>> 24) & 0xFF) / 255.0f;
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
        for (int m = 0; m < 4; m++) {
            int loc = shaders.uniformLocation(prog, "uTex" + m);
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
        int byteOffset = vertexRing.writeFloats(vertsData, vertsWritten * FLOATS_PER_VERTEX, strideBytes);
        int firstVertex = byteOffset / strideBytes;
        pipelineState.bindVertexArray(vao);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, firstVertex, vertsWritten);
    }

    private boolean bindFlipperTexture(int map, int[] bpRegs, FlipperGpu gpu) {
        int img0 = bpRegs[0x88 + map];
        int img3 = bpRegs[0x94 + map];
        if (img3 == 0) return false;
        int w = (img0 & 0x3FF) + 1;
        int h = ((img0 >>> 10) & 0x3FF) + 1;
        if (w <= 0 || h <= 0 || w > 1024 || h > 1024) return false;
        long key = ((long) img3 << 32) | Integer.toUnsignedLong(img0);
        int hash = gpu.textureContentHash(map);
        int texId = textureCache.lookup(key, w, h, hash);
        if (texId != 0) {
            pipelineState.bindTexture2D(map, texId);
            textureCache.updateFilter(texId, textureFiltering);
            return true;
        }
        int needed = w * h;
        if (texDecodeScratch.length < needed) {
            texDecodeScratch = new int[needed];
        }
        if (gpu.decodeTextureToArgb(map, texDecodeScratch) == 0) return false;
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + map);
        int uploaded = textureCache.uploadArgb(key, w, h, hash, texDecodeScratch, textureFiltering, GL11.GL_REPEAT, GL11.GL_REPEAT);
        pipelineState.markTextureUnitDirty(map);
        pipelineState.bindTexture2D(map, uploaded);
        return true;
    }

    private void putVert(float[] vx, float[] vy, float[] vz, int[] vcol, float[] vu, float[] vv, int idx) {
        int c = vcol[idx];
        int p = vertexFloatPos;
        vertexScratch[p]     = vx[idx];
        vertexScratch[p + 1] = vy[idx];
        vertexScratch[p + 2] = vz[idx];
        vertexScratch[p + 3] = ((c >>> 16) & 0xFF) / 255.0f;
        vertexScratch[p + 4] = ((c >>> 8) & 0xFF) / 255.0f;
        vertexScratch[p + 5] = (c & 0xFF) / 255.0f;
        vertexScratch[p + 6] = ((c >>> 24) & 0xFF) / 255.0f;
        vertexScratch[p + 7] = vu[idx];
        vertexScratch[p + 8] = vv[idx];
        vertexFloatPos = p + FLOATS_PER_VERTEX;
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
        context.runSync(() -> framebuffer.readArgb(efbColor, width, height, true));
        inFlightAsync = 0;
    }

    @Override
    public boolean copyEfbToXfbGpu(int dstPhys, int sx, int sy, int sw, int sh) {
        if (closed || dstPhys <= 0 || sw <= 0 || sh <= 0) return false;
        xfbHasContent = true;
        inFlightAsync++;
        context.submitAsync(() -> {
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
        context.runSync(() -> xfbFramebuffer.readArgbAsyncPbo(dstArgb, dstW, dstH, true));
        inFlightAsync = 0;
        return true;
    }

    @Override
    public boolean presentXfbYuy2Gpu(byte[] mem1, int xfbPhys, int[] dstArgb, int dstW, int dstH) {
        if (closed || mem1 == null || xfbPhys < 0 || xfbPhys + dstW * dstH * 2 > mem1.length) return false;
        context.runSync(() -> {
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
