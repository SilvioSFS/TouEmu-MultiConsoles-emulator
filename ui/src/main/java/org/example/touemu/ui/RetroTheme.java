package org.example.touemu.ui;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JMenu;
import javax.swing.UIManager;
import javax.swing.border.Border;
import javax.swing.plaf.ColorUIResource;
import javax.swing.plaf.FontUIResource;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontFormatException;
import java.io.IOException;

final class RetroTheme {
    static final Color DESK = new Color(0x1E1C2A);
    static final Color SHELL = new Color(0x353047);
    static final Color EDGE = new Color(0x181624);
    static final Color PANEL = new Color(0x2C283D);
    static final Color ACCENT = new Color(0xCAB8FF);
    static final Color INK = new Color(0xF5EEFB);
    static final Color MUTED = new Color(0xC3B9D1);
    static final Color LINE = new Color(0x5A506F);
    static final Color SELECTION = new Color(0x51466D);
    static final Color WARNING = new Color(0xF0CA95);

    private static final Font PIXEL = loadFont();

    private RetroTheme() {
    }

    static Font font(float size) {
        return PIXEL.deriveFont(size);
    }

    static void install() {
        UIManager.put("MenuBar.background", new ColorUIResource(SHELL));
        UIManager.put("MenuBar.foreground", new ColorUIResource(INK));
        UIManager.put("PopupMenu.border", BorderFactory.createLineBorder(LINE, 2));
        for (String widget : new String[]{"Menu", "MenuItem", "CheckBoxMenuItem", "RadioButtonMenuItem"}) {
            UIManager.put(widget + ".font", new FontUIResource(font(17)));
            UIManager.put(widget + ".foreground", new ColorUIResource(INK));
            UIManager.put(widget + ".background", new ColorUIResource(PANEL));
            UIManager.put(widget + ".selectionForeground", new ColorUIResource(INK));
            UIManager.put(widget + ".selectionBackground", new ColorUIResource(SELECTION));
            UIManager.put(widget + ".disabledForeground", new ColorUIResource(MUTED.darker()));
            UIManager.put(widget + ".acceleratorFont", new FontUIResource(font(15)));
            UIManager.put(widget + ".acceleratorForeground", new ColorUIResource(MUTED));
            UIManager.put(widget + ".acceleratorSelectionForeground", new ColorUIResource(INK));
        }
    }

    static void topMenu(JMenu menu) {
        menu.setOpaque(true);
        menu.setBorderPainted(true);
        menu.setBorder(beveledBorder(LINE, EDGE, 5, 12));
    }

    static void button(JButton button) {
        button.setFont(font(18));
        button.setBackground(ACCENT);
        button.setForeground(EDGE);
        button.setBorder(beveledBorder(INK, new Color(0x736799), 7, 16));
    }

    private static Border beveledBorder(Color light, Color dark, int vertical, int horizontal) {
        return BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 1, 2, 2, dark),
                BorderFactory.createCompoundBorder(
                        BorderFactory.createMatteBorder(1, 1, 0, 0, light),
                        BorderFactory.createEmptyBorder(vertical, horizontal, vertical, horizontal)));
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
}
