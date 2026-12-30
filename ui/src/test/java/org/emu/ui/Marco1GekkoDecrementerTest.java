// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.RomImage;
import org.emu.core.RomLoader;
import org.emu.gamecube.GameCubeConsole;
import org.emu.gamecube.GameCubeMemory;
import org.emu.gamecube.GekkoCpu;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for MARCO 1 (Stabilization) — Edge-triggered PowerPC 750CL / Gekko Decrementer
 * exception (0x80000900) across Interpreter, Tier 1/Tier 2 GekkoJit, and idle skipping.
 */
class Marco1GekkoDecrementerTest {
    @TempDir Path temp;

    private static final int PPC_NOP = 0x6000_0000;
    private static final int PPC_RFI = 0x4C00_0064;
    private static final int MSR_EE  = 1 << 15;

    private static int addi(int rD, int rA, int simm) {
        return (14 << 26) | ((rD & 31) << 21) | ((rA & 31) << 16) | (simm & 0xFFFF);
    }

    private static int lis(int rD, int imm16) {
        return (15 << 26) | ((rD & 31) << 21) | (imm16 & 0xFFFF);
    }

    private static int ori(int rA, int rS, int uimm16) {
        return (24 << 26) | ((rS & 31) << 21) | ((rA & 31) << 16) | (uimm16 & 0xFFFF);
    }

    private static int stw(int rS, int rA, int simm) {
        return (36 << 26) | ((rS & 31) << 21) | ((rA & 31) << 16) | (simm & 0xFFFF);
    }

    private static int branchRel(int byteOffset) {
        return (18 << 26) | (byteOffset & 0x03FF_FFFC);
    }

    /** mtspr SPR, rS (PowerPC split-field SPR encoding). */
    private static int mtspr(int spr, int rS) {
        int raw = ((spr & 0x1F) << 5) | ((spr >>> 5) & 0x1F);
        return (31 << 26) | ((rS & 31) << 21) | ((raw & 0x3FF) << 11) | (467 << 1);
    }

    /** mtmsr rS (op=31, xo=146). */
    private static int mtmsr(int rS) {
        return (31 << 26) | ((rS & 31) << 21) | (146 << 1);
    }

    private RomImage buildDol(String name, int... words) throws Exception {
        byte[] dol = new byte[0x200];
        ByteBuffer bb = ByteBuffer.wrap(dol).order(ByteOrder.BIG_ENDIAN);
        bb.putInt(0x00, 0x100);
        bb.putInt(0x48, 0x8000_3100);
        bb.putInt(0x90, 0x100);
        bb.putInt(0xE0, 0x8000_3100);
        for (int i = 0; i < words.length; i++) {
            bb.putInt(0x100 + i * 4, words[i]);
        }
        Path p = temp.resolve(name);
        Files.write(p, dol);
        return RomLoader.load(p);
    }

    @Test
    void decCrossingZeroFiresExactlyOnceAndMainCodeKeepsRunningWhileDecStaysNegative() throws Exception {
        // Main loop: increment r10 forever (addi r10, r10, 1; b -4)
        RomImage dol = buildDol("dec_edge.dol",
                addi(10, 10, 1),
                branchRel(-4));

        for (boolean useJit : new boolean[]{false, true}) {
            try (GameCubeConsole gc = new GameCubeConsole(dol, temp)) {
                GekkoCpu cpu = gc.cpu();
                GameCubeMemory mem = gc.memory();
                cpu.setBlockCacheEnabled(useJit);
                cpu.setJitEnabled(useJit);

                // DEC handler at 0x80000900: addi r20, r20, 1; rfi (deliberately does NOT reload DEC!)
                mem.write32(0x8000_0900, addi(20, 20, 1));
                mem.write32(0x8000_0904, PPC_RFI);

                cpu.setMsr(cpu.msr() | MSR_EE);
                cpu.setDec(12); // Crosses 0 -> -1 after 13 ticks

                cpu.runSlice(1000);

                assertEquals(1, cpu.gpr(20), "DEC handler must run exactly once (useJit=" + useJit + ")");
                assertEquals(1L, cpu.decIrqGenerated(), "Exactly 1 DEC edge generated (useJit=" + useJit + ")");
                assertEquals(1L, cpu.decIrqServiced(), "Exactly 1 DEC exception serviced (useJit=" + useJit + ")");
                assertFalse(cpu.isDecPending(), "DEC pending flag must be cleared after taking exception");
                assertTrue(cpu.dec() < 0, "DEC must remain negative and continue counting down");
                assertTrue(cpu.gpr(10) > 400,
                        "Main loop must continue executing normally instead of re-entering 0x80000900 (r10="
                                + cpu.gpr(10) + ", useJit=" + useJit + ")");
            }
        }
    }

    @Test
    void decRemainsPendingWhileEeDisabledAndFiresImmediatelyWhenEeEnabled() throws Exception {
        // Main code:
        //   0x80003100: addi r10, r10, 1
        //   0x80003104: addi r10, r10, 1
        //   0x80003108: addi r10, r10, 1
        //   0x8000310C: mtmsr r11          (enables MSR_EE)
        //   0x80003110: addi r10, r10, 1
        //   0x80003114: b -4
        RomImage dol = buildDol("dec_deferred_ee.dol",
                addi(10, 10, 1),
                addi(10, 10, 1),
                addi(10, 10, 1),
                mtmsr(11),
                addi(10, 10, 1),
                branchRel(-4));

        for (boolean useJit : new boolean[]{false, true}) {
            try (GameCubeConsole gc = new GameCubeConsole(dol, temp)) {
                GekkoCpu cpu = gc.cpu();
                GameCubeMemory mem = gc.memory();
                cpu.setBlockCacheEnabled(useJit);
                cpu.setJitEnabled(useJit);

                mem.write32(0x8000_0900, addi(20, 20, 1));
                mem.write32(0x8000_0904, PPC_RFI);

                // Start with EE = 0 and DEC = 0 so DEC crosses 0 -> -1 after 12 cycles (1 TB tick = 12 CPU cycles)
                cpu.setMsr(cpu.msr() & ~MSR_EE);
                cpu.setGpr(11, cpu.msr() | MSR_EE);
                cpu.setDec(0);

                // Run 12 NOPs before mtmsr? Instead step 12 instructions with EE=0 at PC=0x80003100..
                // Write a 12-instruction prologue before mtmsr at 0x80003130:
                for (int i = 0; i < 12; i++) mem.write32(0x8000_3100 + i * 4, addi(10, 10, 1));
                mem.write32(0x8000_3130, mtmsr(11));
                mem.write32(0x8000_3134, addi(10, 10, 1));
                mem.write32(0x8000_3138, branchRel(-4));

                // Step first 12 instructions (EE=0): 12 CPU cycles = 1 TB tick -> DEC crosses 0 -> -1 and latches pending
                cpu.runSlice(12);
                assertTrue(cpu.isDecPending(), "DEC must be latched pending while EE=0 (useJit=" + useJit + ")");
                assertEquals(1L, cpu.decIrqGenerated());
                assertEquals(0L, cpu.decIrqServiced(), "Must NOT take DEC while EE=0");
                assertEquals(0, cpu.gpr(20));

                // Now run mtmsr + loop: DEC must fire ONCE right after EE becomes 1
                cpu.runSlice(200);
                assertEquals(1, cpu.gpr(20), "Deferred DEC must fire once when EE=1 (useJit=" + useJit + ")");
                assertEquals(1L, cpu.decIrqServiced());
                assertFalse(cpu.isDecPending());
                assertTrue(cpu.gpr(10) > 80, "Main loop must advance after deferred DEC returns");
            }
        }
    }

    @Test
    void mtsprDecWithPositiveAndNegativeValuesMatchesPowerPcManual() throws Exception {
        // Code:
        //   0x80003100: mtspr DEC, r3   (write positive +20)
        //   0x80003104: nop
        //   0x80003108: mtspr DEC, r4   (write negative -5 -> latches pending!)
        //   0x8000310C: addi r10, r10, 1
        //   0x80003110: b -4
        RomImage dol = buildDol("dec_mtspr.dol",
                mtspr(22, 3),
                PPC_NOP,
                mtspr(22, 4),
                addi(10, 10, 1),
                branchRel(-4));

        for (boolean useJit : new boolean[]{false, true}) {
            try (GameCubeConsole gc = new GameCubeConsole(dol, temp)) {
                GekkoCpu cpu = gc.cpu();
                GameCubeMemory mem = gc.memory();
                cpu.setBlockCacheEnabled(useJit);
                cpu.setJitEnabled(useJit);

                mem.write32(0x8000_0900, addi(20, 20, 1));
                mem.write32(0x8000_0904, PPC_RFI);

                cpu.setMsr(cpu.msr() | MSR_EE);
                cpu.setGpr(3, 20);
                cpu.setGpr(4, -5);

                // Execute mtspr DEC, +20 and 12 nops -> 1 TB tick = DEC becomes 19, no exception!
                mem.write32(0x8000_3100, mtspr(22, 3));
                for (int i = 1; i <= 12; i++) mem.write32(0x8000_3100 + i * 4, PPC_NOP);
                mem.write32(0x8000_3134, mtspr(22, 4));
                mem.write32(0x8000_3138, addi(10, 10, 1));
                mem.write32(0x8000_313C, branchRel(-4));

                cpu.runSlice(13); // mtspr DEC, +20 (1 cycle) + 12 nops (12 cycles -> 1 TB tick)
                assertFalse(cpu.isDecPending(), "Positive mtspr DEC must not latch exception");
                assertEquals(0, cpu.gpr(20));
                assertEquals(19, cpu.dec(), "DEC should be 19 after 12 cycles (1 TB tick) past mtspr +20 (useJit=" + useJit + ")");

                // Execute mtspr DEC, -5 and continue -> negative MSB latches 1 exception only
                cpu.runSlice(100);
                assertEquals(1, cpu.gpr(20), "Negative mtspr DEC must trigger exactly 1 exception (useJit=" + useJit + ")");
                assertEquals(1L, cpu.decIrqGenerated());
                assertEquals(1L, cpu.decIrqServiced());
                assertFalse(cpu.isDecPending());
                assertTrue(cpu.gpr(10) > 30);
            }
        }

        // Also test: writing positive DEC while decPending is already true (EE=0) does NOT clear pending
        RomImage dolPosKeep = buildDol("dec_mtspr_pos_keep.dol",
                mtspr(22, 3),   // write +50 while decPending already true and EE=0
                mtmsr(11),      // enable EE
                addi(10, 10, 1),
                branchRel(-4));
        try (GameCubeConsole gc = new GameCubeConsole(dolPosKeep, temp)) {
            GekkoCpu cpu = gc.cpu();
            GameCubeMemory mem = gc.memory();
            mem.write32(0x8000_0900, addi(20, 20, 1));
            mem.write32(0x8000_0904, PPC_RFI);

            cpu.setMsr(cpu.msr() & ~MSR_EE);
            cpu.setGpr(11, cpu.msr() | MSR_EE);
            cpu.setGpr(3, 50);
            cpu.setDec(0);
            // Advance 11 cycles first so the mtspr step completes the 12th cycle (1 TB tick: 0 -> -1)
            mem.write32(0x8000_3100, mtspr(22, 3));
            for (int i = 0; i < 11; i++) {
                cpu.setPc(0x8000_3104); // harmless nop/mtmsr slot not reached yet; use scratch nop
                mem.write32(0x8000_3200, PPC_NOP);
                cpu.setPc(0x8000_3200);
                cpu.step();
            }
            cpu.setPc(0x8000_3100);
            cpu.step(); // 12th cycle -> DEC crosses 0 -> -1 (latches decPending), executes mtspr DEC, +50
            assertTrue(cpu.isDecPending(), "Positive mtspr DEC must preserve already-pending latch");
            assertEquals(50, cpu.dec());

            cpu.runSlice(10); // executes mtmsr (EE=1) -> takes pending DEC once, before +50 reaches 0!
            assertEquals(1, cpu.gpr(20));
            assertFalse(cpu.isDecPending());
        }
    }

    @Test
    void externalInterruptHasHigherPriorityThanDecrementerException() throws Exception {
        // Main code:
        //   0x80003100: mtmsr r11      (enable EE while BOTH External IRQ and DEC are pending!)
        //   0x80003104: addi r10, r10, 1
        //   0x80003108: b -4
        RomImage dol = buildDol("dec_priority.dol",
                mtmsr(11),
                addi(10, 10, 1),
                branchRel(-4));

        for (boolean useJit : new boolean[]{false, true}) {
            try (GameCubeConsole gc = new GameCubeConsole(dol, temp)) {
                GekkoCpu cpu = gc.cpu();
                GameCubeMemory mem = gc.memory();
                cpu.setBlockCacheEnabled(useJit);
                cpu.setJitEnabled(useJit);

                // Log buffer at 0x80010000 pointed to by r25; r26=1 (EXT), r27=2 (DEC)
                cpu.setGpr(25, 0x8001_0000);
                cpu.setGpr(26, 1);
                cpu.setGpr(27, 2);

                // External IRQ handler at 0x80000500:
                //   stw r26, 0(r25); addi r25, r25, 4
                //   clear VI_DI0 (0xCC002030 = 0) so external IRQ drops before rfi
                //   rfi
                mem.write32(0x8000_0500, stw(26, 25, 0));
                mem.write32(0x8000_0504, addi(25, 25, 4));
                mem.write32(0x8000_0508, lis(28, 0xCC00));
                mem.write32(0x8000_050C, ori(28, 28, 0x2030));
                mem.write32(0x8000_0510, addi(29, 0, 0));
                mem.write32(0x8000_0514, stw(29, 28, 0)); // clears VI_DI0 & PI_IRQ_VI
                mem.write32(0x8000_0518, PPC_RFI);

                // Decrementer handler at 0x80000900:
                //   stw r27, 0(r25); addi r25, r25, 4; rfi
                mem.write32(0x8000_0900, stw(27, 25, 0));
                mem.write32(0x8000_0904, addi(25, 25, 4));
                mem.write32(0x8000_0908, PPC_RFI);

                // Arm BOTH: VI external interrupt AND DEC pending, with EE = 0 initially
                cpu.setMsr(cpu.msr() & ~MSR_EE);
                cpu.setGpr(11, cpu.msr() | MSR_EE);
                mem.write32(0xCC00_3004, GameCubeMemory.PI_IRQ_VI); // PI_INTMR
                mem.write16(0xCC00_2030, 0x9001);                   // VI_DI0: INT=1, ENB=1
                assertTrue(mem.hasPendingExternalInterrupt());
                // Arm DEC pending cleanly via 12 cycles with EE=0, then run mtmsr at 0x80003100
                mem.write32(0x8000_3200, PPC_NOP);
                cpu.setDec(0);
                for (int i = 0; i < 12; i++) {
                    cpu.setPc(0x8000_3200);
                    cpu.step();
                }
                assertTrue(cpu.isDecPending());
                cpu.setPc(0x8000_3100);

                cpu.runSlice(80);

                int first = mem.read32(0x8001_0000);
                int second = mem.read32(0x8001_0004);
                int third = mem.read32(0x8001_0008);
                assertEquals(1, first, "External Interrupt (0x500) must have higher priority than DEC (0x900) (useJit=" + useJit + ")");
                assertEquals(2, second, "Decrementer (0x900) must fire next once External IRQ completes (useJit=" + useJit + ")");
                assertEquals(0, third, "Neither exception should re-fire after being serviced");
                assertEquals(1L, cpu.decIrqGenerated());
                assertEquals(1L, cpu.decIrqServiced());
                assertFalse(cpu.isDecPending());
            }
        }
    }

    @Test
    void idleSkipStopsAtDecEdgeWithoutMissingOrDuplicatingException() throws Exception {
        // Pure polling idle loop at 0x80003100:
        //   lwz r3, 0(r4)    (0x80640000) -> reads 0 from MEM1 0x80010000
        //   cmpi cr0, r3, 0  (0x2C030000)
        //   beq -8           (0x4182FFF8) -> branches back to 0x80003100
        RomImage dol = buildDol("dec_idle_skip.dol",
                0x8064_0000,
                0x2C03_0000,
                0x4182_FFF8);

        try (GameCubeConsole gc = new GameCubeConsole(dol, temp)) {
            GekkoCpu cpu = gc.cpu();
            GameCubeMemory mem = gc.memory();
            cpu.setBlockCacheEnabled(true);
            cpu.setJitEnabled(true);

            // DEC handler increments r20 and returns (leaving DEC negative)
            mem.write32(0x8000_0900, addi(20, 20, 1));
            mem.write32(0x8000_0904, PPC_RFI);

            cpu.setGpr(4, 0x8001_0000);
            mem.write32(0x8001_0000, 0);
            cpu.setMsr(cpu.msr() | MSR_EE);
            cpu.setDec(500); // 500 TB ticks = 6,012 CPU cycles -> fires once, then idle-skips safely while DEC < 0!

            cpu.runSlice(50_000);

            assertEquals(1, cpu.gpr(20), "Idle skip must trigger DEC exception once and never duplicate it");
            assertEquals(1L, cpu.decIrqGenerated());
            assertEquals(1L, cpu.decIrqServiced());
            assertFalse(cpu.isDecPending());
            assertTrue(cpu.dec() < -1000, "DEC must continue counting down past -1 during idle skip");
        }
    }
}
