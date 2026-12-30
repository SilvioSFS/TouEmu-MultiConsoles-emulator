// SPDX-License-Identifier: MIT
package org.emu.core;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Clean-room cross-frame geometry cache with optional low-priority worker-thread vertex decoding
 * (pure Java 17, Android-compatible, zero LWJGL dependency).
 *
 * <p>Static world/map vertex streams and display lists are hashed via {@link FastHash} so repeated
 * draws across frames reuse pre-decoded float vertex buffers without repeating CPU vertex decoding.</p>
 */
public final class GeometryCache implements AutoCloseable {
    public record Entry(long key, float[] vertices, int vertexCount, int floatsPerVertex) {}

    private record AsyncDecodeJob(long key, int floatsPerVertex, Supplier<Entry> decoder) {}

    private final int maxEntries;
    private final Map<Long, Entry> cache;
    private final ArrayBlockingQueue<AsyncDecodeJob> decodeQueue;
    private final Thread worker;
    private volatile boolean closed;

    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong asyncDecoded = new AtomicLong();

    public GeometryCache(int maxEntries, boolean enableAsyncWorker) {
        this.maxEntries = Math.max(16, maxEntries);
        this.cache = new LinkedHashMap<>(this.maxEntries * 2, 0.75f, true);
        if (enableAsyncWorker) {
            this.decodeQueue = new ArrayBlockingQueue<>(32);
            this.worker = new Thread(this::workerLoop, "TouEmu-Geom-Worker");
            this.worker.setDaemon(true);
            this.worker.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 2));
            this.worker.start();
        } else {
            this.decodeQueue = null;
            this.worker = null;
        }
    }

    /** Computes a fast 64-bit key over raw vertex/display-list bytes plus format metadata. */
    public static long computeKey(byte[] rawBytes, int offset, int length, long formatSeed) {
        if (rawBytes == null || length <= 0 || offset < 0 || offset >= rawBytes.length) {
            return FastHash.mix64(formatSeed);
        }
        int safeLen = Math.min(length, rawBytes.length - offset);
        return FastHash.hashBytes64(rawBytes, offset, safeLen, formatSeed);
    }

    /** Looks up a previously decoded geometry mesh (thread-safe, O(1)). */
    public Entry get(long key) {
        synchronized (cache) {
            Entry e = cache.get(key);
            if (e != null) {
                hits.incrementAndGet();
                return e;
            }
        }
        misses.incrementAndGet();
        return null;
    }

    /** Stores a decoded mesh in the LRU cache, evicting the least-recently-used entry if full. */
    public void put(Entry entry) {
        if (entry == null) return;
        synchronized (cache) {
            cache.put(entry.key(), entry);
            while (cache.size() > maxEntries) {
                Iterator<Long> it = cache.keySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                } else {
                    break;
                }
            }
        }
    }

    /**
     * Submits a vertex-decoding task to the low-priority worker thread so upcoming world chunks
     * are pre-decoded ahead of draw time without blocking the emulation thread.
     */
    public boolean decodeAsync(long key, int floatsPerVertex, Supplier<Entry> decoder) {
        if (closed || decodeQueue == null || decoder == null) return false;
        synchronized (cache) {
            if (cache.containsKey(key)) return true;
        }
        return decodeQueue.offer(new AsyncDecodeJob(key, floatsPerVertex, decoder));
    }

    public void clear() {
        synchronized (cache) {
            cache.clear();
        }
    }

    public int size() {
        synchronized (cache) {
            return cache.size();
        }
    }

    public long hits() { return hits.get(); }
    public long misses() { return misses.get(); }
    public long asyncDecoded() { return asyncDecoded.get(); }

    private void workerLoop() {
        while (!closed) {
            AsyncDecodeJob job;
            try {
                job = decodeQueue.take();
            } catch (InterruptedException e) {
                if (closed) return;
                continue;
            }
            if (closed || job == null) return;
            synchronized (cache) {
                if (cache.containsKey(job.key())) continue;
            }
            try {
                Entry decoded = job.decoder().get();
                if (decoded != null) {
                    put(decoded);
                    asyncDecoded.incrementAndGet();
                }
            } catch (RuntimeException ignored) { }
        }
    }

    @Override
    public void close() {
        closed = true;
        if (worker != null) {
            worker.interrupt();
        }
        if (decodeQueue != null) {
            decodeQueue.clear();
        }
        clear();
    }
}
