// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.ConsoleType;
import org.emu.core.VisualGeneration;

import javax.imageio.ImageIO;
import javax.swing.BorderFactory;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JMenu;
import javax.swing.JMenuBar;
import javax.swing.JMenuItem;
import javax.swing.JSlider;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import javax.swing.border.Border;
import javax.swing.plaf.ColorUIResource;
import javax.swing.plaf.FontUIResource;
import javax.swing.plaf.basic.BasicCheckBoxMenuItemUI;
import javax.swing.plaf.basic.BasicMenuBarUI;
import javax.swing.plaf.basic.BasicMenuItemUI;
import javax.swing.plaf.basic.BasicMenuUI;
import javax.swing.plaf.basic.BasicPopupMenuUI;
import javax.swing.plaf.basic.BasicRadioButtonMenuItemUI;
import java.awt.Color;
import java.awt.Component;
import java.awt.Font;
import java.awt.FontFormatException;
import java.awt.GradientPaint;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

import static org.emu.ui.RetroTheme.Role.*;

final class RetroTheme {
    enum Role {
        DESK("Fundo da janela", 0x1E1C2A), SHELL("Barra de menus", 0x353047),
        EDGE("Bordas escuras", 0x181624), PANEL("Fundo dos menus e do rodapé", 0x2C283D),
        ACCENT("Destaque", 0xCAB8FF), INK("Texto principal", 0xF5EEFB),
        MUTED("Texto secundário", 0xC3B9D1), LINE("Contornos", 0x5A506F),
        SELECTION("Opção selecionada", 0x51466D), WARNING("Avisos", 0xF0CA95),
        FRAME("Moldura", 0x353047), FRAME_LIGHT("Luz da moldura", 0x655B78),
        FRAME_ACCENT("Detalhes da moldura", 0xCAB8FF), RECESS("Contorno da tela", 0x14121B),
        WELCOME("Fundo da tela inicial", 0x191624), BUTTON_EDGE("Borda do botão inicial", 0x736799);

        final String label;
        final Color fallback;

        Role(String label, int rgb) {
            this.label = label;
            fallback = new Color(rgb);
        }

        String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private static final Font PIXEL = loadFont();
    private static final Font GEOMETRIC = new Font(Font.SANS_SERIF, Font.BOLD, 16);
    private static final Font VECTOR = new Font(Font.SANS_SERIF, Font.PLAIN, 16);
    private static final BufferedImage LOGO = loadImage("art/touemu-logo.png");
    private static final BufferedImage ICON = loadImage("art/touemu-icon.png");
    static final RetroTheme DEFAULT = new RetroTheme(null, Map.of(), null, null, null, null, true);

    private final EnumMap<Role, Color> colors = new EnumMap<>(Role.class);
    private final Font typeface;
    private final boolean customFont;
    private final BufferedImage logo;
    private final BufferedImage icon;
    private final VisualGeneration.Style visual;
    private final boolean evolutionEnabled;
    private final float fontScale;

    RetroTheme(ConsoleType console, Map<Role, Color> overrides, Font typeface, BufferedImage logo, BufferedImage icon) {
        this(console, overrides, typeface, logo, icon, null, true, 1.0f);
    }

    RetroTheme(ConsoleType console, Map<Role, Color> overrides, Font typeface, BufferedImage logo, BufferedImage icon,
               VisualGeneration.Style visual, boolean evolutionEnabled) {
        this(console, overrides, typeface, logo, icon, visual, evolutionEnabled, 1.0f);
    }

    RetroTheme(ConsoleType console, Map<Role, Color> overrides, Font typeface, BufferedImage logo, BufferedImage icon,
               VisualGeneration.Style visual, boolean evolutionEnabled, float fontScale) {
        if (console != null) {
            switch (console) {
                case GBA -> setFrame(0x50436E, 0x736493, 0xC5A7FF);
                case GBC -> setFrame(0x344D4B, 0x5D7771, 0xB5E2AF);
                case NES -> setFrame(0x494951, 0x73737D, 0xF28C88);
                case NDS -> setFrame(0xD8E0E8, 0xF2F6FA, 0x1D97C2);
                case N64 -> setFrame(0x484D55, 0x747C85, 0x39D592);
                case GAMECUBE -> setFrame(0x4B428A, 0x7D73C4, 0x9C8CFF);
                case N3DS -> setFrame(0x1B4666, 0x4FB7D4, 0x46D6E8);
            }
        }
        colors.putAll(overrides);
        this.customFont = typeface != null;
        this.typeface = typeface == null ? PIXEL : typeface;
        this.logo = logo == null ? LOGO : logo;
        this.icon = icon == null ? ICON : icon;
        this.evolutionEnabled = evolutionEnabled;
        this.visual = evolutionEnabled
                ? (visual != null ? visual : VisualGeneration.forConsole(console))
                : VisualGeneration.FLAT_RETRO;
        this.fontScale = Math.max(0.85f, Math.min(1.5f, Float.isNaN(fontScale) ? 1.0f : fontScale));
    }

    VisualGeneration.Style visual() {
        return visual;
    }

    boolean evolutionEnabled() {
        return evolutionEnabled;
    }

    float fontScale() {
        return fontScale;
    }

    RetroTheme withFontScale(float scale) {
        float clamped = Math.max(0.85f, Math.min(1.5f, Float.isNaN(scale) ? 1.0f : scale));
        if (Math.abs(clamped - this.fontScale) < 0.001f) return this;
        return new RetroTheme(null, colors, customFont ? typeface : null, logo, icon, visual, evolutionEnabled, clamped);
    }

    static RetroTheme interpolate(RetroTheme from, RetroTheme to, float t) {
        if (from == null || t >= 1f) return to;
        if (to == null || t <= 0f) return from;
        float e = t < 0.5f ? 4f * t * t * t : 1f - (float) Math.pow(-2f * t + 2f, 3) * 0.5f;
        EnumMap<Role, Color> blended = new EnumMap<>(Role.class);
        for (Role role : Role.values()) {
            blended.put(role, blendColor(from.color(role), to.color(role), e));
        }
        VisualGeneration.Style style = VisualGeneration.interpolate(from.visual, to.visual, t);
        RetroTheme pick = e < 0.5f ? from : to;
        float blendedScale = from.fontScale + (to.fontScale - from.fontScale) * e;
        return new RetroTheme(null, blended, pick.customFont ? pick.typeface : null,
                pick.logo, pick.icon, style, to.evolutionEnabled, blendedScale);
    }

    static Color blendColor(Color a, Color b, float t) {
        int r = Math.round(a.getRed() + (b.getRed() - a.getRed()) * t);
        int g = Math.round(a.getGreen() + (b.getGreen() - a.getGreen()) * t);
        int bl = Math.round(a.getBlue() + (b.getBlue() - a.getBlue()) * t);
        return new Color(Math.max(0, Math.min(255, r)),
                Math.max(0, Math.min(255, g)),
                Math.max(0, Math.min(255, bl)));
    }

    private void setFrame(int face, int light, int accent) {
        colors.put(FRAME, new Color(face));
        colors.put(FRAME_LIGHT, new Color(light));
        colors.put(FRAME_ACCENT, new Color(accent));
    }

    Font font(float size) {
        float scaled = size * fontScale;
        if (!customFont && evolutionEnabled && visual.usesVectorFont()) {
            Font base = visual.fontStyle() == VisualGeneration.FontStyle.GEOMETRIC ? GEOMETRIC : VECTOR;
            return base.deriveFont(scaled);
        }
        return typeface.deriveFont(scaled);
    }

    Color color(Role role) {
        return colors.getOrDefault(role, role.fallback);
    }

    Color text(Role foreground, Role background) {
        return readable(color(foreground), color(background), 4.5);
    }

    BufferedImage logo() {
        return logo;
    }

    BufferedImage icon() {
        return icon;
    }

    void applyMenus(JMenuBar menuBar) {
        installMenuDefaults();
        SwingUtilities.updateComponentTreeUI(menuBar);
        menuBar.setBackground(color(SHELL));
        menuBar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(evolutionEnabled && visual.gloss() > 0.35f ? 1 : 0, 0,
                        evolutionEnabled && visual.shadow() > 0.4f ? 3 : 2, 0, color(EDGE)),
                BorderFactory.createEmptyBorder(5, 10, 5, 10)));
        for (int i = 0; i < menuBar.getMenuCount(); i++) {
            JMenu menu = menuBar.getMenu(i);
            menu.setOpaque(true);
            menu.setBorderPainted(true);
            menu.setBorder(generationBorder(color(LINE), color(EDGE), 5, 12));
            stylePopup(menu);
        }
    }

    private void installMenuDefaults() {
        // Keep menu painting consistent while the rest of Swing uses its configured look and feel.
        UIManager.put("MenuBarUI", BasicMenuBarUI.class.getName());
        UIManager.put("PopupMenuUI", BasicPopupMenuUI.class.getName());
        UIManager.put("MenuUI", BasicMenuUI.class.getName());
        UIManager.put("MenuItemUI", BasicMenuItemUI.class.getName());
        UIManager.put("CheckBoxMenuItemUI", BasicCheckBoxMenuItemUI.class.getName());
        UIManager.put("RadioButtonMenuItemUI", BasicRadioButtonMenuItemUI.class.getName());
        putColor("MenuBar.background", color(SHELL));
        putColor("MenuBar.foreground", text(INK, SHELL));
        putColor("PopupMenu.background", color(PANEL));
        putColor("PopupMenu.foreground", text(INK, PANEL));
        UIManager.put("PopupMenu.border", BorderFactory.createLineBorder(color(LINE), 2));
        Color normal = text(INK, PANEL);
        Color selected = text(INK, SELECTION);
        Color disabled = readable(color(MUTED).darker(), color(PANEL), 3);
        var empty = new MenuGlyph(Glyph.NONE, normal, selected, disabled);
        for (String widget : new String[]{"Menu", "MenuItem", "CheckBoxMenuItem", "RadioButtonMenuItem"}) {
            UIManager.put(widget + ".font", new FontUIResource(font(17)));
            putColor(widget + ".foreground", normal);
            putColor(widget + ".background", color(PANEL));
            putColor(widget + ".selectionForeground", selected);
            putColor(widget + ".selectionBackground", color(SELECTION));
            putColor(widget + ".disabledForeground", disabled);
            UIManager.put(widget + ".acceleratorFont", new FontUIResource(font(15)));
            putColor(widget + ".acceleratorForeground", text(MUTED, PANEL));
            putColor(widget + ".acceleratorSelectionForeground", selected);
            UIManager.put(widget + ".arrowIcon", empty);
            UIManager.put(widget + ".checkIcon", empty);
        }
        UIManager.put("Menu.arrowIcon", new MenuGlyph(Glyph.ARROW, normal, selected, disabled));
        UIManager.put("CheckBoxMenuItem.checkIcon", new MenuGlyph(Glyph.CHECK, normal, selected, disabled));
        UIManager.put("RadioButtonMenuItem.checkIcon", new MenuGlyph(Glyph.RADIO, normal, selected, disabled));
    }

    private void stylePopup(JMenu menu) {
        var popup = menu.getPopupMenu();
        popup.updateUI();
        popup.setOpaque(true);
        popup.setBackground(color(PANEL));
        popup.setBorder(BorderFactory.createLineBorder(color(LINE), 2));
        for (Component item : menu.getMenuComponents()) {
            if (item instanceof JMenu nested) {
                stylePopup(nested);
            } else if (item instanceof JSlider slider) {
                slider.setBackground(color(PANEL));
                slider.setForeground(text(MUTED, PANEL));
                if (slider.getLabelTable() != null) {
                    var labels = slider.getLabelTable().elements();
                    while (labels.hasMoreElements()) {
                        if (labels.nextElement() instanceof Component label) {
                            label.setForeground(text(MUTED, PANEL));
                            label.setFont(font(15));
                        }
                    }
                }
            }
        }
    }

    void button(JButton button) {
        button.setFont(font(18));
        button.setBackground(color(ACCENT));
        button.setForeground(text(EDGE, ACCENT));
        button.setBorder(generationBorder(color(INK), color(BUTTON_EDGE), 7, 16));
    }

    Border indicatorBorder(int vertical, int horizontal) {
        return generationBorder(color(LINE), color(EDGE), vertical, horizontal);
    }

    private Border generationBorder(Color light, Color dark, int vertical, int horizontal) {
        if (!evolutionEnabled || (visual.pixelation() >= 0.9f && visual.bevel() < 0.1f && visual.depth() < 0.1f)) {
            return BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(dark, 2),
                    BorderFactory.createEmptyBorder(vertical, horizontal, vertical, horizontal));
        }
        int radius = visual.cornerRadius(12);
        if (radius <= 2) {
            int bevelPx = visual.bevel() >= 0.6f ? 2 : 1;
            return BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(1, 1, 1 + bevelPx, 1 + bevelPx, dark),
                    BorderFactory.createCompoundBorder(
                            BorderFactory.createMatteBorder(bevelPx, bevelPx, 0, 0, light),
                            BorderFactory.createEmptyBorder(vertical, horizontal, vertical, horizontal)));
        }
        return new GenerationBorder(light, dark, radius, visual.gloss(), visual.shadow(), vertical, horizontal);
    }

    private record GenerationBorder(Color light, Color dark, int radius, float gloss, float shadow,
                                    int vertical, int horizontal) implements Border {
        @Override
        public void paintBorder(Component c, Graphics g, int x, int y, int w, int h) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                if (shadow > 0.25f) {
                    g2.setColor(new Color(0, 0, 0, Math.min(110, Math.round(shadow * 95))));
                    g2.drawRoundRect(x + 1, y + 2, w - 3, h - 3, radius, radius);
                }
                if (gloss > 0.35f) {
                    int alpha = Math.min(90, Math.round(gloss * 85));
                    g2.setPaint(new GradientPaint(x, y, new Color(255, 255, 255, alpha),
                            x, y + Math.max(4, h / 2), new Color(255, 255, 255, 0)));
                    g2.fillRoundRect(x + 1, y + 1, w - 2, Math.max(2, h / 2), radius, radius);
                }
                g2.setColor(dark);
                g2.drawRoundRect(x, y, w - 1, h - 1, radius, radius);
                g2.setColor(new Color(light.getRed(), light.getGreen(), light.getBlue(), 150));
                g2.drawRoundRect(x + 1, y + 1, w - 3, h - 3, Math.max(1, radius - 1), Math.max(1, radius - 1));
            } finally {
                g2.dispose();
            }
        }

        @Override
        public Insets getBorderInsets(Component c) {
            return new Insets(vertical + 2, horizontal + 2, vertical + 2, horizontal + 2);
        }

        @Override
        public boolean isBorderOpaque() {
            return false;
        }
    }

    private static void putColor(String key, Color color) {
        UIManager.put(key, new ColorUIResource(color));
    }

    static Color readable(Color foreground, Color background, double minimum) {
        double fg = luminance(foreground) + 0.05;
        double bg = luminance(background) + 0.05;
        if (Math.max(fg, bg) / Math.min(fg, bg) >= minimum) {
            return foreground;
        }
        return 1.05 / bg > bg / 0.05 ? Color.WHITE : Color.BLACK;
    }

    private static double luminance(Color color) {
        return 0.2126 * linear(color.getRed()) + 0.7152 * linear(color.getGreen()) + 0.0722 * linear(color.getBlue());
    }

    private static double linear(int component) {
        double value = component / 255.0;
        return value <= 0.04045 ? value / 12.92 : Math.pow((value + 0.055) / 1.055, 2.4);
    }

    private static Font loadFont() {
        try (var input = RetroTheme.class.getResourceAsStream("font/PixelifySans-Regular.ttf")) {
            if (input != null) {
                return Font.createFont(Font.TRUETYPE_FONT, input);
            }
        } catch (IOException | FontFormatException e) {
            System.err.println("Não foi possível carregar a fonte da interface: " + e.getMessage());
        }
        return new Font(Font.MONOSPACED, Font.PLAIN, 16);
    }

    private static BufferedImage loadImage(String path) {
        try (var input = RetroTheme.class.getResourceAsStream(path)) {
            return input == null ? null : ImageIO.read(input);
        } catch (IOException e) {
            return null;
        }
    }

    private enum Glyph { NONE, ARROW, CHECK, RADIO }

    private record MenuGlyph(Glyph glyph, Color normal, Color selected, Color disabled) implements Icon {
        @Override public int getIconWidth() { return glyph == Glyph.NONE ? 0 : 10; }
        @Override public int getIconHeight() { return getIconWidth(); }

        @Override
        public void paintIcon(Component component, Graphics graphics, int x, int y) {
            var item = (JMenuItem) component;
            var model = item.getModel();
            var surface = graphics.create(x, y, getIconWidth(), getIconHeight());
            try {
                surface.setColor(!model.isEnabled() ? disabled
                        : model.isArmed() || item instanceof JMenu && model.isSelected() ? selected : normal);
                switch (glyph) {
                    case NONE -> { }
                    case ARROW -> {
                        int side = item.getComponentOrientation().isLeftToRight() ? 1 : -1;
                        surface.drawLine(5 - 2 * side, 2, 5 + side, 5);
                        surface.drawLine(5 + side, 5, 5 - 2 * side, 8);
                    }
                    case CHECK -> {
                        surface.drawRect(1, 1, 7, 7);
                        if (model.isSelected()) {
                            surface.drawLine(2, 4, 4, 6);
                            surface.drawLine(4, 6, 7, 3);
                        }
                    }
                    case RADIO -> {
                        surface.drawOval(1, 1, 7, 7);
                        if (model.isSelected()) {
                            surface.fillOval(3, 3, 4, 4);
                        }
                    }
                }
            } finally {
                surface.dispose();
            }
        }
    }
}
