// SPDX-License-Identifier: MIT
package org.emu.ui.gl;

import org.emu.core.GraphicsBackend;
import org.emu.nds.DsGlBackend;
import org.emu.nds.DsShaderGen;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

/**
 * OpenGL 3.3 Core backend for Nintendo DS 3D Geometry/Rasterizer engine.
 * Supports 1x/2x internal resolution, 4x MSAA, texture filtering, all 7 DS texture formats
 * via {@link GlTextureCache}, alpha test/blending, depth test/equal, and depth fog.
 */
public final class NdsGlBackend implements DsGlBackend, GraphicsBackend {
    private static final int WIDTH = 256;
    private static final int HEIGHT = 192;
    private static final int FLOATS_PER_VERTEX = 10; // x, y, z, wNorm, r, g, b, polyAlpha, u, v
    private static final int MAX_BATCH_TRIS = 1024;
    private static final int MAX_BATCH_VERTS = MAX_BATCH_TRIS * 3;
    private static final int ASYNC_SLOTS = 64;
    /** 16-bit fixed-point reciprocal table (255 / alpha) for division-free un-premultiplication. */
    private static final int[] UNPREMUL_INV = buildUnpremulTable();

    private static int[] buildUnpremulTable() {
        int[] t = new int[256];
        for (int a = 1; a < 256; a++) {
            t[a] = ((255 << 16) + (a >>> 1)) / a;
        }
        return t;
    }

    private final GlContext ctx;
    private final GlShaderLibrary shaders;
    private final GlPipelineState pipelineState = new GlPipelineState();
    private final GlTextureCache texCache = new GlTextureCache(512);
    private final GlFramebuffer fbo;
    private final int program;
    private final int vao;
    private final GlPersistentRingBuffer vertexRing;
    private final int locTex0;
    private final int locTextured;
    private final int locPolyMode;
    private final int locAlphaTest;
    private final int locAlphaRef;
    private final int locFogEnabled;
    private final int locFogColor;
    private final int locFogStart;
    private final int locFogScale;

    private final float[] batchData = new float[MAX_BATCH_VERTS * FLOATS_PER_VERTEX];
    private final float[][] asyncVertPool = new float[ASYNC_SLOTS][];
    private int asyncSlotCursor;
    private int inFlightAsync;
    private long lastFrameDrawBatches;
    private long currentFrameDrawBatches;
    private int[] texScratch = new int[256 * 256];

    // Caller-side triangle batch state (flushed to TouEmu-GL thread on GL-visible state change or finishFrame)
    private int batchVerts;
    private int bAttrKey;
    private int bAttributes;
    private int bTexParam;
    private int bPalParam;
    private int bDisp3dcnt;
    private int bAlphaRef;
    private int bFogColor;
    private int bFogOffset;
    private int bFogShift;
    private long bTexHash;
    private TextureDecoder bDecoder;

    private volatile int internalScale = 1;
    private volatile boolean textureFiltering = false;
    private volatile boolean antiAliasing = false;
    private volatile boolean closed;

    public NdsGlBackend(GlContext ctx) {
        this.ctx = ctx;
        GlShaderLibrary[] libBox = new GlShaderLibrary[1];
        GlFramebuffer[] fboBox = new GlFramebuffer[1];
        GlPersistentRingBuffer[] ringBox = new GlPersistentRingBuffer[1];
        int[] handles = new int[11]; // program, vao, 9 uniform locations
        ctx.runSync(() -> {
            GlShaderLibrary lib = new GlShaderLibrary(ctx, "nds");
            int prog = lib.compileOrLoad("ds3d_main_v4", DsShaderGen.vertexShader(), DsShaderGen.fragmentShader());
            if (prog == 0) {
                lib.close();
                throw new IllegalStateException("Falha ao compilar shader 3D do Nintendo DS.");
            }
            GlFramebuffer createdFbo = new GlFramebuffer(WIDTH, HEIGHT, internalScale, antiAliasing);

            GlPersistentRingBuffer ring = new GlPersistentRingBuffer(GL15.GL_ARRAY_BUFFER, 2 * 1024 * 1024);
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

            libBox[0] = lib;
            fboBox[0] = createdFbo;
            ringBox[0] = ring;
            handles[0] = prog;
            handles[1] = genVao;
            handles[2] = lib.uniformLocation(prog, "uTex0");
            handles[3] = lib.uniformLocation(prog, "uTextured");
            handles[4] = lib.uniformLocation(prog, "uPolyMode");
            handles[5] = lib.uniformLocation(prog, "uAlphaTest");
            handles[6] = lib.uniformLocation(prog, "uAlphaRef");
            handles[7] = lib.uniformLocation(prog, "uFogEnabled");
            handles[8] = lib.uniformLocation(prog, "uFogColor");
            handles[9] = lib.uniformLocation(prog, "uFogStart");
            handles[10] = lib.uniformLocation(prog, "uFogScale");
        });
        this.shaders = libBox[0];
        this.fbo = fboBox[0];
        this.vertexRing = ringBox[0];
        this.program = handles[0];
        this.vao = handles[1];
        this.locTex0 = handles[2];
        this.locTextured = handles[3];
        this.locPolyMode = handles[4];
        this.locAlphaTest = handles[5];
        this.locAlphaRef = handles[6];
        this.locFogEnabled = handles[7];
        this.locFogColor = handles[8];
        this.locFogStart = handles[9];
        this.locFogScale = handles[10];
    }

    public static NdsGlBackend tryCreate() {
        GlContext ctx = GlContext.tryCreate();
        if (ctx == null) return null;
        try {
            return new NdsGlBackend(ctx);
        } catch (RuntimeException e) {
            ctx.close();
            return null;
        }
    }

    @Override
    public void reset() {
        if (closed) return;
        batchVerts = 0;
        bDecoder = null;
        inFlightAsync = 0;
        ctx.runSync(() -> {
            texCache.clear();
            pipelineState.invalidate();
            clearOnGlThread(0, 1.0f);
        });
    }

    @Override
    public void setQuality(int internalScale, boolean textureFiltering, boolean antiAliasing) {
        if (closed) return;
        this.internalScale = Math.max(1, Math.min(2, internalScale));
        this.textureFiltering = textureFiltering;
        this.antiAliasing = antiAliasing;
        ctx.runSync(() -> {
            fbo.resize(WIDTH, HEIGHT, this.internalScale, this.antiAliasing);
            pipelineState.invalidate();
        });
    }

    @Override
    public void clear(int clearArgb, float clearDepthNdc) {
        if (closed) return;
        batchVerts = 0;
        bDecoder = null;
        inFlightAsync++;
        currentFrameDrawBatches = 0;
        ctx.submitAsync(() -> clearOnGlThread(clearArgb, clearDepthNdc));
    }

    private void clearOnGlThread(int clearArgb, float clearDepthNdc) {
        fbo.bindForDraw();
        if (clearArgb == 0) {
            GL11.glClearColor(0f, 0f, 0f, 0f);
        } else {
            float ca = ((clearArgb >>> 24) & 0xFF) / 255.0f;
            GL11.glClearColor(
                    (((clearArgb >>> 16) & 0xFF) / 255.0f) * ca,
                    (((clearArgb >>> 8) & 0xFF) / 255.0f) * ca,
                    ((clearArgb & 0xFF) / 255.0f) * ca,
                    ca);
        }
        double depth01 = Math.max(0.0, Math.min(1.0, (clearDepthNdc + 1.0) * 0.5));
        GL11.glClearDepth(depth01);
        pipelineState.setDepth(false, GL11.GL_LEQUAL, true);
        GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);
    }

    /**
     * Masks POLYGON_ATTR to only the bits affecting GL pipeline state (polyMode, translucent flag,
     * translucent depth write, depthEqual, fog), allowing particles/geometry with varying
     * polyAlpha, polygonId, lightMask or cull flags to collapse into one batched draw call.
     */
    private static int glAttrKey(int attributes) {
        int polyAlpha = (attributes >>> 16) & 31;
        int translucentBit = (polyAlpha > 0 && polyAlpha < 31) ? 0x10000 : 0;
        return (attributes & 0xC830) | translucentBit;
    }

    @Override
    public void drawTriangle(float ax, float ay, float az, float aw, float as, float at, int aColor,
                             float bx, float by, float bz, float bw, float bs, float bt, int bColor,
                             float cx, float cy, float cz, float cw, float cs, float ct, int cColor,
                             int attributes, int texParam, int palParam, int disp3dcnt,
                             int alphaRef, int fogColor, int fogOffset, int fogShift,
                             long texContentHash, TextureDecoder decoder) {
        if (closed) return;
        int attrKey = glAttrKey(attributes);
        int format = (texParam >>> 26) & 7;
        int d3dKey = disp3dcnt & 0x008C; // alphaTest(4) | alphaBlend(8) | fogEnable(0x80)
        boolean fogActive = (disp3dcnt & 0x80) != 0 && (attributes & 0x8000) != 0;
        if (batchVerts > 0 && (batchVerts + 3 > MAX_BATCH_VERTS
                || attrKey != bAttrKey
                || (format != 0 && (texParam != bTexParam || palParam != bPalParam || texContentHash != bTexHash))
                || ((format == 0) != (((bTexParam >>> 26) & 7) == 0))
                || d3dKey != (bDisp3dcnt & 0x008C)
                || ((disp3dcnt & 4) != 0 && alphaRef != bAlphaRef)
                || (fogActive && (fogColor != bFogColor || fogOffset != bFogOffset || fogShift != bFogShift)))) {
            flushBatch();
        }
        if (batchVerts == 0) {
            bAttrKey = attrKey;
            bAttributes = attributes;
            bTexParam = texParam;
            bPalParam = palParam;
            bDisp3dcnt = disp3dcnt;
            bAlphaRef = alphaRef;
            bFogColor = fogColor;
            bFogOffset = fogOffset;
            bFogShift = fogShift;
            bTexHash = texContentHash;
            bDecoder = decoder;
        }
        float invTexW = 1.0f;
        float invTexH = 1.0f;
        if (format != 0) {
            invTexW = 1.0f / (8 << ((texParam >>> 20) & 7));
            invTexH = 1.0f / (8 << ((texParam >>> 23) & 7));
        }
        int polyAlphaRaw = (attributes >>> 16) & 31;
        float polyAlpha = (polyAlphaRaw == 0 ? 31 : polyAlphaRaw) / 31.0f;
        float wA = Math.max(aw * (1.0f / 4096.0f), 1e-5f);
        float wB = Math.max(bw * (1.0f / 4096.0f), 1e-5f);
        float wC = Math.max(cw * (1.0f / 4096.0f), 1e-5f);
        appendBatchVert(ax, ay, az, wA, aColor, polyAlpha, as * invTexW, at * invTexH);
        appendBatchVert(bx, by, bz, wB, bColor, polyAlpha, bs * invTexW, bt * invTexH);
        appendBatchVert(cx, cy, cz, wC, cColor, polyAlpha, cs * invTexW, ct * invTexH);
    }

    private void appendBatchVert(float x, float y, float z, float invW, int argb, float polyAlpha, float u, float v) {
        int o = batchVerts * FLOATS_PER_VERTEX;
        batchData[o]     = x;
        batchData[o + 1] = y;
        batchData[o + 2] = z;
        batchData[o + 3] = invW;
        batchData[o + 4] = ((argb >>> 16) & 255) / 255.0f;
        batchData[o + 5] = ((argb >>> 8) & 255) / 255.0f;
        batchData[o + 6] = (argb & 255) / 255.0f;
        batchData[o + 7] = polyAlpha;
        batchData[o + 8] = u;
        batchData[o + 9] = v;
        batchVerts++;
    }

    private void flushBatch() {
        final int verts = batchVerts;
        if (verts == 0) return;
        batchVerts = 0;
        if (inFlightAsync >= ASYNC_SLOTS) {
            ctx.drainAsync();
            inFlightAsync = 0;
        }
        int floatCount = verts * FLOATS_PER_VERTEX;
        int slot = (asyncSlotCursor++) & (ASYNC_SLOTS - 1);
        float[] copy = asyncVertPool[slot];
        if (copy == null || copy.length < floatCount) {
            copy = new float[Math.max(floatCount, 1024)];
            asyncVertPool[slot] = copy;
        }
        System.arraycopy(batchData, 0, copy, 0, floatCount);
        final float[] vertsRef = copy;
        final int attr = bAttributes, tParam = bTexParam, pParam = bPalParam, d3d = bDisp3dcnt;
        final int aRef = bAlphaRef, fCol = bFogColor, fOff = bFogOffset, fSh = bFogShift;
        final long tHash = bTexHash;
        final TextureDecoder dec = bDecoder;
        inFlightAsync++;
        currentFrameDrawBatches++;
        ctx.submitAsync(() -> drawBatchOnGlThread(vertsRef, verts, attr, tParam, pParam, d3d, aRef, fCol, fOff, fSh, tHash, dec));
    }

    private void drawBatchOnGlThread(float[] vertsData, int verts,
                                     int attributes, int texParam, int palParam, int disp3dcnt,
                                     int alphaRef, int fogColor, int fogOffset, int fogShift,
                                     long texContentHash, TextureDecoder decoder) {
        fbo.bindForDraw();

        int polyAlpha = (attributes >>> 16) & 31;
        boolean translucent = polyAlpha > 0 && polyAlpha < 31;
        boolean alphaBlend = (disp3dcnt & 8) != 0;
        boolean alphaTest = (disp3dcnt & 4) != 0;
        int format = (texParam >>> 26) & 7;
        boolean useBlend = alphaBlend && (translucent || format == 1 || format == 6);
        boolean writeDepth = !useBlend || (attributes & 0x800) != 0;
        boolean depthEqual = (attributes & 0x4000) != 0;
        boolean fogEnabled = (disp3dcnt & 0x80) != 0 && (attributes & 0x8000) != 0;

        // Use GL_LEQUAL + negative polygon offset for depth-equal map decals so coplanar paths/signs never flicker
        pipelineState.setDepth(true, GL11.GL_LEQUAL, writeDepth);
        pipelineState.setPolygonOffset(depthEqual, -1.0f, -1.0f);
        pipelineState.setCullFace(false); // Culling already performed accurately in DsGeometry

        // Separate alpha blend: preserves opaque 3D pixel alpha = 1.0 under translucent overlays (no 2D sky
        // bleed-through) and keeps linear alpha (not squared a^2) for translucent 3D over transparent clear.
        pipelineState.setBlendSeparate(useBlend,
                GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA,
                GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA,
                GL14.GL_FUNC_ADD);

        if (format != 0 && decoder != null) {
            int texW = 8 << ((texParam >>> 20) & 7);
            int texH = 8 << ((texParam >>> 23) & 7);
            int texBase = (texParam & 65535) << 3;
            boolean transparent0 = (texParam & (1 << 29)) != 0;
            int palBase = palParam * (format == 2 ? 8 : 16);
            int wrapS = mapWrap(texParam >>> 16);
            int wrapT = mapWrap(texParam >>> 17);
            long key = (((long) texBase) << 28) ^ (((long) palBase) << 12) ^ (((long) format) << 8)
                    ^ (texW ^ (texH << 4)) ^ (transparent0 ? 1L << 60 : 0L) ^ (textureFiltering ? 1L << 61 : 0L);
            long missesBefore = texCache.misses();
            int texId = texCache.getOrUpload(key, texW, texH, texContentHash, textureFiltering, wrapS, wrapT, () -> {
                int needed = texW * texH;
                if (texScratch.length < needed) texScratch = new int[needed];
                decoder.decode(format, texW, texH, texBase, palBase, transparent0, texScratch);
                return texScratch;
            });
            if (texCache.misses() != missesBefore) {
                pipelineState.markTextureUnitDirty(0);
            }
            pipelineState.bindTexture2D(0, texId);
        }

        pipelineState.useProgram(program);
        if (locTex0 >= 0) GL20.glUniform1i(locTex0, 0);
        if (locTextured >= 0) GL20.glUniform1i(locTextured, format != 0 ? 1 : 0);
        if (locPolyMode >= 0) GL20.glUniform1i(locPolyMode, (attributes >>> 4) & 3);
        if (locAlphaTest >= 0) GL20.glUniform1i(locAlphaTest, alphaTest ? 1 : 0);
        if (locAlphaRef >= 0) GL20.glUniform1f(locAlphaRef, alphaRef / 31.0f);
        if (locFogEnabled >= 0) GL20.glUniform1i(locFogEnabled, fogEnabled ? 1 : 0);
        if (fogEnabled) {
            if (locFogColor >= 0) {
                GL20.glUniform3f(locFogColor,
                        ((fogColor >>> 16) & 255) / 255.0f,
                        ((fogColor >>> 8) & 255) / 255.0f,
                        (fogColor & 255) / 255.0f);
            }
            if (locFogStart >= 0) GL20.glUniform1f(locFogStart, fogOffset / 32767.0f);
            if (locFogScale >= 0) GL20.glUniform1f(locFogScale, (1 << fogShift) / 2.0f);
        }

        int strideBytes = FLOATS_PER_VERTEX * Float.BYTES;
        int byteOffset = vertexRing.writeFloats(vertsData, verts * FLOATS_PER_VERTEX, strideBytes);
        int firstVertex = byteOffset / strideBytes;
        pipelineState.bindVertexArray(vao);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, firstVertex, verts);
    }

    @Override
    public void finishFrame(int[] frontBuffer) {
        if (closed) return;
        if (batchVerts > 0) {
            flushBatch();
        }
        ctx.runSync(() -> {
            // Exact same-frame readback (256x192 = 192 KiB, ~0.12 ms on RX 580): prevents 1-frame PBO
            // lag from swapping top/bottom screens in DS dual-screen 3D games (e.g. Metroid Prime Hunters).
            fbo.readPixelsTopDownArgb(frontBuffer);
        });
        inFlightAsync = 0;
        lastFrameDrawBatches = currentFrameDrawBatches;
        bDecoder = null;
        for (int i = 0; i < frontBuffer.length; i++) {
            int px = frontBuffer[i];
            int a = px >>> 24;
            if (a == 255) continue;
            if (a == 0) {
                frontBuffer[i] = 0;
            } else {
                // Convert premultiplied GL blend output over transparent clear back to straight ARGB for DsVideo.overlay()
                int inv = UNPREMUL_INV[a];
                int r = Math.min(255, (((px >>> 16) & 255) * inv + 32768) >>> 16);
                int g = Math.min(255, (((px >>> 8) & 255) * inv + 32768) >>> 16);
                int b = Math.min(255, ((px & 255) * inv + 32768) >>> 16);
                frontBuffer[i] = (a << 24) | (r << 16) | (g << 8) | b;
            }
        }
    }

    GlContext glContext() { return ctx; }

    public long lastFrameDrawBatches() { return lastFrameDrawBatches; }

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
                "glComp=" + shaders.compiledCount() + ", diskHits=" + shaders.diskCacheHits());
    }

    @Override
    public GpuError lastGpuError() { return ctx.lastGlError(); }

    @Override
    public String queueLockStateSummary() { return ctx.queueLockStateSummary(); }

    @Override
    public String backendInfo() {
        return "OpenGL 3.3+ DS 3D (" + ctx.renderer() + ", " + internalScale + "x"
                + (antiAliasing ? ", MSAA" : "")
                + ", tex=" + texCache.size() + ")";
    }

    private static int mapWrap(int flags) {
        if ((flags & 1) == 0) return GL12.GL_CLAMP_TO_EDGE;
        return (flags & 4) != 0 ? GL30.GL_MIRRORED_REPEAT : GL11.GL_REPEAT;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        batchVerts = 0;
        bDecoder = null;
        try {
            ctx.runSync(() -> {
                fbo.close();
                texCache.clear();
                shaders.close();
                vertexRing.close();
                GL30.glDeleteVertexArrays(vao);
            });
            ctx.close();
        } catch (Throwable ignored) { }
    }
}
