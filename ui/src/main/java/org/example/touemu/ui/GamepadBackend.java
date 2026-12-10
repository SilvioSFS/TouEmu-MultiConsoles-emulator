package org.example.touemu.ui;

import org.lwjgl.glfw.GLFWGamepadState;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.example.touemu.ui.PadControl.Kind.AXIS_NEGATIVE;
import static org.example.touemu.ui.PadControl.Kind.AXIS_POSITIVE;
import static org.example.touemu.ui.PadControl.Kind.BUTTON;
import static org.example.touemu.ui.PadControl.Kind.HAT_DOWN;
import static org.example.touemu.ui.PadControl.Kind.HAT_LEFT;
import static org.example.touemu.ui.PadControl.Kind.HAT_RIGHT;
import static org.example.touemu.ui.PadControl.Kind.HAT_UP;
import static org.lwjgl.glfw.GLFW.*;

/** Polls GLFW on the Swing event dispatch thread without creating a GLFW window. */
final class GamepadBackend implements InputController.Gamepads {
    private static final float STICK_THRESHOLD = 0.60f;
    private static final float TRIGGER_THRESHOLD = 0.20f;

    private boolean initialized;
    private String error;

    record Gamepad(int id, String name, boolean standardized, Set<PadControl> pressed) {
        Gamepad {
            pressed = Set.copyOf(pressed);
        }
    }

    GamepadBackend() {
        try {
            glfwInitHint(GLFW_JOYSTICK_HAT_BUTTONS, GLFW_FALSE);
            initialized = glfwInit();
            if (!initialized) {
                error = glfwError();
            }
        } catch (LinkageError | IllegalStateException e) {
            error = "Não foi possível carregar as bibliotecas nativas de gamepad.";
        }
    }

    @Override
    public List<Gamepad> poll() {
        if (!initialized) {
            return List.of();
        }

        glfwPollEvents();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            GLFWGamepadState state = GLFWGamepadState.malloc(stack);
            List<Gamepad> connected = new ArrayList<>();
            for (int id = GLFW_JOYSTICK_1; id <= GLFW_JOYSTICK_LAST; id++) {
                if (glfwJoystickPresent(id)) {
                    boolean standardized = glfwJoystickIsGamepad(id);
                    Set<PadControl> pressed = standardized ? gamepadControls(id, state) : joystickControls(id);
                    String name = standardized ? glfwGetGamepadName(id) : glfwGetJoystickName(id);
                    if (glfwJoystickPresent(id)) {
                        connected.add(new Gamepad(id, name == null ? "Controle " + (id + 1) : name,
                                standardized, pressed));
                    }
                }
            }
            return List.copyOf(connected);
        }
    }

    @Override
    public String error() {
        return error;
    }

    @Override
    public void close() {
        if (initialized) {
            glfwTerminate();
            initialized = false;
        }
    }

    private static Set<PadControl> gamepadControls(int id, GLFWGamepadState state) {
        if (!glfwGetGamepadState(id, state)) {
            return Set.of();
        }

        Set<PadControl> pressed = new LinkedHashSet<>();
        for (int index = 0; index <= GLFW_GAMEPAD_BUTTON_LAST; index++) {
            if (state.buttons(index) == GLFW_PRESS) {
                pressed.add(new PadControl(BUTTON, index));
            }
        }
        for (int index = 0; index <= GLFW_GAMEPAD_AXIS_RIGHT_Y; index++) {
            addAxis(pressed, index, state.axes(index));
        }
        for (int index = GLFW_GAMEPAD_AXIS_LEFT_TRIGGER; index <= GLFW_GAMEPAD_AXIS_LAST; index++) {
            if (state.axes(index) > TRIGGER_THRESHOLD) {
                pressed.add(new PadControl(AXIS_POSITIVE, index));
            }
        }
        return pressed;
    }

    private static Set<PadControl> joystickControls(int id) {
        Set<PadControl> pressed = new LinkedHashSet<>();
        var buttons = glfwGetJoystickButtons(id);
        if (buttons != null) {
            for (int index = 0; index < buttons.remaining(); index++) {
                if (buttons.get(index) == GLFW_PRESS) {
                    pressed.add(new PadControl(BUTTON, index));
                }
            }
        }
        var axes = glfwGetJoystickAxes(id);
        if (axes != null) {
            for (int index = 0; index < axes.remaining(); index++) {
                addAxis(pressed, index, axes.get(index));
            }
        }
        var hats = glfwGetJoystickHats(id);
        if (hats != null) {
            for (int index = 0; index < hats.remaining(); index++) {
                int directions = hats.get(index);
                addHat(pressed, index, directions, GLFW_HAT_UP, HAT_UP);
                addHat(pressed, index, directions, GLFW_HAT_RIGHT, HAT_RIGHT);
                addHat(pressed, index, directions, GLFW_HAT_DOWN, HAT_DOWN);
                addHat(pressed, index, directions, GLFW_HAT_LEFT, HAT_LEFT);
            }
        }
        return pressed;
    }

    private static void addHat(Set<PadControl> pressed, int index, int directions,
                               int mask, PadControl.Kind kind) {
        if ((directions & mask) != 0) {
            pressed.add(new PadControl(kind, index));
        }
    }

    private static void addAxis(Set<PadControl> pressed, int index, float value) {
        if (value < -STICK_THRESHOLD) {
            pressed.add(new PadControl(AXIS_NEGATIVE, index));
        } else if (value > STICK_THRESHOLD) {
            pressed.add(new PadControl(AXIS_POSITIVE, index));
        }
    }

    private static String glfwError() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var description = stack.callocPointer(1);
            glfwGetError(description);
            String detail = MemoryUtil.memUTF8Safe(description.get(0));
            return detail == null ? "Não foi possível iniciar o GLFW." : "Gamepad indisponível: " + detail;
        }
    }
}
