// SPDX-License-Identifier: MIT
package org.emu.gamecube;

import org.emu.core.ConsoleClock;
import org.emu.core.DeveloperDiagnostics;
import org.emu.core.StateCodec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Clean-room IBM PowerPC 750CXe / Nintendo GameCube "Gekko" CPU interpreter
 * including IEEE 754 FPU and Gekko Paired Singles (psq_l/psq_st/ps_* + GQR quantization),
 * built strictly from public IBM PowerPC 750CXe / Gekko User's Manual and YAGCD specs.
 */
public final class GekkoCpu {
    private static final int PVR_GEKKO = 0x0008_3214; // Gekko rev 2.2
    private static final int MSR_EE = 1 << 15;
    private static final int MSR_FP = 1 << 13;

    private final GameCubeMemory mem;

    // Integer & control state
    private final int[] gpr = new int[32];
    private final double[] ps0 = new double[32]; // FPR / Paired Single lane 0
    private final double[] ps1 = new double[32]; // Paired Single lane 1
    private int pc;
    private int cr;
    private int lr;
    private int ctr;
    private int xer;
    private int msr = 0x0000_2030; // FP + IR + DR enabled
    private int fpscr;

    // SPRs & Gekko-specific registers
    private final int[] gqr = new int[8];
    private final int[] sr = new int[16];
    private final int[] sprg = new int[4];
    private final int[] ibatU = new int[4];
    private final int[] ibatL = new int[4];
    private final int[] dbatU = new int[4];
    private final int[] dbatL = new int[4];
    private int hid0;
    private int hid2 = 0x2000_0000; // PSE (Paired Singles Enable) on
    private int srr0;
    private int srr1;
    private int dar;
    private int dsisr;
    private int wpar = 0x0C00_8000;
    private int dmaU;
    private int dmaL;
    private int dec = 0x7FFF_FFFF;
    private boolean decPending;
    private long timeBase;
    private int tbCycleRemainder;
    private long totalCpuCycles;
    private double cpi = ConsoleClock.gameCubeCpi();
    private double cycleFracRemainder;

    private boolean reserveValid;
    private int reserveAddr;
    private boolean halted;
    private long executedInstructions;
    private final GekkoJit jit;
    private boolean blockCacheEnabled = true;

    // Opt-in Developer Mode diagnostics (zero overhead when diagTraceEnabled == false)
    private volatile boolean diagTraceEnabled;
    private DeveloperDiagnostics.StallDetector stallDetector;
    private final int[] pcRing = new int[DeveloperDiagnostics.PC_HISTORY_SIZE];
    private int pcRingCursor;
    private int pcRingCount;
    private final long[] opHistogram = new long[64];
    private int diagBlockSampleCounter;
    private long decIrqGenerated;
    private long decIrqServiced;

    public GekkoCpu(GameCubeMemory mem) {
        this.mem = mem;
        this.jit = new GekkoJit(mem);
    }

    public boolean isJitEnabled() { return jit.isJitEnabled(); }
    public void setJitEnabled(boolean enabled) { jit.setJitEnabled(enabled); }
    public boolean isBlockCacheEnabled() { return blockCacheEnabled; }
    public void setBlockCacheEnabled(boolean enabled) { this.blockCacheEnabled = enabled; }
    public int jitCompiledBlocks() { return jit.compiledBlockCount(); }
    public long jitExecutions() { return jit.jitExecutions(); }
    public void setJitCodeBudgetBytes(long bytes) { jit.setCodeBudgetBytes(bytes); }
    public void setJitAsyncEnabled(boolean enabled) { jit.setAsyncEnabled(enabled); }
    public void setJitCompileThreshold(int threshold) { jit.setCompileThreshold(threshold); }
    public boolean awaitJitIdle(long timeoutMs) { return jit.awaitIdle(timeoutMs); }
    public String jitLastCompileThreadName() { return jit.lastCompileThreadName(); }
    public void closeJit() { jit.close(); }

    public void reset(int entryPc, boolean startHalted) {
        Arrays.fill(gpr, 0);
        Arrays.fill(ps0, 0.0);
        Arrays.fill(ps1, 0.0);
        Arrays.fill(gqr, 0);
        Arrays.fill(sr, 0);
        Arrays.fill(sprg, 0);
        gpr[1] = 0x817F_FF00; // Default stack pointer (top of MEM1)
        pc = entryPc;
        cr = 0;
        lr = 0;
        ctr = 0;
        xer = 0;
        msr = 0x0000_2030;
        fpscr = 0;
        hid0 = 0;
        hid2 = 0x2000_0000;
        srr0 = srr1 = dar = dsisr = 0;
        dec = 0x7FFF_FFFF;
        decPending = false;
        timeBase = 0;
        tbCycleRemainder = 0;
        totalCpuCycles = 0;
        cpi = ConsoleClock.gameCubeCpi();
        cycleFracRemainder = 0.0;
        reserveValid = false;
        halted = startHalted;
        executedInstructions = 0;
        clearDiagnosticTrace();
        decIrqGenerated = 0;
        decIrqServiced = 0;
        jit.clear();
    }

    public long totalCpuCycles() { return totalCpuCycles; }
    public int tbCycleRemainder() { return tbCycleRemainder; }
    public double cpi() { return cpi; }
    public void setCpi(double cpi) { this.cpi = Math.max(ConsoleClock.MIN_CPI, Math.min(ConsoleClock.MAX_CPI, cpi)); }

    public void setDiagnosticTracing(boolean enabled) {
        this.diagTraceEnabled = enabled;
    }

    public void setStallDetector(DeveloperDiagnostics.StallDetector detector) {
        this.stallDetector = detector;
    }

    public void clearDiagnosticTrace() {
        Arrays.fill(pcRing, 0);
        pcRingCursor = 0;
        pcRingCount = 0;
        Arrays.fill(opHistogram, 0L);
        Arrays.fill(pcRegionKeys, 0);
        Arrays.fill(pcRegionCounts, 0L);
        cpuJitNanos = 0L;
        cpuInterpNanos = 0L;
    }

    // Zero-allocation 256-byte PC region hotspot sampler (128 slots, sampled every 64 blocks)
    private static final int PC_REGION_SLOTS = 128;
    private static final int PC_REGION_MASK = PC_REGION_SLOTS - 1;
    private final int[] pcRegionKeys = new int[PC_REGION_SLOTS];
    private final long[] pcRegionCounts = new long[PC_REGION_SLOTS];
    private int pcRegionSampleCounter;
    private long cpuJitNanos;
    private long cpuInterpNanos;

    private void recordPcRegionSample(int pcVal, long weight) {
        int region = pcVal & ~0xFF;
        if (region == 0) return;
        int idx = ((region >>> 8) * 0x9E37_79B9) & PC_REGION_MASK;
        for (int probe = 0; probe < 8; probe++) {
            int slot = (idx + probe) & PC_REGION_MASK;
            int k = pcRegionKeys[slot];
            if (k == region) {
                pcRegionCounts[slot] += weight;
                return;
            }
            if (k == 0) {
                pcRegionKeys[slot] = region;
                pcRegionCounts[slot] = weight;
                return;
            }
        }
        // Evict lowest-count slot among first 4 probes so hot regions always dominate
        int victim = idx;
        long minC = pcRegionCounts[idx];
        for (int probe = 1; probe < 4; probe++) {
            int s = (idx + probe) & PC_REGION_MASK;
            if (pcRegionCounts[s] < minC) {
                minC = pcRegionCounts[s];
                victim = s;
            }
        }
        pcRegionKeys[victim] = region;
        pcRegionCounts[victim] = weight;
    }

    public List<DeveloperDiagnostics.PcRegionStat> topPcRegions(int limit) {
        List<DeveloperDiagnostics.PcRegionStat> out = new ArrayList<>();
        for (int i = 0; i < PC_REGION_SLOTS; i++) {
            if (pcRegionKeys[i] != 0 && pcRegionCounts[i] > 0L) {
                int start = pcRegionKeys[i];
                out.add(new DeveloperDiagnostics.PcRegionStat(start, start + 0xFF, pcRegionCounts[i]));
            }
        }
        out.sort(Comparator.comparingLong(DeveloperDiagnostics.PcRegionStat::samples).reversed());
        return out.size() > limit ? out.subList(0, limit) : out;
    }

    public long takeCpuJitNanos() { long v = cpuJitNanos; cpuJitNanos = 0L; return v; }
    public long takeCpuInterpNanos() { long v = cpuInterpNanos; cpuInterpNanos = 0L; return v; }

    public int[] recentPcs() {
        return DeveloperDiagnostics.snapshotRingBuffer(pcRing, pcRingCursor, pcRingCount);
    }

    public List<DeveloperDiagnostics.InstructionFreq> instructionHistogram() {
        List<DeveloperDiagnostics.InstructionFreq> out = new ArrayList<>();
        for (int op = 0; op < opHistogram.length; op++) {
            if (opHistogram[op] > 0) {
                out.add(new DeveloperDiagnostics.InstructionFreq(ppcOpcodeLabel(op), opHistogram[op]));
            }
        }
        out.sort(Comparator.comparingLong(DeveloperDiagnostics.InstructionFreq::count).reversed());
        return out;
    }

    public long decIrqGenerated() { return decIrqGenerated; }
    public long decIrqServiced() { return decIrqServiced; }
    public int dec() { return dec; }
    public void setDec(int value) { this.dec = value; }
    public boolean isDecPending() { return decPending; }
    public int msr() { return msr; }
    public int fpscr() { return fpscr; }
    public void setFpscr(int value) { this.fpscr = value; }
    public void setMsr(int value) { this.msr = value; }

    public int gpr(int i) { return gpr[i & 31]; }
    public void setGpr(int i, int v) { gpr[i & 31] = v; }
    public double fpr(int i) { return ps0[i & 31]; }
    public void setFpr(int i, double v) { ps0[i & 31] = v; }
    public double ps0(int i) { return ps0[i & 31]; }
    public double ps1(int i) { return ps1[i & 31]; }
    public void setPs(int i, double v0, double v1) { ps0[i & 31] = v0; ps1[i & 31] = v1; }
    public int pc() { return pc; }
    public void setPc(int pc) { this.pc = pc; }
    public int lr() { return lr; }
    public int ctr() { return ctr; }
    public int cr() { return cr; }
    public int gqr(int i) { return gqr[i & 7]; }
    public void setGqr(int i, int v) { gqr[i & 7] = v; }
    public long timeBase() { return timeBase; }
    public boolean isHalted() { return halted; }
    public void setHalted(boolean halted) { this.halted = halted; }
    public long executedInstructions() { return executedInstructions; }

    public long stateHash() {
        long h = 0xcbf29ce484222325L;
        for (int reg : gpr) h = (h ^ reg) * 0x100000001b3L;
        h = (h ^ pc) * 0x100000001b3L;
        h = (h ^ cr) * 0x100000001b3L;
        h = (h ^ lr) * 0x100000001b3L;
        h = (h ^ ctr) * 0x100000001b3L;
        h = (h ^ xer) * 0x100000001b3L;
        h = (h ^ msr) * 0x100000001b3L;
        return h;
    }

    void saveState(StateCodec.Writer w) {
        w.writeInts(gpr);
        w.writeDoubles(ps0);
        w.writeDoubles(ps1);
        w.writeInt(pc);
        w.writeInt(cr);
        w.writeInt(lr);
        w.writeInt(ctr);
        w.writeInt(xer);
        w.writeInt(msr);
        w.writeInt(fpscr);
        w.writeInts(gqr);
        w.writeInts(sr);
        w.writeInts(sprg);
        w.writeInts(ibatU); w.writeInts(ibatL);
        w.writeInts(dbatU); w.writeInts(dbatL);
        w.writeInt(hid0); w.writeInt(hid2);
        w.writeInt(srr0); w.writeInt(srr1);
        w.writeInt(dar); w.writeInt(dsisr);
        w.writeInt(wpar); w.writeInt(dmaU); w.writeInt(dmaL);
        w.writeInt(dec);
        w.writeBoolean(decPending);
        w.writeLong(timeBase);
        w.writeInt(tbCycleRemainder);
        w.writeLong(totalCpuCycles);
        w.writeBoolean(reserveValid);
        w.writeInt(reserveAddr);
        w.writeBoolean(halted);
        w.writeLong(executedInstructions);
    }

    void loadState(StateCodec.Reader rd) {
        rd.readInts(gpr);
        rd.readDoubles(ps0);
        rd.readDoubles(ps1);
        pc = rd.readInt();
        cr = rd.readInt();
        lr = rd.readInt();
        ctr = rd.readInt();
        xer = rd.readInt();
        msr = rd.readInt();
        fpscr = rd.readInt();
        rd.readInts(gqr);
        rd.readInts(sr);
        rd.readInts(sprg);
        rd.readInts(ibatU); rd.readInts(ibatL);
        rd.readInts(dbatU); rd.readInts(dbatL);
        hid0 = rd.readInt(); hid2 = rd.readInt();
        srr0 = rd.readInt(); srr1 = rd.readInt();
        dar = rd.readInt(); dsisr = rd.readInt();
        wpar = rd.readInt(); dmaU = rd.readInt(); dmaL = rd.readInt();
        dec = rd.readInt();
        decPending = rd.readBoolean();
        timeBase = rd.readLong();
        tbCycleRemainder = rd.readInt();
        totalCpuCycles = rd.readLong();
        cycleFracRemainder = 0.0;
        reserveValid = rd.readBoolean();
        reserveAddr = rd.readInt();
        halted = rd.readBoolean();
        executedInstructions = rd.readLong();
        jit.clear();
    }

    void setLr(int lr) { this.lr = lr; }
    void setCtr(int ctr) { this.ctr = ctr; }

    /** Evaluates PowerPC conditional branch (bc) condition + optional CTR decrement for GekkoJit. */
    boolean evalBc(int bo, int bi) {
        boolean ctrOk = true;
        if ((bo & 4) == 0) {
            ctr--;
            ctrOk = ((bo & 2) != 0) ? (ctr == 0) : (ctr != 0);
        }
        boolean condOk = ((bo & 16) != 0) || (((cr >>> (31 - bi)) & 1) == ((bo >>> 3) & 1));
        return ctrOk && condOk;
    }

    int execSrawiHelper(int val, int sh, boolean rc) {
        int res = val >> sh;
        setCarry(val < 0 && sh != 0 && (val & ((1 << sh) - 1)) != 0);
        if (rc) setCr0(res);
        return res;
    }

    int execSrawHelper(int val, int shRaw, boolean rc) {
        int sh = shRaw & 63;
        int res = sh >= 32 ? (val >> 31) : (val >> sh);
        boolean ca = val < 0 && sh != 0 && (sh >= 32 || (val & ((1 << sh) - 1)) != 0);
        setCarry(ca);
        if (rc) setCr0(res);
        return res;
    }

    void setCarryHelper(boolean c) {
        setCarry(c);
    }

    /**
     * Decrements DEC by {@code count} ticks and latches {@link #decPending} on any 0 -> 1
     * transition of the sign bit (MSB), per IBM PowerPC 750CL / Gekko User's Manual §4.5.10.
     * DEC continues wrapping freely while negative without re-asserting until a new 0 -> 1 edge.
     */
    private void decrementDec(int count) {
        if (count <= 0) return;
        int prev = dec;
        dec = prev - count;
        boolean crossed = (prev >= 0 && count > (long) prev)
                || (prev < 0 && (long) count > Integer.toUnsignedLong(prev));
        if (crossed) {
            if (!decPending) {
                decIrqGenerated++;
            }
            decPending = true;
        }
    }

    boolean hasPendingDecException() {
        return decPending && mem.hasDecHandler();
    }

    /**
     * Advances CPU cycle count from {@code instructions} executed at configured CPI and derives
     * Timebase (TB) and Decrementer (DEC) ticks at the exact GameCube ratio (CPU / 12 = 40.5 MHz).
     */
    private void advanceClock(int instructions) {
        if (cpi == 1.0 && instructions >= 0 && instructions <= 1_000_000_000) {
            totalCpuCycles += instructions;
            int totalForTb = tbCycleRemainder + instructions;
            if (totalForTb >= ConsoleClock.GAMECUBE_TIMEBASE_DIVISOR) {
                int tbTicks = totalForTb / ConsoleClock.GAMECUBE_TIMEBASE_DIVISOR;
                tbCycleRemainder = totalForTb - tbTicks * ConsoleClock.GAMECUBE_TIMEBASE_DIVISOR;
                timeBase += tbTicks;
                decrementDec(tbTicks);
            } else {
                tbCycleRemainder = totalForTb;
            }
            return;
        }
        long cycles;
        if (cpi == 1.0) {
            cycles = instructions;
        } else {
            double total = cycleFracRemainder + instructions * cpi;
            cycles = (long) total;
            cycleFracRemainder = total - cycles;
        }
        totalCpuCycles += cycles;
        long totalForTb = tbCycleRemainder + cycles;
        if (totalForTb >= ConsoleClock.GAMECUBE_TIMEBASE_DIVISOR) {
            int tbTicks = (int) (totalForTb / ConsoleClock.GAMECUBE_TIMEBASE_DIVISOR);
            tbCycleRemainder = (int) (totalForTb - (long) tbTicks * ConsoleClock.GAMECUBE_TIMEBASE_DIVISOR);
            timeBase += tbTicks;
            decrementDec(tbTicks);
        } else {
            tbCycleRemainder = (int) totalForTb;
        }
    }

    /** Advances Timebase/DEC for idle/halted cycles when the CPU is halted during a frame. */
    void advanceIdleCycles(long cycles) {
        if (cycles <= 0L) return;
        totalCpuCycles += cycles;
        long totalForTb = tbCycleRemainder + cycles;
        int tbTicks = (int) (totalForTb / ConsoleClock.GAMECUBE_TIMEBASE_DIVISOR);
        tbCycleRemainder = (int) (totalForTb - (long) tbTicks * ConsoleClock.GAMECUBE_TIMEBASE_DIVISOR);
        if (tbTicks > 0) {
            timeBase += tbTicks;
            decrementDec(tbTicks);
        }
    }

    void finishBlock(int nextPc, int count) {
        this.pc = nextPc;
        this.executedInstructions += count;
        advanceClock(count);
    }

    void accountBlockCycles(int count) {
        this.executedInstructions += count;
        advanceClock(count);
    }

    boolean isBlockValid(int startPage, int endPage, int startVer, int endVer, int globalVer) {
        if ((msr & MSR_EE) != 0 && (mem.hasPendingExternalInterrupt() || hasPendingDecException())) return false;
        return mem.codePages().isValidFast(startPage, endPage, startVer, endVer, globalVer);
    }

    public org.emu.core.JitStats.Snapshot jitStats() { return jit.statsSnapshot(); }

    public int runSlice(int maxInstructions) {
        return runSlice(maxInstructions, true);
    }

    public int runSlice(int maxInstructions, boolean sampleDiagTail) {
        if (halted) return 0;
        if (!blockCacheEnabled) {
            long t0 = System.nanoTime();
            int n = 0;
            while (n < maxInstructions && !halted) {
                step();
                n++;
            }
            cpuInterpNanos += System.nanoTime() - t0;
            jit.stats().recordInterpInstructions(n);
            return n;
        }
        int n = 0;
        boolean diag = diagTraceEnabled;
        int jitBudget = (diag && sampleDiagTail) ? Math.max(0, maxInstructions - 32) : maxInstructions;
        GekkoJit.CachedBlock prevBlock = null;
        int repeatedIdlePc = 0;
        int repeatedIdleCount = 0;
        int prevStateHash = 0;
        // Mode-transition timer: calls nanoTime() only on JIT <-> Interpreter switches & slice edges
        boolean inJitMode = false;
        long modeStartNs = System.nanoTime();
        while (n < maxInstructions && !halted) {
            boolean ee = (msr & MSR_EE) != 0;
            if (ee && (mem.hasPendingExternalInterrupt() || (decPending && mem.hasDecHandler()))) {
                if (inJitMode) {
                    long now = System.nanoTime();
                    cpuJitNanos += now - modeStartNs;
                    modeStartNs = now;
                    inJitMode = false;
                }
                prevBlock = null;
                repeatedIdleCount = 0;
                step();
                jit.stats().recordInterpInstructions(1);
                n++;
                continue;
            }
            int curPc = pc;
            // Fast-forward unconditional self-branch `b .` (0x48000000) or verified zero-store polling loop
            if ((!diag || n < jitBudget) && curPc == repeatedIdlePc && repeatedIdleCount >= 4) {
                int remaining = (diag ? jitBudget : maxInstructions) - n;
                int skip = remaining;
                if (ee && mem.hasDecHandler()) {
                    if (decPending) {
                        skip = 0;
                    } else if (dec >= 0) {
                        // Stop right before the exact 0 -> -1 TB/DEC edge (1 TB tick = 12 CPU cycles).
                        long cyclesUntilEdge = (long) dec * ConsoleClock.GAMECUBE_TIMEBASE_DIVISOR
                                + (ConsoleClock.GAMECUBE_TIMEBASE_DIVISOR - 1 - tbCycleRemainder);
                        long insnsUntilEdge = cpi == 1.0 ? cyclesUntilEdge
                                : (long) Math.floor(cyclesUntilEdge / cpi);
                        skip = (int) Math.min(remaining, Math.max(0L, insnsUntilEdge));
                    }
                    // If dec < 0 and !decPending, DEC cannot cross 0 -> -1 within one slice (> 2^31 TB ticks).
                }
                if (skip > 1) {
                    accountBlockCycles(skip);
                    jit.stats().recordIdleSkip(skip);
                    n += skip;
                    repeatedIdleCount = 0;
                    continue;
                }
            }
            GekkoJit.CachedBlock block = n < jitBudget ? jit.lookupLinkedOrDecode(prevBlock, curPc) : null;
            int remaining = jitBudget - n;
            // Compute safe instruction budget before DEC can cross 0 -> -1 when EE=1 & handler exists
            int safeBudget = remaining;
            if (ee && mem.hasDecHandler()) {
                if (decPending) {
                    safeBudget = 0;
                } else if (dec >= 0) {
                    long cyclesUntilEdge = (long) dec * ConsoleClock.GAMECUBE_TIMEBASE_DIVISOR
                            + (ConsoleClock.GAMECUBE_TIMEBASE_DIVISOR - 1 - tbCycleRemainder);
                    long insnsUntilEdge = cpi == 1.0 ? cyclesUntilEdge
                            : (long) Math.floor(cyclesUntilEdge / cpi);
                    safeBudget = (int) Math.min(remaining, Math.max(0L, insnsUntilEdge));
                }
            }
            if (block != null && block.length <= safeBudget) {
                if ((++pcRegionSampleCounter & 63) == 0) {
                    recordPcRegionSample(curPc, block.length);
                }
                if (block.hleKind != GekkoHleMemOps.KIND_NONE && org.emu.core.HleMemOpsConfig.isEnabled()) {
                    int hleRan = GekkoHleMemOps.tryExecute(block, this, gpr, mem, safeBudget);
                    if (hleRan > 0) {
                        jit.stats().recordJitInstructions(hleRan);
                        if (diag) {
                            recordPcSample(curPc, block.insns[0], hleRan);
                        }
                        n += hleRan;
                        prevBlock = block;
                        repeatedIdleCount = 0;
                        continue;
                    }
                }
                boolean willRunJit = block.compiled != null && jit.isJitEnabled();
                if (willRunJit != inJitMode) {
                    long now = System.nanoTime();
                    if (inJitMode) cpuJitNanos += now - modeStartNs;
                    else cpuInterpNanos += now - modeStartNs;
                    modeStartNs = now;
                    inJitMode = willRunJit;
                }
                // For idle candidates, cap first 4 iterations to 1 block so idle-skip detects & fast-forwards in O(1)
                int execBudget = (block.idleCandidate && repeatedIdleCount < 4) ? block.length : safeBudget;
                if (diag && ((++diagBlockSampleCounter & 63) == 0)) {
                    recordPcSample(curPc, block.insns[0], block.length * 64);
                }
                int ran;
                if (!diag && !block.idleCandidate && willRunJit) {
                    ran = jit.executeCompiledChain(block, this, gpr, execBudget, ee, mem.hasDecHandler());
                    prevBlock = jit.lastChainedBlock();
                } else {
                    ran = jit.executeBlock(block, this, gpr, execBudget);
                    prevBlock = block;
                }
                n += ran;
                if (block.idleCandidate && pc == curPc) {
                    int h = quickRegHash();
                    if (curPc == repeatedIdlePc && h == prevStateHash) {
                        repeatedIdleCount++;
                    } else {
                        repeatedIdlePc = curPc;
                        prevStateHash = h;
                        repeatedIdleCount = 1;
                    }
                } else {
                    repeatedIdleCount = 0;
                }
            } else {
                if (inJitMode) {
                    long now = System.nanoTime();
                    cpuJitNanos += now - modeStartNs;
                    modeStartNs = now;
                    inJitMode = false;
                }
                prevBlock = null;
                int insn = mem.read32(curPc);
                step();
                jit.stats().recordInterpInstructions(1);
                n++;
                if (insn == 0x4800_0000 && pc == curPc) {
                    if (curPc == repeatedIdlePc) repeatedIdleCount++;
                    else { repeatedIdlePc = curPc; repeatedIdleCount = 1; }
                } else {
                    repeatedIdleCount = 0;
                }
            }
        }
        long endNs = System.nanoTime();
        if (inJitMode) cpuJitNanos += endNs - modeStartNs;
        else cpuInterpNanos += endNs - modeStartNs;
        return n;
    }

    private int quickRegHash() {
        int h = cr;
        for (int i = 0; i < 32; i++) {
            h = h * 31 + gpr[i];
        }
        return h;
    }

    public int step() {
        if (halted) return 1;
        advanceClock(1);
        if ((msr & MSR_EE) != 0) {
            if (mem.hasPendingExternalInterrupt()) {
                takeException(0x8000_0500);
            } else if (hasPendingDecException()) {
                takeException(0x8000_0900);
            }
        }
        int curPc = pc;
        int insn = mem.read32(curPc);
        pc = curPc + 4;
        executedInstructions++;
        if (diagTraceEnabled) {
            recordPcSample(curPc, insn, 1);
            traceSuspectLoopRead(curPc, insn);
        }
        execDecoded(insn, curPc);
        return 1;
    }

    private void recordPcSample(int curPc, int insn, int weight) {
        pcRing[pcRingCursor] = curPc;
        pcRingCursor = (pcRingCursor + 1) % pcRing.length;
        if (pcRingCount < pcRing.length) pcRingCount++;
        opHistogram[(insn >>> 26) & 63] += weight;
    }

    private void traceSuspectLoopRead(int curPc, int insn) {
        DeveloperDiagnostics.StallDetector det = stallDetector;
        if (det == null || !det.shouldTraceReads()) return;
        if (Integer.compareUnsigned(curPc, det.suspectWindowStart()) < 0
                || Integer.compareUnsigned(curPc, det.suspectWindowEnd()) > 0) {
            return;
        }
        int op = insn >>> 26;
        int ea;
        switch (op) {
            case 32, 34, 40, 42, 48, 50, 56 -> ea = eaImm(insn);
            case 33, 35, 41, 43, 49, 51, 57 -> ea = eaImmUpdate(insn);
            case 31 -> {
                int xo = (insn >>> 1) & 0x3FF;
                switch (xo) {
                    case 20, 23, 55, 87, 119, 279, 311, 343, 375, 534, 535, 567, 599, 631, 790 ->
                            ea = eaIdx(ra(insn), rb(insn));
                    default -> { return; }
                }
            }
            default -> { return; }
        }
        int val = switch (op) {
            case 34, 35 -> mem.read8(ea);
            case 40, 41, 42, 43 -> mem.read16(ea);
            default -> mem.read32(ea);
        };
        det.recordLoopRead(ea, val);
    }

    private static String ppcOpcodeLabel(int op) {
        return switch (op) {
            case 4 -> "op04 ps_* (Paired)";
            case 7 -> "op07 mulli";
            case 8 -> "op08 subfic";
            case 10 -> "op10 cmpli";
            case 11 -> "op11 cmpi";
            case 12 -> "op12 addic";
            case 13 -> "op13 addic.";
            case 14 -> "op14 addi/li";
            case 15 -> "op15 addis/lis";
            case 16 -> "op16 bc (branch cond)";
            case 17 -> "op17 sc (syscall)";
            case 18 -> "op18 b/bl";
            case 19 -> "op19 bclr/bcctr/rfi";
            case 20 -> "op20 rlwimi";
            case 21 -> "op21 rlwinm";
            case 23 -> "op23 rlwnm";
            case 24 -> "op24 ori/nop";
            case 25 -> "op25 oris";
            case 26 -> "op26 xori";
            case 27 -> "op27 xoris";
            case 28 -> "op28 andi.";
            case 29 -> "op29 andis.";
            case 31 -> "op31 ALU/SPR/IdxMem";
            case 32 -> "op32 lwz";
            case 33 -> "op33 lwzu";
            case 34 -> "op34 lbz";
            case 35 -> "op35 lbzu";
            case 36 -> "op36 stw";
            case 37 -> "op37 stwu";
            case 38 -> "op38 stb";
            case 39 -> "op39 stbu";
            case 40 -> "op40 lhz";
            case 41 -> "op41 lhzu";
            case 42 -> "op42 lha";
            case 43 -> "op43 lhau";
            case 44 -> "op44 sth";
            case 45 -> "op45 sthu";
            case 46 -> "op46 lmw";
            case 47 -> "op47 stmw";
            case 48 -> "op48 lfs";
            case 49 -> "op49 lfsu";
            case 50 -> "op50 lfd";
            case 51 -> "op51 lfdu";
            case 52 -> "op52 stfs";
            case 53 -> "op53 stfsu";
            case 54 -> "op54 stfd";
            case 55 -> "op55 stfdu";
            case 56 -> "op56 psq_l";
            case 57 -> "op57 psq_lu";
            case 59 -> "op59 FPU single";
            case 60 -> "op60 psq_st";
            case 61 -> "op61 psq_stu";
            case 63 -> "op63 FPU double";
            default -> String.format("op%02d", op);
        };
    }

    void execDecoded(int insn, int curPc) {
        int op = insn >>> 26;
        switch (op) {
            case 4 -> execPairedSingles(insn);
            case 7 -> gpr[rd(insn)] = gpr[ra(insn)] * simm(insn); // mulli
            case 8 -> { // subfic
                int a = gpr[ra(insn)];
                int imm = simm(insn);
                int res = imm - a;
                gpr[rd(insn)] = res;
                setCarry(Integer.compareUnsigned(imm, a) >= 0);
            }
            case 10 -> cmpUnsigned(crfD(insn), gpr[ra(insn)], insn & 0xFFFF); // cmpli
            case 11 -> cmpSigned(crfD(insn), gpr[ra(insn)], simm(insn));      // cmpi
            case 12 -> { // addic
                int a = gpr[ra(insn)], b = simm(insn);
                int res = a + b;
                gpr[rd(insn)] = res;
                setCarry((Integer.toUnsignedLong(a) + Integer.toUnsignedLong(b)) > 0xFFFF_FFFFL);
            }
            case 13 -> { // addic.
                int a = gpr[ra(insn)], b = simm(insn);
                int res = a + b;
                gpr[rd(insn)] = res;
                setCarry((Integer.toUnsignedLong(a) + Integer.toUnsignedLong(b)) > 0xFFFF_FFFFL);
                setCr0(res);
            }
            case 14 -> { // addi / li
                int rA = ra(insn);
                gpr[rd(insn)] = (rA == 0 ? 0 : gpr[rA]) + simm(insn);
            }
            case 15 -> { // addis / lis
                int rA = ra(insn);
                gpr[rd(insn)] = (rA == 0 ? 0 : gpr[rA]) + (simm(insn) << 16);
            }
            case 16 -> execBc(insn, curPc);
            case 17 -> takeException(0x8000_0C00); // sc
            case 18 -> { // b / bl / ba / bla
                int li = ((insn & 0x03FF_FFFC) << 6) >> 6;
                if ((insn & 1) != 0) lr = curPc + 4;
                pc = (insn & 2) != 0 ? li : (curPc + li);
            }
            case 19 -> execOp19(insn, curPc);
            case 20 -> { // rlwimi
                int rs = gpr[rd(insn)];
                int sh = (insn >>> 11) & 31;
                int mb = (insn >>> 6) & 31;
                int me = (insn >>> 1) & 31;
                int mask = ppcMask(mb, me);
                int res = (Integer.rotateLeft(rs, sh) & mask) | (gpr[ra(insn)] & ~mask);
                gpr[ra(insn)] = res;
                if ((insn & 1) != 0) setCr0(res);
            }
            case 21 -> { // rlwinm
                int rs = gpr[rd(insn)];
                int sh = (insn >>> 11) & 31;
                int mb = (insn >>> 6) & 31;
                int me = (insn >>> 1) & 31;
                int res = Integer.rotateLeft(rs, sh) & ppcMask(mb, me);
                gpr[ra(insn)] = res;
                if ((insn & 1) != 0) setCr0(res);
            }
            case 23 -> { // rlwnm
                int rs = gpr[rd(insn)];
                int sh = gpr[rb(insn)] & 31;
                int mb = (insn >>> 6) & 31;
                int me = (insn >>> 1) & 31;
                int res = Integer.rotateLeft(rs, sh) & ppcMask(mb, me);
                gpr[ra(insn)] = res;
                if ((insn & 1) != 0) setCr0(res);
            }
            case 24 -> gpr[ra(insn)] = gpr[rd(insn)] | (insn & 0xFFFF);         // ori
            case 25 -> gpr[ra(insn)] = gpr[rd(insn)] | ((insn & 0xFFFF) << 16); // oris
            case 26 -> gpr[ra(insn)] = gpr[rd(insn)] ^ (insn & 0xFFFF);         // xori
            case 27 -> gpr[ra(insn)] = gpr[rd(insn)] ^ ((insn & 0xFFFF) << 16); // xoris
            case 28 -> { int r = gpr[rd(insn)] & (insn & 0xFFFF); gpr[ra(insn)] = r; setCr0(r); }         // andi.
            case 29 -> { int r = gpr[rd(insn)] & ((insn & 0xFFFF) << 16); gpr[ra(insn)] = r; setCr0(r); } // andis.
            case 31 -> execOp31(insn);
            case 32 -> gpr[rd(insn)] = mem.read32(eaImm(insn));                                  // lwz
            case 33 -> { int ea = eaImmUpdate(insn); gpr[rd(insn)] = mem.read32(ea); gpr[ra(insn)] = ea; } // lwzu
            case 34 -> gpr[rd(insn)] = mem.read8(eaImm(insn));                                   // lbz
            case 35 -> { int ea = eaImmUpdate(insn); gpr[rd(insn)] = mem.read8(ea); gpr[ra(insn)] = ea; }  // lbzu
            case 36 -> mem.write32(eaImm(insn), gpr[rd(insn)]);                                  // stw
            case 37 -> { int ea = eaImmUpdate(insn); mem.write32(ea, gpr[rd(insn)]); gpr[ra(insn)] = ea; } // stwu
            case 38 -> mem.write8(eaImm(insn), gpr[rd(insn)]);                                   // stb
            case 39 -> { int ea = eaImmUpdate(insn); mem.write8(ea, gpr[rd(insn)]); gpr[ra(insn)] = ea; }  // stbu
            case 40 -> gpr[rd(insn)] = mem.read16(eaImm(insn));                                  // lhz
            case 41 -> { int ea = eaImmUpdate(insn); gpr[rd(insn)] = mem.read16(ea); gpr[ra(insn)] = ea; } // lhzu
            case 42 -> gpr[rd(insn)] = (short) mem.read16(eaImm(insn));                          // lha
            case 43 -> { int ea = eaImmUpdate(insn); gpr[rd(insn)] = (short) mem.read16(ea); gpr[ra(insn)] = ea; } // lhau
            case 44 -> mem.write16(eaImm(insn), gpr[rd(insn)]);                                  // sth
            case 45 -> { int ea = eaImmUpdate(insn); mem.write16(ea, gpr[rd(insn)]); gpr[ra(insn)] = ea; } // sthu
            case 46 -> { // lmw
                int ea = eaImm(insn);
                for (int r = rd(insn); r < 32; r++, ea += 4) gpr[r] = mem.read32(ea);
            }
            case 47 -> { // stmw
                int ea = eaImm(insn);
                for (int r = rd(insn); r < 32; r++, ea += 4) mem.write32(ea, gpr[r]);
            }
            case 48 -> { double v = Float.intBitsToFloat(mem.read32(eaImm(insn))); setFprSingle(rd(insn), v); } // lfs
            case 49 -> { int ea = eaImmUpdate(insn); setFprSingle(rd(insn), Float.intBitsToFloat(mem.read32(ea))); gpr[ra(insn)] = ea; } // lfsu
            case 50 -> ps0[rd(insn)] = Double.longBitsToDouble(mem.read64(eaImm(insn)));         // lfd
            case 51 -> { int ea = eaImmUpdate(insn); ps0[rd(insn)] = Double.longBitsToDouble(mem.read64(ea)); gpr[ra(insn)] = ea; } // lfdu
            case 52 -> mem.write32(eaImm(insn), Float.floatToRawIntBits((float) ps0[rd(insn)])); // stfs
            case 53 -> { int ea = eaImmUpdate(insn); mem.write32(ea, Float.floatToRawIntBits((float) ps0[rd(insn)])); gpr[ra(insn)] = ea; } // stfsu
            case 54 -> mem.write64(eaImm(insn), Double.doubleToRawLongBits(ps0[rd(insn)]));      // stfd
            case 55 -> { int ea = eaImmUpdate(insn); mem.write64(ea, Double.doubleToRawLongBits(ps0[rd(insn)])); gpr[ra(insn)] = ea; } // stfdu
            case 56 -> execPsqLoad(insn, false);  // psq_l
            case 57 -> execPsqLoad(insn, true);   // psq_lu
            case 59 -> execFpuSingle(insn);
            case 60 -> execPsqStore(insn, false); // psq_st
            case 61 -> execPsqStore(insn, true);  // psq_stu
            case 63 -> execFpuDouble(insn);
            default -> { }
        }
    }

    // ---- Branches & CR ops (op 16, 19) ----

    private void execBc(int insn, int curPc) {
        int bo = (insn >>> 21) & 31;
        int bi = (insn >>> 16) & 31;
        // PowerPC 750CL ISA: LK=1 updates LR unconditionally (even if branch is not taken),
        // matching GekkoJit.
        if ((insn & 1) != 0) lr = curPc + 4;
        if (branchConditionMet(bo, bi)) {
            int bd = ((insn & 0xFFFC) << 16) >> 16;
            pc = (insn & 2) != 0 ? bd : (curPc + bd);
        }
    }

    private void execOp19(int insn, int curPc) {
        int xo = (insn >>> 1) & 1023;
        switch (xo) {
            case 0 -> { // mcrf
                int bf = crfD(insn);
                int bfa = (insn >>> 18) & 7;
                int field = (cr >>> (28 - bfa * 4)) & 0xF;
                setCrField(bf, field);
            }
            case 16 -> { // bclr / blr
                int bo = (insn >>> 21) & 31;
                int bi = (insn >>> 16) & 31;
                int target = lr & ~3;
                boolean taken = branchConditionMet(bo, bi);
                if ((insn & 1) != 0) lr = curPc + 4;
                if (taken) {
                    pc = target;
                }
            }
            case 50 -> { // rfi (clears POW bit 18 and restores SRR1 bits per PowerPC 750CL §8.2)
                msr = (msr & ~0x87C4_FF73) | (srr1 & 0x87C0_FF73);
                pc = srr0 & ~3;
            }
            case 528 -> { // bcctr
                int bo = (insn >>> 21) & 31;
                int bi = (insn >>> 16) & 31;
                boolean taken = branchConditionMet(bo | 4, bi);
                if ((insn & 1) != 0) lr = curPc + 4;
                if (taken) {
                    pc = ctr & ~3;
                }
            }
            case 33, 129, 193, 225, 257, 289, 417, 449 -> { // CR logical ops
                int d = rd(insn), a = ra(insn), b = rb(insn);
                int ba = (cr >>> (31 - a)) & 1;
                int bb = (cr >>> (31 - b)) & 1;
                int res = switch (xo) {
                    case 33 -> ~(ba | bb) & 1;   // crnor
                    case 129 -> ba & (~bb & 1);  // crandc
                    case 193 -> ba ^ bb;         // crxor
                    case 225 -> ~(ba & bb) & 1;  // crnand
                    case 257 -> ba & bb;         // crand
                    case 289 -> ~(ba ^ bb) & 1;  // creqv
                    case 417 -> ba | (~bb & 1);  // crorc
                    default -> ba | bb;          // cror
                };
                int bit = 1 << (31 - d);
                if (res != 0) cr |= bit; else cr &= ~bit;
            }
            default -> { } // isync (150) is no-op
        }
    }

    private boolean branchConditionMet(int bo, int bi) {
        if ((bo & 4) == 0) ctr--;
        boolean ctrOk = (bo & 4) != 0 || ((ctr != 0) ^ ((bo & 2) != 0));
        int crBit = (cr >>> (31 - bi)) & 1;
        boolean condOk = (bo & 16) != 0 || (crBit == ((bo >>> 3) & 1));
        return ctrOk && condOk;
    }

    // ---- Extended integer, load/store indexed, SPRs (op 31) ----

    private void execOp31(int insn) {
        int xo = (insn >>> 1) & 1023;
        boolean rc = (insn & 1) != 0;
        int rD = rd(insn), rA = ra(insn), rB = rb(insn);
        switch (xo) {
            case 0 -> cmpSigned(crfD(insn), gpr[rA], gpr[rB]);               // cmp
            case 32 -> cmpUnsigned(crfD(insn), gpr[rA], gpr[rB]);            // cmpl
            case 8, 520 -> { // subfc
                int a = gpr[rA], b = gpr[rB];
                int res = b - a;
                gpr[rD] = res;
                setCarry(Integer.compareUnsigned(b, a) >= 0);
                if (rc) setCr0(res);
            }
            case 10, 522 -> { // addc
                int a = gpr[rA], b = gpr[rB];
                int res = a + b;
                gpr[rD] = res;
                setCarry((Integer.toUnsignedLong(a) + Integer.toUnsignedLong(b)) > 0xFFFF_FFFFL);
                if (rc) setCr0(res);
            }
            case 11 -> { int res = (int) ((Integer.toUnsignedLong(gpr[rA]) * Integer.toUnsignedLong(gpr[rB])) >>> 32); gpr[rD] = res; if (rc) setCr0(res); } // mulhwu
            case 19 -> gpr[rD] = cr;                                         // mfcr
            case 20 -> { int ea = eaIdx(rA, rB) & ~3; gpr[rD] = mem.read32(ea); reserveValid = true; reserveAddr = ea; } // lwarx
            case 23 -> gpr[rD] = mem.read32(eaIdx(rA, rB));                  // lwzx
            case 24 -> { int sh = gpr[rB] & 63; int res = sh < 32 ? (gpr[rD] << sh) : 0; gpr[rA] = res; if (rc) setCr0(res); } // slw
            case 26 -> { int res = Integer.numberOfLeadingZeros(gpr[rD]); gpr[rA] = res; if (rc) setCr0(res); } // cntlzw
            case 28 -> { int res = gpr[rD] & gpr[rB]; gpr[rA] = res; if (rc) setCr0(res); } // and
            case 40, 552 -> { int res = gpr[rB] - gpr[rA]; gpr[rD] = res; if (rc) setCr0(res); } // subf
            case 55 -> { int ea = eaIdxUpdate(rA, rB); gpr[rD] = mem.read32(ea); gpr[rA] = ea; } // lwzux
            case 60 -> { int res = gpr[rD] & ~gpr[rB]; gpr[rA] = res; if (rc) setCr0(res); } // andc
            case 75 -> { int res = (int) (((long) gpr[rA] * (long) gpr[rB]) >>> 32); gpr[rD] = res; if (rc) setCr0(res); } // mulhw
            case 83 -> gpr[rD] = msr;                                        // mfmsr
            case 87 -> gpr[rD] = mem.read8(eaIdx(rA, rB));                   // lbzx
            case 104, 616 -> { int res = -gpr[rA]; gpr[rD] = res; if (rc) setCr0(res); } // neg
            case 119 -> { int ea = eaIdxUpdate(rA, rB); gpr[rD] = mem.read8(ea); gpr[rA] = ea; } // lbzux
            case 124 -> { int res = ~(gpr[rD] | gpr[rB]); gpr[rA] = res; if (rc) setCr0(res); } // nor
            case 136, 648 -> { // subfe
                int ca = carry();
                long sum = Integer.toUnsignedLong(~gpr[rA]) + Integer.toUnsignedLong(gpr[rB]) + ca;
                gpr[rD] = (int) sum;
                setCarry(sum > 0xFFFF_FFFFL);
                if (rc) setCr0(gpr[rD]);
            }
            case 138, 650 -> { // adde
                int ca = carry();
                long sum = Integer.toUnsignedLong(gpr[rA]) + Integer.toUnsignedLong(gpr[rB]) + ca;
                gpr[rD] = (int) sum;
                setCarry(sum > 0xFFFF_FFFFL);
                if (rc) setCr0(gpr[rD]);
            }
            case 144 -> { // mtcrf
                int crm = (insn >>> 12) & 0xFF;
                int mask = 0;
                for (int i = 0; i < 8; i++) if ((crm & (0x80 >>> i)) != 0) mask |= 0xF << (28 - i * 4);
                cr = (cr & ~mask) | (gpr[rD] & mask);
            }
            case 146 -> msr = gpr[rD] & 0x0005_FF77;                         // mtmsr (implemented 750CL bits)
            case 150 -> { // stwcx.
                int ea = eaIdx(rA, rB) & ~3;
                int eq = 0;
                if (reserveValid && reserveAddr == ea) {
                    mem.write32(ea, gpr[rD]);
                    eq = 2;
                }
                reserveValid = false;
                setCrField(0, eq | ((xer >>> 31) & 1));
            }
            case 151 -> mem.write32(eaIdx(rA, rB), gpr[rD]);                 // stwx
            case 183 -> { int ea = eaIdxUpdate(rA, rB); mem.write32(ea, gpr[rD]); gpr[rA] = ea; } // stwux
            case 200, 712 -> { // subfze
                int ca = carry();
                long sum = Integer.toUnsignedLong(~gpr[rA]) + ca;
                gpr[rD] = (int) sum;
                setCarry(sum > 0xFFFF_FFFFL);
                if (rc) setCr0(gpr[rD]);
            }
            case 202, 714 -> { // addze
                int ca = carry();
                long sum = Integer.toUnsignedLong(gpr[rA]) + ca;
                gpr[rD] = (int) sum;
                setCarry(sum > 0xFFFF_FFFFL);
                if (rc) setCr0(gpr[rD]);
            }
            case 210 -> sr[(insn >>> 16) & 15] = gpr[rD];                    // mtsr
            case 215 -> mem.write8(eaIdx(rA, rB), gpr[rD]);                  // stbx
            case 232, 744 -> { // subfme
                int ca = carry();
                long sum = Integer.toUnsignedLong(~gpr[rA]) + 0xFFFF_FFFFL + ca;
                gpr[rD] = (int) sum;
                setCarry(sum > 0xFFFF_FFFFL);
                if (rc) setCr0(gpr[rD]);
            }
            case 234, 746 -> { // addme
                int ca = carry();
                long sum = Integer.toUnsignedLong(gpr[rA]) + 0xFFFF_FFFFL + ca;
                gpr[rD] = (int) sum;
                setCarry(sum > 0xFFFF_FFFFL);
                if (rc) setCr0(gpr[rD]);
            }
            case 235, 747 -> { int res = gpr[rA] * gpr[rB]; gpr[rD] = res; if (rc) setCr0(res); } // mullw
            case 247 -> { int ea = eaIdxUpdate(rA, rB); mem.write8(ea, gpr[rD]); gpr[rA] = ea; } // stbux
            case 266, 778 -> { int res = gpr[rA] + gpr[rB]; gpr[rD] = res; if (rc) setCr0(res); } // add
            case 279 -> gpr[rD] = mem.read16(eaIdx(rA, rB));                 // lhzx
            case 284 -> { int res = ~(gpr[rD] ^ gpr[rB]); gpr[rA] = res; if (rc) setCr0(res); } // eqv
            case 311 -> { int ea = eaIdxUpdate(rA, rB); gpr[rD] = mem.read16(ea); gpr[rA] = ea; } // lhzux
            case 316 -> { int res = gpr[rD] ^ gpr[rB]; gpr[rA] = res; if (rc) setCr0(res); } // xor
            case 339 -> gpr[rD] = readSpr(decodeSpr(insn));                  // mfspr
            case 343 -> gpr[rD] = (short) mem.read16(eaIdx(rA, rB));         // lhax
            case 371 -> { // mftb
                int tbr = decodeSpr(insn);
                gpr[rD] = tbr == 269 ? (int) (timeBase >>> 32) : (int) timeBase;
            }
            case 375 -> { int ea = eaIdxUpdate(rA, rB); gpr[rD] = (short) mem.read16(ea); gpr[rA] = ea; } // lhaux
            case 407 -> mem.write16(eaIdx(rA, rB), gpr[rD]);                 // sthx
            case 412 -> { int res = gpr[rD] | ~gpr[rB]; gpr[rA] = res; if (rc) setCr0(res); } // orc
            case 439 -> { int ea = eaIdxUpdate(rA, rB); mem.write16(ea, gpr[rD]); gpr[rA] = ea; } // sthux
            case 444 -> { int res = gpr[rD] | gpr[rB]; gpr[rA] = res; if (rc) setCr0(res); } // or
            case 459, 971 -> { // divwu
                int b = gpr[rB];
                int res = b == 0 ? 0 : Integer.divideUnsigned(gpr[rA], b);
                gpr[rD] = res;
                if (rc) setCr0(res);
            }
            case 467 -> writeSpr(decodeSpr(insn), gpr[rD]);                  // mtspr
            case 476 -> { int res = ~(gpr[rD] & gpr[rB]); gpr[rA] = res; if (rc) setCr0(res); } // nand
            case 491, 1003 -> { // divw
                int a = gpr[rA], b = gpr[rB];
                int res = (b == 0 || (a == Integer.MIN_VALUE && b == -1)) ? 0 : (a / b);
                gpr[rD] = res;
                if (rc) setCr0(res);
            }
            case 534 -> gpr[rD] = Integer.reverseBytes(mem.read32(eaIdx(rA, rB))); // lwbrx
            case 535 -> setFprSingle(rD, Float.intBitsToFloat(mem.read32(eaIdx(rA, rB)))); // lfsx
            case 536 -> { int sh = gpr[rB] & 63; int res = sh < 32 ? (gpr[rD] >>> sh) : 0; gpr[rA] = res; if (rc) setCr0(res); } // srw
            case 567 -> { int ea = eaIdxUpdate(rA, rB); setFprSingle(rD, Float.intBitsToFloat(mem.read32(ea))); gpr[rA] = ea; } // lfsux
            case 595 -> gpr[rD] = sr[(insn >>> 16) & 15];                    // mfsr
            case 599 -> ps0[rD] = Double.longBitsToDouble(mem.read64(eaIdx(rA, rB))); // lfdx
            case 631 -> { int ea = eaIdxUpdate(rA, rB); ps0[rD] = Double.longBitsToDouble(mem.read64(ea)); gpr[rA] = ea; } // lfdux
            case 662 -> mem.write32(eaIdx(rA, rB), Integer.reverseBytes(gpr[rD])); // stwbrx
            case 663 -> mem.write32(eaIdx(rA, rB), Float.floatToRawIntBits((float) ps0[rD])); // stfsx
            case 695 -> { int ea = eaIdxUpdate(rA, rB); mem.write32(ea, Float.floatToRawIntBits((float) ps0[rD])); gpr[rA] = ea; } // stfsux
            case 727 -> mem.write64(eaIdx(rA, rB), Double.doubleToRawLongBits(ps0[rD])); // stfdx
            case 759 -> { int ea = eaIdxUpdate(rA, rB); mem.write64(ea, Double.doubleToRawLongBits(ps0[rD])); gpr[rA] = ea; } // stfdux
            case 790 -> { int v = mem.read16(eaIdx(rA, rB)); gpr[rD] = ((v & 0xFF) << 8) | ((v >>> 8) & 0xFF); } // lhbrx
            case 792 -> { // sraw
                int s = gpr[rD], sh = gpr[rB] & 63;
                int res = sh >= 32 ? (s >> 31) : (s >> sh);
                setCarry(s < 0 && sh > 0 && (sh >= 32 ? s != 0 : (s & ((1 << sh) - 1)) != 0));
                gpr[rA] = res;
                if (rc) setCr0(res);
            }
            case 824 -> { // srawi
                int s = gpr[rD], sh = rB;
                int res = s >> sh;
                setCarry(s < 0 && sh > 0 && (s & ((1 << sh) - 1)) != 0);
                gpr[rA] = res;
                if (rc) setCr0(res);
            }
            case 918 -> { int v = gpr[rD]; mem.write16(eaIdx(rA, rB), ((v & 0xFF) << 8) | ((v >>> 8) & 0xFF)); } // sthbrx
            case 922 -> { int res = (short) gpr[rD]; gpr[rA] = res; if (rc) setCr0(res); } // extsh
            case 954 -> { int res = (byte) gpr[rD]; gpr[rA] = res; if (rc) setCr0(res); }  // extsb
            case 983 -> mem.write32(eaIdx(rA, rB), (int) Double.doubleToRawLongBits(ps0[rD])); // stfiwx
            case 1014 -> mem.zeroRange(eaIdx(rA, rB) & ~31, 32);             // dcbz
            default -> { } // sync / eieio / dcbf / dcbst / icbi / tlbie
        }
    }

    // ---- FPU Single (op 59) & Double (op 63) ----

    private void execFpuSingle(int insn) {
        int xo = (insn >>> 1) & 31;
        int d = rd(insn), a = ra(insn), b = rb(insn), c = (insn >>> 6) & 31;
        double res = switch (xo) {
            case 18 -> (float) (ps0[a] / ps0[b]);                        // fdivs
            case 20 -> (float) (ps0[a] - ps0[b]);                        // fsubs
            case 21 -> (float) (ps0[a] + ps0[b]);                        // fadds
            case 24 -> (float) (1.0 / ps0[b]);                           // fres
            case 25 -> (float) (ps0[a] * ps0[c]);                        // fmuls
            case 28 -> (float) (ps0[a] * ps0[c] - ps0[b]);               // fmsubs
            case 29 -> (float) (ps0[a] * ps0[c] + ps0[b]);               // fmadds
            case 30 -> (float) (-(ps0[a] * ps0[c] - ps0[b]));            // fnmsubs
            case 31 -> (float) (-(ps0[a] * ps0[c] + ps0[b]));            // fnmadds
            default -> ps0[d];
        };
        setFprSingle(d, res);
    }

    private void execFpuDouble(int insn) {
        int xo5 = (insn >>> 1) & 31;
        int xo10 = (insn >>> 1) & 1023;
        int d = rd(insn), a = ra(insn), b = rb(insn), c = (insn >>> 6) & 31;
        switch (xo5) {
            case 18 -> { ps0[d] = ps0[a] / ps0[b]; return; }             // fdiv
            case 20 -> { ps0[d] = ps0[a] - ps0[b]; return; }             // fsub
            case 21 -> { ps0[d] = ps0[a] + ps0[b]; return; }             // fadd
            case 23 -> { ps0[d] = ps0[a] >= 0.0 ? ps0[c] : ps0[b]; return; } // fsel
            case 25 -> { ps0[d] = ps0[a] * ps0[c]; return; }             // fmul
            case 26 -> { ps0[d] = 1.0 / Math.sqrt(ps0[b]); return; }     // frsqrte
            case 28 -> { ps0[d] = ps0[a] * ps0[c] - ps0[b]; return; }    // fmsub
            case 29 -> { ps0[d] = ps0[a] * ps0[c] + ps0[b]; return; }    // fmadd
            case 30 -> { ps0[d] = -(ps0[a] * ps0[c] - ps0[b]); return; } // fnmsub
            case 31 -> { ps0[d] = -(ps0[a] * ps0[c] + ps0[b]); return; } // fnmadd
            default -> { }
        }
        switch (xo10) {
            case 0, 32 -> cmpFloat(crfD(insn), ps0[a], ps0[b]);          // fcmpu / fcmpo
            case 12 -> ps0[d] = (float) ps0[b];                          // frsp
            case 14 -> ps0[d] = Double.longBitsToDouble(
                    0xFFF8_0000_0000_0000L | Integer.toUnsignedLong(fctiwConvert(ps0[b], fpscr & 3))); // fctiw
            case 15 -> ps0[d] = Double.longBitsToDouble(
                    0xFFF8_0000_0000_0000L | Integer.toUnsignedLong(fctiwConvert(ps0[b], 1))); // fctiwz
            case 38 -> fpscr |= (1 << (31 - d)) & ~0x6000_0000;          // mtfsb1
            case 40 -> ps0[d] = -ps0[b];                                 // fneg
            case 64 -> {                                                 // mcrfs
                int bf = crfD(insn);
                int bfa = (insn >>> 18) & 7;
                int shift = 28 - bfa * 4;
                setCrField(bf, (fpscr >>> shift) & 0xF);
                fpscr &= ~(0x9FF8_0700 & (0xF << shift));
            }
            case 70 -> fpscr &= ~((1 << (31 - d)) & ~0x6000_0000);       // mtfsb0
            case 72 -> ps0[d] = ps0[b];                                  // fmr
            case 134 -> {                                                // mtfsfi
                int bf = crfD(insn);
                int imm = (insn >>> 12) & 0xF;
                int shift = 28 - bf * 4;
                int mask = (0xF << shift) & ~0x6000_0000;
                fpscr = (fpscr & ~mask) | ((imm << shift) & mask);
            }
            case 136 -> ps0[d] = -Math.abs(ps0[b]);                      // fnabs
            case 264 -> ps0[d] = Math.abs(ps0[b]);                       // fabs
            case 583 -> ps0[d] = Double.longBitsToDouble(0xFFF8_0000_0000_0000L | Integer.toUnsignedLong(fpscr)); // mffs
            case 711 -> {                                                // mtfsf (honors 8-bit FM nibble mask)
                int fm = (insn >>> 17) & 0xFF;
                int mask = 0;
                for (int i = 0; i < 8; i++) {
                    if ((fm & (0x80 >>> i)) != 0) mask |= 0xF << (28 - i * 4);
                }
                mask &= ~0x6000_0000;
                int val = (int) Double.doubleToRawLongBits(ps0[b]);
                fpscr = (fpscr & ~mask) | (val & mask);
            }
            default -> { }
        }
    }

    /**
     * PowerPC 750CL §8.2 fctiw/fctiwz conversion honoring FPSCR[RN] (0=nearest-even,
     * 1=toward-zero, 2=+Inf, 3=-Inf) and saturating NaN/out-of-range inputs to 0x80000000/0x7FFFFFFF.
     */
    private static int fctiwConvert(double v, int roundingMode) {
        if (Double.isNaN(v) || v <= -2147483648.0) return Integer.MIN_VALUE;
        if (v >= 2147483647.0) return Integer.MAX_VALUE;
        double rounded = switch (roundingMode & 3) {
            case 1 -> v >= 0.0 ? Math.floor(v) : Math.ceil(v); // toward zero
            case 2 -> Math.ceil(v);                            // toward +Inf
            case 3 -> Math.floor(v);                           // toward -Inf
            default -> Math.rint(v);                           // round to nearest, ties to even
        };
        if (rounded <= -2147483648.0) return Integer.MIN_VALUE;
        if (rounded >= 2147483647.0) return Integer.MAX_VALUE;
        return (int) rounded;
    }

    // ---- Gekko Paired Singles (op 4, 56, 57, 60, 61) ----

    private void execPairedSingles(int insn) {
        int xo6 = (insn >>> 1) & 63;
        if (xo6 == 6 || xo6 == 38) {
            execPsqLoadIndexed(insn, xo6 == 38); // psq_lx / psq_lux
            return;
        }
        if (xo6 == 7 || xo6 == 39) {
            execPsqStoreIndexed(insn, xo6 == 39); // psq_stx / psq_stux
            return;
        }
        int xo5 = (insn >>> 1) & 31;
        int xo10 = (insn >>> 1) & 1023;
        int d = rd(insn), a = ra(insn), b = rb(insn), c = (insn >>> 6) & 31;
        switch (xo5) {
            case 10 -> { setPs(d, (float) (ps0[a] + ps1[b]), (float) ps1[c]); return; } // ps_sum0
            case 11 -> { setPs(d, (float) ps0[c], (float) (ps0[a] + ps1[b])); return; } // ps_sum1
            case 12 -> { setPs(d, (float) (ps0[a] * ps0[c]), (float) (ps1[a] * ps0[c])); return; } // ps_muls0
            case 13 -> { setPs(d, (float) (ps0[a] * ps1[c]), (float) (ps1[a] * ps1[c])); return; } // ps_muls1
            case 14 -> { setPs(d, (float) (ps0[a] * ps0[c] + ps0[b]), (float) (ps1[a] * ps0[c] + ps1[b])); return; } // ps_madds0
            case 15 -> { setPs(d, (float) (ps0[a] * ps1[c] + ps0[b]), (float) (ps1[a] * ps1[c] + ps1[b])); return; } // ps_madds1
            case 18 -> { setPs(d, (float) (ps0[a] / ps0[b]), (float) (ps1[a] / ps1[b])); return; } // ps_div
            case 20 -> { setPs(d, (float) (ps0[a] - ps0[b]), (float) (ps1[a] - ps1[b])); return; } // ps_sub
            case 21 -> { setPs(d, (float) (ps0[a] + ps0[b]), (float) (ps1[a] + ps1[b])); return; } // ps_add
            case 23 -> { setPs(d, ps0[a] >= 0 ? ps0[c] : ps0[b], ps1[a] >= 0 ? ps1[c] : ps1[b]); return; } // ps_sel
            case 24 -> { setPs(d, (float) (1.0 / ps0[b]), (float) (1.0 / ps1[b])); return; } // ps_res
            case 25 -> { setPs(d, (float) (ps0[a] * ps0[c]), (float) (ps1[a] * ps1[c])); return; } // ps_mul
            case 26 -> { setPs(d, (float) (1.0 / Math.sqrt(ps0[b])), (float) (1.0 / Math.sqrt(ps1[b]))); return; } // ps_rsqrte
            case 28 -> { setPs(d, (float) (ps0[a] * ps0[c] - ps0[b]), (float) (ps1[a] * ps1[c] - ps1[b])); return; } // ps_msub
            case 29 -> { setPs(d, (float) (ps0[a] * ps0[c] + ps0[b]), (float) (ps1[a] * ps1[c] + ps1[b])); return; } // ps_madd
            case 30 -> { setPs(d, (float) (-(ps0[a] * ps0[c] - ps0[b])), (float) (-(ps1[a] * ps1[c] - ps1[b]))); return; } // ps_nmsub
            case 31 -> { setPs(d, (float) (-(ps0[a] * ps0[c] + ps0[b])), (float) (-(ps1[a] * ps1[c] + ps1[b]))); return; } // ps_nmadd
            default -> { }
        }
        switch (xo10) {
            case 0, 32 -> cmpFloat(crfD(insn), ps0[a], ps0[b]);          // ps_cmpu0 / ps_cmpo0
            case 64, 96 -> cmpFloat(crfD(insn), ps1[a], ps1[b]);         // ps_cmpu1 / ps_cmpo1
            case 40 -> setPs(d, -ps0[b], -ps1[b]);                       // ps_neg
            case 72 -> setPs(d, ps0[b], ps1[b]);                         // ps_mr
            case 136 -> setPs(d, -Math.abs(ps0[b]), -Math.abs(ps1[b]));  // ps_nabs
            case 264 -> setPs(d, Math.abs(ps0[b]), Math.abs(ps1[b]));    // ps_abs
            case 528 -> setPs(d, ps0[a], ps0[b]);                        // ps_merge00
            case 560 -> setPs(d, ps0[a], ps1[b]);                        // ps_merge01
            case 592 -> setPs(d, ps1[a], ps0[b]);                        // ps_merge10
            case 624 -> setPs(d, ps1[a], ps1[b]);                        // ps_merge11
            case 1014 -> mem.zeroRange(eaIdx(a, b) & ~31, 32);           // dcbz_l
            default -> { }
        }
    }

    private void execPsqLoad(int insn, boolean update) {
        int rD = rd(insn), rA = ra(insn);
        boolean w = ((insn >>> 15) & 1) != 0;
        int i = (insn >>> 12) & 7;
        int disp = ((insn & 0xFFF) << 20) >> 20;
        int ea = (rA == 0 ? 0 : gpr[rA]) + disp;
        int gq = gqr[i];
        int ldType = (gq >>> 16) & 7;
        int ldScale = (gq >>> 24) & 63;
        float scale = (float) Math.scalb(1.0, -signExtend6(ldScale));
        int elemSize = psqElemSize(ldType);
        double v0 = readPsqValue(ea, ldType, scale);
        double v1 = w ? 1.0 : readPsqValue(ea + elemSize, ldType, scale);
        setPs(rD, v0, v1);
        if (update && rA != 0) gpr[rA] = ea;
    }

    private void execPsqStore(int insn, boolean update) {
        int rS = rd(insn), rA = ra(insn);
        boolean w = ((insn >>> 15) & 1) != 0;
        int i = (insn >>> 12) & 7;
        int disp = ((insn & 0xFFF) << 20) >> 20;
        int ea = (rA == 0 ? 0 : gpr[rA]) + disp;
        int gq = gqr[i];
        int stType = gq & 7;
        int stScale = (gq >>> 8) & 63;
        float scale = (float) Math.scalb(1.0, signExtend6(stScale));
        int elemSize = psqElemSize(stType);
        writePsqValue(ea, stType, ps0[rS], scale);
        if (!w) writePsqValue(ea + elemSize, stType, ps1[rS], scale);
        if (update && rA != 0) gpr[rA] = ea;
    }

    private void execPsqLoadIndexed(int insn, boolean update) {
        int rD = rd(insn), rA = ra(insn), rB = rb(insn);
        boolean w = ((insn >>> 10) & 1) != 0;
        int i = (insn >>> 7) & 7;
        int ea = update ? eaIdxUpdate(rA, rB) : eaIdx(rA, rB);
        int gq = gqr[i];
        int ldType = (gq >>> 16) & 7;
        int ldScale = (gq >>> 24) & 63;
        float scale = (float) Math.scalb(1.0, -signExtend6(ldScale));
        int elemSize = psqElemSize(ldType);
        double v0 = readPsqValue(ea, ldType, scale);
        double v1 = w ? 1.0 : readPsqValue(ea + elemSize, ldType, scale);
        setPs(rD, v0, v1);
        if (update && rA != 0) gpr[rA] = ea;
    }

    private void execPsqStoreIndexed(int insn, boolean update) {
        int rS = rd(insn), rA = ra(insn), rB = rb(insn);
        boolean w = ((insn >>> 10) & 1) != 0;
        int i = (insn >>> 7) & 7;
        int ea = update ? eaIdxUpdate(rA, rB) : eaIdx(rA, rB);
        int gq = gqr[i];
        int stType = gq & 7;
        int stScale = (gq >>> 8) & 63;
        float scale = (float) Math.scalb(1.0, signExtend6(stScale));
        int elemSize = psqElemSize(stType);
        writePsqValue(ea, stType, ps0[rS], scale);
        if (!w) writePsqValue(ea + elemSize, stType, ps1[rS], scale);
        if (update && rA != 0) gpr[rA] = ea;
    }

    private double readPsqValue(int ea, int type, float scale) {
        return switch (type) {
            case 4 -> (mem.read8(ea) & 0xFF) * scale;
            case 5 -> (mem.read16(ea) & 0xFFFF) * scale;
            case 6 -> ((byte) mem.read8(ea)) * scale;
            case 7 -> ((short) mem.read16(ea)) * scale;
            default -> Float.intBitsToFloat(mem.read32(ea));
        };
    }

    private void writePsqValue(int ea, int type, double value, float scale) {
        switch (type) {
            case 4 -> mem.write8(ea, clampPsqInt(value * scale, 0, 255));
            case 5 -> mem.write16(ea, clampPsqInt(value * scale, 0, 65535));
            case 6 -> mem.write8(ea, clampPsqInt(value * scale, -128, 127));
            case 7 -> mem.write16(ea, clampPsqInt(value * scale, -32768, 32767));
            default -> mem.write32(ea, Float.floatToRawIntBits((float) value));
        }
    }

    private static int clampPsqInt(double scaled, int min, int max) {
        if (Double.isNaN(scaled)) return Math.max(min, 0);
        if (scaled <= min) return min;
        if (scaled >= max) return max;
        long r = Math.round(scaled);
        return r < min ? min : (r > max ? max : (int) r);
    }

    private static int psqElemSize(int type) {
        return switch (type) {
            case 4, 6 -> 1;
            case 5, 7 -> 2;
            default -> 4;
        };
    }

    private static int signExtend6(int v) {
        return (v & 0x20) != 0 ? (v | ~0x3F) : v;
    }

    // ---- SPRs & Exceptions ----

    private int readSpr(int spr) {
        return switch (spr) {
            case 1 -> xer;
            case 8 -> lr;
            case 9 -> ctr;
            case 18 -> dsisr;
            case 19 -> dar;
            case 22 -> dec;
            case 26 -> srr0;
            case 27 -> srr1;
            case 268 -> (int) timeBase;
            case 269 -> (int) (timeBase >>> 32);
            case 272, 273, 274, 275 -> sprg[spr - 272];
            case 287 -> PVR_GEKKO;
            case 528, 530, 532, 534 -> ibatU[(spr - 528) >> 1];
            case 529, 531, 533, 535 -> ibatL[(spr - 529) >> 1];
            case 536, 538, 540, 542 -> dbatU[(spr - 536) >> 1];
            case 537, 539, 541, 543 -> dbatL[(spr - 537) >> 1];
            case 912, 913, 914, 915, 916, 917, 918, 919 -> gqr[spr - 912];
            case 920 -> hid2;
            case 921 -> wpar;
            case 922 -> dmaU;
            case 923 -> dmaL;
            case 1008 -> hid0;
            default -> 0;
        };
    }

    private void writeSpr(int spr, int val) {
        switch (spr) {
            case 1 -> xer = val;
            case 8 -> lr = val;
            case 9 -> ctr = val;
            case 18 -> dsisr = val;
            case 19 -> dar = val;
            case 22 -> {
                int prev = dec;
                dec = val;
                // PowerPC 750CL / Gekko User's Manual §4.5.10: mtspr DEC latches a decrementer
                // exception ONLY on a 0 -> 1 transition of bit 0 (sign bit). Writing negative when
                // bit 0 is already 1 does NOT generate a new exception; writing a non-negative value
                // does NOT clear an already-pending exception, and resets bit 0 to 0.
                if (prev >= 0 && val < 0) {
                    if (!decPending) {
                        decIrqGenerated++;
                    }
                    decPending = true;
                }
            }
            case 26 -> srr0 = val;
            case 27 -> srr1 = val;
            case 272, 273, 274, 275 -> sprg[spr - 272] = val;
            case 284 -> timeBase = (timeBase & 0xFFFF_FFFF_0000_0000L) | Integer.toUnsignedLong(val);
            case 285 -> timeBase = (timeBase & 0x0000_0000_FFFF_FFFFL) | (Integer.toUnsignedLong(val) << 32);
            case 528, 530, 532, 534 -> ibatU[(spr - 528) >> 1] = val;
            case 529, 531, 533, 535 -> ibatL[(spr - 529) >> 1] = val;
            case 536, 538, 540, 542 -> dbatU[(spr - 536) >> 1] = val;
            case 537, 539, 541, 543 -> dbatL[(spr - 537) >> 1] = val;
            case 912, 913, 914, 915, 916, 917, 918, 919 -> gqr[spr - 912] = val;
            case 920 -> hid2 = val;
            case 921 -> wpar = val;
            case 922 -> dmaU = val;
            case 923 -> dmaL = val;
            case 1008 -> hid0 = val;
            default -> { }
        }
    }

    private void takeException(int vector) {
        // Only jump if a valid handler exists at the vector; otherwise avoid jumping to 0.
        if (mem.read32(vector) == 0) return;
        if (vector == 0x8000_0500) {
            mem.recordPiIrqServiced(mem.piIntsr() & mem.piIntmr());
        } else if (vector == 0x8000_0900) {
            decPending = false;
            decIrqServiced++;
        }
        srr0 = pc;
        srr1 = msr & 0x87C0_FFFF;
        // PowerPC 750CL / Gekko User's Manual Table 4-7:
        // Clear POW, EE, PR, FP, FE0, SE, BE, FE1, IR, DR, RI and copy ILE (bit 16) to LE (bit 0).
        int le = (msr >>> 16) & 1;
        msr = (msr & ~0x0004_EF33) | le;
        pc = vector;
    }

    // ---- Helpers ----

    private void setFprSingle(int idx, double v) {
        ps0[idx] = v;
        if ((hid2 & 0x2000_0000) != 0) ps1[idx] = v; // PSE: single loads/ops duplicate to ps1
    }

    private int eaImm(int insn) {
        int rA = ra(insn);
        return (rA == 0 ? 0 : gpr[rA]) + simm(insn);
    }

    private int eaImmUpdate(int insn) {
        return gpr[ra(insn)] + simm(insn);
    }

    private int eaIdx(int rA, int rB) {
        return (rA == 0 ? 0 : gpr[rA]) + gpr[rB];
    }

    private int eaIdxUpdate(int rA, int rB) {
        return gpr[rA] + gpr[rB];
    }

    void setCr0(int val) {
        int bits = (val < 0 ? 8 : (val > 0 ? 4 : 2)) | ((xer >>> 31) & 1);
        setCrField(0, bits);
    }

    void cmpSigned(int field, int a, int b) {
        int bits = (a < b ? 8 : (a > b ? 4 : 2)) | ((xer >>> 31) & 1);
        setCrField(field, bits);
    }

    void cmpUnsigned(int field, int a, int b) {
        int cmp = Integer.compareUnsigned(a, b);
        int bits = (cmp < 0 ? 8 : (cmp > 0 ? 4 : 2)) | ((xer >>> 31) & 1);
        setCrField(field, bits);
    }

    private void cmpFloat(int field, double a, double b) {
        int bits = (Double.isNaN(a) || Double.isNaN(b)) ? 1 : (a < b ? 8 : (a > b ? 4 : 2));
        setCrField(field, bits);
    }

    private void setCrField(int field, int val4) {
        int shift = 28 - (field & 7) * 4;
        cr = (cr & ~(0xF << shift)) | ((val4 & 0xF) << shift);
    }

    private int carry() { return (xer >>> 29) & 1; }
    private void setCarry(boolean c) { if (c) xer |= (1 << 29); else xer &= ~(1 << 29); }

    private static int rd(int insn) { return (insn >>> 21) & 31; }
    private static int ra(int insn) { return (insn >>> 16) & 31; }
    private static int rb(int insn) { return (insn >>> 11) & 31; }
    private static int crfD(int insn) { return (insn >>> 23) & 7; }
    private static int simm(int insn) { return (short) insn; }
    private static int decodeSpr(int insn) {
        int raw = (insn >>> 11) & 0x3FF;
        return ((raw & 0x1F) << 5) | ((raw >>> 5) & 0x1F);
    }

    static int ppcMask(int mb, int me) {
        int m = (0xFFFF_FFFF >>> mb) ^ ((me == 31) ? 0 : (0xFFFF_FFFF >>> (me + 1)));
        return mb <= me ? m : ~m;
    }
}
