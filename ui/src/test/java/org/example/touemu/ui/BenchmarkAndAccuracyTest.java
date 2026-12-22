package org.example.touemu.ui;

import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.MgbaConsole;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.nes.NesConsole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BenchmarkAndAccuracyTest {
    @TempDir Path temp;

    @Test
    void benchmarkCollectsAllMarco1MetricsAcrossNativeAndExperimentalConsoles() throws Exception {
        Benchmark.EnvironmentInfo env = Benchmark.EnvironmentInfo.detect();
        assertNotNull(env.cpu());
        assertFalse(env.cpu().isBlank());
        assertTrue(env.logicalCores() >= 1);
        assertFalse(env.javaVersion().isBlank());

        // 1) Native core (NES)
        Path nesPath = Files.write(temp.resolve("bench_test.nes"), minimalNesBlarggPassRom());
        RomImage nesRom = RomLoader.load(nesPath);
        try (Console nes = Benchmark.open(nesRom, temp.toString())) {
            Benchmark.Result r = Benchmark.measure(nesRom, nes, 5, 30, false);
            assertEquals(ConsoleType.NES, r.consoleType());
            assertTrue(r.avgFps() > 0.0);
            assertTrue(r.onePercentLowFps() > 0.0);
            assertTrue(r.maxFrameMs() >= r.p99FrameMs());
            assertTrue(r.inputLatencyAvgMs() >= 0.0);
            assertTrue(r.pipelineLatencyMs() > r.inputLatencyAvgMs());
            assertTrue(r.audioSamplesPerFrame() > 0.0);
            assertTrue(r.nativeBundledTiming());
            assertFalse(r.hasCpuStateHash());
        }

        // 2) Experimental core (GameCube .dol)
        Path dolPath = Files.write(temp.resolve("bench_test.dol"), minimalGcDol());
        RomImage gcRom = RomLoader.load(dolPath);
        try (Console gc = Benchmark.open(gcRom, temp.toString())) {
            Benchmark.Result r = Benchmark.measure(gcRom, gc, 2, 10, false);
            assertEquals(ConsoleType.GAMECUBE, r.consoleType());
            assertTrue(r.avgFps() > 0.0);
            assertTrue(r.onePercentLowFps() > 0.0);
            assertFalse(r.nativeBundledTiming());
            assertTrue(r.hasCpuStateHash());
            assertNotEquals(0L, r.cpuStateHash());
        }

        // 3) Experimental core (3DS .3dsx)
        Path dsxPath = Files.write(temp.resolve("bench_test.3dsx"), minimal3dsx());
        RomImage n3dsRom = RomLoader.load(dsxPath);
        try (Console n3ds = Benchmark.open(n3dsRom, temp.toString())) {
            Benchmark.Result r = Benchmark.measure(n3dsRom, n3ds, 2, 10, false);
            assertEquals(ConsoleType.N3DS, r.consoleType());
            assertTrue(r.avgFps() > 0.0);
            assertTrue(r.hasCpuStateHash());
            assertNotEquals(0L, r.cpuStateHash());
        }
    }

    @Test
    void accuracySuiteDetectsSyntheticBlarggNesPassAndMgbaRegisterReads() throws Exception {
        // Synthetic NES ROM writes Blargg $6000 signature DE B0 61, status 0x00 and "Passed" at $6004
        Path nesPath = Files.write(temp.resolve("blargg_synth.nes"), minimalNesBlarggPassRom());
        AccuracySuite.TestResult res = AccuracySuite.runSingle(nesPath, temp.toString(), 30);
        assertEquals(ConsoleType.NES, res.console());
        assertEquals(AccuracySuite.Verdict.PASS, res.verdict(), "Detail: " + res.detail());
        assertTrue(res.detail().contains("Passed"), "Detail: " + res.detail());

        // Verify NesConsole.peekByte reads $6001..$6003 cleanly
        try (NesConsole nes = new NesConsole(RomLoader.load(nesPath))) {
            nes.runFrame();
            assertEquals(0xDE, nes.peekByte(0x6001));
            assertEquals(0xB0, nes.peekByte(0x6002));
            assertEquals(0x61, nes.peekByte(0x6003));
        }

        // Verify MgbaConsole readMemory8 & readRegister work on a minimal GBC ROM
        Path gbPath = Files.write(temp.resolve("mooneye_synth.gb"), minimalGbMooneyePassRom());
        try (Console c = Benchmark.open(RomLoader.load(gbPath), temp.toString())) {
            MgbaConsole gb = (MgbaConsole) c;
            gb.runFrame();
            assertEquals(3, gb.readRegister("b"));
            assertEquals(5, gb.readRegister("c"));
            assertEquals(8, gb.readRegister("d"));
            assertEquals(13, gb.readRegister("e"));
            assertEquals(21, gb.readRegister("h"));
            assertEquals(34, gb.readRegister("l"));
        }
        AccuracySuite.TestResult gbRes = AccuracySuite.runSingle(gbPath, temp.toString(), 10);
        assertEquals(AccuracySuite.Verdict.PASS, gbRes.verdict(), "Detail: " + gbRes.detail());

        assertEquals(ConsoleType.N64, AccuracySuite.guessConsole(Path.of("addiu.z64")));
        assertEquals(ConsoleType.NDS, AccuracySuite.guessConsole(Path.of("rockwrestler.nds")));
        assertEquals(ConsoleType.GAMECUBE, AccuracySuite.guessConsole(Path.of("gctester.dol")));
        assertEquals(ConsoleType.N3DS, AccuracySuite.guessConsole(Path.of("3DSident.3dsx")));
        assertEquals(List.of(nesPath), AccuracySuite.discoverRoms(temp, ConsoleType.NES));
    }

    /** Minimal NROM-128 iNES (with PRG-RAM battery bit set) that writes Blargg $6000 PASS signature + "Passed". */
    private static byte[] minimalNesBlarggPassRom() {
        byte[] rom = new byte[16 + 16384 + 8192];
        rom[0] = 'N'; rom[1] = 'E'; rom[2] = 'S'; rom[3] = 0x1A;
        rom[4] = 1; // 16 KiB PRG
        rom[5] = 1; // 8 KiB CHR
        rom[6] = 0x02; // Battery-backed PRG-RAM at $6000-$7FFF
        int p = 16; // $C000
        byte[] msg = "Passed\0".getBytes(StandardCharsets.US_ASCII);
        // LDA #0xDE; STA $6001; LDA #0xB0; STA $6002; LDA #0x61; STA $6003
        p = emitLdaSta(rom, p, 0xDE, 0x6001);
        p = emitLdaSta(rom, p, 0xB0, 0x6002);
        p = emitLdaSta(rom, p, 0x61, 0x6003);
        for (int i = 0; i < msg.length; i++) {
            p = emitLdaSta(rom, p, msg[i] & 0xFF, 0x6004 + i);
        }
        p = emitLdaSta(rom, p, 0x00, 0x6000); // status = 0x00 (PASS)
        // JMP self ($C000 + offset)
        int jmpTarget = 0xC000 + (p - 16);
        rom[p++] = (byte) 0x4C;
        rom[p++] = (byte) (jmpTarget & 0xFF);
        rom[p++] = (byte) ((jmpTarget >>> 8) & 0xFF);
        // Reset vector at $FFFC -> $C000
        rom[16 + 0x3FFC] = 0x00;
        rom[16 + 0x3FFD] = (byte) 0xC0;
        return rom;
    }

    private static int emitLdaSta(byte[] rom, int p, int imm, int addr) {
        rom[p++] = (byte) 0xA9; // LDA #imm
        rom[p++] = (byte) imm;
        rom[p++] = (byte) 0x8D; // STA abs
        rom[p++] = (byte) (addr & 0xFF);
        rom[p++] = (byte) ((addr >>> 8) & 0xFF);
        return p;
    }

    /** Minimal 32 KiB Game Boy ROM that loads Mooneye Fibonacci PASS registers (B=3,C=5,D=8,E=13,H=21,L=34) and halts. */
    private static byte[] minimalGbMooneyePassRom() {
        byte[] rom = new byte[32768];
        // Entry at 0x0100: nop; jp 0x0150
        rom[0x0100] = 0x00;
        rom[0x0101] = (byte) 0xC3;
        rom[0x0102] = 0x50;
        rom[0x0103] = 0x01;
        // Nintendo logo bytes (0x0104..0x0133)
        byte[] logo = {
                (byte) 0xCE, (byte) 0xED, 0x66, 0x66, (byte) 0xCC, 0x0D, 0x00, 0x0B,
                0x03, 0x73, 0x00, (byte) 0x83, 0x00, 0x0C, 0x00, 0x0D,
                0x00, 0x08, 0x11, 0x1F, (byte) 0x88, (byte) 0x89, 0x00, 0x0E,
                (byte) 0xDC, (byte) 0xCC, 0x6E, (byte) 0xE6, (byte) 0xDD, (byte) 0xDD, (byte) 0xD9, (byte) 0x99,
                (byte) 0xBB, (byte) 0xBB, 0x67, 0x63, 0x6E, 0x0E, (byte) 0xEC, (byte) 0xCC,
                (byte) 0xDD, (byte) 0xDC, (byte) 0x99, (byte) 0x9F, (byte) 0xBB, (byte) 0xB9, 0x33, 0x3E
        };
        System.arraycopy(logo, 0, rom, 0x0104, logo.length);
        // Header checksum at 0x014D
        int sum = 0;
        for (int a = 0x0134; a <= 0x014C; a++) sum = (sum - (rom[a] & 0xFF) - 1) & 0xFF;
        rom[0x014D] = (byte) sum;
        // Code at 0x0150: DI; LD B,3; LD C,5; LD D,8; LD E,13; LD H,21; LD L,34; LD B,B; JR -2
        int p = 0x0150;
        rom[p++] = (byte) 0xF3; // DI
        rom[p++] = 0x06; rom[p++] = 3;
        rom[p++] = 0x0E; rom[p++] = 5;
        rom[p++] = 0x16; rom[p++] = 8;
        rom[p++] = 0x1E; rom[p++] = 13;
        rom[p++] = 0x26; rom[p++] = 21;
        rom[p++] = 0x2E; rom[p++] = 34;
        rom[p++] = 0x40; // LD B, B (Mooneye breakpoint)
        rom[p++] = 0x18; rom[p++] = (byte) 0xFE; // JR -2
        return rom;
    }

    private static byte[] minimalGcDol() {
        ByteBuffer b = ByteBuffer.allocate(0x100 + 8).order(ByteOrder.BIG_ENDIAN);
        b.putInt(0x00, 0x100);
        b.putInt(0x48, 0x8000_3100);
        b.putInt(0x90, 8);
        b.putInt(0xE0, 0x8000_3100);
        b.putInt(0x100, 0x3863_0001); // addi r3, r3, 1
        b.putInt(0x104, 0x4BFF_FFFC); // b -4
        return b.array();
    }

    private static byte[] minimal3dsx() {
        ByteBuffer b = ByteBuffer.allocate(0x2C + 8).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) '3').put((byte) 'D').put((byte) 'S').put((byte) 'X');
        b.putShort(0x04, (short) 0x20);
        b.putShort(0x06, (short) 0x0C);
        b.putInt(0x0C, 8);
        b.putInt(0x2C, 0xE280_0001); // add r0, r0, #1
        b.putInt(0x30, 0xEAFF_FFFD); // b -4
        return b.array();
    }
}
