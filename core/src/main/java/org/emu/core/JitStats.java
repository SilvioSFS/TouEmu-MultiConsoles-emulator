package org.emu.core;

/**
 * Zero-allocation telemetry counters for basic-block caches, dynamic recompilers (JIT),
 * direct block linking, idle-loop skipping, and page/overlay invalidation efficiency.
 * Pure Java 17 (Android-compatible).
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
            long suppressedOverlayInvalidations
    ) {
        public double hitRatePercent() {
            long total = cacheHits + cacheMisses;
            return total == 0L ? 0.0 : (cacheHits * 100.0) / total;
        }

        public double linkedJumpSharePercent() {
            return cacheHits == 0L ? 0.0 : (linkedJumps * 100.0) / cacheHits;
        }

        public String formatSummary() {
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

    public void recordHit() { cacheHits++; }
    public void recordLinkedHit() { cacheHits++; linkedJumps++; }
    public void recordLinkedHits(long count) {
        if (count > 0L) {
            cacheHits += count;
            linkedJumps += count;
        }
    }
    public void recordMiss() { cacheMisses++; }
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
    }

    public Snapshot snapshot(int compiledBlocks, long jitExecutions, long interpExecutions,
                             CodePageInvalidator invalidator) {
        long inv = invalidator != null ? invalidator.invalidationCount() : 0L;
        long sup = invalidator != null ? invalidator.suppressedOverlayInvalidations() : 0L;
        return new Snapshot(cacheHits, cacheMisses, linkedJumps, compiledBlocks,
                jitExecutions, interpExecutions, idleSkips, idleCyclesSaved, inv, sup);
    }
}
