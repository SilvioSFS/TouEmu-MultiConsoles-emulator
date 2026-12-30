// SPDX-License-Identifier: MIT
package org.emu.core;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Detects host hardware tier and GPU class on first run and computes optimal per-console presets
 * (including the empirically calibrated {@code i3 + RX 580} 4-core CPU + discrete GPU profile,
 * generic desktop hardware profiles, and lightweight Android mobile profiles).
 */
public final class HardwareProfile {
    public enum Tier {
        LOW("Básico"),
        MEDIUM("Intermediário"),
        HIGH("Alto");

        private final String label;

        Tier(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** Specific hardware profile preset combining CPU thread count, GPU class, and platform. */
    public enum ProfilePreset {
        ANDROID_LITE("Android Leve (economia de CPU/bateria)"),
        ANDROID_BALANCED("Android Equilibrado (móvel intermediário/alto)"),
        DESKTOP_LOW("Desktop Básico (CPU/GPU integradas)"),
        DESKTOP_BALANCED("Desktop Equilibrado (4+ threads, GPU integrada)"),
        I3_RX580_DISCRETE_GPU("i3 + RX 580 (CPU 4 núcleos + GPU dedicada)"),
        DESKTOP_HIGH("Desktop Alto (8+ threads + GPU dedicada)");

        private final String label;

        ProfilePreset(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** Recommended per-console tuning parameters derived from the active hardware profile. */
    public record ConsoleTuning(
            ConsoleType console,
            int internalScale,
            boolean textureFiltering,
            boolean antiAliasing,
            boolean dualCoreGpu,
            int backgroundWorkers,
            int jitClassCap,
            boolean adaptiveFrameSkip
    ) {
        public String summary() {
            return console.name() + ": " + internalScale + "x"
                    + (textureFiltering ? ", filtro leve" : ", nearest")
                    + (antiAliasing ? ", MSAA" : ", sem MSAA")
                    + ", dualCoreGpu=" + (dualCoreGpu ? "ON" : "OFF")
                    + ", bg=" + backgroundWorkers
                    + ", jitCap=" + jitClassCap;
        }
    }

    public record Spec(Tier tier, int logicalCores, double ramGiB, boolean android,
                       GraphicsQuality.Preset defaultQualityPreset,
                       boolean defaultAdaptiveFrameSkip,
                       boolean defaultAutoDowngrade,
                       boolean defaultN64DoubleResolution,
                       boolean defaultVsync,
                       ProfilePreset preset,
                       String gpuName) {

        /** Backward-compatible constructor preserving the Marco 2 Spec signature. */
        public Spec(Tier tier, int logicalCores, double ramGiB, boolean android,
                    GraphicsQuality.Preset defaultQualityPreset,
                    boolean defaultAdaptiveFrameSkip,
                    boolean defaultAutoDowngrade,
                    boolean defaultN64DoubleResolution,
                    boolean defaultVsync) {
            this(tier, logicalCores, ramGiB, android, defaultQualityPreset, defaultAdaptiveFrameSkip,
                    defaultAutoDowngrade, defaultN64DoubleResolution, defaultVsync,
                    selectPreset(logicalCores, ramGiB, android, ""), "");
        }

        public int recommended3dScale() {
            return (preset == ProfilePreset.I3_RX580_DISCRETE_GPU || preset == ProfilePreset.DESKTOP_HIGH) ? 2 : 1;
        }

        public boolean recommendedDualCoreGpu() {
            return !android && logicalCores >= 3 && preset != ProfilePreset.DESKTOP_LOW;
        }

        public int recommendedBackgroundWorkers() {
            if (android) return 1;
            return logicalCores >= 6 ? 2 : 1;
        }

        /** Returns the empirically tuned per-console settings for this hardware profile. */
        public ConsoleTuning tuningFor(ConsoleType console) {
            boolean is3d = console == ConsoleType.NDS || console == ConsoleType.N64
                    || console == ConsoleType.GAMECUBE || console == ConsoleType.N3DS;
            int bg = recommendedBackgroundWorkers();
            boolean dualCore = recommendedDualCoreGpu();
            int jitCap = (console == ConsoleType.N3DS) ? 512 : 128;

            return switch (preset) {
                case ANDROID_LITE -> new ConsoleTuning(console, 1, false, false, false, 1, 0, true);
                case ANDROID_BALANCED -> new ConsoleTuning(console, 1, !is3d, false, false, 1, 0, true);
                case DESKTOP_LOW -> new ConsoleTuning(console, 1, false, false, false, 1, 128, true);
                case DESKTOP_BALANCED -> new ConsoleTuning(console, 1, is3d, false, dualCore, bg, jitCap, false);
                case I3_RX580_DISCRETE_GPU -> new ConsoleTuning(
                        console,
                        is3d ? 2 : 1,
                        console != ConsoleType.NDS && is3d, // Light filtering on N64/GC/3DS; crisp DS 2x
                        false,                               // MSAA off: saves CPU/readback overhead on i3
                        dualCore,
                        1,                                   // Strict 4-core budget: max 1 low-prio bg worker
                        jitCap,                              // 512 for 3DS ARM11, 128 for GC/N64/DS C2 sweet spot
                        false
                );
                case DESKTOP_HIGH -> new ConsoleTuning(
                        console,
                        is3d ? 2 : 1,
                        is3d,
                        false,
                        dualCore,
                        2,
                        jitCap,
                        false
                );
            };
        }

        public String summary() {
            String gpuTag = (gpuName != null && !gpuName.isBlank()) ? (", GPU: " + gpuName) : "";
            return String.format(Locale.ROOT, "Perfil %s — %s (%d threads, %.1f GiB RAM%s)",
                    tier.label(), preset.label(), logicalCores, Math.max(0.0, ramGiB), gpuTag);
        }
    }

    private HardwareProfile() {
    }

    public static Spec detect() {
        return detectWithGpu(GpuRendererConfig.activeGpuName());
    }

    public static Spec detectWithGpu(String gpuRenderer) {
        int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        double ramGiB = detectRamGiB();
        boolean android = System.getProperty("java.vm.name", "").toLowerCase(Locale.ROOT).contains("dalvik")
                || System.getProperty("java.runtime.name", "").toLowerCase(Locale.ROOT).contains("android");
        return classifyWithGpu(cores, ramGiB, android, gpuRenderer);
    }

    public static Spec classify(int logicalCores, double ramGiB, boolean android) {
        return classifyWithGpu(logicalCores, ramGiB, android, "");
    }

    public static Spec classifyWithGpu(int logicalCores, double ramGiB, boolean android, String gpuRenderer) {
        String cleanGpu = gpuRenderer == null ? "" : gpuRenderer.trim();
        ProfilePreset preset = selectPreset(logicalCores, ramGiB, android, cleanGpu);
        Tier tier;
        if (android) {
            tier = (logicalCores >= 8 && ramGiB >= 6.0) ? Tier.MEDIUM : Tier.LOW;
        } else if (logicalCores >= 8 && ramGiB >= 12.0) {
            tier = Tier.HIGH;
        } else if (logicalCores >= 4 && ramGiB >= 6.0) {
            tier = Tier.MEDIUM;
        } else {
            tier = Tier.LOW;
        }

        return switch (preset) {
            case DESKTOP_HIGH -> new Spec(tier, logicalCores, ramGiB, android,
                    GraphicsQuality.Preset.ENHANCED, false, true, true, false, preset, cleanGpu);
            case I3_RX580_DISCRETE_GPU -> new Spec(tier, logicalCores, ramGiB, android,
                    GraphicsQuality.Preset.ENHANCED, false, true, true, false, preset, cleanGpu);
            case DESKTOP_BALANCED -> new Spec(tier, logicalCores, ramGiB, android,
                    GraphicsQuality.Preset.ORIGINAL, true, true, false, false, preset, cleanGpu);
            case DESKTOP_LOW, ANDROID_BALANCED, ANDROID_LITE -> new Spec(tier, logicalCores, ramGiB, android,
                    GraphicsQuality.Preset.ORIGINAL, true, true, false, false, preset, cleanGpu);
        };
    }

    private static ProfilePreset selectPreset(int logicalCores, double ramGiB, boolean android, String gpuRenderer) {
        if (android) {
            return (logicalCores >= 8 && ramGiB >= 6.0) ? ProfilePreset.ANDROID_BALANCED : ProfilePreset.ANDROID_LITE;
        }
        boolean discreteGpu = GpuRendererConfig.isDedicatedDesktopGpu(gpuRenderer);
        if (discreteGpu && logicalCores >= 8 && ramGiB >= 12.0) {
            return ProfilePreset.DESKTOP_HIGH;
        }
        if (discreteGpu && logicalCores >= 3 && ramGiB >= 6.0) {
            return ProfilePreset.I3_RX580_DISCRETE_GPU;
        }
        if (logicalCores >= 8 && ramGiB >= 12.0) {
            return ProfilePreset.DESKTOP_HIGH;
        }
        if (logicalCores >= 4 && ramGiB >= 6.0) {
            return ProfilePreset.DESKTOP_BALANCED;
        }
        return ProfilePreset.DESKTOP_LOW;
    }

    private static double detectRamGiB() {
        try {
            Class<?> factoryClass = Class.forName("java.lang.management.ManagementFactory");
            Object bean = factoryClass.getMethod("getOperatingSystemMXBean").invoke(null);
            if (bean != null) {
                Method totalMem = bean.getClass().getMethod("getTotalMemorySize");
                totalMem.setAccessible(true);
                Object result = totalMem.invoke(bean);
                if (result instanceof Number n && n.longValue() > 0L) {
                    return n.longValue() / (1024.0 * 1024.0 * 1024.0);
                }
            }
        } catch (Throwable ignored) {
        }
        Path memInfo = Path.of("/proc/meminfo");
        if (Files.isReadable(memInfo)) {
            try {
                for (String line : Files.readAllLines(memInfo, StandardCharsets.UTF_8)) {
                    if (line.startsWith("MemTotal:")) {
                        String[] parts = line.trim().split("\\s+");
                        if (parts.length >= 2) return Long.parseLong(parts[1]) / (1024.0 * 1024.0);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return Runtime.getRuntime().maxMemory() / (1024.0 * 1024.0 * 1024.0);
    }
}
