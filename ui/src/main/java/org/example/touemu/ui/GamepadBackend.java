package org.example.touemu.ui;

import org.lwjgl.sdl.SDL_GUID;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.example.touemu.ui.PadControl.Kind.*;
import static org.lwjgl.sdl.SDLError.SDL_GetError;
import static org.lwjgl.sdl.SDLGUID.SDL_GUIDToString;
import static org.lwjgl.sdl.SDLGamepad.*;
import static org.lwjgl.sdl.SDLHints.SDL_HINT_JOYSTICK_ALLOW_BACKGROUND_EVENTS;
import static org.lwjgl.sdl.SDLHints.SDL_SetHint;
import static org.lwjgl.sdl.SDLInit.*;
import static org.lwjgl.sdl.SDLJoystick.*;
import static org.lwjgl.sdl.SDLProperties.SDL_GetBooleanProperty;
import static org.lwjgl.sdl.SDLStdinc.SDL_free;

/** SDL gamepad mappings and raw joysticks, polled from the Swing event thread. */
final class GamepadBackend implements InputController.Gamepads {
    // Keep the indices of the standard buttons used in older controles.properties.
    private static final int[] STANDARD_BUTTONS = {
            SDL_GAMEPAD_BUTTON_SOUTH, SDL_GAMEPAD_BUTTON_EAST, SDL_GAMEPAD_BUTTON_WEST, SDL_GAMEPAD_BUTTON_NORTH,
            SDL_GAMEPAD_BUTTON_LEFT_SHOULDER, SDL_GAMEPAD_BUTTON_RIGHT_SHOULDER,
            SDL_GAMEPAD_BUTTON_BACK, SDL_GAMEPAD_BUTTON_START, SDL_GAMEPAD_BUTTON_GUIDE,
            SDL_GAMEPAD_BUTTON_LEFT_STICK, SDL_GAMEPAD_BUTTON_RIGHT_STICK,
            SDL_GAMEPAD_BUTTON_DPAD_UP, SDL_GAMEPAD_BUTTON_DPAD_RIGHT, SDL_GAMEPAD_BUTTON_DPAD_DOWN, SDL_GAMEPAD_BUTTON_DPAD_LEFT
    };

    record Gamepad(int id, ControlSettings.Device device, boolean standardized, boolean rumble,
                   Set<PadControl> digital, float[] axes, int triggerAxes) {
        Set<PadControl> controls(InputBindings bindings) {
            Set<PadControl> pressed = new HashSet<>(digital);
            for (int i = 0; i < axes.length; i++) {
                float threshold = (i < Integer.SIZE && (triggerAxes & (1 << i)) != 0
                        ? bindings.triggerThreshold() : bindings.deadZone()) / 100f;
                if (axes[i] <= -threshold) {
                    pressed.add(new PadControl(AXIS_NEGATIVE, i));
                } else if (axes[i] >= threshold) {
                    pressed.add(new PadControl(AXIS_POSITIVE, i));
                }
            }
            return pressed;
        }
    }

    private record Connected(long joystick, long gamepad, ControlSettings.Device device) {
        void close() {
            if (gamepad != 0) {
                SDL_CloseGamepad(gamepad);
            } else {
                SDL_CloseJoystick(joystick);
            }
        }
    }

    private final Map<Integer, Connected> opened = new HashMap<>();
    private boolean initialized;
    private String error;

    GamepadBackend() {
        try {
            SDL_SetHint(SDL_HINT_JOYSTICK_ALLOW_BACKGROUND_EVENTS, "1");
            initialized = SDL_InitSubSystem(SDL_INIT_GAMEPAD);
            if (initialized) {
                // Swing owns the window and focus. InputController gates gameplay on that focus.
                SDL_SetGamepadEventsEnabled(false);
                SDL_SetJoystickEventsEnabled(false);
            } else {
                error = "Gamepad indisponível: " + SDL_GetError();
            }
        } catch (LinkageError | IllegalStateException e) {
            error = "Não foi possível carregar o SDL para gamepads.";
        }
    }

    @Override
    public List<Gamepad> poll() {
        if (!initialized) {
            return List.of();
        }
        SDL_UpdateJoysticks();
        IntBuffer ids = SDL_GetJoysticks();
        Set<Integer> present = new HashSet<>();
        List<Gamepad> result = new ArrayList<>();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (ids != null) {
                for (int i = 0; i < ids.remaining(); i++) {
                    int id = ids.get(i);
                    Connected device = opened.computeIfAbsent(id, key -> open(key, stack));
                    if (device != null && SDL_JoystickConnected(device.joystick())) {
                        present.add(id);
                        result.add(sample(id, device, stack));
                    }
                }
            }
        } finally {
            if (ids != null) {
                SDL_free(ids);
            }
        }
        opened.entrySet().removeIf(entry -> {
            if (present.contains(entry.getKey())) {
                return false;
            }
            entry.getValue().close();
            return true;
        });
        return List.copyOf(result);
    }

    @Override
    public boolean rumble(int id, int strength, int milliseconds) {
        Connected device = opened.get(id);
        return device != null && SDL_RumbleJoystick(device.joystick(), (short) strength, (short) strength, milliseconds);
    }

    @Override
    public String error() {
        return error;
    }

    @Override
    public void close() {
        opened.values().forEach(Connected::close);
        opened.clear();
        if (initialized) {
            SDL_QuitSubSystem(SDL_INIT_GAMEPAD);
            initialized = false;
        }
    }

    private static Connected open(int id, MemoryStack stack) {
        long gamepad = SDL_IsGamepad(id) ? SDL_OpenGamepad(id) : 0;
        long joystick = gamepad == 0 ? SDL_OpenJoystick(id) : SDL_GetGamepadJoystick(gamepad);
        if (joystick == 0) {
            if (gamepad != 0) {
                SDL_CloseGamepad(gamepad);
            }
            return null;
        }

        var encoded = stack.malloc(33);
        SDL_GUIDToString(SDL_GetJoystickGUID(joystick, SDL_GUID.malloc(stack)), encoded);
        String key = MemoryUtil.memUTF8(MemoryUtil.memAddress(encoded));
        String name = gamepad == 0 ? SDL_GetJoystickName(joystick) : SDL_GetGamepadName(gamepad);
        if (name == null || name.isBlank()) {
            name = "Controle " + Integer.toUnsignedString(id);
        }
        String serial = SDL_GetJoystickSerial(joystick);
        if (serial != null && !serial.isBlank()) {
            key += "-" + Base64.getUrlEncoder().withoutPadding().encodeToString(serial.getBytes(StandardCharsets.UTF_8));
        }
        return new Connected(joystick, gamepad, new ControlSettings.Device(key, name));
    }

    private static Gamepad sample(int id, Connected device, MemoryStack stack) {
        long joystick = device.joystick();
        long gamepad = device.gamepad();
        Set<PadControl> digital = new HashSet<>();
        boolean rumble = SDL_GetBooleanProperty(SDL_GetJoystickProperties(joystick), SDL_PROP_JOYSTICK_CAP_RUMBLE_BOOLEAN, false);
        if (gamepad != 0) {
            for (int i = 0; i < SDL_GAMEPAD_BUTTON_COUNT; i++) {
                int button = i < STANDARD_BUTTONS.length ? STANDARD_BUTTONS[i] : i;
                if (SDL_GetGamepadButton(gamepad, button)) {
                    digital.add(new PadControl(BUTTON, i));
                }
            }
            float[] axes = new float[SDL_GAMEPAD_AXIS_COUNT];
            for (int i = 0; i < axes.length; i++) {
                axes[i] = normalize(SDL_GetGamepadAxis(gamepad, i));
            }
            int triggers = (1 << SDL_GAMEPAD_AXIS_LEFT_TRIGGER) | (1 << SDL_GAMEPAD_AXIS_RIGHT_TRIGGER);
            return new Gamepad(id, device.device(), true, rumble, digital, axes, triggers);
        }

        int buttonCount = SDL_GetNumJoystickButtons(joystick);
        for (int i = 0; i < buttonCount; i++) {
            if (SDL_GetJoystickButton(joystick, i)) {
                digital.add(new PadControl(BUTTON, i));
            }
        }
        int hatCount = SDL_GetNumJoystickHats(joystick);
        for (int i = 0; i < hatCount; i++) {
            int directions = SDL_GetJoystickHat(joystick, i);
            addHat(digital, i, directions, SDL_HAT_UP, HAT_UP);
            addHat(digital, i, directions, SDL_HAT_RIGHT, HAT_RIGHT);
            addHat(digital, i, directions, SDL_HAT_DOWN, HAT_DOWN);
            addHat(digital, i, directions, SDL_HAT_LEFT, HAT_LEFT);
        }
        float[] axes = new float[Math.max(0, SDL_GetNumJoystickAxes(joystick))];
        int triggers = 0;
        ShortBuffer initial = stack.mallocShort(1);
        for (int i = 0; i < axes.length; i++) {
            axes[i] = normalize(SDL_GetJoystickAxis(joystick, i));
            // Some unmapped triggers rest at an endpoint instead of the middle.
            if (i < Integer.SIZE && SDL_GetJoystickAxisInitialState(joystick, i, initial)) {
                float rest = normalize(initial.get(0));
                if (rest <= -0.95f) {
                    axes[i] = Math.max(0, (axes[i] - rest) / (1 - rest));
                    triggers |= 1 << i;
                } else if (rest >= 0.95f) {
                    axes[i] = Math.min(0, (axes[i] - rest) / (1 + rest));
                    triggers |= 1 << i;
                }
            }
        }
        return new Gamepad(id, device.device(), false, rumble, digital, axes, triggers);
    }

    private static float normalize(short value) {
        return value < 0 ? value / 32768f : value / 32767f;
    }

    private static void addHat(Set<PadControl> pressed, int index, int directions, int mask, PadControl.Kind kind) {
        if ((directions & mask) != 0) {
            pressed.add(new PadControl(kind, index));
        }
    }
}
