package org.example.touemu.android;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.VisualGeneration;

import java.util.Locale;

/**
 * Console-specific color palettes matching desktop RetroTheme, with customizable accent/frame/desk
 * overrides persisted per console in AndroidSettings.
 */
final class AndroidTheme {
    record Palette(int desk, int shell, int panel, int frame, int accent, int ink, int muted) {}

    enum Preset {
        DEFAULT("Padrão do console", 0, 0, 0),
        CLASSIC_PURPLE("Roxo retrô", 0xFF1E1C2A, 0xFF353047, 0xFFCAB8FF),
        EMERALD("Verde portátil", 0xFF14211F, 0xFF28423F, 0xFFB5E2AF),
        CRIMSON("Famicom / NES", 0xFF221A1D, 0xFF494951, 0xFFF28C88),
        COBALT("DS Azul", 0xFF161D2A, 0xFF2C364A, 0xFF8CC8FF),
        FOREST("N64 Esmeralda", 0xFF16211A, 0xFF2F3A32, 0xFF8CE6A8),
        MIDNIGHT("Preto OLED", 0xFF000000, 0xFF141418, 0xFF80D8FF),
        HIGH_CONTRAST("Alto contraste", 0xFF000000, 0xFF000000, 0xFFFFE600);

        final String label;
        final int desk;
        final int frame;
        final int accent;

        Preset(String label, int desk, int frame, int accent) {
            this.label = label;
            this.desk = desk;
            this.frame = frame;
            this.accent = accent;
        }
    }

    private AndroidTheme() {}

    static Palette defaultFor(ConsoleType console) {
        if (console == null) {
            return new Palette(0xFF1E1C2A, 0xFF353047, 0xFF2C283D, 0xFF353047, 0xFFCAB8FF, 0xFFF5EEFB, 0xFFC3B9D1);
        }
        return switch (console) {
            case GBA -> new Palette(0xFF1E1C2A, 0xFF3B3154, 0xFF2C253F, 0xFF50436E, 0xFFC5A7FF, 0xFFF5EEFB, 0xFFC3B9D1);
            case GBC -> new Palette(0xFF172322, 0xFF283E3C, 0xFF1F3130, 0xFF344D4B, 0xFFB5E2AF, 0xFFF1F9F2, 0xFFB7D0BB);
            case NES -> new Palette(0xFF1F1E22, 0xFF3A3A42, 0xFF2C2C33, 0xFF494951, 0xFFF28C88, 0xFFF7F2F2, 0xFFC9C2C2);
            case NDS -> new Palette(0xFF171D28, 0xFF263144, 0xFF1E2636, 0xFF2C364A, 0xFF8CC8FF, 0xFFF0F6FF, 0xFFB7C9DF);
            case N64 -> new Palette(0xFF17211B, 0xFF26352B, 0xFF1E2A22, 0xFF2F3A32, 0xFF8CE6A8, 0xFFF0FBF3, 0xFFB6D2BF);
            case GAMECUBE -> new Palette(0xFF17162B, 0xFF3C356E, 0xFF252147, 0xFF4B428A, 0xFF9C8CFF, 0xFFF6F5FF, 0xFFC9C5E6);
            case N3DS -> new Palette(0xFF0D1622, 0xFF15324A, 0xFF132436, 0xFF1B4666, 0xFF46D6E8, 0xFFF2FAFF, 0xFFB6D2E0);
        };
    }

    static String keyFor(ConsoleType console) {
        return "theme." + (console == null ? "default" : console.name().toLowerCase(Locale.ROOT));
    }

    static Palette resolve(ConsoleType console, AndroidSettings settings) {
        Palette base = defaultFor(console);
        if (settings == null) return base;
        Preset preset = settings.option(keyFor(console), Preset.DEFAULT);
        if (preset == Preset.DEFAULT) return base;
        if (preset == Preset.HIGH_CONTRAST) {
            return new Palette(0xFF000000, 0xFF000000, 0xFF000000, 0xFFFFFFFF, 0xFFFFE600, 0xFFFFFFFF, 0xFFE6E6E6);
        }
        return new Palette(preset.desk, preset.frame, blendDark(preset.frame, preset.desk),
                preset.frame, preset.accent, base.ink(), base.muted());
    }

    static VisualGeneration.Style styleFor(ConsoleType console, AndroidSettings settings) {
        if (settings != null && !settings.flag("visual.evolution", true)) {
            return VisualGeneration.FLAT_RETRO;
        }
        if (settings != null && settings.option(keyFor(console), Preset.DEFAULT) == Preset.HIGH_CONTRAST) {
            return VisualGeneration.HIGH_CONTRAST;
        }
        return VisualGeneration.forConsole(console);
    }

    private static int blendDark(int a, int b) {
        int r = (((a >>> 16) & 255) + ((b >>> 16) & 255)) >>> 1;
        int g = (((a >>> 8) & 255) + ((b >>> 8) & 255)) >>> 1;
        int bl = ((a & 255) + (b & 255)) >>> 1;
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }
}
