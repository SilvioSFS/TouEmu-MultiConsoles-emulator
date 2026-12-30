// SPDX-License-Identifier: MIT
package org.emu.n64;

/**
 * Pure-Java OpenGL rendering backend contract for Nintendo 64 RDP + VI.
 * Implemented in {@code ui} with LWJGL OpenGL 3.3 Core while keeping the {@code n64} module
 * 100% LWJGL-free for Android compatibility and keeping the software RDP intact as precision option.
 */
public interface RdpGlBackend extends AutoCloseable {

    void reset();

    void setQuality(int internalScale, boolean textureFiltering, boolean antiAliasing, boolean widescreen);

    boolean isWidescreen();

    int internalScale();

    /** Returns true if an active GPU FBO exists for the given RDRAM color image address. */
    boolean hasColorSurface(int colorAddress);

    /** Invalidates a GPU color surface when overwritten by CPU/DMA. */
    void invalidateSurface(int colorAddress);

    /** Selects the active RDP color image target (RGBA16 / RGBA32). */
    void setColorImage(int colorAddress, int stride, int bytesPerPixel);

    /** Sets the RDP scissor rectangle in native pixels. */
    void setScissor(int minX, int minY, int maxX, int maxY);

    /** Updates RDP 1-cycle / 2-cycle Color Combiner configuration words (cmd 0x3C). */
    void setCombineMode(int high, int low);

    /** Clears the OpenGL depth buffer (invoked when the game FillRects the Z-buffer). */
    void clearDepth();

    /** Flushes any pending batched draw calls before state/TMEM changes or presentation. */
    default void flush() { }

    /** Drains pending asynchronous GPU commands before CPU mutates TMEM/tile descriptors. */
    default void syncPending() { }

    /** Executes an RDP Fill Rectangle (cmd 0x36) in Fill or 1/2-cycle mode on GPU. */
    void fillRect(int left, int top, int right, int bottom, int cycleType, int fillColor, int bytesPerPixel,
                  int renderMode, int blendColor, int fogColor, int[] combinerColors);

    /** Executes an RDP Texture Rectangle (cmd 0x24 / 0x25) on GPU using cached TMEM textures. */
    void textureRect(int left, int top, int right, int bottom, int tile, boolean flip,
                     float s0, float t0, float ds, float dt,
                     int cycleType, int modes, int renderMode, int blendColor, int fogColor,
                     int[] combinerColors, RdpTextures textures);

    /** Executes an RDP shaded/textured/Z-buffered triangle or trapezoid split into triangles on GPU. */
    void drawTriangle(int vertexCount, float[] vx, float[] vy, float[] vz,
                      float[] vr, float[] vg, float[] vb, float[] va,
                      float[] vs, float[] vt, float[] vw,
                      boolean shaded, boolean textured, boolean zBuffer, boolean perspective,
                      int tile, int cycleType, int modes, int renderMode, int blendColor, int fogColor,
                      int[] combinerColors, RdpTextures textures);

    /** Syncs a GPU surface back into RDRAM (used lazily if a game samples its own framebuffer as texture). */
    boolean syncSurfaceToRdram(int colorAddress, byte[] rdram, int stride, int bytesPerPixel, int height);

    /** Presents VI scanout directly from the GPU FBO into ARGB8888 destination. Returns true if handled. */
    boolean presentVi(int[] destination, int outWidth, int outHeight, int viOrigin, int viStride,
                      int sourceWidth, int sourceHeight);

    String backendInfo();

    @Override
    void close();
}
