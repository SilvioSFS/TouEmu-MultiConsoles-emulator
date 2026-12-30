// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.Console;
import org.emu.core.ExperimentalConsole;
import org.emu.core.GraphicsBackend;
import org.emu.core.JitStats;
import org.emu.core.JvmBytecodeEmitter;
import org.emu.core.RuntimeTelemetry;
import org.emu.ui.gl.OpenGlBackendFactory;
import org.emu.ui.vulkan.VkContext;

import javax.swing.SwingUtilities;
import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.management.ClassLoadingMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.MonitorInfo;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Marco A1 Watchdog & Periodic Telemetry Engine (4-core friendly low-priority daemon):
 * <ul>
 *   <li>Samples JVM memory (heap, metaspace, JVM code cache), GC count/pauses, allocation rate
 *       (MiB/s), JIT hidden classes, VMA memory stats, GPU texture/shader/pipeline cache sizes,
 *       and last Vulkan error every 5 seconds into a rolling 60-second history included in
 *       diagnostic reports;</li>
 *   <li>Monitors frame-counter progress; if frames stop advancing for {@code >= 5 s} while a
 *       session is running, writes a complete freeze dump (full thread dump with monitors/locks
 *       and deadlocks, emulation/GPU/audio/UI queue &amp; lock states, memory/JIT/VMA/caches,
 *       last Vulkan error, and 5-second history) to the user data directory (outside repo) and
 *       notifies the UI without ever freezing it;</li>
 *   <li>Captures and writes crash/exception dumps on unexpected emulation/GPU/audio failures;</li>
 *   <li>Optionally manages an in-process continuous JFR ring recording ({@code --diag-jfr} or
 *       Preferences toggle) that auto-dumps to disk on freeze, error, or close.</li>
 * </ul>
 */
public final class FreezeWatchdog implements AutoCloseable {
    public static final long DEFAULT_FREEZE_THRESHOLD_MS = 5_000L;
    public static final long DEFAULT_TELEMETRY_INTERVAL_MS = 5_000L;

    private static final DateTimeFormatter FILE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT);
    private static final DateTimeFormatter CLOCK_FMT = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT);
    private static final DateTimeFormatter FULL_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);

    public record FreezeEvent(
            Path dumpFile,
            String reportText,
            double frozenSeconds,
            String consoleName,
            String phase,
            String summary) {}

    public interface Source {
        boolean isRunning();
        long completedFrameCount();
        long lastFrameProgressNanos();
        Console activeConsole();
        String emulationStateSummary();
        String audioStateSummary();
        int gpuRecoveryCount();
        String lastExceptionSummary();
    }

    private final Source source;
    private final Path outputDir;
    private final long freezeThresholdMs;
    private final long telemetryIntervalMs;
    private final Consumer<FreezeEvent> onFreeze;
    private final Thread thread;
    private final long startNanos = System.nanoTime();

    private final MemoryMXBean memoryBean = ManagementFactory.getMemoryMXBean();
    private final ClassLoadingMXBean classBean = ManagementFactory.getClassLoadingMXBean();
    private final ThreadMXBean threadBean = ManagementFactory.getThreadMXBean();
    private final Method threadAllocatedBytesMethod = resolveThreadAllocatedBytesMethod(threadBean);

    private final Deque<RuntimeTelemetry.Sample> history = new ArrayDeque<>(RuntimeTelemetry.HISTORY_CAPACITY + 1);
    private final Map<Long, Long> prevThreadAllocBytes = new HashMap<>();
    private long prevSampleNanos;
    private long prevGcCount;
    private long prevGcTimeMs;
    private long maxDeltaGcPauseMs;

    private volatile RuntimeTelemetry.Sample latestSample;
    private volatile boolean running = true;
    private volatile boolean freezeReportedForCurrentStall;
    private volatile long lastObservedFrameCount = -1L;
    private volatile long lastProgressWallNanos = System.nanoTime();
    private final AtomicInteger freezeTriggerCount = new AtomicInteger();
    private volatile String lastFreezeDumpPath = "";
    private volatile String lastCapturedException = "";
    private volatile FreezeEvent latestFreezeEvent;

    // Non-blocking Swing EDT responsiveness heartbeat
    private volatile long edtProbeSentNanos;
    private volatile long edtLastReplyNanos = System.nanoTime();
    private volatile long edtLastLagMs;
    private volatile boolean edtProbePending;

    // Optional continuous in-process JFR recording (off by default)
    private volatile Object activeJfrRecording;
    private volatile boolean jfrEnabled;

    public FreezeWatchdog(Source source, Path outputDir, Consumer<FreezeEvent> onFreeze) {
        this(source, outputDir, DEFAULT_FREEZE_THRESHOLD_MS, DEFAULT_TELEMETRY_INTERVAL_MS, onFreeze);
    }

    public FreezeWatchdog(Source source, Path outputDir, long freezeThresholdMs,
                          long telemetryIntervalMs, Consumer<FreezeEvent> onFreeze) {
        this.source = source;
        this.outputDir = outputDir != null ? outputDir : FrameDumpExporter.defaultRootDirectory();
        this.freezeThresholdMs = Math.max(250L, freezeThresholdMs);
        this.telemetryIntervalMs = Math.max(200L, telemetryIntervalMs);
        this.onFreeze = onFreeze;
        this.prevSampleNanos = System.nanoTime();
        // Capture initial baseline GC & thread allocations
        long[] gc = readGcTotals();
        this.prevGcCount = gc[0];
        this.prevGcTimeMs = gc[1];
        sampleAllocationDeltaBytes();
        sampleNow();

        this.thread = new Thread(this::watchdogLoop, "TouEmu-Vigia");
        this.thread.setDaemon(true);
        this.thread.setPriority(Thread.MIN_PRIORITY);
        this.thread.start();
    }

    public static Source forLoop(EmulationLoop loop, AudioOutput audio) {
        return new Source() {
            @Override public boolean isRunning() { return loop.isSessionRunning(); }
            @Override public long completedFrameCount() { return loop.completedFrameCount(); }
            @Override public long lastFrameProgressNanos() { return loop.lastFrameProgressNanos(); }
            @Override public Console activeConsole() { return loop.activeConsole(); }
            @Override public String emulationStateSummary() { return loop.queueLockStateSummary(); }
            @Override public String audioStateSummary() { return audio != null ? audio.stateSummary() : "indisponível"; }
            @Override public int gpuRecoveryCount() { return loop.gpuRecoveryCount(); }
            @Override public String lastExceptionSummary() { return loop.lastErrorSummary(); }
        };
    }

    /** Captures a fresh telemetry sample immediately and appends it to the 5-second rolling history. */
    public synchronized RuntimeTelemetry.Sample sampleNow() {
        long now = System.nanoTime();
        double dtSec = Math.max(0.001, (now - prevSampleNanos) / 1_000_000_000.0);
        prevSampleNanos = now;

        MemoryUsage heap = memoryBean.getHeapMemoryUsage();
        long metaUsed = 0L;
        long metaCommitted = 0L;
        long codeUsed = 0L;
        long codeCommitted = 0L;
        long codeMax = 0L;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            String name = pool.getName();
            MemoryUsage u = pool.getUsage();
            if (u == null || name == null) continue;
            if ("Metaspace".equalsIgnoreCase(name)) {
                metaUsed += Math.max(0L, u.getUsed());
                metaCommitted += Math.max(0L, u.getCommitted());
            } else if (name.contains("CodeHeap") || name.contains("Code Cache")) {
                codeUsed += Math.max(0L, u.getUsed());
                codeCommitted += Math.max(0L, u.getCommitted());
                if (u.getMax() > 0L) codeMax += u.getMax();
            }
        }

        long[] gc = readGcTotals();
        long dGcCount = Math.max(0L, gc[0] - prevGcCount);
        long dGcTimeMs = Math.max(0L, gc[1] - prevGcTimeMs);
        prevGcCount = gc[0];
        prevGcTimeMs = gc[1];
        if (dGcTimeMs > maxDeltaGcPauseMs) {
            maxDeltaGcPauseMs = dGcTimeMs;
        }

        long allocDeltaBytes = sampleAllocationDeltaBytes();
        double allocMiBPerSec = (allocDeltaBytes / (1024.0 * 1024.0)) / dtSec;

        Console active = source.activeConsole();
        int consoleCompiled = 0;
        if (active instanceof ExperimentalConsole exp) {
            JitStats.Snapshot js = exp.jitStats();
            if (js != null) {
                consoleCompiled = js.compiledBlocks();
            }
        }
        GraphicsBackend gb = active != null ? OpenGlBackendFactory.activeBackend(active) : null;
        GraphicsBackend.VmaMemoryStats vma = gb != null ? gb.vmaMemoryStats() : GraphicsBackend.VmaMemoryStats.UNAVAILABLE;
        GraphicsBackend.CacheStats caches = gb != null ? gb.cacheStats() : GraphicsBackend.CacheStats.EMPTY;
        GraphicsBackend.GpuError vkErr = gb != null ? gb.lastGpuError() : null;
        if (vkErr == null) {
            vkErr = VkContext.globalLastVulkanError();
        }

        RuntimeTelemetry.Sample sample = new RuntimeTelemetry.Sample(
                CLOCK_FMT.format(LocalTime.now()),
                (now - startNanos) / 1_000_000_000.0,
                Math.max(0L, heap.getUsed()),
                Math.max(0L, heap.getCommitted()),
                Math.max(0L, heap.getMax()),
                metaUsed,
                metaCommitted,
                codeUsed,
                codeCommitted,
                codeMax,
                gc[0],
                gc[1],
                dGcCount,
                dGcTimeMs,
                maxDeltaGcPauseMs,
                allocMiBPerSec,
                classBean.getLoadedClassCount(),
                classBean.getUnloadedClassCount(),
                JvmBytecodeEmitter.hiddenClassesLiveCount(),
                JvmBytecodeEmitter.hiddenClassesDefinedTotal(),
                JvmBytecodeEmitter.hiddenClassesUnloadedTotal(),
                JvmBytecodeEmitter.hiddenClassBytesTotal(),
                consoleCompiled,
                vma,
                caches,
                vkErr
        );
        latestSample = sample;
        if (history.size() >= RuntimeTelemetry.HISTORY_CAPACITY) {
            history.removeFirst();
        }
        history.addLast(sample);
        return sample;
    }

    /** Returns an immutable snapshot of the 5-second periodic telemetry and subsystem states. */
    public synchronized RuntimeTelemetry.Snapshot telemetrySnapshot() {
        RuntimeTelemetry.Sample latest = latestSample != null ? latestSample : sampleNow();
        return new RuntimeTelemetry.Snapshot(
                latest,
                List.copyOf(history),
                captureSubsystemStates(),
                freezeTriggerCount.get(),
                source.gpuRecoveryCount(),
                lastFreezeDumpPath
        );
    }

    public FreezeEvent latestFreezeEvent() {
        return latestFreezeEvent;
    }

    public int freezeTriggerCount() {
        return freezeTriggerCount.get();
    }

    /** Records an exception from emulation/GPU/audio threads and writes a full dump file to disk. */
    public Path recordAndDumpException(String sourceThread, Throwable error) {
        String summary = (sourceThread != null ? sourceThread : "?") + " -> "
                + (error != null ? (error.getClass().getSimpleName() + ": " + error.getMessage()) : "erro desconhecido");
        lastCapturedException = summary;
        RuntimeTelemetry.Snapshot snap = telemetrySnapshot();
        String report = buildDumpReport("EXCEÇÃO FATAL NA THREAD DE EMULAÇÃO / GPU", 0.0, snap, sourceThread, error);
        Path saved = writeDumpFile("erro", source.activeConsole(), report);
        dumpContinuousJfrIfActive("erro");
        return saved;
    }

    /** Enables or disables optional continuous in-process JFR recording (5 min / 64 MiB ring). */
    public synchronized boolean setContinuousJfrEnabled(boolean enable) {
        if (enable == jfrEnabled) return jfrEnabled;
        if (enable) {
            try {
                Class<?> cfgClass = Class.forName("jdk.jfr.Configuration");
                Class<?> recClass = Class.forName("jdk.jfr.Recording");
                Object cfg = cfgClass.getMethod("getConfiguration", String.class).invoke(null, "default");
                Object rec = recClass.getConstructor(cfgClass).newInstance(cfg);
                recClass.getMethod("setName", String.class).invoke(rec, "TouEmu-Continuo");
                recClass.getMethod("setToDisk", boolean.class).invoke(rec, true);
                recClass.getMethod("setMaxAge", Duration.class).invoke(rec, Duration.ofMinutes(5));
                recClass.getMethod("setMaxSize", long.class).invoke(rec, 64L * 1024L * 1024L);
                recClass.getMethod("start").invoke(rec);
                activeJfrRecording = rec;
                jfrEnabled = true;
            } catch (Throwable t) {
                activeJfrRecording = null;
                jfrEnabled = false;
            }
        } else {
            stopContinuousJfr(true);
        }
        return jfrEnabled;
    }

    public boolean isContinuousJfrEnabled() {
        return jfrEnabled;
    }

    /** Dumps the active continuous JFR ring buffer (if enabled) into the diagnostics directory. */
    public synchronized Path dumpContinuousJfrIfActive(String tag) {
        Object rec = activeJfrRecording;
        if (rec == null || !jfrEnabled) return null;
        try {
            Files.createDirectories(outputDir);
            Path out = outputDir.resolve("jfr_" + tag + "_" + FILE_STAMP.format(LocalDateTime.now()) + ".jfr");
            rec.getClass().getMethod("dump", Path.class).invoke(rec, out);
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private synchronized void stopContinuousJfr(boolean dumpBeforeClose) {
        Object rec = activeJfrRecording;
        activeJfrRecording = null;
        jfrEnabled = false;
        if (rec == null) return;
        try {
            if (dumpBeforeClose) {
                Files.createDirectories(outputDir);
                Path out = outputDir.resolve("jfr_sessao_" + FILE_STAMP.format(LocalDateTime.now()) + ".jfr");
                rec.getClass().getMethod("dump", Path.class).invoke(rec, out);
            }
        } catch (Throwable ignored) { }
        try {
            rec.getClass().getMethod("stop").invoke(rec);
        } catch (Throwable ignored) { }
        try {
            rec.getClass().getMethod("close").invoke(rec);
        } catch (Throwable ignored) { }
    }

    private void watchdogLoop() {
        long nextTelemetryNs = System.nanoTime() + telemetryIntervalMs * 1_000_000L;
        long pollSleepMs = Math.min(250L, Math.max(50L, freezeThresholdMs / 8L));
        while (running) {
            try {
                Thread.sleep(pollSleepMs);
            } catch (InterruptedException e) {
                if (!running) break;
            }
            if (!running) break;

            long now = System.nanoTime();
            probeEdtResponsiveness(now);

            // 1. Periodic 5-second telemetry sampling
            if (now >= nextTelemetryNs) {
                try {
                    sampleNow();
                } catch (Throwable ignored) { }
                nextTelemetryNs = now + telemetryIntervalMs * 1_000_000L;
            }

            // 2. Frame-progress freeze check (>= 5 s without advancing frames while running)
            if (!source.isRunning()) {
                freezeReportedForCurrentStall = false;
                lastObservedFrameCount = source.completedFrameCount();
                lastProgressWallNanos = now;
                continue;
            }
            long currentFrames = source.completedFrameCount();
            long sourceProgress = source.lastFrameProgressNanos();
            if (currentFrames != lastObservedFrameCount) {
                lastObservedFrameCount = currentFrames;
                lastProgressWallNanos = Math.max(sourceProgress, now);
                freezeReportedForCurrentStall = false;
                continue;
            }
            long effectiveLastProgress = Math.max(lastProgressWallNanos, sourceProgress);
            long frozenMs = (now - effectiveLastProgress) / 1_000_000L;
            if (frozenMs >= freezeThresholdMs && !freezeReportedForCurrentStall) {
                freezeReportedForCurrentStall = true;
                triggerFreezeDump(frozenMs / 1000.0);
            }
        }
    }

    private void probeEdtResponsiveness(long now) {
        if (GraphicsEnvironment.isHeadless()) return;
        if (edtProbePending) {
            long lagMs = (now - edtProbeSentNanos) / 1_000_000L;
            if (lagMs > edtLastLagMs) {
                edtLastLagMs = lagMs;
            }
            return;
        }
        if (now - edtLastReplyNanos < 1_000_000_000L) return;
        edtProbePending = true;
        edtProbeSentNanos = now;
        SwingUtilities.invokeLater(() -> {
            long reply = System.nanoTime();
            edtLastLagMs = Math.max(0L, (reply - edtProbeSentNanos) / 1_000_000L);
            edtLastReplyNanos = reply;
            edtProbePending = false;
        });
    }

    private void triggerFreezeDump(double frozenSeconds) {
        freezeTriggerCount.incrementAndGet();
        sampleNow();
        RuntimeTelemetry.Snapshot snap = telemetrySnapshot();
        Console console = source.activeConsole();
        String report = buildDumpReport(
                String.format(Locale.ROOT, "TRAVAMENTO DETECTADO (sem avanço de quadros há %.2f s)", frozenSeconds),
                frozenSeconds, snap, null, null);
        Path saved = writeDumpFile("travamento", console, report);
        if (saved != null) {
            lastFreezeDumpPath = saved.toAbsolutePath().toString();
        }
        dumpContinuousJfrIfActive("travamento");
        String consoleName = console != null ? console.type().name() : "DESCONHECIDO";
        String summary = String.format(Locale.ROOT,
                "Sem avanço de quadros há %.1f s (%s) — despejo salvo em %s",
                frozenSeconds, consoleName, saved != null ? saved.getFileName() : "(falha ao gravar)");
        FreezeEvent event = new FreezeEvent(saved, report, frozenSeconds, consoleName,
                snap.subsystems().emulationState(), summary);
        latestFreezeEvent = event;
        if (onFreeze != null) {
            try {
                onFreeze.accept(event);
            } catch (Throwable ignored) { }
        }
    }

    private RuntimeTelemetry.SubsystemStates captureSubsystemStates() {
        Console active = source.activeConsole();
        GraphicsBackend gb = active != null ? OpenGlBackendFactory.activeBackend(active) : null;
        String gpuState = gb != null ? gb.queueLockStateSummary() : "Software (CPU) / sem contexto GPU ativo";
        String uiState;
        if (GraphicsEnvironment.isHeadless()) {
            uiState = "headless (sem EDT Swing)";
        } else {
            long sinceReplyMs = Math.max(0L, (System.nanoTime() - edtLastReplyNanos) / 1_000_000L);
            boolean responsive = !edtProbePending || (System.nanoTime() - edtProbeSentNanos) < 2_000_000_000L;
            uiState = String.format(Locale.ROOT, "EDT responsiva=%s, latencia=%dms, ultimoHeartbeat=%dms atrás",
                    responsive ? "SIM" : "LENTA/TRAVADA", edtLastLagMs, sinceReplyMs);
        }
        String exc = !lastCapturedException.isBlank() ? lastCapturedException : source.lastExceptionSummary();
        return new RuntimeTelemetry.SubsystemStates(
                source.emulationStateSummary(),
                gpuState,
                source.audioStateSummary(),
                uiState,
                exc == null ? "" : exc
        );
    }

    private String buildDumpReport(String reason, double frozenSeconds, RuntimeTelemetry.Snapshot snap,
                                   String excThread, Throwable error) {
        StringBuilder sb = new StringBuilder(16384);
        Console active = source.activeConsole();
        sb.append("========================================================================\n");
        sb.append("TouEmu — Despejo do Vigia de Travamento e Telemetria (Marco A1)\n");
        sb.append("Gerado em: ").append(FULL_FMT.format(LocalDateTime.now())).append('\n');
        sb.append("Motivo: ").append(reason).append('\n');
        sb.append("Console: ").append(active != null ? active.type().name() : "(nenhum)")
                .append(" | ROM: ").append(active != null && active.rom() != null ? active.rom().fileName() : "(nenhuma)")
                .append(" | Quadros concluídos: ").append(source.completedFrameCount()).append('\n');
        sb.append("========================================================================\n\n");

        if (error != null) {
            sb.append("[EXCEÇÃO CAPTURADA]\n");
            sb.append("  Thread: ").append(excThread).append('\n');
            StringWriter sw = new StringWriter();
            error.printStackTrace(new PrintWriter(sw));
            sb.append(sw).append('\n');
        }

        sb.append(RuntimeTelemetry.formatTelemetrySection(snap)).append('\n');

        sb.append("[DETECÇÃO DE DEADLOCK JVM]\n");
        try {
            long[] dead = threadBean.findDeadlockedThreads();
            if (dead == null || dead.length == 0) {
                dead = threadBean.findMonitorDeadlockedThreads();
            }
            if (dead == null || dead.length == 0) {
                sb.append("  Nenhum deadlock de monitor/ownable-synchronizer detectado.\n\n");
            } else {
                sb.append("  DEADLOCK DETECTADO em ").append(dead.length).append(" thread(s)!\n");
                ThreadInfo[] infos = threadBean.getThreadInfo(dead, true, true);
                for (ThreadInfo ti : infos) {
                    if (ti != null) appendThreadInfo(sb, ti);
                }
                sb.append('\n');
            }
        } catch (Throwable t) {
            sb.append("  Falha ao checar deadlocks: ").append(t).append("\n\n");
        }

        sb.append("[DESPEJO COMPLETO DE TODAS AS THREADS DA JVM]\n");
        try {
            ThreadInfo[] all = threadBean.dumpAllThreads(true, true);
            for (ThreadInfo ti : all) {
                appendThreadInfo(sb, ti);
            }
        } catch (Throwable t) {
            sb.append("  Falha ao gerar dump de threads: ").append(t).append('\n');
        }
        return sb.toString();
    }

    private static void appendThreadInfo(StringBuilder sb, ThreadInfo ti) {
        sb.append(String.format(Locale.ROOT, "\"%s\" #%d prio=%d state=%s",
                ti.getThreadName(), ti.getThreadId(), ti.getPriority(), ti.getThreadState()));
        if (ti.getLockName() != null) {
            sb.append(" waitingOn=").append(ti.getLockName());
        }
        if (ti.getLockOwnerName() != null) {
            sb.append(" ownedBy=\"").append(ti.getLockOwnerName()).append("\"(#").append(ti.getLockOwnerId()).append(')');
        }
        sb.append('\n');
        MonitorInfo[] lockedMonitors = ti.getLockedMonitors();
        LockInfo[] lockedSyncs = ti.getLockedSynchronizers();
        StackTraceElement[] st = ti.getStackTrace();
        for (int i = 0; i < st.length; i++) {
            sb.append("    at ").append(st[i]).append('\n');
            for (MonitorInfo mi : lockedMonitors) {
                if (mi.getLockedStackDepth() == i) {
                    sb.append("      - locked ").append(mi).append('\n');
                }
            }
        }
        if (lockedSyncs != null && lockedSyncs.length > 0) {
            sb.append("    Locked ownable synchronizers:\n");
            for (LockInfo li : lockedSyncs) {
                sb.append("      - ").append(li).append('\n');
            }
        }
        sb.append('\n');
    }

    private Path writeDumpFile(String prefix, Console console, String content) {
        try {
            Files.createDirectories(outputDir);
            String tag = console != null ? console.type().name().toLowerCase(Locale.ROOT) : "sessao";
            String base = prefix + "_" + tag + "_" + FILE_STAMP.format(LocalDateTime.now());
            Path out = outputDir.resolve(base + ".txt");
            int suffix = 1;
            while (Files.exists(out)) {
                out = outputDir.resolve(base + "_" + (suffix++) + ".txt");
            }
            Files.writeString(out, content, StandardCharsets.UTF_8);
            return out;
        } catch (IOException e) {
            System.err.println("[TouEmu-Vigia] Falha ao salvar despejo em " + outputDir + ": " + e.getMessage());
            return null;
        }
    }

    private long[] readGcTotals() {
        long count = 0L;
        long timeMs = 0L;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = gc.getCollectionCount();
            long t = gc.getCollectionTime();
            if (c > 0L) count += c;
            if (t > 0L) timeMs += t;
        }
        return new long[]{count, timeMs};
    }

    private long sampleAllocationDeltaBytes() {
        if (threadAllocatedBytesMethod == null) return 0L;
        try {
            long[] ids = threadBean.getAllThreadIds();
            if (ids == null || ids.length == 0) return 0L;
            long[] bytes = (long[]) threadAllocatedBytesMethod.invoke(threadBean, (Object) ids);
            if (bytes == null) return 0L;
            long delta = 0L;
            Map<Long, Long> next = new HashMap<>(ids.length * 2);
            for (int i = 0; i < ids.length; i++) {
                long cur = bytes[i];
                if (cur < 0L) continue;
                next.put(ids[i], cur);
                Long prev = prevThreadAllocBytes.get(ids[i]);
                if (prev != null) {
                    if (cur > prev) delta += (cur - prev);
                } else {
                    delta += cur;
                }
            }
            prevThreadAllocBytes.clear();
            prevThreadAllocBytes.putAll(next);
            return delta;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static Method resolveThreadAllocatedBytesMethod(ThreadMXBean bean) {
        try {
            Class<?> sunBean = Class.forName("com.sun.management.ThreadMXBean");
            if (sunBean.isInstance(bean)) {
                return sunBean.getMethod("getThreadAllocatedBytes", long[].class);
            }
        } catch (Throwable ignored) { }
        return null;
    }

    @Override
    public void close() {
        running = false;
        stopContinuousJfr(true);
        thread.interrupt();
        try {
            thread.join(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
