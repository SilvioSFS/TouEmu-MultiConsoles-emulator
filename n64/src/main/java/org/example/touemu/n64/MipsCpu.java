package org.example.touemu.n64;

import java.util.Arrays;

/** VR4300 integer interpreter. One step advances one instruction, including delay slots. */
final class MipsCpu {
    private final N64Memory bus;
    private final long[] r = new long[32];
    private final int[] cp0 = new int[32];
    private final TlbEntry[] tlb = new TlbEntry[32];
    private int pc, nextPc;

    MipsCpu(N64Memory bus) {
        this.bus = bus;
    }

    void reset() {
        Arrays.fill(r, 0);
        Arrays.fill(cp0, 0);
        Arrays.fill(tlb, null);
        pc = 0xa4000040;
        nextPc = pc + 4;
        r[29] = 0xa4001ff0;
    }

    int step() {
        int address = pc;
        int instruction = (int) read(address, 4);
        pc = nextPc;
        nextPc += 4;
        execute(instruction, address);
        cp0[9]++;
        bus.tick();
        return 1;
    }

    long read(int address, int size) {
        checkAlignment(address, size);
        return bus.read(physical(address, false), size);
    }

    void write(int address, int size, long value) {
        checkAlignment(address, size);
        bus.write(physical(address, true), size, value);
    }

    private int physical(int address, boolean write) {
        if ((address >>> 30) == 2) return address & 0x1fffffff;
        for (TlbEntry entry : tlb) {
            if (entry == null) continue;
            int pairMask = entry.mask() | 0x1fff;
            if (((entry.high() ^ address) & ~pairMask) != 0) continue;
            if ((entry.low0() & entry.low1() & 1) == 0 && ((entry.high() ^ cp0[10]) & 255) != 0) continue;
            int offsetMask = pairMask >>> 1;
            int low = (address & (offsetMask + 1)) == 0 ? entry.low0() : entry.low1();
            int required = write ? 6 : 2;
            if ((low & required) != required) break;
            return (((low & 0x3fffffc0) << 6) & ~offsetMask) | (address & offsetMask);
        }
        throw new UnsupportedOperationException(String.format("N64: falha de tradução no TLB para %08x", address));
    }

    private void execute(int instruction, int address) {
        int op = instruction >>> 26;
        int rs = (instruction >>> 21) & 31;
        int rt = (instruction >>> 16) & 31;
        int rd = (instruction >>> 11) & 31;
        int shift = (instruction >>> 6) & 31;
        int immediate = (short) instruction;
        long a = r[rs], b = r[rt];
        int target = (int) (a + immediate);
        switch (op) {
            case 0 -> {
                switch (instruction & 63) {
                    case 0 -> set(rd, (int) b << shift);
                    case 2 -> set(rd, (int) b >>> shift);
                    case 3 -> set(rd, (int) b >> shift);
                    case 8 -> nextPc = (int) a;
                    case 9 -> { set(rd, address + 8); nextPc = (int) a; }
                    case 32 -> set(rd, Math.addExact((int) a, (int) b));
                    case 33 -> set(rd, (int) a + (int) b);
                    case 34 -> set(rd, Math.subtractExact((int) a, (int) b));
                    case 35 -> set(rd, (int) a - (int) b);
                    case 36 -> set(rd, a & b);
                    case 37 -> set(rd, a | b);
                    case 38 -> set(rd, a ^ b);
                    case 39 -> set(rd, ~(a | b));
                    case 42 -> set(rd, a < b ? 1 : 0);
                    case 43 -> set(rd, Long.compareUnsigned(a, b) < 0 ? 1 : 0);
                    case 44 -> set(rd, Math.addExact(a, b));
                    case 45 -> set(rd, a + b);
                    case 46 -> set(rd, Math.subtractExact(a, b));
                    case 47 -> set(rd, a - b);
                    case 56 -> set(rd, b << shift);
                    case 58 -> set(rd, b >>> shift);
                    case 59 -> set(rd, b >> shift);
                    case 60 -> set(rd, b << (shift + 32));
                    case 62 -> set(rd, b >>> (shift + 32));
                    case 63 -> set(rd, b >> (shift + 32));
                    default -> throw unsupported(instruction, address);
                }
            }
            case 2, 3 -> {
                if (op == 3) set(31, address + 8);
                nextPc = ((address + 4) & 0xf0000000) | ((instruction & 0x03ffffff) << 2);
            }
            case 4 -> branch(a == b, address, immediate);
            case 5 -> branch(a != b, address, immediate);
            case 6 -> branch(a <= 0, address, immediate);
            case 7 -> branch(a > 0, address, immediate);
            case 8 -> set(rt, Math.addExact((int) a, immediate));
            case 9 -> set(rt, (int) a + immediate);
            case 10 -> set(rt, a < immediate ? 1 : 0);
            case 11 -> set(rt, Long.compareUnsigned(a, immediate) < 0 ? 1 : 0);
            case 12 -> set(rt, a & (instruction & 0xffff));
            case 13 -> set(rt, a | (instruction & 0xffff));
            case 14 -> set(rt, a ^ (instruction & 0xffff));
            case 15 -> set(rt, immediate << 16);
            case 16 -> cp0(instruction, address, rs, rt, rd);
            case 24 -> set(rt, Math.addExact(a, immediate));
            case 25 -> set(rt, a + immediate);
            case 32 -> set(rt, (byte) read(target, 1));
            case 33 -> set(rt, (short) read(target, 2));
            case 35 -> set(rt, (int) read(target, 4));
            case 36 -> set(rt, read(target, 1));
            case 37 -> set(rt, read(target, 2));
            case 39 -> set(rt, read(target, 4));
            case 40 -> write(target, 1, b);
            case 41 -> write(target, 2, b);
            case 43 -> write(target, 4, b);
            case 47 -> { /* The interpreter accesses the bus directly and has no cache lines. */ }
            case 55 -> set(rt, read(target, 8));
            case 63 -> write(target, 8, b);
            default -> throw unsupported(instruction, address);
        }
    }

    private void branch(boolean take, int address, int displacement) {
        if (take) nextPc = address + 4 + displacement * 4;
    }

    private void set(int register, long value) {
        if (register != 0) r[register] = value;
    }

    private void cp0(int instruction, int address, int rs, int rt, int rd) {
        if ((instruction & 0x7ff) == 0 && rs == 0) set(rt, cp0[rd]);
        else if ((instruction & 0x7ff) == 0 && rs == 4) cp0[rd] = (int) r[rt];
        else if (rs == 16 && instruction == 0x42000002) {
            tlb[cp0[0] & 31] = new TlbEntry(cp0[5] & 0x01ffe000, cp0[10], cp0[2], cp0[3]);
        } else throw unsupported(instruction, address);
    }

    private static void checkAlignment(int address, int size) {
        if ((address & (size - 1)) != 0) {
            throw new UnsupportedOperationException(String.format("N64: acesso desalinhado em %08x", address));
        }
    }

    private static UnsupportedOperationException unsupported(int instruction, int address) {
        return new UnsupportedOperationException(String.format("VR4300: instrução %08x em %08x", instruction, address));
    }

    private record TlbEntry(int mask, int high, int low0, int low1) {}
}
