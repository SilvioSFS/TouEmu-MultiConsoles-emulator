// SPDX-License-Identifier: MIT
package org.emu.ui;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Properties;
import java.util.function.Consumer;

final class DesktopSettings {
    private final Path file;
    private final Consumer<String> warning;
    private final Properties values;

    DesktopSettings(Path file, Consumer<String> warning) {
        this.file = file;
        this.warning = warning;
        Properties loaded;
        try {
            loaded = file == null ? new Properties() : DesktopFiles.read(file);
        } catch (IOException e) {
            warning.accept(e.getMessage());
            loaded = new Properties();
        }
        values = loaded;
    }

    String text(String key, String fallback) {
        return values.getProperty(key, fallback);
    }

    int number(String key, int fallback, int min, int max) {
        try {
            int value = Integer.parseInt(text(key, Integer.toString(fallback)));
            return value >= min && value <= max ? value : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    boolean flag(String key, boolean fallback) {
        String value = text(key, "");
        return value.equals("true") || (!value.equals("false") && fallback);
    }

    <T extends Enum<T>> T option(String key, T fallback) {
        try {
            return Enum.valueOf(fallback.getDeclaringClass(), text(key, fallback.name()));
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    void set(String key, Object value) {
        String text = value.toString();
        if (text.equals(values.setProperty(key, text)) || file == null) {
            return;
        }
        try {
            DesktopFiles.update(file, properties -> properties.setProperty(key, text));
        } catch (IOException e) {
            warning.accept(e.getMessage());
        }
    }

    void remove(String key) {
        if (values.remove(key) == null || file == null) {
            return;
        }
        try {
            DesktopFiles.update(file, properties -> properties.remove(key));
        } catch (IOException e) {
            warning.accept(e.getMessage());
        }
    }
}
