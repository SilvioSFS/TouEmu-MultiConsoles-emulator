package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.Video;
import org.example.touemu.core.VisualGeneration;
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
import java.awt.Point;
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
        assertEquals(8, catalog.entries(ThemeTest::failWarning).size());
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
        assertEquals(6, catalog.entries(ThemeTest::failWarning).size());
    }

    @Test
    void bundledThemesKeepTheirArtWhenEditedExportedAndReopened() throws IOException {
        var catalog = new ThemeFiles(temp.resolve("themes"));
        Path preferences = temp.resolve("desktop.properties");
        var settings = new DesktopSettings(preferences, ThemeTest::failWarning);
        assertSame(ThemeFiles.BUILTIN.theme(), catalog.selected(null, settings, ThemeTest::failWarning));
        for (ConsoleType type : new ConsoleType[]{ConsoleType.NDS, ConsoleType.N64}) {
            var theme = catalog.selected(type, settings, ThemeTest::failWarning);
            assertEquals(type == ConsoleType.NDS ? "DS · Polar" : "N64 · Grafite", theme.name());
            var original = theme.appearance(type);
            assertNotSame(RetroTheme.DEFAULT.logo(), original.logo());
            assertNotSame(RetroTheme.DEFAULT.icon(), original.icon());
            var edited = theme.withColors("Teste", Map.of(FRAME, Color.ORANGE));
            Path json = temp.resolve(type + ".json");
            ThemeFiles.write(json, edited);
            var copy = catalog.add(ThemeFiles.read(json));
            settings.set(ThemeFiles.key(type), copy.id());
            var reopened = new DesktopSettings(preferences, ThemeTest::failWarning);
            var appearance = catalog.selected(type, reopened, ThemeTest::failWarning).appearance(type);
            assertEquals(Color.ORANGE, appearance.color(FRAME));
            assertEquals(original.logo().getRGB(16, 8), appearance.logo().getRGB(16, 8));
            assertEquals(original.icon().getRGB(64, 32), appearance.icon().getRGB(64, 32));
            settings.set(ThemeFiles.key(type), ThemeFiles.BUILTIN.id());
            assertSame(ThemeFiles.BUILTIN.theme(), catalog.selected(type, settings, ThemeTest::failWarning));
        }
    }

    @Test
    void dsHingeSeparatesScreensWithoutStealingPixelsOrTouchCoordinates() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            var panel = new DisplayPanel(() -> {});
            panel.setScale(1);
            panel.setAspect(DisplayPanel.Aspect.FOUR_THREE);
            for (var video : new TestFrame[]{new TestFrame(256, 384), new TestFrame(512, 192), new TestFrame(256, 192)}) {
                panel.showVideo(ConsoleType.NDS, video);
                panel.setSize(panel.getPreferredSize());
                BufferedImage output = paint(panel);
                var origin = new Point(40, 17);
                assertEquals(new Point(0, 0), panel.videoPoint(origin));
                assertEquals(new Point(255, 191), panel.videoPoint(new Point(origin.x + 255, origin.y + 191)));
                assertEquals(Color.BLUE.getRGB(), output.getRGB(origin.x, origin.y));
                assertEquals(video.width(), panel.copyFrame().getWidth());
                assertEquals(video.height(), panel.copyFrame().getHeight());
                if (video.width() == 256 && video.height() == 192) continue;
                boolean stacked = video.height() == 384;
                int dx = stacked ? 0 : 256, dy = stacked ? 192 : 0;
                assertNull(panel.videoPoint(new Point(origin.x + dx, origin.y + dy)));
                int x = origin.x + dx + (stacked ? 0 : 24), y = origin.y + dy + (stacked ? 24 : 0);
                assertEquals(new Point(dx, dy), panel.videoPoint(new Point(x, y)));
                assertEquals(Color.GREEN.getRGB(), output.getRGB(x, y));
                assertEquals(new Point(video.width() - 1, video.height() - 1),
                        panel.videoPoint(new Point(x + 255, y + 191)));
            }
        });
    }

    @Test
    void scalingAndFiltersPreserveTheHingeAndTheN64PortsStayOutsideTheFrame() throws Exception {
        var catalog = new ThemeFiles(temp.resolve("themes"));
        var settings = new DesktopSettings(null, ThemeTest::failWarning);
        var graphite = catalog.selected(ConsoleType.N64, settings, ThemeTest::failWarning).appearance(ConsoleType.N64);
        SwingUtilities.invokeAndWait(() -> {
            var panel = new DisplayPanel(() -> {});
            panel.showVideo(ConsoleType.NDS, new TestFrame(256, 384));
            panel.setIntegerScale(false);
            panel.setAspect(DisplayPanel.Aspect.STRETCH);
            panel.setSize(701, 901);
            for (var filter : DisplayPanel.Filter.values()) {
                panel.setFilter(filter);
                BufferedImage output = paint(panel);
                assertEquals(new Point(128, 96), panel.videoPoint(new Point(351, 225)));
                assertNull(panel.videoPoint(new Point(351, 445)));
                assertEquals(new Point(128, 288), panel.videoPoint(new Point(351, 665)));
                assertEquals(0, output.getRGB(351, 225) & 0xFFFF00);
                assertEquals(0, output.getRGB(351, 665) & 0xFF00FF);
            }
            panel.setTheme(graphite);
            panel.setIntegerScale(true);
            panel.setFilter(DisplayPanel.Filter.PIXEL);
            panel.showVideo(ConsoleType.N64, new TestFrame(320, 240));
            panel.setSize(panel.getPreferredSize());
            BufferedImage output = paint(panel);
            var ports = java.util.List.of(FRAME_ACCENT, ACCENT, BUTTON_EDGE, WARNING);
            for (int i = 0; i < ports.size(); i++) {
                int x = panel.getWidth() / 2 - 54 + i * 36, y = panel.getHeight() - 14;
                assertEquals(graphite.color(ports.get(i)).getRGB(), output.getRGB(x, y));
                assertNull(panel.videoPoint(new Point(x, y)));
            }
            assertEquals(320, panel.copyFrame().getWidth());
            assertEquals(240, panel.copyFrame().getHeight());
        });
    }

    private static BufferedImage paint(DisplayPanel panel) {
        var output = new BufferedImage(panel.getWidth(), panel.getHeight(), BufferedImage.TYPE_INT_RGB);
        var graphics = output.createGraphics();
        try {
            panel.paint(graphics);
        } finally {
            graphics.dispose();
        }
        return output;
    }

    private record TestFrame(int width, int height) implements Video {
        @Override public void copyArgbTo(int[] pixels) {
            for (int i = 0; i < pixels.length; i++) {
                pixels[i] = (i % width >= 256 || i / width >= 192 ? Color.GREEN : Color.BLUE).getRGB();
            }
        }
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

    @Test
    void visualGenerationLevelsProgressFromPixelTo3dAndInterpolateSmoothly() {
        var nes = VisualGeneration.forConsole(ConsoleType.NES);
        var gba = VisualGeneration.forConsole(ConsoleType.GBA);
        var n64 = VisualGeneration.forConsole(ConsoleType.N64);
        var gc = VisualGeneration.Level.GAMECUBE.style();
        var nds = VisualGeneration.forConsole(ConsoleType.NDS);
        var n3ds = VisualGeneration.Level.N3DS.style();

        assertEquals(1, nes.generation());
        assertEquals(1.0f, nes.pixelation());
        assertEquals(0.0f, nes.depth());
        assertTrue(gba.bevel() > nes.bevel() && gba.shadow() > nes.shadow());
        assertTrue(n64.bevel() > gba.bevel() && n64.depth() > gba.depth());
        assertTrue(gc.gloss() > n64.gloss() && gc.depth() > n64.depth());
        assertTrue(nds.depth() > gc.depth() && nds.usesVectorFont());
        assertEquals(1.0f, n3ds.depth());
        assertEquals(0.0f, n3ds.pixelation());

        var mid = VisualGeneration.interpolate(nes, n3ds, 0.5f);
        assertEquals(0.5f, mid.depth(), 0.05f);
        assertEquals(0.5f, mid.pixelation(), 0.05f);

        var flat = ThemeFiles.BUILTIN.theme().appearance(ConsoleType.NDS, false);
        assertFalse(flat.evolutionEnabled());
        assertEquals(VisualGeneration.FLAT_RETRO, flat.visual());

        var panel = new DisplayPanel(() -> { });
        panel.setSize(panel.getPreferredSize());
        for (VisualGeneration.Level level : VisualGeneration.Level.values()) {
            var themed = new RetroTheme(ConsoleType.GBA, Map.of(), null, null, null, level.style(), true);
            panel.setTheme(themed);
            assertNotNull(paint(panel));
        }
        var blended = RetroTheme.interpolate(
                ThemeFiles.BUILTIN.theme().appearance(ConsoleType.NES, true),
                ThemeFiles.BUILTIN.theme().appearance(ConsoleType.NDS, true),
                0.5f);
        panel.setTheme(blended);
        assertNotNull(paint(panel));
    }

    @Test
    void themeJsonRoundTripsVisualBlockAndHighContrastThemeStaysReadable() throws IOException {
        Path source = temp.resolve("parallax3ds.json");
        Files.writeString(source, """
                {
                  "name": "3DS Profundo",
                  "colors": { "panel": "#101620", "ink": "#F2F7FF" },
                  "visual": {
                    "generation": "3DS",
                    "pixelation": 0.0,
                    "depth": 1.0,
                    "bevel": 0.35,
                    "shadow": 0.75,
                    "gloss": 0.88,
                    "fontStyle": "VECTOR",
                    "animation": 0.95
                  }
                }
                """);
        var loaded = ThemeFiles.read(source);
        assertNotNull(loaded.visual());
        assertEquals(6, loaded.visual().generation());
        assertEquals(1.0f, loaded.visual().depth(), 0.001f);
        assertEquals(VisualGeneration.FontStyle.VECTOR, loaded.visual().fontStyle());

        Path exported = temp.resolve("exported3ds.json");
        ThemeFiles.write(exported, loaded);
        var reread = ThemeFiles.read(exported);
        assertEquals(loaded.visual(), reread.visual());

        // Invalid visual values are rejected cleanly.
        Path bad = temp.resolve("bad-visual.json");
        Files.writeString(bad, "{\"name\":\"Ruim\",\"visual\":{\"depth\":1.5}}");
        assertThrows(IOException.class, () -> ThemeFiles.read(bad));

        // Bundled High Contrast theme is present and keeps maximum legibility.
        var catalog = new ThemeFiles(temp.resolve("themes"));
        var hcEntry = catalog.entries(ThemeTest::failWarning).stream()
                .filter(e -> e.id().equals("high-contrast")).findFirst().orElseThrow();
        var hc = hcEntry.theme().appearance(ConsoleType.NES, true);
        assertEquals(Color.BLACK, hc.color(PANEL));
        assertEquals(Color.WHITE, hc.text(INK, PANEL));
        assertEquals(0.0f, hc.visual().gloss());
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
