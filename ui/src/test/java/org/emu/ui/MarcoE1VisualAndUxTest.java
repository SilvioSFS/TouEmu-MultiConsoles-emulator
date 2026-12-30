// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.AppInfo;
import org.emu.core.ConsoleType;
import org.emu.core.VisualGeneration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.SwingUtilities;
import java.awt.Dimension;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Marco E1 verification suite (Priority E — Visual & User Experience):
 * - All 6 visual generation levels (NES pixel -> 3DS real depth, frosted blur, parallax, vector font);
 * - JSON theme per console + high-contrast + animated interpolation + Larger Font ("Fonte maior");
 * - First-run BIOS Assistant (expected folder, found/missing/invalid checklist, "Selecionar pasta da BIOS",
 *   dismiss persistence, never showing "BIOS carregada" success notice);
 * - Remembered window size clamping, optional Control Hints, optional FPS toggle, PT/EN translations;
 * - Slogan "TouEmu, o emulador da nostalgia" across AppInfo, README, POM/installer, Release script and Android.
 */
final class MarcoE1VisualAndUxTest {
    @TempDir
    Path temp;

    @Test
    void visualGenerationLevels3dsBlurParallaxFontScaleAndInterpolationWorkAcrossAll7Consoles() throws Exception {
        // Verify exact 6-level progression from NES (1) to 3DS (6)
        assertEquals(1, VisualGeneration.forConsole(ConsoleType.NES).generation());
        assertEquals(1.0f, VisualGeneration.forConsole(ConsoleType.NES).pixelation(), 1e-4f);
        assertEquals(2, VisualGeneration.forConsole(ConsoleType.GBC).generation());
        assertEquals(2, VisualGeneration.forConsole(ConsoleType.GBA).generation());
        assertEquals(3, VisualGeneration.forConsole(ConsoleType.N64).generation());
        assertEquals(4, VisualGeneration.forConsole(ConsoleType.GAMECUBE).generation());
        assertEquals(5, VisualGeneration.forConsole(ConsoleType.NDS).generation());
        assertEquals(6, VisualGeneration.forConsole(ConsoleType.N3DS).generation());
        assertEquals(VisualGeneration.FontStyle.VECTOR, VisualGeneration.forConsole(ConsoleType.N3DS).fontStyle());

        // Larger font ("Fonte maior") scaling and interpolation
        var catalog = new ThemeFiles(temp.resolve("themes"));
        var settings = new DesktopSettings(temp.resolve("desktop.properties"), msg -> fail("Unexpected warning: " + msg));
        RetroTheme nesTheme = catalog.selected(ConsoleType.NES, settings, msg -> fail(msg))
                .appearance(ConsoleType.NES, true).withFontScale(1.0f);
        RetroTheme n3dsLarge = catalog.selected(ConsoleType.N3DS, settings, msg -> fail(msg))
                .appearance(ConsoleType.N3DS, true).withFontScale(1.25f);
        assertEquals(16.0f, nesTheme.font(16f).getSize2D(), 0.01f);
        assertEquals(20.0f, n3dsLarge.font(16f).getSize2D(), 0.01f);
        RetroTheme mid = RetroTheme.interpolate(nesTheme, n3dsLarge, 0.5f);
        assertEquals(1.125f, mid.fontScale(), 0.01f);
        assertEquals(18.0f, mid.font(16f).getSize2D(), 0.25f);

        // Paint welcome screen & bezel for every console including 3DS frosted blur + parallax (reduceMotion false & true)
        SwingUtilities.invokeAndWait(() -> {
            DisplayPanel panel = new DisplayPanel(() -> {});
            panel.setSize(640, 480);
            for (ConsoleType type : ConsoleType.values()) {
                RetroTheme theme = catalog.selected(type, settings, msg -> fail(msg))
                        .appearance(type, true).withFontScale(1.25f);
                for (boolean reduce : new boolean[]{false, true}) {
                    panel.setReduceMotion(reduce);
                    panel.setTheme(theme);
                    BufferedImage img = new BufferedImage(640, 480, BufferedImage.TYPE_INT_ARGB);
                    var g = img.createGraphics();
                    try {
                        panel.paint(g);
                    } finally {
                        g.dispose();
                    }
                    assertNotEquals(0, img.getRGB(320, 240));
                }
            }
            assertTrue(panel.getAccessibleContext().getAccessibleName().contains(AppInfo.SLOGAN));
            assertTrue(panel.getAccessibleContext().getAccessibleName().contains("3DS"));
        });
    }

    @Test
    void biosAssistantInspectsExpectedFolderFoundAndMissingFilesSelectSharedFolderAndNeverShowsBiosLoaded() throws Exception {
        String prevHome = System.getProperty("user.home");
        Path fakeHome = temp.resolve("home");
        Path emptyBios = temp.resolve("empty-bios");
        Path fullBios = temp.resolve("full-bios");
        Files.createDirectories(fakeHome);
        Files.createDirectories(emptyBios);
        Files.createDirectories(fullBios);

        // Populate fullBios with valid DS files + valid GBA BIOS
        Files.write(fullBios.resolve("bios7.bin"), new byte[16_384]);
        Files.write(fullBios.resolve("bios9.bin"), new byte[4_096]);
        Files.write(fullBios.resolve("firmware.bin"), new byte[262_144]);
        Files.write(fullBios.resolve("gba_bios.bin"), new byte[16_384]);

        try {
            System.setProperty("user.home", fakeHome.toString());
            BiosSettings bios = new BiosSettings(emptyBios.toString());
            DesktopSettings settings = new DesktopSettings(temp.resolve("prefs.properties"), msg -> fail(msg));

            // Empty folder: DS, GameCube and 3DS trigger first-run assistant; NES/GBC/GBA/N64 do not
            assertTrue(BiosAssistantDialog.shouldPromptFirstRun(bios, settings, ConsoleType.NDS));
            assertTrue(BiosAssistantDialog.shouldPromptFirstRun(bios, settings, ConsoleType.GAMECUBE));
            assertTrue(BiosAssistantDialog.shouldPromptFirstRun(bios, settings, ConsoleType.N3DS));
            assertFalse(BiosAssistantDialog.shouldPromptFirstRun(bios, settings, ConsoleType.NES));
            assertFalse(BiosAssistantDialog.shouldPromptFirstRun(bios, settings, ConsoleType.GBC));
            assertFalse(BiosAssistantDialog.shouldPromptFirstRun(bios, settings, ConsoleType.GBA));
            assertFalse(BiosAssistantDialog.shouldPromptFirstRun(bios, settings, ConsoleType.N64));

            var dsMissing = BiosAssistantDialog.inspectConsole(bios, ConsoleType.NDS);
            assertTrue(dsMissing.needsAttention());
            assertEquals(emptyBios.toAbsolutePath(), dsMissing.expectedFolder());
            assertEquals(3, dsMissing.files().size());
            assertTrue(dsMissing.files().stream().allMatch(f -> f.state() == BiosAssistantDialog.FileState.MISSING));
            String checklistMissing = BiosAssistantDialog.formatConsoleChecklist(dsMissing);
            assertTrue(checklistMissing.contains("Pasta esperada:"));
            assertTrue(checklistMissing.contains("Selecionar pasta da BIOS"));

            // Dismissing first-run assistant suppresses future auto-prompt for that console
            settings.set(BiosAssistantDialog.firstRunDismissKey(ConsoleType.NDS), true);
            assertFalse(BiosAssistantDialog.shouldPromptFirstRun(bios, settings, ConsoleType.NDS));
            assertTrue(BiosAssistantDialog.shouldPromptFirstRun(bios, settings, ConsoleType.N3DS));

            // Selecting shared BIOS folder binds DS/N64/GC/3DS + GBA immediately
            bios.selectSharedFolder(fullBios);
            var dsFound = BiosAssistantDialog.inspectConsole(bios, ConsoleType.NDS);
            assertFalse(dsFound.needsAttention(), "DS com bios7/bios9/firmware não deve precisar de atenção");
            assertEquals("", dsFound.plainWarning(), "BIOS encontrada não deve emitir aviso nem 'BIOS carregada'");
            assertTrue(dsFound.files().stream().allMatch(f -> f.state() == BiosAssistantDialog.FileState.FOUND));
            String report = BiosAssistantDialog.buildReport(bios);
            assertTrue(report.contains("Nintendo DS"));
            assertTrue(report.contains("Nintendo 3DS"));
            assertTrue(report.contains("Nintendo GameCube"));
            assertFalse(report.toLowerCase(Locale.ROOT).contains("bios carregada"),
                    "Não deve exibir mensagem de sucesso 'BIOS carregada'");

            // Invalid GBA BIOS size is reported clearly
            Files.write(fullBios.resolve("gba_bios.bin"), new byte[123]);
            var gbaInvalid = BiosAssistantDialog.inspectConsole(bios, ConsoleType.GBA);
            assertTrue(gbaInvalid.needsAttention());
            assertEquals(BiosAssistantDialog.FileState.INVALID, gbaInvalid.files().get(0).state());
        } finally {
            System.setProperty("user.home", prevHome);
        }
    }

    @Test
    void controlHintsWindowSizePersistenceShowFpsLargeFontAndUiTextEnPtWorkCorrectly() {
        // Control hints for welcome screen, all 7 consoles and linked DS in PT and EN
        Locale prev = UiText.locale();
        try {
            UiText.use("pt");
            assertTrue(ControlHints.forConsole(null, false).contains("Ctrl+O"));
            for (ConsoleType type : ConsoleType.values()) {
                String hint = ControlHints.forConsole(type, false);
                assertNotNull(hint);
                assertFalse(hint.isBlank(), "Dica de controle ausente para " + type);
            }
            assertTrue(ControlHints.forConsole(ConsoleType.NDS, true).contains("2 instâncias"));

            UiText.use("en");
            assertEquals("Larger font", UiText.text("Fonte maior"));
            assertEquals("Show FPS", UiText.text("Mostrar FPS"));
            assertEquals("Control hints", UiText.text("Dicas de controle"));
            assertEquals("Fit window to game", UiText.text("Ajustar janela ao jogo"));
            assertEquals("Select BIOS folder…", UiText.text("Selecionar pasta da BIOS…"));
            assertEquals("Continue anyway", UiText.text("Continuar mesmo assim"));
            assertTrue(ControlHints.forConsole(ConsoleType.NDS, false).contains("Bottom touch screen"));
        } finally {
            UiText.use(prev == Locale.ENGLISH ? "en" : "pt");
        }

        // Remembered window size clamping inside monitor work area
        Rectangle area = new Rectangle(0, 0, 1366, 728);
        assertEquals(new Dimension(1024, 680), ControlHints.clampWindowSize(1024, 680, area));
        assertEquals(new Dimension(1366, 728), ControlHints.clampWindowSize(3000, 2000, area));
        assertEquals(new Dimension(ControlHints.MIN_WINDOW_WIDTH, ControlHints.MIN_WINDOW_HEIGHT),
                ControlHints.clampWindowSize(120, 100, area));

        // Preferences persistence round-trip
        Path prefsFile = temp.resolve("ux.properties");
        var saved = new DesktopSettings(prefsFile, msg -> fail(msg));
        saved.set("window.customSize", true);
        saved.set("window.width", 1120);
        saved.set("window.height", 740);
        saved.set("display.showFps", false);
        saved.set("ui.controlHints", false);
        saved.set("ui.largeFont", true);
        saved.set("visual.evolution", true);
        saved.set("visual.reduceMotion", true);

        var reloaded = new DesktopSettings(prefsFile, msg -> fail(msg));
        assertTrue(reloaded.flag("window.customSize", false));
        assertEquals(1120, reloaded.number("window.width", 640, ControlHints.MIN_WINDOW_WIDTH, 16384));
        assertEquals(740, reloaded.number("window.height", 480, ControlHints.MIN_WINDOW_HEIGHT, 16384));
        assertFalse(reloaded.flag("display.showFps", true));
        assertFalse(reloaded.flag("ui.controlHints", true));
        assertTrue(reloaded.flag("ui.largeFont", false));
        assertTrue(reloaded.flag("visual.reduceMotion", false));
    }

    @Test
    void sloganTouEmuOEmuladorDaNostalgiaPresentInAllRequiredSurfaces() throws IOException {
        assertEquals("TouEmu, o emulador da nostalgia", AppInfo.SLOGAN);
        Path root = Path.of("..").toAbsolutePath().normalize();
        for (String rel : new String[]{
                "README.md",
                "pom.xml",
                "ui/pom.xml",
                ".github/scripts/prepare-release.py",
                "android/app/src/main/res/values/strings.xml"
        }) {
            Path p = root.resolve(rel);
            assertTrue(Files.isRegularFile(p), "Arquivo obrigatório ausente: " + p);
            String content = Files.readString(p, StandardCharsets.UTF_8);
            assertTrue(content.contains(AppInfo.SLOGAN), "Slogan ausente em " + rel);
        }
    }
}
