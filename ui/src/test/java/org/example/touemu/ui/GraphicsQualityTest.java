package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.GraphicsQuality;
import org.example.touemu.core.PixelScaler;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class GraphicsQualityTest {
    @Test
    void policyEnablesOnlyWorkingConsolesByDefaultAndSupportsConfigOverrides() {
        assertTrue(GraphicsQuality.policyFor(ConsoleType.GBA).enabled());
        assertTrue(GraphicsQuality.policyFor(ConsoleType.GBC).enabled());
        assertTrue(GraphicsQuality.policyFor(ConsoleType.NES).enabled());
        assertEquals(GraphicsQuality.Mode.TWO_D, GraphicsQuality.policyFor(ConsoleType.GBA).mode());

        var nds = GraphicsQuality.policyFor(ConsoleType.NDS);
        var n64 = GraphicsQuality.policyFor(ConsoleType.N64);
        assertFalse(nds.enabled());
        assertFalse(n64.enabled());
        assertEquals(GraphicsQuality.Mode.THREE_D, nds.mode());
        assertEquals(GraphicsQuality.Mode.THREE_D, n64.mode());
        assertFalse(nds.disabledReason().isBlank());
        assertFalse(n64.disabledReason().isBlank());

        // Enabling a newly stabilized console via config requires no code changes.
        Properties overrides = new Properties();
        overrides.setProperty("NDS.enabled", "true");
        overrides.setProperty("N64.enabled", "true");
        assertTrue(GraphicsQuality.policyFor(ConsoleType.NDS, overrides).enabled());
        assertTrue(GraphicsQuality.policyFor(ConsoleType.N64, overrides).enabled());
    }

    @Test
    void scale2xSmoothsDiagonalCornersAndPreservesFlatRegions() {
        int bg = 0xFF000000;
        int fg = 0xFFFF0000;
        // 3x3 image with an L-shaped red corner touching center from N and W:
        //  B R B
        //  R B B
        //  B B B
        int[] src = {
                bg, fg, bg,
                fg, bg, bg,
                bg, bg, bg
        };
        int[] dst = new int[6 * 6];
        PixelScaler.scale2x(src, 3, 3, dst);

        // Center pixel (1,1) expands to (2..3, 2..3). Since N==W==fg and N!=S and W!=E, top-left subpixel (2,2) becomes fg.
        assertEquals(fg, dst[2 * 6 + 2]);
        assertEquals(bg, dst[2 * 6 + 3]);
        assertEquals(bg, dst[3 * 6 + 2]);
        assertEquals(bg, dst[3 * 6 + 3]);

        // Bottom-right flat pixel (2,2) stays completely bg.
        assertEquals(bg, dst[4 * 6 + 4]);
        assertEquals(bg, dst[5 * 6 + 5]);
    }

    @Test
    void edgeSmooth2xAndAntiAliasPreserveUniformAreasAndSoftenHighContrastEdges() {
        int black = 0xFF000000;
        int white = 0xFFFFFFFF;
        int[] flat = new int[16];
        java.util.Arrays.fill(flat, 0xFF224466);
        int[] flat2x = new int[64];
        PixelScaler.edgeSmooth2x(flat, 4, 4, flat2x);
        for (int px : flat2x) assertEquals(0xFF224466, px);

        int[] diag = {
                white, white, black,
                white, black, black,
                black, black, black
        };
        int[] smooth = new int[36];
        PixelScaler.edgeSmooth2x(diag, 3, 3, smooth);
        // Center (1,1) top-left corner (2,2) should be softened above pure black.
        assertTrue((smooth[2 * 6 + 2] & 255) > 100);

        int[] aaOut = new int[9];
        PixelScaler.antiAlias(diag, 3, 3, aaOut);
        assertTrue((aaOut[4] & 255) > 0 && (aaOut[4] & 255) < 255);
    }

    @Test
    void originalModeProducesBitForBitIdenticalOutputAndEnhancedScales2x() {
        int w = 16, h = 12;
        int[] frame = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                frame[y * w + x] = ((x + y) & 1) == 0 ? 0xFF102030 : 0xFFE0C0A0;
            }
        }
        var panel = new DisplayPanel(() -> { });
        panel.showPixels(ConsoleType.GBA, w, h, frame);
        int[] baseline = ((DataBufferInt) panel.processedFrameForTest().getRaster().getDataBuffer()).getData().clone();

        panel.setQuality(GraphicsQuality.forPreset(GraphicsQuality.Preset.ORIGINAL, ConsoleType.GBA, false));
        BufferedImage origImg = panel.processedFrameForTest();
        assertEquals(w, origImg.getWidth());
        assertEquals(h, origImg.getHeight());
        assertArrayEquals(baseline, ((DataBufferInt) origImg.getRaster().getDataBuffer()).getData());

        panel.setQuality(GraphicsQuality.forPreset(GraphicsQuality.Preset.ENHANCED, ConsoleType.GBA, false));
        BufferedImage enhImg = panel.processedFrameForTest();
        assertEquals(w * 2, enhImg.getWidth());
        assertEquals(h * 2, enhImg.getHeight());

        panel.setSize(panel.getPreferredSize());
        var canvas = new BufferedImage(panel.getWidth(), panel.getHeight(), BufferedImage.TYPE_INT_ARGB);
        var g = canvas.createGraphics();
        try {
            panel.paintComponent(g);
        } finally {
            g.dispose();
        }
    }

    @Test
    void settingsRoundTripAndMobilePresetsAreLighterAndGovernorDowngradesSustainedDrops() {
        var desktopHigh = GraphicsQuality.forPreset(GraphicsQuality.Preset.HIGH, ConsoleType.GBA, false);
        var mobileHigh = GraphicsQuality.forPreset(GraphicsQuality.Preset.HIGH, ConsoleType.GBA, true);
        assertEquals(GraphicsQuality.Upscaler2D.EDGE_SMOOTH, desktopHigh.upscaler2d());
        assertEquals(GraphicsQuality.Upscaler2D.SCALE2X, mobileHigh.upscaler2d());

        var parsed = GraphicsQuality.Settings.parse(desktopHigh.serialize(), ConsoleType.GBA, false);
        assertEquals(desktopHigh, parsed);

        var gov = new GraphicsQuality.Governor();
        // Two low seconds do not trigger yet.
        assertFalse(gov.recordSecond(40, 60.0, desktopHigh));
        assertFalse(gov.recordSecond(42, 60.0, desktopHigh));
        // Recovery resets counter.
        assertFalse(gov.recordSecond(58, 60.0, desktopHigh));
        // Three sustained low seconds trigger downgrade HIGH -> ENHANCED -> ORIGINAL.
        assertFalse(gov.recordSecond(40, 60.0, desktopHigh));
        assertFalse(gov.recordSecond(40, 60.0, desktopHigh));
        assertTrue(gov.recordSecond(40, 60.0, desktopHigh));
        var stepped = desktopHigh.downgrade(ConsoleType.GBA, false);
        assertEquals(GraphicsQuality.Preset.ENHANCED, stepped.preset());
        var original = stepped.downgrade(ConsoleType.GBA, false);
        assertEquals(GraphicsQuality.Preset.ORIGINAL, original.preset());

        // Disabled autoDowngrade never triggers.
        var noAuto = desktopHigh.withAutoDowngrade(false);
        assertFalse(gov.recordSecond(20, 60.0, noAuto));
        assertFalse(gov.recordSecond(20, 60.0, noAuto));
        assertFalse(gov.recordSecond(20, 60.0, noAuto));
    }
}
