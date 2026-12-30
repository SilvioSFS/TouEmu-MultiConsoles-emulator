// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.Audio;
import org.emu.core.Console;
import org.emu.core.ConsoleType;
import org.emu.core.CoreThreadPolicy;
import org.emu.core.ExperimentalConsole;
import org.emu.core.FrameStageMetrics;
import org.emu.core.FrameTripleBuffer;
import org.emu.core.GraphicsBackend;
import org.emu.nds.LinkedNdsConsole;
import org.emu.nds.NdsConsole;
import org.emu.ui.gl.OpenGlBackendFactory;
import org.emu.ui.vulkan.VkContext;

import javax.swing.SwingUtilities;
import java.awt.Toolkit;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Dedicated emulation thread with lock-free triple buffering ({@link FrameTripleBuffer}),
 * high-resolution hybrid frame pacing ({@code LockSupport.parkNanos} + micro-spin),
 * audio-driven clock synchronization, optional VSync and adaptive frame-skip.
 */
final class EmulationLoop implements AutoCloseable {
    record FrameStats(int fps, int emulationPercent, double effectiveMips, double frameTimeMs) {
        FrameStats(int fps, int emulationPercent, double frameTimeMs) {
            this(fps, emulationPercent, 0.0, frameTimeMs);
        }
    }
    record FrameSnapshot(ConsoleType type, int width, int height, int[] pixels, int fps, int speedPercent,
                         double effectiveMips, boolean rumbleActive) {
        FrameSnapshot(ConsoleType type, int width, int height, int[] pixels, int fps, int speedPercent,
                      boolean rumbleActive) {
            this(type, width, height, pixels, fps, speedPercent, 0.0, rumbleActive);
        }
    }

    private static final long NANOS_PER_SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final long SPIN_THRESHOLD_NANOS = 1_500_000L; // 1.5 ms hybrid spin threshold
    private static final long STOP_WAIT_TIMEOUT_MS = 350L; // Never freeze Swing EDT if emulation/GPU is hung

    private final AudioOutput output;
    private final Consumer<FrameSnapshot> presentFrame;
    private final Consumer<RuntimeException> onError;
    private volatile Consumer<String> onWarning;
    private volatile BiConsumer<String, Throwable> onFatalException;
    private final RewindHistory history = new RewindHistory(RewindHistory.DEFAULT_MIB);
    private final FrameStageMetrics stageMetrics = new FrameStageMetrics(FrameStageMetrics.DEFAULT_CAPACITY);
    private final FrameStageCollector stageCollector = new FrameStageCollector();
    private final Object configLock = new Object();
    private final ReentrantLock frameLock = new ReentrantLock();
    private final Thread worker;
    private volatile boolean closed;
    private volatile Session current;
    private volatile EmulationSpeed speed = EmulationSpeed.NORMAL;
    private volatile boolean fastAudio = true;
    private volatile int frameSkip;
    private volatile boolean adaptiveFrameSkip;
    private volatile boolean vsyncEnabled;
    private volatile SlowSpeedAudioPolicy slowAudioPolicy = SlowSpeedAudioPolicy.MUTE_BELOW_90;
    private volatile FrameStats lastStats = new FrameStats(0, 0, 0.0, 0.0);
    private volatile MediaCapture recording;
    private volatile List<ExperimentalCheats> cartridgeCheats = List.of();
    private volatile Runnable beforeFrame;
    private volatile long autoReportThresholdNanos =
            TimeUnit.SECONDS.toNanos(Math.max(1L, Long.getLong("touemu.diag.autoReportSeconds", 60L)));
    private volatile Consumer<Console> autoReportCallback;
    private volatile Console autoReportedConsole;
    private Console trackedSessionConsole;
    private long trackedActiveNanos;

    // Lock-free watchdog progress & diagnostic state
    private final AtomicLong totalCompletedFrames = new AtomicLong();
    private volatile long lastFrameProgressNanos = System.nanoTime();
    private volatile String currentPhase = "IDLE";
    private final AtomicInteger gpuRecoveryCount = new AtomicInteger();
    private volatile boolean vulkanRecreateTriedForSession;
    private volatile String lastErrorSummary = "";
    private volatile boolean lastStopTimedOut;

    EmulationLoop(AudioOutput output, Consumer<FrameSnapshot> presentFrame, Consumer<RuntimeException> onError) {
        this.output = output;
        this.presentFrame = presentFrame;
        this.onError = onError;
        this.worker = new Thread(this::runLoop, "TouEmu emulação");
        CoreThreadPolicy.applyEmulationPriority(this.worker);
        this.worker.setDaemon(true);
        this.worker.setUncaughtExceptionHandler((t, ex) -> handleUncaughtOnWorker(t, ex));
        this.worker.start();
    }

    void setDiagnosticsCallbacks(Consumer<String> onWarning, BiConsumer<String, Throwable> onFatalException) {
        this.onWarning = onWarning;
        this.onFatalException = onFatalException;
    }

    /**
     * Registers a one-shot callback invoked once per console session after {@code thresholdSeconds}
     * of active emulation (fires even with Developer Mode OFF for clean performance reporting).
     */
    void setAutoReportCallback(long thresholdSeconds, Consumer<Console> callback) {
        if (thresholdSeconds > 0L) {
            this.autoReportThresholdNanos = TimeUnit.SECONDS.toNanos(thresholdSeconds);
        }
        this.autoReportCallback = callback;
    }

    double averageGpuRealMs() {
        FrameStageMetrics.Summary s = stageMetrics.summarize();
        return s.frameCount() > 0 ? s.stageAvgMs()[FrameStageMetrics.Stage.GPU_REAL.ordinal()] : 0.0;
    }

    double averageHostPresentMs() {
        FrameStageMetrics.Summary s = stageMetrics.summarize();
        return s.frameCount() > 0 ? s.stageAvgMs()[FrameStageMetrics.Stage.PRESENT.ordinal()] : 0.0;
    }

    long completedFrameCount() { return totalCompletedFrames.get(); }
    long lastFrameProgressNanos() { return lastFrameProgressNanos; }
    boolean isSessionRunning() { return current != null && !closed; }
    Console activeConsole() {
        Session s = current;
        return s != null ? s.console : null;
    }
    String currentPhase() { return currentPhase; }
    int gpuRecoveryCount() { return gpuRecoveryCount.get(); }
    String lastErrorSummary() { return lastErrorSummary; }
    boolean lastStopTimedOut() { return lastStopTimedOut; }

    /** Lock-free summary for FreezeWatchdog (never blocks on frameLock or configLock). */
    String queueLockStateSummary() {
        Session s = current;
        long ageMs = Math.max(0L, (System.nanoTime() - lastFrameProgressNanos) / 1_000_000L);
        return String.format(Locale.ROOT,
                "thread=%s(%s), sessao=%s, fase=%s, quadros=%d, ultimoAvanco=%dms, frameLockHeld=%s, recupGpu=%d, stopTimeout=%s%s",
                worker.getName(), worker.getState(),
                s != null ? s.console.type().name() : "PARADA",
                currentPhase, totalCompletedFrames.get(), ageMs,
                frameLock.isLocked(), gpuRecoveryCount.get(), lastStopTimedOut,
                lastErrorSummary.isEmpty() ? "" : (", lastErr=" + lastErrorSummary));
    }

    void setBeforeFrame(Runnable beforeFrame) {
        this.beforeFrame = beforeFrame;
    }

    void setFrameSkip(int frameSkip) {
        synchronized (configLock) {
            this.frameSkip = Math.max(0, Math.min(4, frameSkip));
        }
    }

    void setAdaptiveFrameSkip(boolean enabled) {
        synchronized (configLock) {
            this.adaptiveFrameSkip = enabled;
        }
    }

    void setVsync(boolean enabled) {
        synchronized (configLock) {
            this.vsyncEnabled = enabled;
        }
    }

    void setSlowAudioPolicy(SlowSpeedAudioPolicy policy) {
        this.slowAudioPolicy = policy == null ? SlowSpeedAudioPolicy.MUTE_BELOW_90 : policy;
    }

    SlowSpeedAudioPolicy slowAudioPolicy() {
        return slowAudioPolicy;
    }

    FrameStats lastStats() {
        return lastStats;
    }

    FrameStageMetrics.Snapshot stageMetricsSnapshot() {
        return stageMetrics.snapshot();
    }

    FrameStageMetrics.Summary stageMetricsSummary() {
        return stageMetrics.summarize();
    }

    void cartridgeCheats(ConsoleType type, List<String> codes) {
        synchronized (configLock) {
            cartridgeCheats = codes.stream().map(code -> ExperimentalCheats.parse(type, code)).toList();
        }
    }

    void start(Console console) {
        stopWithTimeout(STOP_WAIT_TIMEOUT_MS);
        boolean locked = tryAcquireFrameLock(STOP_WAIT_TIMEOUT_MS);
        try {
            synchronized (configLock) {
                stageMetrics.reset(console.frameRate());
                stageCollector.attach(console, true);
                vulkanRecreateTriedForSession = false;
                lastStopTimedOut = false;
                lastFrameProgressNanos = System.nanoTime();
                if (trackedSessionConsole != console) {
                    trackedSessionConsole = console;
                    trackedActiveNanos = 0L;
                }
                Session session = new Session(console, this::presentOnEdt);
                current = session;
                LockSupport.unpark(worker);
            }
        } finally {
            if (locked) frameLock.unlock();
        }
    }

    // Waits (bounded) for any in-flight frame to finish without ever freezing the Swing EDT on a hung GPU/core.
    void stop() {
        stopWithTimeout(STOP_WAIT_TIMEOUT_MS);
    }

    boolean stopWithTimeout(long timeoutMs) {
        Session prev = current;
        current = null;
        LockSupport.unpark(worker);
        output.stop();
        boolean acquired = tryAcquireFrameLock(timeoutMs);
        lastStopTimedOut = !acquired;
        try {
            if (prev != null) {
                stageCollector.detach(prev.console);
            }
            if (!acquired && worker.isAlive()) {
                // Signal blocked wait if worker is wedged; UI stays responsive.
                worker.interrupt();
            }
            return acquired;
        } finally {
            if (acquired) frameLock.unlock();
        }
    }

    /** Force-stops the active session immediately without waiting on a hung emulation frame. */
    void forceAbortSession() {
        Session prev = current;
        current = null;
        lastStopTimedOut = true;
        output.stop();
        LockSupport.unpark(worker);
        if (worker.isAlive()) {
            worker.interrupt();
        }
        if (prev != null) {
            try {
                stageCollector.detach(prev.console);
            } catch (Throwable ignored) { }
        }
    }

    private void stopFromWorker() {
        Session prev = current;
        current = null;
        if (prev != null) {
            stageCollector.detach(prev.console);
        }
        output.stop();
    }

    private boolean tryAcquireFrameLock(long timeoutMs) {
        if (Thread.currentThread() == worker) {
            frameLock.lock();
            return true;
        }
        try {
            return frameLock.tryLock(Math.max(10L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    void configure(EmulationSpeed speed, boolean fastAudio, int rewindMiB) {
        synchronized (configLock) {
            this.speed = speed;
            this.fastAudio = fastAudio;
            history.setLimit(rewindMiB);
            LockSupport.unpark(worker);
        }
    }

    void clearHistory() {
        synchronized (configLock) {
            history.clear();
        }
    }

    void setTrackEnabled(Console console, Audio.Track track, boolean enabled) {
        boolean locked = tryAcquireFrameLock(STOP_WAIT_TIMEOUT_MS);
        try {
            console.audio().setTrackEnabled(track, enabled);
        } finally {
            if (locked) frameLock.unlock();
        }
    }

    void record(MediaCapture capture) {
        synchronized (configLock) {
            finishRecordingLocked();
            recording = capture;
        }
    }

    void finishRecording() {
        synchronized (configLock) {
            finishRecordingLocked();
        }
    }

    private void finishRecordingLocked() {
        if (recording != null) {
            recording.finish();
            recording = null;
        }
    }

    @Override
    public void close() {
        closed = true;
        synchronized (configLock) {
            finishRecordingLocked();
            history.clear();
        }
        stopWithTimeout(STOP_WAIT_TIMEOUT_MS);
        LockSupport.unpark(worker);
    }

    private void runLoop() {
        while (!closed) {
            Session session = current;
            if (session == null) {
                currentPhase = "IDLE";
                Thread.interrupted(); // Clear any abort interrupt while idle
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                continue;
            }
            long delayNanos = 0L;
            frameLock.lock();
            try {
                if (current == session && !closed) {
                    delayNanos = tick(session);
                }
            } catch (Throwable t) {
                handleWorkerThrowable(session, t);
            } finally {
                frameLock.unlock();
            }
            if (delayNanos > 0L && current == session && !closed) {
                currentPhase = "PACING";
                paceUntil(System.nanoTime() + delayNanos, session);
            }
        }
        currentPhase = "CLOSED";
    }

    /** High-resolution hybrid pacer: OS park for bulk delay, then short spin for sub-ms jitter. */
    private void paceUntil(long deadline, Session session) {
        while (current == session && !closed) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0L) return;
            if (remaining > SPIN_THRESHOLD_NANOS) {
                LockSupport.parkNanos(remaining - SPIN_THRESHOLD_NANOS);
            } else {
                Thread.onSpinWait();
            }
        }
    }

    private long tick(Session session) {
        try {
            long workStart = System.nanoTime();
            boolean modeChanged = updatePlayback(session);
            boolean pictureChanged;
            boolean profiledFrame = false;
            if (speed == EmulationSpeed.REWIND) {
                pictureChanged = history.rewind(session.console);
            } else {
                if (session.console.supportsSnapshots()) {
                    history.beforeFrame(session.console);
                }
                Runnable hook = beforeFrame;
                if (hook != null) {
                    currentPhase = "BEFORE_FRAME";
                    hook.run();
                }
                stageCollector.beginFrame(session.console);
                profiledFrame = true;
                long runStart = System.nanoTime();
                currentPhase = "RUN_FRAME";
                if (session.console instanceof NetplayConsole online) {
                    if (!online.advance()) {
                        return TimeUnit.MILLISECONDS.toNanos(2);
                    }
                } else {
                    if (session.console instanceof ExperimentalConsole cartridge) {
                        List<ExperimentalCheats> cheats = cartridgeCheats;
                        if (!cheats.isEmpty()) {
                            ExperimentalCheats.applyAll(cheats, cartridge);
                        }
                    }
                    session.console.runFrame();
                }
                stageCollector.recordRunWall(System.nanoTime() - runStart);
                MediaCapture cap = recording;
                if (cap != null) {
                    cap.video(session.console.video());
                }
                currentPhase = "AUDIO_DRAIN";
                long audioStart = System.nanoTime();
                drainAudio(session);
                stageCollector.recordAudioDrain(System.nanoTime() - audioStart);
                session.frames++;
                totalCompletedFrames.incrementAndGet();
                long progressNow = System.nanoTime();
                lastFrameProgressNanos = progressNow;
                if (session.lastActiveWallNanos != 0L) {
                    long deltaWall = Math.min(TimeUnit.SECONDS.toNanos(2),
                            Math.max(0L, progressNow - session.lastActiveWallNanos));
                    trackedActiveNanos += deltaWall;
                }
                session.lastActiveWallNanos = progressNow;
                pictureChanged = true;
            }

            long now = System.nanoTime();
            double workMs = (now - workStart) / 1_000_000.0;
            session.smoothedFrameMs = session.smoothedFrameMs == 0.0
                    ? workMs : session.smoothedFrameMs * 0.85 + workMs * 0.15;

            // Effective frame-skip: never skip presenting hardware-clocked GC/3DS frames when running
            // below 100% speed so video presentation strictly follows emulated time.
            boolean strictEmulatedPresent = session.console.type() == ConsoleType.GAMECUBE
                    || session.console.type() == ConsoleType.N3DS;
            int effSkip = strictEmulatedPresent ? 0 : frameSkip;
            if (!strictEmulatedPresent && adaptiveFrameSkip && speed == EmulationSpeed.NORMAL && recording == null) {
                double budgetMs = session.framePeriod / 1_000_000.0;
                if (session.smoothedFrameMs > budgetMs * 1.40) {
                    effSkip = Math.max(effSkip, 2);
                } else if (session.smoothedFrameMs > budgetMs * 1.15) {
                    effSkip = Math.max(effSkip, 1);
                }
            }

            boolean skipDisplay = effSkip > 0 && recording == null
                    && (session.displayCounter++ % (effSkip + 1)) != 0;
            boolean canPaint = !skipDisplay && (!speed.isFast() || now - session.lastPaint >= session.framePeriod * 9 / 10);
            if (modeChanged || (pictureChanged && canPaint)) {
                currentPhase = "PRESENT";
                if (profiledFrame) stageCollector.beginPresent();
                long presentStart = System.nanoTime();
                if (session.console instanceof NdsConsole ds) ds.prepareVideoFrame();
                else if (session.console instanceof LinkedNdsConsole linkedDs) linkedDs.prepareVideoFrame();
                var video = session.console.video();
                int width = video.width();
                int height = video.height();
                FrameTripleBuffer.Slot slot = session.tripleBuffer.beginWrite(width, height);
                video.copyArgbTo(slot.pixels);
                session.presentedFrames++;
                session.tripleBuffer.publish(session.console.type(), session.fps, session.console.rumbleActive());
                session.lastPaint = now;
                if (session.paintScheduled.compareAndSet(false, true)) {
                    SwingUtilities.invokeLater(session.presentTask);
                }
                if (profiledFrame) stageCollector.endPresent(System.nanoTime() - presentStart);
            }
            if (profiledFrame) {
                stageCollector.endFrame(session.console, stageMetrics);
            }

            long statsNow = System.nanoTime();
            long elapsed = statsNow - session.fpsStart;
            if (elapsed >= NANOS_PER_SECOND / 2L || (session.frames == 1 && elapsed >= session.framePeriod * 3L)) {
                double elapsedSec = Math.max(1e-6, elapsed / (double) NANOS_PER_SECOND);
                double emuFps = session.frames / elapsedSec;
                double dispFps = (session.presentedFrames > 0 ? session.presentedFrames : session.frames) / elapsedSec;
                session.fps = (int) Math.round(dispFps);
                int percent = (int) Math.round(100.0 * emuFps / Math.max(1.0, session.console.frameRate()));
                session.speedPercent = Math.max(0, percent);
                long curCycles = session.console.effectiveCycleCount();
                long deltaCycles = Math.max(0L, curCycles - session.lastEffectiveCycles);
                session.lastEffectiveCycles = curCycles;
                session.effectiveMips = deltaCycles > 0L ? (deltaCycles / 1_000_000.0 / elapsedSec) : 0.0;
                lastStats = new FrameStats(session.fps, session.speedPercent, session.effectiveMips, session.smoothedFrameMs);
                session.frames = 0;
                session.presentedFrames = 0;
                session.fpsStart = statsNow;
            }

            Consumer<Console> autoCb = autoReportCallback;
            if (autoCb != null && speed != EmulationSpeed.REWIND
                    && autoReportedConsole != session.console
                    && trackedActiveNanos >= autoReportThresholdNanos
                    && session.console instanceof org.emu.core.DeveloperDiagnostics.Target) {
                autoReportedConsole = session.console;
                try {
                    autoCb.accept(session.console);
                } catch (Throwable ignored) { }
            }

            return computeDelayNanos(session, statsNow);
        } catch (Throwable t) {
            handleWorkerThrowable(session, t);
            return 0L;
        }
    }

    private void handleWorkerThrowable(Session session, Throwable t) {
        lastErrorSummary = t.getClass().getSimpleName() + ": " + (t.getMessage() != null ? t.getMessage() : "");
        if (session != null && isRecoverableGpuFailure(session.console, t)) {
            currentPhase = "GPU_RECOVERY";
            boolean allowRecreate = !vulkanRecreateTriedForSession;
            vulkanRecreateTriedForSession = true;
            OpenGlBackendFactory.RecoveryResult rec =
                    OpenGlBackendFactory.recoverFromGpuError(session.console, t, allowRecreate);
            if (rec.recovered()) {
                gpuRecoveryCount.incrementAndGet();
                stageCollector.attach(session.console, true);
                lastFrameProgressNanos = System.nanoTime();
                Consumer<String> warn = onWarning;
                if (warn != null) {
                    SwingUtilities.invokeLater(() -> warn.accept(rec.message()));
                }
                return;
            }
        }
        BiConsumer<String, Throwable> fatalCb = onFatalException;
        if (fatalCb != null) {
            try {
                fatalCb.accept(Thread.currentThread().getName(), t);
            } catch (Throwable ignored) { }
        }
        stopFromWorker();
        RuntimeException wrapped = t instanceof RuntimeException re ? re
                : new RuntimeException("Erro fatal na thread de emulação (" + t.getClass().getSimpleName()
                + "): " + (t.getMessage() != null ? t.getMessage() : "sem detalhes"), t);
        SwingUtilities.invokeLater(() -> onError.accept(wrapped));
    }

    private void handleUncaughtOnWorker(Thread thread, Throwable t) {
        lastErrorSummary = "Uncaught(" + thread.getName() + "): " + t;
        BiConsumer<String, Throwable> fatalCb = onFatalException;
        if (fatalCb != null) {
            try {
                fatalCb.accept(thread.getName(), t);
            } catch (Throwable ignored) { }
        }
        RuntimeException wrapped = t instanceof RuntimeException re ? re
                : new RuntimeException("Exceção não capturada na thread " + thread.getName() + ": " + t, t);
        SwingUtilities.invokeLater(() -> onError.accept(wrapped));
    }

    private static boolean isRecoverableGpuFailure(Console console, Throwable t) {
        GraphicsBackend active = OpenGlBackendFactory.activeBackend(console);
        if (active != null && active.hasFatalGpuError()) {
            return true;
        }
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof VkContext.VulkanFatalException) return true;
        }
        return false;
    }

    private boolean updatePlayback(Session session) {
        boolean audible = speed != EmulationSpeed.REWIND && (!speed.isFast() || fastAudio);
        if (speed == session.speed && audible == (session.playback != null)) {
            return false;
        }
        session.speed = speed;
        session.nextFrame = System.nanoTime();
        session.fpsStart = session.nextFrame;
        session.lastAudioFrame = session.nextFrame;
        session.measuredPeriod = 0;
        session.slowMuted = false;
        session.frames = 0;
        session.presentedFrames = 0;
        session.fps = 0;
        session.speedPercent = 0;
        session.effectiveMips = 0.0;
        session.lastEffectiveCycles = session.console.effectiveCycleCount();
        session.lastActiveWallNanos = session.nextFrame;
        session.converter.reset();
        if (audible && (session.playback == null || session.playback.failed())) {
            Audio audio = session.console.audio();
            session.playback = output.start(audio.sampleRate(), audio.channels());
        } else if (audible) {
            session.playback.discardQueuedSamples();
        } else if (session.playback != null) {
            session.playback = null;
            output.stop();
        }
        return true;
    }

    private void drainAudio(Session session) {
        double rate = speed.multiplier();
        boolean normalSpeed = (speed == EmulationSpeed.NORMAL);
        SlowSpeedAudioPolicy policy = slowAudioPolicy;
        double slowSpeedRatio = 1.0;

        if ((speed == EmulationSpeed.UNLIMITED || normalSpeed) && session.playback != null) {
            long now = System.nanoTime();
            long elapsed = Math.max(1L, now - session.lastAudioFrame);
            session.lastAudioFrame = now;
            if (normalSpeed) {
                if (session.measuredPeriod == 0) session.measuredPeriod = session.framePeriod;
                elapsed = Math.min(elapsed, 20L * session.framePeriod);
            }
            session.measuredPeriod = session.measuredPeriod == 0
                    ? elapsed : session.measuredPeriod * 0.85 + elapsed * 0.15;
            if (speed == EmulationSpeed.UNLIMITED) {
                rate = Math.max(1.0, session.framePeriod / session.measuredPeriod);
            } else {
                slowSpeedRatio = Math.min(1.0, session.framePeriod / Math.max(1.0, session.measuredPeriod));
            }
        }

        // Apply slow-speed audio policy (<90% of real console speed) with 90%/92% hysteresis
        boolean muteForSlowSpeed = false;
        if (normalSpeed && policy == SlowSpeedAudioPolicy.MUTE_BELOW_90) {
            if (!session.slowMuted && slowSpeedRatio < 0.90) {
                session.slowMuted = true;
                if (session.playback != null) {
                    session.playback.discardQueuedSamples();
                }
            } else if (session.slowMuted && slowSpeedRatio >= 0.92) {
                session.slowMuted = false;
                if (session.playback != null) {
                    session.playback.discardQueuedSamples();
                }
            }
            muteForSlowSpeed = session.slowMuted;
        } else {
            session.slowMuted = false;
        }

        boolean adaptSlowDown = normalSpeed && (policy == SlowSpeedAudioPolicy.SLOW_DOWN
                || (policy == SlowSpeedAudioPolicy.KEEP_AS_IS && session.console.type() == ConsoleType.N64));

        int count;
        Audio audio = session.console.audio();
        while ((count = audio.drainSamples(session.pcm)) > 0) {
            if (recording != null) {
                recording.audio(session.pcm, count);
            }
            if (session.playback != null && !muteForSlowSpeed) {
                if (adaptSlowDown) {
                    double duration = Math.min(10.0, session.measuredPeriod / Math.max(1.0, session.framePeriod));
                    int converted = session.converter.adaptPlayback(session.pcm, count, duration > 1.03 ? duration : 1.0);
                    session.playback.write(session.converter.output(), converted);
                } else if (normalSpeed) {
                    session.playback.write(session.pcm, count);
                } else {
                    int converted = session.converter.convert(session.pcm, count, rate);
                    session.playback.write(session.converter.output(), converted);
                }
            }
        }
    }

    private long computeDelayNanos(Session session, long now) {
        long period = speed == EmulationSpeed.REWIND
                ? session.framePeriod * history.interval()
                : speed.period(session.framePeriod);
        if (period == 0) {
            return 0L;
        }
        long correction = session.playback == null ? 0 : session.playback.clockCorrection(period);
        session.nextFrame += period + correction;
        if (session.nextFrame < now - Math.max(period, session.framePeriod)) {
            session.nextFrame = now;
        }
        return Math.max(0L, session.nextFrame - System.nanoTime());
    }

    private void presentOnEdt(Session session) {
        session.paintScheduled.set(false);
        if (current != session) return;
        FrameTripleBuffer.Slot slot = session.tripleBuffer.acquire();
        if (slot != null) {
            int liveFps = session.fps > 0 ? session.fps : slot.fps;
            presentFrame.accept(new FrameSnapshot(slot.consoleType, slot.width, slot.height,
                    slot.pixels, liveFps, session.speedPercent, session.effectiveMips, slot.rumbleActive));
            if (vsyncEnabled) {
                Toolkit.getDefaultToolkit().sync();
            }
        }
        // If another frame was published while painting, schedule one more pass without dropping it.
        if (session.tripleBuffer.hasNewFrame() && current == session
                && session.paintScheduled.compareAndSet(false, true)) {
            SwingUtilities.invokeLater(session.presentTask);
        }
    }

    private static final class Session {
        private final Console console;
        private final long framePeriod;
        private final short[] pcm = new short[4096];
        private final PcmSpeed converter;
        private final FrameTripleBuffer tripleBuffer = new FrameTripleBuffer();
        private final AtomicBoolean paintScheduled = new AtomicBoolean();
        private final Runnable presentTask;
        private AudioOutput.Playback playback;
        private EmulationSpeed speed;
        private long nextFrame;
        private long fpsStart;
        private long lastPaint;
        private long lastAudioFrame;
        private double measuredPeriod;
        private double smoothedFrameMs;
        private boolean slowMuted;
        private int displayCounter;
        private int frames;
        private int presentedFrames;
        private volatile int fps;
        private volatile int speedPercent;
        private volatile double effectiveMips;
        private long lastEffectiveCycles;
        private long lastActiveWallNanos;

        private Session(Console console, Consumer<Session> presenter) {
            this.console = console;
            this.framePeriod = Math.round(NANOS_PER_SECOND / Math.max(1.0, console.frameRate()));
            this.converter = new PcmSpeed(console.audio().channels(), pcm.length);
            this.presentTask = () -> presenter.accept(this);
            this.lastEffectiveCycles = console.effectiveCycleCount();
        }
    }
}
