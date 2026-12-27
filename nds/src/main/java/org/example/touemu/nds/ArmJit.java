package org.example.touemu.nds;

import org.example.touemu.core.CodePageInvalidator;
import org.example.touemu.core.JitStats;
import org.example.touemu.core.JvmBytecodeEmitter;

import java.lang.invoke.MethodHandles;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.example.touemu.core.JvmBytecodeEmitter.*;

/**
 * Clean-room basic-block cache and JVM bytecode dynamic recompiler (JIT) for Nintendo DS
 * ARM946E-S (core 0) and ARM7TDMI (core 1).
 *
 * <p>Architecture (inspired by GBATEK and melonDS/DeSmuME block-caching principles, written from scratch):
 * <ul>
 *   <li><b>Tier 1 (Cached Basic Blocks):</b> decodes ARM32 straight-line sequences up to 24
 *       instructions in Main RAM (both cores) and ARM7 WRAM (core 1) into a direct-mapped cache.
 *       For ICached ARM9 pages, executes blocks only when every covered 32-byte ICache line is
 *       present, preserving exact {@link Arm9Cache} stall timing on misses.</li>
 *   <li><b>Tier 2 (JVM Bytecode JIT):</b> compiles hot blocks (&ge; {@link #COMPILE_THRESHOLD} hits)
 *       into hidden JVM classes via {@link JvmBytecodeEmitter} so HotSpot C2 lowers common ARM32
 *       ALU, CMP, LDR/STR, and B/BL sequences to native code, delegating conditional/complex ops
 *       to {@link ArmCpu#execDecodedArm(int, int)}.</li>
 *   <li><b>SMC Invalidation:</b> backed by {@link CodePageInvalidator} on Main RAM and ARM7 WRAM,
 *       automatically invalidated on CPU stores, DMA, DCache writebacks, and CP15 ICache flushes.</li>
 * </ul>
 */
final class ArmJit {
    static final int CACHE_SIZE = 8192;
    static final int CACHE_MASK = CACHE_SIZE - 1;
    static final int MAX_BLOCK_INSNS = 24;
    static final int COMPILE_THRESHOLD = 256;
    private static final int MAX_COMPILED_CLASSES = 128;
    private static final int MIN_JIT_BLOCK_INSNS = 4;

    private static final String CPU_CLASS = "org/example/touemu/nds/ArmCpu";
    private static final String IFACE_CLASS = "org/example/touemu/nds/ArmJit$Block";
    private static final String METHOD_DESC = "(L" + CPU_CLASS + ";[I[B)I";
    private static final AtomicInteger CLASS_SEQ = new AtomicInteger();

    @FunctionalInterface
    interface Block {
        int run(ArmCpu cpu, int[] r, byte[] mainRam);
    }

    static final class CachedBlock {
        final int startPc;
        final int length;
        final int[] insns;
        final boolean inMainRam;
        final boolean icached;
        final int startPage;
        final int endPage;
        final int startVer;
        final int endVer;
        final int globalVer;
        int hits;
        Block compiled;
        boolean compileAttempted;
        CachedBlock linkedNext;
        int linkedNextPc;
        CachedBlock linkedBranch;
        int linkedBranchPc;

        CachedBlock(int startPc, int length, int[] insns, boolean inMainRam, boolean icached,
                    int startPage, int endPage, int startVer, int endVer, int globalVer) {
            this.startPc = startPc;
            this.length = length;
            this.insns = insns;
            this.inMainRam = inMainRam;
            this.icached = icached;
            this.startPage = startPage;
            this.endPage = endPage;
            this.startVer = startVer;
            this.endVer = endVer;
            this.globalVer = globalVer;
        }
    }

    private final CachedBlock[] cache = new CachedBlock[CACHE_SIZE];
    private final int[] profileHits = new int[CACHE_SIZE];
    private final int[] profilePc = new int[CACHE_SIZE];
    private final int[] rejectedPc = new int[CACHE_SIZE];
    private final int[] decodeBuf = new int[MAX_BLOCK_INSNS];
    private final DsMemory bus;
    private final byte[] mainRam;
    private final byte[] arm7Ram;
    private final byte[] cacheAttrs;
    private final Arm9Cache codeCache;
    private final CodePageInvalidator mainCodePages;
    private final CodePageInvalidator arm7CodePages;
    private final int core;
    private final JitStats stats = new JitStats();
    private boolean jitEnabled = JvmBytecodeEmitter.isJitSupported();
    private int compiledCount;
    private long jitExecutions;
    private long cachedInterpExecutions;

    ArmJit(DsMemory bus, int core) {
        this.bus = bus;
        this.mainRam = bus.mainRam();
        this.arm7Ram = bus.arm7Ram();
        this.cacheAttrs = bus.cacheAttributes();
        this.codeCache = bus.codeCache();
        this.mainCodePages = bus.mainCodePages();
        this.arm7CodePages = bus.arm7CodePages();
        this.core = core;
    }

    boolean isJitEnabled() { return jitEnabled; }
    void setJitEnabled(boolean enabled) { this.jitEnabled = enabled && JvmBytecodeEmitter.isJitSupported(); }
    int compiledBlockCount() { return compiledCount; }
    long jitExecutions() { return jitExecutions; }
    long cachedInterpExecutions() { return cachedInterpExecutions; }
    JitStats stats() { return stats; }
    JitStats.Snapshot statsSnapshot() {
        return stats.snapshot(compiledCount, jitExecutions, cachedInterpExecutions, mainCodePages);
    }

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
            CachedBlock cand = null;
            boolean isNext = false;
            if (prev.linkedNextPc == startPc) {
                cand = prev.linkedNext;
                isNext = true;
            } else if (prev.linkedBranchPc == startPc) {
                cand = prev.linkedBranch;
            }
            if (cand != null) {
                CodePageInvalidator inv = cand.inMainRam ? mainCodePages : arm7CodePages;
                if (inv.isValid(cand.startPage, cand.endPage, cand.startVer, cand.endVer, cand.globalVer)
                        && (!cand.icached || allICacheLinesHit(startPc, cand.length))) {
                    stats.recordLinkedHit();
                    return cand;
                }
                if (isNext) { prev.linkedNext = null; prev.linkedNextPc = 0; }
                else { prev.linkedBranch = null; prev.linkedBranchPc = 0; }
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
        if ((startPc & 3) != 0) return null;
        int region = startPc >>> 24;
        boolean inMain;
        int off;
        boolean icached = false;
        if (region == 2) {
            inMain = true;
            off = startPc & 0x3ffffc;
            if (core == 0) {
                icached = (cacheAttrs[(startPc >>> 12) & 4095] & 1) != 0;
                if (icached && !codeCache.hasLine(startPc)) {
                    return null;
                }
            }
        } else if (core == 1 && region == 3 && (startPc >= 0x03800000 || bus.wramControl() == 0)) {
            inMain = false;
            off = startPc & 0xfffc;
        } else {
            return null;
        }

        CodePageInvalidator inv = inMain ? mainCodePages : arm7CodePages;
        int slot = ((off >>> 2) ^ (inMain ? 0 : 0x1000)) & CACHE_MASK;
        CachedBlock entry = cache[slot];
        if (entry != null && entry.startPc == startPc && entry.inMainRam == inMain && entry.icached == icached) {
            if (inv.isValid(entry.startPage, entry.endPage, entry.startVer, entry.endVer, entry.globalVer)) {
                if (icached && !allICacheLinesHit(startPc, entry.length)) {
                    return null;
                }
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
        entry = decodeBlock(startPc, off, inMain, icached, inv);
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

    private boolean allICacheLinesHit(int startPc, int length) {
        int endPc = startPc + ((length - 1) << 2);
        for (int addr = startPc & ~31; Integer.compareUnsigned(addr, endPc) <= 0; addr += 32) {
            if (!codeCache.hasLine(addr)) return false;
        }
        return true;
    }

    int executeBlock(CachedBlock block, ArmCpu cpu, int[] r) {
        block.hits++;
        if (block.compiled != null && jitEnabled) {
            jitExecutions++;
            return block.compiled.run(cpu, r, mainRam);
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
                return fn.run(cpu, r, mainRam);
            }
        }
        // Tier 1 cached basic-block interpreter (also used on Android ART)
        cachedInterpExecutions++;
        CodePageInvalidator inv = block.inMainRam ? mainCodePages : arm7CodePages;
        int curPc = block.startPc;
        int len = block.length;
        int[] insns = block.insns;
        for (int i = 0; i < len; i++) {
            int ins = insns[i];
            r[15] = curPc + 4;
            cpu.execDecodedArm(ins, curPc);
            if (i + 1 < len && (bus.syncEvent
                    || (core == 0 && (codeCache.stalls | bus.dataCache().stalls) != 0)
                    || !inv.isValid(block.startPage, block.endPage, block.startVer, block.endVer, block.globalVer))) {
                return i + 1;
            }
            curPc += 4;
        }
        return len;
    }

    private CachedBlock decodeBlock(int startPc, int startOff, boolean inMain, boolean icached, CodePageInvalidator inv) {
        int[] buf = decodeBuf;
        int len = 0;
        int maxLen = inMain ? mainRam.length : arm7Ram.length;
        int off = startOff;
        int pc = startPc;
        int startPage = startOff >>> CodePageInvalidator.DEFAULT_PAGE_SHIFT;
        while (len < MAX_BLOCK_INSNS && off + 4 <= maxLen) {
            // Keep ICached ARM9 blocks within already-loaded cache lines so no mid-block ICache miss occurs
            if (icached) {
                if ((cacheAttrs[(pc >>> 12) & 4095] & 1) == 0 || !codeCache.hasLine(pc)) {
                    break;
                }
            }
            int ins = icached ? codeCache.read32(pc)
                    : (int) DsMemory.LE_INT.get(inMain ? mainRam : arm7Ram, off);
            // Keep self-branch idle loop (B .) in ArmCpu's idleLoop fast-forward path
            if (len == 0 && (ins >>> 24) == 0xEA && (ins & 0x00FFFFFF) == 0x00FFFFFE) {
                return null;
            }
            buf[len++] = ins;
            if (isBlockTerminator(ins)) {
                break;
            }
            off += 4;
            pc += 4;
            // Stay within 1 page for ICached ARM9 so MPU attribute stays constant
            if (icached && ((off >>> CodePageInvalidator.DEFAULT_PAGE_SHIFT) != startPage)) {
                break;
            }
        }
        if (len < 2) return null;
        int endPage = (startOff + ((len - 1) << 2)) >>> CodePageInvalidator.DEFAULT_PAGE_SHIFT;
        int globalVer = inv.globalVersion();
        byte[] backing = inMain ? mainRam : arm7Ram;
        int startVer = inv.markCodePage(startPage, backing);
        int endVer = endPage == startPage ? startVer : inv.markCodePage(endPage, backing);
        int[] trimmed = Arrays.copyOf(buf, len);
        return new CachedBlock(startPc, len, trimmed, inMain, icached, startPage, endPage, startVer, endVer, globalVer);
    }

    private static boolean isBlockTerminator(int ins) {
        int cond = ins >>> 28;
        if (cond == 15) return true; // BLX imm / PLD
        int group = (ins >>> 25) & 7;
        if (group == 5) return true; // B / BL
        if (group >= 6) return true; // SWI / CP15
        if (group == 4) { // LDM/STM: terminates if loading PC (L=1 && bit 15) or S-bit set
            return ((ins & (1 << 20)) != 0 && (ins & (1 << 15)) != 0) || (ins & (1 << 22)) != 0;
        }
        if (group == 0) {
            int code = ins & 0x0ffffff0;
            if (code == 0x012fff10 || code == 0x012fff30) return true; // BX / BLX reg
            if ((ins & 0x0db0f000) == 0x0120f000) return true; // MSR
        }
        if (group == 1 && (ins & 0x0db0f000) == 0x0120f000) return true; // MSR imm
        if (group <= 3) {
            int rd = (ins >>> 12) & 15;
            if (rd == 15) return true; // Any write to PC
        }
        return false;
    }

    private static boolean maySideEffect(int ins) {
        int group = (ins >>> 25) & 7;
        if (group == 2 || group == 3) return true; // LDR/STR (may touch I/O or DCache stalls or SMC)
        if (group == 4) return true; // LDM/STM
        if (group == 0 && (ins & 0x90) == 0x90) return true; // Halfword/SWP/LDRD/STRD
        return group >= 6;
    }

    // ---- Tier 2: JVM Bytecode Compilation ----

    private Block compile(CachedBlock block) {
        try {
            String className = "org/example/touemu/nds/ArmBlk" + CLASS_SEQ.incrementAndGet();
            JvmBytecodeEmitter e = new JvmBytecodeEmitter(className, IFACE_CLASS, "run", METHOD_DESC);
            e.setMaxStack(12);
            e.setMaxLocals(6);
            e.setFrameLocals(
                    new int[]{ITEM_OBJECT, ITEM_OBJECT, ITEM_OBJECT, ITEM_OBJECT, ITEM_INTEGER, ITEM_INTEGER},
                    new String[]{className, CPU_CLASS, "[I", "[B", null, null}
            );
            e.iconst(0); e.istore(4);
            e.iconst(0); e.istore(5);

            int len = block.length;
            int startPc = block.startPc;
            for (int i = 0; i < len; i++) {
                int ins = block.insns[i];
                int curPc = startPc + (i << 2);
                boolean isLast = (i == len - 1);

                // Trailing unconditional B / BL
                if (isLast && (ins >>> 28) == 14 && ((ins >>> 25) & 7) == 5) {
                    int target = curPc + 8 + ((ins << 8) >> 6);
                    if ((ins & (1 << 24)) != 0) {
                        e.aload(2); e.iconst(14); e.iconst(curPc + 4); e.op(OP_IASTORE);
                    }
                    e.aload(2); e.iconst(15); e.iconst(target); e.op(OP_IASTORE);
                    e.iconst(len);
                    e.op(OP_IRETURN);
                    return JvmBytecodeEmitter.defineAndInstantiate(MethodHandles.lookup(), e.toClassBytes(), Block.class);
                }

                if (!emitArmInsn(e, ins, curPc)) {
                    e.aload(2); e.iconst(15); e.iconst(curPc + 4); e.op(OP_IASTORE);
                    e.aload(1); e.iconst(ins); e.iconst(curPc);
                    e.invokeVirtual(CPU_CLASS, "execDecodedArm", "(II)V");
                    if (isLast) {
                        e.iconst(len);
                        e.op(OP_IRETURN);
                        return JvmBytecodeEmitter.defineAndInstantiate(MethodHandles.lookup(), e.toClassBytes(), Block.class);
                    }
                }

                if (!isLast && maySideEffect(ins)) {
                    Label cont = e.newLabel();
                    e.aload(1);
                    e.iconst(block.inMainRam ? 1 : 0);
                    e.iconst(block.startPage);
                    e.iconst(block.endPage);
                    e.iconst(block.startVer);
                    e.iconst(block.endVer);
                    e.iconst(block.globalVer);
                    e.invokeVirtual(CPU_CLASS, "canContinueBlock", "(ZIIIII)Z");
                    e.branch(OP_IFNE, cont);
                    e.aload(2); e.iconst(15); e.iconst(curPc + 4); e.op(OP_IASTORE);
                    e.iconst(i + 1);
                    e.op(OP_IRETURN);
                    e.bindLabel(cont);
                }
            }

            e.aload(2); e.iconst(15); e.iconst(startPc + (len << 2)); e.op(OP_IASTORE);
            e.iconst(len);
            e.op(OP_IRETURN);
            return JvmBytecodeEmitter.defineAndInstantiate(MethodHandles.lookup(), e.toClassBytes(), Block.class);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean emitArmInsn(JvmBytecodeEmitter e, int ins, int curPc) {
        if ((ins >>> 28) != 14) return false; // Unconditional AL fast path
        int group = (ins >>> 25) & 7;
        int rn = (ins >>> 16) & 15;
        int rd = (ins >>> 12) & 15;

        if (group == 1) {
            int aluOp = (ins >>> 21) & 15;
            boolean s = (ins & (1 << 20)) != 0;
            if (!s && aluOp >= 8 && aluOp <= 11) return false; // MSR imm
            int imm = Integer.rotateRight(ins & 255, ((ins >>> 8) & 15) * 2);
            if (!s && rd != 15) {
                return emitAluImm(e, aluOp, rn, rd, imm, curPc);
            }
            if (s && aluOp == 10) { // CMP rn, #imm
                e.aload(1);
                emitLoadReg(e, rn, curPc);
                e.iconst(imm);
                e.invokeVirtual(CPU_CLASS, "jitCmp", "(II)V");
                return true;
            }
            return false;
        }

        if (group == 0 && (ins & 0xff0) == 0) {
            int aluOp = (ins >>> 21) & 15;
            boolean s = (ins & (1 << 20)) != 0;
            int rm = ins & 15;
            if (!s && rd != 15 && (aluOp < 8 || aluOp > 11)) {
                return emitAluReg(e, aluOp, rn, rd, rm, curPc);
            }
            if (s && aluOp == 10) { // CMP rn, rm
                e.aload(1);
                emitLoadReg(e, rn, curPc);
                emitLoadReg(e, rm, curPc);
                e.invokeVirtual(CPU_CLASS, "jitCmp", "(II)V");
                return true;
            }
            return false;
        }

        // Pre-indexed no-writeback immediate 32-bit LDR / STR (rd != 15)
        if (group == 2 && (ins & 0x01600000) == 0x01000000 && rd != 15) {
            int off = ins & 4095;
            boolean up = (ins & (1 << 23)) != 0;
            boolean load = (ins & (1 << 20)) != 0;
            emitLoadReg(e, rn, curPc);
            if (off != 0) {
                e.iconst(up ? off : -off);
                e.op(OP_IADD);
            }
            e.istore(4);
            if (load) {
                e.aload(2); e.iconst(rd);
                e.aload(1); e.iload(4);
                e.invokeVirtual(CPU_CLASS, "jitLdr32", "(I)I");
                e.op(OP_IASTORE);
            } else {
                e.aload(1); e.iload(4);
                e.aload(2); e.iconst(rd); e.op(OP_IALOAD);
                e.invokeVirtual(CPU_CLASS, "jitStr32", "(II)V");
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

    private static boolean emitAluImm(JvmBytecodeEmitter e, int op, int rn, int rd, int imm, int curPc) {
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

    private static boolean emitAluReg(JvmBytecodeEmitter e, int op, int rn, int rd, int rm, int curPc) {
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
