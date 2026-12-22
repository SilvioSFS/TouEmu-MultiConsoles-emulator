package org.example.touemu.nes;

import org.example.touemu.core.Audio;
import org.example.touemu.core.BootRom;
import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.Input;
import org.example.touemu.core.InputState;
import org.example.touemu.core.NativeLibrary;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.Video;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

public final class NesConsole implements Console, Video, Audio {
    private static final int WIDTH = 256;
    private static final int HEIGHT = 240;
    private static final List<Track> TRACKS = List.of(Track.PULSE_1, Track.PULSE_2,
            Track.TRIANGLE, Track.NOISE, Track.DMC);
    private static final Input.Button[] KEYS = {
            Input.Button.A, Input.Button.B, Input.Button.SELECT, Input.Button.START,
            Input.Button.UP, Input.Button.DOWN, Input.Button.LEFT, Input.Button.RIGHT
    };
    private static boolean libraryLoaded;

    private final Input input = new InputState();
    private final Input secondInput = new InputState();
    private final RomImage rom;
    private final BootRom bootRom = BootRom.notRequired();
    private final int[] pixels = new int[WIDTH * HEIGHT];
    private final double frameRate;
    private int sampleRate = DEFAULT_SAMPLE_RATE;
    private long handle;

    public NesConsole(RomImage rom) throws IOException {
        if (rom.type() != ConsoleType.NES) {
            throw new IllegalArgumentException("O cartucho deve ser de NES.");
        }
        this.rom = rom;
        byte[] bytes = rom.bytes();
        if ((bytes[7] & 0x0C) == 0x08 && ((bytes[9] & 0x0F) == 0x0F || (bytes[9] & 0xF0) == 0xF0)) {
            throw new IOException("O núcleo NES ainda não aceita tamanhos de ROM NES 2.0 codificados por expoente.");
        }
        loadLibrary();
        handle = openCore(bytes, sampleRate);
        if (handle == 0) {
            throw new IOException("O núcleo NES rejeitou o cartucho. Confira o cabeçalho e o mapeador da ROM.");
        }
        frameRate = coreFrameRate(handle);
        Arrays.fill(pixels, 0xFF000000);
    }

    @Override
    public RomImage rom() {
        return rom;
    }

    @Override
    public BootRom bootRom() {
        return bootRom;
    }

    @Override
    public Video video() {
        return this;
    }

    @Override
    public Audio audio() {
        return this;
    }

    @Override
    public Input input() {
        return input;
    }

    @Override
    public Input secondInput() {
        return secondInput;
    }

    @Override
    public void setCheats(List<String> codes) {
        if (codes.size() > 64) {
            throw new IllegalArgumentException("Use no máximo 64 códigos Game Genie.");
        }
        int[] patches = new int[codes.size() * 3];
        for (int i = 0; i < codes.size(); i++) {
            GameGenie code = GameGenie.decode(codes.get(i));
            patches[3 * i] = code.address();
            patches[3 * i + 1] = code.value();
            patches[3 * i + 2] = code.compare();
        }
        configureCheats(openHandle(), patches);
    }

    private static native void configureCheats(long handle, int[] patches);

    @Override
    public double frameRate() {
        return frameRate;
    }

    @Override
    public int width() {
        return WIDTH;
    }

    @Override
    public int height() {
        return HEIGHT;
    }

    @Override
    public void copyArgbTo(int[] destination) {
        System.arraycopy(pixels, 0, destination, 0, pixels.length);
    }

    @Override
    public int sampleRate() {
        return sampleRate;
    }

    @Override
    public void setSampleRate(int sampleRate) {
        Audio.checkSampleRate(sampleRate);
        if (this.sampleRate != sampleRate) {
            configureSampleRate(openHandle(), sampleRate);
            this.sampleRate = sampleRate;
        }
    }

    @Override
    public int channels() {
        return 1;
    }

    @Override
    public List<Track> tracks() {
        return TRACKS;
    }

    @Override
    public void setTrackEnabled(Track track, boolean enabled) {
        int id = TRACKS.indexOf(track);
        if (id < 0) {
            throw new IllegalArgumentException("Canal não disponível: " + track);
        }
        enableTrack(openHandle(), id, enabled);
    }

    @Override
    public int drainSamples(short[] destination) {
        return drainCoreSamples(openHandle(), destination);
    }

    @Override
    public void runFrame() {
        runCoreFrame(openHandle(), buttonMask(input), buttonMask(secondInput), pixels);
    }

    private static int buttonMask(Input input) {
        int keys = 0;
        for (int bit = 0; bit < KEYS.length; bit++) {
            if (input.isPressed(KEYS[bit])) {
                keys |= 1 << bit;
            }
        }
        return keys;
    }

    @Override
    public byte[] captureState() {
        byte[] snapshot = captureCoreState(openHandle());
        if (snapshot == null) {
            throw new IllegalStateException("Não foi possível capturar o estado para rebobinar.");
        }
        return snapshot;
    }

    @Override
    public void restoreState(byte[] snapshot) {
        if (!restoreCoreState(openHandle(), Objects.requireNonNull(snapshot), pixels)) {
            throw new IllegalStateException("O binjnes rejeitou o estado da rebobinagem.");
        }
    }

    @Override
    public void reset() {
        resetCore(openHandle());
        Arrays.fill(pixels, 0xFF000000);
    }

    public int peekByte(int address) {
        return peekCoreByte(openHandle(), address);
    }

    @Override
    public void close() {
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
            NativeLibrary.load("touemu_nes");
            libraryLoaded = true;
        }
    }

    private static native long openCore(byte[] rom, int sampleRate);

    private static native double coreFrameRate(long handle);

    private static native void runCoreFrame(long handle, int keys, int secondKeys, int[] pixels);

    private static native byte[] captureCoreState(long handle);

    private static native boolean restoreCoreState(long handle, byte[] snapshot, int[] pixels);

    private static native void resetCore(long handle);

    private static native void configureSampleRate(long handle, int sampleRate);

    private static native void enableTrack(long handle, int id, boolean enabled);

    private static native int drainCoreSamples(long handle, short[] destination);

    private static native int peekCoreByte(long handle, int address);

    private static native void closeCore(long handle);
}
