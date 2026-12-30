// SPDX-License-Identifier: MIT
package org.emu.core;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Clean-room Developer Mode diagnostics contract (off by default, zero overhead when disabled)
 * shared across GameCube, Nintendo 3DS, and the Desktop UI (pure Java 17, Android-safe).
 *
 * <p>Provides:
 * <ul>
 *   <li>Live boot stage, CPU state, PC/LR, and last service/command called ("where the game stopped");</li>
 *   <li>Bounded ring-buffer log of 3DS SVC/IPC calls and GameCube GX/CP/XF/BP commands;</li>
 *   <li>Sorted "unsupported" counters to identify missing services, registers, or texture formats;</li>
 *   <li>MRU decoded texture snapshots (format, address, dimensions, palette/TLUT info);</li>
 *   <li>Per-frame draw-call list with interactive draw-call-by-draw-call step limit;</li>
 *   <li>Copy-pasteable diagnostic report snapshot: last 30 PCs (per thread on 3DS), instruction
 *       histogram, interrupt generated/serviced counts, SI/HID read tracking, DVD reads,
 *       Timebase/Decrementer, 3DS thread wait objects, services called, and stall detection.</li>
 * </ul>
 */
public final class DeveloperDiagnostics {
    public static final int DEFAULT_LOG_CAPACITY = 256;
    public static final int DEFAULT_MAX_TEXTURES = 64;
    public static final int DEFAULT_MAX_DRAW_CALLS = 1024;
    public static final int PC_HISTORY_SIZE = 30;
    public static final double DEFAULT_STALL_THRESHOLD_SECONDS = 3.0;

    private static final DateTimeFormatter REPORT_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);

    public record BootStatus(
            String consoleName,
            String bootStage,
            String cpuState,
            String pcHex,
            String lrHex,
            String lastCall,
            long totalInstructions,
            int activeThreads,
            String extraSummary
    ) {}

    public record LogEntry(
            long frame,
            String category,
            String name,
            String detail,
            boolean unsupported
    ) {}

    public record UnsupportedStat(
            String key,
            long count,
            String lastDetail
    ) {}

    public record TextureInfo(
            int index,
            String formatName,
            int formatCode,
            int address,
            int width,
            int height,
            int paletteAddress,
            String paletteFormat,
            long lastFrame,
            int[] argbPreview
    ) {}

    public record DrawCallInfo(
            int frameIndex,
            int callIndex,
            String primitive,
            int vertexCount,
            int texAddress,
            String texFormat,
            int texWidth,
            int texHeight,
            String stateSummary
    ) {}

    /** Last up to 30 PC values captured for a CPU/thread (oldest to newest). */
    public record PcHistory(
            String threadLabel,
            int threadId,
            String state,
            int currentPc,
            int[] lastPcs
    ) {}

    /** Instruction frequency entry for the execution histogram. */
    public record InstructionFreq(
            String mnemonic,
            long count
    ) {}

    /** Generated vs. serviced interrupt counters per hardware/kernel source. */
    public record InterruptCounter(
            String source,
            long generated,
            long serviced,
            boolean pendingNow,
            boolean enabledNow
    ) {}

    /** Thread status snapshot (3DS multi-thread wait list and GameCube single main thread). */
    public record ThreadWaitInfo(
            int threadId,
            String name,
            String state,
            int pc,
            int lr,
            long instructions,
            String waitObject,
            int[] lastPcs
    ) {}

    /** Service call counter (3DS IPC services or GameCube subsystems). */
    public record ServiceCallStat(
            String service,
            long count,
            String lastCommand
    ) {}

    /** Emulated device-side input view: logical buttons vs. what the game actually read via SI/HID. */
    public record InputDeviceState(
            long gameReadCount,
            long hostPollCount,
            String logicalButtons,
            String gameSeenState,
            String analogSummary,
            String extraDetail
    ) {}

    /** Host UI-side input stage for the real-time Input Tracker and diagnostic report. */
    public record HostInputTrace(
            String hostRawInput,
            String logicalActions,
            String logicalButtons,
            boolean windowFocused,
            boolean menuOpen,
            boolean paused,
            String targetConsole
    ) {
        public static final HostInputTrace NONE =
                new HostInputTrace("(indisponível)", "(nenhuma)", "(nenhum)", false, false, false, "-");
    }

    /** DVD read telemetry for GameCube diagnostics. */
    public record DvdStatus(
            long dmaReadCount,
            long totalBytesRead,
            long lastOffset,
            int lastLength,
            String lastCommand,
            String discFormat,
            List<String> recentReads
    ) {
        public static final DvdStatus NONE = new DvdStatus(0, 0, 0, 0, "-", "-", List.of());
    }

    /** Stall/hang detection result when PC stays trapped in a tight loop or unchanged wait state. */
    public record StallInfo(
            boolean stalled,
            int loopStartPc,
            int loopEndPc,
            double stalledSeconds,
            long stalledFrames,
            String loopReadsSummary,
            String detail
    ) {
        public static final StallInfo NONE = new StallInfo(false, 0, 0, 0.0, 0, "(nenhuma)", "Sem travamento detectado.");
    }

    /** Nintendo 3DS GSP shared-memory interrupt &amp; GX command queue telemetry. */
    public record GspQueueStatus(
            int activeThreadId,
            int sharedMemAddress,
            int irqQueueIndex,
            int irqQueueCount,
            int irqErrorCode,
            int irqFlags,
            long missedOther,
            long missedPdc0,
            long missedPdc1,
            long totalConsumedByGame,
            long[] consumedByIrq,
            int cmdQueueIndex,
            int cmdQueueCount,
            int cmdQueueStatus,
            int cmdQueueFlags,
            String registeredThreadsSummary
    ) {
        public static final GspQueueStatus NONE = new GspQueueStatus(
                -1, 0, 0, 0, 0, 0, 0L, 0L, 0L, 0L, new long[0], 0, 0, 0, 0, "-");
    }

    /** Per-frame timing breakdown (ms/frame) across the 9 diagnostic components (Marco A4). */
    public record FrameTimeBreakdown(
            double cpuJitMs,
            double cpuInterpMs,
            double gpuCmdMs,
            double gpuRealMs,
            double y2rMs,
            double displayTransferMs,
            double presentMs,
            double audioMs,
            double devModeOverheadMs,
            double totalFrameMs,
            long sampledFrames
    ) {
        public static final FrameTimeBreakdown EMPTY =
                new FrameTimeBreakdown(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    /** Comprehensive JIT &amp; HLE statistics for Diagnostic Report v2 (Marco A4). */
    public record JitReportMetrics(
            double hitRatePercent,
            long cacheHits,
            long cacheTotal,
            int compiledBlocks,
            long totalCompiled,
            long evictedBlocks,
            long pendingCompiles,
            long queuedTotal,
            long droppedCompiles,
            double jitSharePercent,
            long jitExecutions,
            long interpExecutions,
            long cacheCollisions,
            long superblocksCompiled,
            double totalCompileMs,
            double budgetUsedMiB,
            double budgetMaxMiB,
            long idleSkips,
            long idleCyclesSaved,
            long hleMemOps,
            long hleMemBytes,
            long hleCacheOps
    ) {
        public static final JitReportMetrics EMPTY = new JitReportMetrics(
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);

        public static JitReportMetrics from(JitStats.Snapshot js, long hleMemOps, long hleMemBytes, long hleCacheOps) {
            if (js == null) return EMPTY;
            return new JitReportMetrics(
                    js.hitRatePercent(),
                    js.cacheHits(),
                    js.cacheHits() + js.cacheMisses(),
                    js.compiledBlocks(),
                    js.asyncCompletedCompiles(),
                    js.evictedBlocks(),
                    js.pendingCompiles(),
                    js.asyncQueuedCompiles(),
                    js.asyncDroppedCompiles(),
                    js.jitSharePercent(),
                    js.jitExecutions(),
                    js.interpExecutions(),
                    js.cacheCollisions(),
                    js.superblocksCompiled(),
                    js.totalCompileNanos() / 1_000_000.0,
                    js.codeBudgetUsedMiB(),
                    js.codeBudgetMaxMiB(),
                    js.idleSkips(),
                    js.idleCyclesSaved(),
                    hleMemOps,
                    hleMemBytes,
                    hleCacheOps);
        }
    }

    /** Hot 256-byte PC execution region for per-thread hotspot profiling (Marco A4). */
    public record PcRegionStat(int regionStartPc, int regionEndPc, long samples) {}

    /** Per-thread execution &amp; blocking profile (3DS multi-thread &amp; GameCube main thread). */
    public record ThreadPerfProfile(
            int threadId,
            String name,
            String state,
            double instructionsPerFrame,
            long totalInstructions,
            double blockedPercent,
            double blockedMsTotal,
            String blockedReason,
            List<PcRegionStat> topPcRegions
    ) {}

    /** Video pipeline counters &amp; live performance indicators (Marco A4). */
    public record VideoCounters(
            long framesConverted,
            long framesUploaded,
            long framesPresented,
            double presentationFps,
            double emulationSpeedPercent,
            double effectiveMips
    ) {
        public static final VideoCounters EMPTY = new VideoCounters(0, 0, 0, 0.0, 0.0, 0.0);
    }

    /** Captured framebuffer snapshot with ITU-R BT.709 mean luminance (0..255). */
    public record FramebufferSnapshot(
            String label,
            String fileName,
            int width,
            int height,
            int[] argb,
            double meanLuminance
    ) {}

    /** Computes mean ITU-R BT.709 luminance (0.0..255.0) across all pixels of an ARGB8888 buffer. */
    public static double meanLuminance(int[] argb, int width, int height) {
        if (argb == null || width <= 0 || height <= 0) return 0.0;
        int n = Math.min(argb.length, width * height);
        if (n <= 0) return 0.0;
        double sum = 0.0;
        for (int i = 0; i < n; i++) {
            int p = argb[i];
            int r = (p >>> 16) & 0xFF;
            int g = (p >>> 8) & 0xFF;
            int b = p & 0xFF;
            sum += 0.2126 * r + 0.7152 * g + 0.0722 * b;
        }
        return sum / n;
    }

    /** Aggregated Diagnostic Report v2 metrics &amp; framebuffer luminance summaries (Marco A4/A6). */
    public record ReportV2Extras(
            boolean devModeEnabled,
            FrameTimeBreakdown frameBreakdown,
            JitReportMetrics jitMetrics,
            List<ThreadPerfProfile> threadProfiles,
            VideoCounters videoCounters,
            List<FramebufferSnapshot> framebuffers,
            List<String> savedPngPaths,
            int emulatedCpuClockPercent,
            double configuredCpi
    ) {
        public ReportV2Extras(
                boolean devModeEnabled,
                FrameTimeBreakdown frameBreakdown,
                JitReportMetrics jitMetrics,
                List<ThreadPerfProfile> threadProfiles,
                VideoCounters videoCounters,
                List<FramebufferSnapshot> framebuffers,
                List<String> savedPngPaths) {
            this(devModeEnabled, frameBreakdown, jitMetrics, threadProfiles, videoCounters,
                    framebuffers, savedPngPaths, ConsoleClock.DEFAULT_CLOCK_PERCENT, ConsoleClock.DEFAULT_CPI);
        }

        public static final ReportV2Extras EMPTY = new ReportV2Extras(
                false, FrameTimeBreakdown.EMPTY, JitReportMetrics.EMPTY,
                List.of(), VideoCounters.EMPTY, List.of(), List.of(),
                ConsoleClock.DEFAULT_CLOCK_PERCENT, ConsoleClock.DEFAULT_CPI);

        public ReportV2Extras withHostMerge(FrameTimeBreakdown mergedBreakdown, VideoCounters mergedVideo,
                                            List<FramebufferSnapshot> fbs, List<String> pngPaths) {
            return new ReportV2Extras(
                    devModeEnabled,
                    mergedBreakdown != null ? mergedBreakdown : frameBreakdown,
                    jitMetrics,
                    threadProfiles,
                    mergedVideo != null ? mergedVideo : videoCounters,
                    fbs != null ? fbs : framebuffers,
                    pngPaths != null ? pngPaths : savedPngPaths,
                    emulatedCpuClockPercent,
                    configuredCpi);
        }
    }

    /** Complete snapshot used both by the Developer Mode UI and the copy-pasteable text report. */
    public record ReportSnapshot(
            long uptimeMillis,
            long frameCount,
            double targetFps,
            BootStatus bootStatus,
            List<PcHistory> pcHistories,
            List<InstructionFreq> instructionHistogram,
            List<InterruptCounter> interruptCounters,
            InputDeviceState inputDeviceState,
            DvdStatus dvdStatus,
            boolean hasTimeBase,
            long timeBase,
            int decrementer,
            long systemTick,
            List<ThreadWaitInfo> threads,
            List<ServiceCallStat> servicesCalled,
            List<UnsupportedStat> unsupportedCounters,
            StallInfo stallInfo,
            List<LogEntry> recentLogs,
            GspQueueStatus gspQueueStatus
    ) {
        public ReportSnapshot(
                long uptimeMillis, long frameCount, double targetFps, BootStatus bootStatus,
                List<PcHistory> pcHistories, List<InstructionFreq> instructionHistogram,
                List<InterruptCounter> interruptCounters, InputDeviceState inputDeviceState,
                DvdStatus dvdStatus, boolean hasTimeBase, long timeBase, int decrementer,
                long systemTick, List<ThreadWaitInfo> threads, List<ServiceCallStat> servicesCalled,
                List<UnsupportedStat> unsupportedCounters, StallInfo stallInfo, List<LogEntry> recentLogs) {
            this(uptimeMillis, frameCount, targetFps, bootStatus, pcHistories, instructionHistogram,
                    interruptCounters, inputDeviceState, dvdStatus, hasTimeBase, timeBase, decrementer,
                    systemTick, threads, servicesCalled, unsupportedCounters, stallInfo, recentLogs,
                    GspQueueStatus.NONE);
        }
    }

    /** Implemented by GameCubeConsole and N3dsConsole to expose Developer Mode diagnostics. */
    public interface Target {
        boolean isDeveloperDiagnosticsEnabled();
        void setDeveloperDiagnosticsEnabled(boolean enabled);
        BootStatus diagnosticBootStatus();
        List<LogEntry> recentDiagnosticLog();
        List<UnsupportedStat> unsupportedCounters();
        List<TextureInfo> capturedTextures();
        List<DrawCallInfo> frameDrawCalls();
        int drawCallDebugLimit();
        void setDrawCallDebugLimit(int limit);
        void clearDiagnosticCounters();

        default StallInfo diagnosticStallInfo() { return StallInfo.NONE; }

        default InputDeviceState diagnosticInputDeviceState() {
            return new InputDeviceState(0, 0, "(nenhum)", "(sem leitura)", "-", "-");
        }

        default ReportSnapshot diagnosticReportSnapshot() {
            return new ReportSnapshot(
                    0L, 0L, 60.0, diagnosticBootStatus(),
                    List.of(), List.of(), List.of(),
                    diagnosticInputDeviceState(), DvdStatus.NONE,
                    false, 0L, 0, 0L,
                    List.of(), List.of(), unsupportedCounters(),
                    diagnosticStallInfo(), recentDiagnosticLog());
        }

        /** Extended Diagnostic Report v2 metrics (per-frame breakdown, JIT/HLE, threads, video). */
        default ReportV2Extras diagnosticV2Extras() {
            return ReportV2Extras.EMPTY;
        }

        /** Captures display &amp; internal framebuffers (ARGB8888 + mean luminance) for PNG export. */
        default List<FramebufferSnapshot> captureDiagnosticFramebuffers() {
            return List.of();
        }
    }

    /**
     * Lightweight tight-loop & wait-state stall detector (pure Java, zero allocation on hot path).
     *
     * <p>Tracks dominant PC window (128-byte aligned bucket) per frame across consecutive frames,
     * ignoring transient exception vectors (e.g. GameCube 0x80000500 / 0x80000900) so periodic
     * VBlank interrupts do not hide a stuck polling loop. Once the CPU stays inside the same
     * 128-byte loop window (or the same unchanged blocking wait reason) for at least
     * {@link #thresholdSeconds}, raises a stall alert with the loop PC range and observed reads.
     */
    public static final class StallDetector {
        private static final int WINDOW_SHIFT = 7; // 128 bytes = 32 instructions (PPC/ARM)
        private static final int MAX_READ_SLOTS = 8;

        private final double thresholdSeconds;
        private int trackedBucket = -1;
        private int loopMinPc;
        private int loopMaxPc;
        private long consecutiveFrames;
        private double consecutiveSeconds;
        private String trackedWaitReason = "";
        private long consecutiveWaitFrames;
        private double consecutiveWaitSeconds;

        // Distinct memory/MMIO addresses read while PC is inside the suspect loop
        private final int[] readAddrs = new int[MAX_READ_SLOTS];
        private final int[] readValues = new int[MAX_READ_SLOTS];
        private final long[] readCounts = new long[MAX_READ_SLOTS];
        private int readSlotCount;

        private volatile StallInfo latest = StallInfo.NONE;

        public StallDetector() {
            this(DEFAULT_STALL_THRESHOLD_SECONDS);
        }

        public StallDetector(double thresholdSeconds) {
            this.thresholdSeconds = Math.max(0.1, thresholdSeconds);
        }

        public synchronized void reset() {
            trackedBucket = -1;
            loopMinPc = 0;
            loopMaxPc = 0;
            consecutiveFrames = 0;
            consecutiveSeconds = 0.0;
            trackedWaitReason = "";
            consecutiveWaitFrames = 0;
            consecutiveWaitSeconds = 0.0;
            readSlotCount = 0;
            latest = StallInfo.NONE;
        }

        /** True when a candidate loop has persisted long enough to warrant tracing memory reads inside it. */
        public boolean shouldTraceReads() {
            return consecutiveFrames >= 8;
        }

        public int suspectWindowStart() {
            return trackedBucket < 0 ? 0 : (trackedBucket << WINDOW_SHIFT);
        }

        public int suspectWindowEnd() {
            return trackedBucket < 0 ? 0 : ((trackedBucket << WINDOW_SHIFT) + (1 << WINDOW_SHIFT) - 1);
        }

        /** Records an effective address and value read by a load instruction inside the suspect loop. */
        public synchronized void recordLoopRead(int address, int value) {
            for (int i = 0; i < readSlotCount; i++) {
                if (readAddrs[i] == address) {
                    readValues[i] = value;
                    readCounts[i]++;
                    return;
                }
            }
            if (readSlotCount < MAX_READ_SLOTS) {
                readAddrs[readSlotCount] = address;
                readValues[readSlotCount] = value;
                readCounts[readSlotCount] = 1;
                readSlotCount++;
            }
        }

        @FunctionalInterface
        public interface AddressDescriber {
            String describe(int address);
        }

        /**
         * Evaluates one frame's sampled PCs (excluding transient exception vectors) and optional
         * blocking wait reason.
         */
        public synchronized void observeFrame(int[] recentPcs, int currentPc, double frameRate,
                                              boolean isWaiting, String waitReason,
                                              AddressDescriber describer) {
            double dt = 1.0 / Math.max(1.0, frameRate);

            // Case 1: Thread/CPU is blocked on the exact same synchronization object across frames
            if (isWaiting && waitReason != null && !waitReason.isEmpty() && !"-".equals(waitReason)) {
                if (waitReason.equals(trackedWaitReason)) {
                    consecutiveWaitFrames++;
                    consecutiveWaitSeconds += dt;
                } else {
                    trackedWaitReason = waitReason;
                    consecutiveWaitFrames = 1;
                    consecutiveWaitSeconds = dt;
                }
                if (consecutiveWaitSeconds >= thresholdSeconds) {
                    String detail = String.format(Locale.ROOT,
                            "CPU/thread principal aguardando há %.1f s (%d quadros) em PC=0x%08X: %s",
                            consecutiveWaitSeconds, consecutiveWaitFrames, currentPc, waitReason);
                    latest = new StallInfo(true, currentPc, currentPc,
                            consecutiveWaitSeconds, consecutiveWaitFrames, waitReason, detail);
                    return;
                }
            } else {
                trackedWaitReason = "";
                consecutiveWaitFrames = 0;
                consecutiveWaitSeconds = 0.0;
            }

            // Case 2: Tight busy-wait loop in the same 128-byte PC window (ignoring exception vectors)
            int dominantBucket = -1;
            int dominantCount = 0;
            int nonExceptionTotal = 0;
            int minPc = Integer.MAX_VALUE;
            int maxPc = Integer.MIN_VALUE;

            if (recentPcs != null && recentPcs.length > 0) {
                // Tiny O(N^2) mode search for N <= 30 (zero allocation!)
                for (int i = 0; i < recentPcs.length; i++) {
                    int p = recentPcs[i];
                    if (p == 0 || isExceptionVector(p)) continue;
                    nonExceptionTotal++;
                    int b = p >>> WINDOW_SHIFT;
                    int cnt = 0;
                    for (int j = 0; j < recentPcs.length; j++) {
                        int pj = recentPcs[j];
                        if (pj != 0 && !isExceptionVector(pj) && (pj >>> WINDOW_SHIFT) == b) {
                            cnt++;
                        }
                    }
                    if (cnt > dominantCount) {
                        dominantCount = cnt;
                        dominantBucket = b;
                    }
                }
                if (dominantBucket >= 0) {
                    for (int p : recentPcs) {
                        if (p != 0 && (p >>> WINDOW_SHIFT) == dominantBucket) {
                            if (Integer.compareUnsigned(p, minPc) < 0 || minPc == Integer.MAX_VALUE) minPc = p;
                            if (Integer.compareUnsigned(p, maxPc) > 0 || maxPc == Integer.MIN_VALUE) maxPc = p;
                        }
                    }
                }
            } else if (currentPc != 0 && !isExceptionVector(currentPc)) {
                dominantBucket = currentPc >>> WINDOW_SHIFT;
                dominantCount = 1;
                nonExceptionTotal = 1;
                minPc = currentPc;
                maxPc = currentPc;
            }

            boolean tightCluster = dominantBucket >= 0 && nonExceptionTotal > 0
                    && dominantCount * 10 >= nonExceptionTotal * 7; // >= 70% of samples in same 128B window
            if (tightCluster) {
                if (dominantBucket == trackedBucket) {
                    consecutiveFrames++;
                    consecutiveSeconds += dt;
                    if (minPc != Integer.MAX_VALUE && Integer.compareUnsigned(minPc, loopMinPc) < 0) loopMinPc = minPc;
                    if (maxPc != Integer.MIN_VALUE && Integer.compareUnsigned(maxPc, loopMaxPc) > 0) loopMaxPc = maxPc;
                } else {
                    trackedBucket = dominantBucket;
                    loopMinPc = minPc == Integer.MAX_VALUE ? currentPc : minPc;
                    loopMaxPc = maxPc == Integer.MIN_VALUE ? currentPc : maxPc;
                    consecutiveFrames = 1;
                    consecutiveSeconds = dt;
                    readSlotCount = 0;
                }
            } else {
                trackedBucket = -1;
                consecutiveFrames = 0;
                consecutiveSeconds = 0.0;
                readSlotCount = 0;
                latest = StallInfo.NONE;
                return;
            }

            if (consecutiveSeconds >= thresholdSeconds) {
                String reads = formatLoopReads(describer);
                String range = loopMinPc == loopMaxPc
                        ? String.format(Locale.ROOT, "0x%08X", loopMinPc)
                        : String.format(Locale.ROOT, "0x%08X..0x%08X", loopMinPc, loopMaxPc);
                String detail = String.format(Locale.ROOT,
                        "PC preso no laço %s há %.1f s (%d quadros) — leituras: %s",
                        range, consecutiveSeconds, consecutiveFrames, reads);
                latest = new StallInfo(true, loopMinPc, loopMaxPc,
                        consecutiveSeconds, consecutiveFrames, reads, detail);
            } else {
                latest = StallInfo.NONE;
            }
        }

        private String formatLoopReads(AddressDescriber describer) {
            if (readSlotCount == 0) {
                return "(nenhuma leitura de memória/registrador capturada no laço)";
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < readSlotCount; i++) {
                if (i > 0) sb.append("; ");
                int addr = readAddrs[i];
                String label = describer != null ? describer.describe(addr) : "MEM";
                sb.append(String.format(Locale.ROOT, "0x%08X (%s, val=0x%08X, x%d)",
                        addr, label, readValues[i], readCounts[i]));
            }
            return sb.toString();
        }

        private static boolean isExceptionVector(int pc) {
            // GameCube PowerPC exception vectors (0x80000100..0x80001FFF)
            return Integer.compareUnsigned(pc, 0x8000_0100) >= 0
                    && Integer.compareUnsigned(pc, 0x8000_2000) < 0;
        }

        public StallInfo latest() {
            return latest;
        }
    }

    /** Thread-safe, opt-in diagnostics collector with single-boolean fast path when disabled. */
    public static final class Collector {
        private static final class Counter {
            long count;
            String lastDetail;
        }

        private volatile boolean enabled;
        private volatile int drawCallLimit = -1; // -1 = unlimited (normal rendering)
        private volatile String lastCall = "(nenhum)";
        private volatile long currentFrame;
        private volatile long sessionStartNanos = System.nanoTime();

        private final LogEntry[] logRing = new LogEntry[DEFAULT_LOG_CAPACITY];
        private int logCursor;
        private int logCount;

        private final Map<String, Counter> unsupported = new LinkedHashMap<>();
        private final Map<String, Counter> servicesCalled = new LinkedHashMap<>();
        private final Map<Long, TextureInfo> textures = new LinkedHashMap<>(64, 0.75f, true);
        private final Map<Long, Long> textureHashes = new HashMap<>(64);
        private final List<DrawCallInfo> currentFrameDraws = new ArrayList<>(128);
        private List<DrawCallInfo> lastCompletedFrameDraws = List.of();
        private int frameDrawCounter;
        private int frameTexCaptures;
        private static final int MAX_NEW_TEX_CAPTURES_PER_FRAME = 8;
        private long devOverheadNanos;

        public boolean isEnabled() { return enabled; }

        /** Adds measured wall-clock overhead spent inside Developer Mode hooks (0 when disabled). */
        public void addOverheadNanos(long nanos) {
            if (enabled && nanos > 0L) {
                devOverheadNanos += nanos;
            }
        }

        public long takeOverheadNanos() {
            long v = devOverheadNanos;
            devOverheadNanos = 0L;
            return v;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
            if (!enabled) {
                this.drawCallLimit = -1;
            }
        }

        public void markSessionStart() {
            this.sessionStartNanos = System.nanoTime();
        }

        public long uptimeMillis() {
            return Math.max(0L, (System.nanoTime() - sessionStartNanos) / 1_000_000L);
        }

        public long currentFrame() { return currentFrame; }

        public int drawCallLimit() { return drawCallLimit; }

        public void setDrawCallLimit(int limit) {
            this.drawCallLimit = limit < 0 ? -1 : limit;
        }

        public String lastCall() { return lastCall; }

        public void beginFrame(long frame) {
            currentFrame = frame;
            if (!enabled && drawCallLimit < 0) return;
            synchronized (this) {
                if (!currentFrameDraws.isEmpty()) {
                    lastCompletedFrameDraws = List.copyOf(currentFrameDraws);
                    currentFrameDraws.clear();
                } else if (frameDrawCounter == 0 && !lastCompletedFrameDraws.isEmpty() && frame > 1) {
                    // Keep last non-empty frame list visible when paused/idle between draws
                }
                frameDrawCounter = 0;
                frameTexCaptures = 0;
            }
        }

        /** Fast check before formatting draw-call strings (avoids GC churn past the per-frame cap). */
        public boolean wantsDrawCallDetails() {
            return enabled && frameDrawCounter <= DEFAULT_MAX_DRAW_CALLS;
        }

        /**
         * Fast pre-check before CPU texture decoding in Developer Mode: skips redundant decodes
         * and allocations for textures already captured on this frame or unchanged by content hash.
         */
        public boolean needsTextureCapture(long key, long contentHash) {
            if (!enabled) return false;
            synchronized (this) {
                TextureInfo existing = textures.get(key);
                if (existing != null) {
                    if (existing.lastFrame() == currentFrame) return false;
                    if (contentHash != 0L) {
                        Long prevHash = textureHashes.get(key);
                        if (prevHash != null && prevHash == contentHash) return false;
                    }
                }
                return frameTexCaptures < MAX_NEW_TEX_CAPTURES_PER_FRAME;
            }
        }

        /** Returns true if this draw call should execute (false when past the developer draw-call step limit). */
        public boolean shouldExecuteDrawCall() {
            int lim = drawCallLimit;
            if (lim < 0) return true;
            return frameDrawCounter < lim;
        }

        public int nextDrawCallIndex() {
            return frameDrawCounter++;
        }

        public void recordServiceCall(String service, String command) {
            if (!enabled || service == null) return;
            synchronized (this) {
                Counter c = servicesCalled.get(service);
                if (c == null && servicesCalled.size() < 128) {
                    c = new Counter();
                    servicesCalled.put(service, c);
                }
                if (c != null) {
                    c.count++;
                    c.lastDetail = command == null ? "" : command;
                }
            }
        }

        public void recordCall(String category, String name, String detail, boolean isUnsupported) {
            if (!enabled) return;
            String summary = category + " · " + name + (detail == null || detail.isEmpty() ? "" : " (" + detail + ")");
            lastCall = summary;
            synchronized (this) {
                logRing[logCursor] = new LogEntry(currentFrame, category, name, detail == null ? "" : detail, isUnsupported);
                logCursor = (logCursor + 1) % logRing.length;
                if (logCount < logRing.length) logCount++;
                if (isUnsupported) {
                    String key = category + ":" + name;
                    Counter c = unsupported.get(key);
                    if (c == null) {
                        if (unsupported.size() < 512) {
                            c = new Counter();
                            unsupported.put(key, c);
                        }
                    }
                    if (c != null) {
                        c.count++;
                        c.lastDetail = detail == null ? "" : detail;
                    }
                }
            }
        }

        public void recordUnsupported(String category, String name, String detail) {
            recordCall(category, name, detail, true);
        }

        public void recordDrawCall(int callIndex, String primitive, int vertexCount,
                                   int texAddress, String texFormat, int texWidth, int texHeight,
                                   String stateSummary) {
            if (!enabled) return;
            synchronized (this) {
                if (currentFrameDraws.size() < DEFAULT_MAX_DRAW_CALLS) {
                    currentFrameDraws.add(new DrawCallInfo((int) currentFrame, callIndex, primitive, vertexCount,
                            texAddress, texFormat, texWidth, texHeight, stateSummary));
                }
            }
        }

        public void captureTexture(long key, String formatName, int formatCode, int address,
                                   int width, int height, int paletteAddress, String paletteFormat,
                                   int[] argbPreview) {
            captureTextureInternal(key, 0L, formatName, formatCode, address, width, height,
                    paletteAddress, paletteFormat, argbPreview, true);
        }

        /** Captures a freshly allocated preview array without cloning it a second time. */
        public void captureTextureOwned(long key, long contentHash, String formatName, int formatCode,
                                        int address, int width, int height, int paletteAddress,
                                        String paletteFormat, int[] ownedArgbPreview) {
            captureTextureInternal(key, contentHash, formatName, formatCode, address, width, height,
                    paletteAddress, paletteFormat, ownedArgbPreview, false);
        }

        private void captureTextureInternal(long key, long contentHash, String formatName, int formatCode,
                                            int address, int width, int height, int paletteAddress,
                                            String paletteFormat, int[] argbPreview, boolean cloneArray) {
            if (!enabled) return;
            synchronized (this) {
                TextureInfo existing = textures.get(key);
                if (existing != null && existing.lastFrame() == currentFrame) return;
                if (textures.size() >= DEFAULT_MAX_TEXTURES && !textures.containsKey(key)) {
                    Long oldest = textures.keySet().iterator().next();
                    textures.remove(oldest);
                    textureHashes.remove(oldest);
                }
                int[] stored = argbPreview == null ? new int[0] : (cloneArray ? argbPreview.clone() : argbPreview);
                textures.put(key, new TextureInfo(textures.size(), formatName, formatCode, address,
                        width, height, paletteAddress, paletteFormat == null ? "-" : paletteFormat,
                        currentFrame, stored));
                if (contentHash != 0L) {
                    textureHashes.put(key, contentHash);
                } else {
                    textureHashes.remove(key);
                }
                frameTexCaptures++;
            }
        }

        public synchronized List<LogEntry> recentLog() {
            List<LogEntry> out = new ArrayList<>(logCount);
            int start = (logCursor - logCount + logRing.length) % logRing.length;
            for (int i = 0; i < logCount; i++) {
                LogEntry e = logRing[(start + i) % logRing.length];
                if (e != null) out.add(e);
            }
            return out;
        }

        public synchronized List<UnsupportedStat> unsupportedStats() {
            List<UnsupportedStat> out = new ArrayList<>(unsupported.size());
            for (var e : unsupported.entrySet()) {
                out.add(new UnsupportedStat(e.getKey(), e.getValue().count, e.getValue().lastDetail));
            }
            out.sort(Comparator.comparingLong(UnsupportedStat::count).reversed()
                    .thenComparing(UnsupportedStat::key));
            return out;
        }

        public synchronized List<ServiceCallStat> servicesCalledStats() {
            List<ServiceCallStat> out = new ArrayList<>(servicesCalled.size());
            for (var e : servicesCalled.entrySet()) {
                out.add(new ServiceCallStat(e.getKey(), e.getValue().count, e.getValue().lastDetail));
            }
            out.sort(Comparator.comparingLong(ServiceCallStat::count).reversed()
                    .thenComparing(ServiceCallStat::service));
            return out;
        }

        public synchronized List<TextureInfo> capturedTextures() {
            List<TextureInfo> out = new ArrayList<>(textures.size());
            int idx = 0;
            for (TextureInfo t : textures.values()) {
                out.add(new TextureInfo(idx++, t.formatName(), t.formatCode(), t.address(),
                        t.width(), t.height(), t.paletteAddress(), t.paletteFormat(),
                        t.lastFrame(), t.argbPreview()));
            }
            return out;
        }

        public synchronized List<DrawCallInfo> frameDrawCalls() {
            return !currentFrameDraws.isEmpty() ? List.copyOf(currentFrameDraws) : lastCompletedFrameDraws;
        }

        public synchronized void clear() {
            logCursor = 0;
            logCount = 0;
            unsupported.clear();
            servicesCalled.clear();
            textures.clear();
            textureHashes.clear();
            currentFrameDraws.clear();
            lastCompletedFrameDraws = List.of();
            frameDrawCounter = 0;
            frameTexCaptures = 0;
            devOverheadNanos = 0L;
            lastCall = "(nenhum)";
        }
    }

    /** Formats a complete, self-contained plain-text diagnostic report ready to paste back. */
    public static String formatCopyableReport(ReportSnapshot snap, String romName,
                                              String graphicsApi, String gpuDevice,
                                              String gpuDriverOrInfo, HostInputTrace hostInput) {
        return formatCopyableReport(snap, romName, graphicsApi, gpuDevice,
                gpuDriverOrInfo, hostInput, null);
    }

    public static String formatCopyableReport(ReportSnapshot snap, String romName,
                                              String graphicsApi, String gpuDevice,
                                              String gpuDriverOrInfo, HostInputTrace hostInput,
                                              RuntimeTelemetry.Snapshot telemetry) {
        return formatCopyableReport(snap, romName, graphicsApi, gpuDevice,
                gpuDriverOrInfo, hostInput, telemetry, null);
    }

    public static String formatCopyableReport(ReportSnapshot snap, String romName,
                                              String graphicsApi, String gpuDevice,
                                              String gpuDriverOrInfo, HostInputTrace hostInput,
                                              RuntimeTelemetry.Snapshot telemetry,
                                              ReportV2Extras v2) {
        StringBuilder sb = new StringBuilder(8192);
        BootStatus b = snap.bootStatus();
        HostInputTrace hi = hostInput != null ? hostInput : HostInputTrace.NONE;

        sb.append("========================================================================\n");
        sb.append("TouEmu — Relatório de Diagnóstico v2\n");
        sb.append("Gerado em: ").append(REPORT_TIMESTAMP.format(LocalDateTime.now())).append('\n');
        if (v2 != null && v2.devModeEnabled()) {
            sb.append("Modo Desenvolvedor: LIGADO (ATENÇÃO: para medir FPS e % reais sem sobrecarga, meça com o Modo Desenvolvedor DESLIGADO — o relatório automático de 60 s funciona mesmo desligado).\n");
        } else if (v2 != null) {
            sb.append("Modo Desenvolvedor: DESLIGADO (medição limpa de desempenho real).\n");
        }
        sb.append("========================================================================\n\n");

        sb.append("[1. AMBIENTE E EXECUÇÃO]\n");
        sb.append("Console: ").append(b.consoleName()).append('\n');
        sb.append("ROM: ").append(romName == null || romName.isBlank() ? "(nenhuma)" : romName).append('\n');
        sb.append("Backend gráfico: ").append(nonBlank(graphicsApi, "Software")).append('\n');
        sb.append("GPU: ").append(nonBlank(gpuDevice, "(desconhecida)")).append('\n');
        sb.append("Driver / Detalhes gráficos: ").append(nonBlank(gpuDriverOrInfo, "-")).append('\n');
        sb.append(String.format(Locale.ROOT, "Tempo de execução: %.2f s (%d quadros @ %.2f Hz alvo)%n",
                snap.uptimeMillis() / 1000.0, snap.frameCount(), snap.targetFps()));
        if (v2 != null) {
            int clk = ConsoleClock.clampClockPercent(v2.emulatedCpuClockPercent());
            double cpiVal = v2.configuredCpi() > 0.0 ? v2.configuredCpi() : ConsoleClock.DEFAULT_CPI;
            if (clk < ConsoleClock.DEFAULT_CLOCK_PERCENT) {
                sb.append(String.format(Locale.ROOT,
                        "Relógio da CPU emulada: %d%% (MODO DESEMPENHO OPCIONAL — altera o tempo interno do jogo) | CPI: %.2f%n",
                        clk, cpiVal));
            } else {
                sb.append(String.format(Locale.ROOT,
                        "Relógio da CPU emulada: 100%% (fiel ao hardware — padrão/desligado) | CPI: %.2f%n",
                        cpiVal));
            }
        }
        sb.append("Etapa do boot: ").append(b.bootStage()).append('\n');
        sb.append("Estado da CPU: ").append(b.cpuState())
                .append(" | PC=").append(b.pcHex())
                .append(" | LR=").append(b.lrHex())
                .append(" | Instr=").append(b.totalInstructions())
                .append(" | Threads=").append(b.activeThreads()).append('\n');
        sb.append("Último serviço/comando: ").append(b.lastCall()).append('\n');
        sb.append("Resumo: ").append(b.extraSummary()).append('\n');
        if (snap.hasTimeBase()) {
            sb.append(String.format(Locale.ROOT,
                    "Timebase (TB): 0x%016X (%d) | Decrementador (DEC): 0x%08X (%d)%n",
                    snap.timeBase(), snap.timeBase(), snap.decrementer(), snap.decrementer()));
        } else {
            sb.append(String.format(Locale.ROOT,
                    "SystemTick (3DS): 0x%016X (%d)%n", snap.systemTick(), snap.systemTick()));
        }
        sb.append('\n');

        sb.append("[2. DETECTOR DE TRAVAMENTO]\n");
        StallInfo st = snap.stallInfo() != null ? snap.stallInfo() : StallInfo.NONE;
        if (st.stalled()) {
            sb.append("STATUS: TRAVAMENTO DETECTADO!\n");
            sb.append(String.format(Locale.ROOT, "Faixa de PC: 0x%08X..0x%08X | Duração: %.2f s (%d quadros)%n",
                    st.loopStartPc(), st.loopEndPc(), st.stalledSeconds(), st.stalledFrames()));
            sb.append("Leituras do laço / espera: ").append(st.loopReadsSummary()).append('\n');
            sb.append("Detalhe: ").append(st.detail()).append('\n');
        } else {
            sb.append("STATUS: Nenhum travamento detectado.\n");
        }
        sb.append('\n');

        sb.append("[3. ÚLTIMOS 30 VALORES DE PC]\n");
        if (snap.pcHistories().isEmpty()) {
            sb.append("  (nenhum PC registrado — ative o Modo Desenvolvedor e rode alguns quadros)\n");
        } else {
            for (PcHistory ph : snap.pcHistories()) {
                sb.append(String.format(Locale.ROOT, "  %s (id=%d, estado=%s, PC atual=0x%08X):%n",
                        ph.threadLabel(), ph.threadId(), ph.state(), ph.currentPc()));
                int[] pcs = ph.lastPcs();
                if (pcs == null || pcs.length == 0) {
                    sb.append("    (sem amostras)\n");
                } else {
                    sb.append("    ");
                    for (int i = 0; i < pcs.length; i++) {
                        if (i > 0) sb.append(i % 6 == 0 ? "\n    " : " -> ");
                        sb.append(String.format(Locale.ROOT, "0x%08X", pcs[i]));
                    }
                    sb.append('\n');
                }
            }
        }
        sb.append('\n');

        sb.append("[4. HISTOGRAMA DAS INSTRUÇÕES MAIS EXECUTADAS]\n");
        if (snap.instructionHistogram().isEmpty()) {
            sb.append("  (sem amostras de instruções)\n");
        } else {
            long total = 0;
            for (InstructionFreq f : snap.instructionHistogram()) total += f.count();
            int limit = Math.min(20, snap.instructionHistogram().size());
            for (int i = 0; i < limit; i++) {
                InstructionFreq f = snap.instructionHistogram().get(i);
                double pct = total > 0 ? (100.0 * f.count() / total) : 0.0;
                sb.append(String.format(Locale.ROOT, "  %-22s %12d  (%5.1f%%)%n", f.mnemonic(), f.count(), pct));
            }
        }
        sb.append('\n');

        sb.append("[5. INTERRUPÇÕES (GERADAS vs. ATENDIDAS)]\n");
        if (snap.interruptCounters().isEmpty()) {
            sb.append("  (sem contadores de interrupção)\n");
        } else {
            sb.append(String.format(Locale.ROOT, "  %-14s %10s %10s  %-10s %-10s%n",
                    "Fonte", "Geradas", "Atendidas", "Pendente", "Habilitada"));
            for (InterruptCounter ic : snap.interruptCounters()) {
                sb.append(String.format(Locale.ROOT, "  %-14s %10d %10d  %-10s %-10s%n",
                        ic.source(), ic.generated(), ic.serviced(),
                        ic.pendingNow() ? "SIM" : "nao", ic.enabledNow() ? "SIM" : "nao"));
            }
        }
        GspQueueStatus gq = snap.gspQueueStatus();
        if (gq != null && gq.activeThreadId() >= 0) {
            sb.append("  Estado da fila GSP (3DS):\n");
            sb.append(String.format(Locale.ROOT,
                    "    Thread ativa=T%d | SharedMem=0x%08X | Threads registradas: %s%n",
                    gq.activeThreadId(), gq.sharedMemAddress(), nonBlank(gq.registeredThreadsSummary(), "-")));
            sb.append(String.format(Locale.ROOT,
                    "    Fila de IRQs (+0x%02X): índice=%d | total=%d/52 | err(perdidas)=%d | flags=0x%02X | perdidas(outros=%d, PDC0=%d, PDC1=%d)%n",
                    gq.activeThreadId() * 0x40, gq.irqQueueIndex(), gq.irqQueueCount(),
                    gq.irqErrorCode(), gq.irqFlags(), gq.missedOther(), gq.missedPdc0(), gq.missedPdc1()));
            long[] c = gq.consumedByIrq();
            if (c != null && c.length >= 7) {
                sb.append(String.format(Locale.ROOT,
                        "    Interrupções GSP lidas pelo jogo: %d (PSC0=%d, PSC1=%d, PDC0=%d, PDC1=%d, PPF=%d, P3D=%d, DMA=%d)%n",
                        gq.totalConsumedByGame(), c[0], c[1], c[2], c[3], c[4], c[5], c[6]));
            } else {
                sb.append(String.format(Locale.ROOT,
                        "    Interrupções GSP lidas pelo jogo: %d%n", gq.totalConsumedByGame()));
            }
            sb.append(String.format(Locale.ROOT,
                    "    Fila de comandos GX (+0x%03X): índice=%d | pendentes=%d/15 | status=0x%02X | flags=0x%02X%n",
                    0x800 + gq.activeThreadId() * 0x200, gq.cmdQueueIndex(), gq.cmdQueueCount(),
                    gq.cmdQueueStatus(), gq.cmdQueueFlags()));
        }
        sb.append('\n');

        sb.append("[6. RASTREADOR DE ENTRADA (HOST -> LÓGICO -> LIDO PELO JOGO)]\n");
        InputDeviceState ids = snap.inputDeviceState();
        sb.append("  1) Host (Teclado/Gamepad): ").append(hi.hostRawInput())
                .append(" | foco=").append(hi.windowFocused() ? "SIM" : "NAO")
                .append(" | menu=").append(hi.menuOpen() ? "ABERTO" : "fechado")
                .append(" | pausado=").append(hi.paused() ? "SIM" : "nao").append('\n');
        sb.append("  2) Controle lógico: ações=").append(hi.logicalActions())
                .append(" | botões=").append(ids != null ? ids.logicalButtons() : hi.logicalButtons())
                .append(" | analógicos=").append(ids != null ? ids.analogSummary() : "-").append('\n');
        if (ids != null) {
            sb.append(String.format(Locale.ROOT,
                    "  3) Dispositivo emulado (SI/HID): leituras pelo jogo=%d | polls do host=%d%n",
                    ids.gameReadCount(), ids.hostPollCount()));
            sb.append("     Estado visto pelo jogo: ").append(ids.gameSeenState()).append('\n');
            sb.append("     Registradores/detalhes: ").append(ids.extraDetail()).append('\n');
        }
        sb.append('\n');

        DvdStatus dvd = snap.dvdStatus();
        if (dvd != null && !"-".equals(dvd.discFormat())) {
            sb.append("[7. LEITURAS DE DVD (GAMECUBE)]\n");
            sb.append(String.format(Locale.ROOT,
                    "  Formato=%s | Leituras DMA=%d | Total lido=%d B | Último cmd=%s | Último off=0x%08X (%d B)%n",
                    dvd.discFormat(), dvd.dmaReadCount(), dvd.totalBytesRead(),
                    dvd.lastCommand(), dvd.lastOffset(), dvd.lastLength()));
            if (dvd.recentReads() != null && !dvd.recentReads().isEmpty()) {
                sb.append("  Últimas operações de DVD:\n");
                for (String r : dvd.recentReads()) {
                    sb.append("    ").append(r).append('\n');
                }
            }
            sb.append('\n');
        }

        if (!snap.threads().isEmpty()) {
            sb.append("[8. THREADS E OBJETOS DE ESPERA]\n");
            for (ThreadWaitInfo t : snap.threads()) {
                sb.append(String.format(Locale.ROOT,
                        "  [T%d] %-24s estado=%-12s PC=0x%08X LR=0x%08X instr=%-10d espera=%s%n",
                        t.threadId(), t.name(), t.state(), t.pc(), t.lr(), t.instructions(), t.waitObject()));
            }
            sb.append('\n');
        }

        if (!snap.servicesCalled().isEmpty()) {
            sb.append("[9. SERVIÇOS CHAMADOS]\n");
            for (ServiceCallStat sc : snap.servicesCalled()) {
                sb.append(String.format(Locale.ROOT, "  %-24s x%-8d último=%s%n",
                        sc.service(), sc.count(), sc.lastCommand()));
            }
            sb.append('\n');
        }

        sb.append("[10. CONTADORES DE 'NÃO SUPORTADO' (GX, CP, XF, BP, TEXTURAS, SVCs, IPCs)]\n");
        if (snap.unsupportedCounters().isEmpty()) {
            sb.append("  (nenhum registrado)\n");
        } else {
            for (UnsupportedStat u : snap.unsupportedCounters()) {
                sb.append(String.format(Locale.ROOT, "  %-34s x%-8d %s%n",
                        u.key(), u.count(), u.lastDetail()));
            }
        }
        sb.append('\n');

        sb.append("[11. LOG RECENTE (ÚLTIMAS 30 CHAMADAS)]\n");
        List<LogEntry> logs = snap.recentLogs();
        if (logs.isEmpty()) {
            sb.append("  (nenhuma chamada registrada)\n");
        } else {
            int start = Math.max(0, logs.size() - 30);
            for (int i = start; i < logs.size(); i++) {
                LogEntry e = logs.get(i);
                sb.append(String.format(Locale.ROOT, "  [Q%d] %-8s %-24s %s%s%n",
                        e.frame(), e.category(), e.name(), e.detail(),
                        e.unsupported() ? " [NAO SUPORTADO]" : ""));
            }
        }
        if (telemetry != null && telemetry.latest() != null) {
            sb.append('\n');
            sb.append(RuntimeTelemetry.formatTelemetrySection(telemetry));
        }
        if (v2 != null) {
            appendV2Sections(sb, v2);
        }
        return sb.toString();
    }

    private static void appendV2Sections(StringBuilder sb, ReportV2Extras v2) {
        FrameTimeBreakdown fb = v2.frameBreakdown();
        if (fb != null && fb.sampledFrames() > 0) {
            sb.append("\n[13. DIVISÃO DO TEMPO POR QUADRO (ms e % — média em ")
                    .append(fb.sampledFrames()).append(" quadros)]\n");
            double denom = Math.max(0.001, fb.totalFrameMs() > 0.0
                    ? fb.totalFrameMs()
                    : (fb.cpuJitMs() + fb.cpuInterpMs() + fb.gpuCmdMs() + fb.y2rMs()
                    + fb.displayTransferMs() + fb.presentMs() + fb.audioMs() + fb.devModeOverheadMs()));
            appendTimingLine(sb, "CPU em JIT (Tier 2)", fb.cpuJitMs(), denom);
            appendTimingLine(sb, "CPU em interpretador", fb.cpuInterpMs(), denom);
            appendTimingLine(sb, "Comandos da GPU (CPU)", fb.gpuCmdMs(), denom);
            appendTimingLine(sb, "GPU (tempo real HW)", fb.gpuRealMs(), denom);
            appendTimingLine(sb, "Y2R (YUV->RGB 3DS)", fb.y2rMs(), denom);
            appendTimingLine(sb, "DisplayTransfer / EFB", fb.displayTransferMs(), denom);
            appendTimingLine(sb, "Apresentação", fb.presentMs(), denom);
            appendTimingLine(sb, "Áudio (DSP/AI/saída)", fb.audioMs(), denom);
            appendTimingLine(sb, "Custo Modo Desenvolvedor", fb.devModeOverheadMs(), denom);
            sb.append(String.format(Locale.ROOT, "  %-26s %8.3f ms  (100.0%%)%n", "Total por quadro", denom));
        }

        JitReportMetrics jm = v2.jitMetrics();
        if (jm != null && (jm.cacheTotal() > 0 || jm.compiledBlocks() > 0 || jm.totalCompiled() > 0)) {
            sb.append("\n[14. ESTATÍSTICAS DO JIT & HLE]\n");
            sb.append(String.format(Locale.ROOT,
                    "  Acertos cache:    %.1f%% (%d / %d) | Colisões: %d%n",
                    jm.hitRatePercent(), jm.cacheHits(), jm.cacheTotal(), jm.cacheCollisions()));
            sb.append(String.format(Locale.ROOT,
                    "  Blocos JIT:       ativos=%d | compilados=%d | descartados(LRU)=%d | em fila=%d (enfileirados=%d, perdidos=%d)%n",
                    jm.compiledBlocks(), jm.totalCompiled(), jm.evictedBlocks(),
                    jm.pendingCompiles(), jm.queuedTotal(), jm.droppedCompiles()));
            sb.append(String.format(Locale.ROOT,
                    "  Execução em JIT:  %.1f%% (jitExec=%d, interpExec=%d) | Superblocos=%d%n",
                    jm.jitSharePercent(), jm.jitExecutions(), jm.interpExecutions(), jm.superblocksCompiled()));
            double avgCompileUs = jm.totalCompiled() > 0 ? (jm.totalCompileMs() * 1000.0 / jm.totalCompiled()) : 0.0;
            sb.append(String.format(Locale.ROOT,
                    "  Geração classes:  %.2f ms total (%.1f µs/classe) | Orçamento código: %.2f / %.0f MiB%n",
                    jm.totalCompileMs(), avgCompileUs, jm.budgetUsedMiB(), jm.budgetMaxMiB()));
            sb.append(String.format(Locale.ROOT,
                    "  Idle skip / HLE:  idleSkips=%d (%d ciclos) | HLE mem=%s (%d ops, %.2f MiB; cache=%d ops)%n",
                    jm.idleSkips(), jm.idleCyclesSaved(),
                    HleMemOpsConfig.isEnabled() ? "LIGADO" : "DESLIGADO",
                    jm.hleMemOps(), jm.hleMemBytes() / (1024.0 * 1024.0), jm.hleCacheOps()));
        }

        List<ThreadPerfProfile> tps = v2.threadProfiles();
        if (tps != null && !tps.isEmpty()) {
            sb.append("\n[15. PERFIL POR THREAD (INSTR/QUADRO, BLOQUEIO E TOP 20 REGIÕES DE PC)]\n");
            for (ThreadPerfProfile tp : tps) {
                sb.append(String.format(Locale.ROOT,
                        "  [T%d] %-24s estado=%-11s instr/q=%10.1f | total=%d | bloqueada=%5.1f%% (%.1f ms) | motivo=%s%n",
                        tp.threadId(), tp.name(), tp.state(), tp.instructionsPerFrame(),
                        tp.totalInstructions(), tp.blockedPercent(), tp.blockedMsTotal(),
                        nonBlank(tp.blockedReason(), "-")));
                List<PcRegionStat> regs = tp.topPcRegions();
                if (regs != null && !regs.isEmpty()) {
                    long sumSamples = 0L;
                    for (PcRegionStat r : regs) sumSamples += r.samples();
                    int limit = Math.min(20, regs.size());
                    sb.append("    Top ").append(limit).append(" regiões de PC (blocos de 256 B):\n");
                    for (int i = 0; i < limit; i++) {
                        PcRegionStat r = regs.get(i);
                        double pct = sumSamples > 0 ? (100.0 * r.samples() / sumSamples) : 0.0;
                        sb.append(String.format(Locale.ROOT,
                                "      #%02d 0x%08X..0x%08X  %10d amostras (%5.1f%%)%n",
                                i + 1, r.regionStartPc(), r.regionEndPc(), r.samples(), pct));
                    }
                }
            }
        }

        VideoCounters vc = v2.videoCounters();
        List<FramebufferSnapshot> fbs = v2.framebuffers();
        List<String> pngs = v2.savedPngPaths();
        if ((vc != null && (vc.framesPresented() > 0 || vc.framesConverted() > 0 || vc.framesUploaded() > 0 || vc.effectiveMips() > 0))
                || (fbs != null && !fbs.isEmpty())) {
            sb.append("\n[16. CONTADORES DE VÍDEO & LUMINÂNCIA DOS FRAMEBUFFERS]\n");
            if (vc != null) {
                sb.append(String.format(Locale.ROOT,
                        "  Desempenho: FPS apresentação=%.1f | Velocidade emulação=%.1f%% | MIPS efetivos=%.2f%n",
                        vc.presentationFps(), vc.emulationSpeedPercent(), vc.effectiveMips()));
                sb.append(String.format(Locale.ROOT,
                        "  Vídeo:      quadros convertidos=%d | quadros enviados=%d | quadros apresentados=%d%n",
                        vc.framesConverted(), vc.framesUploaded(), vc.framesPresented()));
            }
            if (fbs != null && !fbs.isEmpty()) {
                for (FramebufferSnapshot fbSnap : fbs) {
                    double pctWhite = (fbSnap.meanLuminance() * 100.0) / 255.0;
                    sb.append(String.format(Locale.ROOT,
                            "  Framebuffer %-28s %dx%d | luminância média=%.2f / 255 (%.1f%%) | arquivo=%s%n",
                            fbSnap.label(), fbSnap.width(), fbSnap.height(),
                            fbSnap.meanLuminance(), pctWhite, fbSnap.fileName()));
                }
            }
            if (pngs != null && !pngs.isEmpty()) {
                sb.append("  PNGs salvos:\n");
                for (String p : pngs) {
                    sb.append("    ").append(p).append('\n');
                }
            }
        }
    }

    private static void appendTimingLine(StringBuilder sb, String label, double ms, double denomMs) {
        double pct = denomMs > 0.0 ? (ms * 100.0 / denomMs) : 0.0;
        sb.append(String.format(Locale.ROOT, "  %-26s %8.3f ms  (%5.1f%%)%n", label, ms, pct));
    }

    /** Copies an int ring buffer (ordered oldest to newest) into an exact-sized array. */
    public static int[] snapshotRingBuffer(int[] ring, int cursor, int count) {
        int n = Math.min(count, ring.length);
        int[] out = new int[n];
        int start = (cursor - n + ring.length) % ring.length;
        for (int i = 0; i < n; i++) {
            out[i] = ring[(start + i) % ring.length];
        }
        return out;
    }

    private static String nonBlank(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s;
    }

    private DeveloperDiagnostics() {}
}
