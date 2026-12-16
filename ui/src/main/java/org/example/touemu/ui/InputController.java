package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.Input;
import org.example.touemu.core.Input.Button;
import org.example.touemu.n64.N64Console;
import org.example.touemu.n64.N64Controller;

import javax.swing.MenuSelectionManager;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.awt.KeyEventDispatcher;
import java.awt.KeyboardFocusManager;
import java.awt.Window;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.example.touemu.ui.ControlAction.*;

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
    private final Set<Integer> keys = new HashSet<>();
    private final EnumSet<Button> sent = EnumSet.noneOf(Button.class);
    private final EnumSet<Button> secondSent = EnumSet.noneOf(Button.class);
    private final Map<String, InputBindings> profiles = new HashMap<>();
    private final Map<String, InputBindings> secondProfiles = new HashMap<>();
    private final Timer timer = new Timer(16, event -> poll());
    private final KeyEventDispatcher dispatcher = this::dispatchKey;
    private final TurboButtons turbo = new TurboButtons();
    private final TurboButtons secondTurbo = new TurboButtons();
    private final Set<Integer> rumbling = new HashSet<>();
    private final WindowAdapter focusListener = new WindowAdapter() {
        @Override
        public void windowLostFocus(WindowEvent event) {
            keys.clear();
            refreshTarget();
        }
    };

    private ControlSettings settings;
    private InputBindings keyboard;
    private InputBindings secondKeyboard;
    private String settingsError;
    private List<GamepadBackend.Gamepad> gamepads = List.of();
    private EnumSet<ControlAction> previousShortcuts = EnumSet.noneOf(ControlAction.class);
    private ConsoleType consoleType;
    private Input target;
    private Input secondTarget;
    private Integer firstPad;
    private int secondPad;
    private ExperimentalControls n64Ports;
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
        reloadProfiles();
        window.addWindowFocusListener(focusListener);
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(dispatcher);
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

    void saveSettings(ControlSettings updated) throws IOException {
        updated.save(settingsPath);
        settings = updated.copy();
        settingsError = null;
        if (n64Ports != null) n64Ports.reloadProfiles();
        keys.clear();
        reloadProfiles();
        refreshTarget();
    }

    void attachN64(N64Console console, DesktopSettings preferences) {
        attach(ConsoleType.N64, null, null);
        n64Ports = new ExperimentalControls(window, console, this, commands, () -> !paused, preferences, speedShortcuts);
    }

    void attachN64Pad(N64Controller pad, DesktopSettings preferences) {
        attach(ConsoleType.N64, null, null);
        n64Ports = new ExperimentalControls(window, pad, this, commands, () -> !paused, preferences, speedShortcuts);
    }

    void assignN64() { n64Ports.assign(); }

    void attach(ConsoleType consoleType, Input input, Input secondInput) {
        if (n64Ports != null) {
            n64Ports.close();
            n64Ports = null;
        }
        applyButtons(target, sent, Set.of());
        applyButtons(secondTarget, secondSent, Set.of());
        target = input;
        secondTarget = secondInput;
        this.consoleType = consoleType;
        keys.clear();
        gameRumble = false;
        reloadProfiles();
        refreshTarget();
    }

    Integer firstPad() {
        return firstPad;
    }

    int secondPad() {
        return secondPad;
    }

    void assignPads(Integer first, int second) {
        firstPad = first;
        secondPad = second;
        refreshTarget();
    }

    void setPaused(boolean paused) {
        this.paused = paused;
        if (paused) {
            gameRumble = false;
        }
        refreshTarget();
    }

    void setRumble(boolean active) {
        gameRumble = active;
    }

    boolean rumblePad(int id, int strength, int milliseconds) {
        return backend.rumble(id, strength, milliseconds);
    }

    boolean testRumble(GamepadBackend.Gamepad pad) {
        return pad.rumble() && backend.rumble(pad.id(), 0x6000, 250);
    }

    private void reloadProfiles() {
        keyboard = settings.bindings(consoleType, 1, null);
        secondKeyboard = settings.bindings(consoleType, 2, null);
        profiles.clear();
        secondProfiles.clear();
    }

    private boolean dispatchKey(KeyEvent event) {
        if (n64Ports != null) return false;
        int code = event.getKeyCode();
        if (event.getID() == KeyEvent.KEY_RELEASED) {
            if (keys.remove(code)) {
                refreshTarget();
                return window.isFocused();
            }
            return false;
        }
        if (event.getID() != KeyEvent.KEY_PRESSED || !window.isFocused()
                || event.isControlDown() || event.isAltDown() || event.isMetaDown()
                || !(keyboard.keys().containsValue(code)
                || secondTarget != null && secondKeyboard.keys().containsValue(code))) {
            return false;
        }
        if (menuOpen() && !Integer.valueOf(code).equals(keyboard.keys().get(MENU))) {
            return false;
        }
        if ((target == null || paused) && SHORTCUTS.stream().noneMatch(action ->
                Integer.valueOf(code).equals(keyboard.keys().get(action)))) {
            return false;
        }
        if (keys.add(code)) {
            refreshTarget();
        }
        return true;
    }

    private void poll() {
        gamepads = backend.poll();
        refreshTarget();
    }

    private static boolean menuOpen() {
        return MenuSelectionManager.defaultManager().getSelectedPath().length != 0;
    }

    private void refreshTarget() {
        if (n64Ports != null) return;
        EnumSet<ControlAction> actions = EnumSet.noneOf(ControlAction.class);
        EnumSet<ControlAction> secondActions = EnumSet.noneOf(ControlAction.class);
        keyboard.collectKeys(keys, actions);
        if (secondTarget != null) {
            secondKeyboard.collectKeys(keys, secondActions);
        }
        for (GamepadBackend.Gamepad pad : gamepads) {
            if (secondTarget != null && pad.id() == secondPad) {
                secondProfiles.computeIfAbsent(pad.device().key(), key -> settings.bindings(consoleType, 2, pad.device()))
                        .collectPad(pad, secondActions);
            } else if (secondTarget == null || firstPad == null || pad.id() == firstPad) {
                profiles.computeIfAbsent(pad.device().key(), key -> settings.bindings(consoleType, 1, pad.device()))
                        .collectPad(pad, actions);
            }
        }

        boolean focused = window.isFocused();
        boolean menuOpen = menuOpen();
        boolean gameplay = focused && !menuOpen && !paused && target != null;
        long now = System.nanoTime();
        applyButtons(target, sent, turbo.buttons(gameplay ? actions : Set.of(), now));
        applyButtons(secondTarget, secondSent, secondTurbo.buttons(gameplay ? secondActions : Set.of(), now));

        EnumSet<ControlAction> pressed = actions.clone();
        pressed.retainAll(SHORTCUTS);
        pressed.removeAll(previousShortcuts);
        actions.retainAll(SHORTCUTS);
        previousShortcuts = actions;
        speedShortcuts.update(gameplay && actions.contains(FAST), gameplay && pressed.contains(FAST),
                gameplay && actions.contains(REWIND));

        if (focused) {
            for (ControlAction command : pressed) {
                if (command != FAST && command != REWIND && (!menuOpen || command == MENU)) {
                    SwingUtilities.invokeLater(() -> {
                        if (window.isFocused() && (!menuOpen() || command == MENU)) {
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
            rumbling.forEach(id -> backend.rumble(id, 0, 0));
            rumbling.clear();
            rumbleRenewal = 0;
            return;
        }
        long now = System.nanoTime();
        if (rumbleRenewal == 0 || now - rumbleRenewal >= 0) {
            rumbling.clear();
            for (GamepadBackend.Gamepad pad : gamepads) {
                boolean routesToFirst = secondTarget == null || pad.id() != secondPad
                        && (firstPad == null || pad.id() == firstPad);
                if (routesToFirst && pad.rumble() && backend.rumble(pad.id(), 0x5000, 140)) {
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
        timer.stop();
        KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(dispatcher);
        window.removeWindowFocusListener(focusListener);
        attach(null, null, null);
        backend.close();
    }
}
