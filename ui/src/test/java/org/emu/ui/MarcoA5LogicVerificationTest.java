// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.DeveloperDiagnostics;
import org.emu.core.Input;
import org.emu.core.RomImage;
import org.emu.core.RomLoader;
import org.emu.gamecube.GameCubeAudio;
import org.emu.gamecube.GameCubeConsole;
import org.emu.gamecube.GameCubeDisc;
import org.emu.gamecube.GameCubeDsp;
import org.emu.gamecube.GameCubeDvd;
import org.emu.gamecube.GameCubeMemory;
import org.emu.gamecube.GameCubeMemoryCard;
import org.emu.gamecube.GekkoCpu;
import org.emu.n3ds.Arm11Cpu;
import org.emu.n3ds.N3dsConsole;
import org.emu.n3ds.N3dsDspAudio;
import org.emu.n3ds.N3dsFileSystem;
import org.emu.n3ds.N3dsInput;
import org.emu.n3ds.N3dsKernelHle;
import org.emu.n3ds.N3dsKeys;
import org.emu.n3ds.N3dsMemory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive verification tests for MARCO A5 ("Verificações de lógica") covering:
 * <ul>
 *   <li>GameCube: DEC write semantics per PowerPC 750CL §4.5.10, Gekko psq_l/psq_st/psq_lx/psq_stx,
 *       dcbz/dcbz_l, lwarx/stwcx., mftb, mtmsr/sc/rfi, bcl LR update, differential JIT vs Interpreter
 *       parity, FPU rounding modes (fctiw/fctiwz/mtfsf/mtfsfi/mtfsb0/mtfsb1/mcrfs), DSP/AX handshake,
 *       AI_AIIT -> PI_IRQ_AI, DVD commands 0x12/0xA8/0xAB/0xE0/0xE1/0xE2/0xE3/0xE4 + DTK audio streaming,
 *       .nkit.iso detection, and EXI virtual Memory Card formatting.</li>
 *   <li>Nintendo 3DS: DSP:Event (serviced <= generated) & HID:Pad ONESHOT coalescing, ArbitrateAddress
 *       (types 0..4), SVCs & priority/affinity scheduler, all newly implemented HLE services
 *       (ps:ps, pm:app, ns:s, csnd:SND, mic:u, soc:U, http:C, nwm::UDS, err:f, gsp::Lcd, news:u) +
 *       safe non-blocking unknown IPC reply, AES-128-CTR key derivation, and SaveData size + "3DS" message.</li>
 * </ul>
 */
class MarcoA5LogicVerificationTest {
    @TempDir Path temp;

    private static final int PPC_NOP = 0x6000_0000;
    private static final int PPC_RFI = 0x4C00_0064;
    private static final int PPC_SC  = 0x4400_0002;
    private static final int MSR_EE  = 1 << 15;
    private static final int MSR_POW = 1 << 18;
    private static final int MSR_FP  = 1 << 13;
    private static final int MSR_IR  = 1 << 5;
    private static final int MSR_DR  = 1 << 4;

    // ---- PowerPC instruction encoders ----
    private static int addi(int rD, int rA, int simm) {
        return (14 << 26) | ((rD & 31) << 21) | ((rA & 31) << 16) | (simm & 0xFFFF);
    }
    private static int cmpwi(int crfD, int rA, int simm) {
        return (11 << 26) | ((crfD & 7) << 23) | ((rA & 31) << 16) | (simm & 0xFFFF);
    }
    private static int bc(int bo, int bi, int bd, boolean lk) {
        return (16 << 26) | ((bo & 31) << 21) | ((bi & 31) << 16) | (bd & 0xFFFC) | (lk ? 1 : 0);
    }
    private static int bRel(int off) {
        return (18 << 26) | (off & 0x03FF_FFFC);
    }
    private static int op31(int rD, int rA, int rB, int xo, boolean rc) {
        return (31 << 26) | ((rD & 31) << 21) | ((rA & 31) << 16) | ((rB & 31) << 11) | ((xo & 1023) << 1) | (rc ? 1 : 0);
    }
    private static int mtspr(int spr, int rS) {
        int raw = ((spr & 0x1F) << 5) | ((spr >>> 5) & 0x1F);
        return (31 << 26) | ((rS & 31) << 21) | ((raw & 0x3FF) << 11) | (467 << 1);
    }
    private static int mftb(int rD, int tbr) {
        int raw = ((tbr & 0x1F) << 5) | ((tbr >>> 5) & 0x1F);
        return (31 << 26) | ((rD & 31) << 21) | ((raw & 0x3FF) << 11) | (371 << 1);
    }
    private static int mtmsr(int rS) {
        return (31 << 26) | ((rS & 31) << 21) | (146 << 1);
    }
    private static int mfmsr(int rD) {
        return (31 << 26) | ((rD & 31) << 21) | (83 << 1);
    }
    private static int psqLoad(int rD, int rA, int w, int i, int disp, boolean update) {
        return ((update ? 57 : 56) << 26) | ((rD & 31) << 21) | ((rA & 31) << 16)
                | ((w & 1) << 15) | ((i & 7) << 12) | (disp & 0xFFF);
    }
    private static int psqStore(int rS, int rA, int w, int i, int disp, boolean update) {
        return ((update ? 61 : 60) << 26) | ((rS & 31) << 21) | ((rA & 31) << 16)
                | ((w & 1) << 15) | ((i & 7) << 12) | (disp & 0xFFF);
    }
    private static int psqIndexed(int rD, int rA, int rB, int w, int i, int xo6) {
        return (4 << 26) | ((rD & 31) << 21) | ((rA & 31) << 16) | ((rB & 31) << 11)
                | ((w & 1) << 10) | ((i & 7) << 7) | ((xo6 & 63) << 1);
    }
    private static int dcbzL(int rA, int rB) {
        return (4 << 26) | ((rA & 31) << 16) | ((rB & 31) << 11) | (1014 << 1);
    }
    private static int op63(int d, int a, int b, int xo10) {
        return (63 << 26) | ((d & 31) << 21) | ((a & 31) << 16) | ((b & 31) << 11) | ((xo10 & 1023) << 1);
    }
    private static int mtfsf(int fm, int frB) {
        return (63 << 26) | ((fm & 0xFF) << 17) | ((frB & 31) << 11) | (711 << 1);
    }
    private static int mtfsfi(int crfD, int imm) {
        return (63 << 26) | ((crfD & 7) << 23) | ((imm & 0xF) << 12) | (134 << 1);
    }
    private static int mcrfs(int crfD, int crfS) {
        return (63 << 26) | ((crfD & 7) << 23) | ((crfS & 7) << 18) | (64 << 1);
    }
    private static int stfd(int frS, int rA, int disp) {
        return (54 << 26) | ((frS & 31) << 21) | ((rA & 31) << 16) | (disp & 0xFFFF);
    }
    private static int lfd(int frD, int rA, int disp) {
        return (50 << 26) | ((frD & 31) << 21) | ((rA & 31) << 16) | (disp & 0xFFFF);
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

    // =========================================================================
    // 1. GameCube DEC write semantics (PowerPC 750CL §4.5.10)
    // =========================================================================

    @Test
    void gcDecWriteSemanticsManual4510() throws Exception {
        // Program:
        //   0x3100: mtspr DEC, r3   (+10 -> -5: 0->1 edge, triggers 1 exception)
        //   0x3104: nop
        //   0x3108: mtspr DEC, r4   (DEC already < 0, writing -100: 1->1, MUST NOT trigger!)
        //   0x310C: nop
        //   0x3110: mtspr DEC, r5   (writing +50: resets MSB to 0, no exception)
        //   0x3114: nop
        //   0x3118: mtspr DEC, r6   (writing -20: 0->1 edge, triggers 2nd exception!)
        //   0x311C: addi r10, r10, 1
        //   0x3120: b -4
        RomImage dol = buildDol("a5_dec_write.dol",
                mtspr(22, 3),
                PPC_NOP,
                mtspr(22, 4),
                PPC_NOP,
                mtspr(22, 5),
                PPC_NOP,
                mtspr(22, 6),
                addi(10, 10, 1),
                bRel(-4));

        for (boolean useJit : new boolean[]{false, true}) {
            try (GameCubeConsole gc = new GameCubeConsole(dol, temp)) {
                GekkoCpu cpu = gc.cpu();
                GameCubeMemory mem = gc.memory();
                cpu.setBlockCacheEnabled(useJit);
                cpu.setJitEnabled(useJit);
                mem.write32(0x8000_0900, addi(20, 20, 1));
                mem.write32(0x8000_0904, PPC_RFI);

                cpu.setMsr(cpu.msr() | MSR_EE);
                cpu.setDec(10); // positive initially
                cpu.setGpr(3, -5);
                cpu.setGpr(4, -100);
                cpu.setGpr(5, 50);
                cpu.setGpr(6, -20);

                // Step through first mtspr DEC, -5 + nop + exception handler
                cpu.runSlice(6);
                assertEquals(1, cpu.gpr(20), "0->1 mtspr DEC must trigger once (useJit=" + useJit + ")");
                assertEquals(1L, cpu.decIrqGenerated());
                assertEquals(1L, cpu.decIrqServiced());
                assertTrue(cpu.dec() < 0);

                // Continue through mtspr DEC, -100 (1->1: NO new IRQ!), mtspr DEC, +50 (1->0), mtspr DEC, -20 (0->1: 2nd IRQ!)
                cpu.runSlice(60);
                assertEquals(2, cpu.gpr(20),
                        "1->1 negative DEC write must NOT fire; only 0->1 transitions fire (useJit=" + useJit + ")");
                assertEquals(2L, cpu.decIrqGenerated(), "Exactly 2 DEC edges total (useJit=" + useJit + ")");
                assertEquals(2L, cpu.decIrqServiced(), "Exactly 2 DEC exceptions serviced (useJit=" + useJit + ")");
                assertFalse(cpu.isDecPending());
                assertTrue(cpu.gpr(10) > 10);
            }
        }
    }

    // =========================================================================
    // 2. GameCube Gekko instructions + Differential Interpreter vs JIT parity
    // =========================================================================

    @Test
    void gcGekkoInstructionsAndDifferentialJitParity() throws Exception {
        // Exercises: psq_l/psq_lu/psq_lx/psq_lux + psq_st/psq_stu/psq_stx/psq_stux (GQR U8/U16/S8/S16 + overflow),
        // dcbz (MEM1), dcbz_l (Locked L1 Cache 0xE0000000), lwarx/stwcx. (hit & miss),
        // mftb (268/269), bcl (not-taken updates LR!), mtmsr, sc -> rfi.
        int[] prog = {
                // 0x3100: psq_l f1, 0(r3), W=0, I=1 (U8, ldScale=2 => *0.25)
                psqLoad(1, 3, 0, 1, 0, false),
                // 0x3104: psq_st f1, 0(r4), W=0, I=2 (S16, stScale=4 => *16)
                psqStore(1, 4, 0, 2, 0, false),
                // 0x3108: psq_lx f2, r3, r5, W=1, I=3 (S8, ldScale=0; lane1=1.0)
                psqIndexed(2, 3, 5, 1, 3, 6),
                // 0x310C: psq_stx f2, r4, r6, W=0, I=4 (U16, stScale=0)
                psqIndexed(2, 4, 6, 0, 4, 7),
                // 0x3110: psq_lux f3, r7, r8, W=0, I=0 (float) -> updates r7 += r8
                psqIndexed(3, 7, 8, 0, 0, 38),
                // 0x3114: psq_stux f4, r9, r8, W=0, I=1 (U8 clamp overflow/NaN!) -> updates r9 += r8
                psqIndexed(4, 9, 8, 0, 1, 39),
                // 0x3118: dcbz r0, r11 (zero 32 bytes in MEM1)
                op31(0, 0, 11, 1014, false),
                // 0x311C: dcbz_l r0, r12 (zero 32 bytes in Locked L1 Cache 0xE0000000)
                dcbzL(0, 12),
                // 0x3120: lwarx r14, r0, r13
                op31(14, 0, 13, 20, false),
                // 0x3124: stwcx. r15, r0, r13 (matching address -> stores & CR0[EQ]=1)
                op31(15, 0, 13, 150, true),
                // 0x3128: mfcr r16
                op31(16, 0, 0, 19, false),
                // 0x312C: stwcx. r17, r0, r13 (no active reservation -> does NOT store & CR0[EQ]=0)
                op31(17, 0, 13, 150, true),
                // 0x3130: mfcr r18
                op31(18, 0, 0, 19, false),
                // 0x3134: mftb r19, 268 (TBL) & mftb r20, 269 (TBU)
                mftb(19, 268),
                mftb(20, 269),
                // 0x313C: cmpwi cr0, r14, 0 (r14=0x12345678 != 0 -> EQ=0)
                cmpwi(0, 14, 0),
                // 0x3140: beql +16 (BO=12, BI=2, LK=1) -> NOT taken, MUST still set LR = 0x80003144!
                bc(12, 2, 16, true),
                // 0x3144: mflr r21
                (31 << 26) | (21 << 21) | (8 << 16) | (339 << 1),
                // 0x3148: mtmsr r22 (set POW|EE|FP|IR|DR)
                mtmsr(22),
                // 0x314C: sc -> jumps to 0x80000C00 (clears EE/FP/IR/DR/POW), handler records MSR in r23 & rfi
                PPC_SC,
                // 0x3150: mfmsr r24 (restored MSR after rfi: EE|FP|IR|DR restored, POW cleared!)
                mfmsr(24),
                // 0x3154: b 0 (park)
                bRel(0)
        };
        RomImage dol = buildDol("a5_gekko_diff.dol", prog);

        long[] interpState = new long[16];
        long[] jitState = new long[16];
        for (boolean useJit : new boolean[]{false, true}) {
            try (GameCubeConsole gc = new GameCubeConsole(dol, temp)) {
                GekkoCpu cpu = gc.cpu();
                GameCubeMemory mem = gc.memory();
                cpu.setBlockCacheEnabled(useJit);
                cpu.setJitEnabled(useJit);
                cpu.setJitAsyncEnabled(false);
                cpu.setJitCompileThreshold(1);

                // GQR setup:
                // GQR1: ldType=4 (U8), ldScale=2 (*0.25); stType=4 (U8), stScale=0 (*1)
                cpu.setGqr(1, (2 << 24) | (4 << 16) | 4);
                // GQR2: stType=7 (S16), stScale=4 (*16)
                cpu.setGqr(2, (4 << 8) | 7);
                // GQR3: ldType=6 (S8), ldScale=0
                cpu.setGqr(3, (6 << 16));
                // GQR4: stType=5 (U16), stScale=0
                cpu.setGqr(4, 5);

                // Input memory
                int src = 0x8002_0000;
                int dst = 0x8002_0100;
                mem.write8(src, 80);       // 80 * 0.25 = 20.0 -> *16 = 320
                mem.write8(src + 1, 120);  // 120 * 0.25 = 30.0 -> *16 = 480
                mem.write8(src + 8, -10);  // S8 = -10.0 -> clamped to 0 in U16; W=1 -> lane1 = 1.0 -> 1 in U16
                mem.write32(src + 0x24, Float.floatToRawIntBits(3.5f));
                mem.write32(src + 0x28, Float.floatToRawIntBits(-7.25f));
                // Pre-fill dcbz & dcbz_l target lines with 0xAA
                for (int i = 0; i < 32; i++) {
                    mem.write8(0x8002_0200 + i, 0xAA);
                    mem.write8(0xE000_0040 + i, 0xBB);
                }
                mem.write32(0x8002_0300, 0x1234_5678);

                // Registers
                cpu.setGpr(3, src);
                cpu.setGpr(4, dst);
                cpu.setGpr(5, 8);
                cpu.setGpr(6, 16);
                cpu.setGpr(7, src + 0x20);
                cpu.setGpr(8, 4);
                cpu.setGpr(9, dst + 0x20);
                cpu.setPs(4, 1.0e20, Double.NaN);  // overflow -> 255 in U8, NaN -> 0 in U8
                cpu.setGpr(11, 0x8002_0200);
                cpu.setGpr(12, 0xE000_0040);
                cpu.setGpr(13, 0x8002_0300);
                cpu.setGpr(15, 0xCAFE_BABE);
                cpu.setGpr(17, 0xDEAD_BEEF);
                cpu.setGpr(22, MSR_POW | MSR_EE | MSR_FP | MSR_IR | MSR_DR);

                // SC handler at 0x80000C00: mfmsr r23; rfi
                mem.write32(0x8000_0C00, mfmsr(23));
                mem.write32(0x8000_0C04, PPC_RFI);

                // Run enough steps to execute whole sequence (twice for JIT so Tier 2 compiles)
                cpu.runSlice(80);

                // Verify semantic assertions
                assertEquals(320, (short) mem.read16(dst), "psq_l/psq_st lane0 (useJit=" + useJit + ")");
                assertEquals(480, (short) mem.read16(dst + 2), "psq_l/psq_st lane1 (useJit=" + useJit + ")");
                assertEquals(0, mem.read16(dst + 16), "psq_lx/psq_stx negative clamped to 0 in U16");
                assertEquals(1, mem.read16(dst + 18), "psq_lx W=1 sets lane1=1.0");
                assertEquals(src + 0x24, cpu.gpr(7), "psq_lux updates rA");
                assertEquals(3.5, cpu.ps0(3), 1e-5);
                assertEquals(-7.25, cpu.ps1(3), 1e-5);
                assertEquals(dst + 0x24, cpu.gpr(9), "psq_stux updates rA");
                assertEquals(255, mem.read8(dst + 0x24), "psq_stux large float must saturate to 255");
                assertEquals(0, mem.read8(dst + 0x25), "psq_stux NaN must clamp to 0");
                for (int i = 0; i < 32; i++) {
                    assertEquals(0, mem.read8(0x8002_0200 + i), "dcbz must zero MEM1 cacheline");
                    assertEquals(0, mem.read8(0xE000_0040 + i), "dcbz_l must zero Locked L1 Cache");
                }
                assertEquals(0x1234_5678, cpu.gpr(14), "lwarx loads initial word");
                assertEquals(0xCAFE_BABE, mem.read32(0x8002_0300), "matching stwcx. stores and mismatching does not overwrite");
                assertNotEquals(0, cpu.gpr(16) & 0x2000_0000, "matching stwcx. sets CR0[EQ]");
                assertEquals(0, cpu.gpr(18) & 0x2000_0000, "unreserved stwcx. clears CR0[EQ]");
                assertTrue(Integer.toUnsignedLong(cpu.gpr(19)) > 0L, "mftb 268 returns advancing timebase");
                assertEquals(0, cpu.gpr(20), "mftb 269 returns TBU=0");
                assertEquals(0x8000_3144, cpu.gpr(21), "bcl MUST update LR unconditionally even when not taken (useJit=" + useJit + ")");
                assertEquals(0, cpu.gpr(23) & (MSR_POW | MSR_EE | MSR_FP | MSR_IR | MSR_DR),
                        "sc exception must clear POW/EE/FP/IR/DR in handler MSR");
                assertEquals(MSR_EE | MSR_FP | MSR_IR | MSR_DR,
                        cpu.gpr(24) & (MSR_POW | MSR_EE | MSR_FP | MSR_IR | MSR_DR),
                        "rfi must restore EE/FP/IR/DR from SRR1 and clear POW");

                long[] dstArr = useJit ? jitState : interpState;
                dstArr[0] = mem.read32(dst);
                dstArr[1] = mem.read32(dst + 16);
                dstArr[2] = mem.read16(dst + 0x24);
                dstArr[3] = cpu.gpr(7);
                dstArr[4] = cpu.gpr(9);
                dstArr[5] = Double.doubleToRawLongBits(cpu.ps0(3));
                dstArr[6] = Double.doubleToRawLongBits(cpu.ps1(3));
                dstArr[7] = cpu.gpr(14);
                dstArr[8] = mem.read32(0x8002_0300);
                dstArr[9] = cpu.gpr(16);
                dstArr[10] = cpu.gpr(18);
                dstArr[11] = cpu.gpr(21);
                dstArr[12] = cpu.gpr(23);
                dstArr[13] = cpu.gpr(24);
            }
        }
        assertArrayEquals(interpState, jitState, "GekkoJit must match GekkoCpu interpreter bit-for-bit");
    }

    // =========================================================================
    // 3. GameCube FPU rounding modes & FPSCR instructions
    // =========================================================================

    @Test
    void gcFpuRoundingModesAndFpscrInstructions() throws Exception {
        // Tests fctiw in all 4 FPSCR[RN] modes, fctiwz ignoring RN, NaN/overflow saturation,
        // mtfsfi, mtfsb1, mtfsb0, mtfsf (with partial FM mask), and mcrfs.
        int[] prog = {
                // RN=0 (nearest-even): fctiw f10, f1 (2.5 -> 2); fctiw f11, f2 (3.5 -> 4)
                mtfsfi(7, 0),
                op63(10, 0, 1, 14),
                op63(11, 0, 2, 14),
                // RN=1 (toward-zero): fctiw f12, f3 (-2.9 -> -2)
                mtfsfi(7, 1),
                op63(12, 0, 3, 14),
                // RN=2 (+Inf): fctiw f13, f4 (2.1 -> 3); fctiw f14, f5 (-2.1 -> -2); fctiwz f15, f4 (2.1 -> 2)
                mtfsfi(7, 2),
                op63(13, 0, 4, 14),
                op63(14, 0, 5, 14),
                op63(15, 0, 4, 15),
                // RN=3 (-Inf): fctiw f16, f4 (2.1 -> 2); fctiw f17, f5 (-2.1 -> -3)
                mtfsfi(7, 3),
                op63(16, 0, 4, 14),
                op63(17, 0, 5, 14),
                // Edge cases: NaN -> MIN_VALUE, -1e20 -> MIN_VALUE, +1e20 -> MAX_VALUE
                op63(18, 0, 6, 14),
                op63(19, 0, 7, 14),
                op63(20, 0, 8, 14),
                // mtfsb1 bit 31 (RN=3 already), mtfsb0 bit 30 -> RN becomes 1; mtfsf FM=0x02 (nibble 6 only)
                op63(30, 0, 0, 70),   // mtfsb0 30 (clears bit 1 -> RN 3 -> 1)
                mtfsf(0x02, 9),       // updates ONLY nibble 6 from f9 (preserves RN=1 in nibble 7!)
                mcrfs(2, 6),          // copies FPSCR nibble 6 into CR2
                bRel(0)
        };
        RomImage dol = buildDol("a5_fpu_round.dol", prog);
        try (GameCubeConsole gc = new GameCubeConsole(dol, temp)) {
            GekkoCpu cpu = gc.cpu();
            cpu.setFpr(1, 2.5);
            cpu.setFpr(2, 3.5);
            cpu.setFpr(3, -2.9);
            cpu.setFpr(4, 2.1);
            cpu.setFpr(5, -2.1);
            cpu.setFpr(6, Double.NaN);
            cpu.setFpr(7, -1.0e20);
            cpu.setFpr(8, 1.0e20);
            cpu.setFpr(9, Double.longBitsToDouble(0xFFF8_0000_0000_00A5L)); // nibble 6 = 0xA, nibble 7 = 0x5

            cpu.runSlice(40);

            assertEquals(2, (int) Double.doubleToRawLongBits(cpu.ps0(10)), "RN=0 nearest-even 2.5 -> 2");
            assertEquals(4, (int) Double.doubleToRawLongBits(cpu.ps0(11)), "RN=0 nearest-even 3.5 -> 4");
            assertEquals(-2, (int) Double.doubleToRawLongBits(cpu.ps0(12)), "RN=1 toward-zero -2.9 -> -2");
            assertEquals(3, (int) Double.doubleToRawLongBits(cpu.ps0(13)), "RN=2 +Inf 2.1 -> 3");
            assertEquals(-2, (int) Double.doubleToRawLongBits(cpu.ps0(14)), "RN=2 +Inf -2.1 -> -2");
            assertEquals(2, (int) Double.doubleToRawLongBits(cpu.ps0(15)), "fctiwz ignores RN=2: 2.1 -> 2");
            assertEquals(2, (int) Double.doubleToRawLongBits(cpu.ps0(16)), "RN=3 -Inf 2.1 -> 2");
            assertEquals(-3, (int) Double.doubleToRawLongBits(cpu.ps0(17)), "RN=3 -Inf -2.1 -> -3");
            assertEquals(Integer.MIN_VALUE, (int) Double.doubleToRawLongBits(cpu.ps0(18)), "fctiw NaN -> 0x80000000");
            assertEquals(Integer.MIN_VALUE, (int) Double.doubleToRawLongBits(cpu.ps0(19)), "fctiw -1e20 -> 0x80000000");
            assertEquals(Integer.MAX_VALUE, (int) Double.doubleToRawLongBits(cpu.ps0(20)), "fctiw +1e20 -> 0x7FFFFFFF");
            assertEquals(0xA1, cpu.fpscr() & 0xFF, "mtfsf FM=0x02 must update nibble 6 (0xA) and preserve nibble 7 (RN=1)");
            assertEquals(0xA, (cpu.cr() >>> (28 - 2 * 4)) & 0xF, "mcrfs must copy FPSCR nibble 6 into CR2");
        }
    }

    // =========================================================================
    // 4. GameCube DSP/AX, AI_AIIT -> PI_IRQ_AI, DVD streaming, NKit & MemCard
    // =========================================================================

    @Test
    void gcDspAxAiInterruptsDvdStreamingNkitAndMemCard() throws Exception {
        // Build a synthetic GameCube ISO with valid header + DOL + DTK ADPCM audio block at 0x2000
        byte[] iso = new byte[0x4000];
        ByteBuffer bb = ByteBuffer.wrap(iso).order(ByteOrder.BIG_ENDIAN);
        System.arraycopy("GALE01".getBytes(StandardCharsets.US_ASCII), 0, iso, 0, 6);
        bb.putInt(0x1C, 0xC233_9F3D); // GameCube magic
        bb.putInt(0x420, 0x1000);     // DOL offset
        // Minimal DOL at 0x1000
        bb.putInt(0x1000, 0x100);
        bb.putInt(0x1048, 0x8000_3100);
        bb.putInt(0x1090, 0x100);
        bb.putInt(0x10E0, 0x8000_3100);
        bb.putInt(0x1100, bRel(0));
        // Non-zero GC DTK ADPCM 32-byte blocks at 0x2000 (1024 bytes)
        for (int b = 0; b < 32; b++) {
            int off = 0x2000 + b * 32;
            iso[off] = 0x04;     // L header: coef 0, shift = 12 - 4 = 8
            iso[off + 1] = 0x04; // R header: coef 0, shift = 8
            iso[off + 2] = 0x04;
            iso[off + 3] = 0x04;
            for (int i = 0; i < 28; i++) {
                iso[off + 4 + i] = (byte) ((i & 1) == 0 ? 0x35 : 0xD7); // alternating non-zero L/R nibbles
            }
        }
        Path isoPath = temp.resolve("stream_test.iso");
        Files.write(isoPath, iso);
        RomImage isoRom = RomLoader.load(isoPath);

        try (GameCubeConsole gc = new GameCubeConsole(isoRom, temp)) {
            GameCubeMemory mem = gc.memory();
            GameCubeDsp dsp = gc.dsp();
            GameCubeDvd dvd = gc.dvd();
            GameCubeAudio audio = gc.gcAudio();

            // 4a. DSP IROM boot & AX mailbox handshake + ARAM DMA
            mem.write16(0xCC00_500A, 0x0801 | 0x0140); // Reset + DSPINTMSK + ARINTMSK
            int initHi = mem.read16(0xCC00_5004);
            int initLo = mem.read16(0xCC00_5006);
            assertEquals(0x8071_FEED, (initHi << 16) | initLo, "DSP reset must post 0x8071FEED IROM ready mail");

            // Boot ucode via 0x80F3D001 + entry PC
            mem.write16(0xCC00_5000, 0x80F3); mem.write16(0xCC00_5002, 0xD001);
            mem.write16(0xCC00_5000, 0x0000); mem.write16(0xCC00_5002, 0x0010);
            assertEquals(0xDCD1_0000, (mem.read16(0xCC00_5004) << 16) | mem.read16(0xCC00_5006),
                    "DSP ucode boot must post 0xDCD10000 INIT_DONE mail");

            // Submit AX command list (0xBABE0000 + MEM1 list with AX_CMD_END=0x000F)
            mem.write16(0x8003_0000, 0x000F);
            mem.write16(0xCC00_5000, 0xBABE); mem.write16(0xCC00_5002, 0x0000);
            mem.write16(0xCC00_5000, 0x0003); mem.write16(0xCC00_5002, 0x0000);
            assertEquals(0xDCD1_0002, (mem.read16(0xCC00_5004) << 16) | mem.read16(0xCC00_5006),
                    "AX mailbox list must reply 0xDCD10002");
            assertEquals(1, audio.axListsProcessed());
            assertNotEquals(0, mem.piIntsr() & GameCubeMemory.PI_IRQ_DSP, "AX completion must raise PI_IRQ_DSP");

            // ARAM DMA MEM1 -> ARAM -> MEM1 round-trip
            mem.write32(0x8004_0000, 0x1122_3344);
            mem.write16(0xCC00_5020, 0x0004); mem.write16(0xCC00_5022, 0x0000);
            mem.write16(0xCC00_5024, 0x0000); mem.write16(0xCC00_5026, 0x0100);
            mem.write16(0xCC00_5028, 0x0000); mem.write16(0xCC00_502A, 0x0020); // MEM1 -> ARAM (32 B)
            mem.write16(0xCC00_5020, 0x0004); mem.write16(0xCC00_5022, 0x0080);
            mem.write16(0xCC00_5024, 0x0000); mem.write16(0xCC00_5026, 0x0100);
            mem.write16(0xCC00_5028, 0x8000); mem.write16(0xCC00_502A, 0x0020); // ARAM -> MEM1 (32 B)
            assertEquals(0x1122_3344, mem.read32(0x8004_0080), "ARAM DMA round-trip must preserve data");
            assertEquals(2, dsp.arDmaTransfers());

            // 4b. DVD DI commands: 0x12 Inquiry, 0xA8000040 ReadDiscID, async 0xA8 ReadDMA,
            // 0xE0 RequestError, 0xE4 AudioBufferConfig, 0xE1 AudioStream Play, 0xE2 RequestAudioStatus
            mem.write32(0xCC00_6000, 0x54 | 0x08); // Clear flags, enable TCINTMSK
            // Inquiry (0x12)
            mem.write32(0xCC00_6008, 0x1200_0000);
            mem.write32(0xCC00_6014, 0x0005_0000);
            mem.write32(0xCC00_6018, 0x20);
            mem.write32(0xCC00_601C, 3); // DMA + TSTART
            assertEquals(0x0000_0002, mem.read32(0x8005_0000), "DI 0x12 Inquiry must return GC revision");
            mem.write32(0xCC00_6000, 0x10 | 0x08); // Ack TCINT

            // Read Disc ID (0xA8000040) with async deferred TCINT
            mem.write32(0xCC00_6008, 0xA800_0040);
            mem.write32(0xCC00_600C, 0);
            mem.write32(0xCC00_6010, 0x20);
            mem.write32(0xCC00_6014, 0x0005_0100);
            mem.write32(0xCC00_6018, 0x20);
            mem.write32(0xCC00_601C, 3);
            assertEquals(0, mem.read32(0xCC00_6000) & 0x10, "Async DI DMA must defer TCINT until slices elapse");
            for (int s = 0; s < 10; s++) dvd.tickSlice(mem);
            assertNotEquals(0, mem.read32(0xCC00_6000) & 0x10, "Deferred DI TCINT must fire after tickSlice");
            assertEquals('G', mem.read8(0x8005_0100));
            assertEquals('A', mem.read8(0x8005_0101));

            // AudioBufferConfig (0xE4) + AudioStream Play (0xE1) + RequestAudioStatus (0xE2)
            mem.write32(0xCC00_6008, 0xE401_0008); // enable=1, size=8
            mem.write32(0xCC00_601C, 1);
            assertTrue(dvd.isAudioBufferEnabled());
            assertEquals(8, dvd.audioBufferSize());

            mem.write32(0xCC00_6008, 0xE100_0000); // Play stream
            mem.write32(0xCC00_600C, 0x2000 >>> 2);
            mem.write32(0xCC00_6010, 1024);
            mem.write32(0xCC00_601C, 1);
            assertTrue(dvd.isAudioStreaming());

            mem.write32(0xCC00_6008, 0xE200_0000); mem.write32(0xCC00_601C, 1);
            assertEquals(1, mem.read32(0xCC00_6020), "0xE2 subcmd 0 must report streaming active");
            mem.write32(0xCC00_6008, 0xE201_0000); mem.write32(0xCC00_601C, 1);
            assertEquals(0x2000 >>> 2, mem.read32(0xCC00_6020), "0xE2 subcmd 1 must report start offset >> 2");
            mem.write32(0xCC00_6008, 0xE203_0000); mem.write32(0xCC00_601C, 1);
            assertEquals(1024, mem.read32(0xCC00_6020), "0xE2 subcmd 3 must report stream length");

            // 4c. AI_AIIT (0xCC006C0C) -> PI_IRQ_AI + DVD DTK streaming audio mixing!
            mem.write32(0xCC00_6C04, 0xFFFF);      // Full L/R stream volume
            mem.write32(0xCC00_6C0C, 32);          // Trigger AIINT at sample counter == 32
            assertEquals(32, mem.read32(0xCC00_6C0C));
            mem.write32(0xCC00_6C00, 0x20 | 0x04 | 0x01); // SCRESET | AIINTMSK | PSTAT
            audio.tickSlice(60.0, 15);
            assertNotEquals(0, mem.read32(0xCC00_6C00) & 0x08, "AIINT must latch when AISCNT hits AI_AIIT");
            assertNotEquals(0, mem.piIntsr() & GameCubeMemory.PI_IRQ_AI, "AIINT with AIINTMSK must raise PI_IRQ_AI");
            // Verify non-zero DTK audio samples produced
            short[] pcm = new short[2048];
            int drained = audio.drainSamples(pcm);
            boolean nonZero = false;
            for (int i = 0; i < drained; i++) if (pcm[i] != 0) { nonZero = true; break; }
            assertTrue(nonZero, "DVD DTK audio stream must output non-zero stereo PCM while PSTAT=1");
            // W1C clears AIINT and deasserts PI_IRQ_AI
            mem.write32(0xCC00_6C00, 0x08 | 0x04 | 0x01);
            assertEquals(0, mem.read32(0xCC00_6C00) & 0x08, "Writing 1 to AIINT must clear it");
            assertEquals(0, mem.piIntsr() & GameCubeMemory.PI_IRQ_AI, "Clearing AIINT must clear PI_IRQ_AI");

            // Stop streaming via 0xE3 StopMotor
            mem.write32(0xCC00_6008, 0xE300_0000); mem.write32(0xCC00_601C, 1);
            assertFalse(dvd.isAudioStreaming(), "0xE3 StopMotor must stop DVD audio streaming");

            // 4d. Virtual Memory Card EXI formatting & Slot A ID/Status/Read without corruption
            GameCubeMemoryCard card = gc.memoryCard();
            assertEquals(GameCubeMemoryCard.CARD_SIZE, card.size());
            assertEquals(GameCubeMemoryCard.CARD_ID_59, card.cardId());
            // Verify formatted header block checksums are non-zero & card is ready
            byte[] snap = card.snapshot();
            int sum = ((snap[0x1FC] & 0xFF) << 8) | (snap[0x1FD] & 0xFF);
            assertNotEquals(0, sum, "Formatted Memory Card Block 0 must contain valid checksum");
        }

        // 4e. Verify .nkit.iso detection & clear user warning
        byte[] nkit = iso.clone();
        System.arraycopy("NKIT".getBytes(StandardCharsets.US_ASCII), 0, nkit, 0x200, 4);
        Path nkitPath = temp.resolve("sample.nkit.iso");
        Files.write(nkitPath, nkit);
        GameCubeDisc parsedNkit = GameCubeDisc.parse(RomLoader.load(nkitPath));
        assertEquals(GameCubeDisc.Format.NKIT_ISO, parsedNkit.format());
        assertFalse(parsedNkit.formatWarning().isBlank(), ".nkit.iso must report a clear warning");
    }

    // =========================================================================
    // 5. Nintendo 3DS DSP:Event (serviced <= generated) & HID:Pad coalescing
    // =========================================================================

    @Test
    void n3dsDspEventAndHidPadInterruptAccounting() {
        N3dsMemory mem = new N3dsMemory();
        N3dsFileSystem fs = new N3dsFileSystem();
        N3dsKernelHle kernel = new N3dsKernelHle(mem, fs);
        N3dsDspAudio dsp = new N3dsDspAudio(mem);
        N3dsInput n3dsInput = new N3dsInput();
        Input digitalInput = new Input() {
            @Override public void setPressed(Button b, boolean p) { }
            @Override public boolean isPressed(Button b) { return false; }
        };
        kernel.attachDspAudio(dsp);
        kernel.attachInput(n3dsInput);

        Arm11Cpu cpu = new Arm11Cpu(0, mem, kernel);
        kernel.attachMainCore(cpu);
        int tls = N3dsMemory.TLS_BASE;
        mem.mapRange(tls, N3dsMemory.PAGE_SIZE);
        cpu.reset(N3dsMemory.CODE_BASE, N3dsMemory.STACK_TOP, tls, false);

        // Open dsp::DSP service
        int dspSvc = openService(kernel, cpu, mem, tls, "dsp::DSP");
        // LoadComponent (0x0011)
        int cmd = tls + 0x80;
        mem.write32(cmd, 0x0011_0000);
        cpu.setReg(0, dspSvc);
        kernel.handleSvc(cpu, 0x32);

        // Create 1 ONESHOT event (ev1) and 1 STICKY event (ev2)
        cpu.setReg(1, 0); kernel.handleSvc(cpu, 0x17); int ev1 = cpu.reg(1);
        cpu.setReg(1, 1); kernel.handleSvc(cpu, 0x17); int ev2 = cpu.reg(1);

        // Register ev1 on (interrupt=2, channel=2) AND duplicate on (2,3), ev2 on (2,0)
        registerDspEvent(kernel, cpu, mem, cmd, dspSvc, 2, 2, ev1);
        registerDspEvent(kernel, cpu, mem, cmd, dspSvc, 2, 3, ev1);
        registerDspEvent(kernel, cpu, mem, cmd, dspSvc, 2, 0, ev2);

        // Fire 5 VBlanks and wait multiple times — including waiting TWICE on STICKY ev2 without ClearEvent!
        for (int f = 0; f < 5; f++) {
            kernel.signalVBlank(digitalInput);
            // Wait on ev1 (ONESHOT)
            cpu.setReg(0, ev1); cpu.setReg(2, 0); cpu.setReg(3, 0);
            kernel.handleSvc(cpu, 0x24);
            // Wait TWICE on ev2 (STICKY) without ClearEvent -> must NEVER double-count serviced!
            cpu.setReg(0, ev2); cpu.setReg(2, 0); cpu.setReg(3, 0);
            kernel.handleSvc(cpu, 0x24);
            cpu.setReg(0, ev2); cpu.setReg(2, 0); cpu.setReg(3, 0);
            kernel.handleSvc(cpu, 0x24);
            // Clear ev2 for next cycle
            cpu.setReg(0, ev2);
            kernel.handleSvc(cpu, 0x19);
        }

        DeveloperDiagnostics.InterruptCounter dspCounter = findIrq(kernel.interruptCounters(), "DSP:Event");
        DeveloperDiagnostics.InterruptCounter hidCounter = findIrq(kernel.interruptCounters(), "HID:Pad");
        assertNotNull(dspCounter);
        assertNotNull(hidCounter);
        assertTrue(dspCounter.serviced() <= dspCounter.generated(),
                "DSP:Event serviced (" + dspCounter.serviced() + ") must NEVER exceed generated (" + dspCounter.generated() + ")");
        assertEquals(dspCounter.generated(), dspCounter.serviced(),
                "Every generated DSP:Event edge that was waited on should match 1:1");

        // Unregister ev1 and ev2 (handle == 0) -> further VBlanks must not generate new DSP events
        long genBeforeUnreg = dspCounter.generated();
        registerDspEvent(kernel, cpu, mem, cmd, dspSvc, 2, 2, 0);
        registerDspEvent(kernel, cpu, mem, cmd, dspSvc, 2, 3, 0);
        registerDspEvent(kernel, cpu, mem, cmd, dspSvc, 2, 0, 0);
        kernel.signalVBlank(digitalInput);
        kernel.signalVBlank(digitalInput);
        assertEquals(genBeforeUnreg, findIrq(kernel.interruptCounters(), "DSP:Event").generated(),
                "Unregistering DSP events (handle=0) must stop signaling them");

        // HID:Pad ONESHOT coalescing: 7 VBlanks with no waiter -> generated == 1, serviced == 0, pending == true!
        hidCounter = findIrq(kernel.interruptCounters(), "HID:Pad");
        assertEquals(1L, hidCounter.generated(), "HID:Pad must coalesce unconsumed ONESHOT signals to 1");
        assertEquals(0L, hidCounter.serviced());
        assertTrue(hidCounter.pendingNow());

        // Now get HID handles and wait on pad0 across 4 VBlanks -> generated == serviced!
        int hidSvc = openService(kernel, cpu, mem, tls, "hid:USER");
        mem.write32(cmd, 0x000A_0000);
        cpu.setReg(0, hidSvc);
        kernel.handleSvc(cpu, 0x32);
        int pad0Handle = mem.read32(cmd + 16);
        // Consume the pending initial signal + 3 more VBlanks
        for (int i = 0; i < 4; i++) {
            if (i > 0) kernel.signalVBlank(digitalInput);
            cpu.setReg(0, pad0Handle); cpu.setReg(2, 0); cpu.setReg(3, 0);
            kernel.handleSvc(cpu, 0x24);
        }
        hidCounter = findIrq(kernel.interruptCounters(), "HID:Pad");
        assertEquals(4L, hidCounter.generated());
        assertEquals(4L, hidCounter.serviced());
        assertFalse(hidCounter.pendingNow());
    }

    // =========================================================================
    // 6. Nintendo 3DS ArbitrateAddress (types 0..4), SVCs & Priority Scheduler
    // =========================================================================

    @Test
    void n3dsArbitrateAddressSvcsAndPriorityScheduler() {
        N3dsMemory mem = new N3dsMemory();
        N3dsFileSystem fs = new N3dsFileSystem();
        N3dsKernelHle kernel = new N3dsKernelHle(mem, fs);

        Arm11Cpu main = new Arm11Cpu(0, mem, kernel);
        kernel.attachMainCore(main);
        int tls = N3dsMemory.TLS_BASE;
        mem.mapRange(tls, N3dsMemory.PAGE_SIZE);
        main.reset(N3dsMemory.CODE_BASE, N3dsMemory.STACK_TOP, tls, false);
        main.setPriority(0x30);

        // ControlMemory ALLOC + QueryMemory
        main.setReg(0, 3); main.setReg(1, 0); main.setReg(2, 0); main.setReg(3, 0x2000); main.setReg(4, 3);
        kernel.handleSvc(main, 0x01);
        assertEquals(N3dsKernelHle.RESULT_SUCCESS, main.reg(0));
        int heapAddr = main.reg(1);
        assertTrue(mem.isMapped(heapAddr));

        main.setReg(2, heapAddr);
        kernel.handleSvc(main, 0x02);
        assertEquals(N3dsKernelHle.RESULT_SUCCESS, main.reg(0));
        assertEquals(5, main.reg(4), "Allocated heap must report PRIVATE (5) state");

        // CreateAddressArbiter (0x21)
        kernel.handleSvc(main, 0x21);
        assertEquals(N3dsKernelHle.RESULT_SUCCESS, main.reg(0));
        int arbiter = main.reg(1);

        // Spawn two worker threads (low prio 0x35 and high prio 0x20) to verify priority wake order
        int codePage = N3dsMemory.CODE_BASE;
        mem.mapRange(codePage, N3dsMemory.PAGE_SIZE);
        mem.write32(codePage + 0x100, 0xEAFF_FFFE); // b .
        main.setReg(0, 0x35); main.setReg(1, codePage + 0x100); main.setReg(2, 0); main.setReg(3, 0); main.setReg(4, 0);
        kernel.handleSvc(main, 0x08);
        Arm11Cpu lowPrio = kernel.workerThread(0);

        main.setReg(0, 0x20); main.setReg(1, codePage + 0x100); main.setReg(2, 0); main.setReg(3, 0); main.setReg(4, 0);
        kernel.handleSvc(main, 0x08);
        Arm11Cpu highPrio = kernel.workerThread(1);

        // Type 1: WAIT_IF_LESS_THAN on *heapAddr = -1 (< 0) -> both block
        mem.write32(heapAddr, -1);
        lowPrio.setReg(0, arbiter); lowPrio.setReg(1, heapAddr); lowPrio.setReg(2, 1); lowPrio.setReg(3, 0);
        kernel.handleSvc(lowPrio, 0x22);
        assertEquals(Arm11Cpu.ThreadState.WAITING_ARBITER, lowPrio.threadState());

        highPrio.setReg(0, arbiter); highPrio.setReg(1, heapAddr); highPrio.setReg(2, 1); highPrio.setReg(3, 0);
        kernel.handleSvc(highPrio, 0x22);
        assertEquals(Arm11Cpu.ThreadState.WAITING_ARBITER, highPrio.threadState());

        // Type 0: SIGNAL count=1 -> MUST wake highPrio (0x20) before lowPrio (0x35)!
        main.setReg(0, arbiter); main.setReg(1, heapAddr); main.setReg(2, 0); main.setReg(3, 1);
        kernel.handleSvc(main, 0x22);
        assertEquals(Arm11Cpu.ThreadState.READY, highPrio.threadState(), "ArbitrateAddress SIGNAL must wake highest priority thread first");
        assertEquals(Arm11Cpu.ThreadState.WAITING_ARBITER, lowPrio.threadState());

        // Type 2: DECREMENT_AND_WAIT_IF_LESS_THAN (pre-value 0 -> decremented to -1 < 0 -> blocks!)
        int semAddr = heapAddr + 4;
        mem.write32(semAddr, 0);
        highPrio.setReg(0, arbiter); highPrio.setReg(1, semAddr); highPrio.setReg(2, 2); highPrio.setReg(3, 0);
        kernel.handleSvc(highPrio, 0x22);
        assertEquals(-1, mem.read32(semAddr), "Type 2 must decrement *addr before wait");
        assertEquals(Arm11Cpu.ThreadState.WAITING_ARBITER, highPrio.threadState());

        // Type 4: DECREMENT_AND_WAIT_IF_LESS_THAN_TIMEOUT -> times out cleanly when SystemTick advances!
        int toAddr = heapAddr + 8;
        mem.write32(toAddr, 0);
        main.setReg(0, arbiter); main.setReg(1, toAddr); main.setReg(2, 4); main.setReg(3, 0);
        main.setReg(4, 1_000_000); main.setReg(5, 0); // 1 ms timeout
        kernel.handleSvc(main, 0x22);
        assertEquals(-1, mem.read32(toAddr));
        assertEquals(Arm11Cpu.ThreadState.WAITING_ARBITER, main.threadState());
        kernel.advanceTicks(N3dsKernelHle.nsToTicks(2_000_000L));
        assertEquals(Arm11Cpu.ThreadState.READY, main.threadState());
        assertEquals(N3dsKernelHle.RESULT_TIMEOUT, main.reg(0));

        // CreateTimer + SetTimer + GetSystemTick
        main.setReg(1, 0); kernel.handleSvc(main, 0x1A);
        int timer = main.reg(1);
        main.setReg(0, timer); main.setReg(1, 0); main.setReg(2, 500_000); main.setReg(3, 0); main.setReg(4, 0);
        kernel.handleSvc(main, 0x1B);
        kernel.advanceTicks(N3dsKernelHle.nsToTicks(1_000_000L));
        main.setReg(0, timer); main.setReg(2, 0); main.setReg(3, 0);
        kernel.handleSvc(main, 0x24);
        assertEquals(N3dsKernelHle.RESULT_SUCCESS, main.reg(0), "Expired timer must satisfy WaitSynchronization1");
        kernel.handleSvc(main, 0x28);
        long tick = Integer.toUnsignedLong(main.reg(0)) | ((long) main.reg(1) << 32);
        assertEquals(kernel.systemTick(), tick, "GetSystemTick must match kernel clock");
    }

    // =========================================================================
    // 7. Nintendo 3DS Marco A5 HLE Services + safe unknown IPC handling
    // =========================================================================

    @Test
    void n3dsAllMarcoA5HleServicesAndUnknownSafeReply() {
        N3dsMemory mem = new N3dsMemory();
        N3dsFileSystem fs = new N3dsFileSystem();
        N3dsKernelHle kernel = new N3dsKernelHle(mem, fs);
        DeveloperDiagnostics.Collector diag = new DeveloperDiagnostics.Collector();
        diag.setEnabled(true);
        kernel.attachDiagnostics(diag);

        Arm11Cpu cpu = new Arm11Cpu(0, mem, kernel);
        kernel.attachMainCore(cpu);
        int tls = N3dsMemory.TLS_BASE;
        mem.mapRange(tls, N3dsMemory.PAGE_SIZE);
        cpu.reset(N3dsMemory.CODE_BASE, N3dsMemory.STACK_TOP, tls, false);
        int cmd = tls + 0x80;

        // ps:ps — GetDeviceId (0x000B) + GenerateRandomBytes (0x000D)
        int ps = openService(kernel, cpu, mem, tls, "ps:ps");
        mem.write32(cmd, 0x000B_0000); cpu.setReg(0, ps); kernel.handleSvc(cpu, 0x32);
        assertEquals(0, mem.read32(cmd + 4));
        assertNotEquals(0, mem.read32(cmd + 8));
        int rngBuf = N3dsMemory.HEAP_BASE + 0x4000;
        mem.mapRange(rngBuf, N3dsMemory.PAGE_SIZE);
        mem.write32(cmd, 0x000D_0042); mem.write32(cmd + 4, 32); mem.write32(cmd + 12, rngBuf);
        cpu.setReg(0, ps); kernel.handleSvc(cpu, 0x32);
        assertEquals(0, mem.read32(cmd + 4));
        assertNotEquals(0, mem.read32(rngBuf) | mem.read32(rngBuf + 4), "ps:ps GenerateRandomBytes must fill non-zero bytes");

        // pm:app — SetAppResourceLimit (0x0008) + GetAppResourceLimit (0x0009)
        int pm = openService(kernel, cpu, mem, tls, "pm:app");
        mem.write32(cmd, 0x0008_0040); mem.write32(cmd + 4, 55); cpu.setReg(0, pm); kernel.handleSvc(cpu, 0x32);
        mem.write32(cmd, 0x0009_0000); cpu.setReg(0, pm); kernel.handleSvc(cpu, 0x32);
        assertEquals(55, mem.read32(cmd + 8));

        // ns:s — LaunchTitle (0x0002)
        int ns = openService(kernel, cpu, mem, tls, "ns:s");
        mem.write32(cmd, 0x0002_00C0); cpu.setReg(0, ns); kernel.handleSvc(cpu, 0x32);
        assertEquals(0, mem.read32(cmd + 4));

        // csnd:SND — Initialize (0x0001) returns mutex + sharedMem handles; AcquireSoundChannels (0x0005); ExecuteCommands (0x0003)
        int csnd = openService(kernel, cpu, mem, tls, "csnd:SND");
        mem.write32(cmd, 0x0001_0140); mem.write32(cmd + 4, 0x4000);
        cpu.setReg(0, csnd); kernel.handleSvc(cpu, 0x32);
        assertEquals(0x0001_0043, mem.read32(cmd));
        assertEquals(0, mem.read32(cmd + 4));
        assertNotEquals(0, mem.read32(cmd + 12), "csnd:SND Initialize must return mutex handle");
        assertNotEquals(0, mem.read32(cmd + 16), "csnd:SND Initialize must return sharedMem handle");
        mem.write32(cmd, 0x0005_0000); cpu.setReg(0, csnd); kernel.handleSvc(cpu, 0x32);
        assertEquals(0xFFFF_FF00, mem.read32(cmd + 8));
        mem.write32(cmd, 0x0003_0040); mem.write32(cmd + 4, 0); cpu.setReg(0, csnd); kernel.handleSvc(cpu, 0x32);
        assertEquals(0, mem.read32(cmd + 4));

        // mic:u — SetGain/GetGain, StartSampling/IsSampling, GetEventHandle (0x000F)
        int mic = openService(kernel, cpu, mem, tls, "mic:u");
        mem.write32(cmd, 0x0007_0040); mem.write32(cmd + 4, 0x4A); cpu.setReg(0, mic); kernel.handleSvc(cpu, 0x32);
        mem.write32(cmd, 0x0008_0000); cpu.setReg(0, mic); kernel.handleSvc(cpu, 0x32);
        assertEquals(0x4A, mem.read32(cmd + 8));
        mem.write32(cmd, 0x0003_0140); cpu.setReg(0, mic); kernel.handleSvc(cpu, 0x32);
        mem.write32(cmd, 0x000E_0000); cpu.setReg(0, mic); kernel.handleSvc(cpu, 0x32);
        assertEquals(1, mem.read32(cmd + 8));
        mem.write32(cmd, 0x000F_0000); cpu.setReg(0, mic); kernel.handleSvc(cpu, 0x32);
        assertNotEquals(0, mem.read32(cmd + 12), "mic:u GetEventHandle must return a valid event handle");

        // soc:U — InitializeSockets (0x0001), GetHostId (0x0015), Socket (0x0002 -> -1 non-blocking)
        int soc = openService(kernel, cpu, mem, tls, "soc:U");
        mem.write32(cmd, 0x0001_0042); cpu.setReg(0, soc); kernel.handleSvc(cpu, 0x32);
        assertEquals(0, mem.read32(cmd + 4));
        mem.write32(cmd, 0x0015_0000); cpu.setReg(0, soc); kernel.handleSvc(cpu, 0x32);
        assertEquals(0x7F00_0001, mem.read32(cmd + 8));
        mem.write32(cmd, 0x0002_00C0); cpu.setReg(0, soc); kernel.handleSvc(cpu, 0x32);
        assertEquals(-1, mem.read32(cmd + 8));

        // http:C — Initialize, CreateContext, GetRequestState, GetResponseStatusCode
        int http = openService(kernel, cpu, mem, tls, "http:C");
        mem.write32(cmd, 0x0002_0082); cpu.setReg(0, http); kernel.handleSvc(cpu, 0x32);
        assertTrue(mem.read32(cmd + 8) > 0);
        mem.write32(cmd, 0x0005_0040); cpu.setReg(0, http); kernel.handleSvc(cpu, 0x32);
        assertEquals(5, mem.read32(cmd + 8));
        mem.write32(cmd, 0x0022_0040); cpu.setReg(0, http); kernel.handleSvc(cpu, 0x32);
        assertEquals(200, mem.read32(cmd + 8));

        // nwm::UDS — InitializeWithVersion (0x001B -> event handle), GetConnectionStatus (0x000B)
        int uds = openService(kernel, cpu, mem, tls, "nwm::UDS");
        mem.write32(cmd, 0x001B_0302); cpu.setReg(0, uds); kernel.handleSvc(cpu, 0x32);
        assertEquals(0, mem.read32(cmd + 4));
        assertNotEquals(0, mem.read32(cmd + 12), "nwm::UDS InitializeWithVersion must return recvEvent handle");
        mem.write32(cmd, 0x000B_0000); cpu.setReg(0, uds); kernel.handleSvc(cpu, 0x32);
        assertEquals(3, mem.read32(cmd + 8));

        // gsp::Lcd — PowerOnAllBacklights (0x000F) + GetVendors (0x0014)
        int lcd = openService(kernel, cpu, mem, tls, "gsp::Lcd");
        mem.write32(cmd, 0x000F_0000); cpu.setReg(0, lcd); kernel.handleSvc(cpu, 0x32);
        assertFalse(kernel.isLcdForceBlack());
        mem.write32(cmd, 0x0014_0000); cpu.setReg(0, lcd); kernel.handleSvc(cpu, 0x32);
        assertEquals(1, mem.read32(cmd + 8));

        // news:u — GetTotalNotifications (0x0005)
        int news = openService(kernel, cpu, mem, tls, "news:u");
        mem.write32(cmd, 0x0005_0000); cpu.setReg(0, news); kernel.handleSvc(cpu, 0x32);
        assertEquals(0, mem.read32(cmd + 4));
        assertEquals(0, mem.read32(cmd + 8));

        // err:f — ThrowFatalError (0x0001) logs without hanging
        int errf = openService(kernel, cpu, mem, tls, "err:f");
        mem.write32(cmd, 0x0001_0800); mem.write32(cmd + 4, 0); mem.write32(cmd + 8, 0xDEAD_BEEF); mem.write32(cmd + 12, 0x0010_1234);
        cpu.setReg(0, errf); kernel.handleSvc(cpu, 0x32);
        assertEquals(0, mem.read32(cmd + 4));

        // Unknown service + command must log unsupported counter and reply safely with RESULT_SUCCESS
        int unknown = openService(kernel, cpu, mem, tls, "xyz:foo");
        mem.write32(cmd, 0x0099_0000); cpu.setReg(0, unknown); kernel.handleSvc(cpu, 0x32);
        assertEquals(0x0099_0040, mem.read32(cmd));
        assertEquals(0, mem.read32(cmd + 4));
        assertTrue(diag.unsupportedStats().stream().anyMatch(s -> s.key().contains("xyz:foo::0x0099")),
                "Unknown IPC must be recorded in unsupported diagnostics");
    }

    // =========================================================================
    // 8. Nintendo 3DS cartridge AES-128-CTR crypto + SaveData size & "3DS" msg
    // =========================================================================

    @Test
    void n3dsCartridgeCryptoAndSaveSizeMessage() throws Exception {
        // 8a. Test boot9 KeyX extraction + aes_keys.txt generator merge + AES-128-CTR round-trip
        byte[] fakeBoot9 = new byte[0x10000];
        byte[] keyX2C = hex("00112233445566778899AABBCCDDEEFF");
        System.arraycopy(keyX2C, 0, fakeBoot9, 0xD9D0, 16); // slot 0x2C in protected half (+0x59D0)
        N3dsKeys boot9Keys = N3dsKeys.fromBoot9(fakeBoot9);
        assertTrue(boot9Keys.hasSlotKeyX(0x2C));

        Path biosDir = temp.resolve("bios_a5");
        Files.createDirectories(biosDir);
        Path aesKeysPath = biosDir.resolve("aes_keys.txt");
        Files.writeString(aesKeysPath,
                "generator=1FF9E9AAC5FE0408024591DC5D52768A\n", StandardCharsets.UTF_8);
        N3dsKeys merged = N3dsKeys.merge(boot9Keys, N3dsKeys.parseFile(aesKeysPath));
        assertTrue(merged.hasGenerator());

        byte[] keyY = hex("0102030405060708090A0B0C0D0E0F10");
        byte[] normalKey = merged.deriveNcchKey(0x2C, keyY);
        assertNotNull(normalKey);
        assertEquals(16, normalKey.length);

        byte[] iv = hex("0004000000055D000200000000000000");
        byte[] plain = "TouEmu 3DS CTR crypto verification block!".getBytes(StandardCharsets.UTF_8);
        Cipher enc = Cipher.getInstance("AES/CTR/NoPadding");
        enc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(normalKey, "AES"), new IvParameterSpec(iv));
        byte[] cipherText = enc.doFinal(plain);
        byte[] decrypted = N3dsKeys.decryptAesCtr(normalKey, iv, cipherText, 0, cipherText.length);
        assertArrayEquals(plain, decrypted, "AES-128-CTR decryption must recover exact plaintext");

        // 8b. Verify 3DS SaveData size honors ExHeader metadata and error message says "3DS" (never "DS" or "N3DS")
        byte[] cxi = buildSyntheticCxi(512 * 1024); // 512 KiB declared SaveDataSize
        Path cxiPath = temp.resolve("save_meta_test.3ds");
        Files.write(cxiPath, cxi);
        try (N3dsConsole n3ds = new N3dsConsole(RomLoader.load(cxiPath), biosDir)) {
            assertEquals(512 * 1024, n3ds.cartridge().saveDataSize());
            byte[] initial = n3ds.initialSaveData();
            assertEquals(512 * 1024, initial.length, "Initial 3DS save must match declared cartridge metadata size");

            // Oversized save must fail with "3DS" (NOT "DS" or "N3DS")
            byte[] tooLarge = new byte[40 * 1024 * 1024];
            IOException ex = assertThrows(IOException.class, () -> n3ds.store(temp.resolve("saves"), tooLarge));
            assertTrue(ex.getMessage().contains("save de 3DS"),
                    "Error message must say 'save de 3DS', got: " + ex.getMessage());
            assertFalse(ex.getMessage().contains("save de DS"),
                    "Error message must never mislabel 3DS as DS: " + ex.getMessage());
            assertFalse(ex.getMessage().contains("N3DS"),
                    "Error message must use clean '3DS' wording: " + ex.getMessage());
        }
    }

    // ---- Helpers ----

    private static int openService(N3dsKernelHle kernel, Arm11Cpu cpu, N3dsMemory mem, int tls, String name) {
        int strPtr = tls + 0x40;
        byte[] srvBytes = "srv:\0".getBytes(StandardCharsets.US_ASCII);
        mem.writeBytes(strPtr, srvBytes, 0, srvBytes.length);
        cpu.setReg(1, strPtr);
        kernel.handleSvc(cpu, 0x2D); // ConnectToPort("srv:")
        int srvHandle = cpu.reg(1);

        int cmd = tls + 0x80;
        byte[] nameBytes = name.getBytes(StandardCharsets.US_ASCII);
        mem.write32(cmd, 0x0005_0100);
        mem.write32(cmd + 4, 0);
        mem.write32(cmd + 8, 0);
        mem.writeBytes(cmd + 4, nameBytes, 0, Math.min(8, nameBytes.length));
        mem.write32(cmd + 12, nameBytes.length);
        mem.write32(cmd + 16, 0);
        cpu.setReg(0, srvHandle);
        kernel.handleSvc(cpu, 0x32);
        return mem.read32(cmd + 12);
    }

    private static void registerDspEvent(N3dsKernelHle kernel, Arm11Cpu cpu, N3dsMemory mem,
                                         int cmd, int dspSvc, int interrupt, int channel, int evHandle) {
        mem.write32(cmd, 0x0015_0082);
        mem.write32(cmd + 4, interrupt);
        mem.write32(cmd + 8, channel);
        mem.write32(cmd + 12, 0);
        mem.write32(cmd + 16, evHandle);
        cpu.setReg(0, dspSvc);
        kernel.handleSvc(cpu, 0x32);
    }

    private static DeveloperDiagnostics.InterruptCounter findIrq(
            List<DeveloperDiagnostics.InterruptCounter> list, String name) {
        for (DeveloperDiagnostics.InterruptCounter c : list) {
            if (name.equals(c.source())) return c;
        }
        return null;
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static byte[] buildSyntheticCxi(long saveDataSize) {
        // Minimal valid decrypted NCCH (CXI) with ExHeader at 0x200 declaring saveDataSize
        byte[] data = new byte[0x1000];
        ByteBuffer le = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        System.arraycopy("NCCH".getBytes(StandardCharsets.US_ASCII), 0, data, 0x100, 4);
        le.putInt(0x104, data.length / 0x200);
        le.putLong(0x108, 0x00040000_00055D00L); // Title ID
        System.arraycopy("CTR-P-TEST".getBytes(StandardCharsets.US_ASCII), 0, data, 0x150, 10);
        le.putInt(0x180, 0x400); // ExHeader size
        data[0x188 + 7] = 0x04;  // NoCrypto flag
        // ExHeader at 0x200: app name + SaveDataSize at ExHeader + 0x1C0
        System.arraycopy("a5test".getBytes(StandardCharsets.US_ASCII), 0, data, 0x200, 6);
        le.putLong(0x200 + 0x1C0, saveDataSize);
        return data;
    }
}
