// SPDX-License-Identifier: MIT
package org.emu.ui;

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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.emu.ui.PadControl.Kind.*;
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

    /** Identity fields used to deduplicate a controller seen simultaneously over USB and Bluetooth. */
    record Identity(String guid, String serial, String name, Connection connection) {}

    private static final class Connected {
        final int id;
        final long joystick;
        final long gamepad;
        final ControlSettings.Device device;
        final String guid;
        final String serial;
        final Model model;
        final Connection connection;
        int observedTriggerMask;
        final float[] observedTriggerRest = new float[32];
        boolean firstRawSample = true;

        Connected(int id, long joystick, long gamepad, ControlSettings.Device device, String guid, String serial,
                  Model model, Connection connection) {
            this.id = id;
            this.joystick = joystick;
            this.gamepad = gamepad;
            this.device = device;
            this.guid = guid;
            this.serial = serial;
            this.model = model;
            this.connection = connection;
        }

        int id() { return id; }
        long joystick() { return joystick; }
        long gamepad() { return gamepad; }
        ControlSettings.Device device() { return device; }
        String guid() { return guid; }
        Model model() { return model; }
        Connection connection() { return connection; }

        Identity identity() {
            return new Identity(guid, serial, device.name(), connection);
        }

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
        List<Connected> active = new ArrayList<>();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (ids != null) {
                for (int i = 0; i < ids.remaining(); i++) {
                    int id = ids.get(i);
                    Connected device = opened.computeIfAbsent(id, key -> open(key, stack));
                    if (device == null || !SDL_JoystickConnected(device.joystick())
                            || SDL_GetJoystickConnectionState(device.joystick()) == SDL_JOYSTICK_CONNECTION_INVALID) {
                        continue;
                    }
                    present.add(id);
                    active.add(device);
                }
            }
        } finally {
            if (ids != null) {
                SDL_free(ids);
            }
        }
        List<Connected> unique = deduplicate(active, Connected::identity);
        List<Gamepad> result = new ArrayList<>(unique.size());
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer percent = stack.mallocInt(1);
            for (Connected device : unique) {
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

    /**
     * Removes USB/Bluetooth duplicates of the same physical controller while preserving multiple
     * distinct controllers of the same model when they do not report serial numbers.
     */
    static <T> List<T> deduplicate(List<T> devices, Function<T, Identity> identityOf) {
        List<T> result = new ArrayList<>(devices.size());
        Map<String, Integer> bySerial = new HashMap<>();
        Map<String, Integer> wiredByHardware = new HashMap<>();
        List<T> wirelessWithoutSerial = new ArrayList<>();

        for (T device : devices) {
            Identity id = identityOf.apply(device);
            String serial = normalizeSerial(id.serial());
            if (!serial.isEmpty()) {
                Integer existingIndex = bySerial.get(serial);
                if (existingIndex == null) {
                    bySerial.put(serial, result.size());
                    result.add(device);
                } else {
                    T current = result.get(existingIndex);
                    if (preferSecond(identityOf.apply(current), id)) {
                        result.set(existingIndex, device);
                    }
                }
            } else if (id.connection() == Connection.WIRELESS) {
                wirelessWithoutSerial.add(device);
            } else {
                result.add(device);
                if (id.connection() == Connection.WIRED) {
                    String hardware = hardwareSignature(id.guid(), id.name());
                    if (!hardware.isEmpty()) {
                        wiredByHardware.merge(hardware, 1, Integer::sum);
                    }
                }
            }
        }

        // Pair each wireless no-serial controller against at most one wired counterpart of the same hardware.
        for (T device : wirelessWithoutSerial) {
            Identity id = identityOf.apply(device);
            String hardware = hardwareSignature(id.guid(), id.name());
            int wiredCount = wiredByHardware.getOrDefault(hardware, 0);
            if (!hardware.isEmpty() && wiredCount > 0) {
                wiredByHardware.put(hardware, wiredCount - 1);
            } else {
                result.add(device);
            }
        }
        return result;
    }

    private static boolean preferSecond(Identity first, Identity second) {
        if (first.connection() == Connection.WIRED) {
            return false;
        }
        if (second.connection() == Connection.WIRED) {
            return true;
        }
        return second.guid().compareTo(first.guid()) < 0;
    }

    private static String normalizeSerial(String serial) {
        return serial == null ? "" : serial.strip().toLowerCase(Locale.ROOT);
    }

    /** Extracts little-endian 16-bit Vendor ID from an SDL 32-hex GUID, or 0 if unavailable. */
    static int vendorId(String guid) {
        return parseLe16(guid, 8);
    }

    /** Extracts little-endian 16-bit Product ID from an SDL 32-hex GUID, or 0 if unavailable. */
    static int productId(String guid) {
        return parseLe16(guid, 16);
    }

    /** Extracts little-endian 16-bit bus type from an SDL 32-hex GUID (0x0003=USB, 0x0005=Bluetooth). */
    static int busType(String guid) {
        return parseLe16(guid, 0);
    }

    /** Formats VID:PID as uppercase hex (e.g. "054C:09CC"), or "desconhecido" when absent. */
    static String formatVidPid(String guid) {
        int vid = vendorId(guid);
        int pid = productId(guid);
        if (vid == 0 && pid == 0) {
            return "desconhecido";
        }
        return String.format(Locale.ROOT, "%04X:%04X", vid, pid);
    }

    private static int parseLe16(String guid, int offset) {
        if (guid == null || guid.length() < offset + 4) {
            return 0;
        }
        try {
            int lo = Integer.parseInt(guid.substring(offset, offset + 2), 16);
            int hi = Integer.parseInt(guid.substring(offset + 2, offset + 4), 16);
            return (hi << 8) | lo;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Extracts VID:PID from an SDL 32-hex GUID (ignoring bus type), or falls back to normalized name. */
    static String hardwareSignature(String guid, String name) {
        if (guid != null && guid.length() == 32) {
            String lower = guid.toLowerCase(Locale.ROOT);
            String vid = lower.substring(8, 12);
            String pid = lower.substring(16, 20);
            if (!"0000".equals(vid) || !"0000".equals(pid)) {
                return vid + ":" + pid;
            }
        }
        return name == null ? "" : name.strip().toLowerCase(Locale.ROOT);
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
        int sdlType = gamepad == 0 ? SDL_GAMEPAD_TYPE_UNKNOWN : SDL_GetGamepadType(gamepad);
        Model model = classifyModel(sdlType, name, guid, gamepad != 0);
        return new Connected(id, joystick, gamepad, new ControlSettings.Device(key, name), guid, serial,
                model, connection(joystick));
    }

    static Model classifyModel(int type, String name) {
        return classifyModel(type, name, null, true);
    }

    static Model classifyModel(int type, String name, String guid, boolean standardized) {
        Model fromType = switch (type) {
            case SDL_GAMEPAD_TYPE_XBOX360, SDL_GAMEPAD_TYPE_XBOXONE -> Model.XBOX;
            case SDL_GAMEPAD_TYPE_PS3, SDL_GAMEPAD_TYPE_PS4, SDL_GAMEPAD_TYPE_PS5 -> Model.PLAYSTATION;
            case SDL_GAMEPAD_TYPE_NINTENDO_SWITCH_PRO, SDL_GAMEPAD_TYPE_NINTENDO_SWITCH_JOYCON_LEFT,
                 SDL_GAMEPAD_TYPE_NINTENDO_SWITCH_JOYCON_RIGHT, SDL_GAMEPAD_TYPE_NINTENDO_SWITCH_JOYCON_PAIR -> Model.SWITCH;
            default -> Model.GENERIC;
        };
        if (fromType != Model.GENERIC) {
            return fromType;
        }
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        int vid = vendorId(guid);
        int bus = busType(guid);
        if (vid == 0x054c || lower.contains("dualshock") || lower.contains("dualsense")
                || lower.contains("playstation") || lower.contains("ps4") || lower.contains("ps5")
                || lower.contains("wireless controller")) {
            return Model.PLAYSTATION;
        }
        if (vid == 0x057e || lower.contains("switch") || lower.contains("pro controller")
                || lower.contains("joy-con") || lower.contains("nintendo")) {
            return Model.SWITCH;
        }
        if (vid == 0x045e || lower.contains("xbox") || lower.contains("x-box") || lower.contains("xinput")) {
            return Model.XBOX;
        }
        if (vid == 0x3537 || lower.contains("gamesir") || lower.contains("nova lite")) {
            if (lower.contains("android")) {
                return Model.GENERIC;
            }
            if (bus == 0x0003) {
                return Model.XBOX; // GameSir Nova Lite USB / 2.4 GHz receptor (XInput)
            }
            return Model.GENERIC; // Bluetooth Android / HID mode stays GENERIC without forcing Xbox
        }
        if (vid == 0x2dc8 || lower.contains("8bitdo")) {
            return standardized ? Model.XBOX : Model.GENERIC;
        }
        return Model.GENERIC;
    }

    /** Human-readable controller mode hint (covering GameSir Nova Lite's 4 modes and 8BitDo). */
    static String modeHint(Gamepad pad) {
        String lower = pad.device().name() == null ? "" : pad.device().name().toLowerCase(Locale.ROOT);
        int vid = vendorId(pad.guid());
        boolean gamesir = vid == 0x3537 || lower.contains("gamesir") || lower.contains("nova lite");
        if (gamesir) {
            if (pad.model() == Model.PLAYSTATION) return "GameSir Nova Lite — modo DS4 (PlayStation)";
            if (pad.model() == Model.SWITCH) return "GameSir Nova Lite — modo Switch Pro";
            if (pad.model() == Model.XBOX && pad.connection() != Connection.WIRELESS) {
                return "GameSir Nova Lite — modo receptor 2,4 GHz / USB (XInput)";
            }
            if (pad.model() == Model.XBOX) return "GameSir Nova Lite — modo XInput / Bluetooth";
            return "GameSir Nova Lite — modo Android / HID genérico";
        }
        if (vid == 0x2dc8 || lower.contains("8bitdo")) {
            return "8BitDo — " + pad.family();
        }
        return switch (pad.model()) {
            case PLAYSTATION -> lower.contains("wireless controller")
                    ? "PlayStation / DualShock 4 (compatível com GameSir modo DS4)"
                    : "PlayStation (DualShock / DualSense)";
            case SWITCH -> "Nintendo Switch Pro / Joy-Con (compatível com GameSir modo Switch)";
            case XBOX -> "Xbox / XInput (compatível com receptor GameSir)";
            case GENERIC -> pad.standardized() ? "Genérico padronizado via SDL" : "Genérico bruto (use Mapear controle)";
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
            float raw = normalize(SDL_GetJoystickAxis(joystick, i));
            // Some unmapped Bluetooth/evdev triggers rest at -1 or +1 instead of 0, and on Linux/BlueZ
            // SDL_GetJoystickAxisInitialState may omit the initial value: latch rest endpoint on first poll too.
            if (i < Integer.SIZE) {
                float rest = 0f;
                boolean isTrigger = false;
                if (SDL_GetJoystickAxisInitialState(joystick, i, initial)) {
                    rest = normalize(initial.get(0));
                    if (rest <= -0.95f || rest >= 0.95f) {
                        isTrigger = true;
                        device.observedTriggerMask |= 1 << i;
                        device.observedTriggerRest[i] = rest;
                    }
                }
                if (!isTrigger && device.firstRawSample && (raw <= -0.95f || raw >= 0.95f)) {
                    device.observedTriggerMask |= 1 << i;
                    device.observedTriggerRest[i] = raw;
                }
                if ((device.observedTriggerMask & (1 << i)) != 0) {
                    rest = device.observedTriggerRest[i];
                    raw = normalizeTrigger(raw, rest);
                    triggers |= 1 << i;
                }
            }
            axes[i] = raw;
        }
        device.firstRawSample = false;
        return new Gamepad(device.id(), device.device(), device.guid(), device.model(), device.connection(),
                false, rumble, battery, charging, digital, axes, triggers);
    }

    static float normalizeTrigger(float raw, float rest) {
        if (rest <= -0.95f) {
            return Math.max(0f, (raw - rest) / (1f - rest));
        }
        if (rest >= 0.95f) {
            return Math.min(0f, (raw - rest) / (1f + rest));
        }
        return raw;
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
