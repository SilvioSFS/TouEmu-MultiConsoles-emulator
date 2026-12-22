package org.example.touemu.ui.gl;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

/**
 * Reusable OpenGL 3.3 Core offscreen framebuffer supporting internal resolution scaling (1x/2x),
 * optional MSAA (4x multisample renderbuffer resolved via {@code glBlitFramebuffer}), and fast
 * zero-swizzle BGRA -> ARGB8888 readback into Java {@code int[]}.
 */
public final class GlFramebuffer implements AutoCloseable {
    private int fbo;
    private int colorTex;
    private int depthRbo;

    // Optional MSAA render target (resolved to fbo on readback)
    private int msaaFbo;
    private int msaaColorRbo;
    private int msaaDepthRbo;
    private int msaaSamples;

    // Optional downscale resolve FBO when internalScale > 1 and caller needs native-sized readback
    private int resolveFbo;
    private int resolveTex;
    private int resolveW;
    private int resolveH;

    private int width;
    private int height;
    private int nativeWidth;
    private int nativeHeight;
    private IntBuffer readbackBuf;

    public GlFramebuffer() {}

    public GlFramebuffer(int nativeW, int nativeH, int scale, boolean msaa) {
        resize(nativeW, nativeH, scale, msaa);
    }

    public int width() { return width; }
    public int height() { return height; }
    public int nativeWidth() { return nativeWidth; }
    public int nativeHeight() { return nativeHeight; }
    public int colorTexture() { return colorTex; }
    public boolean isMsaa() { return msaaFbo != 0; }

    public void resize(int nativeW, int nativeH, int scale, boolean msaa) {
        this.nativeWidth = Math.max(1, nativeW);
        this.nativeHeight = Math.max(1, nativeH);
        int s = Math.max(1, Math.min(4, scale));
        ensureSize(this.nativeWidth * s, this.nativeHeight * s, msaa);
    }

    public int resolveToColorTexture() {
        if (msaaFbo != 0) {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, msaaFbo);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fbo);
            GL30.glBlitFramebuffer(0, 0, width, height, 0, 0, width, height,
                    GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
        }
        return colorTex;
    }

    public void readPixelsTopDownArgb(int[] dst) {
        int w = nativeWidth > 0 ? nativeWidth : width;
        int h = nativeHeight > 0 ? nativeHeight : height;
        readArgb(dst, w, h, true);
    }

    public void ensureSize(int targetW, int targetH, boolean msaa) {
        int samples = msaa ? Math.min(4, Math.max(1, GL11.glGetInteger(GL30.GL_MAX_SAMPLES))) : 1;
        if (fbo != 0 && width == targetW && height == targetH && msaaSamples == samples) {
            return;
        }
        destroyTargets();
        this.width = Math.max(1, targetW);
        this.height = Math.max(1, targetH);
        this.msaaSamples = samples;

        fbo = GL30.glGenFramebuffers();
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);

        colorTex = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, colorTex);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0,
                GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, colorTex, 0);

        depthRbo = GL30.glGenRenderbuffers();
        GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, depthRbo);
        GL30.glRenderbufferStorage(GL30.GL_RENDERBUFFER, GL30.GL_DEPTH_COMPONENT24, width, height);
        GL30.glFramebufferRenderbuffer(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL30.GL_RENDERBUFFER, depthRbo);

        if (samples > 1) {
            msaaFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, msaaFbo);
            msaaColorRbo = GL30.glGenRenderbuffers();
            GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, msaaColorRbo);
            GL30.glRenderbufferStorageMultisample(GL30.GL_RENDERBUFFER, samples, GL11.GL_RGBA8, width, height);
            GL30.glFramebufferRenderbuffer(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL30.GL_RENDERBUFFER, msaaColorRbo);

            msaaDepthRbo = GL30.glGenRenderbuffers();
            GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, msaaDepthRbo);
            GL30.glRenderbufferStorageMultisample(GL30.GL_RENDERBUFFER, samples, GL30.GL_DEPTH_COMPONENT24, width, height);
            GL30.glFramebufferRenderbuffer(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL30.GL_RENDERBUFFER, msaaDepthRbo);
        }
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
    }

    public void bindForDraw() {
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, msaaFbo != 0 ? msaaFbo : fbo);
        GL11.glViewport(0, 0, width, height);
    }

    /**
     * Resolves MSAA (and optional downscale to {@code dstW x dstH}) and reads pixels directly in
     * Java ARGB8888 ({@code GL_BGRA / GL_UNSIGNED_INT_8_8_8_8_REV}) with optional vertical flip.
     */
    public void readArgb(int[] dst, int dstW, int dstH, boolean flipY) {
        int srcFbo = fbo;
        if (msaaFbo != 0) {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, msaaFbo);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fbo);
            GL30.glBlitFramebuffer(0, 0, width, height, 0, 0, width, height,
                    GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
        }
        if (dstW != width || dstH != height) {
            ensureResolve(dstW, dstH);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fbo);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, resolveFbo);
            GL30.glBlitFramebuffer(0, 0, width, height, 0, 0, dstW, dstH,
                    GL11.GL_COLOR_BUFFER_BIT, GL11.GL_LINEAR);
            srcFbo = resolveFbo;
        }
        int total = dstW * dstH;
        if (readbackBuf == null || readbackBuf.capacity() < total) {
            readbackBuf = ByteBuffer.allocateDirect(total * 4).order(ByteOrder.nativeOrder()).asIntBuffer();
        }
        readbackBuf.clear();
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, srcFbo);
        GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 4);
        GL11.glReadPixels(0, 0, dstW, dstH, GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, readbackBuf);
        if (!flipY) {
            readbackBuf.get(0, dst, 0, total);
        } else {
            for (int y = 0; y < dstH; y++) {
                readbackBuf.get((dstH - 1 - y) * dstW, dst, y * dstW, dstW);
            }
        }
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
    }

    private void ensureResolve(int w, int h) {
        if (resolveFbo != 0 && resolveW == w && resolveH == h) return;
        if (resolveFbo != 0) {
            GL30.glDeleteFramebuffers(resolveFbo);
            GL11.glDeleteTextures(resolveTex);
        }
        resolveW = w;
        resolveH = h;
        resolveFbo = GL30.glGenFramebuffers();
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, resolveFbo);
        resolveTex = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, resolveTex);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, w, h, 0,
                GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, resolveTex, 0);
    }

    private void destroyTargets() {
        if (msaaFbo != 0) {
            GL30.glDeleteFramebuffers(msaaFbo);
            GL30.glDeleteRenderbuffers(msaaColorRbo);
            GL30.glDeleteRenderbuffers(msaaDepthRbo);
            msaaFbo = msaaColorRbo = msaaDepthRbo = 0;
        }
        if (fbo != 0) {
            GL30.glDeleteFramebuffers(fbo);
            GL11.glDeleteTextures(colorTex);
            GL30.glDeleteRenderbuffers(depthRbo);
            fbo = colorTex = depthRbo = 0;
        }
        if (resolveFbo != 0) {
            GL30.glDeleteFramebuffers(resolveFbo);
            GL11.glDeleteTextures(resolveTex);
            resolveFbo = resolveTex = 0;
        }
    }

    @Override
    public void close() {
        destroyTargets();
        readbackBuf = null;
    }
}
