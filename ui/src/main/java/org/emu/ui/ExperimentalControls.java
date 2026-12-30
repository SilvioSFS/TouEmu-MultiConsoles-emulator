// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.ExperimentalConsole;
import org.emu.core.Input;
import org.emu.core.ConsoleType;
import org.emu.n64.N64Console;
import org.emu.n64.N64Controller;

import javax.swing.DefaultListCellRenderer;
import javax.swing.JComboBox;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.MenuSelectionManager;
import javax.swing.Timer;
import java.awt.Component;
import java.awt.GridLayout;
import java.awt.KeyEventDispatcher;
import java.awt.KeyboardFocusManager;
import java.awt.Window;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;

import static org.emu.ui.ControlAction.*;

final class ExperimentalControls implements AutoCloseable {
    private static final String AUTO = null;
    private static final String KEYBOARD_ONLY = "";
    private static final int NO_PAD = -1;
    private static final long N64_START_MIN_PRESS_NANOS = 40_000_000L;
    private final Window window;
    private final ConsoleType consoleType;
    private final InputController controls;
    private final Consumer<ControlAction> shortcuts;
    private final BooleanSupplier running;
    private final DesktopSettings preferences;
    private final InputController.SpeedShortcuts speed;
    private final Object inputLock = new Object();
    private final List<Port> ports = new ArrayList<>();
    private final Set<Integer> keys = new HashSet<>();
    private final Map<Integer, Long> n64StartPressedAt = new HashMap<>();
    private final Map<Integer, Long> pendingStartReleases = new HashMap<>();
    private final KeyEventDispatcher dispatcher = this::dispatch;
    private final Timer timer = new Timer(16, event -> update());
    private volatile boolean windowActive;
    private final WindowAdapter focus = new WindowAdapter() {
        @Override public void windowGainedFocus(WindowEvent event) {
            windowActive = active();
            update();
        }

        @Override public void windowLostFocus(WindowEvent event) {
            windowActive = false;
            synchronized (inputLock) {
                keys.clear();
                n64StartPressedAt.clear();
                pendingStartReleases.clear();
            }
            update();
        }
    };
    private EnumSet<ControlAction> previousShortcuts = EnumSet.noneOf(ControlAction.class);
    private boolean fast;

    ExperimentalControls(Window window, ExperimentalConsole console, InputController controls,
                         Consumer<ControlAction> shortcuts, BooleanSupplier running, DesktopSettings preferences) {
        this(window, console, controls, shortcuts, running, preferences, null);
    }

    ExperimentalControls(Window window, ExperimentalConsole console, InputController controls,
                         Consumer<ControlAction> shortcuts, BooleanSupplier running, DesktopSettings preferences,
                         InputController.SpeedShortcuts speed) {
        this.speed = speed;
        this.window = window;
        this.consoleType = console.type();
        this.controls = controls;
        this.shortcuts = shortcuts;
        this.running = running;
        this.preferences = preferences;
        ControlSettings settings = controls.settings();
        if (console instanceof N64Console n64) {
            for (int player = 1; player <= 4; player++) {
                N64Controller pad = n64.port(player);
                String prefix = "n64.port." + player + ".";
                pad.setConnected(preferences.flag(prefix + "connected", player == 1));
                pad.setAccessory(preferences.option(prefix + "accessory", N64Controller.Accessory.NONE));
                ports.add(new Port(player, pad, settings));
            }
        } else ports.add(new Port(1, console.input(), settings));
        window.addWindowFocusListener(focus);
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(dispatcher);
        timer.start();
    }

    ExperimentalControls(Window window, N64Controller pad, InputController controls,
                         Consumer<ControlAction> shortcuts, BooleanSupplier running, DesktopSettings preferences,
                         InputController.SpeedShortcuts speed) {
        this.speed = speed;
        this.window = window;
        this.consoleType = ConsoleType.N64;
        this.controls = controls;
        this.shortcuts = shortcuts;
        this.running = running;
        this.preferences = preferences;
        ports.add(new Port(1, pad, controls.settings()));
        window.addWindowFocusListener(focus);
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(dispatcher);
        timer.start();
    }

    void reloadProfiles() {
        var settings = controls.settings();
        synchronized (inputLock) {
            keys.clear();
            n64StartPressedAt.clear();
            pendingStartReleases.clear();
            for (Port port : ports) {
                port.settings = settings;
                port.keyboard = settings.bindings(consoleType, port.number, null);
                port.profiles.clear();
            }
        }
        update();
    }

    void setDsPeer(Input peer) {
        synchronized (inputLock) {
            if (ports.size() > 1) {
                Port previous = ports.remove(1);
                previous.update(false, null, System.nanoTime(), true);
            }
            if (peer != null) ports.add(new Port(2, peer, controls.settings()));
        }
    }

    static String n64AccessoryLabel(N64Controller.Accessory accessory) {
        if (accessory == null) return "Nenhum";
        return switch (accessory) {
            case NONE -> "Nenhum";
            case CONTROLLER_PAK -> "Controller Pak (32 KiB)";
            case RUMBLE_PAK -> "Rumble Pak";
        };
    }

    boolean fast() { return fast; }

    void assign() {
        JPanel panel = new JPanel(new GridLayout(0, consoleType == ConsoleType.N64 ? 4 : 2, 8, 6));
        List<GamepadBackend.Gamepad> pads = controls.gamepads();
        var choices = new ArrayList<JComboBox<Choice>>();
        var accessories = new ArrayList<JComboBox<N64Controller.Accessory>>();
        var connected = new ArrayList<JCheckBox>();
        for (Port port : ports) {
            panel.add(new JLabel("Jogador " + port.number));
            var chooser = new JComboBox<Choice>();
            chooser.addItem(new Choice(AUTO, "Automático + teclado"));
            chooser.addItem(new Choice(KEYBOARD_ONLY, "Somente teclado"));
            for (var pad : pads) chooser.addItem(new Choice(pad.device().key(), pad.describe()));
            boolean found = false;
            for (int index = 0; index < chooser.getItemCount(); index++) {
                if (Objects.equals(chooser.getItemAt(index).key(), port.assignment)) {
                    chooser.setSelectedIndex(index);
                    found = true;
                    break;
                }
            }
            if (!found) {
                var choice = new Choice(port.assignment, "Controle desconectado");
                chooser.addItem(choice);
                chooser.setSelectedItem(choice);
            }
            choices.add(chooser);
            panel.add(chooser);
            if (port.input instanceof N64Controller n64) {
                var check = new JCheckBox("Conectado", n64.connected());
                var accessory = new JComboBox<>(N64Controller.Accessory.values());
                accessory.setRenderer(new DefaultListCellRenderer() {
                    @Override
                    public Component getListCellRendererComponent(JList<?> list, Object value, int idx,
                                                                  boolean isSelected, boolean cellHasFocus) {
                        super.getListCellRendererComponent(list, value, idx, isSelected, cellHasFocus);
                        if (value instanceof N64Controller.Accessory acc) {
                            setText(n64AccessoryLabel(acc));
                        }
                        return this;
                    }
                });
                accessory.setSelectedItem(n64.accessory());
                connected.add(check);
                accessories.add(accessory);
                panel.add(check);
                panel.add(accessory);
            }
        }
        if (JOptionPane.showConfirmDialog(window, panel, "Atribuir controles",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return;
        Set<String> selected = new HashSet<>();
        for (var chooser : choices) {
            String key = ((Choice) chooser.getSelectedItem()).key();
            if (key != null && !key.isEmpty() && !selected.add(key)) {
                JOptionPane.showMessageDialog(window, "Atribua cada controle físico a apenas um jogador.");
                return;
            }
        }
        for (int index = 0; index < ports.size(); index++) {
            Port port = ports.get(index);
            port.assignment = ((Choice) choices.get(index).getSelectedItem()).key();
            if (port.input instanceof N64Controller n64) {
                n64.setAccessory((N64Controller.Accessory) accessories.get(index).getSelectedItem());
                n64.setConnected(connected.get(index).isSelected());
                String prefix = "n64.port." + port.number + ".";
                preferences.set(prefix + "connected", n64.connected());
                preferences.set(prefix + "accessory", n64.accessory());
            }
        }
        update();
    }

    private boolean dispatch(KeyEvent event) {
        int code = event.getKeyCode();
        boolean activeNow = active();
        windowActive = activeNow;
        if (event.getID() == KeyEvent.KEY_RELEASED) {
            synchronized (inputLock) {
                if (!keys.contains(code)) return false;
                long now = System.nanoTime();
                if (isN64StartKey(code)) {
                    long pressedAt = n64StartPressedAt.getOrDefault(code, now);
                    long releaseAt = minimumStartReleaseDeadline(consoleType, true, pressedAt, now);
                    if (releaseAt > now) pendingStartReleases.put(code, releaseAt);
                    else {
                        keys.remove(code);
                        n64StartPressedAt.remove(code);
                    }
                } else {
                    keys.remove(code);
                    n64StartPressedAt.remove(code);
                    pendingStartReleases.remove(code);
                }
            }
            return window.isFocused();
        }
        if (event.getID() != KeyEvent.KEY_PRESSED || !activeNow || event.isControlDown()
                || event.isAltDown() || event.isMetaDown()) return false;
        boolean added;
        synchronized (inputLock) {
            if (ports.stream().noneMatch(port -> port.keyboard.keys().containsValue(code))) return false;
            added = keys.add(code);
            pendingStartReleases.remove(code);
            if (added && isN64StartKey(code)) n64StartPressedAt.put(code, System.nanoTime());
        }
        if (added) update();
        return true;
    }

    private boolean isN64StartKey(int code) {
        if (consoleType != ConsoleType.N64) return false;
        return ports.stream().filter(port -> port.number == 1)
                .anyMatch(port -> Integer.valueOf(code).equals(port.keyboard.keys().get(START)));
    }

    static long minimumStartReleaseDeadline(ConsoleType type, boolean startKey, long pressedAt, long releasedAt) {
        return type == ConsoleType.N64 && startKey
                ? Math.max(releasedAt, pressedAt + N64_START_MIN_PRESS_NANOS) : releasedAt;
    }

    private boolean active() {
        return window.isFocused() && MenuSelectionManager.defaultManager().getSelectedPath().length == 0;
    }

    /** Delivers the latest polled gamepad and keyboard state to every port right before a frame. */
    void deliverBeforeFrame() {
        synchronized (inputLock) {
            boolean active = windowActive;
            long now = System.nanoTime();
            expirePendingStartsLocked(active, now);
            List<GamepadBackend.Gamepad> pads = controls.gamepads();
            Set<String> reserved = new HashSet<>();
            for (Port port : ports) if (port.connected() && port.assigned()) reserved.add(port.assignment);
            for (Port port : ports) {
                GamepadBackend.Gamepad pad = resolvePad(port, pads, reserved);
                port.update(active, pad, now, false);
            }
        }
    }

    private void expirePendingStartsLocked(boolean active, long now) {
        if (!active) return;
        var releases = pendingStartReleases.entrySet().iterator();
        while (releases.hasNext()) {
            var release = releases.next();
            if (release.getValue() <= now) {
                keys.remove(release.getKey());
                n64StartPressedAt.remove(release.getKey());
                releases.remove();
            }
        }
    }

    private static GamepadBackend.Gamepad resolvePad(Port port, List<GamepadBackend.Gamepad> pads, Set<String> reserved) {
        if (port.connected() && port.assignment == AUTO) {
            GamepadBackend.Gamepad pad = pads.stream()
                    .filter(device -> !reserved.contains(device.device().key())).findFirst().orElse(null);
            if (pad != null) reserved.add(pad.device().key());
            return pad;
        }
        if (port.connected() && port.assigned()) {
            String key = port.assignment;
            return pads.stream().filter(device -> device.device().key().equals(key)).findFirst().orElse(null);
        }
        return null;
    }

    private void update() {
        boolean active = active();
        windowActive = active;
        EnumSet<ControlAction> port1Actions = null;
        synchronized (inputLock) {
            if (!active) {
                keys.clear();
                n64StartPressedAt.clear();
                pendingStartReleases.clear();
            }
            long now = System.nanoTime();
            expirePendingStartsLocked(active, now);
            List<GamepadBackend.Gamepad> pads = controls.gamepads();
            Set<String> reserved = new HashSet<>();
            for (Port port : ports) if (port.connected() && port.assigned()) reserved.add(port.assignment);
            for (Port port : ports) {
                GamepadBackend.Gamepad pad = resolvePad(port, pads, reserved);
                var actions = port.update(active, pad, now, true);
                if (port.number == 1) {
                    port1Actions = actions;
                }
            }
        }
        if (port1Actions != null) {
            fast = port1Actions.contains(FAST);
            port1Actions.retainAll(SHORTCUTS);
            var held = previousShortcuts;
            previousShortcuts = port1Actions.clone();
            port1Actions.removeAll(held);
            if (speed != null) {
                boolean playing = running.getAsBoolean();
                speed.update(playing && fast, playing && port1Actions.contains(FAST), false);
                port1Actions.remove(FAST);
                port1Actions.remove(REWIND);
            }
            for (ControlAction shortcut : port1Actions) {
                javax.swing.SwingUtilities.invokeLater(() -> {
                    if (active()) shortcuts.accept(shortcut);
                });
            }
        }
    }

    @Override
    public void close() {
        timer.stop();
        windowActive = false;
        KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(dispatcher);
        window.removeWindowFocusListener(focus);
        synchronized (inputLock) {
            keys.clear();
            n64StartPressedAt.clear();
            pendingStartReleases.clear();
            for (Port port : ports) port.update(false, null, System.nanoTime(), true);
        }
    }

    private final class Port {
        final int number;
        final Input input;
        ControlSettings settings;
        InputBindings keyboard;
        final TurboButtons turbo = new TurboButtons();
        final Map<String, InputBindings> profiles = new HashMap<>();
        final EnumSet<Input.Button> previous = EnumSet.noneOf(Input.Button.class);
        String assignment = AUTO;
        int rumblingPad = NO_PAD;
        long renewRumble;

        Port(int number, Input input, ControlSettings settings) {
            this.number = number;
            this.input = input;
            this.settings = settings;
            keyboard = settings.bindings(consoleType, number, null);
        }

        boolean connected() {
            return !(input instanceof N64Controller pad) || pad.connected();
        }

        /** True when a specific device key (not automatic and not keyboard only) is assigned. */
        boolean assigned() {
            return assignment != null && !assignment.isEmpty();
        }

        EnumSet<ControlAction> update(boolean active, GamepadBackend.Gamepad pad, long now, boolean updateRumble) {
            var actions = EnumSet.noneOf(ControlAction.class);
            float[] axes = null;
            int deadZone = keyboard.deadZoneLeft();
            if (active) {
                keyboard.collectKeys(keys, actions);
                if (pad != null) {
                    InputBindings profile = profiles.computeIfAbsent(pad.device().key(),
                            ignored -> settings.bindings(consoleType, number, pad.device()));
                    profile.collectPad(pad, actions);
                    axes = pad.axes();
                    deadZone = profile.deadZoneLeft();
                }
            }
            if (!connected() || speed != null && !running.getAsBoolean()) {
                actions.retainAll(SHORTCUTS);
                axes = null;
            }
            var buttons = turbo.buttons(actions, now);
            for (Input.Button button : Input.Button.values()) {
                if (previous.contains(button) != buttons.contains(button)) input.setPressed(button, buttons.contains(button));
            }
            previous.clear();
            previous.addAll(buttons);
            if (input instanceof N64Controller n64) {
                float axisX = axes != null && axes.length >= 2 ? axes[0] : 0;
                float axisY = axes != null && axes.length >= 2 ? axes[1] : 0;
                int x = stickAxis(actions, STICK_RIGHT, STICK_LEFT, RIGHT, LEFT, axisX, deadZone, false);
                int y = stickAxis(actions, STICK_UP, STICK_DOWN, UP, DOWN, axisY, deadZone, true);
                n64.setStick(x, y);
                if (updateRumble) {
                    int rumble = active && running.getAsBoolean() && pad != null && pad.rumble() && n64.rumbling() ? pad.id() : NO_PAD;
                    if (rumble != rumblingPad) {
                        if (rumblingPad != NO_PAD) controls.rumblePad(rumblingPad, 0, 0);
                        rumblingPad = rumble;
                        renewRumble = 0;
                    }
                    if (rumble != NO_PAD && now >= renewRumble) {
                        controls.rumblePad(rumble, 0x5000, 140);
                        renewRumble = now + 80_000_000L;
                    }
                }
            }
            return actions;
        }
    }

    private static int step(Set<ControlAction> actions, ControlAction plus, ControlAction minus) {
        return (actions.contains(plus) ? 80 : 0) - (actions.contains(minus) ? 80 : 0);
    }

    static int stickAxis(Set<ControlAction> actions, ControlAction stickPlus, ControlAction stickMinus,
                         ControlAction dpadPlus, ControlAction dpadMinus, float axis, int deadZone, boolean invert) {
        int digitalStick = step(actions, stickPlus, stickMinus);
        if (digitalStick != 0) return digitalStick;
        int analog = axis(axis, deadZone);
        if (analog != 0) return invert ? -analog : analog;
        return step(actions, dpadPlus, dpadMinus);
    }

    private static int axis(float value, int deadZone) {
        float threshold = deadZone / 100f;
        float scaled = Math.max(0, (Math.abs(value) - threshold) / (1 - threshold));
        return Math.round(Math.copySign(scaled, value) * 80);
    }

    private record Choice(String key, String name) {
        @Override public String toString() { return name; }
    }
}
