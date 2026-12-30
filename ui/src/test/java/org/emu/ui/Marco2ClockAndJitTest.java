// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.ConsoleClock;
import org.emu.core.RomImage;
import org.emu.core.RomLoader;
import org.emu.gamecube.GameCubeConsole;
import org.emu.gamecube.GameCubeMemory;
import org.emu.gamecube.GekkoCpu;
import org.emu.n3ds.Arm11Cpu;
import org.emu.n3ds.N3dsConsole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for MARCO 2 — Hardware-faithful clock budgets (GameCube 486 MHz / TB=CPU/12,
 * 3DS 268.123480 MHz / SystemTick derived from CPU cycles), configurable CPI,
 * SlowSpeedAudioPolicy, and strict differential Interpreter vs. Optimized Tier 2 JIT tests
 * (including self-loop compilation) for both GekkoJit and Arm11Jit.
 */
class Marco2ClockAndJitTest {
    @TempDir Path temp;

    @AfterEach
    void restoreClockDefaults() {
        ConsoleClock.resetDefaults();
    }

    private RomImage buildDol(String name, int... words) throws Exception {
        byte[] dol = new byte[0x400];
        ByteBuffer bb = ByteBuffer.wrap(dol).order(ByteOrder.BIG_ENDIAN);
        bb.putInt(0x00, 0x100);
        bb.putInt(0x48, 0x8000_3100);
        bb.putInt(0x90, 0x300);
        bb.putInt(0xE0, 0x8000_3100);
        for (int i = 0; i < words.length; i++) {
            bb.putInt(0x100 + i * 4, words[i]);
        }
        Path p = temp.resolve(name);
        Files.write(p, dol);
        return RomLoader.load(p);
    }

    private RomImage build3dsx(String name, int... armWords) throws Exception {
        int codeBytes = Math.max(0x80, armWords.length * 4);
        byte[] rom = new byte[0x38 + codeBytes];
        ByteBuffer bb = ByteBuffer.wrap(rom).order(ByteOrder.LITTLE_ENDIAN);
        rom[0] = '3'; rom[1] = 'D'; rom[2] = 'S'; rom[3] = 'X';
        bb.putShort(0x04, (short) 0x20);
        bb.putShort(0x06, (short) 0x08);
        bb.putInt(0x10, codeBytes);
        for (int i = 0; i < armWords.length; i++) {
            bb.putInt(0x38 + i * 4, armWords[i]);
        }
        Path p = temp.resolve(name);
        Files.write(p, rom);
        return RomLoader.load(p);
    }

    @Test
    void gameCubeClockBudgetDerivesTimebaseAsCyclesDiv12AndRespectsCpi() throws Exception {
        // Pure self-branch loop `b .` (0x48000000) -> fast idle-skip through full frame budget
        RomImage dol = buildDol("gc_clock.dol", 0x4800_0000);

        ConsoleClock.Spec ntsc = ConsoleClock.gameCube(false);
        assertEquals(8_108_100L, ntsc.cyclesPerFrame());
        assertEquals(675_675L, ntsc.cyclesPerFrame() / ntsc.tickDivisor());
        assertEquals(40_500_000L, ntsc.tickHz());
        assertEquals(486.0, ntsc.targetMipsFor100Percent(), 0.001);
        assertEquals(50.0, ntsc.speedPercentFromMips(243.0), 0.001);

        ConsoleClock.Spec pal = ConsoleClock.gameCube(true);
        assertEquals(9_720_000L, pal.cyclesPerFrame());
        assertEquals(810_000L, pal.cyclesPerFrame() / pal.tickDivisor());

        // CPI = 1.0 -> 1 NTSC frame executes 8,108,100 cycles and advances TB by exact 675,675 ticks
        ConsoleClock.setGameCubeCpi(1.0);
        try (GameCubeConsole gc = new GameCubeConsole(dol, temp)) {
            gc.runFrame();
            assertEquals(8_108_100L, gc.cpu().totalCpuCycles());
            assertEquals(675_675L, gc.cpu().timeBase());
            assertEquals(0, gc.cpu().tbCycleRemainder());
        }

        // CPI = 2.0 -> 1 NTSC frame executes half instructions, STILL exact 8,108,100 cycles & 675,675 TB ticks!
        ConsoleClock.setGameCubeCpi(2.0);
        try (GameCubeConsole gc = new GameCubeConsole(dol, temp)) {
            gc.runFrame();
            assertEquals(4_054_050L, gc.cpu().executedInstructions());
            assertEquals(8_108_100L, gc.cpu().totalCpuCycles());
            assertEquals(675_675L, gc.cpu().timeBase());
        }
    }

    @Test
    void n3dsClockBudgetDerivesSystemTickContinuouslyFrom268MhzCpuCycles() throws Exception {
        // Pure self-branch loop `b .` (0xEAFFFFFE)
        RomImage rom = build3dsx("n3ds_clock.3dsx", 0xEAFF_FFFE);
        ConsoleClock.Spec spec = ConsoleClock.n3ds();
        assertEquals(268_123_480L, spec.cpuHz());
        assertEquals(268.123480, spec.targetMipsFor100Percent(), 0.0001);

        try (N3dsConsole n3ds = new N3dsConsole(rom, temp)) {
            // Run 60 frames (= exactly 1.0 second of emulated O3DS hardware time)
            for (int f = 0; f < 60; f++) {
                n3ds.runFrame();
            }
            assertEquals(268_123_480L, n3ds.kernel().systemTick(),
                    "60 frames at 60 Hz must advance SystemTick by exact 268,123,480 cycles");
            assertEquals(268_123_480L, n3ds.arm11(0).totalCpuCycles());
        }
    }

    @Test
    void gekkoOptimizedJitWithSelfLoopsMatchesInterpreterBitExactly() throws Exception {
        // PowerPC test program exercising self-loop compilation (bdnz + bne), bl/blr, mflr/mtlr/mtctr,
        // lwzu/stwu, lbzx/stbx, slw, srw, srawi, rlwimi, cmpi, and DEC crossing inside the loop:
        //   0x80003100: li   r3, 200          (loop outer calls -> promotes to Tier 2 JIT at 48 hits!)
        //   outer (0x80003104):
        //   0x80003104: bl   +16 -> 0x80003114
        //   0x80003108: addi r3, r3, -1
        //   0x8000310C: cmpi cr0, r3, 0
        //   0x80003110: bne  -12 -> 0x80003104
        //   0x80003114: b    0   (done -> halt loop)
        //   Wait: place subroutine at 0x80003118 and jump to 0x80003118!
        int[] code = {
                0x3860_00C8, // 0x3100: li r3, 200
                0x3CE0_8002, // 0x3104: lis r7, 0x8002 (buffer base 0x80020000)
                // outer (0x3108):
                0x4800_0015, // 0x3108: bl +20 -> 0x311C (subroutine)
                0x3863_FFFF, // 0x310C: addi r3, r3, -1
                0x2C03_0000, // 0x3110: cmpwi cr0, r3, 0
                0x4082_FFF4, // 0x3114: bne -12 -> 0x3108
                0x4800_0000, // 0x3118: b . (done)
                // subroutine (0x311C): tight inner loop (16 iterations via CTR bdnz)
                0x3880_0010, // 0x311C: li r4, 16
                0x7C89_03A6, // 0x3120: mtctr r4
                0x38A0_0000, // 0x3124: li r5, 0 (byte index)
                // inner self-loop (0x3128):
                0x7CC5_38AE, // 0x3128: lbzx r6, r5, r7
                0x38C6_0007, // 0x312C: addi r6, r6, 7
                0x7CC5_39AE, // 0x3130: stbx r6, r5, r7
                0x54C8_1038, // 0x3134: rlwinm r8, r6, 2, 0, 28
                0x50C8_083E, // 0x3138: rlwimi r8, r6, 1, 0, 31
                0x7D09_1E70, // 0x313C: srawi r9, r8, 3
                0x7D2A_4A14, // 0x3140: add r9, r10, r9
                0x7D4A_4A14, // 0x3144: add r10, r10, r9
                0x38A5_0001, // 0x3148: addi r5, r5, 1
                0x4200_FFDC, // 0x314C: bdnz -36 -> 0x3128 (SELF LOOP!)
                0x4E80_0020  // 0x3150: blr
        };
        RomImage dol = buildDol("gc_jit_diff.dol", code);

        long interpHash;
        int interpDec, interpR10;
        long interpTb, interpDecSrv;
        byte[] interpBuf = new byte[16];

        try (GameCubeConsole gc = new GameCubeConsole(dol, temp)) {
            GekkoCpu cpu = gc.cpu();
            GameCubeMemory mem = gc.memory();
            cpu.setBlockCacheEnabled(false);
            cpu.setJitEnabled(false);
            // DEC handler: addi r20, r20, 1; rfi
            mem.write32(0x8000_0900, 0x3A94_0001);
            mem.write32(0x8000_0904, 0x4C00_0064);
            cpu.setMsr(cpu.msr() | (1 << 15));
            cpu.setDec(150);
            cpu.runSlice(40_000);
            interpHash = cpu.stateHash();
            interpDec = cpu.dec();
            interpTb = cpu.timeBase();
            interpDecSrv = cpu.decIrqServiced();
            interpR10 = cpu.gpr(10);
            for (int i = 0; i < 16; i++) interpBuf[i] = (byte) mem.read8(0x8002_0000 + i);
        }

        try (GameCubeConsole gc = new GameCubeConsole(dol, temp)) {
            GekkoCpu cpu = gc.cpu();
            GameCubeMemory mem = gc.memory();
            cpu.setBlockCacheEnabled(true);
            cpu.setJitEnabled(true);
            mem.write32(0x8000_0900, 0x3A94_0001);
            mem.write32(0x8000_0904, 0x4C00_0064);
            cpu.setMsr(cpu.msr() | (1 << 15));
            cpu.setDec(150);
            cpu.runSlice(40_000);

            assertTrue(cpu.jitCompiledBlocks() > 0, "Optimized GekkoJit must compile hot blocks");
            assertTrue(cpu.jitExecutions() > 0, "Optimized GekkoJit must execute compiled Tier 2 blocks");
            assertEquals(interpHash, cpu.stateHash(), "GekkoJit CPU state must match interpreter bit-for-bit");
            assertEquals(interpR10, cpu.gpr(10));
            assertEquals(interpTb, cpu.timeBase(), "TimeBase must match interpreter bit-for-bit");
            assertEquals(interpDec, cpu.dec(), "DEC must match interpreter bit-for-bit");
            assertEquals(interpDecSrv, cpu.decIrqServiced(), "DEC serviced count must match interpreter");
            byte[] jitBuf = new byte[16];
            for (int i = 0; i < 16; i++) jitBuf[i] = (byte) mem.read8(0x8002_0000 + i);
            assertArrayEquals(interpBuf, jitBuf, "Memory contents must match interpreter bit-for-bit");
        }
    }

    @Test
    void arm11OptimizedJitWithSelfLoopsMatchesInterpreterBitExactly() throws Exception {
        // ARM32 test program exercising self-loop compilation, BL/BX LR, post-index LDR/STR,
        // shifted ALU (LSL/LSR/ASR), MUL/MLA, CMP/BNE:
        //   0x00100000: mov r0, #120           (0xE3A00078)
        //   0x00100004: mov r1, #0x08000000    (0xE3A01408) (HEAP base)
        //   0x00100008: mov r6, #0             (0xE3A06000) (accumulator)
        //   outer (0x0010000C):
        //   0x0010000C: bl  +16 -> 0x00100024  (0xEB000004)
        //   0x00100010: sub r0, r0, #1         (0xE2400001)
        //   0x00100014: cmp r0, #0             (0xE3500000)
        //   0x00100018: bne -20 -> 0x0010000C  (0x1AFFFFFB)
        //   0x0010001C: b   -4  -> 0x0010001C  (0xEAFFFFFE) (done)
        //   0x00100020: nop                    (0xE1A00000)
        //   subroutine (0x00100024):
        //   0x00100024: mov r2, #16            (0xE3A02010) (loop count)
        //   0x00100028: mov r3, r1             (0xE1A03001) (ptr)
        //   inner self-loop (0x0010002C):
        //   0x0010002C: ldr r4, [r3]           (0xE5934000)
        //   0x00100030: add r4, r4, r2, lsl #1 (0xE0844082)
        //   0x00100034: str r4, [r3], #4       (0xE4834004) (post-index STR!)
        //   0x00100038: mla r6, r4, r2, r6     (0xE0266294) (MLA!)
        //   0x0010003C: sub r2, r2, #1         (0xE2422001)
        //   0x00100040: cmp r2, #0             (0xE3520000)
        //   0x00100044: bne -32 -> 0x0010002C  (0x1AFFFFF8) (SELF LOOP!)
        //   0x00100048: bx  lr                 (0xE12FFF1E)
        int[] code = {
                0xE3A0_0078,
                0xE3A0_1408,
                0xE3A0_6000,
                0xEB00_0004,
                0xE240_0001,
                0xE350_0000,
                0x1AFF_FFFB,
                0xEAFF_FFFE,
                0xE1A0_0000,
                0xE3A0_2010,
                0xE1A0_3001,
                0xE593_4000,
                0xE084_4082,
                0xE483_4004,
                0xE026_6294,
                0xE242_2001,
                0xE352_0000,
                0x1AFF_FFF8,
                0xE12F_FF1E
        };
        RomImage rom = build3dsx("n3ds_jit_diff.3dsx", code);

        long interpHash, interpCycles;
        int interpR6;
        int[] interpMem = new int[16];

        try (N3dsConsole n3ds = new N3dsConsole(rom, temp)) {
            n3ds.memory().mapRange(0x0800_0000, 0x1000);
            Arm11Cpu cpu = n3ds.arm11(0);
            cpu.setBlockCacheEnabled(false);
            cpu.setJitEnabled(false);
            cpu.runSlice(25_000);
            interpHash = cpu.stateHash();
            interpCycles = cpu.totalCpuCycles();
            interpR6 = cpu.reg(6);
            for (int i = 0; i < 16; i++) interpMem[i] = n3ds.memory().read32(0x0800_0000 + i * 4);
        }

        try (N3dsConsole n3ds = new N3dsConsole(rom, temp)) {
            n3ds.memory().mapRange(0x0800_0000, 0x1000);
            Arm11Cpu cpu = n3ds.arm11(0);
            cpu.setBlockCacheEnabled(true);
            cpu.setJitEnabled(true);
            cpu.runSlice(25_000);

            assertTrue(cpu.jitCompiledBlocks() > 0, "Optimized Arm11Jit must compile hot blocks");
            assertTrue(cpu.jitExecutions() > 0, "Optimized Arm11Jit must execute compiled Tier 2 blocks");
            assertEquals(interpHash, cpu.stateHash(), "Arm11Jit CPU state must match interpreter bit-for-bit");
            assertEquals(interpR6, cpu.reg(6));
            assertEquals(interpCycles, cpu.totalCpuCycles(), "ARM11 CPU cycles must match interpreter bit-for-bit");
            int[] jitMem = new int[16];
            for (int i = 0; i < 16; i++) jitMem[i] = n3ds.memory().read32(0x0800_0000 + i * 4);
            assertArrayEquals(interpMem, jitMem, "Memory contents must match interpreter bit-for-bit");
        }
    }

    @Test
    void slowSpeedAudioPolicyHasExpectedDefaultAndOptions() {
        assertEquals(3, SlowSpeedAudioPolicy.values().length);
        assertEquals("Silenciar abaixo de 90% (padrão)", SlowSpeedAudioPolicy.MUTE_BELOW_90.label());
        assertEquals("Desacelerar o áudio", SlowSpeedAudioPolicy.SLOW_DOWN.label());
        assertEquals("Deixar como está", SlowSpeedAudioPolicy.KEEP_AS_IS.label());
    }
}
