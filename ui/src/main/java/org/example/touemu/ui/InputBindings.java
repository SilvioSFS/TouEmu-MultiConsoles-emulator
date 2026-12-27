package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;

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
                     Map<ControlAction, PadControl> raw, int deadZoneLeft, int deadZoneRight, int triggerThreshold) {
    private static final String UNBOUND = "none";
    static final int DEFAULT_DEAD_ZONE = 20;
    static final int DEFAULT_TRIGGER_THRESHOLD = 35;

    InputBindings {
        keys = Map.copyOf(keys);
        standard = Map.copyOf(standard);
        raw = Map.copyOf(raw);
    }

    /** Dead zone for a gamepad axis: 0 and 1 are the left stick, 2 and 3 the right one. */
    int deadZoneFor(int axis) {
        return axis == 2 || axis == 3 ? deadZoneRight : deadZoneLeft;
    }

    static InputBindings defaults(ConsoleType console, int player) {
        InputBindings base = defaults(player);
        if (console != ConsoleType.NDS && console != ConsoleType.N64
                && console != ConsoleType.GAMECUBE && console != ConsoleType.N3DS) return base;
        boolean fourPort = console == ConsoleType.N64 || console == ConsoleType.GAMECUBE;
        InputBindings padBase = player > 2 && fourPort ? defaults(2) : base;
        var keys = new EnumMap<ControlAction, Integer>(ControlAction.class);
        var standard = new EnumMap<ControlAction, PadControl>(ControlAction.class);
        keys.putAll(base.keys());
        standard.putAll(padBase.standard());
        if (console == ConsoleType.NDS || console == ConsoleType.N3DS) {
            if (player == 1) {
                keys.put(X, KeyEvent.VK_D);
                keys.put(Y, KeyEvent.VK_F);
                if (console == ConsoleType.N3DS) {
                    keys.put(L, KeyEvent.VK_Q);
                    keys.put(R, KeyEvent.VK_E);
                    keys.put(X, KeyEvent.VK_C);
                    keys.put(Y, KeyEvent.VK_V);
                    keys.put(Z, KeyEvent.VK_SHIFT);
                    keys.put(STICK_UP, KeyEvent.VK_W);
                    keys.put(STICK_DOWN, KeyEvent.VK_S);
                    keys.put(STICK_LEFT, KeyEvent.VK_A);
                    keys.put(STICK_RIGHT, KeyEvent.VK_D);
                    keys.put(C_UP, KeyEvent.VK_T);
                    keys.put(C_DOWN, KeyEvent.VK_G);
                    keys.put(C_LEFT, KeyEvent.VK_F);
                    keys.put(C_RIGHT, KeyEvent.VK_H);
                }
            }
            standard.put(X, button(2));
            standard.put(Y, button(3));
            if (console == ConsoleType.N3DS) {
                standard.put(Z, new PadControl(PadControl.Kind.AXIS_POSITIVE, 4));
                standard.put(C_UP, new PadControl(PadControl.Kind.AXIS_NEGATIVE, 3));
                standard.put(C_DOWN, new PadControl(PadControl.Kind.AXIS_POSITIVE, 3));
                standard.put(C_LEFT, new PadControl(PadControl.Kind.AXIS_NEGATIVE, 2));
                standard.put(C_RIGHT, new PadControl(PadControl.Kind.AXIS_POSITIVE, 2));
            }
            standard.remove(TURBO_A);
            standard.remove(TURBO_B);
        } else {
            standard.put(Z, new PadControl(PadControl.Kind.AXIS_POSITIVE, 4));
            standard.put(C_UP, new PadControl(PadControl.Kind.AXIS_NEGATIVE, 3));
            standard.put(C_DOWN, new PadControl(PadControl.Kind.AXIS_POSITIVE, 3));
            standard.put(C_LEFT, new PadControl(PadControl.Kind.AXIS_NEGATIVE, 2));
            standard.put(C_RIGHT, new PadControl(PadControl.Kind.AXIS_POSITIVE, 2));
            if (console == ConsoleType.GAMECUBE) {
                standard.put(X, button(2));
                standard.put(Y, button(3));
                standard.remove(TURBO_A);
                standard.remove(TURBO_B);
            }
            if (player == 1) {
                keys.put(L, KeyEvent.VK_Q);
                keys.put(R, KeyEvent.VK_E);
                keys.put(Z, KeyEvent.VK_SHIFT);
                keys.put(STICK_UP, KeyEvent.VK_W);
                keys.put(STICK_DOWN, KeyEvent.VK_S);
                keys.put(STICK_LEFT, KeyEvent.VK_A);
                keys.put(STICK_RIGHT, KeyEvent.VK_D);
                keys.put(C_UP, KeyEvent.VK_T);
                keys.put(C_DOWN, KeyEvent.VK_G);
                keys.put(C_LEFT, KeyEvent.VK_F);
                keys.put(C_RIGHT, KeyEvent.VK_H);
                if (console == ConsoleType.GAMECUBE) {
                    keys.put(X, KeyEvent.VK_C);
                    keys.put(Y, KeyEvent.VK_V);
                }
            }
        }
        return new InputBindings(keys, standard, padBase.raw(),
                base.deadZoneLeft(), base.deadZoneRight(), base.triggerThreshold());
    }

    static InputBindings defaults(int player) {
        if (player > 2) {
            return new InputBindings(Map.of(), Map.of(), Map.of(), DEFAULT_DEAD_ZONE, DEFAULT_DEAD_ZONE,
                    DEFAULT_TRIGGER_THRESHOLD);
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
        return new InputBindings(keys, standard, raw, DEFAULT_DEAD_ZONE, DEFAULT_DEAD_ZONE,
                DEFAULT_TRIGGER_THRESHOLD);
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
        String legacy = properties.getProperty(prefix + "deadZone");
        return new InputBindings(keys, standard, raw,
                percent(properties.getProperty(prefix + "deadZoneLeft"), percent(legacy, inherited.deadZoneLeft)),
                percent(properties.getProperty(prefix + "deadZoneRight"), percent(legacy, inherited.deadZoneRight)),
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
        properties.setProperty(prefix + "deadZoneLeft", Integer.toString(deadZoneLeft));
        properties.setProperty(prefix + "deadZoneRight", Integer.toString(deadZoneRight));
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
