package org.example.touemu.core;

import java.util.List;
import java.util.Optional;

/** Cartridge and firmware session used while the console's hardware is being implemented. */
public abstract class ExperimentalConsole implements Console, Cpu, Memory, Video, Audio, Input, SaveStorage {
    private final RomImage rom;
    private final Video video;
    private final InputState input = new InputState();
    private int sampleRate = DEFAULT_SAMPLE_RATE;

    protected ExperimentalConsole(RomImage rom, ConsoleType type, int width, int height) {
        if (rom.type() != type) throw new IllegalArgumentException("Cartucho de outro console.");
        this.rom = rom;
        video = new BlankVideo(width, height);
    }

    public abstract String firmwareSummary();
    @Override public final RomImage rom() { return rom; }
    @Override public final Video video() { return this; }
    @Override public final Input input() { return this; }
    @Override public final int width() { return video.width(); }
    @Override public final int height() { return video.height(); }
    @Override public final void copyArgbTo(int[] destination) { video.copyArgbTo(destination); }
    @Override public final boolean isPressed(Button button) { return input.isPressed(button); }
    @Override public final void setPressed(Button button, boolean isPressed) { input.setPressed(button, isPressed); }
    @Override public final Audio audio() { return this; }
    @Override public final int sampleRate() { return sampleRate; }
    @Override public final void setSampleRate(int rate) { Audio.checkSampleRate(rate); sampleRate = rate; }
    @Override public final int channels() { return 2; }
    @Override public final List<Track> tracks() { return List.of(); }
    @Override public final int drainSamples(short[] destination) { return 0; }
    @Override public final void setTrackEnabled(Track track, boolean enabled) { throw unavailable(); }
    @Override public final boolean supportsSnapshots() { return false; }
    @Override public final byte[] captureState() { throw unavailable(); }
    @Override public final void restoreState(byte[] snapshot) { throw unavailable(); }
    @Override public final void runFrame() { throw unavailable(); }
    @Override public final void reset() { throw unavailable(); }
    @Override public final int step() { throw unavailable(); }
    @Override public final int read8(int address) { throw unavailable(); }
    @Override public final void write8(int address, int value) { throw unavailable(); }
    @Override public final Optional<byte[]> load() { throw unavailable(); }
    @Override public final void store(byte[] data) { throw unavailable(); }

    private UnsupportedOperationException unavailable() {
        return new UnsupportedOperationException(type() + " experimental: hardware ainda indisponível.");
    }

    protected static String firmwareStatus(BootRom boot) {
        return switch (boot.status()) {
            case LOADED -> "arquivo aceito";
            case MISSING -> "arquivo ausente";
            case INVALID_SIZE -> "tamanho inválido (" + boot.actualBytes() + " bytes; esperado " + boot.expectedBytes() + ")";
            case INVALID_ARCHIVE, INVALID_CONTENT -> "arquivo inválido";
            case NOT_REQUIRED -> "opcional";
        };
    }
}
