// SPDX-License-Identifier: MIT
package org.emu.nds;

import org.emu.core.StateCodec;

import java.util.Arrays;
import java.util.Locale;

/** ARM946E-S (core 0) and ARM7TDMI (core 1). PC points at the next fetch between steps. */
final class ArmCpu {
    private static final byte OP_ALU_REG_SHIFT = 0;
    private static final byte OP_ALU_IMM = 1;
    private static final byte OP_LDR_STR_IMM = 2;
    private static final byte OP_LDR_STR_REG = 3;
    private static final byte OP_BLOCK = 4;
    private static final byte OP_BRANCH = 5;
    private static final byte OP_COPROC_SWI = 6;
    private static final byte OP_EXTRA = 7;
    private static final byte OP_MISC_REG = 8;
    private static final byte OP_MISC_IMM = 9;
    private static final byte[] ARM_TABLE = buildArmTable();

    private static byte[] buildArmTable() {
        byte[] table = new byte[4096];
        for (int key = 0; key < 4096; key++) {
            int hi = key >>> 4;       // bits 27..20
            int lo = key & 15;        // bits 7..4
            int group = (hi >>> 5) & 7;
            if (group == 5) table[key] = OP_BRANCH;
            else if (group == 4) table[key] = OP_BLOCK;
            else if (group == 2) table[key] = OP_LDR_STR_IMM;
            else if (group == 3) table[key] = OP_LDR_STR_REG;
            else if (group >= 6) table[key] = OP_COPROC_SWI;
            else if (group == 0 && (lo & 9) == 9) table[key] = OP_EXTRA;
            else {
                int op = (hi >>> 1) & 15;
                boolean s = (hi & 1) != 0;
                if (op >= 8 && op <= 11 && !s) table[key] = group == 1 ? OP_MISC_IMM : OP_MISC_REG;
                else table[key] = group == 1 ? OP_ALU_IMM : OP_ALU_REG_SHIFT;
            }
        }
        return table;
    }

    private final DsMemory bus;
    private final byte[] mainRam;
    private final byte[] arm7Ram;
    private final byte[] cacheAttrs;
    private final Arm9Cache codeCache;
    private final Arm9Cache dataCache;
    private final boolean[] busPending;
    private final boolean[] busHalted;
    private final int core;
    private final int[] r = new int[16];
    private final int[] sp = new int[32], lr = new int[32], spsr = new int[32], fiq = new int[5];
    private int control;
    private int directIrqs;
    boolean thumb, n, z, c, v, q, shiftCarry;
    private boolean idleLoop;
    private boolean intrWaitActive;
    private int intrWaitFlags;
    private final ArmJit jit;
    private boolean blockCacheEnabled = true;
    private long executedCycles;

    ArmCpu(DsMemory bus, int core) {
        this(bus, core, null);
    }

    ArmCpu(DsMemory bus, int core, org.emu.core.JitAsyncCompiler sharedCompiler) {
        this.bus = bus;
        this.mainRam = bus.mainRam();
        this.arm7Ram = bus.arm7Ram();
        this.cacheAttrs = bus.cacheAttributes();
        this.codeCache = bus.codeCache();
        this.dataCache = bus.dataCache();
        this.busPending = bus.pending;
        this.busHalted = bus.halted;
        this.core = core;
        this.jit = new ArmJit(bus, core, sharedCompiler);
    }

    boolean isJitEnabled() { return jit.isJitEnabled(); }
    void setJitEnabled(boolean enabled) { jit.setJitEnabled(enabled); }
    boolean isBlockCacheEnabled() { return blockCacheEnabled; }
    void setBlockCacheEnabled(boolean enabled) { this.blockCacheEnabled = enabled; }
    int jitCompiledBlocks() { return jit.compiledBlockCount(); }
    long jitExecutions() { return jit.jitExecutions(); }
    org.emu.core.JitStats.Snapshot jitStats() { return jit.statsSnapshot(); }
    void recordIdleSkip(int cycles) { jit.stats().recordIdleSkip(cycles); }
    void setJitCodeBudgetBytes(long bytes) { jit.setCodeBudgetBytes(bytes); }
    void setJitAsyncEnabled(boolean enabled) { jit.setAsyncEnabled(enabled); }
    void setJitCompileThreshold(int threshold) { jit.setCompileThreshold(threshold); }
    boolean awaitJitIdle(long timeoutMs) { return jit.awaitIdle(timeoutMs); }
    String lastJitCompileThreadName() { return jit.lastCompileThreadName(); }
    long executedCycles() { return executedCycles; }
    void closeJit() { jit.close(); }

    void reset(int entry) {
        for (int[] bank : new int[][] {r, sp, lr, spsr, fiq}) Arrays.fill(bank, 0);
        control = 31;
        directIrqs = 0;
        idleLoop = false;
        intrWaitActive = false;
        intrWaitFlags = 0;
        n = z = c = v = q = false;
        r[13] = core == 0 ? 0x03002f7c : 0x0380fd80;
        sp[18] = core == 0 ? 0x03003f80 : 0x0380ff80;
        sp[19] = core == 0 ? 0x03003fc0 : 0x0380ffc0;
        r[14] = r[12] = entry;
        exchange(entry);
        executedCycles = 0L;
        jit.clear();
    }

    /** Runs up to {@code maxSteps} cycles without returning to the bus scheduler unless an event occurs. */
    int runSlice(int maxSteps) {
        int[] regs = r;
        byte[] main = mainRam;
        byte[] wram7 = arm7Ram;
        byte[] attrs = cacheAttrs;
        boolean[] pendingArr = busPending;
        boolean[] haltedArr = busHalted;
        int cIdx = core;
        Arm9Cache icache = codeCache;
        Arm9Cache dcache = dataCache;
        int ran = 0;
        ArmJit.CachedBlock prevBlock = null;
        boolean tryJitThisSlice = blockCacheEnabled;
        while (ran < maxSteps) {
            if (directIrqs > 0 || pendingArr[cIdx] || haltedArr[cIdx] || idleLoop) {
                break;
            }
            int pc = regs[15];
            if (!thumb && tryJitThisSlice) {
                int remaining = maxSteps - ran;
                if (remaining >= 2) {
                    ArmJit.CachedBlock block = jit.lookupLinkedOrDecode(prevBlock, pc);
                    if (block != null) {
                        if (block.length <= remaining) {
                            int stepRan = jit.executeBlock(block, this, regs, remaining);
                            ran += stepRan;
                            prevBlock = jit.lastChainedBlock();
                            if (cIdx == 0) {
                                int stalls = icache.stalls + dcache.stalls;
                                if (stalls != 0) {
                                    ran += stalls;
                                    icache.stalls = dcache.stalls = 0;
                                }
                            }
                            if (bus.syncEvent) break;
                            continue;
                        }
                        // Avoid decoding/allocating suffix blocks one instruction at a time at slice tails:
                        // return to the scheduler if we already made progress, or interpret the tiny remainder directly.
                        if (ran >= 2) {
                            break;
                        }
                        tryJitThisSlice = false;
                    }
                } else {
                    tryJitThisSlice = false;
                }
            }
            prevBlock = null;
            int instruction;
            if (!thumb) {
                int region = pc >>> 24;
                if (region == 2) {
                    if (cIdx == 0 && (attrs[(pc >>> 12) & 4095] & 1) != 0) {
                        instruction = icache.read32(pc);
                    } else {
                        instruction = (int) DsMemory.LE_INT.get(main, pc & 0x3ffffc);
                    }
                } else if (cIdx == 1 && region == 3 && (pc >= 0x03800000 || bus.wramControl() == 0)) {
                    instruction = (int) DsMemory.LE_INT.get(wram7, pc & 0xfffc);
                } else {
                    instruction = bus.fetch(cIdx, pc, 4);
                }
                regs[15] = pc + 4;
                int cond = instruction >>> 28;
                if (cond == 14 || (cond < 14 && condition(cond))) executeArm(instruction, pc);
                else if (cond == 15) executeArmUnconditional(instruction, pc);
            } else {
                int region = pc >>> 24;
                if (region == 2) {
                    if (cIdx == 0 && (attrs[(pc >>> 12) & 4095] & 1) != 0) {
                        instruction = icache.read16(pc);
                    } else {
                        instruction = ((short) DsMemory.LE_SHORT.get(main, pc & 0x3ffffe)) & 0xffff;
                    }
                } else if (cIdx == 1 && region == 3 && (pc >= 0x03800000 || bus.wramControl() == 0)) {
                    instruction = ((short) DsMemory.LE_SHORT.get(wram7, pc & 0xfffe)) & 0xffff;
                } else {
                    instruction = bus.fetch(cIdx, pc, 2);
                }
                regs[15] = pc + 2;
                executeThumb(instruction, pc);
            }
            ran++;
            if (cIdx == 0) {
                int stalls = icache.stalls + dcache.stalls;
                if (stalls != 0) {
                    ran += stalls;
                    icache.stalls = dcache.stalls = 0;
                }
            }
            if (bus.syncEvent) {
                break;
            }
        }
        executedCycles += ran;
        return ran;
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
        if (busPending[core]) {
            busHalted[core] = false;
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
        } else if (busHalted[core]) return 1;
        int pc = r[15];
        int instruction;
        if (!thumb) {
            int region = pc >>> 24;
            if (region == 2) {
                instruction = (core == 0 && (cacheAttrs[(pc >>> 12) & 4095] & 1) != 0)
                        ? codeCache.read32(pc)
                        : (int) DsMemory.LE_INT.get(mainRam, pc & 0x3ffffc);
            } else if (core == 1 && region == 3 && (pc >= 0x03800000 || bus.wramControl() == 0)) {
                instruction = (int) DsMemory.LE_INT.get(arm7Ram, pc & 0xfffc);
            } else {
                instruction = bus.fetch(core, pc, 4);
            }
            r[15] = pc + 4;
            int cond = instruction >>> 28;
            if (cond == 14 || (cond < 14 && condition(cond))) executeArm(instruction, pc);
            else if (cond == 15) executeArmUnconditional(instruction, pc);
        } else {
            int region = pc >>> 24;
            if (region == 2) {
                instruction = (core == 0 && (cacheAttrs[(pc >>> 12) & 4095] & 1) != 0)
                        ? codeCache.read16(pc)
                        : ((short) DsMemory.LE_SHORT.get(mainRam, pc & 0x3ffffe)) & 0xffff;
            } else if (core == 1 && region == 3 && (pc >= 0x03800000 || bus.wramControl() == 0)) {
                instruction = ((short) DsMemory.LE_SHORT.get(arm7Ram, pc & 0xfffe)) & 0xffff;
            } else {
                instruction = bus.fetch(core, pc, 2);
            }
            r[15] = pc + 2;
            executeThumb(instruction, pc);
        }
        executedCycles++;
        return 1;
    }

    private void executeArmUnconditional(int instruction, int pc) {
        if (core == 0 && (instruction & 0x0e000000) == 0x0a000000) {
            r[14] = pc + 4;
            exchange(pc + 8 + (instruction << 8 >> 6) + ((instruction >>> 23) & 2) + 1);
        } else if (core != 0 || (instruction & 0x0d70f000) != 0x0550f000) throw unsupported(instruction, pc);
    }

    /** True only after decoding a side-effect-free, unconditional branch to itself. */
    boolean canFastForward() { return idleLoop && !bus.pending[core]; }

    long stateHash() {
        long h = 0xcbf29ce484222325L;
        for (int reg : r) h = (h ^ reg) * 0x100000001b3L;
        h = (h ^ status()) * 0x100000001b3L;
        return h;
    }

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
        int kind = ARM_TABLE[((ins >>> 16) & 0xff0) | ((ins >>> 4) & 0x0f)];
        if (kind == OP_BRANCH) {
            if ((ins & (1 << 24)) != 0) r[14] = pc + 4;
            int target = pc + 8 + (ins << 8 >> 6);
            idleLoop = (ins >>> 28) == 14 && (ins & (1 << 24)) == 0 && target == pc;
            r[15] = target;
            return;
        }
        int rn = (ins >>> 16) & 15;
        int rd = (ins >>> 12) & 15;
        int left = rn == 15 ? pc + 8 : r[rn];
        switch (kind) {
            case OP_LDR_STR_IMM -> {
                int offset = ins & 4095;
                // Fast path for pre-indexed, no-writeback 32-bit aligned Main RAM LDR/STR.
                if ((ins & 0x01600000) == 0x01000000 && rd != 15) {
                    int addr = (ins & (1 << 23)) != 0 ? left + offset : left - offset;
                    if ((addr >>> 24) == 2 && (addr & 3) == 0
                            && (core != 0 || ((cacheAttrs[(addr >>> 12) & 4095] & 2) == 0 && !bus.inDtcm(addr)))) {
                        int idx = addr & 0x3ffffc;
                        if ((ins & (1 << 20)) != 0) r[rd] = (int) DsMemory.LE_INT.get(mainRam, idx);
                        else {
                            DsMemory.LE_INT.set(mainRam, idx, r[rd]);
                            bus.mainCodePages().onWrite(idx);
                        }
                        return;
                    }
                }
                transfer(ins, rn, rd, left, offset, (ins & (1 << 22)) != 0 ? 1 : 4, false);
                return;
            }
            case OP_LDR_STR_REG -> {
                int rm = ins & 15;
                int offset = shift(rm == 15 ? pc + 8 : r[rm], (ins >>> 5) & 3, (ins >>> 7) & 31, true);
                transfer(ins, rn, rd, left, offset, (ins & (1 << 22)) != 0 ? 1 : 4, false);
                return;
            }
            case OP_ALU_IMM -> {
                int rs = (ins >>> 8) & 15;
                int right = Integer.rotateRight(ins & 255, rs * 2);
                int op = (ins >>> 21) & 15;
                boolean s = (ins & (1 << 20)) != 0;
                int value;
                if (!s) {
                    value = aluNoFlags(op, left, right);
                } else {
                    shiftCarry = rs != 0 ? right < 0 : c;
                    value = alu(op, left, right, true);
                    if (op >= 8 && op <= 11) return;
                }
                if (rd == 15) {
                    if (s) status(spsr[control & 31]);
                    value &= thumb ? ~1 : ~3;
                }
                r[rd] = value;
                return;
            }
            case OP_ALU_REG_SHIFT -> {
                int rm = ins & 15;
                int right = rm == 15 ? pc + 8 : r[rm];
                shiftCarry = c;
                if ((ins & 0xff0) != 0) {
                    boolean byRegister = (ins & 16) != 0;
                    if (byRegister && rm == 15) right += 4;
                    right = shift(right, (ins >>> 5) & 3,
                            byRegister ? r[(ins >>> 8) & 15] & 255 : (ins >>> 7) & 31, !byRegister);
                }
                int op = (ins >>> 21) & 15;
                boolean s = (ins & (1 << 20)) != 0;
                int value;
                if (!s) {
                    value = aluNoFlags(op, left, right);
                } else {
                    value = alu(op, left, right, true);
                    if (op >= 8 && op <= 11) return;
                }
                if (rd == 15) {
                    if (s) status(spsr[control & 31]);
                    value &= thumb ? ~1 : ~3;
                }
                r[rd] = value;
                return;
            }
            case OP_BLOCK -> {
                block(rn, ins & 65535, (ins & (1 << 20)) != 0, (ins & (1 << 23)) != 0,
                        (ins & (1 << 24)) != 0, (ins & (1 << 21)) != 0, (ins & (1 << 22)) != 0);
                return;
            }
            case OP_EXTRA -> {
                int rm = ins & 15;
                executeArmExtraLoadStoreOrMul(ins, pc, rn, rd, rm, (ins >>> 8) & 15,
                        left, rm == 15 ? pc + 8 : r[rm], (ins & (1 << 20)) != 0);
                return;
            }
            case OP_MISC_IMM, OP_MISC_REG -> {
                int rs = (ins >>> 8) & 15;
                boolean imm = kind == OP_MISC_IMM;
                int right = imm ? Integer.rotateRight(ins & 255, rs * 2)
                        : ((ins & 15) == 15 ? pc + 8 : r[ins & 15]);
                shiftCarry = imm && rs != 0 ? right < 0 : c;
                executeArmMisc(ins, pc, rn, rd, rs, (ins >>> 21) & 15, imm, left, right);
                return;
            }
            default -> executeArmCoprocessorOrSwi(ins, pc, (ins >>> 25) & 7, rn, rd, ins & 15, (ins & (1 << 20)) != 0);
        }
    }

    private void executeArmCoprocessorOrSwi(int ins, int pc, int group, int rn, int rd, int rm, boolean s) {
        if (group == 6) throw unsupported(ins, pc);
        if (bit(ins, 24)) {
            swi(ins >>> 16 & 255);
        } else if (core == 0 && (ins & 0x0e000f10) == 0x0e000f10) {
            int key = rn << 8 | rm << 4 | (ins >>> 5 & 7);
            if (!s) bus.cpWrite(key, r[rd]);
            else if (rd == 15) status((status() & 0x0fffffff) | (bus.cpRead(key) & 0xf0000000));
            else r[rd] = bus.cpRead(key);
        } else throw unsupported(ins, pc);
    }

    private void executeArmExtraLoadStoreOrMul(int ins, int pc, int rn, int rd, int rm, int rs,
                                               int left, int right, boolean s) {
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
    }

    private void executeArmMisc(int ins, int pc, int rn, int rd, int rs, int op, boolean imm, int left, int right) {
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

    private int aluNoFlags(int op, int a, int b) {
        return switch (op) {
            case 0 -> a & b;
            case 1 -> a ^ b;
            case 2 -> a - b;
            case 3 -> b - a;
            case 4 -> a + b;
            case 5 -> a + b + (c ? 1 : 0);
            case 6 -> a - b - (c ? 0 : 1);
            case 7 -> b - a - (c ? 0 : 1);
            case 12 -> a | b;
            case 13 -> b;
            case 14 -> a & ~b;
            default -> ~b;
        };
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
        if (bus.hasBios(core)) {
            exception(19, 8, r[15]);
            return;
        }
        if (number == 3) {
            r[0] = 0;
        } else if (number == 4 || number == 5) {
            // HLE IntrWait (4) / VBlankIntrWait (5) when BIOS7/BIOS9 is absent (GBATEK).
            int discard = number == 5 ? 1 : r[0];
            int flags = number == 5 ? 1 : r[1];
            bus.enableMasterIrq(core);
            int cur = bus.readIntrCheck(core);
            if (!intrWaitActive) {
                if (discard != 0) {
                    cur &= ~flags;
                    bus.writeIntrCheck(core, cur);
                }
                intrWaitActive = true;
                intrWaitFlags = flags;
            }
            if ((cur & intrWaitFlags) != 0) {
                bus.writeIntrCheck(core, cur & ~intrWaitFlags);
                intrWaitActive = false;
                intrWaitFlags = 0;
            } else {
                r[15] -= thumb ? 2 : 4;
                bus.halted[core] = true;
                bus.syncEvent = true;
            }
        } else if (number == 6) {
            bus.halted[core] = true;
            bus.syncEvent = true;
        } else if (number == 9 && r[1] != 0) {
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
        } else if (number == 13) {
            r[0] = (int) Math.sqrt(Integer.toUnsignedLong(r[0]));
        } else if (number == 14) {
            if (r[2] < 0 || r[2] > 16 * 1024 * 1024) throw unsupported(14, r[15]);
            int crc = r[0] & 65535;
            for (int i = 0; i < (r[2] & ~1); i++) {
                crc ^= bus.read(core, (r[1] & ~1) + i, 1);
                for (int b = 0; b < 8; b++) crc = (crc >>> 1) ^ ((crc & 1) != 0 ? 0xa001 : 0);
            }
            r[0] = crc;
        } else if (number == 15) {
            r[0] = 0; // Retail hardware, no debugger.
        } else if (number == 0x10) {
            swiBitUnPack(r[0], r[1], r[2]);
        } else if (number == 0x11 || number == 0x12) {
            swiLz77UnComp(r[0], r[1], number == 0x12);
        } else if (number == 0x14 || number == 0x15) {
            swiRlUnComp(r[0], r[1], number == 0x15);
        } else if (number == 0x16 || number == 0x18) {
            swiDiffUnFilter(r[0], r[1], number == 0x18);
        } else {
            throw new UnsupportedOperationException("Serviço do DS requer a BIOS ARM" + (core == 0 ? 9 : 7) + " (SWI " + number + ").");
        }
    }

    private void swiBitUnPack(int src, int dst, int infoPtr) {
        int srcLen = bus.read(core, infoPtr, 2);
        int srcWidth = bus.read(core, infoPtr + 2, 1);
        int dstWidth = bus.read(core, infoPtr + 3, 1);
        int dataOffset = bus.read(core, infoPtr + 4, 4);
        boolean zeroDataFlag = (dataOffset & 0x80000000) != 0;
        int offset = dataOffset & 0x7fffffff;
        if (srcWidth == 0 || dstWidth == 0 || srcWidth > 8 || dstWidth > 32) return;
        int srcMask = (1 << srcWidth) - 1;
        int acc = 0, bitPos = 0;
        for (int i = 0; i < srcLen; i++) {
            int b = bus.read(core, src + i, 1);
            for (int sb = 0; sb < 8; sb += srcWidth) {
                int val = (b >>> sb) & srcMask;
                if (val != 0 || zeroDataFlag) val += offset;
                acc |= val << bitPos;
                bitPos += dstWidth;
                if (bitPos >= 32) {
                    bus.write(core, dst, 4, acc);
                    dst += 4;
                    acc = 0;
                    bitPos = 0;
                }
            }
        }
    }

    private void swiLz77UnComp(int src, int dst, boolean vram16) {
        int header = bus.read(core, src, 4);
        int size = header >>> 8;
        if (size <= 0 || size > 4 * 1024 * 1024) return;
        src += 4;
        int written = 0;
        int halfBuf = 0;
        int halfCount = 0;
        while (written < size) {
            int flags = bus.read(core, src++, 1);
            for (int bit = 7; bit >= 0 && written < size; bit--) {
                if ((flags & (1 << bit)) == 0) {
                    int b = bus.read(core, src++, 1);
                    if (vram16) {
                        halfBuf |= b << (halfCount * 8);
                        if (++halfCount == 2) {
                            bus.write(core, dst + written - 1, 2, halfBuf);
                            halfBuf = 0;
                            halfCount = 0;
                        }
                    } else {
                        bus.write(core, dst + written, 1, b);
                    }
                    written++;
                } else {
                    int b1 = bus.read(core, src++, 1);
                    int b2 = bus.read(core, src++, 1);
                    int len = ((b1 >>> 4) & 15) + 3;
                    int disp = (((b1 & 15) << 8) | b2) + 1;
                    for (int k = 0; k < len && written < size; k++) {
                        int ref = written - disp;
                        int val = ref >= 0 ? bus.read(core, dst + ref, 1) : 0;
                        if (vram16) {
                            halfBuf |= val << (halfCount * 8);
                            if (++halfCount == 2) {
                                bus.write(core, dst + written - 1, 2, halfBuf);
                                halfBuf = 0;
                                halfCount = 0;
                            }
                        } else {
                            bus.write(core, dst + written, 1, val);
                        }
                        written++;
                    }
                }
            }
        }
    }

    private void swiRlUnComp(int src, int dst, boolean vram16) {
        int header = bus.read(core, src, 4);
        int size = header >>> 8;
        if (size <= 0 || size > 4 * 1024 * 1024) return;
        src += 4;
        int written = 0;
        int halfBuf = 0;
        int halfCount = 0;
        while (written < size) {
            int flag = bus.read(core, src++, 1);
            boolean compressed = (flag & 0x80) != 0;
            int len = compressed ? (flag & 0x7f) + 3 : (flag & 0x7f) + 1;
            int rep = compressed ? bus.read(core, src++, 1) : 0;
            for (int k = 0; k < len && written < size; k++) {
                int b = compressed ? rep : bus.read(core, src++, 1);
                if (vram16) {
                    halfBuf |= b << (halfCount * 8);
                    if (++halfCount == 2) {
                        bus.write(core, dst + written - 1, 2, halfBuf);
                        halfBuf = 0;
                        halfCount = 0;
                    }
                } else {
                    bus.write(core, dst + written, 1, b);
                }
                written++;
            }
        }
    }

    private void swiDiffUnFilter(int src, int dst, boolean bits16) {
        int header = bus.read(core, src, 4);
        int size = header >>> 8;
        if (size <= 0 || size > 4 * 1024 * 1024) return;
        src += 4;
        int step = bits16 ? 2 : 1;
        int acc = 0;
        for (int off = 0; off < size; off += step) {
            acc = (acc + bus.read(core, src + off, step)) & (bits16 ? 0xffff : 0xff);
            bus.write(core, dst + off, step, acc);
        }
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

    void saveState(StateCodec.Writer out) {
        out.writeInts(r);
        out.writeInts(sp);
        out.writeInts(lr);
        out.writeInts(spsr);
        out.writeInts(fiq);
        out.writeInt(control);
        out.writeInt(directIrqs);
        out.writeBoolean(thumb);
        out.writeBoolean(n);
        out.writeBoolean(z);
        out.writeBoolean(c);
        out.writeBoolean(v);
        out.writeBoolean(q);
        out.writeBoolean(shiftCarry);
        out.writeBoolean(idleLoop);
    }

    void loadState(StateCodec.Reader in) {
        in.readInts(r);
        in.readInts(sp);
        in.readInts(lr);
        in.readInts(spsr);
        in.readInts(fiq);
        control = in.readInt();
        directIrqs = in.readInt();
        thumb = in.readBoolean();
        n = in.readBoolean();
        z = in.readBoolean();
        c = in.readBoolean();
        v = in.readBoolean();
        q = in.readBoolean();
        shiftCarry = in.readBoolean();
        idleLoop = in.readBoolean();
        intrWaitActive = false;
        intrWaitFlags = 0;
        jit.clear();
    }

    // ---- JIT helpers (package-private for hidden bytecode classes) ----

    boolean canContinueSlice() {
        return !thumb && directIrqs == 0 && !busPending[core] && !busHalted[core] && !idleLoop;
    }

    void execDecodedArm(int instruction, int pc) {
        int cond = instruction >>> 28;
        if (cond == 14 || (cond < 14 && condition(cond))) executeArm(instruction, pc);
        else if (cond == 15) executeArmUnconditional(instruction, pc);
    }

    void jitCmp(int a, int b) {
        int nb = ~b;
        int result = a + nb + 1;
        n = result < 0;
        z = result == 0;
        c = Integer.toUnsignedLong(a) + Integer.toUnsignedLong(nb) + 1 > 0xffffffffL;
        v = ((a ^ result) & (nb ^ result)) < 0;
    }

    void jitCmn(int a, int b) {
        int result = a + b;
        n = result < 0;
        z = result == 0;
        c = Integer.toUnsignedLong(a) + Integer.toUnsignedLong(b) > 0xffffffffL;
        v = ((a ^ result) & (b ^ result)) < 0;
    }

    void jitNz(int val) {
        n = val < 0;
        z = val == 0;
    }

    boolean jitCond(int cond) {
        return condition(cond);
    }

    void jitExchange(int address) {
        exchange(address);
    }

    int jitLdr32(int addr) {
        if ((addr >>> 24) == 2 && (addr & 3) == 0
                && (core != 0 || ((cacheAttrs[(addr >>> 12) & 4095] & 2) == 0 && !bus.inDtcm(addr)))) {
            return (int) DsMemory.LE_INT.get(mainRam, addr & 0x3ffffc);
        }
        return load(addr, 4);
    }

    void jitStr32(int addr, int value) {
        if ((addr >>> 24) == 2 && (addr & 3) == 0
                && (core != 0 || ((cacheAttrs[(addr >>> 12) & 4095] & 2) == 0 && !bus.inDtcm(addr)))) {
            int idx = addr & 0x3ffffc;
            DsMemory.LE_INT.set(mainRam, idx, value);
            bus.mainCodePages().onWriteFast(idx);
            return;
        }
        bus.write(core, addr & ~3, 4, value);
    }

    int jitLdr8(int addr) {
        if ((addr >>> 24) == 2
                && (core != 0 || ((cacheAttrs[(addr >>> 12) & 4095] & 2) == 0 && !bus.inDtcm(addr)))) {
            return mainRam[addr & 0x3fffff] & 255;
        }
        return load(addr, 1);
    }

    void jitStr8(int addr, int value) {
        if ((addr >>> 24) == 2
                && (core != 0 || ((cacheAttrs[(addr >>> 12) & 4095] & 2) == 0 && !bus.inDtcm(addr)))) {
            int idx = addr & 0x3fffff;
            mainRam[idx] = (byte) value;
            bus.mainCodePages().onWriteFast(idx);
            return;
        }
        bus.write(core, addr, 1, value);
    }

    boolean canContinueBlock(boolean inMainRam, int startPage, int endPage, int startVer, int endVer, int globalVer) {
        if (bus.syncEvent || busHalted[core] || busPending[core]) return false;
        if (core == 0 && (codeCache.stalls | dataCache.stalls) != 0) return false;
        return (inMainRam ? bus.mainCodePages() : bus.arm7CodePages())
                .isValidFast(startPage, endPage, startVer, endVer, globalVer);
    }

    boolean canContinueBlockPages(boolean inMainRam, int[] pages, int[] vers, int globalVer) {
        if (bus.syncEvent || busHalted[core] || busPending[core]) return false;
        if (core == 0 && (codeCache.stalls | dataCache.stalls) != 0) return false;
        return (inMainRam ? bus.mainCodePages() : bus.arm7CodePages())
                .isValidPages(pages, vers, globalVer);
    }
}
