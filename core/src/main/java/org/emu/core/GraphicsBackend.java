// SPDX-License-Identifier: MIT
package org.emu.core;

/**
 * Common hardware graphics backend contract shared across OpenGL 3.3+ and native Vulkan 1.1+
 * implementations (pure Java 17 in {@code core/}, zero LWJGL dependencies, Android-safe).
 *
 * <p>Individual consoles continue exposing their console-specific GPU contracts
 * ({@code FlipperGlBackend}, {@code Pica200GlBackend}, {@code RdpGlBackend}, {@code DsGlBackend})
 * while every desktop GPU backend implements {@code GraphicsBackend} for unified selection,
 * automatic fallback reporting, and zero-allocation per-frame timing telemetry.
 */
public interface GraphicsBackend extends AutoCloseable {

    enum Api {
        OPENGL("OpenGL 3.3+"),
        VULKAN("Vulkan 1.1+");

        private final String displayName;

        Api(String displayName) {
            this.displayName = displayName;
        }

        public String displayName() {
            return displayName;
        }
    }

    /** Zero-allocation per-frame GPU/upload/shader/readback timing source shared by OpenGL and Vulkan. */
    interface TimingSource {
        void beginFrameTiming();

        /** Populates {@code out4}: [0]=gpuRealNs, [1]=texUploadNs, [2]=shaderCompileNs, [3]=fbReadbackNs. */
        void endFrameTiming(long[] out4);

        long currentReadbackNanos();
    }

    /** Structured report of which backend was requested, which became active, and why any fallback happened. */
    record SelectionReport(
            GpuRendererConfig.Backend requested,
            Api activeApi,
            boolean fallbackUsed,
            String reason) {
        public String formattedSummary() {
            if (activeApi == null) {
                return "Software (CPU)" + (reason != null && !reason.isBlank() ? " — " + reason : "");
            }
            if (fallbackUsed && reason != null && !reason.isBlank()) {
                return activeApi.displayName() + " (fallback automático: " + reason + ")";
            }
            return activeApi.displayName() + (reason != null && !reason.isBlank() ? " — " + reason : "");
        }
    }

    Api api();

    String deviceName();

    String apiVersion();

    String backendInfo();

    /** Number of command/staging frames kept in flight concurrently (2–3 in Vulkan). */
    default int framesInFlight() {
        return 1;
    }

    /** True when the backend can present directly to a native GPU swapchain without per-frame CPU readback. */
    default boolean supportsDirectPresentation() {
        return false;
    }

    /** VMA memory heap usage & allocation counters (Vulkan backend; unavailable on OpenGL/Software). */
    record VmaMemoryStats(
            boolean available,
            int blockCount,
            int allocationCount,
            long blockBytes,
            long allocationBytes,
            long heapUsageBytes,
            long heapBudgetBytes) {
        public static final VmaMemoryStats UNAVAILABLE = new VmaMemoryStats(false, 0, 0, 0L, 0L, 0L, 0L);

        public String formattedSummary() {
            if (!available) return "indisponível (não-Vulkan)";
            return String.format(java.util.Locale.ROOT,
                    "alocs=%d, blocos=%d, alocado=%.1f MiB / blocos=%.1f MiB, heap=%.1f / %.1f MiB",
                    allocationCount, blockCount,
                    allocationBytes / (1024.0 * 1024.0),
                    blockBytes / (1024.0 * 1024.0),
                    heapUsageBytes / (1024.0 * 1024.0),
                    heapBudgetBytes / (1024.0 * 1024.0));
        }
    }

    /** Current resident sizes of GPU texture, shader, and pipeline caches. */
    record CacheStats(int textureCount, int shaderCount, int pipelineCount, String detail) {
        public static final CacheStats EMPTY = new CacheStats(0, 0, 0, "");

        public String formattedSummary() {
            return String.format(java.util.Locale.ROOT,
                    "texturas=%d, shaders=%d, pipelines=%d%s",
                    textureCount, shaderCount, pipelineCount,
                    (detail != null && !detail.isBlank()) ? (" (" + detail + ")") : "");
        }
    }

    /** Last GPU/Vulkan error recorded by the backend (null when no error has occurred). */
    record GpuError(
            int code,
            String name,
            String operation,
            String timestamp,
            boolean deviceLost,
            boolean outOfMemory) {
        public String formattedSummary() {
            return String.format(java.util.Locale.ROOT, "%s (code=%d) em %s @ %s%s%s",
                    name, code, operation, timestamp,
                    deviceLost ? " [DEVICE_LOST]" : "",
                    outOfMemory ? " [OOM]" : "");
        }
    }

    default TimingSource timingSource() {
        return null;
    }

    default VmaMemoryStats vmaMemoryStats() {
        return VmaMemoryStats.UNAVAILABLE;
    }

    default CacheStats cacheStats() {
        return CacheStats.EMPTY;
    }

    default GpuError lastGpuError() {
        return null;
    }

    default String queueLockStateSummary() {
        return "api=" + api() + " (ok)";
    }

    default boolean hasFatalGpuError() {
        return false;
    }

    void reset();

    void setQuality(int internalScale, boolean textureFiltering, boolean antiAliasing);

    @Override
    void close();
}
