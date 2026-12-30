// SPDX-License-Identifier: MIT
package org.emu.gamecube;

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
 * dynamic recompiler (JIT) for the Nintendo GameCube PowerPC Gekko CPU.
 *
 * <p>Architecture (inspired by public Dolphin / PowerPC 750CL documentation, written from scratch):
 * <ul>
 *   <li><b>Collision-Free 4 KiB Page Table:</b> allocates {@code CachedBlock[1024]} pages lazily
 *       across the 24 MiB MEM1 address space with full PC tags, per-page invalidation aligned to
 *       {@link CodePageInvalidator}, and persistent hit counters preserved across re-decoding.</li>
 *   <li><b>Code-Budget LRU Eviction:</b> replaces any fixed compiled-class cap with a configurable
 *       memory budget ({@link JitCodeBudgetLru}, default 96 MiB), evicting the coldest compiled
 *       blocks and releasing all hidden-class references so Metaspace/CodeCache reclaim cleanly.</li>
 *   <li><b>Asynchronous Low-Priority Compilation:</b> compiles hot blocks/superblocks off the
 *       emulation thread on a single daemon worker ({@link JitAsyncCompiler}) with bounded queue
 *       and lock-free ready-queue handoff back to the emulation thread.</li>
 *   <li><b>Superblocks, Register Locals, Lazy CR0 &amp; Fastmem:</b> follows unconditional branches
 *       and short pure leaf {@code bl..blr} calls into single superblocks, caches up to 10 hottest
 *       GPRs in JVM locals (loaded before self-loop headers), defers CR0 computation with direct
 *       compare-and-branch fusion, and uses inlineable MEM1 fastmem accessors.</li>
 * </ul>
 */
final class GekkoJit implements AutoCloseable {
    static final int MAX_BLOCK_INSNS = 192;
    private static final int MAX_SUPERBLOCK_SEGMENTS = 6;
    private static final int MAX_SIDE_EXITS = 8;
    private static final int MAX_LEAF_INSNS = 16;
    private static final int MIN_JIT_BLOCK_INSNS = 2;
    private static final int MAX_LOCAL_GPRS = 10;
    private static final int MAX_CHAIN_STEPS = 32;

    private static final int PAGE_SHIFT = CodePageInvalidator.DEFAULT_PAGE_SHIFT; // 12 (4 KiB)
    private static final int PAGE_SLOTS = 1 << (PAGE_SHIFT - 2);                  // 1024 insns/page
    private static final int PAGE_SLOT_MASK = PAGE_SLOTS - 1;
    private static final int MEM1_PAGES = GameCubeMemory.MEM1_SIZE >>> PAGE_SHIFT; // 6144 pages

    private static final int COMPILE_NONE = 0;
    private static final int COMPILE_QUEUED = 1;
    private static final int COMPILE_READY = 2;
    private static final int COMPILE_FAILED = 3;

    private static final int LAZY_NONE = 0;
    private static final int LAZY_RES = 1;
    private static final int LAZY_CMP_S = 2;
    private static final int LAZY_CMP_U = 3;

    private static final String CPU_CLASS = "org/emu/gamecube/GekkoCpu";
    private static final String MEM_CLASS = "org/emu/gamecube/GameCubeMemory";
    private static final String SUPER_CLASS = "org/emu/gamecube/GekkoJit$Block";
    private static final String METHOD_DESC = "(L" + CPU_CLASS + ";[IL" + MEM_CLASS + ";I)I";
    private static final AtomicInteger CLASS_SEQ = new AtomicInteger();

    /** Abstract base class (O(1) invokevirtual vtable dispatch, avoiding megamorphic itable scans). */
    abstract static class Block {
        int ver0;
        int ver1;
        int[] extraVers;
        Block() {}
        abstract int run(GekkoCpu cpu, int[] gpr, GameCubeMemory mem, int budget);
    }

    private record CompiledResult(CachedBlock block, Block fn, int footprintBytes, long compileNanos) {}

    static final class CachedBlock {
        final int startPc;
        final int startSlot;
        final int length;
        final int[] insns;
        final int[] pcs; // null for contiguous single-segment blocks; non-null for superblocks
        final int startPage;
        final int endPage;
        int startVer;
        int endVer;
        final int[] extraPages; // null when block touches <= 2 pages
        final int[] extraVers;
        final int globalVer;
        final boolean endsWithBranch;
        final boolean idleCandidate;
        final boolean hasMemoryWrites;
        final boolean mayChangeMsr;
        final boolean superblock;
        final boolean hasSideExits;
        final byte hleKind;
        final JitCodeBudgetLru.Node<CachedBlock> lruNode;

        int hits;
        volatile Block compiled;
        int compileState;
        boolean invalidated;
        CachedBlock linkedNext;
        int linkedNextPc;
        CachedBlock linkedBranch;
        int linkedBranchPc;

        CachedBlock(int startPc, int startSlot, int length, int[] insns, int[] pcs,
                    int startPage, int endPage, int startVer, int endVer,
                    int[] extraPages, int[] extraVers, int globalVer,
                    boolean endsWithBranch, boolean idleCandidate,
                    boolean hasMemoryWrites, boolean mayChangeMsr, boolean superblock,
                    boolean hasSideExits, byte hleKind, int initialHits) {
            this.startPc = startPc;
            this.startSlot = startSlot;
            this.length = length;
            this.insns = insns;
            this.pcs = pcs;
            this.startPage = startPage;
            this.endPage = endPage;
            this.startVer = startVer;
            this.endVer = endVer;
            this.extraPages = extraPages;
            this.extraVers = extraVers;
            this.globalVer = globalVer;
            this.endsWithBranch = endsWithBranch;
            this.idleCandidate = idleCandidate;
            this.hasMemoryWrites = hasMemoryWrites;
            this.mayChangeMsr = mayChangeMsr;
            this.superblock = superblock;
            this.hasSideExits = hasSideExits;
            this.hleKind = hleKind;
            this.hits = initialHits;
            this.lruNode = new JitCodeBudgetLru.Node<>(this);
        }

        int pcAt(int index) {
            return pcs != null ? pcs[index] : (startPc + (index << 2));
        }

        boolean isValid(CodePageInvalidator codePages) {
            if (!codePages.isValidFast(startPage, endPage, startVer, endVer, globalVer)) {
                return false;
            }
            return extraPages == null || codePages.isValidPages(extraPages, extraVers, globalVer);
        }

        /**
         * Verifies actual instruction words on a page-version mismatch: if data sharing the same
         * 4 KiB page caused a false invalidation, refreshes version stamps in-place with ZERO
         * recompilation or hidden-class churn. Returns false on true self-modifying code.
         */
        boolean revalidateIfUnchanged(GameCubeMemory mem, CodePageInvalidator codePages) {
            if (invalidated || globalVer != codePages.globalVersion()) return false;
            for (int i = 0; i < length; i++) {
                if (mem.fastRead32(pcAt(i)) != insns[i]) {
                    return false;
                }
            }
            byte[] ram = mem.rawMem1();
            for (int i = 0; i < length; i++) {
                int phys = toMem1Offset(pcAt(i));
                if (phys >= 0) codePages.markCodeLine(phys, ram);
            }
            startVer = codePages.pageVersionFast(startPage);
            endVer = codePages.pageVersionFast(endPage);
            if (extraPages != null) {
                for (int i = 0; i < extraPages.length; i++) {
                    extraVers[i] = codePages.pageVersionFast(extraPages[i]);
                }
            }
            Block fn = compiled;
            if (fn != null) {
                fn.ver0 = startVer;
                fn.ver1 = endVer;
                fn.extraVers = extraVers;
            }
            return true;
        }
    }

    private final CachedBlock[][] pageTable = new CachedBlock[MEM1_PAGES][];
    private final int[][] pageHits = new int[MEM1_PAGES][];
    private final int[] pageCachedVer = new int[MEM1_PAGES];
    private final int[] allocatedPages = new int[MEM1_PAGES];
    private int allocatedPageCount;
    private int cachedGlobalVer = -1;

    private final int[] decodeBuf = new int[MAX_BLOCK_INSNS];
    private final int[] decodePcBuf = new int[MAX_BLOCK_INSNS];
    private final int[] decodePages = new int[16];
    private final int[] decodePageVers = new int[16];

    private final GameCubeMemory mem;
    private final CodePageInvalidator codePages;
    private final JitStats stats = new JitStats();
    private final JitCodeBudgetLru<CachedBlock> lru = new JitCodeBudgetLru<>();
    private final JitAsyncCompiler asyncCompiler = new JitAsyncCompiler("Gekko");
    private final ConcurrentLinkedQueue<CompiledResult> readyQueue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger pendingReadyCount = new AtomicInteger();

    private boolean jitEnabled = JvmBytecodeEmitter.isJitSupported();
    private int compileThreshold = JitCodeBudgetLru.resolveConfiguredCompileThreshold();
    private long jitExecutions;
    private long cachedInterpExecutions;
    private CachedBlock lastChainedBlock;

    GekkoJit(GameCubeMemory mem) {
        this.mem = mem;
        this.codePages = mem.codePages();
    }

    boolean isJitEnabled() { return jitEnabled; }
    void setJitEnabled(boolean enabled) { this.jitEnabled = enabled && JvmBytecodeEmitter.isJitSupported(); }
    int compiledBlockCount() {
        drainReadyCompiles();
        return lru.liveCount();
    }
    long jitExecutions() { return jitExecutions; }
    long cachedInterpExecutions() { return cachedInterpExecutions; }
    JitStats stats() { return stats; }
    CachedBlock lastChainedBlock() { return lastChainedBlock; }
    String lastCompileThreadName() { return asyncCompiler.lastCompileThreadName(); }

    void setCodeBudgetBytes(long bytes) {
        drainReadyCompiles();
        lru.setMaxBytes(bytes, this::onEvictBlock);
    }

    void setAsyncEnabled(boolean enabled) {
        asyncCompiler.setAsyncEnabled(enabled);
    }

    void setCompileThreshold(int threshold) {
        this.compileThreshold = Math.max(1, Math.min(4096, threshold));
    }

    boolean awaitIdle(long timeoutMs) {
        boolean ok = asyncCompiler.awaitIdle(timeoutMs);
        drainReadyCompiles();
        return ok;
    }

    JitStats.Snapshot statsSnapshot() {
        drainReadyCompiles();
        long pending = pendingReadyCount.get() + asyncCompiler.inFlightCount();
        return stats.snapshot(lru.liveCount(), jitExecutions, cachedInterpExecutions, codePages,
                lru.evictedTotal(), lru.usedBytes(), lru.maxBytes(), pending);
    }

    void clear() {
        asyncCompiler.clearPending();
        readyQueue.clear();
        pendingReadyCount.set(0);
        lru.clear(this::releaseCompiledOnly);
        for (int i = 0; i < allocatedPageCount; i++) {
            int p = allocatedPages[i];
            CachedBlock[] pg = pageTable[p];
            if (pg != null) {
                for (int s = 0; s < PAGE_SLOTS; s++) {
                    CachedBlock b = pg[s];
                    if (b != null) {
                        b.invalidated = true;
                        b.compiled = null;
                        b.linkedNext = null;
                        b.linkedBranch = null;
                    }
                }
                pageTable[p] = null;
            }
            pageHits[p] = null;
            pageCachedVer[p] = 0;
        }
        allocatedPageCount = 0;
        cachedGlobalVer = -1;
        lastChainedBlock = null;
        lru.resetCounters();
        stats.reset();
    }

    @Override
    public void close() {
        asyncCompiler.close();
        clear();
    }

    private void onEvictBlock(CachedBlock victim) {
        releaseCompiledOnly(victim);
        victim.linkedNext = null;
        victim.linkedNextPc = 0;
        victim.linkedBranch = null;
        victim.linkedBranchPc = 0;
    }

    private void releaseCompiledOnly(CachedBlock block) {
        block.compiled = null;
        if (block.compileState == COMPILE_READY) {
            block.compileState = COMPILE_NONE;
        }
    }

    private void detachBlock(CachedBlock block) {
        block.invalidated = true;
        if (block.lruNode.isInLru()) {
            lru.remove(block.lruNode);
        }
        block.compiled = null;
        block.linkedNext = null;
        block.linkedNextPc = 0;
        block.linkedBranch = null;
        block.linkedBranchPc = 0;
    }

    private void invalidateAllPages(int newGlobalVer) {
        lru.clear(this::releaseCompiledOnly);
        for (int i = 0; i < allocatedPageCount; i++) {
            int p = allocatedPages[i];
            CachedBlock[] pg = pageTable[p];
            if (pg != null) {
                for (int s = 0; s < PAGE_SLOTS; s++) {
                    CachedBlock b = pg[s];
                    if (b != null) {
                        b.invalidated = true;
                        b.compiled = null;
                        b.linkedNext = null;
                        b.linkedBranch = null;
                        pg[s] = null;
                    }
                }
            }
            pageCachedVer[p] = codePages.pageVersionFast(p);
        }
        cachedGlobalVer = newGlobalVer;
    }

    private void invalidateSinglePage(int page, int newPageVer) {
        CachedBlock[] pg = pageTable[page];
        if (pg != null) {
            for (int s = 0; s < PAGE_SLOTS; s++) {
                CachedBlock b = pg[s];
                if (b != null) {
                    if (!b.revalidateIfUnchanged(mem, codePages)) {
                        detachBlock(b);
                        pg[s] = null;
                    }
                }
            }
        }
        // NOTE: pageHits[page] is intentionally preserved so re-decoded hot blocks keep their counts!
        pageCachedVer[page] = newPageVer;
    }

    private CachedBlock[] allocatePage(int page, int curPageVer) {
        CachedBlock[] pg = new CachedBlock[PAGE_SLOTS];
        pageTable[page] = pg;
        if (pageHits[page] == null) {
            pageHits[page] = new int[PAGE_SLOTS];
        }
        pageCachedVer[page] = curPageVer;
        allocatedPages[allocatedPageCount++] = page;
        return pg;
    }

    /** Installs completed background compilations on the emulation thread (zero hot-path locking). */
    void drainReadyCompiles() {
        if (pendingReadyCount.get() == 0) return;
        CompiledResult res;
        while ((res = readyQueue.poll()) != null) {
            pendingReadyCount.decrementAndGet();
            CachedBlock block = res.block;
            if (res.fn == null) {
                if (block.compileState == COMPILE_QUEUED) {
                    block.compileState = COMPILE_FAILED;
                }
                continue;
            }
            // Discard stale compile if block was invalidated while queued
            if (block.invalidated || (!block.isValid(codePages) && !block.revalidateIfUnchanged(mem, codePages))) {
                continue;
            }
            CachedBlock[] pg = pageTable[block.startPage];
            if (pg == null || pg[block.startSlot] != block) {
                continue;
            }
            res.fn.ver0 = block.startVer;
            res.fn.ver1 = block.endVer;
            res.fn.extraVers = block.extraVers;
            block.compiled = res.fn;
            block.compileState = COMPILE_READY;
            stats.recordCompileCompleted(block.superblock, res.compileNanos);
            lru.register(block.lruNode, res.footprintBytes, this::onEvictBlock);
        }
    }

    private void submitAsyncCompile(CachedBlock block) {
        block.compileState = COMPILE_QUEUED;
        stats.recordAsyncQueued();
        boolean accepted = asyncCompiler.trySubmit(() -> {
            long t0 = System.nanoTime();
            CompiledResult res = compileToResult(block, t0);
            readyQueue.add(res);
            pendingReadyCount.incrementAndGet();
        });
        if (!accepted) {
            block.compileState = COMPILE_NONE;
            stats.recordAsyncDropped();
        }
    }

    /** Fast direct-linked block lookup falling back to 4 KiB page table and decoder. */
    CachedBlock lookupLinkedOrDecode(CachedBlock prev, int startPc) {
        if (pendingReadyCount.get() > 0) {
            drainReadyCompiles();
        }
        if (prev != null) {
            if (prev.linkedNextPc == startPc) {
                CachedBlock next = prev.linkedNext;
                if (next != null && !next.invalidated && next.isValid(codePages)) {
                    stats.recordLinkedHit();
                    return next;
                }
                prev.linkedNext = null;
                prev.linkedNextPc = 0;
            } else if (prev.linkedBranchPc == startPc) {
                CachedBlock br = prev.linkedBranch;
                if (br != null && !br.invalidated && br.isValid(codePages)) {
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

    /** Looks up or builds a valid cached block in the collision-free 4 KiB page table. */
    CachedBlock lookupOrDecode(int startPc) {
        if (pendingReadyCount.get() > 0) {
            drainReadyCompiles();
        }
        int phys = toMem1Offset(startPc);
        if (phys < 0 || phys + 4 > GameCubeMemory.MEM1_SIZE) return null;
        int gVer = codePages.globalVersion();
        if (gVer != cachedGlobalVer) {
            invalidateAllPages(gVer);
        }
        int page = phys >>> PAGE_SHIFT;
        int slot = (phys >>> 2) & PAGE_SLOT_MASK;
        int curPageVer = codePages.pageVersionFast(page);
        CachedBlock[] pg = pageTable[page];
        if (pg != null) {
            if (pageCachedVer[page] != curPageVer) {
                invalidateSinglePage(page, curPageVer);
            }
            CachedBlock entry = pg[slot];
            if (entry != null) {
                if (entry.startPc == startPc && !entry.invalidated
                        && (entry.isValid(codePages) || entry.revalidateIfUnchanged(mem, codePages))) {
                    stats.recordHit();
                    return entry;
                }
                if (entry.startPc != startPc && !entry.invalidated && entry.isValid(codePages)) {
                    stats.recordCollision();
                }
                detachBlock(entry);
                pg[slot] = null;
            }
        } else {
            pg = allocatePage(page, curPageVer);
        }
        stats.recordMiss();
        int preservedHits = pageHits[page][slot];
        CachedBlock entry = decodeBlock(startPc, phys, slot, preservedHits);
        if (entry != null) {
            pg[slot] = entry;
        }
        return entry;
    }

    /**
     * Executes a chain of directly linked compiled Tier 2 blocks without returning to the
     * outer CPU dispatch loop or doing page-table lookups.
     */
    int executeCompiledChain(CachedBlock first, GekkoCpu cpu, int[] gpr, int budget, boolean ee, boolean hadDecHandler) {
        int totalRan = 0;
        int remaining = budget;
        CachedBlock cur = first;
        for (int step = 0; step < MAX_CHAIN_STEPS; step++) {
            int hits = ++cur.hits;
            int[] hitPage = pageHits[cur.startPage];
            if (hitPage != null) hitPage[cur.startSlot] = hits;
            lru.touch(cur.lruNode);
            jitExecutions++;
            int ran = cur.compiled.run(cpu, gpr, mem, remaining);
            if (ran > cur.length) {
                stats.recordLinkedHits((ran / cur.length) - 1);
            }
            totalRan += ran;
            remaining -= ran;
            lastChainedBlock = cur;

            if (remaining <= 0 || cpu.isHalted() || cur.mayChangeMsr) break;
            if (ee && (mem.hasPendingExternalInterrupt() || cpu.hasPendingDecException())) break;
            if (cur.hasMemoryWrites && !hadDecHandler && mem.hasDecHandler()) break;

            int nextPc = cpu.pc();
            CachedBlock next = null;
            if (cur.linkedNextPc == nextPc) {
                CachedBlock cand = cur.linkedNext;
                if (cand != null && !cand.invalidated && cand.isValid(codePages)) {
                    next = cand;
                } else {
                    cur.linkedNext = null;
                    cur.linkedNextPc = 0;
                }
            } else if (cur.linkedBranchPc == nextPc) {
                CachedBlock cand = cur.linkedBranch;
                if (cand != null && !cand.invalidated && cand.isValid(codePages)) {
                    next = cand;
                } else {
                    cur.linkedBranch = null;
                    cur.linkedBranchPc = 0;
                }
            }
            if (next == null || next.compiled == null || next.idleCandidate || next.length > remaining
                    || (next.hleKind != GekkoHleMemOps.KIND_NONE && org.emu.core.HleMemOpsConfig.isEnabled())) {
                break;
            }
            stats.recordLinkedHit();
            cur = next;
        }
        stats.recordJitInstructions(totalRan);
        return totalRan;
    }

    int executeBlock(CachedBlock block, GekkoCpu cpu, int[] gpr, int budget) {
        if (pendingReadyCount.get() > 0) {
            drainReadyCompiles();
        }
        int hits = ++block.hits;
        int[] hitPage = pageHits[block.startPage];
        if (hitPage != null) hitPage[block.startSlot] = hits;

        Block fn = block.compiled;
        if (fn != null && jitEnabled) {
            lru.touch(block.lruNode);
            jitExecutions++;
            int ran = fn.run(cpu, gpr, mem, budget);
            stats.recordJitInstructions(ran);
            if (ran > block.length) {
                stats.recordLinkedHits((ran / block.length) - 1);
            }
            return ran;
        }

        if (jitEnabled && block.length >= MIN_JIT_BLOCK_INSNS) {
            if (block.compileState == COMPILE_NONE && hits >= compileThreshold) {
                submitAsyncCompile(block);
                if (!asyncCompiler.isAsyncEnabled()) {
                    drainReadyCompiles();
                    fn = block.compiled;
                    if (fn != null) {
                        lru.touch(block.lruNode);
                        jitExecutions++;
                        int ran = fn.run(cpu, gpr, mem, budget);
                        stats.recordJitInstructions(ran);
                        if (ran > block.length) {
                            stats.recordLinkedHits((ran / block.length) - 1);
                        }
                        return ran;
                    }
                }
            } else if (block.compileState == COMPILE_QUEUED && jitExecutions == 0
                    && hits >= Math.max(compileThreshold * 4, 160)) {
                // One-time cold bootstrap catch-up before any Tier 2 block has executed yet
                asyncCompiler.awaitIdle(50L);
                drainReadyCompiles();
                fn = block.compiled;
                if (fn != null) {
                    lru.touch(block.lruNode);
                    jitExecutions++;
                    int ran = fn.run(cpu, gpr, mem, budget);
                    stats.recordJitInstructions(ran);
                    if (ran > block.length) {
                        stats.recordLinkedHits((ran / block.length) - 1);
                    }
                    return ran;
                }
            }
        }

        // Tier 1 cached basic-block/superblock interpreter (also used on Android ART)
        cachedInterpExecutions++;
        int len = block.length;
        int[] insns = block.insns;
        int[] pcs = block.pcs;
        int startPc = block.startPc;
        boolean checkSmc = block.hasMemoryWrites;
        boolean checkSideExits = block.hasSideExits;
        for (int i = 0; i < len; i++) {
            int curPc = pcs != null ? pcs[i] : (startPc + (i << 2));
            int insn = insns[i];
            cpu.setPc(curPc + 4);
            cpu.execDecoded(insn, curPc);
            if (checkSideExits && i + 1 < len && (insn >>> 26) == 16) {
                int expectedNext = pcs != null ? pcs[i + 1] : (startPc + ((i + 1) << 2));
                if (cpu.pc() != expectedNext) {
                    cpu.accountBlockCycles(i + 1);
                    stats.recordInterpInstructions(i + 1);
                    return i + 1;
                }
            }
            if (checkSmc && i + 1 < len && !block.isValid(codePages)) {
                cpu.accountBlockCycles(i + 1);
                stats.recordInterpInstructions(i + 1);
                return i + 1;
            }
        }
        cpu.accountBlockCycles(len);
        stats.recordInterpInstructions(len);
        return len;
    }

    private CachedBlock decodeBlock(int startPc, int physStart, int startSlot, int initialHits) {
        int[] buf = decodeBuf;
        int[] pcBuf = decodePcBuf;
        int len = 0;
        int segments = 1;
        int sideExits = 0;
        boolean endsWithBranch = false;
        boolean hasWrites = false;
        boolean mayChangeMsr = false;
        boolean isSuperblock = false;
        boolean hasSideExits = false;
        int curPc = startPc;

        while (len < MAX_BLOCK_INSNS) {
            int phys = toMem1Offset(curPc);
            if (phys < 0 || phys + 4 > GameCubeMemory.MEM1_SIZE) break;
            int insn = mem.fastRead32(curPc);
            int op = insn >>> 26;
            if (isTimerSprWrite(op, insn)) {
                break;
            }
            buf[len] = insn;
            pcBuf[len] = curPc;
            len++;
            if (mayWriteMemory(op, insn)) hasWrites = true;
            if (mayAlterMsr(op, insn)) mayChangeMsr = true;

            if (isBlockTerminator(op, insn)) {
                // Superblock #0: continue fall-through across forward conditional `bc` (LK=0) with side-exit
                if (op == 16 && (insn & 1) == 0 && sideExits < MAX_SIDE_EXITS && len < MAX_BLOCK_INSNS - 4) {
                    int bd = (short) (insn & 0xFFFC);
                    int target = ((insn & 2) != 0) ? bd : (curPc + bd);
                    if (target != startPc && Integer.compareUnsigned(target, curPc) > 0) {
                        sideExits++;
                        hasSideExits = true;
                        isSuperblock = true;
                        curPc += 4;
                        continue;
                    }
                }
                // Superblock formation #1: inline FORWARD unconditional non-linking branch `b target`
                // (never follow backward loop back-edges, preventing trace phase-shifting across loop headers)
                if (op == 18 && (insn & 1) == 0 && segments < MAX_SUPERBLOCK_SEGMENTS && len < MAX_BLOCK_INSNS - 4) {
                    int li = ((insn & 0x03FF_FFFC) << 6) >> 6;
                    int target = (insn & 2) != 0 ? li : (curPc + li);
                    if (Integer.compareUnsigned(target, curPc) > 0 && toMem1Offset(target) >= 0
                            && !containsPc(pcBuf, len, target)) {
                        isSuperblock = true;
                        segments++;
                        curPc = target;
                        continue;
                    }
                }
                // Superblock formation #2: inline short pure leaf function `bl target ... blr`
                if (op == 18 && (insn & 1) != 0 && segments + 1 < MAX_SUPERBLOCK_SEGMENTS
                        && len + MAX_LEAF_INSNS + 2 < MAX_BLOCK_INSNS) {
                    int li = ((insn & 0x03FF_FFFC) << 6) >> 6;
                    int target = (insn & 2) != 0 ? li : (curPc + li);
                    int returnPc = curPc + 4;
                    int inlined = tryInlineLeaf(target, buf, pcBuf, len, startPc, returnPc);
                    if (inlined > 0) {
                        for (int k = len; k < len + inlined; k++) {
                            int lOp = buf[k] >>> 26;
                            if (mayWriteMemory(lOp, buf[k])) hasWrites = true;
                            if (mayAlterMsr(lOp, buf[k])) mayChangeMsr = true;
                        }
                        len += inlined;
                        isSuperblock = true;
                        segments += 2;
                        curPc = returnPc;
                        continue;
                    }
                }
                endsWithBranch = (op == 16 || op == 18 || op == 19);
                break;
            }
            curPc += 4;
        }
        if (len < 2) return null;

        // Mark exact 64-byte code lines and collect all unique 4 KiB pages covered by this block/superblock
        int pageCount = 0;
        byte[] ram = mem.rawMem1();
        int globalVer = codePages.globalVersion();
        for (int i = 0; i < len; i++) {
            int insnPhys = toMem1Offset(pcBuf[i]);
            int p = insnPhys >>> PAGE_SHIFT;
            int ver = codePages.markCodeLine(insnPhys, ram);
            boolean exists = false;
            for (int j = 0; j < pageCount; j++) {
                if (decodePages[j] == p) {
                    exists = true;
                    break;
                }
            }
            if (!exists) {
                if (pageCount >= decodePages.length) {
                    return null;
                }
                decodePages[pageCount] = p;
                decodePageVers[pageCount] = ver;
                pageCount++;
            }
        }

        int startPage = decodePages[0];
        int startVer = decodePageVers[0];
        int endPage = pageCount > 1 ? decodePages[1] : startPage;
        int endVer = pageCount > 1 ? decodePageVers[1] : startVer;
        int[] extraPages = null;
        int[] extraVers = null;
        if (pageCount > 2) {
            int extra = pageCount - 2;
            extraPages = new int[extra];
            extraVers = new int[extra];
            System.arraycopy(decodePages, 2, extraPages, 0, extra);
            System.arraycopy(decodePageVers, 2, extraVers, 0, extra);
        }

        int[] trimmedInsns = Arrays.copyOf(buf, len);
        int[] trimmedPcs = isSuperblock ? Arrays.copyOf(pcBuf, len) : null;
        boolean idleCand = !isSuperblock && isPureIdleCandidate(trimmedInsns, len, startPc);
        byte hleKind = !isSuperblock ? GekkoHleMemOps.detect(trimmedInsns, len, startPc) : GekkoHleMemOps.KIND_NONE;
        return new CachedBlock(startPc, startSlot, len, trimmedInsns, trimmedPcs,
                startPage, endPage, startVer, endVer, extraPages, extraVers, globalVer,
                endsWithBranch, idleCand, hasWrites, mayChangeMsr, isSuperblock, hasSideExits, hleKind, initialHits);
    }

    private int tryInlineLeaf(int targetPc, int[] buf, int[] pcBuf, int baseLen, int blockStartPc, int returnPc) {
        if (targetPc == blockStartPc || targetPc == returnPc || toMem1Offset(targetPc) < 0) return 0;
        if (containsPc(pcBuf, baseLen, targetPc)) return 0;
        int leafLen = 0;
        int pc = targetPc;
        while (leafLen < MAX_LEAF_INSNS) {
            int phys = toMem1Offset(pc);
            if (phys < 0 || phys + 4 > GameCubeMemory.MEM1_SIZE) return 0;
            int insn = mem.fastRead32(pc);
            int op = insn >>> 26;
            if (isTimerSprWrite(op, insn) || mayAlterMsr(op, insn)) return 0;
            if (isUnconditionalBlr(insn)) {
                buf[baseLen + leafLen] = insn;
                pcBuf[baseLen + leafLen] = pc;
                return leafLen + 1;
            }
            if (isBlockTerminator(op, insn)) return 0;
            if (writesLr(op, insn)) return 0;
            buf[baseLen + leafLen] = insn;
            pcBuf[baseLen + leafLen] = pc;
            leafLen++;
            pc += 4;
        }
        return 0;
    }

    private static boolean containsPc(int[] pcBuf, int len, int targetPc) {
        for (int i = 0; i < len; i++) {
            if (pcBuf[i] == targetPc) return true;
        }
        return false;
    }

    private static boolean isUnconditionalBlr(int insn) {
        return (insn >>> 26) == 19
                && (((insn >>> 1) & 1023) == 16)
                && ((((insn >>> 21) & 31) & 20) == 20)
                && (insn & 1) == 0;
    }

    private static boolean writesLr(int op, int insn) {
        if (op == 31 && (((insn >>> 1) & 1023) == 467)) {
            int raw = (insn >>> 11) & 0x3FF;
            int spr = ((raw & 0x1F) << 5) | ((raw >>> 5) & 0x1F);
            return spr == 8;
        }
        return false;
    }

    private static boolean mayAlterMsr(int op, int insn) {
        if (op == 17) return true; // sc
        if (op == 19 && (((insn >>> 1) & 1023) == 50)) return true; // rfi
        return op == 31 && (((insn >>> 1) & 1023) == 146); // mtmsr
    }

    private static boolean isPureIdleCandidate(int[] insns, int len, int startPc) {
        if (len < 2 || len > 8) return false;
        int last = insns[len - 1];
        int lastOp = last >>> 26;
        if ((last & 1) != 0) return false; // reject LK=1 (calls)
        int branchPc = startPc + ((len - 1) << 2);
        if (lastOp == 16) {
            int bo = (last >>> 21) & 0x1F;
            if ((bo & 4) == 0) return false; // reject CTR-decrementing loops
            int bd = (short) (last & 0xFFFC);
            int target = ((last & 2) != 0) ? bd : (branchPc + bd);
            if (target != startPc) return false;
        } else if (lastOp == 18) {
            int li = ((last & 0x03FF_FFFC) << 6) >> 6;
            int target = ((last & 2) != 0) ? li : (branchPc + li);
            if (target != startPc) return false;
        } else {
            return false;
        }
        // Only allow strictly side-effect-free read/compare/bit-test/barrier ops (VI retrace,
        // __OSIdleThread, memory flag waits, and DSP mailbox/CSR polling loops).
        for (int i = 0; i < len - 1; i++) {
            int ins = insns[i];
            int op = ins >>> 26;
            switch (op) {
                case 10, 11, 14, 15, 21, 24, 25, 26, 27, 28, 29, 32, 34, 40, 42 -> { }
                case 19 -> {
                    int xo = (ins >>> 1) & 1023;
                    if (xo != 150) return false; // isync only
                }
                case 31 -> {
                    int xo = (ins >>> 1) & 1023;
                    switch (xo) {
                        case 0, 23, 28, 32, 60, 83, 87, 124, 279, 316, 343, 444, 476, 598, 854, 922, 954 -> { }
                        default -> { return false; }
                    }
                }
                default -> { return false; }
            }
        }
        return true;
    }

    private static boolean isTimerSprWrite(int op, int insn) {
        if (op != 31) return false;
        int xo = (insn >>> 1) & 1023;
        if (xo != 467) return false;
        int raw = (insn >>> 11) & 0x3FF;
        int spr = ((raw & 0x1F) << 5) | ((raw >>> 5) & 0x1F);
        return spr == 22 || spr == 284 || spr == 285; // DEC, TBL, TBU
    }

    private static boolean isBlockTerminator(int op, int insn) {
        if (op == 16 || op == 17 || op == 18 || op == 19) return true;
        if (op == 31) {
            int xo = (insn >>> 1) & 1023;
            if (xo == 146 || xo == 150) return true; // mtmsr, stwcx.
            if (xo == 467) {
                int raw = (insn >>> 11) & 0x3FF;
                int spr = ((raw & 0x1F) << 5) | ((raw >>> 5) & 0x1F);
                return spr != 8 && spr != 9; // Keep LR & CTR writes inside blocks
            }
        }
        return false;
    }

    private static boolean mayWriteMemory(int op, int insn) {
        if (op == 4) {
            int xo6 = (insn >>> 1) & 63;
            int xo10 = (insn >>> 1) & 1023;
            return xo6 == 7 || xo6 == 39 || xo10 == 1014; // psq_stx, psq_stux, dcbz_l
        }
        if (op >= 36 && op <= 39) return true;
        if (op == 44 || op == 45 || op == 47) return true;
        if (op >= 52 && op <= 55) return true;
        if (op == 60 || op == 61) return true;
        if (op == 31) {
            int xo = (insn >>> 1) & 1023;
            return xo == 150 || xo == 151 || xo == 183 || xo == 215 || xo == 247
                    || xo == 407 || xo == 439 || xo == 662 || xo == 663 || xo == 695
                    || xo == 727 || xo == 759 || xo == 918 || xo == 983 || xo == 1014;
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

    // =========================================================================
    // Tier 2: JVM Bytecode Recompiler (Register Locals + Lazy CR0 + Fastmem)
    // =========================================================================
    // Locals layout:
    //   0: this (Block)
    //   1: cpu  (GekkoCpu)
    //   2: gpr  (int[])
    //   3: mem  (GameCubeMemory)
    //   4: budget (int)
    //   5: scratch (int)
    //   6: ran (int)
    //   7: lazyCr0A (int)
    //   8: lazyCr0B (int)
    //   9..9+K-1: cached hottest GPRs (int)

    private static final class EmitCtx {
        final JvmBytecodeEmitter e;
        final int[] regToLocal = new int[32];
        final int[] localToReg = new int[MAX_LOCAL_GPRS];
        final boolean[] localWritten = new boolean[MAX_LOCAL_GPRS];
        int localCount;
        int lazyCr0State = LAZY_NONE;
        boolean cr0EverWritten;
        boolean cr0ReadBeforeWrite;

        EmitCtx(JvmBytecodeEmitter e) {
            this.e = e;
            Arrays.fill(regToLocal, -1);
        }

        void loadReg(int reg) {
            int slot = regToLocal[reg];
            if (slot >= 0) {
                e.iload(slot);
            } else {
                e.aload(2);
                e.iconst(reg);
                e.op(OP_IALOAD);
            }
        }

        /** Stores top-of-stack int into guest GPR {@code reg}. */
        void storeReg(int reg) {
            int slot = regToLocal[reg];
            if (slot >= 0) {
                e.istore(slot);
                localWritten[slot - 9] = true;
            } else {
                e.istore(5);
                e.aload(2);
                e.iconst(reg);
                e.iload(5);
                e.op(OP_IASTORE);
            }
        }

        /** Stores local {@code srcLocal} into guest GPR {@code reg}. */
        void storeRegFromLocal(int reg, int srcLocal) {
            int slot = regToLocal[reg];
            if (slot >= 0) {
                if (slot != srcLocal) {
                    e.iload(srcLocal);
                    e.istore(slot);
                }
                localWritten[slot - 9] = true;
            } else {
                e.aload(2);
                e.iconst(reg);
                e.iload(srcLocal);
                e.op(OP_IASTORE);
            }
        }

        void emitLoadAllLocals() {
            for (int k = 0; k < localCount; k++) {
                e.aload(2);
                e.iconst(localToReg[k]);
                e.op(OP_IALOAD);
                e.istore(9 + k);
            }
        }

        void emitFlushWrittenLocals() {
            for (int k = 0; k < localCount; k++) {
                if (localWritten[k]) {
                    e.aload(2);
                    e.iconst(localToReg[k]);
                    e.iload(9 + k);
                    e.op(OP_IASTORE);
                }
            }
        }

        void setLazyCr0ResFromLocal(int srcLocal) {
            cr0EverWritten = true;
            if (srcLocal != 7) {
                e.iload(srcLocal);
                e.istore(7);
            }
            lazyCr0State = LAZY_RES;
        }

        void setLazyCr0Cmp(boolean signed) {
            // Stack has (..., a, b)
            cr0EverWritten = true;
            e.istore(8);
            e.istore(7);
            lazyCr0State = signed ? LAZY_CMP_S : LAZY_CMP_U;
        }

        void noteCrRead() {
            if (!cr0EverWritten) {
                cr0ReadBeforeWrite = true;
            }
        }

        void flushLazyCr0() {
            emitMaterializeCr0(lazyCr0State);
            lazyCr0State = LAZY_NONE;
        }

        void emitMaterializeCr0(int state) {
            switch (state) {
                case LAZY_RES -> {
                    e.aload(1);
                    e.iload(7);
                    e.invokeVirtual(CPU_CLASS, "setCr0", "(I)V");
                }
                case LAZY_CMP_S -> {
                    e.aload(1);
                    e.iconst(0);
                    e.iload(7);
                    e.iload(8);
                    e.invokeVirtual(CPU_CLASS, "cmpSigned", "(III)V");
                }
                case LAZY_CMP_U -> {
                    e.aload(1);
                    e.iconst(0);
                    e.iload(7);
                    e.iload(8);
                    e.invokeVirtual(CPU_CLASS, "cmpUnsigned", "(III)V");
                }
                default -> { }
            }
        }

        boolean canFuseBc(int bo, int bi) {
            return lazyCr0State != LAZY_NONE
                    && (bo & 0x10) == 0
                    && (bo & 4) != 0
                    && bi >= 0 && bi <= 2;
        }

        void emitBranchIfBcFalse(int bo, int bi, int state, Label notTaken) {
            boolean branchIfSet = (bo & 8) != 0;
            if (state == LAZY_RES) {
                e.iload(7);
                int jmp = switch (bi) {
                    case 0 -> branchIfSet ? OP_IFGE : OP_IFLT;
                    case 1 -> branchIfSet ? OP_IFLE : OP_IFGT;
                    default -> branchIfSet ? OP_IFNE : OP_IFEQ;
                };
                e.branch(jmp, notTaken);
            } else if (state == LAZY_CMP_S) {
                e.iload(7);
                e.iload(8);
                int jmp = switch (bi) {
                    case 0 -> branchIfSet ? OP_IF_ICMPGE : OP_IF_ICMPLT;
                    case 1 -> branchIfSet ? OP_IF_ICMPLE : OP_IF_ICMPGT;
                    default -> branchIfSet ? OP_IF_ICMPNE : OP_IF_ICMPEQ;
                };
                e.branch(jmp, notTaken);
            } else { // LAZY_CMP_U
                e.iload(7);
                e.iload(8);
                if (bi == 2) {
                    e.branch(branchIfSet ? OP_IF_ICMPNE : OP_IF_ICMPEQ, notTaken);
                } else {
                    e.invokeStatic("java/lang/Integer", "compareUnsigned", "(II)I");
                    int jmp = (bi == 0)
                            ? (branchIfSet ? OP_IFGE : OP_IFLT)
                            : (branchIfSet ? OP_IFLE : OP_IFGT);
                    e.branch(jmp, notTaken);
                }
            }
        }
    }

    private static CompiledResult compileToResult(CachedBlock block, long startNanos) {
        try {
            String className = "org/emu/gamecube/GekkoBlk" + CLASS_SEQ.incrementAndGet();
            JvmBytecodeEmitter e = new JvmBytecodeEmitter(className, SUPER_CLASS, null, "run", METHOD_DESC);
            EmitCtx ctx = new EmitCtx(e);

            int len = block.length;
            int startPc = block.startPc;
            int lastInsn = block.insns[len - 1];
            int lastOp = lastInsn >>> 26;

            // Detect tight conditional self-loop: bc (LK=0) branching back to startPc
            boolean isSelfLoop = false;
            int selfLoopBo = 0, selfLoopBi = 0, selfLoopFallthrough = 0;
            if (lastOp == 16 && (lastInsn & 1) == 0) {
                int lastPc = block.pcAt(len - 1);
                int bd = (short) (lastInsn & 0xFFFC);
                int target = ((lastInsn & 2) != 0) ? bd : (lastPc + bd);
                if (target == startPc) {
                    isSelfLoop = true;
                    selfLoopBo = (lastInsn >>> 21) & 31;
                    selfLoopBi = (lastInsn >>> 16) & 31;
                    selfLoopFallthrough = lastPc + 4;
                }
            }

            // Static register frequency scan to allocate hottest GPRs into JVM locals
            allocateHotGprLocals(block, ctx, isSelfLoop);

            int totalLocals = 9 + ctx.localCount;
            e.setMaxStack(12);
            e.setMaxLocals(totalLocals);
            int[] frameTags = new int[totalLocals];
            String[] frameClasses = new String[totalLocals];
            frameTags[0] = ITEM_OBJECT; frameClasses[0] = className;
            frameTags[1] = ITEM_OBJECT; frameClasses[1] = CPU_CLASS;
            frameTags[2] = ITEM_OBJECT; frameClasses[2] = "[I";
            frameTags[3] = ITEM_OBJECT; frameClasses[3] = MEM_CLASS;
            for (int i = 4; i < totalLocals; i++) frameTags[i] = ITEM_INTEGER;
            e.setFrameLocals(frameTags, frameClasses);

            // Initialize fixed scratch/counter/lazy locals + load cached GPRs BEFORE loopHead
            e.iconst(0); e.istore(5);
            e.iconst(0); e.istore(6);
            e.iconst(0); e.istore(7);
            e.iconst(0); e.istore(8);
            ctx.emitLoadAllLocals();

            Label loopHead = null;
            if (isSelfLoop) {
                loopHead = e.newLabel();
                e.bindLabel(loopHead);
            }

            for (int i = 0; i < len; i++) {
                int insn = block.insns[i];
                int curPc = block.pcAt(i);
                boolean isLast = (i == len - 1);

                // Mid-superblock unconditional branch / inlined leaf call / inlined blr
                if (!isLast && (insn >>> 26) == 18) {
                    if ((insn & 1) != 0) {
                        e.aload(1);
                        e.iconst(curPc + 4);
                        e.invokeVirtual(CPU_CLASS, "setLr", "(I)V");
                    }
                    continue;
                }
                if (!isLast && isUnconditionalBlr(insn)) {
                    continue;
                }

                // Mid-superblock forward conditional branch `bc` (LK=0): emit exact side-exit when taken
                if (!isLast && (insn >>> 26) == 16 && (insn & 1) == 0) {
                    int bo = (insn >>> 21) & 31;
                    int bi = (insn >>> 16) & 31;
                    int bd = (short) (insn & 0xFFFC);
                    int target = ((insn & 2) != 0) ? bd : (curPc + bd);
                    if (isSelfLoop && !ctx.cr0EverWritten) {
                        ctx.noteCrRead();
                    }
                    Label cont = e.newLabel();
                    int savedLazy = ctx.lazyCr0State;
                    boolean fused = ctx.canFuseBc(bo, bi);
                    if (fused) {
                        ctx.emitBranchIfBcFalse(bo, bi, savedLazy, cont);
                    } else {
                        ctx.noteCrRead();
                        ctx.flushLazyCr0();
                        savedLazy = LAZY_NONE;
                        e.aload(1); e.iconst(bo); e.iconst(bi);
                        e.invokeVirtual(CPU_CLASS, "evalBc", "(II)Z");
                        e.branch(OP_IFEQ, cont);
                    }
                    if (target != block.pcAt(i + 1)) {
                        if (savedLazy != LAZY_NONE) ctx.emitMaterializeCr0(savedLazy);
                        ctx.emitFlushWrittenLocals();
                        if (isSelfLoop) {
                            e.iload(6); e.iconst(i + 1); e.op(OP_IADD); e.istore(6);
                            e.aload(1); e.iconst(target); e.iload(6);
                            e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                            e.iload(6); e.op(OP_IRETURN);
                        } else {
                            e.aload(1); e.iconst(target); e.iconst(i + 1);
                            e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                            e.iconst(i + 1); e.op(OP_IRETURN);
                        }
                    }
                    e.bindLabel(cont);
                    continue;
                }

                // Native self-loop terminator
                if (isLast && isSelfLoop) {
                    Label exitFallthrough = e.newLabel();
                    Label exitBudget = e.newLabel();

                    e.iload(6); e.iconst(len); e.op(OP_IADD); e.istore(6);

                    int savedLazy = ctx.lazyCr0State;
                    boolean fused = ctx.canFuseBc(selfLoopBo, selfLoopBi);
                    if (fused) {
                        ctx.emitBranchIfBcFalse(selfLoopBo, selfLoopBi, savedLazy, exitFallthrough);
                    } else {
                        ctx.noteCrRead();
                        ctx.flushLazyCr0();
                        savedLazy = LAZY_NONE;
                        e.aload(1);
                        e.iconst(selfLoopBo);
                        e.iconst(selfLoopBi);
                        e.invokeVirtual(CPU_CLASS, "evalBc", "(II)Z");
                        e.branch(OP_IFEQ, exitFallthrough);
                    }

                    // Branch taken back to startPc: continue if ran + len <= budget && !pendingExtIrq
                    e.iload(6); e.iconst(len); e.op(OP_IADD);
                    e.iload(4);
                    e.branch(OP_IF_ICMPGT, exitBudget);

                    e.aload(3);
                    e.invokeVirtual(MEM_CLASS, "hasPendingExternalInterrupt", "()Z");
                    e.branch(OP_IFNE, exitBudget);

                    // If loop body reads CR0 before writing it, materialize CR0 before looping back
                    if (savedLazy != LAZY_NONE && ctx.cr0ReadBeforeWrite) {
                        ctx.emitMaterializeCr0(savedLazy);
                    }
                    e.branch(OP_GOTO, loopHead);

                    e.bindLabel(exitBudget);
                    if (savedLazy != LAZY_NONE) ctx.emitMaterializeCr0(savedLazy);
                    ctx.emitFlushWrittenLocals();
                    e.aload(1); e.iconst(startPc); e.iload(6);
                    e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                    e.iload(6); e.op(OP_IRETURN);

                    e.bindLabel(exitFallthrough);
                    if (savedLazy != LAZY_NONE) ctx.emitMaterializeCr0(savedLazy);
                    ctx.emitFlushWrittenLocals();
                    e.aload(1); e.iconst(selfLoopFallthrough); e.iload(6);
                    e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                    e.iload(6); e.op(OP_IRETURN);

                    return finishCompile(block, e, startNanos);
                }

                // Unconditional b / bl / ba / bla terminator
                if (isLast && (insn >>> 26) == 18) {
                    ctx.flushLazyCr0();
                    ctx.emitFlushWrittenLocals();
                    int li = ((insn & 0x03FF_FFFC) << 6) >> 6;
                    int target = (insn & 2) != 0 ? li : (curPc + li);
                    if ((insn & 1) != 0) {
                        e.aload(1);
                        e.iconst(curPc + 4);
                        e.invokeVirtual(CPU_CLASS, "setLr", "(I)V");
                    }
                    e.aload(1); e.iconst(target); e.iconst(len);
                    e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                    e.iconst(len); e.op(OP_IRETURN);
                    return finishCompile(block, e, startNanos);
                }

                // Conditional branch (bc) terminator (non-self-loop)
                if (isLast && (insn >>> 26) == 16) {
                    int bo = (insn >>> 21) & 31;
                    int bi = (insn >>> 16) & 31;
                    int bd = (short) (insn & 0xFFFC);
                    int target = ((insn & 2) != 0) ? bd : (curPc + bd);
                    int fallthrough = curPc + 4;
                    if ((insn & 1) != 0) {
                        e.aload(1); e.iconst(fallthrough);
                        e.invokeVirtual(CPU_CLASS, "setLr", "(I)V");
                    }
                    int savedLazy = ctx.lazyCr0State;
                    boolean fused = ctx.canFuseBc(bo, bi);
                    Label notTaken = e.newLabel();
                    if (fused) {
                        ctx.emitBranchIfBcFalse(bo, bi, savedLazy, notTaken);
                    } else {
                        ctx.noteCrRead();
                        ctx.flushLazyCr0();
                        savedLazy = LAZY_NONE;
                        e.aload(1); e.iconst(bo); e.iconst(bi);
                        e.invokeVirtual(CPU_CLASS, "evalBc", "(II)Z");
                        e.branch(OP_IFEQ, notTaken);
                    }

                    if (savedLazy != LAZY_NONE) ctx.emitMaterializeCr0(savedLazy);
                    ctx.emitFlushWrittenLocals();
                    e.aload(1); e.iconst(target); e.iconst(len);
                    e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                    e.iconst(len); e.op(OP_IRETURN);

                    e.bindLabel(notTaken);
                    if (savedLazy != LAZY_NONE) ctx.emitMaterializeCr0(savedLazy);
                    ctx.emitFlushWrittenLocals();
                    e.aload(1); e.iconst(fallthrough); e.iconst(len);
                    e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                    e.iconst(len); e.op(OP_IRETURN);
                    return finishCompile(block, e, startNanos);
                }

                // Unconditional blr terminator
                if (isLast && isUnconditionalBlr(insn)) {
                    ctx.flushLazyCr0();
                    ctx.emitFlushWrittenLocals();
                    e.aload(1);
                    e.aload(1);
                    e.invokeVirtual(CPU_CLASS, "lr", "()I");
                    e.iconst(~3); e.op(OP_IAND);
                    e.iconst(len);
                    e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                    e.iconst(len); e.op(OP_IRETURN);
                    return finishCompile(block, e, startNanos);
                }

                if (!emitInstruction(ctx, insn)) {
                    // Fallback to decoded interpreter: flush lazy CR0 & dirty locals, run, then reload locals
                    ctx.noteCrRead();
                    ctx.flushLazyCr0();
                    ctx.emitFlushWrittenLocals();
                    e.aload(1); e.iconst(curPc + 4);
                    e.invokeVirtual(CPU_CLASS, "setPc", "(I)V");
                    e.aload(1); e.iconst(insn); e.iconst(curPc);
                    e.invokeVirtual(CPU_CLASS, "execDecoded", "(II)V");
                    if (isLast) {
                        e.aload(1); e.iconst(len);
                        e.invokeVirtual(CPU_CLASS, "accountBlockCycles", "(I)V");
                        e.iconst(len); e.op(OP_IRETURN);
                        return finishCompile(block, e, startNanos);
                    }
                    ctx.emitLoadAllLocals();
                }

                // Mid-block SMC guard after any memory-writing instruction
                if (!isLast && mayWriteMemory(insn >>> 26, insn)) {
                    // If an SMC exit occurs before the first CR0 write in a self-loop, ensure back-edge
                    // materializes CR0 so a mid-loop SMC exit on iteration 2+ observes exact CR0.
                    if (isSelfLoop && !ctx.cr0EverWritten) {
                        ctx.noteCrRead();
                    }
                    Label cont = e.newLabel();
                    Label smcExit = e.newLabel();
                    emitSmcValidityCheck(e, block, smcExit);
                    e.branch(OP_GOTO, cont);

                    e.bindLabel(smcExit);
                    if (ctx.lazyCr0State != LAZY_NONE) {
                        ctx.emitMaterializeCr0(ctx.lazyCr0State);
                    }
                    ctx.emitFlushWrittenLocals();
                    int nextPc = curPc + 4;
                    if (isSelfLoop) {
                        e.iload(6); e.iconst(i + 1); e.op(OP_IADD); e.istore(6);
                        e.aload(1); e.iconst(nextPc); e.iload(6);
                        e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                        e.iload(6); e.op(OP_IRETURN);
                    } else {
                        e.aload(1); e.iconst(nextPc); e.iconst(i + 1);
                        e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
                        e.iconst(i + 1); e.op(OP_IRETURN);
                    }
                    e.bindLabel(cont);
                }
            }

            // Straight-line block exit
            ctx.flushLazyCr0();
            ctx.emitFlushWrittenLocals();
            e.aload(1);
            e.iconst(block.pcAt(len - 1) + 4);
            e.iconst(len);
            e.invokeVirtual(CPU_CLASS, "finishBlock", "(II)V");
            e.iconst(len); e.op(OP_IRETURN);
            return finishCompile(block, e, startNanos);
        } catch (Throwable t) {
            return new CompiledResult(block, null, 0, System.nanoTime() - startNanos);
        }
    }

    private static void emitSmcValidityCheck(JvmBytecodeEmitter e, CachedBlock block, Label smcExit) {
        e.aload(1);
        e.iconst(block.startPage);
        e.iconst(block.endPage);
        e.aload(0); e.getField(SUPER_CLASS, "ver0", "I");
        e.aload(0); e.getField(SUPER_CLASS, "ver1", "I");
        e.iconst(block.globalVer);
        e.invokeVirtual(CPU_CLASS, "isBlockValid", "(IIIII)Z");
        e.branch(OP_IFEQ, smcExit);
        if (block.extraPages != null) {
            int n = block.extraPages.length;
            for (int k = 0; k < n; k += 2) {
                int p0 = block.extraPages[k];
                int p1 = (k + 1 < n) ? block.extraPages[k + 1] : p0;
                e.aload(1);
                e.iconst(p0); e.iconst(p1);
                e.aload(0); e.getField(SUPER_CLASS, "extraVers", "[I"); e.iconst(k); e.op(OP_IALOAD);
                e.aload(0); e.getField(SUPER_CLASS, "extraVers", "[I"); e.iconst(k + 1 < n ? k + 1 : k); e.op(OP_IALOAD);
                e.iconst(block.globalVer);
                e.invokeVirtual(CPU_CLASS, "isBlockValid", "(IIIII)Z");
                e.branch(OP_IFEQ, smcExit);
            }
        }
    }

    private static CompiledResult finishCompile(CachedBlock block, JvmBytecodeEmitter e, long startNanos) {
        byte[] bytes = e.toClassBytes();
        Block fn = JvmBytecodeEmitter.defineAndInstantiate(MethodHandles.lookup(), bytes, Block.class);
        int footprint = JitCodeBudgetLru.estimateFootprintBytes(bytes.length);
        return new CompiledResult(block, fn, footprint, System.nanoTime() - startNanos);
    }

    private static void allocateHotGprLocals(CachedBlock block, EmitCtx ctx, boolean isSelfLoop) {
        int[] freq = new int[32];
        int writtenMask = 0;
        int len = block.length;
        for (int i = 0; i < len; i++) {
            int insn = block.insns[i];
            int op = insn >>> 26;
            int rD = (insn >>> 21) & 31;
            int rA = (insn >>> 16) & 31;
            int rB = (insn >>> 11) & 31;
            switch (op) {
                case 7, 14, 15, 32, 34, 40, 42 -> {
                    freq[rD]++;
                    writtenMask |= (1 << rD);
                    if (rA != 0) freq[rA]++;
                }
                case 33, 35, 41, 43 -> {
                    freq[rD]++;
                    freq[rA] += 2;
                    writtenMask |= (1 << rD) | (1 << rA);
                }
                case 37, 39, 45 -> {
                    freq[rD]++;
                    freq[rA] += 2;
                    writtenMask |= (1 << rA);
                }
                case 36, 38, 44 -> {
                    freq[rD]++;
                    if (rA != 0) freq[rA]++;
                }
                case 10, 11 -> freq[rA]++;
                case 20, 21, 24, 25, 26, 27, 28, 29 -> {
                    freq[rD]++;
                    freq[rA]++;
                    writtenMask |= (1 << rA);
                }
                case 31 -> {
                    int xo = (insn >>> 1) & 1023;
                    switch (xo) {
                        case 0, 32 -> { freq[rA]++; freq[rB]++; }
                        case 19, 339 -> { freq[rD]++; writtenMask |= (1 << rD); }
                        case 467 -> freq[rD]++;
                        case 26, 922, 954, 824 -> { freq[rD]++; freq[rA]++; writtenMask |= (1 << rA); }
                        case 104 -> { freq[rD]++; freq[rA]++; writtenMask |= (1 << rD); }
                        case 23, 87, 279, 343 -> {
                            freq[rD]++;
                            writtenMask |= (1 << rD);
                            if (rA != 0) freq[rA]++;
                            freq[rB]++;
                        }
                        case 151, 215, 407 -> {
                            freq[rD]++;
                            if (rA != 0) freq[rA]++;
                            freq[rB]++;
                        }
                        case 55, 119, 311, 375 -> {
                            freq[rD]++;
                            freq[rA] += 2;
                            freq[rB]++;
                            writtenMask |= (1 << rD) | (1 << rA);
                        }
                        case 183, 247, 439 -> {
                            freq[rD]++;
                            freq[rA] += 2;
                            freq[rB]++;
                            writtenMask |= (1 << rA);
                        }
                        case 40, 235, 266 -> {
                            freq[rD]++; freq[rA]++; freq[rB]++;
                            writtenMask |= (1 << rD);
                        }
                        case 24, 28, 60, 124, 284, 316, 412, 444, 476, 536, 792 -> {
                            freq[rD]++; freq[rA]++; freq[rB]++;
                            writtenMask |= (1 << rA);
                        }
                        default -> { }
                    }
                }
                default -> { }
            }
        }
        int minFreq = isSelfLoop ? 1 : 2;
        for (int k = 0; k < MAX_LOCAL_GPRS; k++) {
            int bestReg = -1;
            int bestCount = minFreq - 1;
            for (int r = 0; r < 32; r++) {
                if (ctx.regToLocal[r] < 0 && freq[r] > bestCount) {
                    bestCount = freq[r];
                    bestReg = r;
                }
            }
            if (bestReg < 0) break;
            int idx = ctx.localCount++;
            ctx.regToLocal[bestReg] = 9 + idx;
            ctx.localToReg[idx] = bestReg;
            ctx.localWritten[idx] = (writtenMask & (1 << bestReg)) != 0;
        }
    }

    private static boolean emitInstruction(EmitCtx ctx, int insn) {
        JvmBytecodeEmitter e = ctx.e;
        int op = insn >>> 26;
        int rD = (insn >>> 21) & 31;
        int rA = (insn >>> 16) & 31;
        int rB = (insn >>> 11) & 31;
        int simm = (short) insn;
        int uimm = insn & 0xFFFF;
        switch (op) {
            case 7 -> { // mulli
                ctx.loadReg(rA);
                e.iconst(simm); e.op(OP_IMUL);
                ctx.storeReg(rD);
                return true;
            }
            case 10 -> { // cmpli
                int crf = (insn >>> 23) & 7;
                if (crf == 0) {
                    ctx.loadReg(rA);
                    e.iconst(uimm);
                    ctx.setLazyCr0Cmp(false);
                } else {
                    e.aload(1); e.iconst(crf);
                    ctx.loadReg(rA);
                    e.iconst(uimm);
                    e.invokeVirtual(CPU_CLASS, "cmpUnsigned", "(III)V");
                }
                return true;
            }
            case 11 -> { // cmpi
                int crf = (insn >>> 23) & 7;
                if (crf == 0) {
                    ctx.loadReg(rA);
                    e.iconst(simm);
                    ctx.setLazyCr0Cmp(true);
                } else {
                    e.aload(1); e.iconst(crf);
                    ctx.loadReg(rA);
                    e.iconst(simm);
                    e.invokeVirtual(CPU_CLASS, "cmpSigned", "(III)V");
                }
                return true;
            }
            case 14 -> { // addi / li
                if (rA == 0) {
                    e.iconst(simm);
                } else {
                    ctx.loadReg(rA);
                    if (simm != 0) { e.iconst(simm); e.op(OP_IADD); }
                }
                ctx.storeReg(rD);
                return true;
            }
            case 15 -> { // addis / lis
                int val = simm << 16;
                if (rA == 0) {
                    e.iconst(val);
                } else {
                    ctx.loadReg(rA);
                    if (val != 0) { e.iconst(val); e.op(OP_IADD); }
                }
                ctx.storeReg(rD);
                return true;
            }
            case 20 -> { // rlwimi
                int sh = (insn >>> 11) & 31;
                int mb = (insn >>> 6) & 31;
                int me = (insn >>> 1) & 31;
                int mask = GekkoCpu.ppcMask(mb, me);
                ctx.loadReg(rD);
                if (sh != 0) {
                    e.iconst(sh);
                    e.invokeStatic("java/lang/Integer", "rotateLeft", "(II)I");
                }
                if (mask != -1) { e.iconst(mask); e.op(OP_IAND); }
                ctx.loadReg(rA);
                e.iconst(~mask); e.op(OP_IAND);
                e.op(OP_IOR);
                return storeAndCr0(ctx, rA, (insn & 1) != 0);
            }
            case 21 -> { // rlwinm
                int sh = (insn >>> 11) & 31;
                int mb = (insn >>> 6) & 31;
                int me = (insn >>> 1) & 31;
                int mask = GekkoCpu.ppcMask(mb, me);
                ctx.loadReg(rD);
                if (sh != 0) {
                    e.iconst(sh);
                    e.invokeStatic("java/lang/Integer", "rotateLeft", "(II)I");
                }
                if (mask != -1) { e.iconst(mask); e.op(OP_IAND); }
                return storeAndCr0(ctx, rA, (insn & 1) != 0);
            }
            case 24, 25, 26, 27 -> { // ori, oris, xori, xoris
                int imm = (op == 25 || op == 27) ? (uimm << 16) : uimm;
                if (imm == 0 && rA == rD) return true; // PowerPC nop
                ctx.loadReg(rD);
                if (imm != 0) {
                    e.iconst(imm);
                    e.op((op == 24 || op == 25) ? OP_IOR : OP_IXOR);
                }
                ctx.storeReg(rA);
                return true;
            }
            case 28, 29 -> { // andi., andis.
                int imm = op == 29 ? (uimm << 16) : uimm;
                ctx.loadReg(rD);
                e.iconst(imm); e.op(OP_IAND);
                return storeAndCr0(ctx, rA, true);
            }
            case 32, 34, 40, 42 -> { // lwz, lbz, lhz, lha
                e.aload(3);
                emitEaImm(ctx, rA, simm);
                String m = op == 32 ? "fastRead32" : op == 34 ? "fastRead8" : "fastRead16";
                e.invokeVirtual(MEM_CLASS, m, "(I)I");
                if (op == 42) e.op(OP_I2S);
                ctx.storeReg(rD);
                return true;
            }
            case 33, 35, 41, 43 -> { // lwzu, lbzu, lhzu, lhau
                ctx.loadReg(rA);
                if (simm != 0) { e.iconst(simm); e.op(OP_IADD); }
                e.istore(5);
                boolean cachedD = ctx.regToLocal[rD] >= 0;
                if (!cachedD) { e.aload(2); e.iconst(rD); }
                e.aload(3); e.iload(5);
                String m = op == 33 ? "fastRead32" : op == 35 ? "fastRead8" : "fastRead16";
                e.invokeVirtual(MEM_CLASS, m, "(I)I");
                if (op == 43) e.op(OP_I2S);
                if (cachedD) ctx.storeReg(rD); else e.op(OP_IASTORE);
                ctx.storeRegFromLocal(rA, 5);
                return true;
            }
            case 36, 38, 44 -> { // stw, stb, sth
                e.aload(3);
                emitEaImm(ctx, rA, simm);
                ctx.loadReg(rD);
                String m = op == 36 ? "fastWrite32" : op == 38 ? "fastWrite8" : "fastWrite16";
                e.invokeVirtual(MEM_CLASS, m, "(II)V");
                return true;
            }
            case 37, 39, 45 -> { // stwu, stbu, sthu
                ctx.loadReg(rA);
                if (simm != 0) { e.iconst(simm); e.op(OP_IADD); }
                e.istore(5);
                e.aload(3); e.iload(5);
                ctx.loadReg(rD);
                String m = op == 37 ? "fastWrite32" : op == 39 ? "fastWrite8" : "fastWrite16";
                e.invokeVirtual(MEM_CLASS, m, "(II)V");
                ctx.storeRegFromLocal(rA, 5);
                return true;
            }
            case 31 -> {
                return emitOp31(ctx, insn, rD, rA, rB);
            }
            default -> {
                return false;
            }
        }
    }

    private static boolean emitOp31(EmitCtx ctx, int insn, int rD, int rA, int rB) {
        JvmBytecodeEmitter e = ctx.e;
        int xo = (insn >>> 1) & 1023;
        boolean rc = (insn & 1) != 0;
        switch (xo) {
            case 0 -> { // cmp
                int crf = (insn >>> 23) & 7;
                if (crf == 0) {
                    ctx.loadReg(rA);
                    ctx.loadReg(rB);
                    ctx.setLazyCr0Cmp(true);
                } else {
                    e.aload(1); e.iconst(crf);
                    ctx.loadReg(rA); ctx.loadReg(rB);
                    e.invokeVirtual(CPU_CLASS, "cmpSigned", "(III)V");
                }
                return true;
            }
            case 32 -> { // cmpl
                int crf = (insn >>> 23) & 7;
                if (crf == 0) {
                    ctx.loadReg(rA);
                    ctx.loadReg(rB);
                    ctx.setLazyCr0Cmp(false);
                } else {
                    e.aload(1); e.iconst(crf);
                    ctx.loadReg(rA); ctx.loadReg(rB);
                    e.invokeVirtual(CPU_CLASS, "cmpUnsigned", "(III)V");
                }
                return true;
            }
            case 19 -> { // mfcr
                ctx.noteCrRead();
                ctx.flushLazyCr0();
                e.aload(1);
                e.invokeVirtual(CPU_CLASS, "cr", "()I");
                ctx.storeReg(rD);
                return true;
            }
            case 26 -> { // cntlzw
                ctx.loadReg(rD);
                e.invokeStatic("java/lang/Integer", "numberOfLeadingZeros", "(I)I");
                return storeAndCr0(ctx, rA, rc);
            }
            case 266 -> { // add (OE=0; OE=1 falls back to handle XER[SO/OV])
                ctx.loadReg(rA); ctx.loadReg(rB); e.op(OP_IADD);
                return storeAndCr0(ctx, rD, rc);
            }
            case 40 -> { // subf (OE=0)
                ctx.loadReg(rB); ctx.loadReg(rA); e.op(OP_ISUB);
                return storeAndCr0(ctx, rD, rc);
            }
            case 235 -> { // mullw (OE=0)
                ctx.loadReg(rA); ctx.loadReg(rB); e.op(OP_IMUL);
                return storeAndCr0(ctx, rD, rc);
            }
            case 104 -> { // neg (OE=0)
                ctx.loadReg(rA); e.op(OP_INEG);
                return storeAndCr0(ctx, rD, rc);
            }
            case 28 -> { // and
                ctx.loadReg(rD); ctx.loadReg(rB); e.op(OP_IAND);
                return storeAndCr0(ctx, rA, rc);
            }
            case 444 -> { // or / mr
                ctx.loadReg(rD);
                if (rD != rB) { ctx.loadReg(rB); e.op(OP_IOR); }
                return storeAndCr0(ctx, rA, rc);
            }
            case 316 -> { // xor
                ctx.loadReg(rD); ctx.loadReg(rB); e.op(OP_IXOR);
                return storeAndCr0(ctx, rA, rc);
            }
            case 124 -> { // nor
                ctx.loadReg(rD); ctx.loadReg(rB); e.op(OP_IOR); e.iconst(-1); e.op(OP_IXOR);
                return storeAndCr0(ctx, rA, rc);
            }
            case 60 -> { // andc
                ctx.loadReg(rD); ctx.loadReg(rB); e.iconst(-1); e.op(OP_IXOR); e.op(OP_IAND);
                return storeAndCr0(ctx, rA, rc);
            }
            case 284 -> { // eqv
                ctx.loadReg(rD); ctx.loadReg(rB); e.op(OP_IXOR); e.iconst(-1); e.op(OP_IXOR);
                return storeAndCr0(ctx, rA, rc);
            }
            case 412 -> { // orc
                ctx.loadReg(rD); ctx.loadReg(rB); e.iconst(-1); e.op(OP_IXOR); e.op(OP_IOR);
                return storeAndCr0(ctx, rA, rc);
            }
            case 476 -> { // nand
                ctx.loadReg(rD); ctx.loadReg(rB); e.op(OP_IAND); e.iconst(-1); e.op(OP_IXOR);
                return storeAndCr0(ctx, rA, rc);
            }
            case 24 -> { // slw
                Label zero = e.newLabel();
                Label done = e.newLabel();
                ctx.loadReg(rB); e.iconst(32); e.op(OP_IAND);
                e.branch(OP_IFNE, zero);
                ctx.loadReg(rD); ctx.loadReg(rB); e.op(OP_ISHL);
                e.istore(5);
                e.branch(OP_GOTO, done);
                e.bindLabel(zero);
                e.iconst(0); e.istore(5);
                e.bindLabel(done);
                ctx.storeRegFromLocal(rA, 5);
                if (rc) ctx.setLazyCr0ResFromLocal(5);
                return true;
            }
            case 536 -> { // srw
                Label zero = e.newLabel();
                Label done = e.newLabel();
                ctx.loadReg(rB); e.iconst(32); e.op(OP_IAND);
                e.branch(OP_IFNE, zero);
                ctx.loadReg(rD); ctx.loadReg(rB); e.op(OP_IUSHR);
                e.istore(5);
                e.branch(OP_GOTO, done);
                e.bindLabel(zero);
                e.iconst(0); e.istore(5);
                e.bindLabel(done);
                ctx.storeRegFromLocal(rA, 5);
                if (rc) ctx.setLazyCr0ResFromLocal(5);
                return true;
            }
            case 792 -> { // sraw
                if (rc) {
                    ctx.cr0EverWritten = true;
                    ctx.lazyCr0State = LAZY_NONE;
                }
                e.aload(1); ctx.loadReg(rD); ctx.loadReg(rB); e.iconst(rc ? 1 : 0);
                e.invokeVirtual(CPU_CLASS, "execSrawHelper", "(IIZ)I");
                ctx.storeReg(rA);
                return true;
            }
            case 824 -> { // srawi
                if (rc) {
                    ctx.cr0EverWritten = true;
                    ctx.lazyCr0State = LAZY_NONE;
                }
                e.aload(1); ctx.loadReg(rD); e.iconst(rB); e.iconst(rc ? 1 : 0);
                e.invokeVirtual(CPU_CLASS, "execSrawiHelper", "(IIZ)I");
                ctx.storeReg(rA);
                return true;
            }
            case 954 -> { // extsb
                ctx.loadReg(rD); e.op(OP_I2B);
                return storeAndCr0(ctx, rA, rc);
            }
            case 922 -> { // extsh
                ctx.loadReg(rD); e.op(OP_I2S);
                return storeAndCr0(ctx, rA, rc);
            }
            case 339 -> { // mfspr (LR=8, CTR=9)
                int raw = (insn >>> 11) & 0x3FF;
                int spr = ((raw & 0x1F) << 5) | ((raw >>> 5) & 0x1F);
                if (spr == 8 || spr == 9) {
                    e.aload(1);
                    e.invokeVirtual(CPU_CLASS, spr == 8 ? "lr" : "ctr", "()I");
                    ctx.storeReg(rD);
                    return true;
                }
                return false;
            }
            case 467 -> { // mtspr (LR=8, CTR=9)
                int raw = (insn >>> 11) & 0x3FF;
                int spr = ((raw & 0x1F) << 5) | ((raw >>> 5) & 0x1F);
                if (spr == 8 || spr == 9) {
                    e.aload(1);
                    ctx.loadReg(rD);
                    e.invokeVirtual(CPU_CLASS, spr == 8 ? "setLr" : "setCtr", "(I)V");
                    return true;
                }
                return false;
            }
            case 23, 87, 279, 343 -> { // lwzx, lbzx, lhzx, lhax
                e.aload(3);
                emitEaIdx(ctx, rA, rB);
                String m = xo == 23 ? "fastRead32" : xo == 87 ? "fastRead8" : "fastRead16";
                e.invokeVirtual(MEM_CLASS, m, "(I)I");
                if (xo == 343) e.op(OP_I2S);
                ctx.storeReg(rD);
                return true;
            }
            case 55, 119, 311, 375 -> { // lwzux, lbzux, lhzux, lhaux
                ctx.loadReg(rA); ctx.loadReg(rB); e.op(OP_IADD);
                e.istore(5);
                boolean cachedD = ctx.regToLocal[rD] >= 0;
                if (!cachedD) { e.aload(2); e.iconst(rD); }
                e.aload(3); e.iload(5);
                String m = xo == 55 ? "fastRead32" : xo == 119 ? "fastRead8" : "fastRead16";
                e.invokeVirtual(MEM_CLASS, m, "(I)I");
                if (xo == 375) e.op(OP_I2S);
                if (cachedD) ctx.storeReg(rD); else e.op(OP_IASTORE);
                ctx.storeRegFromLocal(rA, 5);
                return true;
            }
            case 151, 215, 407 -> { // stwx, stbx, sthx
                e.aload(3);
                emitEaIdx(ctx, rA, rB);
                ctx.loadReg(rD);
                String m = xo == 151 ? "fastWrite32" : xo == 215 ? "fastWrite8" : "fastWrite16";
                e.invokeVirtual(MEM_CLASS, m, "(II)V");
                return true;
            }
            case 183, 247, 439 -> { // stwux, stbux, sthux
                ctx.loadReg(rA); ctx.loadReg(rB); e.op(OP_IADD);
                e.istore(5);
                e.aload(3); e.iload(5);
                ctx.loadReg(rD);
                String m = xo == 183 ? "fastWrite32" : xo == 247 ? "fastWrite8" : "fastWrite16";
                e.invokeVirtual(MEM_CLASS, m, "(II)V");
                ctx.storeRegFromLocal(rA, 5);
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    private static boolean storeAndCr0(EmitCtx ctx, int dstReg, boolean rc) {
        JvmBytecodeEmitter e = ctx.e;
        if (rc) {
            e.istore(7);
            ctx.storeRegFromLocal(dstReg, 7);
            ctx.setLazyCr0ResFromLocal(7);
        } else {
            ctx.storeReg(dstReg);
        }
        return true;
    }

    private static void emitEaImm(EmitCtx ctx, int rA, int simm) {
        JvmBytecodeEmitter e = ctx.e;
        if (rA == 0) {
            e.iconst(simm);
        } else {
            ctx.loadReg(rA);
            if (simm != 0) { e.iconst(simm); e.op(OP_IADD); }
        }
    }

    private static void emitEaIdx(EmitCtx ctx, int rA, int rB) {
        if (rA == 0) {
            ctx.loadReg(rB);
        } else {
            ctx.loadReg(rA);
            ctx.loadReg(rB);
            ctx.e.op(OP_IADD);
        }
    }
}
