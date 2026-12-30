// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.ConsoleType;
import org.emu.core.DeveloperDiagnostics;
import org.emu.core.Input;
import org.emu.core.Input.Button;
import org.emu.gamecube.GameCubeConsole;
import org.emu.gamecube.GameCubeController;
import org.emu.n3ds.N3dsConsole;
import org.emu.n64.N64Console;
import org.emu.n64.N64Controller;

import javax.swing.MenuSelectionManager;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.text.JTextComponent;
import java.awt.KeyEventDispatcher;
import java.awt.KeyboardFocusManager;
import java.awt.Window;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.emu.ui.ControlAction.*;

final class InputController implements AutoCloseable {
    interface Gamepads extends AutoCloseable {
        List<GamepadBackend.Gamepad> poll();
        String error();
        boolean rumble(int id, int strength, int milliseconds);
        @Override
        void close();
    }

    interface SpeedShortcuts {
        void update(boolean fastDown, boolean fastPressed, boolean rewindDown);
    }

    private final Window window;
    private final Path settingsPath;
    private final Gamepads backend;
    private final SpeedShortcuts speedShortcuts;
    private final Consumer<ControlAction> commands;
    private final Object inputLock = new Object();
    private final Set<Integer> keys = new HashSet<>();
    private final Set<String> promptedPads = new HashSet<>();
    private final EnumSet<Button> sent = EnumSet.noneOf(Button.class);
    private final EnumSet<Button> secondSent = EnumSet.noneOf(Button.class);
    private final Map<String, InputBindings> profiles = new HashMap<>();
    private final Map<String, InputBindings> secondProfiles = new HashMap<>();
    private final Timer timer = new Timer(16, event -> {
        refreshTarget();
        checkUnmapped();
    });
    private final KeyEventDispatcher dispatcher = this::dispatchKey;
    private final TurboButtons turbo = new TurboButtons();
    private final TurboButtons secondTurbo = new TurboButtons();
    private final Set<Integer> rumbling = new HashSet<>();
    private final Thread poller = new Thread(this::pollLoop, "TouEmu controles");
    private volatile boolean polling;
    private volatile boolean windowFocused;
    private volatile boolean menuSelected;
    private volatile boolean allowBackgroundInput;
    private volatile Window companionWindow;
    private final EnumMap<ControlAction, Long> injectedUntilNanos = new EnumMap<>(ControlAction.class);
    private final WindowAdapter focusListener = new WindowAdapter() {
        @Override
        public void windowGainedFocus(WindowEvent event) {
            windowFocused = true;
            refreshTarget();
        }

        @Override
        public void windowLostFocus(WindowEvent event) {
            boolean companion = isTargetOrCompanionWindow(event.getOppositeWindow());
            windowFocused = companion;
            if (!companion) {
                synchronized (inputLock) {
                    keys.clear();
                }
            }
            refreshTarget();
        }
    };

    private ControlSettings settings;
    private InputBindings keyboard;
    private InputBindings secondKeyboard;
    private String settingsError;
    private Set<String> savedDeviceKeys = Set.of();
    private boolean mappingWizardOpen;
    private volatile List<GamepadBackend.Gamepad> gamepads = List.of();
    private EnumSet<ControlAction> previousShortcuts = EnumSet.noneOf(ControlAction.class);
    private ConsoleType consoleType;
    private Input target;
    private Input secondTarget;
    private String firstKey;
    private String secondKey = "";
    private final String[] gameCubeKeys = { null, "", "", "" };
    private final boolean[] gameCubeConnected = { true, false, false, false };
    private final EnumSet<Button> thirdSent = EnumSet.noneOf(Button.class);
    private final EnumSet<Button> fourthSent = EnumSet.noneOf(Button.class);
    private final TurboButtons thirdTurbo = new TurboButtons();
    private final TurboButtons fourthTurbo = new TurboButtons();
    private final Map<String, InputBindings> thirdProfiles = new HashMap<>();
    private final Map<String, InputBindings> fourthProfiles = new HashMap<>();
    private ExperimentalControls n64Ports;
    private N3dsConsole n3dsTarget;
    private GameCubeConsole gameCubeTarget;
    private boolean paused;
    private boolean gameRumble;
    private long rumbleRenewal;

    InputController(Window window, Path settingsPath, Gamepads backend, SpeedShortcuts speedShortcuts,
                    Consumer<ControlAction> commands) {
        this.window = window;
        this.settingsPath = settingsPath;
        this.backend = backend;
        this.speedShortcuts = speedShortcuts;
        this.commands = commands;
        try {
            settings = ControlSettings.load(settingsPath);
        } catch (IOException e) {
            settings = new ControlSettings();
            settingsError = "Não foi possível ler os controles em " + settingsPath + ".";
        }
        savedDeviceKeys = savedKeys(settings);
        reloadProfiles();
        if (window != null) {
            window.addWindowFocusListener(focusListener);
            KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(dispatcher);
        }
        poller.setDaemon(true);
        polling = true;
        poller.start();
        timer.start();
    }

    ControlSettings settings() {
        return settings.copy();
    }

    ConsoleType consoleType() {
        return consoleType;
    }

    List<GamepadBackend.Gamepad> gamepads() {
        return gamepads;
    }

    String backendError() {
        return backend.error();
    }

    String settingsError() {
        return settingsError;
    }

    /** Keeps keyboard (from companion Dev dialog) and gamepad input active without main-window focus. */
    void setAllowBackgroundInput(boolean enabled) {
        this.allowBackgroundInput = enabled;
        refreshTarget();
    }

    boolean allowBackgroundInput() {
        return allowBackgroundInput;
    }

    /** Registers a companion window (e.g. DeveloperDiagnosticsDialog) whose focus preserves gameplay input. */
    void setCompanionWindow(Window companion) {
        this.companionWindow = companion;
    }

    /**
     * Injects a timed virtual button pulse directly into the active console (used by Developer Mode
     * "Injetar entrada" buttons). Directional pulses activate both D-pad and analog stick so menus
     * reading either input source respond reliably.
     */
    void injectPulse(ControlAction action, int durationMillis) {
        if (action == null) return;
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(40, durationMillis));
        synchronized (inputLock) {
            injectedUntilNanos.put(action, until);
            switch (action) {
                case UP -> injectedUntilNanos.put(STICK_UP, until);
                case DOWN -> injectedUntilNanos.put(STICK_DOWN, until);
                case LEFT -> injectedUntilNanos.put(STICK_LEFT, until);
                case RIGHT -> injectedUntilNanos.put(STICK_RIGHT, until);
                default -> { }
            }
        }
        deliverBeforeFrame();
    }

    private boolean isCompanionFocused() {
        Window comp = companionWindow;
        return comp != null && comp.isFocused();
    }

    private boolean isTargetOrCompanionWindow(Window candidate) {
        Window comp = companionWindow;
        for (Window w = candidate; w != null; w = w.getOwner()) {
            if (w == window || (comp != null && w == comp)) {
                return true;
            }
        }
        return false;
    }

    private boolean collectInjectedLocked(EnumSet<ControlAction> actions, long now) {
        if (injectedUntilNanos.isEmpty()) return false;
        boolean any = false;
        Iterator<Map.Entry<ControlAction, Long>> it = injectedUntilNanos.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<ControlAction, Long> e = it.next();
            if (e.getValue() <= now) {
                it.remove();
            } else {
                actions.add(e.getKey());
                any = true;
            }
        }
        return any;
    }

    /** Captures live host keyboard/gamepad -> logical actions -> logical buttons trace for Developer Mode. */
    DeveloperDiagnostics.HostInputTrace captureInputTrace() {
        String rawStr;
        String actionsStr;
        String buttonsStr;
        boolean focused = windowFocused;
        boolean menu = menuSelected;
        boolean isPaused;
        String consoleName;
        synchronized (inputLock) {
            isPaused = paused;
            consoleName = consoleType == null ? "-" : consoleType.name();
            StringBuilder raw = new StringBuilder();
            if (!keys.isEmpty()) {
                raw.append("Teclas[");
                boolean first = true;
                for (int code : keys) {
                    if (!first) raw.append(", ");
                    raw.append(KeyEvent.getKeyText(code));
                    first = false;
                }
                raw.append(']');
            }
            List<GamepadBackend.Gamepad> pads = gamepads;
            if (pads != null && !pads.isEmpty()) {
                for (int i = 0; i < pads.size(); i++) {
                    GamepadBackend.Gamepad pad = pads.get(i);
                    if (!raw.isEmpty()) raw.append(" | ");
                    raw.append("Pad").append(i + 1).append('(').append(pad.device().name()).append("):");
                    if (pad.digital().isEmpty()) {
                        raw.append("botões=nenhum");
                    } else {
                        raw.append("botões=").append(pad.digital().size());
                    }
                    float[] ax = pad.axes();
                    if (ax.length >= 2) {
                        raw.append(String.format(java.util.Locale.ROOT, " L=(%.2f,%.2f)", ax[0], ax[1]));
                    }
                }
            }
            long now = System.nanoTime();
            EnumSet<ControlAction> injectedNow = EnumSet.noneOf(ControlAction.class);
            for (var e : injectedUntilNanos.entrySet()) {
                if (e.getValue() > now) injectedNow.add(e.getKey());
            }
            if (!injectedNow.isEmpty()) {
                if (!raw.isEmpty()) raw.append(" | ");
                raw.append("Injetado").append(injectedNow);
            }
            rawStr = raw.isEmpty() ? "(nenhuma tecla ou gamepad pressionado)" : raw.toString();

            EnumSet<ControlAction> actions = EnumSet.noneOf(ControlAction.class);
            EnumSet<ControlAction> secondActions = EnumSet.noneOf(ControlAction.class);
            if (keyboard != null) {
                collectInputsLocked(actions, secondActions);
            }
            actions.addAll(injectedNow);
            actionsStr = actions.isEmpty() ? "(nenhuma)" : actions.toString();
            buttonsStr = sent.isEmpty() ? "(nenhum)" : sent.toString();
            if (allowBackgroundInput) {
                consoleName = consoleName + " [2º plano ativo]";
            }
        }
        return new DeveloperDiagnostics.HostInputTrace(
                rawStr, actionsStr, buttonsStr, focused || isCompanionFocused(), menu, isPaused, consoleName);
    }

    void saveSettings(ControlSettings updated) throws IOException {
        updated.save(settingsPath);
        ExperimentalControls ports;
        synchronized (inputLock) {
            settings = updated.copy();
            savedDeviceKeys = savedKeys(settings);
            settingsError = null;
            ports = n64Ports;
            keys.clear();
            reloadProfiles();
        }
        if (ports != null) ports.reloadProfiles();
        refreshTarget();
    }

    /** Opens the step by step mapping wizard; also used automatically for unknown controllers. */
    void mapController(Window owner) {
        mappingWizardOpen = true;
        try {
            new MappingWizard(owner, this).showDialog();
        } finally {
            mappingWizardOpen = false;
        }
    }

    private void checkUnmapped() {
        if (mappingWizardOpen || gamepads.isEmpty()) {
            return;
        }
        for (GamepadBackend.Gamepad pad : gamepads) {
            String key = pad.device().key();
            if (pad.standardized() || promptedPads.contains(key) || savedDeviceKeys.contains(key)) {
                continue;
            }
            promptedPads.add(key);
            SwingUtilities.invokeLater(() -> {
                if (!mappingWizardOpen) {
                    mapController(window);
                }
            });
            return;
        }
    }

    private static Set<String> savedKeys(ControlSettings settings) {
        Set<String> keys = new HashSet<>();
        for (ControlSettings.Device device : settings.savedDevices()) {
            keys.add(device.key());
        }
        return keys;
    }

    void attachN64(N64Console console, DesktopSettings preferences) {
        attach(ConsoleType.N64, null, null);
        ExperimentalControls ports = new ExperimentalControls(window, console, this, commands, () -> !paused, preferences, speedShortcuts);
        synchronized (inputLock) {
            n64Ports = ports;
        }
    }

    void attachN64Pad(N64Controller pad, DesktopSettings preferences) {
        attach(ConsoleType.N64, null, null);
        ExperimentalControls ports = new ExperimentalControls(window, pad, this, commands, () -> !paused, preferences, speedShortcuts);
        synchronized (inputLock) {
            n64Ports = ports;
        }
    }

    void assignN64() {
        ExperimentalControls ports;
        synchronized (inputLock) {
            ports = n64Ports;
        }
        if (ports != null) ports.assign();
    }

    void attach3ds(N3dsConsole console) {
        attach(ConsoleType.N3DS, console.input(), null);
        synchronized (inputLock) {
            n3dsTarget = console;
        }
    }

    void attachGameCube(GameCubeConsole console) {
        attach(ConsoleType.GAMECUBE, console.input(), console.secondInput());
        synchronized (inputLock) {
            gameCubeTarget = console;
            for (int p = 1; p <= 4; p++) {
                console.port(p).setConnected(gameCubeConnected[p - 1]);
            }
        }
    }

    void attach(ConsoleType consoleType, Input input, Input secondInput) {
        ExperimentalControls previous;
        synchronized (inputLock) {
            previous = n64Ports;
            GameCubeConsole previousGc = gameCubeTarget;
            n64Ports = null;
            n3dsTarget = null;
            gameCubeTarget = null;
            applyButtons(target, sent, Set.of());
            applyButtons(secondTarget, secondSent, Set.of());
            if (previousGc != null) {
                applyButtons(previousGc.port(3), thirdSent, Set.of());
                applyButtons(previousGc.port(4), fourthSent, Set.of());
            }
            target = input;
            secondTarget = secondInput;
            this.consoleType = consoleType;
            keys.clear();
            injectedUntilNanos.clear();
            gameRumble = false;
            reloadProfiles();
        }
        if (previous != null) {
            previous.close();
        }
        refreshTarget();
    }

    boolean hasSavedProfile(GamepadBackend.Gamepad pad) {
        return pad != null && savedDeviceKeys.contains(pad.device().key());
    }

    String assignedPlayerLabel(GamepadBackend.Gamepad pad) {
        if (pad == null) return "";
        String key = pad.device().key();
        synchronized (inputLock) {
            if (gameCubeTarget != null) {
                for (int p = 0; p < 4; p++) {
                    if (key.equals(gameCubeKeys[p])) return "GameCube Porta " + (p + 1);
                }
                if (gameCubeKeys[0] == null) return "GameCube Porta 1 (Automático)";
                return "Não atribuído";
            }
            if (secondTarget != null && key.equals(secondKey)) return "Jogador 2";
            if (key.equals(firstKey)) return "Jogador 1";
            return firstKey == null ? "Jogador 1 (Automático)" : "Não atribuído";
        }
    }

    String gameCubePortKey(int port) {
        synchronized (inputLock) {
            return gameCubeKeys[Math.max(0, Math.min(3, port - 1))];
        }
    }

    boolean gameCubePortConnected(int port) {
        synchronized (inputLock) {
            return gameCubeConnected[Math.max(0, Math.min(3, port - 1))];
        }
    }

    /** Assigns GameCube ports 1..4 by stable device key (GUID + serial) and connection flag. */
    void assignGameCubePorts(String[] keys, boolean[] connected) {
        synchronized (inputLock) {
            for (int i = 0; i < 4; i++) {
                gameCubeKeys[i] = keys[i];
                gameCubeConnected[i] = i == 0 || connected[i];
            }
            firstKey = gameCubeKeys[0];
            secondKey = gameCubeKeys[1] == null ? "" : gameCubeKeys[1];
        }
        refreshTarget();
    }

    /** Device key assigned to player 1, or empty for keyboard only, null for automatic. */
    String firstKey() {
        return firstKey;
    }

    /** Device key assigned to player 2, or empty for keyboard only. */
    String secondKey() {
        return secondKey;
    }

    /** Assigns players by stable device key (GUID + serial) so reconnection keeps the same slot. */
    void assignPads(String first, String second) {
        synchronized (inputLock) {
            firstKey = first;
            secondKey = second == null ? "" : second;
        }
        refreshTarget();
    }

    void setPaused(boolean paused) {
        synchronized (inputLock) {
            this.paused = paused;
            if (paused) {
                gameRumble = false;
            }
        }
        refreshTarget();
    }

    void setRumble(boolean active) {
        gameRumble = active;
    }

    boolean rumblePad(int id, int strength, int milliseconds) {
        return backend.rumble(id, scaled(strength), milliseconds);
    }

    boolean testRumble(GamepadBackend.Gamepad pad) {
        return pad.rumble() && backend.rumble(pad.id(), scaled(0x6000), 250);
    }

    /** Applies the global vibration intensity configured by the user (0–100%). */
    private int scaled(int strength) {
        return Math.max(0, strength * settings.rumbleIntensity() / 100);
    }

    private void reloadProfiles() {
        keyboard = settings.bindings(consoleType, 1, null);
        secondKeyboard = settings.bindings(consoleType, 2, null);
        profiles.clear();
        secondProfiles.clear();
        thirdProfiles.clear();
        fourthProfiles.clear();
    }

    private boolean dispatchKey(KeyEvent event) {
        synchronized (inputLock) {
            if (n64Ports != null) return false;
        }
        int code = event.getKeyCode();
        boolean mainFocused = window != null && window.isFocused();
        boolean compFocused = allowBackgroundInput && isCompanionFocused()
                && !(event.getComponent() instanceof JTextComponent);
        boolean focused = mainFocused || compFocused;
        windowFocused = focused;
        boolean menuOpen = menuOpen();
        menuSelected = menuOpen;
        if (event.getID() == KeyEvent.KEY_RELEASED) {
            boolean removed;
            synchronized (inputLock) {
                removed = keys.remove(code);
            }
            if (removed) {
                refreshTarget();
                return focused;
            }
            return false;
        }
        if (event.getID() != KeyEvent.KEY_PRESSED || !focused
                || event.isControlDown() || event.isAltDown() || event.isMetaDown()) {
            return false;
        }
        synchronized (inputLock) {
            if (!(keyboard.keys().containsValue(code)
                    || secondTarget != null && secondKeyboard.keys().containsValue(code))) {
                return false;
            }
            if (menuOpen && !Integer.valueOf(code).equals(keyboard.keys().get(MENU))) {
                return false;
            }
            if ((target == null || paused) && SHORTCUTS.stream().noneMatch(action ->
                    Integer.valueOf(code).equals(keyboard.keys().get(action)))) {
                return false;
            }
            if (!keys.add(code)) {
                return true;
            }
        }
        refreshTarget();
        return true;
    }

    private void pollLoop() {
        while (polling) {
            gamepads = backend.poll();
            try {
                Thread.sleep(4);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static boolean menuOpen() {
        return MenuSelectionManager.defaultManager().getSelectedPath().length != 0;
    }

    /**
     * Pushes the most recent polled controller and keyboard state directly to the console right
     * before a frame runs, avoiding waiting for the Swing EDT timer.
     */
    void deliverBeforeFrame() {
        ExperimentalControls ports;
        synchronized (inputLock) {
            ports = n64Ports;
            if (ports == null) {
                if (target == null) {
                    return;
                }
                EnumSet<ControlAction> actions = EnumSet.noneOf(ControlAction.class);
                EnumSet<ControlAction> secondActions = EnumSet.noneOf(ControlAction.class);
                boolean gameplay = (windowFocused || allowBackgroundInput) && !menuSelected && !paused;
                if (gameplay) {
                    collectInputsLocked(actions, secondActions);
                }
                long now = System.nanoTime();
                boolean hasInjected = !paused && collectInjectedLocked(actions, now);
                boolean activeDelivery = gameplay || hasInjected;
                applyButtons(target, sent, turbo.buttons(activeDelivery ? actions : Set.of(), now));
                applyButtons(secondTarget, secondSent, secondTurbo.buttons(gameplay ? secondActions : Set.of(), now));
                deliverNextGenAnalogsLocked(activeDelivery, gameplay, actions, now);
                return;
            }
        }
        ports.deliverBeforeFrame();
    }

    private GamepadBackend.Gamepad resolvePadForKeyLocked(String assignedKey, Set<String> reservedKeys) {
        if (assignedKey != null && assignedKey.isEmpty()) {
            return null; // keyboard only
        }
        if (assignedKey != null) {
            for (GamepadBackend.Gamepad pad : gamepads) {
                if (pad.device().key().equals(assignedKey)) {
                    return pad;
                }
            }
            return null;
        }
        for (GamepadBackend.Gamepad pad : gamepads) {
            if (!reservedKeys.contains(pad.device().key())) {
                return pad;
            }
        }
        return null;
    }

    private void deliverNextGenAnalogsLocked(boolean activeDelivery, boolean gameplay,
                                             EnumSet<ControlAction> actions, long now) {
        float kbStickX = (activeDelivery && actions.contains(STICK_RIGHT) ? 1f : 0f)
                - (activeDelivery && actions.contains(STICK_LEFT) ? 1f : 0f);
        float kbStickY = (activeDelivery && actions.contains(STICK_UP) ? 1f : 0f)
                - (activeDelivery && actions.contains(STICK_DOWN) ? 1f : 0f);
        if (n3dsTarget != null) {
            var in = n3dsTarget.n3dsInput();
            GamepadBackend.Gamepad pad = resolvePadForKeyLocked(firstKey, Set.of());
            if (!activeDelivery) {
                in.setCirclePad(0, 0);
                in.setCStick(0, 0);
                in.setZl(false);
                in.setZr(false);
            } else if (pad == null) {
                in.setCirclePadNormalized(kbStickX, kbStickY);
                in.setCStick(0, 0);
                in.setZl(false);
                in.setZr(false);
            } else {
                InputBindings b = profiles.computeIfAbsent(pad.device().key(),
                        ignored -> settings.bindings(consoleType, 1, pad.device()));
                float dzL = b.deadZoneLeft() / 100f;
                float dzR = b.deadZoneRight() / 100f;
                float trig = b.triggerThreshold() / 100f;
                float[] ax = pad.axes();
                float lx = ax.length > 0 ? applyDeadZone(ax[0], dzL) : 0f;
                float ly = ax.length > 1 ? -applyDeadZone(ax[1], dzL) : 0f;
                if (lx == 0f && ly == 0f) { lx = kbStickX; ly = kbStickY; }
                float rx = ax.length > 2 ? applyDeadZone(ax[2], dzR) : 0f;
                float ry = ax.length > 3 ? -applyDeadZone(ax[3], dzR) : 0f;
                in.setCirclePadNormalized(lx, ly);
                in.setCStickNormalized(rx, ry);
                in.setZl(ax.length > 4 && ax[4] >= trig);
                in.setZr(ax.length > 5 && ax[5] >= trig);
            }
        } else if (gameCubeTarget != null) {
            Set<String> reserved = new HashSet<>();
            for (String k : gameCubeKeys) {
                if (k != null && !k.isEmpty()) reserved.add(k);
            }
            for (int p = 1; p <= 4; p++) {
                GameCubeController port = gameCubeTarget.port(p);
                GamepadBackend.Gamepad pad = resolvePadForKeyLocked(gameCubeKeys[p - 1], reserved);
                if (pad != null) reserved.add(pad.device().key());
                boolean connected = p == 1 || gameCubeConnected[p - 1] || pad != null;
                port.setConnected(connected);
                if (p >= 3) {
                    EnumSet<ControlAction> pActions = EnumSet.noneOf(ControlAction.class);
                    if (gameplay && pad != null) {
                        Map<String, InputBindings> map = p == 3 ? thirdProfiles : fourthProfiles;
                        final int playerNum = p;
                        map.computeIfAbsent(pad.device().key(),
                                ignored -> settings.bindings(consoleType, playerNum, pad.device()))
                                .collectPad(pad, pActions);
                    }
                    applyButtons(port, p == 3 ? thirdSent : fourthSent,
                            (p == 3 ? thirdTurbo : fourthTurbo).buttons(gameplay ? pActions : Set.of(), now));
                }
                boolean deliver = p == 1 ? activeDelivery : gameplay;
                if (!deliver) {
                    port.setMainStick(GameCubeController.CENTER, GameCubeController.CENTER);
                    port.setCStick(GameCubeController.CENTER, GameCubeController.CENTER);
                    port.setTriggers(0, 0);
                } else if (pad == null) {
                    if (p == 1) {
                        port.setMainStickNormalized(kbStickX, kbStickY);
                    } else {
                        port.setMainStick(GameCubeController.CENTER, GameCubeController.CENTER);
                    }
                    port.setCStick(GameCubeController.CENTER, GameCubeController.CENTER);
                    port.setTriggers(0, 0);
                } else {
                    final int playerNum = p;
                    Map<String, InputBindings> map = p == 1 ? profiles : p == 2 ? secondProfiles : p == 3 ? thirdProfiles : fourthProfiles;
                    InputBindings b = map.computeIfAbsent(pad.device().key(),
                            ignored -> settings.bindings(consoleType, playerNum, pad.device()));
                    float dzL = b.deadZoneLeft() / 100f;
                    float dzR = b.deadZoneRight() / 100f;
                    float[] ax = pad.axes();
                    float lx = ax.length > 0 ? applyDeadZone(ax[0], dzL) : 0f;
                    float ly = ax.length > 1 ? -applyDeadZone(ax[1], dzL) : 0f;
                    if (p == 1 && lx == 0f && ly == 0f) { lx = kbStickX; ly = kbStickY; }
                    float rx = ax.length > 2 ? applyDeadZone(ax[2], dzR) : 0f;
                    float ry = ax.length > 3 ? -applyDeadZone(ax[3], dzR) : 0f;
                    float lt = ax.length > 4 ? Math.max(0f, ax[4]) : 0f;
                    float rt = ax.length > 5 ? Math.max(0f, ax[5]) : 0f;
                    port.setMainStickNormalized(lx, ly);
                    port.setCStickNormalized(rx, ry);
                    port.setTriggersNormalized(lt, rt);
                    if (p == 1) gameRumble = port.isRumbleActive();
                }
            }
        } else if (target instanceof GameCubeController port) {
            GamepadBackend.Gamepad pad = resolvePadForKeyLocked(firstKey, Set.of());
            if (!activeDelivery) {
                port.setMainStick(GameCubeController.CENTER, GameCubeController.CENTER);
                port.setCStick(GameCubeController.CENTER, GameCubeController.CENTER);
                port.setTriggers(0, 0);
            } else if (pad == null) {
                port.setMainStickNormalized(kbStickX, kbStickY);
                port.setCStick(GameCubeController.CENTER, GameCubeController.CENTER);
                port.setTriggers(0, 0);
            } else {
                InputBindings b = profiles.computeIfAbsent(pad.device().key(),
                        ignored -> settings.bindings(consoleType, 1, pad.device()));
                float dzL = b.deadZoneLeft() / 100f;
                float dzR = b.deadZoneRight() / 100f;
                float[] ax = pad.axes();
                float lx = ax.length > 0 ? applyDeadZone(ax[0], dzL) : 0f;
                float ly = ax.length > 1 ? -applyDeadZone(ax[1], dzL) : 0f;
                if (lx == 0f && ly == 0f) { lx = kbStickX; ly = kbStickY; }
                float rx = ax.length > 2 ? applyDeadZone(ax[2], dzR) : 0f;
                float ry = ax.length > 3 ? -applyDeadZone(ax[3], dzR) : 0f;
                float lt = ax.length > 4 ? Math.max(0f, ax[4]) : 0f;
                float rt = ax.length > 5 ? Math.max(0f, ax[5]) : 0f;
                port.setMainStickNormalized(lx, ly);
                port.setCStickNormalized(rx, ry);
                port.setTriggersNormalized(lt, rt);
            }
        }
    }

    private static float applyDeadZone(float value, float dz) {
        return Math.abs(value) < dz ? 0f : value;
    }

    private void collectInputsLocked(EnumSet<ControlAction> actions, EnumSet<ControlAction> secondActions) {
        keyboard.collectKeys(keys, actions);
        if (secondTarget != null) {
            secondKeyboard.collectKeys(keys, secondActions);
        }
        for (GamepadBackend.Gamepad pad : gamepads) {
            String key = pad.device().key();
            if (gameCubeTarget != null && (key.equals(gameCubeKeys[2]) || key.equals(gameCubeKeys[3]))) {
                continue; // routed exclusively to GameCube ports 3 and 4
            }
            if (secondTarget != null && key.equals(secondKey)) {
                secondProfiles.computeIfAbsent(key, ignored -> settings.bindings(consoleType, 2, pad.device()))
                        .collectPad(pad, secondActions);
            } else if (secondTarget == null || firstKey == null || key.equals(firstKey)) {
                profiles.computeIfAbsent(key, ignored -> settings.bindings(consoleType, 1, pad.device()))
                        .collectPad(pad, actions);
            }
        }
    }

    private void refreshTarget() {
        boolean mainFocused = window != null && window.isFocused();
        boolean focused = mainFocused || (allowBackgroundInput && isCompanionFocused());
        boolean menuOpen = menuOpen();
        windowFocused = focused;
        menuSelected = menuOpen;
        EnumSet<ControlAction> actions = EnumSet.noneOf(ControlAction.class);
        EnumSet<ControlAction> secondActions = EnumSet.noneOf(ControlAction.class);
        boolean gameplay;
        synchronized (inputLock) {
            if (n64Ports != null) return;
            gameplay = (focused || allowBackgroundInput) && !menuOpen && !paused && target != null;
            if (gameplay || mainFocused) {
                collectInputsLocked(actions, secondActions);
            }
            long now = System.nanoTime();
            boolean hasInjected = !paused && target != null && collectInjectedLocked(actions, now);
            boolean activeDelivery = gameplay || hasInjected;
            applyButtons(target, sent, turbo.buttons(activeDelivery ? actions : Set.of(), now));
            applyButtons(secondTarget, secondSent, secondTurbo.buttons(gameplay ? secondActions : Set.of(), now));
            deliverNextGenAnalogsLocked(activeDelivery, gameplay, actions, now);
        }

        EnumSet<ControlAction> pressed = actions.clone();
        pressed.retainAll(SHORTCUTS);
        pressed.removeAll(previousShortcuts);
        actions.retainAll(SHORTCUTS);
        previousShortcuts = actions;
        speedShortcuts.update(gameplay && actions.contains(FAST), gameplay && pressed.contains(FAST),
                gameplay && actions.contains(REWIND));

        if (mainFocused) {
            for (ControlAction command : pressed) {
                if (command != FAST && command != REWIND && (!menuOpen || command == MENU)) {
                    SwingUtilities.invokeLater(() -> {
                        if (window != null && window.isFocused() && (!menuOpen() || command == MENU)) {
                            commands.accept(command);
                        }
                    });
                }
            }
        }
        refreshRumble(gameplay && gameRumble && !actions.contains(REWIND));
    }

    private void refreshRumble(boolean active) {
        if (!active) {
            rumbling.forEach(id -> rumblePad(id, 0, 0));
            rumbling.clear();
            rumbleRenewal = 0;
            return;
        }
        long now = System.nanoTime();
        if (rumbleRenewal == 0 || now - rumbleRenewal >= 0) {
            rumbling.clear();
            for (GamepadBackend.Gamepad pad : gamepads) {
                String key = pad.device().key();
                boolean routesToFirst = secondTarget == null || !key.equals(secondKey)
                        && (firstKey == null || key.equals(firstKey));
                if (routesToFirst && pad.rumble() && rumblePad(pad.id(), 0x5000, 140)) {
                    rumbling.add(pad.id());
                }
            }
            rumbleRenewal = now + 80_000_000L;
        }
    }

    private static void applyButtons(Input target, EnumSet<Button> sent, Set<Button> buttons) {
        if (target != null) {
            for (Button button : Button.values()) {
                if (sent.contains(button) != buttons.contains(button)) {
                    target.setPressed(button, buttons.contains(button));
                }
            }
        }
        sent.clear();
        sent.addAll(buttons);
    }

    @Override
    public void close() {
        polling = false;
        poller.interrupt();
        timer.stop();
        if (window != null) {
            KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(dispatcher);
            window.removeWindowFocusListener(focusListener);
        }
        attach(null, null, null);
        backend.close();
    }
}
