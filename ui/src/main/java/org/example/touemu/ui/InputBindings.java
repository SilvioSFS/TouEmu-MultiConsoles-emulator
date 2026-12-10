package org.example.touemu.ui;

import org.example.touemu.core.Input.Button;

import java.awt.event.KeyEvent;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

record InputBindings(Map<Button, Integer> keys, Map<Button, PadControl> standard, Map<Button, PadControl> raw) {
    private static final String KEYBOARD_PREFIX = "keyboard.";
    private static final String STANDARD_PREFIX = "gamepad.standard.";
    private static final String RAW_PREFIX = "gamepad.raw.";
    private static final String UNBOUND = "none";

    InputBindings {
        keys = Map.copyOf(keys);
        standard = Map.copyOf(standard);
        raw = Map.copyOf(raw);
    }

    static InputBindings defaults() {
        Map<Button, Integer> keys = Map.of(
                Button.UP, KeyEvent.VK_UP, Button.DOWN, KeyEvent.VK_DOWN,
                Button.LEFT, KeyEvent.VK_LEFT, Button.RIGHT, KeyEvent.VK_RIGHT,
                Button.A, KeyEvent.VK_Z, Button.B, KeyEvent.VK_X,
                Button.L, KeyEvent.VK_A, Button.R, KeyEvent.VK_S,
                Button.START, KeyEvent.VK_ENTER, Button.SELECT, KeyEvent.VK_BACK_SPACE);

        Map<Button, PadControl> standard = Map.of(
                Button.UP, button(11), Button.DOWN, button(13),
                Button.LEFT, button(14), Button.RIGHT, button(12),
                Button.A, button(0), Button.B, button(1), Button.L, button(4), Button.R, button(5),
                Button.START, button(7), Button.SELECT, button(6));

        Map<Button, PadControl> raw = new EnumMap<>(standard);
        raw.put(Button.UP, new PadControl(PadControl.Kind.HAT_UP, 0));
        raw.put(Button.DOWN, new PadControl(PadControl.Kind.HAT_DOWN, 0));
        raw.put(Button.LEFT, new PadControl(PadControl.Kind.HAT_LEFT, 0));
        raw.put(Button.RIGHT, new PadControl(PadControl.Kind.HAT_RIGHT, 0));
        return new InputBindings(keys, standard, raw);
    }

    static InputBindings load(Path path) throws IOException {
        InputBindings defaults = defaults();
        Properties properties = new Properties();
        try (var reader = Files.newBufferedReader(path)) {
            properties.load(reader);
        } catch (NoSuchFileException e) {
            return defaults;
        } catch (IllegalArgumentException e) {
            throw new IOException("Arquivo de controles inválido em " + path, e);
        }

        Map<Button, Integer> keys = new EnumMap<>(Button.class);
        Map<Button, PadControl> standard = new EnumMap<>(Button.class);
        Map<Button, PadControl> raw = new EnumMap<>(Button.class);
        for (Button button : Button.values()) {
            Integer key = readKey(properties.getProperty(KEYBOARD_PREFIX + button), defaults.keys().get(button));
            if (key != null) {
                keys.put(button, key);
            }

            PadControl standardControl = readPad(properties.getProperty(STANDARD_PREFIX + button),
                    defaults.standard().get(button), true);
            if (standardControl != null) {
                standard.put(button, standardControl);
            }

            PadControl rawControl = readPad(properties.getProperty(RAW_PREFIX + button),
                    defaults.raw().get(button), false);
            if (rawControl != null) {
                raw.put(button, rawControl);
            }
        }
        return new InputBindings(keys, standard, raw);
    }

    void save(Path path) throws IOException {
        Properties properties = new Properties();
        for (Button button : Button.values()) {
            Integer key = keys.get(button);
            properties.setProperty(KEYBOARD_PREFIX + button, key == null ? UNBOUND : key.toString());
            properties.setProperty(STANDARD_PREFIX + button, encode(standard.get(button)));
            properties.setProperty(RAW_PREFIX + button, encode(raw.get(button)));
        }

        Path destination = path.toAbsolutePath();
        Path parent = destination.getParent();
        Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent, "controls-", ".tmp");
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

    private static PadControl button(int index) {
        return new PadControl(PadControl.Kind.BUTTON, index);
    }

    private static Integer readKey(String value, int fallback) {
        if (value == null) {
            return fallback;
        }
        String key = value.strip();
        if (key.equalsIgnoreCase(UNBOUND)) {
            return null;
        }
        try {
            int keyCode = Integer.parseInt(key);
            return keyCode > KeyEvent.VK_UNDEFINED ? keyCode : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static PadControl readPad(String value, PadControl fallback, boolean standardized) {
        if (value == null) {
            return fallback;
        }
        String pad = value.strip();
        if (pad.equalsIgnoreCase(UNBOUND)) {
            return null;
        }
        int separator = pad.indexOf(':');
        if (separator < 0) {
            return fallback;
        }
        try {
            var kind = PadControl.Kind.valueOf(pad.substring(0, separator).toUpperCase(Locale.ROOT));
            int index = Integer.parseInt(pad.substring(separator + 1));
            PadControl control = new PadControl(kind, index);
            return !standardized || isStandard(control) ? control : fallback;
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    private static boolean isStandard(PadControl control) {
        return switch (control.kind()) {
            case BUTTON -> control.index() <= 14;
            case AXIS_POSITIVE, AXIS_NEGATIVE -> control.index() <= 5;
            case HAT_UP, HAT_RIGHT, HAT_DOWN, HAT_LEFT -> false;
        };
    }

    private static String encode(PadControl control) {
        if (control == null) {
            return UNBOUND;
        }
        return control.kind().name().toLowerCase(Locale.ROOT) + ":" + control.index();
    }
}
