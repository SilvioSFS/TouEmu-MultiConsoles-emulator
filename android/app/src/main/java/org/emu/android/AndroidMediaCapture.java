// SPDX-License-Identifier: MIT
package org.emu.android;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Pure-Java asynchronous WAV (PCM16) and uncompressed BGR24 AVI media recorder for Android,
 * matching desktop MediaCapture without java.awt dependencies.
 */
final class AndroidMediaCapture {
    enum Kind {
        AUDIO("wav"),
        VIDEO("avi");

        final String extension;
        Kind(String extension) { this.extension = extension; }
    }

    private static final long FILE_LIMIT = 1_900_000_000L;
    private final Kind kind;
    private final Path result;
    private final Path temporary;
    private final WriterFile writer;
    private final ArrayBlockingQueue<Object> pending = new ArrayBlockingQueue<>(120);
    private final Consumer<String> completion;
    private volatile boolean closing;
    private volatile String warning;

    static AndroidMediaCapture startAudio(Path output, int sampleRate, int channels,
                                          Consumer<String> completion) throws IOException {
        return new AndroidMediaCapture(Kind.AUDIO, output, sampleRate, channels, 0, 0, 0, completion);
    }

    static AndroidMediaCapture startVideo(Path output, int width, int height, double frameRate,
                                          Consumer<String> completion) throws IOException {
        return new AndroidMediaCapture(Kind.VIDEO, output, 0, 0, width, height, frameRate, completion);
    }

    private AndroidMediaCapture(Kind kind, Path output, int sampleRate, int channels,
                                int width, int height, double frameRate, Consumer<String> completion) throws IOException {
        this.kind = kind;
        this.result = output.toAbsolutePath();
        this.completion = completion;
        Files.createDirectories(this.result.getParent());
        this.temporary = Files.createTempFile(this.result.getParent(), ".touemu-rec-", ".tmp");
        RandomAccessFile out = null;
        try {
            out = new RandomAccessFile(temporary.toFile(), "rw");
            writer = kind == Kind.AUDIO
                    ? new WaveWriter(out, sampleRate, channels)
                    : new AviWriter(out, width, height, frameRate);
        } catch (IOException | RuntimeException e) {
            if (out != null) out.close();
            Files.deleteIfExists(temporary);
            throw e;
        }
        Thread thread = new Thread(this::run, "TouEmu-Android-Capture");
        thread.setDaemon(true);
        thread.start();
    }

    Kind kind() { return kind; }
    Path output() { return result; }

    void offerVideo(int[] pixels, int width, int height) {
        if (kind == Kind.VIDEO && !closing && pixels != null && pixels.length >= width * height) {
            int[] copy = new int[width * height];
            System.arraycopy(pixels, 0, copy, 0, copy.length);
            offer(copy);
        }
    }

    void offerAudio(short[] pcm, int count) {
        if (kind == Kind.AUDIO && !closing && count > 0) {
            byte[] bytes = new byte[count * 2];
            for (int i = 0; i < count; i++) {
                bytes[i * 2] = (byte) pcm[i];
                bytes[i * 2 + 1] = (byte) (pcm[i] >>> 8);
            }
            offer(bytes);
        }
    }

    private synchronized void offer(Object item) {
        if (!closing && !pending.offer(item)) {
            warning = "A gravação foi encerrada porque a fila de escrita ficou cheia.";
            closing = true;
        }
    }

    synchronized void finish() {
        closing = true;
    }

    private void run() {
        String error = null;
        try {
            try (RandomAccessFile out = writer.out) {
                while (!closing || !pending.isEmpty()) {
                    Object item = pending.poll(75, TimeUnit.MILLISECONDS);
                    if (item != null) {
                        if (out.getFilePointer() + writer.reserve() >= FILE_LIMIT) {
                            warning = "A gravação atingiu o limite de tamanho.";
                            break;
                        }
                        writer.append(item);
                    }
                }
                writer.complete();
            }
            Files.move(temporary, result, StandardCopyOption.REPLACE_EXISTING);
            error = warning;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            error = "Gravação interrompida.";
        } catch (IOException | RuntimeException e) {
            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) { }
            if (completion != null) completion.accept(error);
        }
    }

    private abstract static class WriterFile {
        final RandomAccessFile out;
        WriterFile(RandomAccessFile out) { this.out = out; }
        abstract void append(Object data) throws IOException;
        abstract long reserve();
        abstract void complete() throws IOException;

        static void tag(RandomAccessFile out, String fourCc) throws IOException {
            out.write(fourCc.getBytes(StandardCharsets.US_ASCII));
        }

        static void le32(RandomAccessFile out, int value) throws IOException {
            out.write(value & 255);
            out.write((value >>> 8) & 255);
            out.write((value >>> 16) & 255);
            out.write((value >>> 24) & 255);
        }

        static void le16(RandomAccessFile out, int value) throws IOException {
            out.write(value & 255);
            out.write((value >>> 8) & 255);
        }
    }

    private static final class WaveWriter extends WriterFile {
        private int dataBytes;

        WaveWriter(RandomAccessFile out, int sampleRate, int channels) throws IOException {
            super(out);
            tag(out, "RIFF");
            le32(out, 36);
            tag(out, "WAVE");
            tag(out, "fmt ");
            le32(out, 16);
            le16(out, 1); // PCM
            le16(out, channels);
            le32(out, sampleRate);
            le32(out, sampleRate * channels * 2);
            le16(out, channels * 2);
            le16(out, 16);
            tag(out, "data");
            le32(out, 0);
        }

        @Override void append(Object data) throws IOException {
            byte[] bytes = (byte[]) data;
            out.write(bytes);
            dataBytes += bytes.length;
        }

        @Override long reserve() { return 65536; }

        @Override void complete() throws IOException {
            out.seek(4);
            le32(out, 36 + dataBytes);
            out.seek(40);
            le32(out, dataBytes);
        }
    }

    private static final class AviWriter extends WriterFile {
        private final int width;
        private final int height;
        private final int stride;
        private final int frameBytes;
        private final byte[] bgrRow;
        private final long moviListSizePos;
        private final long avihFramesPos;
        private final long strhFramesPos;
        private int frames;

        AviWriter(RandomAccessFile out, int width, int height, double frameRate) throws IOException {
            super(out);
            this.width = width;
            this.height = height;
            this.stride = ((width * 3) + 3) & ~3;
            this.frameBytes = stride * height;
            this.bgrRow = new byte[stride];
            int microSecPerFrame = (int) Math.round(1_000_000.0 / Math.max(1.0, frameRate));
            int rate = (int) Math.round(Math.max(1.0, frameRate) * 1000.0);

            tag(out, "RIFF"); le32(out, 0); tag(out, "AVI ");
            tag(out, "LIST"); le32(out, 192); tag(out, "hdrl");
            tag(out, "avih"); le32(out, 56);
            le32(out, microSecPerFrame);
            le32(out, frameBytes * 60);
            le32(out, 0);
            le32(out, 0);
            avihFramesPos = out.getFilePointer();
            le32(out, 0); // totalFrames
            le32(out, 0);
            le32(out, 1); // streams
            le32(out, frameBytes);
            le32(out, width);
            le32(out, height);
            for (int i = 0; i < 4; i++) le32(out, 0);

            tag(out, "LIST"); le32(out, 116); tag(out, "strl");
            tag(out, "strh"); le32(out, 56);
            tag(out, "vids"); tag(out, "DIB ");
            le32(out, 0); le16(out, 0); le16(out, 0); le32(out, 0);
            le32(out, 1000); le32(out, rate); le32(out, 0);
            strhFramesPos = out.getFilePointer();
            le32(out, 0); // length
            le32(out, frameBytes); le32(out, -1); le32(out, 0);
            le16(out, 0); le16(out, 0); le16(out, width); le16(out, height);

            tag(out, "strf"); le32(out, 40);
            le32(out, 40); le32(out, width); le32(out, height);
            le16(out, 1); le16(out, 24); le32(out, 0);
            le32(out, frameBytes); le32(out, 0); le32(out, 0); le32(out, 0); le32(out, 0);

            tag(out, "LIST");
            moviListSizePos = out.getFilePointer();
            le32(out, 4);
            tag(out, "movi");
        }

        @Override void append(Object data) throws IOException {
            int[] pixels = (int[]) data;
            tag(out, "00db");
            le32(out, frameBytes);
            // Bottom-up BGR24 DIB rows for standard AVI compatibility.
            for (int y = height - 1; y >= 0; y--) {
                int rowOff = y * width;
                int dst = 0;
                for (int x = 0; x < width; x++) {
                    int argb = pixels[rowOff + x];
                    bgrRow[dst++] = (byte) (argb & 255);
                    bgrRow[dst++] = (byte) ((argb >>> 8) & 255);
                    bgrRow[dst++] = (byte) ((argb >>> 16) & 255);
                }
                while (dst < stride) bgrRow[dst++] = 0;
                out.write(bgrRow);
            }
            frames++;
        }

        @Override long reserve() { return frameBytes + 16L; }

        @Override void complete() throws IOException {
            long end = out.length();
            out.seek(4); le32(out, (int) (end - 8));
            out.seek(avihFramesPos); le32(out, frames);
            out.seek(strhFramesPos); le32(out, frames);
            out.seek(moviListSizePos); le32(out, (int) (end - moviListSizePos - 4));
        }
    }
}
