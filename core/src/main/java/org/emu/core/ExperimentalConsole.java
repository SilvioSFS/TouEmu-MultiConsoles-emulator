// SPDX-License-Identifier: MIT
package org.emu.core;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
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
    @Override public boolean supportsSnapshots() { return false; }
    @Override public byte[] captureState() { throw unavailable(); }
    @Override public void restoreState(byte[] snapshot) { throw unavailable(); }
    @Override public void runFrame() { throw unavailable(); }
    public JitStats.Snapshot jitStats() { return null; }
    public abstract byte[] batteryData();
    public abstract void restoreBatteryData(byte[] data);
    protected abstract int batterySize();
    protected int maxLoadBatteryBytes() { return batterySize(); }
    protected boolean validBatterySize(int size) { return size == batterySize(); }

    @Override
    public final Optional<byte[]> load() throws IOException {
        return load(defaultSaveDirectory());
    }

    public final Optional<byte[]> load(Path directory) throws IOException {
        try (var file = Files.newInputStream(batteryPath(directory))) {
            byte[] data = file.readNBytes(Math.max(0, maxLoadBatteryBytes()) + 1);
            checkBatterySize(data);
            return Optional.of(data);
        } catch (NoSuchFileException missing) {
            return Optional.empty();
        }
    }

    @Override
    public final void store(byte[] data) throws IOException {
        store(defaultSaveDirectory(), data);
    }

    public final void store(Path directory, byte[] data) throws IOException {
        checkBatterySize(data);
        Path destination = batteryPath(directory);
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

    public final Optional<byte[]> loadAuxiliary(String suffix) throws IOException {
        return loadAuxiliary(defaultSaveDirectory(), suffix);
    }

    public final Optional<byte[]> loadAuxiliary(Path directory, String suffix) throws IOException {
        try (var file = Files.newInputStream(auxiliaryPath(directory, suffix))) {
            byte[] data = file.readNBytes(Math.max(0, maxLoadBatteryBytes()) + 1);
            checkBatterySize(data);
            return Optional.of(data);
        } catch (NoSuchFileException missing) {
            return Optional.empty();
        }
    }

    public final void storeAuxiliary(String suffix, byte[] data) throws IOException {
        storeAuxiliary(defaultSaveDirectory(), suffix, data);
    }

    public final void storeAuxiliary(Path directory, String suffix, byte[] data) throws IOException {
        checkBatterySize(data);
        Path destination = auxiliaryPath(directory, suffix);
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

    private static Path defaultSaveDirectory() {
        return Paths.get(System.getProperty("user.home"), ".emulador", "saves");
    }

    private Path batteryPath(Path directory) {
        String hash = String.format(Locale.ROOT, "%064x", new BigInteger(1, rom.sha256()));
        return directory.resolve(type().name()).resolve(hash + ".sav");
    }

    private Path auxiliaryPath(Path directory, String suffix) {
        String hash = String.format(Locale.ROOT, "%064x", new BigInteger(1, rom.sha256()));
        return directory.resolve(type().name()).resolve(hash + suffix);
    }

    private void checkBatterySize(byte[] data) throws IOException {
        if (!validBatterySize(data.length)) {
            String name = switch (type()) {
                case N3DS -> "3DS";
                case NDS -> "DS";
                case GAMECUBE -> "GameCube";
                default -> type().name();
            };
            throw new IOException("Tamanho inválido para o save de " + name
                    + " (" + data.length + " bytes).");
        }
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
