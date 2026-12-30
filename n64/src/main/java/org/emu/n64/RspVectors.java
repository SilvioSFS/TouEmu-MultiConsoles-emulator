// SPDX-License-Identifier: MIT
package org.emu.n64;

import org.emu.core.StateCodec;

import java.util.Arrays;

/** Subset of the RSP's eight 16-bit lanes. Byte indices are big-endian. */
final class RspVectors {
    private final short[][] registers = new short[32][8];
    private final short[] result = new short[8];
    private final long[] accumulator = new long[8];
    private int carry, compare, clipExtension, reciprocal, upper;
    private boolean doublePrecision;

    void reset() {
        for (short[] v : registers) Arrays.fill(v, (short) 0);
        Arrays.fill(accumulator, 0);
        carry = compare = clipExtension = 0;
        upper = reciprocal = 0;
        doublePrecision = false;
    }

    private int getByte(int reg, int index) {
        int shift = (index & 1) == 0 ? 8 : 0;
        return (registers[reg][(index & 15) >> 1] >>> shift) & 255;
    }

    private void putByte(int reg, int index, int value) {
        int shift = (index & 1) == 0 ? 8 : 0;
        int lane = (index & 15) >> 1;
        registers[reg][lane] = (short) ((registers[reg][lane] & ~(255 << shift)) | ((value & 255) << shift));
    }

    void setControl(int reg, int value) {
        switch (reg & 3) {
            case 0 -> carry = value & 65535;
            case 1 -> compare = value & 65535;
            default -> clipExtension = value & 255;
        }
    }

    int control(int reg) {
        return (short) switch (reg & 3) {
            case 0 -> carry;
            case 1 -> compare;
            default -> clipExtension;
        };
    }

    int read(int reg, int index) {
        return (short) ((getByte(reg, index) << 8) | getByte(reg, index + 1));
    }

    void write(int reg, int index, int value) {
        putByte(reg, index, value >>> 8);
        if (index < 15) putByte(reg, index + 1, value);
    }

    boolean transfer(byte[] memory, int instruction, int base) {
        int kind = (instruction >>> 11) & 31;
        int reg = (instruction >>> 16) & 31;
        int index = (instruction >>> 7) & 15;
        int offset = (instruction << 25) >> 25;
        boolean load = (instruction >>> 26) == 50;
        if (kind == 6 || kind == 7) {
            int start = base + (offset << 3);
            for (int i = 0; i < 8; i++) {
                if (load) {
                    int at = (start & ~7) + (((start & 7) + i - index) & 15);
                    int packed = memory[at & 4095] & 255;
                    registers[reg][i] = (short) (packed << (kind == 6 ? 8 : 7));
                } else {
                    int shift = (((index + i) & 8) == 0) == (kind == 6) ? 8 : 7;
                    memory[(start + i) & 4095] = (byte) (registers[reg][(index + i) & 7] >> shift);
                }
            }
            return true;
        }
        if (kind == 11) { // LTV / STV transpose a diagonal of eight vector registers.
            int address = base + (offset << 4);
            int start = address & ~7;
            int group = reg & 24;
            int element = index & 14;
            for (int i = 0; i < 16; i++) {
                if (load) {
                    int slot = group | (((element + i) >> 1) & 7);
                    int at = start + (((address & 8) + index + i) & 15);
                    putByte(slot, i, memory[at & 4095]);
                } else {
                    int at = start + (((address & 7) - element + i) & 15);
                    memory[at & 4095] = (byte) getByte(group + (i >> 1), i - element);
                }
            }
            return true;
        }
        if (kind > 5) return false;
        int address = base + (offset << Math.min(kind, 4));
        if (kind == 4 && (address & 15) == 0 && index == 0) {
            short[] lanes = registers[reg];
            int baseAt = address & 4095;
            if (load) {
                int w0 = (int) N64Memory.BE_INT.get(memory, baseAt);
                int w1 = (int) N64Memory.BE_INT.get(memory, baseAt + 4);
                int w2 = (int) N64Memory.BE_INT.get(memory, baseAt + 8);
                int w3 = (int) N64Memory.BE_INT.get(memory, baseAt + 12);
                lanes[0] = (short) (w0 >>> 16); lanes[1] = (short) w0;
                lanes[2] = (short) (w1 >>> 16); lanes[3] = (short) w1;
                lanes[4] = (short) (w2 >>> 16); lanes[5] = (short) w2;
                lanes[6] = (short) (w3 >>> 16); lanes[7] = (short) w3;
            } else {
                N64Memory.BE_INT.set(memory, baseAt, (lanes[0] << 16) | (lanes[1] & 0xffff));
                N64Memory.BE_INT.set(memory, baseAt + 4, (lanes[2] << 16) | (lanes[3] & 0xffff));
                N64Memory.BE_INT.set(memory, baseAt + 8, (lanes[4] << 16) | (lanes[5] & 0xffff));
                N64Memory.BE_INT.set(memory, baseAt + 12, (lanes[6] << 16) | (lanes[7] & 0xffff));
            }
            return true;
        }
        int length = kind == 4 ? 16 - (address & 15) : 1 << kind;
        if (kind == 5) {
            length = address & 15;
            address &= ~15;
            index += 16 - length;
        }
        if (load) length = Math.min(length, 16 - index);
        if (((address | index | length) & 1) == 0) {
            short[] lanes = registers[reg];
            int baseAt = address & 4095;
            if (baseAt + length <= 4096) {
                int lane = (index & 15) >>> 1;
                int count = length >>> 1;
                if (load) {
                    for (int i = 0; i < count; i++) {
                        lanes[(lane + i) & 7] = (short) N64Memory.BE_SHORT.get(memory, baseAt + (i << 1));
                    }
                } else {
                    for (int i = 0; i < count; i++) {
                        N64Memory.BE_SHORT.set(memory, baseAt + (i << 1), lanes[(lane + i) & 7]);
                    }
                }
                return true;
            }
            for (int i = 0; i < length; i += 2) {
                int at = (address + i) & 4095, lane = ((index + i) & 15) >>> 1;
                if (load) lanes[lane] = (short) ((memory[at] << 8) | (memory[at + 1] & 255));
                else {
                    memory[at] = (byte) (lanes[lane] >> 8);
                    memory[at + 1] = (byte) lanes[lane];
                }
            }
            return true;
        }
        for (int i = 0; i < length; i++) {
            int at = (address + i) & 4095;
            if (load) putByte(reg, index + i, memory[at]);
            else memory[at] = (byte) getByte(reg, index + i);
        }
        return true;
    }

    boolean execute(int instruction) {
        if ((instruction & (1 << 25)) == 0) return false;
        int element = (instruction >>> 21) & 15;
        int mask = element < 2 ? 0 : element < 4 ? 1 : element < 8 ? 3 : 7;
        short[] vt = registers[(instruction >>> 16) & 31];
        short[] vs = registers[(instruction >>> 11) & 31];
        short[] vd = registers[(instruction >>> 6) & 31];
        int fn = instruction & 63;
        if (fn == 0x37) return true; // VNOP
        // Hot vector ops first so JIT keeps execute() compact and inlines into Rsp.run().
        if ((fn & ~9) == 0 || (fn < 16 && (fn & 4) != 0)) {
            boolean direct = mask == 0 || (vd != vs && vd != vt);
            short[] dst = direct ? vd : result;
            products(fn, vs, vt, dst, mask, element & mask);
            if (!direct) System.arraycopy(result, 0, vd, 0, 8);
            return true;
        }
        if (fn == 0x10 || fn == 0x11) {
            addSub(fn == 0x10, vs, vt, vd, mask, element & mask);
            return true;
        }
        if (fn >= 0x28 && fn <= 0x2d) {
            logic(fn, vs, vt, vd, mask, element & mask);
            return true;
        }
        return executeRare(instruction, fn, element, mask, vs, vt, vd);
    }

    private void addSub(boolean isAdd, short[] vs, short[] vt, short[] vd, int mask, int selector) {
        boolean direct = mask == 0 || (vd != vs && vd != vt);
        short[] dst = direct ? vd : result;
        long[] acc = accumulator;
        int cFlags = carry;
        if (mask == 0) {
            if (cFlags == 0) {
                if (isAdd) {
                    for (int i = 0; i < 8; i++) {
                        int sum = vs[i] + vt[i];
                        acc[i] = (acc[i] & ~65535L) | (sum & 65535);
                        dst[i] = (short) saturate(sum);
                    }
                } else {
                    for (int i = 0; i < 8; i++) {
                        int sum = vs[i] - vt[i];
                        acc[i] = (acc[i] & ~65535L) | (sum & 65535);
                        dst[i] = (short) saturate(sum);
                    }
                }
            } else if (isAdd) {
                for (int i = 0; i < 8; i++) {
                    int sum = vs[i] + vt[i] + ((cFlags >>> i) & 1);
                    acc[i] = (acc[i] & ~65535L) | (sum & 65535);
                    dst[i] = (short) saturate(sum);
                }
            } else {
                for (int i = 0; i < 8; i++) {
                    int sum = vs[i] - (vt[i] + ((cFlags >>> i) & 1));
                    acc[i] = (acc[i] & ~65535L) | (sum & 65535);
                    dst[i] = (short) saturate(sum);
                }
            }
        } else {
            for (int i = 0; i < 8; i++) {
                int term = vt[(i & ~mask) | selector] + ((cFlags >>> i) & 1);
                int sum = isAdd ? vs[i] + term : vs[i] - term;
                acc[i] = (acc[i] & ~65535L) | (sum & 65535);
                dst[i] = (short) saturate(sum);
            }
        }
        carry = 0;
        if (!direct) System.arraycopy(result, 0, vd, 0, 8);
    }

    private void logic(int fn, short[] vs, short[] vt, short[] vd, int mask, int selector) {
        boolean direct = mask == 0 || (vd != vs && vd != vt);
        short[] dst = direct ? vd : result;
        switch (fn) {
            case 0x28 -> { for (int i = 0; i < 8; i++) dst[i] = (short) (vs[i] & vt[(i & ~mask) | selector]); }
            case 0x29 -> { for (int i = 0; i < 8; i++) dst[i] = (short) ~(vs[i] & vt[(i & ~mask) | selector]); }
            case 0x2a -> { for (int i = 0; i < 8; i++) dst[i] = (short) (vs[i] | vt[(i & ~mask) | selector]); }
            case 0x2b -> { for (int i = 0; i < 8; i++) dst[i] = (short) ~(vs[i] | vt[(i & ~mask) | selector]); }
            case 0x2c -> { for (int i = 0; i < 8; i++) dst[i] = (short) (vs[i] ^ vt[(i & ~mask) | selector]); }
            case 0x2d -> { for (int i = 0; i < 8; i++) dst[i] = (short) ~(vs[i] ^ vt[(i & ~mask) | selector]); }
            default -> throw new AssertionError(fn);
        }
        if (!direct) System.arraycopy(result, 0, vd, 0, 8);
    }

    private boolean executeRare(int instruction, int fn, int element, int mask, short[] vs, short[] vt, short[] vd) {
        if (fn >= 0x30 && fn <= 0x36) {
            int dest = (instruction >>> 11) & 7;
            int input = vt[element & 7];
            for (int i = 0; i < 8; i++) {
                int lane = vt[(i & ~mask) | (element & mask)];
                accumulator[i] = (accumulator[i] & ~65535L) | (lane & 65535);
            }
            if (fn == 0x33) vd[dest] = (short) accumulator[dest];
            else if ((fn & 3) == 2) {
                upper = input << 16;
                doublePrecision = true;
                vd[dest] = (short) (reciprocal >>> 16);
            } else {
                if (doublePrecision && (fn & 1) != 0) input = upper | (input & 65535);
                doublePrecision = false;
                // Approximate fixed-point result without the hardware reciprocal lookup ROM.
                double magnitude = Math.abs((double) input);
                double divisor = (fn & 4) != 0 ? Math.sqrt(magnitude) : magnitude;
                reciprocal = (int) (0x7fffffff / divisor);
                if (input < 0) reciprocal = ~reciprocal;
                vd[dest] = (short) reciprocal;
            }
            return true;
        }
        // Resolve the operation once per vector instead of once per lane.
        int selector = element & mask;
        switch (fn) {
            case 0x13 -> { // VABS: per-lane sign select; the accumulator is still refreshed.
                for (int i = 0; i < 8; i++) {
                    int x = vs[i], y = vt[(i & ~mask) | selector];
                    int value = x == 0 ? 0 : x < 0 ? saturate(-y) : y;
                    result[i] = (short) value;
                    accumulator[i] = (accumulator[i] & ~65535L) | (value & 65535);
                }
            }
            case 0x14 -> { // VADD
                int flags = 0;
                for (int i = 0; i < 8; i++) {
                    int x = vs[i], y = vt[(i & ~mask) | selector];
                    int value = (x & 65535) + (y & 65535);
                    if (value > 65535) flags |= 1 << i;
                    result[i] = (short) value;
                    accumulator[i] = (accumulator[i] & ~65535L) | (value & 65535);
                }
                carry = flags;
            }
            case 0x15 -> { // VSUB
                int flags = 0;
                for (int i = 0; i < 8; i++) {
                    int x = vs[i], y = vt[(i & ~mask) | selector];
                    int value = (x & 65535) - (y & 65535);
                    if (value < 0) flags |= 1 << i;
                    if (value != 0) flags |= 256 << i;
                    result[i] = (short) value;
                    accumulator[i] = (accumulator[i] & ~65535L) | (value & 65535);
                }
                carry = flags;
            }
            case 0x1d -> { // VSAR: extract a byte of the 48-bit accumulator, no flags.
                for (int i = 0; i < 8; i++)
                    result[i] = (short) (element >= 8 && element <= 10 ? (int) (accumulator[i] >> (16 * (10 - element))) : 0);
            }
            case 0x20, 0x21, 0x22, 0x23 -> { // VEQ / VNE / VLT / VGE
                int selected = 0;
                for (int i = 0; i < 8; i++) {
                    int x = vs[i], y = vt[(i & ~mask) | selector];
                    int c = (carry >>> i) & 1;
                    boolean unequal = (carry & (256 << i)) != 0;
                    boolean take = switch (fn) {
                        case 0x20 -> x < y || (x == y && unequal && c != 0);
                        case 0x21 -> x == y && !unequal;
                        case 0x22 -> x != y || unequal;
                        default -> x > y || (x == y && (!unequal || c == 0));
                    };
                    if (take) selected |= 1 << i;
                    int value = take ? x : y;
                    result[i] = (short) value;
                    accumulator[i] = (accumulator[i] & ~65535L) | (value & 65535);
                }
                compare = selected;
                carry = 0;
            }
            case 0x24 -> { // VCL: refine a previous VCH using the low halves.
                int selected = 0;
                for (int i = 0; i < 8; i++) {
                    int x = vs[i], y = vt[(i & ~mask) | selector];
                    int c = (carry >>> i) & 1;
                    boolean low = (compare & (1 << i)) != 0;
                    boolean high = (compare & (256 << i)) != 0;
                    if ((carry & (256 << i)) == 0) {
                        int a = x & 65535, b = y & 65535;
                        if (c == 0) high = a >= b;
                        else low = (clipExtension & (1 << i)) != 0 ? a + b <= 65536 : a + b == 0;
                    }
                    if (low) selected |= 1 << i;
                    if (high) selected |= 256 << i;
                    int value = c != 0 ? (low ? -y : x) : (high ? y : x);
                    result[i] = (short) value;
                    accumulator[i] = (accumulator[i] & ~65535L) | (value & 65535);
                }
                compare = selected;
                clipExtension = 0;
                carry = 0;
            }
            case 0x25, 0x26 -> { // VCH / VCR
                int flags = 0, selected = 0, extension = 0;
                for (int i = 0; i < 8; i++) {
                    int x = vs[i], y = vt[(i & ~mask) | selector];
                    boolean opposite = (x ^ y) < 0;
                    int delta = opposite ? x + y : x - y;
                    boolean low = opposite ? delta <= (fn == 0x26 ? -1 : 0) : y < 0;
                    boolean high = opposite ? y < 0 : delta >= 0;
                    if (low) selected |= 1 << i;
                    if (high) selected |= 256 << i;
                    if (fn == 0x25) {
                        if (opposite) flags |= 1 << i;
                        if (opposite && delta == -1) extension |= 1 << i;
                        if (delta != 0 && !(opposite && delta == -1)) flags |= 256 << i;
                    }
                    int value = opposite ? (low ? (fn == 0x26 ? ~y : -y) : x) : (high ? y : x);
                    result[i] = (short) value;
                    accumulator[i] = (accumulator[i] & ~65535L) | (value & 65535);
                }
                compare = selected;
                clipExtension = extension;
                carry = flags;
            }
            case 0x27 -> { // VMRG
                for (int i = 0; i < 8; i++) {
                    int x = vs[i], y = vt[(i & ~mask) | selector];
                    int value = (compare & (1 << i)) != 0 ? x : y;
                    result[i] = (short) value;
                    accumulator[i] = (accumulator[i] & ~65535L) | (value & 65535);
                }
                carry = 0;
            }
            default -> { return false; }
        }
        System.arraycopy(result, 0, vd, 0, 8);
        return true;
    }

    private void products(int fn, short[] vs, short[] vt, short[] res, int mask, int selector) {
        long[] acc = accumulator;
        boolean add = (fn & 8) != 0;
        if ((fn & 4) == 0) {
            boolean signedOut = (fn & 1) == 0;
            if (mask == 0 && signedOut) {
                if (!add) {
                    for (int i = 0; i < 8; i++) {
                        long value = ((2L * vs[i] * vt[i] + 32768L) << 16) >> 16;
                        acc[i] = value;
                        res[i] = (short) saturate((int) (value >> 16));
                    }
                } else {
                    for (int i = 0; i < 8; i++) {
                        long value = ((2L * vs[i] * vt[i] + acc[i]) << 16) >> 16;
                        acc[i] = value;
                        res[i] = (short) saturate((int) (value >> 16));
                    }
                }
            } else if (mask == 7 && signedOut) {
                int fixed = vt[selector];
                if (!add) {
                    for (int i = 0; i < 8; i++) {
                        long value = ((2L * vs[i] * fixed + 32768L) << 16) >> 16;
                        acc[i] = value;
                        res[i] = (short) saturate((int) (value >> 16));
                    }
                } else {
                    for (int i = 0; i < 8; i++) {
                        long value = ((2L * vs[i] * fixed + acc[i]) << 16) >> 16;
                        acc[i] = value;
                        res[i] = (short) saturate((int) (value >> 16));
                    }
                }
            } else {
                for (int i = 0; i < 8; i++) {
                    int y = mask == 0 ? vt[i] : mask == 7 ? vt[selector] : vt[(i & ~mask) | selector];
                    long sum = 2L * vs[i] * y + (add ? acc[i] : 32768L);
                    long value = (sum << 16) >> 16;
                    acc[i] = value;
                    int high = (int) (value >> 16);
                    res[i] = (short) (signedOut ? saturate(high) : high < 0 ? 0 : high > 32767 ? 65535 : high);
                }
            }
        } else if ((fn & 1) != 0) { // VMUDM / VMADM and VMUDH / VMADH
            boolean upper = (fn & 2) != 0;
            boolean broadcast = mask == 7;
            int fixed = broadcast ? vt[selector] : 0;
            for (int i = 0; i < 8; i++) {
                int y = mask == 0 ? vt[i] : broadcast ? fixed : vt[(i & ~mask) | selector];
                long product = upper ? (long) (vs[i] * y) << 16 : vs[i] * (y & 65535);
                long sum = product + (add ? acc[i] : 0);
                long value = (sum << 16) >> 16;
                acc[i] = value;
                res[i] = (short) saturate((int) (value >> 16));
            }
        } else { // VMUDL / VMADL and VMUDN / VMADN
            boolean low = (fn & 2) == 0;
            boolean broadcast = mask == 7;
            int fixed = broadcast ? vt[selector] : 0;
            for (int i = 0; i < 8; i++) {
                int x = vs[i] & 65535;
                int y = mask == 0 ? vt[i] : broadcast ? fixed : vt[(i & ~mask) | selector];
                int product = low ? (x * (y & 65535)) >>> 16 : x * y;
                long sum = product + (add ? acc[i] : 0);
                long value = (sum << 16) >> 16;
                acc[i] = value;
                int high = (int) (value >> 16);
                res[i] = (short) (add && high != (short) high ? high < 0 ? 0 : 65535 : sum);
            }
        }
    }

    private static int saturate(int value) {
        return Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, value));
    }

    void saveState(StateCodec.Writer out) {
        for (short[] v : registers) out.writeShorts(v);
        out.writeLongs(accumulator);
        out.writeInt(carry);
        out.writeInt(compare);
        out.writeInt(clipExtension);
        out.writeInt(reciprocal);
        out.writeInt(upper);
        out.writeBoolean(doublePrecision);
    }

    void loadState(StateCodec.Reader in) {
        for (short[] v : registers) in.readShorts(v);
        in.readLongs(accumulator);
        carry = in.readInt();
        compare = in.readInt();
        clipExtension = in.readInt();
        reciprocal = in.readInt();
        upper = in.readInt();
        doublePrecision = in.readBoolean();
    }
}
