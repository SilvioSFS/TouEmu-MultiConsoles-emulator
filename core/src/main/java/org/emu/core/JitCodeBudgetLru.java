// SPDX-License-Identifier: MIT
package org.emu.core;

/**
 * Clean-room, zero-allocation O(1) intrusive LRU cache budget manager for dynamically compiled
 * JVM hidden-class JIT blocks (pure Java 17, Android-safe).
 *
 * <p>Replaces fixed block-count caps (such as 2048 classes where compiled counts never decrease)
 * with a configurable generated-code memory budget (default 96 MiB, configurable via
 * {@code -Dtouemu.jit.codeBudgetMiB}). When adding a newly compiled block exceeds the budget,
 * the coldest blocks are evicted from the tail, detaching all strong references so HotSpot can
 * unload their hidden classes from Metaspace and reclaim Code Cache entries.</p>
 */
public final class JitCodeBudgetLru<T> {
    public static final int DEFAULT_BUDGET_MIB = 96;
    public static final int MIN_BUDGET_MIB = 1;
    public static final int MAX_BUDGET_MIB = 512;
    public static final int DEFAULT_COMPILE_THRESHOLD = 32;
    /** Base Metaspace + HotSpot CodeCache overhead per hidden class (~8 KiB) plus ~4x bytecode expansion. */
    private static final int HIDDEN_CLASS_BASE_OVERHEAD_BYTES = 8192;
    private static final int BYTECODE_EXPANSION_FACTOR = 4;

    @FunctionalInterface
    public interface EvictCallback<T> {
        void onEvict(T payload);
    }

    /** Intrusive doubly-linked LRU node embedded directly inside each CachedBlock (zero GC churn). */
    public static final class Node<T> {
        final T payload;
        int footprintBytes;
        boolean inLru;
        Node<T> prev;
        Node<T> next;

        public Node(T payload) {
            this.payload = payload;
        }

        public boolean isInLru() {
            return inLru;
        }

        public int footprintBytes() {
            return footprintBytes;
        }
    }

    private long maxBytes;
    private long usedBytes;
    private int liveCount;
    private long evictedTotal;
    private Node<T> head; // Most recently used
    private Node<T> tail; // Least recently used

    public JitCodeBudgetLru() {
        this(resolveConfiguredBudgetBytes());
    }

    public JitCodeBudgetLru(long maxBytes) {
        this.maxBytes = Math.max(64L * 1024L, maxBytes);
    }

    public static long resolveConfiguredBudgetBytes() {
        String prop = System.getProperty("touemu.jit.codeBudgetMiB");
        int mib = DEFAULT_BUDGET_MIB;
        if (prop != null && !prop.isBlank()) {
            try {
                mib = Integer.parseInt(prop.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        mib = Math.max(MIN_BUDGET_MIB, Math.min(MAX_BUDGET_MIB, mib));
        return mib * 1024L * 1024L;
    }

    public static int resolveConfiguredCompileThreshold() {
        String prop = System.getProperty("touemu.jit.compileThreshold");
        int thresh = DEFAULT_COMPILE_THRESHOLD;
        if (prop != null && !prop.isBlank()) {
            try {
                thresh = Integer.parseInt(prop.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return Math.max(1, Math.min(4096, thresh));
    }

    /** Estimates Metaspace + HotSpot C2 CodeCache footprint for one hidden JIT class. */
    public static int estimateFootprintBytes(int classBytecodeLength) {
        int safeLen = Math.max(0, classBytecodeLength);
        return HIDDEN_CLASS_BASE_OVERHEAD_BYTES + safeLen * BYTECODE_EXPANSION_FACTOR;
    }

    public long maxBytes() { return maxBytes; }
    public long usedBytes() { return usedBytes; }
    public int liveCount() { return liveCount; }
    public long evictedTotal() { return evictedTotal; }

    /** Dynamically adjusts the code memory budget and immediately evicts coldest blocks if needed. */
    public void setMaxBytes(long newMaxBytes, EvictCallback<T> onEvict) {
        this.maxBytes = Math.max(64L * 1024L, newMaxBytes);
        evictWhileOverBudget(null, onEvict);
    }

    /** Marks an already-registered compiled block as most recently used in O(1) without allocation. */
    public void touch(Node<T> node) {
        if (node == null || !node.inLru || node == head) return;
        unlink(node);
        linkHead(node);
    }

    /**
     * Registers a compiled block at the MRU head and evicts coldest blocks from the tail until
     * total estimated generated-code memory fits strictly within {@link #maxBytes()}.
     */
    public void register(Node<T> node, int footprintBytes, EvictCallback<T> onEvict) {
        if (node == null) return;
        int bytes = Math.max(4096, footprintBytes);
        if (node.inLru) {
            usedBytes -= node.footprintBytes;
            unlink(node);
            liveCount--;
        }
        node.footprintBytes = bytes;
        node.inLru = true;
        linkHead(node);
        usedBytes += bytes;
        liveCount++;
        evictWhileOverBudget(node, onEvict);
    }

    /** Removes a compiled block (e.g. on page invalidation), decreasing liveCount and usedBytes. */
    public boolean remove(Node<T> node) {
        if (node == null || !node.inLru) return false;
        unlink(node);
        node.inLru = false;
        usedBytes = Math.max(0L, usedBytes - node.footprintBytes);
        node.footprintBytes = 0;
        liveCount = Math.max(0, liveCount - 1);
        return true;
    }

    /** Clears all entries, detaching references so HotSpot can unload every hidden class. */
    public void clear(EvictCallback<T> onClear) {
        Node<T> cur = head;
        head = null;
        tail = null;
        usedBytes = 0L;
        liveCount = 0;
        while (cur != null) {
            Node<T> next = cur.next;
            cur.prev = null;
            cur.next = null;
            cur.inLru = false;
            cur.footprintBytes = 0;
            if (onClear != null) {
                onClear.onEvict(cur.payload);
            }
            cur = next;
        }
    }

    public void resetCounters() {
        evictedTotal = 0L;
    }

    private void evictWhileOverBudget(Node<T> protect, EvictCallback<T> onEvict) {
        while (usedBytes > maxBytes && tail != null) {
            Node<T> victim = tail;
            if (victim == protect) {
                victim = victim.prev;
                if (victim == null) break;
            }
            unlink(victim);
            victim.inLru = false;
            usedBytes = Math.max(0L, usedBytes - victim.footprintBytes);
            victim.footprintBytes = 0;
            liveCount = Math.max(0, liveCount - 1);
            evictedTotal++;
            if (onEvict != null) {
                onEvict.onEvict(victim.payload);
            }
        }
    }

    private void linkHead(Node<T> node) {
        node.prev = null;
        node.next = head;
        if (head != null) {
            head.prev = node;
        } else {
            tail = node;
        }
        head = node;
    }

    private void unlink(Node<T> node) {
        Node<T> p = node.prev;
        Node<T> n = node.next;
        if (p != null) {
            p.next = n;
        } else {
            head = n;
        }
        if (n != null) {
            n.prev = p;
        } else {
            tail = p;
        }
        node.prev = null;
        node.next = null;
    }
}
