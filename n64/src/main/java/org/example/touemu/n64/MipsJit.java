package org.example.touemu.n64;

import org.example.touemu.core.CodePageInvalidator;
import org.example.touemu.core.JitStats;
import org.example.touemu.core.JvmBytecodeEmitter;

import java.lang.invoke.MethodHandles;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.example.touemu.core.JvmBytecodeEmitter.*;

/**
 * Clean-room basic-block cache and JVM bytecode dynamic recompiler (JIT) for the
 * Nintendo 64 NEC VR4300 (MIPS III) CPU.
 *
 * <p>Architecture (inspired by public Mupen64Plus / ares / VR4300 documentation, written from scratch):
 * <ul>
 *   <li><b>Tier 1 (Cached Basic Blocks):</b> decodes KSEG0/KSEG1 RDRAM blocks up to 32 instructions
 *       (including branch + safe ALU/NOP delay-slot pairs) into a direct-mapped cache, avoiding
 *       repeated fetch/decode overhead on both Desktop and Android.</li>
 *   <li><b>Tier 2 (JVM Bytecode JIT):</b> compiles hot blocks (hit count &ge; {@link #COMPILE_THRESHOLD})
 *       into hidden JVM classes via {@link JvmBytecodeEmitter} so HotSpot C2 generates native machine
 *       code for 32/64-bit integer ALU, shifts, comparisons, RDRAM loads/stores, and branch+delay-slot
 *       loops, with exact VR4300 semantics (including 64-bit {@code SRA}/{@code SRAV} sign-extension,
 *       {@code r[0] == 0}, CP0 Count updates, and exact Fault/SMC handling).</li>
 *   <li><b>Self-Modifying Code (SMC):</b> every block is guarded by {@link CodePageInvalidator} on
 *       4 KiB RDRAM pages, covering CPU stores as well as PI, SI, and SP DMA transfers.</li>
 * </ul>
 */
final class MipsJit {
    static final int CACHE_SIZE = 16384;
    static final int CACHE_MASK = CACHE_SIZE - 1;
    static final int MAX_BLOCK_INSNS = 32;
    static final int COMPILE_THRESHOLD = 256;
    private static final int MAX_COMPILED_CLASSES = 128;
    private static final int MIN_JIT_BLOCK_INSNS = 3;

    private static final String CPU_CLASS = "org/example/touemu/n64/MipsCpu";
    private static final String IFACE_CLASS = "org/example/touemu/n64/MipsJit$Block";
    private static final String METHOD_DESC = "(L" + CPU_CLASS + ";[J[B)I";
    private static final AtomicInteger CLASS_SEQ = new AtomicInteger();

    @FunctionalInterface
    interface Block {
        int run(MipsCpu cpu, long[] r, byte[] rdram);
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
        final boolean hasBranchDelay;
        int hits;
        Block compiled;
        boolean compileAttempted;
        CachedBlock linkedNext;
        int linkedNextPc;
        CachedBlock linkedBranch;
        int linkedBranchPc;

        CachedBlock(int startPc, int length, int[] insns, int startPage, int endPage,
                    int startVer, int endVer, int globalVer, boolean hasBranchDelay) {
            this.startPc = startPc;
            this.length = length;
            this.insns = insns;
            this.startPage = startPage;
            this.endPage = endPage;
            this.startVer = startVer;
            this.endVer = endVer;
            this.globalVer = globalVer;
            this.hasBranchDelay = hasBranchDelay;
        }
    }

    private final CachedBlock[] cache = new CachedBlock[CACHE_SIZE];
    private final int[] profileHits = new int[CACHE_SIZE];
    private final int[] profilePc = new int[CACHE_SIZE];
    private final int[] rejectedPc = new int[CACHE_SIZE];
    private final int[] decodeBuf = new int[MAX_BLOCK_INSNS];
    private final byte[] rdram;
    private final int rdramLimit;
    private final CodePageInvalidator codePages;
    private final JitStats stats = new JitStats();
    private boolean jitEnabled = JvmBytecodeEmitter.isJitSupported();
    private int compiledCount;
    private long jitExecutions;
    private long cachedInterpExecutions;

    MipsJit(N64Memory bus) {
        this.rdram = bus.rdram();
        this.rdramLimit = rdram.length - 4;
        this.codePages = bus.codePages();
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
        Arrays.fill(profileHits, 0);
        Arrays.fill(profilePc, 0);
        Arrays.fill(rejectedPc, 0);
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
        if ((startPc & 0xc0000003) != 0x80000000) return null;
        int phys = startPc & 0x1fffffff;
        if (phys > rdramLimit) return null;
        int slot = (phys >>> 2) & CACHE_MASK;
        CachedBlock entry = cache[slot];
        if (entry != null && entry.startPc == startPc) {
            if (codePages.isValid(entry.startPage, entry.endPage, entry.startVer, entry.endVer, entry.globalVer)) {
                stats.recordHit();
                return entry;
            }
            cache[slot] = null;
            profileHits[slot] = 0;
            rejectedPc[slot] = 0;
        }
        stats.recordMiss();
        if (!jitEnabled || compiledCount >= MAX_COMPILED_CLASSES) return null;
        if (rejectedPc[slot] == startPc) return null;
        if (profilePc[slot] != startPc) {
            profilePc[slot] = startPc;
            profileHits[slot] = 1;
            return null;
        }
        int hits = ++profileHits[slot];
        if (hits < COMPILE_THRESHOLD) return null;
        entry = decodeBlock(startPc, phys);
        if (entry == null || entry.length < MIN_JIT_BLOCK_INSNS) {
            rejectedPc[slot] = startPc;
            return null;
        }
        Block fn = compile(entry);
        if (fn == null) {
            rejectedPc[slot] = startPc;
            return null;
        }
        entry.compiled = fn;
        entry.compileAttempted = true;
        compiledCount++;
        cache[slot] = entry;
        return entry;
    }

    int executeBlock(CachedBlock block, MipsCpu cpu, long[] r) {
        block.hits++;
        if (block.compiled != null && jitEnabled) {
            jitExecutions++;
            return block.compiled.run(cpu, r, rdram);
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
                return fn.run(cpu, r, rdram);
            }
        }
        // Tier 1 cached basic-block interpreter (also used on Android ART)
        cachedInterpExecutions++;
        return cpu.runCachedBlockInterpreted(block);
    }

    private CachedBlock decodeBlock(int startPc, int physStart) {
        int[] buf = decodeBuf;
        int len = 0;
        boolean hasBranchDelay = false;
        int phys = physStart;
        while (len < MAX_BLOCK_INSNS && phys <= rdramLimit) {
            int insn = (int) N64Memory.BE_INT.get(rdram, phys);
            if (isFpuOrCp0OrTrap(insn)) {
                break;
            }
            if (isBranchOrJump(insn)) {
                // Keep classic idle loop (BEQ r0, r0, -4; NOP) in MipsCpu's fast-forward detector.
                if (len == 0 && insn == 0x1000ffff && phys + 4 <= rdramLimit
                        && (int) N64Memory.BE_INT.get(rdram, phys + 4) == 0) {
                    return null;
                }
                if (isCompilableBranch(insn) && len + 2 <= MAX_BLOCK_INSNS && phys + 4 <= rdramLimit) {
                    int delay = (int) N64Memory.BE_INT.get(rdram, phys + 4);
                    if (isSafeDelaySlot(delay)) {
                        buf[len++] = insn;
                        buf[len++] = delay;
                        hasBranchDelay = true;
                    }
                }
                break;
            }
            if (!isCompilableStraightInsn(insn)) {
                break;
            }
            buf[len++] = insn;
            phys += 4;
        }
        if (len < 2) return null;
        int startPage = physStart >>> CodePageInvalidator.DEFAULT_PAGE_SHIFT;
        int endPage = (physStart + ((len - 1) << 2)) >>> CodePageInvalidator.DEFAULT_PAGE_SHIFT;
        int globalVer = codePages.globalVersion();
        int startVer = codePages.markCodePage(startPage, rdram);
        int endVer = endPage == startPage ? startVer : codePages.markCodePage(endPage, rdram);
        int[] trimmed = Arrays.copyOf(buf, len);
        return new CachedBlock(startPc, len, trimmed, startPage, endPage, startVer, endVer, globalVer, hasBranchDelay);
    }

    private static boolean isFpuOrCp0OrTrap(int insn) {
        int op = insn >>> 26;
        if (op == 16 || op == 17 || op == 47 || op == 48 || op == 49 || op == 52 || op == 53
                || op == 56 || op == 57 || op == 60 || op == 61) return true;
        if (op == 8 || op == 24) return true; // ADDI, DADDI (may trap on overflow)
        if (op == 0) {
            int fn = insn & 63;
            return fn == 12 || fn == 13 || fn == 32 || fn == 34 || fn == 44 || fn == 46
                    || (fn >= 48 && fn <= 54); // SYSCALL, BREAK, ADD, SUB, DADD, DSUB, T*
        }
        if (op == 1) {
            int rt = (insn >>> 16) & 31;
            return rt >= 8 && rt <= 14; // TGEI/TLTI/TEQI/TNEI
        }
        return false;
    }

    private static boolean isBranchOrJump(int insn) {
        int op = insn >>> 26;
        if (op >= 1 && op <= 7) return true;
        if (op >= 20 && op <= 23) return true; // BEQL/BNEL/BLEZL/BGTZL
        if (op == 0) {
            int fn = insn & 63;
            return fn == 8 || fn == 9; // JR, JALR
        }
        return false;
    }

    private static boolean isCompilableBranch(int insn) {
        int op = insn >>> 26;
        if (op == 2 || op == 3 || (op >= 4 && op <= 7)) return true; // J, JAL, BEQ, BNE, BLEZ, BGTZ
        if (op == 1) {
            int rt = (insn >>> 16) & 31;
            return rt == 0 || rt == 1 || rt == 16 || rt == 17; // BLTZ, BGEZ, BLTZAL, BGEZAL (non-likely)
        }
        if (op == 0) {
            int fn = insn & 63;
            return fn == 8 || fn == 9; // JR, JALR
        }
        return false;
    }

    private static boolean isSafeDelaySlot(int insn) {
        if (insn == 0) return true; // NOP
        int op = insn >>> 26;
        if (op == 9 || op == 10 || op == 11 || op == 12 || op == 13 || op == 14 || op == 15 || op == 25) {
            return true; // ADDIU, SLTI, SLTIU, ANDI, ORI, XORI, LUI, DADDIU
        }
        if (op == 0) {
            int fn = insn & 63;
            return fn == 0 || fn == 2 || fn == 3 || fn == 4 || fn == 6 || fn == 7
                    || fn == 15 || fn == 20 || fn == 22 || fn == 23
                    || fn == 33 || fn == 35 || fn == 36 || fn == 37 || fn == 38 || fn == 39
                    || fn == 42 || fn == 43 || fn == 45 || fn == 47
                    || fn == 56 || fn == 58 || fn == 59 || fn == 60 || fn == 62 || fn == 63;
        }
        return false;
    }

    private static boolean isCompilableStraightInsn(int insn) {
        if (isSafeDelaySlot(insn)) return true;
        int op = insn >>> 26;
        // Loads & stores
        return op == 32 || op == 33 || op == 35 || op == 36 || op == 37 || op == 39 || op == 55
                || op == 40 || op == 41 || op == 43 || op == 63;
    }

    // ---- Tier 2: JVM Bytecode Compilation ----

    private Block compile(CachedBlock block) {
        try {
            String className = "org/example/touemu/n64/MipsBlk" + CLASS_SEQ.incrementAndGet();
            JvmBytecodeEmitter e = new JvmBytecodeEmitter(className, IFACE_CLASS, "run", METHOD_DESC);
            e.setMaxStack(14);
            e.setMaxLocals(8);
            e.setFrameLocals(
                    new int[]{ITEM_OBJECT, ITEM_OBJECT, ITEM_OBJECT, ITEM_OBJECT, ITEM_INTEGER, ITEM_INTEGER, ITEM_LONG},
                    new String[]{className, CPU_CLASS, "[J", "[B", null, null, null}
            );
            // Initialize locals 4 (int), 5 (int), 6..7 (long) for uniform StackMapTable frames
            e.iconst(0); e.istore(4);
            e.iconst(0); e.istore(5);
            e.lconst(0L); e.lstore(6);

            int len = block.length;
            int startPc = block.startPc;
            int straightEnd = block.hasBranchDelay ? len - 2 : len;

            for (int i = 0; i < straightEnd; i++) {
                int insn = block.insns[i];
                int curPc = startPc + (i << 2);
                emitInsn(e, insn, curPc, i, block);
            }

            if (block.hasBranchDelay) {
                int branchIdx = len - 2;
                int branchInsn = block.insns[branchIdx];
                int delayInsn = block.insns[branchIdx + 1];
                int branchPc = startPc + (branchIdx << 2);
                emitBranchAndDelay(e, branchInsn, delayInsn, branchPc, len);
            } else {
                e.aload(1);
                e.iconst(startPc + (len << 2));
                e.iconst(len);
                e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                e.iconst(len);
                e.op(OP_IRETURN);
            }

            return JvmBytecodeEmitter.defineAndInstantiate(MethodHandles.lookup(), e.toClassBytes(), Block.class);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void emitBranchAndDelay(JvmBytecodeEmitter e, int branchInsn, int delayInsn, int branchPc, int len) {
        int op = branchInsn >>> 26;
        int rs = (branchInsn >>> 21) & 31;
        int rt = (branchInsn >>> 16) & 31;
        int simm = (short) branchInsn;
        int fallthrough = branchPc + 8;
        int relTarget = branchPc + 4 + (simm << 2);

        if (op == 2 || op == 3) { // J / JAL
            int target = ((branchPc + 4) & 0xf0000000) | ((branchInsn & 0x03ffffff) << 2);
            e.iconst(target);
            e.istore(4);
            if (op == 3) {
                e.aload(2); e.iconst(31); e.iconst(fallthrough); e.op(OP_I2L); e.op(OP_LASTORE);
            }
        } else if (op == 0) { // JR / JALR
            int fn = branchInsn & 63;
            int rd = (branchInsn >>> 11) & 31;
            emitLoadLong(e, rs);
            e.op(OP_L2I);
            e.istore(4);
            if (fn == 9 && rd != 0) {
                e.aload(2); e.iconst(rd); e.iconst(fallthrough); e.op(OP_I2L); e.op(OP_LASTORE);
            }
        } else {
            // Conditional branch: compute target into local 4 BEFORE delay slot executes
            if (op == 1 && (rt == 16 || rt == 17)) { // BLTZAL / BGEZAL
                e.aload(2); e.iconst(31); e.iconst(fallthrough); e.op(OP_I2L); e.op(OP_LASTORE);
            }
            Label taken = e.newLabel();
            Label done = e.newLabel();
            switch (op) {
                case 4 -> { // BEQ
                    emitLoadLong(e, rs); emitLoadLong(e, rt); e.op(OP_LCMP);
                    e.branch(OP_IFEQ, taken);
                }
                case 5 -> { // BNE
                    emitLoadLong(e, rs); emitLoadLong(e, rt); e.op(OP_LCMP);
                    e.branch(OP_IFNE, taken);
                }
                case 6 -> { // BLEZ
                    emitLoadLong(e, rs); e.lconst(0L); e.op(OP_LCMP);
                    e.branch(OP_IFLE, taken);
                }
                case 7 -> { // BGTZ
                    emitLoadLong(e, rs); e.lconst(0L); e.op(OP_LCMP);
                    e.branch(OP_IFGT, taken);
                }
                case 1 -> { // BLTZ/BGEZ/BLTZAL/BGEZAL
                    emitLoadLong(e, rs); e.lconst(0L); e.op(OP_LCMP);
                    e.branch((rt & 1) == 0 ? OP_IFLT : OP_IFGE, taken);
                }
                default -> throw new IllegalStateException("Unexpected branch op " + op);
            }
            e.iconst(fallthrough);
            e.istore(4);
            e.branch(OP_GOTO, done);
            e.bindLabel(taken);
            e.iconst(relTarget);
            e.istore(4);
            e.bindLabel(done);
        }

        // Execute pure ALU/NOP delay slot (cannot fault and cannot touch local 4!)
        if (delayInsn != 0) {
            emitSafeAlu(e, delayInsn);
        }

        e.aload(1);
        e.iload(4);
        e.iconst(len);
        e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
        e.iconst(len);
        e.op(OP_IRETURN);
    }

    private static void emitInsn(JvmBytecodeEmitter e, int insn, int curPc, int stepIdx, CachedBlock block) {
        if (insn == 0) return; // NOP
        int op = insn >>> 26;
        int rs = (insn >>> 21) & 31;
        int rt = (insn >>> 16) & 31;
        int simm = (short) insn;

        // Memory loads
        if (op == 32 || op == 33 || op == 35 || op == 36 || op == 37 || op == 39 || op == 55) {
            emitEffectiveAddr(e, rs, simm);
            e.istore(4);
            e.aload(1);
            e.iload(4);
            e.iconst(curPc);
            e.iconst(stepIdx);
            switch (op) {
                case 32 -> e.invokeVirtual(CPU_CLASS, "jitRead8Signed", "(III)J");
                case 36 -> e.invokeVirtual(CPU_CLASS, "jitRead8Unsigned", "(III)J");
                case 33 -> e.invokeVirtual(CPU_CLASS, "jitRead16Signed", "(III)J");
                case 37 -> e.invokeVirtual(CPU_CLASS, "jitRead16Unsigned", "(III)J");
                case 35 -> e.invokeVirtual(CPU_CLASS, "jitRead32Signed", "(III)J");
                case 39 -> e.invokeVirtual(CPU_CLASS, "jitRead32Unsigned", "(III)J");
                case 55 -> e.invokeVirtual(CPU_CLASS, "jitRead64", "(III)J");
                default -> throw new AssertionError();
            }
            if (rt == 0) {
                e.op(OP_POP2);
            } else {
                e.lstore(6);
                e.aload(2); e.iconst(rt); e.lload(6); e.op(OP_LASTORE);
            }
            return;
        }

        // Memory stores (check MMIO/SMC abort if more instructions remain in block)
        if (op == 40 || op == 41 || op == 43 || op == 63) {
            emitEffectiveAddr(e, rs, simm);
            e.istore(4);
            e.aload(1);
            e.iload(4);
            emitLoadLong(e, rt);
            e.iconst(curPc);
            e.iconst(stepIdx);
            switch (op) {
                case 40 -> e.invokeVirtual(CPU_CLASS, "jitWrite8", "(IJII)Z");
                case 41 -> e.invokeVirtual(CPU_CLASS, "jitWrite16", "(IJII)Z");
                case 43 -> e.invokeVirtual(CPU_CLASS, "jitWrite32", "(IJII)Z");
                case 63 -> e.invokeVirtual(CPU_CLASS, "jitWrite64", "(IJII)Z");
                default -> throw new AssertionError();
            }
            boolean isLast = (stepIdx == block.length - 1);
            if (isLast) {
                e.op(OP_POP);
            } else {
                Label cont = e.newLabel();
                e.branch(OP_IFEQ, cont);
                e.aload(1);
                e.iconst(curPc + 4);
                e.iconst(stepIdx + 1);
                e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                e.iconst(stepIdx + 1);
                e.op(OP_IRETURN);
                e.bindLabel(cont);
            }
            return;
        }

        emitSafeAlu(e, insn);
    }

    /** Emits pure non-faulting ALU/shift/compare instructions. Never touches local 4! */
    private static void emitSafeAlu(JvmBytecodeEmitter e, int insn) {
        if (insn == 0) return;
        int op = insn >>> 26;
        int rs = (insn >>> 21) & 31;
        int rt = (insn >>> 16) & 31;
        int rd = (insn >>> 11) & 31;
        int shift = (insn >>> 6) & 31;
        int simm = (short) insn;
        int uimm = insn & 0xffff;

        if (op != 0) {
            if (rt == 0) return;
            switch (op) {
                case 9 -> { // ADDIU: (long)((int)a + simm)
                    e.aload(2); e.iconst(rt);
                    emitLoadInt(e, rs);
                    if (simm != 0) { e.iconst(simm); e.op(OP_IADD); }
                    e.op(OP_I2L);
                    e.op(OP_LASTORE);
                }
                case 25 -> { // DADDIU: a + simm
                    e.aload(2); e.iconst(rt);
                    emitLoadLong(e, rs);
                    if (simm != 0) { e.lconst(simm); e.op(OP_LADD); }
                    e.op(OP_LASTORE);
                }
                case 15 -> { // LUI: (long)(simm << 16)
                    e.aload(2); e.iconst(rt);
                    e.lconst(simm << 16);
                    e.op(OP_LASTORE);
                }
                case 12 -> { // ANDI
                    e.aload(2); e.iconst(rt);
                    emitLoadLong(e, rs);
                    e.lconst(uimm);
                    e.op(OP_LAND);
                    e.op(OP_LASTORE);
                }
                case 13 -> { // ORI
                    e.aload(2); e.iconst(rt);
                    emitLoadLong(e, rs);
                    e.lconst(uimm);
                    e.op(OP_LOR);
                    e.op(OP_LASTORE);
                }
                case 14 -> { // XORI
                    e.aload(2); e.iconst(rt);
                    emitLoadLong(e, rs);
                    e.lconst(uimm);
                    e.op(OP_LXOR);
                    e.op(OP_LASTORE);
                }
                case 10 -> { // SLTI
                    Label lt = e.newLabel(), done = e.newLabel();
                    emitLoadLong(e, rs); e.lconst(simm); e.op(OP_LCMP);
                    e.branch(OP_IFLT, lt);
                    e.aload(2); e.iconst(rt); e.lconst(0L); e.op(OP_LASTORE);
                    e.branch(OP_GOTO, done);
                    e.bindLabel(lt);
                    e.aload(2); e.iconst(rt); e.lconst(1L); e.op(OP_LASTORE);
                    e.bindLabel(done);
                }
                case 11 -> { // SLTIU
                    Label lt = e.newLabel(), done = e.newLabel();
                    emitLoadLong(e, rs); e.lconst(simm);
                    e.invokeStatic("java/lang/Long", "compareUnsigned", "(JJ)I");
                    e.branch(OP_IFLT, lt);
                    e.aload(2); e.iconst(rt); e.lconst(0L); e.op(OP_LASTORE);
                    e.branch(OP_GOTO, done);
                    e.bindLabel(lt);
                    e.aload(2); e.iconst(rt); e.lconst(1L); e.op(OP_LASTORE);
                    e.bindLabel(done);
                }
                default -> throw new IllegalStateException("Unsupported immediate op " + op);
            }
            return;
        }

        int fn = insn & 63;
        if (fn == 15 || rd == 0) return; // SYNC or write to $zero
        switch (fn) {
            case 0 -> { // SLL: (long)((int)b << shift)
                e.aload(2); e.iconst(rd);
                emitLoadInt(e, rt);
                if (shift != 0) { e.iconst(shift); e.op(OP_ISHL); }
                e.op(OP_I2L);
                e.op(OP_LASTORE);
            }
            case 2 -> { // SRL: (long)((int)b >>> shift)
                e.aload(2); e.iconst(rd);
                emitLoadInt(e, rt);
                if (shift != 0) { e.iconst(shift); e.op(OP_IUSHR); }
                e.op(OP_I2L);
                e.op(OP_LASTORE);
            }
            case 3 -> { // SRA (exact VR4300): (long)(int)(b >> shift)
                e.aload(2); e.iconst(rd);
                emitLoadLong(e, rt);
                if (shift != 0) { e.iconst(shift); e.op(OP_LSHR); }
                e.op(OP_L2I); e.op(OP_I2L);
                e.op(OP_LASTORE);
            }
            case 4 -> { // SLLV
                e.aload(2); e.iconst(rd);
                emitLoadInt(e, rt); emitLoadInt(e, rs); e.op(OP_ISHL); e.op(OP_I2L);
                e.op(OP_LASTORE);
            }
            case 6 -> { // SRLV
                e.aload(2); e.iconst(rd);
                emitLoadInt(e, rt); emitLoadInt(e, rs); e.op(OP_IUSHR); e.op(OP_I2L);
                e.op(OP_LASTORE);
            }
            case 7 -> { // SRAV (exact VR4300): (long)(int)(b >> (a & 31))
                e.aload(2); e.iconst(rd);
                emitLoadLong(e, rt); emitLoadInt(e, rs); e.iconst(31); e.op(OP_IAND);
                e.op(OP_LSHR); e.op(OP_L2I); e.op(OP_I2L);
                e.op(OP_LASTORE);
            }
            case 20 -> { // DSLLV
                e.aload(2); e.iconst(rd);
                emitLoadLong(e, rt); emitLoadInt(e, rs); e.op(OP_LSHL);
                e.op(OP_LASTORE);
            }
            case 22 -> { // DSRLV
                e.aload(2); e.iconst(rd);
                emitLoadLong(e, rt); emitLoadInt(e, rs); e.op(OP_LUSHR);
                e.op(OP_LASTORE);
            }
            case 23 -> { // DSRAV
                e.aload(2); e.iconst(rd);
                emitLoadLong(e, rt); emitLoadInt(e, rs); e.op(OP_LSHR);
                e.op(OP_LASTORE);
            }
            case 33 -> { // ADDU
                e.aload(2); e.iconst(rd);
                emitLoadInt(e, rs); emitLoadInt(e, rt); e.op(OP_IADD); e.op(OP_I2L);
                e.op(OP_LASTORE);
            }
            case 35 -> { // SUBU
                e.aload(2); e.iconst(rd);
                emitLoadInt(e, rs); emitLoadInt(e, rt); e.op(OP_ISUB); e.op(OP_I2L);
                e.op(OP_LASTORE);
            }
            case 36 -> { // AND
                e.aload(2); e.iconst(rd);
                emitLoadLong(e, rs); emitLoadLong(e, rt); e.op(OP_LAND);
                e.op(OP_LASTORE);
            }
            case 37 -> { // OR
                e.aload(2); e.iconst(rd);
                emitLoadLong(e, rs); emitLoadLong(e, rt); e.op(OP_LOR);
                e.op(OP_LASTORE);
            }
            case 38 -> { // XOR
                e.aload(2); e.iconst(rd);
                emitLoadLong(e, rs); emitLoadLong(e, rt); e.op(OP_LXOR);
                e.op(OP_LASTORE);
            }
            case 39 -> { // NOR
                e.aload(2); e.iconst(rd);
                emitLoadLong(e, rs); emitLoadLong(e, rt); e.op(OP_LOR);
                e.lconst(-1L); e.op(OP_LXOR);
                e.op(OP_LASTORE);
            }
            case 42 -> { // SLT
                Label lt = e.newLabel(), done = e.newLabel();
                emitLoadLong(e, rs); emitLoadLong(e, rt); e.op(OP_LCMP);
                e.branch(OP_IFLT, lt);
                e.aload(2); e.iconst(rd); e.lconst(0L); e.op(OP_LASTORE);
                e.branch(OP_GOTO, done);
                e.bindLabel(lt);
                e.aload(2); e.iconst(rd); e.lconst(1L); e.op(OP_LASTORE);
                e.bindLabel(done);
            }
            case 43 -> { // SLTU
                Label lt = e.newLabel(), done = e.newLabel();
                emitLoadLong(e, rs); emitLoadLong(e, rt);
                e.invokeStatic("java/lang/Long", "compareUnsigned", "(JJ)I");
                e.branch(OP_IFLT, lt);
                e.aload(2); e.iconst(rd); e.lconst(0L); e.op(OP_LASTORE);
                e.branch(OP_GOTO, done);
                e.bindLabel(lt);
                e.aload(2); e.iconst(rd); e.lconst(1L); e.op(OP_LASTORE);
                e.bindLabel(done);
            }
            case 45 -> { // DADDU
                e.aload(2); e.iconst(rd);
                emitLoadLong(e, rs); emitLoadLong(e, rt); e.op(OP_LADD);
                e.op(OP_LASTORE);
            }
            case 47 -> { // DSUBU
                e.aload(2); e.iconst(rd);
                emitLoadLong(e, rs); emitLoadLong(e, rt); e.op(OP_LSUB);
                e.op(OP_LASTORE);
            }
            case 56 -> { // DSLL
                e.aload(2); e.iconst(rd);
                emitLoadLong(e, rt); e.iconst(shift); e.op(OP_LSHL);
                e.op(OP_LASTORE);
            }
            case 58 -> { // DSRL
                e.aload(2); e.iconst(rd);
                emitLoadLong(e, rt); e.iconst(shift); e.op(OP_LUSHR);
                e.op(OP_LASTORE);
            }
            case 59 -> { // DSRA
                e.aload(2); e.iconst(rd);
                emitLoadLong(e, rt); e.iconst(shift); e.op(OP_LSHR);
                e.op(OP_LASTORE);
            }
            case 60 -> { // DSLL32
                e.aload(2); e.iconst(rd);
                emitLoadLong(e, rt); e.iconst(shift + 32); e.op(OP_LSHL);
                e.op(OP_LASTORE);
            }
            case 62 -> { // DSRL32
                e.aload(2); e.iconst(rd);
                emitLoadLong(e, rt); e.iconst(shift + 32); e.op(OP_LUSHR);
                e.op(OP_LASTORE);
            }
            case 63 -> { // DSRA32
                e.aload(2); e.iconst(rd);
                emitLoadLong(e, rt); e.iconst(shift + 32); e.op(OP_LSHR);
                e.op(OP_LASTORE);
            }
            default -> throw new IllegalStateException("Unsupported SPECIAL fn " + fn);
        }
    }

    private static void emitLoadLong(JvmBytecodeEmitter e, int reg) {
        if (reg == 0) e.lconst(0L);
        else { e.aload(2); e.iconst(reg); e.op(OP_LALOAD); }
    }

    private static void emitLoadInt(JvmBytecodeEmitter e, int reg) {
        if (reg == 0) e.iconst(0);
        else { e.aload(2); e.iconst(reg); e.op(OP_LALOAD); e.op(OP_L2I); }
    }

    private static void emitEffectiveAddr(JvmBytecodeEmitter e, int rs, int simm) {
        if (rs == 0) {
            e.iconst(simm);
        } else {
            emitLoadInt(e, rs);
            if (simm != 0) { e.iconst(simm); e.op(OP_IADD); }
        }
    }
}
