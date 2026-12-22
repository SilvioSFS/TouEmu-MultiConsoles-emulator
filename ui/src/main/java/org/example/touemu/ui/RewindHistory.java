package org.example.touemu.ui;

import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;

import java.util.ArrayDeque;

final class RewindHistory {
    static final int DEFAULT_MIB = 64;
    static final int FRAME_INTERVAL = 4;
    static final int LARGE_FRAME_INTERVAL = 12;
    static final int NEXTGEN_FRAME_INTERVAL = 30;

    private final ArrayDeque<byte[]> snapshots = new ArrayDeque<>();
    private long byteLimit;
    private long bytesUsed;
    private int activeInterval = FRAME_INTERVAL;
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

    static int intervalFor(Console console) {
        ConsoleType type = console.type();
        if (type == ConsoleType.GAMECUBE || type == ConsoleType.N3DS) {
            return NEXTGEN_FRAME_INTERVAL;
        }
        return type != null && type.experimental() ? LARGE_FRAME_INTERVAL : FRAME_INTERVAL;
    }

    int interval() {
        return activeInterval;
    }

    void beforeFrame(Console console) {
        if (byteLimit == 0 || framesUntilCapture-- > 0) {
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
        activeInterval = FRAME_INTERVAL;
        framesUntilCapture = 1;
    }

    private void trimTo(long limit) {
        while (bytesUsed > limit) {
            bytesUsed -= snapshots.removeFirst().length;
        }
    }
}
