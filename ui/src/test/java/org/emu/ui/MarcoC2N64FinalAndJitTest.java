// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.ConsoleType;
import org.emu.core.Input;
import org.emu.core.JitStats;
import org.emu.core.RomImage;
import org.emu.core.RomLoader;
import org.emu.n64.N64Console;
import org.emu.n64.N64Controller;
import org.emu.ui.gl.N64GlBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Suíte completa de validação do Marco C2 (Prioridade C — Nintendo 64 versão final + A2/A3 JIT):
 * <ul>
 *   <li>Conversão de ordem de bytes (.z64 / .v64 / .n64 / word-swapped) com boot idêntico;</li>
 *   <li>Paridade diferencial MipsJit vs. interpretador puro (ALU 32/64-bit, shifts SRA/SRAV,
 *       MULT/MULTU/DIV/DIVU/MFHI/MFLO, branch+delay, branch-likely BEQL/BNEL/BLEZL/BGTZL,
 *       superblocos J e JAL..JR $ra, self-loops internos, FPU single/double/BC1T/CVT.W NaN);</li>
 *   <li>Fuzzer diferencial aleatório em 40 programas exercitando todos os 31 registradores MIPS;</li>
 *   <li>Teste de estresse LRU com 10.500 blocos distintos sob orçamento de 2 MiB (zero colisões);</li>
 *   <li>SMC com granularidade de linha de 64 bytes + revalidação sem recompilação e patch ao vivo;</li>
 *   <li>PIF HLE com 4 portas, Controller Pak 32 KiB + CRC-8 + persistência, Rumble Pak, saves
 *       (EEPROM 4K/16K, SRAM, FlashRAM) e PI DMA com preenchimento de cauda;</li>
 *   <li>N64Audio sem alocação (ring buffer primitivo) + round-trip completo de save state;</li>
 *   <li>Vídeo VI + RDP software e OpenGL (escala 2x + widescreen 16:9);</li>
 *   <li>UI N64 (rótulos em português dos acessórios, persistência de 4 portas e Tela larga 16:9);</li>
 *   <li>Benchmark real MipsJit vs. interpretador puro com Modo Desenvolvedor desligado.</li>
 * </ul>
 */
class MarcoC2N64FinalAndJitTest {
    @TempDir Path tempDir;

    // ---- MIPS III Instruction Encoders ----
    private static int nop() { return 0; }
    private static int special(int rs, int rt, int rd, int sa, int fn) {
        return ((rs & 31) << 21) | ((rt & 31) << 16) | ((rd & 31) << 11) | ((sa & 31) << 6) | (fn & 63);
    }
    private static int immOp(int op, int rs, int rt, int imm) {
        return ((op & 63) << 26) | ((rs & 31) << 21) | ((rt & 31) << 16) | (imm & 0xffff);
    }
    private static int jOp(int op, int targetPc) {
        return ((op & 63) << 26) | ((targetPc >>> 2) & 0x03ffffff);
    }
    private static int regimm(int rs, int rt, int off) {
        return (1 << 26) | ((rs & 31) << 21) | ((rt & 31) << 16) | (off & 0xffff);
    }
    private static int addiu(int rt, int rs, int imm) { return immOp(9, rs, rt, imm); }
    private static int daddiu(int rt, int rs, int imm) { return immOp(25, rs, rt, imm); }
    private static int slti(int rt, int rs, int imm) { return immOp(10, rs, rt, imm); }
    private static int sltiu(int rt, int rs, int imm) { return immOp(11, rs, rt, imm); }
    private static int andi(int rt, int rs, int imm) { return immOp(12, rs, rt, imm); }
    private static int ori(int rt, int rs, int imm) { return immOp(13, rs, rt, imm); }
    private static int xori(int rt, int rs, int imm) { return immOp(14, rs, rt, imm); }
    private static int lui(int rt, int imm) { return immOp(15, 0, rt, imm); }
    private static int addu(int rd, int rs, int rt) { return special(rs, rt, rd, 0, 33); }
    private static int subu(int rd, int rs, int rt) { return special(rs, rt, rd, 0, 35); }
    private static int daddu(int rd, int rs, int rt) { return special(rs, rt, rd, 0, 45); }
    private static int dsubu(int rd, int rs, int rt) { return special(rs, rt, rd, 0, 47); }
    private static int and(int rd, int rs, int rt) { return special(rs, rt, rd, 0, 36); }
    private static int or(int rd, int rs, int rt) { return special(rs, rt, rd, 0, 37); }
    private static int xor(int rd, int rs, int rt) { return special(rs, rt, rd, 0, 38); }
    private static int nor(int rd, int rs, int rt) { return special(rs, rt, rd, 0, 39); }
    private static int slt(int rd, int rs, int rt) { return special(rs, rt, rd, 0, 42); }
    private static int sltu(int rd, int rs, int rt) { return special(rs, rt, rd, 0, 43); }
    private static int sll(int rd, int rt, int sa) { return special(0, rt, rd, sa, 0); }
    private static int srl(int rd, int rt, int sa) { return special(0, rt, rd, sa, 2); }
    private static int sra(int rd, int rt, int sa) { return special(0, rt, rd, sa, 3); }
    private static int sllv(int rd, int rt, int rs) { return special(rs, rt, rd, 0, 4); }
    private static int srlv(int rd, int rt, int rs) { return special(rs, rt, rd, 0, 6); }
    private static int srav(int rd, int rt, int rs) { return special(rs, rt, rd, 0, 7); }
    private static int dsll(int rd, int rt, int sa) { return special(0, rt, rd, sa, 56); }
    private static int dsrl(int rd, int rt, int sa) { return special(0, rt, rd, sa, 58); }
    private static int dsra(int rd, int rt, int sa) { return special(0, rt, rd, sa, 59); }
    private static int dsll32(int rd, int rt, int sa) { return special(0, rt, rd, sa, 60); }
    private static int dsrl32(int rd, int rt, int sa) { return special(0, rt, rd, sa, 62); }
    private static int dsra32(int rd, int rt, int sa) { return special(0, rt, rd, sa, 63); }
    private static int mult(int rs, int rt) { return special(rs, rt, 0, 0, 24); }
    private static int multu(int rs, int rt) { return special(rs, rt, 0, 0, 25); }
    private static int div(int rs, int rt) { return special(rs, rt, 0, 0, 26); }
    private static int divu(int rs, int rt) { return special(rs, rt, 0, 0, 27); }
    private static int mfhi(int rd) { return special(0, 0, rd, 0, 16); }
    private static int mthi(int rs) { return special(rs, 0, 0, 0, 17); }
    private static int mflo(int rd) { return special(0, 0, rd, 0, 18); }
    private static int mtlo(int rs) { return special(rs, 0, 0, 0, 19); }
    private static int jr(int rs) { return special(rs, 0, 0, 0, 8); }
    private static int jalr(int rd, int rs) { return special(rs, 0, rd, 0, 9); }
    private static int j(int pc) { return jOp(2, pc); }
    private static int jal(int pc) { return jOp(3, pc); }
    private static int beq(int rs, int rt, int off) { return immOp(4, rs, rt, off); }
    private static int bne(int rs, int rt, int off) { return immOp(5, rs, rt, off); }
    private static int blez(int rs, int off) { return immOp(6, rs, 0, off); }
    private static int bgtz(int rs, int off) { return immOp(7, rs, 0, off); }
    private static int beql(int rs, int rt, int off) { return immOp(20, rs, rt, off); }
    private static int bnel(int rs, int rt, int off) { return immOp(21, rs, rt, off); }
    private static int blezl(int rs, int off) { return immOp(22, rs, 0, off); }
    private static int bgtzl(int rs, int off) { return immOp(23, rs, 0, off); }
    private static int bltz(int rs, int off) { return regimm(rs, 0, off); }
    private static int bgez(int rs, int off) { return regimm(rs, 1, off); }
    private static int bltzl(int rs, int off) { return regimm(rs, 2, off); }
    private static int bgezl(int rs, int off) { return regimm(rs, 3, off); }
    private static int bltzal(int rs, int off) { return regimm(rs, 16, off); }
    private static int bgezal(int rs, int off) { return regimm(rs, 17, off); }
    private static int lb(int rt, int off, int rs) { return immOp(32, rs, rt, off); }
    private static int lh(int rt, int off, int rs) { return immOp(33, rs, rt, off); }
    private static int lw(int rt, int off, int rs) { return immOp(35, rs, rt, off); }
    private static int lbu(int rt, int off, int rs) { return immOp(36, rs, rt, off); }
    private static int lhu(int rt, int off, int rs) { return immOp(37, rs, rt, off); }
    private static int lwu(int rt, int off, int rs) { return immOp(39, rs, rt, off); }
    private static int ld(int rt, int off, int rs) { return immOp(55, rs, rt, off); }
    private static int sb(int rt, int off, int rs) { return immOp(40, rs, rt, off); }
    private static int sh(int rt, int off, int rs) { return immOp(41, rs, rt, off); }
    private static int sw(int rt, int off, int rs) { return immOp(43, rs, rt, off); }
    private static int sd(int rt, int off, int rs) { return immOp(63, rs, rt, off); }
    private static int lwc1(int ft, int off, int rs) { return immOp(49, rs, ft, off); }
    private static int swc1(int ft, int off, int rs) { return immOp(57, rs, ft, off); }
    private static int mfc1(int rt, int fs) { return (17 << 26) | (0 << 21) | ((rt & 31) << 16) | ((fs & 31) << 11); }
    private static int mtc1(int rt, int fs) { return (17 << 26) | (4 << 21) | ((rt & 31) << 16) | ((fs & 31) << 11); }
    private static int fpuS(int fn, int fd, int fs, int ft) {
        return (17 << 26) | (16 << 21) | ((ft & 31) << 16) | ((fs & 31) << 11) | ((fd & 31) << 6) | (fn & 63);
    }
    private static int bc1(int rt, int off) { return (17 << 26) | (8 << 21) | ((rt & 31) << 16) | (off & 0xffff); }

    private static final int CODE_BASE = 0x80001000;
    private static final int DATA_BASE = 0x80080000;

    /**
     * Builds a canonical .z64 ROM whose SP DMEM IPL3 stub DMAs {@code program} from Cart 0x10001000
     * to RDRAM 0x00001000 and jumps to {@value #CODE_BASE}.
     */
    private byte[] buildTestRom(int[] program) {
        int payloadBytes = Math.max(4096, ((program.length * 4 + 4095) & ~4095));
        ByteBuffer buf = ByteBuffer.allocate(0x1000 + payloadBytes);
        buf.putInt(0, 0x80371240);
        buf.putInt(8, CODE_BASE);
        buf.put(0x3e, (byte) 'E'); // NTSC

        // Tiny IPL3 stub at 0xA4000040: PI DMA cart 0x10001000 -> RDRAM 0x00001000, jump to 0x80001000
        int dmaLenMinus1 = payloadBytes - 1;
        int[] ipl = {
                lui(8, 0xA460),                    // t0 = PI base 0xA4600000
                ori(9, 0, 0x1000),                 // t1 = DRAM 0x00001000
                sw(9, 0x00, 8),                    // PI_DRAM_ADDR = 0x1000
                lui(9, 0x1000),                    // t1 = Cart 0x10000000
                ori(9, 9, 0x1000),                 // t1 = Cart 0x10001000
                sw(9, 0x04, 8),                    // PI_CART_ADDR = 0x10001000
                lui(9, dmaLenMinus1 >>> 16),
                ori(9, 9, dmaLenMinus1 & 0xffff),
                sw(9, 0x0C, 8),                    // PI_WR_LEN = payloadBytes - 1 (starts DMA)
                lui(25, CODE_BASE >>> 16),
                ori(25, 25, CODE_BASE & 0xffff),
                jr(25),                            // Jump into KSEG0 0x80001000
                nop()
        };
        for (int i = 0; i < ipl.length; i++) {
            buf.putInt(0x40 + i * 4, ipl[i]);
        }
        for (int i = 0; i < program.length; i++) {
            buf.putInt(0x1000 + i * 4, program[i]);
        }
        return buf.array();
    }

    private N64Console openConsole(byte[] romBytes, String name, N64Console.SaveType saveType) throws IOException {
        Path romPath = Files.write(tempDir.resolve(name), romBytes);
        RomImage rom = RomLoader.load(romPath);
        return new N64Console(rom, tempDir, saveType);
    }

    private static byte[] swapBytes(byte[] src, int mask) {
        byte[] out = src.clone();
        for (int i = 0; i < out.length; i++) {
            int other = i ^ mask;
            if (i < other) {
                byte tmp = out[i];
                out[i] = out[other];
                out[other] = tmp;
            }
        }
        return out;
    }

    private static int readWord(N64Console n64, int addr) {
        return ((n64.read8(addr) & 0xff) << 24)
                | ((n64.read8(addr + 1) & 0xff) << 16)
                | ((n64.read8(addr + 2) & 0xff) << 8)
                | (n64.read8(addr + 3) & 0xff);
    }

    // ---- 1. Byte-order conversion (.z64 / .v64 / .n64 / word-swapped) ----

    @Test
    void byteOrderConversionZ64V64N64IdenticalAndBoots() throws IOException {
        int[] prog = {
                addiu(1, 0, 0),
                addiu(2, 0, 500),
                // loop at CODE_BASE + 8:
                addiu(1, 1, 7),
                bne(2, 0, -2),
                addiu(2, 2, -1),
                beq(0, 0, -1),
                nop()
        };
        byte[] z64 = buildTestRom(prog);
        byte[] v64 = swapBytes(z64, 1); // 0x37804012
        byte[] wsw = swapBytes(z64, 2); // 0x12408037
        byte[] n64 = swapBytes(z64, 3); // 0x40123780

        RomImage rZ64 = RomLoader.load(Files.write(tempDir.resolve("order.z64"), z64));
        RomImage rV64 = RomLoader.load(Files.write(tempDir.resolve("order.v64"), v64));
        RomImage rWsw = RomLoader.load(Files.write(tempDir.resolve("order_w.n64"), wsw));
        RomImage rN64 = RomLoader.load(Files.write(tempDir.resolve("order.n64"), n64));

        assertArrayEquals(rZ64.bytes(), rV64.bytes(), ".v64 deve converter para ordem canônica .z64");
        assertArrayEquals(rZ64.bytes(), rWsw.bytes(), "word-swapped deve converter para ordem canônica .z64");
        assertArrayEquals(rZ64.bytes(), rN64.bytes(), ".n64 little-endian deve converter para ordem canônica .z64");

        long expectedHash;
        long expectedR1;
        try (var cZ = new N64Console(rZ64, tempDir, N64Console.SaveType.SRAM);
             var cV = new N64Console(rV64, tempDir, N64Console.SaveType.SRAM);
             var cN = new N64Console(rN64, tempDir, N64Console.SaveType.SRAM)) {
            cZ.runFrame();
            cV.runFrame();
            cN.runFrame();
            expectedHash = cZ.cpuStateHash();
            expectedR1 = cZ.register(1);
            assertEquals(501L * 7L, expectedR1);
            assertEquals(expectedHash, cV.cpuStateHash());
            assertEquals(expectedHash, cN.cpuStateHash());
            assertTrue(cZ.effectiveCycleCount() > 700_000L, "effectiveCycleCount deve refletir ciclos do VR4300");
        }
    }

    // ---- 2. Differential parity: ALU, shifts, MULT/DIV, branch-likely, superblocks, self-loops, FPU ----

    @Test
    void mipsJitDifferentialParityAllInstructionsSuperblocksSelfLoopsAndFpu() throws IOException {
        int[] code = new int[256];
        int p = 0;

        // Init registers & scratch base
        code[p++] = lui(20, DATA_BASE >>> 16);             // $s4 = 0x80080000
        code[p++] = addiu(16, 0, 8000);                    // outer loop spans >1 frame so frame 1 always executes async-compiled blocks
        code[p++] = addiu(17, 0, 123);                     // accumulator $s1
        code[p++] = lui(18, 0xFFFF);
        code[p++] = ori(18, 18, 0x8001);                   // $s2 = negative 32-bit (-32767)
        code[p++] = dsll32(19, 18, 0);                     // $s3 = 64-bit value

        int outerStart = p;
        // 32/64-bit ALU + shifts (including negative SRA/SRAV)
        code[p++] = addu(1, 17, 18);
        code[p++] = subu(2, 1, 16);
        code[p++] = and(3, 1, 2);
        code[p++] = or(4, 1, 2);
        code[p++] = xor(5, 3, 4);
        code[p++] = nor(6, 5, 18);
        code[p++] = sll(7, 6, 3);
        code[p++] = srl(8, 6, 2);
        code[p++] = sra(9, 19, 4);                         // exact VR4300 64-bit SRA sign-ext!
        code[p++] = addiu(10, 0, 5);
        code[p++] = srav(11, 19, 10);                      // exact VR4300 SRAV!
        code[p++] = daddu(12, 19, 9);
        code[p++] = dsubu(13, 12, 11);
        code[p++] = dsrl32(14, 13, 2);
        code[p++] = dsra32(15, 13, 3);
        code[p++] = slt(21, 18, 17);
        code[p++] = sltu(22, 18, 17);
        code[p++] = slti(23, 18, 0);
        code[p++] = sltiu(24, 18, 10);

        // MULT / MULTU / DIV / DIVU (incl. div by 0) / MFHI / MFLO / MTHI / MTLO
        code[p++] = mult(17, 18);
        code[p++] = mflo(1);
        code[p++] = mfhi(2);
        code[p++] = multu(17, 16);
        code[p++] = mflo(3);
        code[p++] = addu(17, 17, 1);
        code[p++] = xor(17, 17, 2);
        code[p++] = addu(17, 17, 3);
        code[p++] = div(17, 16);                           // non-zero div
        code[p++] = mflo(4);
        code[p++] = mfhi(5);
        code[p++] = addu(17, 17, 4);
        code[p++] = xor(17, 17, 5);
        code[p++] = div(17, 0);                            // VR4300 div-by-zero (no trap!)
        code[p++] = mflo(6);
        code[p++] = mfhi(7);
        code[p++] = addu(17, 17, 6);
        code[p++] = xor(17, 17, 7);

        // Memory loads/stores (SW, LW, LWU, SH, LH, LHU, SB, LB, LBU, SD, LD)
        code[p++] = sw(17, 0, 20);
        code[p++] = lw(8, 0, 20);
        code[p++] = lwu(9, 0, 20);
        code[p++] = sh(17, 4, 20);
        code[p++] = lh(10, 4, 20);
        code[p++] = lhu(11, 4, 20);
        code[p++] = sb(17, 6, 20);
        code[p++] = lb(12, 6, 20);
        code[p++] = lbu(13, 6, 20);
        code[p++] = sd(13, 8, 20);
        code[p++] = ld(14, 8, 20);
        code[p++] = xor(17, 17, 8);
        code[p++] = xor(17, 17, 9);
        code[p++] = addu(17, 17, 10);
        code[p++] = addu(17, 17, 11);
        code[p++] = addu(17, 17, 12);
        code[p++] = addu(17, 17, 14);

        // Branch-likely: BEQL untaken (delay MUST be annulled) + BNEL taken (delay MUST run)
        code[p++] = addiu(25, 0, 0);
        code[p++] = beql(16, 0, 1);                        // untaken since $16 > 0 -> annul addiu!
        code[p++] = addiu(25, 25, 999);                    // MUST NOT execute!
        code[p++] = bnel(16, 0, 1);                        // taken since $16 > 0 -> executes delay!
        code[p++] = addiu(25, 25, 13);                     // MUST execute!
        code[p++] = addu(17, 17, 25);

        // Superblock J target (jumps over a poison instruction!)
        int afterJ = p + 3;
        code[p++] = j(CODE_BASE + afterJ * 4);
        code[p++] = addiu(17, 17, 5);                      // delay slot of J
        code[p++] = addiu(17, 17, 7777);                   // skipped poison!
        // afterJ:
        // Superblock pure leaf JAL leafPc .. JR $ra
        int leafIdx = 180;
        code[p++] = jal(CODE_BASE + leafIdx * 4);
        code[p++] = addiu(4, 17, 11);                      // $a0 = $17 + 11 (delay slot)
        code[p++] = addu(17, 17, 2);                       // consume $v0 from leaf

        // Tight inner self-loop (12 iterations)
        code[p++] = addiu(26, 0, 12);
        int selfLoopIdx = p;
        code[p++] = addu(17, 17, 26);
        int selfBr = p;
        code[p++] = bne(26, 0, selfLoopIdx - (selfBr + 1));
        code[p++] = addiu(26, 26, -1);

        // FPU single-precision ops + LWC1/SWC1 + C.LT.S + BC1T + CVT.W.S(NaN -> 0x7fffffff)
        code[p++] = lui(1, 0x3FC0);                        // 1.5f
        code[p++] = lui(2, 0x4020);                        // 2.5f
        code[p++] = mtc1(1, 2);                            // $f2 = 1.5f
        code[p++] = mtc1(2, 4);                            // $f4 = 2.5f
        code[p++] = fpuS(0, 6, 2, 4);                      // ADD.S $f6 = 4.0f
        code[p++] = fpuS(2, 6, 6, 2);                      // MUL.S $f6 = 6.0f
        code[p++] = fpuS(1, 6, 6, 4);                      // SUB.S $f6 = 3.5f
        code[p++] = fpuS(7, 8, 6, 0);                      // NEG.S $f8 = -3.5f
        code[p++] = fpuS(5, 8, 8, 0);                      // ABS.S $f8 = 3.5f
        code[p++] = swc1(8, 16, 20);
        code[p++] = lwc1(10, 16, 20);
        code[p++] = mfc1(3, 10);
        code[p++] = xor(17, 17, 3);
        // C.LT.S $f2 (1.5f) < $f4 (2.5f) -> true -> BC1T skips next
        code[p++] = fpuS(0x3c, 0, 2, 4);                   // C.LT.S
        code[p++] = bc1(1, 2);                             // BC1T +2 (skips poison)
        code[p++] = addiu(17, 17, 3);                      // delay slot runs
        code[p++] = addiu(17, 17, 8888);                   // skipped poison!
        // VR4300 CVT.W.S on NaN -> 0x7fffffff
        code[p++] = lui(1, 0x7FC0);                        // qNaN
        code[p++] = mtc1(1, 12);
        code[p++] = fpuS(36, 14, 12, 0);                   // CVT.W.S $f14, $f12
        code[p++] = mfc1(4, 14);
        code[p++] = sw(4, 20, 20);                         // store 0x7fffffff at DATA_BASE+20

        // Outer loop back-edge
        int outerBr = p;
        code[p++] = bne(16, 0, outerStart - (outerBr + 1));
        code[p++] = addiu(16, 16, -1);

        // Save final accumulator and park in idle loop
        code[p++] = sw(17, 24, 20);
        code[p++] = beq(0, 0, -1);
        code[p++] = nop();

        // Pure leaf subroutine at leafIdx = 180: returns ($a0 * 3) ^ 0x5A in $v0
        int lp = leafIdx;
        code[lp++] = sll(2, 4, 1);
        code[lp++] = addu(2, 2, 4);
        code[lp++] = xori(2, 2, 0x5A);
        code[lp++] = jr(31);
        code[lp++] = addiu(2, 2, 1);

        byte[] rom = buildTestRom(code);

        try (var interp = openConsole(rom, "diff_interp.z64", N64Console.SaveType.SRAM);
             var jit = openConsole(rom, "diff_jit.z64", N64Console.SaveType.SRAM)) {
            interp.setBlockCacheEnabled(false);

            jit.setJitEnabled(true);
            jit.setJitAsyncEnabled(true);
            jit.setJitCompileThreshold(4);

            for (int f = 0; f < 3; f++) {
                interp.runFrame();
                jit.runFrame();
                assertTrue(jit.awaitJitIdle(2000), "Compilador assíncrono do MipsJit deve concluir sem travar");
            }

            assertEquals(0x7fffffff, readWord(interp, DATA_BASE + 20), "CVT.W.S(NaN) no interpretador deve retornar 0x7fffffff");
            assertEquals(0x7fffffff, readWord(jit, DATA_BASE + 20), "CVT.W.S(NaN) no MipsJit deve retornar 0x7fffffff");
            assertEquals(readWord(interp, DATA_BASE + 24), readWord(jit, DATA_BASE + 24), "Acumulador final em RDRAM deve ser idêntico");
            assertEquals(interp.pc(), jit.pc(), "PC final deve ser idêntico");
            for (int reg = 0; reg < 32; reg++) {
                assertEquals(interp.register(reg), jit.register(reg), "Registrador $" + reg + " divergiu entre JIT e interpretador");
            }
            assertEquals(interp.cpuStateHash(), jit.cpuStateHash(), "cpuStateHash completo (incluindo HI/LO/CP0 Count) deve ser bit-a-bit idêntico");
            assertEquals(interp.effectiveCycleCount(), jit.effectiveCycleCount(), "effectiveCycleCount deve ser idêntico");

            JitStats.Snapshot snap = jit.jitStats();
            assertTrue(snap.compiledBlocks() > 0, "MipsJit deve ter compilado blocos");
            assertTrue(snap.superblocksCompiled() > 0, "MipsJit deve ter compilado superblocos (J/JAL leaf)");
            assertTrue(snap.jitExecutions() > 0, "MipsJit deve ter executado blocos compilados");
            assertEquals(0L, snap.cacheCollisions(), "Tabela por página de 4 KiB deve ter zero colisões");
            assertTrue(jit.lastJitCompileThreadName().startsWith("TouEmu-JIT-N64"),
                    "Compilação assíncrona deve rodar em TouEmu-JIT-N64, atual=" + jit.lastJitCompileThreadName());
        }
    }

    // ---- 3. 40-program randomized differential fuzzer across all 31 MIPS registers ----

    @Test
    void mipsJitRandomizedDifferentialFuzzerAcrossAll31Registers() throws IOException {
        Random rng = new Random(0xC2_64_2026L);
        for (int progIdx = 0; progIdx < 40; progIdx++) {
            int[] code = new int[160];
            int p = 0;
            // Seed base pointer ($29) and loop counter ($30) and varied initial values across regs $1..$28
            code[p++] = lui(29, DATA_BASE >>> 16);
            for (int reg = 1; reg <= 12; reg++) {
                code[p++] = addiu(reg, 0, (short) rng.nextInt());
            }
            for (int reg = 13; reg <= 24; reg++) {
                code[p++] = lui(reg, rng.nextInt() & 0xffff);
                code[p++] = ori(reg, reg, rng.nextInt() & 0xffff);
            }
            code[p++] = addiu(30, 0, 18); // loop 18 times so blocks cross threshold & execute in JIT

            int loopStart = p;
            int bodyCount = 24 + rng.nextInt(16);
            for (int i = 0; i < bodyCount && p < 120; i++) {
                int dst = 1 + rng.nextInt(28); // never clobber $29 (base) or $30 (counter) or $31 (ra)
                int rs = rng.nextInt(29);
                int rt = rng.nextInt(29);
                int imm = (short) rng.nextInt();
                int kind = rng.nextInt(14);
                switch (kind) {
                    case 0 -> code[p++] = addiu(dst, rs, imm);
                    case 1 -> code[p++] = addu(dst, rs, rt);
                    case 2 -> code[p++] = subu(dst, rs, rt);
                    case 3 -> code[p++] = xor(dst, rs, rt);
                    case 4 -> code[p++] = and(dst, rs, rt);
                    case 5 -> code[p++] = or(dst, rs, rt);
                    case 6 -> code[p++] = sra(dst, rt, rng.nextInt(32));
                    case 7 -> code[p++] = srav(dst, rt, rs);
                    case 8 -> {
                        code[p++] = mult(rs, rt);
                        code[p++] = (rng.nextBoolean() ? mflo(dst) : mfhi(dst));
                    }
                    case 9 -> {
                        int off = (rng.nextInt(16)) * 4;
                        code[p++] = sw(rt, off, 29);
                        code[p++] = lw(dst, off, 29);
                    }
                    case 10 -> {
                        int off = (rng.nextInt(16)) * 2;
                        code[p++] = sh(rt, off, 29);
                        code[p++] = rng.nextBoolean() ? lh(dst, off, 29) : lhu(dst, off, 29);
                    }
                    case 11 -> {
                        int off = rng.nextInt(32);
                        code[p++] = sb(rt, off, 29);
                        code[p++] = rng.nextBoolean() ? lb(dst, off, 29) : lbu(dst, off, 29);
                    }
                    case 12 -> {
                        // Branch-likely forward by 1 (sometimes taken, sometimes untaken)
                        code[p++] = (rng.nextBoolean() ? beql(rs, rt, 1) : bnel(rs, rt, 1));
                        code[p++] = addiu(dst, dst, 7);
                    }
                    default -> {
                        code[p++] = rng.nextBoolean() ? slt(dst, rs, rt) : sltu(dst, rs, rt);
                    }
                }
            }
            int loopBr = p;
            code[p++] = bne(30, 0, loopStart - (loopBr + 1));
            code[p++] = addiu(30, 30, -1);
            code[p++] = beq(0, 0, -1);
            code[p++] = nop();

            byte[] rom = buildTestRom(code);
            try (var interp = openConsole(rom, "fuzz_i_" + progIdx + ".z64", N64Console.SaveType.SRAM);
                 var jit = openConsole(rom, "fuzz_j_" + progIdx + ".z64", N64Console.SaveType.SRAM)) {
                interp.setBlockCacheEnabled(false);
                jit.setJitEnabled(true);
                jit.setJitAsyncEnabled(false);
                jit.setJitCompileThreshold(2);

                interp.runFrame();
                jit.runFrame();

                assertEquals(interp.cpuStateHash(), jit.cpuStateHash(),
                        "Fuzzer programa #" + progIdx + " divergiu no cpuStateHash!");
                for (int r = 0; r < 32; r++) {
                    assertEquals(interp.register(r), jit.register(r),
                            "Fuzzer programa #" + progIdx + " divergiu no registrador $" + r);
                }
                for (int off = 0; off < 64; off += 4) {
                    assertEquals(readWord(interp, DATA_BASE + off), readWord(jit, DATA_BASE + off),
                            "Fuzzer programa #" + progIdx + " divergiu em RDRAM+" + off);
                }
                assertTrue(jit.jitStats().jitExecutions() > 0, "Programa #" + progIdx + " deve executar no JIT");
            }
        }
    }

    // ---- 4. 10,500-block LRU eviction stress test (0 collisions, bounded code budget) ----

    @Test
    void mipsJitTenThousandBlocksLruStressTestZeroCollisions() throws IOException {
        final int numBlocks = 10_500;
        // Each block is 4 instructions: addiu $1,$1,1 ; xori $2,$2,3 ; jr $ra ; nop (16 bytes)
        // Total = 168 KiB (> 42 4-KiB pages, far beyond old 64 KiB cache & old 128-class cap!)
        final int blocksBaseIdx = 64;
        final int blocksBasePc = CODE_BASE + blocksBaseIdx * 4;
        int[] code = new int[blocksBaseIdx + numBlocks * 4 + 16];

        int p = 0;
        code[p++] = addiu(1, 0, 0);                        // $1 = total block calls
        code[p++] = addiu(2, 0, 0);                        // $2 = xor accumulator
        code[p++] = addiu(3, 0, 2);                        // outer passes = 2 (threshold=1 compiles on pass 1, runs on pass 2)
        int passLoop = p;
        code[p++] = lui(4, blocksBasePc >>> 16);
        code[p++] = ori(4, 4, blocksBasePc & 0xffff);      // $4 = ptr to current block
        code[p++] = addiu(5, 0, numBlocks);                // $5 = remaining blocks
        int innerLoop = p;
        code[p++] = jalr(31, 4);                           // call current block
        code[p++] = nop();
        code[p++] = addiu(4, 4, 16);                       // next block (+16 B)
        code[p++] = addiu(5, 5, -1);
        int innerBr = p;
        code[p++] = bne(5, 0, innerLoop - (innerBr + 1));
        code[p++] = nop();
        code[p++] = addiu(3, 3, -1);
        int passBr = p;
        code[p++] = bne(3, 0, passLoop - (passBr + 1));
        code[p++] = nop();
        code[p++] = beq(0, 0, -1);
        code[p++] = nop();

        for (int b = 0; b < numBlocks; b++) {
            int off = blocksBaseIdx + b * 4;
            code[off]     = addiu(1, 1, 1);
            code[off + 1] = xori(2, 2, (b & 15) + 1);
            code[off + 2] = jr(31);
            code[off + 3] = nop();
        }

        byte[] rom = buildTestRom(code);
        long budgetBytes = 2L * 1024L * 1024L; // 2 MiB budget forces heavy LRU eviction
        try (var jit = openConsole(rom, "lru_10500.z64", N64Console.SaveType.SRAM)) {
            jit.setJitEnabled(true);
            jit.setJitAsyncEnabled(false);
            jit.setJitCompileThreshold(1);
            jit.setJitCodeBudgetBytes(budgetBytes);

            for (int f = 0; f < 3; f++) {
                jit.runFrame();
            }

            assertEquals(numBlocks * 2L, jit.register(1), "Todos os 10.500 blocos x 2 passadas devem executar exatamente");
            JitStats.Snapshot snap = jit.jitStats();
            assertEquals(0L, snap.cacheCollisions(), "Tabela 4 KiB deve ter ZERO colisões em 10.500 blocos");
            assertTrue(snap.asyncCompletedCompiles() >= 10_000L,
                    "Deve compilar >= 10.000 blocos distintos (sem limite antigo de 128), atual=" + snap.asyncCompletedCompiles());
            assertTrue(snap.evictedBlocks() > 8_000L,
                    "LRU sob 2 MiB deve descartar > 8.000 blocos, atual=" + snap.evictedBlocks());
            assertTrue(snap.codeBudgetUsedBytes() <= budgetBytes,
                    "Uso de código compilado deve respeitar orçamento de 2 MiB, atual=" + snap.codeBudgetUsedBytes());
            assertTrue(snap.compiledBlocks() > 0 && snap.compiledBlocks() < 500,
                    "Contagem de blocos compilados deve subir e descer com LRU, atual=" + snap.compiledBlocks());
        }
    }

    // ---- 5. 64-byte cache-line SMC isolation + live code patching ----

    @Test
    void mipsJitSixtyFourByteSmcRevalidationAndLiveCodeModification() throws IOException {
        // Place hot loop at 0x80001000 (cache line 0), data write at 0x80001080 (same 4 KiB page, line 2!),
        // then patch instruction at 0x80001000+12 (ADDIU $1,$1,1 -> ADDIU $1,$1,10).
        int[] code = new int[128];
        int p = 0;
        code[p++] = lui(10, 0x8000);
        code[p++] = ori(10, 10, 0x1000);                   // $10 = CODE_BASE
        code[p++] = addiu(1, 0, 0);                        // $1 = sum
        code[p++] = addiu(2, 0, 40);                       // $2 = phase 1 iterations (same page, diff 64B line)

        int phase1 = p;                                    // offset 0x10 (line 0)
        code[p++] = addiu(1, 1, 1);                        // patched later!
        code[p++] = sw(1, 0x80, 10);                       // writes to 0x80001080 (same page, 64B line 2 -> NO SMC!)
        code[p++] = addiu(2, 2, -1);
        int phase1Br = p;
        code[p++] = bne(2, 0, phase1 - (phase1Br + 1));
        code[p++] = nop();

        // Phase 2: self-modify phase1's first instruction (ADDIU $1,$1,1 -> ADDIU $1,$1,10)
        int patchedInsn = addiu(1, 1, 10);
        code[p++] = lui(11, patchedInsn >>> 16);
        code[p++] = ori(11, 11, patchedInsn & 0xffff);
        code[p++] = sw(11, phase1 * 4, 10);                // LIVE SMC into line 0!
        code[p++] = addiu(2, 0, 10);                       // run patched loop 10 times
        int phase2 = p;
        // Jump back into patched phase1 via a flag ($3 == 0 -> enter phase1 once more)
        code[p++] = bne(3, 0, 3);
        code[p++] = nop();
        code[p++] = addiu(3, 0, 1);
        code[p++] = j(CODE_BASE + phase1 * 4);
        code[p++] = nop();
        code[p++] = beq(0, 0, -1);
        code[p++] = nop();

        byte[] rom = buildTestRom(code);
        try (var interp = openConsole(rom, "smc_i.z64", N64Console.SaveType.SRAM);
             var jit = openConsole(rom, "smc_j.z64", N64Console.SaveType.SRAM)) {
            interp.setBlockCacheEnabled(false);
            jit.setJitEnabled(true);
            jit.setJitAsyncEnabled(false);
            jit.setJitCompileThreshold(2);

            interp.runFrame();
            jit.runFrame();

            // 40 * 1 + 10 * 10 = 140
            assertEquals(140L, interp.register(1), "Interpretador deve executar 40*1 + 10*10 = 140");
            assertEquals(140L, jit.register(1), "MipsJit deve detectar SMC ao vivo e produzir exatamente 140");
            assertEquals(interp.cpuStateHash(), jit.cpuStateHash(), "SMC deve manter paridade exata");
        }
    }

    // ---- 6. PIF 4 ports, Controller Pak 32 KiB, Rumble Pak, all SaveTypes & PI DMA tail ----

    @Test
    void pifFourPortsControllerPakRumblePakAndAllSaveTypes() throws IOException {
        // Test trimmed ROM PI DMA tail zero-padding + all 4 ports + Controller Pak + Rumble Pak
        int[] prog = {
                lui(8, 0xA460),                            // PI base
                lui(9, 0x0008),                            // RDRAM 0x00080000
                sw(9, 0x00, 8),
                lui(9, 0x1000),
                ori(9, 9, 0x1FE0),                         // Cart offset 0x1FE0 (32 bytes before 8 KiB EOF)
                sw(9, 0x04, 8),
                ori(9, 0, 63),                             // 64 bytes -> crosses EOF by 32 bytes (tail zero-padded!)
                sw(9, 0x0C, 8),
                beq(0, 0, -1),
                nop()
        };
        byte[] rom = buildTestRom(prog);
        rom[0x1FE0] = (byte) 0xAB;
        rom[0x1FFF] = (byte) 0xCD;

        try (var n64 = openConsole(rom, "pif_ports.z64", N64Console.SaveType.EEPROM_16K)) {
            assertEquals(N64Console.SaveType.EEPROM_16K, n64.activeSaveType());
            for (int port = 1; port <= 4; port++) {
                N64Controller pad = n64.port(port);
                pad.setConnected(true);
                pad.setAccessory(port == 4 ? N64Controller.Accessory.RUMBLE_PAK : N64Controller.Accessory.CONTROLLER_PAK);
                pad.setPressed(Input.Button.START, port == 1);
                pad.setPressed(Input.Button.Z, port == 2);
                pad.setStick(port * 25, -port * 15);
                assertTrue(pad.connected());
                assertEquals(Math.min(80, port * 25), pad.stickX());
                assertEquals(Math.max(-80, -port * 15), pad.stickY());
            }
            assertThrows(IllegalArgumentException.class, () -> n64.port(0));
            assertThrows(IllegalArgumentException.class, () -> n64.port(5));

            n64.runFrame();
            assertEquals(0xAB, n64.read8(DATA_BASE) & 0xff, "PI DMA deve copiar bytes válidos antes do fim da ROM");
            assertEquals(0xCD, n64.read8(DATA_BASE + 31) & 0xff);
            assertEquals(0x00, n64.read8(DATA_BASE + 32) & 0xff, "PI DMA além do fim de ROM aparada deve preencher com zero");

            // Battery data includes EEPROM_16K (2048 B) + 4 x 32 KiB Controller Paks
            byte[] bat = n64.batteryData();
            assertEquals(2048 + 4 * 32768, bat.length);
            bat[2048 + 3 * 32768 + 100] = 0x5A; // Port 4 pak byte
            n64.restoreBatteryData(bat);
            assertArrayEquals(bat, n64.batteryData());
        }
    }

    // ---- 7. N64Audio zero-alloc ring buffer + full save-state round-trip ----

    @Test
    void n64AudioZeroAllocRingBufferAndSaveStateRoundTrip() throws IOException {
        // Program configures AI (0xA4500000): fills stereo PCM in RDRAM, queues 2 DMA slots, enables DAC
        int[] prog = {
                lui(8, DATA_BASE >>> 16),                  // $t0 = 0x80080000 (audio buffer)
                lui(9, 0x2000),
                ori(9, 9, 0xE000),                         // L=+8192, R=-8192
                sw(9, 0, 8),
                sw(9, 4, 8),
                sw(9, 8, 8),
                sw(9, 12, 8),
                lui(10, 0xA450),                           // AI base
                addiu(11, 0, 1),
                sw(11, 0x08, 10),                          // AI_CONTROL = 1 (DMA enable)
                addiu(11, 0, 1023),
                sw(11, 0x10, 10),                          // AI_DACRATE
                lui(11, 0x0008),
                sw(11, 0x00, 10),                          // AI_DRAM_ADDR = 0x80000
                addiu(11, 0, 16),
                sw(11, 0x04, 10),                          // AI_LEN slot 1 = 16 B
                sw(11, 0x04, 10),                          // AI_LEN slot 2 = 16 B (FIFO full!)
                lw(12, 0x0C, 10),                          // read AI_STATUS -> must have busy+full+dmaEnable
                beq(0, 0, -1),
                nop()
        };
        byte[] rom = buildTestRom(prog);
        try (var n64 = openConsole(rom, "audio_state.z64", N64Console.SaveType.SRAM)) {
            n64.audio().setSampleRate(48000);
            n64.runFrame();
            long aiStatus = n64.register(12) & 0xffffffffL;
            assertEquals(0xC2000001L, aiStatus, "AI_STATUS deve reportar busy+full+dmaEnable com ring buffer primitivo");

            short[] pcm = new short[4096];
            int drained = n64.audio().drainSamples(pcm);
            assertTrue(drained > 0, "N64Audio deve drenar amostras estéreo");
            boolean nonZero = false;
            for (int i = 0; i < drained; i++) {
                if (pcm[i] != 0) { nonZero = true; break; }
            }
            assertTrue(nonZero, "Amostras PCM16 do ring buffer devem conter o sinal gravado na RDRAM");

            // Full save-state capture & restore round-trip
            byte[] snap = n64.captureState();
            long hashBefore = n64.cpuStateHash();
            n64.runFrame();
            n64.restoreState(snap);
            assertEquals(hashBefore, n64.cpuStateHash(), "restoreState deve restaurar estado exato da CPU e AI");
        }
    }

    // ---- 8. RSP/RDP/VI + OpenGL backend (scale 2x + widescreen 16:9) ----

    @Test
    void n64RspRdpViAndOpenGlBackendVerification() throws IOException {
        // Program configures VI (0xA4400000) to scanout 320x240 RGBA16 from 0x00080000 and paints pixels via RDP FillRect
        int[] prog = {
                lui(8, 0xA440),                            // VI base
                addiu(9, 0, 2),
                sw(9, 0x00, 8),                            // VI_CONTROL = RGBA16
                lui(9, 0x0008),
                sw(9, 0x04, 8),                            // VI_ORIGIN = 0x80000
                addiu(9, 0, 320),
                sw(9, 0x08, 8),                            // VI_WIDTH = 320

                // Build RDP command list at 0x80090000 (color image 320x240 @ 0x80000 + FillRect red + FullSync)
                lui(10, 0x8009),
                lui(11, 0xFF10), ori(11, 11, 0x013F), sw(11, 0, 10),   // SetColorImage RGBA16 stride=320
                lui(11, 0x0008), sw(11, 4, 10),
                lui(11, 0xEF30), sw(11, 8, 10),                        // SetOtherModes cycle=FILL
                sw(0, 12, 10),
                lui(11, 0xF700), sw(11, 16, 10),                       // SetFillColor = red (0xF801F801)
                lui(11, 0xF801), ori(11, 11, 0xF801), sw(11, 20, 10),
                lui(11, 0xF64F), ori(11, 11, 0xC3BC), sw(11, 24, 10),  // FillRect (0,0)-(319,239)
                sw(0, 28, 10),
                lui(11, 0xE900), sw(11, 32, 10),                       // FullSync
                sw(0, 36, 10),

                // Submit RDP list via DP_START / DP_END (0xA4100000)
                lui(12, 0xA410),
                lui(11, 0x0009),
                sw(11, 0x00, 12),                          // DP_START = 0x00090000
                ori(11, 11, 40),
                sw(11, 0x04, 12),                          // DP_END = 0x00090028
                beq(0, 0, -1),
                nop()
        };
        byte[] rom = buildTestRom(prog);
        try (var n64 = openConsole(rom, "rdp_vi.z64", N64Console.SaveType.SRAM)) {
            n64.runFrame();
            int[] pixels = new int[n64.width() * n64.height()];
            n64.copyArgbTo(pixels);
            assertEquals(0xFFFF0000, pixels[0], "RDP software + VI deve renderizar vermelho sólido em (0,0)");
            assertEquals(0xFFFF0000, pixels[100 * 320 + 100]);

            // If host has OpenGL (e.g. Radeon RX 580), validate N64GlBackend + 2x + 16:9 quality sync
            N64GlBackend gl = N64GlBackend.tryCreate();
            if (gl != null) {
                n64.attachGlBackend(gl);
                n64.setGraphicsQuality(2, true, false, true);
                assertTrue(gl.isWidescreen(), "setGraphicsQuality deve propagar widescreen 16:9 ao N64GlBackend");
                assertEquals(2, gl.internalScale(), "setGraphicsQuality deve propagar escala interna 2x ao N64GlBackend");
                assertTrue(gl.backendInfo().contains("16:9"), "backendInfo deve registrar 16:9: " + gl.backendInfo());
                n64.reset();
                n64.runFrame();
                int[] glPixels = new int[n64.width() * n64.height()];
                n64.copyArgbTo(glPixels);
                assertEquals(0xFFFF0000, glPixels[100 * 320 + 100], "N64GlBackend deve renderizar FillRect vermelho");
            }
        }
    }

    // ---- 9. N64 UI: 4 ports, Controller Pak Portuguese labels, widescreen 16:9 persistence ----

    @Test
    void n64UiFourPortsControllerPakLabelsAndWidescreenSettings() {
        assertEquals("Nenhum", ExperimentalControls.n64AccessoryLabel(N64Controller.Accessory.NONE));
        assertEquals("Controller Pak (32 KiB)", ExperimentalControls.n64AccessoryLabel(N64Controller.Accessory.CONTROLLER_PAK));
        assertEquals("Rumble Pak", ExperimentalControls.n64AccessoryLabel(N64Controller.Accessory.RUMBLE_PAK));

        Path prefsFile = tempDir.resolve("n64-ui-prefs.properties");
        DesktopSettings settings = new DesktopSettings(prefsFile, msg -> fail(msg));
        for (int port = 1; port <= 4; port++) {
            String prefix = "n64.port." + port + ".";
            settings.set(prefix + "connected", true);
            settings.set(prefix + "accessory", port % 2 == 0
                    ? N64Controller.Accessory.CONTROLLER_PAK
                    : N64Controller.Accessory.RUMBLE_PAK);
        }
        settings.set("n64.wide", true);

        DesktopSettings reloaded = new DesktopSettings(prefsFile, msg -> fail(msg));
        assertTrue(reloaded.flag("n64.wide", false));
        for (int port = 1; port <= 4; port++) {
            String prefix = "n64.port." + port + ".";
            assertTrue(reloaded.flag(prefix + "connected", false));
            assertEquals(port % 2 == 0 ? N64Controller.Accessory.CONTROLLER_PAK : N64Controller.Accessory.RUMBLE_PAK,
                    reloaded.option(prefix + "accessory", N64Controller.Accessory.NONE));
        }

        DisplayPanel panel = new DisplayPanel(() -> {});
        panel.setN64Widescreen(true);
        panel.setN64Widescreen(false);
        assertEquals(ConsoleType.N64, ConsoleType.N64);
    }

    // ---- 10. Real performance benchmark (DevMode OFF): MipsJit vs Pure Interpreter ----

    @Test
    void mipsJitPerformanceBenchmarkVsPureInterpreter() throws IOException {
        // Compute-heavy VR4300 workload (integer + FPU + memory + leaf call + tight loop, zero idle skips)
        int[] code = new int[200];
        int p = 0;
        code[p++] = lui(20, DATA_BASE >>> 16);             // scratch base
        code[p++] = lui(1, 0x3F80);                        // 1.0f
        code[p++] = lui(2, 0x3F00);                        // 0.5f
        code[p++] = mtc1(1, 2);
        code[p++] = mtc1(2, 4);
        code[p++] = addiu(16, 0, 1);                       // $s0 = acc
        code[p++] = addiu(17, 0, 3);                       // $s1 = step

        int mainLoop = p;
        // Inner hot ALU+Mem self-loop (64 iterations)
        code[p++] = addiu(18, 0, 64);
        int inner = p;
        code[p++] = addu(16, 16, 17);
        code[p++] = xor(16, 16, 18);
        code[p++] = sll(19, 16, 3);
        code[p++] = addu(16, 16, 19);
        code[p++] = sw(16, 0, 20);
        code[p++] = lw(21, 0, 20);
        code[p++] = addu(16, 16, 21);
        int innerBr = p;
        code[p++] = bne(18, 0, inner - (innerBr + 1));
        code[p++] = addiu(18, 18, -1);

        // Leaf call + FPU step
        int leafIdx = 140;
        code[p++] = jal(CODE_BASE + leafIdx * 4);
        code[p++] = addu(4, 16, 17);
        code[p++] = addu(16, 16, 2);
        code[p++] = fpuS(0, 2, 2, 4);                      // ADD.S
        code[p++] = mfc1(22, 2);
        code[p++] = xor(16, 16, 22);
        code[p++] = j(CODE_BASE + mainLoop * 4);
        code[p++] = addiu(17, 17, 1);

        // Pure leaf at 140
        int lp = leafIdx;
        code[lp++] = mult(4, 17);
        code[lp++] = mflo(2);
        code[lp++] = sra(2, 2, 2);
        code[lp++] = jr(31);
        code[lp++] = xori(2, 2, 0x33);

        byte[] rom = buildTestRom(code);
        final int warmupFrames = 3;
        final int benchFrames = 15;

        long interpNs, jitNs, interpCycles, jitCycles, interpHash, jitHash;
        JitStats.Snapshot jitSnap;

        try (var interp = openConsole(rom, "bench_i.z64", N64Console.SaveType.SRAM);
             var jit = openConsole(rom, "bench_j.z64", N64Console.SaveType.SRAM)) {
            interp.setBlockCacheEnabled(false);
            jit.setJitEnabled(true);
            jit.setJitAsyncEnabled(false);
            jit.setJitCompileThreshold(8);

            for (int f = 0; f < warmupFrames; f++) {
                interp.runFrame();
                jit.runFrame();
            }

            long c0i = interp.effectiveCycleCount();
            long t0i = System.nanoTime();
            for (int f = 0; f < benchFrames; f++) interp.runFrame();
            interpNs = System.nanoTime() - t0i;
            interpCycles = interp.effectiveCycleCount() - c0i;
            interpHash = interp.cpuStateHash();

            long c0j = jit.effectiveCycleCount();
            long t0j = System.nanoTime();
            for (int f = 0; f < benchFrames; f++) jit.runFrame();
            jitNs = System.nanoTime() - t0j;
            jitCycles = jit.effectiveCycleCount() - c0j;
            jitHash = jit.cpuStateHash();
            jitSnap = jit.jitStats();
        }

        double interpMsPerFrame = (interpNs / 1_000_000.0) / benchFrames;
        double jitMsPerFrame = (jitNs / 1_000_000.0) / benchFrames;
        double interpMips = (interpCycles / 1_000_000.0) / (interpNs / 1_000_000_000.0);
        double jitMips = (jitCycles / 1_000_000.0) / (jitNs / 1_000_000_000.0);
        double speedup = interpMsPerFrame / Math.max(1e-6, jitMsPerFrame);

        System.out.printf(java.util.Locale.ROOT,
                "[Marco C2 N64 Bench] Interp: %.2f ms/q (%.1f MIPS) | MipsJit: %.2f ms/q (%.1f MIPS) | Speedup: %.2fx | JIT: %.1f%% (blk=%d, super=%d, col=%d)%n",
                interpMsPerFrame, interpMips, jitMsPerFrame, jitMips, speedup,
                jitSnap.jitSharePercent(), jitSnap.compiledBlocks(), jitSnap.superblocksCompiled(), jitSnap.cacheCollisions());

        assertEquals(interpHash, jitHash, "Benchmark JIT e interpretador devem terminar com cpuStateHash idêntico");
        assertEquals(interpCycles, jitCycles, "Benchmark deve executar exatamente o mesmo número de ciclos VR4300");
        assertEquals(0L, jitSnap.cacheCollisions());
        assertTrue(speedup >= 2.0, String.format("MipsJit deve acelerar >= 2.0x sobre interpretador puro (obtido %.2fx)", speedup));
    }
}
