// SPDX-License-Identifier: MIT
package org.emu.ui.gl;

import org.emu.core.FmvVideoPipeline;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Clean-room OpenGL 3.3 Core GPU YUV -> RGB color-space converter for FMV cutscenes and
 * direct GameCube YUY2 (4:2:2) XFB frames. Supports both planar YUV420P (I420: 3DS MVD /
 * GameCube THP) and packed YUY2 (Y0 Cb Y1 Cr: GameCube XFB), keeping all color-space math
 * on the GPU (BT.601 studio range) and never stalling the CPU with per-pixel YUV loops.
 */
public final class GlYuvConverter implements AutoCloseable {
    private static final String QUAD_VS = """
            #version 330 core
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aUv;
            out vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = aUv;
            }
            """;

    private static final String YUV420_FS = """
            #version 330 core
            in vec2 vUv;
            out vec4 fragColor;
            uniform sampler2D uTexY;
            uniform sampler2D uTexU;
            uniform sampler2D uTexV;
            void main() {
                vec2 uv = vec2(vUv.x, 1.0 - vUv.y);
                float y = texture(uTexY, uv).r;
                float u = texture(uTexU, uv).r - 0.5;
                float v = texture(uTexV, uv).r - 0.5;
                float c = (y - 16.0 / 255.0) * 1.16438356;
                float r = clamp(c + 1.59602678 * v, 0.0, 1.0);
                float g = clamp(c - 0.39176229 * u - 0.81296764 * v, 0.0, 1.0);
                float b = clamp(c + 2.01723214 * u, 0.0, 1.0);
                fragColor = vec4(r, g, b, 1.0);
            }
            """;

    private static final String YUY2_FS = """
            #version 330 core
            in vec2 vUv;
            out vec4 fragColor;
            uniform sampler2D uTexYuy2;
            uniform float uWidth;
            void main() {
                vec2 uv = vec2(vUv.x, 1.0 - vUv.y);
                vec4 macropixel = texture(uTexYuy2, uv);
                float odd = step(0.5, fract(vUv.x * uWidth * 0.5));
                float y = mix(macropixel.r, macropixel.b, odd);
                float cb = macropixel.g - 0.5;
                float cr = macropixel.a - 0.5;
                float c = (y - 16.0 / 255.0) * 1.16438356;
                float r = clamp(c + 1.59602678 * cr, 0.0, 1.0);
                float g = clamp(c - 0.39176229 * cb - 0.81296764 * cr, 0.0, 1.0);
                float b = clamp(c + 2.01723214 * cb, 0.0, 1.0);
                fragColor = vec4(r, g, b, 1.0);
            }
            """;

    private final int yuv420Program;
    private final int yuy2Program;
    private final int quadVao;
    private final int quadVbo;
    private final int texY;
    private final int texU;
    private final int texV;
    private final int texYuy2;
    private final int locY420, locU420, locV420;
    private final int locYuy2Tex, locYuy2W;

    private int curY420W, curY420H;
    private int curYuy2W, curYuy2H;
    private ByteBuffer uploadBuf = ByteBuffer.allocateDirect(640 * 480 * 2).order(ByteOrder.nativeOrder());
    private boolean closed;

    /** Must be constructed on the owning OpenGL thread. */
    public GlYuvConverter(GlShaderLibrary shaders) {
        this.yuv420Program = shaders.getOrCompileSync("common", "yuv420_to_rgb_v1", QUAD_VS, YUV420_FS);
        this.yuy2Program = shaders.getOrCompileSync("common", "yuy2_to_rgb_v1", QUAD_VS, YUY2_FS);

        this.locY420 = GL20.glGetUniformLocation(yuv420Program, "uTexY");
        this.locU420 = GL20.glGetUniformLocation(yuv420Program, "uTexU");
        this.locV420 = GL20.glGetUniformLocation(yuv420Program, "uTexV");
        this.locYuy2Tex = GL20.glGetUniformLocation(yuy2Program, "uTexYuy2");
        this.locYuy2W = GL20.glGetUniformLocation(yuy2Program, "uWidth");

        float[] quad = {
                -1f, -1f, 0f, 0f,
                 1f, -1f, 1f, 0f,
                -1f,  1f, 0f, 1f,
                 1f,  1f, 1f, 1f
        };
        this.quadVao = GL30.glGenVertexArrays();
        this.quadVbo = GL15.glGenBuffers();
        GL30.glBindVertexArray(quadVao);
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, quadVbo);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, quad, GL15.GL_STATIC_DRAW);
        GL20.glEnableVertexAttribArray(0);
        GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, 4 * Float.BYTES, 0L);
        GL20.glEnableVertexAttribArray(1);
        GL20.glVertexAttribPointer(1, 2, GL11.GL_FLOAT, false, 4 * Float.BYTES, 2L * Float.BYTES);
        GL30.glBindVertexArray(0);

        this.texY = createPlaneTexture(GL11.GL_LINEAR);
        this.texU = createPlaneTexture(GL11.GL_LINEAR);
        this.texV = createPlaneTexture(GL11.GL_LINEAR);
        this.texYuy2 = createPlaneTexture(GL11.GL_NEAREST);
    }

    private static int createPlaneTexture(int filter) {
        int id = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, filter);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, filter);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        return id;
    }

    private void ensureUploadCapacity(int bytes) {
        if (uploadBuf.capacity() < bytes) {
            uploadBuf = ByteBuffer.allocateDirect(Math.max(bytes, uploadBuf.capacity() * 2))
                    .order(ByteOrder.nativeOrder());
        }
    }

    /** Converts a decoded YUV420P or YUY2_422 FMV frame into {@code targetFbo} on the GPU. */
    public void renderFrameToFbo(FmvVideoPipeline.DecodedFrame frame, GlFramebuffer targetFbo) {
        if (closed || frame == null || targetFbo == null) return;
        if (frame.format == FmvVideoPipeline.Format.YUY2_422) {
            renderYuy2ToFbo(frame.planeY, 0, frame.width, frame.height, targetFbo);
        } else {
            renderYuv420ToFbo(frame.planeY, frame.planeU, frame.planeV, frame.width, frame.height, targetFbo);
        }
    }

    /** Uploads packed YUY2 (Y0 Cb Y1 Cr, 2 bytes/pixel) and converts to RGB into {@code targetFbo} on the GPU. */
    public void renderYuy2ToFbo(byte[] yuy2Bytes, int offset, int width, int height, GlFramebuffer targetFbo) {
        if (closed || yuy2Bytes == null || width < 2 || height < 1 || yuy2Program == 0) return;
        int pairW = width >>> 1;
        int needed = pairW * height * 4;
        if (offset < 0 || offset + needed > yuy2Bytes.length) return;
        long t0 = System.nanoTime();
        ensureUploadCapacity(needed);
        uploadBuf.clear();
        uploadBuf.put(yuy2Bytes, offset, needed);
        uploadBuf.flip();

        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texYuy2);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
        if (curYuy2W != pairW || curYuy2H != height) {
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, pairW, height, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, uploadBuf);
            curYuy2W = pairW;
            curYuy2H = height;
        } else {
            GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, pairW, height,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, uploadBuf);
        }
        GlContext.recordTextureUploadNanos(System.nanoTime() - t0);

        targetFbo.ensureSize(width, height, false);
        targetFbo.bindForDraw();
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GL11.glDisable(GL11.GL_DEPTH_TEST);
        GL11.glDisable(GL11.GL_BLEND);
        GL11.glDisable(GL11.GL_CULL_FACE);

        GL20.glUseProgram(yuy2Program);
        if (locYuy2Tex >= 0) GL20.glUniform1i(locYuy2Tex, 0);
        if (locYuy2W >= 0) GL20.glUniform1f(locYuy2W, (float) width);
        GL30.glBindVertexArray(quadVao);
        GL11.glDrawArrays(GL11.GL_TRIANGLE_STRIP, 0, 4);
        GL30.glBindVertexArray(0);
    }

    /** Uploads planar YUV420P (I420) planes and converts to RGB into {@code targetFbo} on the GPU. */
    public void renderYuv420ToFbo(byte[] yPlane, byte[] uPlane, byte[] vPlane,
                                  int width, int height, GlFramebuffer targetFbo) {
        if (closed || yPlane == null || uPlane == null || vPlane == null
                || width < 2 || height < 2 || yuv420Program == 0) return;
        int uvW = (width + 1) >>> 1;
        int uvH = (height + 1) >>> 1;
        int yLen = width * height;
        int uvLen = uvW * uvH;
        if (yPlane.length < yLen || uPlane.length < uvLen || vPlane.length < uvLen) return;

        long t0 = System.nanoTime();
        boolean realloc = (curY420W != width || curY420H != height);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);

        uploadR8(GL13.GL_TEXTURE0, texY, yPlane, width, height, yLen, realloc);
        uploadR8(GL13.GL_TEXTURE1, texU, uPlane, uvW, uvH, uvLen, realloc);
        uploadR8(GL13.GL_TEXTURE2, texV, vPlane, uvW, uvH, uvLen, realloc);
        curY420W = width;
        curY420H = height;
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
        GlContext.recordTextureUploadNanos(System.nanoTime() - t0);

        targetFbo.ensureSize(width, height, false);
        targetFbo.bindForDraw();
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GL11.glDisable(GL11.GL_DEPTH_TEST);
        GL11.glDisable(GL11.GL_BLEND);
        GL11.glDisable(GL11.GL_CULL_FACE);

        GL20.glUseProgram(yuv420Program);
        if (locY420 >= 0) GL20.glUniform1i(locY420, 0);
        if (locU420 >= 0) GL20.glUniform1i(locU420, 1);
        if (locV420 >= 0) GL20.glUniform1i(locV420, 2);
        GL30.glBindVertexArray(quadVao);
        GL11.glDrawArrays(GL11.GL_TRIANGLE_STRIP, 0, 4);
        GL30.glBindVertexArray(0);
    }

    private void uploadR8(int unit, int texId, byte[] src, int w, int h, int len, boolean realloc) {
        ensureUploadCapacity(len);
        uploadBuf.clear();
        uploadBuf.put(src, 0, len);
        uploadBuf.flip();
        GL13.glActiveTexture(unit);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
        if (realloc) {
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_R8, w, h, 0,
                    GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, uploadBuf);
        } else {
            GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, w, h,
                    GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, uploadBuf);
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        GL11.glDeleteTextures(texY);
        GL11.glDeleteTextures(texU);
        GL11.glDeleteTextures(texV);
        GL11.glDeleteTextures(texYuy2);
        GL15.glDeleteBuffers(quadVbo);
        GL30.glDeleteVertexArrays(quadVao);
    }
}
