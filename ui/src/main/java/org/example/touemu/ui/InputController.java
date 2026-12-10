package org.example.touemu.ui;

import org.example.touemu.core.Input;
import org.example.touemu.core.Input.Button;

import javax.swing.MenuSelectionManager;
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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Collects Swing and GLFW input on the event dispatch thread. */
final class InputController implements AutoCloseable {
    interface Gamepads extends AutoCloseable {
        List<GamepadBackend.Gamepad> poll();
        String error();
        @Override
        void close();
    }

    private final Window window;
    private final Path settingsPath;
    private final Gamepads backend;
    private final Set<Integer> keys = new HashSet<>();
    private final EnumSet<Button> sent = EnumSet.noneOf(Button.class);
    private final KeyEventDispatcher dispatcher = this::dispatchKey;
    private final Timer timer = new Timer(16, event -> poll());
    private final WindowAdapter focusListener = new WindowAdapter() {
        @Override
        public void windowLostFocus(WindowEvent event) {
            keys.clear();
            applyButtons(Set.of());
        }
    };
    private InputBindings bindings;
    private String settingsError;
    private List<GamepadBackend.Gamepad> gamepads = List.of();
    private Input target;
    private boolean paused;

    InputController(Window window, Path settingsPath, Gamepads backend) {
        this.window = window;
        this.settingsPath = settingsPath;
        this.backend = backend;
        try {
            bindings = InputBindings.load(settingsPath);
        } catch (IOException e) {
            bindings = InputBindings.defaults();
            settingsError = "Não foi possível ler os controles em " + settingsPath + ".";
        }
        window.addWindowFocusListener(focusListener);
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(dispatcher);
        timer.start();
    }

    InputBindings bindings() {
        return bindings;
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

    void saveBindings(InputBindings updated) throws IOException {
        updated.save(settingsPath);
        bindings = updated;
        settingsError = null;
        keys.clear();
        refreshTarget();
    }

    void attach(Input input) {
        applyButtons(Set.of());
        target = input;
        refreshTarget();
    }

    void setPaused(boolean paused) {
        this.paused = paused;
        if (paused) {
            keys.clear();
        }
        refreshTarget();
    }

    private boolean dispatchKey(KeyEvent event) {
        int code = event.getKeyCode();
        if (event.getID() == KeyEvent.KEY_RELEASED) {
            if (keys.remove(code)) {
                refreshTarget();
                return gameplayFocused();
            }
            return false;
        }
        if (event.getID() != KeyEvent.KEY_PRESSED || !gameplayFocused()
                || event.isControlDown() || event.isAltDown() || event.isMetaDown()
                || !bindings.keys().containsValue(code)) {
            return false;
        }
        keys.add(code);
        refreshTarget();
        return true;
    }

    private void poll() {
        gamepads = backend.poll();
        refreshTarget();
    }

    private boolean gameplayFocused() {
        return !paused && target != null && window.isFocused()
                && MenuSelectionManager.defaultManager().getSelectedPath().length == 0;
    }

    private void refreshTarget() {
        if (gameplayFocused()) {
            applyButtons(pressedButtons(bindings, keys, gamepads));
        } else {
            applyButtons(Set.of());
        }
    }

    private void applyButtons(Set<Button> buttons) {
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

    static EnumSet<Button> pressedButtons(InputBindings bindings, Set<Integer> keys,
                                          List<GamepadBackend.Gamepad> pads) {
        EnumSet<Button> buttons = EnumSet.noneOf(Button.class);
        bindings.keys().forEach((button, code) -> {
            if (keys.contains(code)) {
                buttons.add(button);
            }
        });
        for (GamepadBackend.Gamepad pad : pads) {
            Map<Button, PadControl> mapping = pad.standardized() ? bindings.standard() : bindings.raw();
            mapping.forEach((button, control) -> {
                if (pad.pressed().contains(control)) {
                    buttons.add(button);
                }
            });
        }
        return buttons;
    }

    @Override
    public void close() {
        timer.stop();
        KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(dispatcher);
        window.removeWindowFocusListener(focusListener);
        attach(null);
        backend.close();
    }
}
