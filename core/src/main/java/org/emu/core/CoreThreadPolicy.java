// SPDX-License-Identifier: MIT
package org.emu.core;

/**
 * Clean-room 4-core CPU budgeting and thread-priority policy (pure Java 17, Android-safe).
 *
 * <p>Designed for 4-core / 4-thread CPUs (such as Intel Core i3-8100) paired with dedicated GPUs:
 * keeps at most 4 active foreground roles competing for CPU cores (Emulation, GPU command queue,
 * Audio output, and UI) while capping all background helper pools (shader compilation, geometry
 * decoding, disc prefetch, FMV decode, shared GL upload) to low priority and 1–2 threads.</p>
 */
public final class CoreThreadPolicy {
    private static final int AVAILABLE_CORES = Math.max(1, Runtime.getRuntime().availableProcessors());
    private static final boolean DUAL_CORE_GPU_DEFAULT = AVAILABLE_CORES >= 3;
    private static volatile boolean dualCoreGpuEnabled = parseDualCoreDefault();

    private CoreThreadPolicy() {}

    private static boolean parseDualCoreDefault() {
        String prop = System.getProperty("touemu.dualcore.gpu");
        if (prop == null || prop.isBlank()) {
            return DUAL_CORE_GPU_DEFAULT;
        }
        return Boolean.parseBoolean(prop.trim());
    }

    public static int availableCores() {
        return AVAILABLE_CORES;
    }

    /** True when the GPU command thread runs asynchronously in parallel with the emulated CPU. */
    public static boolean isDualCoreGpuEnabled() {
        return dualCoreGpuEnabled;
    }

    public static void setDualCoreGpuEnabled(boolean enabled) {
        dualCoreGpuEnabled = enabled;
    }

    /**
     * Maximum concurrent low-priority background workers (shader compile, prefetch, etc.):
     * 1 on &le; 4 cores so background work never competes with Emulation/GPU/Audio/UI; 2 on &ge; 6 cores.
     */
    public static int maxBackgroundWorkers() {
        return AVAILABLE_CORES >= 6 ? 2 : 1;
    }

    /** Applies high compute priority to the emulated CPU/console thread. */
    public static void applyEmulationPriority(Thread thread) {
        setPrioritySafe(thread, Math.min(Thread.MAX_PRIORITY - 1, Thread.NORM_PRIORITY + 1));
    }

    /** Applies real-time low-latency priority to the audio output thread (minimal CPU share). */
    public static void applyAudioPriority(Thread thread) {
        setPrioritySafe(thread, Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 2));
    }

    /** Applies balanced normal priority to the dedicated GPU command submission thread. */
    public static void applyGpuPriority(Thread thread) {
        setPrioritySafe(thread, Thread.NORM_PRIORITY);
    }

    /** Applies low background priority to shader/geometry/FMV/prefetch helper threads. */
    public static void applyBackgroundPriority(Thread thread) {
        setPrioritySafe(thread, Math.min(Thread.NORM_PRIORITY - 1, Thread.MIN_PRIORITY + 1));
    }

    private static void setPrioritySafe(Thread thread, int priority) {
        if (thread == null) return;
        try {
            int clamped = Math.max(Thread.MIN_PRIORITY, Math.min(Thread.MAX_PRIORITY, priority));
            thread.setPriority(clamped);
        } catch (SecurityException | IllegalArgumentException ignored) {
        }
    }

    public static String summary() {
        return "cores=" + AVAILABLE_CORES
                + ", dualCoreGpu=" + (dualCoreGpuEnabled ? "ON" : "OFF")
                + ", bgWorkers=" + maxBackgroundWorkers();
    }
}
