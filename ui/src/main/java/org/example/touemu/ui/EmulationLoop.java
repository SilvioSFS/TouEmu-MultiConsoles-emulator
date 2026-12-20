package org.example.touemu.ui;

import org.example.touemu.core.Audio;
import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.ExperimentalConsole;
import org.example.touemu.nds.NdsConsole;

import javax.swing.SwingUtilities;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

final class EmulationLoop implements AutoCloseable {
    record FrameStats(int fps, int emulationPercent, double frameTimeMs) {}
    record FrameSnapshot(ConsoleType type, int width, int height, int[] pixels, int fps, boolean rumbleActive) {}

    private static final long NANOS_PER_SECOND = TimeUnit.SECONDS.toNanos(1);
    private final AudioOutput output;
    private final Consumer<FrameSnapshot> presentFrame;
    private final Consumer<RuntimeException> onError;
    private final RewindHistory history = new RewindHistory(RewindHistory.DEFAULT_MIB);
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "TouEmu emulação");
        thread.setDaemon(true);
        return thread;
    });
    private volatile Session current;
    private ScheduledFuture<?> scheduled;
    private EmulationSpeed speed = EmulationSpeed.NORMAL;
    private boolean fastAudio = true;
    private int frameSkip;
    private volatile FrameStats lastStats = new FrameStats(0, 0, 0.0);
    private MediaCapture recording;
    private List<ExperimentalCheats> cartridgeCheats = List.of();
    private volatile Runnable beforeFrame;

    void setBeforeFrame(Runnable beforeFrame) {
        this.beforeFrame = beforeFrame;
    }

    synchronized void setFrameSkip(int frameSkip) {
        this.frameSkip = Math.max(0, Math.min(4, frameSkip));
    }

    FrameStats lastStats() {
        return lastStats;
    }

    synchronized void cartridgeCheats(ConsoleType type, List<String> codes) {
        cartridgeCheats = codes.stream().map(code -> ExperimentalCheats.parse(type, code)).toList();
    }

    EmulationLoop(AudioOutput output, Consumer<FrameSnapshot> presentFrame, Consumer<RuntimeException> onError) {
        this.output = output;
        this.presentFrame = presentFrame;
        this.onError = onError;
        worker.setRemoveOnCancelPolicy(true);
    }

    synchronized void start(Console console) {
        stop();
        Session session = new Session(console);
        current = session;
        schedule(session, 0);
    }

    // Waits for an in-flight native frame, so the caller can safely reset, reconfigure or close the core.
    synchronized void stop() {
        if (scheduled != null) {
            scheduled.cancel(false);
            scheduled = null;
        }
        current = null;
        output.stop();
    }

    synchronized void configure(EmulationSpeed speed, boolean fastAudio, int rewindMiB) {
        this.speed = speed;
        this.fastAudio = fastAudio;
        history.setLimit(rewindMiB);
    }

    synchronized void clearHistory() {
        history.clear();
    }

    synchronized void setTrackEnabled(Console console, Audio.Track track, boolean enabled) {
        console.audio().setTrackEnabled(track, enabled);
    }

    synchronized void record(MediaCapture capture) {
        finishRecording();
        recording = capture;
    }

    synchronized void finishRecording() {
        if (recording != null) {
            recording.finish();
            recording = null;
        }
    }

    @Override
    public synchronized void close() {
        finishRecording();
        stop();
        clearHistory();
        worker.shutdown();
    }

    private void schedule(Session session, long delay) {
        scheduled = worker.schedule(() -> tick(session), delay, TimeUnit.NANOSECONDS);
    }

    private synchronized void tick(Session session) {
        if (current != session) {
            return;
        }
        try {
            long workStart = System.nanoTime();
            boolean modeChanged = updatePlayback(session);
            boolean pictureChanged;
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
                if (session.console instanceof NetplayConsole online) {
                    if (!online.advance()) {
                        schedule(session, TimeUnit.MILLISECONDS.toNanos(2));
                        return;
                    }
                } else {
                    if (session.console instanceof ExperimentalConsole cartridge) {
                        for (var cheat : cartridgeCheats) cheat.apply(cartridge);
                    }
                    session.console.runFrame();
                }
                if (recording != null) {
                    recording.video(session.console.video());
                }
                drainAudio(session);
                session.frames++;
                pictureChanged = true;
            }

            long now = System.nanoTime();
            double workMs = (now - workStart) / 1_000_000.0;
            session.smoothedFrameMs = session.smoothedFrameMs == 0.0 ? workMs : session.smoothedFrameMs * 0.85 + workMs * 0.15;
            long elapsed = now - session.fpsStart;
            if (elapsed >= NANOS_PER_SECOND) {
                session.fps = (int) Math.round(session.frames * (double) NANOS_PER_SECOND / elapsed);
                int percent = (int) Math.round(100.0 * session.fps / Math.max(1.0, session.console.frameRate()));
                lastStats = new FrameStats(session.fps, percent, session.smoothedFrameMs);
                session.frames = 0;
                session.fpsStart = now;
            }
            // Present at roughly the native rate while running extra frames in the background.
            // Copy into the inactive double-buffer slot on the emulation thread so Swing EDT never
            // blocks on synchronized(this) while painting.
            boolean skipDisplay = frameSkip > 0 && recording == null
                    && (session.displayCounter++ % (frameSkip + 1)) != 0;
            boolean canPaint = !skipDisplay && (!speed.isFast() || now - session.lastPaint >= session.framePeriod * 9 / 10);
            if ((modeChanged || pictureChanged && canPaint) && session.paintPending.compareAndSet(false, true)) {
                if (session.console instanceof NdsConsole ds) ds.prepareVideoFrame();
                var video = session.console.video();
                int width = video.width();
                int height = video.height();
                int[] back = session.nextBuffer(width, height);
                video.copyArgbTo(back);
                session.front = new FrameSnapshot(session.console.type(), width, height, back,
                        session.fps, session.console.rumbleActive());
                session.lastPaint = now;
                SwingUtilities.invokeLater(() -> present(session));
            }

            scheduleNextFrame(session, now);
        } catch (RuntimeException e) {
            stop();
            SwingUtilities.invokeLater(() -> onError.accept(e));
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
        session.frames = 0;
        session.fps = 0;
        session.converter.reset();
        if (audible && (session.playback == null || session.playback.failed())) {
            Audio audio = session.console.audio();
            session.playback = output.start(audio.sampleRate(), audio.channels());
        } else if (audible) {
            // Keep the device open across speed changes and start feeding PCM at the new rate.
            session.playback.discardQueuedSamples();
        } else if (session.playback != null) {
            session.playback = null;
            output.stop();
        }
        return true;
    }

    private void drainAudio(Session session) {
        double rate = speed.multiplier();
        boolean adapt = speed == EmulationSpeed.NORMAL && session.console.type() == ConsoleType.N64;
        if ((speed == EmulationSpeed.UNLIMITED || adapt) && session.playback != null) {
            long now = System.nanoTime();
            long elapsed = Math.max(1, now - session.lastAudioFrame);
            session.lastAudioFrame = now;
            if (adapt) {
                if (session.measuredPeriod == 0) session.measuredPeriod = session.framePeriod;
                elapsed = Math.min(elapsed, 3 * session.framePeriod);
            }
            session.measuredPeriod = session.measuredPeriod == 0 ? elapsed : session.measuredPeriod * 0.9 + elapsed * 0.1;
            rate = Math.max(1, session.framePeriod / session.measuredPeriod);
        }
        int count;
        Audio audio = session.console.audio();
        while ((count = audio.drainSamples(session.pcm)) > 0) {
            if (recording != null) {
                recording.audio(session.pcm, count);
            }
            if (session.playback != null) {
                if (adapt) {
                    // Keep DMA and recordings on the console clock. Stretch only live audio on slow hosts.
                    double duration = session.measuredPeriod / session.framePeriod;
                    int converted = session.converter.adaptPlayback(session.pcm, count, duration > 1.03 ? duration : 1);
                    session.playback.write(session.converter.output(), converted);
                } else if (speed == EmulationSpeed.NORMAL) {
                    session.playback.write(session.pcm, count);
                } else {
                    int converted = session.converter.convert(session.pcm, count, rate);
                    session.playback.write(session.converter.output(), converted);
                }
            }
        }
    }

    private void scheduleNextFrame(Session session, long now) {
        long period = speed == EmulationSpeed.REWIND
                ? session.framePeriod * history.interval()
                : speed.period(session.framePeriod);
        if (period == 0) {
            schedule(session, 0);
            return;
        }
        long correction = session.playback == null ? 0 : session.playback.clockCorrection(period);
        session.nextFrame += period + correction;
        // Keep small catch-ups bounded after the VM or OS stalls.
        if (session.nextFrame < now - Math.max(period, session.framePeriod)) {
            session.nextFrame = now;
        }
        schedule(session, Math.max(0, session.nextFrame - System.nanoTime()));
    }

    private void present(Session session) {
        FrameSnapshot snapshot = session.front;
        if (current == session && snapshot != null) {
            presentFrame.accept(snapshot);
        }
        session.paintPending.set(false);
    }

    private static final class Session {
        private final Console console;
        private final long framePeriod;
        private final short[] pcm = new short[4096];
        private final PcmSpeed converter;
        private final int[][] buffers = new int[2][];
        private int writeSlot;
        private final AtomicBoolean paintPending = new AtomicBoolean();
        private volatile FrameSnapshot front;
        private AudioOutput.Playback playback;
        private EmulationSpeed speed;
        private long nextFrame;
        private long fpsStart;
        private long lastPaint;
        private long lastAudioFrame;
        private double measuredPeriod;
        private double smoothedFrameMs;
        private int displayCounter;
        private int frames;
        private int fps;

        private Session(Console console) {
            this.console = console;
            framePeriod = Math.round(NANOS_PER_SECOND / console.frameRate());
            converter = new PcmSpeed(console.audio().channels(), pcm.length);
        }

        private int[] nextBuffer(int width, int height) {
            int size = width * height;
            int slot = writeSlot;
            writeSlot = slot ^ 1;
            int[] buffer = buffers[slot];
            if (buffer == null || buffer.length != size) {
                buffer = new int[size];
                buffers[slot] = buffer;
            }
            return buffer;
        }
    }
}
