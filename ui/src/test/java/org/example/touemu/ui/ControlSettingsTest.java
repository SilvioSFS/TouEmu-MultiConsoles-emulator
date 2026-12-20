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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.example.touemu.ui.ControlAction.*;
import static org.example.touemu.ui.PadControl.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class ControlSettingsTest {
    @TempDir Path temporary;

    @Test
    void defaultN64GamepadSensitivityRecognizesModerateStickTravel() {
        var defaults = InputBindings.defaults(ConsoleType.N64, 1);
        assertEquals(20, defaults.deadZoneLeft());
        assertEquals(20, defaults.deadZoneRight());
        assertEquals(35, defaults.triggerThreshold());
        assertEquals(30, ExperimentalControls.stickAxis(Set.of(), STICK_RIGHT, STICK_LEFT,
                RIGHT, LEFT, 0.5f, defaults.deadZoneLeft(), false));
        assertEquals(30, ExperimentalControls.stickAxis(Set.of(), STICK_UP, STICK_DOWN,
                UP, DOWN, -0.5f, defaults.deadZoneLeft(), true));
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
                Map.of(A, new PadControl(AXIS_POSITIVE, 4), PAUSE, new PadControl(BUTTON, 9)), Map.of(), 20, 25, 70));
        settings.save(path);
        ControlSettings persisted = ControlSettings.load(path);
        assertEquals(legacy, persisted.bindings(ConsoleType.GBC, 1, other));
        assertTrue(!persisted.bindings(ConsoleType.GBA, 2, device).standard().containsKey(PAUSE));
        assertTrue(!persisted.bindings(ConsoleType.NES, 2, other).standard().containsKey(PAUSE));
        var selected = persisted.bindings(ConsoleType.NES, 2, device);
        assertEquals(20, selected.deadZoneLeft());
        assertEquals(25, selected.deadZoneRight());
        assertEquals(70, selected.triggerThreshold());
        assertEquals(new PadControl(BUTTON, 9), selected.standard().get(PAUSE));
        assertEquals(device, persisted.savedDevices().get(0));
    }

    @Test
    void axesUseSeparateThresholdsAndGameplayWinsBindingConflicts() {
        var axis = new PadControl(AXIS_POSITIVE, 4);
        var hat = new PadControl(HAT_LEFT, 0);
        var settings = new InputBindings(Map.of(A, KeyEvent.VK_F6, FAST, KeyEvent.VK_F6), Map.of(),
                Map.of(A, axis, REWIND, axis, LEFT, hat), 35, 35, 75);
        var gamepad = new GamepadBackend.Gamepad(1, new ControlSettings.Device("test", "Controle"),
                "test", GamepadBackend.Model.GENERIC, GamepadBackend.Connection.UNKNOWN,
                false, false, -1, false, Set.of(hat), new float[] {0.5f, -0.1f, 0, 0, 0.70f}, 1 << 4);
        assertTrue(gamepad.controls(settings).contains(new PadControl(AXIS_POSITIVE, 0)));
        assertFalse(gamepad.controls(settings).contains(axis));
        settings = new InputBindings(settings.keys(), Map.of(), settings.raw(), 35, 35, 65);
        var pressed = EnumSet.noneOf(ControlAction.class);
        settings.collectKeys(Set.of(KeyEvent.VK_F6), pressed);
        settings.collectPad(gamepad, pressed);
        assertEquals(EnumSet.of(A, LEFT), pressed);
    }

    @Test
    void leftAndRightSticksUseTheirOwnDeadZone() {
        var settings = new InputBindings(Map.of(), Map.of(), Map.of(), 30, 60, 35);
        assertEquals(30, settings.deadZoneFor(0));
        assertEquals(30, settings.deadZoneFor(1));
        assertEquals(60, settings.deadZoneFor(2));
        assertEquals(60, settings.deadZoneFor(3));
        // Same 0.40 travel: past the left zone (30%), below the right one (60%).
        var gamepad = gamepad(GamepadBackend.Model.XBOX, GamepadBackend.Connection.WIRELESS, true,
                Set.of(), new float[] {0.40f, 0, 0.40f, 0}, 0);
        var controls = gamepad.controls(settings);
        assertTrue(controls.contains(new PadControl(AXIS_POSITIVE, 0)));
        assertFalse(controls.contains(new PadControl(AXIS_POSITIVE, 2)));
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

    @Test
    void standardizedGamepadUsesLibraryLayoutForDpadAndN64Triggers() {
        var pad = gamepad(GamepadBackend.Model.XBOX, GamepadBackend.Connection.WIRELESS, true,
                Set.of(new PadControl(BUTTON, 0), new PadControl(BUTTON, 11), new PadControl(BUTTON, 12),
                        new PadControl(BUTTON, 13), new PadControl(BUTTON, 14)),
                new float[] {0, 0, 0, 0, 0.70f, 0}, (1 << 4) | (1 << 5));
        var pressed = EnumSet.noneOf(ControlAction.class);
        InputBindings.defaults(ConsoleType.N64, 1).collectPad(pad, pressed);
        assertEquals(EnumSet.of(A, UP, RIGHT, DOWN, LEFT, Z), pressed);
    }

    @Test
    void genericGamepadFallsBackToRawButtonsAndHat() {
        var pad = gamepad(GamepadBackend.Model.GENERIC, GamepadBackend.Connection.WIRELESS, false,
                Set.of(new PadControl(BUTTON, 0), new PadControl(HAT_UP, 0), new PadControl(HAT_RIGHT, 0)),
                new float[0], 0);
        var pressed = EnumSet.noneOf(ControlAction.class);
        InputBindings.defaults(ConsoleType.GBA, 1).collectPad(pad, pressed);
        assertEquals(EnumSet.of(A, UP, RIGHT), pressed);
    }

    @Test
    void gamepadFamilyAndDescriptionTellWhichModeTheControllerIsIn() {
        assertEquals("Xbox", gamepad(GamepadBackend.Model.XBOX, GamepadBackend.Connection.WIRED, true,
                Set.of(), new float[0], 0).family());
        assertEquals("PlayStation", gamepad(GamepadBackend.Model.PLAYSTATION, GamepadBackend.Connection.WIRELESS, true,
                Set.of(), new float[0], 0).family());
        assertEquals("Switch", gamepad(GamepadBackend.Model.SWITCH, GamepadBackend.Connection.WIRELESS, true,
                Set.of(), new float[0], 0).family());
        assertEquals("Genérico (sem mapeamento)", gamepad(GamepadBackend.Model.GENERIC,
                GamepadBackend.Connection.UNKNOWN, false, Set.of(), new float[0], 0).family());
        assertEquals("Genérico (mapeado)", gamepad(GamepadBackend.Model.GENERIC,
                GamepadBackend.Connection.UNKNOWN, true, Set.of(), new float[0], 0).family());

        var described = new GamepadBackend.Gamepad(1, new ControlSettings.Device("guid", "Nova Lite"),
                "guid", GamepadBackend.Model.PLAYSTATION, GamepadBackend.Connection.WIRELESS,
                true, true, 50, false, Set.of(), new float[0], 0).describe();
        assertTrue(described.contains("Nova Lite"));
        assertTrue(described.contains("PlayStation"));
        assertTrue(described.contains("Bluetooth"));
        assertTrue(described.contains("bateria 50%"));
        assertFalse(described.contains("carregando"));
    }

    @Test
    void deduplicateMergesUsbAndBluetoothSameSerialAcrossDifferentBusGuids() {
        var bt = new GamepadBackend.Identity("050000004c050000c405000000010000", "AA:BB:CC:11",
                "DualShock 4", GamepadBackend.Connection.WIRELESS);
        var usb = new GamepadBackend.Identity("030000004c050000c405000011010000", "aa:bb:cc:11",
                "DualShock 4", GamepadBackend.Connection.WIRED);
        var kept = GamepadBackend.deduplicate(List.of(bt, usb), Function.identity());
        assertEquals(List.of(usb), kept);
    }

    @Test
    void deduplicatePreservesTwoIdenticalControllersWithoutSerialAndMergesUsbPlusBluetooth() {
        var pad1Usb = new GamepadBackend.Identity("030000005e040000ea02000001000000", null,
                "Xbox Wireless Controller", GamepadBackend.Connection.WIRED);
        var pad2Usb = new GamepadBackend.Identity("030000005e040000ea02000001000000", "",
                "Xbox Wireless Controller", GamepadBackend.Connection.WIRED);
        assertEquals(2, GamepadBackend.deduplicate(List.of(pad1Usb, pad2Usb), Function.identity()).size());

        var pad1Bt = new GamepadBackend.Identity("050000005e040000ea02000001000000", null,
                "Xbox Wireless Controller", GamepadBackend.Connection.WIRELESS);
        var pad2Bt = new GamepadBackend.Identity("050000005e040000ea02000001000000", null,
                "Xbox Wireless Controller", GamepadBackend.Connection.WIRELESS);
        // 1 wired + 2 wireless -> merges 1 wireless duplicate with the wired one, keeps 2 distinct controllers.
        var merged = GamepadBackend.deduplicate(List.of(pad1Bt, pad1Usb, pad2Bt), Function.identity());
        assertEquals(2, merged.size());
        assertTrue(merged.contains(pad1Usb));
    }

    @Test
    void triggerNormalizationHandlesRestAtMinusOneZeroAndPlusOneAndDpadWorksAsAxis() {
        assertEquals(0.0f, GamepadBackend.normalizeTrigger(-1.0f, -1.0f), 1e-4f);
        assertEquals(0.5f, GamepadBackend.normalizeTrigger(0.0f, -1.0f), 1e-4f);
        assertEquals(1.0f, GamepadBackend.normalizeTrigger(1.0f, -1.0f), 1e-4f);
        assertEquals(0.4f, GamepadBackend.normalizeTrigger(0.4f, 0.0f), 1e-4f);
        assertEquals(0.0f, GamepadBackend.normalizeTrigger(1.0f, 1.0f), 1e-4f);
        assertEquals(-0.5f, GamepadBackend.normalizeTrigger(0.0f, 1.0f), 1e-4f);

        // Generic controller reporting D-pad on axes 6 and 7.
        var axisBindings = new InputBindings(Map.of(), Map.of(),
                Map.of(LEFT, new PadControl(AXIS_NEGATIVE, 6), RIGHT, new PadControl(AXIS_POSITIVE, 6),
                        UP, new PadControl(AXIS_NEGATIVE, 7), DOWN, new PadControl(AXIS_POSITIVE, 7)),
                20, 20, 35);
        var pad = gamepad(GamepadBackend.Model.GENERIC, GamepadBackend.Connection.WIRELESS, false,
                Set.of(), new float[] {0, 0, 0, 0, 0, 0, -1.0f, 1.0f}, 0);
        var pressed = EnumSet.noneOf(ControlAction.class);
        axisBindings.collectPad(pad, pressed);
        assertEquals(EnumSet.of(LEFT, DOWN), pressed);
    }

    @Test
    void modelClassificationRecognizesNameFallbackWithoutReclassifyingGenericAndroidMode() {
        assertEquals(GamepadBackend.Model.PLAYSTATION,
                GamepadBackend.classifyModel(0, "Sony DualSense Wireless Controller"));
        assertEquals(GamepadBackend.Model.XBOX,
                GamepadBackend.classifyModel(0, "Xbox One S Controller"));
        assertEquals(GamepadBackend.Model.SWITCH,
                GamepadBackend.classifyModel(0, "Nintendo Switch Pro Controller"));
        assertEquals(GamepadBackend.Model.GENERIC,
                GamepadBackend.classifyModel(0, "GameSir-Nova Lite"));
    }

    private static GamepadBackend.Gamepad gamepad(GamepadBackend.Model model, GamepadBackend.Connection connection,
                                                  boolean standardized, Set<PadControl> digital, float[] axes, int triggers) {
        return new GamepadBackend.Gamepad(1, new ControlSettings.Device("guid", "Controle"), "guid", model,
                connection, standardized, false, -1, false, digital, axes, triggers);
    }
}
