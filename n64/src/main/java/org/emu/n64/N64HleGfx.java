// SPDX-License-Identifier: MIT
package org.emu.n64;

/**
 * Clean-room High-Level Emulation (HLE) helper for Nintendo 64 Fast3D / F3DEX / F3DEX2 / F3DZEX
 * graphics microcode vertex transformation, written strictly from public n64brew microcode
 * specifications (MIT, pure Java 17, Android-compatible).
 *
 * <p>Decodes N64 S15.16 fixed-point 4×4 projection/modelview matrices ({@code G_MTX}) into GPU
 * {@code mat4} uniforms ({@code uMvpMatrix}) and unpacks 16-byte {@code G_VTX} vertex buffers into
 * object-space streams so the OpenGL vertex shader ({@link RdpShaderGen}) performs vertex
 * transformations on the GPU instead of CPU matrix math.</p>
 */
public final class N64HleGfx {
    private static final int MAX_STACK = 16;

    private final float[][] mvStack = new float[MAX_STACK][16];
    private int mvTop;
    private final float[] projMtx = new float[16];
    private final float[] mvpMtx = new float[16];
    private boolean mvpDirty = true;

    public N64HleGfx() {
        reset();
    }

    public void reset() {
        mvTop = 0;
        setIdentity(mvStack[0]);
        setIdentity(projMtx);
        setIdentity(mvpMtx);
        mvpDirty = false;
    }

    /**
     * Decodes a 64-byte N64 S15.16 split-integer/fraction 4×4 matrix from RDRAM (first 32 bytes =
     * 16 signed big-endian int16 integer parts; next 32 bytes = 16 uint16 fractional parts).
     */
    public static void decodeFixedMatrix(byte[] rdram, int addr, float[] outMat4) {
        if (rdram == null || outMat4 == null || outMat4.length < 16 || addr < 0 || addr + 64 > rdram.length) {
            if (outMat4 != null && outMat4.length >= 16) setIdentity(outMat4);
            return;
        }
        for (int i = 0; i < 16; i++) {
            int intOff = addr + i * 2;
            int fracOff = addr + 32 + i * 2;
            short intPart = (short) (((rdram[intOff] & 0xFF) << 8) | (rdram[intOff + 1] & 0xFF));
            int fracPart = ((rdram[fracOff] & 0xFF) << 8) | (rdram[fracOff + 1] & 0xFF);
            int fixed = (intPart << 16) | fracPart;
            outMat4[i] = fixed / 65536.0f;
        }
    }

    /** Applies an N64 {@code G_MTX} command (projection vs modelview, load vs multiply, push). */
    public void loadOrMultiplyMatrix(byte[] rdram, int addr, boolean projection, boolean load, boolean push) {
        float[] tmp = new float[16];
        decodeFixedMatrix(rdram, addr, tmp);
        if (projection) {
            if (load) {
                System.arraycopy(tmp, 0, projMtx, 0, 16);
            } else {
                float[] res = new float[16];
                mul4x4(tmp, projMtx, res);
                System.arraycopy(res, 0, projMtx, 0, 16);
            }
        } else {
            if (push && mvTop + 1 < MAX_STACK) {
                System.arraycopy(mvStack[mvTop], 0, mvStack[mvTop + 1], 0, 16);
                mvTop++;
            }
            if (load) {
                System.arraycopy(tmp, 0, mvStack[mvTop], 0, 16);
            } else {
                float[] res = new float[16];
                mul4x4(tmp, mvStack[mvTop], res);
                System.arraycopy(res, 0, mvStack[mvTop], 0, 16);
            }
        }
        mvpDirty = true;
    }

    public void popModelView(int count) {
        mvTop = Math.max(0, mvTop - Math.max(1, count));
        mvpDirty = true;
    }

    /** Returns the combined ModelView × Projection matrix ready for GLSL {@code uniform mat4 uMvpMatrix}. */
    public float[] mvpMatrix() {
        if (mvpDirty) {
            mul4x4(mvStack[mvTop], projMtx, mvpMtx);
            mvpDirty = false;
        }
        return mvpMtx;
    }

    /**
     * Unpacks {@code count} standard 16-byte N64 {@code Vtx} entries from RDRAM into interleaved
     * 12-float GPU vertex layout {@code (x, y, z, 1, r, g, b, a, u, v, u, v)} without CPU transform.
     */
    public static int decodeVerticesForGpu(byte[] rdram, int addr, int count, float uvScaleS, float uvScaleT,
                                           float[] outVerts, int outFloatOffset) {
        if (rdram == null || outVerts == null || count <= 0 || addr < 0) return 0;
        int written = 0;
        int pos = outFloatOffset;
        for (int i = 0; i < count; i++) {
            int off = addr + i * 16;
            if (off + 16 > rdram.length || pos + 12 > outVerts.length) break;
            short x = (short) (((rdram[off] & 0xFF) << 8) | (rdram[off + 1] & 0xFF));
            short y = (short) (((rdram[off + 2] & 0xFF) << 8) | (rdram[off + 3] & 0xFF));
            short z = (short) (((rdram[off + 4] & 0xFF) << 8) | (rdram[off + 5] & 0xFF));
            short s = (short) (((rdram[off + 8] & 0xFF) << 8) | (rdram[off + 9] & 0xFF));
            short t = (short) (((rdram[off + 10] & 0xFF) << 8) | (rdram[off + 11] & 0xFF));
            float r = (rdram[off + 12] & 0xFF) / 255.0f;
            float g = (rdram[off + 13] & 0xFF) / 255.0f;
            float b = (rdram[off + 14] & 0xFF) / 255.0f;
            float a = (rdram[off + 15] & 0xFF) / 255.0f;
            float u = (s / 32.0f) * uvScaleS;
            float v = (t / 32.0f) * uvScaleT;
            outVerts[pos]     = x; outVerts[pos + 1] = y; outVerts[pos + 2] = z; outVerts[pos + 3] = 1.0f;
            outVerts[pos + 4] = r; outVerts[pos + 5] = g; outVerts[pos + 6] = b; outVerts[pos + 7] = a;
            outVerts[pos + 8] = u; outVerts[pos + 9] = v; outVerts[pos + 10] = u; outVerts[pos + 11] = v;
            pos += 12;
            written++;
        }
        return written;
    }

    private static void setIdentity(float[] m) {
        java.util.Arrays.fill(m, 0.0f);
        m[0] = m[5] = m[10] = m[15] = 1.0f;
    }

    private static void mul4x4(float[] a, float[] b, float[] dst) {
        for (int row = 0; row < 4; row++) {
            int r = row * 4;
            for (int col = 0; col < 4; col++) {
                dst[r + col] = a[r] * b[col]
                        + a[r + 1] * b[4 + col]
                        + a[r + 2] * b[8 + col]
                        + a[r + 3] * b[12 + col];
            }
        }
    }
}
