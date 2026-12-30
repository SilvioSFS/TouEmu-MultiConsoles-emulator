// SPDX-License-Identifier: MIT
package org.emu.core;

import java.util.Arrays;

/**
 * Zero-allocation timestamped event scheduler (binary min-heap of primitive arrays)
 * designed for cycle-accurate and slice-based emulation cores without per-cycle polling.
 */
public final class EventScheduler {
    @FunctionalInterface
    public interface Handler {
        void onEvent(int eventId, long scheduledTimestamp);
    }

    private final long[] timestamps;
    private final int[] eventIds;
    private final int[] posById;
    private int size;

    public EventScheduler(int maxEventTypes) {
        int cap = Math.max(8, maxEventTypes);
        this.timestamps = new long[cap];
        this.eventIds = new int[cap];
        this.posById = new int[cap];
        Arrays.fill(posById, -1);
    }

    public void clear() {
        for (int i = 0; i < size; i++) {
            posById[eventIds[i]] = -1;
        }
        size = 0;
    }

    public int size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    public boolean isScheduled(int eventId) {
        return eventId >= 0 && eventId < posById.length && posById[eventId] >= 0;
    }

    /** Schedules or reschedules an event at an absolute timestamp (in cycles or ticks). */
    public void schedule(int eventId, long timestamp) {
        int idx = posById[eventId];
        if (idx >= 0) {
            long prev = timestamps[idx];
            timestamps[idx] = timestamp;
            if (timestamp < prev) siftUp(idx);
            else if (timestamp > prev) siftDown(idx);
            return;
        }
        idx = size++;
        timestamps[idx] = timestamp;
        eventIds[idx] = eventId;
        posById[eventId] = idx;
        siftUp(idx);
    }

    /** Cancels a scheduled event if present. */
    public void cancel(int eventId) {
        if (eventId < 0 || eventId >= posById.length) return;
        int idx = posById[eventId];
        if (idx < 0) return;
        posById[eventId] = -1;
        size--;
        if (idx < size) {
            long movedTs = timestamps[size];
            int movedId = eventIds[size];
            timestamps[idx] = movedTs;
            eventIds[idx] = movedId;
            posById[movedId] = idx;
            siftUp(idx);
            siftDown(posById[movedId]);
        }
    }

    /** Returns the earliest scheduled timestamp, or {@link Long#MAX_VALUE} when empty. */
    public long nextTimestamp() {
        return size == 0 ? Long.MAX_VALUE : timestamps[0];
    }

    /** Returns how many cycles remain until the next event (clamped to {@code [0, maxSlice]}). */
    public long cyclesUntilNext(long currentCycle, long maxSlice) {
        if (size == 0) return maxSlice;
        long delta = timestamps[0] - currentCycle;
        if (delta <= 0L) return 0L;
        return Math.min(delta, maxSlice);
    }

    /** Dispatches every event whose timestamp is {@code <= currentCycle} in chronological order. */
    public int dispatchDue(long currentCycle, Handler handler) {
        int dispatched = 0;
        while (size > 0 && timestamps[0] <= currentCycle) {
            int id = eventIds[0];
            long ts = timestamps[0];
            posById[id] = -1;
            size--;
            if (size > 0) {
                timestamps[0] = timestamps[size];
                eventIds[0] = eventIds[size];
                posById[eventIds[0]] = 0;
                siftDown(0);
            }
            dispatched++;
            handler.onEvent(id, ts);
        }
        return dispatched;
    }

    private void siftUp(int idx) {
        long ts = timestamps[idx];
        int id = eventIds[idx];
        while (idx > 0) {
            int parent = (idx - 1) >>> 1;
            if (timestamps[parent] <= ts) break;
            timestamps[idx] = timestamps[parent];
            eventIds[idx] = eventIds[parent];
            posById[eventIds[idx]] = idx;
            idx = parent;
        }
        timestamps[idx] = ts;
        eventIds[idx] = id;
        posById[id] = idx;
    }

    private void siftDown(int idx) {
        long ts = timestamps[idx];
        int id = eventIds[idx];
        int half = size >>> 1;
        while (idx < half) {
            int child = (idx << 1) + 1;
            int right = child + 1;
            if (right < size && timestamps[right] < timestamps[child]) {
                child = right;
            }
            if (ts <= timestamps[child]) break;
            timestamps[idx] = timestamps[child];
            eventIds[idx] = eventIds[child];
            posById[eventIds[idx]] = idx;
            idx = child;
        }
        timestamps[idx] = ts;
        eventIds[idx] = id;
        posById[id] = idx;
    }
}
