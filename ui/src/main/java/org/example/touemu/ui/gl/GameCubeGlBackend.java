package org.example.touemu.ui.gl;

import org.example.touemu.core.ShaderDiskCache;
import org.example.touemu.gamecube.FlipperGlBackend;
import org.example.touemu.gamecube.FlipperGpu;
import org.example.touemu.gamecube.FlipperShaderGen;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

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

    private final GlContext context;
    private final boolean ownsContext;
    private final GlShaderLibrary shaders;
    private final GlFramebuffer framebuffer = new GlFramebuffer();
    private final GlTextureCache textureCache = new GlTextureCache(512);

    private final int uberProgram;
    private final int vao;
    private final int vbo;
    private final FloatBuffer vertexBuf = ByteBuffer
            .allocateDirect(MAX_TRIANGLES * 3 * FLOATS_PER_VERTEX * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer();

    private final int[] colEnvScratch = new int[16];
    private final int[] alpEnvScratch = new int[16];
    private final int[] trefScratch = new int[16];
    private final float[] tevRegFloat = new float[16];
    private int[] texDecodeScratch = new int[256 * 256];

    private volatile int internalScale = 1;
    private volatile boolean textureFiltering = false;
    private volatile boolean antiAliasing = false;
    private volatile boolean closed;

    public GameCubeGlBackend(GlContext context, boolean ownsContext, ShaderDiskCache diskCache) {
        this.context = context;
        this.ownsContext = ownsContext;
        GlShaderLibrary[] libBox = new GlShaderLibrary[1];
        int[] handles = new int[3]; // uberProgram, vao, vbo
        context.runSync(() -> {
            GlShaderLibrary lib = new GlShaderLibrary(context, diskCache);
            int uber = lib.getOrCompileSync("gc", "tev_uber_v1",
                    FlipperShaderGen.VERTEX_SHADER, FlipperShaderGen.UBER_FRAGMENT_SHADER);
            if (uber == 0) {
                lib.close();
                throw new IllegalStateException("Falha ao compilar uber-shader TEV do GameCube.");
            }
            int genVao = GL30.glGenVertexArrays();
            int genVbo = GL15.glGenBuffers();
            GL30.glBindVertexArray(genVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, genVbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, (long) MAX_TRIANGLES * 3 * FLOATS_PER_VERTEX * 4, GL15.GL_STREAM_DRAW);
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
            handles[0] = uber;
            handles[1] = genVao;
            handles[2] = genVbo;
        });
        this.shaders = libBox[0];
        this.uberProgram = handles[0];
        this.vao = handles[1];
        this.vbo = handles[2];
        clearEfb(0xFF000000, 0x00FF_FFFF);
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
        context.runSync(() -> {
            textureCache.clear();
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
        context.runSync(() -> clearEfbOnGlThread(clearArgb, clearZ));
    }

    private void clearEfbOnGlThread(int clearArgb, int clearZ) {
        framebuffer.ensureSize(FlipperGpu.EFB_WIDTH * internalScale, FlipperGpu.EFB_HEIGHT * internalScale, antiAliasing);
        framebuffer.bindForDraw();
        float a = ((clearArgb >>> 24) & 0xFF) / 255.0f;
        float r = ((clearArgb >>> 16) & 0xFF) / 255.0f;
        float g = ((clearArgb >>> 8) & 0xFF) / 255.0f;
        float b = (clearArgb & 0xFF) / 255.0f;
        GL11.glDepthMask(true);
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
        vertexBuf.clear();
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
        vertexBuf.flip();
        final int finalVerts = vertsWritten;
        context.runSync(() -> drawPrimitiveOnGlThread(finalVerts, bpRegs, tevRegArgb, gpu));
    }

    private void drawPrimitiveOnGlThread(int vertsWritten, int[] bpRegs, int[] tevRegArgb, FlipperGpu gpu) {
        framebuffer.ensureSize(FlipperGpu.EFB_WIDTH * internalScale, FlipperGpu.EFB_HEIGHT * internalScale, antiAliasing);
        framebuffer.bindForDraw();

        // Depth & blend state from Flipper BP registers (0x40, 0x41)
        int zMode = bpRegs[0x40];
        boolean zEnable = (zMode & 1) != 0;
        if (zEnable) {
            GL11.glEnable(GL11.GL_DEPTH_TEST);
            GL11.glDepthFunc(mapDepthFunc((zMode >>> 1) & 7));
            GL11.glDepthMask((zMode & 16) != 0);
        } else {
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDepthMask(false);
        }
        if ((bpRegs[0x41] & 1) != 0) {
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
        } else {
            GL11.glDisable(GL11.GL_BLEND);
        }
        GL11.glDisable(GL11.GL_CULL_FACE);

        // Bind active Flipper texture maps (TX0..TX3)
        int numStages = Math.max(1, Math.min(16, ((bpRegs[0xF6] >>> 10) & 0xF) + 1));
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

        // Select specialized cached shader or immediate uber-shader (zero stutter on first encounter)
        String key = FlipperShaderGen.stateKey(numStages, bpRegs, texPresentMask);
        final int stagesCopy = numStages;
        final int[] colCopy = colEnvScratch.clone();
        final int[] alpCopy = alpEnvScratch.clone();
        final int[] trefCopy = trefScratch.clone();
        final int texMaskCopy = texPresentMask;
        int prog = shaders.getSpecializedOrFallback("gc", key, uberProgram, FlipperShaderGen.VERTEX_SHADER,
                () -> FlipperShaderGen.generateSpecializedFragment(stagesCopy, colCopy, alpCopy, trefCopy, texMaskCopy));

        GL20.glUseProgram(prog);
        for (int r = 0; r < 4; r++) {
            int argb = tevRegArgb[r];
            tevRegFloat[r * 4] = ((argb >>> 16) & 0xFF) / 255.0f;
            tevRegFloat[r * 4 + 1] = ((argb >>> 8) & 0xFF) / 255.0f;
            tevRegFloat[r * 4 + 2] = (argb & 0xFF) / 255.0f;
            tevRegFloat[r * 4 + 3] = ((argb >>> 24) & 0xFF) / 255.0f;
        }
        int locTevReg = GL20.glGetUniformLocation(prog, "uTevReg");
        if (locTevReg >= 0) GL20.glUniform4fv(locTevReg, tevRegFloat);
        for (int m = 0; m < 4; m++) {
            int loc = GL20.glGetUniformLocation(prog, "uTex" + m);
            if (loc >= 0) GL20.glUniform1i(loc, m);
        }
        if (prog == uberProgram) {
            GL20.glUniform1i(GL20.glGetUniformLocation(prog, "uNumStages"), numStages);
            GL20.glUniform1iv(GL20.glGetUniformLocation(prog, "uColEnv"), colEnvScratch);
            GL20.glUniform1iv(GL20.glGetUniformLocation(prog, "uAlpEnv"), alpEnvScratch);
            GL20.glUniform1iv(GL20.glGetUniformLocation(prog, "uTref"), trefScratch);
            GL20.glUniform1i(GL20.glGetUniformLocation(prog, "uTexPresent"), texPresentMask);
        }

        GL30.glBindVertexArray(vao);
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, 0L, vertexBuf);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, vertsWritten);
        GL30.glBindVertexArray(0);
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
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + map);
        int texId = textureCache.lookup(key, w, h, hash);
        if (texId != 0) {
            textureCache.updateFilter(texId, textureFiltering);
            return true;
        }
        int needed = w * h;
        if (texDecodeScratch.length < needed) {
            texDecodeScratch = new int[needed];
        }
        if (gpu.decodeTextureToArgb(map, texDecodeScratch) == 0) return false;
        textureCache.uploadArgb(key, w, h, hash, texDecodeScratch, textureFiltering, GL11.GL_REPEAT, GL11.GL_REPEAT);
        return true;
    }

    private void putVert(float[] vx, float[] vy, float[] vz, int[] vcol, float[] vu, float[] vv, int idx) {
        int c = vcol[idx];
        vertexBuf.put(vx[idx]).put(vy[idx]).put(vz[idx]);
        vertexBuf.put(((c >>> 16) & 0xFF) / 255.0f)
                .put(((c >>> 8) & 0xFF) / 255.0f)
                .put((c & 0xFF) / 255.0f)
                .put(((c >>> 24) & 0xFF) / 255.0f);
        vertexBuf.put(vu[idx]).put(vv[idx]);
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
    }

    @Override
    public int specializedShaderCount() {
        return Math.max(0, shaders.cachedProgramCount() - 1);
    }

    @Override
    public long textureCacheHits() {
        return textureCache.hits();
    }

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
                GL15.glDeleteBuffers(vbo);
                textureCache.close();
                framebuffer.close();
                shaders.close();
            });
            if (ownsContext) context.close();
        } catch (Throwable ignored) { }
    }
}
