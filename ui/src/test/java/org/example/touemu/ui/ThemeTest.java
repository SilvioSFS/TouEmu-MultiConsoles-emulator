package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import javax.swing.JCheckBoxMenuItem;
import javax.swing.JMenu;
import javax.swing.JMenuBar;
import javax.swing.JRadioButtonMenuItem;
import javax.swing.JSlider;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;

import static org.example.touemu.ui.RetroTheme.Role.*;
import static org.junit.jupiter.api.Assertions.*;

class ThemeTest {
    @TempDir
    Path temp;

    @Test
    void aThemeRoundTripsWithItsAssetsAndIsAssignedPerConsole() throws IOException {
        Path source = temp.resolve("cobre.json");
        String font;
        try (var input = RetroTheme.class.getResourceAsStream("font/PixelifySans-Regular.ttf")) {
            font = Base64.getEncoder().encodeToString(input.readAllBytes());
        }
        String logo = png(Color.ORANGE, 8);
        String icon = png(Color.BLUE, 4);
        Files.writeString(source, """
                {"name":"Cobre", "colors":{"panel":"#292015", "frame":"#886133"},
                 "fontTtf":"%s", "logoPng":"%s", "iconPng":"%s"}
                """.formatted(font, logo, icon));
        var catalog = new ThemeFiles(temp.resolve("themes"));
        var imported = catalog.add(ThemeFiles.read(source));
        var edited = catalog.add(imported.theme().withColors("Cobre claro", Map.of(PANEL, Color.WHITE)));
        Path destination = temp.resolve("exportado.json");
        ThemeFiles.write(destination, edited.theme());
        var exported = ThemeFiles.read(destination);
        assertEquals("Cobre claro", exported.name());
        assertEquals(Color.WHITE, exported.colors().get(PANEL));
        assertEquals(Color.ORANGE.getRGB(), exported.appearance(null).logo().getRGB(0, 0));
        assertEquals(Color.BLUE.getRGB(), exported.appearance(null).icon().getRGB(0, 0));
        assertEquals(RetroTheme.DEFAULT.font(17).getFontName(), exported.appearance(null).font(17).getFontName());

        Path preferences = temp.resolve("desktop.properties");
        var settings = new DesktopSettings(preferences, ThemeTest::failWarning);
        settings.set(ThemeFiles.key(ConsoleType.GBA), imported.id());
        settings.set(ThemeFiles.key(ConsoleType.NES), edited.id());
        var reopened = new DesktopSettings(preferences, ThemeTest::failWarning);
        var gba = catalog.selected(ConsoleType.GBA, reopened, ThemeTest::failWarning).appearance(ConsoleType.GBA);
        var gbc = catalog.selected(ConsoleType.GBC, reopened, ThemeTest::failWarning).appearance(ConsoleType.GBC);
        var nes = catalog.selected(ConsoleType.NES, reopened, ThemeTest::failWarning).appearance(ConsoleType.NES);
        assertEquals(new Color(0x886133), gba.color(FRAME));
        assertEquals(new Color(0x344D4B), gbc.color(FRAME));
        assertEquals(new Color(0x494951), nes.color(FRAME));
        assertEquals(Color.WHITE, nes.color(PANEL));
        assertEquals(3, catalog.entries(ThemeTest::failWarning).size());
    }

    @Test
    void invalidImportsAreRejectedAndAMissingThemeFallsBackToRetro() throws IOException {
        Path source = temp.resolve("invalido.json");
        for (String json : new String[] {"[]", "{\"name\":\"\"}", "{\"name\":\"A\",\"name\":\"B\"}",
                "{\"name\":\"A\",\"colors\":{\"frame\":\"#1234\"}}", "{\"name\":\"A\"}{}",
                "{\"name\":\"A\",\"logoPng\":\"%s\"}".formatted(png(Color.WHITE, 513))}) {
            Files.writeString(source, json);
            assertThrows(IOException.class, () -> ThemeFiles.read(source));
        }
        var catalog = new ThemeFiles(temp.resolve("themes"));
        var settings = new DesktopSettings(temp.resolve("desktop.properties"), ThemeTest::failWarning);
        settings.set(ThemeFiles.key(ConsoleType.GBA), "00000000-0000-0000-0000-000000000000");
        var fallback = catalog.selected(ConsoleType.GBA, settings, message -> assertNotNull(message));
        assertEquals(new Color(0x50436E), fallback.appearance(ConsoleType.GBA).color(FRAME));
        assertEquals(1, catalog.entries(ThemeTest::failWarning).size());
    }

    @Test
    void menusPaintReadableLabelsInBothTheRetroAndALightTheme() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            var previous = UIManager.getLookAndFeel();
            try {
                for (String look : new String[] {"javax.swing.plaf.metal.MetalLookAndFeel",
                        "javax.swing.plaf.nimbus.NimbusLookAndFeel"}) {
                    UIManager.setLookAndFeel(look);
                    JMenuBar bar = new JMenuBar();
                    JMenu file = new JMenu("Arquivo");
                    JMenu recent = new JMenu("Recentes");
                    recent.add("Jogo");
                    var hovered = new JRadioButtonMenuItem("Escala inteira", true);
                    var disabled = new JCheckBoxMenuItem("Estado automático", true);
                    disabled.setEnabled(false);
                    file.add(recent);
                    file.add(hovered);
                    file.add(disabled);
                    bar.add(file);
                    if (look.contains("metal")) {
                        var volume = new JSlider();
                        file.add(volume);
                        RetroTheme.DEFAULT.applyMenus(bar);
                        assertEquals(RetroTheme.DEFAULT.color(PANEL), volume.getBackground());
                    }
                    var light = new RetroTheme(null, Map.of(PANEL, Color.WHITE, INK, Color.WHITE, SELECTION,
                            new Color(0xF2EB98)), null, null, null);
                    assertMenuPixels(RetroTheme.DEFAULT, bar, file, recent, hovered);
                    assertMenuPixels(light, bar, file, recent, hovered);
                    assertEquals(Color.BLACK, recent.getForeground());
                }
            } catch (ReflectiveOperationException | javax.swing.UnsupportedLookAndFeelException e) {
                fail(e);
            } finally {
                try {
                    UIManager.setLookAndFeel(previous);
                    RetroTheme.DEFAULT.applyMenus(new JMenuBar());
                } catch (javax.swing.UnsupportedLookAndFeelException e) {
                    fail(e);
                }
            }
        });
    }

    private static void assertMenuPixels(RetroTheme theme, JMenuBar bar, JMenu root, JMenu submenu,
                                         JRadioButtonMenuItem hovered) {
        theme.applyMenus(bar);
        var popup = root.getPopupMenu();
        hovered.getModel().setArmed(true);
        popup.setSize(260, popup.getPreferredSize().height);
        popup.doLayout();
        var output = new BufferedImage(popup.getWidth(), popup.getHeight(), BufferedImage.TYPE_INT_RGB);
        var graphics = output.createGraphics();
        try {
            popup.printAll(graphics);
        } finally {
            graphics.dispose();
        }
        assertEquals(theme.color(PANEL).getRGB(), output.getRGB(216, submenu.getY() + submenu.getHeight() / 2));
        assertEquals(theme.color(SELECTION).getRGB(), output.getRGB(216, hovered.getY() + hovered.getHeight() / 2));
        assertEquals(theme.color(PANEL), submenu.getPopupMenu().getBackground());
    }

    private static String png(Color color, int size) throws IOException {
        var image = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setColor(color);
            graphics.fillRect(0, 0, size, size);
        } finally {
            graphics.dispose();
        }
        var data = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, "png", data));
        return Base64.getEncoder().encodeToString(data.toByteArray());
    }

    private static void failWarning(String message) {
        fail(message);
    }
}
