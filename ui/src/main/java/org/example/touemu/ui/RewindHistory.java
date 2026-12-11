package org.example.touemu.ui;

import org.example.touemu.core.Console;

import java.util.ArrayDeque;

final class RewindHistory {
    static final int DEFAULT_MIB = 64;
    static final int FRAME_INTERVAL = 4;

    private final ArrayDeque<byte[]> snapshots = new ArrayDeque<>();
    private long byteLimit;
    private long bytesUsed;
    private int framesUntilCapture = 1; // Capture only after the first frame has been drawn.

    RewindHistory(int memoryMiB) {
        setLimit(memoryMiB);
    }

    void setLimit(int memoryMiB) {
        byteLimit = memoryMiB * 1024L * 1024;
        if (byteLimit == 0) {
            clear();
        } else {
            trimTo(byteLimit);
        }
    }

    void beforeFrame(Console console) {
        if (byteLimit == 0 || framesUntilCapture-- > 0) {
            return;
        }
        framesUntilCapture = FRAME_INTERVAL - 1;
        byte[] snapshot = console.captureState();
        if (snapshot.length <= byteLimit) {
            trimTo(byteLimit - snapshot.length);
            snapshots.addLast(snapshot);
            bytesUsed += snapshot.length;
        }
    }

    boolean rewind(Console console) {
        byte[] snapshot = snapshots.pollLast();
        if (snapshot == null) {
            return false;
        }
        bytesUsed -= snapshot.length;
        console.restoreState(snapshot);
        framesUntilCapture = 0;
        return true;
    }

    void clear() {
        snapshots.clear();
        bytesUsed = 0;
        framesUntilCapture = 1;
    }

    private void trimTo(long limit) {
        while (bytesUsed > limit) {
            bytesUsed -= snapshots.removeFirst().length;
        }
    }
}
