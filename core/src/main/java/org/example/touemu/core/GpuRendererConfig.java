package org.example.touemu.core;

import java.util.Locale;

/**
 * Shared runtime configuration and capability metadata for TouEmu's GPU OpenGL 3.3+ backend
 * versus its precision software renderers (shared cleanly with desktop and Android without LWJGL imports).
 */
public final class GpuRendererConfig {
    public enum Backend {
        AUTO("Automático (OpenGL se disponível)"),
        OPENGL("OpenGL 3.3+ (GPU)"),
        SOFTWARE("Software (Precisão)");

        private final String label;
        Backend(String label) { this.label = label; }
        public String label() { return label; }

        public static Backend parse(String raw) {
            if (raw == null || raw.isBlank()) return AUTO;
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "OPENGL", "GL", "GPU" -> OPENGL;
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

    /** Returns true when the current configuration requests OpenGL (AUTO or OPENGL). */
    public static boolean wantsOpenGl() {
        return preferredBackend != Backend.SOFTWARE;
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

    public static String summary() {
        if (!openGlProbed) return preferredBackend.label();
        if (!openGlAvailable) return "Software (OpenGL 3.3+ indisponível)";
        return "OpenGL " + glVersion + " (" + glRenderer + ")";
    }
}
