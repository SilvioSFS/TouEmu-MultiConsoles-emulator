// SPDX-License-Identifier: MIT
package org.emu.android;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Log;

import org.emu.core.Audio;
import org.emu.core.AudioResampler;
import org.emu.core.Console;
import org.emu.core.ConsoleType;
import org.emu.core.DynamicRateControl;
import org.emu.core.ExperimentalConsole;
import org.emu.core.GraphicsQuality;
import org.emu.core.Input;
import org.emu.core.LinkedConsole;
import org.emu.core.MgbaConsole;
import org.emu.core.RomImage;
import org.emu.core.RomLoader;
import org.emu.gba.GbaConsole;
import org.emu.gbc.GbcConsole;
import org.emu.gamecube.GameCubeConsole;
import org.emu.n3ds.N3dsConsole;
import org.emu.n3ds.Pica200Gpu;
import org.emu.n64.N64Console;
import org.emu.n64.N64Controller;
import org.emu.nds.NdsConsole;
import org.emu.nes.NesConsole;

import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Emulation session engine for Android with full desktop feature parity:
 * all 5 consoles, BIOS/firmware, save states (quick + 5 slots + auto), rewind, cheats,
 * speed/turbo, audio volume/mute/rate/tracks, screenshot + WAV/AVI recording, performance mode,
 * 4-player input, local link (GBA/GBC/DS), experimental TCP netplay and rumble notifications.
 */
final class GameSession {
    interface Listener {
        void chooseEntry(List<String> entries, boolean forLink);
        void opened(String title, ConsoleType type, boolean linked);
        void failed(String error);
        void notice(String message);
        void saveFailed(String error);
        void audioUnavailable();
        void rumbleChanged(boolean active);
        void stateChanged();
    }

    private static final long FILE_LIMIT = 128L * 1024 * 1024;
    private static final Input.Button[] BUTTONS = Input.Button.values();
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT);

    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1);
    private final GameSurface surface;
    private final ContentResolver resolver;
    private final Path cache;
    private final Path files;
    private final Listener listener;
    final AndroidSettings settings;
    final AndroidStateStore states;
    final AndroidLibrary library;
    final AndroidBiosManager bios;
    private final AndroidCheats cheats = new AndroidCheats();
    private final AndroidRewind rewind;

    private final Rect destination = new Rect();
    private final short[] pcm = new short[4096];
    private final short[] queuedPcm = new short[8192];
    private int queuedSamples;

    private final int[] playerButtons = new int[4];
    private final Preview.Point[] playerSticks = {
            Preview.Point.CENTER, Preview.Point.CENTER, Preview.Point.CENTER, Preview.Point.CENTER
    };
    private final Preview.Point[] playerCSticks = {
            Preview.Point.CENTER, Preview.Point.CENTER, Preview.Point.CENTER, Preview.Point.CENTER
    };
    private final float[] playerLeftTriggers = new float[4];
    private final float[] playerRightTriggers = new float[4];
    private final Preview preview = new Preview();
    private volatile boolean turboA;
    private volatile boolean turboB;
    private volatile boolean userPaused;
    private volatile boolean activityResumed;
    private volatile AndroidSpeed speed = AndroidSpeed.NORMAL;
    private volatile AndroidSpeed fastSpeed = AndroidSpeed.FAST_2;

    private Console console;
    private NdsConsole dsPeer;
    private int[] dsPrimaryPixels;
    private int[] dsPeerPixels;
    private AndroidNetplay netplay;
    private final ServerSocket[] pendingServer = new ServerSocket[1];
    private volatile boolean connectingNetplay;
    private byte[] quickState;
    private byte[] lastBattery;
    private Path pendingFile;
    private boolean pendingForLink;
    private String pendingSource;
    private String title;
    private String activeLibraryId;
    private long playingSinceMillis;
    private Bitmap bitmap;
    private int[] pixels;
    private AudioTrack audio;
    private boolean audioFailed;
    private final AudioResampler audioResampler = new AudioResampler();
    private final DynamicRateControl audioDrc = new DynamicRateControl(8192, 2048);
    private final short[] resampledPcm = new short[8192];
    private boolean lastRumble;
    private AndroidMediaCapture capture;
    private long deadline;
    private int consecutiveSkippedDisplays;
    private int frameCounter;
    private ScheduledFuture<?> scheduledFrame;

    // Performance metrics window
    private long metricsWindowStart;
    private int metricsFrames;
    private long metricsWorkNanos;
    private final java.util.Properties qualityPolicyOverrides;
    private final GraphicsQuality.Governor qualityGovernor = new GraphicsQuality.Governor();
    private volatile GraphicsQuality.Settings activeQuality;
    private long qualityCheckStart;
    private int qualityCheckFrames;

    GameSession(GameSurface surface, ContentResolver resolver, Path cache, Path files, Listener listener) {
        this.surface = surface;
        this.resolver = resolver;
        this.cache = cache;
        this.files = files;
        this.listener = listener;
        this.settings = new AndroidSettings(files.resolve("android.properties"));
        this.states = new AndroidStateStore(files.resolve("games"));
        this.library = new AndroidLibrary(files.resolve("library.properties"));
        this.bios = new AndroidBiosManager(files.resolve("bios"));
        this.rewind = new AndroidRewind(settings.number("rewind.mib", AndroidRewind.DEFAULT_MIB, 0, 64));
        this.qualityPolicyOverrides = GraphicsQuality.loadOverrides(files.resolve("console-quality.properties"));
        this.fastSpeed = settings.option("speed.fast", AndroidSpeed.FAST_2);
        if (!fastSpeed.isFast()) fastSpeed = AndroidSpeed.FAST_2;
        AndroidText.use(settings.text("language", "pt"));
        applyDisplaySettingsToSurface();
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        worker.setRemoveOnCancelPolicy(true);
    }

    void setPlayerButtons(int playerIndex, int mask) {
        if (playerIndex >= 0 && playerIndex < 4) playerButtons[playerIndex] = mask;
    }

    void setPlayerStick(int playerIndex, Preview.Point position) {
        if (playerIndex >= 0 && playerIndex < 4) {
            playerSticks[playerIndex] = position == null ? Preview.Point.CENTER : position;
        }
    }

    void setPlayerAnalogExtras(int playerIndex, Preview.Point cStick, float leftTrigger, float rightTrigger) {
        if (playerIndex >= 0 && playerIndex < 4) {
            playerCSticks[playerIndex] = cStick == null ? Preview.Point.CENTER : cStick;
            playerLeftTriggers[playerIndex] = Math.max(0f, Math.min(1f, leftTrigger));
            playerRightTriggers[playerIndex] = Math.max(0f, Math.min(1f, rightTrigger));
        }
    }

    void setTurbo(boolean a, boolean b) {
        turboA = a;
        turboB = b;
        settings.set("controls.turboA", a);
        settings.set("controls.turboB", b);
    }

    boolean isTurboA() { return turboA; }
    boolean isTurboB() { return turboB; }
    boolean isPaused() { return userPaused; }
    boolean hasConsole() { return console != null; }
    boolean isLinked() { return console instanceof LinkedConsole || dsPeer != null; }
    boolean isNetplayActive() { return netplay != null || connectingNetplay; }
    boolean isRecording() { return capture != null; }
    boolean supportsSnapshots() { return console != null && console.supportsSnapshots() && dsPeer == null && netplay == null; }
    boolean hasQuickState() { return quickState != null; }
    ConsoleType activeType() { return console == null ? null : console.type(); }
    AndroidSpeed currentSpeed() { return speed; }
    AndroidSpeed fastForwardSpeed() { return fastSpeed; }

    String activeTitle() { return title; }

    void playing(boolean active) {
        activityResumed = active;
        worker.execute(() -> {
            if (!active) {
                cancelFrame();
                flushPlaytime();
                trySaveBattery();
                saveAutoStateIfEnabled();
                pauseAudioTrack();
                setRumble(false);
            } else if (!userPaused && console != null) {
                if (playingSinceMillis == 0) playingSinceMillis = System.currentTimeMillis();
            }
            deadline = 0;
            scheduleFrame(0);
        });
    }

    void setPaused(boolean paused) {
        userPaused = paused;
        worker.execute(() -> {
            if (paused) {
                cancelFrame();
                flushPlaytime();
                trySaveBattery();
                pauseAudioTrack();
                setRumble(false);
            } else if (activityResumed && console != null) {
                playingSinceMillis = System.currentTimeMillis();
            }
            deadline = 0;
            scheduleFrame(0);
            listener.stateChanged();
        });
    }

    void reset() {
        worker.execute(() -> {
            if (console == null) return;
            stopRecordingInternal();
            rewind.clear();
            speed = AndroidSpeed.NORMAL;
            userPaused = false;
            setRumble(false);
            console.reset();
            if (dsPeer != null) dsPeer.reset();
            reapplyCheatsSilently();
            renderCurrentFrame(false);
            deadline = 0;
            scheduleFrame(0);
            listener.stateChanged();
        });
    }

    void setSpeed(AndroidSpeed next) {
        worker.execute(() -> {
            if (next == AndroidSpeed.REWIND && !supportsSnapshots()) {
                listener.notice("Rebobinagem indisponível nesta sessão.");
                return;
            }
            speed = next == null ? AndroidSpeed.NORMAL : next;
            if (speed.isFast()) {
                fastSpeed = speed;
                settings.set("speed.fast", fastSpeed);
            }
            deadline = 0;
            listener.stateChanged();
        });
    }

    void toggleFastForward() {
        setSpeed(speed.isFast() ? AndroidSpeed.NORMAL : fastSpeed);
    }

    void setRewinding(boolean active) {
        if (active) {
            if (supportsSnapshots()) {
                speed = AndroidSpeed.REWIND;
                deadline = 0;
            }
        } else if (speed == AndroidSpeed.REWIND) {
            speed = AndroidSpeed.NORMAL;
            deadline = 0;
        }
    }

    void setRewindLimit(int mib) {
        settings.set("rewind.mib", mib);
        worker.execute(() -> rewind.setLimit(mib));
    }

    void open(Uri uri) {
        openUriInternal(uri, false);
    }

    void openLink(Uri uri) {
        openUriInternal(uri, true);
    }

    private void openUriInternal(Uri uri, boolean forLink) {
        worker.execute(() -> {
            try {
                String name = documentName(uri);
                String extension = extension(name);
                if (!RomLoader.extensions().contains(extension)) {
                    throw new IOException("Escolha uma ROM ou ZIP. Extensões aceitas: "
                            + String.join(", ", RomLoader.extensions()));
                }
                pendingFile = Files.createTempFile(cache, "rom-", extension);
                pendingForLink = forLink;
                pendingSource = uri.toString();
                if (!forLink) title = name;
                copyDocument(uri, pendingFile);
                if (RomLoader.isZip(pendingFile)) {
                    List<String> entries = RomLoader.listZipEntries(pendingFile);
                    if (entries.size() > 1) {
                        listener.chooseEntry(entries, forLink);
                        return;
                    }
                    if (forLink) loadLink(entries.get(0));
                    else loadPrimary(entries.get(0), name);
                } else {
                    if (forLink) loadLink(null);
                    else loadPrimary(null, name);
                }
            } catch (IOException | RuntimeException | LinkageError e) {
                discardFile();
                listener.failed(errorMessage(e));
            }
        });
    }

    void openLibraryEntry(AndroidLibrary.Entry entry) {
        worker.execute(() -> {
            if (entry == null) return;
            try {
                String src = entry.source();
                if (src.startsWith("content://") || src.startsWith("file://")) {
                    Uri uri = Uri.parse(src);
                    String ext = extension(entry.name());
                    if (ext.isEmpty()) ext = ".zip";
                    pendingFile = Files.createTempFile(cache, "rom-", ext);
                    pendingForLink = false;
                    pendingSource = src;
                    title = entry.name();
                    copyDocument(uri, pendingFile);
                    loadPrimary(entry.zipEntry(), entry.name());
                } else {
                    Path local = Path.of(src);
                    if (!Files.isRegularFile(local)) {
                        throw new IOException("Arquivo da biblioteca não encontrado. Reabra a ROM pelo seletor.");
                    }
                    pendingFile = Files.createTempFile(cache, "rom-", extension(local.getFileName().toString()));
                    Files.copy(local, pendingFile, StandardCopyOption.REPLACE_EXISTING);
                    pendingForLink = false;
                    pendingSource = src;
                    title = entry.name();
                    loadPrimary(entry.zipEntry(), entry.name());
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
                if (pendingForLink) loadLink(entry);
                else loadPrimary(entry, title);
            } catch (IOException | RuntimeException | LinkageError e) {
                discardFile();
                listener.failed(errorMessage(e));
            }
        });
    }

    private void loadPrimary(String zipEntry, String displayName) throws IOException {
        try {
            RomImage rom = zipEntry == null ? RomLoader.load(pendingFile) : RomLoader.loadZipEntry(pendingFile, zipEntry);
            if (rom.type().experimental() && 2L * rom.size() + (8L << 20) > Runtime.getRuntime().maxMemory()) {
                throw new IOException("Memória insuficiente para emular este cartucho.");
            }
            leaveNetplayInternal();
            stopRecordingInternal();
            flushPlaytime();
            trySaveBattery();
            saveAutoStateIfEnabled();

            Console next = instantiateConsole(rom);
            byte[] battery = loadBatteryIfExperimental(next);
            applyConsoleSettings(next);

            closeGame();
            console = next;
            lastBattery = battery;
            quickState = null;
            rewind.clear();
            cheats.clear();
            userPaused = false;
            speed = AndroidSpeed.NORMAL;
            audioFailed = false;
            deadline = 0;
            consecutiveSkippedDisplays = 0;
            resetMetrics();

            // Cache a private copy of smaller ROMs (<= 32 MiB) so Library/Recents always reopen reliably.
            String savedSource = pendingSource;
            try {
                if (Files.size(pendingFile) <= 32L * 1024 * 1024) {
                    Path romStore = files.resolve("roms");
                    Files.createDirectories(romStore);
                    String ext = extension(pendingFile.getFileName().toString());
                    Path managed = romStore.resolve(AndroidStateStore.identifier(rom) + ext);
                    if (!Files.isRegularFile(managed)) {
                        Files.copy(pendingFile, managed, StandardCopyOption.REPLACE_EXISTING);
                    }
                    savedSource = managed.toAbsolutePath().toString();
                }
            } catch (IOException ignored) { }

            String resolvedName = zipEntry == null ? displayName : rom.fileName();
            title = resolvedName;
            try {
                activeLibraryId = library.recordOpened(rom, resolvedName, savedSource, zipEntry);
            } catch (IOException ignored) {
                activeLibraryId = AndroidStateStore.identifier(rom);
            }
            playingSinceMillis = System.currentTimeMillis();

            // Auto-load saved cheats and auto-state when enabled.
            reapplyCheatsSilently();
            if (settings.flag("auto.state", false) && next.supportsSnapshots() && states.exists(rom, 0)) {
                try {
                    next.restoreState(states.load(rom, 0).data());
                } catch (IOException | RuntimeException ignored) { }
            }

            applyDisplaySettingsToSurface();
            renderCurrentFrame(false);
            listener.opened(resolvedName, rom.type(), false);
            scheduleFrame(0);
        } finally {
            discardFile();
        }
    }

    private void loadLink(String zipEntry) throws IOException {
        try {
            if (console == null) throw new IOException("Abra primeiro o cartucho do jogador 1.");
            RomImage secondRom = zipEntry == null ? RomLoader.load(pendingFile) : RomLoader.loadZipEntry(pendingFile, zipEntry);
            if (secondRom.type() != console.type()) {
                throw new IOException("O segundo cartucho precisa ser do mesmo console (" + console.type() + ").");
            }
            leaveNetplayInternal();
            stopRecordingInternal();
            rewind.clear();
            quickState = null;

            if (console instanceof MgbaConsole firstMgba) {
                Console second = instantiateConsole(secondRom);
                if (!(second instanceof MgbaConsole secondMgba)) {
                    second.close();
                    throw new IOException("Console incompatível com cabo link.");
                }
                LinkedConsole linked = new LinkedConsole(firstMgba, secondMgba);
                console = linked;
                applyConsoleSettings(console);
                releaseAudio();
                listener.opened(title + " + " + secondRom.fileName(), console.type(), true);
                listener.notice("Cabo link local conectado (Jogadores 1 e 2).");
            } else if (console instanceof NdsConsole ds) {
                if (dsPeer != null) {
                    dsPeer.close();
                    dsPeer = null;
                }
                dsPeer = ds.openLocalPeer(secondRom);
                listener.opened(title + " + " + secondRom.fileName(), ConsoleType.NDS, true);
                listener.notice("Comunicação sem fio local do DS conectada (2 telas lado a lado).");
            } else {
                throw new IOException("Cabo link/sem fio local disponível para GBA, GBC e DS.");
            }
            deadline = 0;
            scheduleFrame(0);
        } finally {
            discardFile();
        }
    }

    void disconnectLink() {
        worker.execute(() -> {
            if (console == null) return;
            leaveNetplayInternal();
            if (dsPeer != null) {
                dsPeer.close();
                dsPeer = null;
                listener.opened(title, ConsoleType.NDS, false);
                listener.notice("Conexão local do DS encerrada.");
            } else if (console instanceof LinkedConsole linked) {
                RomImage firstRom = linked.rom();
                try {
                    Console single = instantiateConsole(firstRom);
                    applyConsoleSettings(single);
                    closeGame();
                    console = single;
                    reapplyCheatsSilently();
                    listener.opened(title, single.type(), false);
                    listener.notice("Cabo link encerrado.");
                } catch (IOException e) {
                    listener.failed(errorMessage(e));
                }
            }
            deadline = 0;
            scheduleFrame(0);
        });
    }

    void setN3dsStereo3D(Pica200Gpu.Stereo3DMode mode) {
        Pica200Gpu.Stereo3DMode next = mode == null ? Pica200Gpu.Stereo3DMode.OFF : mode;
        settings.set("n3ds.stereo3d", next);
        worker.execute(() -> {
            if (console instanceof N3dsConsole n3ds) {
                n3ds.setStereo3DMode(next);
                renderCurrentFrame(false);
            }
        });
    }

    private Console instantiateConsole(RomImage rom) throws IOException {
        return switch (rom.type()) {
            case GBA -> new GbaConsole(rom, bios.optionalPathFor(ConsoleType.GBA));
            case GBC -> new GbcConsole(rom, bios.optionalPathFor(ConsoleType.GBC));
            case NES -> new NesConsole(rom);
            case NDS -> {
                int saveBytes = settings.number("nds.saveBytes", 0, 0, 1_048_576);
                yield new NdsConsole(rom, bios.dsDirectory(), (n, s) -> java.util.Optional.empty(), saveBytes);
            }
            case N64 -> {
                N64Console.SaveType saveType = settings.option("n64.saveType", N64Console.SaveType.AUTO);
                N64Console n64 = new N64Console(rom, bios.n64Directory(), saveType);
                boolean perfMode = settings.flag("performance.mode", false);
                N64Console.Resolution res = perfMode
                        ? N64Console.Resolution.NATIVE
                        : settings.option("n64.resolution", N64Console.Resolution.NATIVE);
                n64.setResolution(res);
                for (int p = 1; p <= 4; p++) {
                    N64Controller.Accessory acc = settings.option("n64.accessory." + p, N64Controller.Accessory.NONE);
                    n64.port(p).setAccessory(acc);
                    n64.port(p).setConnected(p == 1 || acc != N64Controller.Accessory.NONE);
                }
                yield n64;
            }
            case GAMECUBE -> new GameCubeConsole(rom, bios.gameCubeDirectory());
            case N3DS -> {
                N3dsConsole n3ds = new N3dsConsole(rom, bios.n3dsDirectory());
                n3ds.setStereo3DMode(settings.option("n3ds.stereo3d", Pica200Gpu.Stereo3DMode.OFF));
                yield n3ds;
            }
        };
    }

    private byte[] loadBatteryIfExperimental(Console target) throws IOException {
        if (!(target instanceof ExperimentalConsole experimental)) return null;
        try {
            experimental.reset();
            experimental.load(files.resolve("saves")).ifPresent(experimental::restoreBatteryData);
            return experimental.batteryData();
        } catch (IOException | RuntimeException | LinkageError e) {
            target.close();
            throw e;
        }
    }

    private void applyConsoleSettings(Console target) {
        if (target == null) return;
        int rate = settings.number("audio.sampleRate", Audio.DEFAULT_SAMPLE_RATE, 44_100, 48_000);
        if (Audio.SAMPLE_RATES.contains(rate)) {
            target.audio().setSampleRate(rate);
        }
        for (Audio.Track track : target.audio().tracks()) {
            boolean enabled = settings.flag("audio.track." + track.name(), true);
            target.audio().setTrackEnabled(track, enabled);
        }
        applySavedQualityLocked(target);
    }

    GraphicsQuality.Policy qualityPolicyForActive() {
        ConsoleType type = activeType();
        return GraphicsQuality.policyFor(type, qualityPolicyOverrides);
    }

    GraphicsQuality.Settings activeQuality() {
        GraphicsQuality.Settings q = activeQuality;
        if (q != null) return q;
        return GraphicsQuality.forPreset(GraphicsQuality.Preset.ORIGINAL, activeType(), true);
    }

    boolean hasGameQualityOverride() {
        String id = activeLibraryId;
        return id != null && !settings.text(GraphicsQuality.gameSettingKey(id), "").isEmpty();
    }

    void saveQuality(GraphicsQuality.Settings chosen, boolean perGame, boolean clearGameOverride) {
        worker.execute(() -> {
            if (console == null) return;
            ConsoleType type = console.type();
            if (!GraphicsQuality.policyFor(type, qualityPolicyOverrides).enabled()) return;
            if (clearGameOverride && activeLibraryId != null) {
                settings.set(GraphicsQuality.gameSettingKey(activeLibraryId), (String) null);
                applySavedQualityLocked(console);
                return;
            }
            if (perGame && activeLibraryId != null) {
                settings.set(GraphicsQuality.gameSettingKey(activeLibraryId), chosen.serialize());
            } else {
                settings.set(GraphicsQuality.consoleSettingKey(type), chosen.serialize());
            }
            qualityGovernor.reset();
            applyQualityLocked(console, chosen);
        });
    }

    private void applySavedQualityLocked(Console target) {
        qualityGovernor.reset();
        qualityCheckStart = 0;
        qualityCheckFrames = 0;
        ConsoleType type = target.type();
        GraphicsQuality.Policy policy = GraphicsQuality.policyFor(type, qualityPolicyOverrides);
        if (!policy.enabled()) {
            applyQualityLocked(target, GraphicsQuality.forPreset(GraphicsQuality.Preset.ORIGINAL, type, true));
            return;
        }
        String encoded = activeLibraryId == null ? "" : settings.text(GraphicsQuality.gameSettingKey(activeLibraryId), "");
        if (encoded.isEmpty()) {
            encoded = settings.text(GraphicsQuality.consoleSettingKey(type), "");
        }
        applyQualityLocked(target, GraphicsQuality.Settings.parse(encoded, type, true));
    }

    private void applyQualityLocked(Console target, GraphicsQuality.Settings chosen) {
        activeQuality = chosen;
        surface.setQuality(chosen);
        if (target instanceof NdsConsole ds && GraphicsQuality.policyFor(ConsoleType.NDS, qualityPolicyOverrides).enabled()) {
            ds.setTextureFiltering(chosen.textureFiltering3d());
        } else if (target instanceof N64Console n64 && GraphicsQuality.policyFor(ConsoleType.N64, qualityPolicyOverrides).enabled()) {
            boolean perfMode = settings.flag("performance.mode", false);
            n64.setResolution(!perfMode && chosen.internalScale3d() >= 2
                    ? N64Console.Resolution.DOUBLE : N64Console.Resolution.NATIVE);
            n64.setTextureFiltering(chosen.textureFiltering3d());
        }
    }

    // --- Save States (Quick + 5 Slots + Auto) ---

    void quickSave() {
        worker.execute(() -> {
            if (!supportsSnapshots()) {
                listener.notice("Estados salvos indisponíveis nesta sessão.");
                return;
            }
            try {
                quickState = console.captureState();
                listener.notice("Estado rápido salvo.");
                listener.stateChanged();
            } catch (RuntimeException e) {
                listener.failed(errorMessage(e));
            }
        });
    }

    void quickLoad() {
        worker.execute(() -> {
            if (!supportsSnapshots() || quickState == null) {
                listener.notice("Nenhum estado rápido salvo.");
                return;
            }
            try {
                console.restoreState(quickState);
                renderCurrentFrame(false);
                listener.notice("Estado rápido carregado.");
            } catch (RuntimeException e) {
                listener.failed(errorMessage(e));
            }
        });
    }

    void saveSlot(int slot) {
        worker.execute(() -> {
            if (!supportsSnapshots()) {
                listener.notice("Estados salvos indisponíveis nesta sessão.");
                return;
            }
            try {
                int w = console.video().width(), h = console.video().height();
                if (pixels == null || pixels.length < w * h) pixels = new int[w * h];
                console.video().copyArgbTo(pixels);
                int[] thumb = AndroidStateStore.scaleThumbnail(pixels, w, h);
                byte[] data = console.captureState();
                states.save(console.rom(), slot, thumb, data);
                listener.notice("Slot " + slot + " salvo.");
                listener.stateChanged();
            } catch (IOException | RuntimeException e) {
                listener.failed(errorMessage(e));
            }
        });
    }

    void loadSlot(int slot) {
        worker.execute(() -> {
            if (!supportsSnapshots()) {
                listener.notice("Estados salvos indisponíveis nesta sessão.");
                return;
            }
            try {
                AndroidStateStore.State loaded = states.load(console.rom(), slot);
                console.restoreState(loaded.data());
                renderCurrentFrame(false);
                listener.notice("Slot " + slot + " carregado.");
            } catch (IOException | RuntimeException e) {
                listener.failed(errorMessage(e));
            }
        });
    }

    void inspectSlots(Consumer<AndroidStateStore.Slot[]> callback) {
        worker.execute(() -> {
            AndroidStateStore.Slot[] result = new AndroidStateStore.Slot[AndroidStateStore.SLOT_COUNT];
            if (console != null) {
                RomImage rom = console.rom();
                for (int i = 1; i <= AndroidStateStore.SLOT_COUNT; i++) {
                    if (states.exists(rom, i)) {
                        try {
                            result[i - 1] = states.preview(rom, i);
                        } catch (IOException ignored) { }
                    }
                }
            }
            callback.accept(result);
        });
    }

    private void saveAutoStateIfEnabled() {
        if (!settings.flag("auto.state", false) || !supportsSnapshots()) return;
        try {
            int w = console.video().width(), h = console.video().height();
            if (pixels == null || pixels.length < w * h) pixels = new int[w * h];
            console.video().copyArgbTo(pixels);
            int[] thumb = AndroidStateStore.scaleThumbnail(pixels, w, h);
            states.save(console.rom(), 0, thumb, console.captureState());
        } catch (IOException | RuntimeException ignored) { }
    }

    // --- Cheats ---

    void readCheats(Consumer<String> callback) {
        worker.execute(() -> {
            if (console == null) {
                callback.accept("");
                return;
            }
            callback.accept(AndroidCheats.readFile(states.cheatsPath(console.rom())));
        });
    }

    void updateCheats(String rawText) {
        worker.execute(() -> {
            if (console == null) return;
            try {
                cheats.applyTo(console, rawText);
                AndroidCheats.writeFile(states.cheatsPath(console.rom()), rawText);
                int count = AndroidCheats.parseLines(rawText).size();
                listener.notice(count == 0 ? "Trapaças limpas." : count + " código(s) de trapaça aplicados.");
            } catch (IllegalArgumentException | UnsupportedOperationException | IOException e) {
                listener.failed(errorMessage(e));
            }
        });
    }

    private void reapplyCheatsSilently() {
        if (console == null) return;
        String text = AndroidCheats.readFile(states.cheatsPath(console.rom()));
        if (!text.isBlank()) {
            try {
                cheats.applyTo(console, text);
            } catch (RuntimeException ignored) { }
        }
    }

    // --- BIOS / Firmware ---

    void importBios(ConsoleType targetType, Uri uri) {
        worker.execute(() -> {
            Path tmp = null;
            try {
                String name = documentName(uri);
                String ext = extension(name);
                tmp = Files.createTempFile(cache, "bios-", ext.isEmpty() ? ".bin" : ext);
                copyDocument(uri, tmp);
                String msg = bios.importFile(targetType, tmp, name);
                listener.notice(msg);
            } catch (IOException | RuntimeException e) {
                listener.failed(errorMessage(e));
            } finally {
                if (tmp != null) {
                    try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
                }
            }
        });
    }

    void clearBios(ConsoleType targetType) {
        worker.execute(() -> {
            try {
                bios.clear(targetType);
                listener.notice("Firmware de " + targetType + " removido.");
            } catch (IOException e) {
                listener.failed(errorMessage(e));
            }
        });
    }

    String biosReport() {
        String base = bios.statusReport();
        if (console instanceof NdsConsole ds) {
            return base + "\n\nSessão ativa do DS:\n" + ds.firmwareSummary();
        }
        return base;
    }

    // --- Audio & Video & Performance configuration ---

    void applyDisplaySettingsToSurface() {
        boolean perfMode = settings.flag("performance.mode", false);
        boolean disableHeavy = perfMode || settings.flag("performance.disableHeavyFilters", false);
        GameSurface.Filter filter = settings.option("display.filter", GameSurface.Filter.PIXEL);
        GameSurface.Aspect aspect = settings.option("display.aspect", GameSurface.Aspect.NATIVE);
        boolean integer = settings.flag("display.integer", false);
        boolean wide = settings.flag("n64.wide", false);
        surface.setDisplayOptions(filter, disableHeavy, aspect, integer, wide);
        AndroidTheme.Palette theme = AndroidTheme.resolve(activeType(), settings);
        surface.setThemeColors(theme.desk(), theme.accent(),
                AndroidTheme.styleFor(activeType(), settings),
                settings.flag("visual.reduceMotion", false));
        if (!settings.flag("performance.showMetrics", false)) {
            surface.setHudText("");
        }
    }

    void refreshSettingsLive() {
        worker.execute(() -> {
            applyDisplaySettingsToSurface();
            if (console instanceof N64Console n64) {
                boolean perfMode = settings.flag("performance.mode", false);
                N64Console.Resolution res = perfMode
                        ? N64Console.Resolution.NATIVE
                        : settings.option("n64.resolution", N64Console.Resolution.NATIVE);
                n64.setResolution(res);
                for (int p = 1; p <= 4; p++) {
                    N64Controller.Accessory acc = settings.option("n64.accessory." + p, N64Controller.Accessory.NONE);
                    n64.port(p).setAccessory(acc);
                    n64.port(p).setConnected(p == 1 || acc != N64Controller.Accessory.NONE || playerButtons[p - 1] != 0);
                }
            }
            if (console != null) {
                int desiredRate = settings.number("audio.sampleRate", Audio.DEFAULT_SAMPLE_RATE, 44_100, 48_000);
                if (Audio.SAMPLE_RATES.contains(desiredRate) && console.audio().sampleRate() != desiredRate) {
                    console.audio().setSampleRate(desiredRate);
                    releaseAudio();
                }
                for (Audio.Track track : console.audio().tracks()) {
                    console.audio().setTrackEnabled(track, settings.flag("audio.track." + track.name(), true));
                }
            }
            renderCurrentFrame(false);
        });
    }

    List<Audio.Track> activeAudioTracks() {
        return console == null ? List.of() : console.audio().tracks();
    }

    // --- Media Capture (PNG Screenshot + WAV / AVI Recording) ---

    void saveScreenshot() {
        worker.execute(() -> {
            if (console == null || bitmap == null) {
                listener.notice("Abra um jogo antes de capturar a tela.");
                return;
            }
            try {
                Path dir = files.resolve("captures");
                Files.createDirectories(dir);
                String safeName = sanitizeName(title) + "-" + FILE_TIME.format(LocalDateTime.now()) + ".png";
                Path out = dir.resolve(safeName);
                try (OutputStream stream = Files.newOutputStream(out)) {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream);
                }
                listener.notice("Imagem salva em: " + out.getFileName());
            } catch (IOException | RuntimeException e) {
                listener.failed(errorMessage(e));
            }
        });
    }

    void startRecording(AndroidMediaCapture.Kind kind) {
        worker.execute(() -> {
            if (console == null) {
                listener.notice("Abra um jogo antes de iniciar a gravação.");
                return;
            }
            stopRecordingInternal();
            try {
                Path dir = files.resolve("captures");
                String safeName = sanitizeName(title) + "-" + FILE_TIME.format(LocalDateTime.now()) + "." + kind.extension;
                Path out = dir.resolve(safeName);
                if (kind == AndroidMediaCapture.Kind.AUDIO) {
                    capture = AndroidMediaCapture.startAudio(out, console.audio().sampleRate(),
                            console.audio().channels(), err -> listener.notice(
                                    err == null ? "Áudio salvo: " + out.getFileName() : "Gravação de áudio: " + err));
                } else {
                    capture = AndroidMediaCapture.startVideo(out, currentFrameWidth(), currentFrameHeight(),
                            console.frameRate(), err -> listener.notice(
                                    err == null ? "Vídeo salvo: " + out.getFileName() : "Gravação de vídeo: " + err));
                }
                listener.notice("Gravando " + (kind == AndroidMediaCapture.Kind.AUDIO ? "áudio WAV..." : "vídeo AVI..."));
                listener.stateChanged();
            } catch (IOException | RuntimeException e) {
                listener.failed(errorMessage(e));
            }
        });
    }

    void stopRecording() {
        worker.execute(() -> {
            stopRecordingInternal();
            listener.stateChanged();
        });
    }

    private void stopRecordingInternal() {
        if (capture != null) {
            capture.finish();
            capture = null;
        }
    }

    // --- Experimental TCP Netplay ---

    void hostNetplay(int port, int delay) {
        startNetplay(true, null, port, delay);
    }

    void joinNetplay(String address, int port, int delay) {
        startNetplay(false, address, port, delay);
    }

    private void startNetplay(boolean host, String address, int port, int delay) {
        worker.execute(() -> {
            if (console == null || !AndroidNetplay.supports(console)) {
                listener.failed("Netplay experimental exige NES, GameCube ou Cabo Link (GBA/GBC) aberto.");
                return;
            }
            leaveNetplayInternal();
            connectingNetplay = true;
            listener.stateChanged();
            console.reset();
            AndroidNetplay.Game game = AndroidNetplay.describe(console);
            listener.notice(host ? "Aguardando jogador na porta " + port + "..." : "Conectando a " + address + ":" + port + "...");
            Thread t = new Thread(() -> {
                try {
                    AndroidNetplay session = host
                            ? AndroidNetplay.host(port, delay, game, pendingServer)
                            : AndroidNetplay.join(address, port, delay, game);
                    worker.execute(() -> {
                        connectingNetplay = false;
                        netplay = session;
                        speed = AndroidSpeed.NORMAL;
                        rewind.clear();
                        listener.notice("Netplay conectado (atraso " + session.delay() + " quadros).");
                        listener.stateChanged();
                        deadline = 0;
                        scheduleFrame(0);
                    });
                } catch (IOException | RuntimeException e) {
                    worker.execute(() -> {
                        connectingNetplay = false;
                        listener.failed("Netplay: " + errorMessage(e));
                        listener.stateChanged();
                    });
                }
            }, "TouEmu-Android-Netplay");
            t.setDaemon(true);
            t.start();
        });
    }

    void leaveNetplay() {
        worker.execute(() -> {
            leaveNetplayInternal();
            listener.notice("Sala de netplay encerrada.");
            listener.stateChanged();
        });
    }

    private void leaveNetplayInternal() {
        connectingNetplay = false;
        if (pendingServer[0] != null) {
            try { pendingServer[0].close(); } catch (IOException ignored) { }
            pendingServer[0] = null;
        }
        if (netplay != null) {
            netplay.close();
            netplay = null;
        }
    }

    // --- Main Frame Loop ---

    private void scheduleFrame(long delayNanos) {
        if (activityResumed && !userPaused && console != null && scheduledFrame == null) {
            scheduledFrame = worker.schedule(this::tick, delayNanos, TimeUnit.NANOSECONDS);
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
        if (!activityResumed || userPaused || console == null) return;
        long frameStart = System.nanoTime();
        try {
            long nativePeriod = Math.round(1_000_000_000.0 / Math.max(1.0, console.frameRate()));

            if (speed == AndroidSpeed.REWIND && supportsSnapshots()) {
                if (rewind.rewind(console)) {
                    renderCurrentFrame(false);
                    pauseAudioTrack();
                } else {
                    speed = AndroidSpeed.NORMAL;
                    listener.stateChanged();
                }
                long nextDelay = speed.period(nativePeriod, rewind.interval());
                scheduleFrame(nextDelay);
                return;
            }

            if (netplay == null && dsPeer == null && console.supportsSnapshots()) {
                rewind.beforeFrame(console);
            }

            applyInputsToConsole(frameStart);
            cheats.applyFramePatches(console);
            console.runFrame();
            if (dsPeer != null) {
                dsPeer.runFrame();
                // Discard peer audio while keeping primary audio.
                while (dsPeer.audio().drainSamples(pcm) > 0) { }
            }

            boolean rumbling = console.rumbleActive();
            if (rumbling != lastRumble) setRumble(rumbling);

            playAudio();

            long now = System.nanoTime();
            long targetPeriod = speed.period(nativePeriod, rewind.interval());
            boolean perfMode = settings.flag("performance.mode", false);
            int configuredSkip = settings.number("performance.frameSkip", 0, 0, 2);
            int effectiveSkip = perfMode && configuredSkip == 0 ? 1 : configuredSkip;

            boolean skipByPattern = effectiveSkip > 0 && (frameCounter % (effectiveSkip + 1) != 0);
            boolean skipAdaptive = console instanceof ExperimentalConsole && effectiveSkip == 0
                    && deadline != 0 && now > deadline && consecutiveSkippedDisplays < 1;
            boolean skipFast = speed.isFast() && (frameCounter % Math.max(2, (int) Math.ceil(speed.multiplier())) != 0);
            frameCounter++;

            if (capture != null && capture.kind() == AndroidMediaCapture.Kind.VIDEO) {
                renderCurrentFrame(true);
                consecutiveSkippedDisplays = 0;
            } else if (skipByPattern || skipAdaptive || skipFast) {
                consecutiveSkippedDisplays++;
            } else {
                consecutiveSkippedDisplays = 0;
                renderCurrentFrame(false);
            }

            long finished = System.nanoTime();
            recordMetrics(finished - frameStart, finished);

            if (targetPeriod == 0) {
                deadline = finished;
                scheduleFrame(0);
            } else {
                deadline = deadline == 0 || finished - deadline > 2 * targetPeriod
                        ? finished + targetPeriod
                        : deadline + targetPeriod;
                scheduleFrame(Math.max(0, deadline - finished));
            }
        } catch (IOException | RuntimeException | LinkageError e) {
            if (netplay != null) {
                leaveNetplayInternal();
                listener.failed("Netplay encerrado: " + errorMessage(e));
                listener.stateChanged();
                return;
            }
            trySaveBattery();
            closeGame();
            listener.failed(errorMessage(e));
        }
    }

    private void applyInputsToConsole(long nowNanos) throws IOException {
        int p1 = AndroidSpeed.applyTurbo(playerButtons[0], turboA, turboB, nowNanos);
        int p2 = playerButtons[1];
        if (netplay != null) {
            long hash = AndroidNetplay.fingerprint(console);
            int[] exchanged = netplay.exchange(p1, hash);
            p1 = exchanged[0];
            p2 = exchanged[1];
        }
        applyMask(console.input(), p1);
        Input second = console.secondInput();
        if (second != null) applyMask(second, p2);

        if (console instanceof N64Console n64) {
            for (int p = 1; p <= 4; p++) {
                int mask = p == 1 ? p1 : p == 2 ? p2 : playerButtons[p - 1];
                Preview.Point st = playerSticks[p - 1];
                N64Controller port = n64.port(p);
                if (p > 1 && (mask != 0 || !st.equals(Preview.Point.CENTER))) {
                    port.setConnected(true);
                }
                applyMask(port, mask);
                port.setStick(st.x(), st.y());
            }
        } else if (console instanceof NdsConsole ds) {
            Preview.DsLayoutMode mode = settings.option("nds.layout", Preview.DsLayoutMode.AUTO);
            boolean swap = settings.flag("nds.swapScreens", false);
            preview.applyInput(ds, surface.stylus(), Preview.Point.CENTER, surface.horizontal(), mode, swap);
            if (dsPeer != null) {
                applyMask(dsPeer.input(), p2);
                dsPeer.setLayout(NdsConsole.Layout.VERTICAL, swap);
            }
        } else if (console instanceof N3dsConsole n3ds) {
            preview.applyInput(n3ds, surface.stylus(), playerSticks[0], surface.horizontal());
            Preview.Point cs = playerCSticks[0];
            n3ds.n3dsInput().setCStickNormalized(cs.x() / 80.0f, cs.y() / 80.0f);
            float trig = settings.number("controls.triggerThreshold", 35, 10, 80) / 100f;
            n3ds.n3dsInput().setZl(playerLeftTriggers[0] >= trig);
            n3ds.n3dsInput().setZr(playerRightTriggers[0] >= trig);
        } else if (console instanceof GameCubeConsole gc) {
            for (int p = 1; p <= 4; p++) {
                int mask = p == 1 ? p1 : p == 2 ? p2 : playerButtons[p - 1];
                Preview.Point st = playerSticks[p - 1];
                Preview.Point cs = playerCSticks[p - 1];
                float lt = playerLeftTriggers[p - 1];
                float rt = playerRightTriggers[p - 1];
                var port = gc.port(p);
                if (p > 1 && (mask != 0 || !st.equals(Preview.Point.CENTER) || !cs.equals(Preview.Point.CENTER)
                        || lt > 0.05f || rt > 0.05f)) {
                    port.setConnected(true);
                }
                applyMask(port, mask);
                port.setMainStickNormalized(st.x() / 80.0f, st.y() / 80.0f);
                port.setCStickNormalized(cs.x() / 80.0f, cs.y() / 80.0f);
                port.setTriggersNormalized(lt, rt);
            }
        }
    }

    private static void applyMask(Input target, int mask) {
        for (Input.Button button : BUTTONS) {
            target.setPressed(button, (mask & (1 << button.ordinal())) != 0);
        }
    }

    private int currentFrameWidth() {
        if (console == null) return 256;
        if (dsPeer != null) return console.video().width() + 4 + dsPeer.video().width();
        return console.video().width();
    }

    private int currentFrameHeight() {
        if (console == null) return 192;
        return dsPeer != null ? Math.max(console.video().height(), dsPeer.video().height()) : console.video().height();
    }

    private void renderCurrentFrame(boolean forVideoRecording) {
        if (console == null) return;
        int width = currentFrameWidth();
        int height = currentFrameHeight();
        if (bitmap == null || bitmap.getWidth() != width || bitmap.getHeight() != height) {
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            pixels = new int[width * height];
        }
        if (dsPeer != null) {
            int w1 = console.video().width(), h1 = console.video().height();
            int w2 = dsPeer.video().width(), h2 = dsPeer.video().height();
            if (dsPrimaryPixels == null || dsPrimaryPixels.length < w1 * h1) dsPrimaryPixels = new int[w1 * h1];
            if (dsPeerPixels == null || dsPeerPixels.length < w2 * h2) dsPeerPixels = new int[w2 * h2];
            console.video().copyArgbTo(dsPrimaryPixels);
            dsPeer.video().copyArgbTo(dsPeerPixels);
            Arrays.fill(pixels, 0xFF000000);
            for (int y = 0; y < h1; y++) {
                System.arraycopy(dsPrimaryPixels, y * w1, pixels, y * width, w1);
            }
            for (int y = 0; y < h2; y++) {
                System.arraycopy(dsPeerPixels, y * w2, pixels, y * width + w1 + 4, w2);
            }
        } else {
            console.video().copyArgbTo(pixels);
        }

        if (console.type() == ConsoleType.GBC) {
            GameSurface.Palette pal = settings.option("display.palette", GameSurface.Palette.ORIGINAL);
            if (!pal.isOriginal()) pal.applyTo(pixels, width * height);
        }

        if (forVideoRecording && capture != null) {
            capture.offerVideo(pixels, width, height);
        }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height);
        boolean isDs = console instanceof NdsConsole && dsPeer == null;
        boolean dsSingle = isDs && settings.option("nds.layout", Preview.DsLayoutMode.AUTO) == Preview.DsLayoutMode.SINGLE;
        boolean dsSwap = isDs && settings.flag("nds.swapScreens", false);
        surface.drawFrame(bitmap, destination, isDs, dsSingle, dsSwap, console instanceof N64Console);
    }

    private void recordMetrics(long workNanos, long now) {
        GraphicsQuality.Settings q = activeQuality;
        if (console != null && q != null && q.autoDowngrade() && q.hasEnhancements()
                && speed == AndroidSpeed.NORMAL && !userPaused) {
            if (qualityCheckStart == 0) qualityCheckStart = now;
            qualityCheckFrames++;
            long qElapsed = now - qualityCheckStart;
            if (qElapsed >= 1_000_000_000L) {
                int fpsInt = (int) Math.round(qualityCheckFrames * 1e9 / qElapsed);
                qualityCheckStart = now;
                qualityCheckFrames = 0;
                if (qualityGovernor.recordSecond(fpsInt, console.frameRate(), q)) {
                    GraphicsQuality.Settings lowered = q.downgrade(console.type(), true);
                    applyQualityLocked(console, lowered);
                    listener.notice("Qualidade reduzida automaticamente para " + lowered.preset().label()
                            + " devido à queda de FPS.");
                }
            }
        }
        if (!settings.flag("performance.showMetrics", false)) return;
        if (metricsWindowStart == 0) metricsWindowStart = now;
        metricsFrames++;
        metricsWorkNanos += workNanos;
        long elapsed = now - metricsWindowStart;
        if (elapsed >= 500_000_000L) {
            double fps = metricsFrames * 1e9 / elapsed;
            double pct = console == null || console.frameRate() <= 0 ? 0 : 100.0 * fps / console.frameRate();
            double avgMs = metricsWorkNanos / 1e6 / Math.max(1, metricsFrames);
            surface.setHudText(String.format(Locale.ROOT, "%.1f FPS · %.0f%% · %.1f ms", fps, pct, avgMs));
            metricsWindowStart = now;
            metricsFrames = 0;
            metricsWorkNanos = 0;
        }
    }

    private void resetMetrics() {
        metricsWindowStart = 0;
        metricsFrames = 0;
        metricsWorkNanos = 0;
        qualityCheckStart = 0;
        qualityCheckFrames = 0;
    }

    private void playAudio() {
        boolean muted = settings.flag("audio.muted", false);
        int volume = settings.number("audio.volume", 100, 0, 100);
        try {
            if (!audioFailed && audio == null) {
                audio = createAudio();
            }
            if (audio != null && audio.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                audio.play();
            }
            int count;
            while ((count = console.audio().drainSamples(pcm)) > 0) {
                if (capture != null && capture.kind() == AndroidMediaCapture.Kind.AUDIO) {
                    capture.offerAudio(pcm, count);
                }
                if (audio == null || speed == AndroidSpeed.UNLIMITED) continue;
                if (muted || volume == 0) {
                    Arrays.fill(pcm, 0, count, (short) 0);
                } else if (volume < 100) {
                    for (int i = 0; i < count; i++) {
                        pcm[i] = (short) ((pcm[i] * volume) / 100);
                    }
                }
                int discarded = Math.max(0, queuedSamples + count - queuedPcm.length);
                if (discarded > 0) {
                    queuedSamples -= discarded;
                    System.arraycopy(queuedPcm, discarded, queuedPcm, 0, queuedSamples);
                }
                System.arraycopy(pcm, 0, queuedPcm, queuedSamples, count);
                queuedSamples += count;
            }
            if (audio != null && queuedSamples > 0) {
                int ch = console.audio().channels();
                int inFrames = queuedSamples / ch;
                double ratio = audioDrc.update(inFrames);
                int outFrames = audioResampler.resample(queuedPcm, 0, inFrames, ch, ratio, resampledPcm, 0, resampledPcm.length / 2);
                int consumedSamples = audioResampler.lastInputConsumed() * ch;
                if (outFrames > 0) {
                    int outSamples = outFrames * 2;
                    int written = audio.write(resampledPcm, 0, outSamples, AudioTrack.WRITE_NON_BLOCKING);
                    if (written < 0) throw new IllegalStateException("Falha no AudioTrack");
                    if (written > 0 && consumedSamples > 0) {
                        int scaledConsumed = Math.min(queuedSamples, (int) Math.round((double) consumedSamples * written / outSamples));
                        queuedSamples -= scaledConsumed;
                        if (queuedSamples > 0) {
                            System.arraycopy(queuedPcm, scaledConsumed, queuedPcm, 0, queuedSamples);
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            releaseAudio();
            audioFailed = true;
            Log.w("TouEmu", "Falha na reprodução de áudio", e);
            listener.audioUnavailable();
        }
    }

    private void pauseAudioTrack() {
        if (audio != null) {
            audio.pause();
            audio.flush();
            queuedSamples = 0;
            audioResampler.reset();
            audioDrc.reset();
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

    private void setRumble(boolean active) {
        lastRumble = active;
        listener.rumbleChanged(active);
    }

    private void flushPlaytime() {
        if (playingSinceMillis == 0 || activeLibraryId == null) return;
        long delta = System.currentTimeMillis() - playingSinceMillis;
        playingSinceMillis = 0;
        try {
            library.addPlaytime(activeLibraryId, delta);
        } catch (IOException ignored) { }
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
        int dot = name == null ? -1 : name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot).toLowerCase(Locale.ROOT);
    }

    private static String sanitizeName(String raw) {
        if (raw == null || raw.isBlank()) return "touemu";
        return raw.replaceAll("[^a-zA-Z0-9._-]+", "_");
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
            Log.w("TouEmu", "Falha ao limpar arquivo temporário", e);
        } finally {
            pendingFile = null;
            pendingForLink = false;
        }
    }

    private void releaseAudio() {
        queuedSamples = 0;
        if (audio != null) {
            audio.release();
            audio = null;
        }
    }

    private void saveBattery() throws IOException {
        if (!(console instanceof ExperimentalConsole experimental)) return;
        byte[] current = experimental.batteryData();
        if (!Arrays.equals(lastBattery, current)) {
            experimental.store(files.resolve("saves"), current);
            lastBattery = current;
        }
    }

    private void trySaveBattery() {
        try {
            saveBattery();
        } catch (IOException e) {
            listener.saveFailed(errorMessage(e));
        }
    }

    private void closeGame() {
        cancelFrame();
        stopRecordingInternal();
        releaseAudio();
        setRumble(false);
        if (dsPeer != null) {
            dsPeer.close();
            dsPeer = null;
        }
        if (console != null) {
            console.close();
            console = null;
            lastBattery = null;
            bitmap = null;
            pixels = null;
        }
    }

    private static String errorMessage(Throwable error) {
        Log.w("TouEmu", "Falha na sessão", error);
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }

    void close() {
        activityResumed = false;
        worker.execute(() -> {
            leaveNetplayInternal();
            flushPlaytime();
            trySaveBattery();
            saveAutoStateIfEnabled();
            closeGame();
            discardFile();
            worker.shutdown();
        });
    }
}
