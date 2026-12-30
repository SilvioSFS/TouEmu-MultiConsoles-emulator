// SPDX-License-Identifier: MIT
package org.emu.gamecube;

import org.emu.core.HleMemOpsConfig;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Safe, exact-signature HLE acceleration of hot PowerPC / Dolphin SDK memory and cache loops
 * ({@code memcpy}, {@code memset}, {@code memmove}, {@code DCFlushRange}, {@code DCStoreRange},
 * {@code DCInvalidateRange}, {@code ICInvalidateRange}, {@code DCZeroRange}).
 *
 * <p>Every recognized pattern guarantees 100% bit-exact equivalence with executing the guest
 * instructions one by one: GPRs, CTR, CR, PC, Timebase/DEC cycles, memory contents, and SMC
 * page invalidations match identically. Overlapping forward loops, non-MEM1 addresses, or
 * self-modifying ranges automatically fall back to normal JIT/interpreter execution.</p>
 */
final class GekkoHleMemOps {
    static final byte KIND_NONE            = 0;
    static final byte KIND_MEMCPY_W_UPD    = 1; // lwzu rT,4(rS); stwu rT,4(rD); bdnz
    static final byte KIND_MEMCPY_B_UPD    = 2; // lbzu rT,1(rS); stbu rT,1(rD); bdnz
    static final byte KIND_MEMMOVE_B_BACK  = 3; // lbzu rT,-1(rS); stbu rT,-1(rD); bdnz
    static final byte KIND_MEMCPY_W_ADD    = 4; // lwz rT,0(rS); stw rT,0(rD); addi +4; addi +4; bdnz
    static final byte KIND_MEMSET_W_UPD    = 5; // stwu rV,4(rD); bdnz
    static final byte KIND_MEMSET_B_UPD    = 6; // stbu rV,1(rD); bdnz
    static final byte KIND_MEMSET_W_ADD    = 7; // stw rV,0(rD); addi rD,rD,4; bdnz
    static final byte KIND_CACHE_NOP_LOOP  = 8; // dcbf|dcbst|dcbi|icbi 0,rP; addi rP,rP,32; bdnz
    static final byte KIND_CACHE_DCBZ_LOOP = 9; // dcbz 0,rP; addi rP,rP,32; bdnz

    private static final VarHandle BE_INT =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle BE_LONG =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

    private GekkoHleMemOps() { }

    /** Inspects a contiguous (non-superblock) decoded block once at decode time. */
    static byte detect(int[] insns, int len, int startPc) {
        if (len < 2 || len > 5) return KIND_NONE;
        if (!isBdnzToStart(insns[len - 1], startPc + ((len - 1) << 2), startPc)) {
            return KIND_NONE;
        }
        if (len == 2) {
            int i0 = insns[0];
            int op0 = i0 >>> 26;
            int rs = (i0 >>> 21) & 31;
            int ra = (i0 >>> 16) & 31;
            int simm = (short) (i0 & 0xFFFF);
            if (ra != 0 && ra != rs) {
                if (op0 == 37 && simm == 4) return KIND_MEMSET_W_UPD;
                if (op0 == 39 && simm == 1) return KIND_MEMSET_B_UPD;
            }
            return KIND_NONE;
        }
        if (len == 3) {
            int i0 = insns[0];
            int i1 = insns[1];
            int op0 = i0 >>> 26;
            int op1 = i1 >>> 26;
            // lwzu/stwu +4
            if (op0 == 33 && op1 == 37) {
                int rt = (i0 >>> 21) & 31;
                int rs = (i0 >>> 16) & 31;
                int sv = (i1 >>> 21) & 31;
                int rd = (i1 >>> 16) & 31;
                if (rt == sv && rs != 0 && rd != 0 && rs != rt && rd != rt && rs != rd
                        && (short) (i0 & 0xFFFF) == 4 && (short) (i1 & 0xFFFF) == 4) {
                    return KIND_MEMCPY_W_UPD;
                }
            }
            // lbzu/stbu +1 or -1
            if (op0 == 35 && op1 == 39) {
                int rt = (i0 >>> 21) & 31;
                int rs = (i0 >>> 16) & 31;
                int sv = (i1 >>> 21) & 31;
                int rd = (i1 >>> 16) & 31;
                int d0 = (short) (i0 & 0xFFFF);
                int d1 = (short) (i1 & 0xFFFF);
                if (rt == sv && rs != 0 && rd != 0 && rs != rt && rd != rt && rs != rd) {
                    if (d0 == 1 && d1 == 1) return KIND_MEMCPY_B_UPD;
                    if (d0 == -1 && d1 == -1) return KIND_MEMMOVE_B_BACK;
                }
            }
            // stw rV, 0(rD); addi rD, rD, 4; bdnz
            if (op0 == 36 && op1 == 14) {
                int rv = (i0 >>> 21) & 31;
                int rd = (i0 >>> 16) & 31;
                int ad = (i1 >>> 21) & 31;
                int aa = (i1 >>> 16) & 31;
                if (rd != 0 && rd != rv && ad == rd && aa == rd
                        && (short) (i0 & 0xFFFF) == 0 && (short) (i1 & 0xFFFF) == 4) {
                    return KIND_MEMSET_W_ADD;
                }
            }
            // Cache loops: dcbf/dcbst/dcbi/icbi/dcbz 0, rP; addi rP, rP, 32; bdnz
            if (op0 == 31 && op1 == 14 && (i0 & 1) == 0) {
                int xo = (i0 >>> 1) & 1023;
                int rA = (i0 >>> 16) & 31;
                int rB = (i0 >>> 11) & 31;
                int ad = (i1 >>> 21) & 31;
                int aa = (i1 >>> 16) & 31;
                if (rA == 0 && rB != 0 && ad == rB && aa == rB && (short) (i1 & 0xFFFF) == 32) {
                    if (xo == 1014) return KIND_CACHE_DCBZ_LOOP;
                    if (xo == 86 || xo == 54 || xo == 470 || xo == 982) return KIND_CACHE_NOP_LOOP;
                }
            }
            return KIND_NONE;
        }
        if (len == 5) {
            int i0 = insns[0], i1 = insns[1], i2 = insns[2], i3 = insns[3];
            if ((i0 >>> 26) == 32 && (i1 >>> 26) == 36 && (i2 >>> 26) == 14 && (i3 >>> 26) == 14) {
                int rt = (i0 >>> 21) & 31, rs = (i0 >>> 16) & 31;
                int sv = (i1 >>> 21) & 31, rd = (i1 >>> 16) & 31;
                int a1d = (i2 >>> 21) & 31, a1a = (i2 >>> 16) & 31;
                int a2d = (i3 >>> 21) & 31, a2a = (i3 >>> 16) & 31;
                if (rt == sv && rs != 0 && rd != 0 && rs != rt && rd != rt && rs != rd
                        && (short) (i0 & 0xFFFF) == 0 && (short) (i1 & 0xFFFF) == 0
                        && (short) (i2 & 0xFFFF) == 4 && (short) (i3 & 0xFFFF) == 4
                        && a1d == a1a && a2d == a2a
                        && ((a1d == rs && a2d == rd) || (a1d == rd && a2d == rs))) {
                    return KIND_MEMCPY_W_ADD;
                }
            }
        }
        return KIND_NONE;
    }

    private static boolean isBdnzToStart(int insn, int branchPc, int startPc) {
        if ((insn >>> 26) != 16) return false;
        if ((insn & 3) != 0) return false; // require AA=0, LK=0
        int bo = (insn >>> 21) & 31;
        if ((bo & 0x1E) != 16) return false; // decrement CTR, branch if CTR != 0 (unconditional on CR)
        int bd = (short) (insn & 0xFFFC);
        return branchPc + bd == startPc;
    }

    /**
     * Attempts to execute a recognized memory/cache loop in bulk.
     *
     * @return number of guest instructions executed (always {@code <= safeBudget}), or {@code 0}
     *         to fall back cleanly to normal block execution.
     */
    static int tryExecute(GekkoJit.CachedBlock block, GekkoCpu cpu, int[] gpr, GameCubeMemory mem, int safeBudget) {
        byte kind = block.hleKind;
        if (kind == KIND_NONE || !HleMemOpsConfig.isEnabled()) return 0;
        int len = block.length;
        int maxIters = safeBudget / len;
        if (maxIters <= 1) return 0;

        int ctr = cpu.ctr();
        long totalIters = (ctr == 0) ? 0x1_0000_0000L : Integer.toUnsignedLong(ctr);
        int k = (int) Math.min(totalIters, (long) maxIters);
        if (k <= 1) return 0;

        int startPc = block.startPc;
        int loopPhysStart = mem.toMem1Phys(startPc);
        int loopPhysEnd = loopPhysStart + (len << 2);
        byte[] mem1 = mem.rawMem1();

        return switch (kind) {
            case KIND_MEMCPY_W_UPD -> execMemcpyForward(block, cpu, gpr, mem, mem1, k, 4, true, loopPhysStart, loopPhysEnd);
            case KIND_MEMCPY_B_UPD -> execMemcpyForward(block, cpu, gpr, mem, mem1, k, 1, true, loopPhysStart, loopPhysEnd);
            case KIND_MEMCPY_W_ADD -> execMemcpyForward(block, cpu, gpr, mem, mem1, k, 4, false, loopPhysStart, loopPhysEnd);
            case KIND_MEMMOVE_B_BACK -> execMemmoveBackward(block, cpu, gpr, mem, mem1, k, loopPhysStart, loopPhysEnd);
            case KIND_MEMSET_W_UPD -> execMemset(block, cpu, gpr, mem, mem1, k, 4, true, loopPhysStart, loopPhysEnd);
            case KIND_MEMSET_B_UPD -> execMemset(block, cpu, gpr, mem, mem1, k, 1, true, loopPhysStart, loopPhysEnd);
            case KIND_MEMSET_W_ADD -> execMemset(block, cpu, gpr, mem, mem1, k, 4, false, loopPhysStart, loopPhysEnd);
            case KIND_CACHE_NOP_LOOP -> execCacheNop(block, cpu, gpr, mem, k);
            case KIND_CACHE_DCBZ_LOOP -> execCacheDcbz(block, cpu, gpr, mem, mem1, k, loopPhysStart, loopPhysEnd);
            default -> 0;
        };
    }

    private static int execMemcpyForward(GekkoJit.CachedBlock block, GekkoCpu cpu, int[] gpr,
                                         GameCubeMemory mem, byte[] mem1, int k, int elemSize,
                                         boolean preUpdate, int loopPhysStart, int loopPhysEnd) {
        int i0 = block.insns[0];
        int i1 = block.insns[1];
        int rt = (i0 >>> 21) & 31;
        int rs = (i0 >>> 16) & 31;
        int rd = (i1 >>> 16) & 31;

        long byteLenLong = (long) k * elemSize;
        if (byteLenLong > GameCubeMemory.MEM1_SIZE) return 0;
        int byteLen = (int) byteLenLong;

        int srcBase = gpr[rs];
        int dstBase = gpr[rd];
        int srcStart = preUpdate ? (srcBase + elemSize) : srcBase;
        int dstStart = preUpdate ? (dstBase + elemSize) : dstBase;
        int srcOff = mem.toMem1Phys(srcStart);
        int dstOff = mem.toMem1Phys(dstStart);
        if (srcOff < 0 || dstOff < 0) return 0;
        if (srcOff + byteLen > GameCubeMemory.MEM1_SIZE || dstOff + byteLen > GameCubeMemory.MEM1_SIZE) return 0;
        // Guard against crossing virtual segment boundary (e.g. 0x817FFFFC + 8)
        if (((srcStart ^ (srcStart + byteLen - 1)) & 0xFE00_0000) != 0) return 0;
        if (((dstStart ^ (dstStart + byteLen - 1)) & 0xFE00_0000) != 0) return 0;
        // Guard against self-modifying the loop itself
        if (loopPhysStart >= 0 && dstOff < loopPhysEnd && dstOff + byteLen > loopPhysStart) return 0;
        // Forward sequential copy matches System.arraycopy unless dst overlaps inside (src, src+len)
        if (dstOff > srcOff && dstOff < srcOff + byteLen) return 0;

        int lastLoaded = elemSize == 4
                ? (int) BE_INT.get(mem1, srcOff + byteLen - 4)
                : (mem1[srcOff + byteLen - 1] & 0xFF);
        System.arraycopy(mem1, srcOff, mem1, dstOff, byteLen);
        mem.notifyBulkMem1Write(dstOff, byteLen);

        gpr[rt] = lastLoaded;
        gpr[rs] = srcBase + byteLen;
        gpr[rd] = dstBase + byteLen;
        int newCtr = cpu.ctr() - k;
        cpu.setCtr(newCtr);
        cpu.setPc(newCtr == 0 ? (block.startPc + (block.length << 2)) : block.startPc);
        int insnsRan = k * block.length;
        cpu.accountBlockCycles(insnsRan);
        HleMemOpsConfig.recordGcMemOp(byteLen);
        return insnsRan;
    }

    private static int execMemmoveBackward(GekkoJit.CachedBlock block, GekkoCpu cpu, int[] gpr,
                                           GameCubeMemory mem, byte[] mem1, int k,
                                           int loopPhysStart, int loopPhysEnd) {
        int i0 = block.insns[0];
        int i1 = block.insns[1];
        int rt = (i0 >>> 21) & 31;
        int rs = (i0 >>> 16) & 31;
        int rd = (i1 >>> 16) & 31;
        if (k > GameCubeMemory.MEM1_SIZE) return 0;

        int srcBase = gpr[rs];
        int dstBase = gpr[rd];
        int srcLow = srcBase - k;
        int dstLow = dstBase - k;
        int srcOff = mem.toMem1Phys(srcLow);
        int dstOff = mem.toMem1Phys(dstLow);
        if (srcOff < 0 || dstOff < 0) return 0;
        if (srcOff + k > GameCubeMemory.MEM1_SIZE || dstOff + k > GameCubeMemory.MEM1_SIZE) return 0;
        if (((srcLow ^ (srcBase - 1)) & 0xFE00_0000) != 0) return 0;
        if (((dstLow ^ (dstBase - 1)) & 0xFE00_0000) != 0) return 0;
        if (loopPhysStart >= 0 && dstOff < loopPhysEnd && dstOff + k > loopPhysStart) return 0;
        // Backward sequential copy matches System.arraycopy unless dst < src < dst + k
        if (dstOff < srcOff && srcOff < dstOff + k) return 0;

        int lastLoaded = mem1[srcOff] & 0xFF;
        System.arraycopy(mem1, srcOff, mem1, dstOff, k);
        mem.notifyBulkMem1Write(dstOff, k);

        gpr[rt] = lastLoaded;
        gpr[rs] = srcLow;
        gpr[rd] = dstLow;
        int newCtr = cpu.ctr() - k;
        cpu.setCtr(newCtr);
        cpu.setPc(newCtr == 0 ? (block.startPc + 12) : block.startPc);
        int insnsRan = k * 3;
        cpu.accountBlockCycles(insnsRan);
        HleMemOpsConfig.recordGcMemOp(k);
        return insnsRan;
    }

    private static int execMemset(GekkoJit.CachedBlock block, GekkoCpu cpu, int[] gpr,
                                  GameCubeMemory mem, byte[] mem1, int k, int elemSize,
                                  boolean preUpdate, int loopPhysStart, int loopPhysEnd) {
        int i0 = block.insns[0];
        int rv = (i0 >>> 21) & 31;
        int rd = (i0 >>> 16) & 31;

        long byteLenLong = (long) k * elemSize;
        if (byteLenLong > GameCubeMemory.MEM1_SIZE) return 0;
        int byteLen = (int) byteLenLong;

        int dstBase = gpr[rd];
        int dstStart = preUpdate ? (dstBase + elemSize) : dstBase;
        int dstOff = mem.toMem1Phys(dstStart);
        if (dstOff < 0 || dstOff + byteLen > GameCubeMemory.MEM1_SIZE) return 0;
        if (((dstStart ^ (dstStart + byteLen - 1)) & 0xFE00_0000) != 0) return 0;
        if (loopPhysStart >= 0 && dstOff < loopPhysEnd && dstOff + byteLen > loopPhysStart) return 0;

        int val = gpr[rv];
        if (elemSize == 1) {
            Arrays.fill(mem1, dstOff, dstOff + byteLen, (byte) val);
        } else {
            byte b0 = (byte) val;
            int rep = (b0 & 0xFF) * 0x0101_0101;
            if (val == rep) {
                Arrays.fill(mem1, dstOff, dstOff + byteLen, b0);
            } else {
                int p = dstOff;
                int end = dstOff + byteLen;
                long val64 = (Integer.toUnsignedLong(val) << 32) | Integer.toUnsignedLong(val);
                while (p + 8 <= end) {
                    BE_LONG.set(mem1, p, val64);
                    p += 8;
                }
                while (p < end) {
                    BE_INT.set(mem1, p, val);
                    p += 4;
                }
            }
        }
        mem.notifyBulkMem1Write(dstOff, byteLen);

        gpr[rd] = dstBase + byteLen;
        int newCtr = cpu.ctr() - k;
        cpu.setCtr(newCtr);
        cpu.setPc(newCtr == 0 ? (block.startPc + (block.length << 2)) : block.startPc);
        int insnsRan = k * block.length;
        cpu.accountBlockCycles(insnsRan);
        HleMemOpsConfig.recordGcMemOp(byteLen);
        return insnsRan;
    }

    private static int execCacheNop(GekkoJit.CachedBlock block, GekkoCpu cpu, int[] gpr,
                                    GameCubeMemory mem, int k) {
        int i0 = block.insns[0];
        int rp = (i0 >>> 11) & 31;
        int xo = (i0 >>> 1) & 1023;
        int startAddr = gpr[rp];
        long byteLen = (long) k * 32L;
        if (xo == 982 && byteLen <= GameCubeMemory.MEM1_SIZE) { // icbi
            int phys = mem.toMem1Phys(startAddr);
            if (phys >= 0) {
                int clamped = (int) Math.min(byteLen, GameCubeMemory.MEM1_SIZE - phys);
                if (clamped > 0) mem.codePages().onWriteRange(phys, clamped);
            }
        }
        gpr[rp] = startAddr + (k << 5);
        int newCtr = cpu.ctr() - k;
        cpu.setCtr(newCtr);
        cpu.setPc(newCtr == 0 ? (block.startPc + 12) : block.startPc);
        int insnsRan = k * 3;
        cpu.accountBlockCycles(insnsRan);
        HleMemOpsConfig.recordGcCacheOp(byteLen);
        return insnsRan;
    }

    private static int execCacheDcbz(GekkoJit.CachedBlock block, GekkoCpu cpu, int[] gpr,
                                     GameCubeMemory mem, byte[] mem1, int k,
                                     int loopPhysStart, int loopPhysEnd) {
        int i0 = block.insns[0];
        int rp = (i0 >>> 11) & 31;
        long byteLenLong = (long) k * 32L;
        if (byteLenLong > GameCubeMemory.MEM1_SIZE) return 0;
        int byteLen = (int) byteLenLong;

        int ptrBase = gpr[rp];
        int lineStart = ptrBase & ~31;
        int dstOff = mem.toMem1Phys(lineStart);
        if (dstOff < 0 || dstOff + byteLen > GameCubeMemory.MEM1_SIZE) return 0;
        if (((lineStart ^ (lineStart + byteLen - 1)) & 0xFE00_0000) != 0) return 0;
        if (loopPhysStart >= 0 && dstOff < loopPhysEnd && dstOff + byteLen > loopPhysStart) return 0;

        Arrays.fill(mem1, dstOff, dstOff + byteLen, (byte) 0);
        mem.notifyBulkMem1Write(dstOff, byteLen);

        gpr[rp] = ptrBase + byteLen;
        int newCtr = cpu.ctr() - k;
        cpu.setCtr(newCtr);
        cpu.setPc(newCtr == 0 ? (block.startPc + 12) : block.startPc);
        int insnsRan = k * 3;
        cpu.accountBlockCycles(insnsRan);
        HleMemOpsConfig.recordGcCacheOp(byteLen);
        return insnsRan;
    }
}
