// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.DeveloperDiagnostics;
import org.emu.core.HleMemOpsConfig;
import org.emu.gamecube.FlipperGpu;
import org.emu.gamecube.GameCubeDsp;
import org.emu.gamecube.GameCubeDvd;
import org.emu.gamecube.GameCubeMemory;
import org.emu.gamecube.GameCubeMemoryCard;
import org.emu.gamecube.GekkoCpu;
import org.emu.n3ds.Arm11Cpu;
import org.emu.n3ds.N3dsFileSystem;
import org.emu.n3ds.N3dsKernelHle;
import org.emu.n3ds.N3dsMemory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Marco A3 verification tests:
 * <ul>
 *   <li>Bit-exact differential tests for toggleable GameCube & 3DS HLE memory/cache ops;</li>
 *   <li>Reinforced idle skipping on GameCube (VI, DSP, memory, OS idle + DEC edge accuracy) and 3DS;</li>
 *   <li>64-byte false-sharing protection + word-check revalidation + true SMC eviction on compiled blocks;</li>
 *   <li>DevMode texture-capture deduplication;</li>
 *   <li>3DS fast Y2R (YUV420/422, Linear/Morton, all formats & rotations) & bulk memory copy/fill;</li>
 *   <li>GameCube tile-by-tile texture decoders across all formats.</li>
 * </ul>
 */
class MarcoA3PerfAndHleTest {

    @AfterEach
    void restoreDefaults() {
        HleMemOpsConfig.setEnabled(true);
    }

    // ---- 1. GameCube HLE MemOps differential (ON vs OFF) ----

    @Test
    void gekkoHleMemOpsMatchesInterpreterBitForBit() {
        int base = 0x8000_4000;
        int srcBuf = 0x8002_0000;
        int dstBuf = 0x8003_0000;
        int dstBuf2 = 0x8004_0000;
        int setBuf = 0x8005_0000;
        int ovlBuf = 0x8006_0000;

        int[] code = {
                // 1) lwzu/stwu word memcpy: 64 words (256 B) from srcBuf -> dstBuf
                0x3C60_8002, // lis r3, 0x8002
                0x3863_FFFC, // addi r3, r3, -4
                0x3C80_8003, // lis r4, 0x8003
                0x3884_FFFC, // addi r4, r4, -4
                0x38A0_0040, // li r5, 64
                0x7CA9_03A6, // mtctr r5
                // loop1:
                0x84C3_0004, // lwzu r6, 4(r3)
                0x94C4_0004, // stwu r6, 4(r4)
                0x4200_FFF8, // bdnz -8

                // 2) lbzu/stbu byte memcpy: 97 bytes from srcBuf+0x200 -> dstBuf+0x200
                0x3C60_8002, 0x6063_01FF, // r3 = 0x800201FF
                0x3C80_8003, 0x6084_01FF, // r4 = 0x800301FF
                0x38A0_0061, // li r5, 97
                0x7CA9_03A6, // mtctr r5
                // loop2:
                0x8CC3_0001, // lbzu r6, 1(r3)
                0x9CC4_0001, // stbu r6, 1(r4)
                0x4200_FFF8, // bdnz -8

                // 3) backward lbzu/stbu memmove (-1): overlapping dst > src (shift right by 7 bytes!)
                0x3C60_8003, 0x6063_0261, // r3 = 0x80030261
                0x3C80_8003, 0x6084_0268, // r4 = 0x80030268
                0x38A0_0040, // li r5, 64
                0x7CA9_03A6, // mtctr r5
                // loop3:
                0x8CC3_FFFF, // lbzu r6, -1(r3)
                0x9CC4_FFFF, // stbu r6, -1(r4)
                0x4200_FFF8, // bdnz -8

                // 4) lwz/stw/addi/addi word memcpy: 32 words srcBuf -> dstBuf2
                0x3C60_8002, // r3 = 0x80020000
                0x3C80_8004, // r4 = 0x80040000
                0x38A0_0020, // li r5, 32
                0x7CA9_03A6, // mtctr r5
                // loop4:
                0x80C3_0000, // lwz r6, 0(r3)
                0x90C4_0000, // stw r6, 0(r4)
                0x3863_0004, // addi r3, r3, 4
                0x3884_0004, // addi r4, r4, 4
                0x4200_FFF0, // bdnz -16

                // 5) stwu word memset non-uniform (0xDEADBEEF): 48 words at setBuf
                0x3C80_8005, 0x3884_FFFC, // r4 = 0x8004FFFC
                0x3CC0_DEAD, 0x60C6_BEEF, // r6 = 0xDEADBEEF
                0x38A0_0030, 0x7CA9_03A6, // ctr = 48
                0x94C4_0004, // stwu r6, 4(r4)
                0x4200_FFFC, // bdnz -4

                // 6) stbu byte memset (0x5A): 73 bytes at setBuf+0x200
                0x3C80_8005, 0x6084_01FF, // r4 = 0x800501FF
                0x38C0_005A, // r6 = 0x5A
                0x38A0_0049, 0x7CA9_03A6, // ctr = 73
                0x9CC4_0001, // stbu r6, 1(r4)
                0x4200_FFFC, // bdnz -4

                // 7) stw/addi word memset (0x00000000): 16 words at setBuf+0x300
                0x3C80_8005, 0x6084_0300,
                0x38C0_0000,
                0x38A0_0010, 0x7CA9_03A6,
                0x90C4_0000, // stw r6, 0(r4)
                0x3884_0004, // addi r4, r4, 4
                0x4200_FFF8, // bdnz -8

                // 8) DCFlushRange (dcbf 0, r4; addi r4, r4, 32; bdnz)
                0x3C80_8005,
                0x38A0_0010, 0x7CA9_03A6,
                0x7C00_20AC, // dcbf 0, r4 (op=31, rA=0, rB=4, xo=86)
                0x3884_0020, // addi r4, r4, 32
                0x4200_FFF8, // bdnz -8

                // 9) DCZeroRange (dcbz 0, r4; addi r4, r4, 32; bdnz) over 8 lines (256 B) at setBuf+0x400
                0x3C80_8005, 0x6084_0400,
                0x38A0_0008, 0x7CA9_03A6,
                0x7C00_27EC, // dcbz 0, r4 (op=31, rA=0, rB=4, xo=1014)
                0x3884_0020, // addi r4, r4, 32
                0x4200_FFF8, // bdnz -8

                // 10) Unsafe forward repeating overlap (dst = src + 4) MUST fall back to exact semantics!
                0x3C60_8006, 0x3863_FFFC, // r3 = 0x8005FFFC -> reads 0x80060000..
                0x3C80_8006,              // r4 = 0x80060000 -> writes 0x80060004..
                0x38A0_0010, 0x7CA9_03A6, // ctr = 16
                0x84C3_0004, // lwzu r6, 4(r3)
                0x94C4_0004, // stwu r6, 4(r4)
                0x4200_FFF8, // bdnz -8

                0x4800_0000  // b .
        };

        GameCubeMemory memRef = new GameCubeMemory(new GameCubeDsp(), new GameCubeDvd(null, null), new GameCubeMemoryCard());
        GameCubeMemory memHle = new GameCubeMemory(new GameCubeDsp(), new GameCubeDvd(null, null), new GameCubeMemoryCard());
        for (int i = 0; i < code.length; i++) {
            memRef.write32(base + i * 4, code[i]);
            memHle.write32(base + i * 4, code[i]);
        }
        // Populate source & pre-fill targets with distinct patterns
        for (int i = 0; i < 1024; i++) {
            int b = (i * 37 + 13) & 0xFF;
            memRef.write8(srcBuf + i, b);
            memHle.write8(srcBuf + i, b);
            memRef.write8(setBuf + 0x400 + i, 0xCC);
            memHle.write8(setBuf + 0x400 + i, 0xCC);
        }
        memRef.write32(ovlBuf, 0x1234_5678);
        memHle.write32(ovlBuf, 0x1234_5678);

        GekkoCpu cpuRef = new GekkoCpu(memRef);
        cpuRef.reset(base, false);
        cpuRef.setBlockCacheEnabled(false);
        HleMemOpsConfig.setEnabled(false);
        cpuRef.runSlice(1500);

        HleMemOpsConfig.resetStats();
        HleMemOpsConfig.setEnabled(true);
        GekkoCpu cpuHle = new GekkoCpu(memHle);
        cpuHle.reset(base, false);
        cpuHle.setJitEnabled(true);
        cpuHle.runSlice(1500);

        assertTrue(HleMemOpsConfig.gcMemOps() >= 7, "HLE GC deveria acelerar os 7 laços de memcpy/memmove/memset, obteve " + HleMemOpsConfig.gcMemOps());
        assertTrue(HleMemOpsConfig.gcCacheOps() >= 2, "HLE GC deveria acelerar dcbf e dcbz, obteve " + HleMemOpsConfig.gcCacheOps());
        assertEquals(cpuRef.stateHash(), cpuHle.stateHash(), "Estado completo do Gekko (GPRs/CR/LR/CTR/PC) deve ser idêntico com HLE ON vs OFF");
        assertEquals(cpuRef.executedInstructions(), cpuHle.executedInstructions(), "Contagem de instruções deve ser exata");
        assertEquals(cpuRef.timeBase(), cpuHle.timeBase(), "Timebase deve ser idêntico");
        assertEquals(cpuRef.dec(), cpuHle.dec(), "Decrementador deve ser idêntico");

        // Verify all memory regions byte-for-byte (including overlapping repeating pattern!)
        for (int off = 0; off < 0x50000; off += 4) {
            int addr = 0x8002_0000 + off;
            assertEquals(memRef.read32(addr), memHle.read32(addr),
                    String.format("Divergência em MEM1 @ 0x%08X", addr));
        }
        // Explicitly verify repeating forward overlap wrote 0x12345678 across all 16 words
        for (int i = 0; i <= 16; i++) {
            assertEquals(0x1234_5678, memHle.read32(ovlBuf + i * 4));
        }
        // Explicitly verify DCZeroRange zeroed all 256 B at setBuf+0x400 and left byte 256 untouched (0xCC)
        assertEquals(0, memHle.read32(setBuf + 0x400));
        assertEquals(0, memHle.read32(setBuf + 0x4FC));
        assertEquals(0xCC, memHle.read8(setBuf + 0x500));
        cpuHle.closeJit();
    }

    // ---- 2. 3DS ARM11 HLE MemOps differential (ON vs OFF) ----

    @Test
    void arm11HleMemOpsMatchesInterpreterBitForBit() {
        int base = 0x0010_0000;
        int srcBuf = 0x0800_0000;
        int dstBuf = 0x0801_0000;
        int ovlBuf = 0x0802_0000;

        int[] code = {
                // 1) Word memcpy: 64 words (256 B) srcBuf -> dstBuf (SUBS r2, #4; BNE)
                0xE3A0_0408, // mov r0, #0x08000000 (src)
                0xE3A0_1801, 0xE281_1408, // r1 = 0x08010000 (dst)
                0xE3A0_2C01, // mov r2, #256
                0xE490_3004, // ldr r3, [r0], #4
                0xE481_3004, // str r3, [r1], #4
                0xE252_2004, // subs r2, r2, #4
                0x1AFF_FFFB, // bne -20 -> ldr

                // 2) Byte memcpy: 77 bytes srcBuf+0x200 -> dstBuf+0x200 (SUBS r2, #1; BNE)
                0xE3A0_0408, 0xE280_0C02, // r0 = 0x08000200
                0xE3A0_1801, 0xE281_1408, 0xE281_1C02, // r1 = 0x08010200
                0xE3A0_204D, // mov r2, #77
                0xE4D0_3001, // ldrb r3, [r0], #1
                0xE4C1_3001, // strb r3, [r1], #1
                0xE252_2001, // subs r2, r2, #1
                0x1AFF_FFFB, // bne

                // 3) LDMIA/STMIA 4-reg burst copy (16 B/iter, 16 iters = 256 B) with SUBS #16 + BGE
                0xE3A0_0408, 0xE280_0C04, // r0 = 0x08000400
                0xE3A0_1801, 0xE281_1408, 0xE281_1C04, // r1 = 0x08010400
                0xE3A0_20F0, // mov r2, #240 -> BGE runs (240/16)+1 = 16 iterations = 256 B!
                0xE8B0_00F0, // ldmia r0!, {r4-r7}
                0xE8A1_00F0, // stmia r1!, {r4-r7}
                0xE252_2010, // subs r2, r2, #16
                0xAAFF_FFFB, // bge -20 -> ldmia

                // 4) Word memset (0xCAFEBABE): 32 words at dstBuf+0x600
                0xE3A0_1801, 0xE281_1408, 0xE281_1C06, // r1 = 0x08010600
                0xE30B_3ABE, 0xE34C_3AFE, // r3 = 0xCAFEBABE
                0xE3A0_2080, // mov r2, #128
                0xE481_3004, // str r3, [r1], #4
                0xE252_2004, // subs r2, r2, #4
                0x1AFF_FFFC, // bne -16

                // 5) Byte memset (0x7E): 65 bytes at dstBuf+0x800
                0xE3A0_1801, 0xE281_1408, 0xE281_1C08, // r1 = 0x08010800
                0xE3A0_307E, // mov r3, #0x7E
                0xE3A0_2041, // mov r2, #65
                0xE4C1_3001, // strb r3, [r1], #1
                0xE252_2001, // subs r2, r2, #1
                0x1AFF_FFFC, // bne

                // 6) STMIA 4-reg burst memset (0x11223344): 8 iters = 128 B at dstBuf+0xA00
                0xE3A0_1801, 0xE281_1408, 0xE281_1C0A, // r1 = 0x08010A00
                0xE303_4344, 0xE341_4122, // r4 = 0x11223344
                0xE1A0_5004, 0xE1A0_6004, 0xE1A0_7004, // r5=r6=r7=r4
                0xE3A0_2080, // mov r2, #128
                0xE8A1_00F0, // stmia r1!, {r4-r7}
                0xE252_2010, // subs r2, r2, #16
                0x1AFF_FFFC, // bne

                // 7) Unsafe forward repeating overlap (dst = src + 4) MUST fall back cleanly!
                0xE3A0_0802, 0xE280_0408, // r0 = 0x08020000
                0xE280_1004,              // r1 = 0x08020004
                0xE3A0_2020,              // r2 = 32 (8 words)
                0xE490_3004,              // ldr r3, [r0], #4
                0xE481_3004,              // str r3, [r1], #4
                0xE252_2004,              // subs r2, r2, #4
                0x1AFF_FFFB,              // bne

                0xEAFF_FFFE               // b .
        };

        N3dsMemory memRef = new N3dsMemory();
        N3dsMemory memHle = new N3dsMemory();
        for (N3dsMemory m : new N3dsMemory[]{memRef, memHle}) {
            m.mapRange(base, 0x1000);
            m.mapRange(srcBuf, 0x2000);
            m.mapRange(dstBuf, 0x2000);
            m.mapRange(ovlBuf, 0x1000);
            for (int i = 0; i < code.length; i++) m.write32(base + i * 4, code[i]);
            for (int i = 0; i < 0x1000; i++) m.write8(srcBuf + i, (i * 53 + 7) & 0xFF);
            m.write32(ovlBuf, 0x89AB_CDEF);
        }

        Arm11Cpu cpuRef = new Arm11Cpu(0, memRef, null);
        cpuRef.reset(base, N3dsMemory.STACK_TOP - 0x100, N3dsMemory.TLS_BASE, false);
        cpuRef.setBlockCacheEnabled(false);
        HleMemOpsConfig.setEnabled(false);
        cpuRef.runSlice(1500);

        HleMemOpsConfig.resetStats();
        HleMemOpsConfig.setEnabled(true);
        Arm11Cpu cpuHle = new Arm11Cpu(0, memHle, null);
        cpuHle.reset(base, N3dsMemory.STACK_TOP - 0x100, N3dsMemory.TLS_BASE, false);
        cpuHle.setJitEnabled(true);
        cpuHle.runSlice(1500);

        assertTrue(HleMemOpsConfig.n3dsMemOps() >= 6, "HLE 3DS deveria acelerar os 6 laços de memcpy/memset, obteve " + HleMemOpsConfig.n3dsMemOps());
        for (int i = 0; i < 16; i++) {
            assertEquals(cpuRef.reg(i), cpuHle.reg(i), "Registrador r" + i + " divergente com HLE ON vs OFF");
        }
        assertEquals(cpuRef.cpsr(), cpuHle.cpsr(), "CPSR divergente com HLE ON vs OFF");
        assertEquals(cpuRef.executedInstructions(), cpuHle.executedInstructions(), "Instruções executadas devem bater exatamente");
        assertEquals(cpuRef.totalCpuCycles(), cpuHle.totalCpuCycles(), "Ciclos de CPU devem bater exatamente");
        for (int off = 0; off < 0x1000; off += 4) {
            assertEquals(memRef.read32(dstBuf + off), memHle.read32(dstBuf + off),
                    String.format("Divergência em dstBuf + 0x%04X", off));
        }
        for (int i = 0; i <= 8; i++) {
            assertEquals(0x89AB_CDEF, memHle.read32(ovlBuf + i * 4));
        }
        cpuHle.closeJit();
    }

    // ---- 3. Reinforced Idle Skipping (GameCube & 3DS) ----

    @Test
    void gekkoReinforcedIdleSkipCoversViDspMemoryAndOsIdleAndRespectsDecEdge() {
        int base = 0x8000_5000;
        // (a) VI retrace / DSP mailbox / memory poll / __OSIdleThread loops
        int[][] idleLoops = {
                // VI retrace poll: lhz r3, 0x002C(r4); cmpli cr0, r3, 525; bne -8
                { 0xA064_002C, 0x2803_020D, 0x4082_FFF8 },
                // DSP mailbox poll: lhz r3, 0x0004(r4); andi. r3, r3, 0x8000; beq -8
                { 0xA064_0004, 0x7063_8000, 0x4182_FFF8 },
                // Memory flag poll with sync barrier: lwz r3, 0(r4); sync; cmpwi r3, 0; beq -12
                { 0x8064_0000, 0x7C00_04AC, 0x2C03_0000, 0x4182_FFF4 },
                // __OSIdleThread unconditional spin: lwz r3, 0(r4); ori 0,0,0; b -8
                { 0x8064_0000, 0x6000_0000, 0x4BFF_FFF8 }
        };
        int[] basePtrs = { 0xCC00_2000, 0xCC00_5000, 0x8001_0000, 0x8001_0000 };

        for (int t = 0; t < idleLoops.length; t++) {
            GameCubeMemory mem = new GameCubeMemory(new GameCubeDsp(), new GameCubeDvd(null, null), new GameCubeMemoryCard());
            for (int i = 0; i < idleLoops[t].length; i++) {
                mem.write32(base + i * 4, idleLoops[t][i]);
            }
            // Install a valid DEC handler at 0x80000900: `addi r10, r10, 1; rfi`
            mem.write32(0x8000_0900, 0x394A_0001);
            mem.write32(0x8000_0904, 0x4C00_0064);

            GekkoCpu cpu = new GekkoCpu(mem);
            cpu.reset(base, false);
            cpu.setGpr(4, basePtrs[t]);
            cpu.setDec(100); // 100 TB ticks = 1200 CPU cycles
            cpu.setMsr(cpu.msr() | 0x8000); // EE = 1
            cpu.runSlice(10_000);

            assertTrue(cpu.jitStats().idleCyclesSaved() > 1000,
                    "Idle skip reforçado GC deveria acelerar laço #" + t + ", pulou=" + cpu.jitStats().idleCyclesSaved());
            assertEquals(1L, cpu.decIrqServiced(),
                    "Idle skip GC deve respeitar borda exata de DEC (0 -> -1) no laço #" + t);
            assertEquals(1, cpu.gpr(10), "Handler DEC deve ter executado exatamente 1 vez no laço #" + t);
            cpu.closeJit();
        }
    }

    @Test
    void arm11ReinforcedIdleSkipCoversPollLoopAndKernelAllBlocked() {
        // Part A: 5-instruction read-only ARM11 poll loop (LDRH + TST + CMP + NOP + BNE)
        int base = 0x0010_0000;
        N3dsMemory mem = new N3dsMemory();
        mem.mapRange(base, 0x1000);
        mem.mapRange(0x0800_0000, 0x1000);
        int[] poll = {
                0xE1D0_10B0, // ldrh r1, [r0]
                0xE311_0001, // tst r1, #1
                0xE351_0000, // cmp r1, #0
                0xE1A0_0000, // mov r0, r0 (nop)
                0x0AFF_FFFA  // beq -24 -> ldrh
        };
        for (int i = 0; i < poll.length; i++) mem.write32(base + i * 4, poll[i]);
        Arm11Cpu cpu = new Arm11Cpu(0, mem, null);
        cpu.reset(base, N3dsMemory.STACK_TOP - 0x100, N3dsMemory.TLS_BASE, false);
        cpu.setReg(0, 0x0800_0000);
        cpu.runSlice(20_000);
        assertTrue(cpu.jitStats().idleCyclesSaved() > 15_000,
                "Idle skip ARM11 deveria pular laço de polling read-only de 5 instruções");
        cpu.closeJit();

        // Part B: N3dsKernelHle.runFrameScheduler fast-forwards immediately when all threads are blocked
        N3dsMemory kMem = new N3dsMemory();
        kMem.mapRange(base, 0x1000);
        // SVC 0x0A SleepThread(10_000_000 ns = 10 ms) then b .
        kMem.write32(base + 0x00, 0xE309_0680); // movw r0, #0x9680
        kMem.write32(base + 0x04, 0xE340_0098); // movt r0, #0x0098 -> r0 = 10,000,000 ns
        kMem.write32(base + 0x08, 0xE3A0_1000); // mov r1, #0
        kMem.write32(base + 0x0C, 0xEF00_000A); // svc 0x0A (SleepThread)
        kMem.write32(base + 0x10, 0xEAFF_FFFE); // b .
        N3dsFileSystem fs = new N3dsFileSystem();
        N3dsKernelHle kernel = new N3dsKernelHle(kMem, fs);
        Arm11Cpu mainCpu = new Arm11Cpu(0, kMem, kernel);
        mainCpu.reset(base, N3dsMemory.STACK_TOP - 0x100, N3dsMemory.TLS_BASE, false);
        kernel.attachMainCore(mainCpu);

        long startTick = kernel.systemTick();
        long targetTick = startTick + 4_468_725L;
        kernel.runFrameScheduler(mainCpu, targetTick, 1.0);
        assertEquals(targetTick, kernel.systemTick(), "Scheduler deve avançar exatamente até targetTick");
        assertTrue(mainCpu.jitStats().idleCyclesSaved() > 2_000_000L,
                "Todas as threads bloqueadas devem avançar direto o SystemTick via idle skip do kernel");
        mainCpu.closeJit();
    }

    // ---- 4. 64-byte false-sharing protection + true SMC eviction ----

    @Test
    void jit64ByteFalseSharingPreservesBlocksWhileTrueSmcEvictsCompiledBlock() {
        // GameCube test
        {
            int base = 0x8000_6000;
            // Loop at 0x80006000..0x80006014 (line 0: 0x00..0x3F):
            // addi r3, r3, 1; addi r4, r4, -1; cmpwi r4, 0; bne -12; b .
            int[] code = {
                    0x3863_0001, // 00: addi r3, r3, 1
                    0x3884_FFFF, // 04: addi r4, r4, -1
                    0x2C04_0000, // 08: cmpwi r4, 0
                    0x4082_FFF4, // 0C: bne 0x00
                    0x4800_0000  // 10: b .
            };
            GameCubeMemory mem = new GameCubeMemory(new GameCubeDsp(), new GameCubeDvd(null, null), new GameCubeMemoryCard());
            for (int i = 0; i < code.length; i++) mem.write32(base + i * 4, code[i]);
            GekkoCpu cpu = new GekkoCpu(mem);
            cpu.reset(base, false);
            cpu.setJitEnabled(true);
            cpu.setJitAsyncEnabled(false);
            cpu.setJitCompileThreshold(8);
            cpu.setGpr(4, 32);
            cpu.runSlice(200);
            assertEquals(1, cpu.jitCompiledBlocks());
            long compilesBefore = cpu.jitStats().asyncCompletedCompiles();
            long invBefore = mem.codePages().invalidationCount();

            // 1) Write data on DIFFERENT 64-byte line of SAME 4 KiB page (offset +0x200)
            mem.write32(base + 0x200, 0x1122_3344);
            assertEquals(invBefore, mem.codePages().invalidationCount(),
                    "Escrita em linha de 64 B diferente na mesma página 4 KiB não deve disparar invalidação");
            cpu.setPc(base);
            cpu.setGpr(4, 16);
            cpu.runSlice(100);
            assertEquals(1, cpu.jitCompiledBlocks());
            assertEquals(compilesBefore, cpu.jitStats().asyncCompletedCompiles(), "Zero recompilações esperadas");

            // 2) Write data on SAME 64-byte line right next to the loop (offset +0x38)
            mem.write32(base + 0x38, 0x5566_7788);
            assertTrue(mem.codePages().invalidationCount() > invBefore);
            cpu.setPc(base);
            cpu.setGpr(4, 16);
            cpu.runSlice(100);
            assertEquals(1, cpu.jitCompiledBlocks(), "Revalidação por palavra deve preservar bloco intacto na mesma linha 64 B");
            assertEquals(compilesBefore, cpu.jitStats().asyncCompletedCompiles(), "Zero recompilações esperadas em falso compartilhamento");

            // 3) True SMC: overwrite instruction 0 inside the compiled block (`addi r3, r3, 10`)!
            cpu.setJitCompileThreshold(1000); // prevent immediate sync recompile of the patched block so eviction is observable
            mem.write32(base, 0x3863_000A);
            cpu.setPc(base);
            cpu.setGpr(3, 0);
            cpu.setGpr(4, 5);
            cpu.runSlice(40);
            assertEquals(0, cpu.jitCompiledBlocks(), "SMC real dentro do bloco compilado deve descartá-lo imediatamente");
            assertEquals(50, cpu.gpr(3), "Instrução sobrescrita por SMC deve executar `addi r3, r3, 10` * 5 = 50");
            cpu.closeJit();
        }

        // 3DS ARM11 test
        {
            int base = 0x0010_2000;
            int[] code = {
                    0xE280_0001, // 00: add r0, r0, #1
                    0xE251_1001, // 04: subs r1, r1, #1
                    0x1AFF_FFFC, // 08: bne 0x00
                    0xEAFF_FFFE  // 0C: b .
            };
            N3dsMemory mem = new N3dsMemory();
            mem.mapRange(base, 0x1000);
            for (int i = 0; i < code.length; i++) mem.write32(base + i * 4, code[i]);
            Arm11Cpu cpu = new Arm11Cpu(0, mem, null);
            cpu.reset(base, N3dsMemory.STACK_TOP - 0x100, N3dsMemory.TLS_BASE, false);
            cpu.setJitEnabled(true);
            cpu.setJitAsyncEnabled(false);
            cpu.setJitCompileThreshold(8);
            cpu.setReg(1, 32);
            cpu.runSlice(200);
            assertEquals(1, cpu.jitCompiledBlocks());
            long compilesBefore = cpu.jitStats().asyncCompletedCompiles();
            long invBefore = mem.codePages().invalidationCount();

            // 1) Different 64 B line, same 4 KiB page
            mem.write32(base + 0x200, 0xABCD_EF01);
            assertEquals(invBefore, mem.codePages().invalidationCount());
            cpu.setPc(base);
            cpu.setReg(1, 16);
            cpu.runSlice(100);
            assertEquals(1, cpu.jitCompiledBlocks());
            assertEquals(compilesBefore, cpu.jitStats().asyncCompletedCompiles());

            // 2) Same 64 B line, adjacent data word
            mem.write32(base + 0x38, 0x1357_9BDF);
            assertTrue(mem.codePages().invalidationCount() > invBefore);
            cpu.setPc(base);
            cpu.setReg(1, 16);
            cpu.runSlice(100);
            assertEquals(1, cpu.jitCompiledBlocks());
            assertEquals(compilesBefore, cpu.jitStats().asyncCompletedCompiles());

            // 3) True SMC inside compiled block (`add r0, r0, #10`)
            cpu.setJitCompileThreshold(1000);
            mem.write32(base, 0xE280_000A);
            cpu.setPc(base);
            cpu.setReg(0, 0);
            cpu.setReg(1, 5);
            cpu.runSlice(30);
            assertEquals(0, cpu.jitCompiledBlocks());
            assertEquals(50, cpu.reg(0));
            cpu.closeJit();
        }
    }

    // ---- 5. DevMode texture-capture deduplication ----

    @Test
    void devModeTextureCaptureDeduplicatesRepeatedDraws() {
        DeveloperDiagnostics.Collector diag = new DeveloperDiagnostics.Collector();
        diag.setEnabled(true);
        diag.beginFrame(1L);
        long key = 0x0012_3456L;
        long hash1 = 0x1111_2222_3333_4444L;
        int decodeCount = 0;
        for (int draw = 0; draw < 1000; draw++) {
            if (diag.needsTextureCapture(key, hash1)) {
                decodeCount++;
                diag.captureTextureOwned(key, hash1, "RGB565", 4, 0x8010_0000, 16, 16, 0, "-", new int[256]);
            }
        }
        assertEquals(1, decodeCount, "Mesma textura desenhada 1000 vezes no Modo Dev só deve ser decodificada 1 vez");
        // Next frame with SAME content hash still skips re-decoding
        diag.beginFrame(2L);
        assertFalse(diag.needsTextureCapture(key, hash1), "Textura com mesmo hash em quadro seguinte não deve ser redecodificada");
        // Next frame with CHANGED content hash triggers a fresh capture
        long hash2 = 0x9999_AAAA_BBBB_CCCCL;
        assertTrue(diag.needsTextureCapture(key, hash2));
        diag.captureTextureOwned(key, hash2, "RGB565", 4, 0x8010_0000, 16, 16, 0, "-", new int[256]);
        assertFalse(diag.needsTextureCapture(key, hash2));
    }

    // ---- 6. 3DS fast Y2R & N3dsMemory bulk copy/fill ----

    @Test
    void n3dsFastY2rAndBulkMemoryAreBitExact() {
        // Test N3dsMemory.copyBytesFast across 4 KiB page boundaries (disjoint, dst < src, dst > src)
        N3dsMemory mem = new N3dsMemory();
        int base = 0x0810_0000;
        mem.mapRange(base, 0x8000);
        byte[] ref = new byte[0x8000];
        for (int i = 0; i < ref.length; i++) {
            ref[i] = (byte) ((i * 73 + 19) & 0xFF);
            mem.write8(base + i, ref[i]);
        }
        // Disjoint cross-page
        mem.copyBytesFast(base + 0x0F80, base + 0x3F20, 0x1234);
        System.arraycopy(ref, 0x0F80, ref, 0x3F20, 0x1234);
        // Forward overlap (dst < src)
        mem.copyBytesFast(base + 0x1100, base + 0x0FE0, 0x0900);
        System.arraycopy(ref, 0x1100, ref, 0x0FE0, 0x0900);
        // Backward overlap (dst > src)
        mem.copyBytesFast(base + 0x3F00, base + 0x4020, 0x0A50);
        System.arraycopy(ref, 0x3F00, ref, 0x4020, 0x0A50);
        for (int i = 0; i < ref.length; i++) {
            assertEquals(ref[i] & 0xFF, mem.read8(base + i), "copyBytesFast divergiu em offset " + i);
        }

        // Test fillMemoryFast across page boundary for 8, 16, 24, 32-bit modes
        mem.fillMemoryFast(base + 0x0FFC, 0xA5, 0x20, 3);
        for (int i = 0; i < 0x20; i++) assertEquals(0xA5, mem.read8(base + 0x0FFC + i));
        mem.fillMemoryFast(base + 0x1FFA, 0x1234, 0x10, 0);
        for (int i = 0; i < 0x10; i += 2) assertEquals(0x1234, mem.read16(base + 0x1FFA + i));
        mem.fillMemoryFast(base + 0x2FFD, 0x00112233, 18, 1);
        for (int i = 0; i < 18; i += 3) {
            assertEquals(0x33, mem.read8(base + 0x2FFD + i));
            assertEquals(0x22, mem.read8(base + 0x2FFD + i + 1));
            assertEquals(0x11, mem.read8(base + 0x2FFD + i + 2));
        }
        mem.fillMemoryFast(base + 0x3FF8, 0xDEAD_BEEF, 0x20, 2);
        for (int i = 0; i < 0x20; i += 4) assertEquals(0xDEAD_BEEF, mem.read32(base + 0x3FF8 + i));

        // Test fast Y2R planar path (YUV420_INDIV_8 & YUV422_INDIV_8, LINEAR & BLOCK_8X8, RGBA8/RGB8/RGB565/RGB5A1)
        int yAddr = 0x1400_0000, uAddr = 0x1401_0000, vAddr = 0x1402_0000, dstAddr = 0x1404_0000;
        mem.mapRange(yAddr, 0x4000);
        mem.mapRange(uAddr, 0x4000);
        mem.mapRange(vAddr, 0x4000);
        mem.mapRange(dstAddr, 0x10000);
        int w = 32, h = 16;
        // Constant Y=180, U=90, V=200 -> BT.601:
        // c=164, d=-38, e=72 -> r=(298*164+409*72+128)>>8 = (48872+29448+128)>>8 = 306 -> 255
        // g=(298*164-100*(-38)-208*72+128)>>8 = (48872+3800-14976+128)>>8 = 37824>>8 = 147
        // b=(298*164+516*(-38)+128)>>8 = (48872-19608+128)>>8 = 29392>>8 = 114
        int expR = 255, expG = 147, expB = 114, expA = 0xC0;
        mem.fillMemoryFast(yAddr, 180, w * h, 3);
        mem.fillMemoryFast(uAddr, 90, w * h, 3);
        mem.fillMemoryFast(vAddr, 200, w * h, 3);

        N3dsKernelHle kernel = new N3dsKernelHle(mem, new N3dsFileSystem());
        Arm11Cpu cpu = new Arm11Cpu(0, mem, kernel);
        cpu.reset(0x0010_0000, N3dsMemory.STACK_TOP - 0x100, N3dsMemory.TLS_BASE, false);
        // Connect srv: and open y2r:u
        int tls = N3dsMemory.TLS_BASE;
        int cmd = tls + 0x80;
        // ConnectToPort("srv:")
        mem.writeBytes(0x0800_0000, "srv:\0".getBytes(), 0, 5);
        cpu.setReg(1, 0x0800_0000);
        kernel.handleSvc(cpu, 0x2D);
        int srvHandle = cpu.reg(1);
        // GetServiceHandle("y2r:u")
        mem.write32(cmd, 0x0005_0100);
        mem.write32(cmd + 4, 0x3A72_3279); // "y2r:"
        mem.write32(cmd + 8, 0x0000_0075); // "u"
        mem.write32(cmd + 12, 5);
        mem.write32(cmd + 16, 0);
        cpu.setReg(0, srvHandle);
        kernel.handleSvc(cpu, 0x32);
        int y2rHandle = mem.read32(cmd + 12);
        assertTrue(y2rHandle != 0);

        for (int inFmt : new int[]{0, 1}) { // YUV422_INDIV_8, YUV420_INDIV_8
            for (int outFmt : new int[]{0, 1, 2, 3}) { // RGBA8, RGB8, RGB5A1, RGB565
                for (int align : new int[]{0, 1}) { // LINEAR, BLOCK_8X8
                    int bpp = outFmt == 0 ? 4 : (outFmt == 1 ? 3 : 2);
                    int dstSize = w * h * bpp;
                    mem.fillMemoryFast(dstAddr, 0, dstSize, 3);
                    // Configure Y2R via IPC (exact 3dbrew Y2RU command IDs)
                    sendY2r1(kernel, cpu, mem, y2rHandle, cmd, 0x0001, inFmt);
                    sendY2r1(kernel, cpu, mem, y2rHandle, cmd, 0x0003, outFmt);
                    sendY2r1(kernel, cpu, mem, y2rHandle, cmd, 0x0005, 0); // rot 0
                    sendY2r1(kernel, cpu, mem, y2rHandle, cmd, 0x0007, align);
                    sendY2r1(kernel, cpu, mem, y2rHandle, cmd, 0x001A, w);
                    sendY2r1(kernel, cpu, mem, y2rHandle, cmd, 0x001C, h);
                    sendY2r1(kernel, cpu, mem, y2rHandle, cmd, 0x0022, expA);
                    sendY2rBuf(kernel, cpu, mem, y2rHandle, cmd, 0x0010, yAddr, w * h, w, 0);
                    sendY2rBuf(kernel, cpu, mem, y2rHandle, cmd, 0x0011, uAddr, w * h / (inFmt == 1 ? 4 : 2), w / 2, 0);
                    sendY2rBuf(kernel, cpu, mem, y2rHandle, cmd, 0x0012, vAddr, w * h / (inFmt == 1 ? 4 : 2), w / 2, 0);
                    sendY2rBuf(kernel, cpu, mem, y2rHandle, cmd, 0x0018, dstAddr, dstSize, w * bpp, 0);
                    // StartConversion
                    mem.write32(cmd, 0x0026_0000);
                    cpu.setReg(0, y2rHandle);
                    kernel.handleSvc(cpu, 0x32);

                    // Verify pixel 0 and last pixel
                    for (int idx : new int[]{0, w * h - 1}) {
                        int off = idx * bpp;
                        if (outFmt == 0) {
                            int exp = (expA) | (expB << 8) | (expG << 16) | (expR << 24);
                            assertEquals(exp, mem.read32(dstAddr + off), "Y2R RGBA8 in=" + inFmt + " align=" + align);
                        } else if (outFmt == 1) {
                            assertEquals(expB, mem.read8(dstAddr + off));
                            assertEquals(expG, mem.read8(dstAddr + off + 1));
                            assertEquals(expR, mem.read8(dstAddr + off + 2));
                        } else if (outFmt == 2) {
                            int exp = ((expR >>> 3) << 11) | ((expG >>> 3) << 6) | ((expB >>> 3) << 1) | 1;
                            assertEquals(exp, mem.read16(dstAddr + off), "Y2R RGB5A1 in=" + inFmt + " align=" + align);
                        } else {
                            int exp = ((expR >>> 3) << 11) | ((expG >>> 2) << 5) | (expB >>> 3);
                            assertEquals(exp, mem.read16(dstAddr + off), "Y2R RGB565 in=" + inFmt + " align=" + align);
                        }
                    }
                }
            }
        }
        cpu.closeJit();
    }

    private static void sendY2r1(N3dsKernelHle kernel, Arm11Cpu cpu, N3dsMemory mem,
                                 int handle, int cmd, int id, int arg) {
        mem.write32(cmd, (id << 16) | 0x40);
        mem.write32(cmd + 4, arg);
        cpu.setReg(0, handle);
        kernel.handleSvc(cpu, 0x32);
    }

    private static void sendY2rBuf(N3dsKernelHle kernel, Arm11Cpu cpu, N3dsMemory mem,
                                   int handle, int cmd, int id, int addr, int size, int unit, int gap) {
        mem.write32(cmd, (id << 16) | 0x102);
        mem.write32(cmd + 4, addr);
        mem.write32(cmd + 8, size);
        mem.write32(cmd + 12, unit);
        mem.write32(cmd + 16, gap);
        cpu.setReg(0, handle);
        kernel.handleSvc(cpu, 0x32);
    }

    // ---- 7. GameCube fast tile-by-tile texture decoders ----

    @Test
    void gameCubeFastTileTextureDecodersHandleAllFormatsAndNonAlignedSizes() {
        byte[] ram = new byte[64 * 1024];
        byte[] tlut = new byte[1024];
        for (int i = 0; i < 4096; i++) ram[i] = (byte) ((i * 29 + 11) & 0xFF);
        for (int i = 0; i < tlut.length; i += 2) {
            // RGB565 palette entries
            tlut[i] = (byte) ((i * 3) & 0xFF);
            tlut[i + 1] = (byte) ((i * 7 + 5) & 0xFF);
        }
        int[] formats = { 0x0, 0x1, 0x2, 0x3, 0x4, 0x5, 0x6, 0x8, 0x9, 0xE };
        int[] argb = new int[13 * 11];
        for (int fmt : formats) {
            Arrays.fill(argb, 0);
            FlipperGpu.decodeTextureBytes(ram, 0, 13, 11, fmt, tlut, 0, 1, argb);
            boolean anyNonZero = false;
            for (int px : argb) {
                if (px != 0) { anyNonZero = true; break; }
            }
            assertTrue(anyNonZero, "Textura decodificada não deve ser toda zero para formato GX 0x" + Integer.toHexString(fmt));
        }

        // Exact RGBA8 spot check: 1 tile (4x4), pixel (0,0) has AR=(0xFF, 0xAB) at bytes 0..1, GB=(0xCD, 0xEF) at bytes 32..33
        Arrays.fill(ram, 0, 64, (byte) 0);
        ram[0] = (byte) 0xFF; // A
        ram[1] = (byte) 0xAB; // R
        ram[32] = (byte) 0xCD; // G
        ram[33] = (byte) 0xEF; // B
        int[] rgba8 = new int[16];
        FlipperGpu.decodeTextureBytes(ram, 0, 4, 4, 0x6, tlut, 0, 0, rgba8);
        assertEquals(0xFFAB_CDEF, rgba8[0]);

        // Exact RGB565 spot check: pure red (0xF800) at pixel (0,0)
        Arrays.fill(ram, 0, 32, (byte) 0);
        ram[0] = (byte) 0xF8;
        ram[1] = 0x00;
        int[] rgb565 = new int[16];
        FlipperGpu.decodeTextureBytes(ram, 0, 4, 4, 0x4, tlut, 0, 0, rgb565);
        assertEquals(0xFFFF_0000, rgb565[0]);
    }
}
