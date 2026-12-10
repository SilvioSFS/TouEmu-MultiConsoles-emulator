package org.example.touemu.ui;

import org.example.touemu.core.Audio;
import org.example.touemu.core.Console;

import javax.swing.SwingUtilities;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

final class EmulationLoop implements AutoCloseable {
    private static final long NANOS_PER_SECOND = TimeUnit.SECONDS.toNanos(1);
    private final AudioOutput output;
    private final BiConsumer<Console, Integer> presentFrame;
    private final Consumer<RuntimeException> onError;
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "TouEmu emulação");
        thread.setDaemon(true);
        return thread;
    });
    private Session current;
    private ScheduledFuture<?> scheduled;

    EmulationLoop(AudioOutput output, BiConsumer<Console, Integer> presentFrame, Consumer<RuntimeException> onError) {
        this.output = output;
        this.presentFrame = presentFrame;
        this.onError = onError;
        worker.setRemoveOnCancelPolicy(true);
    }

    synchronized void start(Console console) {
        stop();
        Session session = new Session(console, output.start(console.audio().sampleRate(), console.audio().channels()));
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

    synchronized void setTrackEnabled(Console console, Audio.Track track, boolean enabled) {
        console.audio().setTrackEnabled(track, enabled);
    }

    @Override
    public synchronized void close() {
        stop();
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
            session.console.runFrame();
            int count;
            while ((count = session.console.audio().drainSamples(session.pcm)) > 0) {
                session.playback.write(session.pcm, count);
            }

            session.frames++;
            long now = System.nanoTime();
            long elapsed = now - session.fpsStart;
            if (elapsed >= NANOS_PER_SECOND) {
                session.fps = (int) Math.round(session.frames * (double) NANOS_PER_SECOND / elapsed);
                session.frames = 0;
                session.fpsStart = now;
            }
            if (!session.paintPending) {
                session.paintPending = true;
                SwingUtilities.invokeLater(() -> present(session));
            }

            long period = session.framePeriod;
            session.nextFrame += period + session.playback.clockCorrection(period);
            // Keep small catch-ups bounded after the VM or OS stalls.
            if (session.nextFrame < now - period) {
                session.nextFrame = now;
            }
            schedule(session, Math.max(0, session.nextFrame - System.nanoTime()));
        } catch (RuntimeException e) {
            stop();
            SwingUtilities.invokeLater(() -> onError.accept(e));
        }
    }

    private synchronized void present(Session session) {
        session.paintPending = false;
        if (current == session) {
            presentFrame.accept(session.console, session.fps);
        }
    }

    private static final class Session {
        private final Console console;
        private final AudioOutput.Playback playback;
        private final long framePeriod;
        private final short[] pcm = new short[4096];
        private long nextFrame = System.nanoTime();
        private long fpsStart = nextFrame;
        private int frames;
        private int fps;
        private boolean paintPending;

        private Session(Console console, AudioOutput.Playback playback) {
            this.console = console;
            this.playback = playback;
            framePeriod = Math.round(NANOS_PER_SECOND / console.frameRate());
        }
    }
}
