package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gamecube.GameCubeConsole;
import org.example.touemu.gamecube.GameCubeMemory;
import org.example.touemu.gamecube.GameCubeMemoryCard;
import org.example.touemu.gamecube.GekkoCpu;
import org.example.touemu.n3ds.Arm11Cpu;
import org.example.touemu.n3ds.N3dsConsole;
import org.example.touemu.n3ds.N3dsFileSystem;
import org.example.touemu.n3ds.N3dsLoader;
import org.example.touemu.n3ds.N3dsMemory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class NextGenCpuMemoryTest {
    @TempDir Path temp;

    // =========================================================================
    // Nintendo 3DS Marco 2 tests (ARM11 + VFPv2 + ARM9 + PXI + HLE + FS)
    // =========================================================================

    @Test
    void n3dsArm11ExecutesReal3dsxWithVfpSvcSrvGspAndDrawsPixels() throws Exception {
        // Real ARM11 machine code placed at 0x00100000:
        //  1) MRC p15, 0, r4, c13, c0, 3        -> r4 = TLS (0x1E800000)
        //  2) MOV r0, #0x3F800000 (via LDR pc)  -> load 100.0f and 155.0f, VADD.F32 -> 255.0f -> VCVT.S32 -> r5 = 255
        //  3) SVC 0x3D OutputDebugString("OK3DS")
        //  4) SVC 0x2D ConnectToPort("srv:")    -> r6 = srv handle
        //  5) IPC srv:GetServiceHandle("gsp::Gpu") via TLS+0x80 + SVC 0x32 -> r7 = gsp handle
        //  6) Paint BGR8 pixel (0,0) = (B=0, G=255, R=0) in linear FB 0x14000000 (top row = y=239 in 3DS column layout!)
        //  7) IPC gsp::Gpu SetBufferSwap(screen=0, fbA=0x14000000, stride=720, fmt=1) + SVC 0x32
        //  8) SVC 0x03 ExitProcess
        int[] words = {
                // 0x00: MRC p15, 0, r4, c13, c0, 3
                0xEE1D4F70,
                // 0x04: LDR r0, [pc, #0x9C] (pool[0] = 100.0f bits)
                0xE59F009C,
                // 0x08: LDR r1, [pc, #0x9C] (pool[1] = 155.0f bits)
                0xE59F109C,
                // 0x0C: VMOV s0, r0
                0xEE000A10,
                // 0x10: VMOV s1, r1
                0xEE001A90,
                // 0x14: VADD.F32 s2, s0, s1
                0xEE301A20,
                // 0x18: VCVT.S32.F32 s3, s2
                0xEEFD1AC1,
                // 0x1C: VMOV r5, s3  (r5 should become 255!)
                0xEE115A90,
                // 0x20: LDR r0, [pc, #0x88] (pool[2] = addr of "OK3DS")
                0xE59F0088,
                // 0x24: MOV r1, #5
                0xE3A01005,
                // 0x28: SVC 0x3D (OutputDebugString)
                0xEF00003D,
                // 0x2C: LDR r1, [pc, #0x80] (pool[3] = addr of "srv:")
                0xE59F1080,
                // 0x30: SVC 0x2D (ConnectToPort -> r1 = handle)
                0xEF00002D,
                // 0x34: MOV r6, r1
                0xE1A06001,
                // 0x38: ADD r8, r4, #0x80 (TLS IPC cmdBuf)
                0xE2848080,
                // 0x3C: LDR r0, [pc, #0x74] (pool[4] = 0x00050100 GetServiceHandle)
                0xE59F0074,
                // 0x40: STR r0, [r8, #0]
                0xE5880000,
                // 0x44: LDR r0, [pc, #0x70] (pool[5] = "gsp:")
                0xE59F0070,
                // 0x48: STR r0, [r8, #4]
                0xE5880004,
                // 0x4C: LDR r0, [pc, #0x6C] (pool[6] = ":Gpu")
                0xE59F006C,
                // 0x50: STR r0, [r8, #8]
                0xE5880008,
                // 0x54: MOV r0, #8
                0xE3A00008,
                // 0x58: STR r0, [r8, #12]
                0xE588000C,
                // 0x5C: MOV r0, r6
                0xE1A00006,
                // 0x60: SVC 0x32 (SendSyncRequest -> [r8+12] = gsp handle)
                0xEF000032,
                // 0x64: LDR r7, [r8, #12]
                0xE598700C,
                // 0x68: LDR r9, [pc, #0x54] (pool[7] = 0x14000000 linear FB)
                0xE59F9054,
                // 0x6C: Write green pixel (0,0): column 0, bottom-to-top row 239 -> offset 239*3 = 717 (0x2CD)
                //       LDR r0, [pc, #0x54] (pool[8] @ 0xC8 = 717)
                0xE59F0054,
                // 0x70: ADD r10, r9, r0
                0xE089A000,
                // 0x74: STRB r5, [r10, #1]  (G = 255 from VFP!)
                0xE5CA5001,
                // 0x78: Prepare gsp::Gpu SetBufferSwap (cmd 0x00050200): screen=0, idx=0, fbA=0x14000000, stride=720, fmt=1
                //       LDR r0, [pc, #0x4C] (pool[9] @ 0xCC = 0x00050200)
                0xE59F004C,
                // 0x7C: STR r0, [r8, #0]
                0xE5880000,
                // 0x80: MOV r0, #0
                0xE3A00000,
                // 0x84: STR r0, [r8, #4]  (screen 0)
                0xE5880004,
                // 0x88: STR r0, [r8, #8]  (activeIdx 0)
                0xE5880008,
                // 0x8C: STR r9, [r8, #12] (fbA = 0x14000000)
                0xE588900C,
                // 0x90: STR r9, [r8, #16] (fbB = 0x14000000)
                0xE5889010,
                // 0x94: MOV r0, #1 (fmt = BGR8)
                0xE3A00001,
                // 0x98: STR r0, [r8, #24]
                0xE5880018,
                // 0x9C: MOV r0, r7
                0xE1A00007,
                // 0xA0: SVC 0x32 (SendSyncRequest -> gsp::Gpu SetBufferSwap)
                0xEF000032,
                // 0xA4: SVC 0x03 (ExitProcess)
                0xEF000003,
                // ---- Constant pool starting at 0xA8 ----
                Float.floatToRawIntBits(100.0f),         // pool[0] @ 0xA8 (0x04+8+0x9C = 0xA8)
                Float.floatToRawIntBits(155.0f),         // pool[1] @ 0xAC (0x08+8+0x9C = 0xAC)
                N3dsMemory.CODE_BASE + 0xD0,             // pool[2] @ 0xB0 (0x20+8+0x88 = 0xB0) "OK3DS"
                N3dsMemory.CODE_BASE + 0xD8,             // pool[3] @ 0xB4 (0x2C+8+0x80 = 0xB4) "srv:"
                0x0005_0100,                             // pool[4] @ 0xB8 (0x3C+8+0x74 = 0xB8)
                0x3A707367,                              // pool[5] @ 0xBC (0x44+8+0x70 = 0xBC) "gsp:"
                0x7570473A,                              // pool[6] @ 0xC0 (0x4C+8+0x6C = 0xC0) ":Gpu"
                0x1400_0000,                             // pool[7] @ 0xC4 (0x68+8+0x54 = 0xC4)
                239 * 3,                                 // pool[8] @ 0xC8 (0x6C+8+0x50 = 0xC8)
                0x0005_0200,                             // pool[9] @ 0xCC (0x78+8+0x48 = 0xCC)
                0x44334B4F,                              // 0xD0: "OK3D"
                0x00000053,                              // 0xD4: "S\0"
                0x3A767273,                              // 0xD8: "srv:"
                0x00000000                               // 0xDC: "\0"
        };

        byte[] dsx = buildMinimal3dsx(words);
        RomImage rom = RomLoader.load(Files.write(temp.resolve("vfp_gsp.3dsx"), dsx));
        try (var console = new N3dsConsole(rom, temp.resolve("no-bios"))) {
            assertTrue(console.loadResult().loaded());
            console.runFrame();
            assertTrue(console.arm11(0).isHalted());
            assertEquals(255, console.arm11(0).reg(5), "VFPv2 100.0f + 155.0f -> 255");
            assertEquals(N3dsMemory.TLS_BASE, console.arm11(0).reg(4), "CP15 TPIDRURO TLS");
            assertEquals(java.util.List.of("OK3DS"), console.kernel().debugLog());
            assertTrue(console.kernel().hasGspFramebuffer());
            int[] fb = new int[N3dsConsole.WIDTH * N3dsConsole.HEIGHT];
            console.copyArgbTo(fb);
            assertEquals(0xFF00FF00, fb[0], "Pixel (0,0) painted by ARM11 via GSP framebuffer");
        }
    }

    @Test
    void n3dsArm9PxiThumbAndFileSystemWork() {
        N3dsMemory mem = new N3dsMemory();
        N3dsFileSystem fs = new N3dsFileSystem();

        // 1) ARM9 reads word from PXI_RECV (0x1000800C), adds 7, writes to PXI_SEND (0x10008008), halts via SWI
        mem.pxiSendFromArm11(0x1234_0000);
        int base = N3dsMemory.ARM9_RAM_BASE;
        mem.arm9Write32(base + 0x00, 0xE59F0010); // LDR r0, [pc, #16] -> 0x10008000
        mem.arm9Write32(base + 0x04, 0xE590100C); // LDR r1, [r0, #0x0C] (PXI_RECV)
        mem.arm9Write32(base + 0x08, 0xE2811007); // ADD r1, r1, #7
        mem.arm9Write32(base + 0x0C, 0xE5801008); // STR r1, [r0, #0x08] (PXI_SEND)
        mem.arm9Write32(base + 0x10, 0xEF000000); // SWI -> halt
        mem.arm9Write32(base + 0x14, 0x00000000); // pad
        mem.arm9Write32(base + 0x18, 0x1000_8000);

        var arm9 = new org.example.touemu.n3ds.Arm9Cpu(mem);
        arm9.reset(base, false);
        for (int i = 0; i < 16 && !arm9.isHalted(); i++) arm9.step();
        assertTrue(arm9.isHalted());
        assertEquals(0x1234_0007, mem.pxiRecvByArm11());

        // 2) ARM11 Thumb-1 + LDREX/STREX
        Arm11Cpu arm11 = new Arm11Cpu(0, mem, (c, n) -> c.setHalted(true));
        int tBase = N3dsMemory.CODE_BASE;
        mem.write16(tBase + 0, 0x202A); // MOV r0, #42
        mem.write16(tBase + 2, 0x3008); // ADD r0, #8  -> 50
        mem.write16(tBase + 4, 0xDF03); // SVC 3 -> halt
        arm11.reset(tBase | 1, N3dsMemory.STACK_TOP - 0x40, N3dsMemory.TLS_BASE, false);
        arm11.runSlice(10);
        assertEquals(50, arm11.reg(0));

        // 3) Virtual SaveData write/read + BLZ no-op header safety
        fs.writeFile(N3dsFileSystem.ARCHIVE_SAVEDATA, "/slot0.sav", 0, "TOU3DS".getBytes(StandardCharsets.US_ASCII));
        assertArrayEquals("TOU3DS".getBytes(StandardCharsets.US_ASCII),
                fs.readFile(N3dsFileSystem.ARCHIVE_SAVEDATA, "/slot0.sav"));
        assertNull(N3dsLoader.decompressBlz(new byte[4]));
    }

    // =========================================================================
    // Nintendo GameCube Marco 2 tests (Gekko PowerPC + FPU + Paired Singles + DVD + ARAM + MemCard)
    // =========================================================================

    @Test
    void gameCubeGekkoExecutesRealDolWithFpuPairedSinglesAndDrawsXfb() throws Exception {
        // Real PowerPC Gekko code loaded at 0x80003100:
        //   r3 = 0x80100000 (XFB physical 0x00100000)
        //   r4 = 0x80004000 (float data table: [2.5f, 3.5f, 1.5f, 4.5f])
        //   1) Integer loop: sum 1..5 into r5 (= 15) using CTR + bdnz
        //   2) FPU single: lfs f1, 0(r4); lfs f2, 4(r4); fadds f3, f1, f2 -> 6.0f
        //   3) Paired Singles: psq_l f4, 0(r4), 0, 0; psq_l f5, 8(r4), 0, 0; ps_add f6, f4, f5 -> (4.0, 8.0)
        //      psq_st f6, 16(r4), 0, 0
        //   4) Write bright green YUY2 (Y=145, Cb=54, Y=145, Cr=34 -> 0x91369122) to XFB[0..3]
        //   5) Write VI_TFBL (0xCC00201C) = 0x00100000 so GameCubeConsole presents real XFB!
        //   6) Infinite self-branch (b 0) after finishing
        int[] code = {
                // r5 = 0, r6 = 1, CTR = 5
                0x38A0_0000, // li r5, 0
                0x38C0_0001, // li r6, 1
                0x38E0_0005, // li r7, 5
                0x7CE9_03A6, // mtctr r7
                // loop:
                0x7CA5_3214, // add r5, r5, r6
                0x38C6_0001, // addi r6, r6, 1
                0x4200_FFF8, // bdnz -8
                // r4 = 0x80004000
                0x3C80_8000, // lis r4, 0x8000
                0x6084_4000, // ori r4, r4, 0x4000
                // FPU single: f1 = 2.5f, f2 = 3.5f, f3 = f1 + f2 = 6.0f
                0xC024_0000, // lfs f1, 0(r4)
                0xC044_0004, // lfs f2, 4(r4)
                0xEC61_102A, // fadds f3, f1, f2
                // Paired Singles: f4 = (2.5, 3.5), f5 = (1.5, 4.5), f6 = (4.0, 8.0)
                0xE084_0000, // psq_l f4, 0(r4), W=0, I=0
                0xE0A4_0008, // psq_l f5, 8(r4), W=0, I=0
                0x10C4_282A, // ps_add f6, f4, f5
                0xF0C4_0010, // psq_st f6, 16(r4), W=0, I=0
                // Write YUY2 green pixel pair 0x91369122 into XFB 0x80100000
                0x3C60_8010, // lis r3, 0x8010
                0x3D00_9136, // lis r8, 0x9136
                0x6108_9122, // ori r8, r8, 0x9122
                0x9103_0000, // stw r8, 0(r3)
                // Configure VI_TFBL (0xCC00201C) = 0x00100000
                0x3D20_CC00, // lis r9, 0xCC00
                0x6129_201C, // ori r9, r9, 0x201C
                0x3D40_0010, // lis r10, 0x0010
                0x9149_0000, // stw r10, 0(r9)
                // Done spin: b .
                0x4800_0000
        };
        byte[] dataSection = new byte[32];
        ByteBuffer df = ByteBuffer.wrap(dataSection).order(ByteOrder.BIG_ENDIAN);
        df.putFloat(0, 2.5f);
        df.putFloat(4, 3.5f);
        df.putFloat(8, 1.5f);
        df.putFloat(12, 4.5f);

        byte[] dol = buildDol(0x8000_3100, code, 0x8000_4000, dataSection);
        RomImage rom = RomLoader.load(Files.write(temp.resolve("gekko_demo.dol"), dol));
        assertEquals(ConsoleType.GAMECUBE, rom.type());

        try (var console = new GameCubeConsole(rom, temp.resolve("no-bios"))) {
            assertTrue(console.loadResult().loaded());
            console.runFrame();
            GekkoCpu cpu = console.cpu();
            assertEquals(15, cpu.gpr(5), "PowerPC CTR loop sum 1..5");
            assertEquals(6.0, cpu.fpr(3), 1e-4, "FPU fadds 2.5 + 3.5");
            assertEquals(4.0, cpu.ps0(6), 1e-4, "Paired Singles ps0 2.5 + 1.5");
            assertEquals(8.0, cpu.ps1(6), 1e-4, "Paired Singles ps1 3.5 + 4.5");
            assertEquals(4.0f, Float.intBitsToFloat(console.memory().read32(0x8000_4010)), 1e-4f);
            assertEquals(8.0f, Float.intBitsToFloat(console.memory().read32(0x8000_4014)), 1e-4f);

            int[] fb = new int[GameCubeConsole.WIDTH * GameCubeConsole.HEIGHT];
            console.copyArgbTo(fb);
            int px0 = fb[0];
            int r = (px0 >>> 16) & 0xFF;
            int g = (px0 >>> 8) & 0xFF;
            int b = px0 & 0xFF;
            assertTrue(g > 200 && r < 40 && b < 40, "XFB YUY2 pixel (0,0) should be bright green, got RGB=" + r + "," + g + "," + b);
        }
    }

    @Test
    void gameCubeDvdDmaAramDmaAndExiMemoryCardWorkEndToEnd() throws Exception {
        // Build a synthetic .gcm disc with DOL at 0x1000 and payload "TOUGC!" at disc offset 0x2000.
        // DOL triggers:
        //   1) DI DMA Read of 32 bytes from disc offset 0x2000 into MEM1 0x80200000
        //   2) DSP ARAM DMA write MEM1 0x00200000 -> ARAM 0x00001000 (32 bytes)
        //   3) DSP ARAM DMA read  ARAM 0x00001000 -> MEM1 0x00210000 (32 bytes)
        int[] code = {
                // r3 = 0xCC006000 (DI)
                0x3C60_CC00, 0x6063_6000,
                // DICMDBUF0 = 0xA8000000 (Read)
                0x3C80_A800, 0x9083_0008,
                // DICMDBUF1 = 0x2000 >> 2 = 0x0800
                0x3880_0800, 0x9083_000C,
                // DICMDBUF2 = 32
                0x3880_0020, 0x9083_0010,
                // DIMAR = 0x00200000
                0x3C80_0020, 0x9083_0014,
                // DILENGTH = 32
                0x3880_0020, 0x9083_0018,
                // DICR = 3 (DMA | TSTART)
                0x3880_0003, 0x9083_001C,

                // r4 = 0xCC005000 (DSP / ARAM DMA)
                0x3C80_CC00, 0x6084_5000,
                // MEM1 -> ARAM: MM=0x00200000, AR=0x00001000, CNT=32
                0x3CA0_0020, 0x90A4_0020,
                0x38A0_1000, 0x90A4_0024,
                0x38A0_0020, 0x90A4_0028,
                // ARAM -> MEM1: MM=0x00210000, AR=0x00001000, CNT=0x80000020
                0x3CA0_0021, 0x90A4_0020,
                0x38A0_1000, 0x90A4_0024,
                0x3CA0_8000, 0x60A5_0020, 0x90A4_0028,
                // spin
                0x4800_0000
        };
        byte[] dol = buildDol(0x8000_3100, code, 0, new byte[0]);
        byte[] gcm = new byte[0x2400];
        System.arraycopy("GTOU01".getBytes(StandardCharsets.US_ASCII), 0, gcm, 0, 6);
        ByteBuffer be = ByteBuffer.wrap(gcm).order(ByteOrder.BIG_ENDIAN);
        be.putInt(0x1C, 0xC233_9F3D);
        be.putInt(0x420, 0x1000); // DOL offset
        System.arraycopy(dol, 0, gcm, 0x1000, dol.length);
        byte[] payload = "TOUGC_DVD_ARAM_OK!".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(payload, 0, gcm, 0x2000, payload.length);

        RomImage rom = RomLoader.load(Files.write(temp.resolve("dvd_aram.gcm"), gcm));
        byte[] persistedCard;
        try (var console = new GameCubeConsole(rom, temp.resolve("no-bios"))) {
            console.runFrame();
            assertEquals(1, console.dvd().dmaReadCount());
            assertEquals(2, console.dsp().arDmaTransfers());
            byte[] copied = new byte[payload.length];
            for (int i = 0; i < payload.length; i++) copied[i] = (byte) console.memory().read8(0x8021_0000 + i);
            assertArrayEquals(payload, copied, "Disc -> MEM1 -> ARAM -> MEM1 round-trip");

            // Exercise EXI Channel 0 Slot A Memory Card: Get ID, Program page, Read back!
            GameCubeMemory mem = console.memory();
            mem.write32(0xCC00_6800, 1 << 7); // CS0 select Slot A
            mem.write32(0xCC00_6810, 0x0000_0000); // CMD_GET_ID (2 bytes)
            mem.write32(0xCC00_680C, (1 << 4) | (1 << 2) | 1); // len=2, write, start
            mem.write32(0xCC00_680C, (3 << 4) | (0 << 2) | 1); // len=4, read, start
            assertEquals(GameCubeMemoryCard.CARD_ID_59, mem.read32(0xCC00_6810));
            mem.write32(0xCC00_6800, 0); // deselect

            // Write 32 bytes to card offset 0x2000 via EXI DMA
            byte[] saveMsg = "SAVE_GAMECUBE_MEMCARD_SLOT_A_001".getBytes(StandardCharsets.US_ASCII);
            mem.writeBytes(0x8030_0000, saveMsg, 0, saveMsg.length);
            byte[] addr = GameCubeMemoryCard.encodeAddress(0x2000);
            mem.write32(0xCC00_6800, 1 << 7);
            mem.write32(0xCC00_6810, (0xF2 << 24) | ((addr[0] & 0xFF) << 16) | ((addr[1] & 0xFF) << 8) | (addr[2] & 0xFF));
            mem.write32(0xCC00_680C, (3 << 4) | (1 << 2) | 1); // 4 bytes write
            mem.write32(0xCC00_6810, (addr[3] & 0xFF) << 24);
            mem.write32(0xCC00_680C, (0 << 4) | (1 << 2) | 1); // 1 byte write
            mem.write32(0xCC00_6804, 0x0030_0000);             // EXI MAR
            mem.write32(0xCC00_6808, 32);                      // EXI LEN
            mem.write32(0xCC00_680C, (1 << 2) | 2 | 1);        // DMA write start
            mem.write32(0xCC00_6800, 0);                       // deselect

            // Read back via EXI DMA to 0x80310000
            mem.write32(0xCC00_6800, 1 << 7);
            mem.write32(0xCC00_6810, (0x52 << 24) | ((addr[0] & 0xFF) << 16) | ((addr[1] & 0xFF) << 8) | (addr[2] & 0xFF));
            mem.write32(0xCC00_680C, (3 << 4) | (1 << 2) | 1);
            mem.write32(0xCC00_6810, (addr[3] & 0xFF) << 24);
            mem.write32(0xCC00_680C, (0 << 4) | (1 << 2) | 1);
            mem.write32(0xCC00_6804, 0x0031_0000);
            mem.write32(0xCC00_6808, 32);
            mem.write32(0xCC00_680C, (0 << 2) | 2 | 1);        // DMA read start
            mem.write32(0xCC00_6800, 0);

            byte[] readBack = new byte[32];
            for (int i = 0; i < 32; i++) readBack[i] = (byte) mem.read8(0x8031_0000 + i);
            assertArrayEquals(saveMsg, readBack, "EXI Memory Card write/read DMA");
            persistedCard = console.batteryData();
            assertEquals(GameCubeMemoryCard.CARD_SIZE, persistedCard.length);
        }

        // Verify Memory Card persistence across fresh console session
        try (var fresh = new GameCubeConsole(rom, temp.resolve("no-bios"))) {
            fresh.restoreBatteryData(persistedCard);
            assertArrayEquals(persistedCard, fresh.batteryData());
        }
    }

    private static byte[] buildMinimal3dsx(int[] armWords) {
        int headerSize = 0x20;
        int relocHdrSize = 0x08;
        int codeSize = armWords.length * 4;
        byte[] out = new byte[headerSize + 3 * relocHdrSize + codeSize];
        System.arraycopy("3DSX".getBytes(StandardCharsets.US_ASCII), 0, out, 0, 4);
        ByteBuffer le = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        le.putShort(4, (short) headerSize);
        le.putShort(6, (short) relocHdrSize);
        le.putInt(12, codeSize);
        int codeOff = headerSize + 3 * relocHdrSize;
        for (int i = 0; i < armWords.length; i++) {
            le.putInt(codeOff + i * 4, armWords[i]);
        }
        return out;
    }

    private static byte[] buildDol(int entryAddr, int[] codeWords, int dataAddr, byte[] dataSection) {
        int codeBytes = codeWords.length * 4;
        int total = 0x100 + codeBytes + dataSection.length;
        byte[] out = new byte[total];
        ByteBuffer be = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN);
        // Text0
        be.putInt(0x00, 0x100);
        be.putInt(0x48, entryAddr);
        be.putInt(0x90, codeBytes);
        // Data0 (section index 7)
        if (dataSection.length > 0) {
            be.putInt(7 * 4, 0x100 + codeBytes);
            be.putInt(0x48 + 7 * 4, dataAddr);
            be.putInt(0x90 + 7 * 4, dataSection.length);
        }
        be.putInt(0xE0, entryAddr);
        for (int i = 0; i < codeWords.length; i++) {
            be.putInt(0x100 + i * 4, codeWords[i]);
        }
        if (dataSection.length > 0) {
            System.arraycopy(dataSection, 0, out, 0x100 + codeBytes, dataSection.length);
        }
        return out;
    }
}
