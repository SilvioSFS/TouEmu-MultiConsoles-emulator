package org.example.touemu.nds;

import org.example.touemu.core.CodePageInvalidator;
import org.example.touemu.core.StateCodec;

import java.util.Arrays;

/** ARM946E-S main RAM cache. Four ways, 32-byte lines, round-robin replacement. */
final class Arm9Cache {
    private final byte[] ram;
    private final CodePageInvalidator invalidator;
    private final byte[] lines;
    private final int[] tag;
    private final boolean[] dirty;
    private final int[] next;
    private final int mask;
    // Approximate non-sequential latency plus a 16 halfword burst, in ARM9 clocks.
    private static final int LINE_CLOCKS = 2 * (5 + 16);
    private int lastBase = -1;
    private int lastLineOffset;
    int stalls;

    Arm9Cache(byte[] ram, int capacity) {
        this(ram, capacity, null);
    }

    Arm9Cache(byte[] ram, int capacity, CodePageInvalidator invalidator) {
        this.ram = ram;
        this.invalidator = invalidator;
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
        lastBase = -1;
    }

    boolean hasLine(int address) {
        int base = address & ~31;
        return base == lastBase || find(address) >= 0;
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

    private int fetchLineOffset(int address) {
        int base = address & ~31;
        if (base == lastBase) return lastLineOffset;
        int line = find(address);
        if (line < 0) {
            stalls += LINE_CLOCKS;
            int set = (address >>> 5) & mask;
            line = (set << 2) + (next[set]++ & 3);
            clean(line);
            tag[line] = base;
            System.arraycopy(ram, base & (ram.length - 1), lines, line << 5, 32);
        }
        int offset = line << 5;
        lastBase = base;
        lastLineOffset = offset;
        return offset;
    }

    int read32(int address) {
        int base = address & ~31;
        int lineOff = base == lastBase ? lastLineOffset : fetchLineOffset(address);
        return (int) DsMemory.LE_INT.get(lines, lineOff + (address & 28));
    }

    int read16(int address) {
        int base = address & ~31;
        int lineOff = base == lastBase ? lastLineOffset : fetchLineOffset(address);
        return ((short) DsMemory.LE_SHORT.get(lines, lineOff + (address & 30))) & 0xffff;
    }

    int read(int address, int size) {
        int base = address & ~31;
        int lineOff = base == lastBase ? lastLineOffset : fetchLineOffset(address);
        int off = lineOff + (address & 31);
        if (size == 4) return (int) DsMemory.LE_INT.get(lines, off);
        if (size == 2) return ((short) DsMemory.LE_SHORT.get(lines, off)) & 0xffff;
        return lines[off] & 255;
    }

    boolean write(int address, int size, int value, boolean writeBack) {
        int base = address & ~31;
        int line = base == lastBase ? lastLineOffset >>> 5 : find(address);
        if (line < 0) return false; // A write miss bypasses the cache.
        int off = (line << 5) + (address & 31);
        if (size == 4) DsMemory.LE_INT.set(lines, off, value);
        else if (size == 2) DsMemory.LE_SHORT.set(lines, off, (short) value);
        else lines[off] = (byte) value;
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
                lastBase = -1;
            }
        }
    }

    private void clean(int line) {
        if (dirty[line]) {
            stalls += LINE_CLOCKS;
            int off = tag[line] & (ram.length - 1);
            System.arraycopy(lines, line * 32, ram, off, 32);
            if (invalidator != null) invalidator.onWriteRange(off, 32);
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
        lastBase = -1;
    }
}
