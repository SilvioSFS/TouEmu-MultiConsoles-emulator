package org.example.touemu.core;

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

    default TimingSource timingSource() {
        return null;
    }

    void reset();

    void setQuality(int internalScale, boolean textureFiltering, boolean antiAliasing);

    @Override
    void close();
}
