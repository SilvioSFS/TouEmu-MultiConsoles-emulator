package org.example.touemu.android;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Log;

import org.example.touemu.core.Console;
import org.example.touemu.core.Input;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gba.GbaConsole;
import org.example.touemu.gbc.GbcConsole;
import org.example.touemu.nes.NesConsole;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

final class GameSession {
    interface Listener {
        void chooseEntry(List<String> entries);
        void opened(String title);
        void failed(String error);
        void audioUnavailable();
    }

    private static final long FILE_LIMIT = 128L * 1024 * 1024;
    private static final Input.Button[] BUTTONS = Input.Button.values();
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1);
    private final GameSurface surface;
    private final ContentResolver resolver;
    private final Path cache;
    private final Listener listener;
    private final Rect destination = new Rect();
    private final short[] pcm = new short[4096];
    private final short[] queuedPcm = new short[8192];
    private int queuedSamples;
    private volatile int buttons;
    private volatile boolean resumed;
    private Console console;
    private Path pendingFile;
    private String title;
    private Bitmap bitmap;
    private int[] pixels;
    private AudioTrack audio;
    private boolean audioFailed;
    private long deadline;
    private ScheduledFuture<?> scheduledFrame;

    GameSession(GameSurface surface, ContentResolver resolver, Path cache, Listener listener) {
        this.surface = surface;
        this.resolver = resolver;
        this.cache = cache;
        this.listener = listener;
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        worker.setRemoveOnCancelPolicy(true);
    }

    void buttons(int mask) {
        buttons = mask;
    }

    void playing(boolean active) {
        resumed = active;
        worker.execute(() -> {
            if (!resumed) {
                cancelFrame();
                if (audio != null) {
                    audio.pause();
                    audio.flush();
                    queuedSamples = 0;
                }
            }
            deadline = 0;
            scheduleFrame(0);
        });
    }

    void open(Uri uri) {
        worker.execute(() -> {
            try {
                title = documentName(uri);
                String extension = extension(title);
                if (!List.of(".gba", ".gb", ".gbc", ".nes", ".zip").contains(extension)) {
                    throw new IOException("Escolha um arquivo .gba, .gb, .gbc, .nes ou .zip.");
                }

                pendingFile = Files.createTempFile(cache, "rom-", extension);
                copyDocument(uri, pendingFile);
                if (RomLoader.isZip(pendingFile)) {
                    List<String> entries = RomLoader.listZipEntries(pendingFile);
                    if (entries.size() > 1) {
                        listener.chooseEntry(entries);
                        return;
                    }
                    load(entries.get(0));
                } else {
                    load(null);
                }
            } catch (IOException | RuntimeException | LinkageError e) {
                discardFile();
                listener.failed(errorMessage(e));
            }
        });
    }

    void selectEntry(String entry) {
        worker.execute(() -> {
            if (entry == null) {
                discardFile();
                return;
            }
            try {
                load(entry);
            } catch (IOException | RuntimeException | LinkageError e) {
                listener.failed(errorMessage(e));
            }
        });
    }

    private void load(String entry) throws IOException {
        try {
            RomImage rom = entry == null ? RomLoader.load(pendingFile) : RomLoader.loadZipEntry(pendingFile, entry);
            Console next = switch (rom.type()) {
                case GBA -> new GbaConsole(rom, null);
                case GBC -> new GbcConsole(rom, null);
                case NES -> new NesConsole(rom);
                case NDS, N64 -> throw new IOException("Este console experimental está disponível apenas para inspeção no desktop.");
            };
            closeGame();
            console = next;
            int width = console.video().width();
            int height = console.video().height();
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            pixels = new int[width * height];
            audioFailed = false;
            deadline = 0;
            listener.opened(entry == null ? title : rom.fileName());
            scheduleFrame(0);
        } finally {
            discardFile();
        }
    }

    private void scheduleFrame(long delay) {
        if (resumed && console != null && scheduledFrame == null) {
            scheduledFrame = worker.schedule(this::tick, delay, TimeUnit.NANOSECONDS);
        }
    }

    private void cancelFrame() {
        if (scheduledFrame != null) {
            scheduledFrame.cancel(false);
            scheduledFrame = null;
        }
    }

    private void tick() {
        scheduledFrame = null;
        if (!resumed || console == null) return;
        try {
            int mask = buttons;
            for (Input.Button button : BUTTONS) {
                console.input().setPressed(button, (mask & (1 << button.ordinal())) != 0);
            }
            console.runFrame();
            playAudio();
            console.video().copyArgbTo(pixels);
            bitmap.setPixels(pixels, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(), bitmap.getHeight());
            surface.drawFrame(bitmap, destination);

            long period = Math.round(1_000_000_000 / console.frameRate());
            long now = System.nanoTime();
            deadline = deadline == 0 || now - deadline > 2 * period ? now + period : deadline + period;
            scheduleFrame(Math.max(0, deadline - now));
        } catch (RuntimeException | LinkageError e) {
            closeGame();
            listener.failed(errorMessage(e));
        }
    }

    private void playAudio() {
        try {
            if (!audioFailed && audio == null) {
                audio = createAudio();
            }
            if (audio != null && audio.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                audio.play();
            }
            int count;
            while ((count = console.audio().drainSamples(pcm)) > 0) {
                if (audio != null) {
                    int discarded = Math.max(0, queuedSamples + count - queuedPcm.length);
                    if (discarded > 0) {
                        queuedSamples -= discarded;
                        System.arraycopy(queuedPcm, discarded, queuedPcm, 0, queuedSamples);
                    }
                    System.arraycopy(pcm, 0, queuedPcm, queuedSamples, count);
                    queuedSamples += count;
                }
            }
            if (audio != null && queuedSamples > 0) {
                int written = audio.write(queuedPcm, 0, queuedSamples, AudioTrack.WRITE_NON_BLOCKING);
                if (written < 0) throw new IllegalStateException("Falha no AudioTrack");
                queuedSamples -= written;
                System.arraycopy(queuedPcm, written, queuedPcm, 0, queuedSamples);
            }
        } catch (RuntimeException e) {
            releaseAudio();
            audioFailed = true;
            Log.w("TouEmu", "Falha na reprodução de áudio", e);
            listener.audioUnavailable();
        }
    }

    private AudioTrack createAudio() {
        int rate = console.audio().sampleRate();
        int channels = console.audio().channels();
        int channelMask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        int size = AudioTrack.getMinBufferSize(rate, channelMask, AudioFormat.ENCODING_PCM_16BIT);
        var format = new AudioFormat.Builder().setSampleRate(rate).setChannelMask(channelMask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build();
        return new AudioTrack.Builder().setAudioFormat(format).setTransferMode(AudioTrack.MODE_STREAM)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setBufferSizeInBytes(Math.max(size, rate * channels * Short.BYTES / 12)).build();
    }

    private String documentName(Uri uri) throws IOException {
        try (var cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && cursor.getString(0) != null) {
                return cursor.getString(0);
            }
        }
        if (uri.getLastPathSegment() == null) throw new IOException("Arquivo sem nome.");
        return uri.getLastPathSegment();
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot).toLowerCase(Locale.ROOT);
    }

    private void copyDocument(Uri uri, Path path) throws IOException {
        try (var input = resolver.openInputStream(uri); var output = Files.newOutputStream(path)) {
            if (input == null) throw new IOException("Não foi possível abrir o arquivo selecionado.");
            byte[] buffer = new byte[64 * 1024];
            long total = 0;
            for (int count; (count = input.read(buffer)) != -1; ) {
                total += count;
                if (total > FILE_LIMIT) throw new IOException("O arquivo excede 128 MiB.");
                output.write(buffer, 0, count);
            }
        }
    }

    private void discardFile() {
        if (pendingFile == null) return;
        try {
            Files.deleteIfExists(pendingFile);
        } catch (IOException e) {
            Log.w("TouEmu", "Falha ao limpar ROM temporária", e);
        } finally {
            pendingFile = null;
        }
    }

    private void releaseAudio() {
        queuedSamples = 0;
        if (audio != null) {
            audio.release();
            audio = null;
        }
    }

    private void closeGame() {
        cancelFrame();
        releaseAudio();
        if (console != null) {
            console.close();
            console = null;
            bitmap = null;
            pixels = null;
        }
    }

    private static String errorMessage(Throwable error) {
        Log.w("TouEmu", "Falha na sessão", error);
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }

    void close() {
        resumed = false;
        worker.execute(() -> {
            closeGame();
            discardFile();
            worker.shutdown();
        });
    }
}
