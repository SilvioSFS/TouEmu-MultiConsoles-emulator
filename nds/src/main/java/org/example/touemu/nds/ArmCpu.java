package org.example.touemu.nds;

import java.util.Arrays;
import java.util.Locale;

/** Interpreter for the ARM and Thumb instructions used by the CPU smoke tests. */
final class ArmCpu {
    private final DsMemory bus;
    private final int core;
    private final int[] r = new int[16];
    private boolean thumb, n, z, c, v;

    ArmCpu(DsMemory bus, int core) {
        this.bus = bus;
        this.core = core;
    }

    void reset(int entry) {
        Arrays.fill(r, 0);
        n = z = c = v = false;
        exchange(entry);
    }

    int step() {
        int pc = r[15];
        int instruction = bus.read(core, pc, thumb ? 2 : 4);
        r[15] += thumb ? 2 : 4;
        if (thumb) executeThumb(instruction, pc);
        else if (condition(instruction >>> 28)) executeArm(instruction, pc);
        else if (instruction >>> 28 == 15) throw unsupported(instruction, pc);
        return 1;
    }

    private boolean condition(int condition) {
        return switch (condition >>> 1) {
            case 0 -> z == ((condition & 1) == 0);
            case 1 -> c == ((condition & 1) == 0);
            case 2 -> n == ((condition & 1) == 0);
            case 3 -> v == ((condition & 1) == 0);
            case 4 -> (c && !z) == ((condition & 1) == 0);
            case 5 -> (n == v) == ((condition & 1) == 0);
            case 6 -> (!z && n == v) == ((condition & 1) == 0);
            default -> condition == 14;
        };
    }

    private void executeArm(int instruction, int pc) {
        if ((instruction & 0x0fffffff) == 0x01a00000) return; // MOV r0,r0
        int exchange = instruction & 0x0ffffff0;
        if (exchange == 0x012fff10 || (exchange == 0x012fff30 && core == 0)) {
            int target = register(instruction & 15, pc);
            if (exchange == 0x012fff30) r[14] = pc + 4;
            exchange(target);
            return;
        }
        if ((instruction & 0x0e000000) == 0x0a000000) {
            if ((instruction & (1 << 24)) != 0) r[14] = pc + 4;
            r[15] = pc + 8 + ((instruction << 8) >> 6);
            return;
        }

        int rn = (instruction >>> 16) & 15;
        int rd = (instruction >>> 12) & 15;
        int left = register(rn, pc);
        if ((instruction & 0x0e000000) == 0x04000000) {
            boolean pre = bit(instruction, 24);
            boolean load = bit(instruction, 20);
            boolean writeBack = !pre || bit(instruction, 21);
            int size = bit(instruction, 22) ? 1 : 4;
            int offset = instruction & 0xfff;
            int next = bit(instruction, 23) ? left + offset : left - offset;
            int address = pre ? next : left;
            if ((address & (size - 1)) != 0 || rd == 15 || (writeBack && (rn == 15 || (load && rn == rd)))) {
                throw unsupported(instruction, pc);
            }
            if (load) r[rd] = bus.read(core, address, size);
            else bus.write(core, address, size, r[rd]);
            if (writeBack) r[rn] = next;
            return;
        }
        boolean immediate = bit(instruction, 25);
        if ((instruction & 0x0c000000) != 0 || (!immediate && (instruction & 0xff0) != 0)) {
            throw unsupported(instruction, pc);
        }
        int op = (instruction >>> 21) & 15;
        boolean setFlags = bit(instruction, 20);
        boolean test = op >= 8 && op <= 11;
        if ((test && (!setFlags || rd != 0)) || (rd == 15 && setFlags)) throw unsupported(instruction, pc);
        int rotation = ((instruction >>> 8) & 15) * 2;
        int right = immediate ? Integer.rotateRight(instruction & 255, rotation) : register(instruction & 15, pc);
        int value = switch (op) {
            case 0, 8 -> left & right;
            case 1, 9 -> left ^ right;
            case 2, 10 -> arithmetic(left, right, true, setFlags);
            case 3 -> arithmetic(right, left, true, setFlags);
            case 4, 11 -> arithmetic(left, right, false, setFlags);
            case 12 -> left | right;
            case 13 -> right;
            case 14 -> left & ~right;
            case 15 -> ~right;
            default -> throw unsupported(instruction, pc);
        };
        if (setFlags) {
            flags(value);
            if (immediate && rotation != 0 && (op == 0 || op == 1 || op == 8 || op == 9 || op >= 12)) c = right < 0;
        }
        if (!test) r[rd] = rd == 15 ? value & ~3 : value;
    }

    private void executeThumb(int instruction, int pc) {
        int rd = (instruction >>> 8) & 7;
        int immediate = instruction & 255;
        switch (instruction >>> 11) {
            case 4 -> { r[rd] = immediate; flags(immediate); }
            case 5 -> flags(arithmetic(r[rd], immediate, true, true));
            case 6 -> { r[rd] = arithmetic(r[rd], immediate, false, true); flags(r[rd]); }
            case 7 -> { r[rd] = arithmetic(r[rd], immediate, true, true); flags(r[rd]); }
            case 9 -> r[rd] = bus.read(core, ((pc + 4) & ~3) + immediate * 4, 4);
            case 12, 13, 14, 15, 16, 17 -> {
                int size = instruction < 0x7000 ? 4 : instruction < 0x8000 ? 1 : 2;
                int address = r[(instruction >>> 3) & 7] + ((instruction >>> 6) & 31) * size;
                int target = instruction & 7;
                if ((address & (size - 1)) != 0) throw unsupported(instruction, pc);
                if (bit(instruction, 11)) r[target] = bus.read(core, address, size);
                else bus.write(core, address, size, r[target]);
            }
            case 26, 27 -> {
                int cc = (instruction >>> 8) & 15;
                if (cc >= 14) throw unsupported(instruction, pc);
                if (condition(cc)) r[15] = pc + 4 + (byte) immediate * 2;
            }
            case 28 -> r[15] = pc + 4 + ((instruction << 21) >> 20);
            default -> {
                if ((instruction & 0xff87) != 0x4700) throw unsupported(instruction, pc);
                exchange(register((instruction >>> 3) & 15, pc));
            }
        }
    }

    private int arithmetic(int left, int right, boolean subtract, boolean setFlags) {
        int result = subtract ? left - right : left + right;
        if (setFlags) {
            long a = Integer.toUnsignedLong(left);
            long b = Integer.toUnsignedLong(right);
            c = subtract ? a >= b : a + b > 0xffffffffL;
            v = ((left ^ result) & (subtract ? left ^ right : ~(left ^ right))) < 0;
        }
        return result;
    }

    private void flags(int value) {
        n = value < 0;
        z = value == 0;
    }

    private void exchange(int address) {
        thumb = bit(address, 0);
        r[15] = address & (thumb ? ~1 : ~3);
    }

    private int register(int index, int pc) {
        return index == 15 ? pc + (thumb ? 4 : 8) : r[index];
    }

    private static boolean bit(int value, int offset) {
        return (value & (1 << offset)) != 0;
    }

    private UnsupportedOperationException unsupported(int instruction, int pc) {
        return new UnsupportedOperationException(String.format(Locale.ROOT,
                "ARM%d: instrução %08x em %08x", core == 0 ? 9 : 7, instruction, pc));
    }
}
