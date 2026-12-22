package org.example.touemu.ui.gl;

import org.example.touemu.nds.DsGlBackend;
import org.example.touemu.nds.DsShaderGen;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.nio.FloatBuffer;

/**
 * OpenGL 3.3 Core backend for Nintendo DS 3D Geometry/Rasterizer engine.
 * Supports 1x/2x internal resolution, 4x MSAA, texture filtering, all 7 DS texture formats
 * via {@link GlTextureCache}, alpha test/blending, depth test/equal, and depth fog.
 */
public final class NdsGlBackend implements DsGlBackend {
    private static final int WIDTH = 256;
    private static final int HEIGHT = 192;
    private static final int FLOATS_PER_VERTEX = 10; // x, y, z, invW, r, g, b, a, s/w, t/w
    private static final int MAX_BATCH_TRIS = 512;
    private static final int MAX_BATCH_VERTS = MAX_BATCH_TRIS * 3;

    private final GlContext ctx;
    private final GlShaderLibrary shaders;
    private final GlTextureCache texCache = new GlTextureCache(512);
    private final GlFramebuffer fbo;
    private final int program;
    private final int vao;
    private final int vbo;
    private final int locTex0;
    private final int locTextured;
    private final int locPolyMode;
    private final int locPolyAlpha;
    private final int locAlphaTest;
    private final int locAlphaRef;
    private final int locFogEnabled;
    private final int locFogColor;
    private final int locFogStart;
    private final int locFogScale;

    private final FloatBuffer vertexBuf = BufferUtils.createFloatBuffer(MAX_BATCH_VERTS * FLOATS_PER_VERTEX);
    private final float[] batchData = new float[MAX_BATCH_VERTS * FLOATS_PER_VERTEX];
    private int[] texScratch = new int[256 * 256];

    // Caller-side triangle batch state (flushed to TouEmu-GL thread on state change or finishFrame)
    private int batchVerts;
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
        int[] handles = new int[13]; // program, vao, vbo, 10 uniform locations
        ctx.runSync(() -> {
            GlShaderLibrary lib = new GlShaderLibrary(ctx, "nds");
            int prog = lib.compileOrLoad("ds3d_main", DsShaderGen.vertexShader(), DsShaderGen.fragmentShader());
            if (prog == 0) {
                lib.close();
                throw new IllegalStateException("Falha ao compilar shader 3D do Nintendo DS.");
            }
            GlFramebuffer createdFbo = new GlFramebuffer(WIDTH, HEIGHT, internalScale, antiAliasing);

            int genVao = GL30.glGenVertexArrays();
            int genVbo = GL15.glGenBuffers();
            GL30.glBindVertexArray(genVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, genVbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, (long) MAX_BATCH_VERTS * FLOATS_PER_VERTEX * Float.BYTES, GL15.GL_STREAM_DRAW);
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
            handles[0] = prog;
            handles[1] = genVao;
            handles[2] = genVbo;
            handles[3] = GL20.glGetUniformLocation(prog, "uTex0");
            handles[4] = GL20.glGetUniformLocation(prog, "uTextured");
            handles[5] = GL20.glGetUniformLocation(prog, "uPolyMode");
            handles[6] = GL20.glGetUniformLocation(prog, "uPolyAlpha");
            handles[7] = GL20.glGetUniformLocation(prog, "uAlphaTest");
            handles[8] = GL20.glGetUniformLocation(prog, "uAlphaRef");
            handles[9] = GL20.glGetUniformLocation(prog, "uFogEnabled");
            handles[10] = GL20.glGetUniformLocation(prog, "uFogColor");
            handles[11] = GL20.glGetUniformLocation(prog, "uFogStart");
            handles[12] = GL20.glGetUniformLocation(prog, "uFogScale");
        });
        this.shaders = libBox[0];
        this.fbo = fboBox[0];
        this.program = handles[0];
        this.vao = handles[1];
        this.vbo = handles[2];
        this.locTex0 = handles[3];
        this.locTextured = handles[4];
        this.locPolyMode = handles[5];
        this.locPolyAlpha = handles[6];
        this.locAlphaTest = handles[7];
        this.locAlphaRef = handles[8];
        this.locFogEnabled = handles[9];
        this.locFogColor = handles[10];
        this.locFogStart = handles[11];
        this.locFogScale = handles[12];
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
        ctx.runSync(() -> {
            texCache.clear();
            clearOnGlThread(0, 1.0f);
        });
    }

    @Override
    public void setQuality(int internalScale, boolean textureFiltering, boolean antiAliasing) {
        if (closed) return;
        this.internalScale = Math.max(1, Math.min(2, internalScale));
        this.textureFiltering = textureFiltering;
        this.antiAliasing = antiAliasing;
        ctx.runSync(() -> fbo.resize(WIDTH, HEIGHT, this.internalScale, this.antiAliasing));
    }

    @Override
    public void clear(int clearArgb, float clearDepthNdc) {
        if (closed) return;
        batchVerts = 0;
        bDecoder = null;
        ctx.runSync(() -> clearOnGlThread(clearArgb, clearDepthNdc));
    }

    private void clearOnGlThread(int clearArgb, float clearDepthNdc) {
        fbo.bindForDraw();
        if (clearArgb == 0) {
            GL11.glClearColor(0f, 0f, 0f, 0f);
        } else {
            GL11.glClearColor(
                    ((clearArgb >>> 16) & 0xFF) / 255.0f,
                    ((clearArgb >>> 8) & 0xFF) / 255.0f,
                    (clearArgb & 0xFF) / 255.0f,
                    1.0f);
        }
        double depth01 = Math.max(0.0, Math.min(1.0, (clearDepthNdc + 1.0) * 0.5));
        GL11.glClearDepth(depth01);
        GL11.glDepthMask(true);
        GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);
    }

    @Override
    public void drawTriangle(float ax, float ay, float az, float aw, float as, float at, int aColor,
                             float bx, float by, float bz, float bw, float bs, float bt, int bColor,
                             float cx, float cy, float cz, float cw, float cs, float ct, int cColor,
                             int attributes, int texParam, int palParam, int disp3dcnt,
                             int alphaRef, int fogColor, int fogOffset, int fogShift,
                             long texContentHash, TextureDecoder decoder) {
        if (closed) return;
        if (batchVerts > 0 && (batchVerts + 3 > MAX_BATCH_VERTS
                || attributes != bAttributes
                || texParam != bTexParam
                || palParam != bPalParam
                || disp3dcnt != bDisp3dcnt
                || alphaRef != bAlphaRef
                || texContentHash != bTexHash
                || fogColor != bFogColor
                || fogOffset != bFogOffset
                || fogShift != bFogShift)) {
            flushBatch();
        }
        if (batchVerts == 0) {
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
        int format = (texParam >>> 26) & 7;
        float invTexW = 1.0f;
        float invTexH = 1.0f;
        if (format != 0) {
            invTexW = 1.0f / (8 << ((texParam >>> 20) & 7));
            invTexH = 1.0f / (8 << ((texParam >>> 23) & 7));
        }
        float invAw = 1.0f / Math.max(aw, 1e-5f);
        float invBw = 1.0f / Math.max(bw, 1e-5f);
        float invCw = 1.0f / Math.max(cw, 1e-5f);
        appendBatchVert(ax, ay, az, invAw, aColor, as * invTexW * invAw, at * invTexH * invAw);
        appendBatchVert(bx, by, bz, invBw, bColor, bs * invTexW * invBw, bt * invTexH * invBw);
        appendBatchVert(cx, cy, cz, invCw, cColor, cs * invTexW * invCw, ct * invTexH * invCw);
    }

    private void appendBatchVert(float x, float y, float z, float invW, int argb, float u, float v) {
        int o = batchVerts * FLOATS_PER_VERTEX;
        batchData[o]     = x;
        batchData[o + 1] = y;
        batchData[o + 2] = z;
        batchData[o + 3] = invW;
        batchData[o + 4] = ((argb >>> 16) & 255) / 255.0f;
        batchData[o + 5] = ((argb >>> 8) & 255) / 255.0f;
        batchData[o + 6] = (argb & 255) / 255.0f;
        batchData[o + 7] = 1.0f;
        batchData[o + 8] = u;
        batchData[o + 9] = v;
        batchVerts++;
    }

    private void flushBatch() {
        final int verts = batchVerts;
        if (verts == 0) return;
        batchVerts = 0;
        ctx.runSync(() -> drawBatchOnGlThread(verts));
    }

    private void drawBatchOnGlThread(int verts) {
        fbo.bindForDraw();

        int attributes = bAttributes;
        int texParam = bTexParam;
        int palParam = bPalParam;
        int disp3dcnt = bDisp3dcnt;
        int alphaRef = bAlphaRef;
        int fogColor = bFogColor;
        int fogOffset = bFogOffset;
        int fogShift = bFogShift;
        long texContentHash = bTexHash;
        TextureDecoder decoder = bDecoder;

        int polyAlpha = (attributes >>> 16) & 31;
        boolean translucent = polyAlpha > 0 && polyAlpha < 31;
        boolean alphaBlend = (disp3dcnt & 8) != 0;
        boolean alphaTest = (disp3dcnt & 4) != 0;
        boolean writeDepth = !translucent || (attributes & 0x800) != 0;
        boolean depthEqual = (attributes & 0x4000) != 0;
        boolean fogEnabled = (disp3dcnt & 0x80) != 0 && (attributes & 0x8000) != 0;
        int format = (texParam >>> 26) & 7;

        GL11.glEnable(GL11.GL_DEPTH_TEST);
        GL11.glDepthFunc(depthEqual ? GL11.GL_EQUAL : GL11.GL_LEQUAL);
        GL11.glDepthMask(writeDepth);
        GL11.glDisable(GL11.GL_CULL_FACE); // Culling already performed accurately in DsGeometry

        if (alphaBlend && (translucent || format == 1 || format == 6)) {
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
        } else {
            GL11.glDisable(GL11.GL_BLEND);
        }

        if (format != 0 && decoder != null) {
            int texW = 8 << ((texParam >>> 20) & 7);
            int texH = 8 << ((texParam >>> 23) & 7);
            int texBase = (texParam & 65535) << 3;
            boolean transparent0 = (texParam & (1 << 29)) != 0;
            int palBase = palParam * (format == 2 ? 8 : 16);
            long key = (((long) texBase) << 28) ^ (((long) palBase) << 12) ^ (((long) format) << 8)
                    ^ (texW ^ (texH << 4)) ^ (transparent0 ? 1L << 60 : 0L);
            int texId = texCache.getOrUpload(key, texW, texH, texContentHash, textureFiltering, () -> {
                int needed = texW * texH;
                if (texScratch.length < needed) texScratch = new int[needed];
                decoder.decode(format, texW, texH, texBase, palBase, transparent0, texScratch);
                return texScratch;
            });
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, mapWrap(texParam >>> 16));
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, mapWrap(texParam >>> 17));
        }

        GL20.glUseProgram(program);
        if (locTex0 >= 0) GL20.glUniform1i(locTex0, 0);
        if (locTextured >= 0) GL20.glUniform1i(locTextured, format != 0 ? 1 : 0);
        if (locPolyMode >= 0) GL20.glUniform1i(locPolyMode, (attributes >>> 4) & 3);
        if (locPolyAlpha >= 0) GL20.glUniform1f(locPolyAlpha, (polyAlpha == 0 ? 31 : polyAlpha) / 31.0f);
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

        vertexBuf.clear();
        vertexBuf.put(batchData, 0, verts * FLOATS_PER_VERTEX);
        vertexBuf.flip();

        GL30.glBindVertexArray(vao);
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, 0, vertexBuf);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, verts);
        GL30.glBindVertexArray(0);
    }

    @Override
    public void finishFrame(int[] frontBuffer) {
        if (closed) return;
        final int pending = batchVerts;
        batchVerts = 0;
        ctx.runSync(() -> {
            if (pending > 0) {
                drawBatchOnGlThread(pending);
            }
            fbo.readPixelsTopDownArgb(frontBuffer);
        });
        bDecoder = null;
        for (int i = 0; i < frontBuffer.length; i++) {
            if ((frontBuffer[i] >>> 24) == 0) {
                frontBuffer[i] = 0;
            }
        }
    }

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
                GL15.glDeleteBuffers(vbo);
                GL30.glDeleteVertexArrays(vao);
            });
            ctx.close();
        } catch (Throwable ignored) { }
    }
}
