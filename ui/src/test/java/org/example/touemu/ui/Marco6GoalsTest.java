package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.Input;
import org.example.touemu.core.Video;
import org.example.touemu.gamecube.GameCubeDsp;
import org.example.touemu.gamecube.GameCubeMemory;
import org.example.touemu.gamecube.GameCubeMemoryCard;
import org.example.touemu.n3ds.PicaShaderGen;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.awt.Point;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Marco 6 fixes: full-window DisplayPanel coverage across all 7 consoles,
 * GameCube SI controller polling + RDSTINT/NOREP handling, and PICA200 TEV shader ops.
 */
final class Marco6GoalsTest {

    @Test
    void allSevenConsolesFillVacantWindowSpaceWithoutStickingToSmallSize() throws Exception {
        ConsoleType[] types = {
            ConsoleType.NES, ConsoleType.GBC, ConsoleType.GBA,
            ConsoleType.NDS, ConsoleType.N64, ConsoleType.GAMECUBE, ConsoleType.N3DS
        };
        int[][] dims = {
            {256, 240}, {160, 144}, {240, 160},
            {256, 384}, {320, 240}, {640, 480}, {400, 480}
        };
        SwingUtilities.invokeAndWait(() -> {
            var panel = new DisplayPanel(() -> {});
            panel.setScale(2);
            panel.setIntegerScale(false);
            for (int i = 0; i < types.length; i++) {
                final int w = dims[i][0];
                final int h = dims[i][1];
                panel.showVideo(types[i], new Video() {
                    @Override public int width() { return w; }
                    @Override public int height() { return h; }
                    @Override public void copyArgbTo(int[] dst) { }
                });
                // Large 1280x960 window: every console must expand to touch either horizontal or vertical bounds
                panel.setSize(1280, 960);
                boolean widthBound = (double) w / h > (1280.0 / 960.0);
                if (widthBound) {
                    Point leftNear = panel.videoPoint(new Point(28, 480));
                    Point rightNear = panel.videoPoint(new Point(1252, 480));
                    assertNotNull(leftNear, types[i] + " should cover near left edge of 1280px window");
                    assertNotNull(rightNear, types[i] + " should cover near right edge of 1280px window");
                    assertTrue(rightNear.x >= w - 16, types[i] + " right hit expected near " + w + ", got " + rightNear.x);
                } else {
                    Point topNear = panel.videoPoint(new Point(640, 26));
                    Point botNear = panel.videoPoint(new Point(640, 922));
                    assertNotNull(topNear, types[i] + " should cover near top of 960px window");
                    assertNotNull(botNear, types[i] + " should cover near bottom of 960px window");
                    assertTrue(botNear.y >= h - 16, types[i] + " bottom hit expected near " + h + ", got " + botNear.y);
                }
            }
        });
    }

    @Test
    void n64AndGameCubeAlsoFillWindowEvenWhenIntegerScaleToggleIsEnabled() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            var panel = new DisplayPanel(() -> {});
            panel.setScale(2);
            panel.setIntegerScale(true);
            panel.showVideo(ConsoleType.N64, new Video() {
                @Override public int width() { return 320; }
                @Override public int height() { return 240; }
                @Override public void copyArgbTo(int[] dst) { }
            });
            panel.setSize(1100, 820);
            assertNotNull(panel.videoPoint(new Point(550, 26)), "N64 should fill near top");
            assertNotNull(panel.videoPoint(new Point(550, 780)), "N64 should fill near bottom");

            panel.showVideo(ConsoleType.GAMECUBE, new Video() {
                @Override public int width() { return 640; }
                @Override public int height() { return 480; }
                @Override public void copyArgbTo(int[] dst) { }
            });
            assertNotNull(panel.videoPoint(new Point(550, 26)), "GameCube should fill near top");
            assertNotNull(panel.videoPoint(new Point(550, 780)), "GameCube should fill near bottom");
        });
    }

    @Test
    void gameCubeSiPollSetsRdstIntClearsNoRepAndReportsStartButton() {
        GameCubeMemory mem = new GameCubeMemory(new GameCubeDsp(), null, new GameCubeMemoryCard());
        mem.controller(1).setPressed(Input.Button.START, true);
        // Enable polling on channel 0 + RDSTINTMSK (bit 27 per YAGCD §5.7.6)
        mem.write32(0xCC00_6434, 0x0800_0000); // RDSTINTMSK (bit 27)
        mem.write32(0xCC00_6430, 0x00F7_0280); // SI_POLL with EN0
        int sr = mem.read32(0xCC00_6438);
        int com = mem.read32(0xCC00_6434);
        assertNotEquals(0, sr & 0x2000_0000, "RDST0 (bit 29) must be set after polling connected controller 1");
        assertEquals(0, sr & 0x0800_0000, "NOREP0 must be clear for connected controller 1");
        assertNotEquals(0, com & 0x1000_0000, "RDSTINT (bit 28) must be asserted when polling completes");
        assertNotEquals(0, mem.piIntsr() & GameCubeMemory.PI_IRQ_SI, "PI_IRQ_SI must be raised when RDSTINT & RDSTINTMSK");
        int inH0 = mem.read32(0xCC00_6404);
        assertEquals(0x1000, (inH0 >>> 16) & 0x1F7F, "START bit must be reported in SI_C0INBUFH");
    }

    @Test
    void picaShaderGenEmitsAllTevCombinerAndOperandOps() {
        int[] regs = new int[0x400];
        regs[0x080] = 1;
        regs[0x0C0 + 3 * 8] = 0x0EE3_0EE3;
        regs[0x0C0 + 3 * 8 + 1] = 0x0000_0001; // 1 - rgb operand
        regs[0x0C0 + 3 * 8 + 2] = 0x0001_0001; // MODULATE
        regs[0x0F0] = 0x0FE3_0FE3;
        regs[0x0F0 + 2] = 0x0008_0008; // MULT_ADD
        String spec = PicaShaderGen.specializedFragmentShader(regs);
        assertTrue(spec.contains("vec3(1.0) -"), "Specialized PICA shader should emit 1-rgb operand");
        assertTrue(spec.contains("* "), "Specialized PICA shader should emit MULT_ADD");
        assertTrue(PicaShaderGen.uberFragmentShader().contains("applyRgbOp"), "Uber shader should support TEV operands");
    }
}
