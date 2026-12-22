package org.example.touemu.ui.gl;

import org.example.touemu.n64.RdpGlBackend;
import org.example.touemu.n64.RdpShaderGen;
import org.example.touemu.n64.RdpTextures;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.nio.FloatBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * OpenGL 3.3 Core backend for Nintendo 64 RDP + VI.
 * Features 1-cycle & 2-cycle Color Combiner GLSL shaders (immediate uber-shader + async
 * specialized shaders cached on disk), TMEM texture cache, MSAA, 1x/2x internal resolution,
 * texture filtering, and optional 16:9 widescreen projection, while leaving the software RDP
 * available as a precision fallback.
 */
public final class N64GlBackend implements RdpGlBackend {
    private static final int MAX_VERTS = 64;
    private static final int FLOATS_PER_VERTEX = 10; // x, y, z, w, r, g, b, a, u, v
    private static final int MAX_SURFACES = 8;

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
    private final GlTextureCache texCache = new GlTextureCache(512);
    private final Map<Integer, Surface> surfaces = new ConcurrentHashMap<>();

    private final int vao;
    private final int vbo;
    private final FloatBuffer vertexBuf = BufferUtils.createFloatBuffer(MAX_VERTS * FLOATS_PER_VERTEX);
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

    public N64GlBackend(GlContext ctx) {
        this.ctx = ctx;
        this.vertexSrc = RdpShaderGen.vertexShader();
        GlShaderLibrary[] libBox = new GlShaderLibrary[1];
        int[] handles = new int[3]; // uberProgram, vao, vbo
        ctx.runSync(() -> {
            GlShaderLibrary lib = new GlShaderLibrary(ctx, "n64");
            int uber = lib.compileOrLoad("rdp_uber", vertexSrc, RdpShaderGen.uberFragmentShader());

            int genVao = GL30.glGenVertexArrays();
            int genVbo = GL15.glGenBuffers();
            GL30.glBindVertexArray(genVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, genVbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, (long) MAX_VERTS * FLOATS_PER_VERTEX * Float.BYTES, GL15.GL_STREAM_DRAW);
            int stride = FLOATS_PER_VERTEX * Float.BYTES;
            GL20.glEnableVertexAttribArray(0);
            GL20.glVertexAttribPointer(0, 4, GL11.GL_FLOAT, false, stride, 0);
            GL20.glEnableVertexAttribArray(1);
            GL20.glVertexAttribPointer(1, 4, GL11.GL_FLOAT, false, stride, 4L * Float.BYTES);
            GL20.glEnableVertexAttribArray(2);
            GL20.glVertexAttribPointer(2, 2, GL11.GL_FLOAT, false, stride, 8L * Float.BYTES);
            GL30.glBindVertexArray(0);

            libBox[0] = lib;
            handles[0] = uber;
            handles[1] = genVao;
            handles[2] = genVbo;
        });
        this.shaders = libBox[0];
        this.uberProgram = handles[0];
        this.vao = handles[1];
        this.vbo = handles[2];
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
        ctx.runSync(() -> {
            for (Surface s : surfaces.values()) s.fbo.close();
            surfaces.clear();
            texCache.clear();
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
        this.internalScale = Math.max(1, Math.min(2, internalScale));
        this.textureFiltering = textureFiltering;
        this.antiAliasing = antiAliasing;
        this.widescreen = widescreen;
        ctx.runSync(() -> {
            for (Surface s : surfaces.values()) {
                s.fbo.resize(s.width, s.height, this.internalScale, this.antiAliasing);
            }
        });
    }

    @Override public boolean isWidescreen() { return widescreen; }
    @Override public int internalScale() { return internalScale; }

    @Override
    public boolean hasColorSurface(int colorAddress) {
        return !closed && findSurfaceForVi(colorAddress) != null;
    }

    private Surface findSurfaceForVi(int viOrigin) {
        if (viOrigin == 0) return null;
        Surface exact = surfaces.get(viOrigin);
        if (exact != null) return exact;
        // N64 games (e.g. Zelda OoT) often set VI_ORIGIN several scanlines past SetColorImage for overscan/AA.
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
        ctx.runSync(() -> {
            Surface removed = surfaces.remove(colorAddress);
            if (removed != null) {
                removed.fbo.close();
            }
        });
    }

    @Override
    public void setColorImage(int colorAddress, int stride, int bytesPerPixel) {
        if (closed) return;
        this.activeColorAddress = colorAddress;
        this.activeWidth = Math.max(160, Math.min(640, stride));
        this.activeHeight = Math.max(120, Math.min(480, activeWidth * 3 / 4));
        this.activeBpp = Math.max(2, bytesPerPixel);
    }

    @Override
    public void setScissor(int minX, int minY, int maxX, int maxY) {
        this.scissorMinX = minX;
        this.scissorMinY = minY;
        this.scissorMaxX = maxX;
        this.scissorMaxY = maxY;
    }

    @Override
    public void setCombineMode(int high, int low) {
        this.combineHigh = high;
        this.combineLow = low;
    }

    @Override
    public void clearDepth() {
        if (closed) return;
        pendingClearDepth = true;
    }

    private Surface bindActiveSurface() {
        Surface s = getOrCreateSurface(activeColorAddress, activeWidth, activeHeight, activeBpp);
        s.fbo.bindForDraw();
        if (pendingClearDepth) {
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glClearDepth(1.0);
            GL11.glDepthMask(true);
            GL11.glClear(GL11.GL_DEPTH_BUFFER_BIT);
            pendingClearDepth = false;
        }
        applyScissor(s);
        return s;
    }

    @Override
    public void fillRect(int left, int top, int right, int bottom, int cycleType, int fillColor, int bytesPerPixel,
                         int renderMode, int blendColor, int fogColor, int[] combinerColors) {
        if (closed || activeColorAddress == 0) return;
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
        vertexBuf.clear();
        putQuad(left, top, right, bottom, r, g, b, a, 0f, 0f, 0f, 0f);
        vertexBuf.flip();
        ctx.runSync(() -> {
            bindActiveSurface();
            if (cycleType == 3) {
                GL11.glDisable(GL11.GL_DEPTH_TEST);
                GL11.glDisable(GL11.GL_BLEND);
            } else {
                applyRenderState(false, renderMode);
            }
            int prog = bindCombinerProgram(cycleType, false, renderMode, blendColor, fogColor, combinerColors);
            if (prog == 0) return;
            drawCurrentBuffer(6);
        });
    }

    @Override
    public void textureRect(int left, int top, int right, int bottom, int tile, boolean flip,
                            float s0, float t0, float ds, float dt,
                            int cycleType, int modes, int renderMode, int blendColor, int fogColor,
                            int[] combinerColors, RdpTextures textures) {
        if (closed || activeColorAddress == 0) return;
        int tw = textures.tileWidth(tile);
        int th = textures.tileHeight(tile);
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

        vertexBuf.clear();
        if (!flip) {
            putQuad(left, top, right, bottom, 1f, 1f, 1f, 1f, u0, v0, u1, v1);
        } else {
            putVert(left, top, 0f, 1f, 1f, 1f, 1f, 1f, u0, v0);
            putVert(right, top, 0f, 1f, 1f, 1f, 1f, 1f, u0, v1);
            putVert(left, bottom, 0f, 1f, 1f, 1f, 1f, 1f, u1, v0);
            putVert(right, top, 0f, 1f, 1f, 1f, 1f, 1f, u0, v1);
            putVert(right, bottom, 0f, 1f, 1f, 1f, 1f, 1f, u1, v1);
            putVert(left, bottom, 0f, 1f, 1f, 1f, 1f, 1f, u1, v0);
        }
        vertexBuf.flip();
        ctx.runSync(() -> {
            bindActiveSurface();
            applyRenderState(false, renderMode);
            bindTileTexture(tile, modes, textures);
            int prog = bindCombinerProgram(cycleType, true, renderMode, blendColor, fogColor, combinerColors);
            if (prog == 0) return;
            drawCurrentBuffer(6);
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
        float invTw = 1.0f, invTh = 1.0f, shiftS = 1.0f, shiftT = 1.0f;
        int tl = 0, tt = 0;
        if (textured) {
            int tw = textures.tileWidth(tile);
            int th = textures.tileHeight(tile);
            tl = textures.tileLeft(tile);
            tt = textures.tileTop(tile);
            int tFlags = textures.tileFlags(tile);
            shiftS = shiftScale(tFlags & 15);
            shiftT = shiftScale((tFlags >>> 10) & 15);
            invTw = 1.0f / tw;
            invTh = 1.0f / th;
        }
        int n = Math.min(MAX_VERTS, vertexCount);
        vertexBuf.clear();
        for (int i = 0; i < n; i++) {
            float u = textured ? (vs[i] * shiftS - tl) * invTw : 0.0f;
            float v = textured ? (vt[i] * shiftT - tt) * invTh : 0.0f;
            putVert(vx[i], vy[i], vz[i], vw[i], vr[i], vg[i], vb[i], va[i], u, v);
        }
        vertexBuf.flip();
        ctx.runSync(() -> {
            bindActiveSurface();
            applyRenderState(zBuffer, renderMode);
            if (textured) {
                bindTileTexture(tile, modes, textures);
            }
            int prog = bindCombinerProgram(cycleType, textured, renderMode, blendColor, fogColor, combinerColors);
            if (prog == 0) return;
            drawCurrentBuffer(n);
        });
    }

    @Override
    public boolean syncSurfaceToRdram(int colorAddress, byte[] rdram, int stride, int bytesPerPixel, int height) {
        if (closed) return false;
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
        if (closed || findSurfaceForVi(viOrigin) == null) return false;
        return ctx.callSyncBoolean(() -> {
            Surface s = findSurfaceForVi(viOrigin);
            if (s == null) return false;
            s.fbo.readArgb(destination, outWidth, outHeight, true);
            return true;
        });
    }

    private static float shiftScale(int shift) {
        return shift <= 10 ? (1.0f / (1 << shift)) : (float) (1 << (16 - shift));
    }

    @Override
    public String backendInfo() {
        return "OpenGL 3.3+ N64 RDP/VI (" + ctx.renderer() + ", " + internalScale + "x"
                + (antiAliasing ? ", MSAA" : "")
                + (widescreen ? ", 16:9" : "")
                + ", shaders=" + shaders.compiledCount()
                + ", cacheHits=" + shaders.diskCacheHits()
                + ", tex=" + texCache.size() + ")";
    }

    private void applyScissor(Surface s) {
        int scale = internalScale;
        int sx = Math.max(0, scissorMinX * scale);
        int sy = Math.max(0, (s.height - Math.min(s.height, scissorMaxY)) * scale);
        int sw = Math.max(1, (Math.min(s.width, scissorMaxX) - scissorMinX) * scale);
        int sh = Math.max(1, (Math.min(s.height, scissorMaxY) - scissorMinY) * scale);
        GL11.glEnable(GL11.GL_SCISSOR_TEST);
        GL11.glScissor(sx, sy, sw, sh);
    }

    private void applyRenderState(boolean zBuffer, int renderMode) {
        boolean zCompare = zBuffer && (renderMode & 16) != 0;
        boolean zUpdate = zBuffer && (renderMode & 32) != 0;
        if (zCompare || zUpdate) {
            GL11.glEnable(GL11.GL_DEPTH_TEST);
            GL11.glDepthFunc(zCompare ? GL11.GL_LEQUAL : GL11.GL_ALWAYS);
            GL11.glDepthMask(zUpdate);
        } else {
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDepthMask(false);
        }
        boolean blend = (renderMode & 0x4000) != 0;
        if (blend) {
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
        } else {
            GL11.glDisable(GL11.GL_BLEND);
        }
        GL11.glDisable(GL11.GL_CULL_FACE);
    }

    private void bindTileTexture(int tile, int modes, RdpTextures textures) {
        int tw = textures.tileWidth(tile);
        int th = textures.tileHeight(tile);
        long key = textures.tileCacheKey(tile, modes);
        long hash = textures.tileContentHash(tile, modes);
        boolean filter = textureFiltering || (modes & 0x2000) != 0;
        int texId = texCache.getOrUpload(key, tw, th, hash, filter, () -> {
            int needed = tw * th;
            if (texScratch.length < needed) texScratch = new int[needed];
            textures.decodeTileToArgb(tile, modes, texScratch);
            return texScratch;
        });
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
        int flags = textures.tileFlags(tile);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, mapWrap(flags));
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, mapWrap(flags >>> 10));
    }

    private static int mapWrap(int flags) {
        int mask = (flags >>> 4) & 15;
        if (mask == 0 || (flags & 512) != 0) return GL12.GL_CLAMP_TO_EDGE;
        return (flags & 256) != 0 ? GL30.GL_MIRRORED_REPEAT : GL11.GL_REPEAT;
    }

    private int bindCombinerProgram(int cycleType, boolean textured, int renderMode,
                                    int blendColor, int fogColor, int[] combinerColors) {
        String key = RdpShaderGen.stateKey(combineHigh, combineLow, cycleType, textured);
        int ch = combineHigh, cl = combineLow;
        int prog = shaders.getSpecializedOrUber(key, uberProgram, vertexSrc,
                () -> RdpShaderGen.specializedFragmentShader(ch, cl, cycleType, textured));
        boolean isUber = (prog == uberProgram);
        GL20.glUseProgram(prog);
        int locFb = GL20.glGetUniformLocation(prog, "uFbSize");
        if (locFb >= 0) GL20.glUniform2f(locFb, activeWidth, activeHeight);
        int locTex = GL20.glGetUniformLocation(prog, "uTex0");
        if (locTex >= 0) GL20.glUniform1i(locTex, 0);

        setRgbaUniform(prog, "uPrimColor", combinerColors[3]);
        setRgbaUniform(prog, "uEnvColor", combinerColors[5]);
        setRgbaUniform(prog, "uFogColor", fogColor);
        setRgbaUniform(prog, "uBlendColor", blendColor);
        int locLod = GL20.glGetUniformLocation(prog, "uPrimLodFrac");
        if (locLod >= 0) GL20.glUniform1f(locLod, (combinerColors[14] & 0xFF) / 255.0f);
        int locAc = GL20.glGetUniformLocation(prog, "uAlphaCompare");
        if (locAc >= 0) GL20.glUniform1i(locAc, (renderMode & 1) != 0 ? 1 : 0);
        int fogMode = (cycleType == 1 && (renderMode >>> 30) == 3)
                ? (((renderMode >>> 26) & 3) == 2 ? 1 : 2)
                : 0;
        int locFog = GL20.glGetUniformLocation(prog, "uFogMode");
        if (locFog >= 0) GL20.glUniform1i(locFog, fogMode);

        if (isUber) {
            int locT = GL20.glGetUniformLocation(prog, "uTextured");
            if (locT >= 0) GL20.glUniform1i(locT, textured ? 1 : 0);
            int locCt = GL20.glGetUniformLocation(prog, "uCycleType");
            if (locCt >= 0) GL20.glUniform1i(locCt, cycleType);
            setCycleUniforms(prog, false);
            setCycleUniforms(prog, true);
        }
        return prog;
    }

    private void setCycleUniforms(int prog, boolean last) {
        int a = (combineHigh >>> (last ? 5 : 20)) & 15;
        int b = (combineLow >>> (last ? 24 : 28)) & 15;
        int factor = (combineHigh >>> (last ? 0 : 15)) & 31;
        boolean alphaFactor = factor >= 7 && factor <= 12;
        int c = alphaFactor ? factor - 7 : Math.min(15, factor);
        int d = (combineLow >>> (last ? 6 : 15)) & 7;
        int aa = (last ? combineLow >>> 21 : combineHigh >>> 12) & 7;
        int ab = (combineLow >>> (last ? 3 : 12)) & 7;
        int ac = (last ? combineLow >>> 18 : combineHigh >>> 9) & 7;
        int ad = (combineLow >>> (last ? 0 : 9)) & 7;
        int lRgb = GL20.glGetUniformLocation(prog, last ? "uRgb1" : "uRgb0");
        if (lRgb >= 0) GL20.glUniform4i(lRgb, a, b, c, d);
        int lAlp = GL20.glGetUniformLocation(prog, last ? "uAlp1" : "uAlp0");
        if (lAlp >= 0) GL20.glUniform4i(lAlp, aa, ab, ac, ad);
        int lAf = GL20.glGetUniformLocation(prog, last ? "uAlphaFactor1" : "uAlphaFactor0");
        if (lAf >= 0) GL20.glUniform1i(lAf, alphaFactor ? 1 : 0);
    }

    private static void setRgbaUniform(int prog, String name, int rgba) {
        int loc = GL20.glGetUniformLocation(prog, name);
        if (loc >= 0) {
            GL20.glUniform4f(loc,
                    ((rgba >>> 24) & 0xFF) / 255.0f,
                    ((rgba >>> 16) & 0xFF) / 255.0f,
                    ((rgba >>> 8) & 0xFF) / 255.0f,
                    (rgba & 0xFF) / 255.0f);
        }
    }

    private void putQuad(float x0, float y0, float x1, float y1,
                         float r, float g, float b, float a,
                         float u0, float v0, float u1, float v1) {
        putVert(x0, y0, 0f, 1f, r, g, b, a, u0, v0);
        putVert(x1, y0, 0f, 1f, r, g, b, a, u1, v0);
        putVert(x0, y1, 0f, 1f, r, g, b, a, u0, v1);
        putVert(x1, y0, 0f, 1f, r, g, b, a, u1, v0);
        putVert(x1, y1, 0f, 1f, r, g, b, a, u1, v1);
        putVert(x0, y1, 0f, 1f, r, g, b, a, u0, v1);
    }

    private void putVert(float x, float y, float z, float w,
                         float r, float g, float b, float a,
                         float u, float v) {
        vertexBuf.put(x).put(y).put(z).put(w).put(r).put(g).put(b).put(a).put(u).put(v);
    }

    private void drawCurrentBuffer(int count) {
        GL30.glBindVertexArray(vao);
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, 0, vertexBuf);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, count);
        GL30.glBindVertexArray(0);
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
        surfaces.put(addr, s);
        return s;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            ctx.runSync(() -> {
                for (Surface s : surfaces.values()) s.fbo.close();
                surfaces.clear();
                texCache.clear();
                shaders.close();
                GL15.glDeleteBuffers(vbo);
                GL30.glDeleteVertexArrays(vao);
            });
            ctx.close();
        } catch (Throwable ignored) { }
    }
}
