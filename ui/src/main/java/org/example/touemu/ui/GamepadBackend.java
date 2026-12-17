package org.example.touemu.ui;

import org.lwjgl.sdl.SDL_GUID;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.io.IOException;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.example.touemu.ui.PadControl.Kind.*;
import static org.lwjgl.sdl.SDLError.SDL_GetError;
import static org.lwjgl.sdl.SDLEvents.SDL_PumpEvents;
import static org.lwjgl.sdl.SDLGUID.SDL_GUIDToString;
import static org.lwjgl.sdl.SDLGamepad.*;
import static org.lwjgl.sdl.SDLHints.SDL_HINT_JOYSTICK_ALLOW_BACKGROUND_EVENTS;
import static org.lwjgl.sdl.SDLHints.SDL_SetHint;
import static org.lwjgl.sdl.SDLInit.*;
import static org.lwjgl.sdl.SDLJoystick.*;
import static org.lwjgl.sdl.SDLPower.*;
import static org.lwjgl.sdl.SDLProperties.SDL_GetBooleanProperty;
import static org.lwjgl.sdl.SDLStdinc.SDL_free;

/** SDL gamepad mappings and raw joysticks, polled from a dedicated thread. */
final class GamepadBackend implements InputController.Gamepads {
    /** Family used by the diagnostics screen and the mapping wizard. */
    enum Model { XBOX, PLAYSTATION, SWITCH, GENERIC }

    /** How the controller reaches the computer, when the SDL reports it. */
    enum Connection { WIRED, WIRELESS, UNKNOWN }

    // Keep the indices of the standard buttons used in older controles.properties.
    private static final int[] STANDARD_BUTTONS = {
            SDL_GAMEPAD_BUTTON_SOUTH, SDL_GAMEPAD_BUTTON_EAST, SDL_GAMEPAD_BUTTON_WEST, SDL_GAMEPAD_BUTTON_NORTH,
            SDL_GAMEPAD_BUTTON_LEFT_SHOULDER, SDL_GAMEPAD_BUTTON_RIGHT_SHOULDER,
            SDL_GAMEPAD_BUTTON_BACK, SDL_GAMEPAD_BUTTON_START, SDL_GAMEPAD_BUTTON_GUIDE,
            SDL_GAMEPAD_BUTTON_LEFT_STICK, SDL_GAMEPAD_BUTTON_RIGHT_STICK,
            SDL_GAMEPAD_BUTTON_DPAD_UP, SDL_GAMEPAD_BUTTON_DPAD_RIGHT, SDL_GAMEPAD_BUTTON_DPAD_DOWN, SDL_GAMEPAD_BUTTON_DPAD_LEFT
    };

    record Gamepad(int id, ControlSettings.Device device, String guid, Model model, Connection connection,
                   boolean standardized, boolean rumble, int batteryPercent, boolean charging,
                   Set<PadControl> digital, float[] axes, int triggerAxes) {
        Set<PadControl> controls(InputBindings bindings) {
            Set<PadControl> pressed = new HashSet<>(digital);
            for (int i = 0; i < axes.length; i++) {
                float threshold = (i < Integer.SIZE && (triggerAxes & (1 << i)) != 0
                        ? bindings.triggerThreshold() : bindings.deadZoneFor(i)) / 100f;
                if (axes[i] <= -threshold) {
                    pressed.add(new PadControl(AXIS_NEGATIVE, i));
                } else if (axes[i] >= threshold) {
                    pressed.add(new PadControl(AXIS_POSITIVE, i));
                }
            }
            return pressed;
        }

        /** Human readable summary used by the device lists and the diagnostics screen. */
        String describe() {
            StringBuilder text = new StringBuilder(device.name());
            text.append(" — ").append(family());
            text.append(", ").append(switch (connection) {
                case WIRED -> "USB";
                case WIRELESS -> "Bluetooth";
                case UNKNOWN -> "conexão desconhecida";
            });
            if (batteryPercent >= 0) {
                text.append(", bateria ").append(batteryPercent).append('%');
                if (charging) {
                    text.append(" (carregando)");
                }
            }
            return text.toString();
        }

        /** Detected family shown to the user and by the mapping wizard. */
        String family() {
            return switch (model) {
                case XBOX -> "Xbox";
                case PLAYSTATION -> "PlayStation";
                case SWITCH -> "Switch";
                case GENERIC -> standardized ? "Genérico (mapeado)" : "Genérico (sem mapeamento)";
            };
        }
    }

    private record Connected(int id, long joystick, long gamepad, ControlSettings.Device device, String guid, String serial,
                             Model model, Connection connection) {
        void close() {
            if (gamepad != 0) {
                SDL_CloseGamepad(gamepad);
            } else {
                SDL_CloseJoystick(joystick);
            }
        }
    }

    private final Map<Integer, Connected> opened = new HashMap<>();
    private final Path mappingOverrides;
    private boolean initialized;
    private String error;
    private String overrideError;

    GamepadBackend() {
        this(null);
    }

    GamepadBackend(Path mappingOverrides) {
        this.mappingOverrides = mappingOverrides;
        try {
            SDL_SetHint(SDL_HINT_JOYSTICK_ALLOW_BACKGROUND_EVENTS, "1");
            initialized = SDL_InitSubSystem(SDL_INIT_GAMEPAD);
            if (initialized) {
                // Swing owns the window and focus. InputController gates gameplay on that focus.
                SDL_SetGamepadEventsEnabled(false);
                SDL_SetJoystickEventsEnabled(false);
                loadMappingOverrides();
            } else {
                error = "Gamepad indisponível: " + SDL_GetError();
            }
        } catch (LinkageError | IllegalStateException e) {
            error = "Não foi possível carregar o SDL para gamepads.";
        }
    }

    /** Adds each line of the overrides file to the SDL mapping database, keyed by GUID. */
    private void loadMappingOverrides() {
        if (mappingOverrides == null || !Files.isRegularFile(mappingOverrides)) {
            return;
        }
        try {
            int applied = 0;
            for (String line : Files.readAllLines(mappingOverrides, StandardCharsets.UTF_8)) {
                String mapping = line.strip();
                if (mapping.isEmpty() || mapping.startsWith("#")) {
                    continue;
                }
                if (SDL_AddGamepadMapping(mapping) >= 0) {
                    applied++;
                }
            }
            if (applied == 0) {
                overrideError = "Nenhum mapeamento válido em " + mappingOverrides + ".";
            }
        } catch (IOException e) {
            overrideError = "Não foi possível ler " + mappingOverrides + ".";
        }
    }

    String overrideError() {
        return overrideError;
    }

    @Override
    public synchronized List<Gamepad> poll() {
        if (!initialized) {
            return List.of();
        }
        // Pumping events is what lets SDL notice a controller connected after the init,
        // so the emulator can pick up a gamepad plugged in while it is already open.
        SDL_PumpEvents();
        SDL_UpdateJoysticks();
        IntBuffer ids = SDL_GetJoysticks();
        Set<Integer> present = new HashSet<>();
        Map<String, Connected> unique = new HashMap<>();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (ids != null) {
                for (int i = 0; i < ids.remaining(); i++) {
                    int id = ids.get(i);
                    Connected device = opened.computeIfAbsent(id, key -> open(key, stack));
                    if (device == null || !SDL_JoystickConnected(device.joystick())) {
                        continue;
                    }
                    present.add(id);
                    // The same controller can be listed twice, e.g. over USB and Bluetooth.
                    String dedupeKey = device.guid() + "|" + (device.serial() == null ? "" : device.serial());
                    unique.merge(dedupeKey, device, GamepadBackend::preferWired);
                }
            }
        } finally {
            if (ids != null) {
                SDL_free(ids);
            }
        }
        List<Gamepad> result = new ArrayList<>(unique.size());
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer percent = stack.mallocInt(1);
            for (Connected device : unique.values()) {
                result.add(sample(device, stack, percent));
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

    private static Connected preferWired(Connected first, Connected second) {
        if (first.connection() == Connection.WIRED) {
            return first;
        }
        if (second.connection() == Connection.WIRED) {
            return second;
        }
        return first.device().key().compareTo(second.device().key()) <= 0 ? first : second;
    }

    @Override
    public synchronized boolean rumble(int id, int strength, int milliseconds) {
        Connected device = opened.get(id);
        return device != null && SDL_RumbleJoystick(device.joystick(), (short) strength, (short) strength, milliseconds);
    }

    @Override
    public String error() {
        return error;
    }

    @Override
    public synchronized void close() {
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
        String guid = MemoryUtil.memUTF8(MemoryUtil.memAddress(encoded));
        String key = guid;
        String name = gamepad == 0 ? SDL_GetJoystickName(joystick) : SDL_GetGamepadName(gamepad);
        if (name == null || name.isBlank()) {
            name = "Controle " + Integer.toUnsignedString(id);
        }
        String serial = SDL_GetJoystickSerial(joystick);
        if (serial != null && !serial.isBlank()) {
            key += "-" + Base64.getUrlEncoder().withoutPadding().encodeToString(serial.getBytes(StandardCharsets.UTF_8));
        }
        Model model = gamepad == 0 ? Model.GENERIC : model(SDL_GetGamepadType(gamepad));
        return new Connected(id, joystick, gamepad, new ControlSettings.Device(key, name), guid, serial,
                model, connection(joystick));
    }

    private static Model model(int type) {
        return switch (type) {
            case SDL_GAMEPAD_TYPE_XBOX360, SDL_GAMEPAD_TYPE_XBOXONE -> Model.XBOX;
            case SDL_GAMEPAD_TYPE_PS3, SDL_GAMEPAD_TYPE_PS4, SDL_GAMEPAD_TYPE_PS5 -> Model.PLAYSTATION;
            case SDL_GAMEPAD_TYPE_NINTENDO_SWITCH_PRO, SDL_GAMEPAD_TYPE_NINTENDO_SWITCH_JOYCON_LEFT,
                 SDL_GAMEPAD_TYPE_NINTENDO_SWITCH_JOYCON_RIGHT, SDL_GAMEPAD_TYPE_NINTENDO_SWITCH_JOYCON_PAIR -> Model.SWITCH;
            default -> Model.GENERIC;
        };
    }

    private static Connection connection(long joystick) {
        return switch (SDL_GetJoystickConnectionState(joystick)) {
            case SDL_JOYSTICK_CONNECTION_WIRED -> Connection.WIRED;
            case SDL_JOYSTICK_CONNECTION_WIRELESS -> Connection.WIRELESS;
            default -> Connection.UNKNOWN;
        };
    }

    private static Gamepad sample(Connected device, MemoryStack stack, IntBuffer percent) {
        long joystick = device.joystick();
        long gamepad = device.gamepad();
        Set<PadControl> digital = new HashSet<>();
        boolean rumble = SDL_GetBooleanProperty(SDL_GetJoystickProperties(joystick), SDL_PROP_JOYSTICK_CAP_RUMBLE_BOOLEAN, false);
        int powerState = SDL_GetJoystickPowerInfo(joystick, percent);
        int battery = powerState == SDL_POWERSTATE_ERROR || powerState == SDL_POWERSTATE_UNKNOWN ? -1 : percent.get(0);
        boolean charging = powerState == SDL_POWERSTATE_CHARGING;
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
            return new Gamepad(device.id(), device.device(), device.guid(), device.model(), device.connection(),
                    true, rumble, battery, charging, digital, axes, triggers);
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
        return new Gamepad(device.id(), device.device(), device.guid(), device.model(), device.connection(),
                false, rumble, battery, charging, digital, axes, triggers);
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
