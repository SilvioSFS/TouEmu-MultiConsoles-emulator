// SPDX-License-Identifier: MIT
package org.emu.core;

/**
 * Clean-room JNI bridge for TouEmu's native Vulkan 1.1+ foundation ({@code touemu_vk}),
 * dynamically loading the platform Vulkan loader ({@code libvulkan.so.1} on Linux/Android,
 * {@code vulkan-1.dll} on Windows) without requiring SDK binaries at runtime.
 */
public final class NativeVulkan {
    public record Info(
            boolean available,
            String deviceName,
            String apiVersion,
            String deviceType,
            long vramMiB,
            int graphicsQueueFamily,
            int transferQueueFamily,
            boolean dynamicRendering,
            boolean graphicsPipelineLibrary,
            boolean descriptorIndexing,
            String detail
    ) {
        public String summary() {
            if (!available) {
                return "Vulkan indisponível (" + detail + ")";
            }
            return "Vulkan " + apiVersion + " · " + deviceName
                    + " [" + deviceType + ", " + vramMiB + " MiB VRAM"
                    + ", gfxQ=" + graphicsQueueFamily + ", xferQ=" + transferQueueFamily
                    + (dynamicRendering ? ", dynRender" : "")
                    + (graphicsPipelineLibrary ? ", GPL" : "")
                    + (descriptorIndexing ? ", bindless" : "")
                    + "]";
        }
    }

    private static volatile Info cached;

    private NativeVulkan() { }

    /** Probes native Vulkan hardware once and caches the result (safe on all OSes and Android). */
    public static Info probe() {
        Info current = cached;
        if (current != null) return current;
        synchronized (NativeVulkan.class) {
            if (cached != null) return cached;
            Info result;
            try {
                NativeLibrary.load("touemu_vk");
                String raw = nativeProbe();
                result = parseProbeResult(raw);
            } catch (Throwable t) {
                result = unavailable(t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            }
            cached = result;
            GpuRendererConfig.reportVulkanInfo(result.available(), result.deviceName(), result.apiVersion(),
                    result.deviceType(), result.vramMiB());
            return result;
        }
    }

    static Info parseProbeResult(String raw) {
        if (raw == null || raw.isBlank()) {
            return unavailable("resposta vazia");
        }
        String[] parts = raw.split("\\|", -1);
        if (parts.length >= 10 && "OK".equals(parts[0])) {
            return new Info(
                    true,
                    parts[1],
                    parts[2],
                    parts[3],
                    parseLong(parts[4], 0L),
                    parseInt(parts[5], -1),
                    parseInt(parts[6], -1),
                    "1".equals(parts[7]),
                    "1".equals(parts[8]),
                    "1".equals(parts[9]),
                    "ok"
            );
        }
        String msg = parts.length >= 2 ? parts[1] : raw;
        return unavailable(msg);
    }

    private static Info unavailable(String reason) {
        return new Info(false, "", "", "", 0L, -1, -1, false, false, false, reason == null ? "indisponível" : reason);
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return def; }
    }

    private static long parseLong(String s, long def) {
        try { return Long.parseLong(s.trim()); } catch (NumberFormatException e) { return def; }
    }

    private static native String nativeProbe();
}
