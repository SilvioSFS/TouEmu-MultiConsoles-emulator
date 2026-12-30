// SPDX-License-Identifier: MIT
package org.emu.core;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/**
 * Clean-room fast 64-bit block hash written from scratch (MIT) using {@link VarHandle}
 * unaligned 64-bit reads with zero heap allocations. Used for GPU texture cache content
 * hashing across GameCube, 3DS, N64, and DS.
 */
public final class FastHash {
    private static final VarHandle LE_LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final long PRIME1 = 0x9E3779B97F4A7C15L;
    private static final long PRIME2 = 0xBF58476D1CE4E5B9L;
    private static final long PRIME3 = 0x94D049BB133111EBL;

    private FastHash() { }

    /** 64-bit avalanche mixer (SplitMix64-style finalizer). */
    public static long mix64(long z) {
        z = (z ^ (z >>> 30)) * PRIME2;
        z = (z ^ (z >>> 27)) * PRIME3;
        return z ^ (z >>> 31);
    }

    /**
     * Hashes {@code length} bytes of {@code data} starting at {@code offset} in 64-bit words.
     * For buffers <= 2 KiB hashes every word; for larger textures samples evenly across 128
     * 64-bit words (1 KiB coverage) in O(1) time to keep texture cache validation sub-microsecond.
     */
    public static long hashBytes64(byte[] data, int offset, int length, long seed) {
        if (data == null || length <= 0 || offset < 0 || offset >= data.length) {
            return mix64(seed);
        }
        int end = Math.min(data.length, offset + length);
        int avail = end - offset;
        long h = seed ^ (avail * PRIME1);

        if (avail <= 2048) {
            int p = offset;
            int limit8 = end - 8;
            while (p <= limit8) {
                long w = (long) LE_LONG.get(data, p);
                h = Long.rotateLeft(h ^ (w * PRIME2), 27) * PRIME1;
                p += 8;
            }
            while (p < end) {
                h = (h ^ (data[p++] & 0xFFL)) * PRIME3;
            }
        } else {
            // Sample 128 8-byte blocks across the full texture (always including start and end)
            int limit8 = end - 8;
            int stride = Math.max(8, ((avail - 8) / 128) & ~7);
            for (int p = offset; p <= limit8; p += stride) {
                long w = (long) LE_LONG.get(data, p);
                h = Long.rotateLeft(h ^ (w * PRIME2), 27) * PRIME1;
            }
            long tail = (long) LE_LONG.get(data, limit8);
            h = Long.rotateLeft(h ^ (tail * PRIME2), 27) * PRIME1;
        }
        return mix64(h);
    }

    /** Convenience 32-bit folded hash over a byte array slice. */
    public static int hashBytes32(byte[] data, int offset, int length, long seed) {
        long h = hashBytes64(data, offset, length, seed);
        return (int) (h ^ (h >>> 32));
    }
}
