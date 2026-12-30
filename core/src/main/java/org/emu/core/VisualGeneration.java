// SPDX-License-Identifier: MIT
package org.emu.core;

import java.util.Locale;

/**
 * Generational visual evolution parameters (from 8-bit pure pixel art to 3DS depth/parallax).
 * Shared between desktop Swing themes and Android UI.
 */
public final class VisualGeneration {
    public enum FontStyle {
        PIXEL("Pixel pura"),
        PIXEL_SOFT("Pixel suave"),
        GEOMETRIC("Geométrica 3D"),
        VECTOR("Vetorial suave");

        private final String label;
        FontStyle(String label) { this.label = label; }
        public String label() { return label; }
    }

    public record Style(
            int generation,
            float pixelation,
            float depth,
            float bevel,
            float shadow,
            float gloss,
            FontStyle fontStyle,
            float animation
    ) {
        public Style {
            generation = Math.max(1, Math.min(6, generation));
            pixelation = clamp01(pixelation);
            depth = clamp01(depth);
            bevel = clamp01(bevel);
            shadow = clamp01(shadow);
            gloss = clamp01(gloss);
            fontStyle = fontStyle == null ? FontStyle.PIXEL : fontStyle;
            animation = clamp01(animation);
        }

        public int cornerRadius(int maxRadius) {
            float smoothness = (1f - pixelation) * (0.4f + 0.6f * Math.max(depth, gloss));
            return Math.round(maxRadius * smoothness);
        }

        public boolean usesVectorFont() {
            return fontStyle == FontStyle.VECTOR || fontStyle == FontStyle.GEOMETRIC;
        }

        public boolean usesAntiAliasedText() {
            return fontStyle != FontStyle.PIXEL;
        }
    }

    public enum Level {
        NES(1, "NES · Pixel puro",
                new Style(1, 1.00f, 0.00f, 0.00f, 0.00f, 0.00f, FontStyle.PIXEL, 0.15f)),
        GBC_GBA(2, "GBC / GBA · Pixel com bisel",
                new Style(2, 0.80f, 0.22f, 0.35f, 0.30f, 0.08f, FontStyle.PIXEL_SOFT, 0.30f)),
        N64(3, "N64 · 3D de poucos polígonos",
                new Style(3, 0.45f, 0.50f, 0.80f, 0.45f, 0.15f, FontStyle.GEOMETRIC, 0.45f)),
        GAMECUBE(4, "GameCube · Volumes arredondados",
                new Style(4, 0.15f, 0.68f, 0.60f, 0.62f, 0.72f, FontStyle.VECTOR, 0.65f)),
        NDS(5, "DS · Camadas de vidro",
                new Style(5, 0.10f, 0.82f, 0.42f, 0.55f, 0.80f, FontStyle.VECTOR, 0.80f)),
        N3DS(6, "3DS · Profundidade e paralaxe",
                new Style(6, 0.00f, 1.00f, 0.35f, 0.75f, 0.88f, FontStyle.VECTOR, 1.00f));

        private final int generation;
        private final String label;
        private final Style style;

        Level(int generation, String label, Style style) {
            this.generation = generation;
            this.label = label;
            this.style = style;
        }

        public int generation() { return generation; }
        public String label() { return label; }
        public Style style() { return style; }
    }

    /** Neutral retro style used when "Evolução visual" is turned off. */
    public static final Style FLAT_RETRO = new Style(1, 1.0f, 0.0f, 0.0f, 0.0f, 0.0f, FontStyle.PIXEL, 0.0f);

    /** High-contrast accessibility style: sharp readable edges, zero gloss/parallax distraction. */
    public static final Style HIGH_CONTRAST = new Style(1, 1.0f, 0.0f, 0.0f, 0.0f, 0.0f, FontStyle.VECTOR, 0.0f);

    private VisualGeneration() { }

    public static Style forConsole(ConsoleType console) {
        if (console == null) return Level.GBC_GBA.style();
        return switch (console) {
            case NES -> Level.NES.style();
            case GBC, GBA -> Level.GBC_GBA.style();
            case N64 -> Level.N64.style();
            case NDS -> Level.NDS.style();
            case GAMECUBE -> Level.GAMECUBE.style();
            case N3DS -> Level.N3DS.style();
        };
    }

    public static Level levelFor(int generation) {
        for (Level level : Level.values()) {
            if (level.generation == generation) return level;
        }
        return generation <= 1 ? Level.NES : Level.N3DS;
    }

    public static Level parseLevel(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String key = raw.trim().toUpperCase(Locale.ROOT);
        return switch (key) {
            case "1", "NES" -> Level.NES;
            case "2", "GB", "GBC", "GBA", "GBC_GBA", "HANDHELD" -> Level.GBC_GBA;
            case "3", "N64" -> Level.N64;
            case "4", "GC", "GCN", "GAMECUBE" -> Level.GAMECUBE;
            case "5", "DS", "NDS" -> Level.NDS;
            case "6", "3DS", "N3DS" -> Level.N3DS;
            default -> null;
        };
    }

    /** Smoothly interpolates visual parameters from one generation to another (cubic ease-in-out). */
    public static Style interpolate(Style from, Style to, float rawT) {
        float t = clamp01(rawT);
        if (t <= 0f) return from;
        if (t >= 1f) return to;
        float e = t < 0.5f ? 4f * t * t * t : 1f - (float) Math.pow(-2f * t + 2f, 3) * 0.5f;
        int gen = Math.round(lerp(from.generation(), to.generation(), e));
        return new Style(
                gen,
                lerp(from.pixelation(), to.pixelation(), e),
                lerp(from.depth(), to.depth(), e),
                lerp(from.bevel(), to.bevel(), e),
                lerp(from.shadow(), to.shadow(), e),
                lerp(from.gloss(), to.gloss(), e),
                e < 0.5f ? from.fontStyle() : to.fontStyle(),
                lerp(from.animation(), to.animation(), e)
        );
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float clamp01(float v) {
        if (Float.isNaN(v)) return 0f;
        return Math.max(0f, Math.min(1f, v));
    }
}
