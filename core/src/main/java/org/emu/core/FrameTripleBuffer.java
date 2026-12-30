// SPDX-License-Identifier: MIT
package org.emu.core;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lock-free triple buffer for ARGB8888 video frames between a single producer (emulation thread)
 * and a single consumer (render / UI thread). Eliminates per-frame array allocations, tearing,
 * and lock contention.
 *
 * State packing in {@link #sharedState}:
 * - bits 0..1: index (0..2) of the latest published ready slot
 * - bit  2:    dirty flag (1 if a newer frame was published since the last consumer acquire)
 */
public final class FrameTripleBuffer {
    private static final int DIRTY_BIT = 4;

    public static final class Slot {
        public int[] pixels;
        public int width;
        public int height;
        public ConsoleType consoleType;
        public int fps;
        public boolean rumbleActive;
        public long sequence;

        void ensureSize(int w, int h) {
            int needed = w * h;
            if (pixels == null || pixels.length != needed) {
                pixels = new int[needed];
            }
            width = w;
            height = h;
        }
    }

    private final Slot[] slots = {new Slot(), new Slot(), new Slot()};
    private final AtomicInteger sharedState = new AtomicInteger(1); // middle slot starts at 1, clean
    private int producerSlot = 0;
    private int consumerSlot = 2;
    private long nextSequence = 1;

    /** Returns the producer's private writable slot, resizing its backing array only when dimensions change. */
    public Slot beginWrite(int width, int height) {
        Slot slot = slots[producerSlot];
        slot.ensureSize(width, height);
        return slot;
    }

    /**
     * Publishes the producer's filled slot atomically and switches the producer to the previously
     * idle middle slot. Never blocks.
     */
    public void publish(ConsoleType type, int fps, boolean rumbleActive) {
        Slot slot = slots[producerSlot];
        slot.consoleType = type;
        slot.fps = fps;
        slot.rumbleActive = rumbleActive;
        slot.sequence = nextSequence++;
        int prev = sharedState.getAndSet(producerSlot | DIRTY_BIT);
        producerSlot = prev & 3;
    }

    /**
     * Acquires the most recently published frame for the consumer if one is available.
     * Returns the consumer's private readable slot (updated if a newer frame was published),
     * or null if no frame has ever been published yet. Never blocks.
     */
    public Slot acquire() {
        int cur = sharedState.get();
        if ((cur & DIRTY_BIT) != 0) {
            // Atomically exchange consumerSlot with the latest published slot and clear dirty bit.
            while (true) {
                if ((cur & DIRTY_BIT) == 0) break;
                int latest = cur & 3;
                if (sharedState.compareAndSet(cur, consumerSlot)) {
                    consumerSlot = latest;
                    break;
                }
                cur = sharedState.get();
            }
        }
        Slot slot = slots[consumerSlot];
        return slot.sequence > 0 ? slot : null;
    }

    /** Returns true if a new frame has been published since the consumer last called {@link #acquire()}. */
    public boolean hasNewFrame() {
        return (sharedState.get() & DIRTY_BIT) != 0;
    }

    /** Resets all metadata while keeping backing pixel arrays warm to avoid GC churn. */
    public void clear() {
        for (Slot s : slots) {
            s.sequence = 0;
            s.fps = 0;
            s.rumbleActive = false;
        }
        nextSequence = 1;
        sharedState.set(1);
        producerSlot = 0;
        consumerSlot = 2;
    }
}
