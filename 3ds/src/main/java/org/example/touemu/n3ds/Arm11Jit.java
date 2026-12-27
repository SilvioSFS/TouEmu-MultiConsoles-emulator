package org.example.touemu.n3ds;

import org.example.touemu.core.CodePageInvalidator;
import org.example.touemu.core.JitStats;
import org.example.touemu.core.JvmBytecodeEmitter;

import java.lang.invoke.MethodHandles;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.example.touemu.core.JvmBytecodeEmitter.*;

/**
 * Clean-room basic-block cache and JVM bytecode dynamic recompiler (JIT) for the
 * Nintendo 3DS ARM11 MPCore (ARMv6K) CPU.
 *
 * <p>Implements a two-tier design:
 * <ul>
 *   <li><b>Tier 1 (Cached Basic Blocks):</b> decodes ARM32 straight-line sequences up to 32
 *       instructions into a direct-mapped cache indexed by virtual PC, eliminating per-instruction
 *       page-table fetches on Desktop and Android.</li>
 *   <li><b>Tier 2 (JVM Bytecode JIT):</b> compiles hot blocks (hit count &ge; {@link #COMPILE_THRESHOLD})
 *       into hidden JVM classes via {@link JvmBytecodeEmitter} so HotSpot C2 emits native machine code
 *       for common ARMv6K ALU, MOVW/MOVT, CMP, LDR/STR, and B/BL sequences, delegating VFPv2/LDM/STM/
 *       conditional/rare ops to {@link Arm11Cpu#execDecodedArm(int, int)}.</li>
 *   <li><b>SMC Invalidation:</b> guarded by {@link CodePageInvalidator} on every 4 KiB page write,
 *       including mid-block stores and CRO/code-loader updates.</li>
 * </ul>
 */
final class Arm11Jit {
    static final int CACHE_SIZE = 16384;
    static final int CACHE_MASK = CACHE_SIZE - 1;
    static final int MAX_BLOCK_INSNS = 32;
    static final int COMPILE_THRESHOLD = 256;
    private static final int MAX_COMPILED_CLASSES = 512;
    private static final int MIN_JIT_BLOCK_INSNS = 3;

    private static final String CPU_CLASS = "org/example/touemu/n3ds/Arm11Cpu";
    private static final String MEM_CLASS = "org/example/touemu/n3ds/N3dsMemory";
    private static final String IFACE_CLASS = "org/example/touemu/n3ds/Arm11Jit$Block";
    private static final String METHOD_DESC = "(L" + CPU_CLASS + ";[IL" + MEM_CLASS + ";)I";
    private static final AtomicInteger CLASS_SEQ = new AtomicInteger();

    @FunctionalInterface
    interface Block {
        int run(Arm11Cpu cpu, int[] r, N3dsMemory mem);
    }

    static final class CachedBlock {
        final int startPc;
        final int length;
        final int[] insns;
        final int startPage;
        final int endPage;
        final int startVer;
        final int endVer;
        final int globalVer;
        final boolean idleCandidate;
        int hits;
        Block compiled;
        boolean compileAttempted;
        CachedBlock linkedNext;
        int linkedNextPc;
        CachedBlock linkedBranch;
        int linkedBranchPc;

        CachedBlock(int startPc, int length, int[] insns, int startPage, int endPage,
                    int startVer, int endVer, int globalVer, boolean idleCandidate) {
            this.startPc = startPc;
            this.length = length;
            this.insns = insns;
            this.startPage = startPage;
            this.endPage = endPage;
            this.startVer = startVer;
            this.endVer = endVer;
            this.globalVer = globalVer;
            this.idleCandidate = idleCandidate;
        }
    }

    private final CachedBlock[] cache = new CachedBlock[CACHE_SIZE];
    private final int[] decodeBuf = new int[MAX_BLOCK_INSNS];
    private final N3dsMemory mem;
    private final CodePageInvalidator codePages;
    private final JitStats stats = new JitStats();
    private boolean jitEnabled = JvmBytecodeEmitter.isJitSupported();
    private int compiledCount;
    private long jitExecutions;
    private long cachedInterpExecutions;

    Arm11Jit(N3dsMemory mem) {
        this.mem = mem;
        this.codePages = mem.codePages();
    }

    boolean isJitEnabled() { return jitEnabled; }
    void setJitEnabled(boolean enabled) { this.jitEnabled = enabled && JvmBytecodeEmitter.isJitSupported(); }
    int compiledBlockCount() { return compiledCount; }
    long jitExecutions() { return jitExecutions; }
    long cachedInterpExecutions() { return cachedInterpExecutions; }
    JitStats stats() { return stats; }
    JitStats.Snapshot statsSnapshot() { return stats.snapshot(compiledCount, jitExecutions, cachedInterpExecutions, codePages); }

    void clear() {
        Arrays.fill(cache, null);
        compiledCount = 0;
        stats.reset();
    }

    CachedBlock lookupLinkedOrDecode(CachedBlock prev, int startPc) {
        if (prev != null) {
            if (prev.linkedNextPc == startPc) {
                CachedBlock next = prev.linkedNext;
                if (next != null && codePages.isValid(next.startPage, next.endPage, next.startVer, next.endVer, next.globalVer)) {
                    stats.recordLinkedHit();
                    return next;
                }
                prev.linkedNext = null;
                prev.linkedNextPc = 0;
            } else if (prev.linkedBranchPc == startPc) {
                CachedBlock br = prev.linkedBranch;
                if (br != null && codePages.isValid(br.startPage, br.endPage, br.startVer, br.endVer, br.globalVer)) {
                    stats.recordLinkedHit();
                    return br;
                }
                prev.linkedBranch = null;
                prev.linkedBranchPc = 0;
            }
        }
        CachedBlock found = lookupOrDecode(startPc);
        if (prev != null && found != null) {
            if (prev.linkedNext == null) {
                prev.linkedNext = found;
                prev.linkedNextPc = startPc;
            } else if (prev.linkedNextPc != startPc) {
                prev.linkedBranch = found;
                prev.linkedBranchPc = startPc;
            }
        }
        return found;
    }

    CachedBlock lookupOrDecode(int startPc) {
        int startPage = startPc >>> CodePageInvalidator.DEFAULT_PAGE_SHIFT;
        if (startPage < 0 || startPage >= codePages.pageCount() || (startPc & 3) != 0) return null;
        int slot = (startPc >>> 2) & CACHE_MASK;
        CachedBlock entry = cache[slot];
        if (entry != null && entry.startPc == startPc
                && codePages.isValid(entry.startPage, entry.endPage, entry.startVer, entry.endVer, entry.globalVer)) {
            stats.recordHit();
            return entry;
        }
        stats.recordMiss();
        entry = decodeBlock(startPc, startPage);
        cache[slot] = entry;
        return entry;
    }

    int executeBlock(CachedBlock block, Arm11Cpu cpu, int[] r) {
        block.hits++;
        if (block.compiled != null && jitEnabled) {
            jitExecutions++;
            return block.compiled.run(cpu, r, mem);
        }
        if (jitEnabled && !block.compileAttempted && block.hits >= COMPILE_THRESHOLD
                && block.length >= MIN_JIT_BLOCK_INSNS
                && compiledCount < MAX_COMPILED_CLASSES) {
            block.compileAttempted = true;
            Block fn = compile(block);
            if (fn != null) {
                block.compiled = fn;
                compiledCount++;
                jitExecutions++;
                return fn.run(cpu, r, mem);
            }
        }
        // Tier 1 cached basic-block interpreter (also used on Android ART)
        cachedInterpExecutions++;
        int curPc = block.startPc;
        int len = block.length;
        int[] insns = block.insns;
        for (int i = 0; i < len; i++) {
            r[15] = curPc + 4;
            cpu.execDecodedArm(insns[i], curPc);
            if (i + 1 < len && !codePages.isValid(block.startPage, block.endPage,
                    block.startVer, block.endVer, block.globalVer)) {
                cpu.accountBlockInstructions(i + 1);
                return i + 1;
            }
            curPc += 4;
        }
        cpu.accountBlockInstructions(len);
        return len;
    }

    private CachedBlock decodeBlock(int startPc, int startPage) {
        int[] buf = decodeBuf;
        int len = 0;
        int pc = startPc;
        int maxAddr = codePages.pageCount() << CodePageInvalidator.DEFAULT_PAGE_SHIFT;
        while (len < MAX_BLOCK_INSNS && pc >= 0 && pc + 4 <= maxAddr) {
            int insn = mem.read32(pc);
            buf[len++] = insn;
            if (isBlockTerminator(insn)) {
                break;
            }
            pc += 4;
        }
        if (len < 2) return null;
        int endPage = (startPc + ((len - 1) << 2)) >>> CodePageInvalidator.DEFAULT_PAGE_SHIFT;
        int globalVer = codePages.globalVersion();
        int startVer = codePages.markCodePage(startPage);
        int endVer = endPage == startPage ? startVer : codePages.markCodePage(endPage);
        int[] trimmed = Arrays.copyOf(buf, len);
        boolean idleCand = isPureIdleCandidate(trimmed, len, startPc);
        return new CachedBlock(startPc, len, trimmed, startPage, endPage, startVer, endVer, globalVer, idleCand);
    }

    private static boolean isPureIdleCandidate(int[] insns, int len, int startPc) {
        if (len < 2 || len > 5) return false;
        int last = insns[len - 1];
        if (((last >>> 25) & 7) != 5 || (last & (1 << 24)) != 0) return false; // Must end with B (not BL)
        int imm24 = (last << 8) >> 8;
        int target = startPc + ((len - 1) << 2) + 8 + (imm24 << 2);
        if (target != startPc) return false;
        for (int i = 0; i < len - 1; i++) {
            int ins = insns[i];
            int op = (ins >>> 25) & 7;
            // Allow only LDR (op=2, bit 20=1) and DataProc CMP/TST/MOV/AND (op=0 or 1, not writing PC)
            if (op == 2) {
                if ((ins & (1 << 20)) == 0) return false; // STR -> not pure idle
            } else if (op == 0 || op == 1) {
                if (((ins >>> 12) & 15) == 15) return false;
            } else {
                return false;
            }
        }
        return true;
    }

    private static boolean isBlockTerminator(int insn) {
        int cond = insn >>> 28;
        if (cond == 0xF) return true; // BLX imm / unconditional special
        int op27_25 = (insn >>> 25) & 7;
        if (op27_25 == 5) return true; // B / BL
        if ((insn & 0x0F00_0000) == 0x0F00_0000) return true; // SVC
        if (op27_25 == 4) { // LDM/STM: terminates if loading PC (bit 20 = 1, bit 15 = 1)
            return (insn & (1 << 20)) != 0 && (insn & (1 << 15)) != 0;
        }
        if (op27_25 == 0) {
            if ((insn & 0x0FFF_FFD0) == 0x012F_FF10) return true; // BX / BLX reg
            if ((insn & 0x0FB0_FFF0) == 0x0120_F000) return true; // MSR reg
        }
        if (op27_25 == 1 && (insn & 0x0FB0_F000) == 0x0320_F000) return true; // MSR imm
        if (op27_25 <= 3) {
            int rd = (insn >>> 12) & 15;
            if (rd == 15) return true; // Any write to PC (LDR PC, MOV PC, SUBS PC, ...)
        }
        return false;
    }

    private static boolean mayWriteMemory(int insn) {
        int op27_25 = (insn >>> 25) & 7;
        if (op27_25 == 2 || (op27_25 == 3 && (insn & 0x10) == 0)) return (insn & (1 << 20)) == 0; // STR/STRB
        if (op27_25 == 4) return (insn & (1 << 20)) == 0; // STM
        if (op27_25 == 0 && (insn & 0x90) == 0x90) return true; // STRH/STRD/STREX/SWP
        if (op27_25 == 6) return (insn & (1 << 20)) == 0; // VSTM/VSTR
        return false;
    }

    private Block compile(CachedBlock block) {
        try {
            String className = "org/example/touemu/n3ds/Arm11Blk" + CLASS_SEQ.incrementAndGet();
            JvmBytecodeEmitter e = new JvmBytecodeEmitter(className, IFACE_CLASS, "run", METHOD_DESC);
            e.setMaxStack(12);
            e.setMaxLocals(6);
            e.setFrameLocals(
                    new int[]{ITEM_OBJECT, ITEM_OBJECT, ITEM_OBJECT, ITEM_OBJECT, ITEM_INTEGER, ITEM_INTEGER},
                    new String[]{className, CPU_CLASS, "[I", MEM_CLASS, null, null}
            );
            e.iconst(0); e.istore(4);
            e.iconst(0); e.istore(5);

            int len = block.length;
            int startPc = block.startPc;
            for (int i = 0; i < len; i++) {
                int insn = block.insns[i];
                int curPc = startPc + (i << 2);
                boolean isLast = (i == len - 1);

                // Unconditional B / BL as block terminator
                if (isLast && (insn >>> 28) == 0xE && ((insn >>> 25) & 7) == 5) {
                    int off = (insn << 8) >> 6;
                    int target = curPc + 8 + off;
                    if ((insn & (1 << 24)) != 0) {
                        e.aload(2); e.iconst(14); e.iconst(curPc + 4); e.op(OP_IASTORE);
                    }
                    e.aload(2); e.iconst(15); e.iconst(target); e.op(OP_IASTORE);
                    e.aload(1); e.iconst(len); e.invokeVirtual(CPU_CLASS, "accountBlockInstructions", "(I)V");
                    e.iconst(len);
                    e.op(OP_IRETURN);
                    return JvmBytecodeEmitter.defineAndInstantiate(MethodHandles.lookup(), e.toClassBytes(), Block.class);
                }

                if (!emitArmInsn(e, insn, curPc)) {
                    e.aload(2); e.iconst(15); e.iconst(curPc + 4); e.op(OP_IASTORE);
                    e.aload(1); e.iconst(insn); e.iconst(curPc);
                    e.invokeVirtual(CPU_CLASS, "execDecodedArm", "(II)I");
                    e.op(OP_POP);
                    if (isLast) {
                        e.aload(1); e.iconst(len); e.invokeVirtual(CPU_CLASS, "accountBlockInstructions", "(I)V");
                        e.iconst(len);
                        e.op(OP_IRETURN);
                        return JvmBytecodeEmitter.defineAndInstantiate(MethodHandles.lookup(), e.toClassBytes(), Block.class);
                    }
                }

                if (!isLast && mayWriteMemory(insn)) {
                    Label cont = e.newLabel();
                    e.aload(1);
                    e.iconst(block.startPage);
                    e.iconst(block.endPage);
                    e.iconst(block.startVer);
                    e.iconst(block.endVer);
                    e.iconst(block.globalVer);
                    e.invokeVirtual(CPU_CLASS, "isBlockValid", "(IIIII)Z");
                    e.branch(OP_IFNE, cont);
                    e.aload(2); e.iconst(15); e.iconst(curPc + 4); e.op(OP_IASTORE);
                    e.aload(1); e.iconst(i + 1); e.invokeVirtual(CPU_CLASS, "accountBlockInstructions", "(I)V");
                    e.iconst(i + 1);
                    e.op(OP_IRETURN);
                    e.bindLabel(cont);
                }
            }

            e.aload(2); e.iconst(15); e.iconst(startPc + (len << 2)); e.op(OP_IASTORE);
            e.aload(1); e.iconst(len); e.invokeVirtual(CPU_CLASS, "accountBlockInstructions", "(I)V");
            e.iconst(len);
            e.op(OP_IRETURN);
            return JvmBytecodeEmitter.defineAndInstantiate(MethodHandles.lookup(), e.toClassBytes(), Block.class);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean emitArmInsn(JvmBytecodeEmitter e, int insn, int curPc) {
        if ((insn >>> 28) != 0xE) return false; // Unconditional AL only in inline fast path
        int op27_25 = (insn >>> 25) & 7;
        int rn = (insn >>> 16) & 15;
        int rd = (insn >>> 12) & 15;

        // MOVW / MOVT
        if (op27_25 == 1) {
            if ((insn & 0x0FF0_0000) == 0x0300_0000 && rd != 15) { // MOVW
                int imm16 = ((insn >>> 4) & 0xF000) | (insn & 0xFFF);
                e.aload(2); e.iconst(rd); e.iconst(imm16); e.op(OP_IASTORE);
                return true;
            }
            if ((insn & 0x0FF0_0000) == 0x0340_0000 && rd != 15) { // MOVT
                int imm16 = ((insn >>> 4) & 0xF000) | (insn & 0xFFF);
                e.aload(2); e.iconst(rd);
                e.aload(2); e.iconst(rd); e.op(OP_IALOAD);
                e.iconst(0xFFFF); e.op(OP_IAND);
                e.iconst(imm16 << 16); e.op(OP_IOR);
                e.op(OP_IASTORE);
                return true;
            }
            if ((insn & 0x0FB0_F000) == 0x0320_F000) return false; // MSR imm
            int aluOp = (insn >>> 21) & 15;
            boolean s = (insn & (1 << 20)) != 0;
            int imm = Integer.rotateRight(insn & 0xFF, ((insn >>> 8) & 15) * 2);
            if (!s && rd != 15) {
                return emitSimpleAluImm(e, aluOp, rn, rd, imm, curPc);
            }
            if (s && aluOp == 10) { // CMP rn, #imm
                e.aload(1);
                emitLoadReg(e, rn, curPc);
                e.iconst(imm);
                e.invokeVirtual(CPU_CLASS, "cmpHelper", "(II)V");
                return true;
            }
            return false;
        }

        // Data processing register (no shift, no S, rd != 15) or CMP rn, rm
        if (op27_25 == 0 && (insn & 0x0FF0) == 0) {
            int aluOp = (insn >>> 21) & 15;
            boolean s = (insn & (1 << 20)) != 0;
            int rm = insn & 15;
            if (!s && rd != 15 && (aluOp < 8 || aluOp > 11)) {
                return emitSimpleAluReg(e, aluOp, rn, rd, rm, curPc);
            }
            if (s && aluOp == 10) { // CMP rn, rm
                e.aload(1);
                emitLoadReg(e, rn, curPc);
                emitLoadReg(e, rm, curPc);
                e.invokeVirtual(CPU_CLASS, "cmpHelper", "(II)V");
                return true;
            }
            return false;
        }

        // Pre-indexed no-writeback immediate LDR / STR / LDRB / STRB (rd != 15)
        if (op27_25 == 2 && (insn & 0x0120_0000) == 0x0100_0000 && rd != 15) {
            boolean load = (insn & (1 << 20)) != 0;
            boolean byteOp = (insn & (1 << 22)) != 0;
            boolean up = (insn & (1 << 23)) != 0;
            int off = insn & 0xFFF;
            emitLoadReg(e, rn, curPc);
            if (off != 0) {
                e.iconst(up ? off : -off);
                e.op(OP_IADD);
            }
            e.istore(4);
            if (load) {
                e.aload(2); e.iconst(rd);
                e.aload(3); e.iload(4);
                if (byteOp) {
                    e.invokeVirtual(MEM_CLASS, "read8", "(I)I");
                } else {
                    e.invokeVirtual(MEM_CLASS, "read32", "(I)I");
                }
                e.op(OP_IASTORE);
            } else {
                e.aload(3); e.iload(4);
                e.aload(2); e.iconst(rd); e.op(OP_IALOAD);
                e.invokeVirtual(MEM_CLASS, byteOp ? "write8" : "write32", "(II)V");
            }
            return true;
        }
        return false;
    }

    private static void emitLoadReg(JvmBytecodeEmitter e, int reg, int curPc) {
        if (reg == 15) {
            e.iconst(curPc + 8);
        } else {
            e.aload(2); e.iconst(reg); e.op(OP_IALOAD);
        }
    }

    private static boolean emitSimpleAluImm(JvmBytecodeEmitter e, int op, int rn, int rd, int imm, int curPc) {
        switch (op) {
            case 0 -> { e.aload(2); e.iconst(rd); emitLoadReg(e, rn, curPc); e.iconst(imm); e.op(OP_IAND); e.op(OP_IASTORE); return true; }
            case 1 -> { e.aload(2); e.iconst(rd); emitLoadReg(e, rn, curPc); e.iconst(imm); e.op(OP_IXOR); e.op(OP_IASTORE); return true; }
            case 2 -> { e.aload(2); e.iconst(rd); emitLoadReg(e, rn, curPc); e.iconst(imm); e.op(OP_ISUB); e.op(OP_IASTORE); return true; }
            case 3 -> { e.aload(2); e.iconst(rd); e.iconst(imm); emitLoadReg(e, rn, curPc); e.op(OP_ISUB); e.op(OP_IASTORE); return true; }
            case 4 -> { e.aload(2); e.iconst(rd); emitLoadReg(e, rn, curPc); e.iconst(imm); e.op(OP_IADD); e.op(OP_IASTORE); return true; }
            case 12 -> { e.aload(2); e.iconst(rd); emitLoadReg(e, rn, curPc); e.iconst(imm); e.op(OP_IOR); e.op(OP_IASTORE); return true; }
            case 13 -> { e.aload(2); e.iconst(rd); e.iconst(imm); e.op(OP_IASTORE); return true; }
            case 14 -> { e.aload(2); e.iconst(rd); emitLoadReg(e, rn, curPc); e.iconst(~imm); e.op(OP_IAND); e.op(OP_IASTORE); return true; }
            case 15 -> { e.aload(2); e.iconst(rd); e.iconst(~imm); e.op(OP_IASTORE); return true; }
            default -> { return false; }
        }
    }

    private static boolean emitSimpleAluReg(JvmBytecodeEmitter e, int op, int rn, int rd, int rm, int curPc) {
        switch (op) {
            case 0 -> { e.aload(2); e.iconst(rd); emitLoadReg(e, rn, curPc); emitLoadReg(e, rm, curPc); e.op(OP_IAND); e.op(OP_IASTORE); return true; }
            case 1 -> { e.aload(2); e.iconst(rd); emitLoadReg(e, rn, curPc); emitLoadReg(e, rm, curPc); e.op(OP_IXOR); e.op(OP_IASTORE); return true; }
            case 2 -> { e.aload(2); e.iconst(rd); emitLoadReg(e, rn, curPc); emitLoadReg(e, rm, curPc); e.op(OP_ISUB); e.op(OP_IASTORE); return true; }
            case 3 -> { e.aload(2); e.iconst(rd); emitLoadReg(e, rm, curPc); emitLoadReg(e, rn, curPc); e.op(OP_ISUB); e.op(OP_IASTORE); return true; }
            case 4 -> { e.aload(2); e.iconst(rd); emitLoadReg(e, rn, curPc); emitLoadReg(e, rm, curPc); e.op(OP_IADD); e.op(OP_IASTORE); return true; }
            case 12 -> { e.aload(2); e.iconst(rd); emitLoadReg(e, rn, curPc); emitLoadReg(e, rm, curPc); e.op(OP_IOR); e.op(OP_IASTORE); return true; }
            case 13 -> { e.aload(2); e.iconst(rd); emitLoadReg(e, rm, curPc); e.op(OP_IASTORE); return true; }
            case 14 -> { e.aload(2); e.iconst(rd); emitLoadReg(e, rn, curPc); emitLoadReg(e, rm, curPc); e.iconst(-1); e.op(OP_IXOR); e.op(OP_IAND); e.op(OP_IASTORE); return true; }
            case 15 -> { e.aload(2); e.iconst(rd); emitLoadReg(e, rm, curPc); e.iconst(-1); e.op(OP_IXOR); e.op(OP_IASTORE); return true; }
            default -> { return false; }
        }
    }
}
