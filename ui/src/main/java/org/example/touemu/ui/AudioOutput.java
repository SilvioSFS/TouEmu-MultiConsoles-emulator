package org.example.touemu.ui;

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
    private volatile Playback requested;
    private volatile boolean closed;
    private volatile double gain = 1.0;

    AudioOutput(Consumer<String> onError) {
        this.onError = onError;
        Thread worker = new Thread(this::run, "TouEmu áudio");
        worker.setDaemon(true);
        worker.start();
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
                } catch (LineUnavailableException | RuntimeException e) {
                    Playback failed = playback;
                    failed.deviceFailed = true;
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
            int queueLimit = Math.min(capacityFrames, rate / 40) * STEREO_FRAME_BYTES;
            short[] pcm = new short[blockFrames * playback.channels];
            byte[] bytes = new byte[blockFrames * STEREO_FRAME_BYTES];
            PcmMixer mixer = new PcmMixer(playback.channels, blockFrames);
            PcmRingBuffer ring = playback.ring;
            long dropped = ring.droppedSamples();
            boolean priming = true;
            line.start();
            playback.deviceActive = true;

            while (requested == playback) {
                int availableFrames = ring.availableFrames();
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

                int frames = ring.read(pcm) / playback.channels;
                long droppedNow = ring.droppedSamples();
                mixer.render(pcm, frames, gain, droppedNow != dropped, bytes);
                line.write(bytes, 0, bytes.length);
                dropped = droppedNow;
                priming = frames < blockFrames;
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
        private volatile boolean deviceActive;
        private volatile boolean deviceFailed;

        private Playback(int sampleRate, int channels) {
            this.sampleRate = sampleRate;
            this.channels = channels;
            startFrames = sampleRate / 40;
            ring = new PcmRingBuffer(sampleRate / 12, channels);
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
