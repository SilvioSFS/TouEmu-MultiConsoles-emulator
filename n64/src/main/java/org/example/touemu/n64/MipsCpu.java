package org.example.touemu.n64;

import java.util.Arrays;

/** VR4300 interpreter. Single stepping includes branch delay slots. */
final class MipsCpu {
    private final N64Memory bus;
    private final long[] r = new long[32];
    private final int[] cp0 = new int[32];
    private final TlbEntry[] tlb = new TlbEntry[32];
    private int pc, nextPc;
    private long hi, lo;
    private int fcr31;
    private int reservation;
    private int wiredAt;
    private final long[] fpr = new long[32];

    MipsCpu(N64Memory bus) {
        this.bus = bus;
    }

    void reset(int entry) {
        Arrays.fill(r, 0);
        Arrays.fill(cp0, 0);
        Arrays.fill(tlb, null);
        cp0[12] = 0x34000000; // CU1 and 64-bit FPRs available at IPL3 hand-off.
        cp0[15] = 0x00000b00;
        reservation = -1;
        wiredAt = 0;
        hi = lo = 0;
        fcr31 = 0;
        Arrays.fill(fpr, 0);
        pc = entry;
        nextPc = pc + 4;
        r[11] = N64Memory.BOOTSTRAP;
        r[29] = 0xa4001ff0;
    }

    int step() {
        if (bus.interruptPending()) cp0[13] |= 0x400;
        else cp0[13] &= ~0x400;
        // Defer delivery across a pending jump so ERET resumes at its target.
        if (nextPc == pc + 4 && (cp0[12] & 7) == 1 && (cp0[12] & cp0[13] & 0xff00) != 0) {
            exception(0);
        }
        int address = pc;
        int following = nextPc;
        try {
            dispatch(address);
        } catch (Fault fault) {
            pc = address;
            nextPc = following;
            if (fault.code >= 1 && fault.code <= 5) {
                cp0[8] = fault.address;
                if (fault.code <= 3) {
                    cp0[10] = (fault.address & ~0x1fff) | (cp0[10] & 255);
                    cp0[4] = (cp0[4] & 0xff800000) | ((fault.address >>> 9) & 0x7ffff0);
                }
            }
            boolean refill = fault.refill && (cp0[12] & 2) == 0;
            exception(fault.code << 2);
            if (refill) {
                pc -= 0x180;
                nextPc = pc + 4;
            }
        } catch (ArithmeticException overflow) {
            pc = address;
            nextPc = following;
            exception(12 << 2);
        }
        if (++cp0[9] == cp0[11]) cp0[13] |= 0x8000;
        bus.tick();
        return 1;
    }

    private void dispatch(int address) {
        int instruction = (address >>> 30) == 2 && (address & 3) == 0
                ? bus.fetch(address & 0x1fffffff) : (int) read(address, 4);
        int op = instruction >>> 26;
        if ((cp0[12] & 0x20000000) == 0 && (op == 17 || op == 49 || op == 53 || op == 57 || op == 61)) {
            exception(0x10000000 | (11 << 2)); // Coprocessor unusable: OS restores the FPU context.
        } else {
            pc = nextPc;
            nextPc += 4;
            execute(instruction, address);
        }
    }

    /** A self-branch with a NOP delay slot can wait in pairs up to the next hardware event. */
    void run(int budget) {
        while (budget > 0) {
            int previous = pc;
            step();
            budget--;
            if (previous == pc + 4 && nextPc == pc + 4 && (pc >>> 30) == 2
                    && (pc & 0x1fffffff) <= 0x3ffff8 && (pc & 3) == 0
                    && !bus.interruptPending() && (cp0[13] & 0xff00) == 0
                    && bus.read(pc & 0x1fffffff, 8) == 0x1000ffff00000000L) {
                long untilCompare = Integer.toUnsignedLong(cp0[11] - cp0[9]);
                int skipped = bus.idle((int) Math.min(budget, Math.max(0, untilCompare - 1)));
                cp0[9] += skipped;
                budget -= skipped;
            }
        }
    }

    private void exception(int cause) {
        boolean delay = nextPc != pc + 4;
        reservation = -1;
        if ((cp0[12] & 2) == 0) cp0[14] = delay ? pc - 4 : pc;
        else delay = cp0[13] < 0;
        cp0[12] |= 2;
        cp0[13] = (cp0[13] & 0xff00) | cause | (delay ? 0x80000000 : 0);
        pc = (cp0[12] & 0x00400000) != 0 ? 0xbfc00380 : 0x80000180;
        nextPc = pc + 4;
    }

    long read(int address, int size) {
        checkAlignment(address, size, false);
        return bus.read(physical(address, false), size);
    }

    void write(int address, int size, long value) {
        checkAlignment(address, size, true);
        reservation = -1;
        bus.write(physical(address, true), size, value);
    }

    private int physical(int address, boolean write) {
        if ((address >>> 30) == 2) return address & 0x1fffffff;
        for (TlbEntry entry : tlb) {
            if (entry == null || !entry.matches(address, cp0[10])) continue;
            int pairMask = entry.mask() | 0x1fff;
            int offsetMask = pairMask >>> 1;
            int low = (address & (offsetMask + 1)) == 0 ? entry.low0() : entry.low1();
            if ((low & 2) == 0) throw new Fault(write ? 3 : 2, address, false);
            if (write && (low & 4) == 0) throw new Fault(1, address, false);
            return (((low & 0x3fffffc0) << 6) & ~offsetMask) | (address & offsetMask);
        }
        throw new Fault(write ? 3 : 2, address, true);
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
                    case 4 -> set(rd, (int) b << (int) a);
                    case 6 -> set(rd, (int) b >>> (int) a);
                    case 7 -> set(rd, (int) b >> (int) a);
                    case 8 -> nextPc = (int) a;
                    case 9 -> { set(rd, address + 8); nextPc = (int) a; }
                    case 12, 13 -> throw new Fault((instruction & 1) + 8, address, false);
                    case 48, 49, 50, 51, 52, 54 -> trap(instruction & 7, a, b, address);
                    case 15 -> { /* SYNC: memory accesses are already ordered. */ }
                    case 16 -> set(rd, hi);
                    case 17 -> hi = a;
                    case 18 -> set(rd, lo);
                    case 19 -> lo = a;
                    case 20 -> set(rd, b << a);
                    case 22 -> set(rd, b >>> a);
                    case 23 -> set(rd, b >> a);
                    case 24, 25 -> {
                        boolean signed = (instruction & 1) == 0;
                        long product = signed ? (long) (int) a * (int) b : (a & 0xffffffffL) * (b & 0xffffffffL);
                        hi = (int) (product >>> 32);
                        lo = (int) product;
                    }
                    case 26, 27 -> {
                        boolean signed = (instruction & 1) == 0;
                        long x = signed ? (int) a : a & 0xffffffffL;
                        long y = signed ? (int) b : b & 0xffffffffL;
                        lo = y == 0 ? (x < 0 ? 1 : -1) : (int) (x / y);
                        hi = y == 0 ? (int) x : (int) (x % y);
                    }
                    case 28, 29 -> {
                        lo = a * b;
                        hi = unsignedHigh(a, b);
                        if ((instruction & 1) == 0) hi -= ((a >> 63) & b) + ((b >> 63) & a);
                    }
                    case 30, 31 -> {
                        boolean signed = (instruction & 1) == 0;
                        if (b == 0) {
                            hi = a;
                            lo = signed && a < 0 ? 1 : -1;
                        } else {
                            hi = signed ? a % b : Long.remainderUnsigned(a, b);
                            lo = signed ? a / b : Long.divideUnsigned(a, b);
                        }
                    }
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
            case 1 -> {
                if (rt >= 8 && rt <= 14 && rt != 13) {
                    trap(rt & 7, a, immediate, address);
                    return;
                }
                if ((rt & ~0x13) != 0) throw unsupported(instruction, address);
                if ((rt & 16) != 0) set(31, address + 8);
                branch((rt & 1) == 0 ? a < 0 : a >= 0, address, immediate, (rt & 2) != 0);
            }
            case 2, 3 -> {
                if (op == 3) set(31, address + 8);
                nextPc = ((address + 4) & 0xf0000000) | ((instruction & 0x03ffffff) << 2);
            }
            case 4, 20 -> branch(a == b, address, immediate, op == 20);
            case 5, 21 -> branch(a != b, address, immediate, op == 21);
            case 6, 22 -> branch(a <= 0, address, immediate, op == 22);
            case 7, 23 -> branch(a > 0, address, immediate, op == 23);
            case 8 -> set(rt, Math.addExact((int) a, immediate));
            case 9 -> set(rt, (int) a + immediate);
            case 10 -> set(rt, a < immediate ? 1 : 0);
            case 11 -> set(rt, Long.compareUnsigned(a, immediate) < 0 ? 1 : 0);
            case 12 -> set(rt, a & (instruction & 0xffff));
            case 13 -> set(rt, a | (instruction & 0xffff));
            case 14 -> set(rt, a ^ (instruction & 0xffff));
            case 15 -> set(rt, immediate << 16);
            case 16 -> cp0(instruction, address, rs, rt, rd);
            case 17 -> {
                switch (rs) {
                    case 0 -> set(rt, (int) fpr[rd]);
                    case 1 -> set(rt, readDouble(rd));
                    case 2 -> {
                        if (rd != 31 && rd != 0) throw unsupported(instruction, address);
                        set(rt, rd == 0 ? 0xa00 : fcr31);
                    }
                    case 4 -> setFloat(rd, b);
                    case 5 -> setDouble(rd, b);
                    case 6 -> {
                        if (rd != 31) throw unsupported(instruction, address);
                        fcr31 = (int) b;
                    }
                    case 8 -> branch(((fcr31 >>> 23) & 1) == (rt & 1), address, immediate, (rt & 2) != 0);
                    case 16, 17, 20, 21 -> floatingPoint(instruction, address, rs, rt, rd, shift);
                    default -> throw unsupported(instruction, address);
                }
            }
            case 24 -> set(rt, Math.addExact(a, immediate));
            case 25 -> set(rt, a + immediate);
            case 26, 27 -> set(rt, mergeLoad(target, 8, op == 26, b));
            case 32 -> set(rt, (byte) read(target, 1));
            case 33 -> set(rt, (short) read(target, 2));
            case 34, 38 -> set(rt, (int) mergeLoad(target, 4, op == 34, b));
            case 35 -> set(rt, (int) read(target, 4));
            case 36 -> set(rt, read(target, 1));
            case 37 -> set(rt, read(target, 2));
            case 39 -> set(rt, read(target, 4));
            case 40 -> write(target, 1, b);
            case 41 -> write(target, 2, b);
            case 42, 46 -> mergeStore(target, 4, op == 42, b);
            case 43 -> write(target, 4, b);
            case 44, 45 -> mergeStore(target, 8, op == 44, b);
            case 47 -> { /* The interpreter accesses the bus directly and has no cache lines. */ }
            case 48, 52 -> { // LL, LLD
                int size = op == 48 ? 4 : 8;
                long value = read(target, size);
                reservation = physical(target, false);
                cp0[17] = reservation >>> 4;
                set(rt, size == 4 ? (int) value : value);
            }
            case 56, 60 -> { // SC, SCD
                int size = op == 56 ? 4 : 8;
                checkAlignment(target, size, true);
                boolean success = physical(target, true) == reservation;
                reservation = -1;
                if (success) write(target, size, b);
                set(rt, success ? 1 : 0);
            }
            case 49 -> setFloat(rt, read(target, 4));
            case 53 -> setDouble(rt, read(target, 8));
            case 55 -> set(rt, read(target, 8));
            case 57 -> write(target, 4, fpr[rt]);
            case 61 -> write(target, 8, readDouble(rt));
            case 63 -> write(target, 8, b);
            default -> throw unsupported(instruction, address);
        }
    }

    // Keep 64-bit multiplication available on Android 13.
    private static long unsignedHigh(long a, long b) {
        long ax = a >>> 32, bx = b >>> 32;
        long ay = a & 0xffffffffL, by = b & 0xffffffffL;
        long middle = ax * by + ((ay * by) >>> 32);
        return ax * bx + (middle >>> 32) + (((middle & 0xffffffffL) + ay * bx) >>> 32);
    }

    // Big-endian LWL/LWR and LDL/LDR merge one part of an aligned word into the register.
    private long mergeLoad(int target, int width, boolean left, long value) {
        int offset = target & (width - 1);
        long word = read(target - offset, width);
        int shift = 8 * (left ? offset : width - 1 - offset);
        if (left) return (word << shift) | (value & ~(~0L << shift));
        long mask = (-1L >>> (64 - width * 8)) >>> shift;
        return (word >>> shift) | (value & ~mask);
    }

    private void mergeStore(int target, int width, boolean left, long value) {
        int offset = target & (width - 1);
        int count = left ? width - offset : offset + 1;
        int start = left ? target : target - offset;
        int shift = left ? width - 1 : offset;
        for (int i = 0; i < count; i++) write(start + i, 1, value >>> ((shift - i) * 8));
    }

    private void floatingPoint(int instruction, int address, int format, int ft, int fs, int fd) {
        int fn = instruction & 63;
        double x = switch (format) {
            case 16 -> Float.intBitsToFloat((int) fpr[fs]);
            case 17 -> Double.longBitsToDouble(readDouble(fs));
            case 20 -> (int) fpr[fs];
            default -> readDouble(fs);
        };
        if (fn == 32) {
            setFloat(fd, Float.floatToRawIntBits((float) x));
            return;
        }
        if (fn == 33) {
            setDouble(fd, Double.doubleToRawLongBits(x));
            return;
        }
        if (format > 17) throw unsupported(instruction, address);
        double y = format == 16 ? Float.intBitsToFloat((int) fpr[ft]) : Double.longBitsToDouble(readDouble(ft));
        if (fn >= 48) {
            int condition = Double.isNaN(x) || Double.isNaN(y) ? 1 : x == y ? 2 : x < y ? 4 : 0;
            if ((fn & condition) != 0) fcr31 |= 1 << 23;
            else fcr31 &= ~(1 << 23);
            return;
        }
        if ((fn >= 8 && fn <= 15) || fn == 36 || fn == 37) {
            long value = (long) switch ((fn >= 36 ? fcr31 : fn) & 3) {
                case 0 -> Math.rint(x);
                case 1 -> x;
                case 2 -> Math.ceil(x);
                default -> Math.floor(x);
            };
            if (fn < 12 || fn == 37) setDouble(fd, value);
            else setFloat(fd, value);
            return;
        }
        double result = switch (fn) {
            case 0 -> x + y;
            case 1 -> x - y;
            case 2 -> x * y;
            case 3 -> x / y;
            case 4 -> Math.sqrt(x);
            case 5 -> Math.abs(x);
            case 6 -> x;
            case 7 -> -x;
            default -> throw unsupported(instruction, address);
        };
        if (format == 16) setFloat(fd, Float.floatToRawIntBits((float) result));
        else setDouble(fd, Double.doubleToRawLongBits(result));
    }

    private void setFloat(int reg, long bits) {
        fpr[reg] = (fpr[reg] & 0xffffffff00000000L) | (bits & 0xffffffffL);
    }

    private long readDouble(int reg) {
        if ((cp0[12] & 0x04000000) != 0) return fpr[reg];
        return (fpr[reg & ~1] & 0xffffffffL) | (fpr[reg | 1] << 32);
    }

    private void setDouble(int reg, long bits) {
        if ((cp0[12] & 0x04000000) != 0) fpr[reg] = bits;
        else {
            setFloat(reg & ~1, bits);
            setFloat(reg | 1, bits >>> 32);
        }
    }

    private void branch(boolean take, int address, int displacement, boolean likely) {
        if (take) nextPc = address + 4 + displacement * 4;
        else if (likely) { // An untaken branch-likely annuls its delay slot.
            pc = nextPc;
            nextPc += 4;
        }
    }

    private void set(int register, long value) {
        if (register != 0) r[register] = value;
    }

    private void cp0(int instruction, int address, int rs, int rt, int rd) {
        if ((instruction & 0x7ff) == 0 && rs <= 1) set(rt, rd == 1 ? randomIndex() : cp0[rd]);
        else if ((instruction & 0x7ff) == 0 && (rs == 4 || rs == 5)) {
            if (rd == 6) wiredAt = cp0[9];
            if (rd == 13) cp0[13] = (cp0[13] & ~0x300) | ((int) r[rt] & 0x300);
            else cp0[rd] = (int) r[rt];
            if (rd == 11) cp0[13] &= ~0x8000;
        } else if (instruction == 0x42000008) { // TLBP
            cp0[0] = 0x80000000;
            for (int i = 0; i < tlb.length; i++) {
                if (tlb[i] != null && tlb[i].matches(cp0[10], cp0[10])) {
                    cp0[0] = i;
                    break;
                }
            }
        } else if (instruction == 0x42000001) { // TLBR
            TlbEntry entry = tlb[cp0[0] & 31];
            cp0[5] = entry == null ? 0 : entry.mask();
            cp0[10] = entry == null ? 0 : entry.high();
            cp0[2] = entry == null ? 0 : entry.low0();
            cp0[3] = entry == null ? 0 : entry.low1();
        } else if (instruction == 0x42000002 || instruction == 0x42000006) {
            int index = instruction == 0x42000002 ? cp0[0] & 31 : randomIndex();
            tlb[index] = new TlbEntry(cp0[5] & 0x01ffe000, cp0[10], cp0[2], cp0[3]);
        } else if (instruction == 0x42000018) {
            reservation = -1;
            boolean errorLevel = (cp0[12] & 4) != 0;
            pc = cp0[errorLevel ? 30 : 14];
            cp0[12] &= errorLevel ? ~4 : ~2;
            nextPc = pc + 4;
        } else throw unsupported(instruction, address);
    }

    private int randomIndex() {
        return 31 - Integer.remainderUnsigned(cp0[9] - wiredAt, 32 - (cp0[6] & 31));
    }

    private static void trap(int condition, long a, long b, int pc) {
        boolean take = switch (condition) {
            case 0 -> a >= b;
            case 1 -> Long.compareUnsigned(a, b) >= 0;
            case 2 -> a < b;
            case 3 -> Long.compareUnsigned(a, b) < 0;
            case 4 -> a == b;
            default -> a != b;
        };
        if (take) throw new Fault(13, pc, false);
    }

    private static void checkAlignment(int address, int size, boolean write) {
        if ((address & (size - 1)) != 0) throw new Fault(write ? 5 : 4, address, false);
    }

    /** Public debugger reads report the fault. Executed instructions enter the guest handler. */
    private static final class Fault extends UnsupportedOperationException {
        final int code, address;
        final boolean refill;

        Fault(int code, int address, boolean refill) {
            this.code = code;
            this.address = address;
            this.refill = refill;
        }

        @Override public String getMessage() {
            return String.format("N64: exceção %d em %08x", code, address);
        }
    }

    private static UnsupportedOperationException unsupported(int instruction, int address) {
        return new UnsupportedOperationException(String.format("VR4300: instrução %08x em %08x", instruction, address));
    }

    private record TlbEntry(int mask, int high, int low0, int low1) {
        boolean matches(int address, int asid) {
            return ((high ^ address) & ~(mask | 0x1fff)) == 0
                    && ((low0 & low1 & 1) != 0 || ((high ^ asid) & 255) == 0);
        }
    }
}
