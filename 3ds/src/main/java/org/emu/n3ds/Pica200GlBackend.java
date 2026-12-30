// SPDX-License-Identifier: MIT
package org.emu.n3ds;

/**
 * Pure-Java OpenGL rendering backend contract for Nintendo 3DS DMP PICA200 GPU.
 * Implemented in the desktop {@code ui} module with LWJGL OpenGL 3.3 Core while keeping
 * the {@code 3ds} module 100% free of LWJGL dependencies (preserving Android compatibility).
 */
public interface Pica200GlBackend extends AutoCloseable {

    void reset();

    void setQuality(int internalScale, boolean textureFiltering, boolean antiAliasing);

    /** Returns true if the given PICA virtual color-buffer address currently lives in a GPU FBO. */
    boolean hasSurface(int colorAddr);

    /** Clears an active or newly allocated GPU color surface (GSP SetMemoryFill). */
    void clearSurface(int colorAddr, int width, int height, int clearArgb, boolean clearDepth);

    /** Invalidates any cached GPU surface overwritten directly by CPU or non-GPU DMA. */
    void invalidateSurface(int colorAddr);

    /**
     * Renders a batch of PICA200 transformed vertices into the GPU FBO associated with
     * {@code colorAddr} using GLSL 6-stage TEV shaders and cached Morton textures.
     */
    void drawPrimitives(int colorAddr, int fbW, int fbH, int primMode, int vertexCount,
                        float[] vx, float[] vy, float[] vz, float[] vw,
                        float[] vr, float[] vg, float[] vb, float[] va,
                        float[] vu, float[] vv,
                        int[] picaRegs, Pica200Gpu gpu);

    /**
     * GPU-to-GPU DisplayTransfer (GSP cmd 0x03) copying and optionally Y-flipping a GPU FBO
     * into another surface FBO without CPU roundtrip. Returns true if handled on GPU.
     */
    boolean displayTransfer(int inAddr, int outAddr, int inW, int inH, int outW, int outH, boolean flipY);

    /**
     * Presents GPU-backed top (left/right) and/or bottom screens into {@code outArgb} (400×480),
     * applying optional Stereoscopic 3D (0=Off, 1=Anaglyph, 2=Side-by-Side) via GLSL shader.
     * Returns a bitmask: bit 0 = top screen rendered from GPU, bit 1 = bottom screen rendered from GPU.
     */
    int presentScreens(int[] outArgb, int outWidth,
                       int topLeftAddr, int topRightAddr, int botAddr, int stereoModeOrdinal);

    /** Reads a GPU surface back into a linear ARGB8888 buffer (for software fallback/tests). */
    boolean readSurfaceArgb(int colorAddr, int[] dstArgb, int width, int height);

    String backendInfo();

    @Override
    void close();
}
