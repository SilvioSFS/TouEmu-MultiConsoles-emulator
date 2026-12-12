package org.example.touemu.ui;

import org.example.touemu.core.Console;
import org.example.touemu.core.Video;

import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class MediaCapture {
    enum Kind {
        AUDIO("wav"), VIDEO("avi");

        final String extension;

        Kind(String extension) {
            this.extension = extension;
        }
    }

    private static final long FILE_LIMIT = 1_900_000_000L;
    private final Kind kind;
    private final Path result;
    private final Path temporary;
    private final boolean overwrite;
    private final MediaFile file;
    private final ArrayBlockingQueue<Object> pending = new ArrayBlockingQueue<>(120);
    private final Consumer<String> completion;
    private volatile boolean closing;
    private volatile String warning;

    MediaCapture(Kind kind, Path result, boolean overwrite, Console console, Consumer<String> completion) throws IOException {
        this(kind, result, overwrite, console, console.frameRate(), completion);
    }

    MediaCapture(Kind kind, Path result, boolean overwrite, Console console, double frameRate,
                 Consumer<String> completion) throws IOException {
        this.kind = kind;
        this.result = result.toAbsolutePath();
        this.overwrite = overwrite;
        this.completion = completion;
        temporary = Files.createTempFile(this.result.getParent(), ".touemu-recording-", ".tmp");
        RandomAccessFile out = null;
        try {
            out = new RandomAccessFile(temporary.toFile(), "rw");
            file = kind == Kind.AUDIO ? new Wave(out, console.audio().sampleRate(), console.audio().channels())
                    : new Avi(out, console.video().width(), console.video().height(), frameRate);
        } catch (IOException | RuntimeException e) {
            if (out != null) {
                out.close();
            }
            Files.deleteIfExists(temporary);
            throw e;
        }
        new Thread(this::record, "TouEmu gravação").start();
    }

    void video(Video video) {
        if (kind == Kind.VIDEO && !closing) {
            int[] pixels = new int[video.width() * video.height()];
            video.copyArgbTo(pixels);
            offer(pixels);
        }
    }

    void audio(short[] pcm, int count) {
        if (kind == Kind.AUDIO && !closing) {
            byte[] bytes = new byte[2 * count];
            for (int i = 0; i < count; i++) {
                bytes[2 * i] = (byte) pcm[i];
                bytes[2 * i + 1] = (byte) (pcm[i] >>> 8);
            }
            offer(bytes);
        }
    }

    private synchronized void offer(Object data) {
        if (!closing && !pending.offer(data)) {
            warning = "A gravação foi encerrada porque a fila de escrita ficou cheia.";
            closing = true;
        }
    }

    synchronized void finish() {
        closing = true;
    }

    private void record() {
        String error = null;
        try {
            try (RandomAccessFile out = file.out) {
                while (!closing || !pending.isEmpty()) {
                    Object data = pending.poll(75, TimeUnit.MILLISECONDS);
                    if (data != null) {
                        if (out.getFilePointer() + file.reserve() >= FILE_LIMIT) {
                            warning = "A gravação atingiu o limite de tamanho.";
                            break;
                        }
                        file.append(data);
                    }
                }
                file.complete();
            }
            if (overwrite) {
                Files.move(temporary, result, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.move(temporary, result);
            }
            error = warning;
        } catch (IOException | RuntimeException e) {
            error = "Não foi possível gravar " + result.getFileName() + ". " + e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            error = "A gravação foi interrompida.";
        } finally {
            closing = true;
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException e) {
                if (error == null) {
                    error = e.getMessage();
                }
            }
            String message = error;
            SwingUtilities.invokeLater(() -> completion.accept(message));
        }
    }

    private abstract static class MediaFile {
        final RandomAccessFile out;

        MediaFile(RandomAccessFile out) {
            this.out = out;
        }

        abstract void append(Object data) throws IOException;
        abstract void complete() throws IOException;

        long reserve() {
            return 1024 * 1024;
        }

        void tag(String fourcc) throws IOException {
            out.writeBytes(fourcc);
        }

        void word(int value) throws IOException {
            out.write(value);
            out.write(value >>> 8);
        }

        void dword(long value) throws IOException {
            word((int) value);
            word((int) (value >>> 16));
        }

        long placeholder() throws IOException {
            long offset = out.getFilePointer();
            dword(0);
            return offset;
        }

        void patch(long offset, long value) throws IOException {
            long end = out.getFilePointer();
            out.seek(offset);
            dword(value);
            out.seek(end);
        }

        void closeChunk(long size) throws IOException {
            patch(size, out.getFilePointer() - size - 4);
        }
    }

    private static final class Wave extends MediaFile {
        private final long riffSize;
        private final long dataSize;

        Wave(RandomAccessFile out, int rate, int channels) throws IOException {
            super(out);
            tag("RIFF");
            riffSize = placeholder();
            tag("WAVE");
            tag("fmt ");
            dword(16);
            word(1);
            word(channels);
            dword(rate);
            dword(rate * channels * 2L);
            word(channels * 2);
            word(16);
            tag("data");
            dataSize = placeholder();
        }

        @Override
        void append(Object data) throws IOException {
            out.write((byte[]) data);
        }

        @Override
        void complete() throws IOException {
            closeChunk(dataSize);
            closeChunk(riffSize);
        }
    }

    private static final class Avi extends MediaFile {
        private record Index(int start, int size) { }

        private final long riffSize;
        private final long totalFrames;
        private final long streamLength;
        private final long movieSize;
        private final BufferedImage frame;
        private final List<Index> index = new ArrayList<>();
        private final ByteArrayOutputStream jpeg = new ByteArrayOutputStream();

        Avi(RandomAccessFile out, int width, int height, double fps) throws IOException {
            super(out);
            frame = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            tag("RIFF");
            riffSize = placeholder();
            tag("AVI ");
            tag("LIST");
            long headers = placeholder();
            tag("hdrl");
            tag("avih");
            dword(56);
            dword(Math.round(1_000_000 / fps));
            dword(0);
            dword(0);
            dword(0x10);
            totalFrames = placeholder();
            dword(0);
            dword(1);
            dword(0);
            dword(width);
            dword(height);
            for (int i = 0; i < 4; i++) {
                dword(0);
            }
            tag("LIST");
            long stream = placeholder();
            tag("strl");
            tag("strh");
            dword(56);
            tag("vids");
            tag("MJPG");
            dword(0);
            dword(0);
            dword(0);
            dword(1_000);
            dword(Math.round(fps * 1_000));
            dword(0);
            streamLength = placeholder();
            dword(0);
            dword(-1);
            dword(0);
            word(0);
            word(0);
            word(width);
            word(height);
            tag("strf");
            dword(40);
            dword(40);
            dword(width);
            dword(height);
            word(1);
            word(24);
            tag("MJPG");
            dword(width * height * 3L);
            for (int i = 0; i < 4; i++) {
                dword(0);
            }
            closeChunk(stream);
            closeChunk(headers);
            tag("LIST");
            movieSize = placeholder();
            tag("movi");
        }

        @Override
        long reserve() {
            return super.reserve() + 16L * index.size();
        }

        @Override
        void append(Object data) throws IOException {
            int width = frame.getWidth();
            frame.setRGB(0, 0, width, frame.getHeight(), (int[]) data, 0, width);
            jpeg.reset();
            if (!ImageIO.write(frame, "jpeg", jpeg)) {
                throw new IOException("Codificador JPEG indisponível.");
            }
            int size = jpeg.size();
            int offset = (int) (out.getFilePointer() - movieSize - 4);
            tag("00dc");
            dword(size);
            out.write(jpeg.toByteArray());
            if ((size & 1) != 0) {
                out.write(0);
            }
            index.add(new Index(offset, size));
        }

        @Override
        void complete() throws IOException {
            closeChunk(movieSize);
            tag("idx1");
            dword(index.size() * 16L);
            for (Index entry : index) {
                tag("00dc");
                dword(0x10);
                dword(entry.start());
                dword(entry.size());
            }
            patch(totalFrames, index.size());
            patch(streamLength, index.size());
            closeChunk(riffSize);
        }
    }
}
