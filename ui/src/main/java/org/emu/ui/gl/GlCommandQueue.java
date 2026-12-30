// SPDX-License-Identifier: MIT
package org.emu.ui.gl;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * Clean-room lock-free Single-Producer Single-Consumer (SPSC) bounded ring queue for separating
 * emulated CPU execution from OpenGL command submission (Marco 5 dual-core GPU mode).
 *
 * <p>Uses acquire/release memory ordering on power-of-two head/tail indices with zero per-command
 * allocations and adaptive {@link LockSupport#parkNanos(long)} waiting (avoiding busy-spin CPU
 * waste on 4-core processors such as Intel Core i3-8100).</p>
 */
public final class GlCommandQueue {
    public static final int DEFAULT_CAPACITY = 256;
    public static final long DEFAULT_BACKPRESSURE_TIMEOUT_NANOS = 2_000_000_000L; // 2 s hard cap

    private final Runnable[] ring;
    private final int mask;
    private final AtomicLong producerIndex = new AtomicLong();
    private final AtomicLong consumerIndex = new AtomicLong();
    private final AtomicLong droppedOnTimeout = new AtomicLong();
    private long cachedHead;
    private long cachedTail;

    public GlCommandQueue() {
        this(DEFAULT_CAPACITY);
    }

    public GlCommandQueue(int capacityPowerOfTwo) {
        int cap = 16;
        while (cap < capacityPowerOfTwo && cap < (1 << 16)) {
            cap <<= 1;
        }
        this.ring = new Runnable[cap];
        this.mask = cap - 1;
    }

    public int capacity() {
        return ring.length;
    }

    /** Non-blocking SPSC offer; returns false if the ring is currently full. */
    public boolean offer(Runnable task) {
        if (task == null) return false;
        long tail = producerIndex.getPlain();
        long limit = tail - ring.length;
        if (cachedHead <= limit) {
            cachedHead = consumerIndex.getAcquire();
            if (cachedHead <= limit) {
                return false;
            }
        }
        ring[(int) (tail & mask)] = task;
        producerIndex.setRelease(tail + 1L);
        return true;
    }

    /**
     * Enqueues {@code task}, parking briefly via {@link LockSupport#parkNanos(long)} only if the
     * bounded queue is temporarily full, with a hard timeout so a wedged GPU thread can never
     * hang callers indefinitely.
     */
    public boolean offerWithBackpressure(Runnable task, Thread consumerThread) {
        return offerWithBackpressure(task, consumerThread, DEFAULT_BACKPRESSURE_TIMEOUT_NANOS);
    }

    public boolean offerWithBackpressure(Runnable task, Thread consumerThread, long timeoutNanos) {
        if (offer(task)) {
            return true;
        }
        long deadline = System.nanoTime() + Math.max(1_000_000L, timeoutNanos);
        int spins = 0;
        while (!offer(task)) {
            if (consumerThread != null) {
                LockSupport.unpark(consumerThread);
                if (!consumerThread.isAlive()) return false;
            }
            if (System.nanoTime() >= deadline) {
                droppedOnTimeout.incrementAndGet();
                return false;
            }
            if (++spins <= 4) {
                Thread.onSpinWait();
            } else {
                LockSupport.parkNanos(50_000L);
            }
        }
        return true;
    }

    public long droppedOnTimeoutCount() {
        return droppedOnTimeout.get();
    }

    /** Non-blocking SPSC poll on the consumer (GL) thread; returns null if empty. */
    public Runnable poll() {
        long head = consumerIndex.getPlain();
        if (head >= cachedTail) {
            cachedTail = producerIndex.getAcquire();
            if (head >= cachedTail) {
                return null;
            }
        }
        int idx = (int) (head & mask);
        Runnable task = ring[idx];
        ring[idx] = null;
        consumerIndex.setRelease(head + 1L);
        return task;
    }

    public boolean isEmpty() {
        return consumerIndex.getAcquire() >= producerIndex.getAcquire();
    }

    public int approxSize() {
        return (int) Math.max(0L, producerIndex.getAcquire() - consumerIndex.getAcquire());
    }
}
