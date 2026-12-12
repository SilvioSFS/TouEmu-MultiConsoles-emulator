package org.example.touemu.core;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HexFormat;
import java.util.Optional;

/** Shared presentation and state contracts while the experimental hardware is being implemented. */
public abstract class ExperimentalConsole implements Console, Cpu, Memory, Video, Input, SaveStorage {
    private final RomImage rom;
    private final Video video;
    private final InputState input = new InputState();

    protected ExperimentalConsole(RomImage rom, ConsoleType type, int width, int height) {
        if (rom.type() != type) throw new IllegalArgumentException("Cartucho de outro console.");
        this.rom = rom;
        video = new BlankVideo(width, height);
    }

    public abstract String firmwareSummary();
    @Override public final RomImage rom() { return rom; }
    @Override public final Video video() { return this; }
    @Override public Input input() { return this; }
    @Override public int width() { return video.width(); }
    @Override public int height() { return video.height(); }
    @Override public void copyArgbTo(int[] destination) { video.copyArgbTo(destination); }
    @Override public final boolean isPressed(Button button) { return input.isPressed(button); }
    @Override public final void setPressed(Button button, boolean isPressed) { input.setPressed(button, isPressed); }
    @Override public abstract ExperimentalAudio audio();
    @Override public final boolean supportsSnapshots() { return false; }
    @Override public final byte[] captureState() { throw unavailable(); }
    @Override public final void restoreState(byte[] snapshot) { throw unavailable(); }
    @Override public final void runFrame() { throw unavailable(); }
    public abstract byte[] batteryData();
    public abstract void restoreBatteryData(byte[] data);
    protected abstract int batterySize();

    @Override
    public final Optional<byte[]> load() throws IOException {
        try (var file = Files.newInputStream(batteryPath())) {
            byte[] data = file.readNBytes(batterySize() + 1);
            checkBatterySize(data);
            return Optional.of(data);
        } catch (NoSuchFileException missing) {
            return Optional.empty();
        }
    }

    @Override
    public final void store(byte[] data) throws IOException {
        checkBatterySize(data);
        Path destination = batteryPath();
        Files.createDirectories(destination.getParent());
        Path temporary = Files.createTempFile(destination.getParent(), ".touemu-", ".tmp");
        try {
            Files.write(temporary, data);
            try {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private Path batteryPath() {
        String hash = HexFormat.of().formatHex(rom.sha256());
        return Path.of(System.getProperty("user.home"), ".emulador", "saves", type().name(), hash + ".sav");
    }

    private void checkBatterySize(byte[] data) throws IOException {
        if (data.length != batterySize()) throw new IOException("Tamanho inválido para o save de " + type() + ".");
    }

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
