// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.CodePageInvalidator;
import org.emu.core.ConsoleType;
import org.emu.core.JvmBytecodeEmitter;
import org.emu.core.RomImage;
import org.emu.gamecube.GameCubeDsp;
import org.emu.gamecube.GameCubeDvd;
import org.emu.gamecube.GameCubeMemory;
import org.emu.gamecube.GameCubeMemoryCard;
import org.emu.gamecube.GekkoCpu;
import org.emu.n3ds.Arm11Cpu;
import org.emu.n3ds.N3dsMemory;
import org.emu.n64.N64Console;
import org.emu.nds.NdsConsole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Marco 3 differential tests: verifies bit-for-bit equivalence between the pure interpreter
 * and the cached basic-block + JVM bytecode dynamic recompiler (JIT) across PowerPC Gekko,
 * ARM11, MIPS R4300i, and DS ARM9/ARM7 — including self-modifying code (SMC) invalidation —
 * plus regression test for Nintendo DS DMA rising-edge semantics (NitroSDK MI_StopDma).
 */
class Marco3CpuJitTest {

    @Test
    void codePageInvalidatorTracksPageVersionsAndRanges() {
        CodePageInvalidator inv = new CodePageInvalidator(64 * 1024);
        int g0 = inv.globalVersion();
        int v2 = inv.markCodePage(2);
        assertTrue(inv.isValid(2, 2, v2, v2, g0));

        // Write to an unrelated page must not invalidate page 2
        inv.onWrite(0x0000);
        assertTrue(inv.isValid(2, 2, v2, v2, g0));

        // Write inside page 2 invalidates it immediately
        inv.onWrite(0x2040);
        assertFalse(inv.isValid(2, 2, v2, v2, g0));

        // Range write invalidates spanning pages
        int v4 = inv.markCodePage(4);
        int v5 = inv.markCodePage(5);
        assertTrue(inv.isValid(4, 5, v4, v5, g0));
        inv.onWriteRange(0x4800, 0x1000);
        assertFalse(inv.isValid(4, 5, v4, v5, g0));

        // Global invalidation invalidates all pages
        int v6 = inv.markCodePage(6);
        inv.invalidateAll();
        assertFalse(inv.isValid(6, 6, v6, v6, g0));
    }

    @Test
    void gekkoJitMatchesInterpreterBitForBitAndHandlesSmc() {
        assertTrue(JvmBytecodeEmitter.isJitSupported(), "Desktop JDK 17+ deve suportar JIT via defineHiddenClass");

        // Program in MEM1 at 0x80003000:
        //   r3 = 0 (acc), r4 = 80 (counter), r5 = 0x80010000 (data ptr), r6 = 0 (smc acc)
        // loop (0x80003014):
        //   addi r3, r3, 7
        //   add  r3, r3, r4
        //   stw  r3, 0(r5)
        //   lwz  r7, 0(r5)
        //   xor  r3, r3, r7
        //   or   r3, r3, r7
        //   addi r4, r4, -1
        //   cmpi cr0, r4, 0
        //   bne  loop
        //   // Now perform self-modifying code on target instruction at 0x80003050:
        //   // Patch `addi r6, r6, 1` -> `addi r6, r6, 100` (0x38C60064) and run it twice via loop!
        int base = 0x8000_3000;
        int[] code = {
                0x3860_0000, // 00: li r3, 0
                0x3880_0140, // 04: li r4, 320 (exceeds COMPILE_THRESHOLD=256)
                0x3CA0_8001, // 08: lis r5, 0x8001
                0x38C0_0000, // 0C: li r6, 0
                0x3900_0002, // 10: li r8, 2 (outer SMC pass counter)
                // loop (0x14):
                0x3863_0007, // 14: addi r3, r3, 7
                0x7C63_2214, // 18: add r3, r3, r4
                0x9065_0000, // 1C: stw r3, 0(r5)
                0x80E5_0000, // 20: lwz r7, 0(r5)
                0x7CE3_1A78, // 24: xor r3, r7, r3  -> 0
                0x7CE3_3B78, // 28: or r3, r7, r7   -> r7
                0x3884_FFFF, // 2C: addi r4, r4, -1
                0x2C04_0000, // 30: cmpwi cr0, r4, 0
                0x4082_FFE0, // 34: bne -32 -> 0x14
                // SMC target block (0x38):
                0x38C6_0001, // 38: addi r6, r6, 1  (will be overwritten to addi r6, r6, 100!)
                0x3D20_8000, // 3C: lis r9, 0x8000
                0x6129_3038, // 40: ori r9, r9, 0x3038
                0x3D40_38C6, // 44: lis r10, 0x38C6
                0x614A_0064, // 48: ori r10, r10, 0x0064 -> `addi r6, r6, 100`
                0x9149_0000, // 4C: stw r10, 0(r9) (SMC write to 0x80003038!)
                0x3908_FFFF, // 50: addi r8, r8, -1
                0x2C08_0000, // 54: cmpwi cr0, r8, 0
                0x4082_FFE0, // 58: bne -32 -> 0x38 (re-executes patched instruction!)
                0x4800_0000  // 5C: b . (halt loop)
        };

        GameCubeMemory memInterp = new GameCubeMemory(new GameCubeDsp(), new GameCubeDvd(null, null), new GameCubeMemoryCard());
        GameCubeMemory memJit = new GameCubeMemory(new GameCubeDsp(), new GameCubeDvd(null, null), new GameCubeMemoryCard());
        for (int i = 0; i < code.length; i++) {
            memInterp.write32(base + i * 4, code[i]);
            memJit.write32(base + i * 4, code[i]);
        }

        GekkoCpu cpuInterp = new GekkoCpu(memInterp);
        cpuInterp.reset(base, false);
        cpuInterp.setBlockCacheEnabled(false);

        GekkoCpu cpuJit = new GekkoCpu(memJit);
        cpuJit.reset(base, false);
        cpuJit.setJitEnabled(true);

        cpuInterp.runSlice(4000);
        cpuJit.runSlice(4000);

        assertTrue(cpuJit.jitStats().asyncCompletedCompiles() > 0, "Gekko JIT deveria ter compilado o loop quente");
        assertEquals(1, cpuJit.jitCompiledBlocks(), "Bloco compilado intacto na mesma página deve ser preservado sem recompilação enquanto o bloco alterado por SMC é invalidado");
        assertTrue(cpuJit.jitExecutions() > 0, "Gekko JIT deveria ter executado blocos compilados");
        assertTrue(memJit.codePages().invalidationCount() > 0, "SMC deveria invalidar página de código no Gekko");
        assertEquals(101, cpuInterp.gpr(6), "SMC deve somar 1 + 100 = 101 no interpretador");
        assertEquals(cpuInterp.stateHash(), cpuJit.stateHash(), "Estado Gekko JIT deve ser idêntico ao interpretador");
        assertEquals(cpuInterp.executedInstructions(), cpuJit.executedInstructions());
        assertEquals(cpuInterp.timeBase(), cpuJit.timeBase());
        assertEquals(memInterp.read32(0x8001_0000), memJit.read32(0x8001_0000));
        cpuJit.closeJit();
    }

    @Test
    void arm11JitMatchesInterpreterBitForBitAndHandlesSmc() {
        assertTrue(JvmBytecodeEmitter.isJitSupported());

        // ARMv6K program at 0x00100000:
        //   r0 = 0, r1 = 80, r2 = 0x08000000 (data), r3 = 0 (smc acc), r5 = 2 (smc passes)
        // loop (0x14):
        //   add r0, r0, #5
        //   add r0, r0, r1
        //   str r0, [r2]
        //   ldr r4, [r2]
        //   eor r0, r0, r4
        //   orr r0, r0, r4
        //   sub r1, r1, #1
        //   cmp r1, #0
        //   bne loop
        // smc (0x38):
        //   add r3, r3, #1         (patched to add r3, r3, #77 = 0xE283304D!)
        //   movw r6, #0x0038; movt r6, #0x0010
        //   movw r7, #0x304D; movt r7, #0xE283
        //   str r7, [r6]           (SMC write!)
        //   sub r5, r5, #1
        //   cmp r5, #0
        //   bne smc
        //   b .
        int base = 0x0010_0000;
        int[] code = {
                0xE3A0_0000, // 00: mov r0, #0
                0xE3A0_1F50, // 04: mov r1, #320 (0x50 ror 30 = 320, exceeds COMPILE_THRESHOLD=256)
                0xE3A0_2408, // 08: mov r2, #0x08000000
                0xE3A0_3000, // 0C: mov r3, #0
                0xE3A0_5002, // 10: mov r5, #2
                // loop (0x14):
                0xE280_0005, // 14: add r0, r0, #5
                0xE080_0001, // 18: add r0, r0, r1
                0xE582_0000, // 1C: str r0, [r2]
                0xE592_4000, // 20: ldr r4, [r2]
                0xE020_0004, // 24: eor r0, r0, r4
                0xE180_0004, // 28: orr r0, r0, r4
                0xE241_1001, // 2C: sub r1, r1, #1
                0xE351_0000, // 30: cmp r1, #0
                0x1AFF_FFF6, // 34: bne -40 -> 0x14
                // smc (0x38):
                0xE283_3001, // 38: add r3, r3, #1
                0xE300_6038, // 3C: movw r6, #0x0038
                0xE340_6010, // 40: movt r6, #0x0010
                0xE303_704D, // 44: movw r7, #0x304D
                0xE34E_7283, // 48: movt r7, #0xE283
                0xE586_7000, // 4C: str r7, [r6]
                0xE245_5001, // 50: sub r5, r5, #1
                0xE355_0000, // 54: cmp r5, #0
                0x1AFF_FFF6, // 58: bne -40 -> 0x38
                0xEAFF_FFFE  // 5C: b .
        };

        N3dsMemory memInterp = new N3dsMemory();
        N3dsMemory memJit = new N3dsMemory();
        memInterp.mapRange(base, 0x1000);
        memJit.mapRange(base, 0x1000);
        memInterp.mapRange(0x0800_0000, 0x1000);
        memJit.mapRange(0x0800_0000, 0x1000);
        for (int i = 0; i < code.length; i++) {
            memInterp.write32(base + i * 4, code[i]);
            memJit.write32(base + i * 4, code[i]);
        }

        Arm11Cpu cpuInterp = new Arm11Cpu(0, memInterp, null);
        cpuInterp.reset(base, N3dsMemory.STACK_TOP - 0x100, N3dsMemory.TLS_BASE, false);
        cpuInterp.setBlockCacheEnabled(false);

        Arm11Cpu cpuJit = new Arm11Cpu(0, memJit, null);
        cpuJit.reset(base, N3dsMemory.STACK_TOP - 0x100, N3dsMemory.TLS_BASE, false);
        cpuJit.setJitEnabled(true);

        cpuInterp.runSlice(4000);
        cpuJit.runSlice(4000);

        assertTrue(cpuJit.jitStats().asyncCompletedCompiles() > 0, "ARM11 JIT deveria ter compilado o loop quente");
        assertEquals(1, cpuJit.jitCompiledBlocks(), "Bloco compilado intacto na mesma página deve ser preservado sem recompilação enquanto o bloco alterado por SMC é invalidado");
        assertTrue(cpuJit.jitExecutions() > 0, "ARM11 JIT deveria ter executado blocos compilados");
        assertTrue(memJit.codePages().invalidationCount() > 0, "SMC deveria invalidar página de código no ARM11");
        assertEquals(78, cpuInterp.reg(3), "SMC deve somar 1 + 77 = 78 no interpretador");
        assertEquals(cpuInterp.stateHash(), cpuJit.stateHash(), "Estado ARM11 JIT deve ser idêntico ao interpretador");
        assertEquals(cpuInterp.executedInstructions(), cpuJit.executedInstructions());
        assertEquals(memInterp.read32(0x0800_0000), memJit.read32(0x0800_0000));
        cpuJit.closeJit();
    }

    @Test
    void mipsR4300iJitMatchesInterpreterBitForBitAndHandlesSmc(@TempDir Path dir) throws Exception {
        assertTrue(JvmBytecodeEmitter.isJitSupported());

        // Minimal N64 ROM with valid CIC-6102 boot header at 0x0040..0x0FFF -> boots directly at 0x80000400
        int entry = 0x8000_0400;
        int[] code = {
                0x2408_0000, // 00: addiu $t0, $0, 0      (acc)
                0x2409_0140, // 04: addiu $t1, $0, 320 (exceeds COMPILE_THRESHOLD=256)
                0x3C0A_8001, // 08: lui   $t2, 0x8001     (data ptr)
                0x240B_0000, // 0C: addiu $t3, $0, 0      (smc acc)
                0x240C_0002, // 10: addiu $t4, $0, 2      (smc passes)
                // loop (0x14):
                0x2508_0003, // 14: addiu $t0, $t0, 3
                0x0109_4021, // 18: addu  $t0, $t0, $t1
                0xAD48_0000, // 1C: sw    $t0, 0($t2)
                0x8D4D_0000, // 20: lw    $t5, 0($t2)
                0x010D_4026, // 24: xor   $t0, $t0, $t5
                0x010D_4025, // 28: or    $t0, $t0, $t5
                0x0008_7043, // 2C: sra   $t6, $t0, 1
                0x1520_FFF8, // 30: bne   $t1, $0, -32 -> 0x14
                0x2529_FFFF, // 34: [delay] addiu $t1, $t1, -1
                // smc (0x38):
                0x256B_0001, // 38: addiu $t3, $t3, 1 (patched to addiu $t3, $t3, 55 = 0x256B0037)
                0x3C0F_8000, // 3C: lui   $t7, 0x8000
                0x35EF_0438, // 40: ori   $t7, $t7, 0x0438
                0x3C18_256B, // 44: lui   $t8, 0x256B
                0x3718_0037, // 48: ori   $t8, $t8, 0x0037
                0xADF8_0000, // 4C: sw    $t8, 0($t7) (SMC write!)
                0x1580_FFF9, // 50: bne   $t4, $0, -28 -> 0x38
                0x258C_FFFF, // 54: [delay] addiu $t4, $t4, -1
                0x1000_FFFF, // 58: beq   $0, $0, -4 (idle loop)
                0x0000_0000  // 5C: nop
        };
        RomImage rom = buildMinimalN64Rom(dir, entry, code);

        try (N64Console interp = new N64Console(rom, dir);
             N64Console jit = new N64Console(rom, dir)) {
            interp.setBlockCacheEnabled(false);
            jit.setJitEnabled(true);
            jit.setJitAsyncEnabled(false);

            interp.runFrame();
            jit.runFrame();

            assertTrue(jit.jitCompiledBlocks() > 0, "N64 MIPS JIT deveria ter compilado o loop quente");
            assertTrue(jit.jitExecutions() > 0, "N64 MIPS JIT deveria ter executado blocos compilados");
            // SMC loop runs for t4=2, 1, 0 (3 iterations: +1, +55, +55 = 111)
            assertEquals(111L, interp.register(11), "SMC deve executar código reescrito no interpretador");
            assertEquals(interp.cpuStateHash(), jit.cpuStateHash(), "Estado N64 JIT deve ser idêntico ao interpretador");
            for (int reg = 0; reg < 32; reg++) {
                assertEquals(interp.register(reg), jit.register(reg), "Registrador $" + reg + " divergiu");
            }
            assertEquals(interp.pc(), jit.pc());
        }
    }

    @Test
    void dsArmJitMatchesInterpreterBitForBitAndHandlesSmc(@TempDir Path dir) throws Exception {
        assertTrue(JvmBytecodeEmitter.isJitSupported());

        int arm9Entry = 0x0200_0000;
        int[] arm9Code = {
                0xE3A0_0000, // 00: mov r0, #0
                0xE3A0_1F50, // 04: mov r1, #320 (0x50 ror 30 = 320, exceeds COMPILE_THRESHOLD=256)
                0xE3A0_2621, // 08: mov r2, #0x02100000
                0xE3A0_3000, // 0C: mov r3, #0
                0xE3A0_5002, // 10: mov r5, #2
                // loop (0x14):
                0xE280_0003, // 14: add r0, r0, #3
                0xE080_0001, // 18: add r0, r0, r1
                0xE582_0000, // 1C: str r0, [r2]
                0xE592_4000, // 20: ldr r4, [r2]
                0xE020_0004, // 24: eor r0, r0, r4
                0xE180_0004, // 28: orr r0, r0, r4
                0xE241_1001, // 2C: sub r1, r1, #1
                0xE351_0000, // 30: cmp r1, #0
                0x1AFF_FFF6, // 34: bne -40 -> 0x14
                // smc (0x38):
                0xE283_3001, // 38: add r3, r3, #1 (patched to 0xE2833032 = add r3, r3, #50)
                0xE59F_6014, // 3C: ldr r6, [pc, #20] -> 0x58 (= 0x02000038)
                0xE59F_7014, // 40: ldr r7, [pc, #20] -> 0x5C (= 0xE2833032)
                0xE586_7000, // 44: str r7, [r6] (SMC write!)
                0xE245_5001, // 48: sub r5, r5, #1
                0xE355_0000, // 4C: cmp r5, #0
                0x1AFF_FFF9, // 50: bne -28 -> 0x38
                0xEAFF_FFFE, // 54: b .
                0x0200_0038, // 58: literal addr
                0xE283_3032  // 5C: literal insn (`add r3, r3, #50`)
        };
        int[] arm7Code = {0xEAFF_FFFE}; // b .
        RomImage rom = buildMinimalDsRom(dir, arm9Entry, arm9Code, 0x0380_0000, arm7Code);

        try (NdsConsole interp = new NdsConsole(rom, dir);
             NdsConsole jit = new NdsConsole(rom, dir)) {
            interp.setBlockCacheEnabled(false);
            jit.setJitEnabled(true);
            jit.setJitAsyncEnabled(false);

            interp.runFrame();
            jit.runFrame();

            assertTrue(jit.jitCompiledBlocks() > 0, "DS ARM JIT deveria ter compilado o loop quente");
            assertTrue(jit.jitExecutions() > 0, "DS ARM JIT deveria ter executado blocos compilados");
            assertEquals(interp.cpuStateHash(), jit.cpuStateHash(), "Estado DS JIT deve ser idêntico ao interpretador");
        }
    }

    @Test
    void dsDmaRisingEdgePreventsSpuriousImmediateTransferOnMiStopDma(@TempDir Path dir) throws Exception {
        // Regression test for Metroid Prime Hunters Adventure Mode crash:
        // NitroSDK MI_StopDma stops an active Card DMA (0xAF000001) by clearing bits 13:11 and 9
        // (0xAF00 -> 0x8500) BEFORE clearing bit 15 Enable (0x8500 -> 0x0500).
        // Because Enable stays 1 -> 1 (not 0 -> 1), NO immediate DMA must fire!
        int arm9Entry = 0x0200_0000;
        int sentinelAddr = 0x0210_0000;
        int sentinelVal = 0x1234_5678;
        int[] arm9Code = {
                0xE59F_003C, // 00: ldr r0, [pc, #60] -> 0x44 (sentinelAddr = 0x02100000)
                0xE59F_103C, // 04: ldr r1, [pc, #60] -> 0x48 (sentinelVal  = 0x12345678)
                0xE580_1000, // 08: str r1, [r0]
                0xE59F_2038, // 0C: ldr r2, [pc, #56] -> 0x4C (DMA1 base    = 0x040000BC)
                0xE59F_3038, // 10: ldr r3, [pc, #56] -> 0x50 (CARD data    = 0x04100010)
                0xE582_3000, // 14: str r3, [r2, #0]  (DMA1SAD = 0x04100010)
                0xE582_0004, // 18: str r0, [r2, #4]  (DMA1DAD = 0x02100000)
                0xE59F_4030, // 1C: ldr r4, [pc, #48] -> 0x54 (DMA1CNT = 0xAF000001: Card DMA active)
                0xE582_4008, // 20: str r4, [r2, #8]
                // Exact NitroSDK MI_StopDma sequence:
                0xE1D2_50BA, // 24: ldrh r5, [r2, #10] (DMA1CNT_H = 0xAF00)
                0xE3C5_5C3A, // 28: bic  r5, r5, #0x3A00 (0xAF00 -> 0x8500: Enable still 1, mode 0!)
                0xE1C2_50BA, // 2C: strh r5, [r2, #10] (MUST NOT trigger immediate DMA!)
                0xE3C5_5902, // 30: bic  r5, r5, #0x8000 (0x8500 -> 0x0500: Enable = 0)
                0xE1C2_50BA, // 34: strh r5, [r2, #10]
                // Read back sentinel into r8
                0xE590_8000, // 38: ldr r8, [r0]
                0xEAFF_FFFE, // 3C: b .
                0x0000_0000, // 40: pad
                sentinelAddr,// 44
                sentinelVal, // 48
                0x0400_00BC, // 4C
                0x0410_0010, // 50
                0xAF00_0001  // 54
        };
        int[] arm7Code = {0xEAFF_FFFE};
        RomImage rom = buildMinimalDsRom(dir, arm9Entry, arm9Code, 0x0380_0000, arm7Code);

        try (NdsConsole ds = new NdsConsole(rom, dir)) {
            ds.runFrame();
            var fArm9 = NdsConsole.class.getDeclaredField("arm9");
            fArm9.setAccessible(true);
            Object arm9 = fArm9.get(ds);
            var fR = arm9.getClass().getDeclaredField("r");
            fR.setAccessible(true);
            int[] regs = (int[]) fR.get(arm9);
            assertEquals(sentinelVal, regs[8],
                    "MI_StopDma (0xAF00 -> 0x8500 -> 0x0500) não deve disparar DMA imediato nem sobrescrever memória");
        }
    }

    // ---- Test ROM builders (no copyrighted data) ----

    private static RomImage buildMinimalN64Rom(Path dir, int entry, int[] instructions) throws Exception {
        // Place IPL3 bootstub CRC matching CIC-6102? Even simpler: let N64Memory boot at BOOTSTRAP (0xa4000040)
        // in SP DMEM, which copies itself or jumps to RDRAM? No, let's place the code in RDRAM by crafting a
        // tiny bootstrap at 0x0040 in SP DMEM that writes the test program into RDRAM 0x80000400 and jumps to it!
        byte[] rom = new byte[0x2000];
        ByteBuffer bb = ByteBuffer.wrap(rom).order(ByteOrder.BIG_ENDIAN);
        bb.putInt(0, 0x80371240);
        bb.putInt(8, entry);
        // Bootstrap at 0x40 (runs at 0xA4000040 in SP DMEM): copy `instructions` from CART 0xB0001000 to RDRAM 0x80000400 via loop, then jump!
        int[] boot = {
                0x3C08_B000, // 40: lui  $t0, 0xB000
                0x3508_1000, // 44: ori  $t0, $t0, 0x1000 (src = CART + 0x1000)
                0x3C09_8000, // 48: lui  $t1, 0x8000
                0x3529_0400, // 4C: ori  $t1, $t1, 0x0400 (dst = RDRAM 0x80000400)
                0x240A_0000 | instructions.length, // 50: addiu $t2, $0, len
                // copyLoop (0x54):
                0x8D0B_0000, // 54: lw   $t3, 0($t0)
                0xAD2B_0000, // 58: sw   $t3, 0($t1)
                0x2508_0004, // 5C: addiu $t0, $t0, 4
                0x2529_0004, // 60: addiu $t1, $t1, 4
                0x1540_FFFB, // 64: bne  $t2, $0, -20 -> 0x54
                0x254A_FFFF, // 68: [delay] addiu $t2, $t2, -1
                // Jump to 0x80000400
                0x3C08_8000, // 6C: lui  $t0, 0x8000
                0x3508_0400, // 70: ori  $t0, $t0, 0x0400
                0x0100_0008, // 74: jr   $t0
                0x0000_0000  // 78: nop
        };
        for (int i = 0; i < boot.length; i++) bb.putInt(0x40 + i * 4, boot[i]);
        for (int i = 0; i < instructions.length; i++) bb.putInt(0x1000 + i * 4, instructions[i]);
        Path romFile = dir.resolve("jit_test.z64");
        Files.write(romFile, rom);
        return Benchmark.loadRom(romFile);
    }

    private static RomImage buildMinimalDsRom(Path dir, int arm9Entry, int[] arm9Code, int arm7Entry, int[] arm7Code) throws Exception {
        byte[] rom = new byte[0x4000];
        ByteBuffer bb = ByteBuffer.wrap(rom).order(ByteOrder.LITTLE_ENDIAN);
        // Header title & gamecode
        rom[0x0C] = 'T'; rom[0x0D] = 'J'; rom[0x0E] = 'I'; rom[0x0F] = 'T';
        // ARM9 section at 0x200
        bb.putInt(0x20, 0x200);
        bb.putInt(0x24, arm9Entry);
        bb.putInt(0x28, arm9Entry);
        bb.putInt(0x2C, arm9Code.length * 4);
        // ARM7 section at 0x1000
        bb.putInt(0x30, 0x1000);
        bb.putInt(0x34, arm7Entry);
        bb.putInt(0x38, arm7Entry);
        bb.putInt(0x3C, arm7Code.length * 4);
        // Header CRC16-Modbus at 0x15E
        int crc = 0xFFFF;
        for (int i = 0; i < 0x15E; i++) {
            crc ^= (rom[i] & 0xFF);
            for (int b = 0; b < 8; b++) crc = (crc & 1) != 0 ? ((crc >>> 1) ^ 0xA001) : (crc >>> 1);
        }
        bb.putShort(0x15E, (short) crc);
        for (int i = 0; i < arm9Code.length; i++) bb.putInt(0x200 + i * 4, arm9Code[i]);
        for (int i = 0; i < arm7Code.length; i++) bb.putInt(0x1000 + i * 4, arm7Code[i]);
        Path romFile = dir.resolve("jit_test.nds");
        Files.write(romFile, rom);
        return Benchmark.loadRom(romFile);
    }
}
