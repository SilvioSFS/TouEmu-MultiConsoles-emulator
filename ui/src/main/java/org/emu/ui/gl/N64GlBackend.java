// SPDX-License-Identifier: MIT
package org.emu.ui.gl;

import org.emu.core.GraphicsBackend;
import org.emu.n64.RdpGlBackend;
import org.emu.n64.RdpShaderGen;
import org.emu.n64.RdpTextures;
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
 * OpenGL 3.3 Core / 4.4 Persistent-Mapped backend for Nintendo 64 RDP + VI (Marco 4):
 * <ul>
 *   <li>Same-state draw-call batching collapsing consecutive world/map triangles into one GL draw;</li>
 *   <li>Pipeline state cache ({@link GlPipelineState}) + cached uniform locations;</li>
 *   <li>Triple-buffered persistent mapped vertex ring ({@link GlPersistentRingBuffer});</li>
 *   <li>Hardware perspective-correct interpolation, dual-texture 2-cycle ({@code TEXEL0}+{@code TEXEL1}),
 *       {@code CVG_X_ALPHA} cutout discard (fences/leaves), exact {@code 1 << mask} tile wrap sizes,
 *       and decal polygon offset;</li>
 *   <li>Single chronological {@code presentFbo} + async PBO ring eliminating VI swap jitter.</li>
 * </ul>
 */
public final class N64GlBackend implements RdpGlBackend, GraphicsBackend {
    private static final int FLOATS_PER_VERTEX = 12; // x, y, z, 1/w, r, g, b, a, u0, v0, u1, v1
    private static final int VERTEX_STRIDE_BYTES = FLOATS_PER_VERTEX * Float.BYTES; // 48 B
    private static final int MAX_BATCH_VERTS = 4096;
    private static final int MAX_SURFACES = 8;
    private static final int ASYNC_SLOTS = 16;

    private static final class Surface {
        final int baseAddress;
        final GlFramebuffer fbo;
        int width;
        int height;
        int bytesPerPixel;

        Surface(int baseAddress, int w, int h, int bpp, int scale, boolean msaa) {
            this.baseAddress = baseAddress;
            this.width = w;
            this.height = h;
            this.bytesPerPixel = bpp;
            this.fbo = new GlFramebuffer(w, h, scale, msaa);
            this.fbo.bindForDraw();
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glClearColor(0f, 0f, 0f, 1f);
            GL11.glClearDepth(1.0);
            GL11.glDepthMask(true);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);
        }
    }

    private final GlContext ctx;
    private final GlShaderLibrary shaders;
    private final GlPipelineState pipelineState = new GlPipelineState();
    private final GlTextureCache texCache = new GlTextureCache(512);
    private final Map<Integer, Surface> surfaces = new ConcurrentHashMap<>();
    private final GlFramebuffer presentFbo = new GlFramebuffer();

    private final int vao;
    private final GlPersistentRingBuffer vertexRing;
    private final float[] batchVerts = new float[MAX_BATCH_VERTS * FLOATS_PER_VERTEX];
    private final float[][] asyncVertPool = new float[ASYNC_SLOTS][];
    private int asyncSlotCursor;
    private int inFlightAsync;
    private boolean inFlightTextured;
    private int batchVertCount;
    // Active batch key (valid while batchVertCount > 0)
    private int bColorAddr, bCombineHi, bCombineLo, bCycleType, bRenderMode, bModes;
    private int bBlendColor, bFogColor, bPrimColor, bEnvColor, bPrimLodFrac;
    private int bScissorX0, bScissorY0, bScissorX1, bScissorY1;
    private int bTile0, bTile1;
    private boolean bTextured, bHasTex1, bZBuffer;
    private RdpTextures bTextures;

    private int[] texScratch = new int[256 * 256];
    private int[] syncScratch = new int[320 * 240];

    private final int uberProgram;
    private final String vertexSrc;

    private int activeColorAddress;
    private int activeWidth = 320;
    private int activeHeight = 240;
    private int activeBpp = 2;
    private boolean pendingClearDepth = true;
    private int scissorMinX, scissorMinY, scissorMaxX = 320, scissorMaxY = 240;
    private int combineHigh, combineLow;

    private volatile int internalScale = 1;
    private volatile boolean textureFiltering = false;
    private volatile boolean antiAliasing = false;
    private volatile boolean widescreen = false;
    private volatile boolean closed;

    private long batchedDraws;
    private long mergedTriangles;

    public N64GlBackend(GlContext ctx) {
        this.ctx = ctx;
        this.vertexSrc = RdpShaderGen.vertexShader();
        GlShaderLibrary[] libBox = new GlShaderLibrary[1];
        GlPersistentRingBuffer[] ringBox = new GlPersistentRingBuffer[1];
        int[] handles = new int[2]; // uberProgram, vao
        ctx.runSync(() -> {
            GlShaderLibrary lib = new GlShaderLibrary(ctx, "n64");
            int uber = lib.compileOrLoad("rdp2_uber", vertexSrc, RdpShaderGen.uberFragmentShader());

            GlPersistentRingBuffer ring = new GlPersistentRingBuffer(GL15.GL_ARRAY_BUFFER, 2 * 1024 * 1024);
            int genVao = GL30.glGenVertexArrays();
            GL30.glBindVertexArray(genVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, ring.bufferId());
            GL20.glEnableVertexAttribArray(0);
            GL20.glVertexAttribPointer(0, 4, GL11.GL_FLOAT, false, VERTEX_STRIDE_BYTES, 0L);
            GL20.glEnableVertexAttribArray(1);
            GL20.glVertexAttribPointer(1, 4, GL11.GL_FLOAT, false, VERTEX_STRIDE_BYTES, 4L * Float.BYTES);
            GL20.glEnableVertexAttribArray(2);
            GL20.glVertexAttribPointer(2, 2, GL11.GL_FLOAT, false, VERTEX_STRIDE_BYTES, 8L * Float.BYTES);
            GL20.glEnableVertexAttribArray(3);
            GL20.glVertexAttribPointer(3, 2, GL11.GL_FLOAT, false, VERTEX_STRIDE_BYTES, 10L * Float.BYTES);
            GL30.glBindVertexArray(0);

            libBox[0] = lib;
            ringBox[0] = ring;
            handles[0] = uber;
            handles[1] = genVao;
        });
        this.shaders = libBox[0];
        this.vertexRing = ringBox[0];
        this.uberProgram = handles[0];
        this.vao = handles[1];
        precompileCommonShaders();
    }

    /** Pre-compiles predictable N64 RDP Color Combiner & cutscene effect variants asynchronously. */
    private void precompileCommonShaders() {
        int[][] common = {
                { 0x00FFFFFF, 0xFFFC11FC, 0, 1 }, // G_CC_DECALRGBA (1-cycle textured)
                { 0x00FFFFFF, 0xFFFC12FC, 0, 1 }, // G_CC_MODULATERGBA (1-cycle tex0 * shade)
                { 0x00FFFFFF, 0xFFFCFFFF, 0, 0 }, // G_CC_SHADE (1-cycle untextured)
                { 0x00FFFFFF, 0xFFFCFFFB, 0, 0 }, // G_CC_PRIMITIVE (1-cycle solid prim / cutscene fade)
                { 0x00FFFFFF, 0xFFFDFBFB, 0, 0 }, // Prim * Env (cutscene transitions/blends)
                { 0x00FFFFFF, 0xFFFC13FC, 0, 1 }, // Tex0 * Prim (cutscene sprites/glows)
                { 0x00127FFF, 0xFFFFF3F8, 1, 1 }, // 2-cycle tex0 * shade + pass2 (fog/world/cutscene)
                { 0x00121824, 0xFF33FFFF, 1, 1 }, // 2-cycle tex0 * prim + env (sky/lighting cutscenes)
                { 0x00FFFFFF, 0xFFFFFFFF, 2, 1 }, // Copy mode (HUD/FMV blit)
                { 0x00FFFFFF, 0xFFFFFFFF, 3, 0 }  // Fill mode (fast clear/fill)
        };
        java.util.List<GlShaderLibrary.PredictableVariant> list = new java.util.ArrayList<>(common.length);
        for (int[] c : common) {
            int hi = c[0], lo = c[1], cyc = c[2];
            boolean tex = c[3] != 0;
            String key = RdpShaderGen.stateKey(hi, lo, cyc, tex);
            list.add(new GlShaderLibrary.PredictableVariant(key,
                    () -> RdpShaderGen.specializedFragmentShader(hi, lo, cyc, tex)));
        }
        shaders.precompilePredictableAsync("n64", vertexSrc, list);
    }

    public static N64GlBackend tryCreate() {
        GlContext ctx = GlContext.tryCreate();
        if (ctx == null) return null;
        try {
            return new N64GlBackend(ctx);
        } catch (RuntimeException e) {
            ctx.close();
            return null;
        }
    }

    @Override
    public void reset() {
        if (closed) return;
        batchVertCount = 0;
        bTextures = null;
        inFlightAsync = 0;
        inFlightTextured = false;
        ctx.runSync(() -> {
            for (Surface s : surfaces.values()) s.fbo.close();
            surfaces.clear();
            presentFbo.resetPboPipeline();
            texCache.clear();
            pipelineState.invalidate();
        });
        activeColorAddress = 0;
        activeWidth = 320;
        activeHeight = 240;
        activeBpp = 2;
        pendingClearDepth = true;
        scissorMinX = scissorMinY = 0;
        scissorMaxX = 320;
        scissorMaxY = 240;
        combineHigh = combineLow = 0;
    }

    @Override
    public void setQuality(int internalScale, boolean textureFiltering, boolean antiAliasing, boolean widescreen) {
        if (closed) return;
        flush();
        this.internalScale = Math.max(1, Math.min(2, internalScale));
        this.textureFiltering = textureFiltering;
        this.antiAliasing = antiAliasing;
        this.widescreen = widescreen;
        ctx.runSync(() -> {
            for (Surface s : surfaces.values()) {
                s.fbo.resize(s.width, s.height, this.internalScale, this.antiAliasing);
            }
            pipelineState.invalidate();
        });
    }

    @Override public boolean isWidescreen() { return widescreen; }
    @Override public int internalScale() { return internalScale; }

    @Override
    public boolean hasColorSurface(int colorAddress) {
        if (closed || colorAddress == 0) return false;
        if (findSurfaceForVi(colorAddress) != null) return true;
        if (inFlightAsync > 0) {
            ctx.drainAsync();
            inFlightAsync = 0;
            inFlightTextured = false;
            return findSurfaceForVi(colorAddress) != null;
        }
        return false;
    }

    private Surface findSurfaceForVi(int viOrigin) {
        if (viOrigin == 0) return null;
        Surface exact = surfaces.get(viOrigin);
        if (exact != null) return exact;
        for (Surface s : surfaces.values()) {
            int rowBytes = Math.max(1, s.width * s.bytesPerPixel);
            int delta = viOrigin - s.baseAddress;
            if (delta >= 0 && delta < rowBytes * 32) {
                return s;
            }
        }
        return null;
    }

    @Override
    public void invalidateSurface(int colorAddress) {
        if (closed || !surfaces.containsKey(colorAddress)) return;
        flush();
        ctx.runSync(() -> {
            Surface removed = surfaces.remove(colorAddress);
            if (removed != null) {
                removed.fbo.close();
            }
            pipelineState.invalidate();
        });
    }

    @Override
    public void setColorImage(int colorAddress, int stride, int bytesPerPixel) {
        if (closed) return;
        if (colorAddress != activeColorAddress) flush();
        this.activeColorAddress = colorAddress;
        this.activeWidth = Math.max(160, Math.min(640, stride));
        this.activeHeight = Math.max(120, Math.min(480, activeWidth * 3 / 4));
        this.activeBpp = Math.max(2, bytesPerPixel);
    }

    @Override
    public void setScissor(int minX, int minY, int maxX, int maxY) {
        if (minX != scissorMinX || minY != scissorMinY || maxX != scissorMaxX || maxY != scissorMaxY) {
            flush();
        }
        this.scissorMinX = minX;
        this.scissorMinY = minY;
        this.scissorMaxX = maxX;
        this.scissorMaxY = maxY;
    }

    @Override
    public void setCombineMode(int high, int low) {
        if (high != combineHigh || low != combineLow) flush();
        this.combineHigh = high;
        this.combineLow = low;
    }

    @Override
    public void clearDepth() {
        if (closed) return;
        flush();
        pendingClearDepth = true;
    }

    @Override
    public void syncPending() {
        if (closed || !inFlightTextured) return;
        ctx.drainAsync();
        inFlightAsync = 0;
        inFlightTextured = false;
    }

    private float[] copyBatchToAsyncSlot(int floatCount) {
        if (inFlightAsync >= ASYNC_SLOTS) {
            ctx.drainAsync();
            inFlightAsync = 0;
        }
        int slot = (asyncSlotCursor++) & (ASYNC_SLOTS - 1);
        float[] dst = asyncVertPool[slot];
        if (dst == null || dst.length < floatCount) {
            dst = new float[Math.max(floatCount, 1024)];
            asyncVertPool[slot] = dst;
        }
        System.arraycopy(batchVerts, 0, dst, 0, floatCount);
        inFlightAsync++;
        return dst;
    }

    @Override
    public void flush() {
        if (closed || batchVertCount == 0) return;
        final int count = batchVertCount;
        final int colorAddr = bColorAddr;
        final int surfW = activeWidth, surfH = activeHeight, surfBpp = activeBpp;
        final int sx0 = bScissorX0, sy0 = bScissorY0, sx1 = bScissorX1, sy1 = bScissorY1;
        final boolean clearZ = pendingClearDepth;
        pendingClearDepth = false;
        final int cHi = bCombineHi, cLo = bCombineLo, cyc = bCycleType;
        final int rMode = bRenderMode, mBits = bModes;
        final int bCol = bBlendColor, fCol = bFogColor;
        final int pCol = bPrimColor, eCol = bEnvColor, pLod = bPrimLodFrac;
        final int t0 = bTile0, t1 = bTile1;
        final boolean tex = bTextured, hasT1 = bHasTex1, zb = bZBuffer;
        final RdpTextures texRef = bTextures;
        final float[] vertsCopy = copyBatchToAsyncSlot(count * FLOATS_PER_VERTEX);
        batchVertCount = 0;
        bTextures = null;
        batchedDraws++;
        if (tex) inFlightTextured = true;

        ctx.submitAsync(() -> {
            bindActiveSurface(colorAddr, surfW, surfH, surfBpp, clearZ, sx0, sy0, sx1, sy1);
            applyRenderState(zb, rMode);
            if (tex && texRef != null) {
                bindTileTexture(0, t0, mBits, texRef);
                if (hasT1) {
                    bindTileTexture(1, t1, mBits, texRef);
                }
            }
            int prog = bindCombinerProgram(cHi, cLo, cyc, tex, hasT1, rMode, bCol, fCol, pCol, eCol, pLod, surfW, surfH);
            if (prog == 0) return;
            drawVertsOnGlThread(vertsCopy, count);
        });
    }

    private Surface bindActiveSurface(int addr, int surfW, int surfH, int surfBpp, boolean clearZ,
                                      int sx0, int sy0, int sx1, int sy1) {
        Surface s = getOrCreateSurface(addr, surfW, surfH, surfBpp);
        s.fbo.bindForDraw();
        if (clearZ) {
            pipelineState.setScissor(false, 0, 0, 0, 0);
            GL11.glClearDepth(1.0);
            pipelineState.setDepth(false, GL11.GL_LEQUAL, true);
            GL11.glClear(GL11.GL_DEPTH_BUFFER_BIT);
        }
        applyScissor(s, sx0, sy0, sx1, sy1);
        return s;
    }

    @Override
    public void fillRect(int left, int top, int right, int bottom, int cycleType, int fillColor, int bytesPerPixel,
                         int renderMode, int blendColor, int fogColor, int[] combinerColors) {
        if (closed || activeColorAddress == 0) return;
        flush();
        float r, g, b, a;
        if (cycleType == 3) {
            if (bytesPerPixel == 2) {
                int p = fillColor & 0xFFFF;
                r = ((p >>> 11) & 31) / 31.0f;
                g = ((p >>> 6) & 31) / 31.0f;
                b = ((p >>> 1) & 31) / 31.0f;
                a = 1.0f;
            } else {
                r = ((fillColor >>> 24) & 0xFF) / 255.0f;
                g = ((fillColor >>> 16) & 0xFF) / 255.0f;
                b = ((fillColor >>> 8) & 0xFF) / 255.0f;
                a = (fillColor & 0xFF) / 255.0f;
            }
        } else {
            r = g = b = a = 1.0f;
        }
        final int addr = activeColorAddress;
        final int surfW = activeWidth, surfH = activeHeight, surfBpp = activeBpp;
        final int sx0 = scissorMinX, sy0 = scissorMinY, sx1 = scissorMaxX, sy1 = scissorMaxY;
        final boolean clearZ = pendingClearDepth;
        pendingClearDepth = false;
        if (cycleType == 3 && left <= sx0 && top <= sy0 && right >= sx1 && bottom >= sy1) {
            final float cr = r, cg = g, cb = b, ca = a;
            inFlightAsync++;
            ctx.submitAsync(() -> {
                bindActiveSurface(addr, surfW, surfH, surfBpp, clearZ, sx0, sy0, sx1, sy1);
                GL11.glClearColor(cr, cg, cb, ca);
                GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);
            });
            return;
        }
        putQuad(batchVerts, 0, left, top, right, bottom, r, g, b, a, 0f, 0f, 0f, 0f);
        final float[] vertsCopy = copyBatchToAsyncSlot(6 * FLOATS_PER_VERTEX);
        final int cHi = combineHigh, cLo = combineLow;
        final int pCol = combinerColors[3], eCol = combinerColors[5], pLod = combinerColors[14];
        ctx.submitAsync(() -> {
            bindActiveSurface(addr, surfW, surfH, surfBpp, clearZ, sx0, sy0, sx1, sy1);
            if (cycleType == 3) {
                pipelineState.setDepth(false, GL11.GL_LEQUAL, false);
                pipelineState.setBlend(false, GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL14.GL_FUNC_ADD);
                pipelineState.setPolygonOffset(false, 0f, 0f);
            } else {
                applyRenderState(false, renderMode);
            }
            int prog = bindCombinerProgram(cHi, cLo, cycleType, false, false, renderMode, blendColor, fogColor, pCol, eCol, pLod, surfW, surfH);
            if (prog == 0) return;
            drawVertsOnGlThread(vertsCopy, 6);
        });
    }

    @Override
    public void textureRect(int left, int top, int right, int bottom, int tile, boolean flip,
                            float s0, float t0, float ds, float dt,
                            int cycleType, int modes, int renderMode, int blendColor, int fogColor,
                            int[] combinerColors, RdpTextures textures) {
        if (closed || activeColorAddress == 0) return;
        flush();
        int tw = textures.tileWrapWidth(tile);
        int th = textures.tileWrapHeight(tile);
        int tl = textures.tileLeft(tile);
        int tt = textures.tileTop(tile);
        int tFlags = textures.tileFlags(tile);
        float shiftS = shiftScale(tFlags & 15);
        float shiftT = shiftScale((tFlags >>> 10) & 15);

        float u0 = (s0 * shiftS - tl) / tw;
        float v0 = (t0 * shiftT - tt) / th;
        float spanW = right - left;
        float spanH = bottom - top;
        float u1 = (((s0 + ds * (flip ? spanH : spanW)) * shiftS) - tl) / tw;
        float v1 = (((t0 + dt * (flip ? spanW : spanH)) * shiftT) - tt) / th;

        int base = 0;
        if (!flip) {
            putQuad(batchVerts, base, left, top, right, bottom, 1f, 1f, 1f, 1f, u0, v0, u1, v1);
        } else {
            base = putVert(batchVerts, base, left, top, 0f, 1f, 1f, 1f, 1f, 1f, u0, v0, u0, v0);
            base = putVert(batchVerts, base, right, top, 0f, 1f, 1f, 1f, 1f, 1f, u0, v1, u0, v1);
            base = putVert(batchVerts, base, left, bottom, 0f, 1f, 1f, 1f, 1f, 1f, u1, v0, u1, v0);
            base = putVert(batchVerts, base, right, top, 0f, 1f, 1f, 1f, 1f, 1f, u0, v1, u0, v1);
            base = putVert(batchVerts, base, right, bottom, 0f, 1f, 1f, 1f, 1f, 1f, u1, v1, u1, v1);
            putVert(batchVerts, base, left, bottom, 0f, 1f, 1f, 1f, 1f, 1f, u1, v0, u1, v0);
        }
        final float[] vertsCopy = copyBatchToAsyncSlot(6 * FLOATS_PER_VERTEX);
        final int addr = activeColorAddress;
        final int surfW = activeWidth, surfH = activeHeight, surfBpp = activeBpp;
        final int sx0 = scissorMinX, sy0 = scissorMinY, sx1 = scissorMaxX, sy1 = scissorMaxY;
        final boolean clearZ = pendingClearDepth;
        pendingClearDepth = false;
        final int cHi = combineHigh, cLo = combineLow;
        final int pCol = combinerColors[3], eCol = combinerColors[5], pLod = combinerColors[14];
        final boolean hasTex1 = cycleType == 1 && RdpShaderGen.usesTexel1(cHi, cLo, cycleType);
        final int tile1 = (tile + 1) & 7;
        inFlightTextured = true;
        ctx.submitAsync(() -> {
            bindActiveSurface(addr, surfW, surfH, surfBpp, clearZ, sx0, sy0, sx1, sy1);
            applyRenderState(false, renderMode);
            bindTileTexture(0, tile, modes, textures);
            if (hasTex1) bindTileTexture(1, tile1, modes, textures);
            int prog = bindCombinerProgram(cHi, cLo, cycleType, true, hasTex1, renderMode, blendColor, fogColor, pCol, eCol, pLod, surfW, surfH);
            if (prog == 0) return;
            drawVertsOnGlThread(vertsCopy, 6);
        });
    }

    @Override
    public void drawTriangle(int vertexCount, float[] vx, float[] vy, float[] vz,
                             float[] vr, float[] vg, float[] vb, float[] va,
                             float[] vs, float[] vt, float[] vw,
                             boolean shaded, boolean textured, boolean zBuffer, boolean perspective,
                             int tile, int cycleType, int modes, int renderMode, int blendColor, int fogColor,
                             int[] combinerColors, RdpTextures textures) {
        if (closed || activeColorAddress == 0 || vertexCount < 3) return;
        int n = Math.min(64, vertexCount);
        int tile1 = (tile + 1) & 7;
        boolean hasTex1 = textured && cycleType == 1 && RdpShaderGen.usesTexel1(combineHigh, combineLow, cycleType);
        int primColor = combinerColors[3];
        int envColor = combinerColors[5];
        int primLod = combinerColors[14];

        // Check if this draw matches the current state batch; flush if state changed or buffer full
        if (batchVertCount > 0) {
            boolean sameState = bColorAddr == activeColorAddress
                    && bCombineHi == combineHigh && bCombineLo == combineLow
                    && bCycleType == cycleType && bTextured == textured
                    && bHasTex1 == hasTex1 && bZBuffer == zBuffer
                    && bRenderMode == renderMode && bModes == modes
                    && bTile0 == tile && (!hasTex1 || bTile1 == tile1)
                    && bBlendColor == blendColor && bFogColor == fogColor
                    && bPrimColor == primColor && bEnvColor == envColor && bPrimLodFrac == primLod
                    && bScissorX0 == scissorMinX && bScissorY0 == scissorMinY
                    && bScissorX1 == scissorMaxX && bScissorY1 == scissorMaxY;
            if (!sameState || batchVertCount + n > MAX_BATCH_VERTS) {
                flush();
            } else {
                mergedTriangles++;
            }
        }
        if (batchVertCount == 0) {
            bColorAddr = activeColorAddress;
            bCombineHi = combineHigh;
            bCombineLo = combineLow;
            bCycleType = cycleType;
            bTextured = textured;
            bHasTex1 = hasTex1;
            bZBuffer = zBuffer;
            bRenderMode = renderMode;
            bModes = modes;
            bTile0 = tile;
            bTile1 = tile1;
            bBlendColor = blendColor;
            bFogColor = fogColor;
            bPrimColor = primColor;
            bEnvColor = envColor;
            bPrimLodFrac = primLod;
            bScissorX0 = scissorMinX;
            bScissorY0 = scissorMinY;
            bScissorX1 = scissorMaxX;
            bScissorY1 = scissorMaxY;
            bTextures = textures;
        }

        float invTw0 = 1.0f, invTh0 = 1.0f, shiftS0 = 1.0f, shiftT0 = 1.0f;
        int tl0 = 0, tt0 = 0;
        float invTw1 = 1.0f, invTh1 = 1.0f, shiftS1 = 1.0f, shiftT1 = 1.0f;
        int tl1 = 0, tt1 = 0;
        if (textured) {
            int tw0 = textures.tileWrapWidth(tile);
            int th0 = textures.tileWrapHeight(tile);
            tl0 = textures.tileLeft(tile);
            tt0 = textures.tileTop(tile);
            int f0 = textures.tileFlags(tile);
            shiftS0 = shiftScale(f0 & 15);
            shiftT0 = shiftScale((f0 >>> 10) & 15);
            invTw0 = 1.0f / tw0;
            invTh0 = 1.0f / th0;
            if (hasTex1) {
                int tw1 = textures.tileWrapWidth(tile1);
                int th1 = textures.tileWrapHeight(tile1);
                tl1 = textures.tileLeft(tile1);
                tt1 = textures.tileTop(tile1);
                int f1 = textures.tileFlags(tile1);
                shiftS1 = shiftScale(f1 & 15);
                shiftT1 = shiftScale((f1 >>> 10) & 15);
                invTw1 = 1.0f / tw1;
                invTh1 = 1.0f / th1;
            }
        }
        int base = batchVertCount * FLOATS_PER_VERTEX;
        for (int i = 0; i < n; i++) {
            float u0 = textured ? (vs[i] * shiftS0 - tl0) * invTw0 : 0.0f;
            float v0 = textured ? (vt[i] * shiftT0 - tt0) * invTh0 : 0.0f;
            float u1 = hasTex1 ? (vs[i] * shiftS1 - tl1) * invTw1 : u0;
            float v1 = hasTex1 ? (vt[i] * shiftT1 - tt1) * invTh1 : v0;
            float wVal = perspective ? vw[i] : 1.0f;
            base = putVert(batchVerts, base, vx[i], vy[i], vz[i], wVal,
                    vr[i], vg[i], vb[i], va[i], u0, v0, u1, v1);
        }
        batchVertCount += n;
    }

    @Override
    public boolean syncSurfaceToRdram(int colorAddress, byte[] rdram, int stride, int bytesPerPixel, int height) {
        if (closed) return false;
        flush();
        Surface s = surfaces.get(colorAddress);
        if (s == null) return false;
        int w = s.width;
        int h = Math.min(s.height, height);
        int needed = w * s.height;
        if (syncScratch.length < needed) syncScratch = new int[needed];
        boolean readOk = ctx.callSyncBoolean(() -> {
            Surface live = surfaces.get(colorAddress);
            if (live == null) return false;
            live.fbo.readPixelsTopDownArgb(syncScratch);
            pipelineState.invalidate();
            return true;
        });
        if (!readOk) return false;
        for (int y = 0; y < h; y++) {
            int dstRow = colorAddress + y * stride * bytesPerPixel;
            int srcRow = y * w;
            int copyW = Math.min(w, stride);
            if (dstRow < 0 || dstRow + copyW * bytesPerPixel > rdram.length) break;
            if (bytesPerPixel == 2) {
                for (int x = 0; x < copyW; x++) {
                    int argb = syncScratch[srcRow + x];
                    int r5 = (argb >>> 19) & 31;
                    int g5 = (argb >>> 11) & 31;
                    int b5 = (argb >>> 3) & 31;
                    int packed = (r5 << 11) | (g5 << 6) | (b5 << 1) | 1;
                    int off = dstRow + x * 2;
                    rdram[off] = (byte) (packed >>> 8);
                    rdram[off + 1] = (byte) packed;
                }
            } else if (bytesPerPixel == 4) {
                for (int x = 0; x < copyW; x++) {
                    int argb = syncScratch[srcRow + x];
                    int off = dstRow + x * 4;
                    rdram[off] = (byte) (argb >>> 16);
                    rdram[off + 1] = (byte) (argb >>> 8);
                    rdram[off + 2] = (byte) argb;
                    rdram[off + 3] = (byte) (argb >>> 24);
                }
            }
        }
        return true;
    }

    @Override
    public boolean presentVi(int[] destination, int outWidth, int outHeight, int viOrigin, int viStride,
                             int sourceWidth, int sourceHeight) {
        if (closed) return false;
        flush();
        if (inFlightAsync > 0) {
            ctx.drainAsync();
            inFlightAsync = 0;
            inFlightTextured = false;
        }
        if (findSurfaceForVi(viOrigin) == null) return false;
        return ctx.callSyncBoolean(() -> {
            Surface s = findSurfaceForVi(viOrigin);
            if (s == null) return false;
            s.fbo.resolveToColorTexture();
            presentFbo.resize(outWidth, outHeight, 1, false);
            pipelineState.setScissor(false, 0, 0, 0, 0);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, s.fbo.fboHandle());
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, presentFbo.fboHandle());
            GL30.glBlitFramebuffer(0, 0, s.fbo.width(), s.fbo.height(),
                    0, 0, outWidth, outHeight, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_LINEAR);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            presentFbo.readArgbAsyncPbo(destination, outWidth, outHeight, true);
            return true;
        });
    }

    private static float shiftScale(int shift) {
        return shift <= 10 ? (1.0f / (1 << shift)) : (float) (1 << (16 - shift));
    }

    GlContext glContext() { return ctx; }
    public long batchedDraws() { return batchedDraws; }
    public long mergedTriangles() { return mergedTriangles; }
    public long savedStateCalls() { return pipelineState.savedStateCalls(); }

    @Override
    public String backendInfo() {
        return "OpenGL 3.3+ N64 RDP/VI (" + ctx.renderer() + ", " + internalScale + "x"
                + (antiAliasing ? ", MSAA" : "")
                + (widescreen ? ", 16:9" : "")
                + (vertexRing.isPersistent() ? ", persistVBO" : "")
                + ", shaders=" + shaders.compiledCount()
                + ", cacheHits=" + shaders.diskCacheHits()
                + ", tex=" + texCache.size() + ")";
    }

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

    private void applyScissor(Surface s, int sx0, int sy0, int sx1, int sy1) {
        int scale = internalScale;
        int sx = Math.max(0, sx0 * scale);
        int sy = Math.max(0, (s.height - Math.min(s.height, sy1)) * scale);
        int sw = Math.max(1, (Math.min(s.width, sx1) - sx0) * scale);
        int sh = Math.max(1, (Math.min(s.height, sy1) - sy0) * scale);
        pipelineState.setScissor(true, sx, sy, sw, sh);
    }

    private void applyRenderState(boolean zBuffer, int renderMode) {
        boolean zCompare = zBuffer && (renderMode & 16) != 0;
        boolean zUpdate = zBuffer && (renderMode & 32) != 0;
        if (zCompare || zUpdate) {
            pipelineState.setDepth(true, zCompare ? GL11.GL_LEQUAL : GL11.GL_ALWAYS, zUpdate);
        } else {
            pipelineState.setDepth(false, GL11.GL_LEQUAL, false);
        }
        // ZMODE bits 10..11 == 3 -> ZMODE_DEC (decal polygons on ground/walls prevent Z-fighting)
        boolean decal = zCompare && (((renderMode >>> 10) & 3) == 3);
        pipelineState.setPolygonOffset(decal, -1.0f, -1.0f);

        boolean blend = (renderMode & 0x4000) != 0;
        if (blend) {
            int m1 = (renderMode >>> 20) & 3;
            int b1 = (renderMode >>> 16) & 3;
            boolean additive = (m1 == 0 && b1 == 1);
            pipelineState.setBlend(true, GL11.GL_SRC_ALPHA,
                    additive ? GL11.GL_ONE : GL11.GL_ONE_MINUS_SRC_ALPHA, GL14.GL_FUNC_ADD);
        } else {
            pipelineState.setBlend(false, GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL14.GL_FUNC_ADD);
        }
        pipelineState.setCullFace(false);
    }

    private void bindTileTexture(int unit, int tile, int modes, RdpTextures textures) {
        int tw = textures.tileWrapWidth(tile);
        int th = textures.tileWrapHeight(tile);
        long hash = textures.tileContentHash(tile, modes);
        int hash32 = (int) (hash ^ (hash >>> 32));
        boolean filter = textureFiltering || (modes & 0x2000) != 0;
        int flags = textures.tileFlags(tile);
        int wrapS = mapWrap(flags);
        int wrapT = mapWrap(flags >>> 10);
        long key = hash ^ (((long) wrapS) << 4) ^ (((long) wrapT) << 12) ^ (filter ? 1L : 0L);
        int texId = texCache.lookup(key, tw, th, hash32);
        if (texId != 0) {
            pipelineState.bindTexture2D(unit, texId);
            return;
        }
        int needed = tw * th;
        if (texScratch.length < needed) texScratch = new int[needed];
        textures.decodeTileToArgb(tile, modes, texScratch);
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit);
        int uploaded = texCache.uploadArgb(key, tw, th, hash32, texScratch, filter, wrapS, wrapT);
        pipelineState.markTextureUnitDirty(unit);
        pipelineState.bindTexture2D(unit, uploaded);
    }

    private static int mapWrap(int flags) {
        int mask = (flags >>> 4) & 15;
        if (mask == 0 || (flags & 512) != 0) return GL12.GL_CLAMP_TO_EDGE;
        return (flags & 256) != 0 ? GL30.GL_MIRRORED_REPEAT : GL11.GL_REPEAT;
    }

    private int bindCombinerProgram(int cHi, int cLo, int cycleType, boolean textured, boolean hasTex1,
                                    int renderMode, int blendColor, int fogColor,
                                    int primColor, int envColor, int primLodFrac, int fbW, int fbH) {
        String key = RdpShaderGen.stateKey(cHi, cLo, cycleType, textured);
        int prog = shaders.lookupCached(key);
        if (prog == 0) {
            prog = shaders.getSpecializedOrUber(key, uberProgram, vertexSrc,
                    () -> RdpShaderGen.specializedFragmentShader(cHi, cLo, cycleType, textured));
        }
        boolean isUber = (prog == uberProgram);
        pipelineState.useProgram(prog);
        int locFb = shaders.uniformLocation(prog, "uFbSize");
        if (locFb >= 0) GL20.glUniform2f(locFb, fbW, fbH);
        int locMvp = shaders.uniformLocation(prog, "uUseGpuMvp");
        if (locMvp >= 0) GL20.glUniform1i(locMvp, 0);
        int locTex0 = shaders.uniformLocation(prog, "uTex0");
        if (locTex0 >= 0) GL20.glUniform1i(locTex0, 0);
        int locTex1 = shaders.uniformLocation(prog, "uTex1");
        if (locTex1 >= 0) GL20.glUniform1i(locTex1, 1);
        int locHasT1 = shaders.uniformLocation(prog, "uHasTex1");
        if (locHasT1 >= 0) GL20.glUniform1i(locHasT1, hasTex1 ? 1 : 0);

        setRgbaUniform(prog, "uPrimColor", primColor);
        setRgbaUniform(prog, "uEnvColor", envColor);
        setRgbaUniform(prog, "uFogColor", fogColor);
        setRgbaUniform(prog, "uBlendColor", blendColor);
        int locLod = shaders.uniformLocation(prog, "uPrimLodFrac");
        if (locLod >= 0) GL20.glUniform1f(locLod, (primLodFrac & 0xFF) / 255.0f);
        int locAc = shaders.uniformLocation(prog, "uAlphaCompare");
        if (locAc >= 0) GL20.glUniform1i(locAc, (renderMode & 1) != 0 ? 1 : 0);
        // CVG_X_ALPHA (bit 12) without force-blend -> cutout discard for fences/foliage/leaves
        boolean alphaCutout = (renderMode & 0x1000) != 0 && (renderMode & 0x4000) == 0;
        int locCut = shaders.uniformLocation(prog, "uAlphaCutout");
        if (locCut >= 0) GL20.glUniform1i(locCut, alphaCutout ? 1 : 0);
        int fogMode = (cycleType == 1 && (renderMode >>> 30) == 3)
                ? (((renderMode >>> 26) & 3) == 2 ? 1 : 2)
                : 0;
        int locFog = shaders.uniformLocation(prog, "uFogMode");
        if (locFog >= 0) GL20.glUniform1i(locFog, fogMode);

        if (isUber) {
            int locT = shaders.uniformLocation(prog, "uTextured");
            if (locT >= 0) GL20.glUniform1i(locT, textured ? 1 : 0);
            int locCt = shaders.uniformLocation(prog, "uCycleType");
            if (locCt >= 0) GL20.glUniform1i(locCt, cycleType);
            setCycleUniforms(prog, cHi, cLo, false);
            setCycleUniforms(prog, cHi, cLo, true);
        }
        return prog;
    }

    private void setCycleUniforms(int prog, int cHi, int cLo, boolean last) {
        int a = (cHi >>> (last ? 5 : 20)) & 15;
        int b = (cLo >>> (last ? 24 : 28)) & 15;
        int factor = (cHi >>> (last ? 0 : 15)) & 31;
        boolean alphaFactor = factor >= 7 && factor <= 12;
        int c = alphaFactor ? factor - 7 : Math.min(15, factor);
        int d = (cLo >>> (last ? 6 : 15)) & 7;
        int aa = (last ? cLo >>> 21 : cHi >>> 12) & 7;
        int ab = (last ? cLo >>> 3 : cLo >>> 12) & 7;
        int ac = (last ? cLo >>> 18 : cHi >>> 9) & 7;
        int ad = (last ? cLo >>> 0 : cLo >>> 9) & 7;
        int lRgb = shaders.uniformLocation(prog, last ? "uRgb1" : "uRgb0");
        if (lRgb >= 0) GL20.glUniform4i(lRgb, a, b, c, d);
        int lAlp = shaders.uniformLocation(prog, last ? "uAlp1" : "uAlp0");
        if (lAlp >= 0) GL20.glUniform4i(lAlp, aa, ab, ac, ad);
        int lAf = shaders.uniformLocation(prog, last ? "uAlphaFactor1" : "uAlphaFactor0");
        if (lAf >= 0) GL20.glUniform1i(lAf, alphaFactor ? 1 : 0);
    }

    private void setRgbaUniform(int prog, String name, int rgba) {
        int loc = shaders.uniformLocation(prog, name);
        if (loc >= 0) {
            GL20.glUniform4f(loc,
                    ((rgba >>> 24) & 0xFF) / 255.0f,
                    ((rgba >>> 16) & 0xFF) / 255.0f,
                    ((rgba >>> 8) & 0xFF) / 255.0f,
                    (rgba & 0xFF) / 255.0f);
        }
    }

    private static int putQuad(float[] dst, int pos, float x0, float y0, float x1, float y1,
                               float r, float g, float b, float a,
                               float u0, float v0, float u1, float v1) {
        pos = putVert(dst, pos, x0, y0, 0f, 1f, r, g, b, a, u0, v0, u0, v0);
        pos = putVert(dst, pos, x1, y0, 0f, 1f, r, g, b, a, u1, v0, u1, v0);
        pos = putVert(dst, pos, x0, y1, 0f, 1f, r, g, b, a, u0, v1, u0, v1);
        pos = putVert(dst, pos, x1, y0, 0f, 1f, r, g, b, a, u1, v0, u1, v0);
        pos = putVert(dst, pos, x1, y1, 0f, 1f, r, g, b, a, u1, v1, u1, v1);
        pos = putVert(dst, pos, x0, y1, 0f, 1f, r, g, b, a, u0, v1, u0, v1);
        return pos;
    }

    private static int putVert(float[] dst, int pos, float x, float y, float z, float w,
                               float r, float g, float b, float a,
                               float u0, float v0, float u1, float v1) {
        dst[pos]     = x;  dst[pos + 1] = y;  dst[pos + 2] = z;  dst[pos + 3] = w;
        dst[pos + 4] = r;  dst[pos + 5] = g;  dst[pos + 6] = b;  dst[pos + 7] = a;
        dst[pos + 8] = u0; dst[pos + 9] = v0; dst[pos + 10] = u1; dst[pos + 11] = v1;
        return pos + FLOATS_PER_VERTEX;
    }

    private void drawVertsOnGlThread(float[] data, int vertexCount) {
        int byteOffset = vertexRing.writeFloats(data, vertexCount * FLOATS_PER_VERTEX, VERTEX_STRIDE_BYTES);
        int firstVertex = byteOffset / VERTEX_STRIDE_BYTES;
        pipelineState.bindVertexArray(vao);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, firstVertex, vertexCount);
    }

    private Surface getOrCreateSurface(int addr, int w, int h, int bpp) {
        Surface s = surfaces.get(addr);
        if (s != null) {
            s.bytesPerPixel = bpp;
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
        s = new Surface(addr, w, h, bpp, internalScale, antiAliasing);
        pipelineState.invalidate();
        surfaces.put(addr, s);
        return s;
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
    public void setQuality(int internalScale, boolean textureFiltering, boolean antiAliasing) {
        setQuality(internalScale, textureFiltering, antiAliasing, false);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        batchVertCount = 0;
        bTextures = null;
        try {
            ctx.runSync(() -> {
                for (Surface s : surfaces.values()) s.fbo.close();
                surfaces.clear();
                presentFbo.close();
                texCache.clear();
                shaders.close();
                vertexRing.close();
                GL30.glDeleteVertexArrays(vao);
            });
            ctx.close();
        } catch (Throwable ignored) { }
    }
}
