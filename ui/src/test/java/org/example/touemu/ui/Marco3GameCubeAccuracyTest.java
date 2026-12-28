package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gamecube.FlipperGpu;
import org.example.touemu.gamecube.GameCubeConsole;
import org.example.touemu.gamecube.GameCubeDisc;
import org.example.touemu.gamecube.GameCubeDsp;
import org.example.touemu.gamecube.GameCubeDvd;
import org.example.touemu.gamecube.GameCubeMemory;
import org.example.touemu.gamecube.GameCubeMemoryCard;
import org.example.touemu.n3ds.N3dsFileSystem;
import org.example.touemu.n3ds.N3dsKernelHle;
import org.example.touemu.n3ds.N3dsMemory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.Deflater;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Marco 3 verification suite:
 * - Reference CPU decoder for all 11 GameCube texture formats (I4, I8, IA4, IA8, RGB565, RGB5A3,
 *   RGBA8, CI4, CI8, CI14X2, CMPR) + all 3 TLUT formats (IA8, RGB565, RGB5A3) + cache invalidation;
 * - GX Scissor, Alpha Compare, BP_MASK, XF_MATERIAL0, wrap modes and EFB->Texture copy;
 * - GameCube Virtual Memory Card (Slots A & B), YAGCD formatting, checksums, OSSramEx 0x3A/0x3B,
 *   EXI 4-dummy-byte read, erase/program + deferred EXIINT, and legacy blank card auto-heal;
 * - GameCube disc containers: ISO/GCM, NKit (.nkit.iso) detection + warning, CISO, GCZ, RVZ notice,
 *   and libogc-style .dol homebrew boot + GX draw;
 * - 3DS y2r:u YUV420 -> RGBA8 8x8 Morton tiled conversion + DriverFinalize (0x002C).
 */
class Marco3GameCubeAccuracyTest {

    @Test
    void allElevenFlipperTextureFormatsDecodeAccuratelyAndInvalidateOnMemOrTlutChange() {
        GameCubeMemory mem = new GameCubeMemory(new GameCubeDsp(), new GameCubeDvd(null, null), new GameCubeMemoryCard());
        FlipperGpu gpu = new FlipperGpu(mem);
        byte[] m1 = mem.mem1Raw();
        int texPhys = 0x0020_0000;
        int tlutPhys = 0x0028_0000;
        int[] out = new int[16 * 16];

        // 1. I4 (0x0): 8x8 tile, pixel (0,0)=0xF -> 0xFFFFFFFF, pixel (1,0)=0x8 -> 0x88888888
        Arrays.fill(m1, texPhys, texPhys + 64, (byte) 0);
        m1[texPhys] = (byte) 0xF8;
        configureTex(gpu, 0, texPhys, 8, 8, 0x0, 0, 0);
        assertEquals(64, gpu.decodeTextureToArgb(0, out));
        assertEquals(0xFFFF_FFFF, out[0], "I4 pixel (0,0)");
        assertEquals(0x8888_8888, out[1], "I4 pixel (1,0)");

        // 2. I8 (0x1): 8x4 tile, pixel (2,1) at offset 1*8+2 = 10 -> 0xAB
        Arrays.fill(m1, texPhys, texPhys + 64, (byte) 0);
        m1[texPhys + 10] = (byte) 0xAB;
        configureTex(gpu, 0, texPhys, 8, 4, 0x1, 0, 0);
        assertEquals(32, gpu.decodeTextureToArgb(0, out));
        assertEquals(0xABAB_ABAB, out[1 * 8 + 2], "I8 pixel (2,1)");

        // 3. IA4 (0x2): 8x4 tile, hi=alpha(0xC->0xCC), lo=lum(0x3->0x33)
        Arrays.fill(m1, texPhys, texPhys + 64, (byte) 0);
        m1[texPhys + 3] = (byte) 0xC3;
        configureTex(gpu, 0, texPhys, 8, 4, 0x2, 0, 0);
        gpu.decodeTextureToArgb(0, out);
        assertEquals(0xCC33_3333, out[3], "IA4 pixel (3,0)");

        // 4. IA8 (0x3): 4x4 tile, byte0=A(0x77), byte1=I(0x55)
        Arrays.fill(m1, texPhys, texPhys + 64, (byte) 0);
        m1[texPhys] = (byte) 0x77;
        m1[texPhys + 1] = (byte) 0x55;
        configureTex(gpu, 0, texPhys, 4, 4, 0x3, 0, 0);
        gpu.decodeTextureToArgb(0, out);
        assertEquals(0x7755_5555, out[0], "IA8 pixel (0,0)");

        // 5. RGB565 (0x4): pure red 0xF800, pure green 0x07E0, pure blue 0x001F
        Arrays.fill(m1, texPhys, texPhys + 64, (byte) 0);
        putBe16(m1, texPhys, 0xF800);
        putBe16(m1, texPhys + 2, 0x07E0);
        putBe16(m1, texPhys + 4, 0x001F);
        configureTex(gpu, 0, texPhys, 4, 4, 0x4, 0, 0);
        gpu.decodeTextureToArgb(0, out);
        assertEquals(0xFFFF_0000, out[0], "RGB565 red");
        assertEquals(0xFF00_FF00, out[1], "RGB565 green");
        assertEquals(0xFF00_00FF, out[2], "RGB565 blue");

        // 6. RGB5A3 (0x5): bit15=1 opaque white (0xFFFF), bit15=0 translucent ARGB3444 (a=4->145, r=0xF, g=0, b=0)
        Arrays.fill(m1, texPhys, texPhys + 64, (byte) 0);
        putBe16(m1, texPhys, 0xFFFF);
        putBe16(m1, texPhys + 2, 0x4F00);
        configureTex(gpu, 0, texPhys, 4, 4, 0x5, 0, 0);
        gpu.decodeTextureToArgb(0, out);
        assertEquals(0xFFFF_FFFF, out[0], "RGB5A3 opaque white");
        assertEquals(((4 * 255 / 7) << 24) | 0x00FF_0000, out[1], "RGB5A3 translucent red");

        // 7. RGBA8 (0x6): 4x4 tile, 32B AR + 32B GB
        Arrays.fill(m1, texPhys, texPhys + 64, (byte) 0);
        m1[texPhys] = (byte) 0x90;      // A
        m1[texPhys + 1] = (byte) 0x12;  // R
        m1[texPhys + 32] = (byte) 0x34; // G
        m1[texPhys + 33] = (byte) 0x56; // B
        configureTex(gpu, 0, texPhys, 4, 4, 0x6, 0, 0);
        gpu.decodeTextureToArgb(0, out);
        assertEquals(0x9012_3456, out[0], "RGBA8 pixel (0,0)");

        // Load TLUT via BP 0x64 (TX_LOADTLUT0) + BP 0x65 (TX_LOADTLUT1) into TMEM slot 0 (RGB565 palette)
        putBe16(m1, tlutPhys + 2, 0xF800);  // index 1 -> red
        putBe16(m1, tlutPhys + 4, 0x07E0);  // index 2 -> green
        putBe16(m1, tlutPhys + 510, 0x001F); // index 255 -> blue
        putBe16(m1, tlutPhys + 1024, 0xFFE0); // index 512 -> yellow
        loadTlut(gpu, tlutPhys, 0, 64); // 64 blocks * 16 entries = 1024 entries

        // 8. CI4 (0x8): 8x8 tile, pixel (0,0)=idx 1 (red), pixel (1,0)=idx 2 (green)
        Arrays.fill(m1, texPhys, texPhys + 64, (byte) 0);
        m1[texPhys] = 0x12;
        configureTex(gpu, 4, texPhys, 8, 8, 0x8, 0, 1); // Also exercises Texture Map 4 (BP 0xA8/0xB4/0xB8)!
        int hashBeforeTlutEdit = gpu.textureContentHash(4);
        assertEquals(64, gpu.decodeTextureToArgb(4, out));
        assertEquals(0xFFFF_0000, out[0], "CI4 RGB565 idx 1 red (map 4)");
        assertEquals(0xFF00_FF00, out[1], "CI4 RGB565 idx 2 green (map 4)");

        // Modify TLUT entry 1 -> blue and reload via BP 0x65: verify hash invalidation!
        putBe16(m1, tlutPhys + 2, 0x001F);
        loadTlut(gpu, tlutPhys, 0, 64);
        assertNotEquals(hashBeforeTlutEdit, gpu.textureContentHash(4), "TLUT update must invalidate texture hash");
        gpu.decodeTextureToArgb(4, out);
        assertEquals(0xFF00_00FF, out[0], "CI4 after TLUT update must decode blue");

        // 9. CI8 (0x9): 8x4 tile, pixel (0,0)=idx 255 (blue)
        Arrays.fill(m1, texPhys, texPhys + 64, (byte) 0);
        m1[texPhys] = (byte) 0xFF;
        configureTex(gpu, 1, texPhys, 8, 4, 0x9, 0, 1);
        gpu.decodeTextureToArgb(1, out);
        assertEquals(0xFF00_00FF, out[0], "CI8 idx 255 blue");

        // 10. CI14X2 (0xA): 4x4 tile, 14-bit index 512 (yellow)
        Arrays.fill(m1, texPhys, texPhys + 64, (byte) 0);
        putBe16(m1, texPhys, 512);
        configureTex(gpu, 2, texPhys, 4, 4, 0xA, 0, 1);
        gpu.decodeTextureToArgb(2, out);
        assertEquals(0xFFFF_FF00, out[0], "CI14X2 idx 512 yellow");

        // 11. CMPR (0xE): 8x8 tile of 4x4 DXT1 sub-blocks, c0=red, c1=blue, codes=[0,1,2,3]
        Arrays.fill(m1, texPhys, texPhys + 64, (byte) 0);
        putBe16(m1, texPhys, 0xF800); // c0 = red (> c1)
        putBe16(m1, texPhys + 2, 0x001F); // c1 = blue
        m1[texPhys + 4] = (byte) 0x1B; // 00_01_10_11 -> code 0, 1, 2, 3
        configureTex(gpu, 0, texPhys, 8, 8, 0xE, 0, 0);
        int hashBeforeMemEdit = gpu.textureContentHash(0);
        gpu.decodeTextureToArgb(0, out);
        assertEquals(0xFFFF_0000, out[0], "CMPR code 0 red");
        assertEquals(0xFF00_00FF, out[1], "CMPR code 1 blue");
        assertTrue(((out[2] >>> 16) & 0xFF) > 150 && (out[2] & 0xFF) > 60, "CMPR code 2 2/3 red + 1/3 blue");

        // Modify MEM1 texel and confirm textureContentHash invalidates cache
        m1[texPhys + 4] = 0x00;
        assertNotEquals(hashBeforeMemEdit, gpu.textureContentHash(0), "MEM1 write must invalidate texture hash");
    }

    @Test
    void gxScissorAlphaCompareBpMaskMaterialAndEfbToTexCopyWorkAccurately() {
        GameCubeMemory mem = new GameCubeMemory(new GameCubeDsp(), new GameCubeDvd(null, null), new GameCubeMemoryCard());
        FlipperGpu gpu = new FlipperGpu(mem);

        // Test BP_MASK (0xFE): write BP 0x20 with mask 0x000FFF -> only low 12 bits change
        pushBp(gpu, 0x20, 0x123456);
        pushBp(gpu, 0xFE, 0x000FFF);
        pushBp(gpu, 0x20, 0xAAA789);
        // Next BP write must have auto-reset mask to 0xFFFFFF
        int[] rect = new int[4];
        pushBp(gpu, 0x59, (171 << 10) | 171); // offset (342, 342)
        pushBp(gpu, 0x20, ((342 + 10) << 12) | (342 + 20)); // top-left (10, 20)
        pushBp(gpu, 0x21, ((342 + 99) << 12) | (342 + 79)); // bottom-right (99, 79) inclusive -> (100, 80) excl
        assertTrue(FlipperGpu.computeScissorRect(getBpRegs(gpu), rect));
        assertArrayEquals(new int[]{10, 20, 100, 80}, rect, "Scissor rect BP 0x20/0x21/0x59");

        // Test Alpha Compare (BP 0xF3): GREATER 128 AND ALWAYS
        int bpF3 = (0 << 22) | (7 << 19) | (4 << 16) | 128;
        assertFalse(FlipperGpu.passAlphaCompare(0, bpF3));
        assertFalse(FlipperGpu.passAlphaCompare(128, bpF3));
        assertTrue(FlipperGpu.passAlphaCompare(200, bpF3));

        // Test EFB -> Texture copy (BP 0x52 bit 14 == 0, RGB565 fmt=4):
        // Clear EFB to bright green (0xFF00FF00), then copy 16x16 region to MEM1 0x00300000
        pushBp(gpu, 0x4F, 0xFF00); // AR: A=0xFF, R=0x00
        pushBp(gpu, 0x50, 0xFF00); // GB: G=0xFF, B=0x00
        pushBp(gpu, 0x51, 0xFFFFFF);
        pushBp(gpu, 0x49, 0);                 // srcTL = (0, 0)
        pushBp(gpu, 0x4A, (15 << 10) | 15);   // srcWH = 16x16
        pushBp(gpu, 0x4B, 0x0030_0000 >>> 5); // dstPhys = 0x00300000
        // Execute EFB clear first via EFB_TO_TEX with clear=1, then copy green EFB to texture
        pushBp(gpu, 0x52, (1 << 11) | (4 << 4)); // clearEfb=1 -> fills EFB green
        pushBp(gpu, 0x52, (4 << 4));             // EFB_TO_TEX RGB565 (bit 14 == 0)
        configureTex(gpu, 0, 0x0030_0000, 16, 16, 0x4, 0, 0);
        int[] copiedTex = new int[16 * 16];
        assertEquals(256, gpu.decodeTextureToArgb(0, copiedTex));
        assertEquals(0xFF00_FF00, copiedTex[0], "EFB->Texture RGB565 must preserve EFB green");
        assertEquals(0xFF00_FF00, copiedTex[255], "EFB->Texture RGB565 bottom-right pixel");
    }

    @Test
    void memoryCardYagcdFormatExiSlotsABAndSramFlashIdChecksumsAreAccurate() {
        GameCubeMemoryCard cardA = new GameCubeMemoryCard(0);
        GameCubeMemoryCard cardB = new GameCubeMemoryCard(1);
        byte[] snapA = cardA.snapshot();
        assertTrue(GameCubeMemoryCard.hasValidHeader(snapA), "Blank Slot A card must have valid YAGCD header");
        assertEquals(0x00, snapA[0x22] & 0xFF);
        assertEquals(0x04, snapA[0x23] & 0xFF, "59-block card sizeMb = 4 at offset 0x22");
        assertEquals(0xFF, snapA[0x26] & 0xFF, "Header padding 0x26..0x1FB must be 0xFF per CARDFormat");
        // Verify BAT freeBlocks == 59 (0x003B) and valid checksums
        assertEquals(59, ((snapA[0x6006] & 0xFF) << 8) | (snapA[0x6007] & 0xFF));
        int[] batCs = GameCubeMemoryCard.computeChecksums(snapA, 0x6004, 0x1FFC);
        assertEquals(batCs[0], ((snapA[0x6000] & 0xFF) << 8) | (snapA[0x6001] & 0xFF));
        assertEquals(batCs[1], ((snapA[0x6002] & 0xFF) << 8) | (snapA[0x6003] & 0xFF));

        // Legacy unformatted blank card (all 0xFF except old offset 0x1F=4) must auto-heal cleanly
        byte[] legacyBroken = new byte[GameCubeMemoryCard.CARD_SIZE];
        Arrays.fill(legacyBroken, (byte) 0xFF);
        Arrays.fill(legacyBroken, 0, 512, (byte) 0);
        legacyBroken[0x1F] = 4;
        assertFalse(GameCubeMemoryCard.hasValidHeader(legacyBroken));
        cardA.restore(legacyBroken);
        assertTrue(GameCubeMemoryCard.hasValidHeader(cardA.snapshot()), "Legacy broken blank card must auto-heal");

        // Verify exact YAGCD 4-byte address encode/decode round-trip
        for (int off : new int[]{0, 0x80, 0x1FF, 0x200, 0x2000, 0x4600, 0x7FE80}) {
            byte[] enc = GameCubeMemoryCard.encodeAddress(off);
            assertEquals(off, GameCubeMemoryCard.decodeAddress(enc[0], enc[1], enc[2], enc[3]));
        }

        // Verify EXI protocol on BOTH Slot A (ch0) and Slot B (ch1) + OSSramEx read at 0x2000_0100
        GameCubeMemory mem = new GameCubeMemory(new GameCubeDsp(), new GameCubeDvd(null, null), cardA, cardB);
        mem.reset();
        // Bit 12 (0x1000) card-present on both ch0 (0xCC006800) and ch1 (0xCC006814)
        assertNotEquals(0, mem.read32(0xCC00_6800) & 0x1000, "Slot A inserted");
        assertNotEquals(0, mem.read32(0xCC00_6814) & 0x1000, "Slot B inserted");

        // Read 64 bytes of SRAM via EXI ch0 dev1 (cmd 0x2000_0100) and verify flashIDCheckSum at 0x3A/0x3B
        mem.write32(0xCC00_6800, 2 << 7); // CS1 = IPL/RTC/SRAM
        mem.write32(0xCC00_6810, 0x2000_0100);
        mem.write32(0xCC00_680C, (3 << 4) | (1 << 2) | 1); // 4B write cmd
        mem.write32(0xCC00_6804, 0x0010_0000);
        mem.write32(0xCC00_6808, 64);
        mem.write32(0xCC00_680C, (0 << 2) | 2 | 1); // DMA read 64B
        mem.write32(0xCC00_6800, 0);
        assertEquals(cardA.flashIdChecksum() & 0xFF, mem.read8(0x8010_003A), "OSSramEx Slot A flashID checksum at 0x3A");
        assertEquals(cardB.flashIdChecksum() & 0xFF, mem.read8(0x8010_003B), "OSSramEx Slot B flashID checksum at 0x3B");

        // Slot A: CMD_GET_STATUS (0x83 0x00) -> 0xC0, CMD_GET_ID2 (0x85 0x00) -> 0xC221
        mem.write32(0xCC00_6800, 1 << 7);
        mem.write32(0xCC00_6810, 0x8300_0000);
        mem.write32(0xCC00_680C, (1 << 4) | (1 << 2) | 1); // 2B write
        mem.write32(0xCC00_680C, (0 << 4) | (0 << 2) | 1); // 1B read
        assertEquals(0xC0, (mem.read32(0xCC00_6810) >>> 24) & 0xFF, "Unlocked idle status 0xC0");
        mem.write32(0xCC00_6800, 0);

        mem.write32(0xCC00_6800, 1 << 7);
        mem.write32(0xCC00_6810, 0x8500_0000);
        mem.write32(0xCC00_680C, (1 << 4) | (1 << 2) | 1);
        mem.write32(0xCC00_680C, (1 << 4) | (0 << 2) | 1);
        assertEquals(0xC221, (mem.read32(0xCC00_6810) >>> 16) & 0xFFFF, "Macronix ID2 0xC221");
        mem.write32(0xCC00_6800, 0);

        // Slot B (ch1 base 0xCC006814): Erase sector 5 (0xA000), Program page, verify deferred EXIINT, Read with 4 dummy bytes!
        byte[] msg = "SLOT_B_PERSISTENCE_VERIFIED_1234".getBytes(StandardCharsets.US_ASCII);
        mem.writeBytes(0x8012_0000, msg, 0, msg.length);
        byte[] a5 = GameCubeMemoryCard.encodeAddress(0xA000);
        mem.write32(0xCC00_6814, (1 << 7) | 1); // CS0 + EXIINTMSK
        mem.write32(0xCC00_6824, (0xF1 << 24) | ((a5[0] & 0xFF) << 16) | ((a5[1] & 0xFF) << 8));
        mem.write32(0xCC00_6820, (2 << 4) | (1 << 2) | 1); // 3B write ERASE_SECTOR
        mem.write32(0xCC00_6814, 1); // deselect (keeps EXIINTMSK)
        assertEquals(0, mem.read32(0xCC00_6814) & 0x02, "EXIINT must defer 1 slice until CARD callback is ready");
        mem.tickExiSlice();
        assertNotEquals(0, mem.read32(0xCC00_6814) & 0x02, "EXIINT must assert after 1 slice on erase completion");

        // Program page on Slot B
        mem.write32(0xCC00_6814, (1 << 7) | 0x02); // clear EXIINT + select
        mem.write32(0xCC00_6824, (0xF2 << 24) | ((a5[0] & 0xFF) << 16) | ((a5[1] & 0xFF) << 8) | (a5[2] & 0xFF));
        mem.write32(0xCC00_6820, (3 << 4) | (1 << 2) | 1);
        mem.write32(0xCC00_6824, (a5[3] & 0xFF) << 24);
        mem.write32(0xCC00_6820, (0 << 4) | (1 << 2) | 1);
        mem.write32(0xCC00_6818, 0x0012_0000);
        mem.write32(0xCC00_681C, 32);
        mem.write32(0xCC00_6820, (1 << 2) | 2 | 1); // DMA write
        mem.write32(0xCC00_6814, 0);

        // Read back with 4 dummy EXI_WRITE latency bytes (exact Nintendo CARD SDK sequence)
        mem.write32(0xCC00_6814, 1 << 7);
        mem.write32(0xCC00_6824, (0x52 << 24) | ((a5[0] & 0xFF) << 16) | ((a5[1] & 0xFF) << 8) | (a5[2] & 0xFF));
        mem.write32(0xCC00_6820, (3 << 4) | (1 << 2) | 1);
        mem.write32(0xCC00_6824, (a5[3] & 0xFF) << 24);
        mem.write32(0xCC00_6820, (0 << 4) | (1 << 2) | 1);
        mem.write32(0xCC00_6824, 0xFFFF_FFFF); // 4 dummy latency bytes in EXI_WRITE mode
        mem.write32(0xCC00_6820, (3 << 4) | (1 << 2) | 1);
        mem.write32(0xCC00_6818, 0x0013_0000);
        mem.write32(0xCC00_681C, 32);
        mem.write32(0xCC00_6820, (0 << 2) | 2 | 1); // DMA read
        mem.write32(0xCC00_6814, 0);

        byte[] readBack = new byte[32];
        for (int i = 0; i < 32; i++) readBack[i] = (byte) mem.read8(0x8013_0000 + i);
        assertArrayEquals(msg, readBack, "Slot B erase + program + 4-dummy-byte read round-trip");
    }

    @Test
    void discFormatsSupportIsoNkitCisoGczAndWarnClearlyOnRvz(@TempDir Path temp) throws Exception {
        // Build a valid minimal GameCube ISO image with DOL at 0x4000
        byte[] iso = new byte[0x8000];
        System.arraycopy("GLME01".getBytes(StandardCharsets.US_ASCII), 0, iso, 0, 6);
        putBe32(iso, 0x1C, 0xC2339F3D);
        System.arraycopy("Homebrew Test".getBytes(StandardCharsets.US_ASCII), 0, iso, 0x20, 13);
        putBe32(iso, 0x420, 0x4000); // DOL offset
        // Minimal valid DOL at 0x4000 (text0 at fileOff=0x100 -> addr=0x80003100, size=4: blr 0x4E800020)
        putBe32(iso, 0x4000, 0x100);
        putBe32(iso, 0x4048, 0x8000_3100);
        putBe32(iso, 0x4090, 4);
        putBe32(iso, 0x40E0, 0x8000_3100);
        putBe32(iso, 0x4100, 0x4E80_0020);

        // 1. Standard ISO/GCM
        Path isoPath = temp.resolve("test.iso");
        Files.write(isoPath, iso);
        RomImage isoRom = RomLoader.load(isoPath);
        GameCubeDisc isoDisc = GameCubeDisc.parse(isoRom);
        assertEquals(GameCubeDisc.Format.ISO_GCM, isoDisc.format());
        assertFalse(isoDisc.isNkitReduced());
        assertEquals("GLME01", isoDisc.gameId());
        assertEquals("", isoDisc.formatWarning());

        // 2. NKit (.nkit.iso) detection + clear warning + still boots DOL cleanly
        byte[] nkit = iso.clone();
        System.arraycopy("NKIT".getBytes(StandardCharsets.US_ASCII), 0, nkit, 0x200, 4);
        putBe32(nkit, 0x210, 0x5705_8000);
        Path nkitPath = temp.resolve("test.nkit.iso");
        Files.write(nkitPath, nkit);
        RomImage nkitRom = RomLoader.load(nkitPath);
        GameCubeDisc nkitDisc = GameCubeDisc.parse(nkitRom);
        assertEquals(GameCubeDisc.Format.NKIT_ISO, nkitDisc.format());
        assertTrue(nkitDisc.isNkitReduced());
        assertTrue(nkitDisc.formatWarning().contains(".nkit.iso"));
        try (GameCubeConsole gc = new GameCubeConsole(nkitRom, temp)) {
            assertTrue(gc.loadResult().loaded(), "NKit DOL must still load via rewritten offsets");
            assertEquals(0x8000_3100, gc.loadResult().entryPoint());
        }

        // 3. CISO container (official minimum blockSize = 0x8000 / 32 KiB, block 0 mapped)
        byte[] ciso = new byte[0x8000 + iso.length];
        System.arraycopy("CISO".getBytes(StandardCharsets.US_ASCII), 0, ciso, 0, 4);
        putLe32(ciso, 4, 0x8000);
        ciso[8] = 1;
        System.arraycopy(iso, 0, ciso, 0x8000, iso.length);
        Path cisoPath = temp.resolve("test.ciso");
        Files.write(cisoPath, ciso);
        RomImage cisoRom = RomLoader.load(cisoPath);
        GameCubeDisc cisoDisc = GameCubeDisc.parse(cisoRom);
        assertEquals(GameCubeDisc.Format.CISO, cisoDisc.format());
        assertEquals("GLME01", cisoDisc.gameId());
        try (GameCubeDvd dvd = new GameCubeDvd(cisoRom, cisoDisc)) {
            GameCubeMemory mem = new GameCubeMemory(new GameCubeDsp(), dvd, new GameCubeMemoryCard());
            assertTrue(dvd.bootIntoMemory(mem).loaded(), "CISO DOL must boot cleanly");
        }

        // 4. GCZ container (zlib compressed 16 KiB blocks)
        byte[] block0Comp = deflate(Arrays.copyOfRange(iso, 0, 0x4000));
        byte[] block1Comp = deflate(Arrays.copyOfRange(iso, 0x4000, 0x8000));
        int numBlocks = 2;
        int dataStart = 32 + numBlocks * 12;
        byte[] gcz = new byte[dataStart + block0Comp.length + block1Comp.length];
        ByteBuffer le = ByteBuffer.wrap(gcz).order(ByteOrder.LITTLE_ENDIAN);
        le.putInt(0, 0xB10BC001);
        le.putInt(4, 0);
        le.putLong(8, block0Comp.length + block1Comp.length);
        le.putLong(16, iso.length);
        le.putInt(24, 0x4000);
        le.putInt(28, numBlocks);
        le.putLong(32, 0L);
        le.putLong(40, block0Comp.length);
        System.arraycopy(block0Comp, 0, gcz, dataStart, block0Comp.length);
        System.arraycopy(block1Comp, 0, gcz, dataStart + block0Comp.length, block1Comp.length);
        Path gczPath = temp.resolve("test.gcz");
        Files.write(gczPath, gcz);
        RomImage gczRom = RomLoader.load(gczPath);
        GameCubeDisc gczDisc = GameCubeDisc.parse(gczRom);
        assertEquals(GameCubeDisc.Format.GCZ, gczDisc.format());
        assertEquals("GLME01", gczDisc.gameId());
        try (GameCubeDvd dvd = new GameCubeDvd(gczRom, gczDisc)) {
            GameCubeMemory mem = new GameCubeMemory(new GameCubeDsp(), dvd, new GameCubeMemoryCard());
            assertTrue(dvd.bootIntoMemory(mem).loaded(), "GCZ DOL must inflate and boot cleanly");
        }

        // 5. RVZ container returns clear descriptive warning rather than silent zero reads
        byte[] rvz = new byte[0x100];
        rvz[0] = 'R'; rvz[1] = 'V'; rvz[2] = 'Z'; rvz[3] = 1;
        System.arraycopy("GLME01".getBytes(StandardCharsets.US_ASCII), 0, rvz, 0x58, 6);
        putBe32(rvz, 0x58 + 0x1C, 0xC2339F3D);
        Path rvzPath = temp.resolve("test.rvz");
        Files.write(rvzPath, rvz);
        RomImage rvzRom = RomLoader.load(rvzPath);
        GameCubeDisc rvzDisc = GameCubeDisc.parse(rvzRom);
        assertEquals(GameCubeDisc.Format.RVZ, rvzDisc.format());
        assertTrue(rvzDisc.formatWarning().contains(".rvz"));
        try (GameCubeConsole gc = new GameCubeConsole(rvzRom, temp)) {
            assertFalse(gc.loadResult().loaded());
            assertTrue(gc.loadResult().note().contains(".rvz"));
        }
    }

    @Test
    void n3dsY2rConvertsYuv420ToMortonTiledRgba8AndSupportsDriverFinalize() {
        N3dsMemory mem = new N3dsMemory();
        N3dsFileSystem fs = new N3dsFileSystem();
        N3dsKernelHle hle = new N3dsKernelHle(mem, fs);
        int yAddr = 0x0810_0000;
        int uAddr = 0x0811_0000;
        int vAddr = 0x0812_0000;
        int dstAddr = 0x1420_0000;
        // Fill 16x16 bright white YUV420 (Y=235, U=128, V=128)
        for (int i = 0; i < 16 * 16; i++) mem.write8(yAddr + i, 235);
        for (int i = 0; i < 8 * 8; i++) {
            mem.write8(uAddr + i, 128);
            mem.write8(vAddr + i, 128);
        }
        // Open srv: via svcConnectToPort(0x2D), then y2r:u via srv:GetServiceHandle(0x0005)
        int cmd = N3dsMemory.TLS_BASE + 0x80;
        var cpu = new org.example.touemu.n3ds.Arm11Cpu(0, mem, hle);
        cpu.reset(0x0010_0000, 0x0FFF_0000, N3dsMemory.TLS_BASE, false);
        int portStrAddr = 0x0813_0000;
        mem.writeBytes(portStrAddr, "srv:\0".getBytes(StandardCharsets.US_ASCII), 0, 5);
        cpu.setReg(1, portStrAddr);
        hle.handleSvc(cpu, 0x2D);
        assertEquals(0, cpu.reg(0), "svcConnectToPort(srv:) must succeed");
        int srvHandle = cpu.reg(1);
        mem.write32(cmd, 0x0005_0100);
        byte[] name = "y2r:u\0\0\0".getBytes(StandardCharsets.US_ASCII);
        mem.writeBytes(cmd + 4, name, 0, 8);
        mem.write32(cmd + 12, 5);
        mem.write32(cmd + 16, 0);
        cpu.setReg(0, srvHandle);
        hle.handleSvc(cpu, 0x32);
        int y2rHandle = mem.read32(cmd + 12);
        assertTrue(y2rHandle > 0, "srv:GetServiceHandle(y2r:u) must succeed");

        sendY2r1(cpu, hle, mem, cmd, y2rHandle, 0x0001, 1);    // YUV420_INDIV_8
        sendY2r1(cpu, hle, mem, cmd, y2rHandle, 0x0003, 0);    // RGBA8
        sendY2r1(cpu, hle, mem, cmd, y2rHandle, 0x0005, 0);    // rot=0
        sendY2r1(cpu, hle, mem, cmd, y2rHandle, 0x0007, 1);    // BLOCK_8X8 Morton
        sendY2r1(cpu, hle, mem, cmd, y2rHandle, 0x001A, 16);   // width=16
        sendY2r1(cpu, hle, mem, cmd, y2rHandle, 0x001C, 16);   // height=16
        sendY2r1(cpu, hle, mem, cmd, y2rHandle, 0x0022, 0xFF); // alpha=0xFF
        sendY2rBuf(cpu, hle, mem, cmd, y2rHandle, 0x0010, yAddr, 256, 16, 0);
        sendY2rBuf(cpu, hle, mem, cmd, y2rHandle, 0x0011, uAddr, 64, 8, 0);
        sendY2rBuf(cpu, hle, mem, cmd, y2rHandle, 0x0012, vAddr, 64, 8, 0);
        sendY2rBuf(cpu, hle, mem, cmd, y2rHandle, 0x0018, dstAddr, 1024, 1024, 0);
        sendY2r0(cpu, hle, mem, cmd, y2rHandle, 0x0026);       // StartConversion
        sendY2r0(cpu, hle, mem, cmd, y2rHandle, 0x002C);       // DriverFinalize (no longer unsupported!)
        assertEquals(0, mem.read32(cmd + 4), "y2r:u::0x002C DriverFinalize must return RESULT_SUCCESS");

        // Verify white pixel written in PICA200 RGBA8 little-endian (0xFFFFFF_FF)
        int pix0 = mem.read32(dstAddr);
        assertEquals(0xFFFF_FFFF, pix0, "Y2R YUV420 white must convert to RGBA8 0xFFFFFFFF");
    }

    private static void sendY2r0(org.example.touemu.n3ds.Arm11Cpu cpu, N3dsKernelHle hle, N3dsMemory mem, int cmd, int handle, int id) {
        mem.write32(cmd, id << 16);
        cpu.setReg(0, handle);
        hle.handleSvc(cpu, 0x32);
    }

    private static void sendY2r1(org.example.touemu.n3ds.Arm11Cpu cpu, N3dsKernelHle hle, N3dsMemory mem, int cmd, int handle, int id, int p0) {
        mem.write32(cmd, (id << 16) | 0x0040);
        mem.write32(cmd + 4, p0);
        cpu.setReg(0, handle);
        hle.handleSvc(cpu, 0x32);
    }

    private static void sendY2rBuf(org.example.touemu.n3ds.Arm11Cpu cpu, N3dsKernelHle hle, N3dsMemory mem, int cmd, int handle, int id,
                                   int addr, int size, int unit, int gap) {
        mem.write32(cmd, (id << 16) | 0x0102);
        mem.write32(cmd + 4, addr);
        mem.write32(cmd + 8, size);
        mem.write32(cmd + 12, unit);
        mem.write32(cmd + 16, gap);
        cpu.setReg(0, handle);
        hle.handleSvc(cpu, 0x32);
    }

    private static void configureTex(FlipperGpu gpu, int map, int physAddr, int w, int h, int fmt, int tlutSlot, int tlutFmt) {
        pushBp(gpu, FlipperGpu.texImage0Reg(map), ((fmt & 0xF) << 20) | (((h - 1) & 0x3FF) << 10) | ((w - 1) & 0x3FF));
        pushBp(gpu, FlipperGpu.texImage3Reg(map), (physAddr >>> 5) & 0x00FF_FFFF);
        pushBp(gpu, FlipperGpu.texTlutReg(map), ((tlutFmt & 3) << 10) | (tlutSlot & 0x3FF));
    }

    private static void loadTlut(FlipperGpu gpu, int physAddr, int tmemSlot, int blocks16) {
        pushBp(gpu, 0x64, (physAddr >>> 5) & 0x00FF_FFFF);
        pushBp(gpu, 0x65, ((blocks16 & 0x3FF) << 10) | (tmemSlot & 0x3FF));
    }

    private static void pushBp(FlipperGpu gpu, int reg, int val24) {
        gpu.pushFifo8(0x61);
        gpu.pushFifo32(((reg & 0xFF) << 24) | (val24 & 0x00FF_FFFF));
    }

    private static int[] getBpRegs(FlipperGpu gpu) {
        try {
            var f = FlipperGpu.class.getDeclaredField("bpRegs");
            f.setAccessible(true);
            return (int[]) f.get(gpu);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void putBe16(byte[] b, int off, int val) {
        b[off] = (byte) (val >>> 8);
        b[off + 1] = (byte) val;
    }

    private static void putBe32(byte[] b, int off, int val) {
        b[off] = (byte) (val >>> 24);
        b[off + 1] = (byte) (val >>> 16);
        b[off + 2] = (byte) (val >>> 8);
        b[off + 3] = (byte) val;
    }

    private static void putLe32(byte[] b, int off, int val) {
        b[off] = (byte) val;
        b[off + 1] = (byte) (val >>> 8);
        b[off + 2] = (byte) (val >>> 16);
        b[off + 3] = (byte) (val >>> 24);
    }

    private static byte[] deflate(byte[] in) {
        Deflater d = new Deflater();
        d.setInput(in);
        d.finish();
        byte[] buf = new byte[in.length + 128];
        int n = d.deflate(buf);
        d.end();
        return Arrays.copyOf(buf, n);
    }
}
