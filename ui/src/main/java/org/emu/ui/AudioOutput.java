// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.AudioResampler;
import org.emu.core.CoreThreadPolicy;
import org.emu.core.DynamicRateControl;

import javax.sound.sampled.AudioFormat;
import javax.swing.SwingUtilities;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class AudioOutput implements AutoCloseable {
    private static final int STEREO_FRAME_BYTES = 4;
    private final Consumer<String> onError;
    private final Thread worker;
    private volatile Playback requested;
    private volatile boolean closed;
    private volatile double gain = 1.0;
    private volatile String lastErrorSummary = "";

    AudioOutput(Consumer<String> onError) {
        this.onError = onError;
        this.worker = new Thread(this::run, "TouEmu áudio");
        this.worker.setDaemon(true);
        CoreThreadPolicy.applyAudioPriority(this.worker);
        this.worker.start();
    }

    /** Lock-free state summary safe to invoke from the watchdog thread without contending on monitors. */
    String stateSummary() {
        Playback pb = requested;
        if (pb == null) {
            return String.format(java.util.Locale.ROOT,
                    "thread=%s(%s), estado=PARADO, gain=%.2f%s",
                    worker.getName(), worker.getState(), gain,
                    lastErrorSummary.isEmpty() ? "" : (", err=" + lastErrorSummary));
        }
        return String.format(java.util.Locale.ROOT,
                "thread=%s(%s), ativo=%s, falhou=%s, %dHz/%dch, fila=%d quadros, underruns=%d, drc=%.4f, gain=%.2f%s",
                worker.getName(), worker.getState(), pb.deviceActive, pb.deviceFailed,
                pb.sampleRate, pb.channels, pb.ring.availableFrames(), pb.underrunCount(),
                pb.currentRateRatio(), gain,
                lastErrorSummary.isEmpty() ? "" : (", err=" + lastErrorSummary));
    }

    synchronized Playback start(int sampleRate, int channels) {
        Playback playback = new Playback(sampleRate, channels);
        requested = playback;
        notifyAll();
        return playback;
    }

    synchronized void stop() {
        requested = null;
        notifyAll();
    }

    void setGain(double gain) {
        this.gain = gain;
    }

    @Override
    public synchronized void close() {
        closed = true;
        stop();
    }

    private synchronized Playback awaitPlayback(Playback previous) throws InterruptedException {
        while (!closed && (requested == null || requested == previous)) {
            wait();
        }
        return requested;
    }

    private void run() {
        Playback playback = null;
        try {
            while ((playback = awaitPlayback(playback)) != null) {
                try {
                    play(playback);
                } catch (LineUnavailableException | RuntimeException | Error e) {
                    Playback failed = playback;
                    failed.deviceFailed = true;
                    lastErrorSummary = e.getClass().getSimpleName() + ": " + e.getMessage();
                    SwingUtilities.invokeLater(() -> {
                        if (requested == failed) {
                            onError.accept("Saída de áudio indisponível em " + failed.sampleRate + " Hz. "
                                    + "Confira o dispositivo ou experimente outra taxa.");
                        }
                    });
                } finally {
                    playback.deviceActive = false;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void play(Playback playback) throws LineUnavailableException, InterruptedException {
        int rate = playback.sampleRate;
        AudioFormat format = new AudioFormat(rate, 16, 2, true, false);
        try (SourceDataLine line = AudioSystem.getSourceDataLine(format)) {
            line.open(format, rate / 32 * STEREO_FRAME_BYTES);
            int capacityFrames = line.getBufferSize() / STEREO_FRAME_BYTES;
            int blockFrames = Math.min(rate / 200, Math.max(1, capacityFrames / 2));
            int queueLimit = Math.min(capacityFrames, rate / 32) * STEREO_FRAME_BYTES;
            int inCapFrames = blockFrames * 2 + 8;
            short[] stageIn = new short[inCapFrames * playback.channels];
            short[] pull = new short[inCapFrames * playback.channels];
            int stagedFrames = 0;
            short[] resampled = new short[blockFrames * 2];
            byte[] bytes = new byte[blockFrames * STEREO_FRAME_BYTES];
            PcmMixer mixer = new PcmMixer(2, blockFrames);
            AudioResampler resampler = new AudioResampler();
            DynamicRateControl drc = playback.drc;
            drc.reset();
            PcmRingBuffer ring = playback.ring;
            long dropped = ring.droppedSamples();
            boolean priming = true;
            boolean recoveringUnderrun = false;
            line.start();
            playback.deviceActive = true;

            while (requested == playback) {
                int availableFrames = ring.availableFrames() + stagedFrames;
                if (priming && availableFrames < playback.startFrames) {
                    Thread.sleep(1);
                    continue;
                }
                int queuedBytes = line.getBufferSize() - line.available();
                if (queuedBytes + bytes.length > queueLimit
                        || (availableFrames < blockFrames && queuedBytes > bytes.length)) {
                    Thread.sleep(1);
                    continue;
                }

                // Top up staging buffer from ring (zero allocations)
                int freeFrames = inCapFrames - stagedFrames;
                if (freeFrames > 0) {
                    int readSamples = ring.readFrames(pull, freeFrames);
                    int readFrames = readSamples / playback.channels;
                    if (readFrames > 0) {
                        System.arraycopy(pull, 0, stageIn, stagedFrames * playback.channels, readSamples);
                        stagedFrames += readFrames;
                    }
                }

                long droppedNow = ring.droppedSamples();
                if (droppedNow != dropped) {
                    drc.recordOverrun();
                    resampler.reset();
                }

                double ratio = drc.update(ring.availableFrames() + stagedFrames);
                int frames = resampler.resample(stageIn, 0, stagedFrames, playback.channels, ratio, resampled, 0, blockFrames);
                int consumed = resampler.lastInputConsumed();
                if (consumed > 0 && consumed < stagedFrames) {
                    int rem = stagedFrames - consumed;
                    System.arraycopy(stageIn, consumed * playback.channels, stageIn, 0, rem * playback.channels);
                    stagedFrames = rem;
                } else if (consumed >= stagedFrames) {
                    stagedFrames = 0;
                }

                if (frames < blockFrames) {
                    drc.recordUnderrun();
                }
                boolean discontinuity = (droppedNow != dropped) || recoveringUnderrun;
                mixer.render(resampled, frames, gain, discontinuity, bytes);
                line.write(bytes, 0, bytes.length);
                dropped = droppedNow;
                recoveringUnderrun = frames < blockFrames;
                priming = recoveringUnderrun;
            }
            finish(line, mixer, bytes);
        }
    }

    private static void finish(SourceDataLine line, PcmMixer mixer, byte[] bytes) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(55);
        while (line.available() < bytes.length && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        if (line.available() >= bytes.length) {
            mixer.render(null, 0, 0, false, bytes);
            line.write(bytes, 0, bytes.length);
        }
        while (line.available() < line.getBufferSize() && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        line.stop();
        line.flush();
    }

    static final class Playback {
        private final int sampleRate;
        private final int channels;
        private final int startFrames;
        private final PcmRingBuffer ring;
        private final DynamicRateControl drc;
        private volatile boolean deviceActive;
        private volatile boolean deviceFailed;

        private Playback(int sampleRate, int channels) {
            this.sampleRate = sampleRate;
            this.channels = channels;
            startFrames = sampleRate / 24; // ~42 ms cutscene-resilient cushion absorbing frame spikes
            int ringCap = sampleRate / 5;  // ~200 ms ring capacity for smooth Dynamic Rate Control
            ring = new PcmRingBuffer(ringCap, channels);
            drc = new DynamicRateControl(ringCap, startFrames);
        }

        long underrunCount() {
            return drc.underrunCount();
        }

        double currentRateRatio() {
            return drc.currentRatio();
        }

        void write(short[] samples, int count) {
            ring.write(samples, count);
        }

        void discardQueuedSamples() {
            ring.clear();
        }

        boolean failed() {
            return deviceFailed;
        }

        long clockCorrection(long framePeriod) {
            if (!deviceActive) {
                return 0;
            }
            // Correct long-term device clock drift without using a blocking device write as the emulation clock.
            long error = ring.availableFrames() - startFrames;
            long correction = error * TimeUnit.SECONDS.toNanos(1) / sampleRate / 32;
            long limit = framePeriod / 100;
            return Math.max(-limit, Math.min(limit, correction));
        }
    }

    static final class PcmMixer {
        private final int channels;
        private final int blockFrames;
        private double previousGain;
        private int lastLeft;
        private int lastRight;

        PcmMixer(int channels, int blockFrames) {
            this.channels = channels;
            this.blockFrames = blockFrames;
        }

        void render(short[] pcm, int frames, double gain, boolean discontinuity, byte[] bytes) {
            int fromLeft = lastLeft;
            int fromRight = lastRight;
            for (int frame = 0; frame < frames; frame++) {
                double mix = (frame + 1.0) / frames;
                double volume = previousGain + (gain - previousGain) * mix;
                int sample = frame * channels;
                int left = (int) Math.round(pcm[sample] * volume);
                int right = (int) Math.round(pcm[sample + channels - 1] * volume);
                if (discontinuity) {
                    left = (int) Math.round(fromLeft + (left - fromLeft) * mix);
                    right = (int) Math.round(fromRight + (right - fromRight) * mix);
                }
                writeFrame(bytes, frame, left, right);
            }
            previousGain = gain;
            fromLeft = lastLeft;
            fromRight = lastRight;
            for (int frame = frames; frame < blockFrames; frame++) {
                double fade = (blockFrames - frame - 1.0) / (blockFrames - frames);
                writeFrame(bytes, frame, (int) Math.round(fromLeft * fade), (int) Math.round(fromRight * fade));
                previousGain = 0;
            }
        }

        private void writeFrame(byte[] bytes, int frame, int left, int right) {
            int offset = frame * STEREO_FRAME_BYTES;
            bytes[offset] = (byte) left;
            bytes[offset + 1] = (byte) (left >> 8);
            bytes[offset + 2] = (byte) right;
            bytes[offset + 3] = (byte) (right >> 8);
            lastLeft = left;
            lastRight = right;
        }
    }
}
