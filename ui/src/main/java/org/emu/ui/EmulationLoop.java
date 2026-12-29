package org.emu.ui;

import org.emu.core.Audio;
import org.emu.core.Console;
import org.emu.core.ConsoleType;
import org.emu.core.CoreThreadPolicy;
import org.emu.core.ExperimentalConsole;
import org.emu.core.FrameStageMetrics;
import org.emu.core.FrameTripleBuffer;
import org.emu.nds.NdsConsole;

import javax.swing.SwingUtilities;
import java.awt.Toolkit;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * Dedicated emulation thread with lock-free triple buffering ({@link FrameTripleBuffer}),
 * high-resolution hybrid frame pacing ({@code LockSupport.parkNanos} + micro-spin),
 * audio-driven clock synchronization, optional VSync and adaptive frame-skip.
 */
final class EmulationLoop implements AutoCloseable {
    record FrameStats(int fps, int emulationPercent, double frameTimeMs) {}
    record FrameSnapshot(ConsoleType type, int width, int height, int[] pixels, int fps, int speedPercent, boolean rumbleActive) {}

    private static final long NANOS_PER_SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final long SPIN_THRESHOLD_NANOS = 1_500_000L; // 1.5 ms hybrid spin threshold

    private final AudioOutput output;
    private final Consumer<FrameSnapshot> presentFrame;
    private final Consumer<RuntimeException> onError;
    private final RewindHistory history = new RewindHistory(RewindHistory.DEFAULT_MIB);
    private final FrameStageMetrics stageMetrics = new FrameStageMetrics(FrameStageMetrics.DEFAULT_CAPACITY);
    private final FrameStageCollector stageCollector = new FrameStageCollector();
    private final Object stateLock = new Object();
    private final Thread worker;
    private volatile boolean closed;
    private volatile Session current;
    private EmulationSpeed speed = EmulationSpeed.NORMAL;
    private boolean fastAudio = true;
    private int frameSkip;
    private boolean adaptiveFrameSkip;
    private boolean vsyncEnabled;
    private volatile SlowSpeedAudioPolicy slowAudioPolicy = SlowSpeedAudioPolicy.MUTE_BELOW_90;
    private volatile FrameStats lastStats = new FrameStats(0, 0, 0.0);
    private MediaCapture recording;
    private List<ExperimentalCheats> cartridgeCheats = List.of();
    private volatile Runnable beforeFrame;

    EmulationLoop(AudioOutput output, Consumer<FrameSnapshot> presentFrame, Consumer<RuntimeException> onError) {
        this.output = output;
        this.presentFrame = presentFrame;
        this.onError = onError;
        this.worker = new Thread(this::runLoop, "TouEmu emulação");
        CoreThreadPolicy.applyEmulationPriority(this.worker);
        this.worker.setDaemon(true);
        this.worker.start();
    }

    void setBeforeFrame(Runnable beforeFrame) {
        this.beforeFrame = beforeFrame;
    }

    void setFrameSkip(int frameSkip) {
        synchronized (stateLock) {
            this.frameSkip = Math.max(0, Math.min(4, frameSkip));
        }
    }

    void setAdaptiveFrameSkip(boolean enabled) {
        synchronized (stateLock) {
            this.adaptiveFrameSkip = enabled;
        }
    }

    void setVsync(boolean enabled) {
        synchronized (stateLock) {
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
        synchronized (stateLock) {
            cartridgeCheats = codes.stream().map(code -> ExperimentalCheats.parse(type, code)).toList();
        }
    }

    void start(Console console) {
        synchronized (stateLock) {
            stopLocked();
            stageMetrics.reset(console.frameRate());
            stageCollector.attach(console, true);
            Session session = new Session(console, this::presentOnEdt);
            current = session;
            LockSupport.unpark(worker);
        }
    }

    // Waits for any in-flight frame to finish so the caller can safely reset, reconfigure or close the core.
    void stop() {
        synchronized (stateLock) {
            stopLocked();
        }
    }

    private void stopLocked() {
        Session prev = current;
        current = null;
        if (prev != null) {
            stageCollector.detach(prev.console);
        }
        LockSupport.unpark(worker);
        output.stop();
    }

    void configure(EmulationSpeed speed, boolean fastAudio, int rewindMiB) {
        synchronized (stateLock) {
            this.speed = speed;
            this.fastAudio = fastAudio;
            history.setLimit(rewindMiB);
            LockSupport.unpark(worker);
        }
    }

    void clearHistory() {
        synchronized (stateLock) {
            history.clear();
        }
    }

    void setTrackEnabled(Console console, Audio.Track track, boolean enabled) {
        synchronized (stateLock) {
            console.audio().setTrackEnabled(track, enabled);
        }
    }

    void record(MediaCapture capture) {
        synchronized (stateLock) {
            finishRecordingLocked();
            recording = capture;
        }
    }

    void finishRecording() {
        synchronized (stateLock) {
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
        synchronized (stateLock) {
            closed = true;
            finishRecordingLocked();
            stopLocked();
            history.clear();
        }
        LockSupport.unpark(worker);
    }

    private void runLoop() {
        while (!closed) {
            Session session = current;
            if (session == null) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                continue;
            }
            long delayNanos;
            synchronized (stateLock) {
                if (current != session) continue;
                delayNanos = tick(session);
            }
            if (delayNanos > 0L && current == session && !closed) {
                paceUntil(System.nanoTime() + delayNanos, session);
            }
        }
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
                    hook.run();
                }
                stageCollector.beginFrame(session.console);
                profiledFrame = true;
                long runStart = System.nanoTime();
                if (session.console instanceof NetplayConsole online) {
                    if (!online.advance()) {
                        return TimeUnit.MILLISECONDS.toNanos(2);
                    }
                } else {
                    if (session.console instanceof ExperimentalConsole cartridge) {
                        for (int i = 0, n = cartridgeCheats.size(); i < n; i++) {
                            cartridgeCheats.get(i).apply(cartridge);
                        }
                    }
                    session.console.runFrame();
                }
                stageCollector.recordRunWall(System.nanoTime() - runStart);
                if (recording != null) {
                    recording.video(session.console.video());
                }
                long audioStart = System.nanoTime();
                drainAudio(session);
                stageCollector.recordAudioDrain(System.nanoTime() - audioStart);
                session.frames++;
                pictureChanged = true;
            }

            long now = System.nanoTime();
            double workMs = (now - workStart) / 1_000_000.0;
            session.smoothedFrameMs = session.smoothedFrameMs == 0.0
                    ? workMs : session.smoothedFrameMs * 0.85 + workMs * 0.15;
            long elapsed = now - session.fpsStart;
            if (elapsed >= NANOS_PER_SECOND / 2L || (session.frames == 1 && elapsed >= session.framePeriod * 3L)) {
                double measuredFps = session.frames * (double) NANOS_PER_SECOND / Math.max(1L, elapsed);
                session.fps = (int) Math.round(measuredFps);
                int percent = (int) Math.round(100.0 * measuredFps / Math.max(1.0, session.console.frameRate()));
                session.speedPercent = Math.max(0, percent);
                lastStats = new FrameStats(session.fps, session.speedPercent, session.smoothedFrameMs);
                session.frames = 0;
                session.fpsStart = now;
            }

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
                if (profiledFrame) stageCollector.beginPresent();
                long presentStart = System.nanoTime();
                if (session.console instanceof NdsConsole ds) ds.prepareVideoFrame();
                var video = session.console.video();
                int width = video.width();
                int height = video.height();
                FrameTripleBuffer.Slot slot = session.tripleBuffer.beginWrite(width, height);
                video.copyArgbTo(slot.pixels);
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

            return computeDelayNanos(session, now);
        } catch (RuntimeException e) {
            stopLocked();
            SwingUtilities.invokeLater(() -> onError.accept(e));
            return 0L;
        }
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
        session.fps = 0;
        session.speedPercent = 0;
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
            presentFrame.accept(new FrameSnapshot(slot.consoleType, slot.width, slot.height,
                    slot.pixels, slot.fps, session.speedPercent, slot.rumbleActive));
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
        private int fps;
        private volatile int speedPercent;

        private Session(Console console, Consumer<Session> presenter) {
            this.console = console;
            this.framePeriod = Math.round(NANOS_PER_SECOND / Math.max(1.0, console.frameRate()));
            this.converter = new PcmSpeed(console.audio().channels(), pcm.length);
            this.presentTask = () -> presenter.accept(this);
        }
    }
}
