package org.emu.gamecube;

import org.emu.core.CodePageInvalidator;
import org.emu.core.JitStats;
import org.emu.core.JvmBytecodeEmitter;

import java.lang.invoke.MethodHandles;
import java.util.concurrent.atomic.AtomicInteger;

import static org.emu.core.JvmBytecodeEmitter.*;

/**
 * Clean-room basic-block cache and JVM bytecode dynamic recompiler (JIT) for the
 * Nintendo GameCube PowerPC Gekko CPU.
 *
 * <p>Architecture (inspired by public Dolphin / PowerPC 750CXe JIT principles, written from scratch):
 * <ul>
 *   <li><b>Tier 1 (Cached Basic Blocks):</b> decodes MEM1 sequences up to {@value #MAX_BLOCK_INSNS}
 *       instructions into a direct-mapped cache indexed by physical PC with 2-way direct block
 *       linking, avoiding repeated instruction fetches on Desktop and Android.</li>
 *   <li><b>Tier 2 (JVM Bytecode JIT + Self-Loop Compilation):</b> compiles hot blocks (&ge;
 *       {@value #COMPILE_THRESHOLD} hits) into hidden JVM classes via {@link JvmBytecodeEmitter}
 *       so HotSpot C2 lowers integer ALU, compares, rotates/shifts, loads/stores, LR/CTR SPRs,
 *       conditional branches ({@code bc}), returns ({@code blr}), and tight self-loops directly
 *       into native machine code with zero per-iteration Java dispatch overhead.</li>
 *   <li><b>Self-Modifying Code (SMC) &amp; Exact Clocking:</b> every block is stamped with
 *       {@link CodePageInvalidator} page versions; mid-block stores check invalidation and every
 *       exit accounts exact executed instructions toward TimeBase/DEC ({@code cycles / 12}).</li>
 * </ul>
 */
final class GekkoJit {
    static final int CACHE_SIZE = 32768;
    static final int CACHE_MASK = CACHE_SIZE - 1;
    static final int MAX_BLOCK_INSNS = 128;
    static final int COMPILE_THRESHOLD = 48;
    private static final int MAX_COMPILED_CLASSES = 2048;
    private static final int MIN_JIT_BLOCK_INSNS = 2;

    private static final String CPU_CLASS = "org/emu/gamecube/GekkoCpu";
    private static final String MEM_CLASS = "org/emu/gamecube/GameCubeMemory";
    private static final String IFACE_CLASS = "org/emu/gamecube/GekkoJit$Block";
    private static final String METHOD_DESC = "(L" + CPU_CLASS + ";[IL" + MEM_CLASS + ";I)I";
    private static final AtomicInteger CLASS_SEQ = new AtomicInteger();

    @FunctionalInterface
    interface Block {
        int run(GekkoCpu cpu, int[] gpr, GameCubeMemory mem, int budget);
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
        final boolean endsWithBranch;
        final boolean idleCandidate;
        final boolean hasMemoryWrites;
        int hits;
        Block compiled;
        boolean compileAttempted;
        CachedBlock linkedNext;
        int linkedNextPc;
        CachedBlock linkedBranch;
        int linkedBranchPc;

        CachedBlock(int startPc, int length, int[] insns, int startPage, int endPage,
                    int startVer, int endVer, int globalVer, boolean endsWithBranch,
                    boolean idleCandidate, boolean hasMemoryWrites) {
            this.startPc = startPc;
            this.length = length;
            this.insns = insns;
            this.startPage = startPage;
            this.endPage = endPage;
            this.startVer = startVer;
            this.endVer = endVer;
            this.globalVer = globalVer;
            this.endsWithBranch = endsWithBranch;
            this.idleCandidate = idleCandidate;
            this.hasMemoryWrites = hasMemoryWrites;
        }
    }

    private final CachedBlock[] cache = new CachedBlock[CACHE_SIZE];
    private final int[] decodeBuf = new int[MAX_BLOCK_INSNS];
    private final GameCubeMemory mem;
    private final CodePageInvalidator codePages;
    private final JitStats stats = new JitStats();
    private boolean jitEnabled = JvmBytecodeEmitter.isJitSupported();
    private int compiledCount;
    private long jitExecutions;
    private long cachedInterpExecutions;

    GekkoJit(GameCubeMemory mem) {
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
        java.util.Arrays.fill(cache, null);
        compiledCount = 0;
        stats.reset();
    }

    /** Fast direct-linked block lookup falling back to cache table and decoder. */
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

    /** Looks up or builds a valid cached basic block at {@code startPc}, or returns null if outside MEM1. */
    CachedBlock lookupOrDecode(int startPc) {
        int phys = toMem1Offset(startPc);
        if (phys < 0 || phys + 4 > GameCubeMemory.MEM1_SIZE) return null;
        int slot = (phys >>> 2) & CACHE_MASK;
        CachedBlock entry = cache[slot];
        if (entry != null && entry.startPc == startPc
                && codePages.isValid(entry.startPage, entry.endPage, entry.startVer, entry.endVer, entry.globalVer)) {
            stats.recordHit();
            return entry;
        }
        stats.recordMiss();
        entry = decodeBlock(startPc, phys);
        cache[slot] = entry;
        return entry;
    }

    int executeBlock(CachedBlock block, GekkoCpu cpu, int[] gpr, int budget) {
        block.hits++;
        if (block.compiled != null && jitEnabled) {
            jitExecutions++;
            int ran = block.compiled.run(cpu, gpr, mem, budget);
            if (ran > block.length) {
                stats.recordLinkedHits((ran / block.length) - 1);
            }
            return ran;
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
                int ran = fn.run(cpu, gpr, mem, budget);
                if (ran > block.length) {
                    stats.recordLinkedHits((ran / block.length) - 1);
                }
                return ran;
            }
        }
        // Tier 1 cached basic-block interpreter (also used on Android ART)
        cachedInterpExecutions++;
        int startPc = block.startPc;
        int len = block.length;
        int[] insns = block.insns;
        int curPc = startPc;
        boolean checkSmc = block.hasMemoryWrites;
        for (int i = 0; i < len; i++) {
            int insn = insns[i];
            cpu.setPc(curPc + 4);
            cpu.execDecoded(insn, curPc);
            if (checkSmc && i + 1 < len && !cpu.isBlockValid(block.startPage, block.endPage,
                    block.startVer, block.endVer, block.globalVer)) {
                cpu.accountBlockCycles(i + 1);
                return i + 1;
            }
            curPc += 4;
        }
        cpu.accountBlockCycles(len);
        return len;
    }

    private CachedBlock decodeBlock(int startPc, int physStart) {
        int[] buf = decodeBuf;
        int len = 0;
        boolean endsWithBranch = false;
        boolean hasWrites = false;
        int phys = physStart;
        while (len < MAX_BLOCK_INSNS && phys + 4 <= GameCubeMemory.MEM1_SIZE) {
            int insn = mem.read32(startPc + (len << 2));
            int op = insn >>> 26;
            // Execute mtspr DEC / TBL / TBU individually via step() so post-block cycle accounting
            // never subtracts block length from a newly written DEC or TimeBase value.
            if (isTimerSprWrite(op, insn)) {
                break;
            }
            buf[len++] = insn;
            if (mayWriteMemory(op, insn)) hasWrites = true;
            if (isBlockTerminator(op, insn)) {
                endsWithBranch = (op == 16 || op == 18 || op == 19);
                break;
            }
            phys += 4;
        }
        if (len < 2) return null;
        int startPage = physStart >>> CodePageInvalidator.DEFAULT_PAGE_SHIFT;
        int endPage = (physStart + ((len - 1) << 2)) >>> CodePageInvalidator.DEFAULT_PAGE_SHIFT;
        int globalVer = codePages.globalVersion();
        byte[] ram = mem.rawMem1();
        int startVer = codePages.markCodePage(startPage, ram);
        int endVer = endPage == startPage ? startVer : codePages.markCodePage(endPage, ram);
        int[] trimmed = java.util.Arrays.copyOf(buf, len);
        boolean idleCand = isPureIdleCandidate(trimmed, len, startPc);
        return new CachedBlock(startPc, len, trimmed, startPage, endPage, startVer, endVer,
                globalVer, endsWithBranch, idleCand, hasWrites);
    }

    /**
     * Detects side-effect-free PowerPC polling loops (loads + compare/test + conditional branch back
     * to {@code startPc}, zero stores/calls/SPR/FPU ops) safe for state-verified idle skipping.
     */
    private static boolean isPureIdleCandidate(int[] insns, int len, int startPc) {
        if (len < 2 || len > 5) return false;
        int last = insns[len - 1];
        int lastOp = last >>> 26;
        if (lastOp != 16) return false; // Must end with conditional branch (bc) without LR/CTR decrement
        if ((last & 1) != 0) return false; // LK=1 (call)
        int bo = (last >>> 21) & 0x1F;
        if ((bo & 4) == 0) return false; // Decrements CTR -> not a pure polling loop
        int bd = ((short) (last & 0xFFFC));
        int target = ((last & 2) != 0) ? bd : (startPc + ((len - 1) << 2) + bd);
        if (target != startPc) return false;
        for (int i = 0; i < len - 1; i++) {
            int op = insns[i] >>> 26;
            if (op != 32 && op != 34 && op != 40 && op != 10 && op != 11 && op != 28 && op != 24 && op != 21 && op != 14 && op != 15) {
                return false;
            }
        }
        return true;
    }

    private static boolean isTimerSprWrite(int op, int insn) {
        if (op != 31) return false;
        int xo = (insn >>> 1) & 1023;
        if (xo != 467) return false; // mtspr
        int raw = (insn >>> 11) & 0x3FF;
        int spr = ((raw & 0x1F) << 5) | ((raw >>> 5) & 0x1F);
        return spr == 22 || spr == 284 || spr == 285; // DEC, TBL, TBU
    }

    private static boolean isBlockTerminator(int op, int insn) {
        if (op == 16 || op == 17 || op == 18 || op == 19) return true; // bc, sc, b, bclr/rfi/bcctr
        if (op == 31) {
            int xo = (insn >>> 1) & 1023;
            // mtmsr (146), stwcx. (150); non-LR/CTR mtspr (467)
            if (xo == 146 || xo == 150) return true;
            if (xo == 467) {
                int raw = (insn >>> 11) & 0x3FF;
                int spr = ((raw & 0x1F) << 5) | ((raw >>> 5) & 0x1F);
                // Keep LR (8) and CTR (9) writes INSIDE basic blocks for longer blocks!
                return spr != 8 && spr != 9;
            }
        }
        return false;
    }

    private static boolean mayWriteMemory(int op, int insn) {
        if (op >= 36 && op <= 39) return true; // stw, stwu, stb, stbu
        if (op == 44 || op == 45 || op == 47) return true; // sth, sthu, stmw
        if (op >= 52 && op <= 55) return true; // stfs, stfsu, stfd, stfdu
        if (op == 60 || op == 61) return true; // psq_st, psq_stu
        if (op == 31) {
            int xo = (insn >>> 1) & 1023;
            return xo == 150 || xo == 151 || xo == 183 || xo == 215 || xo == 247
                    || xo == 407 || xo == 439 || xo == 662 || xo == 663 || xo == 727
                    || xo == 918 || xo == 1014; // stw*/stb*/sth*/stf*/dcbz
        }
        return false;
    }

    private static int toMem1Offset(int addr) {
        int top = addr & 0xFE00_0000;
        if (top == 0x8000_0000 || top == 0xC000_0000 || top == 0x0000_0000) {
            int off = addr & GameCubeMemory.MEM1_MASK;
            return off < GameCubeMemory.MEM1_SIZE ? off : -1;
        }
        return -1;
    }

    // ---- Tier 2: JVM Bytecode Compilation ----
    // Locals layout:
    //   0: this (Block)
    //   1: cpu  (GekkoCpu)
    //   2: gpr  (int[])
    //   3: mem  (GameCubeMemory)
    //   4: budget (int)
    //   5: scratch (int)
    //   6: ran (int, accumulated instructions across self-loop iterations)

    private Block compile(CachedBlock block) {
        try {
            String className = "org/emu/gamecube/GekkoBlk" + CLASS_SEQ.incrementAndGet();
            JvmBytecodeEmitter e = new JvmBytecodeEmitter(className, IFACE_CLASS, "run", METHOD_DESC);
            e.setMaxStack(12);
            e.setMaxLocals(7);
            e.setFrameLocals(
                    new int[]{ITEM_OBJECT, ITEM_OBJECT, ITEM_OBJECT, ITEM_OBJECT, ITEM_INTEGER, ITEM_INTEGER, ITEM_INTEGER},
                    new String[]{className, CPU_CLASS, "[I", MEM_CLASS, null, null, null}
            );
            e.iconst(0); e.istore(5);
            e.iconst(0); e.istore(6);

            int len = block.length;
            int startPc = block.startPc;
            int lastInsn = block.insns[len - 1];
            int lastOp = lastInsn >>> 26;

            // Detect tight conditional self-loop (bc with LK=0 branching back to startPc)
            boolean isSelfLoop = false;
            int selfLoopBo = 0, selfLoopBi = 0, selfLoopFallthrough = 0;
            if (lastOp == 16 && (lastInsn & 1) == 0) {
                int lastPc = startPc + ((len - 1) << 2);
                int bd = (short) (lastInsn & 0xFFFC);
                int target = ((lastInsn & 2) != 0) ? bd : (lastPc + bd);
                if (target == startPc) {
                    isSelfLoop = true;
                    selfLoopBo = (lastInsn >>> 21) & 31;
                    selfLoopBi = (lastInsn >>> 16) & 31;
                    selfLoopFallthrough = lastPc + 4;
                }
            }

            Label loopHead = null;
            if (isSelfLoop) {
                loopHead = e.newLabel();
                e.bindLabel(loopHead);
            }

            for (int i = 0; i < len; i++) {
                int insn = block.insns[i];
                int curPc = startPc + (i << 2);
                boolean isLast = (i == len - 1);

                // Native self-loop terminator
                if (isLast && isSelfLoop) {
                    Label exitFallthrough = e.newLabel();
                    Label exitBudget = e.newLabel();

                    // ran += len
                    e.iload(6); e.iconst(len); e.op(OP_IADD); e.istore(6);

                    // Evaluate bc condition -> if false, fall through
                    e.aload(1);
                    e.iconst(selfLoopBo);
                    e.iconst(selfLoopBi);
                    e.invokeVirtual(CPU_CLASS, "evalBc", "(II)Z");
                    e.branch(OP_IFEQ, exitFallthrough);

                    // Branch taken back to startPc: continue looping if ran + len <= budget && !pendingExtIrq
                    e.iload(6); e.iconst(len); e.op(OP_IADD);
                    e.iload(4);
                    e.branch(OP_IF_ICMPGT, exitBudget);

                    e.aload(3);
                    e.invokeVirtual(MEM_CLASS, "hasPendingExternalInterrupt", "()Z");
                    e.branch(OP_IFNE, exitBudget);

                    e.branch(OP_GOTO, loopHead);

                    e.bindLabel(exitBudget);
                    e.aload(1); e.iconst(startPc); e.iload(6);
                    e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                    e.iload(6); e.op(OP_IRETURN);

                    e.bindLabel(exitFallthrough);
                    e.aload(1); e.iconst(selfLoopFallthrough); e.iload(6);
                    e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                    e.iload(6); e.op(OP_IRETURN);

                    return JvmBytecodeEmitter.defineAndInstantiate(MethodHandles.lookup(), e.toClassBytes(), Block.class);
                }

                // Unconditional b / bl / ba / bla terminator
                if (isLast && (insn >>> 26) == 18) {
                    int li = ((insn & 0x03FF_FFFC) << 6) >> 6;
                    int target = (insn & 2) != 0 ? li : (curPc + li);
                    if ((insn & 1) != 0) {
                        e.aload(1);
                        e.iconst(curPc + 4);
                        e.invokeVirtual(CPU_CLASS, "setLr", "(I)V");
                    }
                    e.aload(1);
                    e.iconst(target);
                    e.iconst(len);
                    e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                    e.iconst(len);
                    e.op(OP_IRETURN);
                    return JvmBytecodeEmitter.defineAndInstantiate(MethodHandles.lookup(), e.toClassBytes(), Block.class);
                }

                // Conditional branch (bc) terminator (non-self-loop)
                if (isLast && (insn >>> 26) == 16) {
                    int bo = (insn >>> 21) & 31;
                    int bi = (insn >>> 16) & 31;
                    int bd = (short) (insn & 0xFFFC);
                    int target = ((insn & 2) != 0) ? bd : (curPc + bd);
                    int fallthrough = curPc + 4;
                    if ((insn & 1) != 0) {
                        e.aload(1);
                        e.iconst(fallthrough);
                        e.invokeVirtual(CPU_CLASS, "setLr", "(I)V");
                    }
                    Label notTaken = e.newLabel();
                    e.aload(1); e.iconst(bo); e.iconst(bi);
                    e.invokeVirtual(CPU_CLASS, "evalBc", "(II)Z");
                    e.branch(OP_IFEQ, notTaken);

                    e.aload(1); e.iconst(target); e.iconst(len);
                    e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                    e.iconst(len); e.op(OP_IRETURN);

                    e.bindLabel(notTaken);
                    e.aload(1); e.iconst(fallthrough); e.iconst(len);
                    e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                    e.iconst(len); e.op(OP_IRETURN);
                    return JvmBytecodeEmitter.defineAndInstantiate(MethodHandles.lookup(), e.toClassBytes(), Block.class);
                }

                // Unconditional blr (op=19, xo=16, (bo & 20) == 20, LK=0)
                if (isLast && (insn >>> 26) == 19 && (((insn >>> 1) & 1023) == 16)
                        && ((((insn >>> 21) & 31) & 20) == 20) && (insn & 1) == 0) {
                    e.aload(1);
                    e.aload(1);
                    e.invokeVirtual(CPU_CLASS, "lr", "()I");
                    e.iconst(~3); e.op(OP_IAND);
                    e.iconst(len);
                    e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                    e.iconst(len); e.op(OP_IRETURN);
                    return JvmBytecodeEmitter.defineAndInstantiate(MethodHandles.lookup(), e.toClassBytes(), Block.class);
                }

                if (!emitInstruction(e, insn, curPc)) {
                    // Fallback to decoded interpreter helper for FPU / Paired Singles / rare ops
                    e.aload(1);
                    e.iconst(curPc + 4);
                    e.invokeVirtual(CPU_CLASS, "setPc", "(I)V");
                    e.aload(1);
                    e.iconst(insn);
                    e.iconst(curPc);
                    e.invokeVirtual(CPU_CLASS, "execDecoded", "(II)V");
                    if (isLast) {
                        e.aload(1);
                        e.iconst(len);
                        e.invokeVirtual(CPU_CLASS, "accountBlockCycles", "(I)V");
                        e.iconst(len);
                        e.op(OP_IRETURN);
                        return JvmBytecodeEmitter.defineAndInstantiate(MethodHandles.lookup(), e.toClassBytes(), Block.class);
                    }
                }

                // Mid-block SMC guard after any memory-writing instruction
                if (!isLast && mayWriteMemory(insn >>> 26, insn)) {
                    Label cont = e.newLabel();
                    e.aload(1);
                    e.iconst(block.startPage);
                    e.iconst(block.endPage);
                    e.iconst(block.startVer);
                    e.iconst(block.endVer);
                    e.iconst(block.globalVer);
                    e.invokeVirtual(CPU_CLASS, "isBlockValid", "(IIIII)Z");
                    e.branch(OP_IFNE, cont);
                    if (isSelfLoop) {
                        e.iload(6); e.iconst(i + 1); e.op(OP_IADD); e.istore(6);
                        e.aload(1); e.iconst(curPc + 4); e.iload(6);
                        e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                        e.iload(6); e.op(OP_IRETURN);
                    } else {
                        e.aload(1); e.iconst(curPc + 4); e.iconst(i + 1);
                        e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                        e.iconst(i + 1); e.op(OP_IRETURN);
                    }
                    e.bindLabel(cont);
                }
            }

            // Straight-line block exit
            e.aload(1);
            e.iconst(startPc + (len << 2));
            e.iconst(len);
            e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
            e.iconst(len);
            e.op(OP_IRETURN);
            return JvmBytecodeEmitter.defineAndInstantiate(MethodHandles.lookup(), e.toClassBytes(), Block.class);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean emitInstruction(JvmBytecodeEmitter e, int insn, int curPc) {
        int op = insn >>> 26;
        int rD = (insn >>> 21) & 31;
        int rA = (insn >>> 16) & 31;
        int rB = (insn >>> 11) & 31;
        int simm = (short) insn;
        int uimm = insn & 0xFFFF;
        switch (op) {
            case 7 -> { // mulli
                e.aload(2); e.iconst(rD);
                e.aload(2); e.iconst(rA); e.op(OP_IALOAD);
                e.iconst(simm); e.op(OP_IMUL);
                e.op(OP_IASTORE);
                return true;
            }
            case 10 -> { // cmpli
                e.aload(1);
                e.iconst((insn >>> 23) & 7);
                e.aload(2); e.iconst(rA); e.op(OP_IALOAD);
                e.iconst(uimm);
                e.invokeVirtual(CPU_CLASS, "cmpUnsigned", "(III)V");
                return true;
            }
            case 11 -> { // cmpi
                e.aload(1);
                e.iconst((insn >>> 23) & 7);
                e.aload(2); e.iconst(rA); e.op(OP_IALOAD);
                e.iconst(simm);
                e.invokeVirtual(CPU_CLASS, "cmpSigned", "(III)V");
                return true;
            }
            case 14 -> { // addi / li
                e.aload(2); e.iconst(rD);
                if (rA == 0) {
                    e.iconst(simm);
                } else {
                    e.aload(2); e.iconst(rA); e.op(OP_IALOAD);
                    if (simm != 0) { e.iconst(simm); e.op(OP_IADD); }
                }
                e.op(OP_IASTORE);
                return true;
            }
            case 15 -> { // addis / lis
                int val = simm << 16;
                e.aload(2); e.iconst(rD);
                if (rA == 0) {
                    e.iconst(val);
                } else {
                    e.aload(2); e.iconst(rA); e.op(OP_IALOAD);
                    if (val != 0) { e.iconst(val); e.op(OP_IADD); }
                }
                e.op(OP_IASTORE);
                return true;
            }
            case 20 -> { // rlwimi
                int sh = (insn >>> 11) & 31;
                int mb = (insn >>> 6) & 31;
                int me = (insn >>> 1) & 31;
                int mask = GekkoCpu.ppcMask(mb, me);
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                if (sh != 0) {
                    e.iconst(sh);
                    e.invokeStatic("java/lang/Integer", "rotateLeft", "(II)I");
                }
                if (mask != -1) { e.iconst(mask); e.op(OP_IAND); }
                e.aload(2); e.iconst(rA); e.op(OP_IALOAD);
                e.iconst(~mask); e.op(OP_IAND);
                e.op(OP_IOR);
                e.istore(5);
                e.aload(2); e.iconst(rA); e.iload(5); e.op(OP_IASTORE);
                if ((insn & 1) != 0) {
                    e.aload(1); e.iload(5); e.invokeVirtual(CPU_CLASS, "setCr0", "(I)V");
                }
                return true;
            }
            case 21 -> { // rlwinm
                int sh = (insn >>> 11) & 31;
                int mb = (insn >>> 6) & 31;
                int me = (insn >>> 1) & 31;
                int mask = GekkoCpu.ppcMask(mb, me);
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                if (sh != 0) {
                    e.iconst(sh);
                    e.invokeStatic("java/lang/Integer", "rotateLeft", "(II)I");
                }
                if (mask != -1) { e.iconst(mask); e.op(OP_IAND); }
                e.istore(5);
                e.aload(2); e.iconst(rA); e.iload(5); e.op(OP_IASTORE);
                if ((insn & 1) != 0) {
                    e.aload(1); e.iload(5); e.invokeVirtual(CPU_CLASS, "setCr0", "(I)V");
                }
                return true;
            }
            case 24, 25, 26, 27 -> { // ori, oris, xori, xoris
                int imm = (op == 25 || op == 27) ? (uimm << 16) : uimm;
                if (imm == 0 && rA == rD) return true; // PowerPC nop (ori r0, r0, 0)
                e.aload(2); e.iconst(rA);
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                if (imm != 0) {
                    e.iconst(imm);
                    e.op((op == 24 || op == 25) ? OP_IOR : OP_IXOR);
                }
                e.op(OP_IASTORE);
                return true;
            }
            case 28, 29 -> { // andi., andis.
                int imm = op == 29 ? (uimm << 16) : uimm;
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                e.iconst(imm); e.op(OP_IAND);
                e.istore(5);
                e.aload(2); e.iconst(rA); e.iload(5); e.op(OP_IASTORE);
                e.aload(1); e.iload(5); e.invokeVirtual(CPU_CLASS, "setCr0", "(I)V");
                return true;
            }
            case 32, 34, 40, 42 -> { // lwz, lbz, lhz, lha
                emitEaImm(e, rA, simm);
                e.istore(5);
                e.aload(2); e.iconst(rD);
                e.aload(3); e.iload(5);
                String m = op == 32 ? "read32" : op == 34 ? "read8" : "read16";
                e.invokeVirtual(MEM_CLASS, m, "(I)I");
                if (op == 42) e.op(OP_I2S);
                e.op(OP_IASTORE);
                return true;
            }
            case 33, 35, 41, 43 -> { // lwzu, lbzu, lhzu, lhau
                e.aload(2); e.iconst(rA); e.op(OP_IALOAD);
                if (simm != 0) { e.iconst(simm); e.op(OP_IADD); }
                e.istore(5);
                e.aload(2); e.iconst(rD);
                e.aload(3); e.iload(5);
                String m = op == 33 ? "read32" : op == 35 ? "read8" : "read16";
                e.invokeVirtual(MEM_CLASS, m, "(I)I");
                if (op == 43) e.op(OP_I2S);
                e.op(OP_IASTORE);
                e.aload(2); e.iconst(rA); e.iload(5); e.op(OP_IASTORE);
                return true;
            }
            case 36, 38, 44 -> { // stw, stb, sth
                emitEaImm(e, rA, simm);
                e.istore(5);
                e.aload(3); e.iload(5);
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                String m = op == 36 ? "write32" : op == 38 ? "write8" : "write16";
                e.invokeVirtual(MEM_CLASS, m, "(II)V");
                return true;
            }
            case 37, 39, 45 -> { // stwu, stbu, sthu
                e.aload(2); e.iconst(rA); e.op(OP_IALOAD);
                if (simm != 0) { e.iconst(simm); e.op(OP_IADD); }
                e.istore(5);
                e.aload(3); e.iload(5);
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                String m = op == 37 ? "write32" : op == 39 ? "write8" : "write16";
                e.invokeVirtual(MEM_CLASS, m, "(II)V");
                e.aload(2); e.iconst(rA); e.iload(5); e.op(OP_IASTORE);
                return true;
            }
            case 31 -> {
                return emitOp31(e, insn, rD, rA, rB);
            }
            default -> {
                return false;
            }
        }
    }

    private static boolean emitOp31(JvmBytecodeEmitter e, int insn, int rD, int rA, int rB) {
        int xo = (insn >>> 1) & 1023;
        boolean rc = (insn & 1) != 0;
        switch (xo) {
            case 0 -> { // cmp
                e.aload(1); e.iconst((insn >>> 23) & 7);
                e.aload(2); e.iconst(rA); e.op(OP_IALOAD);
                e.aload(2); e.iconst(rB); e.op(OP_IALOAD);
                e.invokeVirtual(CPU_CLASS, "cmpSigned", "(III)V");
                return true;
            }
            case 32 -> { // cmpl
                e.aload(1); e.iconst((insn >>> 23) & 7);
                e.aload(2); e.iconst(rA); e.op(OP_IALOAD);
                e.aload(2); e.iconst(rB); e.op(OP_IALOAD);
                e.invokeVirtual(CPU_CLASS, "cmpUnsigned", "(III)V");
                return true;
            }
            case 266, 778 -> { // add
                e.aload(2); e.iconst(rA); e.op(OP_IALOAD);
                e.aload(2); e.iconst(rB); e.op(OP_IALOAD);
                e.op(OP_IADD);
                return storeAndCr0(e, rD, rc);
            }
            case 40, 552 -> { // subf (rB - rA)
                e.aload(2); e.iconst(rB); e.op(OP_IALOAD);
                e.aload(2); e.iconst(rA); e.op(OP_IALOAD);
                e.op(OP_ISUB);
                return storeAndCr0(e, rD, rc);
            }
            case 235, 747 -> { // mullw
                e.aload(2); e.iconst(rA); e.op(OP_IALOAD);
                e.aload(2); e.iconst(rB); e.op(OP_IALOAD);
                e.op(OP_IMUL);
                return storeAndCr0(e, rD, rc);
            }
            case 104, 616 -> { // neg
                e.aload(2); e.iconst(rA); e.op(OP_IALOAD);
                e.op(OP_INEG);
                return storeAndCr0(e, rD, rc);
            }
            case 28 -> { // and
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                e.aload(2); e.iconst(rB); e.op(OP_IALOAD);
                e.op(OP_IAND);
                return storeAndCr0(e, rA, rc);
            }
            case 444 -> { // or / mr
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                if (rD != rB) {
                    e.aload(2); e.iconst(rB); e.op(OP_IALOAD);
                    e.op(OP_IOR);
                }
                return storeAndCr0(e, rA, rc);
            }
            case 316 -> { // xor
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                e.aload(2); e.iconst(rB); e.op(OP_IALOAD);
                e.op(OP_IXOR);
                return storeAndCr0(e, rA, rc);
            }
            case 124 -> { // nor
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                e.aload(2); e.iconst(rB); e.op(OP_IALOAD);
                e.op(OP_IOR); e.iconst(-1); e.op(OP_IXOR);
                return storeAndCr0(e, rA, rc);
            }
            case 60 -> { // andc
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                e.aload(2); e.iconst(rB); e.op(OP_IALOAD);
                e.iconst(-1); e.op(OP_IXOR); e.op(OP_IAND);
                return storeAndCr0(e, rA, rc);
            }
            case 24 -> { // slw
                Label zero = e.newLabel();
                Label done = e.newLabel();
                e.aload(2); e.iconst(rB); e.op(OP_IALOAD);
                e.iconst(32); e.op(OP_IAND);
                e.branch(OP_IFNE, zero);
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                e.aload(2); e.iconst(rB); e.op(OP_IALOAD);
                e.op(OP_ISHL);
                e.istore(5);
                e.branch(OP_GOTO, done);
                e.bindLabel(zero);
                e.iconst(0); e.istore(5);
                e.bindLabel(done);
                e.aload(2); e.iconst(rA); e.iload(5); e.op(OP_IASTORE);
                if (rc) { e.aload(1); e.iload(5); e.invokeVirtual(CPU_CLASS, "setCr0", "(I)V"); }
                return true;
            }
            case 536 -> { // srw
                Label zero = e.newLabel();
                Label done = e.newLabel();
                e.aload(2); e.iconst(rB); e.op(OP_IALOAD);
                e.iconst(32); e.op(OP_IAND);
                e.branch(OP_IFNE, zero);
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                e.aload(2); e.iconst(rB); e.op(OP_IALOAD);
                e.op(OP_IUSHR);
                e.istore(5);
                e.branch(OP_GOTO, done);
                e.bindLabel(zero);
                e.iconst(0); e.istore(5);
                e.bindLabel(done);
                e.aload(2); e.iconst(rA); e.iload(5); e.op(OP_IASTORE);
                if (rc) { e.aload(1); e.iload(5); e.invokeVirtual(CPU_CLASS, "setCr0", "(I)V"); }
                return true;
            }
            case 792 -> { // sraw
                e.aload(2); e.iconst(rA);
                e.aload(1);
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                e.aload(2); e.iconst(rB); e.op(OP_IALOAD);
                e.iconst(rc ? 1 : 0);
                e.invokeVirtual(CPU_CLASS, "execSrawHelper", "(IIZ)I");
                e.op(OP_IASTORE);
                return true;
            }
            case 824 -> { // srawi
                e.aload(2); e.iconst(rA);
                e.aload(1);
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                e.iconst(rB);
                e.iconst(rc ? 1 : 0);
                e.invokeVirtual(CPU_CLASS, "execSrawiHelper", "(IIZ)I");
                e.op(OP_IASTORE);
                return true;
            }
            case 954 -> { // extsb
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                e.op(OP_I2B);
                return storeAndCr0(e, rA, rc);
            }
            case 922 -> { // extsh
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                e.op(OP_I2S);
                return storeAndCr0(e, rA, rc);
            }
            case 339 -> { // mfspr (LR=8, CTR=9)
                int raw = (insn >>> 11) & 0x3FF;
                int spr = ((raw & 0x1F) << 5) | ((raw >>> 5) & 0x1F);
                if (spr == 8 || spr == 9) {
                    e.aload(2); e.iconst(rD);
                    e.aload(1);
                    e.invokeVirtual(CPU_CLASS, spr == 8 ? "lr" : "ctr", "()I");
                    e.op(OP_IASTORE);
                    return true;
                }
                return false;
            }
            case 467 -> { // mtspr (LR=8, CTR=9)
                int raw = (insn >>> 11) & 0x3FF;
                int spr = ((raw & 0x1F) << 5) | ((raw >>> 5) & 0x1F);
                if (spr == 8 || spr == 9) {
                    e.aload(1);
                    e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                    e.invokeVirtual(CPU_CLASS, spr == 8 ? "setLr" : "setCtr", "(I)V");
                    return true;
                }
                return false;
            }
            case 23, 87, 279, 343 -> { // lwzx, lbzx, lhzx, lhax
                emitEaIdx(e, rA, rB);
                e.istore(5);
                e.aload(2); e.iconst(rD);
                e.aload(3); e.iload(5);
                String m = xo == 23 ? "read32" : xo == 87 ? "read8" : "read16";
                e.invokeVirtual(MEM_CLASS, m, "(I)I");
                if (xo == 343) e.op(OP_I2S);
                e.op(OP_IASTORE);
                return true;
            }
            case 151, 215, 407 -> { // stwx, stbx, sthx
                emitEaIdx(e, rA, rB);
                e.istore(5);
                e.aload(3); e.iload(5);
                e.aload(2); e.iconst(rD); e.op(OP_IALOAD);
                String m = xo == 151 ? "write32" : xo == 215 ? "write8" : "write16";
                e.invokeVirtual(MEM_CLASS, m, "(II)V");
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    private static boolean storeAndCr0(JvmBytecodeEmitter e, int dstReg, boolean rc) {
        e.istore(5);
        e.aload(2); e.iconst(dstReg); e.iload(5); e.op(OP_IASTORE);
        if (rc) {
            e.aload(1); e.iload(5); e.invokeVirtual(CPU_CLASS, "setCr0", "(I)V");
        }
        return true;
    }

    private static void emitEaImm(JvmBytecodeEmitter e, int rA, int simm) {
        if (rA == 0) {
            e.iconst(simm);
        } else {
            e.aload(2); e.iconst(rA); e.op(OP_IALOAD);
            if (simm != 0) { e.iconst(simm); e.op(OP_IADD); }
        }
    }

    private static void emitEaIdx(JvmBytecodeEmitter e, int rA, int rB) {
        if (rA == 0) {
            e.aload(2); e.iconst(rB); e.op(OP_IALOAD);
        } else {
            e.aload(2); e.iconst(rA); e.op(OP_IALOAD);
            e.aload(2); e.iconst(rB); e.op(OP_IALOAD);
            e.op(OP_IADD);
        }
    }
}
