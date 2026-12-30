// SPDX-License-Identifier: MIT
package org.emu.n64;

import org.emu.core.CodePageInvalidator;
import org.emu.core.JitAsyncCompiler;
import org.emu.core.JitCodeBudgetLru;
import org.emu.core.JitStats;
import org.emu.core.JvmBytecodeEmitter;

import java.lang.invoke.MethodHandles;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.emu.core.JvmBytecodeEmitter.*;

/**
 * Clean-room 4 KiB page-indexed basic-block/superblock cache and asynchronous JVM bytecode
 * dynamic recompiler (JIT) for the Nintendo 64 NEC VR4300 (MIPS III) CPU.
 *
 * <p>Architecture (inspired by public NEC VR4300 documentation, n64brew, and Mupen64Plus/ares
 * block-caching principles, plus TouEmu's A2/A3 JIT architecture, written completely from scratch
 * under MIT):
 * <ul>
 *   <li><b>Collision-Free 4 KiB Page Table:</b> lazily allocates {@code CachedBlock[1024]} pages
 *       covering all 4 MiB of RDRAM (1024 pages) with full virtual KSEG0/KSEG1 PC tags, zero
 *       hash collisions, preserved execution counters across page re-decoding, and 64-byte
 *       cache-line SMC revalidation ({@link CodePageInvalidator#markCodeLine}).</li>
 *   <li><b>Code-Budget LRU Eviction:</b> replaces the legacy 128-class hard cap with a configurable
 *       generated-code memory budget ({@link JitCodeBudgetLru}, default 96 MiB), evicting the
 *       coldest compiled blocks and detaching references so HotSpot unloads their hidden classes.</li>
 *   <li><b>Asynchronous Background Compilation:</b> compiles hot blocks/superblocks off the
 *       emulation thread on a single low-priority daemon thread ({@link JitAsyncCompiler})
 *       with a bounded queue and lock-free ready-queue handoff.</li>
 *   <li><b>Superblocks, Self-Loops, Direct Chaining &amp; Register Locals:</b> uses an abstract
 *       {@link Block} superclass (O(1) {@code invokevirtual}), inlines unconditional {@code J} and
 *       short pure leaf {@code JAL..JR $ra} calls, keeps hot MIPS GPRs in JVM {@code long} locals
 *       across tight self-loops, compiles {@code MULT/MULTU/DIV/DIVU/MFHI/MFLO}, branch-likely
 *       ({@code BEQL/BNEL/BLEZL/BGTZL/BLTZL/BGEZL}), and CU1-guarded FPU ops while preserving
 *       bit-exact VR4300 semantics ({@code $zero == 0}, CP0 {@code Count}, exact {@code Fault}
 *       offsets, and SMC/MMIO aborts).</li>
 * </ul>
 */
final class MipsJit implements AutoCloseable {
    static final int MAX_BLOCK_INSNS = 64;
    private static final int MAX_SUPERBLOCK_SEGMENTS = 4;
    private static final int MAX_LEAF_INSNS = 16;
    private static final int MIN_JIT_BLOCK_INSNS = 2;
    private static final int MAX_LOCAL_REGS = 6;
    private static final int MAX_CHAIN_STEPS = 32;

    static final byte KIND_NORMAL = 0;
    static final byte KIND_INLINED_J = 1;
    static final byte KIND_INLINED_JAL = 2;
    static final byte KIND_INLINED_JR = 3;
    static final byte KIND_DELAY_OF_INLINED = 4;

    private static final int PAGE_SHIFT = CodePageInvalidator.DEFAULT_PAGE_SHIFT; // 12 (4 KiB)
    private static final int PAGE_SLOTS = 1 << (PAGE_SHIFT - 2);                  // 1024 MIPS insns/page
    private static final int PAGE_SLOT_MASK = PAGE_SLOTS - 1;

    private static final int COMPILE_NONE = 0;
    private static final int COMPILE_QUEUED = 1;
    private static final int COMPILE_READY = 2;
    private static final int COMPILE_FAILED = 3;

    private static final String CPU_CLASS = "org/emu/n64/MipsCpu";
    private static final String SUPER_CLASS = "org/emu/n64/MipsJit$Block";
    private static final String METHOD_DESC = "(L" + CPU_CLASS + ";[J[BI)I";
    private static final AtomicInteger CLASS_SEQ = new AtomicInteger();

    // Fixed local variable slots in compiled Block.run(cpu, r, rdram, budget)
    private static final int LOCAL_ADDR = 5;    // int: effective address or branch target PC
    private static final int LOCAL_RAN = 6;     // int: accumulated executed instructions in self-loop
    private static final int LOCAL_TMP = 7;     // long (slots 7..8): scratch temporary ONLY (never holds addr!)
    private static final int LOCAL_REGS_BASE = 9; // long[MAX_LOCAL_REGS] at 9, 11, 13, 15, 17, 19

    /** Abstract base class for O(1) {@code invokevirtual} dispatch (avoids megamorphic itables). */
    abstract static class Block {
        int ver0;
        int ver1;
        int[] extraPages;
        int[] extraVers;
        Block() {}
        abstract int run(MipsCpu cpu, long[] r, byte[] rdram, int budget);
    }

    private record CompiledResult(CachedBlock block, Block fn, int footprintBytes, long compileNanos) {}

    static final class CachedBlock {
        final int startPc;
        final int startSlot;
        final int length;
        final int[] insns;
        final int[] pcs;          // null for contiguous blocks; non-null for superblocks
        final byte[] insnKind;    // null for contiguous blocks; non-null for superblocks
        final int fallthroughPc;
        final int startPage;
        final int endPage;
        int startVer;
        int endVer;
        final int[] extraPages;
        final int[] extraVers;
        final int globalVer;
        final boolean hasBranchDelay;
        final boolean usesFpu;
        final boolean superblock;
        final JitCodeBudgetLru.Node<CachedBlock> lruNode;

        int hits;
        volatile Block compiled;
        int compileState;
        boolean invalidated;
        CachedBlock linkedNext;
        int linkedNextPc;
        CachedBlock linkedBranch;
        int linkedBranchPc;

        CachedBlock(int startPc, int startSlot, int length, int[] insns, int[] pcs, byte[] insnKind,
                    int fallthroughPc, int startPage, int endPage, int startVer, int endVer,
                    int[] extraPages, int[] extraVers, int globalVer,
                    boolean hasBranchDelay, boolean usesFpu, boolean superblock, int initialHits) {
            this.startPc = startPc;
            this.startSlot = startSlot;
            this.length = length;
            this.insns = insns;
            this.pcs = pcs;
            this.insnKind = insnKind;
            this.fallthroughPc = fallthroughPc;
            this.startPage = startPage;
            this.endPage = endPage;
            this.startVer = startVer;
            this.endVer = endVer;
            this.extraPages = extraPages;
            this.extraVers = extraVers;
            this.globalVer = globalVer;
            this.hasBranchDelay = hasBranchDelay;
            this.usesFpu = usesFpu;
            this.superblock = superblock;
            this.hits = initialHits;
            this.lruNode = new JitCodeBudgetLru.Node<>(this);
        }
    }

    private final byte[] rdram;
    private final int rdramLimit;
    private final int totalPages;
    private final CachedBlock[][] pageTable;
    private final int[][] hitTable;
    private final int[] decodeInsns = new int[MAX_BLOCK_INSNS];
    private final int[] decodePcs = new int[MAX_BLOCK_INSNS];
    private final byte[] decodeKind = new byte[MAX_BLOCK_INSNS];
    private final int[] scratchPages = new int[16];
    private final int[] leafInsns = new int[MAX_LEAF_INSNS + 2];
    private final int[] leafPcs = new int[MAX_LEAF_INSNS + 2];

    private final CodePageInvalidator codePages;
    private final JitStats stats = new JitStats();
    private final JitCodeBudgetLru<CachedBlock> lru = new JitCodeBudgetLru<>();
    private final JitAsyncCompiler asyncCompiler = new JitAsyncCompiler("N64");
    private final ConcurrentLinkedQueue<CompiledResult> readyQueue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger pendingReadyCount = new AtomicInteger();

    private boolean jitEnabled = JvmBytecodeEmitter.isJitSupported();
    private int compileThreshold = JitCodeBudgetLru.resolveConfiguredCompileThreshold();
    private int compileEpoch;
    private long jitExecutions;
    private long cachedInterpExecutions;
    private int lruTouchCounter;
    private int readyPollCounter;

    MipsJit(N64Memory bus) {
        this.rdram = bus.rdram();
        this.rdramLimit = rdram.length - 4;
        this.codePages = bus.codePages();
        this.totalPages = Math.max(1, (rdram.length + (1 << PAGE_SHIFT) - 1) >>> PAGE_SHIFT);
        this.pageTable = new CachedBlock[totalPages][];
        this.hitTable = new int[totalPages][];
    }

    boolean isJitEnabled() { return jitEnabled; }
    void setJitEnabled(boolean enabled) { this.jitEnabled = enabled && JvmBytecodeEmitter.isJitSupported(); }
    int compiledBlockCount() {
        drainReadyQueue();
        return lru.liveCount();
    }
    long jitExecutions() { return jitExecutions; }
    long cachedInterpExecutions() { return cachedInterpExecutions; }
    JitStats stats() { return stats; }

    void setCodeBudgetBytes(long maxBytes) {
        drainReadyQueue();
        lru.setMaxBytes(maxBytes, this::onEvictBlock);
    }

    void setAsyncEnabled(boolean enabled) { asyncCompiler.setAsyncEnabled(enabled); }

    void setCompileThreshold(int threshold) {
        this.compileThreshold = Math.max(1, Math.min(4096, threshold));
    }

    boolean awaitCompileIdle(long timeoutMs) {
        boolean idle = asyncCompiler.awaitIdle(timeoutMs);
        drainReadyQueue();
        return idle;
    }

    String lastCompileThreadName() { return asyncCompiler.lastCompileThreadName(); }

    JitStats.Snapshot statsSnapshot() {
        drainReadyQueue();
        return stats.snapshot(
                lru.liveCount(), jitExecutions, cachedInterpExecutions, codePages,
                lru.evictedTotal(), lru.usedBytes(), lru.maxBytes(),
                asyncCompiler.inFlightCount());
    }

    void clear() {
        compileEpoch++;
        asyncCompiler.clearPending();
        readyQueue.clear();
        pendingReadyCount.set(0);
        lru.clear(this::onEvictBlock);
        lru.resetCounters();
        Arrays.fill(pageTable, null);
        Arrays.fill(hitTable, null);
        jitExecutions = 0L;
        cachedInterpExecutions = 0L;
        stats.reset();
    }

    @Override
    public void close() {
        compileEpoch++;
        asyncCompiler.close();
        readyQueue.clear();
        pendingReadyCount.set(0);
        lru.clear(this::onEvictBlock);
        Arrays.fill(pageTable, null);
        Arrays.fill(hitTable, null);
    }

    private void onEvictBlock(CachedBlock victim) {
        if (victim == null) return;
        victim.compiled = null;
        if (!victim.invalidated) {
            victim.compileState = COMPILE_NONE;
        }
        victim.linkedNext = null;
        victim.linkedNextPc = 0;
        victim.linkedBranch = null;
        victim.linkedBranchPc = 0;
    }

    void drainReadyQueue() {
        if (pendingReadyCount.get() == 0) return;
        CompiledResult res;
        while ((res = readyQueue.poll()) != null) {
            pendingReadyCount.decrementAndGet();
            CachedBlock block = res.block();
            if (block.invalidated || !isBlockValid(block)) {
                block.compileState = COMPILE_NONE;
                continue;
            }
            if (res.fn() == null) {
                block.compileState = COMPILE_FAILED;
                continue;
            }
            Block fn = res.fn();
            fn.ver0 = block.startVer;
            fn.ver1 = block.endVer;
            fn.extraPages = block.extraPages;
            fn.extraVers = block.extraVers;
            block.compiled = fn;
            block.compileState = COMPILE_READY;
            lru.register(block.lruNode, res.footprintBytes(), this::onEvictBlock);
            stats.recordCompileCompleted(block.superblock, res.compileNanos());
        }
    }

    boolean isBlockValidFast(CachedBlock block) {
        if (block.extraPages == null) {
            return codePages.isValidFast(block.startPage, block.endPage, block.startVer, block.endVer, block.globalVer);
        }
        return codePages.isValidPages(block.extraPages, block.extraVers, block.globalVer);
    }

    boolean isBlockValid(CachedBlock block) {
        if (isBlockValidFast(block)) return true;
        if (block.globalVer != codePages.globalVersion()) return false;
        return revalidateIfUnchanged(block);
    }

    private boolean revalidateIfUnchanged(CachedBlock block) {
        int len = block.length;
        int[] insns = block.insns;
        int[] pcs = block.pcs;
        int startPc = block.startPc;
        for (int i = 0; i < len; i++) {
            int phys = (pcs != null ? pcs[i] : startPc + (i << 2)) & 0x1fffffff;
            if (phys > rdramLimit || (int) N64Memory.BE_INT.get(rdram, phys) != insns[i]) {
                return false;
            }
        }
        // Code bytes match: re-mark exact 64-byte lines and refresh version stamps without recompiling.
        for (int i = 0; i < len; i++) {
            int phys = (pcs != null ? pcs[i] : startPc + (i << 2)) & 0x1fffffff;
            codePages.markCodeLine(phys, rdram);
        }
        block.startVer = codePages.pageVersionFast(block.startPage);
        block.endVer = codePages.pageVersionFast(block.endPage);
        if (block.extraPages != null) {
            for (int i = 0; i < block.extraPages.length; i++) {
                block.extraVers[i] = codePages.pageVersionFast(block.extraPages[i]);
            }
        }
        Block fn = block.compiled;
        if (fn != null) {
            fn.ver0 = block.startVer;
            fn.ver1 = block.endVer;
            fn.extraVers = block.extraVers;
        }
        return true;
    }

    private void detachInvalidated(CachedBlock old, CachedBlock[] page, int slot) {
        if (old == null) return;
        old.invalidated = true;
        lru.remove(old.lruNode);
        old.compiled = null;
        old.linkedNext = null;
        old.linkedBranch = null;
        if (page != null && page[slot] == old) {
            page[slot] = null;
        }
    }

    CachedBlock lookupLinkedOrDecode(CachedBlock prev, int startPc) {
        if ((++readyPollCounter & 31) == 0 && pendingReadyCount.get() > 0) {
            drainReadyQueue();
        }
        if (prev != null) {
            if (prev.linkedNextPc == startPc) {
                CachedBlock next = prev.linkedNext;
                if (next != null && !next.invalidated && isBlockValid(next)) {
                    stats.recordLinkedHit();
                    return next;
                }
                prev.linkedNext = null;
                prev.linkedNextPc = 0;
            } else if (prev.linkedBranchPc == startPc) {
                CachedBlock br = prev.linkedBranch;
                if (br != null && !br.invalidated && isBlockValid(br)) {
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
        int pageIdx = phys >>> PAGE_SHIFT;
        if (pageIdx >= totalPages) return null;
        int slot = (phys >>> 2) & PAGE_SLOT_MASK;

        CachedBlock[] page = pageTable[pageIdx];
        if (page != null) {
            CachedBlock entry = page[slot];
            if (entry != null) {
                if (entry.startPc == startPc && isBlockValid(entry)) {
                    stats.recordHit();
                    return entry;
                }
                // Preserve accumulated execution count across invalidation / KSEG0<->KSEG1 switch
                int[] hitsArr = hitTable[pageIdx];
                if (hitsArr != null && entry.startPc == startPc) {
                    hitsArr[slot] = entry.hits;
                }
                detachInvalidated(entry, page, slot);
            }
        }

        stats.recordMiss();
        int[] hitsArr = hitTable[pageIdx];
        int priorHits = hitsArr != null ? hitsArr[slot] : 0;

        CachedBlock decoded = decodeBlock(startPc, phys, pageIdx, slot, priorHits);
        if (decoded == null) return null;

        if (page == null) {
            page = new CachedBlock[PAGE_SLOTS];
            pageTable[pageIdx] = page;
        }
        if (hitsArr == null) {
            hitsArr = new int[PAGE_SLOTS];
            hitTable[pageIdx] = hitsArr;
        }
        page[slot] = decoded;
        hitsArr[slot] = priorHits;
        return decoded;
    }

    /**
     * Executes a chain of up to {@value #MAX_CHAIN_STEPS} directly linked compiled blocks
     * without returning to {@link MipsCpu#run(int)} on every block boundary.
     */
    int executeCompiledChain(CachedBlock first, MipsCpu cpu, long[] r, int maxSteps,
                             boolean rspActive, N64Memory bus) {
        CachedBlock cur = first;
        int totalExecuted = 0;
        int rem = maxSteps;
        int linkedHits = 0;
        boolean cu1 = (cpu.cp0Status() & 0x20000000) != 0;

        for (int step = 0; step < MAX_CHAIN_STEPS; step++) {
            Block fn = cur.compiled;
            if (fn == null || cur.length > rem || (cur.usesFpu && !cu1)) {
                break;
            }
            cur.hits++;
            if ((++lruTouchCounter & 15) == 0) {
                lru.touch(cur.lruNode);
            }
            jitExecutions++;
            int executed = fn.run(cpu, r, rdram, rem);
            totalExecuted += executed;
            rem -= executed;

            if (rem < 2 || bus.interruptPending() || (!rspActive && !bus.rspHalted())) {
                break;
            }
            int nextPc = cpu.pc;
            CachedBlock next = null;
            if (cur.linkedNextPc == nextPc) {
                CachedBlock cand = cur.linkedNext;
                if (cand != null && !cand.invalidated && cand.compiled != null && isBlockValidFast(cand)) {
                    next = cand;
                    linkedHits++;
                }
            } else if (cur.linkedBranchPc == nextPc) {
                CachedBlock cand = cur.linkedBranch;
                if (cand != null && !cand.invalidated && cand.compiled != null && isBlockValidFast(cand)) {
                    next = cand;
                    linkedHits++;
                }
            }
            if (next == null && (nextPc & 0xc0000003) == 0x80000000) {
                int phys = nextPc & 0x1fffffff;
                if (phys <= rdramLimit) {
                    int pIdx = phys >>> PAGE_SHIFT;
                    CachedBlock[] page = pIdx < totalPages ? pageTable[pIdx] : null;
                    if (page != null) {
                        CachedBlock cand = page[(phys >>> 2) & PAGE_SLOT_MASK];
                        if (cand != null && cand.startPc == nextPc && !cand.invalidated
                                && cand.compiled != null && isBlockValidFast(cand)) {
                            next = cand;
                            if (cur.linkedNext == null) {
                                cur.linkedNext = cand;
                                cur.linkedNextPc = nextPc;
                            } else if (cur.linkedNextPc != nextPc) {
                                cur.linkedBranch = cand;
                                cur.linkedBranchPc = nextPc;
                            }
                            linkedHits++;
                        }
                    }
                }
            }
            if (next == null || next.length > rem || (next.usesFpu && !cu1)) {
                break;
            }
            cur = next;
        }
        if (linkedHits > 0) {
            stats.recordLinkedHits(linkedHits);
        }
        stats.recordJitInstructions(totalExecuted);
        return totalExecuted;
    }

    int executeBlock(CachedBlock block, MipsCpu cpu, long[] r, int maxSteps) {
        if ((++readyPollCounter & 31) == 0 && pendingReadyCount.get() > 0) {
            drainReadyQueue();
        }
        int hits = ++block.hits;
        int[] hitsArr = hitTable[block.startPage];
        if (hitsArr != null) {
            hitsArr[block.startSlot] = hits;
        }

        Block fn = block.compiled;
        if (fn != null && jitEnabled) {
            if ((++lruTouchCounter & 15) == 0) {
                lru.touch(block.lruNode);
            }
            jitExecutions++;
            int executed = fn.run(cpu, r, rdram, maxSteps);
            stats.recordJitInstructions(executed);
            return executed;
        }

        if (jitEnabled && block.compileState == COMPILE_NONE && hits >= compileThreshold
                && block.length >= MIN_JIT_BLOCK_INSNS) {
            submitCompile(block);
            if (!asyncCompiler.isAsyncEnabled()) {
                drainReadyQueue();
                fn = block.compiled;
                if (fn != null) {
                    lru.touch(block.lruNode);
                    jitExecutions++;
                    int executed = fn.run(cpu, r, rdram, maxSteps);
                    stats.recordJitInstructions(executed);
                    return executed;
                }
            }
        }

        // Tier 1 cached basic-block interpreter (also used on Android ART)
        cachedInterpExecutions++;
        int executed = cpu.runCachedBlockInterpreted(block);
        stats.recordInterpInstructions(executed);
        return executed;
    }

    private void submitCompile(CachedBlock block) {
        block.compileState = COMPILE_QUEUED;
        final int epoch = this.compileEpoch;
        boolean accepted = asyncCompiler.trySubmit(() -> {
            if (epoch != this.compileEpoch || block.invalidated) return;
            long t0 = System.nanoTime();
            CompileOutput out = compileBlock(block);
            long elapsed = System.nanoTime() - t0;
            if (epoch != this.compileEpoch || block.invalidated) return;
            readyQueue.add(new CompiledResult(
                    block,
                    out != null ? out.fn : null,
                    out != null ? out.footprintBytes : 0,
                    elapsed));
            pendingReadyCount.incrementAndGet();
        });
        if (accepted) {
            stats.recordAsyncQueued();
        } else {
            block.compileState = COMPILE_NONE;
            stats.recordAsyncDropped();
        }
    }

    // ---- Decoding & Superblock Formation ----

    private CachedBlock decodeBlock(int startPc, int physStart, int startPage, int startSlot, int priorHits) {
        int[] buf = decodeInsns;
        int[] pcs = decodePcs;
        byte[] kinds = decodeKind;
        int len = 0;
        int curPc = startPc;
        int curPhys = physStart;
        int segments = 1;
        boolean hasBranchDelay = false;
        boolean usesFpu = false;
        boolean superblock = false;

        while (len < MAX_BLOCK_INSNS && curPhys <= rdramLimit) {
            int insn = (int) N64Memory.BE_INT.get(rdram, curPhys);
            if (isCp0OrTrapOrCache(insn)) {
                break;
            }
            if (isFpuBranch(insn)) {
                if (len + 2 <= MAX_BLOCK_INSNS && curPhys + 4 <= rdramLimit) {
                    int delay = (int) N64Memory.BE_INT.get(rdram, curPhys + 4);
                    if (isSafeDelaySlot(delay)) {
                        buf[len] = insn;
                        pcs[len] = curPc;
                        kinds[len] = KIND_NORMAL;
                        len++;
                        buf[len] = delay;
                        pcs[len] = curPc + 4;
                        kinds[len] = KIND_NORMAL;
                        len++;
                        hasBranchDelay = true;
                        usesFpu = true;
                        curPc += 8;
                    }
                }
                break;
            }
            if (isBranchOrJump(insn)) {
                // Keep classic idle loop (BEQ r0, r0, -4; NOP) in MipsCpu's fast-forward detector.
                if (len == 0 && insn == 0x1000ffff && curPhys + 4 <= rdramLimit
                        && (int) N64Memory.BE_INT.get(rdram, curPhys + 4) == 0) {
                    return null;
                }
                // Try superblock inlining for unconditional J target
                int op = insn >>> 26;
                if (op == 2 && segments < MAX_SUPERBLOCK_SEGMENTS && len + 4 <= MAX_BLOCK_INSNS
                        && curPhys + 4 <= rdramLimit) {
                    int delay = (int) N64Memory.BE_INT.get(rdram, curPhys + 4);
                    int target = ((curPc + 4) & 0xf0000000) | ((insn & 0x03ffffff) << 2);
                    if (isSafeDelaySlot(delay) && isInRdram(target) && target != startPc
                            && target != curPc && target != curPc + 4
                            && !pcVisited(pcs, len, target)) {
                        if (isFpuInsn(delay)) usesFpu = true;
                        buf[len] = insn;
                        pcs[len] = curPc;
                        kinds[len] = KIND_INLINED_J;
                        len++;
                        buf[len] = delay;
                        pcs[len] = curPc + 4;
                        kinds[len] = KIND_DELAY_OF_INLINED;
                        len++;
                        curPc = target;
                        curPhys = target & 0x1fffffff;
                        segments++;
                        superblock = true;
                        continue;
                    }
                }
                // Try superblock inlining for short pure leaf JAL target .. JR $ra
                if (op == 3 && segments < MAX_SUPERBLOCK_SEGMENTS && curPhys + 4 <= rdramLimit) {
                    int callDelay = (int) N64Memory.BE_INT.get(rdram, curPhys + 4);
                    int target = ((curPc + 4) & 0xf0000000) | ((insn & 0x03ffffff) << 2);
                    int resumePc = curPc + 8;
                    if (isSafeDelaySlot(callDelay) && !writesReg(callDelay, 31)
                            && isInRdram(target) && isInRdram(resumePc)
                            && target != startPc && target != curPc && target != curPc + 4
                            && !pcVisited(pcs, len, target)) {
                        int leafCount = scanPureLeaf(target, MAX_BLOCK_INSNS - len - 2);
                        if (leafCount >= 2) {
                            if (isFpuInsn(callDelay)) usesFpu = true;
                            buf[len] = insn;
                            pcs[len] = curPc;
                            kinds[len] = KIND_INLINED_JAL;
                            len++;
                            buf[len] = callDelay;
                            pcs[len] = curPc + 4;
                            kinds[len] = KIND_DELAY_OF_INLINED;
                            len++;
                            for (int k = 0; k < leafCount; k++) {
                                int lInsn = leafInsns[k];
                                if (isFpuInsn(lInsn)) usesFpu = true;
                                buf[len] = lInsn;
                                pcs[len] = leafPcs[k];
                                if (k == leafCount - 2) kinds[len] = KIND_INLINED_JR;
                                else if (k == leafCount - 1) kinds[len] = KIND_DELAY_OF_INLINED;
                                else kinds[len] = KIND_NORMAL;
                                len++;
                            }
                            curPc = resumePc;
                            curPhys = resumePc & 0x1fffffff;
                            segments++;
                            superblock = true;
                            continue;
                        }
                    }
                }
                if (isCompilableBranch(insn) && len + 2 <= MAX_BLOCK_INSNS && curPhys + 4 <= rdramLimit) {
                    int delay = (int) N64Memory.BE_INT.get(rdram, curPhys + 4);
                    if (isSafeDelaySlot(delay)) {
                        if (isFpuInsn(delay)) usesFpu = true;
                        buf[len] = insn;
                        pcs[len] = curPc;
                        kinds[len] = KIND_NORMAL;
                        len++;
                        buf[len] = delay;
                        pcs[len] = curPc + 4;
                        kinds[len] = KIND_NORMAL;
                        len++;
                        hasBranchDelay = true;
                        curPc += 8;
                    }
                }
                break;
            }
            if (!isCompilableStraightInsn(insn)) {
                break;
            }
            if (isFpuInsn(insn)) usesFpu = true;
            buf[len] = insn;
            pcs[len] = curPc;
            kinds[len] = KIND_NORMAL;
            len++;
            curPc += 4;
            curPhys += 4;
        }
        if (len < 2) return null;

        // Collect unique 4 KiB pages and mark exact 64-byte cache lines for SMC
        int uniqueCount = 0;
        int endPage = startPage;
        for (int i = 0; i < len; i++) {
            int p = pcs[i] & 0x1fffffff;
            codePages.markCodeLine(p, rdram);
            int pg = p >>> PAGE_SHIFT;
            endPage = pg;
            boolean seen = false;
            for (int u = 0; u < uniqueCount; u++) {
                if (scratchPages[u] == pg) { seen = true; break; }
            }
            if (!seen && uniqueCount < scratchPages.length) {
                scratchPages[uniqueCount++] = pg;
            }
        }
        int globalVer = codePages.globalVersion();
        int startVer = codePages.pageVersionFast(startPage);
        int endVer = codePages.pageVersionFast(endPage);
        int[] extraPages = null;
        int[] extraVers = null;
        if (uniqueCount > 2 || (uniqueCount == 2 && scratchPages[0] != startPage && scratchPages[1] != endPage)
                || (superblock && uniqueCount > 1)) {
            extraPages = Arrays.copyOf(scratchPages, uniqueCount);
            extraVers = new int[uniqueCount];
            for (int i = 0; i < uniqueCount; i++) {
                extraVers[i] = codePages.pageVersionFast(extraPages[i]);
            }
        } else if (uniqueCount == 2) {
            endPage = (scratchPages[0] == startPage) ? scratchPages[1] : scratchPages[0];
            endVer = codePages.pageVersionFast(endPage);
        }

        int[] trimmedInsns = Arrays.copyOf(buf, len);
        int[] trimmedPcs = superblock ? Arrays.copyOf(pcs, len) : null;
        byte[] trimmedKind = superblock ? Arrays.copyOf(kinds, len) : null;
        return new CachedBlock(startPc, startSlot, len, trimmedInsns, trimmedPcs, trimmedKind,
                curPc, startPage, endPage, startVer, endVer, extraPages, extraVers, globalVer,
                hasBranchDelay, usesFpu, superblock, priorHits);
    }

    /**
     * Scans a short pure leaf subroutine starting at {@code entryPc} that terminates with
     * {@code JR $ra} + safe delay slot without modifying {@code $ra} or branching elsewhere.
     * Returns total leaf instruction count (including {@code JR $ra} + delay) or 0 if not eligible.
     */
    private int scanPureLeaf(int entryPc, int maxInsns) {
        int limit = Math.min(MAX_LEAF_INSNS, maxInsns - 2);
        if (limit < 0) return 0;
        int count = 0;
        int pc = entryPc;
        int phys = pc & 0x1fffffff;
        while (count <= limit && phys <= rdramLimit) {
            int insn = (int) N64Memory.BE_INT.get(rdram, phys);
            if (insn == 0x03e00008) { // JR $ra
                if (phys + 4 > rdramLimit) return 0;
                int retDelay = (int) N64Memory.BE_INT.get(rdram, phys + 4);
                if (!isSafeDelaySlot(retDelay) || writesReg(retDelay, 31)) return 0;
                leafInsns[count] = insn;
                leafPcs[count] = pc;
                count++;
                leafInsns[count] = retDelay;
                leafPcs[count] = pc + 4;
                count++;
                return count;
            }
            if (count == limit) return 0;
            if (isCp0OrTrapOrCache(insn) || isBranchOrJump(insn) || isFpuBranch(insn)) return 0;
            if (!isCompilableStraightInsn(insn) || writesReg(insn, 31)) return 0;
            leafInsns[count] = insn;
            leafPcs[count] = pc;
            count++;
            pc += 4;
            phys += 4;
        }
        return 0;
    }

    private boolean isInRdram(int pc) {
        return (pc & 0xc0000003) == 0x80000000 && (pc & 0x1fffffff) <= rdramLimit;
    }

    private static boolean pcVisited(int[] pcs, int len, int target) {
        for (int i = 0; i < len; i++) {
            if (pcs[i] == target) return true;
        }
        return false;
    }

    private static boolean isCp0OrTrapOrCache(int insn) {
        int op = insn >>> 26;
        if (op == 16 || op == 47 || op == 48 || op == 52 || op == 56 || op == 60) return true; // CP0, CACHE, LL/SC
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

    private static boolean isFpuInsn(int insn) {
        int op = insn >>> 26;
        return op == 17 || op == 49 || op == 53 || op == 57 || op == 61;
    }

    private static boolean isFpuBranch(int insn) {
        if ((insn >>> 26) != 17) return false;
        int rs = (insn >>> 21) & 31;
        int rt = (insn >>> 16) & 31;
        return rs == 8 && rt <= 3; // BC1F, BC1T, BC1FL, BC1TL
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
        if (op == 2 || op == 3 || (op >= 4 && op <= 7) || (op >= 20 && op <= 23)) return true;
        if (op == 1) {
            int rt = (insn >>> 16) & 31;
            return rt == 0 || rt == 1 || rt == 2 || rt == 3
                    || rt == 16 || rt == 17 || rt == 18 || rt == 19; // BLTZ/BGEZ/L/AL/ALL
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
                    || fn == 15 || fn == 16 || fn == 17 || fn == 18 || fn == 19
                    || fn == 20 || fn == 22 || fn == 23
                    || fn == 24 || fn == 25 || fn == 26 || fn == 27
                    || fn == 33 || fn == 35 || fn == 36 || fn == 37 || fn == 38 || fn == 39
                    || fn == 42 || fn == 43 || fn == 45 || fn == 47
                    || fn == 56 || fn == 58 || fn == 59 || fn == 60 || fn == 62 || fn == 63;
        }
        return isSafeFpuAlu(insn);
    }

    private static boolean isSafeFpuAlu(int insn) {
        if ((insn >>> 26) != 17) return false;
        int rs = (insn >>> 21) & 31;
        if (rs == 0 || rs == 1 || rs == 4 || rs == 5) {
            return (insn & 0x7ff) == 0; // MFC1, DMFC1, MTC1, DMTC1
        }
        if (rs == 16 || rs == 17) {
            int fn = insn & 63;
            return fn <= 15 || fn == 32 || fn == 33 || fn == 36 || fn == 37 || fn >= 48;
        }
        if (rs == 20 || rs == 21) {
            int fn = insn & 63;
            return fn == 32 || fn == 33; // CVT.S.W, CVT.D.W, CVT.S.L, CVT.D.L
        }
        return false;
    }

    private static boolean isCompilableStraightInsn(int insn) {
        if (isSafeDelaySlot(insn)) return true;
        int op = insn >>> 26;
        // GPR loads/stores + FPU loads/stores (LWC1, LDC1, SWC1, SDC1)
        return op == 32 || op == 33 || op == 35 || op == 36 || op == 37 || op == 39 || op == 55
                || op == 40 || op == 41 || op == 43 || op == 63
                || op == 49 || op == 53 || op == 57 || op == 61;
    }

    private static boolean writesReg(int insn, int targetReg) {
        if (insn == 0 || targetReg == 0) return false;
        int op = insn >>> 26;
        if (op == 0) {
            int fn = insn & 63;
            if (fn == 8 || fn == 15 || fn == 17 || fn == 19 || (fn >= 24 && fn <= 31)) return false;
            return ((insn >>> 11) & 31) == targetReg;
        }
        if (op == 17) {
            int rs = (insn >>> 21) & 31;
            if (rs == 0 || rs == 1) return ((insn >>> 16) & 31) == targetReg;
            return false;
        }
        if (op == 40 || op == 41 || op == 43 || op == 49 || op == 53 || op == 57 || op == 61 || op == 63) {
            return false;
        }
        return ((insn >>> 16) & 31) == targetReg;
    }

    // ---- Tier 2: JVM Bytecode Compilation ----

    private record CompileOutput(Block fn, int footprintBytes) {}

    private static final class EmitCtx {
        final JvmBytecodeEmitter e;
        final int[] regToSlot = new int[32]; // -1 if not cached, else JVM local slot (9, 11, ...)
        final int[] cachedRegs;
        final int numCached;
        final boolean selfLoop;
        int dirtyMask;

        EmitCtx(JvmBytecodeEmitter e, int[] cachedRegs, int numCached, boolean selfLoop) {
            this.e = e;
            this.cachedRegs = cachedRegs;
            this.numCached = numCached;
            this.selfLoop = selfLoop;
            Arrays.fill(regToSlot, -1);
            for (int i = 0; i < numCached; i++) {
                regToSlot[cachedRegs[i]] = LOCAL_REGS_BASE + (i << 1);
            }
        }

        void loadAllCached() {
            for (int i = 0; i < numCached; i++) {
                int reg = cachedRegs[i];
                e.aload(2);
                e.iconst(reg);
                e.op(OP_LALOAD);
                e.lstore(regToSlot[reg]);
            }
        }

        void flushDirty() {
            int mask = dirtyMask;
            if (mask == 0) return;
            for (int i = 0; i < numCached; i++) {
                int reg = cachedRegs[i];
                if ((mask & (1 << reg)) != 0) {
                    e.aload(2);
                    e.iconst(reg);
                    e.lload(regToSlot[reg]);
                    e.op(OP_LASTORE);
                }
            }
            dirtyMask = 0;
        }

        void flushMaskNonDestructive(int mask) {
            if (mask == 0) return;
            for (int i = 0; i < numCached; i++) {
                int reg = cachedRegs[i];
                if ((mask & (1 << reg)) != 0) {
                    e.aload(2);
                    e.iconst(reg);
                    e.lload(regToSlot[reg]);
                    e.op(OP_LASTORE);
                }
            }
        }

        void emitLoadLong(int reg) {
            if (reg == 0) {
                e.lconst(0L);
                return;
            }
            int slot = regToSlot[reg];
            if (slot >= 0) {
                e.lload(slot);
            } else {
                e.aload(2);
                e.iconst(reg);
                e.op(OP_LALOAD);
            }
        }

        void emitLoadInt(int reg) {
            if (reg == 0) {
                e.iconst(0);
                return;
            }
            int slot = regToSlot[reg];
            if (slot >= 0) {
                e.lload(slot);
                e.op(OP_L2I);
            } else {
                e.aload(2);
                e.iconst(reg);
                e.op(OP_LALOAD);
                e.op(OP_L2I);
            }
        }

        /** Stores the {@code long} currently on top of stack into MIPS GPR {@code reg}. Never touches LOCAL_ADDR. */
        void emitStoreLongFromStack(int reg) {
            if (reg == 0) {
                e.op(OP_POP2);
                return;
            }
            int slot = regToSlot[reg];
            if (slot >= 0) {
                e.lstore(slot);
                dirtyMask |= (1 << reg);
            } else {
                e.lstore(LOCAL_TMP);
                e.aload(2);
                e.iconst(reg);
                e.lload(LOCAL_TMP);
                e.op(OP_LASTORE);
            }
        }

        void emitEffectiveAddr(int rs, int simm) {
            if (rs == 0) {
                e.iconst(simm);
            } else {
                emitLoadInt(rs);
                if (simm != 0) {
                    e.iconst(simm);
                    e.op(OP_IADD);
                }
            }
        }

        void emitStepOffset(int stepIdx) {
            if (selfLoop) {
                e.iload(LOCAL_RAN);
                if (stepIdx != 0) {
                    e.iconst(stepIdx);
                    e.op(OP_IADD);
                }
            } else {
                e.iconst(stepIdx);
            }
        }
    }

    private static boolean isSelfLoopCandidate(CachedBlock block) {
        if (!block.hasBranchDelay || block.superblock) return false;
        int branchIdx = block.length - 2;
        int branchInsn = block.insns[branchIdx];
        int op = branchInsn >>> 26;
        boolean condBranch = (op >= 4 && op <= 7) || (op >= 20 && op <= 23)
                || (op == 1 && (((branchInsn >>> 16) & 31) <= 3))
                || isFpuBranch(branchInsn);
        if (!condBranch) return false;
        int branchPc = block.startPc + (branchIdx << 2);
        int relTarget = branchPc + 4 + (((short) branchInsn) << 2);
        return relTarget == block.startPc;
    }

    private static int selectHotRegs(CachedBlock block, int[] outRegs) {
        int[] freq = new int[32];
        int len = block.length;
        for (int i = 0; i < len; i++) {
            int insn = block.insns[i];
            if (insn == 0) continue;
            byte kind = block.insnKind != null ? block.insnKind[i] : KIND_NORMAL;
            if (kind == KIND_INLINED_J || kind == KIND_INLINED_JR) continue;
            if (kind == KIND_INLINED_JAL) { freq[31]++; continue; }
            int op = insn >>> 26;
            if (op == 17) {
                int rs = (insn >>> 21) & 31;
                if (rs == 0 || rs == 1 || rs == 4 || rs == 5) freq[(insn >>> 16) & 31]++;
                continue;
            }
            if (op == 2 || op == 3) {
                if (op == 3) freq[31]++;
                continue;
            }
            int rs = (insn >>> 21) & 31;
            int rt = (insn >>> 16) & 31;
            if (op == 0) {
                int fn = insn & 63;
                int rd = (insn >>> 11) & 31;
                if (fn != 0 && fn != 2 && fn != 3 && fn != 15 && fn != 16 && fn != 18
                        && fn != 56 && fn != 58 && fn != 59 && fn != 60 && fn != 62 && fn != 63) {
                    freq[rs]++;
                }
                if (fn != 8 && fn != 9 && fn != 15 && fn != 16 && fn != 17 && fn != 18 && fn != 19) {
                    freq[rt]++;
                }
                if (fn != 8 && fn != 15 && fn != 17 && fn != 19 && (fn < 24 || fn > 31)) {
                    freq[rd]++;
                }
            } else if (op == 15) {
                freq[rt]++;
            } else if (op == 1 || op == 6 || op == 7 || op == 22 || op == 23) {
                freq[rs]++;
                if (op == 1 && (((insn >>> 16) & 16) != 0)) freq[31]++;
            } else if (op == 49 || op == 53 || op == 57 || op == 61) {
                freq[rs]++;
            } else {
                freq[rs]++;
                freq[rt]++;
            }
        }
        freq[0] = 0; // $zero is constant 0
        int count = 0;
        for (int pick = 0; pick < MAX_LOCAL_REGS; pick++) {
            int bestReg = -1;
            int bestFreq = 1; // Require at least 2 uses to justify caching in a local
            for (int reg = 1; reg < 32; reg++) {
                if (freq[reg] > bestFreq) {
                    bestFreq = freq[reg];
                    bestReg = reg;
                }
            }
            if (bestReg < 0) break;
            outRegs[count++] = bestReg;
            freq[bestReg] = 0;
        }
        return count;
    }

    private static int writtenCachedMask(CachedBlock block, EmitCtx ctx, int fromIdx, int toIdx) {
        int mask = 0;
        for (int i = fromIdx; i < toIdx; i++) {
            int insn = block.insns[i];
            if (insn == 0) continue;
            byte kind = block.insnKind != null ? block.insnKind[i] : KIND_NORMAL;
            if (kind == KIND_INLINED_JAL) {
                if (ctx.regToSlot[31] >= 0) mask |= (1 << 31);
                continue;
            }
            if (kind == KIND_INLINED_J || kind == KIND_INLINED_JR) continue;
            for (int k = 0; k < ctx.numCached; k++) {
                int reg = ctx.cachedRegs[k];
                if (writesReg(insn, reg)) mask |= (1 << reg);
            }
        }
        return mask;
    }

    private CompileOutput compileBlock(CachedBlock block) {
        try {
            String className = "org/emu/n64/MipsBlk" + CLASS_SEQ.incrementAndGet();
            JvmBytecodeEmitter e = new JvmBytecodeEmitter(className, SUPER_CLASS, null, "run", METHOD_DESC);

            int[] hotRegs = new int[MAX_LOCAL_REGS];
            int numCached = selectHotRegs(block, hotRegs);
            boolean selfLoop = isSelfLoopCandidate(block);

            int frameEntries = 8 + numCached;
            int[] tags = new int[frameEntries];
            String[] classes = new String[frameEntries];
            tags[0] = ITEM_OBJECT;  classes[0] = className;
            tags[1] = ITEM_OBJECT;  classes[1] = CPU_CLASS;
            tags[2] = ITEM_OBJECT;  classes[2] = "[J";
            tags[3] = ITEM_OBJECT;  classes[3] = "[B";
            tags[4] = ITEM_INTEGER; // budget
            tags[5] = ITEM_INTEGER; // LOCAL_ADDR
            tags[6] = ITEM_INTEGER; // LOCAL_RAN
            tags[7] = ITEM_LONG;    // LOCAL_TMP (slots 7..8)
            for (int i = 0; i < numCached; i++) {
                tags[8 + i] = ITEM_LONG;
            }
            e.setMaxStack(16);
            e.setMaxLocals(LOCAL_REGS_BASE + (numCached << 1));
            e.setFrameLocals(tags, classes);

            // Initialize all locals uniformly before any branch target
            e.iconst(0); e.istore(LOCAL_ADDR);
            e.iconst(0); e.istore(LOCAL_RAN);
            e.lconst(0L); e.lstore(LOCAL_TMP);

            EmitCtx ctx = new EmitCtx(e, hotRegs, numCached, selfLoop);
            ctx.loadAllCached();

            int len = block.length;
            int straightEnd = block.hasBranchDelay ? len - 2 : len;

            Label loopStart = null;
            int allLoopWrittenMask = 0;
            if (selfLoop) {
                allLoopWrittenMask = writtenCachedMask(block, ctx, 0, len);
                int delayWrittenMask = writtenCachedMask(block, ctx, len - 1, len);
                loopStart = e.newLabel();
                e.bindLabel(loopStart);
                // On iteration >= 2, delay slot writes may still be unflushed before the first load/store!
                ctx.dirtyMask = delayWrittenMask;
            }

            for (int i = 0; i < straightEnd; i++) {
                int insn = block.insns[i];
                int curPc = block.pcs != null ? block.pcs[i] : block.startPc + (i << 2);
                byte kind = block.insnKind != null ? block.insnKind[i] : KIND_NORMAL;
                if (kind == KIND_INLINED_J || kind == KIND_INLINED_JR) {
                    continue; // Target is inlined immediately after the delay slot
                }
                if (kind == KIND_INLINED_JAL) {
                    e.lconst(curPc + 8);
                    ctx.emitStoreLongFromStack(31);
                    continue;
                }
                emitInsn(ctx, insn, curPc, i, block);
            }

            if (block.hasBranchDelay) {
                int branchIdx = len - 2;
                int branchInsn = block.insns[branchIdx];
                int delayInsn = block.insns[branchIdx + 1];
                int branchPc = block.pcs != null ? block.pcs[branchIdx] : block.startPc + (branchIdx << 2);
                if (selfLoop) {
                    emitSelfLoopBranch(ctx, branchInsn, delayInsn, branchPc, len, loopStart, allLoopWrittenMask);
                } else {
                    emitBranchAndDelay(ctx, branchInsn, delayInsn, branchPc, len);
                }
            } else {
                ctx.flushDirty();
                e.aload(1);
                e.iconst(block.fallthroughPc);
                e.iconst(len);
                e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                e.iconst(len);
                e.op(OP_IRETURN);
            }

            byte[] classBytes = e.toClassBytes();
            Block fn = JvmBytecodeEmitter.defineAndInstantiate(MethodHandles.lookup(), classBytes, Block.class);
            return new CompileOutput(fn, JvmBytecodeEmitter.isJitSupported()
                    ? JitCodeBudgetLru.estimateFootprintBytes(classBytes.length) : 0);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void emitSelfLoopBranch(EmitCtx ctx, int branchInsn, int delayInsn, int branchPc,
                                           int len, Label loopStart, int allLoopWrittenMask) {
        JvmBytecodeEmitter e = ctx.e;
        int op = branchInsn >>> 26;
        int rs = (branchInsn >>> 21) & 31;
        int rt = (branchInsn >>> 16) & 31;
        int fallthrough = branchPc + 8;
        int target = branchPc + 4 + (((short) branchInsn) << 2); // == block.startPc
        boolean likely = isLikelyBranch(branchInsn);

        Label taken = e.newLabel();
        emitConditionalBranchJump(ctx, branchInsn, op, rs, rt, taken);

        // NOT TAKEN path: exit self-loop
        if (!likely && delayInsn != 0) {
            emitSafeAlu(ctx, delayInsn, branchPc + 4);
        }
        ctx.flushMaskNonDestructive(allLoopWrittenMask | ctx.dirtyMask);
        int exitSteps = likely ? len - 1 : len;
        e.iload(LOCAL_RAN);
        e.iconst(exitSteps);
        e.op(OP_IADD);
        e.istore(LOCAL_RAN);
        e.aload(1);
        e.iconst(fallthrough);
        e.iload(LOCAL_RAN);
        e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
        e.iload(LOCAL_RAN);
        e.op(OP_IRETURN);

        // TAKEN path: execute delay slot, bump LOCAL_RAN, loop while LOCAL_RAN + len <= budget
        e.bindLabel(taken);
        if (delayInsn != 0) {
            emitSafeAlu(ctx, delayInsn, branchPc + 4);
        }
        e.iinc(LOCAL_RAN, len);
        e.iload(LOCAL_RAN);
        e.iconst(len);
        e.op(OP_IADD);
        e.iload(4); // budget
        e.branch(OP_IF_ICMPLE, loopStart);

        // Budget reached on taken back-edge: flush all loop-written cached regs and exit to startPc
        ctx.flushMaskNonDestructive(allLoopWrittenMask | ctx.dirtyMask);
        e.aload(1);
        e.iconst(target);
        e.iload(LOCAL_RAN);
        e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
        e.iload(LOCAL_RAN);
        e.op(OP_IRETURN);
    }

    private static void emitBranchAndDelay(EmitCtx ctx, int branchInsn, int delayInsn, int branchPc, int len) {
        JvmBytecodeEmitter e = ctx.e;
        int op = branchInsn >>> 26;
        int rs = (branchInsn >>> 21) & 31;
        int rt = (branchInsn >>> 16) & 31;
        int simm = (short) branchInsn;
        int fallthrough = branchPc + 8;
        int relTarget = branchPc + 4 + (simm << 2);

        if (op == 2 || op == 3) { // J / JAL
            int target = ((branchPc + 4) & 0xf0000000) | ((branchInsn & 0x03ffffff) << 2);
            e.iconst(target);
            e.istore(LOCAL_ADDR);
            if (op == 3) {
                e.lconst(fallthrough);
                ctx.emitStoreLongFromStack(31);
            }
        } else if (op == 0) { // JR / JALR
            int fn = branchInsn & 63;
            int rd = (branchInsn >>> 11) & 31;
            ctx.emitLoadInt(rs);
            e.istore(LOCAL_ADDR);
            if (fn == 9 && rd != 0) {
                e.lconst(fallthrough);
                ctx.emitStoreLongFromStack(rd);
            }
        } else if (isLikelyBranch(branchInsn)) {
            // Branch-likely: annul delay slot when NOT taken (total executed = len - 1)
            boolean isLink = (op == 1 && (rt == 18 || rt == 19));
            Label taken = e.newLabel();
            if (isLink) {
                // Save rs before writing $ra in case rs == 31
                if (rs == 31) {
                    ctx.emitLoadLong(31);
                    e.lstore(LOCAL_TMP);
                    e.lconst(fallthrough);
                    ctx.emitStoreLongFromStack(31);
                    e.lload(LOCAL_TMP);
                    e.lconst(0L);
                    e.op(OP_LCMP);
                    e.branch((rt & 1) == 0 ? OP_IFLT : OP_IFGE, taken);
                } else {
                    e.lconst(fallthrough);
                    ctx.emitStoreLongFromStack(31);
                    emitConditionalBranchJump(ctx, branchInsn, op, rs, rt, taken);
                }
            } else {
                emitConditionalBranchJump(ctx, branchInsn, op, rs, rt, taken);
            }
            int preDelayDirty = ctx.dirtyMask;
            // NOT TAKEN: skip delay slot, return len - 1
            ctx.flushMaskNonDestructive(preDelayDirty);
            e.aload(1);
            e.iconst(fallthrough);
            e.iconst(len - 1);
            e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
            e.iconst(len - 1);
            e.op(OP_IRETURN);

            // TAKEN: run delay slot, return len
            e.bindLabel(taken);
            ctx.dirtyMask = preDelayDirty;
            if (delayInsn != 0) {
                emitSafeAlu(ctx, delayInsn, branchPc + 4);
            }
            ctx.flushDirty();
            e.aload(1);
            e.iconst(relTarget);
            e.iconst(len);
            e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
            e.iconst(len);
            e.op(OP_IRETURN);
            return;
        } else {
            // Standard conditional branch: compute target into LOCAL_ADDR before delay slot executes
            boolean isLink = (op == 1 && (rt == 16 || rt == 17));
            Label taken = e.newLabel();
            Label done = e.newLabel();
            if (isLink && rs == 31) {
                ctx.emitLoadLong(31);
                e.lstore(LOCAL_TMP);
                e.lconst(fallthrough);
                ctx.emitStoreLongFromStack(31);
                e.lload(LOCAL_TMP);
                e.lconst(0L);
                e.op(OP_LCMP);
                e.branch((rt & 1) == 0 ? OP_IFLT : OP_IFGE, taken);
            } else {
                if (isLink) {
                    e.lconst(fallthrough);
                    ctx.emitStoreLongFromStack(31);
                }
                emitConditionalBranchJump(ctx, branchInsn, op, rs, rt, taken);
            }
            e.iconst(fallthrough);
            e.istore(LOCAL_ADDR);
            e.branch(OP_GOTO, done);
            e.bindLabel(taken);
            e.iconst(relTarget);
            e.istore(LOCAL_ADDR);
            e.bindLabel(done);
        }

        // Execute pure ALU/FPU/NOP delay slot (cannot fault and never touches LOCAL_ADDR!)
        if (delayInsn != 0) {
            emitSafeAlu(ctx, delayInsn, branchPc + 4);
        }

        ctx.flushDirty();
        e.aload(1);
        e.iload(LOCAL_ADDR);
        e.iconst(len);
        e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
        e.iconst(len);
        e.op(OP_IRETURN);
    }

    private static boolean isLikelyBranch(int insn) {
        int op = insn >>> 26;
        if (op >= 20 && op <= 23) return true;
        if (op == 1) return (((insn >>> 16) & 2) != 0);
        if (op == 17 && ((insn >>> 21) & 31) == 8) return (((insn >>> 16) & 2) != 0);
        return false;
    }

    private static void emitConditionalBranchJump(EmitCtx ctx, int branchInsn, int op, int rs, int rt, Label taken) {
        JvmBytecodeEmitter e = ctx.e;
        switch (op) {
            case 4, 20 -> { // BEQ / BEQL
                ctx.emitLoadLong(rs); ctx.emitLoadLong(rt); e.op(OP_LCMP);
                e.branch(OP_IFEQ, taken);
            }
            case 5, 21 -> { // BNE / BNEL
                ctx.emitLoadLong(rs); ctx.emitLoadLong(rt); e.op(OP_LCMP);
                e.branch(OP_IFNE, taken);
            }
            case 6, 22 -> { // BLEZ / BLEZL
                ctx.emitLoadLong(rs); e.lconst(0L); e.op(OP_LCMP);
                e.branch(OP_IFLE, taken);
            }
            case 7, 23 -> { // BGTZ / BGTZL
                ctx.emitLoadLong(rs); e.lconst(0L); e.op(OP_LCMP);
                e.branch(OP_IFGT, taken);
            }
            case 1 -> { // BLTZ/BGEZ/L/AL/ALL
                ctx.emitLoadLong(rs); e.lconst(0L); e.op(OP_LCMP);
                e.branch((rt & 1) == 0 ? OP_IFLT : OP_IFGE, taken);
            }
            case 17 -> { // BC1F/BC1T/BC1FL/BC1TL
                e.aload(1);
                e.getField(CPU_CLASS, "fcr31", "I");
                e.iconst(1 << 23);
                e.op(OP_IAND);
                e.branch((rt & 1) == 0 ? OP_IFEQ : OP_IFNE, taken);
            }
            default -> throw new IllegalStateException("Unexpected branch op " + op);
        }
    }

    private static void emitInsn(EmitCtx ctx, int insn, int curPc, int stepIdx, CachedBlock block) {
        if (insn == 0) return; // NOP
        JvmBytecodeEmitter e = ctx.e;
        int op = insn >>> 26;
        int rs = (insn >>> 21) & 31;
        int rt = (insn >>> 16) & 31;
        int simm = (short) insn;

        // GPR memory loads
        if (op == 32 || op == 33 || op == 35 || op == 36 || op == 37 || op == 39 || op == 55) {
            ctx.flushDirty();
            ctx.emitEffectiveAddr(rs, simm);
            e.istore(LOCAL_ADDR);
            e.aload(1);
            e.iload(LOCAL_ADDR);
            e.iconst(curPc);
            ctx.emitStepOffset(stepIdx);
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
            ctx.emitStoreLongFromStack(rt);
            return;
        }

        // FPU memory loads (LWC1, LDC1)
        if (op == 49 || op == 53) {
            ctx.flushDirty();
            ctx.emitEffectiveAddr(rs, simm);
            e.istore(LOCAL_ADDR);
            e.aload(1);
            e.iload(LOCAL_ADDR);
            e.iconst(rt);
            e.iconst(curPc);
            ctx.emitStepOffset(stepIdx);
            e.invokeVirtual(CPU_CLASS, op == 49 ? "jitLwc1" : "jitLdc1", "(IIII)V");
            return;
        }

        // GPR & FPU memory stores (check MMIO/SMC abort if more instructions remain in block)
        if (op == 40 || op == 41 || op == 43 || op == 63 || op == 57 || op == 61) {
            ctx.flushDirty();
            ctx.emitEffectiveAddr(rs, simm);
            e.istore(LOCAL_ADDR);
            e.aload(1);
            e.iload(LOCAL_ADDR);
            if (op == 57 || op == 61) {
                e.iconst(rt);
                e.iconst(curPc);
                ctx.emitStepOffset(stepIdx);
                e.invokeVirtual(CPU_CLASS, op == 57 ? "jitSwc1" : "jitSdc1", "(IIII)Z");
            } else {
                ctx.emitLoadLong(rt);
                e.iconst(curPc);
                ctx.emitStepOffset(stepIdx);
                switch (op) {
                    case 40 -> e.invokeVirtual(CPU_CLASS, "jitWrite8", "(IJII)Z");
                    case 41 -> e.invokeVirtual(CPU_CLASS, "jitWrite16", "(IJII)Z");
                    case 43 -> e.invokeVirtual(CPU_CLASS, "jitWrite32", "(IJII)Z");
                    case 63 -> e.invokeVirtual(CPU_CLASS, "jitWrite64", "(IJII)Z");
                    default -> throw new AssertionError();
                }
            }
            boolean isLast = (!ctx.selfLoop && stepIdx == block.length - 1);
            if (isLast) {
                e.op(OP_POP);
            } else {
                Label cont = e.newLabel();
                e.branch(OP_IFEQ, cont);
                // All dirty regs were already flushed before the store!
                e.aload(1);
                e.iconst(curPc + 4);
                ctx.emitStepOffset(stepIdx + 1);
                e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                ctx.emitStepOffset(stepIdx + 1);
                e.op(OP_IRETURN);
                e.bindLabel(cont);
            }
            return;
        }

        emitSafeAlu(ctx, insn, curPc);
    }

    /** Emits pure non-faulting ALU/shift/mul/div/FPU instructions. Never touches LOCAL_ADDR! */
    private static void emitSafeAlu(EmitCtx ctx, int insn, int curPc) {
        if (insn == 0) return;
        JvmBytecodeEmitter e = ctx.e;
        int op = insn >>> 26;
        int rs = (insn >>> 21) & 31;
        int rt = (insn >>> 16) & 31;
        int rd = (insn >>> 11) & 31;
        int shift = (insn >>> 6) & 31;
        int simm = (short) insn;
        int uimm = insn & 0xffff;

        if (op == 17) {
            emitFpuAlu(ctx, insn, rs, rt, rd, shift, curPc);
            return;
        }

        if (op != 0) {
            if (rt == 0) return;
            switch (op) {
                case 9 -> { // ADDIU: (long)((int)a + simm)
                    ctx.emitLoadInt(rs);
                    if (simm != 0) { e.iconst(simm); e.op(OP_IADD); }
                    e.op(OP_I2L);
                    ctx.emitStoreLongFromStack(rt);
                }
                case 25 -> { // DADDIU: a + simm
                    ctx.emitLoadLong(rs);
                    if (simm != 0) { e.lconst(simm); e.op(OP_LADD); }
                    ctx.emitStoreLongFromStack(rt);
                }
                case 15 -> { // LUI: (long)(simm << 16)
                    e.lconst(simm << 16);
                    ctx.emitStoreLongFromStack(rt);
                }
                case 12 -> { // ANDI
                    ctx.emitLoadLong(rs);
                    e.lconst(uimm);
                    e.op(OP_LAND);
                    ctx.emitStoreLongFromStack(rt);
                }
                case 13 -> { // ORI
                    ctx.emitLoadLong(rs);
                    e.lconst(uimm);
                    e.op(OP_LOR);
                    ctx.emitStoreLongFromStack(rt);
                }
                case 14 -> { // XORI
                    ctx.emitLoadLong(rs);
                    e.lconst(uimm);
                    e.op(OP_LXOR);
                    ctx.emitStoreLongFromStack(rt);
                }
                case 10 -> { // SLTI
                    Label lt = e.newLabel(), done = e.newLabel();
                    ctx.emitLoadLong(rs); e.lconst(simm); e.op(OP_LCMP);
                    e.branch(OP_IFLT, lt);
                    e.lconst(0L); e.lstore(LOCAL_TMP);
                    e.branch(OP_GOTO, done);
                    e.bindLabel(lt);
                    e.lconst(1L); e.lstore(LOCAL_TMP);
                    e.bindLabel(done);
                    e.lload(LOCAL_TMP);
                    ctx.emitStoreLongFromStack(rt);
                }
                case 11 -> { // SLTIU
                    Label lt = e.newLabel(), done = e.newLabel();
                    ctx.emitLoadLong(rs); e.lconst(simm);
                    e.invokeStatic("java/lang/Long", "compareUnsigned", "(JJ)I");
                    e.branch(OP_IFLT, lt);
                    e.lconst(0L); e.lstore(LOCAL_TMP);
                    e.branch(OP_GOTO, done);
                    e.bindLabel(lt);
                    e.lconst(1L); e.lstore(LOCAL_TMP);
                    e.bindLabel(done);
                    e.lload(LOCAL_TMP);
                    ctx.emitStoreLongFromStack(rt);
                }
                default -> throw new IllegalStateException("Unsupported immediate op " + op);
            }
            return;
        }

        int fn = insn & 63;
        if (fn == 15) return; // SYNC
        switch (fn) {
            case 17 -> { // MTHI
                e.aload(1);
                ctx.emitLoadLong(rs);
                e.putField(CPU_CLASS, "hi", "J");
                return;
            }
            case 19 -> { // MTLO
                e.aload(1);
                ctx.emitLoadLong(rs);
                e.putField(CPU_CLASS, "lo", "J");
                return;
            }
            case 24 -> { // MULT
                ctx.emitLoadInt(rs); e.op(OP_I2L);
                ctx.emitLoadInt(rt); e.op(OP_I2L);
                e.op(OP_LMUL);
                e.lstore(LOCAL_TMP);
                e.aload(1); e.lload(LOCAL_TMP); e.iconst(32); e.op(OP_LUSHR); e.op(OP_L2I); e.op(OP_I2L);
                e.putField(CPU_CLASS, "hi", "J");
                e.aload(1); e.lload(LOCAL_TMP); e.op(OP_L2I); e.op(OP_I2L);
                e.putField(CPU_CLASS, "lo", "J");
                return;
            }
            case 25 -> { // MULTU
                ctx.emitLoadLong(rs); e.lconst(0xffffffffL); e.op(OP_LAND);
                ctx.emitLoadLong(rt); e.lconst(0xffffffffL); e.op(OP_LAND);
                e.op(OP_LMUL);
                e.lstore(LOCAL_TMP);
                e.aload(1); e.lload(LOCAL_TMP); e.iconst(32); e.op(OP_LUSHR); e.op(OP_L2I); e.op(OP_I2L);
                e.putField(CPU_CLASS, "hi", "J");
                e.aload(1); e.lload(LOCAL_TMP); e.op(OP_L2I); e.op(OP_I2L);
                e.putField(CPU_CLASS, "lo", "J");
                return;
            }
            case 26, 27 -> { // DIV / DIVU
                e.aload(1);
                ctx.emitLoadLong(rs);
                ctx.emitLoadLong(rt);
                e.invokeVirtual(CPU_CLASS, fn == 26 ? "jitDiv" : "jitDivu", "(JJ)V");
                return;
            }
            default -> { }
        }

        if (rd == 0) return; // Write to $zero is a no-op
        switch (fn) {
            case 0 -> { // SLL
                ctx.emitLoadInt(rt);
                if (shift != 0) { e.iconst(shift); e.op(OP_ISHL); }
                e.op(OP_I2L);
                ctx.emitStoreLongFromStack(rd);
            }
            case 2 -> { // SRL
                ctx.emitLoadInt(rt);
                if (shift != 0) { e.iconst(shift); e.op(OP_IUSHR); }
                e.op(OP_I2L);
                ctx.emitStoreLongFromStack(rd);
            }
            case 3 -> { // SRA (exact VR4300: (long)(int)(b >> shift))
                ctx.emitLoadLong(rt);
                if (shift != 0) { e.iconst(shift); e.op(OP_LSHR); }
                e.op(OP_L2I); e.op(OP_I2L);
                ctx.emitStoreLongFromStack(rd);
            }
            case 4 -> { // SLLV
                ctx.emitLoadInt(rt); ctx.emitLoadInt(rs); e.op(OP_ISHL); e.op(OP_I2L);
                ctx.emitStoreLongFromStack(rd);
            }
            case 6 -> { // SRLV
                ctx.emitLoadInt(rt); ctx.emitLoadInt(rs); e.op(OP_IUSHR); e.op(OP_I2L);
                ctx.emitStoreLongFromStack(rd);
            }
            case 7 -> { // SRAV (exact VR4300: (long)(int)(b >> (a & 31)))
                ctx.emitLoadLong(rt); ctx.emitLoadInt(rs); e.iconst(31); e.op(OP_IAND);
                e.op(OP_LSHR); e.op(OP_L2I); e.op(OP_I2L);
                ctx.emitStoreLongFromStack(rd);
            }
            case 16 -> { // MFHI
                e.aload(1); e.getField(CPU_CLASS, "hi", "J");
                ctx.emitStoreLongFromStack(rd);
            }
            case 18 -> { // MFLO
                e.aload(1); e.getField(CPU_CLASS, "lo", "J");
                ctx.emitStoreLongFromStack(rd);
            }
            case 20 -> { // DSLLV
                ctx.emitLoadLong(rt); ctx.emitLoadInt(rs); e.op(OP_LSHL);
                ctx.emitStoreLongFromStack(rd);
            }
            case 22 -> { // DSRLV
                ctx.emitLoadLong(rt); ctx.emitLoadInt(rs); e.op(OP_LUSHR);
                ctx.emitStoreLongFromStack(rd);
            }
            case 23 -> { // DSRAV
                ctx.emitLoadLong(rt); ctx.emitLoadInt(rs); e.op(OP_LSHR);
                ctx.emitStoreLongFromStack(rd);
            }
            case 33 -> { // ADDU
                ctx.emitLoadInt(rs); ctx.emitLoadInt(rt); e.op(OP_IADD); e.op(OP_I2L);
                ctx.emitStoreLongFromStack(rd);
            }
            case 35 -> { // SUBU
                ctx.emitLoadInt(rs); ctx.emitLoadInt(rt); e.op(OP_ISUB); e.op(OP_I2L);
                ctx.emitStoreLongFromStack(rd);
            }
            case 36 -> { // AND
                ctx.emitLoadLong(rs); ctx.emitLoadLong(rt); e.op(OP_LAND);
                ctx.emitStoreLongFromStack(rd);
            }
            case 37 -> { // OR
                ctx.emitLoadLong(rs); ctx.emitLoadLong(rt); e.op(OP_LOR);
                ctx.emitStoreLongFromStack(rd);
            }
            case 38 -> { // XOR
                ctx.emitLoadLong(rs); ctx.emitLoadLong(rt); e.op(OP_LXOR);
                ctx.emitStoreLongFromStack(rd);
            }
            case 39 -> { // NOR
                ctx.emitLoadLong(rs); ctx.emitLoadLong(rt); e.op(OP_LOR);
                e.lconst(-1L); e.op(OP_LXOR);
                ctx.emitStoreLongFromStack(rd);
            }
            case 42 -> { // SLT
                Label lt = e.newLabel(), done = e.newLabel();
                ctx.emitLoadLong(rs); ctx.emitLoadLong(rt); e.op(OP_LCMP);
                e.branch(OP_IFLT, lt);
                e.lconst(0L); e.lstore(LOCAL_TMP);
                e.branch(OP_GOTO, done);
                e.bindLabel(lt);
                e.lconst(1L); e.lstore(LOCAL_TMP);
                e.bindLabel(done);
                e.lload(LOCAL_TMP);
                ctx.emitStoreLongFromStack(rd);
            }
            case 43 -> { // SLTU
                Label lt = e.newLabel(), done = e.newLabel();
                ctx.emitLoadLong(rs); ctx.emitLoadLong(rt);
                e.invokeStatic("java/lang/Long", "compareUnsigned", "(JJ)I");
                e.branch(OP_IFLT, lt);
                e.lconst(0L); e.lstore(LOCAL_TMP);
                e.branch(OP_GOTO, done);
                e.bindLabel(lt);
                e.lconst(1L); e.lstore(LOCAL_TMP);
                e.bindLabel(done);
                e.lload(LOCAL_TMP);
                ctx.emitStoreLongFromStack(rd);
            }
            case 45 -> { // DADDU
                ctx.emitLoadLong(rs); ctx.emitLoadLong(rt); e.op(OP_LADD);
                ctx.emitStoreLongFromStack(rd);
            }
            case 47 -> { // DSUBU
                ctx.emitLoadLong(rs); ctx.emitLoadLong(rt); e.op(OP_LSUB);
                ctx.emitStoreLongFromStack(rd);
            }
            case 56 -> { // DSLL
                ctx.emitLoadLong(rt); e.iconst(shift); e.op(OP_LSHL);
                ctx.emitStoreLongFromStack(rd);
            }
            case 58 -> { // DSRL
                ctx.emitLoadLong(rt); e.iconst(shift); e.op(OP_LUSHR);
                ctx.emitStoreLongFromStack(rd);
            }
            case 59 -> { // DSRA
                ctx.emitLoadLong(rt); e.iconst(shift); e.op(OP_LSHR);
                ctx.emitStoreLongFromStack(rd);
            }
            case 60 -> { // DSLL32
                ctx.emitLoadLong(rt); e.iconst(shift + 32); e.op(OP_LSHL);
                ctx.emitStoreLongFromStack(rd);
            }
            case 62 -> { // DSRL32
                ctx.emitLoadLong(rt); e.iconst(shift + 32); e.op(OP_LUSHR);
                ctx.emitStoreLongFromStack(rd);
            }
            case 63 -> { // DSRA32
                ctx.emitLoadLong(rt); e.iconst(shift + 32); e.op(OP_LSHR);
                ctx.emitStoreLongFromStack(rd);
            }
            default -> throw new IllegalStateException("Unsupported SPECIAL fn " + fn);
        }
    }

    private static void emitFpuAlu(EmitCtx ctx, int insn, int rs, int rt, int rd, int fd, int curPc) {
        JvmBytecodeEmitter e = ctx.e;
        switch (rs) {
            case 0 -> { // MFC1
                e.aload(1); e.iconst(rd);
                e.invokeVirtual(CPU_CLASS, "jitMfc1", "(I)J");
                ctx.emitStoreLongFromStack(rt);
            }
            case 1 -> { // DMFC1
                e.aload(1); e.iconst(rd);
                e.invokeVirtual(CPU_CLASS, "jitDmfc1", "(I)J");
                ctx.emitStoreLongFromStack(rt);
            }
            case 4 -> { // MTC1
                e.aload(1); e.iconst(rd); ctx.emitLoadLong(rt);
                e.invokeVirtual(CPU_CLASS, "jitMtc1", "(IJ)V");
            }
            case 5 -> { // DMTC1
                e.aload(1); e.iconst(rd); ctx.emitLoadLong(rt);
                e.invokeVirtual(CPU_CLASS, "jitDmtc1", "(IJ)V");
            }
            case 16 -> {
                int fn = insn & 63;
                if (fn <= 7) {
                    e.aload(1); e.iconst(fn); e.iconst(rd); e.iconst(rt); e.iconst(fd);
                    e.invokeVirtual(CPU_CLASS, "jitFloatSingle", "(IIII)V");
                } else if (fn >= 48) {
                    e.aload(1); e.iconst(fn); e.iconst(rd); e.iconst(rt);
                    e.invokeVirtual(CPU_CLASS, "jitFloatCmpSingle", "(III)V");
                } else {
                    e.aload(1); e.iconst(insn); e.iconst(curPc);
                    e.invokeVirtual(CPU_CLASS, "jitFloatGeneral", "(II)V");
                }
            }
            case 17, 20, 21 -> {
                e.aload(1); e.iconst(insn); e.iconst(curPc);
                e.invokeVirtual(CPU_CLASS, "jitFloatGeneral", "(II)V");
            }
            default -> throw new IllegalStateException("Unsupported FPU rs " + rs);
        }
    }
}
