// SPDX-License-Identifier: MIT
package org.emu.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;

/**
 * Shared graphics quality policy, presets, per-console/per-game settings and FPS auto-downgrade governor.
 * Mode ORIGINAL always produces the exact unmodified output of the emulator.
 */
public final class GraphicsQuality {
    public static final String PERFORMANCE_WARNING =
            "Aumentar a qualidade gráfica pode reduzir o FPS em máquinas mais lentas. "
            + "A redução automática rebaixa o nível se o desempenho cair abaixo de 85%.";

    public enum Preset {
        ORIGINAL("Original", "Fidelidade exata à saída atual, sem impacto no desempenho."),
        ENHANCED("Melhorada", "Melhora nitidez e bordas. Aviso: pode aumentar o uso de CPU."),
        HIGH("Alta", "Máxima qualidade visual configurada. Aviso: maior impacto no desempenho.");

        private final String label;
        private final String description;

        Preset(String label, String description) {
            this.label = label;
            this.description = description;
        }

        public String label() { return label; }
        public String description() { return description; }
    }

    public enum Upscaler2D {
        NONE("Nenhum (Original)"),
        SCALE2X("Scale2x / EPX"),
        EDGE_SMOOTH("Ampliação suavizada de bordas 2×");

        private final String label;
        Upscaler2D(String label) { this.label = label; }
        public String label() { return label; }
    }

    public enum Overlay {
        NONE("Nenhum"),
        SCANLINES("Scanlines"),
        LCD("Grade de LCD"),
        CRT("CRT");

        private final String label;
        Overlay(String label) { this.label = label; }
        public String label() { return label; }
    }

    public enum Mode {
        TWO_D, THREE_D
    }

    public record Policy(boolean enabled, Mode mode, String disabledReason) {
        public Policy {
            mode = Objects.requireNonNull(mode);
            disabledReason = disabledReason == null ? "" : disabledReason;
        }
    }

    public record Settings(
            Preset preset,
            Upscaler2D upscaler2d,
            boolean bilinear,
            boolean integerScale,
            Overlay overlay,
            int internalScale3d,
            boolean textureFiltering3d,
            boolean antiAliasing3d,
            boolean widescreenN64,
            boolean autoDowngrade
    ) {
        public Settings {
            preset = preset == null ? Preset.ORIGINAL : preset;
            upscaler2d = upscaler2d == null ? Upscaler2D.NONE : upscaler2d;
            overlay = overlay == null ? Overlay.NONE : overlay;
            internalScale3d = Math.max(1, Math.min(2, internalScale3d));
        }

        public boolean isOriginalUnmodified() {
            return preset == Preset.ORIGINAL
                    && upscaler2d == Upscaler2D.NONE
                    && !bilinear
                    && overlay == Overlay.NONE
                    && internalScale3d == 1
                    && !textureFiltering3d
                    && !antiAliasing3d
                    && !widescreenN64;
        }

        public boolean hasEnhancements() {
            return !isOriginalUnmodified();
        }

        public Settings withAutoDowngrade(boolean enabled) {
            return new Settings(preset, upscaler2d, bilinear, integerScale, overlay,
                    internalScale3d, textureFiltering3d, antiAliasing3d, widescreenN64, enabled);
        }

        /** Step down one quality level when FPS drops, preserving the user's autoDowngrade flag. */
        public Settings downgrade(ConsoleType type, boolean mobile) {
            if (preset == Preset.HIGH) {
                return forPreset(Preset.ENHANCED, type, mobile).withAutoDowngrade(autoDowngrade);
            }
            if (preset == Preset.ENHANCED || hasEnhancements()) {
                return forPreset(Preset.ORIGINAL, type, mobile).withAutoDowngrade(autoDowngrade);
            }
            return this;
        }

        public String serialize() {
            return preset.name()
                    + ";" + upscaler2d.name()
                    + ";" + (bilinear ? 1 : 0)
                    + ";" + (integerScale ? 1 : 0)
                    + ";" + overlay.name()
                    + ";" + internalScale3d
                    + ";" + (textureFiltering3d ? 1 : 0)
                    + ";" + (antiAliasing3d ? 1 : 0)
                    + ";" + (widescreenN64 ? 1 : 0)
                    + ";" + (autoDowngrade ? 1 : 0);
        }

        public static Settings parse(String encoded, ConsoleType type, boolean mobile) {
            if (encoded == null || encoded.isBlank()) {
                return forPreset(Preset.ORIGINAL, type, mobile);
            }
            String[] p = encoded.split(";");
            if (p.length < 10) {
                try {
                    return forPreset(Preset.valueOf(encoded.trim()), type, mobile);
                } catch (IllegalArgumentException ignored) {
                    return forPreset(Preset.ORIGINAL, type, mobile);
                }
            }
            try {
                return new Settings(
                        Preset.valueOf(p[0]),
                        Upscaler2D.valueOf(p[1]),
                        "1".equals(p[2]),
                        "1".equals(p[3]),
                        Overlay.valueOf(p[4]),
                        Integer.parseInt(p[5]),
                        "1".equals(p[6]),
                        "1".equals(p[7]),
                        "1".equals(p[8]),
                        "1".equals(p[9])
                );
            } catch (IllegalArgumentException ignored) {
                return forPreset(Preset.ORIGINAL, type, mobile);
            }
        }
    }

    /** Tracks sustained FPS drops and triggers automatic quality downgrade without oscillating. */
    public static final class Governor {
        private static final double DROP_RATIO = 0.85;
        private static final int CONSECUTIVE_SECONDS = 3;
        private int lowSeconds;

        public void reset() {
            lowSeconds = 0;
        }

        /** Feed a 1-second FPS sample during normal-speed playback; returns true when quality should step down. */
        public boolean recordSecond(int measuredFps, double nativeFps, Settings active) {
            if (active == null || !active.autoDowngrade() || !active.hasEnhancements()
                    || measuredFps <= 0 || nativeFps <= 0) {
                lowSeconds = 0;
                return false;
            }
            if (measuredFps < nativeFps * DROP_RATIO) {
                lowSeconds++;
                if (lowSeconds >= CONSECUTIVE_SECONDS) {
                    lowSeconds = 0;
                    return true;
                }
            } else {
                lowSeconds = 0;
            }
            return false;
        }
    }

    private static final String RESOURCE_PATH = "/org/emu/core/console-quality.properties";
    private static final Map<ConsoleType, Policy> DEFAULT_POLICIES = loadDefaultPolicies();

    private GraphicsQuality() { }

    public static Settings forPreset(Preset preset, ConsoleType type, boolean mobile) {
        Preset chosen = preset == null ? Preset.ORIGINAL : preset;
        Mode mode = modeFor(type);
        if (chosen == Preset.ORIGINAL) {
            return new Settings(Preset.ORIGINAL, Upscaler2D.NONE, false, true, Overlay.NONE,
                    1, false, false, false, true);
        }
        if (mode == Mode.TWO_D) {
            if (chosen == Preset.ENHANCED) {
                return mobile
                        ? new Settings(Preset.ENHANCED, Upscaler2D.NONE, true, false, Overlay.NONE,
                                1, false, false, false, true)
                        : new Settings(Preset.ENHANCED, Upscaler2D.SCALE2X, false, true, Overlay.NONE,
                                1, false, false, false, true);
            }
            // HIGH
            return mobile
                    ? new Settings(Preset.HIGH, Upscaler2D.SCALE2X, true, false, Overlay.NONE,
                            1, false, false, false, true)
                    : new Settings(Preset.HIGH, Upscaler2D.EDGE_SMOOTH, true, false, Overlay.NONE,
                            1, false, false, false, true);
        }
        // THREE_D (DS, N64 and future 3D consoles when enabled by policy)
        if (chosen == Preset.ENHANCED) {
            return mobile
                    ? new Settings(Preset.ENHANCED, Upscaler2D.NONE, true, false, Overlay.NONE,
                            1, true, false, false, true)
                    : new Settings(Preset.ENHANCED, Upscaler2D.NONE, false, true, Overlay.NONE,
                            2, true, false, false, true);
        }
        return mobile
                ? new Settings(Preset.HIGH, Upscaler2D.NONE, true, false, Overlay.NONE,
                        2, true, false, false, true)
                : new Settings(Preset.HIGH, Upscaler2D.NONE, true, false, Overlay.NONE,
                        2, true, true, false, true);
    }

    public static Mode modeFor(ConsoleType type) {
        if (type == null) return Mode.TWO_D;
        return policyFor(type).mode();
    }

    public static Policy policyFor(ConsoleType type) {
        if (type == null) {
            return new Policy(false, Mode.TWO_D, "Abra uma ROM para configurar a qualidade gráfica.");
        }
        return DEFAULT_POLICIES.getOrDefault(type, fallbackPolicy(type));
    }

    /**
     * Resolves console policy allowing external configuration overrides (e.g. ~/.emulador/console-quality.properties
     * or settings keys) so newly stabilized consoles can be enabled purely by configuration.
     */
    public static Policy policyFor(ConsoleType type, Properties overrides) {
        Policy base = policyFor(type);
        if (type == null || overrides == null || overrides.isEmpty()) return base;
        String key = type.name();
        String enabledVal = overrides.getProperty(key + ".enabled");
        String modeVal = overrides.getProperty(key + ".mode");
        String reasonVal = overrides.getProperty(key + ".reason");
        boolean enabled = enabledVal != null ? Boolean.parseBoolean(enabledVal.trim()) : base.enabled();
        Mode mode = modeVal != null ? parseMode(modeVal, base.mode()) : base.mode();
        String reason = reasonVal != null ? reasonVal.trim() : base.disabledReason();
        return new Policy(enabled, mode, reason);
    }

    public static Properties loadOverrides(Path file) {
        Properties props = new Properties();
        if (file == null || !Files.isRegularFile(file)) return props;
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            props.load(reader);
        } catch (IOException ignored) { }
        return props;
    }

    public static String consoleSettingKey(ConsoleType type) {
        return "quality.console." + type.name();
    }

    public static String gameSettingKey(String gameId) {
        return "quality.game." + gameId;
    }

    private static Map<ConsoleType, Policy> loadDefaultPolicies() {
        Properties props = new Properties();
        try (InputStream in = GraphicsQuality.class.getResourceAsStream(RESOURCE_PATH)) {
            if (in != null) {
                props.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) { }

        Map<ConsoleType, Policy> map = new EnumMap<>(ConsoleType.class);
        for (ConsoleType type : ConsoleType.values()) {
            Policy fallback = fallbackPolicy(type);
            String key = type.name();
            boolean enabled = props.containsKey(key + ".enabled")
                    ? Boolean.parseBoolean(props.getProperty(key + ".enabled").trim())
                    : fallback.enabled();
            Mode mode = parseMode(props.getProperty(key + ".mode"), fallback.mode());
            String reason = props.getProperty(key + ".reason", fallback.disabledReason()).trim();
            map.put(type, new Policy(enabled, mode, reason));
        }
        return Map.copyOf(map);
    }

    private static Mode parseMode(String raw, Mode fallback) {
        if (raw == null) return fallback;
        return switch (raw.trim().toUpperCase()) {
            case "2D", "TWO_D" -> Mode.TWO_D;
            case "3D", "THREE_D" -> Mode.THREE_D;
            default -> fallback;
        };
    }

    private static Policy fallbackPolicy(ConsoleType type) {
        return switch (type) {
            case GBA, GBC, NES -> new Policy(true, Mode.TWO_D, "");
            case NDS -> new Policy(false, Mode.THREE_D,
                    "Nintendo DS ainda está em estado experimental; a qualidade gráfica será habilitada quando a emulação sair desse estado.");
            case N64 -> new Policy(false, Mode.THREE_D,
                    "Nintendo 64 ainda está em estado experimental; a qualidade gráfica será habilitada quando a emulação sair desse estado.");
            case GAMECUBE -> new Policy(false, Mode.THREE_D,
                    "GameCube ainda está em estado experimental; a qualidade gráfica será habilitada quando o console passar a funcionar.");
            case N3DS -> new Policy(false, Mode.THREE_D,
                    "Nintendo 3DS ainda está em estado experimental; a qualidade gráfica será habilitada quando o console passar a funcionar.");
        };
    }
}
