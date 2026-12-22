package org.example.touemu.ui.gl;

import org.example.touemu.n3ds.Pica200GlBackend;
import org.example.touemu.n3ds.Pica200Gpu;
import org.example.touemu.n3ds.PicaShaderGen;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.nio.FloatBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * OpenGL 3.3 Core backend for Nintendo 3DS DMP PICA200 GPU.
 * Implements cached GPU framebuffers keyed by PICA color address, 6-stage TEV GLSL shaders
 * (immediate uber-shader + async specialized shaders cached on disk), Morton 8×8 texture cache,
 * GPU-to-GPU DisplayTransfer, and GLSL Stereoscopic 3D (Off / Anaglyph / Side-by-Side) composition.
 */
public final class N3dsGlBackend implements Pica200GlBackend {
    private static final int MAX_VERTS = 4096;
    private static final int FLOATS_PER_VERTEX = 10; // x, y, z, w, r, g, b, a, u, v
    private static final int MAX_SURFACES = 16;

    private static final class Surface {
        final GlFramebuffer fbo;
        int width;
        int height;

        Surface(int w, int h, int scale, boolean msaa) {
            this.width = w;
            this.height = h;
            this.fbo = new GlFramebuffer(w, h, scale, msaa);
        }
    }

    private final GlContext ctx;
    private final GlShaderLibrary shaders;
    private final GlTextureCache texCache = new GlTextureCache(512);
    private final Map<Integer, Surface> surfaces = new ConcurrentHashMap<>();
    private final GlFramebuffer presentTopFbo;
    private final GlFramebuffer presentBotFbo;

    private final int vao;
    private final int vbo;
    private final int quadVao;
    private final int quadVbo;
    private final FloatBuffer vertexBuf = BufferUtils.createFloatBuffer(MAX_VERTS * FLOATS_PER_VERTEX);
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
        int[] handles = new int[7]; // uber, blit, stereo, vao, vbo, quadVao, quadVbo
        ctx.runSync(() -> {
            GlShaderLibrary lib = new GlShaderLibrary(ctx, "3ds");
            int uber = lib.compileOrLoad("pica_uber", vertexSrc, PicaShaderGen.uberFragmentShader());
            String blitVs = PicaShaderGen.blitVertexShader();
            int blit = lib.compileOrLoad("pica_blit", blitVs, PicaShaderGen.blitFragmentShader());
            int stereo = lib.compileOrLoad("pica_stereo", blitVs, PicaShaderGen.stereoFragmentShader());

            GlFramebuffer topFbo = new GlFramebuffer(400, 240, 1, false);
            GlFramebuffer botFbo = new GlFramebuffer(320, 240, 1, false);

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
            handles[0] = uber;
            handles[1] = blit;
            handles[2] = stereo;
            handles[3] = genVao;
            handles[4] = genVbo;
            handles[5] = genQuadVao;
            handles[6] = genQuadVbo;
        });
        this.shaders = libBox[0];
        this.presentTopFbo = fboBox[0];
        this.presentBotFbo = fboBox[1];
        this.uberProgram = handles[0];
        this.blitProgram = handles[1];
        this.stereoProgram = handles[2];
        this.vao = handles[3];
        this.vbo = handles[4];
        this.quadVao = handles[5];
        this.quadVbo = handles[6];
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
        ctx.runSync(() -> {
            for (Surface s : surfaces.values()) {
                s.fbo.close();
            }
            surfaces.clear();
            texCache.clear();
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
        return !closed && colorAddr != 0 && surfaces.containsKey(colorAddr);
    }

    @Override
    public void clearSurface(int colorAddr, int width, int height, int clearArgb, boolean clearDepth) {
        if (closed || colorAddr == 0) return;
        ctx.runSync(() -> {
            Surface s = getOrCreateSurface(colorAddr, Math.max(1, width), Math.max(1, height));
            s.fbo.bindForDraw();
            float a = ((clearArgb >>> 24) & 0xFF) / 255.0f;
            float r = ((clearArgb >>> 16) & 0xFF) / 255.0f;
            float g = ((clearArgb >>> 8) & 0xFF) / 255.0f;
            float b = (clearArgb & 0xFF) / 255.0f;
            GL11.glClearColor(r, g, b, a);
            GL11.glClearDepth(1.0);
            GL11.glDepthMask(true);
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
        vertexBuf.clear();
        for (int i = 0; i < n; i++) {
            vertexBuf.put(vx[i]).put(vy[i]).put(vz[i]).put(vw[i]);
            vertexBuf.put(vr[i]).put(vg[i]).put(vb[i]).put(va[i]);
            vertexBuf.put(vu[i]).put(vv[i]);
        }
        vertexBuf.flip();
        ctx.runSync(() -> drawPrimitivesOnGlThread(colorAddr, fbW, fbH, primMode, n, picaRegs, gpu));
    }

    private void drawPrimitivesOnGlThread(int colorAddr, int fbW, int fbH, int primMode, int n,
                                          int[] picaRegs, Pica200Gpu gpu) {
        Surface s = getOrCreateSurface(colorAddr, fbW, fbH);
        s.fbo.bindForDraw();

        // Depth & blend state
        int depthReg = picaRegs[0x107];
        boolean depthTest = (depthReg & 1) != 0;
        boolean depthWrite = (depthReg & (1 << 12)) != 0;
        int depthFunc = (depthReg >>> 4) & 7;
        if (depthTest) {
            GL11.glEnable(GL11.GL_DEPTH_TEST);
            GL11.glDepthFunc(mapDepthFunc(depthFunc));
            GL11.glDepthMask(depthWrite);
        } else {
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDepthMask(false);
        }
        boolean alphaBlend = (picaRegs[0x101] & 0x100) != 0;
        if (alphaBlend) {
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
        } else {
            GL11.glDisable(GL11.GL_BLEND);
        }
        GL11.glDisable(GL11.GL_CULL_FACE);

        // Texture unit 0 (Morton 8×8 cached)
        boolean tex0On = (picaRegs[0x080] & 1) != 0 && picaRegs[0x085] != 0;
        if (tex0On) {
            int texAddr = gpu.tex0VirtualAddress();
            int texW = Math.max(1, (picaRegs[0x082] >>> 16) & 0x7FF);
            int texH = Math.max(1, picaRegs[0x082] & 0x7FF);
            int texFmt = picaRegs[0x08E] & 0xF;
            long key = (((long) texAddr) << 24) ^ (((long) texW) << 12) ^ texH ^ ((long) texFmt << 56);
            long contentHash = gpu.textureContentHash(texAddr, texW, texH, texFmt);
            int texId = texCache.getOrUpload(key, texW, texH, contentHash, textureFiltering, () -> {
                int needed = texW * texH;
                if (texScratch.length < needed) texScratch = new int[needed];
                gpu.decodeTextureMortonToArgb(texAddr, texW, texH, texFmt, texScratch);
                return texScratch;
            });
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
        }

        // Shader selection: specialized (disk/async cached) or immediate uber-shader
        String stateKey = PicaShaderGen.stateKey(picaRegs);
        int prog = shaders.getSpecializedOrUber(stateKey, uberProgram, vertexSrc,
                () -> PicaShaderGen.specializedFragmentShader(picaRegs));
        boolean isUber = (prog == uberProgram);
        GL20.glUseProgram(prog);
        int locFb = GL20.glGetUniformLocation(prog, "uFbSize");
        if (locFb >= 0) GL20.glUniform2f(locFb, fbW, fbH);
        int locTex = GL20.glGetUniformLocation(prog, "uTex0");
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
        int locConst = GL20.glGetUniformLocation(prog, "uTevConst");
        if (locConst >= 0) GL20.glUniform4fv(locConst, tevConstUniform);
        if (isUber) {
            int locTexOn = GL20.glGetUniformLocation(prog, "uTex0Enabled");
            if (locTexOn >= 0) GL20.glUniform1i(locTexOn, tex0On ? 1 : 0);
            int locSrc = GL20.glGetUniformLocation(prog, "uTevSrc");
            if (locSrc >= 0) GL20.glUniform4iv(locSrc, tevSrcUniform);
        }

        GL30.glBindVertexArray(vao);
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, 0, vertexBuf);
        int glMode = switch (primMode) {
            case 1 -> GL11.GL_TRIANGLE_STRIP;
            case 2 -> GL11.GL_TRIANGLE_FAN;
            default -> GL11.GL_TRIANGLES;
        };
        GL11.glDrawArrays(glMode, 0, n);
        GL30.glBindVertexArray(0);
    }

    @Override
    public boolean displayTransfer(int inAddr, int outAddr, int inW, int inH, int outW, int outH, boolean flipY) {
        if (closed || !surfaces.containsKey(inAddr)) return false;
        return ctx.callSyncBoolean(() -> {
            Surface src = surfaces.get(inAddr);
            if (src == null) return false;
            int srcTex = src.fbo.resolveToColorTexture();
            Surface dst = getOrCreateSurface(outAddr, Math.max(1, outW), Math.max(1, outH));
            dst.fbo.bindForDraw();
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDisable(GL11.GL_BLEND);
            GL11.glDisable(GL11.GL_CULL_FACE);

            GL20.glUseProgram(blitProgram);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, srcTex);
            int locTex = GL20.glGetUniformLocation(blitProgram, "uTex");
            if (locTex >= 0) GL20.glUniform1i(locTex, 0);
            int locFlip = GL20.glGetUniformLocation(blitProgram, "uFlipY");
            if (locFlip >= 0) GL20.glUniform1i(locFlip, flipY ? 1 : 0);

            GL30.glBindVertexArray(quadVao);
            GL11.glDrawArrays(GL11.GL_TRIANGLE_STRIP, 0, 4);
            GL30.glBindVertexArray(0);
            return true;
        });
    }

    @Override
    public int presentScreens(int[] outArgb, int outWidth,
                              int topLeftAddr, int topRightAddr, int botAddr, int stereoModeOrdinal) {
        if (closed) return 0;
        if (!surfaces.containsKey(topLeftAddr) && !surfaces.containsKey(botAddr)) return 0;
        int[] maskOut = new int[1];
        ctx.runSync(() -> {
            int mask = 0;
            Surface topL = surfaces.get(topLeftAddr);
            Surface topR = topRightAddr != 0 ? surfaces.get(topRightAddr) : null;
            Surface bot = surfaces.get(botAddr);
            if (topL == null && bot == null) return;

            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDisable(GL11.GL_BLEND);
            GL11.glDisable(GL11.GL_CULL_FACE);

            if (topL != null) {
                int texL = topL.fbo.resolveToColorTexture();
                int texR = topR != null ? topR.fbo.resolveToColorTexture() : 0;
                presentTopFbo.bindForDraw();
                GL20.glUseProgram(stereoProgram);
                GL13.glActiveTexture(GL13.GL_TEXTURE0);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, texL);
                int locL = GL20.glGetUniformLocation(stereoProgram, "uLeftTex");
                if (locL >= 0) GL20.glUniform1i(locL, 0);
                if (texR != 0) {
                    GL13.glActiveTexture(GL13.GL_TEXTURE1);
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, texR);
                }
                int locR = GL20.glGetUniformLocation(stereoProgram, "uRightTex");
                if (locR >= 0) GL20.glUniform1i(locR, 1);
                int locMode = GL20.glGetUniformLocation(stereoProgram, "uStereoMode");
                if (locMode >= 0) GL20.glUniform1i(locMode, stereoModeOrdinal);
                int locHasR = GL20.glGetUniformLocation(stereoProgram, "uHasRight");
                if (locHasR >= 0) GL20.glUniform1i(locHasR, texR != 0 ? 1 : 0);
                boolean rotate = topL.width == 240 && topL.height >= 400;
                int locRot = GL20.glGetUniformLocation(stereoProgram, "uRotate");
                if (locRot >= 0) GL20.glUniform1i(locRot, rotate ? 1 : 0);

                GL30.glBindVertexArray(quadVao);
                GL11.glDrawArrays(GL11.GL_TRIANGLE_STRIP, 0, 4);
                GL30.glBindVertexArray(0);

                presentTopFbo.readPixelsTopDownArgb(topScratch);
                for (int y = 0; y < 240; y++) {
                    System.arraycopy(topScratch, y * 400, outArgb, y * outWidth, 400);
                }
                mask |= 1;
            }

            if (bot != null) {
                int texB = bot.fbo.resolveToColorTexture();
                presentBotFbo.bindForDraw();
                GL20.glUseProgram(stereoProgram);
                GL13.glActiveTexture(GL13.GL_TEXTURE0);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, texB);
                int locL = GL20.glGetUniformLocation(stereoProgram, "uLeftTex");
                if (locL >= 0) GL20.glUniform1i(locL, 0);
                int locMode = GL20.glGetUniformLocation(stereoProgram, "uStereoMode");
                if (locMode >= 0) GL20.glUniform1i(locMode, 0);
                int locHasR = GL20.glGetUniformLocation(stereoProgram, "uHasRight");
                if (locHasR >= 0) GL20.glUniform1i(locHasR, 0);
                boolean rotate = bot.width == 240 && bot.height >= 320;
                int locRot = GL20.glGetUniformLocation(stereoProgram, "uRotate");
                if (locRot >= 0) GL20.glUniform1i(locRot, rotate ? 1 : 0);

                GL30.glBindVertexArray(quadVao);
                GL11.glDrawArrays(GL11.GL_TRIANGLE_STRIP, 0, 4);
                GL30.glBindVertexArray(0);

                presentBotFbo.readPixelsTopDownArgb(botScratch);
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
        s = new Surface(w, h, internalScale, antiAliasing);
        surfaces.put(addr, s);
        return s;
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
                GL15.glDeleteBuffers(vbo);
                GL30.glDeleteVertexArrays(vao);
                GL15.glDeleteBuffers(quadVbo);
                GL30.glDeleteVertexArrays(quadVao);
            });
            ctx.close();
        } catch (Throwable ignored) { }
    }
}
