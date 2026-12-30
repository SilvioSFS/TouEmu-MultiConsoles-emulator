// SPDX-License-Identifier: MIT
package org.emu.nds;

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
 * dynamic recompiler (JIT) for Nintendo DS ARM946E-S (core 0) and ARM7TDMI (core 1).
 *
 * <p>Architecture (inspired by GBATEK and melonDS/DeSmuME block-caching principles, plus
 * TouEmu's A2/A3 JIT architecture, written completely from scratch under MIT):
 * <ul>
 *   <li><b>Collision-Free 4 KiB Page Table:</b> lazily allocates {@code CachedBlock[1024]} pages
 *       covering all 4 MiB of Main RAM (1024 pages) and 64 KiB of ARM7 WRAM (16 pages) with full
 *       PC tags, zero hash collisions, preserved execution counters across page re-decoding, and
 *       64-byte cache-line SMC revalidation ({@link CodePageInvalidator#markCodeLine}).</li>
 *   <li><b>Code-Budget LRU Eviction:</b> replaces the legacy 128-class hard cap with a configurable
 *       generated-code memory budget ({@link JitCodeBudgetLru}, default 96 MiB), evicting the
 *       coldest compiled blocks and detaching references so HotSpot unloads their hidden classes.</li>
 *   <li><b>Asynchronous Background Compilation:</b> compiles hot blocks/superblocks off the
 *       emulation thread on a single shared low-priority daemon thread ({@link JitAsyncCompiler})
 *       with a bounded queue and lock-free ready-queue handoff.</li>
 *   <li><b>Superblocks, Direct Chaining, Register Locals &amp; Lazy NZCV:</b> uses an abstract
 *       {@link Block} superclass (O(1) {@code invokevirtual}), inlines unconditional {@code B} and
 *       short pure leaf {@code BL..BX LR} calls, caches hot ARM registers in JVM locals across
 *       self-loops, fuses {@code CMP/SUBS/ADDS/MOVS + B&lt;cc&gt;} with deferred flag materialization,
 *       and preserves exact {@link Arm9Cache} stall timing on ICached ARM9 pages.</li>
 * </ul>
 */
final class ArmJit implements AutoCloseable {
    static final int MAX_BLOCK_INSNS = 48;
    private static final int MAX_ARM7_BLOCK_INSNS = 24;
    private static final int MAX_SUPERBLOCK_SEGMENTS = 4;
    private static final int MAX_LEAF_INSNS = 16;
    private static final int MIN_JIT_BLOCK_INSNS = 2;
    private static final int MAX_LOCAL_REGS = 8;
    private static final int MAX_CHAIN_STEPS = 32;

    private static final int PAGE_SHIFT = CodePageInvalidator.DEFAULT_PAGE_SHIFT; // 12 (4 KiB)
    private static final int PAGE_SLOTS = 1 << (PAGE_SHIFT - 2);                  // 1024 ARM insns/page
    private static final int PAGE_SLOT_MASK = PAGE_SLOTS - 1;
    private static final int MAIN_PAGES = (4 << 20) >>> PAGE_SHIFT;               // 1024 pages (4 MiB)
    private static final int ARM7_PAGES = (64 << 10) >>> PAGE_SHIFT;              // 16 pages (64 KiB)
    private static final int TOTAL_PAGES = MAIN_PAGES + ARM7_PAGES;               // 1040 pages

    private static final int COMPILE_NONE = 0;
    private static final int COMPILE_QUEUED = 1;
    private static final int COMPILE_READY = 2;
    private static final int COMPILE_FAILED = 3;

    private static final int LAZY_NONE = 0;
    private static final int LAZY_CMP = 1;
    private static final int LAZY_CMN = 2;
    private static final int LAZY_NZ = 3;

    private static final String CPU_CLASS = "org/emu/nds/ArmCpu";
    private static final String SUPER_CLASS = "org/emu/nds/ArmJit$Block";
    private static final String METHOD_DESC = "(L" + CPU_CLASS + ";[I[BI)I";
    private static final AtomicInteger CLASS_SEQ = new AtomicInteger();

    /** Abstract base class for O(1) {@code invokevirtual} dispatch (avoids megamorphic itables). */
    abstract static class Block {
        int ver0;
        int ver1;
        int[] extraPages;
        int[] extraVers;
        Block() {}
        abstract int run(ArmCpu cpu, int[] r, byte[] mainRam, int budget);
    }

    private record CompiledResult(CachedBlock block, Block fn, int footprintBytes, long compileNanos) {}

    static final class CachedBlock {
        final int startPc;
        final int startSlot;
        final int tablePage; // 0..1023 for Main RAM, 1024..1039 for ARM7 WRAM
        final int length;
        final int[] insns;
        final int[] pcs;     // null for contiguous blocks; non-null for superblocks
        final boolean inMainRam;
        final boolean icached;
        final int startPage; // page index inside inv (0..1023 or 0..15)
        final int endPage;
        int startVer;
        int endVer;
        final int[] extraPages;
        final int[] extraVers;
        final int globalVer;
        final boolean hasSideEffect;
        final boolean superblock;
        final boolean hasSideExits;
        final JitCodeBudgetLru.Node<CachedBlock> lruNode;

        int hits;
        volatile Block compiled;
        int compileState;
        boolean invalidated;
        CachedBlock linkedNext;
        int linkedNextPc;
        CachedBlock linkedBranch;
        int linkedBranchPc;

        CachedBlock(int startPc, int startSlot, int tablePage, int length, int[] insns, int[] pcs,
                    boolean inMainRam, boolean icached,
                    int startPage, int endPage, int startVer, int endVer,
                    int[] extraPages, int[] extraVers, int globalVer,
                    boolean hasSideEffect, boolean superblock, boolean hasSideExits, int initialHits) {
            this.startPc = startPc;
            this.startSlot = startSlot;
            this.tablePage = tablePage;
            this.length = length;
            this.insns = insns;
            this.pcs = pcs;
            this.inMainRam = inMainRam;
            this.icached = icached;
            this.startPage = startPage;
            this.endPage = endPage;
            this.startVer = startVer;
            this.endVer = endVer;
            this.extraPages = extraPages;
            this.extraVers = extraVers;
            this.globalVer = globalVer;
            this.hasSideEffect = hasSideEffect;
            this.superblock = superblock;
            this.hasSideExits = hasSideExits;
            this.hits = initialHits;
            this.lruNode = new JitCodeBudgetLru.Node<>(this);
        }

        int pcAt(int index) {
            return pcs != null ? pcs[index] : (startPc + (index << 2));
        }

        boolean isValid(CodePageInvalidator inv) {
            if (!inv.isValidFast(startPage, endPage, startVer, endVer, globalVer)) {
                return false;
            }
            return extraPages == null || inv.isValidPages(extraPages, extraVers, globalVer);
        }

        /**
         * Verifies actual instruction words on a page-version mismatch so false sharing on a
         * 4 KiB page refreshes version stamps in-place without recompiling hidden classes.
         */
        boolean revalidateIfUnchanged(byte[] mainRam, byte[] arm7Ram, byte[] cacheAttrs, Arm9Cache codeCache, CodePageInvalidator inv) {
            if (invalidated || globalVer != inv.globalVersion()) return false;
            byte[] backing = inMainRam ? mainRam : arm7Ram;
            int addrMask = inMainRam ? 0x3ffffc : 0xfffc;
            if (icached) {
                for (int i = 0; i < length; i++) {
                    int addr = pcAt(i);
                    if ((cacheAttrs[(addr >>> 12) & 4095] & 1) == 0 || !codeCache.hasLine(addr)) {
                        return false;
                    }
                    if (codeCache.read32(addr) != insns[i]) {
                        return false;
                    }
                }
            } else {
                for (int i = 0; i < length; i++) {
                    int off = pcAt(i) & addrMask;
                    if ((int) DsMemory.LE_INT.get(backing, off) != insns[i]) {
                        return false;
                    }
                }
            }
            for (int i = 0; i < length; i++) {
                inv.markCodeLine(pcAt(i) & addrMask, backing);
            }
            startVer = inv.pageVersionFast(startPage);
            endVer = inv.pageVersionFast(endPage);
            if (extraPages != null) {
                for (int i = 0; i < extraPages.length; i++) {
                    extraVers[i] = inv.pageVersionFast(extraPages[i]);
                }
            }
            Block fn = compiled;
            if (fn != null) {
                fn.ver0 = startVer;
                fn.ver1 = endVer;
                fn.extraPages = extraPages;
                fn.extraVers = extraVers;
            }
            return true;
        }
    }

    private final CachedBlock[][] pageTable = new CachedBlock[TOTAL_PAGES][];
    private final int[][] hitTable = new int[TOTAL_PAGES][];
    private final int[] pageVerCache = new int[TOTAL_PAGES];
    private int[] allocatedPages = new int[64];
    private int allocatedPageCount;
    private int cachedMainGlobalVer = -1;
    private int cachedArm7GlobalVer = -1;

    private final int[] decodeBuf = new int[MAX_BLOCK_INSNS];
    private final int[] decodePcBuf = new int[MAX_BLOCK_INSNS];
    private final int[] decodePages = new int[16];
    private final int[] decodePageVers = new int[16];

    private final DsMemory bus;
    private final byte[] mainRam;
    private final byte[] arm7Ram;
    private final byte[] cacheAttrs;
    private final Arm9Cache codeCache;
    private final Arm9Cache dataCache;
    private final CodePageInvalidator mainCodePages;
    private final CodePageInvalidator arm7CodePages;
    private final int core;

    private final JitStats stats = new JitStats();
    private final JitCodeBudgetLru<CachedBlock> lru = new JitCodeBudgetLru<>();
    private final JitAsyncCompiler asyncCompiler;
    private final boolean ownsCompiler;
    private final ConcurrentLinkedQueue<CompiledResult> readyQueue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger pendingReadyCount = new AtomicInteger();

    private boolean jitEnabled = JvmBytecodeEmitter.isJitSupported();
    private int compileThreshold = JitCodeBudgetLru.resolveConfiguredCompileThreshold();
    private long jitExecutions;
    private long cachedInterpExecutions;
    private CachedBlock lastChainedBlock;
    private int drainCheckTick;

    ArmJit(DsMemory bus, int core) {
        this(bus, core, new JitAsyncCompiler(core == 0 ? "DS9" : "DS7"), true);
    }

    ArmJit(DsMemory bus, int core, JitAsyncCompiler sharedCompiler) {
        this(bus, core, sharedCompiler != null ? sharedCompiler : new JitAsyncCompiler(core == 0 ? "DS9" : "DS7"),
                sharedCompiler == null);
    }

    private ArmJit(DsMemory bus, int core, JitAsyncCompiler compiler, boolean ownsCompiler) {
        this.bus = bus;
        this.mainRam = bus.mainRam();
        this.arm7Ram = bus.arm7Ram();
        this.cacheAttrs = bus.cacheAttributes();
        this.codeCache = bus.codeCache();
        this.dataCache = bus.dataCache();
        this.mainCodePages = bus.mainCodePages();
        this.arm7CodePages = bus.arm7CodePages();
        this.core = core;
        this.asyncCompiler = compiler;
        this.ownsCompiler = ownsCompiler;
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
        CodePageInvalidator inv = core == 0 ? mainCodePages : arm7CodePages;
        return stats.snapshot(lru.liveCount(), jitExecutions, cachedInterpExecutions, inv,
                lru.evictedTotal(), lru.usedBytes(), lru.maxBytes(), pending);
    }

    void clear() {
        if (ownsCompiler) {
            asyncCompiler.clearPending();
        }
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
            hitTable[p] = null;
            pageVerCache[p] = 0;
        }
        allocatedPageCount = 0;
        cachedMainGlobalVer = -1;
        cachedArm7GlobalVer = -1;
        lastChainedBlock = null;
        lru.resetCounters();
        stats.reset();
    }

    @Override
    public void close() {
        if (ownsCompiler) {
            asyncCompiler.close();
        }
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

    private void invalidateRegionPages(boolean mainRegion, int newGlobalVer) {
        CodePageInvalidator inv = mainRegion ? mainCodePages : arm7CodePages;
        for (int i = 0; i < allocatedPageCount; i++) {
            int tp = allocatedPages[i];
            boolean isMain = tp < MAIN_PAGES;
            if (isMain != mainRegion) continue;
            CachedBlock[] pg = pageTable[tp];
            if (pg != null) {
                for (int s = 0; s < PAGE_SLOTS; s++) {
                    CachedBlock b = pg[s];
                    if (b != null) {
                        detachBlock(b);
                        pg[s] = null;
                    }
                }
            }
            int invPage = isMain ? tp : (tp - MAIN_PAGES);
            pageVerCache[tp] = inv.pageVersionFast(invPage);
        }
        if (mainRegion) cachedMainGlobalVer = newGlobalVer;
        else cachedArm7GlobalVer = newGlobalVer;
    }

    private void invalidateSinglePage(int tablePage, boolean inMain, CodePageInvalidator inv, int newPageVer) {
        CachedBlock[] pg = pageTable[tablePage];
        if (pg != null) {
            for (int s = 0; s < PAGE_SLOTS; s++) {
                CachedBlock b = pg[s];
                if (b != null) {
                    if (!b.revalidateIfUnchanged(mainRam, arm7Ram, cacheAttrs, codeCache, inv)) {
                        detachBlock(b);
                        pg[s] = null;
                    }
                }
            }
        }
        pageVerCache[tablePage] = newPageVer;
    }

    private CachedBlock[] allocatePage(int tablePage, int curPageVer) {
        CachedBlock[] pg = new CachedBlock[PAGE_SLOTS];
        pageTable[tablePage] = pg;
        if (hitTable[tablePage] == null) {
            hitTable[tablePage] = new int[PAGE_SLOTS];
        }
        pageVerCache[tablePage] = curPageVer;
        if (allocatedPageCount == allocatedPages.length) {
            allocatedPages = Arrays.copyOf(allocatedPages, allocatedPages.length * 2);
        }
        allocatedPages[allocatedPageCount++] = tablePage;
        return pg;
    }

    private void recordHitCount(int tablePage, int slot, int hits) {
        int[] hitsArr = hitTable[tablePage];
        if (hitsArr != null) {
            hitsArr[slot] = hits;
        }
    }

    void drainReadyCompiles() {
        if (pendingReadyCount.get() == 0) return;
        CompiledResult res;
        while ((res = readyQueue.poll()) != null) {
            pendingReadyCount.decrementAndGet();
            CachedBlock block = res.block;
            if (res.fn == null) {
                block.compileState = COMPILE_FAILED;
                continue;
            }
            CodePageInvalidator inv = block.inMainRam ? mainCodePages : arm7CodePages;
            if (block.invalidated
                    || (!block.isValid(inv) && !block.revalidateIfUnchanged(mainRam, arm7Ram, cacheAttrs, codeCache, inv))) {
                continue;
            }
            CachedBlock[] pg = pageTable[block.tablePage];
            if (pg == null || pg[block.startSlot] != block) {
                continue;
            }
            res.fn.ver0 = block.startVer;
            res.fn.ver1 = block.endVer;
            res.fn.extraPages = block.extraPages;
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
        if ((++drainCheckTick & 31) == 0 && pendingReadyCount.get() > 0) {
            drainReadyCompiles();
        }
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
                if (!cand.invalidated && cand.isValid(inv)
                        && (!cand.icached || allICacheLinesHit(cand))) {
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
        if ((++drainCheckTick & 31) == 0 && pendingReadyCount.get() > 0) {
            drainReadyCompiles();
        }
        if ((startPc & 3) != 0) return null;
        int region = startPc >>> 24;
        boolean inMain;
        int off;
        boolean icached = false;
        if (region == 2) {
            inMain = true;
            off = startPc & 0x3ffffc;
            if (core == 0) {
                if (bus.inDtcm(startPc)) return null;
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
        int gVer = inv.globalVersion();
        if (inMain) {
            if (gVer != cachedMainGlobalVer) invalidateRegionPages(true, gVer);
        } else {
            if (gVer != cachedArm7GlobalVer) invalidateRegionPages(false, gVer);
        }

        int invPage = off >>> PAGE_SHIFT;
        int tablePage = inMain ? invPage : (MAIN_PAGES + invPage);
        int slot = (off >>> 2) & PAGE_SLOT_MASK;
        int curPageVer = inv.pageVersionFast(invPage);

        CachedBlock[] pg = pageTable[tablePage];
        if (pg != null) {
            if (pageVerCache[tablePage] != curPageVer) {
                invalidateSinglePage(tablePage, inMain, inv, curPageVer);
            }
            CachedBlock entry = pg[slot];
            if (entry != null) {
                if (entry.startPc == startPc && entry.inMainRam == inMain && entry.icached == icached
                        && !entry.invalidated
                        && (entry.isValid(inv) || entry.revalidateIfUnchanged(mainRam, arm7Ram, cacheAttrs, codeCache, inv))) {
                    if (icached && !allICacheLinesHit(entry)) {
                        return null;
                    }
                    stats.recordHit();
                    return entry;
                }
                if (entry.startPc != startPc && !entry.invalidated && entry.isValid(inv)) {
                    stats.recordCollision();
                }
                detachBlock(entry);
                pg[slot] = null;
            }
        } else {
            pg = allocatePage(tablePage, curPageVer);
        }

        stats.recordMiss();
        int preservedHits = hitTable[tablePage][slot];
        CachedBlock entry = decodeBlock(startPc, off, invPage, tablePage, slot, inMain, icached, inv, preservedHits);
        if (entry != null) {
            pg[slot] = entry;
        }
        return entry;
    }

    private boolean allICacheLinesHit(CachedBlock block) {
        if (block.pcs == null) {
            int startPc = block.startPc;
            int endPc = startPc + ((block.length - 1) << 2);
            for (int addr = startPc & ~31; Integer.compareUnsigned(addr, endPc) <= 0; addr += 32) {
                if ((cacheAttrs[(addr >>> 12) & 4095] & 1) == 0 || !codeCache.hasLine(addr)) return false;
            }
            return true;
        }
        int lastLine = -1;
        for (int i = 0; i < block.length; i++) {
            int addr = block.pcs[i];
            int line = addr & ~31;
            if (line != lastLine) {
                if ((cacheAttrs[(addr >>> 12) & 4095] & 1) == 0 || !codeCache.hasLine(addr)) return false;
                lastLine = line;
            }
        }
        return true;
    }

    /** Executes directly linked compiled Tier 2 blocks in a tight chain without page-table lookups. */
    int executeCompiledChain(CachedBlock first, ArmCpu cpu, int[] r, int budget) {
        int totalRan = 0;
        int remaining = budget;
        CachedBlock cur = first;
        for (int step = 0; step < MAX_CHAIN_STEPS; step++) {
            int hits = ++cur.hits;
            if ((hits & 15) == 0) {
                lru.touch(cur.lruNode);
            }
            jitExecutions++;
            int ran = cur.compiled.run(cpu, r, mainRam, remaining);
            if (ran > cur.length) {
                stats.recordLinkedHits((ran / cur.length) - 1);
            }
            totalRan += ran;
            remaining -= ran;
            lastChainedBlock = cur;

            if (core == 0) {
                int stalls = codeCache.stalls + dataCache.stalls;
                if (stalls != 0) {
                    totalRan += stalls;
                    codeCache.stalls = dataCache.stalls = 0;
                    break;
                }
            }
            if (remaining <= 0 || bus.syncEvent || !cpu.canContinueSlice()) break;

            int nextPc = r[15];
            CachedBlock next = null;
            if (cur.linkedNextPc == nextPc) {
                CachedBlock cand = cur.linkedNext;
                CodePageInvalidator inv = cand != null && cand.inMainRam ? mainCodePages : arm7CodePages;
                if (cand != null && !cand.invalidated && cand.isValid(inv)
                        && (!cand.icached || allICacheLinesHit(cand))) {
                    next = cand;
                } else {
                    cur.linkedNext = null;
                    cur.linkedNextPc = 0;
                }
            } else if (cur.linkedBranchPc == nextPc) {
                CachedBlock cand = cur.linkedBranch;
                CodePageInvalidator inv = cand != null && cand.inMainRam ? mainCodePages : arm7CodePages;
                if (cand != null && !cand.invalidated && cand.isValid(inv)
                        && (!cand.icached || allICacheLinesHit(cand))) {
                    next = cand;
                } else {
                    cur.linkedBranch = null;
                    cur.linkedBranchPc = 0;
                }
            }
            if (next == null || next.compiled == null || next.length > remaining) {
                break;
            }
            stats.recordLinkedHit();
            cur = next;
        }
        stats.recordJitInstructions(totalRan);
        return totalRan;
    }

    int executeBlock(CachedBlock block, ArmCpu cpu, int[] r, int budget) {
        if (block.compileState == COMPILE_QUEUED && pendingReadyCount.get() > 0) {
            drainReadyCompiles();
        }
        Block fn = block.compiled;
        if (fn != null && jitEnabled) {
            return executeCompiledChain(block, cpu, r, budget);
        }
        int hits = ++block.hits;
        recordHitCount(block.tablePage, block.startSlot, hits);

        if (jitEnabled && block.length >= MIN_JIT_BLOCK_INSNS) {
            if (block.compileState == COMPILE_NONE && hits >= compileThreshold) {
                submitAsyncCompile(block);
                if (!asyncCompiler.isAsyncEnabled()) {
                    drainReadyCompiles();
                    fn = block.compiled;
                    if (fn != null) {
                        return executeCompiledChain(block, cpu, r, budget);
                    }
                }
            } else if (block.compileState == COMPILE_QUEUED && jitExecutions == 0
                    && hits >= Math.max(compileThreshold * 4, 160)) {
                asyncCompiler.awaitIdle(50L);
                drainReadyCompiles();
                fn = block.compiled;
                if (fn != null) {
                    return executeCompiledChain(block, cpu, r, budget);
                }
            }
        }

        // Tier 1 cached basic-block / superblock interpreter (also used on Android ART)
        lastChainedBlock = block;
        cachedInterpExecutions++;
        CodePageInvalidator inv = block.inMainRam ? mainCodePages : arm7CodePages;
        int len = block.length;
        int[] insns = block.insns;
        int[] pcs = block.pcs;
        int startPc = block.startPc;
        boolean checkSideExits = block.hasSideExits;
        boolean checkSideEffects = block.hasSideEffect;
        for (int i = 0; i < len; i++) {
            int curPc = pcs != null ? pcs[i] : (startPc + (i << 2));
            int ins = insns[i];
            r[15] = curPc + 4;
            cpu.execDecodedArm(ins, curPc);
            if (checkSideExits && i + 1 < len && (ins >>> 28) < 14 && ((ins >>> 25) & 7) == 5) {
                int expectedNext = pcs != null ? pcs[i + 1] : (startPc + ((i + 1) << 2));
                if (r[15] != expectedNext) {
                    stats.recordInterpInstructions(i + 1);
                    return i + 1;
                }
            }
            if (checkSideEffects && i + 1 < len && (bus.syncEvent
                    || bus.halted[core] || bus.pending[core]
                    || (core == 0 && (codeCache.stalls | dataCache.stalls) != 0)
                    || !block.isValid(inv))) {
                stats.recordInterpInstructions(i + 1);
                return i + 1;
            }
        }
        stats.recordInterpInstructions(len);
        return len;
    }

    // ---- Superblock & Basic-Block Decoder ----

    private CachedBlock decodeBlock(int startPc, int startOff, int startPage, int tablePage, int startSlot,
                                    boolean inMain, boolean icached, CodePageInvalidator inv, int initialHits) {
        int[] buf = decodeBuf;
        int[] pcBuf = decodePcBuf;
        int len = 0;
        int maxLen = inMain ? mainRam.length : arm7Ram.length;
        int addrMask = inMain ? 0x3ffffc : 0xfffc;
        byte[] backing = inMain ? mainRam : arm7Ram;

        int pc = startPc;
        int segments = 1;
        boolean superblock = false;
        boolean hasSideEffect = false;
        boolean hasSideExits = false;
        boolean allowSuper = !icached;

        int maxBlockLen = core == 0 ? MAX_BLOCK_INSNS : MAX_ARM7_BLOCK_INSNS;
        while (len < maxBlockLen) {
            int off = pc & addrMask;
            if (off + 4 > maxLen) break;
            if (icached) {
                if ((cacheAttrs[(pc >>> 12) & 4095] & 1) == 0 || !codeCache.hasLine(pc)) {
                    break;
                }
                if ((off >>> PAGE_SHIFT) != startPage) {
                    break;
                }
            }
            int ins = icached ? codeCache.read32(pc) : (int) DsMemory.LE_INT.get(backing, off);
            // Keep self-branch idle loop (B .) in ArmCpu's idleLoop fast-forward path
            if (len == 0 && (ins >>> 24) == 0xEA && (ins & 0x00FFFFFF) == 0x00FFFFFE) {
                return null;
            }
            buf[len] = ins;
            pcBuf[len] = pc;
            len++;
            if (maySideEffect(ins)) {
                hasSideEffect = true;
            }

            int cond = ins >>> 28;
            int group = (ins >>> 25) & 7;

            // Unconditional B / BL superblock chaining or leaf-call inlining
            if (allowSuper && cond == 14 && group == 5 && segments < MAX_SUPERBLOCK_SEGMENTS && len < maxBlockLen - 2) {
                int target = pc + 8 + ((ins << 8) >> 6);
                boolean isLink = (ins & (1 << 24)) != 0;
                if (!isLink) {
                    if (target != pc && target != startPc && sameRegionNonICached(target, inMain)
                            && !pcAlreadyInBlock(pcBuf, len, target)) {
                        pc = target;
                        segments++;
                        superblock = true;
                        continue;
                    }
                    break;
                } else {
                    int retPc = pc + 4;
                    int leafLen = sameRegionNonICached(retPc, inMain) && !pcAlreadyInBlock(pcBuf, len, retPc)
                            ? tryInlinePureLeaf(target, inMain, pcBuf, len, retPc)
                            : 0;
                    if (leafLen > 0 && len + leafLen + 1 <= maxBlockLen) {
                        for (int k = 0; k < leafLen; k++) {
                            int lpc = target + (k << 2);
                            int lins = (int) DsMemory.LE_INT.get(backing, lpc & addrMask);
                            buf[len] = lins;
                            pcBuf[len] = lpc;
                            if (maySideEffect(lins)) hasSideEffect = true;
                            len++;
                        }
                        pc = retPc;
                        segments++;
                        superblock = true;
                        continue;
                    }
                    break;
                }
            }

            if (isBlockTerminator(ins)) {
                break;
            }
            pc += 4;
            if (!sameRegionNonICached(pc, inMain) && !icached) {
                break;
            }
        }

        if (len < 1) return null;

        // Collect all unique 4 KiB pages covered and mark exact 64-byte cache lines for SMC tracking
        int gVer = inv.globalVersion();
        int pageCount = 0;
        int endPage = startPage;
        for (int i = 0; i < len; i++) {
            int pOff = pcBuf[i] & addrMask;
            int p = pOff >>> PAGE_SHIFT;
            int ver = inv.markCodeLine(pOff, backing);
            if (i == len - 1) endPage = p;
            boolean seen = false;
            for (int j = 0; j < pageCount; j++) {
                if (decodePages[j] == p) {
                    decodePageVers[j] = ver;
                    seen = true;
                    break;
                }
            }
            if (!seen && pageCount < decodePages.length) {
                decodePages[pageCount] = p;
                decodePageVers[pageCount] = ver;
                pageCount++;
            }
        }
        int startVer = inv.pageVersionFast(startPage);
        int endVer = inv.pageVersionFast(endPage);
        int[] extraPages = null;
        int[] extraVers = null;
        if (pageCount > 2 || (pageCount == 2 && (startPage == endPage || decodePages[0] != startPage || decodePages[1] != endPage))) {
            extraPages = Arrays.copyOf(decodePages, pageCount);
            extraVers = Arrays.copyOf(decodePageVers, pageCount);
        }

        int[] trimmedInsns = Arrays.copyOf(buf, len);
        int[] trimmedPcs = superblock ? Arrays.copyOf(pcBuf, len) : null;
        return new CachedBlock(startPc, startSlot, tablePage, len, trimmedInsns, trimmedPcs,
                inMain, icached, startPage, endPage, startVer, endVer, extraPages, extraVers, gVer,
                hasSideEffect, superblock, hasSideExits, initialHits);
    }

    private boolean sameRegionNonICached(int addr, boolean inMain) {
        if ((addr & 3) != 0) return false;
        int region = addr >>> 24;
        if (inMain) {
            if (region != 2) return false;
            if (core == 0) {
                if (bus.inDtcm(addr)) return false;
                if ((cacheAttrs[(addr >>> 12) & 4095] & 1) != 0) return false;
            }
            return true;
        }
        return core == 1 && region == 3 && (addr >= 0x03800000 || bus.wramControl() == 0);
    }

    private static boolean pcAlreadyInBlock(int[] pcBuf, int len, int target) {
        for (int i = 0; i < len; i++) {
            if (pcBuf[i] == target) return true;
        }
        return false;
    }

    /** Detects a short pure leaf function ending in BX LR or MOV PC, LR with no internal branches or LR writes. */
    private int tryInlinePureLeaf(int targetPc, boolean inMain, int[] existingPcs, int existingLen, int retPc) {
        if (!sameRegionNonICached(targetPc, inMain)) return 0;
        byte[] backing = inMain ? mainRam : arm7Ram;
        int addrMask = inMain ? 0x3ffffc : 0xfffc;
        int maxLen = backing.length;
        for (int k = 0; k < MAX_LEAF_INSNS; k++) {
            int lpc = targetPc + (k << 2);
            if (lpc == retPc || !sameRegionNonICached(lpc, inMain)) return 0;
            int off = lpc & addrMask;
            if (off + 4 > maxLen || pcAlreadyInBlock(existingPcs, existingLen, lpc)) return 0;
            int ins = (int) DsMemory.LE_INT.get(backing, off);
            if (ins == 0xE12FFF1E || ins == 0xE1A0F00E) { // BX LR or MOV PC, LR
                return k + 1;
            }
            if ((ins >>> 28) != 14) return 0;
            if (isBlockTerminator(ins)) return 0;
            // Reject any instruction that could write LR (r14) via rd, rn (MUL/MLA/DSP/writeback), or LDM/STM.
            int group = (ins >>> 25) & 7;
            if (group == 4) return 0;
            if (group <= 3) {
                int rd = (ins >>> 12) & 15;
                int rn = (ins >>> 16) & 15;
                if (rd == 14) return 0;
                if (rn == 14 && group != 1) return 0;
            }
        }
        return 0;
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
            if ((ins & 0x80) != 0 && ((ins >>> 16) & 15) == 15) return true; // MUL/DSP/extra writing PC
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
        if (group == 2 || group == 3) return true; // LDR/STR (may touch I/O, DCache stalls, or SMC)
        if (group == 4) return true;               // LDM/STM
        if (group == 0 && (ins & 0x90) == 0x90) return true; // Halfword/SWP/LDRD/STRD
        return group >= 6;
    }

    private static boolean readsFlagsOrCallsSlow(int ins) {
        int cond = ins >>> 28;
        if (cond != 14) return true;
        int group = (ins >>> 25) & 7;
        if (group == 0 || group == 1) {
            if (group == 0 && (ins & 0x90) == 0x90) return false;
            int op = (ins >>> 21) & 15;
            if (op == 5 || op == 6 || op == 7) return true; // ADC/SBC/RSC
            boolean s = (ins & (1 << 20)) != 0;
            if (!s && op >= 8 && op <= 11) return true;     // MRS/MSR/BX
            if (group == 0 && (ins & 0xff0) != 0) {
                if ((ins & 16) != 0) return true;           // register shift
                int shiftKind = (ins >>> 5) & 3;
                int shiftAmt = (ins >>> 7) & 31;
                if (shiftKind == 3 && shiftAmt == 0) return true; // RRX reads C
            }
            return false;
        }
        return group >= 4;
    }

    // ---- Tier 2: JVM Bytecode Dynamic Recompiler ----

    private CompiledResult compileToResult(CachedBlock block, long startNanos) {
        try {
            String className = "org/emu/nds/ArmBlk" + CLASS_SEQ.incrementAndGet();
            EmitCtx ctx = new EmitCtx(className, block, core);
            byte[] bytes = ctx.emit();
            if (bytes == null) {
                return new CompiledResult(block, null, 0, System.nanoTime() - startNanos);
            }
            Block fn = JvmBytecodeEmitter.defineAndInstantiate(MethodHandles.lookup(), bytes, Block.class);
            int footprint = JitCodeBudgetLru.estimateFootprintBytes(bytes.length);
            return new CompiledResult(block, fn, footprint, System.nanoTime() - startNanos);
        } catch (Throwable t) {
            return new CompiledResult(block, null, 0, System.nanoTime() - startNanos);
        }
    }

    private static final class EmitCtx {
        private static final int LOCAL_THIS = 0;
        private static final int LOCAL_CPU = 1;
        private static final int LOCAL_R = 2;
        private static final int LOCAL_MAIN = 3;
        private static final int LOCAL_BUDGET = 4;
        private static final int LOCAL_RAN = 5;
        private static final int LOCAL_TMP0 = 6;
        private static final int LOCAL_TMP1 = 7;
        private static final int LOCAL_TMP2 = 8;
        private static final int LOCAL_ADDR = 9;
        private static final int FIRST_REG_LOCAL = 10;

        private final String className;
        private final CachedBlock block;
        private final int core;
        private final JvmBytecodeEmitter e;
        private final int[] regToLocal = new int[15];
        private final int[] localToReg = new int[MAX_LOCAL_REGS];
        private final boolean[] localDirty = new boolean[MAX_LOCAL_REGS];
        private int localCount;

        private int lazyState = LAZY_NONE;
        private boolean isSelfLoop;
        private int selfLoopCond = -1;
        private boolean selfLoopBodyReadsFlags;

        EmitCtx(String className, CachedBlock block, int core) {
            this.className = className;
            this.block = block;
            this.core = core;
            this.e = new JvmBytecodeEmitter(className, SUPER_CLASS, null, "run", METHOD_DESC);
            Arrays.fill(regToLocal, -1);
            selectHotRegisters();
            detectSelfLoop();
        }

        private void selectHotRegisters() {
            int[] freq = new int[15];
            int[] insns = block.insns;
            for (int i = 0; i < block.length; i++) {
                int ins = insns[i];
                int group = (ins >>> 25) & 7;
                if (group <= 3) {
                    int rn = (ins >>> 16) & 15;
                    int rd = (ins >>> 12) & 15;
                    if (rn < 15) freq[rn]++;
                    if (rd < 15) freq[rd]++;
                    if (group == 0 || group == 3) {
                        int rm = ins & 15;
                        if (rm < 15) freq[rm]++;
                    }
                }
            }
            for (int k = 0; k < MAX_LOCAL_REGS; k++) {
                int bestReg = -1;
                int bestFreq = 1; // only cache registers touched >= 2 times
                for (int reg = 0; reg < 15; reg++) {
                    if (regToLocal[reg] < 0 && freq[reg] > bestFreq) {
                        bestFreq = freq[reg];
                        bestReg = reg;
                    }
                }
                if (bestReg < 0) break;
                int slot = FIRST_REG_LOCAL + localCount;
                regToLocal[bestReg] = slot;
                localToReg[localCount] = bestReg;
                localCount++;
            }
        }

        private void detectSelfLoop() {
            if (block.superblock || block.hasSideExits || block.length < 2) return;
            int last = block.insns[block.length - 1];
            int cond = last >>> 28;
            if (cond >= 14) return;
            if (((last >>> 25) & 7) != 5 || (last & (1 << 24)) != 0) return;
            int curPc = block.startPc + ((block.length - 1) << 2);
            int target = curPc + 8 + ((last << 8) >> 6);
            if (target != block.startPc) return;
            isSelfLoop = true;
            selfLoopCond = cond;
            selfLoopBodyReadsFlags = block.hasSideEffect;
            if (!selfLoopBodyReadsFlags) {
                for (int i = 0; i < block.length - 1; i++) {
                    int ins = block.insns[i];
                    if (readsFlagsOrCallsSlow(ins) || !canEmitUnconditional(ins)) {
                        selfLoopBodyReadsFlags = true;
                        break;
                    }
                }
            }
        }

        byte[] emit() {
            int totalLocals = FIRST_REG_LOCAL + localCount;
            e.setMaxStack(14);
            e.setMaxLocals(totalLocals);
            int[] tags = new int[totalLocals];
            String[] classes = new String[totalLocals];
            tags[0] = ITEM_OBJECT; classes[0] = className;
            tags[1] = ITEM_OBJECT; classes[1] = CPU_CLASS;
            tags[2] = ITEM_OBJECT; classes[2] = "[I";
            tags[3] = ITEM_OBJECT; classes[3] = "[B";
            for (int i = 4; i < totalLocals; i++) {
                tags[i] = ITEM_INTEGER;
            }
            e.setFrameLocals(tags, classes);

            // Initialize scratch locals & load cached ARM registers before loop header
            e.iconst(0); e.istore(LOCAL_RAN);
            e.iconst(0); e.istore(LOCAL_TMP0);
            e.iconst(0); e.istore(LOCAL_TMP1);
            e.iconst(0); e.istore(LOCAL_TMP2);
            e.iconst(0); e.istore(LOCAL_ADDR);
            for (int k = 0; k < localCount; k++) {
                e.aload(LOCAL_R);
                e.iconst(localToReg[k]);
                e.op(OP_IALOAD);
                e.istore(FIRST_REG_LOCAL + k);
            }

            Label loopHeader = isSelfLoop ? e.newLabel() : null;
            if (isSelfLoop) {
                // Any register written later in the loop body can be dirty on iteration 2+ at earlier exits.
                Arrays.fill(localDirty, 0, localCount, true);
                e.bindLabel(loopHeader);
            }

            int len = block.length;
            int[] insns = block.insns;
            for (int i = 0; i < len; i++) {
                int ins = insns[i];
                int curPc = block.pcAt(i);
                boolean isLast = (i == len - 1);

                // Inlined superblock unconditional B / BL / BX LR / MOV PC, LR
                if (!isLast && block.superblock) {
                    if ((ins >>> 28) == 14 && ((ins >>> 25) & 7) == 5) {
                        if ((ins & (1 << 24)) != 0) {
                            // Inlined leaf BL: set LR = curPc + 4
                            emitStoreRegConst(14, curPc + 4);
                        }
                        continue;
                    }
                    if (ins == 0xE12FFF1E || ins == 0xE1A0F00E) {
                        // Inlined leaf return: already continuing right after the BL
                        continue;
                    }
                }

                // Trailing self-loop conditional branch
                if (isLast && isSelfLoop) {
                    emitSelfLoopBranch(loopHeader, curPc, len);
                    return e.toClassBytes();
                }

                // Trailing unconditional B / BL
                if (isLast && (ins >>> 28) == 14 && ((ins >>> 25) & 7) == 5) {
                    int target = curPc + 8 + ((ins << 8) >> 6);
                    if ((ins & (1 << 24)) != 0) {
                        emitStoreRegConst(14, curPc + 4);
                    }
                    flushLazyFlags();
                    flushAllLocals();
                    e.aload(LOCAL_R); e.iconst(15); e.iconst(target); e.op(OP_IASTORE);
                    e.iload(LOCAL_RAN); e.iconst(len); e.op(OP_IADD);
                    e.op(OP_IRETURN);
                    return e.toClassBytes();
                }

                // Trailing conditional B<cc> / BL<cc>
                if (isLast && (ins >>> 28) < 14 && ((ins >>> 25) & 7) == 5) {
                    emitTrailingCondBranch(ins, curPc, len);
                    return e.toClassBytes();
                }

                // Trailing unconditional BX rm
                if (isLast && (ins & 0x0ffffff0) == 0x012fff10 && (ins >>> 28) == 14) {
                    int rm = ins & 15;
                    flushLazyFlags();
                    flushAllLocals();
                    e.aload(LOCAL_CPU);
                    emitLoadReg(rm, curPc);
                    e.invokeVirtual(CPU_CLASS, "jitExchange", "(I)V");
                    e.iload(LOCAL_RAN); e.iconst(len); e.op(OP_IADD);
                    e.op(OP_IRETURN);
                    return e.toClassBytes();
                }

                if (!emitArmInsn(ins, curPc)) {
                    flushLazyFlags();
                    flushAllLocals();
                    e.aload(LOCAL_R); e.iconst(15); e.iconst(curPc + 4); e.op(OP_IASTORE);
                    e.aload(LOCAL_CPU); e.iconst(ins); e.iconst(curPc);
                    e.invokeVirtual(CPU_CLASS, "execDecodedArm", "(II)V");
                    if (isLast) {
                        e.iload(LOCAL_RAN); e.iconst(len); e.op(OP_IADD);
                        e.op(OP_IRETURN);
                        return e.toClassBytes();
                    }
                    reloadAllLocals();
                }

                if (!isLast && maySideEffect(ins)) {
                    Label cont = e.newLabel();
                    emitCanContinueCheck();
                    e.branch(OP_IFNE, cont);
                    int nextPc = block.pcAt(i + 1);
                    // Preserve lazy flags & dirty locals ONLY on the cold exit path!
                    int savedLazy = lazyState;
                    boolean[] savedDirty = localDirty.clone();
                    flushLazyFlags();
                    flushAllLocals();
                    e.aload(LOCAL_R); e.iconst(15); e.iconst(nextPc); e.op(OP_IASTORE);
                    e.iload(LOCAL_RAN); e.iconst(i + 1); e.op(OP_IADD);
                    e.op(OP_IRETURN);
                    lazyState = savedLazy;
                    System.arraycopy(savedDirty, 0, localDirty, 0, localCount);
                    e.bindLabel(cont);
                }
            }

            int fallthroughPc = block.pcAt(len - 1) + 4;
            flushLazyFlags();
            flushAllLocals();
            e.aload(LOCAL_R); e.iconst(15); e.iconst(fallthroughPc); e.op(OP_IASTORE);
            e.iload(LOCAL_RAN); e.iconst(len); e.op(OP_IADD);
            e.op(OP_IRETURN);
            return e.toClassBytes();
        }

        private void emitCanContinueCheck() {
            e.aload(LOCAL_CPU);
            e.iconst(block.inMainRam ? 1 : 0);
            if (block.extraPages == null) {
                e.iconst(block.startPage);
                e.iconst(block.endPage);
                e.aload(LOCAL_THIS); e.getField(SUPER_CLASS, "ver0", "I");
                e.aload(LOCAL_THIS); e.getField(SUPER_CLASS, "ver1", "I");
                e.iconst(block.globalVer);
                e.invokeVirtual(CPU_CLASS, "canContinueBlock", "(ZIIIII)Z");
            } else {
                e.aload(LOCAL_THIS); e.getField(SUPER_CLASS, "extraPages", "[I");
                e.aload(LOCAL_THIS); e.getField(SUPER_CLASS, "extraVers", "[I");
                e.iconst(block.globalVer);
                e.invokeVirtual(CPU_CLASS, "canContinueBlockPages", "(Z[I[II)Z");
            }
        }

        private void emitSelfLoopBranch(Label loopHeader, int curPc, int len) {
            e.iload(LOCAL_RAN); e.iconst(len); e.op(OP_IADD); e.istore(LOCAL_RAN);
            Label exitNotTaken = e.newLabel();
            Label exitBudget = e.newLabel();

            boolean canDeferAcrossBackEdge = !selfLoopBodyReadsFlags && lazyState != LAZY_NONE
                    && canBranchOnLazy(selfLoopCond, lazyState);
            if (canDeferAcrossBackEdge) {
                emitBranchIfNotCondLazy(selfLoopCond, lazyState, exitNotTaken);
                // Taken! Check budget before looping back to loopHeader
                e.iload(LOCAL_RAN); e.iconst(len); e.op(OP_IADD);
                e.iload(LOCAL_BUDGET);
                e.branch(OP_IF_ICMPGT, exitBudget);
                e.branch(OP_GOTO, loopHeader);

                int savedLazy = lazyState;
                boolean[] savedDirty = localDirty.clone();

                e.bindLabel(exitBudget);
                flushLazyFlags();
                flushAllLocals();
                e.aload(LOCAL_R); e.iconst(15); e.iconst(block.startPc); e.op(OP_IASTORE);
                e.iload(LOCAL_RAN);
                e.op(OP_IRETURN);

                lazyState = savedLazy;
                System.arraycopy(savedDirty, 0, localDirty, 0, localCount);

                e.bindLabel(exitNotTaken);
                flushLazyFlags();
                flushAllLocals();
                e.aload(LOCAL_R); e.iconst(15); e.iconst(curPc + 4); e.op(OP_IASTORE);
                e.iload(LOCAL_RAN);
                e.op(OP_IRETURN);
                return;
            }

            // General self-loop path: materialize flags first, then test condition
            flushLazyFlags();
            emitBranchIfNotCondMaterialized(selfLoopCond, exitNotTaken);
            e.iload(LOCAL_RAN); e.iconst(len); e.op(OP_IADD);
            e.iload(LOCAL_BUDGET);
            e.branch(OP_IF_ICMPGT, exitBudget);
            e.branch(OP_GOTO, loopHeader);

            boolean[] savedDirty = localDirty.clone();
            e.bindLabel(exitBudget);
            flushAllLocals();
            e.aload(LOCAL_R); e.iconst(15); e.iconst(block.startPc); e.op(OP_IASTORE);
            e.iload(LOCAL_RAN);
            e.op(OP_IRETURN);

            System.arraycopy(savedDirty, 0, localDirty, 0, localCount);
            e.bindLabel(exitNotTaken);
            flushAllLocals();
            e.aload(LOCAL_R); e.iconst(15); e.iconst(curPc + 4); e.op(OP_IASTORE);
            e.iload(LOCAL_RAN);
            e.op(OP_IRETURN);
        }

        private void emitTrailingCondBranch(int ins, int curPc, int len) {
            int cond = ins >>> 28;
            int target = curPc + 8 + ((ins << 8) >> 6);
            boolean isLink = (ins & (1 << 24)) != 0;
            flushLazyFlags();
            flushAllLocals();
            Label notTaken = e.newLabel();
            emitBranchIfNotCondMaterialized(cond, notTaken);
            if (isLink) {
                e.aload(LOCAL_R); e.iconst(14); e.iconst(curPc + 4); e.op(OP_IASTORE);
            }
            e.aload(LOCAL_R); e.iconst(15); e.iconst(target); e.op(OP_IASTORE);
            e.iload(LOCAL_RAN); e.iconst(len); e.op(OP_IADD);
            e.op(OP_IRETURN);

            e.bindLabel(notTaken);
            e.aload(LOCAL_R); e.iconst(15); e.iconst(curPc + 4); e.op(OP_IASTORE);
            e.iload(LOCAL_RAN); e.iconst(len); e.op(OP_IADD);
            e.op(OP_IRETURN);
        }

        private static boolean canBranchOnLazy(int cond, int state) {
            if (state == LAZY_CMP) {
                return cond != 6 && cond != 7; // all except VS/VC
            }
            if (state == LAZY_NZ) {
                return cond == 0 || cond == 1 || cond == 4 || cond == 5; // EQ, NE, MI, PL
            }
            if (state == LAZY_CMN) {
                return cond == 0 || cond == 1 || cond == 4 || cond == 5;
            }
            return false;
        }

        private void emitBranchIfNotCondLazy(int cond, int state, Label notTaken) {
            if (state == LAZY_CMP) {
                switch (cond) {
                    case 0 -> { e.iload(LOCAL_TMP1); e.iload(LOCAL_TMP2); e.branch(OP_IF_ICMPNE, notTaken); } // EQ
                    case 1 -> { e.iload(LOCAL_TMP1); e.iload(LOCAL_TMP2); e.branch(OP_IF_ICMPEQ, notTaken); } // NE
                    case 2 -> { // CS/HS: unsigned a >= b -> not taken if compareUnsigned(a,b) < 0
                        e.iload(LOCAL_TMP1); e.iload(LOCAL_TMP2);
                        e.invokeStatic("java/lang/Integer", "compareUnsigned", "(II)I");
                        e.branch(OP_IFLT, notTaken);
                    }
                    case 3 -> { // CC/LO: unsigned a < b -> not taken if compareUnsigned(a,b) >= 0
                        e.iload(LOCAL_TMP1); e.iload(LOCAL_TMP2);
                        e.invokeStatic("java/lang/Integer", "compareUnsigned", "(II)I");
                        e.branch(OP_IFGE, notTaken);
                    }
                    case 4 -> { e.iload(LOCAL_TMP1); e.iload(LOCAL_TMP2); e.op(OP_ISUB); e.branch(OP_IFGE, notTaken); } // MI
                    case 5 -> { e.iload(LOCAL_TMP1); e.iload(LOCAL_TMP2); e.op(OP_ISUB); e.branch(OP_IFLT, notTaken); } // PL
                    case 8 -> { // HI: unsigned a > b -> not taken if compareUnsigned <= 0
                        e.iload(LOCAL_TMP1); e.iload(LOCAL_TMP2);
                        e.invokeStatic("java/lang/Integer", "compareUnsigned", "(II)I");
                        e.branch(OP_IFLE, notTaken);
                    }
                    case 9 -> { // LS: unsigned a <= b -> not taken if compareUnsigned > 0
                        e.iload(LOCAL_TMP1); e.iload(LOCAL_TMP2);
                        e.invokeStatic("java/lang/Integer", "compareUnsigned", "(II)I");
                        e.branch(OP_IFGT, notTaken);
                    }
                    case 10 -> { e.iload(LOCAL_TMP1); e.iload(LOCAL_TMP2); e.branch(OP_IF_ICMPLT, notTaken); } // GE
                    case 11 -> { e.iload(LOCAL_TMP1); e.iload(LOCAL_TMP2); e.branch(OP_IF_ICMPGE, notTaken); } // LT
                    case 12 -> { e.iload(LOCAL_TMP1); e.iload(LOCAL_TMP2); e.branch(OP_IF_ICMPLE, notTaken); } // GT
                    case 13 -> { e.iload(LOCAL_TMP1); e.iload(LOCAL_TMP2); e.branch(OP_IF_ICMPGT, notTaken); } // LE
                    default -> throw new IllegalStateException("Unexpected lazy CMP cond: " + cond);
                }
                return;
            }
            if (state == LAZY_NZ) {
                e.iload(LOCAL_TMP1);
                switch (cond) {
                    case 0 -> e.branch(OP_IFNE, notTaken); // EQ
                    case 1 -> e.branch(OP_IFEQ, notTaken); // NE
                    case 4 -> e.branch(OP_IFGE, notTaken); // MI
                    case 5 -> e.branch(OP_IFLT, notTaken); // PL
                    default -> throw new IllegalStateException("Unexpected lazy NZ cond: " + cond);
                }
                return;
            }
            if (state == LAZY_CMN) {
                e.iload(LOCAL_TMP1); e.iload(LOCAL_TMP2); e.op(OP_IADD);
                switch (cond) {
                    case 0 -> e.branch(OP_IFNE, notTaken);
                    case 1 -> e.branch(OP_IFEQ, notTaken);
                    case 4 -> e.branch(OP_IFGE, notTaken);
                    case 5 -> e.branch(OP_IFLT, notTaken);
                    default -> throw new IllegalStateException("Unexpected lazy CMN cond: " + cond);
                }
            }
        }

        private void emitBranchIfNotCondMaterialized(int cond, Label notTaken) {
            switch (cond) {
                case 0 -> { e.aload(LOCAL_CPU); e.getField(CPU_CLASS, "z", "Z"); e.branch(OP_IFEQ, notTaken); }
                case 1 -> { e.aload(LOCAL_CPU); e.getField(CPU_CLASS, "z", "Z"); e.branch(OP_IFNE, notTaken); }
                case 2 -> { e.aload(LOCAL_CPU); e.getField(CPU_CLASS, "c", "Z"); e.branch(OP_IFEQ, notTaken); }
                case 3 -> { e.aload(LOCAL_CPU); e.getField(CPU_CLASS, "c", "Z"); e.branch(OP_IFNE, notTaken); }
                case 4 -> { e.aload(LOCAL_CPU); e.getField(CPU_CLASS, "n", "Z"); e.branch(OP_IFEQ, notTaken); }
                case 5 -> { e.aload(LOCAL_CPU); e.getField(CPU_CLASS, "n", "Z"); e.branch(OP_IFNE, notTaken); }
                case 6 -> { e.aload(LOCAL_CPU); e.getField(CPU_CLASS, "v", "Z"); e.branch(OP_IFEQ, notTaken); }
                case 7 -> { e.aload(LOCAL_CPU); e.getField(CPU_CLASS, "v", "Z"); e.branch(OP_IFNE, notTaken); }
                default -> {
                    e.aload(LOCAL_CPU); e.iconst(cond);
                    e.invokeVirtual(CPU_CLASS, "jitCond", "(I)Z");
                    e.branch(OP_IFEQ, notTaken);
                }
            }
        }

        /** Flushes pending C/V updates before an NZ-only op replaces lazyState with LAZY_NZ. */
        private void prepareLazyNz() {
            if (lazyState == LAZY_CMP || lazyState == LAZY_CMN) {
                flushLazyFlags();
            }
        }

        private void flushLazyFlags() {
            if (lazyState == LAZY_NONE) return;
            switch (lazyState) {
                case LAZY_CMP -> {
                    e.aload(LOCAL_CPU);
                    e.iload(LOCAL_TMP1);
                    e.iload(LOCAL_TMP2);
                    e.invokeVirtual(CPU_CLASS, "jitCmp", "(II)V");
                }
                case LAZY_CMN -> {
                    e.aload(LOCAL_CPU);
                    e.iload(LOCAL_TMP1);
                    e.iload(LOCAL_TMP2);
                    e.invokeVirtual(CPU_CLASS, "jitCmn", "(II)V");
                }
                case LAZY_NZ -> {
                    e.aload(LOCAL_CPU);
                    e.iload(LOCAL_TMP1);
                    e.invokeVirtual(CPU_CLASS, "jitNz", "(I)V");
                }
                default -> { }
            }
            lazyState = LAZY_NONE;
        }

        private void flushAllLocals() {
            for (int k = 0; k < localCount; k++) {
                if (localDirty[k]) {
                    e.aload(LOCAL_R);
                    e.iconst(localToReg[k]);
                    e.iload(FIRST_REG_LOCAL + k);
                    e.op(OP_IASTORE);
                    localDirty[k] = false;
                }
            }
        }

        private void reloadAllLocals() {
            for (int k = 0; k < localCount; k++) {
                e.aload(LOCAL_R);
                e.iconst(localToReg[k]);
                e.op(OP_IALOAD);
                e.istore(FIRST_REG_LOCAL + k);
                localDirty[k] = false;
            }
        }

        private void emitLoadReg(int reg, int curPc) {
            if (reg == 15) {
                e.iconst(curPc + 8);
                return;
            }
            int slot = regToLocal[reg];
            if (slot >= 0) {
                e.iload(slot);
            } else {
                e.aload(LOCAL_R); e.iconst(reg); e.op(OP_IALOAD);
            }
        }

        private void emitStoreRegFromStack(int reg) {
            int slot = regToLocal[reg];
            if (slot >= 0) {
                e.istore(slot);
                localDirty[slot - FIRST_REG_LOCAL] = true;
            } else {
                e.istore(LOCAL_TMP0);
                e.aload(LOCAL_R); e.iconst(reg); e.iload(LOCAL_TMP0); e.op(OP_IASTORE);
            }
        }

        private void emitStoreRegConst(int reg, int value) {
            int slot = regToLocal[reg];
            if (slot >= 0) {
                e.iconst(value);
                e.istore(slot);
                localDirty[slot - FIRST_REG_LOCAL] = true;
            } else {
                e.aload(LOCAL_R); e.iconst(reg); e.iconst(value); e.op(OP_IASTORE);
            }
        }

        private boolean emitArmInsn(int ins, int curPc) {
            int cond = ins >>> 28;
            if (cond == 15) return false;
            if (cond < 14) {
                // Conditional non-flag-setting ALU / LDR / STR fast path
                if (!canEmitUnconditional(ins)) return false;
                flushLazyFlags();
                Label skip = e.newLabel();
                emitBranchIfNotCondMaterialized(cond, skip);
                boolean[] dirtyBefore = localDirty.clone();
                emitUnconditional(ins, curPc);
                // If conditional body sets lazy flags or modifies locals, flush inside branch so merge state is uniform
                flushLazyFlags();
                for (int k = 0; k < localCount; k++) {
                    if (localDirty[k] && !dirtyBefore[k]) {
                        e.aload(LOCAL_R);
                        e.iconst(localToReg[k]);
                        e.iload(FIRST_REG_LOCAL + k);
                        e.op(OP_IASTORE);
                        localDirty[k] = false;
                    }
                }
                e.bindLabel(skip);
                return true;
            }
            if (!canEmitUnconditional(ins)) return false;
            return emitUnconditional(ins, curPc);
        }

        private static boolean canEmitUnconditional(int ins) {
            int group = (ins >>> 25) & 7;
            int rd = (ins >>> 12) & 15;
            if (group == 1) {
                int aluOp = (ins >>> 21) & 15;
                boolean s = (ins & (1 << 20)) != 0;
                if (!s && aluOp >= 8 && aluOp <= 11) return false; // MSR imm
                if (rd == 15 && !(s && aluOp >= 8 && aluOp <= 11)) return false;
                if (!s) return aluOp != 5 && aluOp != 6 && aluOp != 7;
                if (aluOp == 10 || aluOp == 11 || aluOp == 2 || aluOp == 4) return true;
                int rs = (ins >>> 8) & 15;
                if (rs == 0 && (aluOp == 0 || aluOp == 1 || aluOp == 8 || aluOp == 9
                        || aluOp == 12 || aluOp == 13 || aluOp == 14 || aluOp == 15)) {
                    return true;
                }
                return false;
            }
            if (group == 0) {
                if ((ins & 0x0fc000f0) == 0x00000090) { // MUL / MLA
                    int rn = (ins >>> 16) & 15;
                    return rn != 15;
                }
                if ((ins & 0x90) == 0x90) return false; // halfword/swp/long mul
                int aluOp = (ins >>> 21) & 15;
                boolean s = (ins & (1 << 20)) != 0;
                if (!s && aluOp >= 8 && aluOp <= 11) return false; // MRS/MSR/BX
                if (rd == 15 && !(s && aluOp >= 8 && aluOp <= 11)) return false;
                boolean shifted = (ins & 0xff0) != 0;
                if (shifted) {
                    if ((ins & 16) != 0) return false; // shift by register
                    int shiftKind = (ins >>> 5) & 3;
                    int shiftAmt = (ins >>> 7) & 31;
                    if (shiftKind == 3 && shiftAmt == 0) return false; // RRX
                    return !s && aluOp != 5 && aluOp != 6 && aluOp != 7;
                }
                if (!s) return aluOp != 5 && aluOp != 6 && aluOp != 7;
                return aluOp != 3 && aluOp != 5 && aluOp != 6 && aluOp != 7;
            }
            if (group == 2 && rd != 15) {
                // Pre/post-indexed immediate LDR/STR/LDRB/STRB (with or without writeback, not user-mode T-bit)
                boolean pre = (ins & (1 << 24)) != 0;
                boolean wb = (ins & (1 << 21)) != 0;
                if (!pre && wb) return false; // LDRT/STRT
                int rn = (ins >>> 16) & 15;
                if ((!pre || wb) && rn == 15) return false;
                return true;
            }
            if (group == 3 && rd != 15 && (ins & 16) == 0) {
                // Register-offset LDR/STR/LDRB/STRB (C array indexing arr[i]): pre/post, immediate shift (non-RRX)
                boolean pre = (ins & (1 << 24)) != 0;
                boolean wb = (ins & (1 << 21)) != 0;
                if (!pre && wb) return false; // LDRT/STRT
                int rn = (ins >>> 16) & 15;
                if ((!pre || wb) && rn == 15) return false;
                int shiftKind = (ins >>> 5) & 3;
                int shiftAmt = (ins >>> 7) & 31;
                if (shiftKind == 3 && shiftAmt == 0) return false; // RRX reads C
                return true;
            }
            return false;
        }

        private boolean emitUnconditional(int ins, int curPc) {
            int group = (ins >>> 25) & 7;
            int rn = (ins >>> 16) & 15;
            int rd = (ins >>> 12) & 15;

            if (group == 1) {
                int aluOp = (ins >>> 21) & 15;
                boolean s = (ins & (1 << 20)) != 0;
                int imm = Integer.rotateRight(ins & 255, ((ins >>> 8) & 15) * 2);
                if (!s) {
                    return emitAluImmNoFlags(aluOp, rn, rd, imm, curPc);
                }
                return emitAluImmFlags(aluOp, rn, rd, imm, curPc);
            }

            if (group == 0) {
                if ((ins & 0x0fc000f0) == 0x00000090) { // MUL / MLA (dst is rn!)
                    int rm = ins & 15;
                    int rs = (ins >>> 8) & 15;
                    boolean acc = (ins & (1 << 21)) != 0;
                    boolean s = (ins & (1 << 20)) != 0;
                    if (s) prepareLazyNz();
                    emitLoadReg(rm, curPc);
                    emitLoadReg(rs, curPc);
                    e.op(OP_IMUL);
                    if (acc) {
                        emitLoadReg(rd, curPc);
                        e.op(OP_IADD);
                    }
                    if (s) {
                        e.op(OP_DUP);
                        e.istore(LOCAL_TMP1);
                        lazyState = LAZY_NZ;
                    }
                    emitStoreRegFromStack(rn);
                    return true;
                }
                int aluOp = (ins >>> 21) & 15;
                boolean s = (ins & (1 << 20)) != 0;
                int rm = ins & 15;
                boolean shifted = (ins & 0xff0) != 0;
                if (!s) {
                    return emitAluRegNoFlags(aluOp, rn, rd, rm, shifted ? ins : 0, curPc);
                }
                return emitAluRegFlags(aluOp, rn, rd, rm, curPc);
            }

            if (group == 2 && rd != 15) {
                boolean pre = (ins & (1 << 24)) != 0;
                boolean up = (ins & (1 << 23)) != 0;
                boolean isByte = (ins & (1 << 22)) != 0;
                boolean wb = (ins & (1 << 21)) != 0;
                boolean load = (ins & (1 << 20)) != 0;
                int off = ins & 4095;
                int signedOff = up ? off : -off;

                emitLoadReg(rn, curPc);
                if (pre) {
                    if (signedOff != 0) {
                        e.iconst(signedOff);
                        e.op(OP_IADD);
                    }
                    e.istore(LOCAL_ADDR); // effective addr = next
                } else {
                    e.istore(LOCAL_ADDR); // effective addr = base
                }

                if (load) {
                    e.aload(LOCAL_CPU);
                    e.iload(LOCAL_ADDR);
                    e.invokeVirtual(CPU_CLASS, isByte ? "jitLdr8" : "jitLdr32", "(I)I");
                    emitStoreRegFromStack(rd);
                } else {
                    e.aload(LOCAL_CPU);
                    e.iload(LOCAL_ADDR);
                    emitLoadReg(rd, curPc);
                    e.invokeVirtual(CPU_CLASS, isByte ? "jitStr8" : "jitStr32", "(II)V");
                }

                if ((!pre || wb) && (!load || rd != rn)) {
                    if (pre) {
                        e.iload(LOCAL_ADDR);
                    } else {
                        e.iload(LOCAL_ADDR);
                        if (signedOff != 0) {
                            e.iconst(signedOff);
                            e.op(OP_IADD);
                        }
                    }
                    emitStoreRegFromStack(rn);
                }
                return true;
            }

            if (group == 3 && rd != 15 && (ins & 16) == 0) {
                boolean pre = (ins & (1 << 24)) != 0;
                boolean up = (ins & (1 << 23)) != 0;
                boolean isByte = (ins & (1 << 22)) != 0;
                boolean wb = (ins & (1 << 21)) != 0;
                boolean load = (ins & (1 << 20)) != 0;
                int rm = ins & 15;
                int shiftIns = (ins & 0xff0) != 0 ? ins : 0;

                if (pre) {
                    emitLoadReg(rn, curPc);
                    emitLoadShiftedReg(rm, shiftIns, curPc);
                    e.op(up ? OP_IADD : OP_ISUB);
                    e.istore(LOCAL_ADDR);
                } else {
                    emitLoadReg(rn, curPc);
                    e.istore(LOCAL_ADDR);
                }

                if (load) {
                    e.aload(LOCAL_CPU);
                    e.iload(LOCAL_ADDR);
                    e.invokeVirtual(CPU_CLASS, isByte ? "jitLdr8" : "jitLdr32", "(I)I");
                    if (!pre && rd != rn) {
                        // Compute post-index next BEFORE storing rd (in case rm == rd!)
                        e.istore(LOCAL_TMP0);
                        e.iload(LOCAL_ADDR);
                        emitLoadShiftedReg(rm, shiftIns, curPc);
                        e.op(up ? OP_IADD : OP_ISUB);
                        e.istore(LOCAL_ADDR);
                        e.iload(LOCAL_TMP0);
                        emitStoreRegFromStack(rd);
                        e.iload(LOCAL_ADDR);
                        emitStoreRegFromStack(rn);
                        return true;
                    }
                    emitStoreRegFromStack(rd);
                } else {
                    e.aload(LOCAL_CPU);
                    e.iload(LOCAL_ADDR);
                    emitLoadReg(rd, curPc);
                    e.invokeVirtual(CPU_CLASS, isByte ? "jitStr8" : "jitStr32", "(II)V");
                }

                if ((!pre || wb) && (!load || rd != rn)) {
                    if (pre) {
                        e.iload(LOCAL_ADDR);
                    } else {
                        e.iload(LOCAL_ADDR);
                        emitLoadShiftedReg(rm, shiftIns, curPc);
                        e.op(up ? OP_IADD : OP_ISUB);
                    }
                    emitStoreRegFromStack(rn);
                }
                return true;
            }
            return false;
        }

        private void emitLoadShiftedReg(int rm, int shiftIns, int curPc) {
            emitLoadReg(rm, curPc);
            if (shiftIns == 0) return;
            int shiftKind = (shiftIns >>> 5) & 3;
            int shiftAmt = (shiftIns >>> 7) & 31;
            if (shiftAmt == 0) {
                if (shiftKind == 0) return; // LSL #0
                if (shiftKind == 1) { e.op(OP_POP); e.iconst(0); return; } // LSR #32 -> 0
                if (shiftKind == 2) { e.iconst(31); e.op(OP_ISHR); return; } // ASR #32
                return;
            }
            switch (shiftKind) {
                case 0 -> { e.iconst(shiftAmt); e.op(OP_ISHL); }
                case 1 -> { e.iconst(shiftAmt); e.op(OP_IUSHR); }
                case 2 -> { e.iconst(shiftAmt); e.op(OP_ISHR); }
                case 3 -> {
                    e.iconst(shiftAmt);
                    e.invokeStatic("java/lang/Integer", "rotateRight", "(II)I");
                }
            }
        }

        private boolean emitAluImmNoFlags(int op, int rn, int rd, int imm, int curPc) {
            switch (op) {
                case 0 -> { emitLoadReg(rn, curPc); e.iconst(imm); e.op(OP_IAND); emitStoreRegFromStack(rd); return true; }
                case 1 -> { emitLoadReg(rn, curPc); e.iconst(imm); e.op(OP_IXOR); emitStoreRegFromStack(rd); return true; }
                case 2 -> { emitLoadReg(rn, curPc); e.iconst(imm); e.op(OP_ISUB); emitStoreRegFromStack(rd); return true; }
                case 3 -> { e.iconst(imm); emitLoadReg(rn, curPc); e.op(OP_ISUB); emitStoreRegFromStack(rd); return true; }
                case 4 -> { emitLoadReg(rn, curPc); e.iconst(imm); e.op(OP_IADD); emitStoreRegFromStack(rd); return true; }
                case 12 -> { emitLoadReg(rn, curPc); e.iconst(imm); e.op(OP_IOR); emitStoreRegFromStack(rd); return true; }
                case 13 -> { emitStoreRegConst(rd, imm); return true; }
                case 14 -> { emitLoadReg(rn, curPc); e.iconst(~imm); e.op(OP_IAND); emitStoreRegFromStack(rd); return true; }
                case 15 -> { emitStoreRegConst(rd, ~imm); return true; }
                default -> { return false; }
            }
        }

        private boolean emitAluImmFlags(int op, int rn, int rd, int imm, int curPc) {
            switch (op) {
                case 10 -> { // CMP rn, #imm
                    emitLoadReg(rn, curPc); e.istore(LOCAL_TMP1);
                    e.iconst(imm); e.istore(LOCAL_TMP2);
                    lazyState = LAZY_CMP;
                    return true;
                }
                case 11 -> { // CMN rn, #imm
                    emitLoadReg(rn, curPc); e.istore(LOCAL_TMP1);
                    e.iconst(imm); e.istore(LOCAL_TMP2);
                    lazyState = LAZY_CMN;
                    return true;
                }
                case 2 -> { // SUBS rd, rn, #imm
                    emitLoadReg(rn, curPc); e.istore(LOCAL_TMP1);
                    e.iconst(imm); e.istore(LOCAL_TMP2);
                    e.iload(LOCAL_TMP1); e.iconst(imm); e.op(OP_ISUB);
                    emitStoreRegFromStack(rd);
                    lazyState = LAZY_CMP;
                    return true;
                }
                case 4 -> { // ADDS rd, rn, #imm
                    emitLoadReg(rn, curPc); e.istore(LOCAL_TMP1);
                    e.iconst(imm); e.istore(LOCAL_TMP2);
                    e.iload(LOCAL_TMP1); e.iconst(imm); e.op(OP_IADD);
                    emitStoreRegFromStack(rd);
                    lazyState = LAZY_CMN;
                    return true;
                }
                case 0, 8 -> { // ANDS / TST (rot == 0 -> C preserved)
                    prepareLazyNz();
                    emitLoadReg(rn, curPc); e.iconst(imm); e.op(OP_IAND);
                    if (op == 0) { e.op(OP_DUP); emitStoreRegFromStack(rd); }
                    e.istore(LOCAL_TMP1);
                    lazyState = LAZY_NZ;
                    return true;
                }
                case 1, 9 -> { // EORS / TEQ (rot == 0 -> C preserved)
                    prepareLazyNz();
                    emitLoadReg(rn, curPc); e.iconst(imm); e.op(OP_IXOR);
                    if (op == 1) { e.op(OP_DUP); emitStoreRegFromStack(rd); }
                    e.istore(LOCAL_TMP1);
                    lazyState = LAZY_NZ;
                    return true;
                }
                case 12 -> { // ORRS
                    prepareLazyNz();
                    emitLoadReg(rn, curPc); e.iconst(imm); e.op(OP_IOR);
                    e.op(OP_DUP); emitStoreRegFromStack(rd);
                    e.istore(LOCAL_TMP1);
                    lazyState = LAZY_NZ;
                    return true;
                }
                case 13 -> { // MOVS
                    prepareLazyNz();
                    emitStoreRegConst(rd, imm);
                    e.iconst(imm); e.istore(LOCAL_TMP1);
                    lazyState = LAZY_NZ;
                    return true;
                }
                case 14 -> { // BICS
                    prepareLazyNz();
                    emitLoadReg(rn, curPc); e.iconst(~imm); e.op(OP_IAND);
                    e.op(OP_DUP); emitStoreRegFromStack(rd);
                    e.istore(LOCAL_TMP1);
                    lazyState = LAZY_NZ;
                    return true;
                }
                case 15 -> { // MVNS
                    prepareLazyNz();
                    emitStoreRegConst(rd, ~imm);
                    e.iconst(~imm); e.istore(LOCAL_TMP1);
                    lazyState = LAZY_NZ;
                    return true;
                }
                default -> { return false; }
            }
        }

        private boolean emitAluRegNoFlags(int op, int rn, int rd, int rm, int shiftIns, int curPc) {
            switch (op) {
                case 0 -> { emitLoadReg(rn, curPc); emitLoadShiftedReg(rm, shiftIns, curPc); e.op(OP_IAND); emitStoreRegFromStack(rd); return true; }
                case 1 -> { emitLoadReg(rn, curPc); emitLoadShiftedReg(rm, shiftIns, curPc); e.op(OP_IXOR); emitStoreRegFromStack(rd); return true; }
                case 2 -> { emitLoadReg(rn, curPc); emitLoadShiftedReg(rm, shiftIns, curPc); e.op(OP_ISUB); emitStoreRegFromStack(rd); return true; }
                case 3 -> { emitLoadShiftedReg(rm, shiftIns, curPc); emitLoadReg(rn, curPc); e.op(OP_ISUB); emitStoreRegFromStack(rd); return true; }
                case 4 -> { emitLoadReg(rn, curPc); emitLoadShiftedReg(rm, shiftIns, curPc); e.op(OP_IADD); emitStoreRegFromStack(rd); return true; }
                case 12 -> { emitLoadReg(rn, curPc); emitLoadShiftedReg(rm, shiftIns, curPc); e.op(OP_IOR); emitStoreRegFromStack(rd); return true; }
                case 13 -> { emitLoadShiftedReg(rm, shiftIns, curPc); emitStoreRegFromStack(rd); return true; }
                case 14 -> { emitLoadReg(rn, curPc); emitLoadShiftedReg(rm, shiftIns, curPc); e.iconst(-1); e.op(OP_IXOR); e.op(OP_IAND); emitStoreRegFromStack(rd); return true; }
                case 15 -> { emitLoadShiftedReg(rm, shiftIns, curPc); e.iconst(-1); e.op(OP_IXOR); emitStoreRegFromStack(rd); return true; }
                default -> { return false; }
            }
        }

        private boolean emitAluRegFlags(int op, int rn, int rd, int rm, int curPc) {
            switch (op) {
                case 10 -> { // CMP rn, rm
                    emitLoadReg(rn, curPc); e.istore(LOCAL_TMP1);
                    emitLoadReg(rm, curPc); e.istore(LOCAL_TMP2);
                    lazyState = LAZY_CMP;
                    return true;
                }
                case 11 -> { // CMN rn, rm
                    emitLoadReg(rn, curPc); e.istore(LOCAL_TMP1);
                    emitLoadReg(rm, curPc); e.istore(LOCAL_TMP2);
                    lazyState = LAZY_CMN;
                    return true;
                }
                case 2 -> { // SUBS rd, rn, rm
                    emitLoadReg(rn, curPc); e.istore(LOCAL_TMP1);
                    emitLoadReg(rm, curPc); e.istore(LOCAL_TMP2);
                    e.iload(LOCAL_TMP1); e.iload(LOCAL_TMP2); e.op(OP_ISUB);
                    emitStoreRegFromStack(rd);
                    lazyState = LAZY_CMP;
                    return true;
                }
                case 4 -> { // ADDS rd, rn, rm
                    emitLoadReg(rn, curPc); e.istore(LOCAL_TMP1);
                    emitLoadReg(rm, curPc); e.istore(LOCAL_TMP2);
                    e.iload(LOCAL_TMP1); e.iload(LOCAL_TMP2); e.op(OP_IADD);
                    emitStoreRegFromStack(rd);
                    lazyState = LAZY_CMN;
                    return true;
                }
                case 0, 8 -> {
                    prepareLazyNz();
                    emitLoadReg(rn, curPc); emitLoadReg(rm, curPc); e.op(OP_IAND);
                    if (op == 0) { e.op(OP_DUP); emitStoreRegFromStack(rd); }
                    e.istore(LOCAL_TMP1);
                    lazyState = LAZY_NZ;
                    return true;
                }
                case 1, 9 -> {
                    prepareLazyNz();
                    emitLoadReg(rn, curPc); emitLoadReg(rm, curPc); e.op(OP_IXOR);
                    if (op == 1) { e.op(OP_DUP); emitStoreRegFromStack(rd); }
                    e.istore(LOCAL_TMP1);
                    lazyState = LAZY_NZ;
                    return true;
                }
                case 12 -> {
                    prepareLazyNz();
                    emitLoadReg(rn, curPc); emitLoadReg(rm, curPc); e.op(OP_IOR);
                    e.op(OP_DUP); emitStoreRegFromStack(rd);
                    e.istore(LOCAL_TMP1);
                    lazyState = LAZY_NZ;
                    return true;
                }
                case 13 -> {
                    prepareLazyNz();
                    emitLoadReg(rm, curPc);
                    e.op(OP_DUP); emitStoreRegFromStack(rd);
                    e.istore(LOCAL_TMP1);
                    lazyState = LAZY_NZ;
                    return true;
                }
                case 14 -> {
                    prepareLazyNz();
                    emitLoadReg(rn, curPc); emitLoadReg(rm, curPc); e.iconst(-1); e.op(OP_IXOR); e.op(OP_IAND);
                    e.op(OP_DUP); emitStoreRegFromStack(rd);
                    e.istore(LOCAL_TMP1);
                    lazyState = LAZY_NZ;
                    return true;
                }
                case 15 -> {
                    prepareLazyNz();
                    emitLoadReg(rm, curPc); e.iconst(-1); e.op(OP_IXOR);
                    e.op(OP_DUP); emitStoreRegFromStack(rd);
                    e.istore(LOCAL_TMP1);
                    lazyState = LAZY_NZ;
                    return true;
                }
                default -> { return false; }
            }
        }
    }
}
