package org.example.touemu.ui;

import java.awt.event.KeyEvent;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Predicate;

import static org.example.touemu.ui.ControlAction.*;
import static org.lwjgl.sdl.SDLGamepad.SDL_GAMEPAD_BUTTON_COUNT;

record InputBindings(Map<ControlAction, Integer> keys, Map<ControlAction, PadControl> standard,
                     Map<ControlAction, PadControl> raw, int deadZone, int triggerThreshold) {
    private static final String UNBOUND = "none";

    InputBindings {
        keys = Map.copyOf(keys);
        standard = Map.copyOf(standard);
        raw = Map.copyOf(raw);
    }

    static InputBindings defaults(int player) {
        if (player > 2) {
            return new InputBindings(Map.of(), Map.of(), Map.of(), 60, 60);
        }
        Map<ControlAction, Integer> keys = Map.ofEntries(
                Map.entry(UP, KeyEvent.VK_UP), Map.entry(DOWN, KeyEvent.VK_DOWN),
                Map.entry(LEFT, KeyEvent.VK_LEFT), Map.entry(RIGHT, KeyEvent.VK_RIGHT),
                Map.entry(A, KeyEvent.VK_Z), Map.entry(B, KeyEvent.VK_X),
                Map.entry(L, KeyEvent.VK_A), Map.entry(R, KeyEvent.VK_S),
                Map.entry(START, KeyEvent.VK_ENTER), Map.entry(SELECT, KeyEvent.VK_BACK_SPACE),
                Map.entry(TURBO_A, KeyEvent.VK_C), Map.entry(TURBO_B, KeyEvent.VK_V),
                Map.entry(SAVE, KeyEvent.VK_F5), Map.entry(LOAD, KeyEvent.VK_F7),
                Map.entry(FAST, KeyEvent.VK_F6), Map.entry(REWIND, KeyEvent.VK_F9),
                Map.entry(SCREENSHOT, KeyEvent.VK_F12), Map.entry(PAUSE, KeyEvent.VK_P),
                Map.entry(MENU, KeyEvent.VK_F10), Map.entry(FULLSCREEN, KeyEvent.VK_F11));
        Map<ControlAction, PadControl> standard = Map.ofEntries(
                Map.entry(UP, button(11)), Map.entry(DOWN, button(13)),
                Map.entry(LEFT, button(14)), Map.entry(RIGHT, button(12)),
                Map.entry(A, button(0)), Map.entry(B, button(1)), Map.entry(L, button(4)), Map.entry(R, button(5)),
                Map.entry(START, button(7)), Map.entry(SELECT, button(6)),
                Map.entry(TURBO_A, button(2)), Map.entry(TURBO_B, button(3)),
                Map.entry(FAST, button(10)), Map.entry(REWIND, button(9)));
        Map<ControlAction, PadControl> raw = new EnumMap<>(standard);
        raw.remove(TURBO_A);
        raw.remove(TURBO_B);
        raw.put(UP, new PadControl(PadControl.Kind.HAT_UP, 0));
        raw.put(DOWN, new PadControl(PadControl.Kind.HAT_DOWN, 0));
        raw.put(LEFT, new PadControl(PadControl.Kind.HAT_LEFT, 0));
        raw.put(RIGHT, new PadControl(PadControl.Kind.HAT_RIGHT, 0));
        if (player == 2) {
            keys = Map.of(UP, KeyEvent.VK_I, DOWN, KeyEvent.VK_K, LEFT, KeyEvent.VK_J, RIGHT, KeyEvent.VK_L,
                    A, KeyEvent.VK_N, B, KeyEvent.VK_M, L, KeyEvent.VK_U, R, KeyEvent.VK_O,
                    START, KeyEvent.VK_COMMA, SELECT, KeyEvent.VK_PERIOD);
            Map<ControlAction, PadControl> second = new EnumMap<>(standard);
            SHORTCUTS.forEach(second::remove);
            SHORTCUTS.forEach(raw::remove);
            standard = second;
        }
        return new InputBindings(keys, standard, raw, 60, 60);
    }

    static InputBindings read(Properties properties, String prefix, InputBindings inherited) {
        Map<ControlAction, Integer> keys = new EnumMap<>(ControlAction.class);
        Map<ControlAction, PadControl> standard = new EnumMap<>(ControlAction.class);
        Map<ControlAction, PadControl> raw = new EnumMap<>(ControlAction.class);
        for (ControlAction action : values()) {
            putBound(keys, action, readKey(properties.getProperty(prefix + "keyboard." + action), inherited.keys.get(action)));
            putBound(standard, action, readPad(properties.getProperty(prefix + "gamepad.standard." + action),
                    inherited.standard.get(action), true));
            putBound(raw, action, readPad(properties.getProperty(prefix + "gamepad.raw." + action),
                    inherited.raw.get(action), false));
        }
        return new InputBindings(keys, standard, raw,
                percent(properties.getProperty(prefix + "deadZone"), inherited.deadZone),
                percent(properties.getProperty(prefix + "triggerThreshold"), inherited.triggerThreshold));
    }

    void write(Properties properties, String prefix, boolean includeKeyboard) {
        for (ControlAction action : values()) {
            if (includeKeyboard) {
                Integer key = keys.get(action);
                properties.setProperty(prefix + "keyboard." + action, key == null ? UNBOUND : key.toString());
            }
            properties.setProperty(prefix + "gamepad.standard." + action, encode(standard.get(action)));
            properties.setProperty(prefix + "gamepad.raw." + action, encode(raw.get(action)));
        }
        properties.setProperty(prefix + "deadZone", Integer.toString(deadZone));
        properties.setProperty(prefix + "triggerThreshold", Integer.toString(triggerThreshold));
    }

    void collectKeys(Set<Integer> down, EnumSet<ControlAction> actions) {
        collect(keys, down::contains, actions);
    }

    void collectPad(GamepadBackend.Gamepad pad, EnumSet<ControlAction> actions) {
        collect(pad.standardized() ? standard : raw, pad.controls(this)::contains, actions);
    }

    private static <T> void collect(Map<ControlAction, T> mapping, Predicate<T> pressed, EnumSet<ControlAction> actions) {
        mapping.forEach((action, control) -> {
            if (pressed.test(control) && (action.button() != null || mapping.entrySet().stream().noneMatch(entry -> {
                ControlAction other = entry.getKey();
                boolean hasPriority = other.button() != null || SHORTCUTS.contains(action) && !SHORTCUTS.contains(other);
                return hasPriority && entry.getValue().equals(control);
            }))) {
                actions.add(action);
            }
        });
    }

    private static <T> void putBound(Map<ControlAction, T> map, ControlAction action, T binding) {
        if (binding != null) {
            map.put(action, binding);
        }
    }

    private static PadControl button(int index) {
        return new PadControl(PadControl.Kind.BUTTON, index);
    }

    private static Integer readKey(String value, Integer fallback) {
        if (value == null) {
            return fallback;
        }
        String key = value.strip();
        if (key.equalsIgnoreCase(UNBOUND)) {
            return null;
        }
        try {
            int keyCode = Integer.parseInt(key);
            return keyCode > KeyEvent.VK_UNDEFINED ? Integer.valueOf(keyCode) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int percent(String value, int fallback) {
        try {
            int percent = Integer.parseInt(value);
            return percent >= 5 && percent <= 95 ? percent : fallback;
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
            case BUTTON -> control.index() < SDL_GAMEPAD_BUTTON_COUNT;
            case AXIS_POSITIVE, AXIS_NEGATIVE -> control.index() <= 5;
            case HAT_UP, HAT_RIGHT, HAT_DOWN, HAT_LEFT -> false;
        };
    }

    private static String encode(PadControl control) {
        return control == null ? UNBOUND : control.kind().name().toLowerCase(Locale.ROOT) + ":" + control.index();
    }
}
