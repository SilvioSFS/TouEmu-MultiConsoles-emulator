package org.example.touemu.nds;

import org.example.touemu.core.StateCodec;

import java.util.Arrays;

/** ARM946E-S main RAM cache. Four ways, 32-byte lines, round-robin replacement. */
final class Arm9Cache {
    private final byte[] ram;
    private final byte[] lines;
    private final int[] tag;
    private final boolean[] dirty;
    private final int[] next;
    private final int mask;
    // Approximate non-sequential latency plus a 16 halfword burst, in ARM9 clocks.
    private static final int LINE_CLOCKS = 2 * (5 + 16);
    int stalls;

    Arm9Cache(byte[] ram, int capacity) {
        this.ram = ram;
        lines = new byte[capacity];
        tag = new int[capacity / 32];
        dirty = new boolean[tag.length];
        next = new int[tag.length / 4];
        mask = next.length - 1;
        clear();
    }

    void clear() {
        Arrays.fill(tag, -1);
        Arrays.fill(dirty, false);
        Arrays.fill(next, 0);
    }

    private int find(int address) {
        int first = ((address >>> 5) & mask) << 2;
        int base = address & ~31;
        if (tag[first] == base) return first;
        if (tag[first + 1] == base) return first + 1;
        if (tag[first + 2] == base) return first + 2;
        if (tag[first + 3] == base) return first + 3;
        return -1;
    }

    int read(int address, int size) {
        int line = find(address);
        if (line < 0) {
            stalls += LINE_CLOCKS;
            int set = address >>> 5 & mask;
            line = set * 4 + (next[set]++ & 3);
            clean(line);
            tag[line] = address & ~31;
            System.arraycopy(ram, tag[line] & (ram.length - 1), lines, line * 32, 32);
        }
        return DsMemory.get(lines, line * 32 + (address & 31), size);
    }

    boolean write(int address, int size, int value, boolean writeBack) {
        int line = find(address);
        if (line < 0) return false; // A write miss bypasses the cache.
        DsMemory.put(lines, line * 32 + (address & 31), size, value);
        dirty[line] |= writeBack;
        return writeBack;
    }

    void maintain(int operation, int value) {
        int selector = operation & 7;
        boolean clean = (operation & 0x80) != 0;
        boolean invalidate = (operation & 0x80) == 0 || (operation & 0xf0) == 0xe0;
        if (selector == 0) {
            if (clean) for (int i = 0; i < tag.length; i++) clean(i);
            if (invalidate) clear();
        } else if (selector <= 2) {
            int line = selector == 1 ? find(value) : (value >>> 5 & mask) * 4 + (value >>> 30);
            if (line < 0) return;
            if (clean) clean(line);
            if (invalidate) {
                tag[line] = -1;
                dirty[line] = false;
            }
        }
    }

    private void clean(int line) {
        if (dirty[line]) {
            stalls += LINE_CLOCKS;
            System.arraycopy(lines, line * 32, ram, tag[line] & (ram.length - 1), 32);
            dirty[line] = false;
        }
    }

    void saveState(StateCodec.Writer out) {
        out.writeSparseBytes(lines);
        out.writeInts(tag);
        out.writeBooleans(dirty);
        out.writeInts(next);
        out.writeInt(stalls);
    }

    void loadState(StateCodec.Reader in) {
        in.readSparseBytes(lines);
        in.readInts(tag);
        in.readBooleans(dirty);
        in.readInts(next);
        stalls = in.readInt();
    }
}
