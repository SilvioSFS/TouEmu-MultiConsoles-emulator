// SPDX-License-Identifier: MIT
package org.emu.gamecube;

/**
 * Pure-Java hardware OpenGL backend contract for Nintendo GameCube Flipper GPU.
 * Implemented in {@code ui/gl/GameCubeGlBackend} using LWJGL OpenGL 3.3 Core so
 * {@code gamecube/} stays 100% LWJGL-free and Android-compatible.
 */
public interface FlipperGlBackend extends AutoCloseable {
    void reset();

    void setQuality(int internalScale, boolean textureFiltering, boolean antiAliasing);

    void clearEfb(int clearArgb, int clearZ);

    default void clearEfbRect(int clearArgb, int clearZ, int sx, int sy, int sw, int sh) {
        clearEfb(clearArgb, clearZ);
    }

    default void invalidateTextureCache() { }

    void drawPrimitive(int primType, int vertexCount,
                       float[] vx, float[] vy, float[] vz, int[] vcol, float[] vu, float[] vv,
                       int[] bpRegs, int[] tevRegArgb, FlipperGpu gpu);

    void readEfbArgb(int[] efbColor, int width, int height);

    /**
     * Copies the EFB region directly to a GPU-resident XFB target without synchronous
     * {@code glReadPixels} or CPU YUY2 encoding. Returns true when handled on the GPU.
     */
    default boolean copyEfbToXfbGpu(int dstPhys, int sx, int sy, int sw, int sh) {
        return false;
    }

    /**
     * Presents a GPU-resident XFB target into {@code dstArgb} via asynchronous PBO readback,
     * bypassing CPU YUY2 decoding completely. Returns true when {@code xfbPhys} is GPU-resident.
     */
    default boolean presentXfbArgb(int xfbPhys, int[] dstArgb, int dstW, int dstH) {
        return false;
    }

    /**
     * Uploads a raw YUY2 (4:2:2) External Framebuffer written directly by CPU/FMV cutscene
     * decoders in MEM1 and converts YCbYCr -> RGB on the GPU (using async PBO readback),
     * eliminating CPU YUV->RGB loops. Returns true when handled on the GPU.
     */
    default boolean presentXfbYuy2Gpu(byte[] mem1, int xfbPhys, int[] dstArgb, int dstW, int dstH) {
        return false;
    }

    int specializedShaderCount();

    long textureCacheHits();

    String backendInfo();

    @Override
    void close();
}
