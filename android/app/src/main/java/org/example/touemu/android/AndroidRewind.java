package org.example.touemu.android;

import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;

import java.util.ArrayDeque;

/** In-memory rewind ring buffer matching desktop RewindHistory with adaptive interval for DS/N64. */
final class AndroidRewind {
    static final int DEFAULT_MIB = 32;
    static final int FRAME_INTERVAL = 4;
    static final int LARGE_FRAME_INTERVAL = 12;

    private final ArrayDeque<byte[]> snapshots = new ArrayDeque<>();
    private long byteLimit;
    private long bytesUsed;
    private int activeInterval = FRAME_INTERVAL;
    private int framesUntilCapture = 1;

    AndroidRewind(int memoryMiB) {
        setLimit(memoryMiB);
    }

    void setLimit(int memoryMiB) {
        byteLimit = Math.max(0, memoryMiB) * 1024L * 1024L;
        if (byteLimit == 0) {
            clear();
        } else {
            trimTo(byteLimit);
        }
    }

    static int intervalFor(Console console) {
        ConsoleType type = console.type();
        return type == ConsoleType.NDS || type == ConsoleType.N64 ? LARGE_FRAME_INTERVAL : FRAME_INTERVAL;
    }

    int interval() {
        return activeInterval;
    }

    int count() {
        return snapshots.size();
    }

    void beforeFrame(Console console) {
        if (byteLimit == 0 || !console.supportsSnapshots() || framesUntilCapture-- > 0) {
            return;
        }
        activeInterval = intervalFor(console);
        framesUntilCapture = activeInterval - 1;
        byte[] snapshot = console.captureState();
        if (snapshot.length <= byteLimit) {
            trimTo(byteLimit - snapshot.length);
            snapshots.addLast(snapshot);
            bytesUsed += snapshot.length;
        }
    }

    boolean rewind(Console console) {
        if (!console.supportsSnapshots()) return false;
        byte[] snapshot = snapshots.pollLast();
        if (snapshot == null) return false;
        bytesUsed -= snapshot.length;
        console.restoreState(snapshot);
        framesUntilCapture = 0;
        return true;
    }

    void clear() {
        snapshots.clear();
        bytesUsed = 0;
        activeInterval = FRAME_INTERVAL;
        framesUntilCapture = 1;
    }

    private void trimTo(long limit) {
        while (bytesUsed > limit && !snapshots.isEmpty()) {
            bytesUsed -= snapshots.removeFirst().length;
        }
    }
}
