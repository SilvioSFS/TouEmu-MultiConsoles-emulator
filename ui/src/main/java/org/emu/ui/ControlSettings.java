// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.ConsoleType;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Properties;

final class ControlSettings {
    private static final String DEVICE_NAME = "deviceName.";
    private static final String RUMBLE_INTENSITY = "rumbleIntensity";
    static final int DEFAULT_RUMBLE_INTENSITY = 100;
    private final Properties properties = new Properties();

    record Device(String key, String name) {
        @Override
        public String toString() {
            return key.isEmpty() ? UiText.text(name) : name;
        }
    }

    static ControlSettings load(Path path) throws IOException {
        ControlSettings settings = new ControlSettings();
        try (var reader = Files.newBufferedReader(path)) {
            settings.properties.load(reader);
        } catch (NoSuchFileException e) {
            return settings;
        } catch (IllegalArgumentException e) {
            throw new IOException("Arquivo de controles inválido em " + path, e);
        }
        return settings;
    }

    ControlSettings copy() {
        ControlSettings copy = new ControlSettings();
        copy.properties.putAll(properties);
        return copy;
    }

    InputBindings bindings(ConsoleType console, int player, Device device) {
        String globalPrefix = prefix(null, player);
        String localPrefix = prefix(console, player);
        InputBindings base = InputBindings.read(properties, globalPrefix, InputBindings.defaults(console, player));
        if (console != null) {
            base = InputBindings.read(properties, localPrefix, base);
        }
        if (device != null) {
            base = InputBindings.read(properties, globalPrefix + devicePrefix(device), base);
            if (console != null) {
                base = InputBindings.read(properties, localPrefix + devicePrefix(device), base);
            }
        }
        return base;
    }

    void setBindings(ConsoleType console, int player, Device device, InputBindings bindings) {
        String prefix = prefix(console, player);
        if (device != null) {
            properties.setProperty(DEVICE_NAME + device.key(), device.name());
            prefix += devicePrefix(device);
        }
        bindings.write(properties, prefix, device == null);
    }

    List<Device> savedDevices() {
        return properties.stringPropertyNames().stream()
                .filter(key -> key.startsWith(DEVICE_NAME)).sorted()
                .map(key -> new Device(key.substring(DEVICE_NAME.length()), properties.getProperty(key))).toList();
    }

    /** Global vibration strength in percent (0 disables it, 100 keeps the controller's own level). */
    int rumbleIntensity() {
        try {
            int value = Integer.parseInt(properties.getProperty(RUMBLE_INTENSITY, ""));
            return value >= 0 && value <= 100 ? value : DEFAULT_RUMBLE_INTENSITY;
        } catch (NumberFormatException e) {
            return DEFAULT_RUMBLE_INTENSITY;
        }
    }

    void setRumbleIntensity(int intensity) {
        properties.setProperty(RUMBLE_INTENSITY, Integer.toString(Math.max(0, Math.min(100, intensity))));
    }

    void save(Path path) throws IOException {
        Path destination = path.toAbsolutePath();
        Path directory = destination.getParent();
        Files.createDirectories(directory);
        Path temporary = Files.createTempFile(directory, "controls-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(temporary)) {
                properties.store(writer, "Controles do TouEmu");
            }
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String prefix(ConsoleType console, int player) {
        if (console == null) {
            return player == 1 ? "" : "player." + player + ".";
        }
        return "console." + console + ".player." + player + ".";
    }

    private static String devicePrefix(Device device) {
        return "device." + device.key() + ".";
    }
}
