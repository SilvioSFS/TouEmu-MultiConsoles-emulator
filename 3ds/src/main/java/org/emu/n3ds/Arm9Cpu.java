// SPDX-License-Identifier: MIT
package org.emu.n3ds;

import org.emu.core.StateCodec;

import java.util.Arrays;

/**
 * Clean-room ARM946E-S (ARMv5TE) processor for the Nintendo 3DS ARM9 security/I/O coprocessor.
 * Executes ARM instructions against N3dsMemory's ARM9 physical bus (RAM, ITCM, DTCM, boot9, PXI).
 */
public final class Arm9Cpu {
    private static final int FLAG_N = 1 << 31;
    private static final int FLAG_Z = 1 << 30;
    private static final int FLAG_C = 1 << 29;
    private static final int FLAG_V = 1 << 28;

    private final N3dsMemory mem;
    private final int[] r = new int[16];
    private int cpsr = 0xD3; // Supervisor, IRQ/FIQ masked
    private boolean halted = true;
    private long executedInstructions;

    public Arm9Cpu(N3dsMemory mem) {
        this.mem = mem;
    }

    public void reset(int startPc, boolean startHalted) {
        Arrays.fill(r, 0);
        r[13] = N3dsMemory.ARM9_DTCM_BASE + 0x3F00;
        r[15] = startPc;
        cpsr = 0xD3;
        halted = startHalted;
        executedInstructions = 0;
    }

    public boolean isHalted() { return halted; }
    public void setHalted(boolean halted) { this.halted = halted; }
    public int reg(int index) { return r[index & 15]; }
    public void setReg(int index, int value) { r[index & 15] = value; }
    public int cpsr() { return cpsr; }
    public long executedInstructions() { return executedInstructions; }

    void saveState(StateCodec.Writer w) {
        w.writeInts(r);
        w.writeInt(cpsr);
        w.writeBoolean(halted);
        w.writeLong(executedInstructions);
    }

    void loadState(StateCodec.Reader rd) {
        rd.readInts(r);
        cpsr = rd.readInt();
        halted = rd.readBoolean();
        executedInstructions = rd.readLong();
    }

    public int step() {
        if (halted) return 1;
        int pc = r[15];
        int insn = mem.arm9Read32(pc);
        r[15] = pc + 4;
        executedInstructions++;
        if (!condPassed(insn >>> 28)) return 1;

        int bits27_25 = (insn >>> 25) & 7;
        if ((insn & 0x0FFF_FFF0) == 0x012F_FF10) { // BX
            int target = r[insn & 15];
            r[15] = target & ~3;
            return 3;
        }
        if (bits27_25 == 5) { // B / BL
            if ((insn & (1 << 24)) != 0) r[14] = pc + 4;
            int offset = ((insn << 8) >> 6);
            r[15] = pc + 8 + offset;
            return 3;
        }
        if ((insn & 0x0FC0_00F0) == 0x0000_0090) { // MUL / MLA
            int rd = (insn >>> 16) & 15;
            int rn = (insn >>> 12) & 15;
            int rs = (insn >>> 8) & 15;
            int rm = insn & 15;
            int res = r[rm] * r[rs] + ((insn & (1 << 21)) != 0 ? r[rn] : 0);
            r[rd] = res;
            if ((insn & (1 << 20)) != 0) setNZ(res);
            return 2;
        }
        if (bits27_25 == 0 || bits27_25 == 1) { // Data processing
            execDataProc(insn, pc);
            return 1;
        }
        if (bits27_25 == 2 || bits27_25 == 3) { // LDR / STR
            execSingleTransfer(insn, pc);
            return 2;
        }
        if (bits27_25 == 4) { // LDM / STM
            execBlockTransfer(insn);
            return 3;
        }
        if (bits27_25 == 7 && ((insn >>> 24) & 1) == 1) { // SWI -> halt cleanly in HLE
            halted = true;
            return 2;
        }
        return 1;
    }

    private void execDataProc(int insn, int pc) {
        int op = (insn >>> 21) & 15;
        boolean s = (insn & (1 << 20)) != 0;
        int rn = (insn >>> 16) & 15;
        int rd = (insn >>> 12) & 15;
        int op1 = rn == 15 ? pc + 8 : r[rn];
        int carry = (cpsr & FLAG_C) != 0 ? 1 : 0;
        int op2;
        boolean shiftCarry = carry != 0;
        if ((insn & (1 << 25)) != 0) {
            int imm = insn & 0xFF;
            int rot = ((insn >>> 8) & 15) * 2;
            op2 = Integer.rotateRight(imm, rot);
            if (rot != 0) shiftCarry = op2 < 0;
        } else {
            int rm = insn & 15;
            int val = rm == 15 ? pc + 8 : r[rm];
            int stype = (insn >>> 5) & 3;
            int amt = (insn & 0x10) != 0 ? (r[(insn >>> 8) & 15] & 0xFF) : ((insn >>> 7) & 31);
            if (stype == 0) { // LSL
                op2 = amt == 0 ? val : (amt < 32 ? val << amt : 0);
                if (amt > 0 && amt <= 32) shiftCarry = ((val >>> (32 - amt)) & 1) != 0;
            } else if (stype == 1) { // LSR
                int a = amt == 0 && (insn & 0x10) == 0 ? 32 : amt;
                op2 = a == 0 ? val : (a < 32 ? val >>> a : 0);
                if (a > 0 && a <= 32) shiftCarry = ((val >>> (a - 1)) & 1) != 0;
            } else if (stype == 2) { // ASR
                int a = amt == 0 && (insn & 0x10) == 0 ? 32 : amt;
                op2 = a >= 32 ? (val >> 31) : (val >> a);
                if (a > 0) shiftCarry = ((val >> Math.min(a - 1, 31)) & 1) != 0;
            } else { // ROR/RRX
                if (amt == 0 && (insn & 0x10) == 0) {
                    shiftCarry = (val & 1) != 0;
                    op2 = (carry << 31) | (val >>> 1);
                } else {
                    int a = amt & 31;
                    op2 = Integer.rotateRight(val, a);
                    if (amt != 0) shiftCarry = op2 < 0;
                }
            }
        }
        int res = 0;
        boolean write = true;
        boolean arith = false;
        boolean cOut = shiftCarry;
        boolean vOut = (cpsr & FLAG_V) != 0;
        switch (op) {
            case 0 -> res = op1 & op2;
            case 1 -> res = op1 ^ op2;
            case 2 -> { res = op1 - op2; arith = true; cOut = Integer.compareUnsigned(op1, op2) >= 0; vOut = ((op1 ^ op2) & (op1 ^ res)) < 0; }
            case 3 -> { res = op2 - op1; arith = true; cOut = Integer.compareUnsigned(op2, op1) >= 0; vOut = ((op2 ^ op1) & (op2 ^ res)) < 0; }
            case 4 -> { res = op1 + op2; arith = true; cOut = (Integer.toUnsignedLong(op1) + Integer.toUnsignedLong(op2)) > 0xFFFF_FFFFL; vOut = ((~(op1 ^ op2)) & (op1 ^ res)) < 0; }
            case 5 -> { res = op1 + op2 + carry; arith = true; cOut = (Integer.toUnsignedLong(op1) + Integer.toUnsignedLong(op2) + carry) > 0xFFFF_FFFFL; vOut = ((~(op1 ^ op2)) & (op1 ^ res)) < 0; }
            case 6 -> { res = op1 - op2 - (1 - carry); arith = true; cOut = Integer.toUnsignedLong(op1) >= Integer.toUnsignedLong(op2) + (1 - carry); vOut = ((op1 ^ op2) & (op1 ^ res)) < 0; }
            case 8 -> { res = op1 & op2; write = false; }
            case 9 -> { res = op1 ^ op2; write = false; }
            case 10 -> { res = op1 - op2; write = false; arith = true; cOut = Integer.compareUnsigned(op1, op2) >= 0; vOut = ((op1 ^ op2) & (op1 ^ res)) < 0; }
            case 11 -> { res = op1 + op2; write = false; arith = true; cOut = (Integer.toUnsignedLong(op1) + Integer.toUnsignedLong(op2)) > 0xFFFF_FFFFL; vOut = ((~(op1 ^ op2)) & (op1 ^ res)) < 0; }
            case 12 -> res = op1 | op2;
            case 13 -> res = op2;
            case 14 -> res = op1 & ~op2;
            case 15 -> res = ~op2;
            default -> { }
        }
        if (write) r[rd] = rd == 15 ? (res & ~3) : res;
        if (s && rd != 15) {
            setNZ(res);
            if (cOut) cpsr |= FLAG_C; else cpsr &= ~FLAG_C;
            if (arith) {
                if (vOut) cpsr |= FLAG_V; else cpsr &= ~FLAG_V;
            }
        }
    }

    private void execSingleTransfer(int insn, int pc) {
        boolean pre = (insn & (1 << 24)) != 0;
        boolean up = (insn & (1 << 23)) != 0;
        boolean byt = (insn & (1 << 22)) != 0;
        boolean wb = (insn & (1 << 21)) != 0;
        boolean load = (insn & (1 << 20)) != 0;
        int rn = (insn >>> 16) & 15;
        int rd = (insn >>> 12) & 15;
        int base = rn == 15 ? pc + 8 : r[rn];
        int off = (insn & (1 << 25)) == 0 ? (insn & 0xFFF) : (r[insn & 15] << ((insn >>> 7) & 31));
        int delta = up ? off : -off;
        int addr = pre ? base + delta : base;
        if (load) {
            int val = byt ? mem.arm9Read8(addr) : mem.arm9Read32(addr);
            r[rd] = rd == 15 ? (val & ~3) : val;
        } else {
            int val = rd == 15 ? pc + 12 : r[rd];
            if (byt) mem.arm9Write8(addr, val); else mem.arm9Write32(addr, val);
        }
        if ((!pre || wb) && rn != 15 && (!load || rn != rd)) {
            r[rn] = base + delta;
        }
    }

    private void execBlockTransfer(int insn) {
        boolean pre = (insn & (1 << 24)) != 0;
        boolean up = (insn & (1 << 23)) != 0;
        boolean wb = (insn & (1 << 21)) != 0;
        boolean load = (insn & (1 << 20)) != 0;
        int rn = (insn >>> 16) & 15;
        int mask = insn & 0xFFFF;
        int count = Integer.bitCount(mask);
        int base = r[rn];
        int addr = up ? (pre ? base + 4 : base) : (pre ? base - count * 4 : base - count * 4 + 4);
        for (int i = 0; i < 16; i++) {
            if ((mask & (1 << i)) == 0) continue;
            if (load) r[i] = mem.arm9Read32(addr);
            else mem.arm9Write32(addr, r[i]);
            addr += 4;
        }
        if (wb && (!load || (mask & (1 << rn)) == 0)) {
            r[rn] = up ? base + count * 4 : base - count * 4;
        }
    }

    private void setNZ(int res) {
        cpsr = (cpsr & ~(FLAG_N | FLAG_Z)) | (res < 0 ? FLAG_N : 0) | (res == 0 ? FLAG_Z : 0);
    }

    private boolean condPassed(int cond) {
        boolean n = (cpsr & FLAG_N) != 0;
        boolean z = (cpsr & FLAG_Z) != 0;
        boolean c = (cpsr & FLAG_C) != 0;
        boolean v = (cpsr & FLAG_V) != 0;
        return switch (cond) {
            case 0 -> z;
            case 1 -> !z;
            case 2 -> c;
            case 3 -> !c;
            case 4 -> n;
            case 5 -> !n;
            case 6 -> v;
            case 7 -> !v;
            case 8 -> c && !z;
            case 9 -> !c || z;
            case 10 -> n == v;
            case 11 -> n != v;
            case 12 -> !z && (n == v);
            case 13 -> z || (n != v);
            default -> true;
        };
    }
}
