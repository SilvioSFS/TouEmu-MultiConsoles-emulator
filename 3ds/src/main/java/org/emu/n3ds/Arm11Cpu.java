// SPDX-License-Identifier: MIT
package org.emu.n3ds;

import org.emu.core.ConsoleClock;
import org.emu.core.DeveloperDiagnostics;
import org.emu.core.StateCodec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Clean-room ARM11 MPCore (ARMv6K + Thumb-1 + VFPv2) CPU interpreter for Nintendo 3DS,
 * designed from public ARM Architecture Reference Manual (ARMv6) and 3dbrew specifications.
 */
public final class Arm11Cpu {
    public interface SvcHandler {
        void handleSvc(Arm11Cpu cpu, int svcNumber);
    }

    public interface TickSink {
        void onCpuCycles(long cycles);
    }

    /** Horizon OS ARM11 kernel thread lifecycle state. */
    public enum ThreadState {
        READY,
        RUNNING,
        WAITING_SYNC,
        WAITING_ARBITER,
        SLEEPING,
        TERMINATED
    }

    private static final int FLAG_N = 1 << 31;
    private static final int FLAG_Z = 1 << 30;
    private static final int FLAG_C = 1 << 29;
    private static final int FLAG_V = 1 << 28;
    private static final int FLAG_Q = 1 << 27;
    private static final int FLAG_T = 1 << 5;

    private final int coreId;
    private final N3dsMemory mem;
    private final SvcHandler svcHandler;

    private final int[] r = new int[16];
    private final int[] sBits = new int[32]; // VFPv2 single/double register file (32×32-bit == 16×64-bit)
    private int cpsr = 0x10;                 // User mode, ARM state
    private int fpscr;
    private int tpidruro;                    // CP15 c13, c0, 3 (TLS pointer!)
    private int tpidrurw;                    // CP15 c13, c0, 2
    private boolean exclusiveValid;
    private int exclusiveAddress;
    private int exclusiveLoadedValue;
    private int exclusiveLoadedValueHi;
    private boolean halted;
    private ThreadState threadState = ThreadState.READY;
    private int priority = 0x30;      // Horizon OS priority: 0 (highest) .. 63 (lowest), default 0x30
    private int processorId = 0;      // -2=default(core0), -1=any, 0=AppCore, 1=SysCore, 2=N3DSCore2
    private int affinityMask = 0x1;   // bit 0 = Core 0, bit 1 = Core 1
    private int runningCore = 0;
    private long wakeupTick = -1L;    // -1 = infinite / no timeout
    private final int[] waitHandles = new int[32];
    private int waitHandleCount;
    private boolean waitAll;
    private boolean waitIsMulti;
    private int waitArbiterHandle;
    private int waitArbiterAddress;
    private long waitEnqueueOrder;
    private long rrOrder;
    private boolean yieldRequested;
    private int lastStickyWakeHandle;
    private long executedInstructions;
    private long totalCpuCycles;
    private double cpi = ConsoleClock.n3dsCpi();
    private double cycleFracRemainder;
    private TickSink tickSink;
    private final Arm11Jit jit;
    private boolean blockCacheEnabled = true;

    // Thread metadata & opt-in Developer Mode tracing (zero overhead when diagTraceEnabled == false)
    private String threadName;
    private volatile String waitReason = "-";
    private volatile boolean diagTraceEnabled;
    private DeveloperDiagnostics.StallDetector stallDetector;
    private final int[] pcRing = new int[DeveloperDiagnostics.PC_HISTORY_SIZE];
    private int pcRingCursor;
    private int pcRingCount;
    private final long[] opHistogram = new long[16];
    private int diagBlockSampleCounter;

    // Marco A4: Zero-allocation per-thread PC region sampler (256 B buckets) + blocked-tick & JIT/interp timing
    private static final int PC_REGION_SLOTS = 128;
    private static final int PC_REGION_MASK = PC_REGION_SLOTS - 1;
    private final int[] pcRegionKeys = new int[PC_REGION_SLOTS];
    private final long[] pcRegionCounts = new long[PC_REGION_SLOTS];
    private int pcRegionSampleCounter;
    private long createdAtTick;
    private long blockStartTick = -1L;
    private long blockedTicksTotal;
    private String lastBlockedReason = "-";
    private long cpuJitNanos;
    private long cpuInterpNanos;

    public Arm11Cpu(int coreId, N3dsMemory mem, SvcHandler svcHandler) {
        this(coreId, mem, svcHandler, new Arm11Jit(mem));
    }

    Arm11Cpu(int coreId, N3dsMemory mem, SvcHandler svcHandler, Arm11Jit sharedJit) {
        this.coreId = coreId;
        this.mem = mem;
        this.svcHandler = svcHandler;
        this.jit = sharedJit != null ? sharedJit : new Arm11Jit(mem);
        this.threadName = coreId == 0 ? "ARM11 Main (Core 0)" : ("ARM11 Core " + coreId);
    }

    public String threadName() { return threadName; }
    public void setThreadName(String name) { this.threadName = name == null ? ("Thread " + coreId) : name; }
    public String waitReason() { return waitReason; }
    public void setWaitReason(String reason) { this.waitReason = reason == null || reason.isEmpty() ? "-" : reason; }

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

    private long currentKernelTick() {
        return svcHandler instanceof N3dsKernelHle k ? k.systemTick() : -1L;
    }

    private void markBlockedStart(String reason) {
        if (blockStartTick < 0L) {
            long t = currentKernelTick();
            if (t >= 0L) blockStartTick = t;
        }
        if (reason != null && !reason.isEmpty() && !"-".equals(reason)) {
            lastBlockedReason = reason;
        }
    }

    private void markBlockedEnd() {
        if (blockStartTick >= 0L) {
            long t = currentKernelTick();
            if (t > blockStartTick) blockedTicksTotal += (t - blockStartTick);
            blockStartTick = -1L;
        }
    }

    public long totalBlockedTicks(long nowTick) {
        long tot = blockedTicksTotal;
        if (blockStartTick >= 0L && nowTick > blockStartTick) {
            tot += (nowTick - blockStartTick);
        }
        return tot;
    }

    public long createdAtTick() { return createdAtTick; }
    public String lastBlockedReason() {
        return !"-".equals(waitReason) && waitReason != null && !waitReason.isEmpty() ? waitReason : lastBlockedReason;
    }
    public long takeCpuJitNanos() { long v = cpuJitNanos; cpuJitNanos = 0L; return v; }
    public long takeCpuInterpNanos() { long v = cpuInterpNanos; cpuInterpNanos = 0L; return v; }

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
        out.sort(java.util.Comparator.comparingLong(DeveloperDiagnostics.PcRegionStat::samples).reversed());
        return out.size() > limit ? out.subList(0, limit) : out;
    }

    public int[] recentPcs() {
        return DeveloperDiagnostics.snapshotRingBuffer(pcRing, pcRingCursor, pcRingCount);
    }

    public List<DeveloperDiagnostics.InstructionFreq> instructionHistogram() {
        List<DeveloperDiagnostics.InstructionFreq> out = new ArrayList<>();
        for (int i = 0; i < opHistogram.length; i++) {
            if (opHistogram[i] > 0) {
                out.add(new DeveloperDiagnostics.InstructionFreq(armBucketLabel(i), opHistogram[i]));
            }
        }
        out.sort(Comparator.comparingLong(DeveloperDiagnostics.InstructionFreq::count).reversed());
        return out;
    }

    public long[] rawOpHistogram() { return opHistogram; }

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
    boolean isRunningState() { return !halted && threadState == ThreadState.RUNNING && !yieldRequested; }
    boolean isThumbState() { return (cpsr & FLAG_T) != 0; }

    public void reset(int entryPc, int stackTop, int tlsAddress, boolean startHalted) {
        Arrays.fill(r, 0);
        Arrays.fill(sBits, 0);
        r[13] = stackTop;
        r[15] = entryPc & ~1;
        cpsr = (entryPc & 1) != 0 ? (0x10 | FLAG_T) : 0x10;
        fpscr = 0;
        tpidruro = tlsAddress;
        tpidrurw = 0;
        exclusiveValid = false;
        halted = startHalted;
        threadState = startHalted ? ThreadState.TERMINATED : ThreadState.READY;
        wakeupTick = -1L;
        waitHandleCount = 0;
        waitAll = false;
        waitIsMulti = false;
        waitArbiterHandle = 0;
        waitArbiterAddress = 0;
        yieldRequested = false;
        lastStickyWakeHandle = 0;
        waitReason = startHalted ? "Inativa (halted)" : "-";
        lastBlockedReason = "-";
        long nowTick = currentKernelTick();
        createdAtTick = nowTick >= 0L ? nowTick : 0L;
        blockStartTick = -1L;
        blockedTicksTotal = 0L;
        executedInstructions = 0;
        totalCpuCycles = 0;
        cpi = ConsoleClock.n3dsCpi();
        cycleFracRemainder = 0.0;
        clearDiagnosticTrace();
        if (coreId == 0) {
            jit.clear();
        }
    }

    public void setTickSink(TickSink sink) { this.tickSink = sink; }
    public long totalCpuCycles() { return totalCpuCycles; }
    public double cpi() { return cpi; }
    public void setCpi(double cpi) { this.cpi = Math.max(ConsoleClock.MIN_CPI, Math.min(ConsoleClock.MAX_CPI, cpi)); }

    private void advanceClock(int instructions) {
        long cycles;
        if (cpi == 1.0) {
            cycles = instructions;
        } else {
            double total = cycleFracRemainder + instructions * cpi;
            cycles = (long) total;
            cycleFracRemainder = total - cycles;
        }
        totalCpuCycles += cycles;
        TickSink sink = tickSink;
        if (sink != null && cycles > 0L) {
            sink.onCpuCycles(cycles);
        }
    }

    public int coreId() { return coreId; }
    public int reg(int index) { return r[index & 15]; }
    public void setReg(int index, int value) { r[index & 15] = value; }
    public int pc() { return r[15]; }
    public void setPc(int pc) { r[15] = pc; }
    public int cpsr() { return cpsr; }
    public int tlsAddress() { return tpidruro; }
    public void setTlsAddress(int addr) { this.tpidruro = addr; }
    public float sReg(int index) { return Float.intBitsToFloat(sBits[index & 31]); }
    public void setSReg(int index, float val) { sBits[index & 31] = Float.floatToRawIntBits(val); }
    public double dReg(int index) {
        int i = (index & 15) * 2;
        long bits = Integer.toUnsignedLong(sBits[i]) | (Integer.toUnsignedLong(sBits[i + 1]) << 32);
        return Double.longBitsToDouble(bits);
    }
    public void setDReg(int index, double val) {
        int i = (index & 15) * 2;
        long bits = Double.doubleToRawLongBits(val);
        sBits[i] = (int) bits;
        sBits[i + 1] = (int) (bits >>> 32);
    }
    public boolean isHalted() { return halted; }
    public void setHalted(boolean halted) {
        this.halted = halted;
        if (halted) {
            this.threadState = ThreadState.TERMINATED;
            this.wakeupTick = -1L;
            this.waitHandleCount = 0;
            this.waitArbiterHandle = 0;
            this.waitArbiterAddress = 0;
        } else if (this.threadState == ThreadState.TERMINATED) {
            this.threadState = ThreadState.READY;
        }
    }
    public ThreadState threadState() { return threadState; }
    public boolean isBlocked() {
        return threadState == ThreadState.WAITING_SYNC
                || threadState == ThreadState.WAITING_ARBITER
                || threadState == ThreadState.SLEEPING;
    }
    public boolean isRunnable() {
        return !halted && (threadState == ThreadState.READY || threadState == ThreadState.RUNNING);
    }
    public boolean isSleeping() { return isBlocked(); }
    public void setSleeping(boolean sleeping) {
        if (sleeping) {
            if (threadState == ThreadState.READY || threadState == ThreadState.RUNNING) {
                threadState = ThreadState.SLEEPING;
            }
        } else if (isBlocked()) {
            threadState = ThreadState.READY;
            wakeupTick = -1L;
            waitHandleCount = 0;
            waitArbiterHandle = 0;
            waitArbiterAddress = 0;
        }
    }

    public int priority() { return priority; }
    public void setPriority(int priority) { this.priority = Math.max(0, Math.min(63, priority)); }
    public int processorId() { return processorId; }
    public void setProcessorId(int processorId) {
        this.processorId = processorId;
        if (processorId == -1) {
            this.affinityMask = 0x3; // Any core (Core 0 or Core 1)
        } else if (processorId == 1 || processorId == 2) {
            this.affinityMask = 0x2; // Core 1 / Aux core
        } else {
            this.affinityMask = 0x1; // Core 0 (App core / default -2)
        }
    }
    public int affinityMask() { return affinityMask; }
    public void setAffinityMask(int mask) {
        int m = mask & 0x3;
        this.affinityMask = m == 0 ? 0x1 : m;
    }
    public boolean canRunOnCore(int coreSlot) {
        return (affinityMask & (1 << (coreSlot & 1))) != 0;
    }
    public int runningCore() { return runningCore; }
    void setRunningCore(int coreSlot) { this.runningCore = coreSlot & 1; }
    long rrOrder() { return rrOrder; }
    void setRrOrder(long order) { this.rrOrder = order; }
    void requestYield() { this.yieldRequested = true; }
    void invalidateExclusiveAt(int addr) {
        if (exclusiveValid && exclusiveAddress == addr) {
            exclusiveValid = false;
        }
    }

    long wakeupTick() { return wakeupTick; }
    boolean waitAll() { return waitAll; }
    boolean waitIsMulti() { return waitIsMulti; }
    int waitHandleCount() { return waitHandleCount; }
    int waitHandleAt(int index) { return waitHandles[index]; }
    int waitArbiterHandle() { return waitArbiterHandle; }
    int waitArbiterAddress() { return waitArbiterAddress; }
    long waitEnqueueOrder() { return waitEnqueueOrder; }

    void blockOnSleep(long deadlineTick, String reason) {
        markBlockedStart(reason);
        this.threadState = ThreadState.SLEEPING;
        this.wakeupTick = deadlineTick;
        this.waitHandleCount = 0;
        this.waitArbiterHandle = 0;
        this.waitArbiterAddress = 0;
        this.waitReason = reason;
    }

    void blockOnArbiter(int arbiterHandle, int addr, long deadlineTick, long order, String reason) {
        markBlockedStart(reason);
        this.threadState = ThreadState.WAITING_ARBITER;
        this.waitArbiterHandle = arbiterHandle;
        this.waitArbiterAddress = addr;
        this.wakeupTick = deadlineTick;
        this.waitEnqueueOrder = order;
        this.waitHandleCount = 0;
        this.waitReason = reason;
    }

    void blockOnSync(int[] handles, int count, boolean waitAll, boolean isMulti,
                     long deadlineTick, long order, String reason) {
        markBlockedStart(reason);
        int n = Math.min(count, waitHandles.length);
        System.arraycopy(handles, 0, waitHandles, 0, n);
        this.waitHandleCount = n;
        this.waitAll = waitAll;
        this.waitIsMulti = isMulti;
        this.wakeupTick = deadlineTick;
        this.waitEnqueueOrder = order;
        this.waitArbiterHandle = 0;
        this.waitArbiterAddress = 0;
        this.threadState = ThreadState.WAITING_SYNC;
        this.waitReason = reason;
    }

    void wakeToReady(long rrOrder) {
        if (halted || threadState == ThreadState.TERMINATED) return;
        markBlockedEnd();
        this.threadState = ThreadState.READY;
        this.wakeupTick = -1L;
        this.waitHandleCount = 0;
        this.waitAll = false;
        this.waitIsMulti = false;
        this.waitArbiterHandle = 0;
        this.waitArbiterAddress = 0;
        this.rrOrder = rrOrder;
        this.waitReason = "-";
    }

    void clearWaitingHandles() { this.waitHandleCount = 0; }
    boolean isWaitingForHandle(int handleId) {
        if (handleId == 0 || waitHandleCount == 0 || threadState != ThreadState.WAITING_SYNC) return false;
        for (int i = 0; i < waitHandleCount; i++) {
            if (waitHandles[i] == handleId) return true;
        }
        return false;
    }
    int lastStickyWakeHandle() { return lastStickyWakeHandle; }
    void setLastStickyWakeHandle(int handleId) { this.lastStickyWakeHandle = handleId; }
    public long executedInstructions() { return executedInstructions; }

    public long stateHash() {
        long h = 0xcbf29ce484222325L;
        for (int reg : r) h = (h ^ reg) * 0x100000001b3L;
        h = (h ^ cpsr) * 0x100000001b3L;
        h = (h ^ fpscr) * 0x100000001b3L;
        return h;
    }

    void saveState(StateCodec.Writer w) {
        w.writeInts(r);
        w.writeInts(sBits);
        w.writeInt(cpsr);
        w.writeInt(fpscr);
        w.writeInt(tpidruro);
        w.writeInt(tpidrurw);
        w.writeBoolean(exclusiveValid);
        w.writeInt(exclusiveAddress);
        w.writeBoolean(halted);
        w.writeBoolean(isBlocked());
        w.writeLong(executedInstructions);
    }

    void loadState(StateCodec.Reader rd) {
        rd.readInts(r);
        rd.readInts(sBits);
        cpsr = rd.readInt();
        fpscr = rd.readInt();
        tpidruro = rd.readInt();
        tpidrurw = rd.readInt();
        exclusiveValid = rd.readBoolean();
        exclusiveAddress = rd.readInt();
        halted = rd.readBoolean();
        boolean wasBlocked = rd.readBoolean();
        threadState = halted ? ThreadState.TERMINATED : (wasBlocked ? ThreadState.SLEEPING : ThreadState.READY);
        executedInstructions = rd.readLong();
        jit.clear();
    }

    void accountBlockInstructions(int count) {
        this.executedInstructions += count;
        advanceClock(count);
    }

    boolean isBlockValid(int startPage, int endPage, int startVer, int endVer, int globalVer) {
        return mem.codePages().isValidFast(startPage, endPage, startVer, endVer, globalVer);
    }

    void cmpHelper(int op1, int op2) {
        int res = op1 - op2;
        setNZ(res);
        if (Integer.compareUnsigned(op1, op2) >= 0) cpsr |= FLAG_C; else cpsr &= ~FLAG_C;
        if (((op1 ^ op2) & (op1 ^ res)) < 0) cpsr |= FLAG_V; else cpsr &= ~FLAG_V;
    }

    void cmnHelper(int op1, int op2) {
        int res = op1 + op2;
        setNZ(res);
        if (Integer.compareUnsigned(res, op1) < 0) cpsr |= FLAG_C; else cpsr &= ~FLAG_C;
        if ((~(op1 ^ op2) & (op1 ^ res)) < 0) cpsr |= FLAG_V; else cpsr &= ~FLAG_V;
    }

    void bxHelper(int target) {
        if ((target & 1) != 0) {
            cpsr |= FLAG_T;
            r[15] = target & ~1;
        } else {
            cpsr &= ~FLAG_T;
            r[15] = target & ~3;
        }
    }

    int shiftImmHelper(int val, int type, int amt) {
        return switch (type) {
            case 0 -> val << amt;
            case 1 -> amt == 0 ? 0 : (val >>> amt);
            case 2 -> amt == 0 ? (val >> 31) : (val >> amt);
            default -> amt == 0 ? (((cpsr & FLAG_C) != 0 ? 0x8000_0000 : 0) | (val >>> 1))
                    : Integer.rotateRight(val, amt);
        };
    }

    public org.emu.core.JitStats.Snapshot jitStats() { return jit.statsSnapshot(); }

    void recordKernelIdleSkip(long cycles) {
        if (cycles > 0L) jit.stats().recordIdleSkip((int) Math.min(Integer.MAX_VALUE, cycles));
    }

    public int runSlice(int maxInstructions) {
        return runSlice(maxInstructions, true);
    }

    public int runSlice(int maxInstructions, boolean sampleDiagTail) {
        if (halted || threadState == ThreadState.TERMINATED || isBlocked()) return 0;
        // Per ARMv6K OS context-switch rules, switching between threads always clears the local
        // exclusive monitor (CLREX) so a preempted LDREX can never corrupt a lock on resume.
        exclusiveValid = false;
        yieldRequested = false;
        threadState = ThreadState.RUNNING;
        boolean diag = diagTraceEnabled;
        if (!blockCacheEnabled) {
            long t0 = System.nanoTime();
            int executed = 0;
            while (executed < maxInstructions && !halted && threadState == ThreadState.RUNNING && !yieldRequested) {
                step();
                executed++;
            }
            cpuInterpNanos += System.nanoTime() - t0;
            jit.stats().recordInterpInstructions(executed);
            if (threadState == ThreadState.RUNNING) {
                threadState = ThreadState.READY;
                if (executed > 16) waitReason = "-";
            }
            exclusiveValid = false;
            return executed;
        }
        int executed = 0;
        int jitBudget = (diag && sampleDiagTail) ? Math.max(0, maxInstructions - 32) : maxInstructions;
        Arm11Jit.CachedBlock prevBlock = null;
        int repeatedIdlePc = 0;
        int repeatedIdleCount = 0;
        int prevStateHash = 0;
        boolean inJitMode = false;
        long modeStartNs = System.nanoTime();
        recordPcRegionSample(r[15], 1);
        while (executed < maxInstructions && !halted && threadState == ThreadState.RUNNING && !yieldRequested) {
            if ((cpsr & FLAG_T) == 0) {
                int curPc = r[15];
                if ((!diag || executed < jitBudget) && curPc == repeatedIdlePc && repeatedIdleCount >= 4) {
                    int skip = (diag ? jitBudget : maxInstructions) - executed;
                    if (skip > 1) {
                        accountBlockInstructions(skip);
                        jit.stats().recordIdleSkip(skip);
                        executed += skip;
                        repeatedIdleCount = 0;
                        if (!diag || executed >= maxInstructions) break;
                        continue;
                    }
                }
                Arm11Jit.CachedBlock block = executed < jitBudget
                        ? jit.lookupLinkedOrDecode(prevBlock, curPc) : null;
                int remaining = jitBudget - executed;
                if (block != null && block.length <= remaining) {
                    if ((++pcRegionSampleCounter & 63) == 0) {
                        recordPcRegionSample(curPc, block.length);
                    }
                    if (block.hleKind != Arm11HleMemOps.KIND_NONE && org.emu.core.HleMemOpsConfig.isEnabled()) {
                        int hleRan = Arm11HleMemOps.tryExecute(block, this, r, mem, remaining);
                        if (hleRan > 0) {
                            jit.stats().recordJitInstructions(hleRan);
                            if (diag) {
                                recordArmSample(curPc, block.insns[0], hleRan);
                            }
                            executed += hleRan;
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
                    int execBudget = (block.idleCandidate && repeatedIdleCount < 4) ? block.length : remaining;
                    if (diag && ((++diagBlockSampleCounter & 63) == 0)) {
                        recordArmSample(curPc, block.insns[0], block.length * 64);
                    }
                    if (!diag && !block.idleCandidate && willRunJit) {
                        executed += jit.executeCompiledChain(block, this, r, execBudget);
                        prevBlock = jit.lastChainedBlock();
                    } else {
                        executed += jit.executeBlock(block, this, r, execBudget);
                        prevBlock = block;
                    }
                    if (block.idleCandidate && r[15] == curPc) {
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
                    continue;
                }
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
                executed++;
                if ((insn == 0xEAFF_FFFE || insn == 0xE320_F003) && r[15] == curPc) {
                    if (curPc == repeatedIdlePc) repeatedIdleCount++;
                    else { repeatedIdlePc = curPc; repeatedIdleCount = 1; }
                } else {
                    repeatedIdleCount = 0;
                }
                continue;
            }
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
            executed++;
        }
        long endNs = System.nanoTime();
        if (inJitMode) cpuJitNanos += endNs - modeStartNs;
        else cpuInterpNanos += endNs - modeStartNs;
        if (threadState == ThreadState.RUNNING) {
            threadState = ThreadState.READY;
            if (executed > 16) waitReason = "-";
        }
        exclusiveValid = false;
        return executed;
    }

    private int quickRegHash() {
        int h = cpsr;
        for (int i = 0; i < 15; i++) {
            h = h * 31 + r[i];
        }
        return h;
    }

    public int step() {
        if (halted || isBlocked()) return 0;
        executedInstructions++;
        advanceClock(1);
        if ((cpsr & FLAG_T) != 0) {
            if (diagTraceEnabled) {
                int curPc = r[15];
                recordThumbSample(curPc, mem.read16(curPc));
            }
            return stepThumb();
        }
        if (diagTraceEnabled) {
            int curPc = r[15];
            int insn = mem.read32(curPc);
            recordArmSample(curPc, insn, 1);
            traceSuspectArmLoopRead(curPc, insn);
        }
        return stepArm();
    }

    private void recordArmSample(int curPc, int insn, int weight) {
        pcRing[pcRingCursor] = curPc;
        pcRingCursor = (pcRingCursor + 1) % pcRing.length;
        if (pcRingCount < pcRing.length) pcRingCount++;
        opHistogram[classifyArm(insn)] += weight;
    }

    private void recordThumbSample(int curPc, int insn16) {
        pcRing[pcRingCursor] = curPc;
        pcRingCursor = (pcRingCursor + 1) % pcRing.length;
        if (pcRingCount < pcRing.length) pcRingCount++;
        int top = (insn16 >>> 12) & 0xF;
        int bucket = switch (top) {
            case 0x4, 0x5, 0x6, 0x7, 0x8, 0x9, 0xC -> 13; // Thumb LDR/STR/LDM/STM
            case 0xD, 0xE, 0xF -> ((insn16 & 0xFF00) == 0xDF00) ? 15 : 14; // Thumb SVC / Branch
            default -> 12; // Thumb ALU/MOV
        };
        opHistogram[bucket]++;
    }

    private void traceSuspectArmLoopRead(int curPc, int insn) {
        DeveloperDiagnostics.StallDetector det = stallDetector;
        if (det == null || !det.shouldTraceReads()) return;
        if (Integer.compareUnsigned(curPc, det.suspectWindowStart()) < 0
                || Integer.compareUnsigned(curPc, det.suspectWindowEnd()) > 0) {
            return;
        }
        int op27_25 = (insn >>> 25) & 7;
        boolean load = (insn & (1 << 20)) != 0;
        if (!load) return;
        if (op27_25 == 2) { // LDR / LDRB immediate offset
            int rn = (insn >>> 16) & 15;
            int base = (rn == 15) ? (curPc + 8) : r[rn];
            int imm = insn & 0xFFF;
            boolean up = (insn & (1 << 23)) != 0;
            boolean pre = (insn & (1 << 24)) != 0;
            int ea = pre ? (up ? base + imm : base - imm) : base;
            det.recordLoopRead(ea, mem.read32(ea));
        } else if (op27_25 == 0 && (insn & 0x0190_00F0) == 0x0190_0090) { // LDREX*
            int rn = (insn >>> 16) & 15;
            int ea = r[rn];
            det.recordLoopRead(ea, mem.read32(ea));
        } else if (op27_25 == 0 && (insn & 0x90) == 0x90 && (insn & 0x60) != 0) { // LDRH / LDRSB / LDRSH
            int rn = (insn >>> 16) & 15;
            int base = (rn == 15) ? (curPc + 8) : r[rn];
            int off = ((insn & (1 << 22)) != 0)
                    ? (((insn >>> 4) & 0xF0) | (insn & 0xF))
                    : r[insn & 15];
            boolean up = (insn & (1 << 23)) != 0;
            boolean pre = (insn & (1 << 24)) != 0;
            int ea = pre ? (up ? base + off : base - off) : base;
            det.recordLoopRead(ea, mem.read32(ea));
        } else if (op27_25 == 4) { // LDM
            int rn = (insn >>> 16) & 15;
            int ea = r[rn];
            det.recordLoopRead(ea, mem.read32(ea));
        }
    }

    private static int classifyArm(int insn) {
        if ((insn & 0x0F00_0000) == 0x0F00_0000) return 0; // SVC
        int op27_25 = (insn >>> 25) & 7;
        return switch (op27_25) {
            case 0 -> {
                if ((insn & 0x0FFF_FFF0) == 0x012F_FF10 || (insn & 0x0FFF_FFF0) == 0x012F_FF30) yield 1; // BX/BLX
                if ((insn & 0x0F80_00F0) == 0x0180_0090) yield 2; // LDREX/STREX
                if ((insn & 0x0FC0_00F0) == 0x0000_0090) yield 3; // MUL/MLA
                if ((insn & 0x90) == 0x90 && (insn & 0x60) != 0) yield 4; // LDRH/STRH
                yield 5; // DataProc reg
            }
            case 1 -> 6; // DataProc imm
            case 2, 3 -> (insn & (1 << 20)) != 0 ? 7 : 8; // LDR / STR
            case 4 -> 9;  // LDM/STM
            case 5 -> 10; // B/BL
            default -> 11; // VFP/CP15
        };
    }

    public static String armBucketLabel(int bucket) {
        return switch (bucket) {
            case 0 -> "ARM SVC";
            case 1 -> "ARM BX/BLX";
            case 2 -> "ARM LDREX/STREX";
            case 3 -> "ARM MUL/MLA";
            case 4 -> "ARM LDRH/STRH";
            case 5 -> "ARM DataProc (reg)";
            case 6 -> "ARM DataProc (imm)";
            case 7 -> "ARM LDR/LDRB";
            case 8 -> "ARM STR/STRB";
            case 9 -> "ARM LDM/STM";
            case 10 -> "ARM B/BL";
            case 11 -> "ARM VFP/CP15";
            case 12 -> "Thumb ALU/MOV";
            case 13 -> "Thumb LDR/STR/LDM";
            case 14 -> "Thumb Branch";
            case 15 -> "Thumb SVC";
            default -> "ARM/Thumb #" + bucket;
        };
    }

    // =========================================================================
    // ARMv6K 32-bit execution
    // =========================================================================

    private int stepArm() {
        int pc = r[15];
        int insn = mem.read32(pc);
        r[15] = pc + 4;
        return execDecodedArm(insn, pc);
    }

    int execDecodedArm(int insn, int pc) {

        int cond = insn >>> 28;
        if (cond == 0xF) {
            return execUnconditionalArm(insn, pc);
        }
        if (!condPassed(cond)) return 1;

        int op27_25 = (insn >>> 25) & 7;

        // SVC (SWI)
        if ((insn & 0x0F00_0000) == 0x0F00_0000) {
            if (svcHandler != null) svcHandler.handleSvc(this, insn & 0xFF);
            return 4;
        }

        // Branch / Branch with Link
        if (op27_25 == 5) {
            if ((insn & (1 << 24)) != 0) r[14] = pc + 4;
            int off = (insn << 8) >> 6;
            r[15] = pc + 8 + off;
            return 3;
        }

        // Coprocessor (VFPv2 CP10/CP11 & CP15 system control)
        if (op27_25 == 6 || (op27_25 == 7 && (insn & (1 << 24)) == 0)) {
            return execCoprocessor(insn, pc);
        }

        // Block data transfer (LDM / STM)
        if (op27_25 == 4) {
            execLdmStm(insn, pc);
            return 3;
        }

        // Single data transfer (LDR / STR / LDRB / STRB)
        if (op27_25 == 2 || (op27_25 == 3 && (insn & 0x10) == 0)) {
            execSingleTransfer(insn, pc);
            return 2;
        }

        // Media instructions (op27_25 == 3 && bit 4 == 1): UXTB/UXTH/SXTB/SXTH/REV/REV16/REVSH/PKH/SAT
        if (op27_25 == 3) {
            execMedia(insn);
            return 1;
        }

        // op27_25 == 0 or 1: check special encodings first when bit 25 == 0
        if (op27_25 == 0) {
            // BX / BLX (register)
            if ((insn & 0x0FFF_FFD0) == 0x012F_FF10) {
                int target = r[insn & 15];
                if ((insn & 0x20) != 0) r[14] = pc + 4;
                branchExchange(target);
                return 3;
            }
            // CLZ
            if ((insn & 0x0FFF_0FF0) == 0x016F_0F10) {
                int rd = (insn >>> 12) & 15;
                int rm = insn & 15;
                r[rd] = Integer.numberOfLeadingZeros(r[rm]);
                return 1;
            }
            // MRS
            if ((insn & 0x0FBF_0FFF) == 0x010F_0000) {
                r[(insn >>> 12) & 15] = cpsr;
                return 1;
            }
            // MSR (reg)
            if ((insn & 0x0FB0_FFF0) == 0x0120_F000) {
                writeCpsrMasked((insn >>> 16) & 15, r[insn & 15]);
                return 1;
            }
            // Exclusive access (LDREX / STREX / LDREXB / STREXB / LDREXH / STREXH)
            if ((insn & 0x0F80_00F0) == 0x0180_0090) {
                execExclusive(insn);
                return 2;
            }
            // SWP / SWPB
            if ((insn & 0x0FB0_0FF0) == 0x0100_0090) {
                int rn = (insn >>> 16) & 15;
                int rd = (insn >>> 12) & 15;
                int rm = insn & 15;
                int addr = r[rn];
                if ((insn & (1 << 22)) != 0) {
                    int old = mem.read8(addr);
                    mem.write8(addr, r[rm]);
                    r[rd] = old;
                } else {
                    int old = mem.read32(addr);
                    mem.write32(addr, r[rm]);
                    r[rd] = old;
                }
                return 3;
            }
            // Multiply & Multiply-Long (bits 7..4 == 1001)
            if ((insn & 0x0F00_00F0) == 0x0000_0090) {
                execMultiply(insn);
                return 2;
            }
            // Extra load/store: LDRH/STRH/LDRSB/LDRSH/LDRD/STRD (bit 7 == 1, bit 4 == 1)
            if ((insn & 0x90) == 0x90) {
                execExtraLoadStore(insn, pc);
                return 2;
            }
            // Halfword signed multiplies (SMULxy, SMLAxy, SMULWy, SMLAWy)
            if ((insn & 0x0F90_0090) == 0x0100_0080) {
                execHalfwordMultiply(insn);
                return 2;
            }
        } else {
            // op27_25 == 1: MSR immediate, MOVW, MOVT
            if ((insn & 0x0FB0_F000) == 0x0320_F000) {
                int imm = Integer.rotateRight(insn & 0xFF, ((insn >>> 8) & 15) * 2);
                writeCpsrMasked((insn >>> 16) & 15, imm);
                return 1;
            }
            if ((insn & 0x0FF0_0000) == 0x0300_0000) { // MOVW
                int rd = (insn >>> 12) & 15;
                int imm16 = ((insn >>> 4) & 0xF000) | (insn & 0xFFF);
                r[rd] = imm16;
                return 1;
            }
            if ((insn & 0x0FF0_0000) == 0x0340_0000) { // MOVT
                int rd = (insn >>> 12) & 15;
                int imm16 = ((insn >>> 4) & 0xF000) | (insn & 0xFFF);
                r[rd] = (r[rd] & 0xFFFF) | (imm16 << 16);
                return 1;
            }
        }

        // Standard Data Processing
        execDataProc(insn, pc);
        return 1;
    }

    private int execUnconditionalArm(int insn, int pc) {
        if ((insn & 0x0E00_0000) == 0x0A00_0000) { // BLX (immediate)
            r[14] = pc + 4;
            int h = (insn >>> 23) & 2;
            int off = ((insn << 8) >> 6) | h;
            r[15] = (pc + 8 + off) & ~1;
            cpsr |= FLAG_T;
            return 3;
        }
        if (insn == 0xF57F_F01F) { // CLREX
            exclusiveValid = false;
            return 1;
        }
        // DMB / DSB / ISB / PLD / CPS -> safe no-op in interpreter
        return 1;
    }

    private void execDataProc(int insn, int pc) {
        int op = (insn >>> 21) & 15;
        boolean s = (insn & (1 << 20)) != 0;
        int rn = (insn >>> 16) & 15;
        int rd = (insn >>> 12) & 15;
        boolean regShift = (insn & (1 << 25)) == 0 && (insn & 0x10) != 0;
        int op1 = rn == 15 ? (regShift ? pc + 12 : pc + 8) : r[rn];
        int carry = (cpsr & FLAG_C) != 0 ? 1 : 0;
        boolean shiftCarry = carry != 0;
        int op2;
        if ((insn & (1 << 25)) != 0) {
            int imm = insn & 0xFF;
            int rot = ((insn >>> 8) & 15) * 2;
            op2 = Integer.rotateRight(imm, rot);
            if (rot != 0) shiftCarry = op2 < 0;
        } else {
            int rm = insn & 15;
            int val = rm == 15 ? (regShift ? pc + 12 : pc + 8) : r[rm];
            int stype = (insn >>> 5) & 3;
            int amt = regShift ? (r[(insn >>> 8) & 15] & 0xFF) : ((insn >>> 7) & 31);
            switch (stype) {
                case 0 -> { // LSL
                    if (amt == 0) { op2 = val; }
                    else if (amt < 32) { shiftCarry = ((val >>> (32 - amt)) & 1) != 0; op2 = val << amt; }
                    else if (amt == 32) { shiftCarry = (val & 1) != 0; op2 = 0; }
                    else { shiftCarry = false; op2 = 0; }
                }
                case 1 -> { // LSR
                    int a = (!regShift && amt == 0) ? 32 : amt;
                    if (a == 0) { op2 = val; }
                    else if (a < 32) { shiftCarry = ((val >>> (a - 1)) & 1) != 0; op2 = val >>> a; }
                    else if (a == 32) { shiftCarry = val < 0; op2 = 0; }
                    else { shiftCarry = false; op2 = 0; }
                }
                case 2 -> { // ASR
                    int a = (!regShift && amt == 0) ? 32 : amt;
                    if (a == 0) { op2 = val; }
                    else if (a < 32) { shiftCarry = ((val >> (a - 1)) & 1) != 0; op2 = val >> a; }
                    else { shiftCarry = val < 0; op2 = val >> 31; }
                }
                default -> { // ROR / RRX
                    if (!regShift && amt == 0) {
                        shiftCarry = (val & 1) != 0;
                        op2 = (carry << 31) | (val >>> 1);
                    } else if (amt == 0) {
                        op2 = val;
                    } else {
                        op2 = Integer.rotateRight(val, amt & 31);
                        shiftCarry = op2 < 0;
                    }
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
            case 7 -> { res = op2 - op1 - (1 - carry); arith = true; cOut = Integer.toUnsignedLong(op2) >= Integer.toUnsignedLong(op1) + (1 - carry); vOut = ((op2 ^ op1) & (op2 ^ res)) < 0; }
            case 8 -> { res = op1 & op2; write = false; }
            case 9 -> { res = op1 ^ op2; write = false; }
            case 10 -> { res = op1 - op2; write = false; arith = true; cOut = Integer.compareUnsigned(op1, op2) >= 0; vOut = ((op1 ^ op2) & (op1 ^ res)) < 0; }
            case 11 -> { res = op1 + op2; write = false; arith = true; cOut = (Integer.toUnsignedLong(op1) + Integer.toUnsignedLong(op2)) > 0xFFFF_FFFFL; vOut = ((~(op1 ^ op2)) & (op1 ^ res)) < 0; }
            case 12 -> res = op1 | op2;
            case 13 -> res = op2;
            case 14 -> res = op1 & ~op2;
            case 15 -> res = ~op2;
        }
        if (write) {
            r[rd] = rd == 15 ? (res & ~3) : res;
        }
        if (s && rd != 15) {
            setNZ(res);
            if (cOut) cpsr |= FLAG_C; else cpsr &= ~FLAG_C;
            if (arith) {
                if (vOut) cpsr |= FLAG_V; else cpsr &= ~FLAG_V;
            }
        }
    }

    private void execMultiply(int insn) {
        int op = (insn >>> 21) & 7;
        boolean s = (insn & (1 << 20)) != 0;
        int rd = (insn >>> 16) & 15;
        int rn = (insn >>> 12) & 15;
        int rs = (insn >>> 8) & 15;
        int rm = insn & 15;
        switch (op) {
            case 0 -> { // MUL
                int res = r[rm] * r[rs];
                r[rd] = res;
                if (s) setNZ(res);
            }
            case 1 -> { // MLA
                int res = r[rm] * r[rs] + r[rn];
                r[rd] = res;
                if (s) setNZ(res);
            }
            case 4 -> { // UMULL
                long res = Integer.toUnsignedLong(r[rm]) * Integer.toUnsignedLong(r[rs]);
                r[rn] = (int) res;
                r[rd] = (int) (res >>> 32);
                if (s) setNZ64(res);
            }
            case 5 -> { // UMLAL
                long acc = Integer.toUnsignedLong(r[rn]) | (Integer.toUnsignedLong(r[rd]) << 32);
                long res = acc + Integer.toUnsignedLong(r[rm]) * Integer.toUnsignedLong(r[rs]);
                r[rn] = (int) res;
                r[rd] = (int) (res >>> 32);
                if (s) setNZ64(res);
            }
            case 6 -> { // SMULL
                long res = (long) r[rm] * (long) r[rs];
                r[rn] = (int) res;
                r[rd] = (int) (res >>> 32);
                if (s) setNZ64(res);
            }
            case 7 -> { // SMLAL
                long acc = Integer.toUnsignedLong(r[rn]) | ((long) r[rd] << 32);
                long res = acc + (long) r[rm] * (long) r[rs];
                r[rn] = (int) res;
                r[rd] = (int) (res >>> 32);
                if (s) setNZ64(res);
            }
            default -> { }
        }
    }

    private void execHalfwordMultiply(int insn) {
        int op = (insn >>> 21) & 3;
        int rd = (insn >>> 16) & 15;
        int rn = (insn >>> 12) & 15;
        int rs = (insn >>> 8) & 15;
        int rm = insn & 15;
        int x = (insn & (1 << 5)) != 0 ? (r[rm] >> 16) : (short) r[rm];
        int y = (insn & (1 << 6)) != 0 ? (r[rs] >> 16) : (short) r[rs];
        switch (op) {
            case 0 -> r[rd] = x * y + r[rn];                                     // SMLAxy
            case 1 -> r[rd] = (int) (((long) r[rm] * y) >> 16) + ((insn & (1 << 5)) == 0 ? r[rn] : 0); // SMLAWy/SMULWy
            case 3 -> r[rd] = x * y;                                             // SMULxy
            default -> { }
        }
    }

    private void execMedia(int insn) {
        int rd = (insn >>> 12) & 15;
        int rn = (insn >>> 16) & 15;
        int rm = insn & 15;
        int op1 = (insn >>> 20) & 31;
        int op2 = (insn >>> 5) & 7;
        int rot = ((insn >>> 10) & 3) * 8;
        int rotated = Integer.rotateRight(r[rm], rot);
        if (op1 == 0x0A && op2 == 3) { // SXTB / SXTAB
            int ext = (byte) rotated;
            r[rd] = rn == 15 ? ext : (r[rn] + ext);
        } else if (op1 == 0x0B && op2 == 3) { // SXTH / SXTAH
            int ext = (short) rotated;
            r[rd] = rn == 15 ? ext : (r[rn] + ext);
        } else if (op1 == 0x0E && op2 == 3) { // UXTB / UXTAB
            int ext = rotated & 0xFF;
            r[rd] = rn == 15 ? ext : (r[rn] + ext);
        } else if (op1 == 0x0F && op2 == 3) { // UXTH / UXTAH
            int ext = rotated & 0xFFFF;
            r[rd] = rn == 15 ? ext : (r[rn] + ext);
        } else if (op1 == 0x0B && op2 == 1) { // REV
            r[rd] = Integer.reverseBytes(r[rm]);
        } else if (op1 == 0x0B && op2 == 5) { // REV16
            int v = r[rm];
            r[rd] = ((v & 0x00FF00FF) << 8) | ((v >>> 8) & 0x00FF00FF);
        } else if (op1 == 0x0F && op2 == 5) { // REVSH
            int v = r[rm];
            r[rd] = (short) (((v & 0xFF) << 8) | ((v >>> 8) & 0xFF));
        } else if (op1 == 0x08 && (op2 & 1) == 0) { // PKHBT / PKHTB
            int amt = (insn >>> 7) & 31;
            if ((insn & (1 << 6)) == 0) {
                r[rd] = (r[rn] & 0xFFFF) | ((r[rm] << amt) & 0xFFFF_0000);
            } else {
                r[rd] = (r[rn] & 0xFFFF_0000) | ((r[rm] >> (amt == 0 ? 32 : amt)) & 0xFFFF);
            }
        } else if (op1 == 0x08 && op2 == 5) { // SEL (select bytes using CPSR.GE[3:0])
            int ge = (cpsr >>> 16) & 0xF;
            int a = r[rn], b = r[rm], out = 0;
            for (int i = 0; i < 4; i++) {
                int shift = i * 8;
                out |= (((ge & (1 << i)) != 0 ? a : b) & (0xFF << shift));
            }
            r[rd] = out;
        } else if (op1 >= 0x01 && op1 <= 0x07) { // ARMv6K parallel add/subtract (SADD8/SSUB8/UADD8/USUB8/UQSUB8/etc.)
            execParallelAddSub(op1, op2, rd, rn, rm);
        } else if (op1 == 0x08 && op2 == 3) { // SXTB16 / SXTAB16
            int lo = (byte) rotated & 0xFFFF;
            int hi = (byte) (rotated >>> 16) & 0xFFFF;
            if (rn == 15) {
                r[rd] = (hi << 16) | lo;
            } else {
                r[rd] = (((((r[rn] >>> 16) + hi) & 0xFFFF) << 16) | ((r[rn] + lo) & 0xFFFF));
            }
        } else if (op1 == 0x0C && op2 == 3) { // UXTB16 / UXTAB16
            int lo = rotated & 0xFF;
            int hi = (rotated >>> 16) & 0xFF;
            if (rn == 15) {
                r[rd] = (hi << 16) | lo;
            } else {
                r[rd] = (((((r[rn] >>> 16) + hi) & 0xFFFF) << 16) | ((r[rn] + lo) & 0xFFFF));
            }
        } else if (op1 == 0x0A && (op2 & 1) == 0 || op1 == 0x0B && (op2 & 1) == 0) { // SSAT
            int satPos = ((insn >>> 16) & 31) + 1;
            int amt = (insn >>> 7) & 31;
            int val = (insn & (1 << 6)) != 0 ? (r[rm] >> (amt == 0 ? 32 : amt)) : (r[rm] << amt);
            int max = (1 << (satPos - 1)) - 1;
            int min = -(1 << (satPos - 1));
            r[rd] = val > max ? max : (Math.max(val, min));
        } else if (op1 == 0x0E && (op2 & 1) == 0 || op1 == 0x0F && (op2 & 1) == 0) { // USAT
            int satPos = (insn >>> 16) & 31;
            int amt = (insn >>> 7) & 31;
            int val = (insn & (1 << 6)) != 0 ? (r[rm] >> (amt == 0 ? 32 : amt)) : (r[rm] << amt);
            int max = (1 << satPos) - 1;
            r[rd] = val < 0 ? 0 : (Math.min(val, max));
        } else if (op1 == 0x18 && op2 == 0) { // USAD8 / USADA8 (rd in bits 19:16, rn in bits 15:12, rs in bits 11:8)
            int dest = rn;
            int accReg = rd;
            int rs = (insn >>> 8) & 15;
            int a = r[rm], b = r[rs], sum = 0;
            for (int i = 0; i < 4; i++) {
                sum += Math.abs(((a >>> (i * 8)) & 0xFF) - ((b >>> (i * 8)) & 0xFF));
            }
            r[dest] = accReg == 15 ? sum : (sum + r[accReg]);
        }
    }

    private void execParallelAddSub(int op1, int op2, int rd, int rn, int rm) {
        int a = r[rn], b = r[rm];
        boolean unsigned = op1 >= 0x05;
        boolean saturating = (op1 == 0x02 || op1 == 0x06);
        boolean halving = (op1 == 0x03 || op1 == 0x07);
        boolean setGe = (op1 == 0x01 || op1 == 0x05);
        int ge = 0;
        if (op2 == 4 || op2 == 7) { // 8-bit parallel: op2=4 ADD8, op2=7 SUB8
            boolean sub = (op2 == 7);
            int res = 0;
            for (int i = 0; i < 4; i++) {
                int shift = i * 8;
                int x = unsigned ? ((a >>> shift) & 0xFF) : (byte) (a >>> shift);
                int y = unsigned ? ((b >>> shift) & 0xFF) : (byte) (b >>> shift);
                int v = sub ? (x - y) : (x + y);
                if (setGe) {
                    boolean cond = unsigned ? (sub ? v >= 0 : v >= 0x100) : (v >= 0);
                    if (cond) ge |= (1 << i);
                }
                if (halving) v >>= 1;
                if (saturating) {
                    v = unsigned ? Math.max(0, Math.min(255, v)) : Math.max(-128, Math.min(127, v));
                }
                res |= (v & 0xFF) << shift;
            }
            r[rd] = res;
            if (setGe) cpsr = (cpsr & ~0x000F_0000) | (ge << 16);
        } else if (op2 == 0 || op2 == 3 || op2 == 1 || op2 == 2) { // 16-bit parallel: ADD16/SUB16/ASX/SAX
            int a0 = unsigned ? (a & 0xFFFF) : (short) a;
            int a1 = unsigned ? ((a >>> 16) & 0xFFFF) : (short) (a >>> 16);
            int b0 = unsigned ? (b & 0xFFFF) : (short) b;
            int b1 = unsigned ? ((b >>> 16) & 0xFFFF) : (short) (b >>> 16);
            int v0, v1;
            boolean sub0, sub1;
            switch (op2) {
                case 0 -> { v0 = a0 + b0; v1 = a1 + b1; sub0 = false; sub1 = false; } // ADD16
                case 1 -> { v0 = a0 - b1; v1 = a1 + b0; sub0 = true;  sub1 = false; } // ASX
                case 2 -> { v0 = a0 + b1; v1 = a1 - b0; sub0 = false; sub1 = true;  } // SAX
                default -> { v0 = a0 - b0; v1 = a1 - b1; sub0 = true; sub1 = true;  } // SUB16
            }
            if (setGe) {
                boolean c0 = unsigned ? (sub0 ? v0 >= 0 : v0 >= 0x10000) : (v0 >= 0);
                boolean c1 = unsigned ? (sub1 ? v1 >= 0 : v1 >= 0x10000) : (v1 >= 0);
                if (c0) ge |= 0x3;
                if (c1) ge |= 0xC;
                cpsr = (cpsr & ~0x000F_0000) | (ge << 16);
            }
            if (halving) { v0 >>= 1; v1 >>= 1; }
            if (saturating) {
                v0 = unsigned ? Math.max(0, Math.min(65535, v0)) : Math.max(-32768, Math.min(32767, v0));
                v1 = unsigned ? Math.max(0, Math.min(65535, v1)) : Math.max(-32768, Math.min(32767, v1));
            }
            r[rd] = ((v1 & 0xFFFF) << 16) | (v0 & 0xFFFF);
        }
    }

    private void execExclusive(int insn) {
        int op = (insn >>> 20) & 7;
        int rn = (insn >>> 16) & 15;
        int rd = (insn >>> 12) & 15;
        int rm = insn & 15;
        int addr = r[rn];
        switch (op) {
            case 1 -> { // LDREX
                int v = mem.read32(addr);
                r[rd] = v;
                exclusiveValid = true;
                exclusiveAddress = addr;
                exclusiveLoadedValue = v;
            }
            case 0 -> { // STREX
                if (exclusiveValid && exclusiveAddress == addr && mem.read32(addr) == exclusiveLoadedValue) {
                    mem.write32(addr, r[rm]);
                    r[rd] = 0;
                } else {
                    r[rd] = 1;
                }
                exclusiveValid = false;
            }
            case 3 -> { // LDREXD
                int lo = mem.read32(addr);
                int hi = mem.read32(addr + 4);
                r[rd] = lo;
                if ((rd + 1) < 15) r[rd + 1] = hi;
                exclusiveValid = true;
                exclusiveAddress = addr;
                exclusiveLoadedValue = lo;
                exclusiveLoadedValueHi = hi;
            }
            case 2 -> { // STREXD
                if (exclusiveValid && exclusiveAddress == addr
                        && mem.read32(addr) == exclusiveLoadedValue
                        && mem.read32(addr + 4) == exclusiveLoadedValueHi) {
                    mem.write32(addr, r[rm]);
                    mem.write32(addr + 4, (rm + 1) < 15 ? r[rm + 1] : 0);
                    r[rd] = 0;
                } else {
                    r[rd] = 1;
                }
                exclusiveValid = false;
            }
            case 5 -> { // LDREXB
                int v = mem.read8(addr);
                r[rd] = v;
                exclusiveValid = true;
                exclusiveAddress = addr;
                exclusiveLoadedValue = v;
            }
            case 4 -> { // STREXB
                if (exclusiveValid && exclusiveAddress == addr && mem.read8(addr) == exclusiveLoadedValue) {
                    mem.write8(addr, r[rm]);
                    r[rd] = 0;
                } else r[rd] = 1;
                exclusiveValid = false;
            }
            case 7 -> { // LDREXH
                int v = mem.read16(addr);
                r[rd] = v;
                exclusiveValid = true;
                exclusiveAddress = addr;
                exclusiveLoadedValue = v;
            }
            case 6 -> { // STREXH
                if (exclusiveValid && exclusiveAddress == addr && mem.read16(addr) == exclusiveLoadedValue) {
                    mem.write16(addr, r[rm]);
                    r[rd] = 0;
                } else r[rd] = 1;
                exclusiveValid = false;
            }
            default -> { }
        }
    }

    private void execSingleTransfer(int insn, int pc) {
        boolean regOff = (insn & (1 << 25)) != 0;
        boolean pre = (insn & (1 << 24)) != 0;
        boolean up = (insn & (1 << 23)) != 0;
        boolean byt = (insn & (1 << 22)) != 0;
        boolean wb = (insn & (1 << 21)) != 0;
        boolean load = (insn & (1 << 20)) != 0;
        int rn = (insn >>> 16) & 15;
        int rd = (insn >>> 12) & 15;
        int base = rn == 15 ? pc + 8 : r[rn];
        int off;
        if (!regOff) {
            off = insn & 0xFFF;
        } else {
            int val = r[insn & 15];
            int stype = (insn >>> 5) & 3;
            int amt = (insn >>> 7) & 31;
            off = switch (stype) {
                case 0 -> val << amt;
                case 1 -> amt == 0 ? 0 : (val >>> amt);
                case 2 -> amt == 0 ? (val >> 31) : (val >> amt);
                default -> amt == 0 ? (((cpsr & FLAG_C) != 0 ? 1 << 31 : 0) | (val >>> 1)) : Integer.rotateRight(val, amt);
            };
        }
        int delta = up ? off : -off;
        int addr = pre ? base + delta : base;
        if (load) {
            int val = byt ? mem.read8(addr) : mem.read32(addr);
            if (rd == 15) branchExchange(val);
            else r[rd] = val;
        } else {
            int val = rd == 15 ? pc + 12 : r[rd];
            if (byt) mem.write8(addr, val);
            else mem.write32(addr, val);
        }
        if ((!pre || wb) && rn != 15 && (!load || rn != rd)) {
            r[rn] = base + delta;
        }
    }

    private void execExtraLoadStore(int insn, int pc) {
        boolean pre = (insn & (1 << 24)) != 0;
        boolean up = (insn & (1 << 23)) != 0;
        boolean immFlag = (insn & (1 << 22)) != 0;
        boolean wb = (insn & (1 << 21)) != 0;
        boolean load = (insn & (1 << 20)) != 0;
        int rn = (insn >>> 16) & 15;
        int rd = (insn >>> 12) & 15;
        int sh = (insn >>> 5) & 3;
        int base = rn == 15 ? pc + 8 : r[rn];
        int off = immFlag ? (((insn >>> 4) & 0xF0) | (insn & 0xF)) : r[insn & 15];
        int delta = up ? off : -off;
        int addr = pre ? base + delta : base;
        if (load) {
            switch (sh) {
                case 1 -> r[rd] = mem.read16(addr);
                case 2 -> r[rd] = (byte) mem.read8(addr);
                case 3 -> r[rd] = (short) mem.read16(addr);
                default -> { }
            }
        } else {
            switch (sh) {
                case 1 -> mem.write16(addr, r[rd]);
                case 2 -> { // LDRD
                    r[rd] = mem.read32(addr);
                    r[(rd + 1) & 15] = mem.read32(addr + 4);
                }
                case 3 -> { // STRD
                    mem.write32(addr, r[rd]);
                    mem.write32(addr + 4, r[(rd + 1) & 15]);
                }
                default -> { }
            }
        }
        if ((!pre || wb) && rn != 15 && (!load || rn != rd)) {
            r[rn] = base + delta;
        }
    }

    private void execLdmStm(int insn, int pc) {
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
            if (load) {
                int v = mem.read32(addr);
                if (i == 15) branchExchange(v);
                else r[i] = v;
            } else {
                mem.write32(addr, i == 15 ? pc + 12 : r[i]);
            }
            addr += 4;
        }
        if (wb && (!load || (mask & (1 << rn)) == 0)) {
            r[rn] = up ? base + count * 4 : base - count * 4;
        }
    }

    // =========================================================================
    // Coprocessors: CP15 (TLS/System) and VFPv2 (CP10/CP11)
    // =========================================================================

    private int execCoprocessor(int insn, int pc) {
        int cp = (insn >>> 8) & 15;
        if (cp == 15) {
            return execCp15(insn);
        }
        if (cp == 10 || cp == 11) {
            return execVfp(insn, pc, cp == 11);
        }
        return 1;
    }

    private int execCp15(int insn) {
        boolean mrc = (insn & (1 << 20)) != 0;
        int opc1 = (insn >>> 21) & 7;
        int crn = (insn >>> 16) & 15;
        int rt = (insn >>> 12) & 15;
        int opc2 = (insn >>> 5) & 7;
        int crm = insn & 15;
        if (mrc) {
            if (crn == 13 && crm == 0 && opc1 == 0 && opc2 == 3) { // TPIDRURO (TLS!)
                r[rt] = tpidruro;
            } else if (crn == 13 && crm == 0 && opc1 == 0 && opc2 == 2) {
                r[rt] = tpidrurw;
            } else if (crn == 0 && crm == 0 && opc1 == 0 && opc2 == 5) { // MPIDR (core ID)
                r[rt] = coreId & 3;
            } else {
                r[rt] = 0;
            }
        } else {
            if (crn == 13 && crm == 0 && opc1 == 0 && opc2 == 2) {
                tpidrurw = r[rt];
            }
            // Cache / barrier / TLB ops (c7) safely ignored in interpreter
        }
        return 1;
    }

    private int execVfp(int insn, int pc, boolean dbl) {
        int op27_25 = (insn >>> 25) & 7;
        if (op27_25 == 6) {
            // VLDR / VSTR / VLDM / VSTM / VMOV (two ARM registers <-> two single or one double)
            boolean p = (insn & (1 << 24)) != 0;
            boolean u = (insn & (1 << 23)) != 0;
            boolean dBit = (insn & (1 << 22)) != 0;
            boolean w = (insn & (1 << 21)) != 0;
            boolean load = (insn & (1 << 20)) != 0;
            if (!p && !u && dBit && !w) {
                // ARMv6 VFPv2 VMOV (two ARM registers <-> Sm,Sm+1 or Dm): 0xEC4/0xEC5 (P=0, U=0, D=1, W=0)
                int rt2 = (insn >>> 16) & 15;
                int rt = (insn >>> 12) & 15;
                int mBit = (insn >>> 5) & 1;
                int vm = insn & 15;
                int sIdx = dbl ? ((vm & 15) * 2) : (((vm << 1) | mBit) & 31);
                if (load) {
                    r[rt] = sBits[sIdx];
                    r[rt2] = sBits[(sIdx + 1) & 31];
                } else {
                    sBits[sIdx] = r[rt];
                    sBits[(sIdx + 1) & 31] = r[rt2];
                }
                return 1;
            }
            int rn = (insn >>> 16) & 15;
            int vd = (insn >>> 12) & 15;
            int imm8 = insn & 0xFF;
            int base = rn == 15 ? pc + 8 : r[rn];
            if (p && !w) { // VLDR / VSTR
                int addr = u ? base + (imm8 << 2) : base - (imm8 << 2);
                if (dbl) {
                    int idx = (dBit ? 16 : 0) | vd;
                    int sIdx = (idx & 15) * 2;
                    if (load) {
                        sBits[sIdx] = mem.read32(addr);
                        sBits[sIdx + 1] = mem.read32(addr + 4);
                    } else {
                        mem.write32(addr, sBits[sIdx]);
                        mem.write32(addr + 4, sBits[sIdx + 1]);
                    }
                } else {
                    int sIdx = (vd << 1) | (dBit ? 1 : 0);
                    if (load) sBits[sIdx] = mem.read32(addr);
                    else mem.write32(addr, sBits[sIdx]);
                }
            } else { // VLDM / VSTM (including FLDMX/FSTMX when dbl && (imm8 & 1) != 0)
                int words = imm8;
                int regWords = dbl ? (words & ~1) : words;
                int addr = u ? base : base - words * 4;
                int startS = dbl ? ((vd & 15) * 2) : ((vd << 1) | (dBit ? 1 : 0));
                for (int i = 0; i < regWords; i++) {
                    int si = (startS + i) & 31;
                    if (load) sBits[si] = mem.read32(addr);
                    else mem.write32(addr, sBits[si]);
                    addr += 4;
                }
                if (w && rn != 15) r[rn] = u ? base + words * 4 : base - words * 4;
            }
            return 2;
        }
        // op27_25 == 7
        if ((insn & 0x10) != 0) {
            // VFP register transfers: VMOV (ARM<->S/D), VMRS, VMSR
            int opc1 = (insn >>> 21) & 7;
            boolean toArm = (insn & (1 << 20)) != 0;
            int vn = (insn >>> 16) & 15;
            int rt = (insn >>> 12) & 15;
            int nBit = (insn >>> 7) & 1;
            if (opc1 == 7 && vn == 1 && toArm) { // VMRS
                if (rt == 15) {
                    cpsr = (cpsr & 0x0FFF_FFFF) | (fpscr & 0xF000_0000);
                } else {
                    r[rt] = fpscr;
                }
            } else if (opc1 == 7 && vn == 1) { // VMSR
                fpscr = r[rt];
            } else if (!dbl && opc1 == 0) { // VMOV ARM <-> Sn
                int sn = (vn << 1) | nBit;
                if (toArm) r[rt] = sBits[sn];
                else sBits[sn] = r[rt];
            } else if (dbl && (opc1 == 0 || opc1 == 1)) { // VMOV ARM <-> Dd[0/1]
                int sIdx = (vn * 2) + opc1;
                if (toArm) r[rt] = sBits[sIdx];
                else sBits[sIdx] = r[rt];
            }
            return 1;
        }
        // VFP data processing (including VFPv2 Short Vectors via FPSCR.LEN / FPSCR.STRIDE)
        int p = (insn >>> 23) & 1;
        int dBit = (insn >>> 22) & 1;
        int q = (insn >>> 21) & 1;
        int rBit = (insn >>> 20) & 1;
        int vn = (insn >>> 16) & 15;
        int vd = (insn >>> 12) & 15;
        int nBit = (insn >>> 7) & 1;
        int sBit = (insn >>> 6) & 1;
        int mBit = (insn >>> 5) & 1;
        int vm = insn & 15;
        int sd = dbl ? vd : ((vd << 1) | dBit);
        int sn = dbl ? vn : ((vn << 1) | nBit);
        int sm = dbl ? vm : ((vm << 1) | mBit);

        // VFPv2 non-vectorizable ops: VCMP / VCVT (p=1, q=1, rBit=1, opc2 >= 4)
        if (p == 1 && q == 1 && rBit == 1 && vn >= 4) {
            int opc2 = vn;
            if (opc2 == 4 || opc2 == 5) { // VCMP (nBit=0) / VCMPE (nBit=1)
                double a = dbl ? dReg(sd) : sReg(sd);
                double b = opc2 == 5 ? 0.0 : (dbl ? dReg(sm) : sReg(sm));
                fpscr &= 0x0FFF_FFFF;
                if (Double.isNaN(a) || Double.isNaN(b)) fpscr |= FLAG_C | FLAG_V;
                else if (a == b) fpscr |= FLAG_Z | FLAG_C;
                else if (a < b) fpscr |= FLAG_N;
                else fpscr |= FLAG_C;
            } else if (opc2 == 7 && nBit == 1) { // VCVT float <-> double
                if (dbl) {
                    int dstS = (vd << 1) | dBit;
                    setSReg(dstS, (float) dReg(vm));
                } else {
                    int srcS = (vm << 1) | mBit;
                    setDReg(vd, sReg(srcS));
                }
            } else if (opc2 == 8) { // VCVT int/uint -> float/double (nBit=1 signed, nBit=0 unsigned)
                int srcS = (vm << 1) | mBit;
                double val = nBit == 1 ? (double) sBits[srcS] : (double) Integer.toUnsignedLong(sBits[srcS]);
                if (dbl) setDReg(vd, val); else setSReg(sd, (float) val);
            } else if (opc2 == 12 || opc2 == 13) { // VCVT float/double -> uint/int (nBit=1 to_zero, nBit=0 FPSCR)
                double val = dbl ? dReg(vm) : sReg((vm << 1) | mBit);
                int dstS = (vd << 1) | dBit;
                if (Double.isNaN(val)) {
                    sBits[dstS] = 0;
                } else if (opc2 == 12) {
                    if (val <= 0.0) sBits[dstS] = 0;
                    else if (val >= 4294967295.0) sBits[dstS] = -1;
                    else sBits[dstS] = (int) (nBit == 1 ? (long) val : Math.round(val));
                } else {
                    if (val <= Integer.MIN_VALUE) sBits[dstS] = Integer.MIN_VALUE;
                    else if (val >= Integer.MAX_VALUE) sBits[dstS] = Integer.MAX_VALUE;
                    else sBits[dstS] = nBit == 1 ? (int) val : (int) Math.round(val);
                }
            }
            return 2;
        }

        // VFPv2 Short Vector iteration (scalar when FPSCR.LEN == 0 or dest is in Bank 0)
        int vecLen = ((fpscr >>> 16) & 7) + 1;
        int bankMask = dbl ? 3 : 7;
        int bank0Limit = dbl ? 4 : 8;
        int iters = (vecLen > 1 && sd >= bank0Limit) ? vecLen : 1;
        int vecStride = ((fpscr >>> 20) & 3) == 3 ? 2 : 1;
        boolean mIsVec = sm >= bank0Limit;
        boolean nIsVec = sn >= bank0Limit;
        int cd = sd, cn = sn, cm = sm;

        for (int it = 0; it < iters; it++) {
            if (p == 0 && q == 0 && rBit == 0) { // VMLA / VMLS
                if (dbl) setDReg(cd, dReg(cd) + (sBit == 0 ? dReg(cn) * dReg(cm) : -(dReg(cn) * dReg(cm))));
                else setSReg(cd, sReg(cd) + (sBit == 0 ? sReg(cn) * sReg(cm) : -(sReg(cn) * sReg(cm))));
            } else if (p == 0 && q == 0 && rBit == 1) { // VNMLS / VNMLA
                if (dbl) setDReg(cd, (sBit == 0 ? -dReg(cd) + dReg(cn) * dReg(cm) : -dReg(cd) - dReg(cn) * dReg(cm)));
                else setSReg(cd, (sBit == 0 ? -sReg(cd) + sReg(cn) * sReg(cm) : -sReg(cd) - sReg(cn) * sReg(cm)));
            } else if (p == 0 && q == 1 && rBit == 0) { // VMUL / VNMUL
                if (dbl) setDReg(cd, sBit == 0 ? dReg(cn) * dReg(cm) : -(dReg(cn) * dReg(cm)));
                else setSReg(cd, sBit == 0 ? sReg(cn) * sReg(cm) : -(sReg(cn) * sReg(cm)));
            } else if (p == 0 && q == 1 && rBit == 1) { // VADD / VSUB
                if (dbl) setDReg(cd, sBit == 0 ? dReg(cn) + dReg(cm) : dReg(cn) - dReg(cm));
                else setSReg(cd, sBit == 0 ? sReg(cn) + sReg(cm) : sReg(cn) - sReg(cm));
            } else if (p == 1 && q == 0 && rBit == 0 && sBit == 0) { // VDIV
                if (dbl) setDReg(cd, dReg(cn) / dReg(cm));
                else setSReg(cd, sReg(cn) / sReg(cm));
            } else if (p == 1 && q == 1 && rBit == 1) { // Unary: VMOV/VABS (opc2=0), VNEG/VSQRT (opc2=1), bit 7 = nBit!
                if (vn == 0 && nBit == 0) { // VMOV reg
                    if (dbl) setDReg(cd, dReg(cm)); else setSReg(cd, sReg(cm));
                } else if (vn == 0 && nBit == 1) { // VABS
                    if (dbl) setDReg(cd, Math.abs(dReg(cm))); else setSReg(cd, Math.abs(sReg(cm)));
                } else if (vn == 1 && nBit == 0) { // VNEG
                    if (dbl) setDReg(cd, -dReg(cm)); else setSReg(cd, -sReg(cm));
                } else if (vn == 1 && nBit == 1) { // VSQRT
                    if (dbl) setDReg(cd, Math.sqrt(dReg(cm))); else setSReg(cd, (float) Math.sqrt(sReg(cm)));
                }
            }
            if (iters > 1) {
                cd = (cd & ~bankMask) | ((cd + vecStride) & bankMask);
                if (nIsVec) cn = (cn & ~bankMask) | ((cn + vecStride) & bankMask);
                if (mIsVec) cm = (cm & ~bankMask) | ((cm + vecStride) & bankMask);
            }
        }
        return 2;
    }

    // =========================================================================
    // Thumb-1 16-bit execution
    // =========================================================================

    private int stepThumb() {
        int pc = r[15];
        int insn = mem.read16(pc);
        r[15] = pc + 2;

        int top3 = insn >>> 13;
        switch (top3) {
            case 0 -> { // Shift / Add / Sub
                int op = (insn >>> 11) & 3;
                int rd = insn & 7;
                int rs = (insn >>> 3) & 7;
                int imm5 = (insn >>> 6) & 31;
                if (op == 3) {
                    int rn = (insn >>> 6) & 7;
                    int b = (insn & (1 << 10)) != 0 ? rn : r[rn];
                    if ((insn & (1 << 9)) == 0) setAddFlags(rd, r[rs], b);
                    else setSubFlags(rd, r[rs], b);
                } else {
                    int val = r[rs];
                    int res = switch (op) {
                        case 0 -> { if (imm5 != 0) setCarry(((val >>> (32 - imm5)) & 1) != 0); yield val << imm5; }
                        case 1 -> { int a = imm5 == 0 ? 32 : imm5; setCarry(((val >>> (a - 1)) & 1) != 0); yield a == 32 ? 0 : (val >>> a); }
                        default -> { int a = imm5 == 0 ? 32 : imm5; setCarry(((val >> Math.min(a - 1, 31)) & 1) != 0); yield a == 32 ? (val >> 31) : (val >> a); }
                    };
                    r[rd] = res;
                    setNZ(res);
                }
            }
            case 1 -> { // MOV / CMP / ADD / SUB imm8
                int op = (insn >>> 11) & 3;
                int rd = (insn >>> 8) & 7;
                int imm8 = insn & 0xFF;
                switch (op) {
                    case 0 -> { r[rd] = imm8; setNZ(imm8); }
                    case 1 -> setSubFlags(-1, r[rd], imm8);
                    case 2 -> setAddFlags(rd, r[rd], imm8);
                    default -> setSubFlags(rd, r[rd], imm8);
                }
            }
            case 2 -> {
                if ((insn & 0xFC00) == 0x4000) { // ALU ops
                    execThumbAlu(insn);
                } else if ((insn & 0xFC00) == 0x4400) { // Hi-reg / BX / BLX
                    int op = (insn >>> 8) & 3;
                    int rd = (insn & 7) | ((insn >>> 4) & 8);
                    int rs = (insn >>> 3) & 15;
                    int sv = rs == 15 ? pc + 4 : r[rs];
                    switch (op) {
                        case 0 -> r[rd] = (rd == 15 ? pc + 4 : r[rd]) + sv;
                        case 1 -> setSubFlags(-1, r[rd], sv);
                        case 2 -> r[rd] = rd == 15 ? (sv & ~1) : sv;
                        case 3 -> { if ((insn & 0x80) != 0) r[14] = (pc + 2) | 1; branchExchange(sv); }
                    }
                } else if ((insn & 0xF800) == 0x4800) { // PC-relative LDR
                    int rd = (insn >>> 8) & 7;
                    int addr = ((pc + 4) & ~3) + ((insn & 0xFF) << 2);
                    r[rd] = mem.read32(addr);
                } else { // Register-offset LDR/STR
                    int rd = insn & 7;
                    int rb = (insn >>> 3) & 7;
                    int ro = (insn >>> 6) & 7;
                    int addr = r[rb] + r[ro];
                    switch ((insn >>> 9) & 7) {
                        case 0 -> mem.write32(addr, r[rd]);
                        case 1 -> mem.write16(addr, r[rd]);
                        case 2 -> mem.write8(addr, r[rd]);
                        case 3 -> r[rd] = (byte) mem.read8(addr);
                        case 4 -> r[rd] = mem.read32(addr);
                        case 5 -> r[rd] = mem.read16(addr);
                        case 6 -> r[rd] = mem.read8(addr);
                        default -> r[rd] = (short) mem.read16(addr);
                    }
                }
            }
            case 3 -> { // Immediate-offset LDR/STR/LDRB/STRB
                int rd = insn & 7;
                int rb = (insn >>> 3) & 7;
                int imm5 = (insn >>> 6) & 31;
                switch ((insn >>> 11) & 3) {
                    case 0 -> mem.write32(r[rb] + (imm5 << 2), r[rd]);
                    case 1 -> r[rd] = mem.read32(r[rb] + (imm5 << 2));
                    case 2 -> mem.write8(r[rb] + imm5, r[rd]);
                    default -> r[rd] = mem.read8(r[rb] + imm5);
                }
            }
            case 4 -> { // Halfword imm & SP-relative LDR/STR
                if ((insn & 0x1000) == 0) {
                    int rd = insn & 7;
                    int rb = (insn >>> 3) & 7;
                    int imm = ((insn >>> 6) & 31) << 1;
                    if ((insn & 0x0800) == 0) mem.write16(r[rb] + imm, r[rd]);
                    else r[rd] = mem.read16(r[rb] + imm);
                } else {
                    int rd = (insn >>> 8) & 7;
                    int imm = (insn & 0xFF) << 2;
                    if ((insn & 0x0800) == 0) mem.write32(r[13] + imm, r[rd]);
                    else r[rd] = mem.read32(r[13] + imm);
                }
            }
            case 5 -> { // Load address / SP adjust / PUSH / POP / SXTH / REV
                if ((insn & 0x1000) == 0) {
                    int rd = (insn >>> 8) & 7;
                    int imm = (insn & 0xFF) << 2;
                    r[rd] = ((insn & 0x0800) == 0 ? ((pc + 4) & ~3) : r[13]) + imm;
                } else if ((insn & 0x0F00) == 0x0000) { // ADD/SUB SP
                    int imm = (insn & 0x7F) << 2;
                    r[13] += (insn & 0x80) == 0 ? imm : -imm;
                } else if ((insn & 0x0600) == 0x0400) { // PUSH / POP
                    boolean pop = (insn & 0x0800) != 0;
                    boolean lrPc = (insn & 0x0100) != 0;
                    int mask = (insn & 0xFF) | (lrPc ? (pop ? (1 << 15) : (1 << 14)) : 0);
                    if (pop) {
                        for (int i = 0; i < 16; i++) {
                            if ((mask & (1 << i)) == 0) continue;
                            int v = mem.read32(r[13]);
                            r[13] += 4;
                            if (i == 15) branchExchange(v); else r[i] = v;
                        }
                    } else {
                        r[13] -= Integer.bitCount(mask) * 4;
                        int a = r[13];
                        for (int i = 0; i < 16; i++) {
                            if ((mask & (1 << i)) == 0) continue;
                            mem.write32(a, r[i]);
                            a += 4;
                        }
                    }
                } else if ((insn & 0x0F00) == 0x0200) { // SXTH/SXTB/UXTH/UXTB
                    int rd = insn & 7;
                    int rm = (insn >>> 3) & 7;
                    r[rd] = switch ((insn >>> 6) & 3) {
                        case 0 -> (short) r[rm];
                        case 1 -> (byte) r[rm];
                        case 2 -> r[rm] & 0xFFFF;
                        default -> r[rm] & 0xFF;
                    };
                } else if ((insn & 0x0F00) == 0x0A00) { // REV / REV16 / REVSH
                    int rd = insn & 7;
                    int rm = (insn >>> 3) & 7;
                    int v = r[rm];
                    r[rd] = switch ((insn >>> 6) & 3) {
                        case 0 -> Integer.reverseBytes(v);
                        case 1 -> ((v & 0x00FF00FF) << 8) | ((v >>> 8) & 0x00FF00FF);
                        default -> (short) (((v & 0xFF) << 8) | ((v >>> 8) & 0xFF));
                    };
                }
            }
            case 6 -> { // LDMIA / STMIA / B<cond> / SVC
                if ((insn & 0x1000) == 0) {
                    int rb = (insn >>> 8) & 7;
                    int mask = insn & 0xFF;
                    boolean load = (insn & 0x0800) != 0;
                    int a = r[rb];
                    for (int i = 0; i < 8; i++) {
                        if ((mask & (1 << i)) == 0) continue;
                        if (load) r[i] = mem.read32(a); else mem.write32(a, r[i]);
                        a += 4;
                    }
                    if (!load || (mask & (1 << rb)) == 0) r[rb] = a;
                } else {
                    int cond = (insn >>> 8) & 15;
                    if (cond == 15) { // SVC
                        if (svcHandler != null) svcHandler.handleSvc(this, insn & 0xFF);
                    } else if (cond < 14 && condPassed(cond)) {
                        r[15] = pc + 4 + ((byte) insn << 1);
                    }
                }
            }
            default -> { // Unconditional B / BL / BLX
                int op = (insn >>> 11) & 3;
                int imm11 = insn & 0x7FF;
                switch (op) {
                    case 0 -> r[15] = pc + 4 + (((imm11 << 21) >> 20));
                    case 2 -> r[14] = pc + 4 + (((imm11 << 21) >> 9));
                    case 3 -> {
                        int target = r[14] + (imm11 << 1);
                        r[14] = (pc + 2) | 1;
                        r[15] = target & ~1;
                    }
                    case 1 -> { // BLX suffix
                        int target = (r[14] + (imm11 << 1)) & ~3;
                        r[14] = (pc + 2) | 1;
                        r[15] = target;
                        cpsr &= ~FLAG_T;
                    }
                }
            }
        }
        return 1;
    }

    private void execThumbAlu(int insn) {
        int op = (insn >>> 6) & 15;
        int rd = insn & 7;
        int rs = (insn >>> 3) & 7;
        int a = r[rd], b = r[rs];
        switch (op) {
            case 0 -> { r[rd] = a & b; setNZ(r[rd]); }
            case 1 -> { r[rd] = a ^ b; setNZ(r[rd]); }
            case 2 -> { int s = b & 0xFF; r[rd] = s < 32 ? (a << s) : 0; setNZ(r[rd]); }
            case 3 -> { int s = b & 0xFF; r[rd] = s < 32 ? (a >>> s) : 0; setNZ(r[rd]); }
            case 4 -> { int s = b & 0xFF; r[rd] = s < 32 ? (a >> s) : (a >> 31); setNZ(r[rd]); }
            case 5 -> { int c = (cpsr & FLAG_C) != 0 ? 1 : 0; long sum = Integer.toUnsignedLong(a) + Integer.toUnsignedLong(b) + c; r[rd] = (int) sum; setNZ(r[rd]); setCarry(sum > 0xFFFF_FFFFL); }
            case 6 -> { int c = (cpsr & FLAG_C) != 0 ? 1 : 0; long diff = Integer.toUnsignedLong(a) - Integer.toUnsignedLong(b) - (1 - c); r[rd] = (int) diff; setNZ(r[rd]); setCarry(diff >= 0); }
            case 7 -> { r[rd] = Integer.rotateRight(a, b & 31); setNZ(r[rd]); }
            case 8 -> setNZ(a & b);
            case 9 -> setSubFlags(rd, 0, b);
            case 10 -> setSubFlags(-1, a, b);
            case 11 -> setAddFlags(-1, a, b);
            case 12 -> { r[rd] = a | b; setNZ(r[rd]); }
            case 13 -> { r[rd] = a * b; setNZ(r[rd]); }
            case 14 -> { r[rd] = a & ~b; setNZ(r[rd]); }
            default -> { r[rd] = ~b; setNZ(r[rd]); }
        }
    }

    private void branchExchange(int target) {
        if ((target & 1) != 0) {
            cpsr |= FLAG_T;
            r[15] = target & ~1;
        } else {
            cpsr &= ~FLAG_T;
            r[15] = target & ~3;
        }
    }

    private void writeCpsrMasked(int fieldMask, int value) {
        if ((fieldMask & 8) != 0) {
            cpsr = (cpsr & 0x07FF_FFFF) | (value & 0xF800_0000);
        }
    }

    private void setAddFlags(int rd, int a, int b) {
        int res = a + b;
        if (rd >= 0) r[rd] = res;
        setNZ(res);
        setCarry((Integer.toUnsignedLong(a) + Integer.toUnsignedLong(b)) > 0xFFFF_FFFFL);
        setOverflow(((~(a ^ b)) & (a ^ res)) < 0);
    }

    private void setSubFlags(int rd, int a, int b) {
        int res = a - b;
        if (rd >= 0) r[rd] = res;
        setNZ(res);
        setCarry(Integer.compareUnsigned(a, b) >= 0);
        setOverflow(((a ^ b) & (a ^ res)) < 0);
    }

    void setNZ(int res) {
        cpsr = (cpsr & ~(FLAG_N | FLAG_Z)) | (res < 0 ? FLAG_N : 0) | (res == 0 ? FLAG_Z : 0);
    }

    private void setNZ64(long res) {
        cpsr = (cpsr & ~(FLAG_N | FLAG_Z)) | (res < 0 ? FLAG_N : 0) | (res == 0 ? FLAG_Z : 0);
    }

    private void setCarry(boolean c) {
        if (c) cpsr |= FLAG_C; else cpsr &= ~FLAG_C;
    }

    private void setOverflow(boolean v) {
        if (v) cpsr |= FLAG_V; else cpsr &= ~FLAG_V;
    }

    boolean condPassed(int cond) {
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
