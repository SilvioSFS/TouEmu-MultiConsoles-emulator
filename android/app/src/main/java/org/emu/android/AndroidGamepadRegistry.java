// SPDX-License-Identifier: MIT
package org.emu.android;

import org.emu.core.ConsoleType;
import org.emu.core.Input.Button;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * Pure-Java registry for Android gamepads:
 * - Classifies controllers (Xbox, PlayStation, Switch, 8BitDo, GameSir Nova Lite 4 modes, Generic)
 * - Keeps stable player 1..4 assignments across Bluetooth sleep/disconnect/reconnect by descriptor
 * - Persists per-controller custom key mappings (from the step-by-step mapping wizard)
 * - Builds live diagnostic reports ready to copy to clipboard.
 */
final class AndroidGamepadRegistry {
    // Standard Android KeyEvent keycodes (kept as integer constants so this class stays pure Java).
    static final int KEYCODE_DPAD_UP = 19;
    static final int KEYCODE_DPAD_DOWN = 20;
    static final int KEYCODE_DPAD_LEFT = 21;
    static final int KEYCODE_DPAD_RIGHT = 22;
    static final int KEYCODE_BUTTON_A = 96;
    static final int KEYCODE_BUTTON_B = 97;
    static final int KEYCODE_BUTTON_C = 98;
    static final int KEYCODE_BUTTON_X = 99;
    static final int KEYCODE_BUTTON_Y = 100;
    static final int KEYCODE_BUTTON_Z = 101;
    static final int KEYCODE_BUTTON_L1 = 102;
    static final int KEYCODE_BUTTON_R1 = 103;
    static final int KEYCODE_BUTTON_L2 = 104;
    static final int KEYCODE_BUTTON_R2 = 105;
    static final int KEYCODE_BUTTON_THUMBL = 106;
    static final int KEYCODE_BUTTON_THUMBR = 107;
    static final int KEYCODE_BUTTON_START = 108;
    static final int KEYCODE_BUTTON_SELECT = 109;
    static final int KEYCODE_BUTTON_1 = 188;
    static final int KEYCODE_BUTTON_2 = 189;
    static final int KEYCODE_BUTTON_3 = 190;
    static final int KEYCODE_BUTTON_4 = 191;

    enum Kind {
        XBOX("Xbox"),
        PLAYSTATION("PlayStation"),
        SWITCH("Nintendo Switch"),
        GENERIC("Genérico");

        final String label;
        Kind(String label) { this.label = label; }
    }

    static final class DeviceInfo {
        final int deviceId;
        final String descriptor;
        final String name;
        final int vendorId;
        final int productId;
        final Kind kind;
        final String connectionHint;
        int player; // 1..4, or 0 if unassigned
        int batteryPercent = -1; // 0..100, or -1 if unavailable
        boolean connected = true;
        int lastButtonMask;
        float hatX, hatY, leftX, leftY, rightX, rightY, leftTrigger, rightTrigger;

        DeviceInfo(int deviceId, String descriptor, String name, int vendorId, int productId,
                   Kind kind, String connectionHint, int player) {
            this.deviceId = deviceId;
            this.descriptor = descriptor;
            this.name = name;
            this.vendorId = vendorId;
            this.productId = productId;
            this.kind = kind;
            this.connectionHint = connectionHint;
            this.player = player;
        }
    }

    private final Path profileFile;
    private final Properties savedProfiles = new Properties();
    private final Map<Integer, DeviceInfo> activeById = new LinkedHashMap<>();
    private final Map<String, Integer> rememberedPlayerByDescriptor = new HashMap<>();
    private final Map<String, EnumMap<Button, Integer>> customKeyMaps = new HashMap<>();

    AndroidGamepadRegistry(Path profileFile) {
        this.profileFile = profileFile;
        loadProfiles();
    }

    /** Classifies Xbox, PlayStation, Switch, 8BitDo, GameSir Nova Lite (4 modes) or generic. */
    static Kind classify(String rawName, int vendorId, int productId) {
        String name = rawName == null ? "" : rawName.toLowerCase(Locale.ROOT);
        if (vendorId == 0x054c || name.contains("dualshock") || name.contains("dualsense")
                || name.contains("ps4") || name.contains("ps5") || name.contains("playstation")) {
            return Kind.PLAYSTATION;
        }
        if (vendorId == 0x057e || name.contains("pro controller") || name.contains("joy-con")
                || name.contains("switch") || name.contains("nintendo")) {
            return Kind.SWITCH;
        }
        if (vendorId == 0x045e || name.contains("xbox") || name.contains("x-box")
                || name.contains("xinput")
                || (name.contains("gamesir-nova lite") && !name.contains("android"))
                || (vendorId == 0x3537 && !name.contains("android"))) {
            return Kind.XBOX;
        }
        if (vendorId == 0x2dc8 || name.contains("8bitdo")) {
            return Kind.XBOX;
        }
        if (name.contains("wireless controller")) {
            return Kind.PLAYSTATION;
        }
        return Kind.GENERIC;
    }

    synchronized DeviceInfo register(int deviceId, String descriptor, String name, int vendorId, int productId,
                                     String connectionHint, int batteryPercent) {
        String stableKey = stableKey(descriptor, name, vendorId, productId);
        Kind kind = classify(name, vendorId, productId);
        // Deduplicate stale entry with same descriptor (Bluetooth reconnect gets a new Android deviceId).
        activeById.values().removeIf(d -> d.descriptor.equals(stableKey) && d.deviceId != deviceId);
        int player = rememberedPlayerByDescriptor.getOrDefault(stableKey, 0);
        if (player == 0 || isPlayerTakenByAnother(player, stableKey)) {
            player = firstFreePlayer(stableKey);
        }
        if (player > 0) rememberedPlayerByDescriptor.put(stableKey, player);
        DeviceInfo info = new DeviceInfo(deviceId, stableKey,
                name == null || name.isBlank() ? "Gamepad #" + deviceId : name,
                vendorId, productId, kind, connectionHint == null ? "Bluetooth/USB" : connectionHint, player);
        info.batteryPercent = batteryPercent;
        activeById.put(deviceId, info);
        return info;
    }

    synchronized void unregister(int deviceId) {
        DeviceInfo removed = activeById.remove(deviceId);
        if (removed != null && removed.player > 0) {
            // Remember the player slot by descriptor so Bluetooth sleep/wake returns to the same player.
            rememberedPlayerByDescriptor.put(removed.descriptor, removed.player);
        }
    }

    synchronized DeviceInfo byDeviceId(int deviceId) {
        return activeById.get(deviceId);
    }

    synchronized List<DeviceInfo> connectedDevices() {
        return new ArrayList<>(activeById.values());
    }

    synchronized boolean hasConnectedGamepad() {
        return !activeById.isEmpty();
    }

    synchronized boolean needsAutoWizard(DeviceInfo info) {
        return info != null && info.kind == Kind.GENERIC && !hasCustomMapping(info.descriptor);
    }

    synchronized boolean hasCustomMapping(String descriptor) {
        EnumMap<Button, Integer> map = customKeyMaps.get(descriptor);
        return map != null && !map.isEmpty();
    }

    synchronized void assignPlayer(String descriptor, int player) {
        int clamped = Math.max(0, Math.min(4, player));
        if (clamped > 0) {
            for (DeviceInfo d : activeById.values()) {
                if (d.player == clamped && !d.descriptor.equals(descriptor)) {
                    d.player = 0;
                }
            }
            rememberedPlayerByDescriptor.put(descriptor, clamped);
        } else {
            rememberedPlayerByDescriptor.remove(descriptor);
        }
        for (DeviceInfo d : activeById.values()) {
            if (d.descriptor.equals(descriptor)) {
                d.player = clamped;
            }
        }
    }

    synchronized int playerForDevice(int deviceId) {
        DeviceInfo info = activeById.get(deviceId);
        return info == null ? 1 : Math.max(1, info.player);
    }

    synchronized void setCustomMapping(String descriptor, Map<Button, Integer> mapping) {
        EnumMap<Button, Integer> copy = new EnumMap<>(Button.class);
        if (mapping != null) copy.putAll(mapping);
        if (copy.isEmpty()) customKeyMaps.remove(descriptor);
        else customKeyMaps.put(descriptor, copy);
        saveProfiles();
    }

    synchronized void clearCustomMapping(String descriptor) {
        customKeyMaps.remove(descriptor);
        saveProfiles();
    }

    /** Maps an Android KeyEvent keyCode to a console Button respecting custom profiles and Switch layout. */
    synchronized Button mapKey(int deviceId, ConsoleType type, int keyCode) {
        DeviceInfo info = activeById.get(deviceId);
        if (info != null) {
            EnumMap<Button, Integer> custom = customKeyMaps.get(info.descriptor);
            if (custom != null && !custom.isEmpty()) {
                for (var entry : custom.entrySet()) {
                    if (entry.getValue() == keyCode) {
                        Button b = entry.getKey();
                        boolean hasXY = type == ConsoleType.NDS || type == ConsoleType.N3DS || type == ConsoleType.GAMECUBE;
                        if ((b == Button.X || b == Button.Y) && !hasXY) return null;
                        if (b == Button.Z && type != ConsoleType.N64 && type != ConsoleType.GAMECUBE) return null;
                        if ((b == Button.C_UP || b == Button.C_DOWN
                                || b == Button.C_LEFT || b == Button.C_RIGHT) && type != ConsoleType.N64) return null;
                        return b;
                    }
                }
            }
        }
        boolean switchSwap = info != null && info.kind == Kind.SWITCH;
        int normalized = keyCode;
        if (switchSwap) {
            // On Switch Pro / GameSir Nova Lite Switch mode, physical bottom/right are swapped vs Xbox/Android.
            if (keyCode == KEYCODE_BUTTON_A) normalized = KEYCODE_BUTTON_B;
            else if (keyCode == KEYCODE_BUTTON_B) normalized = KEYCODE_BUTTON_A;
            else if (keyCode == KEYCODE_BUTTON_X) normalized = KEYCODE_BUTTON_Y;
            else if (keyCode == KEYCODE_BUTTON_Y) normalized = KEYCODE_BUTTON_X;
        }
        return switch (normalized) {
            case KEYCODE_DPAD_UP -> Button.UP;
            case KEYCODE_DPAD_DOWN -> Button.DOWN;
            case KEYCODE_DPAD_LEFT -> Button.LEFT;
            case KEYCODE_DPAD_RIGHT -> Button.RIGHT;
            case KEYCODE_BUTTON_A, KEYCODE_BUTTON_1 -> Button.A;
            case KEYCODE_BUTTON_B, KEYCODE_BUTTON_2 -> Button.B;
            case KEYCODE_BUTTON_X, KEYCODE_BUTTON_3 ->
                    (type == ConsoleType.NDS || type == ConsoleType.N3DS || type == ConsoleType.GAMECUBE) ? Button.X : null;
            case KEYCODE_BUTTON_Y, KEYCODE_BUTTON_4 ->
                    (type == ConsoleType.NDS || type == ConsoleType.N3DS || type == ConsoleType.GAMECUBE) ? Button.Y : null;
            case KEYCODE_BUTTON_L2 -> type == ConsoleType.N64 ? Button.Z : Button.L;
            case KEYCODE_BUTTON_R2 -> type == ConsoleType.GAMECUBE ? Button.Z : Button.R;
            case KEYCODE_BUTTON_Z -> (type == ConsoleType.N64 || type == ConsoleType.GAMECUBE) ? Button.Z : null;
            case KEYCODE_BUTTON_L1 -> Button.L;
            case KEYCODE_BUTTON_R1 -> Button.R;
            case KEYCODE_BUTTON_START -> Button.START;
            case KEYCODE_BUTTON_SELECT -> Button.SELECT;
            default -> null;
        };
    }

    synchronized void updateMotionDiagnostics(int deviceId, float hatX, float hatY, float leftX, float leftY,
                                              float rightX, float rightY, float lt, float rt, int mask) {
        DeviceInfo info = activeById.get(deviceId);
        if (info == null) return;
        info.hatX = hatX;
        info.hatY = hatY;
        info.leftX = leftX;
        info.leftY = leftY;
        info.rightX = rightX;
        info.rightY = rightY;
        info.leftTrigger = lt;
        info.rightTrigger = rt;
        info.lastButtonMask = mask;
    }

    synchronized String diagnosticReport(ConsoleType console) {
        StringBuilder sb = new StringBuilder();
        sb.append("TouEmu Android — Diagnóstico de Controles\n");
        sb.append("Console ativo: ").append(console == null ? "Nenhum" : console.name()).append('\n');
        sb.append("Controles conectados: ").append(activeById.size()).append("\n\n");
        if (activeById.isEmpty()) {
            sb.append("Nenhum controle Bluetooth/USB detectado.\n");
            sb.append("Pareie o controle no Android e pressione qualquer botão.\n");
            return sb.toString();
        }
        for (DeviceInfo d : activeById.values()) {
            sb.append("• ").append(d.name).append('\n');
            sb.append("  Tipo detectado : ").append(d.kind.label).append('\n');
            sb.append("  Modo / Dica    : ").append(modeHint(d)).append('\n');
            sb.append("  Jogador        : ").append(d.player > 0 ? "Jogador " + d.player : "Não atribuído").append('\n');
            sb.append("  Instância ID   : ").append(d.deviceId).append('\n');
            sb.append("  VID:PID        : ").append(String.format(Locale.ROOT, "%04X:%04X", d.vendorId, d.productId)).append('\n');
            sb.append("  Descriptor     : ").append(d.descriptor).append('\n');
            sb.append("  Conexão        : ").append(d.connectionHint).append('\n');
            sb.append("  Perfil         : ").append(hasCustomMapping(d.descriptor) ? "Personalizado (salvo)" : "Padrão (" + d.kind.label + ")").append('\n');
            sb.append("  Bateria        : ").append(d.batteryPercent >= 0 ? d.batteryPercent + "%" : "Indisponível").append('\n');
            sb.append(String.format(Locale.ROOT,
                    "  Eixos          : Hat(%.2f, %.2f) L(%.2f, %.2f) R(%.2f, %.2f) LT=%.2f RT=%.2f%n",
                    d.hatX, d.hatY, d.leftX, d.leftY, d.rightX, d.rightY, d.leftTrigger, d.rightTrigger));
            sb.append("  Botões ativos  : ").append(formatButtons(d.lastButtonMask)).append("\n\n");
        }
        return sb.toString();
    }

    static String modeHint(DeviceInfo d) {
        String lower = d.name == null ? "" : d.name.toLowerCase(Locale.ROOT);
        boolean gamesir = d.vendorId == 0x3537 || lower.contains("gamesir") || lower.contains("nova lite");
        if (gamesir) {
            if (d.kind == Kind.PLAYSTATION) return "GameSir Nova Lite — modo DS4 (PlayStation)";
            if (d.kind == Kind.SWITCH) return "GameSir Nova Lite — modo Switch Pro";
            if (d.kind == Kind.GENERIC) return "GameSir Nova Lite — modo Android / HID genérico";
            return "GameSir Nova Lite — modo receptor / XInput";
        }
        if (d.vendorId == 0x2dc8 || lower.contains("8bitdo")) {
            return "8BitDo — " + d.kind.label;
        }
        return switch (d.kind) {
            case PLAYSTATION -> "PlayStation (DualShock / DualSense / modo DS4)";
            case SWITCH -> "Nintendo Switch Pro / Joy-Con (inversão A/B ativa)";
            case XBOX -> "Xbox / XInput";
            case GENERIC -> "Genérico (use Mapear controle para personalizar)";
        };
    }

    static String formatButtons(int mask) {
        if (mask == 0) return "nenhum";
        StringBuilder sb = new StringBuilder();
        for (Button b : Button.values()) {
            if ((mask & AndroidGamepadMapper.bit(b)) != 0) {
                if (!sb.isEmpty()) sb.append(", ");
                sb.append(b.name());
            }
        }
        return sb.toString();
    }

    static List<Button> wizardSteps(ConsoleType type) {
        if (type == ConsoleType.N64) {
            return List.of(Button.UP, Button.DOWN, Button.LEFT, Button.RIGHT,
                    Button.A, Button.B, Button.Z, Button.L, Button.R, Button.START,
                    Button.C_UP, Button.C_DOWN, Button.C_LEFT, Button.C_RIGHT);
        }
        if (type == ConsoleType.GAMECUBE) {
            return List.of(Button.UP, Button.DOWN, Button.LEFT, Button.RIGHT,
                    Button.A, Button.B, Button.X, Button.Y, Button.Z, Button.L, Button.R, Button.START);
        }
        if (type == ConsoleType.NDS || type == ConsoleType.N3DS) {
            return List.of(Button.UP, Button.DOWN, Button.LEFT, Button.RIGHT,
                    Button.A, Button.B, Button.X, Button.Y, Button.L, Button.R, Button.START, Button.SELECT);
        }
        return List.of(Button.UP, Button.DOWN, Button.LEFT, Button.RIGHT,
                Button.A, Button.B, Button.L, Button.R, Button.START, Button.SELECT);
    }

    private boolean isPlayerTakenByAnother(int player, String descriptor) {
        for (DeviceInfo d : activeById.values()) {
            if (d.player == player && !d.descriptor.equals(descriptor)) return true;
        }
        return false;
    }

    private int firstFreePlayer(String descriptor) {
        for (int p = 1; p <= 4; p++) {
            if (!isPlayerTakenByAnother(p, descriptor)) return p;
        }
        return 0;
    }

    private static String stableKey(String descriptor, String name, int vendorId, int productId) {
        if (descriptor != null && !descriptor.isBlank()) return descriptor.trim();
        return String.format(Locale.ROOT, "%04x:%04x:%s", vendorId, productId, name == null ? "gamepad" : name.trim());
    }

    private void loadProfiles() {
        if (profileFile == null || !Files.isRegularFile(profileFile)) return;
        try (InputStream in = Files.newInputStream(profileFile)) {
            savedProfiles.load(in);
            for (String key : savedProfiles.stringPropertyNames()) {
                int dot = key.lastIndexOf('.');
                if (dot <= 0) continue;
                String desc = key.substring(0, dot);
                String btnName = key.substring(dot + 1);
                try {
                    Button button = Button.valueOf(btnName);
                    int code = Integer.parseInt(savedProfiles.getProperty(key).trim());
                    customKeyMaps.computeIfAbsent(desc, k -> new EnumMap<>(Button.class)).put(button, code);
                } catch (IllegalArgumentException ignored) { }
            }
        } catch (IOException ignored) { }
    }

    private void saveProfiles() {
        if (profileFile == null) return;
        Properties out = new Properties();
        for (var entry : customKeyMaps.entrySet()) {
            for (var btn : entry.getValue().entrySet()) {
                out.setProperty(entry.getKey() + "." + btn.getKey().name(), Integer.toString(btn.getValue()));
            }
        }
        try {
            Path parent = profileFile.getParent();
            if (parent != null) Files.createDirectories(parent);
            Path tmp = Files.createTempFile(parent, ".touemu-pads-", ".tmp");
            try {
                try (OutputStream stream = Files.newOutputStream(tmp)) {
                    out.store(stream, "TouEmu Android gamepad profiles");
                }
                try {
                    Files.move(tmp, profileFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, profileFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException ignored) { }
    }
}
