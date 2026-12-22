package org.example.touemu.core;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Detects host hardware tier on first run and computes adaptive performance presets
 * (initial graphics quality, adaptive frame-skip, N64 internal resolution, and VSync default).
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

    public record Spec(Tier tier, int logicalCores, double ramGiB, boolean android,
                       GraphicsQuality.Preset defaultQualityPreset,
                       boolean defaultAdaptiveFrameSkip,
                       boolean defaultAutoDowngrade,
                       boolean defaultN64DoubleResolution,
                       boolean defaultVsync) {
        public String summary() {
            return String.format(Locale.ROOT, "Perfil %s (%d threads, %.1f GiB RAM)",
                    tier.label(), logicalCores, Math.max(0.0, ramGiB));
        }
    }

    private HardwareProfile() {
    }

    public static Spec detect() {
        int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        double ramGiB = detectRamGiB();
        boolean android = System.getProperty("java.vm.name", "").toLowerCase(Locale.ROOT).contains("dalvik")
                || System.getProperty("java.runtime.name", "").toLowerCase(Locale.ROOT).contains("android");
        return classify(cores, ramGiB, android);
    }

    public static Spec classify(int logicalCores, double ramGiB, boolean android) {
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

        return switch (tier) {
            case HIGH -> new Spec(tier, logicalCores, ramGiB, android,
                    GraphicsQuality.Preset.ENHANCED, false, true, true, false);
            case MEDIUM -> new Spec(tier, logicalCores, ramGiB, android,
                    GraphicsQuality.Preset.ORIGINAL, true, true, false, false);
            case LOW -> new Spec(tier, logicalCores, ramGiB, android,
                    GraphicsQuality.Preset.ORIGINAL, true, true, false, false);
        };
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
