// SPDX-License-Identifier: MIT
package org.emu.core;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

public abstract class MgbaConsole implements Console, Video, Audio {
    // mGBA uses the same key bits for GBA and GB. GB ignores the shoulder buttons.
    private static final Input.Button[] KEYS = {
            Input.Button.A, Input.Button.B, Input.Button.SELECT, Input.Button.START, Input.Button.RIGHT,
            Input.Button.LEFT, Input.Button.UP, Input.Button.DOWN, Input.Button.R, Input.Button.L
    };
    private static final List<Track> GBA_TRACKS = List.of(Track.PULSE_1, Track.PULSE_2,
            Track.WAVE, Track.NOISE, Track.DIRECT_SOUND_A, Track.DIRECT_SOUND_B);
    private static final List<Track> GB_TRACKS = List.of(Track.PULSE_1, Track.PULSE_2, Track.WAVE, Track.NOISE);
    private static boolean libraryLoaded;

    private final Input input = new InputState();
    private final RomImage rom;
    private final BootRom bootRom;
    private final int width;
    private final int height;
    private final int[] pixels;
    private final double frameRate;
    private final List<Track> tracks;
    private int sampleRate = DEFAULT_SAMPLE_RATE;
    private long handle;

    protected MgbaConsole(RomImage rom, ConsoleType type, Path biosPath, String biosEntry, int biosSize)
            throws IOException {
        if (rom.type() != type) {
            throw new IllegalArgumentException("Cartucho incompatível com o console " + type + ".");
        }
        this.rom = rom;
        boolean gba = type == ConsoleType.GBA;
        tracks = gba ? GBA_TRACKS : GB_TRACKS;
        width = gba ? 240 : 160;
        height = gba ? 160 : 144;
        pixels = new int[width * height];
        BootRom selected = biosPath == null ? BootRom.notRequired() : BootRom.load(biosPath, biosEntry, biosSize);

        loadLibrary();
        handle = openCore(gba, rom.bytes());
        if (handle == 0) {
            throw new IOException("O núcleo mGBA não conseguiu abrir o cartucho.");
        }
        try {
            byte[] bios = selected.bytes().orElse(null);
            bootRom = bios == null || loadBios(handle, bios) ? selected : selected.rejectedByCore();
            reset();
            configureSampleRate(handle, sampleRate);
            frameRate = coreFrameRate(handle);
        } catch (IOException | RuntimeException | Error e) {
            close();
            throw e;
        }
    }

    @Override
    public final RomImage rom() {
        return rom;
    }

    @Override
    public final void setCheats(List<String> codes) {
        String[] lines = codes.stream().map(code -> code.strip().toUpperCase(Locale.ROOT)).toArray(String[]::new);
        String format = type() == ConsoleType.GBA ? "(?:[0-9A-F]{8} ?(?:[0-9A-F]{4}|[0-9A-F]{8}))"
                : "(?:[0-9A-F]{8}|[0-9A-F]{6}-[0-9A-F]{2})";
        for (String line : lines) {
            if (!line.matches(format)) {
                throw new IllegalArgumentException("Código incompatível: " + line);
            }
        }
        int rejected = configureCheats(openHandle(), lines);
        if (rejected > 0) {
            throw new IllegalArgumentException("O núcleo rejeitou o código " + lines[rejected - 1] + ".");
        }
    }

    private static native int configureCheats(long handle, String[] codes);

    @Override
    public final BootRom bootRom() {
        return bootRom;
    }

    @Override
    public final Video video() {
        return this;
    }

    @Override
    public final Audio audio() {
        return this;
    }

    @Override
    public final int sampleRate() {
        return sampleRate;
    }

    @Override
    public final void setSampleRate(int sampleRate) {
        Audio.checkSampleRate(sampleRate);
        if (this.sampleRate != sampleRate) {
            configureSampleRate(openHandle(), sampleRate);
            this.sampleRate = sampleRate;
        }
    }

    @Override
    public final int channels() {
        return 2;
    }

    @Override
    public final List<Track> tracks() {
        return tracks;
    }

    @Override
    public final void setTrackEnabled(Track track, boolean enabled) {
        int id = tracks.indexOf(track);
        if (id < 0) {
            throw new IllegalArgumentException("Canal não disponível: " + track);
        }
        enableTrack(openHandle(), id, enabled);
    }

    @Override
    public final int drainSamples(short[] destination) {
        return drainCoreSamples(openHandle(), destination);
    }

    @Override
    public final Input input() {
        return input;
    }

    @Override
    public final int width() {
        return width;
    }

    @Override
    public final int height() {
        return height;
    }

    @Override
    public final void copyArgbTo(int[] destination) {
        System.arraycopy(pixels, 0, destination, 0, pixels.length);
    }

    @Override
    public final double frameRate() {
        return frameRate;
    }

    @Override
    public final void reset() {
        resetCore(openHandle());
        Arrays.fill(pixels, 0xFF000000);
    }

    @Override
    public final void runFrame() {
        runCoreFrame(openHandle(), buttonMask(), pixels);
    }

    private int buttonMask() {
        int keys = 0;
        for (int bit = 0; bit < KEYS.length; bit++) {
            if (input.isPressed(KEYS[bit])) {
                keys |= 1 << bit;
            }
        }
        return keys;
    }

    final long connect(MgbaConsole second) {
        long link = openLink(openHandle(), second.openHandle());
        if (link == 0) {
            throw new IllegalStateException("Não foi possível conectar o cabo link local.");
        }
        return link;
    }

    final void runFrameWith(long link, MgbaConsole second) {
        if (!runLinkedFrame(link, openHandle(), second.openHandle(), buttonMask(), second.buttonMask(),
                pixels, second.pixels)) {
            throw new IllegalStateException("Os consoles não conseguiram avançar em sincronia pelo cabo link.");
        }
    }

    /** Resets a fresh multiplayer instance with the same frozen cartridge RTC on each peer. */
    public final void useFixedClockForNetplay() {
        fixCoreClock(openHandle());
        reset();
    }

    final long netplayCalendar() {
        return type() == ConsoleType.GBA ? coreCalendar(openHandle()) : 0;
    }

    final long netplayFingerprint(long link, MgbaConsole second) {
        return linkedFingerprint(link, openHandle(), second.openHandle());
    }

    @Override
    public final byte[] captureState() {
        byte[] snapshot = captureCoreState(openHandle());
        if (snapshot == null) {
            throw new IllegalStateException("Não foi possível capturar o estado para rebobinar.");
        }
        return snapshot;
    }

    @Override
    public final void restoreState(byte[] snapshot) {
        if (!restoreCoreState(openHandle(), Objects.requireNonNull(snapshot), pixels)) {
            throw new IllegalStateException("O mGBA rejeitou o estado da rebobinagem.");
        }
    }

    @Override
    public final boolean rumbleActive() {
        return coreRumbleActive(openHandle());
    }

    public final int readMemory8(int address) {
        return readCoreMemory8(openHandle(), address);
    }

    public final long readRegister(String name) {
        return readCoreRegister(openHandle(), Objects.requireNonNull(name, "name"));
    }

    @Override
    public final void close() {
        if (handle != 0) {
            closeCore(handle);
            handle = 0;
        }
    }

    private long openHandle() {
        if (handle == 0) {
            throw new IllegalStateException("O cartucho já foi fechado.");
        }
        return handle;
    }

    private static synchronized void loadLibrary() throws IOException {
        if (!libraryLoaded) {
            NativeLibrary.load("touemu_mgba");
            libraryLoaded = true;
        }
    }

    private static native long openCore(boolean gba, byte[] rom);

    private static native boolean loadBios(long handle, byte[] bios) throws IOException;

    private static native void resetCore(long handle);

    private static native double coreFrameRate(long handle);

    private static native void runCoreFrame(long handle, int keys, int[] pixels);

    private static native long openLink(long firstHandle, long secondHandle);

    private static native boolean runLinkedFrame(long link, long firstHandle, long secondHandle,
                                                  int firstKeys, int secondKeys, int[] firstPixels, int[] secondPixels);

    static native void closeLink(long link);

    private static native void fixCoreClock(long handle);

    private static native long coreCalendar(long handle);

    private static native long linkedFingerprint(long link, long first, long second);

    private static native byte[] captureCoreState(long handle);

    private static native boolean restoreCoreState(long handle, byte[] snapshot, int[] pixels);

    private static native boolean coreRumbleActive(long handle);

    private static native void configureSampleRate(long handle, int sampleRate);

    private static native void enableTrack(long handle, int id, boolean enabled);

    private static native int drainCoreSamples(long handle, short[] destination);

    private static native int readCoreMemory8(long handle, int address);

    private static native long readCoreRegister(long handle, String name);

    private static native void closeCore(long handle);
}
