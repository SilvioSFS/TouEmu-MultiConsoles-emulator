// SPDX-License-Identifier: MIT
package org.emu.core;

import java.util.Locale;

/**
 * Shared runtime configuration and capability metadata for TouEmu's GPU OpenGL 3.3+ backend
 * versus its precision software renderers (shared cleanly with desktop and Android without LWJGL imports).
 */
public final class GpuRendererConfig {
    public enum Backend {
        AUTO("Automático (Vulkan/OpenGL se disponível)"),
        VULKAN("Vulkan 1.1+ nativo (fallback automático OpenGL)"),
        OPENGL("OpenGL 3.3+ (GPU)"),
        SOFTWARE("Software (Precisão)");

        private final String label;
        Backend(String label) { this.label = label; }
        public String label() { return label; }

        public static Backend parse(String raw) {
            if (raw == null || raw.isBlank()) return AUTO;
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "OPENGL", "GL", "GPU" -> OPENGL;
                case "VULKAN", "VK" -> VULKAN;
                case "SOFTWARE", "SW", "CPU" -> SOFTWARE;
                default -> AUTO;
            };
        }
    }

    private static volatile Backend preferredBackend = parseSystemDefault();
    private static volatile boolean openGlProbed;
    private static volatile boolean openGlAvailable;
    private static volatile String glVendor = "";
    private static volatile String glRenderer = "";
    private static volatile String glVersion = "";
    private static volatile boolean programBinarySupported;

    private static volatile boolean vulkanProbed;
    private static volatile boolean vulkanAvailable;
    private static volatile String vulkanDevice = "";
    private static volatile String vulkanVersion = "";
    private static volatile String vulkanDeviceType = "";
    private static volatile long vulkanVramMiB;
    private static volatile boolean vulkanDirectWindow = Boolean.parseBoolean(
            System.getProperty("touemu.vk.directWindow", "false"));
    private static volatile GraphicsBackend.SelectionReport lastSelectionReport;

    private GpuRendererConfig() { }

    private static Backend parseSystemDefault() {
        String prop = System.getProperty("touemu.gpu");
        if (prop != null && !prop.isBlank()) return Backend.parse(prop);
        String vm = System.getProperty("java.vm.name", "").toLowerCase(Locale.ROOT);
        String rt = System.getProperty("java.runtime.name", "").toLowerCase(Locale.ROOT);
        if (vm.contains("dalvik") || vm.contains("art") || rt.contains("android")) {
            return Backend.SOFTWARE;
        }
        return Backend.AUTO;
    }

    public static Backend preferredBackend() { return preferredBackend; }

    public static void setPreferredBackend(Backend backend) {
        preferredBackend = backend == null ? Backend.AUTO : backend;
    }

    /** Returns true when the current configuration requests a GPU backend (AUTO, VULKAN or OPENGL). */
    public static boolean wantsOpenGl() {
        return preferredBackend != Backend.SOFTWARE;
    }

    /** Returns true when the configuration allows or prefers native Vulkan (AUTO or VULKAN). */
    public static boolean wantsVulkan() {
        return preferredBackend == Backend.VULKAN || preferredBackend == Backend.AUTO;
    }

    /** True when native Vulkan direct GLFW swapchain presentation (zero per-frame CPU readback) is enabled. */
    public static boolean isVulkanDirectWindow() {
        return vulkanDirectWindow;
    }

    public static void setVulkanDirectWindow(boolean enabled) {
        vulkanDirectWindow = enabled;
    }

    public static GraphicsBackend.SelectionReport lastSelectionReport() {
        return lastSelectionReport;
    }

    public static void reportSelection(GraphicsBackend.SelectionReport report) {
        lastSelectionReport = report;
    }

    public static boolean isOpenGlProbed() { return openGlProbed; }
    public static boolean isOpenGlAvailable() { return openGlAvailable; }
    public static String glVendor() { return glVendor; }
    public static String glRenderer() { return glRenderer; }
    public static String glVersion() { return glVersion; }
    public static boolean isProgramBinarySupported() { return programBinarySupported; }

    public static void reportOpenGlInfo(boolean available, String vendor, String renderer,
                                        String version, boolean programBinary) {
        openGlAvailable = available;
        glVendor = vendor == null ? "" : vendor;
        glRenderer = renderer == null ? "" : renderer;
        glVersion = version == null ? "" : version;
        programBinarySupported = programBinary;
        openGlProbed = true;
    }

    /**
     * Detects dedicated desktop GPUs with ample fillrate/VRAM headroom (e.g., AMD Radeon RX 580 /
     * Polaris / Vega / RDNA, NVIDIA GeForce GTX / RTX, Intel Arc) where 2x internal resolution in
     * 3D consoles is essentially free while keeping CPU load low.
     */
    public static boolean isDedicatedDesktopGpu(String rendererName) {
        if (rendererName == null || rendererName.isBlank()) return false;
        String r = rendererName.toLowerCase(Locale.ROOT);
        if (r.contains("llvmpipe") || r.contains("softpipe") || r.contains("swiftshader")) return false;
        return r.contains("radeon rx") || r.contains("polaris") || r.contains("vega")
                || r.contains("navi") || r.contains("rdna") || r.contains("radeon pro")
                || r.contains("geforce gtx") || r.contains("geforce rtx")
                || r.contains("nvidia") || r.contains("intel arc");
    }

    /**
     * Recommended default internal resolution scale for 3D consoles (DS, N64, GameCube, 3DS):
     * 2x on capable discrete GPUs (like RX 580 8 GB) with light filtering, 1x on integrated/mobile.
     */
    public static int recommended3dInternalScale() {
        String prop = System.getProperty("touemu.gl.scale");
        if (prop != null && !prop.isBlank()) {
            try {
                return Math.max(1, Math.min(2, Integer.parseInt(prop.trim())));
            } catch (NumberFormatException ignored) { }
        }
        return (openGlAvailable && isDedicatedDesktopGpu(glRenderer))
                || (vulkanAvailable && isDedicatedDesktopGpu(vulkanDevice)) ? 2 : 1;
    }

    public static boolean isVulkanProbed() { return vulkanProbed; }
    public static boolean isVulkanAvailable() { return vulkanAvailable; }
    public static String vulkanDevice() { return vulkanDevice; }
    public static String vulkanVersion() { return vulkanVersion; }
    public static String vulkanDeviceType() { return vulkanDeviceType; }
    public static long vulkanVramMiB() { return vulkanVramMiB; }

    public static void reportVulkanInfo(boolean available, String deviceName, String apiVersion,
                                        String deviceType, long vramMiB) {
        vulkanAvailable = available;
        vulkanDevice = deviceName == null ? "" : deviceName;
        vulkanVersion = apiVersion == null ? "" : apiVersion;
        vulkanDeviceType = deviceType == null ? "" : deviceType;
        vulkanVramMiB = Math.max(0L, vramMiB);
        vulkanProbed = true;
    }

    public static String activeGpuName() {
        if (vulkanDevice != null && !vulkanDevice.isBlank()) return vulkanDevice;
        if (glRenderer != null && !glRenderer.isBlank()) return glRenderer;
        return "";
    }

    public static String summary() {
        GraphicsBackend.SelectionReport report = lastSelectionReport;
        if (report != null && report.activeApi() == GraphicsBackend.Api.VULKAN && vulkanAvailable) {
            return "Vulkan " + vulkanVersion + " (" + vulkanDevice + ")"
                    + (openGlAvailable ? " · OpenGL " + glVersion + " pronto" : "");
        }
        if (!openGlProbed && !vulkanProbed) return preferredBackend.label();
        if (vulkanAvailable && !openGlAvailable) return "Vulkan " + vulkanVersion + " (" + vulkanDevice + ")";
        if (!openGlAvailable) return "Software (GPU indisponível)";
        return "OpenGL " + glVersion + " (" + glRenderer + ")"
                + (vulkanAvailable ? " · Vulkan " + vulkanVersion + " pronto" : "");
    }
}
