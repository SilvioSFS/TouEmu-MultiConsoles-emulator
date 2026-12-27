package org.example.touemu.ui;

import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gamecube.GameCubeDisc;
import org.example.touemu.gamecube.GameCubeDsp;
import org.example.touemu.gamecube.GameCubeDvd;
import org.example.touemu.gamecube.GameCubeFirmware;
import org.example.touemu.gamecube.GameCubeMemory;
import org.example.touemu.gamecube.GameCubeMemoryCard;
import org.example.touemu.n3ds.Arm11Cpu;
import org.example.touemu.n3ds.N3dsFileSystem;
import org.example.touemu.n3ds.N3dsFirmware;
import org.example.touemu.n3ds.N3dsKernelHle;
import org.example.touemu.n3ds.N3dsMemory;
import org.example.touemu.n3ds.Pica200Gpu;
import org.example.touemu.n3ds.PicaShaderGen;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for the Part 1 GameCube and Nintendo 3DS compatibility breakthroughs:
 * ARM11 VFPv2 unary/VCVT/VMOV2/short-vector accuracy, thread-safe N3dsMemory reads,
 * PICA200 texture format & TEV shader accuracy, 3DS FSUSER SaveData/ExtData/OpenDirectory HLE,
 * GameCube deferred async DI TCINT latency, and optional firmware asset detection.
 */
class Gc3dsCompatibilityTest {
    @TempDir Path temp;

    @Test
    void arm11VfpUnaryVmovVnegVabsVsqrtVcvtAndVmov2() {
        N3dsMemory mem = new N3dsMemory();
        N3dsFileSystem fs = new N3dsFileSystem();
        N3dsKernelHle kernel = new N3dsKernelHle(mem, fs);
        Arm11Cpu cpu = new Arm11Cpu(0, mem, kernel);
        cpu.setBlockCacheEnabled(false);

        int pc = 0x0010_0000;
        // 0x00: VMOV.F32 s1, s0  (EEF00A40 -> D=1, Vd=0 -> s1, opc2=0, nBit=0 -> preserves negative sign!)
        // 0x04: VABS.F32 s2, s0  (EEB01AC0 -> D=0, Vd=1 -> s2, opc2=0, nBit=1 -> abs)
        // 0x08: VNEG.F32 s3, s0  (EEF11A40 -> D=1, Vd=1 -> s3, opc2=1, nBit=0 -> negate, NOT sqrt!)
        // 0x0C: VSQRT.F32 s4, s2 (EEB12AC1 -> D=0, Vd=2 -> s4, opc2=1, nBit=1 -> sqrt(4.0)=2.0)
        // 0x10: VCVT.F32.S32 s5, s6 (EEF82AC3 -> opc2=8, nBit=1 -> signed int -5 -> -5.0f)
        // 0x14: VCVT.F32.U32 s7, s6 (EEF83A43 -> opc2=8, nBit=0 -> unsigned 0xFFFFFFFB -> 4.2949673E9f)
        // 0x18: VMOV s8, s9, r0, r1 (EC410A14 -> two-ARM-register write to s8, s9)
        // 0x1C: VMOV r2, r3, s8, s9 (EC532A14 -> two-ARM-register read from s8, s9)
        int[] code = {
                0xEEF00A40,
                0xEEB01AC0,
                0xEEF11A40,
                0xEEB12AC1,
                0xEEF82AC3,
                0xEEF83A43,
                0xEC410A14,
                0xEC532A14
        };
        for (int i = 0; i < code.length; i++) {
            mem.write32(pc + i * 4, code[i]);
        }
        cpu.reset(pc, 0x0FFF_F000, N3dsMemory.TLS_BASE, false);
        cpu.setReg(0, Float.floatToRawIntBits(-4.0f));
        // Load s0 = -4.0f, s6 = -5 (int bits)
        // Use a tiny VMOV s0, r0 and VMOV s6, r1 setup via direct registers:
        // Write helper instructions before pc or use VMOV directly:
        int setupPc = 0x000F_F000;
        mem.write32(setupPc + 0, 0xEE000A10); // VMOV s0, r0 (-4.0f)
        mem.write32(setupPc + 4, 0xEE031A10); // VMOV s6, r1 (-5)
        cpu.reset(setupPc, 0x0FFF_F000, N3dsMemory.TLS_BASE, false);
        cpu.setReg(0, Float.floatToRawIntBits(-4.0f));
        cpu.setReg(1, -5);
        cpu.step();
        cpu.step();

        cpu.setReg(15, pc);
        cpu.setReg(0, 0x1122_3344);
        cpu.setReg(1, 0x5566_7788);
        for (int i = 0; i < code.length; i++) {
            cpu.step();
        }

        // Read back s1..s5, s7 via VMOV rN, sN
        int readPc = 0x000F_F100;
        mem.write32(readPc + 0,  0xEE104A90); // VMOV r4, s1
        mem.write32(readPc + 4,  0xEE115A10); // VMOV r5, s2
        mem.write32(readPc + 8,  0xEE116A90); // VMOV r6, s3
        mem.write32(readPc + 12, 0xEE127A10); // VMOV r7, s4
        mem.write32(readPc + 16, 0xEE128A90); // VMOV r8, s5
        mem.write32(readPc + 20, 0xEE139A90); // VMOV r9, s7
        cpu.setReg(15, readPc);
        for (int i = 0; i < 6; i++) cpu.step();

        assertEquals(-4.0f, Float.intBitsToFloat(cpu.reg(4)), 1e-6f, "VMOV.F32 must preserve negative sign");
        assertEquals(4.0f, Float.intBitsToFloat(cpu.reg(5)), 1e-6f, "VABS.F32 must compute abs");
        assertEquals(4.0f, Float.intBitsToFloat(cpu.reg(6)), 1e-6f, "VNEG.F32 must negate -4.0f -> +4.0f");
        assertEquals(2.0f, Float.intBitsToFloat(cpu.reg(7)), 1e-6f, "VSQRT.F32 must compute sqrt(4.0f) -> 2.0f");
        assertEquals(-5.0f, Float.intBitsToFloat(cpu.reg(8)), 1e-6f, "VCVT.F32.S32 must treat operand as signed");
        assertTrue(Float.intBitsToFloat(cpu.reg(9)) > 4.0e9f, "VCVT.F32.U32 must treat operand as unsigned");
        assertEquals(0x1122_3344, cpu.reg(2), "VMOV 0xEC4/0xEC5 must transfer low word");
        assertEquals(0x5566_7788, cpu.reg(3), "VMOV 0xEC4/0xEC5 must transfer high word");
    }

    @Test
    void n3dsMemoryConcurrentReadDoesNotCorruptCpuPageCache() {
        N3dsMemory mem = new N3dsMemory();
        int addrA = 0x0800_1004;
        int addrB = 0x1400_2004;
        mem.write32(addrA, 0xCAFE_BABE);
        mem.write32(addrB, 0x1234_5678);

        assertEquals(0xCAFE_BABE, mem.read32(addrA));
        assertEquals(0x1234_5678, mem.read32Concurrent(addrB));
        assertEquals(0x5678, mem.read16Concurrent(addrB));
        assertEquals(0x78, mem.read8Concurrent(addrB));
        // CPU page cache must still serve addrA cleanly
        assertEquals(0xCAFE_BABE, mem.read32(addrA));
    }

    @Test
    void pica200TextureFormatsAndShaderGenUseAccurate3dbrewLayout() {
        N3dsMemory mem = new N3dsMemory();
        Pica200Gpu gpu = new Pica200Gpu(mem);
        int base = 0x1410_0000;
        // Format 11 = A4: low nibble pixel 0 = 0x0 (alpha 0), high nibble pixel 1 = 0xF (alpha 255), RGB must be 0!
        mem.write8(base, 0xF0);
        int[] out = new int[64];
        gpu.decodeTextureMortonToArgb(base, 8, 8, 11, out);
        assertEquals(0x0000_0000, out[0], "A4 alpha=0 must have RGB=0 and A=0");
        assertEquals(0xFF00_0000, out[1], "A4 alpha=15 must have RGB=0 and A=255");

        // Format 10 = L4: low nibble pixel 0 = 0x0 (black, A=255), high nibble pixel 1 = 0xF (white, A=255)
        gpu.decodeTextureMortonToArgb(base, 8, 8, 10, out);
        assertEquals(0xFF00_0000, out[0], "L4 lum=0 must be opaque black");
        assertEquals(0xFFFF_FFFF, out[1], "L4 lum=15 must be opaque white");

        // Format 3 = RGB565 (pure red 0xF800)
        mem.write16(base, 0xF800);
        gpu.decodeTextureMortonToArgb(base, 8, 8, 3, out);
        assertEquals(0xFFFF_0000, out[0], "Format 3 must decode RGB565");

        // Format 4 = RGBA4 (0xF0F8 -> R=255, G=0, B=255, A=0x88)
        mem.write16(base, 0xF0F8);
        gpu.decodeTextureMortonToArgb(base, 8, 8, 4, out);
        assertEquals(0x88FF_00FF, out[0], "Format 4 must decode RGBA4");

        // PicaShaderGen alpha operand shifts (>> 15 and >> 18) and alpha test uniform
        String uber = PicaShaderGen.uberFragmentShader();
        assertTrue(uber.contains("(opReg >> 15) & 7"), "TEV alpha_op1 must use bit 15");
        assertTrue(uber.contains("(opReg >> 18) & 7"), "TEV alpha_op2 must use bit 18");
        assertTrue(uber.contains("uAlphaTest"), "Uber shader must support PICA200 alpha test");
    }

    @Test
    void n3dsFsUserHandlesSaveFormatExtDataAndOpenDirectory() {
        N3dsMemory mem = new N3dsMemory();
        N3dsFileSystem fs = new N3dsFileSystem();
        N3dsKernelHle kernel = new N3dsKernelHle(mem, fs);
        Arm11Cpu cpu = new Arm11Cpu(0, mem, kernel);
        cpu.setBlockCacheEnabled(false);

        int pc = 0x0010_0000;
        int tls = N3dsMemory.TLS_BASE;
        int cb = tls + 0x80;
        // Connect to srv:, get fs:USER handle
        int strAddr = 0x0800_0000;
        mem.writeBytes(strAddr, "srv:\0".getBytes(StandardCharsets.US_ASCII), 0, 5);
        mem.write32(pc, 0xEF00_002D); // svcConnectToPort
        cpu.reset(pc, 0x0FFF_F000, tls, false);
        cpu.setReg(1, strAddr);
        cpu.step();
        int srvHandle = cpu.reg(1);

        // GetServiceHandle("fs:USER")
        mem.write32(cb + 0, 0x0005_0100);
        mem.writeBytes(cb + 4, "fs:USER\0".getBytes(StandardCharsets.US_ASCII), 0, 8);
        mem.write32(cb + 12, 7);
        mem.write32(pc + 4, 0xEF00_0032);
        cpu.setReg(0, srvHandle);
        cpu.step();
        int fsHandle = mem.read32(cb + 12);
        assertTrue(fsHandle >= 0x100);

        // 1) GetFormatInfo(SAVEDATA=4) before format -> ERR_NOT_FORMATTED (0xC8A0_4554)
        mem.write32(cb + 0, 0x0845_00C2);
        mem.write32(cb + 4, N3dsFileSystem.ARCHIVE_SAVEDATA);
        mem.write32(pc + 8, 0xEF00_0032);
        cpu.setReg(0, fsHandle);
        cpu.step();
        assertEquals(0xC8A0_4554, mem.read32(cb + 4));

        // 2) FormatSaveData (0x084C) -> GetFormatInfo now succeeds with exact dirs/files!
        mem.write32(cb + 0, 0x084C_0242);
        mem.write32(cb + 20, 1); // dirs
        mem.write32(cb + 24, 1); // files
        mem.write32(cb + 36, 1); // duplicate
        mem.write32(pc + 12, 0xEF00_0032);
        cpu.setReg(0, fsHandle);
        cpu.step();
        assertEquals(0, mem.read32(cb + 4));

        mem.write32(cb + 0, 0x0845_00C2);
        mem.write32(cb + 4, N3dsFileSystem.ARCHIVE_SAVEDATA);
        mem.write32(pc + 16, 0xEF00_0032);
        cpu.setReg(0, fsHandle);
        cpu.step();
        assertEquals(0, mem.read32(cb + 4));
        assertEquals(1, mem.read32(cb + 12));
        assertEquals(1, mem.read32(cb + 16));

        // 3) OpenArchive(EXTDATA=6) before CreateExtSaveData -> NOT_FOUND (0xC880_4478)
        mem.write32(cb + 0, 0x080C_00C2);
        mem.write32(cb + 4, 0x0000_0006);
        mem.write32(pc + 20, 0xEF00_0032);
        cpu.setReg(0, fsHandle);
        cpu.step();
        assertEquals(0xC880_4478, mem.read32(cb + 4));

        // 4) CreateExtSaveData (0x0851) -> OpenArchive(6) -> OpenDirectory(0x080B) -> FSDir:Read + Close
        mem.write32(cb + 0, 0x0851_0242);
        mem.write32(cb + 20, 15);
        mem.write32(cb + 24, 817);
        mem.write32(pc + 24, 0xEF00_0032);
        cpu.setReg(0, fsHandle);
        cpu.step();
        assertEquals(0, mem.read32(cb + 4));

        mem.write32(cb + 0, 0x080C_00C2);
        mem.write32(cb + 4, 0x0000_0006);
        mem.write32(pc + 28, 0xEF00_0032);
        cpu.setReg(0, fsHandle);
        cpu.step();
        assertEquals(0, mem.read32(cb + 4));
        int extArch = mem.read32(cb + 8);

        mem.write32(cb + 0, 0x080B_0102);
        mem.write32(cb + 4, extArch);
        mem.write32(pc + 32, 0xEF00_0032);
        cpu.setReg(0, fsHandle);
        cpu.step();
        assertEquals(0, mem.read32(cb + 4));
        int dirHandle = mem.read32(cb + 12);
        assertTrue(dirHandle >= 0x100);

        mem.write32(cb + 0, 0x0801_0042); // FSDir:Read -> 0 entries
        mem.write32(pc + 36, 0xEF00_0032);
        cpu.setReg(0, dirHandle);
        cpu.step();
        assertEquals(0, mem.read32(cb + 4));
        assertEquals(0, mem.read32(cb + 8));

        // 5) IsSdmcDetected (0x081C) returns 1
        mem.write32(cb + 0, 0x081C_0000);
        mem.write32(pc + 40, 0xEF00_0032);
        cpu.setReg(0, fsHandle);
        cpu.step();
        assertEquals(0, mem.read32(cb + 4));
        assertEquals(1, mem.read32(cb + 8));
    }

    @Test
    void gameCubeDvdDefersAsyncTcintUntilLatencyElapses() throws Exception {
        byte[] iso = new byte[64 * 1024];
        iso[0x1C] = (byte) 0xC2; iso[0x1D] = (byte) 0x33; iso[0x1E] = (byte) 0x9F; iso[0x1F] = (byte) 0x3D;
        iso[0x400] = 0x55; iso[0x401] = (byte) 0xAA;
        Path isoPath = temp.resolve("test.iso");
        Files.write(isoPath, iso);
        RomImage rom = RomLoader.load(isoPath);
        GameCubeDisc disc = GameCubeDisc.parse(rom);
        try (GameCubeDvd dvd = new GameCubeDvd(rom, disc)) {
            GameCubeMemory mem = new GameCubeMemory(new GameCubeDsp(), dvd, new GameCubeMemoryCard());
            // Enable TCINTMSK (bit 3 = 0x08) to simulate OS DVDReadAsync interrupt-driven DMA
            dvd.write32(0x00, 0x08, mem);
            dvd.write32(0x08, 0xA800_0000, mem); // Read Disc
            dvd.write32(0x0C, 0x400 >>> 2, mem); // disc offset 0x400
            dvd.write32(0x10, 32, mem);
            dvd.write32(0x14, 0x0010_0000, mem);
            dvd.write32(0x18, 32, mem);
            dvd.write32(0x1C, 3, mem); // DMA + TSTART

            // Data is in RAM, but TCINT must NOT preempt synchronously on write!
            assertEquals(0x55, mem.read8(0x8010_0000));
            assertFalse(dvd.isInterruptActive(), "Async DI TCINT must defer past DICR write");

            // Advance slices until TCINT fires
            for (int i = 0; i < 4 && !dvd.isInterruptActive(); i++) {
                dvd.tickSlice(mem);
            }
            assertTrue(dvd.isInterruptActive(), "Deferred DI TCINT must fire after slice latency");
        }
    }

    @Test
    void optionalFirmwareDetectsGameCubeDspRomsAndN3dsSharedFont() throws Exception {
        Path biosDir = temp.resolve("bios");
        Files.createDirectories(biosDir);
        Files.write(biosDir.resolve("dsp_rom.bin"), new byte[GameCubeFirmware.DSP_ROM_BYTES]);
        Files.write(biosDir.resolve("dsp_coef.bin"), new byte[GameCubeFirmware.DSP_COEF_BYTES]);
        byte[] fakeFont = new byte[0x200];
        fakeFont[0] = 'C'; fakeFont[1] = 'F'; fakeFont[2] = 'N'; fakeFont[3] = 'T';
        Files.write(biosDir.resolve("shared_font.bin"), fakeFont);

        GameCubeFirmware gcFw = GameCubeFirmware.inspect(biosDir);
        assertTrue(gcFw.hasDspRoms());
        assertEquals(8192, gcFw.dspRomBytes().length);
        assertEquals(4096, gcFw.dspCoefBytes().length);

        N3dsFirmware n3dsFw = N3dsFirmware.inspect(biosDir);
        assertEquals(N3dsFirmware.Status.LOADED, n3dsFw.sharedFontItem().status());
        assertEquals(0x200, n3dsFw.sharedFontBytes().length);
    }
}
