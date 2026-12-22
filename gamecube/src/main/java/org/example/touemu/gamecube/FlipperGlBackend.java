package org.example.touemu.gamecube;

/**
 * Pure-Java hardware OpenGL backend contract for Nintendo GameCube Flipper GPU.
 * Implemented in {@code ui/gl/GameCubeGlBackend} using LWJGL OpenGL 3.3 Core so
 * {@code gamecube/} stays 100% LWJGL-free and Android-compatible.
 */
public interface FlipperGlBackend extends AutoCloseable {
    void reset();

    void setQuality(int internalScale, boolean textureFiltering, boolean antiAliasing);

    void clearEfb(int clearArgb, int clearZ);

    void drawPrimitive(int primType, int vertexCount,
                       float[] vx, float[] vy, float[] vz, int[] vcol, float[] vu, float[] vv,
                       int[] bpRegs, int[] tevRegArgb, FlipperGpu gpu);

    void readEfbArgb(int[] efbColor, int width, int height);

    int specializedShaderCount();

    long textureCacheHits();

    String backendInfo();

    @Override
    void close();
}
