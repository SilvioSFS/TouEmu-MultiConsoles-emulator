package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.Input.Button;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.event.KeyEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import static org.example.touemu.ui.ControlAction.*;
import static org.example.touemu.ui.PadControl.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class ControlSettingsTest {
    @TempDir Path temporary;

    @Test
    void defaultN64GamepadSensitivityRecognizesModerateStickTravel() {
        var defaults = InputBindings.defaults(ConsoleType.N64, 1);
        assertEquals(20, defaults.deadZone());
        assertEquals(35, defaults.triggerThreshold());
        assertEquals(30, ExperimentalControls.stickAxis(Set.of(), STICK_RIGHT, STICK_LEFT,
                RIGHT, LEFT, 0.5f, defaults.deadZone(), false));
        assertEquals(30, ExperimentalControls.stickAxis(Set.of(), STICK_UP, STICK_DOWN,
                UP, DOWN, -0.5f, defaults.deadZone(), true));
    }

    @Test
    void n64DpadKeysAlsoMoveTheAnalogStickUsedByMenus() {
        assertEquals(80, ExperimentalControls.stickAxis(Set.of(UP), STICK_UP, STICK_DOWN,
                UP, DOWN, 0, 20, true));
        assertEquals(-80, ExperimentalControls.stickAxis(Set.of(LEFT), STICK_RIGHT, STICK_LEFT,
                RIGHT, LEFT, 0, 20, false));
        assertEquals(80, ExperimentalControls.stickAxis(Set.of(STICK_RIGHT, LEFT), STICK_RIGHT, STICK_LEFT,
                RIGHT, LEFT, 0, 20, false));
    }

    @Test
    void shortN64StartTapStaysPressedLongEnoughForGamePolling() {
        var defaults = InputBindings.defaults(ConsoleType.N64, 1);
        assertEquals(KeyEvent.VK_ENTER, defaults.keys().get(START));
        assertEquals(40_000_100L, ExperimentalControls.minimumStartReleaseDeadline(
                ConsoleType.N64, true, 100L, 110L));
        assertEquals(50_000_000L, ExperimentalControls.minimumStartReleaseDeadline(
                ConsoleType.N64, true, 100L, 50_000_000L));
        assertEquals(110L, ExperimentalControls.minimumStartReleaseDeadline(
                ConsoleType.NES, true, 100L, 110L));
        assertEquals(110L, ExperimentalControls.minimumStartReleaseDeadline(
                ConsoleType.N64, false, 100L, 110L));
    }

    @Test
    void legacyBindingsAndNewProfilesRoundTripIndependently() throws IOException {
        Path path = temporary.resolve("controles.properties");
        Files.writeString(path, """
                keyboard.A=68
                keyboard.B=none
                gamepad.standard.RIGHT=button:12
                gamepad.raw.UP=hat_up:0
                """);
        ControlSettings settings = ControlSettings.load(path);
        var device = new ControlSettings.Device("controle-a", "Controle A");
        var other = new ControlSettings.Device("controle-b", "Controle B");
        var legacy = settings.bindings(ConsoleType.GBC, 1, other);
        assertEquals(KeyEvent.VK_D, legacy.keys().get(A));
        assertFalse(legacy.keys().containsKey(B));
        assertEquals(new PadControl(BUTTON, 12), legacy.standard().get(RIGHT));
        assertEquals(new PadControl(HAT_UP, 0), legacy.raw().get(UP));
        assertEquals(KeyEvent.VK_F6, legacy.keys().get(FAST));

        settings.setBindings(ConsoleType.NES, 2, device, new InputBindings(Map.of(),
                Map.of(A, new PadControl(AXIS_POSITIVE, 4), PAUSE, new PadControl(BUTTON, 9)), Map.of(), 20, 70));
        settings.save(path);
        ControlSettings persisted = ControlSettings.load(path);
        assertEquals(legacy, persisted.bindings(ConsoleType.GBC, 1, other));
        assertTrue(!persisted.bindings(ConsoleType.GBA, 2, device).standard().containsKey(PAUSE));
        assertTrue(!persisted.bindings(ConsoleType.NES, 2, other).standard().containsKey(PAUSE));
        var selected = persisted.bindings(ConsoleType.NES, 2, device);
        assertEquals(20, selected.deadZone());
        assertEquals(70, selected.triggerThreshold());
        assertEquals(new PadControl(BUTTON, 9), selected.standard().get(PAUSE));
        assertEquals(device, persisted.savedDevices().get(0));
    }

    @Test
    void axesUseSeparateThresholdsAndGameplayWinsBindingConflicts() {
        var axis = new PadControl(AXIS_POSITIVE, 4);
        var hat = new PadControl(HAT_LEFT, 0);
        var settings = new InputBindings(Map.of(A, KeyEvent.VK_F6, FAST, KeyEvent.VK_F6), Map.of(),
                Map.of(A, axis, REWIND, axis, LEFT, hat), 35, 75);
        var gamepad = new GamepadBackend.Gamepad(1, new ControlSettings.Device("test", "Controle"),
                false, false, Set.of(hat), new float[] {0.5f, -0.1f, 0, 0, 0.70f}, 1 << 4);
        assertTrue(gamepad.controls(settings).contains(new PadControl(AXIS_POSITIVE, 0)));
        assertFalse(gamepad.controls(settings).contains(axis));
        settings = new InputBindings(settings.keys(), Map.of(), settings.raw(), 35, 65);
        var pressed = EnumSet.noneOf(ControlAction.class);
        settings.collectKeys(Set.of(KeyEvent.VK_F6), pressed);
        settings.collectPad(gamepad, pressed);
        assertEquals(EnumSet.of(A, LEFT), pressed);
    }

    @Test
    void turboStartsWithAPressAndIndependentNormalInputStaysHeld() {
        var turbo = new TurboButtons();
        assertEquals(EnumSet.of(Button.A), turbo.buttons(Set.of(TURBO_A), 100));
        assertTrue(turbo.buttons(Set.of(TURBO_A), 50_000_100).isEmpty());
        assertEquals(EnumSet.of(Button.A, Button.B), turbo.buttons(Set.of(A, TURBO_A, TURBO_B), 60_000_100));
        assertTrue(turbo.buttons(Set.of(), 70_000_100).isEmpty());
        assertEquals(EnumSet.of(Button.A), turbo.buttons(Set.of(TURBO_A), 75_000_100));
    }
}
