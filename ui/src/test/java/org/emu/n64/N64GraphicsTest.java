// SPDX-License-Identifier: MIT
package org.emu.n64;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.*;

class N64GraphicsTest {
    @Test
    void vectorLanesAccumulateProductsAndPreserveCarryAcrossAliasedOperands() {
        RspVectors vectors = new RspVectors();
        vectors.write(1, 0, 6);
        vectors.write(2, 0, 7);
        assertTrue(vectors.execute(vector(0x07, 1, 2, 3))); // VMUDH
        assertEquals(42, vectors.read(3, 0));
        assertTrue(vectors.execute(vector(0x0f, 1, 2, 1))); // VMADH
        assertEquals(84, vectors.read(1, 0));
        vectors.write(2, 2, -1);
        vectors.write(1, 2, 1);
        assertTrue(vectors.execute(vector(0x14, 1, 2, 3))); // VADDC
        assertEquals(2, vectors.control(0));
        assertTrue(vectors.execute(vector(0x10, 0, 0, 3))); // VADD
        assertEquals(1, vectors.read(3, 2));
        assertEquals(0, vectors.control(0));
        vectors.reset();
        assertEquals(0, vectors.read(1, 0));
    }

    @Test
    void vectorLogicalOperationsKeepResultsWhenDestinationAliasesSource() {
        for (int op = 0x28; op <= 0x2d; op++) {
            var vectors = new RspVectors();
            for (int lane = 0; lane < 8; lane++) {
                vectors.write(1, lane * 2, 0x5a00 | (lane * 19));
                vectors.write(2, lane * 2, 0x3c00 | (lane * 37));
            }
            int[] right = new int[8];
            for (int lane = 0; lane < right.length; lane++) right[lane] = vectors.read(2, lane * 2);
            assertTrue(vectors.execute(vector(op, 1, 2, 2) | (2 << 21))); // Broadcast even source lanes.
            for (int lane = 0; lane < 8; lane++) {
                int left = vectors.read(1, lane * 2), source = right[lane & ~1], expected = switch (op) {
                    case 0x28 -> left & source;
                    case 0x29 -> ~(left & source);
                    case 0x2a -> left | source;
                    case 0x2b -> ~(left | source);
                    case 0x2c -> left ^ source;
                    default -> ~(left ^ source);
                };
                assertEquals((short) expected, vectors.read(2, lane * 2), "op=" + Integer.toHexString(op) + ", lane=" + lane);
            }
        }
    }

    private static int vector(int op, int vs, int vt, int vd) {
        return 0x4a000000 | (vt << 16) | (vs << 11) | (vd << 6) | op;
    }

    @Test
    void rasterizesTriangleOnlyAfterCompleteDmaAndClipsToItsEdges() {
        var ram = ByteBuffer.allocate(1024);
        var rdp = new Rdp(ram.array());
        ram.putInt(0xff100003).putInt(512); // RGBA16, stride 4
        ram.putInt(0xfa000000).putInt(0xff0000ff); // primitive red
        ram.putInt(0xfc000000).putInt((3 << 6) | 3);
        ram.putInt(0xc8800010).putInt(0x00100000); // (0,0), (4,0), (0,4)
        ram.putLong(0).putLong(0).putInt(4 << 16).putInt(-1 << 16);
        ram.putInt(0xe9000000).putInt(0);
        rdp.write(0, 0);
        assertFalse(rdp.write(4, 32));
        assertEquals(0, ram.getShort(512));
        assertTrue(rdp.write(4, ram.position()));
        assertEquals(0xf801, ram.getShort(512) & 65535);
        assertEquals(0, ram.getShort(542));
    }

    @Test
    void unsupportedColorImageReportsFormatSizeAndCommandWords() {
        var ram = ByteBuffer.allocate(32);
        var rdp = new Rdp(ram.array());
        ram.putInt(0xff000000 | (2 << 21) | (2 << 19) | 319).putInt(512);

        var error = assertThrows(UnsupportedOperationException.class, () -> rdp.write(4, ram.position()));

        assertTrue(error.getMessage().contains("formato 2, 16 bits"));
        assertTrue(error.getMessage().contains("ff50013f 00000200"));
    }

    @Test
    void intensity8BitColorImageSupportsFillAndCombineUsedByZeldaPauseMenu() {
        var ram = ByteBuffer.allocate(2048);
        var rdp = new Rdp(ram.array());
        // Exact Zelda OoT pause-menu format: format 4 (I), 8 bits (size 1), stride 4.
        ram.putInt(0xff880003).putInt(512);
        // Fill mode (cycleType = 3) with four distinct 8-bit lanes packed into fill color.
        ram.putInt(0xef300000).putInt(0);
        ram.putInt(0xf7000000).putInt(0x11223344);
        ram.putInt(0xf600c000).putInt(0); // (0,0)-(3,0) inclusive
        // 1-cycle primitive intensity draw at (0,1)-(1,1) with alpha blend disabled.
        ram.putInt(0xef000000).putInt(0);
        ram.putInt(0xfa000000).putInt(0x800000ff); // R/I = 0x80
        ram.putInt(0xfc000000).putInt((3 << 6) | 3); // combiner -> primitive
        ram.putInt(0xf6008008).putInt(0x00000004); // (0,1)-(2,2) exclusive -> (0,1) and (1,1)
        // SetConvert / SetKey commands should be accepted without halting emulation.
        ram.putInt(0xec000000).putInt(0);
        ram.putInt(0xea000000).putInt(0);
        ram.putInt(0xeb000000).putInt(0);
        ram.putInt(0xe9000000).putInt(0);

        rdp.write(0, 0);
        assertTrue(rdp.write(4, ram.position()));
        assertEquals(0x11, ram.get(512) & 0xff);
        assertEquals(0x22, ram.get(513) & 0xff);
        assertEquals(0x33, ram.get(514) & 0xff);
        assertEquals(0x44, ram.get(515) & 0xff);
        assertEquals(0x80, ram.get(516) & 0xff);
        assertEquals(0x80, ram.get(517) & 0xff);
        assertEquals(0x00, ram.get(518) & 0xff);
    }

    @Test
    void loadsAndCopiesRgbaTextureWithoutOverrunningTheRectangle() {
        var ram = ByteBuffer.allocate(1024);
        var rdp = new Rdp(ram.array());
        ram.putInt(0xff180003).putInt(512);
        ram.putInt(0xef200000).putInt(0); // Copy cycle
        ram.putInt(0xfd180001).putInt(256);
        ram.putInt(0xf5180200).putInt(0);
        ram.putInt(0xf4000000).putInt(4 << 12);
        ram.putInt(0xe4004000).putInt(0).putInt(0).putInt(0x10000400);
        ram.putLong(256, 0xff0000ff00ff00ffL);
        rdp.write(0, 0);
        rdp.write(4, ram.position());
        assertEquals(ram.getLong(256), ram.getLong(512));
        assertEquals(0, ram.getLong(520));
    }

    @Test
    void transposedTransfersWrapDmemAndAddressEightDifferentRegisters() {
        var vectors = new RspVectors();
        byte[] dmem = new byte[4096];
        for (int i = 0; i < 8; i++) vectors.write(16 + i, i * 2, 0x5500 + i);
        int transfer = (16 << 16) | (11 << 11);
        assertTrue(vectors.transfer(dmem, (58 << 26) | transfer, 4096));
        vectors.reset();
        assertTrue(vectors.transfer(dmem, (50 << 26) | transfer, 0));
        for (int i = 0; i < 8; i++) {
            assertEquals(0x5500 + i, vectors.read(16 + i, i * 2));
            assertEquals(0, vectors.read(16 + i, (i * 2 + 2) & 15));
        }
    }

    @Test
    void alignedWholeVectorTransfersPreserveBigEndianLaneOrder() {
        var vectors = new RspVectors();
        byte[] dmem = new byte[4096];
        for (int i = 0; i < 16; i++) dmem[0x100 + i] = (byte) (i + 1);
        int load = (3 << 16) | (4 << 11);
        assertTrue(vectors.transfer(dmem, (50 << 26) | load, 0x100));
        for (int i = 0; i < 8; i++) assertEquals((i * 2 + 1) * 0x100 + i * 2 + 2, vectors.read(3, i * 2));
        assertTrue(vectors.transfer(dmem, (58 << 26) | load, 0x200));
        for (int i = 0; i < 16; i++) assertEquals(i + 1, dmem[0x200 + i] & 255);
    }

    @Test
    void nativeViScanoutConvertsPackedFramebufferPixels() {
        byte[] ram = new byte[320 * 240 * 2];
        ram[0] = (byte) 0xf8; ram[1] = 0x3f; // red and blue
        ram[2] = 0x07; ram[3] = (byte) 0xc1; // green
        var rdp = new Rdp(ram);
        int[] vi = new int[14];
        vi[0] = 2;
        vi[2] = 320;
        var video = new N64Video(rdp, vi);
        int[] pixels = new int[320 * 240];
        video.copyArgbTo(pixels);
        assertEquals(0xffff00ff, pixels[0]);
        assertEquals(0xff00ff00, pixels[1]);
        assertEquals(0xff000000, pixels[pixels.length - 1]);
    }

    @Test
    void xbusReadsCommandsFromDmemAndDoubleResolutionSamplesTriangleEdges() {
        var ram = ByteBuffer.allocate(4096);
        var dmem = ByteBuffer.allocate(4096);
        var rdp = new Rdp(ram.array(), dmem.array());
        var vi = new int[14];
        vi[0] = 2;
        vi[1] = 512;
        vi[2] = 320;
        var video = new N64Video(rdp, vi);
        video.setDoubleResolution(true);
        dmem.putInt(0xff10013f).putInt(512); // 320 pixels per row
        dmem.putInt(0xfa000000).putInt(0xff0000ff);
        dmem.putInt(0xfc000000).putInt((3 << 6) | 3);
        dmem.putInt(0xc8800004).putInt(0x00040000); // (0,0), (1,0), (0,1)
        dmem.putLong(0).putLong(0).putInt(1 << 16).putInt(-1 << 16);
        dmem.putInt(0xe9000000).putInt(0);
        rdp.write(12, 2);
        rdp.write(0, 0);
        assertTrue(rdp.write(4, dmem.position()));
        int[] pixels = new int[640 * 480];
        video.copyArgbTo(pixels);
        assertEquals(0xffff0000, pixels[0]);
        assertEquals(0xff000000, pixels[641]);
        video.setDoubleResolution(false);
        assertEquals(320, video.width());
        assertEquals(240, video.height());
    }

    @Test
    void threePointFilteringSelectsBothHalvesOfATexelSquare() {
        var texture = new RdpTextures();
        texture.reset();
        byte[] ram = ByteBuffer.allocate(32).putInt(0x000000ff).putInt(0xff0000ff).putLong(0)
                .putInt(0x00ff00ff).putInt(0x0000ffff).array();
        texture.command(0x3d, 0xfd180003, 0, ram);
        texture.command(0x35, 0xf5180000, 0, ram);
        texture.command(0x33, 0, 7 << 12, ram);
        texture.command(0x35, 0xf5180200, 0, ram);
        texture.command(0x32, 0, (4 << 12) | 4, ram);
        assertEquals(0x404000ff, texture.filtered(0, 8, 8, 0));
        assertEquals(0x404080ff, texture.filtered(0, 24, 24, 0));
    }

    @Test
    void twoCycleCombinerSamplesTheSecondTileFromItsOwnTmemAddress() {
        var ram = ByteBuffer.allocate(1024);
        var rdp = new Rdp(ram.array());
        ram.putInt(0xff180003).putInt(512);
        ram.putInt(0xef100000).putInt(0);
        ram.putInt(0xfcffffff).putInt((2 << 15) | (6 << 9) | 0xff000000); // TEXEL1, then COMBINED
        for (int tile = 0; tile < 2; tile++) {
            ram.putInt(0xfd180000).putInt(256 + tile * 4);
            ram.putInt(0xf5180200 | tile).putInt(tile << 24);
            ram.putInt(0xf4000000).putInt(tile << 24);
        }
        ram.putInt(0xe4004004).putInt(0).putLong(0);
        ram.putLong(256, 0xff0000ff00ff00ffL);
        rdp.write(0, 0);
        rdp.write(4, ram.position());
        assertEquals(0x00ff00ff, ram.getInt(512));
    }

    @Test
    void rgba32AlphaBlendingAndPrimLodFractionWorkInCombiner() {
        var ram = ByteBuffer.allocate(2048);
        var rdp = new Rdp(ram.array());
        // RGBA32 (format 0, size 3), stride 4 at offset 512.
        ram.putInt(0xff180003).putInt(512);
        // Pre-fill pixel (0,0) with pure blue RGBA32 (0x0000ffff).
        ram.putInt(512, 0x0000ffff);
        // 1-cycle mode with alpha blending enabled (render bit 14 = 0x4000).
        ram.putInt(0xef000000).putInt(0x00004000);
        // SetPrimColor: prim_lod_frac = 0x80 (~50%), color = pure red with alpha 0x80 (~50%).
        ram.putInt(0xfa000080).putInt(0xff000080);
        // Combiner: RGB = (PRIM - 0) * PRIM_LOD_FRAC + 0 (a=3, b=15(0), c=14, d=7(0)), Alpha = PRIM (aa=7,ab=7,ac=7,ad=3).
        int ccHigh = (3 << 5) | 14;
        int ccLow = (15 << 24) | (7 << 6) | (7 << 21) | (7 << 3) | (7 << 18) | 3;
        ram.putInt(0xfc000000 | ccHigh).putInt(ccLow);
        // FillRect (0,0)-(1,1) in 1-cycle mode -> writes pixel (0,0) through combiner & RGBA32 blender.
        ram.putInt(0xf6004004).putInt(0x00000000);
        ram.putInt(0xe9000000).putInt(0);

        rdp.write(0, 0);
        assertTrue(rdp.write(4, ram.position()));
        int out = ram.getInt(512);
        int r = (out >>> 24) & 0xff;
        int b = (out >>> 8) & 0xff;
        // Combiner scaled red by ~0.5 (128), then blended at alpha ~0.5 over blue (255) -> r ~ 64, b ~ 127.
        assertTrue(r >= 55 && r <= 75, String.format("Expected blended red ~64, got %08x", out));
        assertTrue(b >= 120 && b <= 135, String.format("Expected blended blue ~127, got %08x", out));
    }
}
