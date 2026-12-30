// SPDX-License-Identifier: MIT
package org.emu.n3ds;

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
 * dynamic recompiler (JIT) for the Nintendo 3DS ARM11 MPCore (ARMv6K) CPU.
 *
 * <p>Architecture (inspired by public ARMv6K / 3dbrew / Citra JIT principles, written from scratch):
 * <ul>
 *   <li><b>Collision-Free Two-Level 4 KiB Page Table:</b> lazily allocates {@code CachedBlock[1024]}
 *       pages across all 512 MiB of ARM11 userland (131,072 pages = 128 L1 × 1024 L2) with full
 *       PC tags, per-page invalidation aligned to {@link CodePageInvalidator}, and preserved hit
 *       counts across page re-decoding.</li>
 *   <li><b>Code-Budget LRU Eviction:</b> replaces any fixed 2048-class cap with a configurable
 *       generated-code memory budget ({@link JitCodeBudgetLru}, default 96 MiB), evicting the
 *       coldest compiled blocks and releasing hidden-class references so HotSpot unloads them.</li>
 *   <li><b>Asynchronous Low-Priority Compilation:</b> compiles hot blocks/superblocks off the
 *       emulation thread on a single daemon thread ({@link JitAsyncCompiler}) with bounded queue
 *       and lock-free ready-queue handoff back to the emulation thread.</li>
 *   <li><b>Superblocks, Register Locals, Lazy NZCV &amp; Fastmem:</b> inlines unconditional
 *       {@code B} and short pure leaf {@code BL..BX LR} calls into single superblocks, keeps up to
 *       10 hottest ARM registers in JVM locals (loaded before self-loop headers), defers NZCV
 *       flag materialization with direct compare-and-branch fusion, unrolls {@code LDM/STM},
 *       emits conditional instructions natively, and uses 1-level {@code N3dsMemory} fastmem.</li>
 * </ul>
 */
final class Arm11Jit implements AutoCloseable {
    static final int MAX_BLOCK_INSNS = 192;
    private static final int MAX_SUPERBLOCK_SEGMENTS = 6;
    private static final int MAX_SIDE_EXITS = 8;
    private static final int MAX_LEAF_INSNS = 16;
    private static final int MIN_JIT_BLOCK_INSNS = 2;
    private static final int MAX_LOCAL_REGS = 10;
    private static final int MAX_CHAIN_STEPS = 32;

    private static final int PAGE_SHIFT = CodePageInvalidator.DEFAULT_PAGE_SHIFT; // 12 (4 KiB)
    private static final int PAGE_SLOTS = 1 << (PAGE_SHIFT - 2);                  // 1024 insns/page
    private static final int PAGE_SLOT_MASK = PAGE_SLOTS - 1;
    private static final int L1_COUNT = 128;                                      // 128 * 1024 = 131,072 pages (512 MiB)
    private static final int L2_COUNT = 1024;
    private static final int L2_MASK = L2_COUNT - 1;

    private static final int COMPILE_NONE = 0;
    private static final int COMPILE_QUEUED = 1;
    private static final int COMPILE_READY = 2;
    private static final int COMPILE_FAILED = 3;

    private static final int LAZY_NONE = 0;
    private static final int LAZY_CMP = 1;
    private static final int LAZY_CMN = 2;
    private static final int LAZY_NZ = 3;

    private static final String CPU_CLASS = "org/emu/n3ds/Arm11Cpu";
    private static final String MEM_CLASS = "org/emu/n3ds/N3dsMemory";
    private static final String SUPER_CLASS = "org/emu/n3ds/Arm11Jit$Block";
    private static final String METHOD_DESC = "(L" + CPU_CLASS + ";[IL" + MEM_CLASS + ";I)I";
    private static final AtomicInteger CLASS_SEQ = new AtomicInteger();

    /** Abstract base class (O(1) invokevirtual vtable dispatch, avoiding megamorphic itable scans). */
    abstract static class Block {
        int ver0;
        int ver1;
        int[] extraVers;
        Block() {}
        abstract int run(Arm11Cpu cpu, int[] r, N3dsMemory mem, int budget);
    }

    private record CompiledResult(CachedBlock block, Block fn, int footprintBytes, long compileNanos) {}

    static final class CachedBlock {
        final int startPc;
        final int startSlot;
        final int length;
        final int[] insns;
        final int[] pcs; // null for contiguous blocks; non-null for superblocks
        final int startPage;
        final int endPage;
        int startVer;
        int endVer;
        final int[] extraPages;
        final int[] extraVers;
        final int globalVer;
        final boolean idleCandidate;
        final boolean hasMemoryWrites;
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
                    boolean idleCandidate, boolean hasMemoryWrites, boolean superblock,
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
            this.idleCandidate = idleCandidate;
            this.hasMemoryWrites = hasMemoryWrites;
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
         * Verifies actual instruction words on a page-version mismatch so false sharing on a
         * 4 KiB page refreshes version stamps in-place without recompiling hidden classes.
         */
        boolean revalidateIfUnchanged(N3dsMemory mem, CodePageInvalidator codePages) {
            if (invalidated || globalVer != codePages.globalVersion()) return false;
            for (int i = 0; i < length; i++) {
                if (mem.fastRead32(pcAt(i)) != insns[i]) {
                    return false;
                }
            }
            for (int i = 0; i < length; i++) {
                codePages.markCodeLine(pcAt(i), null);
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

    private final CachedBlock[][][] pageDir = new CachedBlock[L1_COUNT][][];
    private final int[][][] hitDir = new int[L1_COUNT][][];
    private final int[][] pageVerDir = new int[L1_COUNT][];
    private int[] allocatedPages = new int[256];
    private int allocatedPageCount;
    private int cachedGlobalVer = -1;

    private final int[] decodeBuf = new int[MAX_BLOCK_INSNS];
    private final int[] decodePcBuf = new int[MAX_BLOCK_INSNS];
    private final int[] decodePages = new int[16];
    private final int[] decodePageVers = new int[16];

    private final N3dsMemory mem;
    private final CodePageInvalidator codePages;
    private final int maxCodePages;
    private final JitStats stats = new JitStats();
    private final JitCodeBudgetLru<CachedBlock> lru = new JitCodeBudgetLru<>();
    private final JitAsyncCompiler asyncCompiler = new JitAsyncCompiler("ARM11");
    private final ConcurrentLinkedQueue<CompiledResult> readyQueue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger pendingReadyCount = new AtomicInteger();

    private boolean jitEnabled = JvmBytecodeEmitter.isJitSupported();
    private int compileThreshold = JitCodeBudgetLru.resolveConfiguredCompileThreshold();
    private long jitExecutions;
    private long cachedInterpExecutions;
    private CachedBlock lastChainedBlock;

    Arm11Jit(N3dsMemory mem) {
        this.mem = mem;
        this.codePages = mem.codePages();
        this.maxCodePages = Math.min(L1_COUNT * L2_COUNT, codePages.pageCount());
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
            int l1 = p >>> 10;
            int l2 = p & L2_MASK;
            CachedBlock[][] l2Arr = pageDir[l1];
            if (l2Arr != null && l2Arr[l2] != null) {
                CachedBlock[] pg = l2Arr[l2];
                for (int s = 0; s < PAGE_SLOTS; s++) {
                    CachedBlock b = pg[s];
                    if (b != null) {
                        b.invalidated = true;
                        b.compiled = null;
                        b.linkedNext = null;
                        b.linkedBranch = null;
                    }
                }
                l2Arr[l2] = null;
            }
            if (hitDir[l1] != null) hitDir[l1][l2] = null;
            if (pageVerDir[l1] != null) pageVerDir[l1][l2] = 0;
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
            int l1 = p >>> 10;
            int l2 = p & L2_MASK;
            CachedBlock[][] l2Arr = pageDir[l1];
            if (l2Arr != null && l2Arr[l2] != null) {
                CachedBlock[] pg = l2Arr[l2];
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
            if (pageVerDir[l1] != null) {
                pageVerDir[l1][l2] = codePages.pageVersionFast(p);
            }
        }
        cachedGlobalVer = newGlobalVer;
    }

    private void invalidateSinglePage(int page, int l1, int l2, int newPageVer) {
        CachedBlock[][] l2Arr = pageDir[l1];
        if (l2Arr != null && l2Arr[l2] != null) {
            CachedBlock[] pg = l2Arr[l2];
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
        // NOTE: hitDir[l1][l2] is intentionally preserved across page invalidation & re-decode!
        pageVerDir[l1][l2] = newPageVer;
    }

    private CachedBlock[] allocatePage(int page, int l1, int l2, int curPageVer) {
        if (pageDir[l1] == null) {
            pageDir[l1] = new CachedBlock[L2_COUNT][];
            hitDir[l1] = new int[L2_COUNT][];
            pageVerDir[l1] = new int[L2_COUNT];
        }
        CachedBlock[] pg = new CachedBlock[PAGE_SLOTS];
        pageDir[l1][l2] = pg;
        if (hitDir[l1][l2] == null) {
            hitDir[l1][l2] = new int[PAGE_SLOTS];
        }
        pageVerDir[l1][l2] = curPageVer;
        if (allocatedPageCount == allocatedPages.length) {
            allocatedPages = Arrays.copyOf(allocatedPages, allocatedPages.length * 2);
        }
        allocatedPages[allocatedPageCount++] = page;
        return pg;
    }

    private void recordHitCount(int page, int slot, int hits) {
        int[][] l2Hits = hitDir[page >>> 10];
        if (l2Hits != null) {
            int[] arr = l2Hits[page & L2_MASK];
            if (arr != null) arr[slot] = hits;
        }
    }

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
            if (block.invalidated || (!block.isValid(codePages) && !block.revalidateIfUnchanged(mem, codePages))) {
                continue;
            }
            int p = block.startPage;
            CachedBlock[][] l2Arr = pageDir[p >>> 10];
            CachedBlock[] pg = l2Arr != null ? l2Arr[p & L2_MASK] : null;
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

    CachedBlock lookupOrDecode(int startPc) {
        if (pendingReadyCount.get() > 0) {
            drainReadyCompiles();
        }
        int startPage = startPc >>> PAGE_SHIFT;
        if (startPage < 0 || startPage >= maxCodePages || (startPc & 3) != 0) return null;
        int gVer = codePages.globalVersion();
        if (gVer != cachedGlobalVer) {
            invalidateAllPages(gVer);
        }
        int l1 = startPage >>> 10;
        int l2 = startPage & L2_MASK;
        int slot = (startPc >>> 2) & PAGE_SLOT_MASK;
        int curPageVer = codePages.pageVersionFast(startPage);

        CachedBlock[][] l2Arr = pageDir[l1];
        CachedBlock[] pg = l2Arr != null ? l2Arr[l2] : null;
        if (pg != null) {
            if (pageVerDir[l1][l2] != curPageVer) {
                invalidateSinglePage(startPage, l1, l2, curPageVer);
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
            pg = allocatePage(startPage, l1, l2, curPageVer);
        }

        stats.recordMiss();
        int preservedHits = hitDir[l1][l2][slot];
        CachedBlock entry = decodeBlock(startPc, startPage, slot, preservedHits);
        if (entry != null) {
            pg[slot] = entry;
        }
        return entry;
    }

    /** Executes directly linked compiled Tier 2 ARM11 blocks in a tight chain without page lookups. */
    int executeCompiledChain(CachedBlock first, Arm11Cpu cpu, int[] r, int budget) {
        int totalRan = 0;
        int remaining = budget;
        CachedBlock cur = first;
        for (int step = 0; step < MAX_CHAIN_STEPS; step++) {
            int hits = ++cur.hits;
            recordHitCount(cur.startPage, cur.startSlot, hits);
            lru.touch(cur.lruNode);
            jitExecutions++;
            int ran = cur.compiled.run(cpu, r, mem, remaining);
            if (ran > cur.length) {
                stats.recordLinkedHits((ran / cur.length) - 1);
            }
            totalRan += ran;
            remaining -= ran;
            lastChainedBlock = cur;

            if (remaining <= 0 || !cpu.isRunningState() || cpu.isThumbState()) break;

            int nextPc = r[15];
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
                    || (next.hleKind != Arm11HleMemOps.KIND_NONE && org.emu.core.HleMemOpsConfig.isEnabled())) {
                break;
            }
            stats.recordLinkedHit();
            cur = next;
        }
        stats.recordJitInstructions(totalRan);
        return totalRan;
    }

    int executeBlock(CachedBlock block, Arm11Cpu cpu, int[] r, int budget) {
        if (pendingReadyCount.get() > 0) {
            drainReadyCompiles();
        }
        int hits = ++block.hits;
        recordHitCount(block.startPage, block.startSlot, hits);

        Block fn = block.compiled;
        if (fn != null && jitEnabled) {
            lru.touch(block.lruNode);
            jitExecutions++;
            int ran = fn.run(cpu, r, mem, budget);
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
                        int ran = fn.run(cpu, r, mem, budget);
                        stats.recordJitInstructions(ran);
                        if (ran > block.length) {
                            stats.recordLinkedHits((ran / block.length) - 1);
                        }
                        return ran;
                    }
                }
            } else if (block.compileState == COMPILE_QUEUED && jitExecutions == 0
                    && hits >= Math.max(compileThreshold * 4, 160)) {
                asyncCompiler.awaitIdle(50L);
                drainReadyCompiles();
                fn = block.compiled;
                if (fn != null) {
                    lru.touch(block.lruNode);
                    jitExecutions++;
                    int ran = fn.run(cpu, r, mem, budget);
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
            r[15] = curPc + 4;
            cpu.execDecodedArm(insn, curPc);
            if (checkSideExits && i + 1 < len && (insn >>> 28) < 0xE && ((insn >>> 25) & 7) == 5) {
                int expectedNext = pcs != null ? pcs[i + 1] : (startPc + ((i + 1) << 2));
                if (r[15] != expectedNext) {
                    cpu.accountBlockInstructions(i + 1);
                    stats.recordInterpInstructions(i + 1);
                    return i + 1;
                }
            }
            if (checkSmc && i + 1 < len && !block.isValid(codePages)) {
                cpu.accountBlockInstructions(i + 1);
                stats.recordInterpInstructions(i + 1);
                return i + 1;
            }
        }
        cpu.accountBlockInstructions(len);
        stats.recordInterpInstructions(len);
        return len;
    }

    private boolean isValidCodePc(int pc) {
        if ((pc & 3) != 0) return false;
        int page = pc >>> PAGE_SHIFT;
        return page >= 0 && page < maxCodePages;
    }

    private CachedBlock decodeBlock(int startPc, int startPage, int startSlot, int initialHits) {
        int[] buf = decodeBuf;
        int[] pcBuf = decodePcBuf;
        int len = 0;
        int segments = 1;
        int sideExits = 0;
        boolean hasWrites = false;
        boolean isSuperblock = false;
        boolean hasSideExits = false;
        int pc = startPc;

        while (len < MAX_BLOCK_INSNS && isValidCodePc(pc)) {
            int insn = mem.fastRead32(pc);
            buf[len] = insn;
            pcBuf[len] = pc;
            len++;
            if (mayWriteMemory(insn)) hasWrites = true;

            if (isBlockTerminator(insn)) {
                int cond = insn >>> 28;
                int op27_25 = (insn >>> 25) & 7;
                // Superblock #0: continue fall-through across forward conditional `B<cond>` (L=0) with side-exit
                if (cond < 0xE && op27_25 == 5 && (insn & (1 << 24)) == 0
                        && sideExits < MAX_SIDE_EXITS && len < MAX_BLOCK_INSNS - 4) {
                    int target = pc + 8 + ((insn << 8) >> 6);
                    if (target != startPc && Integer.compareUnsigned(target, pc) > 0) {
                        sideExits++;
                        hasSideExits = true;
                        isSuperblock = true;
                        pc += 4;
                        continue;
                    }
                }
                // Superblock #1: follow FORWARD unconditional AL B target
                // (never follow backward loop back-edges, preventing trace phase-shifting across loop headers)
                if (cond == 0xE && op27_25 == 5 && (insn & (1 << 24)) == 0
                        && segments < MAX_SUPERBLOCK_SEGMENTS && len < MAX_BLOCK_INSNS - 4) {
                    int target = pc + 8 + ((insn << 8) >> 6);
                    if (Integer.compareUnsigned(target, pc) > 0 && isValidCodePc(target)
                            && !containsPc(pcBuf, len, target)) {
                        isSuperblock = true;
                        segments++;
                        pc = target;
                        continue;
                    }
                }
                // Superblock #2: inline short pure leaf function `AL BL target ... AL BX LR`
                if (cond == 0xE && op27_25 == 5 && (insn & (1 << 24)) != 0
                        && segments + 1 < MAX_SUPERBLOCK_SEGMENTS
                        && len + MAX_LEAF_INSNS + 2 < MAX_BLOCK_INSNS) {
                    int target = pc + 8 + ((insn << 8) >> 6);
                    int returnPc = pc + 4;
                    int inlined = tryInlineLeaf(target, buf, pcBuf, len, startPc, returnPc);
                    if (inlined > 0) {
                        for (int k = len; k < len + inlined; k++) {
                            if (mayWriteMemory(buf[k])) hasWrites = true;
                        }
                        len += inlined;
                        isSuperblock = true;
                        segments += 2;
                        pc = returnPc;
                        continue;
                    }
                }
                break;
            }
            pc += 4;
        }
        if (len < 2) return null;

        int pageCount = 0;
        int globalVer = codePages.globalVersion();
        for (int i = 0; i < len; i++) {
            int insnPc = pcBuf[i];
            int p = insnPc >>> PAGE_SHIFT;
            int ver = codePages.markCodeLine(insnPc, null);
            boolean exists = false;
            for (int j = 0; j < pageCount; j++) {
                if (decodePages[j] == p) {
                    exists = true;
                    break;
                }
            }
            if (!exists) {
                if (pageCount >= decodePages.length) return null;
                decodePages[pageCount] = p;
                decodePageVers[pageCount] = ver;
                pageCount++;
            }
        }

        int p0 = decodePages[0];
        int v0 = decodePageVers[0];
        int p1 = pageCount > 1 ? decodePages[1] : p0;
        int v1 = pageCount > 1 ? decodePageVers[1] : v0;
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
        byte hleKind = !isSuperblock ? Arm11HleMemOps.detect(trimmedInsns, len, startPc) : Arm11HleMemOps.KIND_NONE;
        return new CachedBlock(startPc, startSlot, len, trimmedInsns, trimmedPcs,
                p0, p1, v0, v1, extraPages, extraVers, globalVer,
                idleCand, hasWrites, isSuperblock, hasSideExits, hleKind, initialHits);
    }

    private int tryInlineLeaf(int targetPc, int[] buf, int[] pcBuf, int baseLen, int blockStartPc, int returnPc) {
        if (targetPc == blockStartPc || targetPc == returnPc || !isValidCodePc(targetPc)) return 0;
        if (containsPc(pcBuf, baseLen, targetPc)) return 0;
        int leafLen = 0;
        int pc = targetPc;
        while (leafLen < MAX_LEAF_INSNS) {
            if (!isValidCodePc(pc)) return 0;
            int insn = mem.fastRead32(pc);
            if (insn == 0xE12F_FF1E) { // AL BX LR
                buf[baseLen + leafLen] = insn;
                pcBuf[baseLen + leafLen] = pc;
                return leafLen + 1;
            }
            if (isBlockTerminator(insn) || mayWriteLr(insn)) return 0;
            buf[baseLen + leafLen] = insn;
            pcBuf[baseLen + leafLen] = pc;
            leafLen++;
            pc += 4;
        }
        return 0;
    }

    private static boolean mayWriteLr(int insn) {
        int op27_25 = (insn >>> 25) & 7;
        int rn = (insn >>> 16) & 15;
        int rd = (insn >>> 12) & 15;
        if (op27_25 == 4) { // LDM/STM
            boolean load = (insn & (1 << 20)) != 0;
            boolean wb = (insn & (1 << 21)) != 0;
            return (load && (insn & (1 << 14)) != 0) || (wb && rn == 14);
        }
        if (op27_25 == 0 && (insn & 0x0F00_00F0) == 0x0000_0090) { // MUL/MULL
            return rn == 14 || rd == 14;
        }
        if (rd == 14) return true;
        if ((op27_25 == 2 || op27_25 == 3 || (op27_25 == 0 && (insn & 0x90) == 0x90)) && rn == 14) {
            boolean pre = (insn & (1 << 24)) != 0;
            boolean wb = (insn & (1 << 21)) != 0;
            if (!pre || wb) return true;
        }
        return false;
    }

    private static boolean containsPc(int[] pcBuf, int len, int targetPc) {
        for (int i = 0; i < len; i++) {
            if (pcBuf[i] == targetPc) return true;
        }
        return false;
    }

    private static boolean isPureIdleCandidate(int[] insns, int len, int startPc) {
        if (len < 2 || len > 8) return false;
        int last = insns[len - 1];
        if ((last >>> 28) == 0xF) return false;
        if (((last >>> 25) & 7) != 5 || (last & (1 << 24)) != 0) return false;
        int imm24 = (last << 8) >> 8;
        int target = startPc + ((len - 1) << 2) + 8 + (imm24 << 2);
        if (target != startPc) return false;
        for (int i = 0; i < len - 1; i++) {
            int ins = insns[i];
            if ((ins >>> 28) == 0xF) return false;
            int op = (ins >>> 25) & 7;
            int rd = (ins >>> 12) & 15;
            if (rd == 15) return false;
            if (op == 2 || (op == 3 && (ins & 0x10) == 0)) {
                // LDR / LDRB: must be load, pre-indexed, no writeback
                if ((ins & (1 << 20)) == 0) return false;
                if ((ins & (1 << 24)) == 0 || (ins & (1 << 21)) != 0) return false;
            } else if (op == 1) {
                if ((ins & 0x0FB0_F000) == 0x0320_F000) return false; // reject MSR imm
            } else if (op == 0) {
                if ((ins & 0x90) == 0x90) {
                    // Allow LDRH/LDRSB/LDRSH (no writeback) and LDREX; reject stores/SWP/STREX/MUL
                    if ((ins & 0x0190_00F0) == 0x0190_0090) {
                        continue; // LDREX/LDREXB/LDREXH
                    }
                    if ((ins & 0x60) == 0 || (ins & (1 << 20)) == 0) return false;
                    if ((ins & (1 << 24)) == 0 || (ins & (1 << 21)) != 0) return false;
                } else {
                    if ((ins & 0x0FFF_FFD0) == 0x012F_FF10) return false; // reject BX/BLX
                    if ((ins & 0x0FB0_FFF0) == 0x0120_F000) return false; // reject MSR reg
                }
            } else {
                return false;
            }
        }
        return true;
    }

    private static boolean isBlockTerminator(int insn) {
        int cond = insn >>> 28;
        if (cond == 0xF) return true;
        int op27_25 = (insn >>> 25) & 7;
        if (op27_25 == 5) return true;
        if ((insn & 0x0F00_0000) == 0x0F00_0000) return true; // SVC
        if (op27_25 == 4) {
            return (insn & (1 << 20)) != 0 && (insn & (1 << 15)) != 0; // LDM .. PC
        }
        if (op27_25 == 0) {
            if ((insn & 0x0FFF_FFD0) == 0x012F_FF10) return true; // BX / BLX reg
            if ((insn & 0x0FB0_FFF0) == 0x0120_F000) return true; // MSR reg
        }
        if (op27_25 == 1 && (insn & 0x0FB0_F000) == 0x0320_F000) return true; // MSR imm
        if (op27_25 <= 3) {
            int rd = (insn >>> 12) & 15;
            if (rd == 15) return true;
        }
        return false;
    }

    private static boolean mayWriteMemory(int insn) {
        int op27_25 = (insn >>> 25) & 7;
        if (op27_25 == 2 || (op27_25 == 3 && (insn & 0x10) == 0)) return (insn & (1 << 20)) == 0;
        if (op27_25 == 4) return (insn & (1 << 20)) == 0;
        if (op27_25 == 0 && (insn & 0x90) == 0x90) return true;
        if (op27_25 == 6) return (insn & (1 << 20)) == 0;
        return false;
    }

    // =========================================================================
    // Tier 2: JVM Bytecode Recompiler (Register Locals + Lazy NZCV + Fastmem)
    // =========================================================================
    // Locals:
    //   0: this (Block)
    //   1: cpu  (Arm11Cpu)
    //   2: r    (int[])
    //   3: mem  (N3dsMemory)
    //   4: budget (int)
    //   5: scratch (int)
    //   6: ran (int)
    //   7: lazyA (int)
    //   8: lazyB (int)
    //   9..9+K-1: cached hottest ARM regs r0..r14 (int)

    private static final class EmitCtx {
        final JvmBytecodeEmitter e;
        final int[] regToLocal = new int[16];
        final int[] localToReg = new int[MAX_LOCAL_REGS];
        final boolean[] localWritten = new boolean[MAX_LOCAL_REGS];
        int localCount;
        int lazyState = LAZY_NONE;
        boolean allFlagsWritten;
        boolean flagsReadBeforeAllWrite;

        EmitCtx(JvmBytecodeEmitter e) {
            this.e = e;
            Arrays.fill(regToLocal, -1);
        }

        void loadReg(int reg, int curPc) {
            if (reg == 15) {
                e.iconst(curPc + 8);
                return;
            }
            int slot = regToLocal[reg];
            if (slot >= 0) {
                e.iload(slot);
            } else {
                e.aload(2);
                e.iconst(reg);
                e.op(OP_IALOAD);
            }
        }

        /** Stores top-of-stack int into ARM register {@code reg} (0..14). */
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

        /** Stores local {@code srcLocal} into ARM register {@code reg} (0..14). */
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

        void noteFlagsRead() {
            if (!allFlagsWritten) {
                flagsReadBeforeAllWrite = true;
            }
        }

        void setLazyCmp() {
            // Stack has (..., op1, op2)
            allFlagsWritten = true;
            e.istore(8);
            e.istore(7);
            lazyState = LAZY_CMP;
        }

        void setLazyCmn() {
            // Stack has (..., op1, op2)
            allFlagsWritten = true;
            e.istore(8);
            e.istore(7);
            lazyState = LAZY_CMN;
        }

        void setLazyNzFromLocal(int srcLocal) {
            // Preserve C & V from prior deferred CMP/CMN before overwriting lazyA!
            if (lazyState == LAZY_CMP || lazyState == LAZY_CMN) {
                flushLazyFlags();
            }
            if (srcLocal != 7) {
                e.iload(srcLocal);
                e.istore(7);
            }
            lazyState = LAZY_NZ;
        }

        void flushLazyFlags() {
            emitMaterializeFlags(lazyState);
            lazyState = LAZY_NONE;
        }

        void emitMaterializeFlags(int state) {
            switch (state) {
                case LAZY_CMP -> {
                    e.aload(1); e.iload(7); e.iload(8);
                    e.invokeVirtual(CPU_CLASS, "cmpHelper", "(II)V");
                }
                case LAZY_CMN -> {
                    e.aload(1); e.iload(7); e.iload(8);
                    e.invokeVirtual(CPU_CLASS, "cmnHelper", "(II)V");
                }
                case LAZY_NZ -> {
                    e.aload(1); e.iload(7);
                    e.invokeVirtual(CPU_CLASS, "setNZ", "(I)V");
                }
                default -> { }
            }
        }

        boolean canFuseCond(int cond) {
            return switch (lazyState) {
                case LAZY_CMP -> cond != 6 && cond != 7 && cond < 14;
                case LAZY_CMN, LAZY_NZ -> cond == 0 || cond == 1 || cond == 4 || cond == 5;
                default -> false;
            };
        }

        /** Emits a direct JVM branch to {@code skipLabel} if ARM condition {@code cond} is FALSE. */
        void emitBranchIfCondFalse(int cond, int state, Label skipLabel) {
            if (state == LAZY_CMP) {
                e.iload(7);
                e.iload(8);
                switch (cond) {
                    case 0 -> e.branch(OP_IF_ICMPNE, skipLabel); // EQ
                    case 1 -> e.branch(OP_IF_ICMPEQ, skipLabel); // NE
                    case 2 -> { e.invokeStatic("java/lang/Integer", "compareUnsigned", "(II)I"); e.branch(OP_IFLT, skipLabel); } // CS/HS
                    case 3 -> { e.invokeStatic("java/lang/Integer", "compareUnsigned", "(II)I"); e.branch(OP_IFGE, skipLabel); } // CC/LO
                    case 4 -> { e.op(OP_ISUB); e.branch(OP_IFGE, skipLabel); } // MI
                    case 5 -> { e.op(OP_ISUB); e.branch(OP_IFLT, skipLabel); } // PL
                    case 8 -> { e.invokeStatic("java/lang/Integer", "compareUnsigned", "(II)I"); e.branch(OP_IFLE, skipLabel); } // HI
                    case 9 -> { e.invokeStatic("java/lang/Integer", "compareUnsigned", "(II)I"); e.branch(OP_IFGT, skipLabel); } // LS
                    case 10 -> e.branch(OP_IF_ICMPLT, skipLabel); // GE
                    case 11 -> e.branch(OP_IF_ICMPGE, skipLabel); // LT
                    case 12 -> e.branch(OP_IF_ICMPLE, skipLabel); // GT
                    case 13 -> e.branch(OP_IF_ICMPGT, skipLabel); // LE
                    default -> throw new IllegalStateException("Unfusable CMP cond " + cond);
                }
            } else if (state == LAZY_CMN) {
                e.iload(7);
                e.iload(8);
                e.op(OP_IADD);
                switch (cond) {
                    case 0 -> e.branch(OP_IFNE, skipLabel);
                    case 1 -> e.branch(OP_IFEQ, skipLabel);
                    case 4 -> e.branch(OP_IFGE, skipLabel);
                    case 5 -> e.branch(OP_IFLT, skipLabel);
                    default -> throw new IllegalStateException("Unfusable CMN cond " + cond);
                }
            } else { // LAZY_NZ
                e.iload(7);
                switch (cond) {
                    case 0 -> e.branch(OP_IFNE, skipLabel);
                    case 1 -> e.branch(OP_IFEQ, skipLabel);
                    case 4 -> e.branch(OP_IFGE, skipLabel);
                    case 5 -> e.branch(OP_IFLT, skipLabel);
                    default -> throw new IllegalStateException("Unfusable NZ cond " + cond);
                }
            }
        }
    }

    private static CompiledResult compileToResult(CachedBlock block, long startNanos) {
        try {
            String className = "org/emu/n3ds/Arm11Blk" + CLASS_SEQ.incrementAndGet();
            JvmBytecodeEmitter e = new JvmBytecodeEmitter(className, SUPER_CLASS, null, "run", METHOD_DESC);
            EmitCtx ctx = new EmitCtx(e);

            int len = block.length;
            int startPc = block.startPc;
            int lastInsn = block.insns[len - 1];
            int lastCond = lastInsn >>> 28;

            // Detect tight conditional self-loop: cond B startPc (L=0, cond < 0xE)
            boolean isSelfLoop = false;
            int selfLoopCond = 0, selfLoopFallthrough = 0;
            if (lastCond < 0xE && ((lastInsn >>> 25) & 7) == 5 && (lastInsn & (1 << 24)) == 0) {
                int lastPc = block.pcAt(len - 1);
                int off = (lastInsn << 8) >> 6;
                int target = lastPc + 8 + off;
                if (target == startPc) {
                    isSelfLoop = true;
                    selfLoopCond = lastCond;
                    selfLoopFallthrough = lastPc + 4;
                }
            }

            allocateHotArmLocals(block, ctx, isSelfLoop);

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

                // Mid-superblock unconditional B / inlined leaf BL / inlined BX LR
                if (!isLast && (insn >>> 28) == 0xE && ((insn >>> 25) & 7) == 5) {
                    if ((insn & (1 << 24)) != 0) {
                        e.iconst(curPc + 4);
                        ctx.storeReg(14);
                    }
                    continue;
                }
                if (!isLast && insn == 0xE12F_FF1E) {
                    continue;
                }

                // Mid-superblock forward conditional `B<cond>` (L=0): emit exact side-exit when taken
                if (!isLast && (insn >>> 28) < 0xE && ((insn >>> 25) & 7) == 5 && (insn & (1 << 24)) == 0) {
                    int cond = insn >>> 28;
                    int off = (insn << 8) >> 6;
                    int target = curPc + 8 + off;
                    if (isSelfLoop && !ctx.allFlagsWritten) {
                        ctx.noteFlagsRead();
                    }
                    Label cont = e.newLabel();
                    int savedLazy = ctx.lazyState;
                    boolean fused = ctx.canFuseCond(cond);
                    if (fused) {
                        ctx.emitBranchIfCondFalse(cond, savedLazy, cont);
                    } else {
                        ctx.noteFlagsRead();
                        ctx.flushLazyFlags();
                        savedLazy = LAZY_NONE;
                        e.aload(1); e.iconst(cond);
                        e.invokeVirtual(CPU_CLASS, "condPassed", "(I)Z");
                        e.branch(OP_IFEQ, cont);
                    }
                    if (target != block.pcAt(i + 1)) {
                        if (savedLazy != LAZY_NONE) ctx.emitMaterializeFlags(savedLazy);
                        ctx.emitFlushWrittenLocals();
                        if (isSelfLoop) {
                            e.iload(6); e.iconst(i + 1); e.op(OP_IADD); e.istore(6);
                            e.aload(2); e.iconst(15); e.iconst(target); e.op(OP_IASTORE);
                            e.aload(1); e.iload(6); e.invokeVirtual(CPU_CLASS, "accountBlockInstructions", "(I)V");
                            e.iload(6); e.op(OP_IRETURN);
                        } else {
                            e.aload(2); e.iconst(15); e.iconst(target); e.op(OP_IASTORE);
                            e.aload(1); e.iconst(i + 1); e.invokeVirtual(CPU_CLASS, "accountBlockInstructions", "(I)V");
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

                    int savedLazy = ctx.lazyState;
                    boolean fused = ctx.canFuseCond(selfLoopCond);
                    if (fused) {
                        ctx.emitBranchIfCondFalse(selfLoopCond, savedLazy, exitFallthrough);
                    } else {
                        ctx.noteFlagsRead();
                        ctx.flushLazyFlags();
                        savedLazy = LAZY_NONE;
                        e.aload(1); e.iconst(selfLoopCond);
                        e.invokeVirtual(CPU_CLASS, "condPassed", "(I)Z");
                        e.branch(OP_IFEQ, exitFallthrough);
                    }

                    e.iload(6); e.iconst(len); e.op(OP_IADD);
                    e.iload(4);
                    e.branch(OP_IF_ICMPGT, exitBudget);

                    // If loop body can read flags before overwriting all 4 flags, materialize before looping
                    if (savedLazy != LAZY_NONE && (ctx.flagsReadBeforeAllWrite || savedLazy == LAZY_NZ)) {
                        ctx.emitMaterializeFlags(savedLazy);
                    }
                    e.branch(OP_GOTO, loopHead);

                    e.bindLabel(exitBudget);
                    if (savedLazy != LAZY_NONE) ctx.emitMaterializeFlags(savedLazy);
                    ctx.emitFlushWrittenLocals();
                    e.aload(2); e.iconst(15); e.iconst(startPc); e.op(OP_IASTORE);
                    e.aload(1); e.iload(6); e.invokeVirtual(CPU_CLASS, "accountBlockInstructions", "(I)V");
                    e.iload(6); e.op(OP_IRETURN);

                    e.bindLabel(exitFallthrough);
                    if (savedLazy != LAZY_NONE) ctx.emitMaterializeFlags(savedLazy);
                    ctx.emitFlushWrittenLocals();
                    e.aload(2); e.iconst(15); e.iconst(selfLoopFallthrough); e.op(OP_IASTORE);
                    e.aload(1); e.iload(6); e.invokeVirtual(CPU_CLASS, "accountBlockInstructions", "(I)V");
                    e.iload(6); e.op(OP_IRETURN);
                    return finishCompile(block, e, startNanos);
                }

                // Unconditional B / BL terminator
                if (isLast && (insn >>> 28) == 0xE && ((insn >>> 25) & 7) == 5) {
                    int off = (insn << 8) >> 6;
                    int target = curPc + 8 + off;
                    if ((insn & (1 << 24)) != 0) {
                        e.iconst(curPc + 4);
                        ctx.storeReg(14);
                    }
                    ctx.flushLazyFlags();
                    ctx.emitFlushWrittenLocals();
                    e.aload(2); e.iconst(15); e.iconst(target); e.op(OP_IASTORE);
                    e.aload(1); e.iconst(len); e.invokeVirtual(CPU_CLASS, "accountBlockInstructions", "(I)V");
                    e.iconst(len); e.op(OP_IRETURN);
                    return finishCompile(block, e, startNanos);
                }

                // Conditional B / BL terminator (non-self-loop)
                if (isLast && (insn >>> 28) < 0xE && ((insn >>> 25) & 7) == 5) {
                    int cond = insn >>> 28;
                    int off = (insn << 8) >> 6;
                    int target = curPc + 8 + off;
                    int fallthrough = curPc + 4;
                    boolean link = (insn & (1 << 24)) != 0;
                    Label notTaken = e.newLabel();
                    int savedLazy = ctx.lazyState;
                    boolean fused = ctx.canFuseCond(cond);
                    if (fused) {
                        ctx.emitBranchIfCondFalse(cond, savedLazy, notTaken);
                    } else {
                        ctx.noteFlagsRead();
                        ctx.flushLazyFlags();
                        savedLazy = LAZY_NONE;
                        e.aload(1); e.iconst(cond);
                        e.invokeVirtual(CPU_CLASS, "condPassed", "(I)Z");
                        e.branch(OP_IFEQ, notTaken);
                    }

                    if (savedLazy != LAZY_NONE) ctx.emitMaterializeFlags(savedLazy);
                    if (link) {
                        e.iconst(fallthrough);
                        ctx.storeReg(14);
                    }
                    ctx.emitFlushWrittenLocals();
                    e.aload(2); e.iconst(15); e.iconst(target); e.op(OP_IASTORE);
                    e.aload(1); e.iconst(len); e.invokeVirtual(CPU_CLASS, "accountBlockInstructions", "(I)V");
                    e.iconst(len); e.op(OP_IRETURN);

                    e.bindLabel(notTaken);
                    if (savedLazy != LAZY_NONE) ctx.emitMaterializeFlags(savedLazy);
                    ctx.emitFlushWrittenLocals();
                    e.aload(2); e.iconst(15); e.iconst(fallthrough); e.op(OP_IASTORE);
                    e.aload(1); e.iconst(len); e.invokeVirtual(CPU_CLASS, "accountBlockInstructions", "(I)V");
                    e.iconst(len); e.op(OP_IRETURN);
                    return finishCompile(block, e, startNanos);
                }

                // Unconditional BX Rm terminator (e.g. BX LR function return)
                if (isLast && (insn & 0xFFFF_FFF0) == 0xE12F_FF10) {
                    int rm = insn & 15;
                    ctx.loadReg(rm, curPc);
                    e.istore(5);
                    ctx.flushLazyFlags();
                    ctx.emitFlushWrittenLocals();
                    e.aload(1); e.iload(5);
                    e.invokeVirtual(CPU_CLASS, "bxHelper", "(I)V");
                    e.aload(1); e.iconst(len); e.invokeVirtual(CPU_CLASS, "accountBlockInstructions", "(I)V");
                    e.iconst(len); e.op(OP_IRETURN);
                    return finishCompile(block, e, startNanos);
                }

                // Unconditional LDM .. {..., pc} epilogue terminator (POP {..., pc})
                if (isLast && (insn >>> 28) == 0xE && ((insn >>> 25) & 7) == 4
                        && (insn & (1 << 20)) != 0 && (insn & (1 << 15)) != 0
                        && (insn & (1 << 22)) == 0 && ((insn >>> 16) & 15) != 15
                        && Integer.bitCount(insn & 0xFFFF) <= 10) {
                    emitLdmWithPcTerminator(ctx, insn, len);
                    return finishCompile(block, e, startNanos);
                }

                if (!emitArmInsn(ctx, insn, curPc)) {
                    ctx.noteFlagsRead();
                    ctx.flushLazyFlags();
                    ctx.emitFlushWrittenLocals();
                    e.aload(2); e.iconst(15); e.iconst(curPc + 4); e.op(OP_IASTORE);
                    e.aload(1); e.iconst(insn); e.iconst(curPc);
                    e.invokeVirtual(CPU_CLASS, "execDecodedArm", "(II)I");
                    e.op(OP_POP);
                    if (isLast) {
                        e.aload(1); e.iconst(len); e.invokeVirtual(CPU_CLASS, "accountBlockInstructions", "(I)V");
                        e.iconst(len); e.op(OP_IRETURN);
                        return finishCompile(block, e, startNanos);
                    }
                    ctx.emitLoadAllLocals();
                }

                if (!isLast && mayWriteMemory(insn)) {
                    if (isSelfLoop && !ctx.allFlagsWritten) {
                        ctx.noteFlagsRead();
                    }
                    Label cont = e.newLabel();
                    Label smcExit = e.newLabel();
                    emitSmcValidityCheck(e, block, smcExit);
                    e.branch(OP_GOTO, cont);

                    e.bindLabel(smcExit);
                    if (ctx.lazyState != LAZY_NONE) ctx.emitMaterializeFlags(ctx.lazyState);
                    ctx.emitFlushWrittenLocals();
                    int nextPc = curPc + 4;
                    if (isSelfLoop) {
                        e.iload(6); e.iconst(i + 1); e.op(OP_IADD); e.istore(6);
                        e.aload(2); e.iconst(15); e.iconst(nextPc); e.op(OP_IASTORE);
                        e.aload(1); e.iload(6); e.invokeVirtual(CPU_CLASS, "accountBlockInstructions", "(I)V");
                        e.iload(6); e.op(OP_IRETURN);
                    } else {
                        e.aload(2); e.iconst(15); e.iconst(nextPc); e.op(OP_IASTORE);
                        e.aload(1); e.iconst(i + 1); e.invokeVirtual(CPU_CLASS, "accountBlockInstructions", "(I)V");
                        e.iconst(i + 1); e.op(OP_IRETURN);
                    }
                    e.bindLabel(cont);
                }
            }

            ctx.flushLazyFlags();
            ctx.emitFlushWrittenLocals();
            e.aload(2); e.iconst(15); e.iconst(block.pcAt(len - 1) + 4); e.op(OP_IASTORE);
            e.aload(1); e.iconst(len); e.invokeVirtual(CPU_CLASS, "accountBlockInstructions", "(I)V");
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

    private static void allocateHotArmLocals(CachedBlock block, EmitCtx ctx, boolean isSelfLoop) {
        int[] freq = new int[15];
        int writtenMask = 0;
        int len = block.length;
        for (int i = 0; i < len; i++) {
            int insn = block.insns[i];
            int cond = insn >>> 28;
            if (cond == 0xF) continue;
            int op27_25 = (insn >>> 25) & 7;
            int rn = (insn >>> 16) & 15;
            int rd = (insn >>> 12) & 15;
            if (op27_25 == 5) {
                if ((insn & (1 << 24)) != 0) {
                    freq[14]++;
                    writtenMask |= (1 << 14);
                }
                continue;
            }
            if (op27_25 == 4) {
                int mask = insn & 0x7FFF;
                boolean load = (insn & (1 << 20)) != 0;
                boolean wb = (insn & (1 << 21)) != 0;
                if (rn < 15) {
                    freq[rn] += 2;
                    if (wb && (!load || (mask & (1 << rn)) == 0)) writtenMask |= (1 << rn);
                }
                for (int r = 0; r < 15; r++) {
                    if ((mask & (1 << r)) != 0) {
                        freq[r]++;
                        if (load) writtenMask |= (1 << r);
                    }
                }
                continue;
            }
            if (op27_25 == 1) {
                if ((insn & 0x0FF0_0000) == 0x0300_0000 || (insn & 0x0FF0_0000) == 0x0340_0000) {
                    if (rd < 15) { freq[rd]++; writtenMask |= (1 << rd); }
                } else if ((insn & 0x0FB0_F000) != 0x0320_F000) {
                    int aluOp = (insn >>> 21) & 15;
                    if (rn < 15 && aluOp != 13 && aluOp != 15) freq[rn]++;
                    if (rd < 15 && (aluOp < 8 || aluOp >= 12)) { freq[rd]++; writtenMask |= (1 << rd); }
                }
                continue;
            }
            if (op27_25 == 0) {
                if ((insn & 0x0FFF_FFD0) == 0x012F_FF10) {
                    int rm = insn & 15;
                    if (rm < 15) freq[rm]++;
                } else if ((insn & 0x0FFF_0FF0) == 0x016F_0F10) {
                    int rm = insn & 15;
                    if (rm < 15) freq[rm]++;
                    if (rd < 15) { freq[rd]++; writtenMask |= (1 << rd); }
                } else if ((insn & 0x0FC0_00F0) == 0x0000_0090) {
                    int mulRd = rn, mulRn = rd, mulRs = (insn >>> 8) & 15, mulRm = insn & 15;
                    if (mulRd < 15) { freq[mulRd]++; writtenMask |= (1 << mulRd); }
                    if (mulRm < 15) freq[mulRm]++;
                    if (mulRs < 15) freq[mulRs]++;
                    if ((insn & (1 << 21)) != 0 && mulRn < 15) freq[mulRn]++;
                } else if ((insn & 0x90) == 0x90 && (insn & 0x60) != 0) {
                    boolean load = (insn & (1 << 20)) != 0;
                    boolean pre = (insn & (1 << 24)) != 0;
                    boolean wb = (insn & (1 << 21)) != 0;
                    if (rn < 15) {
                        freq[rn]++;
                        if (!pre || wb) writtenMask |= (1 << rn);
                    }
                    if (rd < 15) {
                        freq[rd]++;
                        if (load) writtenMask |= (1 << rd);
                    }
                    if ((insn & (1 << 22)) == 0) {
                        int rm = insn & 15;
                        if (rm < 15) freq[rm]++;
                    }
                } else if ((insn & 0x10) == 0) {
                    int aluOp = (insn >>> 21) & 15;
                    int rm = insn & 15;
                    if (rn < 15 && aluOp != 13 && aluOp != 15) freq[rn]++;
                    if (rm < 15) freq[rm]++;
                    if (rd < 15 && (aluOp < 8 || aluOp >= 12)) { freq[rd]++; writtenMask |= (1 << rd); }
                }
                continue;
            }
            if (op27_25 == 2 || (op27_25 == 3 && (insn & 0x10) == 0)) {
                boolean load = (insn & (1 << 20)) != 0;
                boolean pre = (insn & (1 << 24)) != 0;
                boolean wb = (insn & (1 << 21)) != 0;
                if (rn < 15) {
                    freq[rn]++;
                    if (!pre || wb) writtenMask |= (1 << rn);
                }
                if (rd < 15) {
                    freq[rd]++;
                    if (load) writtenMask |= (1 << rd);
                }
                if (op27_25 == 3) {
                    int rm = insn & 15;
                    if (rm < 15) freq[rm]++;
                }
                continue;
            }
            if (op27_25 == 3 && (insn & 0x10) != 0) {
                int rm = insn & 15;
                if (rm < 15) freq[rm]++;
                if (rn < 15) freq[rn]++;
                if (rd < 15) { freq[rd]++; writtenMask |= (1 << rd); }
                continue;
            }
            if ((insn & 0x0FFF_0FFF) == 0x0E1D_0F70 && rd < 15) { // MRC p15 TLS
                freq[rd]++;
                writtenMask |= (1 << rd);
            }
        }

        int minFreq = isSelfLoop ? 1 : 2;
        for (int k = 0; k < MAX_LOCAL_REGS; k++) {
            int bestReg = -1;
            int bestCount = minFreq - 1;
            for (int r = 0; r < 15; r++) {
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

    private static boolean emitArmInsn(EmitCtx ctx, int insn, int curPc) {
        int cond = insn >>> 28;
        if (cond == 0xF) return false;
        if (cond < 0xE) {
            // Emit non-flag-setting conditional instructions natively with a direct skip branch
            if (!canEmitUnconditionalNoFlags(insn)) {
                return false;
            }
            JvmBytecodeEmitter e = ctx.e;
            Label skip = e.newLabel();
            if (ctx.canFuseCond(cond)) {
                ctx.emitBranchIfCondFalse(cond, ctx.lazyState, skip);
            } else {
                ctx.noteFlagsRead();
                ctx.flushLazyFlags();
                e.aload(1); e.iconst(cond);
                e.invokeVirtual(CPU_CLASS, "condPassed", "(I)Z");
                e.branch(OP_IFEQ, skip);
            }
            boolean ok = emitArmBody(ctx, insn, curPc, false);
            e.bindLabel(skip);
            return ok;
        }
        return emitArmBody(ctx, insn, curPc, true);
    }

    private static boolean canEmitUnconditionalNoFlags(int insn) {
        int op27_25 = (insn >>> 25) & 7;
        int rn = (insn >>> 16) & 15;
        int rd = (insn >>> 12) & 15;
        if (op27_25 == 1) {
            if ((insn & 0x0FF0_0000) == 0x0300_0000 || (insn & 0x0FF0_0000) == 0x0340_0000) return rd != 15;
            if ((insn & 0x0FB0_F000) == 0x0320_F000) return false;
            boolean s = (insn & (1 << 20)) != 0;
            int aluOp = (insn >>> 21) & 15;
            return !s && rd != 15 && isSimpleAluOp(aluOp);
        }
        if (op27_25 == 0) {
            if ((insn & 0x0FFF_0FF0) == 0x016F_0F10) return rd != 15; // CLZ
            if ((insn & 0x0FC0_00F0) == 0x0000_0090) { // MUL/MLA S=0
                return (insn & (1 << 20)) == 0 && rn != 15;
            }
            if ((insn & 0x90) == 0x90 && (insn & 0x60) != 0) {
                return canEmitExtraLoadStore(insn);
            }
            if ((insn & 0x10) == 0) {
                boolean s = (insn & (1 << 20)) != 0;
                int aluOp = (insn >>> 21) & 15;
                int shiftType = (insn >>> 5) & 3;
                int shiftAmt = (insn >>> 7) & 31;
                if (shiftType == 3 && shiftAmt == 0) return false; // RRX reads C
                return !s && rd != 15 && isSimpleAluOp(aluOp);
            }
            return false;
        }
        if (op27_25 == 2 && rd != 15) {
            boolean pre = (insn & (1 << 24)) != 0;
            boolean wb = (insn & (1 << 21)) != 0;
            boolean load = (insn & (1 << 20)) != 0;
            if (!pre && wb) return false;
            return !((wb || !pre) && (rn == 15 || (load && rn == rd)));
        }
        if (op27_25 == 3 && (insn & 0x10) == 0 && (insn & 0x0120_0000) == 0x0100_0000 && rd != 15) {
            int shiftType = (insn >>> 5) & 3;
            int shiftAmt = (insn >>> 7) & 31;
            return !(shiftType == 3 && shiftAmt == 0);
        }
        return false;
    }

    private static boolean isSimpleAluOp(int op) {
        return op == 0 || op == 1 || op == 2 || op == 3 || op == 4
                || op == 12 || op == 13 || op == 14 || op == 15;
    }

    private static boolean canEmitExtraLoadStore(int insn) {
        int rd = (insn >>> 12) & 15;
        int rn = (insn >>> 16) & 15;
        if (rd == 15) return false;
        boolean pre = (insn & (1 << 24)) != 0;
        boolean wb = (insn & (1 << 21)) != 0;
        boolean load = (insn & (1 << 20)) != 0;
        int sh = (insn >>> 5) & 3;
        if (!pre && wb) return false;
        if ((wb || !pre) && (rn == 15 || (load && rn == rd))) return false;
        boolean immFlag = (insn & (1 << 22)) != 0;
        if (!pre && !immFlag && load && (insn & 15) == rd) return false;
        if (load) return sh == 1 || sh == 2 || sh == 3; // LDRH, LDRSB, LDRSH
        return sh == 1; // STRH
    }

    private static boolean emitArmBody(EmitCtx ctx, int insn, int curPc, boolean allowFlags) {
        JvmBytecodeEmitter e = ctx.e;
        int op27_25 = (insn >>> 25) & 7;
        int rn = (insn >>> 16) & 15;
        int rd = (insn >>> 12) & 15;

        // MRC p15, 0, Rt, c13, c0, 3 (read TPIDRURO TLS pointer)
        if ((insn & 0x0FFF_0FFF) == 0x0E1D_0F70 && rd != 15) {
            e.aload(1);
            e.invokeVirtual(CPU_CLASS, "tlsAddress", "()I");
            ctx.storeReg(rd);
            return true;
        }

        // Unrolled non-PC-loading LDM / STM (S=0, rn != 15, 1..10 regs)
        if (allowFlags && op27_25 == 4 && (insn & (1 << 22)) == 0 && rn != 15) {
            int mask = insn & 0xFFFF;
            boolean load = (insn & (1 << 20)) != 0;
            int count = Integer.bitCount(mask);
            if (count >= 1 && count <= 10 && (!load || (mask & (1 << 15)) == 0)) {
                emitLdmStm(ctx, insn, curPc);
                return true;
            }
            return false;
        }

        // Data processing immediate + MOVW / MOVT
        if (op27_25 == 1) {
            if ((insn & 0x0FF0_0000) == 0x0300_0000 && rd != 15) { // MOVW
                int imm16 = ((insn >>> 4) & 0xF000) | (insn & 0xFFF);
                e.iconst(imm16);
                ctx.storeReg(rd);
                return true;
            }
            if ((insn & 0x0FF0_0000) == 0x0340_0000 && rd != 15) { // MOVT
                int imm16 = ((insn >>> 4) & 0xF000) | (insn & 0xFFF);
                ctx.loadReg(rd, curPc);
                e.iconst(0xFFFF); e.op(OP_IAND);
                e.iconst(imm16 << 16); e.op(OP_IOR);
                ctx.storeReg(rd);
                return true;
            }
            if ((insn & 0x0FB0_F000) == 0x0320_F000) return false; // MSR imm
            int aluOp = (insn >>> 21) & 15;
            boolean s = (insn & (1 << 20)) != 0;
            int rot = ((insn >>> 8) & 15) * 2;
            int imm = Integer.rotateRight(insn & 0xFF, rot);
            if (!s && rd != 15) {
                return emitSimpleAluImm(ctx, aluOp, rn, rd, imm, curPc);
            }
            if (!allowFlags) return false;
            return emitFlagAluImm(ctx, aluOp, rn, rd, imm, rot, curPc);
        }

        // Media instructions (UXTB/UXTH/SXTB/SXTH/REV, rot==0, rd!=15)
        if (op27_25 == 3 && (insn & 0x10) != 0 && rd != 15) {
            int rm = insn & 15;
            int op1 = (insn >>> 20) & 31;
            int op2 = (insn >>> 5) & 7;
            int rot = ((insn >>> 10) & 3) * 8;
            if (op1 == 0x0B && op2 == 1) { // REV
                ctx.loadReg(rm, curPc);
                e.invokeStatic("java/lang/Integer", "reverseBytes", "(I)I");
                ctx.storeReg(rd);
                return true;
            }
            if (rot == 0 && op2 == 3 && (op1 == 0x0A || op1 == 0x0B || op1 == 0x0E || op1 == 0x0F)) {
                ctx.loadReg(rm, curPc);
                switch (op1) {
                    case 0x0A -> e.op(OP_I2B);
                    case 0x0B -> e.op(OP_I2S);
                    case 0x0E -> { e.iconst(0xFF); e.op(OP_IAND); }
                    case 0x0F -> { e.iconst(0xFFFF); e.op(OP_IAND); }
                    default -> { }
                }
                if (rn != 15) {
                    ctx.loadReg(rn, curPc);
                    e.op(OP_IADD);
                }
                ctx.storeReg(rd);
                return true;
            }
            return false;
        }

        // CLZ
        if (op27_25 == 0 && (insn & 0x0FFF_0FF0) == 0x016F_0F10 && rd != 15) {
            ctx.loadReg(insn & 15, curPc);
            e.invokeStatic("java/lang/Integer", "numberOfLeadingZeros", "(I)I");
            ctx.storeReg(rd);
            return true;
        }

        // MUL / MLA (rd != 15, optional S=1)
        if (op27_25 == 0 && (insn & 0x0FC0_00F0) == 0x0000_0090) {
            boolean acc = (insn & (1 << 21)) != 0;
            boolean s = (insn & (1 << 20)) != 0;
            int mulRd = (insn >>> 16) & 15;
            int mulRn = (insn >>> 12) & 15;
            int mulRs = (insn >>> 8) & 15;
            int mulRm = insn & 15;
            if (mulRd != 15 && (!s || allowFlags)) {
                ctx.loadReg(mulRm, curPc);
                ctx.loadReg(mulRs, curPc);
                e.op(OP_IMUL);
                if (acc) {
                    ctx.loadReg(mulRn, curPc);
                    e.op(OP_IADD);
                }
                if (s) {
                    e.istore(5);
                    ctx.storeRegFromLocal(mulRd, 5);
                    ctx.setLazyNzFromLocal(5);
                } else {
                    ctx.storeReg(mulRd);
                }
                return true;
            }
            return false;
        }

        // Extra load/store: LDRH / STRH / LDRSB / LDRSH
        if (op27_25 == 0 && (insn & 0x90) == 0x90 && (insn & 0x60) != 0 && canEmitExtraLoadStore(insn)) {
            emitExtraLoadStore(ctx, insn, curPc);
            return true;
        }

        // Data processing register with immediate shift (bit 4 == 0, not MSR/MRS/misc)
        if (op27_25 == 0 && (insn & 0x10) == 0) {
            int aluOp = (insn >>> 21) & 15;
            boolean s = (insn & (1 << 20)) != 0;
            if (!s && aluOp >= 8 && aluOp <= 11) return false;
            int rm = insn & 15;
            int shiftType = (insn >>> 5) & 3;
            int shiftAmt = (insn >>> 7) & 31;
            if (!s && rd != 15 && (aluOp < 8 || aluOp > 11)) {
                return emitShiftedAluReg(ctx, aluOp, rn, rd, rm, shiftType, shiftAmt, curPc);
            }
            if (!allowFlags) return false;
            return emitFlagAluReg(ctx, aluOp, rn, rd, rm, shiftType, shiftAmt, curPc);
        }

        // Immediate LDR / STR / LDRB / STRB
        if (op27_25 == 2 && rd != 15) {
            boolean pre = (insn & (1 << 24)) != 0;
            boolean up = (insn & (1 << 23)) != 0;
            boolean byteOp = (insn & (1 << 22)) != 0;
            boolean writeback = (insn & (1 << 21)) != 0;
            boolean load = (insn & (1 << 20)) != 0;
            if (!pre && writeback) return false;
            if ((writeback || !pre) && (rn == 15 || (load && rn == rd))) return false;
            int off = insn & 0xFFF;
            int signedOff = up ? off : -off;

            ctx.loadReg(rn, curPc);
            if (pre) {
                if (signedOff != 0) { e.iconst(signedOff); e.op(OP_IADD); }
                e.istore(5);
                emitMemAccessFromLocal5(ctx, load, byteOp, rd, curPc);
                if (writeback) {
                    ctx.storeRegFromLocal(rn, 5);
                }
            } else {
                e.istore(5);
                emitMemAccessFromLocal5(ctx, load, byteOp, rd, curPc);
                e.iload(5);
                if (signedOff != 0) { e.iconst(signedOff); e.op(OP_IADD); }
                ctx.storeReg(rn);
            }
            return true;
        }

        // Register-offset pre-indexed no-writeback LDR / STR / LDRB / STRB
        if (op27_25 == 3 && (insn & 0x10) == 0 && (insn & 0x0120_0000) == 0x0100_0000 && rd != 15) {
            boolean up = (insn & (1 << 23)) != 0;
            boolean byteOp = (insn & (1 << 22)) != 0;
            boolean load = (insn & (1 << 20)) != 0;
            int rm = insn & 15;
            int shiftType = (insn >>> 5) & 3;
            int shiftAmt = (insn >>> 7) & 31;
            ctx.loadReg(rn, curPc);
            emitShiftedReg(ctx, rm, shiftType, shiftAmt, curPc);
            e.op(up ? OP_IADD : OP_ISUB);
            e.istore(5);
            emitMemAccessFromLocal5(ctx, load, byteOp, rd, curPc);
            return true;
        }

        return false;
    }

    private static void emitLdmStm(EmitCtx ctx, int insn, int curPc) {
        JvmBytecodeEmitter e = ctx.e;
        boolean pre = (insn & (1 << 24)) != 0;
        boolean up = (insn & (1 << 23)) != 0;
        boolean wb = (insn & (1 << 21)) != 0;
        boolean load = (insn & (1 << 20)) != 0;
        int rn = (insn >>> 16) & 15;
        int mask = insn & 0xFFFF;
        int count = Integer.bitCount(mask);
        int startOff = up ? (pre ? 4 : 0) : (pre ? -count * 4 : -count * 4 + 4);
        int wbDelta = up ? count * 4 : -count * 4;

        ctx.loadReg(rn, curPc);
        if (startOff != 0) { e.iconst(startOff); e.op(OP_IADD); }
        e.istore(5);

        int emitted = 0;
        for (int reg = 0; reg < 16; reg++) {
            if ((mask & (1 << reg)) == 0) continue;
            if (load) {
                boolean cached = ctx.regToLocal[reg] >= 0;
                if (!cached) { e.aload(2); e.iconst(reg); }
                e.aload(3); e.iload(5);
                e.invokeVirtual(MEM_CLASS, "fastRead32", "(I)I");
                if (cached) ctx.storeReg(reg); else e.op(OP_IASTORE);
            } else {
                e.aload(3); e.iload(5);
                if (reg == 15) e.iconst(curPc + 12); else ctx.loadReg(reg, curPc);
                e.invokeVirtual(MEM_CLASS, "fastWrite32", "(II)V");
            }
            emitted++;
            if (emitted < count) {
                e.iinc(5, 4);
            }
        }
        if (wb && (!load || (mask & (1 << rn)) == 0)) {
            ctx.loadReg(rn, curPc);
            e.iconst(wbDelta);
            e.op(OP_IADD);
            ctx.storeReg(rn);
        }
    }

    private static void emitLdmWithPcTerminator(EmitCtx ctx, int insn, int len) {
        JvmBytecodeEmitter e = ctx.e;
        boolean pre = (insn & (1 << 24)) != 0;
        boolean up = (insn & (1 << 23)) != 0;
        boolean wb = (insn & (1 << 21)) != 0;
        int rn = (insn >>> 16) & 15;
        int mask = insn & 0xFFFF;
        int count = Integer.bitCount(mask);
        int startOff = up ? (pre ? 4 : 0) : (pre ? -count * 4 : -count * 4 + 4);
        int wbDelta = up ? count * 4 : -count * 4;

        ctx.loadReg(rn, 0);
        if (startOff != 0) { e.iconst(startOff); e.op(OP_IADD); }
        e.istore(5);

        for (int reg = 0; reg < 15; reg++) {
            if ((mask & (1 << reg)) == 0) continue;
            boolean cached = ctx.regToLocal[reg] >= 0;
            if (!cached) { e.aload(2); e.iconst(reg); }
            e.aload(3); e.iload(5);
            e.invokeVirtual(MEM_CLASS, "fastRead32", "(I)I");
            if (cached) ctx.storeReg(reg); else e.op(OP_IASTORE);
            e.iinc(5, 4);
        }
        // Load popped PC from [local5] into local5
        e.aload(3); e.iload(5);
        e.invokeVirtual(MEM_CLASS, "fastRead32", "(I)I");
        e.istore(5);

        if (wb && (mask & (1 << rn)) == 0) {
            if (ctx.regToLocal[rn] >= 0) {
                ctx.loadReg(rn, 0);
                e.iconst(wbDelta); e.op(OP_IADD);
                ctx.storeReg(rn);
            } else {
                e.aload(2); e.iconst(rn);
                e.aload(2); e.iconst(rn); e.op(OP_IALOAD);
                e.iconst(wbDelta); e.op(OP_IADD);
                e.op(OP_IASTORE);
            }
        }

        ctx.flushLazyFlags();
        ctx.emitFlushWrittenLocals();
        e.aload(1); e.iload(5);
        e.invokeVirtual(CPU_CLASS, "bxHelper", "(I)V");
        e.aload(1); e.iconst(len);
        e.invokeVirtual(CPU_CLASS, "accountBlockInstructions", "(I)V");
        e.iconst(len); e.op(OP_IRETURN);
    }

    private static void emitExtraLoadStore(EmitCtx ctx, int insn, int curPc) {
        JvmBytecodeEmitter e = ctx.e;
        boolean pre = (insn & (1 << 24)) != 0;
        boolean up = (insn & (1 << 23)) != 0;
        boolean immFlag = (insn & (1 << 22)) != 0;
        boolean wb = (insn & (1 << 21)) != 0;
        boolean load = (insn & (1 << 20)) != 0;
        int rn = (insn >>> 16) & 15;
        int rd = (insn >>> 12) & 15;
        int sh = (insn >>> 5) & 3;
        int imm = ((insn >>> 4) & 0xF0) | (insn & 0xF);
        int rm = insn & 15;

        ctx.loadReg(rn, curPc);
        if (pre) {
            if (immFlag) {
                int signedOff = up ? imm : -imm;
                if (signedOff != 0) { e.iconst(signedOff); e.op(OP_IADD); }
            } else {
                ctx.loadReg(rm, curPc);
                e.op(up ? OP_IADD : OP_ISUB);
            }
            e.istore(5);
            emitHalfwordAccessFromLocal5(ctx, load, sh, rd, curPc);
            if (wb) {
                ctx.storeRegFromLocal(rn, 5);
            }
        } else {
            e.istore(5);
            emitHalfwordAccessFromLocal5(ctx, load, sh, rd, curPc);
            e.iload(5);
            if (immFlag) {
                int signedOff = up ? imm : -imm;
                if (signedOff != 0) { e.iconst(signedOff); e.op(OP_IADD); }
            } else {
                ctx.loadReg(rm, curPc);
                e.op(up ? OP_IADD : OP_ISUB);
            }
            ctx.storeReg(rn);
        }
    }

    private static void emitHalfwordAccessFromLocal5(EmitCtx ctx, boolean load, int sh, int rd, int curPc) {
        JvmBytecodeEmitter e = ctx.e;
        if (load) {
            boolean cached = ctx.regToLocal[rd] >= 0;
            if (!cached) { e.aload(2); e.iconst(rd); }
            e.aload(3); e.iload(5);
            if (sh == 2) {
                e.invokeVirtual(MEM_CLASS, "fastRead8", "(I)I");
                e.op(OP_I2B);
            } else {
                e.invokeVirtual(MEM_CLASS, "fastRead16", "(I)I");
                if (sh == 3) e.op(OP_I2S);
            }
            if (cached) ctx.storeReg(rd); else e.op(OP_IASTORE);
        } else {
            e.aload(3); e.iload(5);
            ctx.loadReg(rd, curPc);
            e.invokeVirtual(MEM_CLASS, "fastWrite16", "(II)V");
        }
    }

    /** Preserves local 5 (EA) even when {@code rd} is not cached in a JVM local. */
    private static void emitMemAccessFromLocal5(EmitCtx ctx, boolean load, boolean byteOp, int rd, int curPc) {
        JvmBytecodeEmitter e = ctx.e;
        if (load) {
            boolean cached = ctx.regToLocal[rd] >= 0;
            if (!cached) { e.aload(2); e.iconst(rd); }
            e.aload(3); e.iload(5);
            e.invokeVirtual(MEM_CLASS, byteOp ? "fastRead8" : "fastRead32", "(I)I");
            if (cached) ctx.storeReg(rd); else e.op(OP_IASTORE);
        } else {
            e.aload(3); e.iload(5);
            ctx.loadReg(rd, curPc);
            e.invokeVirtual(MEM_CLASS, byteOp ? "fastWrite8" : "fastWrite32", "(II)V");
        }
    }

    private static void emitShiftedReg(EmitCtx ctx, int rm, int shiftType, int shiftAmt, int curPc) {
        JvmBytecodeEmitter e = ctx.e;
        if (shiftType == 0 && shiftAmt == 0) {
            ctx.loadReg(rm, curPc);
            return;
        }
        if (shiftType == 0) {
            ctx.loadReg(rm, curPc); e.iconst(shiftAmt); e.op(OP_ISHL);
            return;
        }
        if (shiftType == 1 && shiftAmt != 0) {
            ctx.loadReg(rm, curPc); e.iconst(shiftAmt); e.op(OP_IUSHR);
            return;
        }
        if (shiftType == 2 && shiftAmt != 0) {
            ctx.loadReg(rm, curPc); e.iconst(shiftAmt); e.op(OP_ISHR);
            return;
        }
        if (shiftType == 3 && shiftAmt != 0) {
            ctx.loadReg(rm, curPc); e.iconst(shiftAmt);
            e.invokeStatic("java/lang/Integer", "rotateRight", "(II)I");
            return;
        }
        if (shiftType == 3) { // RRX reads CPSR.C
            ctx.noteFlagsRead();
            ctx.flushLazyFlags();
        }
        e.aload(1);
        ctx.loadReg(rm, curPc);
        e.iconst(shiftType);
        e.iconst(shiftAmt);
        e.invokeVirtual(CPU_CLASS, "shiftImmHelper", "(III)I");
    }

    private static boolean emitSimpleAluImm(EmitCtx ctx, int op, int rn, int rd, int imm, int curPc) {
        JvmBytecodeEmitter e = ctx.e;
        switch (op) {
            case 0 -> { ctx.loadReg(rn, curPc); e.iconst(imm); e.op(OP_IAND); ctx.storeReg(rd); return true; }
            case 1 -> { ctx.loadReg(rn, curPc); e.iconst(imm); e.op(OP_IXOR); ctx.storeReg(rd); return true; }
            case 2 -> { ctx.loadReg(rn, curPc); if (imm != 0) { e.iconst(imm); e.op(OP_ISUB); } ctx.storeReg(rd); return true; }
            case 3 -> { e.iconst(imm); ctx.loadReg(rn, curPc); e.op(OP_ISUB); ctx.storeReg(rd); return true; }
            case 4 -> { ctx.loadReg(rn, curPc); if (imm != 0) { e.iconst(imm); e.op(OP_IADD); } ctx.storeReg(rd); return true; }
            case 12 -> { ctx.loadReg(rn, curPc); if (imm != 0) { e.iconst(imm); e.op(OP_IOR); } ctx.storeReg(rd); return true; }
            case 13 -> { e.iconst(imm); ctx.storeReg(rd); return true; }
            case 14 -> { ctx.loadReg(rn, curPc); e.iconst(~imm); e.op(OP_IAND); ctx.storeReg(rd); return true; }
            case 15 -> { e.iconst(~imm); ctx.storeReg(rd); return true; }
            default -> { return false; }
        }
    }

    private static boolean emitFlagAluImm(EmitCtx ctx, int op, int rn, int rd, int imm, int rot, int curPc) {
        JvmBytecodeEmitter e = ctx.e;
        switch (op) {
            case 10 -> { // CMP rn, #imm
                ctx.loadReg(rn, curPc); e.iconst(imm);
                ctx.setLazyCmp();
                return true;
            }
            case 11 -> { // CMN rn, #imm
                ctx.loadReg(rn, curPc); e.iconst(imm);
                ctx.setLazyCmn();
                return true;
            }
            case 2 -> { // SUBS rd, rn, #imm
                if (rd == 15) return false;
                ctx.loadReg(rn, curPc); e.iconst(imm);
                ctx.setLazyCmp();
                e.iload(7); e.iload(8); e.op(OP_ISUB);
                ctx.storeReg(rd);
                return true;
            }
            case 3 -> { // RSBS rd, rn, #imm
                if (rd == 15) return false;
                e.iconst(imm); ctx.loadReg(rn, curPc);
                ctx.setLazyCmp();
                e.iload(7); e.iload(8); e.op(OP_ISUB);
                ctx.storeReg(rd);
                return true;
            }
            case 4 -> { // ADDS rd, rn, #imm
                if (rd == 15) return false;
                ctx.loadReg(rn, curPc); e.iconst(imm);
                ctx.setLazyCmn();
                e.iload(7); e.iload(8); e.op(OP_IADD);
                ctx.storeReg(rd);
                return true;
            }
            case 8 -> { // TST rn, #imm (rot == 0 leaves C unchanged)
                if (rot != 0) return false;
                ctx.loadReg(rn, curPc); e.iconst(imm); e.op(OP_IAND);
                e.istore(5);
                ctx.setLazyNzFromLocal(5);
                return true;
            }
            case 9 -> { // TEQ rn, #imm (rot == 0)
                if (rot != 0) return false;
                ctx.loadReg(rn, curPc); e.iconst(imm); e.op(OP_IXOR);
                e.istore(5);
                ctx.setLazyNzFromLocal(5);
                return true;
            }
            case 0, 1, 12, 13, 14, 15 -> { // ANDS/EORS/ORRS/MOVS/BICS/MVNS (rot == 0 leaves C unchanged)
                if (rot != 0 || rd == 15) return false;
                switch (op) {
                    case 0 -> { ctx.loadReg(rn, curPc); e.iconst(imm); e.op(OP_IAND); }
                    case 1 -> { ctx.loadReg(rn, curPc); e.iconst(imm); e.op(OP_IXOR); }
                    case 12 -> { ctx.loadReg(rn, curPc); e.iconst(imm); e.op(OP_IOR); }
                    case 13 -> e.iconst(imm);
                    case 14 -> { ctx.loadReg(rn, curPc); e.iconst(~imm); e.op(OP_IAND); }
                    default -> e.iconst(~imm);
                }
                e.istore(5);
                ctx.storeRegFromLocal(rd, 5);
                ctx.setLazyNzFromLocal(5);
                return true;
            }
            default -> { return false; }
        }
    }

    private static boolean emitShiftedAluReg(EmitCtx ctx, int op, int rn, int rd, int rm,
                                             int shiftType, int shiftAmt, int curPc) {
        JvmBytecodeEmitter e = ctx.e;
        switch (op) {
            case 0 -> { ctx.loadReg(rn, curPc); emitShiftedReg(ctx, rm, shiftType, shiftAmt, curPc); e.op(OP_IAND); ctx.storeReg(rd); return true; }
            case 1 -> { ctx.loadReg(rn, curPc); emitShiftedReg(ctx, rm, shiftType, shiftAmt, curPc); e.op(OP_IXOR); ctx.storeReg(rd); return true; }
            case 2 -> { ctx.loadReg(rn, curPc); emitShiftedReg(ctx, rm, shiftType, shiftAmt, curPc); e.op(OP_ISUB); ctx.storeReg(rd); return true; }
            case 3 -> { emitShiftedReg(ctx, rm, shiftType, shiftAmt, curPc); ctx.loadReg(rn, curPc); e.op(OP_ISUB); ctx.storeReg(rd); return true; }
            case 4 -> { ctx.loadReg(rn, curPc); emitShiftedReg(ctx, rm, shiftType, shiftAmt, curPc); e.op(OP_IADD); ctx.storeReg(rd); return true; }
            case 12 -> { ctx.loadReg(rn, curPc); emitShiftedReg(ctx, rm, shiftType, shiftAmt, curPc); e.op(OP_IOR); ctx.storeReg(rd); return true; }
            case 13 -> { emitShiftedReg(ctx, rm, shiftType, shiftAmt, curPc); ctx.storeReg(rd); return true; }
            case 14 -> { ctx.loadReg(rn, curPc); emitShiftedReg(ctx, rm, shiftType, shiftAmt, curPc); e.iconst(-1); e.op(OP_IXOR); e.op(OP_IAND); ctx.storeReg(rd); return true; }
            case 15 -> { emitShiftedReg(ctx, rm, shiftType, shiftAmt, curPc); e.iconst(-1); e.op(OP_IXOR); ctx.storeReg(rd); return true; }
            default -> { return false; }
        }
    }

    private static boolean emitFlagAluReg(EmitCtx ctx, int op, int rn, int rd, int rm,
                                          int shiftType, int shiftAmt, int curPc) {
        JvmBytecodeEmitter e = ctx.e;
        switch (op) {
            case 10 -> { // CMP rn, rm <shift>
                ctx.loadReg(rn, curPc);
                emitShiftedReg(ctx, rm, shiftType, shiftAmt, curPc);
                ctx.setLazyCmp();
                return true;
            }
            case 11 -> { // CMN rn, rm <shift>
                ctx.loadReg(rn, curPc);
                emitShiftedReg(ctx, rm, shiftType, shiftAmt, curPc);
                ctx.setLazyCmn();
                return true;
            }
            case 2 -> { // SUBS rd, rn, rm <shift>
                if (rd == 15) return false;
                ctx.loadReg(rn, curPc);
                emitShiftedReg(ctx, rm, shiftType, shiftAmt, curPc);
                ctx.setLazyCmp();
                e.iload(7); e.iload(8); e.op(OP_ISUB);
                ctx.storeReg(rd);
                return true;
            }
            case 3 -> { // RSBS rd, rn, rm <shift>
                if (rd == 15) return false;
                emitShiftedReg(ctx, rm, shiftType, shiftAmt, curPc);
                ctx.loadReg(rn, curPc);
                ctx.setLazyCmp();
                e.iload(7); e.iload(8); e.op(OP_ISUB);
                ctx.storeReg(rd);
                return true;
            }
            case 4 -> { // ADDS rd, rn, rm <shift>
                if (rd == 15) return false;
                ctx.loadReg(rn, curPc);
                emitShiftedReg(ctx, rm, shiftType, shiftAmt, curPc);
                ctx.setLazyCmn();
                e.iload(7); e.iload(8); e.op(OP_IADD);
                ctx.storeReg(rd);
                return true;
            }
            case 8 -> { // TST rn, rm (no shift carry change)
                if (shiftType != 0 || shiftAmt != 0) return false;
                ctx.loadReg(rn, curPc); ctx.loadReg(rm, curPc); e.op(OP_IAND);
                e.istore(5);
                ctx.setLazyNzFromLocal(5);
                return true;
            }
            case 9 -> { // TEQ rn, rm (no shift carry change)
                if (shiftType != 0 || shiftAmt != 0) return false;
                ctx.loadReg(rn, curPc); ctx.loadReg(rm, curPc); e.op(OP_IXOR);
                e.istore(5);
                ctx.setLazyNzFromLocal(5);
                return true;
            }
            case 0, 1, 12, 13, 14, 15 -> { // Logical S=1 with no shift carry change
                if (shiftType != 0 || shiftAmt != 0 || rd == 15) return false;
                switch (op) {
                    case 0 -> { ctx.loadReg(rn, curPc); ctx.loadReg(rm, curPc); e.op(OP_IAND); }
                    case 1 -> { ctx.loadReg(rn, curPc); ctx.loadReg(rm, curPc); e.op(OP_IXOR); }
                    case 12 -> { ctx.loadReg(rn, curPc); ctx.loadReg(rm, curPc); e.op(OP_IOR); }
                    case 13 -> ctx.loadReg(rm, curPc);
                    case 14 -> { ctx.loadReg(rn, curPc); ctx.loadReg(rm, curPc); e.iconst(-1); e.op(OP_IXOR); e.op(OP_IAND); }
                    default -> { ctx.loadReg(rm, curPc); e.iconst(-1); e.op(OP_IXOR); }
                }
                e.istore(5);
                ctx.storeRegFromLocal(rd, 5);
                ctx.setLazyNzFromLocal(5);
                return true;
            }
            default -> { return false; }
        }
    }
}
