// SPDX-License-Identifier: MIT
package org.emu.core;

/**
 * Zero-allocation telemetry counters for basic-block caches, dynamic recompilers (JIT),
 * direct block linking, idle-loop skipping, code-budget LRU eviction, async background compilation,
 * and page/overlay invalidation efficiency. Pure Java 17 (Android-compatible).
 */
public final class JitStats {
    public record Snapshot(
            long cacheHits,
            long cacheMisses,
            long linkedJumps,
            int compiledBlocks,
            long jitExecutions,
            long interpExecutions,
            long idleSkips,
            long idleCyclesSaved,
            long pageInvalidations,
            long suppressedOverlayInvalidations,
            long evictedBlocks,
            long cacheCollisions,
            long codeBudgetUsedBytes,
            long codeBudgetMaxBytes,
            long asyncQueuedCompiles,
            long asyncDroppedCompiles,
            long asyncCompletedCompiles,
            long superblocksCompiled,
            long totalCompileNanos,
            long pendingCompiles,
            long jitInstructions,
            long interpInstructions
    ) {
        /** Backwards-compatible constructor for consoles not using code-budget LRU/async metrics. */
        public Snapshot(
                long cacheHits,
                long cacheMisses,
                long linkedJumps,
                int compiledBlocks,
                long jitExecutions,
                long interpExecutions,
                long idleSkips,
                long idleCyclesSaved,
                long pageInvalidations,
                long suppressedOverlayInvalidations
        ) {
            this(cacheHits, cacheMisses, linkedJumps, compiledBlocks, jitExecutions, interpExecutions,
                    idleSkips, idleCyclesSaved, pageInvalidations, suppressedOverlayInvalidations,
                    0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);
        }

        /** Backwards-compatible 19-arg constructor. */
        public Snapshot(
                long cacheHits, long cacheMisses, long linkedJumps, int compiledBlocks,
                long jitExecutions, long interpExecutions, long idleSkips, long idleCyclesSaved,
                long pageInvalidations, long suppressedOverlayInvalidations,
                long evictedBlocks, long cacheCollisions, long codeBudgetUsedBytes, long codeBudgetMaxBytes,
                long asyncQueuedCompiles, long asyncDroppedCompiles, long asyncCompletedCompiles,
                long superblocksCompiled, long totalCompileNanos
        ) {
            this(cacheHits, cacheMisses, linkedJumps, compiledBlocks, jitExecutions, interpExecutions,
                    idleSkips, idleCyclesSaved, pageInvalidations, suppressedOverlayInvalidations,
                    evictedBlocks, cacheCollisions, codeBudgetUsedBytes, codeBudgetMaxBytes,
                    asyncQueuedCompiles, asyncDroppedCompiles, asyncCompletedCompiles,
                    superblocksCompiled, totalCompileNanos, 0L, 0L, 0L);
        }

        public double jitSharePercent() {
            long totalInsns = jitInstructions + interpInstructions;
            if (totalInsns > 0L) {
                return (jitInstructions * 100.0) / totalInsns;
            }
            long totalExec = jitExecutions + interpExecutions;
            return totalExec == 0L ? 0.0 : (jitExecutions * 100.0) / totalExec;
        }

        public double hitRatePercent() {
            long total = cacheHits + cacheMisses;
            return total == 0L ? 0.0 : (cacheHits * 100.0) / total;
        }

        public double linkedJumpSharePercent() {
            return cacheHits == 0L ? 0.0 : (linkedJumps * 100.0) / cacheHits;
        }

        public double codeBudgetUsedMiB() {
            return codeBudgetUsedBytes / (1024.0 * 1024.0);
        }

        public double codeBudgetMaxMiB() {
            return codeBudgetMaxBytes / (1024.0 * 1024.0);
        }

        public String formatSummary() {
            if (codeBudgetMaxBytes > 0L) {
                return String.format(java.util.Locale.ROOT,
                        "hit=%.1f%% (%d/%d), links=%d (%.1f%%), compiled=%d (evict=%d, col=%d, super=%d, budget=%.2f/%.0f MiB, async=%d/%d drop=%d), jitExec=%d, idleSkips=%d (%d cyc), inv=%d (sup=%d)",
                        hitRatePercent(), cacheHits, cacheHits + cacheMisses,
                        linkedJumps, linkedJumpSharePercent(),
                        compiledBlocks, evictedBlocks, cacheCollisions, superblocksCompiled,
                        codeBudgetUsedMiB(), codeBudgetMaxMiB(),
                        asyncCompletedCompiles, asyncQueuedCompiles, asyncDroppedCompiles,
                        jitExecutions, idleSkips, idleCyclesSaved,
                        pageInvalidations, suppressedOverlayInvalidations);
            }
            return String.format(java.util.Locale.ROOT,
                    "hit=%.1f%% (%d/%d), links=%d (%.1f%%), compiled=%d, jitExec=%d, idleSkips=%d (%d cyc), inv=%d (suppressed=%d)",
                    hitRatePercent(), cacheHits, cacheHits + cacheMisses,
                    linkedJumps, linkedJumpSharePercent(),
                    compiledBlocks, jitExecutions,
                    idleSkips, idleCyclesSaved,
                    pageInvalidations, suppressedOverlayInvalidations);
        }
    }

    private long cacheHits;
    private long cacheMisses;
    private long linkedJumps;
    private long idleSkips;
    private long idleCyclesSaved;
    private long cacheCollisions;
    private long asyncQueuedCompiles;
    private long asyncDroppedCompiles;
    private long asyncCompletedCompiles;
    private long superblocksCompiled;
    private long totalCompileNanos;
    private long jitInstructions;
    private long interpInstructions;

    public void recordHit() { cacheHits++; }
    public void recordJitInstructions(long count) { if (count > 0L) jitInstructions += count; }
    public void recordInterpInstructions(long count) { if (count > 0L) interpInstructions += count; }
    public void recordLinkedHit() { cacheHits++; linkedJumps++; }
    public void recordLinkedHits(long count) {
        if (count > 0L) {
            cacheHits += count;
            linkedJumps += count;
        }
    }
    public void recordMiss() { cacheMisses++; }
    public void recordCollision() { cacheCollisions++; }
    public void recordAsyncQueued() { asyncQueuedCompiles++; }
    public void recordAsyncDropped() { asyncDroppedCompiles++; }
    public void recordCompileCompleted(boolean superblock, long nanos) {
        asyncCompletedCompiles++;
        if (superblock) superblocksCompiled++;
        if (nanos > 0L) totalCompileNanos += nanos;
    }
    public void recordIdleSkip(int cyclesSaved) {
        if (cyclesSaved > 0) {
            idleSkips++;
            idleCyclesSaved += cyclesSaved;
        }
    }

    public long cacheHits() { return cacheHits; }
    public long cacheMisses() { return cacheMisses; }
    public long linkedJumps() { return linkedJumps; }
    public long idleSkips() { return idleSkips; }
    public long idleCyclesSaved() { return idleCyclesSaved; }
    public long cacheCollisions() { return cacheCollisions; }
    public long asyncQueuedCompiles() { return asyncQueuedCompiles; }
    public long asyncDroppedCompiles() { return asyncDroppedCompiles; }
    public long asyncCompletedCompiles() { return asyncCompletedCompiles; }
    public long superblocksCompiled() { return superblocksCompiled; }
    public long totalCompileNanos() { return totalCompileNanos; }

    public double hitRatePercent() {
        long total = cacheHits + cacheMisses;
        return total == 0L ? 0.0 : (cacheHits * 100.0) / total;
    }

    public void reset() {
        cacheHits = 0L;
        cacheMisses = 0L;
        linkedJumps = 0L;
        idleSkips = 0L;
        idleCyclesSaved = 0L;
        cacheCollisions = 0L;
        asyncQueuedCompiles = 0L;
        asyncDroppedCompiles = 0L;
        asyncCompletedCompiles = 0L;
        superblocksCompiled = 0L;
        totalCompileNanos = 0L;
        jitInstructions = 0L;
        interpInstructions = 0L;
    }

    public Snapshot snapshot(int compiledBlocks, long jitExecutions, long interpExecutions,
                             CodePageInvalidator invalidator) {
        long inv = invalidator != null ? invalidator.invalidationCount() : 0L;
        long sup = invalidator != null ? invalidator.suppressedOverlayInvalidations() : 0L;
        return new Snapshot(cacheHits, cacheMisses, linkedJumps, compiledBlocks,
                jitExecutions, interpExecutions, idleSkips, idleCyclesSaved, inv, sup);
    }

    public Snapshot snapshot(int compiledBlocks, long jitExecutions, long interpExecutions,
                             CodePageInvalidator invalidator,
                             long evictedBlocks, long codeBudgetUsedBytes, long codeBudgetMaxBytes) {
        return snapshot(compiledBlocks, jitExecutions, interpExecutions, invalidator,
                evictedBlocks, codeBudgetUsedBytes, codeBudgetMaxBytes, 0L);
    }

    public Snapshot snapshot(int compiledBlocks, long jitExecutions, long interpExecutions,
                             CodePageInvalidator invalidator,
                             long evictedBlocks, long codeBudgetUsedBytes, long codeBudgetMaxBytes,
                             long pendingCompiles) {
        long inv = invalidator != null ? invalidator.invalidationCount() : 0L;
        long sup = invalidator != null ? invalidator.suppressedOverlayInvalidations() : 0L;
        return new Snapshot(cacheHits, cacheMisses, linkedJumps, compiledBlocks,
                jitExecutions, interpExecutions, idleSkips, idleCyclesSaved, inv, sup,
                evictedBlocks, cacheCollisions, codeBudgetUsedBytes, codeBudgetMaxBytes,
                asyncQueuedCompiles, asyncDroppedCompiles, asyncCompletedCompiles,
                superblocksCompiled, totalCompileNanos, Math.max(0L, pendingCompiles),
                jitInstructions, interpInstructions);
    }
}
