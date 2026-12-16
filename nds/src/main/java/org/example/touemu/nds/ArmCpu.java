package org.example.touemu.nds;

import java.util.Arrays;
import java.util.Locale;

/** ARM946E-S (core 0) and ARM7TDMI (core 1). PC points at the next fetch between steps. */
final class ArmCpu {
    private final DsMemory bus;
    private final int core;
    private final int[] r = new int[16];
    private final int[] sp = new int[32], lr = new int[32], spsr = new int[32], fiq = new int[5];
    private int control;
    private int directIrqs;
    private boolean thumb, n, z, c, v, q, shiftCarry;
    private boolean idleLoop;

    ArmCpu(DsMemory bus, int core) {
        this.bus = bus;
        this.core = core;
    }

    void reset(int entry) {
        for (int[] bank : new int[][] {r, sp, lr, spsr, fiq}) Arrays.fill(bank, 0);
        control = 31;
        directIrqs = 0;
        idleLoop = false;
        n = z = c = v = q = false;
        r[13] = core == 0 ? 0x03002f7c : 0x0380fd80;
        sp[18] = core == 0 ? 0x03003f80 : 0x0380ff80;
        sp[19] = core == 0 ? 0x03003fc0 : 0x0380ffc0;
        r[14] = r[12] = entry;
        exchange(entry);
    }

    int step() {
        idleLoop = false;
        if (directIrqs > 0 && (control & 31) == 18 && r[15] == bus.vector(core) + 0x20) {
            // Return from the application IRQ handler when no external BIOS is available.
            block(13, 0x500f, true, true, false, true, false);
            r[15] = r[14] - 4;
            status(spsr[18]);
            directIrqs--;
        }
        if (bus.pending[core]) {
            bus.halted[core] = false;
            if ((control & 128) == 0 && bus.masterEnabled(core)) {
                exception(18, 24, r[15] + 4);
                if (!bus.hasBios(core)) {
                    int handler = bus.irqHandler(core);
                    if (handler == 0) throw new UnsupportedOperationException("Interrupção do DS sem rotina registrada. Confira a BIOS.");
                    block(13, 0x500f, false, false, true, true, false);
                    r[12] = 0x04000000;
                    r[14] = bus.vector(core) + 0x20;
                    directIrqs++;
                    exchange(handler);
                }
            }
        } else if (bus.halted[core]) return 1;
        int pc = r[15];
        int instruction = bus.fetch(core, pc, thumb ? 2 : 4);
        r[15] += thumb ? 2 : 4;
        if (thumb) executeThumb(instruction, pc);
        else if ((instruction >>> 28) == 14 || condition(instruction >>> 28)) executeArm(instruction, pc);
        else if (instruction >>> 28 == 15) {
            if (core == 0 && (instruction & 0x0e000000) == 0x0a000000) {
                r[14] = pc + 4;
                exchange(pc + 8 + (instruction << 8 >> 6) + ((instruction >>> 23) & 2) + 1);
            } else if (core != 0 || (instruction & 0x0d70f000) != 0x0550f000) throw unsupported(instruction, pc);
        }
        return 1;
    }

    /** True only after decoding a side-effect-free, unconditional branch to itself. */
    boolean canFastForward() { return idleLoop && !bus.pending[core]; }

    private int status() {
        return control | (thumb ? 32 : 0) | (n ? 1 << 31 : 0) | (z ? 1 << 30 : 0)
                | (c ? 1 << 29 : 0) | (v ? 1 << 28 : 0) | (q ? 1 << 27 : 0);
    }

    private void status(int value) {
        int old = control & 31, next = value & 31;
        if (old != next) {
            if ((old == 17) != (next == 17)) {
                for (int i = 0; i < 5; i++) {
                    int tmp = r[8 + i];
                    r[8 + i] = fiq[i];
                    fiq[i] = tmp;
                }
            }
            int from = old == 16 ? 31 : old, to = next == 16 ? 31 : next;
            sp[from] = r[13];
            lr[from] = r[14];
            r[13] = sp[to];
            r[14] = lr[to];
        }
        control = value & 0xdf;
        thumb = bit(value, 5);
        n = value < 0;
        z = bit(value, 30);
        c = bit(value, 29);
        v = bit(value, 28);
        q = bit(value, 27);
    }

    private void exception(int mode, int offset, int link) {
        spsr[mode] = status();
        status((status() & ~63) | mode | 128);
        r[14] = link;
        r[15] = bus.vector(core) + offset;
    }

    private boolean condition(int code) {
        boolean yes = switch (code >>> 1) {
            case 0 -> z;
            case 1 -> c;
            case 2 -> n;
            case 3 -> v;
            case 4 -> c && !z;
            case 5 -> n == v;
            case 6 -> !z && n == v;
            default -> true;
        };
        return yes != bit(code, 0);
    }

    private void executeArm(int ins, int pc) {
        int rn = ins >>> 16 & 15, rd = ins >>> 12 & 15, rm = ins & 15, rs = ins >>> 8 & 15;
        int left = register(rn, pc);
        boolean s = bit(ins, 20);
        switch (ins >>> 25 & 7) {
            case 5 -> {
                if (bit(ins, 24)) r[14] = pc + 4;
                int target = pc + 8 + (ins << 8 >> 6);
                idleLoop = (ins >>> 28) == 14 && !bit(ins, 24) && target == pc;
                r[15] = target;
                return;
            }
            case 4 -> {
                block(rn, ins & 65535, s, bit(ins, 23), bit(ins, 24), bit(ins, 21), bit(ins, 22));
                return;
            }
            case 2, 3 -> {
                int offset = bit(ins, 25) ? shift(register(rm, pc), ins >>> 5 & 3, ins >>> 7 & 31, true) : ins & 4095;
                transfer(ins, rn, rd, left, offset, bit(ins, 22) ? 1 : 4, false);
                return;
            }
            case 6 -> throw unsupported(ins, pc);
            case 7 -> {
                if (bit(ins, 24)) {
                    swi(ins >>> 16 & 255);
                } else if (core == 0 && (ins & 0x0e000f10) == 0x0e000f10) {
                    int key = rn << 8 | rm << 4 | (ins >>> 5 & 7);
                    if (!s) bus.cpWrite(key, r[rd]);
                    else if (rd == 15) status((status() & 0x0fffffff) | (bus.cpRead(key) & 0xf0000000));
                    else r[rd] = bus.cpRead(key);
                } else throw unsupported(ins, pc);
                return;
            }
        }

        int op = ins >>> 21 & 15;
        boolean imm = bit(ins, 25);
        int right = register(rm, pc);
        if (!imm && bit(ins, 7) && bit(ins, 4)) {
            int kind = ins >>> 5 & 3;
            if (kind != 0) {
                int offset = bit(ins, 22) ? (ins >>> 4 & 240) | rm : right;
                int size = kind == 2 ? 1 : 2;
                transfer(ins, rn, rd, left, offset, size, kind != 1);
            } else if ((ins & 0x0fc00000) == 0) {
                int value = right * r[rs] + (bit(ins, 21) ? r[rd] : 0);
                r[rn] = value;
                if (s) flags(value);
            } else if ((ins & 0x0f800000) == 0x00800000) {
                long value = bit(ins, 22) ? (long) right * r[rs] : Integer.toUnsignedLong(right) * Integer.toUnsignedLong(r[rs]);
                if (bit(ins, 21)) value += ((long) r[rn] << 32) | Integer.toUnsignedLong(r[rd]);
                r[rd] = (int) value;
                r[rn] = (int) (value >>> 32);
                if (s) { z = value == 0; n = value < 0; }
            } else if ((ins & 0x0fb00ff0) == 0x01000090) {
                int size = bit(ins, 22) ? 1 : 4;
                int value = load(left, size);
                bus.write(core, left & -size, size, right);
                r[rd] = value;
            } else throw unsupported(ins, pc);
            return;
        }
        shiftCarry = c;
        if (imm) {
            right = Integer.rotateRight(ins & 255, rs * 2);
            if (rs != 0) shiftCarry = right < 0;
        }
        if (op >= 8 && op <= 11 && !s) {
            int code = ins & 0x0ffffff0;
            if (code == 0x012fff10 || (core == 0 && code == 0x012fff30)) {
                if (bit(ins, 5)) r[14] = pc + 4;
                exchange(right);
            } else if ((ins & 0x0fbf0fff) == 0x010f0000) {
                r[rd] = bit(ins, 22) ? spsr[control & 31] : status();
            } else if ((ins & 0x0db0f000) == 0x0120f000 && (imm || (ins & 0xff0) == 0)) {
                int mask = (bit(rn, 3) ? 0xf8000000 : 0) | (bit(rn, 0) && (control & 31) != 16 ? 255 : 0);
                if (bit(ins, 22)) spsr[control & 31] = (spsr[control & 31] & ~mask) | (right & mask);
                else status((status() & ~mask) | (right & mask));
            } else if (core == 0 && (ins & 0x0fff0ff0) == 0x016f0f10) {
                r[rd] = Integer.numberOfLeadingZeros(right);
            } else if (core == 0 && (ins & 0x0f9000f0) == 0x01000050) {
                int rhs = bit(ins, 22) ? saturate(2L * left) : left;
                r[rd] = saturate(bit(ins, 21) ? (long) right - rhs : (long) right + rhs);
            } else if (core == 0 && (ins & 0x0f900090) == 0x01000080) {
                int x = (short) (right >> (bit(ins, 5) ? 16 : 0));
                int y = (short) (r[rs] >> (bit(ins, 6) ? 16 : 0));
                long result = op == 9 ? ((long) right * y >> 16) : x * y;
                if (op == 10) {
                    result += ((long) r[rn] << 32) | Integer.toUnsignedLong(r[rd]);
                    r[rd] = (int) result;
                    r[rn] = (int) (result >> 32);
                } else {
                    if (op == 8 || (op == 9 && !bit(ins, 5))) result += r[rd];
                    if (result != (int) result) q = true;
                    r[rn] = (int) result;
                }
            } else throw unsupported(ins, pc);
            return;
        }
        if (!imm) {
            boolean byRegister = bit(ins, 4);
            if (byRegister && rm == 15) right += 4;
            right = shift(right, ins >>> 5 & 3, byRegister ? r[rs] & 255 : ins >>> 7 & 31, !byRegister);
        }
        int value = alu(op, left, right, s);
        if (op >= 8 && op <= 11) return;
        if (rd == 15) {
            if (s) status(spsr[control & 31]);
            value &= thumb ? ~1 : ~3;
        }
        r[rd] = value;
    }

    private int saturate(long value) {
        if (value == (int) value) return (int) value;
        q = true;
        return value < 0 ? Integer.MIN_VALUE : Integer.MAX_VALUE;
    }

    private int load(int address, int size) {
        int value = bus.read(core, address & -size, size);
        return size == 4 ? Integer.rotateRight(value, address * 8) : value;
    }

    private void transfer(int ins, int rn, int rd, int base, int offset, int size, boolean signed) {
        int next = bit(ins, 23) ? base + offset : base - offset;
        int address = bit(ins, 24) ? next : base;
        boolean read = bit(ins, 20);
        if (signed && !read) {
            if (core != 0 || rd >= 14) throw unsupported(ins, r[15] - 4);
            read = size == 1;
            if (read) {
                r[rd] = load(address, 4);
                r[rd + 1] = load(address + 4, 4);
            } else {
                bus.write(core, address, 4, r[rd]);
                bus.write(core, address + 4, 4, r[rd + 1]);
            }
        } else if (read) {
            int value = load(address, size);
            if (signed) value = size == 1 ? (byte) value : (short) value;
            if (rd == 15) loadPc(value);
            else r[rd] = value;
        } else bus.write(core, address & -size, size, r[rd] + (rd == 15 ? 8 : 0));
        if ((!bit(ins, 24) || bit(ins, 21)) && (!read || rd != rn)) r[rn] = next;
    }

    private void loadPc(int value) {
        if (core == 0) exchange(value);
        else r[15] = value & (thumb ? ~1 : ~3);
    }

    private void block(int rn, int list, boolean load, boolean up, boolean pre, boolean writeBack, boolean restore) {
        int bytes = Integer.bitCount(list) * 4;
        int next = up ? r[rn] + bytes : r[rn] - bytes;
        int address = ((up ? r[rn] : next) & ~3) + (up == pre ? 4 : 0);
        int saved = status();
        if (restore && (!load || !bit(list, 15))) status((saved & ~31) | 31);
        int target = 0;
        for (int mask = list; mask != 0; mask &= mask - 1) {
            int i = Integer.numberOfTrailingZeros(mask);
            if (!load) bus.write(core, address, 4, r[i] + (i == 15 ? 8 : 0));
            else if (i == 15) target = bus.read(core, address, 4);
            else r[i] = bus.read(core, address, 4);
            address += 4;
        }
        if (restore) status(saved);
        if (writeBack && (!load || !bit(list, rn))) r[rn] = next;
        if (load && bit(list, 15)) {
            if (restore) {
                status(spsr[control & 31]);
                r[15] = target & (thumb ? ~1 : ~3);
            } else loadPc(target);
        }
    }

    private int shift(int value, int kind, int amount, boolean immediate) {
        shiftCarry = c;
        if (amount == 0) {
            if (!immediate || kind == 0) return value;
            if (kind == 3) {
                shiftCarry = bit(value, 0);
                return (value >>> 1) | (c ? Integer.MIN_VALUE : 0);
            }
            amount = 32;
        }
        switch (kind) {
            case 0 -> {
                shiftCarry = amount <= 32 && bit(value, 32 - amount);
                return amount < 32 ? value << amount : 0;
            }
            case 1 -> {
                shiftCarry = amount <= 32 && bit(value, amount - 1);
                return amount < 32 ? value >>> amount : 0;
            }
            case 2 -> {
                shiftCarry = bit(value, Math.min(31, amount - 1));
                return value >> Math.min(31, amount);
            }
            default -> {
                int rotated = Integer.rotateRight(value, amount);
                shiftCarry = rotated < 0;
                return rotated;
            }
        }
    }

    private int alu(int op, int a, int b, boolean set) {
        if (op >= 2 && op <= 7 || op == 10 || op == 11) {
            if (op == 3 || op == 7) { int tmp = a; a = b; b = tmp; }
            boolean subtract = op == 2 || op == 3 || op == 6 || op == 7 || op == 10;
            if (subtract) b = ~b;
            int carry = op >= 5 && op <= 7 ? (c ? 1 : 0) : (subtract ? 1 : 0);
            int result = a + b + carry;
            if (set) {
                flags(result);
                c = Integer.toUnsignedLong(a) + Integer.toUnsignedLong(b) + carry > 0xffffffffL;
                v = ((a ^ result) & (b ^ result)) < 0;
            }
            return result;
        }
        int value = switch (op) {
            case 0, 8 -> a & b;
            case 1, 9 -> a ^ b;
            case 12 -> a | b;
            case 13 -> b;
            case 14 -> a & ~b;
            default -> ~b;
        };
        if (set) {
            flags(value);
            c = shiftCarry;
        }
        return value;
    }

    private void executeThumb(int ins, int pc) {
        int rd = ins & 7, rs = ins >>> 3 & 7, rn = ins >>> 6 & 7;
        int high = ins >>> 8 & 7, imm = ins & 255;
        int group = ins >>> 11;
        switch (group) {
            case 0, 1, 2 -> {
                r[rd] = shift(r[rs], group, ins >>> 6 & 31, true);
                flags(r[rd]);
                c = shiftCarry;
            }
            case 3 -> r[rd] = alu(bit(ins, 9) ? 2 : 4, r[rs], bit(ins, 10) ? rn : r[rn], true);
            case 4 -> { r[high] = imm; flags(imm); }
            case 5 -> alu(10, r[high], imm, true);
            case 6, 7 -> r[high] = alu(group == 6 ? 4 : 2, r[high], imm, true);
            case 8 -> {
                if (bit(ins, 10)) {
                    rd |= ins >>> 4 & 8;
                    int right = register(ins >>> 3 & 15, pc);
                    switch (ins >>> 8 & 3) {
                        case 0 -> r[rd] = (register(rd, pc) + right) & (rd == 15 ? ~1 : -1);
                        case 1 -> alu(10, register(rd, pc), right, true);
                        case 2 -> r[rd] = right & (rd == 15 ? ~1 : -1);
                        case 3 -> {
                            if (bit(ins, 7)) {
                                if (core != 0) throw unsupported(ins, pc);
                                r[14] = pc + 3;
                            }
                            exchange(right);
                        }
                    }
                } else {
                    int op = ins >>> 6 & 15;
                    shiftCarry = c;
                    switch (op) {
                        case 2, 3, 4, 7 -> {
                            r[rd] = shift(r[rd], op == 7 ? 3 : op - 2, r[rs] & 255, false);
                            c = shiftCarry;
                            flags(r[rd]);
                        }
                        case 8, 10, 11 -> alu(op, r[rd], r[rs], true);
                        case 9 -> r[rd] = alu(2, 0, r[rs], true);
                        case 13 -> { r[rd] *= r[rs]; flags(r[rd]); }
                        default -> r[rd] = alu(op, r[rd], r[rs], true);
                    }
                }
            }
            case 9 -> r[high] = load(((pc + 4) & ~3) + imm * 4, 4);
            case 10, 11 -> {
                int address = r[rs] + r[rn];
                int type = ins >>> 9 & 7;
                int size = switch (type) { case 0, 4 -> 4; case 1, 5, 7 -> 2; default -> 1; };
                if (type < 3) bus.write(core, address & -size, size, r[rd]);
                else {
                    int data = load(address, size);
                    r[rd] = type == 3 ? (byte) data : type == 7 ? (short) data : data;
                }
            }
            case 12, 13, 14, 15, 16, 17, 18, 19 -> {
                int size = group >= 18 || group < 14 ? 4 : group < 16 ? 1 : 2;
                int address = group >= 18 ? r[13] + imm * 4 : r[rs] + (ins >>> 6 & 31) * size;
                if (group >= 18) rd = high;
                if (bit(ins, 11)) r[rd] = load(address, size);
                else bus.write(core, address & -size, size, r[rd]);
            }
            case 20, 21 -> r[high] = (group == 20 ? (pc + 4) & ~3 : r[13]) + imm * 4;
            case 22, 23 -> {
                if ((ins & 0xff00) == 0xb000) r[13] += (imm & 127) * (bit(ins, 7) ? -4 : 4);
                else if ((ins & 0xf600) == 0xb400) {
                    boolean pop = bit(ins, 11);
                    block(13, imm | (bit(ins, 8) ? pop ? 32768 : 16384 : 0), pop, pop, !pop, true, false);
                } else throw unsupported(ins, pc);
            }
            case 24, 25 -> block(high, imm, bit(ins, 11), true, false, true, false);
            case 26, 27 -> {
                int cc = ins >>> 8 & 15;
                if (cc == 15) swi(imm);
                else if (cc == 14) throw unsupported(ins, pc);
                else if (condition(cc)) r[15] = pc + 4 + (byte) imm * 2;
            }
            case 28 -> {
                int target = pc + 4 + (ins << 21 >> 20);
                idleLoop = target == pc;
                r[15] = target;
            }
            case 30 -> r[14] = pc + 4 + (ins << 21 >> 9);
            case 29, 31 -> {
                if (group == 29 && core != 0) throw unsupported(ins, pc);
                int target = r[14] + (ins & 2047) * 2;
                r[14] = pc + 3;
                exchange(group == 29 ? target & ~3 : target | 1);
            }
        }
    }

    private void swi(int number) {
        if (bus.hasBios(core)) exception(19, 8, r[15]);
        else if (number == 3) r[0] = 0;
        else if (number == 6) bus.halted[core] = true;
        else if (number == 9 && r[1] != 0) {
            int a = r[0];
            r[0] = a / r[1];
            r[1] = a % r[1];
            r[3] = Math.abs(r[0]);
        } else if (number == 11 || number == 12) {
            int size = number == 12 || bit(r[2], 26) ? 4 : 2;
            boolean fill = bit(r[2], 24);
            int from = r[0] & -size, to = r[1] & -size;
            for (int i = 0; i < (r[2] & 0x1fffff); i++) {
                bus.write(core, to, size, bus.read(core, from, size));
                if (!fill) from += size;
                to += size;
            }
        } else if (number == 13) r[0] = (int) Math.sqrt(Integer.toUnsignedLong(r[0]));
        else if (number == 14) {
            if (r[2] < 0 || r[2] > 16 * 1024 * 1024) throw unsupported(14, r[15]);
            int crc = r[0] & 65535;
            for (int i = 0; i < (r[2] & ~1); i++) {
                crc ^= bus.read(core, (r[1] & ~1) + i, 1);
                for (int b = 0; b < 8; b++) crc = (crc >>> 1) ^ ((crc & 1) != 0 ? 0xa001 : 0);
            }
            r[0] = crc;
        } else if (number == 15) r[0] = 0; // Retail hardware, no debugger.
        else throw new UnsupportedOperationException("Serviço do DS requer a BIOS ARM" + (core == 0 ? 9 : 7) + " (SWI " + number + ").");
    }

    private void flags(int value) { n = value < 0; z = value == 0; }

    private void exchange(int address) {
        thumb = bit(address, 0);
        r[15] = address & (thumb ? ~1 : ~3);
    }

    private int register(int index, int pc) { return index == 15 ? pc + (thumb ? 4 : 8) : r[index]; }
    private static boolean bit(int value, int offset) { return (value & (1 << offset)) != 0; }

    private UnsupportedOperationException unsupported(int instruction, int pc) {
        return new UnsupportedOperationException(String.format(Locale.ROOT,
                "ARM%d: instrução %08x em %08x", core == 0 ? 9 : 7, instruction, pc));
    }
}
