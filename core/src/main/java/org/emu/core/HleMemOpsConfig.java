// SPDX-License-Identifier: MIT
package org.emu.core;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Runtime-toggleable configuration and counters for safe, signature-verified HLE acceleration
 * of standard guest OS memory and cache loops ({@code memcpy}, {@code memset}, {@code memmove},
 * {@code DCFlushRange}, {@code DCZeroRange}, {@code ICInvalidateRange}) on GameCube and 3DS.
 *
 * <p>Enabled by default; can be disabled at startup via {@code -Dtouemu.hle.memops=false} or at
 * runtime from the Preferences / Performance menu to run the exact guest instructions through
 * the JIT/interpreter for debugging or differential verification.</p>
 *
 * <p>Pure Java 17 (Android-safe, zero platform dependencies).</p>
 */
public final class HleMemOpsConfig {
    private static volatile boolean enabled =
            !"false".equalsIgnoreCase(System.getProperty("touemu.hle.memops", "true"));

    private static final AtomicLong GC_MEM_OPS = new AtomicLong();
    private static final AtomicLong GC_MEM_BYTES = new AtomicLong();
    private static final AtomicLong GC_CACHE_OPS = new AtomicLong();
    private static final AtomicLong GC_CACHE_BYTES = new AtomicLong();
    private static final AtomicLong N3DS_MEM_OPS = new AtomicLong();
    private static final AtomicLong N3DS_MEM_BYTES = new AtomicLong();

    private HleMemOpsConfig() { }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setEnabled(boolean value) {
        enabled = value;
    }

    public static void recordGcMemOp(long bytes) {
        GC_MEM_OPS.incrementAndGet();
        GC_MEM_BYTES.addAndGet(bytes);
    }

    public static void recordGcCacheOp(long bytes) {
        GC_CACHE_OPS.incrementAndGet();
        GC_CACHE_BYTES.addAndGet(bytes);
    }

    public static void recordN3dsMemOp(long bytes) {
        N3DS_MEM_OPS.incrementAndGet();
        N3DS_MEM_BYTES.addAndGet(bytes);
    }

    public static long gcMemOps() { return GC_MEM_OPS.get(); }
    public static long gcMemBytes() { return GC_MEM_BYTES.get(); }
    public static long gcCacheOps() { return GC_CACHE_OPS.get(); }
    public static long gcCacheBytes() { return GC_CACHE_BYTES.get(); }
    public static long n3dsMemOps() { return N3DS_MEM_OPS.get(); }
    public static long n3dsMemBytes() { return N3DS_MEM_BYTES.get(); }

    public static void resetStats() {
        GC_MEM_OPS.set(0);
        GC_MEM_BYTES.set(0);
        GC_CACHE_OPS.set(0);
        GC_CACHE_BYTES.set(0);
        N3DS_MEM_OPS.set(0);
        N3DS_MEM_BYTES.set(0);
    }
}
