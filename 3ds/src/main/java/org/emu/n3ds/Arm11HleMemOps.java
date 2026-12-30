// SPDX-License-Identifier: MIT
package org.emu.n3ds;

import org.emu.core.HleMemOpsConfig;

/**
 * Safe, exact-signature HLE acceleration of hot ARM11 / CTR SDK / ARMCC memory loops
 * ({@code memcpy}, {@code __aeabi_memcpy4}, {@code memset}, {@code __aeabi_memclr4}).
 *
 * <p>Every pattern matches exact ARM32 instruction encodings and updates all registers,
 * CPSR flags (N/Z/C/V from {@code SUBS}), PC, memory contents, SMC page versions, and
 * SystemTick instruction counts bit-for-bit identically to executing the loop instruction by
 * instruction. Any unmapped range, self-modifying overlap, or forward-repeating overlap falls
 * back cleanly to normal JIT/interpreter execution.</p>
 */
final class Arm11HleMemOps {
    static final byte KIND_NONE           = 0;
    static final byte KIND_MEMCPY_W       = 1; // LDR rT,[rS],#4; STR rT,[rD],#4; SUBS rN,rN,#step; B<cond>
    static final byte KIND_MEMCPY_B       = 2; // LDRB rT,[rS],#1; STRB rT,[rD],#1; SUBS rN,rN,#1; B<cond>
    static final byte KIND_MEMCPY_LDM_STM = 3; // LDMIA rS!,{regs}; STMIA rD!,{regs}; SUBS rN,rN,#step; B<cond>
    static final byte KIND_MEMSET_W       = 4; // STR rV,[rD],#4; SUBS rN,rN,#step; B<cond>
    static final byte KIND_MEMSET_B       = 5; // STRB rV,[rD],#1; SUBS rN,rN,#1; B<cond>
    static final byte KIND_MEMSET_STM     = 6; // STMIA rD!,{regs}; SUBS rN,rN,#step; B<cond>

    private Arm11HleMemOps() { }

    /** Inspects a contiguous (non-superblock) ARM32 basic block once at decode time. */
    static byte detect(int[] insns, int len, int startPc) {
        if (len != 3 && len != 4) return KIND_NONE;
        int br = insns[len - 1];
        if (!isSupportedBackBranch(br, startPc + ((len - 1) << 2), startPc)) {
            return KIND_NONE;
        }
        int subs = insns[len - 2];
        int subsReg = parseSubsImmReg(subs);
        int step = parseSubsImmVal(subs);
        if (subsReg < 0 || step <= 0) return KIND_NONE;

        if (len == 4) {
            int i0 = insns[0];
            int i1 = insns[1];
            // Word copy: LDR rT, [rS], #4; STR rT, [rD], #4
            if ((i0 & 0xFFF0_0FFF) == 0xE490_0004 && (i1 & 0xFFF0_0FFF) == 0xE480_0004) {
                int rS = (i0 >>> 16) & 15, rT = (i0 >>> 12) & 15;
                int rD = (i1 >>> 16) & 15, rV = (i1 >>> 12) & 15;
                if (rT == rV && rS != 15 && rD != 15 && rT != 15 && rS != rD && rS != rT && rD != rT
                        && subsReg != rS && subsReg != rD && subsReg != rT && (step == 1 || step == 4)) {
                    return KIND_MEMCPY_W;
                }
            }
            // Byte copy: LDRB rT, [rS], #1; STRB rT, [rD], #1
            if ((i0 & 0xFFF0_0FFF) == 0xE4D0_0001 && (i1 & 0xFFF0_0FFF) == 0xE4C0_0001) {
                int rS = (i0 >>> 16) & 15, rT = (i0 >>> 12) & 15;
                int rD = (i1 >>> 16) & 15, rV = (i1 >>> 12) & 15;
                if (rT == rV && rS != 15 && rD != 15 && rT != 15 && rS != rD && rS != rT && rD != rT
                        && subsReg != rS && subsReg != rD && subsReg != rT && step == 1) {
                    return KIND_MEMCPY_B;
                }
            }
            // Burst copy: LDMIA rS!, {regs}; STMIA rD!, {regs}
            if ((i0 & 0xFFF0_0000) == 0xE8B0_0000 && (i1 & 0xFFF0_0000) == 0xE8A0_0000) {
                int rS = (i0 >>> 16) & 15;
                int rD = (i1 >>> 16) & 15;
                int regList = i0 & 0xFFFF;
                if (regList != 0 && regList == (i1 & 0xFFFF)
                        && (regList & (1 << 15)) == 0
                        && rS != 15 && rD != 15 && rS != rD
                        && (regList & (1 << rS)) == 0 && (regList & (1 << rD)) == 0
                        && subsReg != rS && subsReg != rD && (regList & (1 << subsReg)) == 0) {
                    int chunkBytes = Integer.bitCount(regList) << 2;
                    if (step == chunkBytes || step == 1 || step == Integer.bitCount(regList)) {
                        return KIND_MEMCPY_LDM_STM;
                    }
                }
            }
            return KIND_NONE;
        }

        // len == 3: memset patterns
        int i0 = insns[0];
        if ((i0 & 0xFFF0_0FFF) == 0xE480_0004) {
            int rD = (i0 >>> 16) & 15, rV = (i0 >>> 12) & 15;
            if (rD != 15 && rV != 15 && rD != rV && subsReg != rD && subsReg != rV && (step == 1 || step == 4)) {
                return KIND_MEMSET_W;
            }
        }
        if ((i0 & 0xFFF0_0FFF) == 0xE4C0_0001) {
            int rD = (i0 >>> 16) & 15, rV = (i0 >>> 12) & 15;
            if (rD != 15 && rV != 15 && rD != rV && subsReg != rD && subsReg != rV && step == 1) {
                return KIND_MEMSET_B;
            }
        }
        if ((i0 & 0xFFF0_0000) == 0xE8A0_0000) {
            int rD = (i0 >>> 16) & 15;
            int regList = i0 & 0xFFFF;
            if (regList != 0 && (regList & (1 << 15)) == 0 && rD != 15
                    && (regList & (1 << rD)) == 0 && subsReg != rD && (regList & (1 << subsReg)) == 0) {
                int chunkBytes = Integer.bitCount(regList) << 2;
                if (step == chunkBytes || step == 1 || step == Integer.bitCount(regList)) {
                    return KIND_MEMSET_STM;
                }
            }
        }
        return KIND_NONE;
    }

    private static boolean isSupportedBackBranch(int insn, int branchPc, int startPc) {
        int cond = insn >>> 28;
        // Support BNE (1), BCS/BHS (2), BGE (10), BGT (12)
        if (cond != 1 && cond != 2 && cond != 10 && cond != 12) return false;
        if (((insn >>> 25) & 7) != 5 || (insn & (1 << 24)) != 0) return false;
        int imm24 = (insn << 8) >> 8;
        return branchPc + 8 + (imm24 << 2) == startPc;
    }

    /** Returns destination register index if {@code insn} is {@code AL SUBS rN, rN, #imm (imm > 0, no rot)} else -1. */
    private static int parseSubsImmReg(int insn) {
        if ((insn & 0xFFF0_0F00) != 0xE250_0000) return -1;
        int rn = (insn >>> 16) & 15;
        int rd = (insn >>> 12) & 15;
        if (rn != rd || rn == 15) return -1;
        int imm = insn & 0xFF;
        return imm > 0 ? rn : -1;
    }

    private static int parseSubsImmVal(int insn) {
        return insn & 0xFF;
    }

    /** Computes exact total iterations before branch is NOT taken, or -1 if unsafe/complex. */
    private static long computeTotalIterations(int rN, int step, int cond) {
        return switch (cond) {
            case 1 -> { // BNE: loops while rN != 0
                if (step == 1) yield (rN == 0) ? 0x1_0000_0000L : Integer.toUnsignedLong(rN);
                if (rN == 0 || Integer.remainderUnsigned(rN, step) != 0) yield -1L;
                yield Integer.divideUnsigned(rN, step);
            }
            case 2 -> { // BCS/BHS: loops while unsigned(prevN) >= step
                long u = Integer.toUnsignedLong(rN);
                yield (u / step) + 1L;
            }
            case 10 -> { // BGE: loops while signed(prevN - step) >= 0 (only fast-path when rN >= 0 -> no overflow)
                if (rN < 0) yield -1L;
                yield ((long) rN / step) + 1L;
            }
            case 12 -> { // BGT: loops while signed(prevN - step) > 0 (only fast-path when rN > 0 -> no overflow)
                if (rN <= 0) yield -1L;
                yield ((long) rN + step - 1L) / step;
            }
            default -> -1L;
        };
    }

    static int tryExecute(Arm11Jit.CachedBlock block, Arm11Cpu cpu, int[] r, N3dsMemory mem, int remaining) {
        byte kind = block.hleKind;
        if (kind == KIND_NONE || !HleMemOpsConfig.isEnabled()) return 0;
        int len = block.length;
        int maxIters = remaining / len;
        if (maxIters <= 1) return 0;

        int subs = block.insns[len - 2];
        int rN = (subs >>> 16) & 15;
        int step = subs & 0xFF;
        int cond = block.insns[len - 1] >>> 28;
        long totalIters = computeTotalIterations(r[rN], step, cond);
        if (totalIters <= 1L) return 0;

        int k = (int) Math.min(totalIters, (long) maxIters);
        if (k <= 1) return 0;

        int startPc = block.startPc;
        int loopEndPc = startPc + (len << 2);

        return switch (kind) {
            case KIND_MEMCPY_W -> execMemcpySimple(block, cpu, r, mem, k, totalIters, rN, step, 4, startPc, loopEndPc);
            case KIND_MEMCPY_B -> execMemcpySimple(block, cpu, r, mem, k, totalIters, rN, step, 1, startPc, loopEndPc);
            case KIND_MEMCPY_LDM_STM -> execMemcpyLdmStm(block, cpu, r, mem, k, totalIters, rN, step, startPc, loopEndPc);
            case KIND_MEMSET_W -> execMemsetSimple(block, cpu, r, mem, k, totalIters, rN, step, 4, startPc, loopEndPc);
            case KIND_MEMSET_B -> execMemsetSimple(block, cpu, r, mem, k, totalIters, rN, step, 1, startPc, loopEndPc);
            case KIND_MEMSET_STM -> execMemsetStm(block, cpu, r, mem, k, totalIters, rN, step, startPc, loopEndPc);
            default -> 0;
        };
    }

    private static boolean rangesOverlapUnsigned(int aStart, int aLen, int bStart, int bLen) {
        long a0 = Integer.toUnsignedLong(aStart);
        long a1 = a0 + aLen;
        long b0 = Integer.toUnsignedLong(bStart);
        long b1 = b0 + bLen;
        return a0 < b1 && b0 < a1;
    }

    private static boolean isUnsafeForwardOverlap(int src, int dst, int byteLen) {
        long s0 = Integer.toUnsignedLong(src);
        long d0 = Integer.toUnsignedLong(dst);
        return d0 > s0 && d0 < s0 + byteLen;
    }

    private static int execMemcpySimple(Arm11Jit.CachedBlock block, Arm11Cpu cpu, int[] r, N3dsMemory mem,
                                        int k, long totalIters, int rN, int step, int elemSize,
                                        int startPc, int loopEndPc) {
        int i0 = block.insns[0];
        int i1 = block.insns[1];
        int rS = (i0 >>> 16) & 15;
        int rT = (i0 >>> 12) & 15;
        int rD = (i1 >>> 16) & 15;

        long byteLenLong = (long) k * elemSize;
        if (byteLenLong > 16L * 1024 * 1024) return 0;
        int byteLen = (int) byteLenLong;

        int src = r[rS];
        int dst = r[rD];
        if (isUnsafeForwardOverlap(src, dst, byteLen)) return 0;
        if (rangesOverlapUnsigned(dst, byteLen, startPc, 16)) return 0;
        if (!mem.isMappedRange(src, byteLen) || !mem.isMappedRange(dst, byteLen)) return 0;

        int lastLoaded = elemSize == 4
                ? mem.fastRead32(src + byteLen - 4)
                : mem.fastRead8(src + byteLen - 1);
        mem.copyBytesFast(src, dst, byteLen);

        r[rT] = lastLoaded;
        r[rS] = src + byteLen;
        r[rD] = dst + byteLen;
        int prevN = r[rN] - (k - 1) * step;
        r[rN] = prevN - step;
        cpu.cmpHelper(prevN, step);
        r[15] = (k == totalIters) ? loopEndPc : startPc;
        int insnsRan = k * 4;
        cpu.accountBlockInstructions(insnsRan);
        HleMemOpsConfig.recordN3dsMemOp(byteLen);
        return insnsRan;
    }

    private static int execMemcpyLdmStm(Arm11Jit.CachedBlock block, Arm11Cpu cpu, int[] r, N3dsMemory mem,
                                        int k, long totalIters, int rN, int step,
                                        int startPc, int loopEndPc) {
        int i0 = block.insns[0];
        int i1 = block.insns[1];
        int rS = (i0 >>> 16) & 15;
        int rD = (i1 >>> 16) & 15;
        int regList = i0 & 0xFFFF;
        int regCount = Integer.bitCount(regList);
        int chunkBytes = regCount << 2;

        long byteLenLong = (long) k * chunkBytes;
        if (byteLenLong > 16L * 1024 * 1024) return 0;
        int byteLen = (int) byteLenLong;

        int src = r[rS];
        int dst = r[rD];
        if ((src & 3) != 0 || (dst & 3) != 0) return 0;
        if (isUnsafeForwardOverlap(src, dst, byteLen)) return 0;
        if (rangesOverlapUnsigned(dst, byteLen, startPc, 16)) return 0;
        if (!mem.isMappedRange(src, byteLen) || !mem.isMappedRange(dst, byteLen)) return 0;

        // Capture final iteration's register values BEFORE copyBytesFast in case dst < src overlaps tail
        int lastSrc = src + byteLen - chunkBytes;
        int mask = regList;
        int off = 0;
        while (mask != 0) {
            int regIdx = Integer.numberOfTrailingZeros(mask);
            r[regIdx] = mem.fastRead32(lastSrc + off);
            off += 4;
            mask &= mask - 1;
        }
        mem.copyBytesFast(src, dst, byteLen);

        r[rS] = src + byteLen;
        r[rD] = dst + byteLen;
        int prevN = r[rN] - (k - 1) * step;
        r[rN] = prevN - step;
        cpu.cmpHelper(prevN, step);
        r[15] = (k == totalIters) ? loopEndPc : startPc;
        int insnsRan = k * 4;
        cpu.accountBlockInstructions(insnsRan);
        HleMemOpsConfig.recordN3dsMemOp(byteLen);
        return insnsRan;
    }

    private static int execMemsetSimple(Arm11Jit.CachedBlock block, Arm11Cpu cpu, int[] r, N3dsMemory mem,
                                        int k, long totalIters, int rN, int step, int elemSize,
                                        int startPc, int loopEndPc) {
        int i0 = block.insns[0];
        int rD = (i0 >>> 16) & 15;
        int rV = (i0 >>> 12) & 15;

        long byteLenLong = (long) k * elemSize;
        if (byteLenLong > 16L * 1024 * 1024) return 0;
        int byteLen = (int) byteLenLong;

        int dst = r[rD];
        if (rangesOverlapUnsigned(dst, byteLen, startPc, 12)) return 0;
        if (!mem.isMappedRange(dst, byteLen)) return 0;

        mem.fillMemoryFast(dst, r[rV], byteLen, elemSize == 1 ? 3 : 2);

        r[rD] = dst + byteLen;
        int prevN = r[rN] - (k - 1) * step;
        r[rN] = prevN - step;
        cpu.cmpHelper(prevN, step);
        r[15] = (k == totalIters) ? loopEndPc : startPc;
        int insnsRan = k * 3;
        cpu.accountBlockInstructions(insnsRan);
        HleMemOpsConfig.recordN3dsMemOp(byteLen);
        return insnsRan;
    }

    private static int execMemsetStm(Arm11Jit.CachedBlock block, Arm11Cpu cpu, int[] r, N3dsMemory mem,
                                     int k, long totalIters, int rN, int step,
                                     int startPc, int loopEndPc) {
        int i0 = block.insns[0];
        int rD = (i0 >>> 16) & 15;
        int regList = i0 & 0xFFFF;
        int firstReg = Integer.numberOfTrailingZeros(regList);
        int fillVal = r[firstReg];
        int checkMask = regList & (regList - 1);
        while (checkMask != 0) {
            int regIdx = Integer.numberOfTrailingZeros(checkMask);
            if (r[regIdx] != fillVal) return 0; // non-uniform STM burst: fall back to JIT
            checkMask &= checkMask - 1;
        }

        int chunkBytes = Integer.bitCount(regList) << 2;
        long byteLenLong = (long) k * chunkBytes;
        if (byteLenLong > 16L * 1024 * 1024) return 0;
        int byteLen = (int) byteLenLong;

        int dst = r[rD];
        if ((dst & 3) != 0) return 0;
        if (rangesOverlapUnsigned(dst, byteLen, startPc, 12)) return 0;
        if (!mem.isMappedRange(dst, byteLen)) return 0;

        mem.fillMemoryFast(dst, fillVal, byteLen, 2);

        r[rD] = dst + byteLen;
        int prevN = r[rN] - (k - 1) * step;
        r[rN] = prevN - step;
        cpu.cmpHelper(prevN, step);
        r[15] = (k == totalIters) ? loopEndPc : startPc;
        int insnsRan = k * 3;
        cpu.accountBlockInstructions(insnsRan);
        HleMemOpsConfig.recordN3dsMemOp(byteLen);
        return insnsRan;
    }
}
