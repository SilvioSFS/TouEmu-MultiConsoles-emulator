// SPDX-License-Identifier: MIT
package org.emu.n64;

import org.emu.core.StateCodec;

import java.util.Arrays;

/** Signal processor with independent IMEM and DMEM. */
final class Rsp {
    private static final int INVALID_INSTRUCTION = -1;
    private final byte[] memory;
    private final N64Memory bus;
    private final int[] r = new int[32];
    // IMEM words are reused by microcode loops; -1 is a harmless miss for that unsupported word.
    private final int[] instructionCache = new int[1024];
    private final RspVectors vectors = new RspVectors();
    private int pc, nextPc, status;
    private boolean breakRaised;

    Rsp(N64Memory bus, byte[] memory) {
        this.memory = memory;
        this.bus = bus;
    }

    void reset() {
        Arrays.fill(r, 0);
        Arrays.fill(instructionCache, INVALID_INSTRUCTION);
        vectors.reset();
        setPc(0);
        status = 1;
    }

    int pc() { return pc; }
    int status() { return status; }
    boolean halted() { return (status & 1) != 0; }
    boolean breakRaised() { return breakRaised; }

    /** Executes up to {@code steps} RSP instructions with hot state in locals; returns true if BREAK raised SP IRQ. */
    boolean run(int steps) {
        runInternal(steps);
        return breakRaised;
    }

    int runCounted(int steps) {
        return runInternal(steps);
    }

    private int runInternal(int steps) {
        breakRaised = false;
        int remaining = steps;
        int[] regs = this.r;
        int[] cache = this.instructionCache;
        byte[] mem = this.memory;
        RspVectors vec = this.vectors;
        int localPc = this.pc;
        int localNextPc = this.nextPc;
        while (remaining > 0 && (status & 1) == 0) {
            int address = localPc;
            int slot = localPc >>> 2;
            int instruction = cache[slot];
            if (instruction == INVALID_INSTRUCTION) {
                int at = 4096 + localPc;
                instruction = (int) N64Memory.BE_INT.get(mem, at);
                cache[slot] = instruction;
            }
            localPc = localNextPc;
            localNextPc = (localNextPc + 4) & 0xffc;
            int op = instruction >>> 26;
            if (op == 18 && (instruction & (1 << 25)) != 0) {
                if (!vec.execute(instruction)) {
                    this.pc = localPc;
                    this.nextPc = localNextPc;
                    throw unsupported(instruction, address);
                }
                remaining--;
                continue;
            }
            if (op == 50 || op == 58) {
                if (!vec.transfer(mem, instruction, regs[(instruction >>> 21) & 31])) {
                    this.pc = localPc;
                    this.nextPc = localNextPc;
                    throw unsupported(instruction, address);
                }
                remaining--;
                continue;
            }
            if (op == 0) {
                int fn = instruction & 63;
                if (instruction == 0) { remaining--; continue; }
                int rd = (instruction >>> 11) & 31;
                if (fn == 8 || fn == 9) { // JR / JALR
                    int target = regs[(instruction >>> 21) & 31] & 0xffc;
                    if (fn == 9 && rd != 0) regs[rd] = (address + 8) & 0xffc;
                    localNextPc = target;
                    remaining--;
                    continue;
                }
                if (fn != 13) {
                    int rs = regs[(instruction >>> 21) & 31];
                    int rtVal = regs[(instruction >>> 16) & 31];
                    int res;
                    boolean handled = true;
                    switch (fn) {
                        case 0 -> res = rtVal << ((instruction >>> 6) & 31);
                        case 2 -> res = rtVal >>> ((instruction >>> 6) & 31);
                        case 3 -> res = rtVal >> ((instruction >>> 6) & 31);
                        case 4 -> res = rtVal << rs;
                        case 6 -> res = rtVal >>> rs;
                        case 7 -> res = rtVal >> rs;
                        case 32, 33 -> res = rs + rtVal;
                        case 34, 35 -> res = rs - rtVal;
                        case 36 -> res = rs & rtVal;
                        case 37 -> res = rs | rtVal;
                        case 38 -> res = rs ^ rtVal;
                        case 39 -> res = ~(rs | rtVal);
                        case 42 -> res = rs < rtVal ? 1 : 0;
                        case 43 -> res = Integer.compareUnsigned(rs, rtVal) < 0 ? 1 : 0;
                        default -> { res = 0; handled = false; }
                    }
                    if (handled) {
                        if (rd != 0) regs[rd] = res;
                        remaining--;
                        continue;
                    }
                }
            } else if (op == 8 || op == 9) { // ADDI / ADDIU
                int rt = (instruction >>> 16) & 31;
                if (rt != 0) regs[rt] = regs[(instruction >>> 21) & 31] + (short) instruction;
                remaining--;
                continue;
            } else if (op == 35) { // LW
                int rt = (instruction >>> 16) & 31;
                if (rt != 0) regs[rt] = load(regs[(instruction >>> 21) & 31] + (short) instruction, 4);
                remaining--;
                continue;
            } else if (op == 43) { // SW
                store(regs[(instruction >>> 21) & 31] + (short) instruction, 4, regs[(instruction >>> 16) & 31]);
                remaining--;
                continue;
            } else if (op == 33 || op == 37) { // LH / LHU
                int rt = (instruction >>> 16) & 31;
                if (rt != 0) {
                    int val = load(regs[(instruction >>> 21) & 31] + (short) instruction, 2);
                    regs[rt] = op == 33 ? (short) val : val;
                }
                remaining--;
                continue;
            } else if (op == 41) { // SH
                store(regs[(instruction >>> 21) & 31] + (short) instruction, 2, regs[(instruction >>> 16) & 31]);
                remaining--;
                continue;
            } else if (op == 5) { // BNE
                if (regs[(instruction >>> 21) & 31] != regs[(instruction >>> 16) & 31]) {
                    localNextPc = (localPc + ((short) instruction) * 4) & 0xffc;
                }
                remaining--;
                continue;
            } else if (op == 4) { // BEQ
                if (regs[(instruction >>> 21) & 31] == regs[(instruction >>> 16) & 31]) {
                    localNextPc = (localPc + ((short) instruction) * 4) & 0xffc;
                }
                remaining--;
                continue;
            } else if (op == 2 || op == 3) { // J / JAL
                if (op == 3) regs[31] = (address + 8) & 0xffc;
                localNextPc = (instruction << 2) & 0xffc;
                remaining--;
                continue;
            } else if (op == 12 || op == 13 || op == 14) { // ANDI / ORI / XORI
                int rt = (instruction >>> 16) & 31;
                if (rt != 0) {
                    int rs = regs[(instruction >>> 21) & 31];
                    int imm = instruction & 0xffff;
                    regs[rt] = op == 12 ? (rs & imm) : op == 13 ? (rs | imm) : (rs ^ imm);
                }
                remaining--;
                continue;
            } else if (op == 15) { // LUI
                int rt = (instruction >>> 16) & 31;
                if (rt != 0) regs[rt] = ((short) instruction) << 16;
                remaining--;
                continue;
            } else if (op == 6 || op == 7) { // BLEZ / BGTZ
                int rs = regs[(instruction >>> 21) & 31];
                if (op == 6 ? rs <= 0 : rs > 0) {
                    localNextPc = (localPc + ((short) instruction) * 4) & 0xffc;
                }
                remaining--;
                continue;
            }
            // Fallback to full step() for remaining scalar/CP0/BREAK/LB/SB instructions.
            this.pc = address;
            this.nextPc = localPc;
            if (step()) {
                breakRaised = true;
                return steps - remaining + 1;
            }
            localPc = this.pc;
            localNextPc = this.nextPc;
            remaining--;
        }
        this.pc = localPc;
        this.nextPc = localNextPc;
        return steps - remaining;
    }

    void setPc(int value) {
        pc = value & 0xffc;
        nextPc = (pc + 4) & 0xffc;
    }

    /** Invalidate cached instruction words in the SP's 8 KiB DMEM/IMEM address space. */
    void invalidateInstructions(int spOffset, int length) {
        int start = Math.max(4096, spOffset) - 4096;
        int end = Math.min(8192, spOffset + length) - 4096;
        if (start < end) Arrays.fill(instructionCache, start >>> 2, (end + 3) >>> 2, INVALID_INSTRUCTION);
    }

    void command(int value) {
        if ((value & 1) != 0) status &= ~1;
        if ((value & 2) != 0) status |= 1;
        if ((value & 4) != 0) status &= ~2;
        if ((value & 128) != 0) status &= ~64;
        if ((value & 256) != 0) status |= 64;
        for (int i = 0; i < 8; i++) {
            if ((value & (0x200 << (2 * i))) != 0) status &= ~(128 << i);
            if ((value & (0x400 << (2 * i))) != 0) status |= 128 << i;
        }
    }

    /** Returns whether BREAK requested the SP interrupt. */
    boolean step() {
        if ((status & 1) != 0) return false;
        int address = pc;
        int slot = pc >>> 2;
        int instruction = instructionCache[slot];
        if (instruction == INVALID_INSTRUCTION) {
            int at = 4096 + pc;
            instruction = (memory[at] << 24) | ((memory[at + 1] & 255) << 16)
                    | ((memory[at + 2] & 255) << 8) | (memory[at + 3] & 255);
            instructionCache[slot] = instruction;
        }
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
                    case 4 -> set(rd, r[rt] << rs);
                    case 6 -> set(rd, r[rt] >>> rs);
                    case 7 -> set(rd, r[rt] >> rs);
                    case 8 -> nextPc = rs & 0xffc;
                    case 9 -> { set(rd, (address + 8) & 0xffc); nextPc = rs & 0xffc; }
                    case 13 -> {
                        status |= 3;
                        return (status & 64) != 0;
                    }
                    case 32, 33 -> set(rd, rs + r[rt]);
                    case 34, 35 -> set(rd, rs - r[rt]);
                    case 36 -> set(rd, rs & r[rt]);
                    case 37 -> set(rd, rs | r[rt]);
                    case 38 -> set(rd, rs ^ r[rt]);
                    case 39 -> set(rd, ~(rs | r[rt]));
                    case 42 -> set(rd, rs < r[rt] ? 1 : 0);
                    case 43 -> set(rd, Integer.compareUnsigned(rs, r[rt]) < 0 ? 1 : 0);
                    default -> throw unsupported(instruction, address);
                }
            }
            case 1 -> {
                if ((rt & ~17) != 0) throw unsupported(instruction, address);
                if ((rt & 16) != 0) set(31, (address + 8) & 0xffc);
                if ((rs < 0) == ((rt & 1) == 0)) nextPc = (pc + immediate * 4) & 0xffc;
            }
            case 2, 3 -> {
                if ((instruction >>> 26) == 3) set(31, (address + 8) & 0xffc);
                nextPc = (instruction << 2) & 0xffc;
            }
            case 4 -> { if (rs == r[rt]) nextPc = (pc + immediate * 4) & 0xffc; }
            case 5 -> { if (rs != r[rt]) nextPc = (pc + immediate * 4) & 0xffc; }
            case 6 -> { if (rs <= 0) nextPc = (pc + immediate * 4) & 0xffc; }
            case 7 -> { if (rs > 0) nextPc = (pc + immediate * 4) & 0xffc; }
            case 8, 9 -> set(rt, rs + immediate);
            case 10 -> set(rt, rs < immediate ? 1 : 0);
            case 11 -> set(rt, Integer.compareUnsigned(rs, immediate) < 0 ? 1 : 0);
            case 12 -> set(rt, rs & (instruction & 0xffff));
            case 13 -> set(rt, rs | (instruction & 0xffff));
            case 14 -> set(rt, rs ^ (instruction & 0xffff));
            case 15 -> set(rt, immediate << 16);
            case 16 -> {
                if (rd >= 16) throw unsupported(instruction, address);
                int register = (rd < 8 ? 0x04040000 : 0x04100000) + (rd & 7) * 4;
                switch ((instruction >>> 21) & 31) {
                    case 0 -> set(rt, (int) bus.read(register, 4));
                    case 4 -> bus.write(register, 4, r[rt]);
                    default -> throw unsupported(instruction, address);
                }
            }
            case 18 -> {
                int element = (instruction >>> 7) & 15;
                switch ((instruction >>> 21) & 31) {
                    case 0 -> set(rt, vectors.read(rd, element));
                    case 2 -> set(rt, vectors.control(rd));
                    case 4 -> vectors.write(rd, element, r[rt]);
                    case 6 -> vectors.setControl(rd, r[rt]);
                    default -> {
                        if (!vectors.execute(instruction)) throw unsupported(instruction, address);
                    }
                }
            }
            case 50, 58 -> {
                if (!vectors.transfer(memory, instruction, rs)) throw unsupported(instruction, address);
            }
            case 32 -> set(rt, (byte) load(rs + immediate, 1));
            case 33 -> set(rt, (short) load(rs + immediate, 2));
            case 35 -> set(rt, load(rs + immediate, 4));
            case 36 -> set(rt, load(rs + immediate, 1));
            case 37 -> set(rt, load(rs + immediate, 2));
            case 40 -> store(rs + immediate, 1, r[rt]);
            case 41 -> store(rs + immediate, 2, r[rt]);
            case 43 -> store(rs + immediate, 4, r[rt]);
            default -> throw unsupported(instruction, address);
        }
        return false;
    }

    private int load(int address, int size) {
        int base = address & 4095;
        if (base <= 4096 - size) {
            if (size == 4) return (int) N64Memory.BE_INT.get(memory, base);
            if (size == 2) return ((short) N64Memory.BE_SHORT.get(memory, base)) & 0xffff;
            if (size == 1) return memory[base] & 255;
        }
        int value = 0;
        for (int i = 0; i < size; i++) value = (value << 8) | (memory[(address + i) & 4095] & 255);
        return value;
    }

    private void store(int address, int size, int value) {
        int base = address & 4095;
        if (base <= 4096 - size) {
            if (size == 4) {
                N64Memory.BE_INT.set(memory, base, value);
                return;
            }
            if (size == 2) {
                N64Memory.BE_SHORT.set(memory, base, (short) value);
                return;
            }
            if (size == 1) {
                memory[base] = (byte) value;
                return;
            }
        }
        for (int i = size - 1; i >= 0; i--) {
            memory[(address + i) & 4095] = (byte) value;
            value >>>= 8;
        }
    }

    private void set(int register, int value) {
        if (register != 0) r[register] = value;
    }

    private static UnsupportedOperationException unsupported(int instruction, int pc) {
        return new UnsupportedOperationException(String.format("RSP: instrução %08x em %03x", instruction, pc));
    }

    void saveState(StateCodec.Writer out) {
        out.writeInts(r);
        out.writeInt(pc);
        out.writeInt(nextPc);
        out.writeInt(status);
        out.writeBoolean(breakRaised);
        vectors.saveState(out);
    }

    void loadState(StateCodec.Reader in) {
        in.readInts(r);
        r[0] = 0;
        pc = in.readInt() & 0xffc;
        nextPc = in.readInt() & 0xffc;
        status = in.readInt();
        breakRaised = in.readBoolean();
        vectors.loadState(in);
        Arrays.fill(instructionCache, INVALID_INSTRUCTION);
    }
}
