// SPDX-License-Identifier: MIT
package org.emu.nds;

/**
 * Pure-Java OpenGL 3D rendering backend contract for Nintendo DS 3D Geometry/Rasterizer Engine.
 * Implemented in {@code ui} with LWJGL OpenGL 3.3 Core while keeping the {@code nds} module
 * 100% LWJGL-free for Android compatibility and keeping the software 3D rasterizer as precision fallback.
 */
public interface DsGlBackend extends AutoCloseable {

    @FunctionalInterface
    interface TextureDecoder {
        void decode(int format, int width, int height, int base, int palBase, boolean transparent0, int[] outArgb);
    }

    void reset();

    void setQuality(int internalScale, boolean textureFiltering, boolean antiAliasing);

    void clear(int clearArgb, float clearDepthNdc);

    void drawTriangle(float ax, float ay, float az, float aw, float as, float at, int aColor,
                      float bx, float by, float bz, float bw, float bs, float bt, int bColor,
                      float cx, float cy, float cz, float cw, float cs, float ct, int cColor,
                      int attributes, int texParam, int palParam, int disp3dcnt,
                      int alphaRef, int fogColor, int fogOffset, int fogShift,
                      long texContentHash, TextureDecoder decoder);

    /** Flushes pending triangles, resolves MSAA/upscale FBO, and reads 256×192 ARGB into {@code frontBuffer}. */
    void finishFrame(int[] frontBuffer);

    String backendInfo();

    @Override
    void close();
}
