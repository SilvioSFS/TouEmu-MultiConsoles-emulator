package org.example.touemu.n64;

import java.util.Arrays;

/** Scalar subset of the signal processor, with independent IMEM and DMEM. */
final class Rsp {
    private static final int DMEM = 0x04000000;
    private static final int IMEM = 0x04001000;
    private final N64Memory bus;
    private final int[] r = new int[32];
    private int pc, nextPc, status;

    Rsp(N64Memory bus) {
        this.bus = bus;
    }

    void reset() {
        Arrays.fill(r, 0);
        setPc(0);
        status = 1;
    }

    int pc() { return pc; }
    int status() { return status; }

    void setPc(int value) {
        pc = value & 0xffc;
        nextPc = (pc + 4) & 0xffc;
    }

    void command(int value) {
        if ((value & 1) != 0) status &= ~1;
        if ((value & 2) != 0) status |= 1;
        if ((value & 4) != 0) status &= ~2;
        if ((value & 128) != 0) status &= ~64;
        if ((value & 256) != 0) status |= 64;
    }

    /** Returns whether BREAK requested the SP interrupt. */
    boolean step() {
        if ((status & 1) != 0) return false;
        int address = pc;
        int instruction = (int) bus.read(IMEM + pc, 4);
        pc = nextPc;
        nextPc = (nextPc + 4) & 0xffc;
        int rs = r[(instruction >>> 21) & 31];
        int rt = (instruction >>> 16) & 31;
        int rd = (instruction >>> 11) & 31;
        int shift = (instruction >>> 6) & 31;
        int immediate = (short) instruction;
        switch (instruction >>> 26) {
            case 0 -> {
                switch (instruction & 63) {
                    case 0 -> set(rd, r[rt] << shift);
                    case 2 -> set(rd, r[rt] >>> shift);
                    case 3 -> set(rd, r[rt] >> shift);
                    case 8 -> nextPc = rs & 0xffc;
                    case 13 -> {
                        status |= 3;
                        return (status & 64) != 0;
                    }
                    case 33 -> set(rd, rs + r[rt]);
                    case 35 -> set(rd, rs - r[rt]);
                    case 36 -> set(rd, rs & r[rt]);
                    case 37 -> set(rd, rs | r[rt]);
                    case 38 -> set(rd, rs ^ r[rt]);
                    default -> throw unsupported(instruction, address);
                }
            }
            case 2, 3 -> {
                if ((instruction >>> 26) == 3) set(31, (address + 8) & 0xffc);
                nextPc = (instruction << 2) & 0xffc;
            }
            case 4 -> { if (rs == r[rt]) nextPc = (pc + immediate * 4) & 0xffc; }
            case 5 -> { if (rs != r[rt]) nextPc = (pc + immediate * 4) & 0xffc; }
            case 9 -> set(rt, rs + immediate);
            case 12 -> set(rt, rs & (instruction & 0xffff));
            case 13 -> set(rt, rs | (instruction & 0xffff));
            case 15 -> set(rt, immediate << 16);
            case 35 -> set(rt, (int) bus.read(dmem(rs + immediate), 4));
            case 43 -> bus.write(dmem(rs + immediate), 4, r[rt]);
            default -> throw unsupported(instruction, address);
        }
        return false;
    }

    private static int dmem(int address) {
        if ((address & 3) != 0) throw new UnsupportedOperationException("Acesso desalinhado no RSP.");
        return DMEM | (address & 0xfff);
    }

    private void set(int register, int value) {
        if (register != 0) r[register] = value;
    }

    private static UnsupportedOperationException unsupported(int instruction, int pc) {
        return new UnsupportedOperationException(String.format("RSP: instrução %08x em %03x", instruction, pc));
    }
}
