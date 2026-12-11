package org.example.touemu.ui;

import org.example.touemu.core.RomLoader;
import org.example.touemu.gbc.GbcConsole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.sdl.SDL_VirtualJoystickDesc;
import org.lwjgl.sdl.SDL_VirtualJoystickDescRumbleCallback;
import org.lwjgl.system.MemoryStack;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.concurrent.atomic.AtomicInteger;

import static org.example.touemu.ui.ControlAction.A;
import static org.example.touemu.ui.ControlAction.LEFT;
import static org.example.touemu.ui.ControlAction.RIGHT;
import static org.example.touemu.ui.ControlAction.UP;
import static org.lwjgl.sdl.SDLError.SDL_GetError;
import static org.lwjgl.sdl.SDLGamepad.*;
import static org.lwjgl.sdl.SDLJoystick.*;
import static org.junit.jupiter.api.Assertions.*;

class SdlGamepadTest {
    @TempDir Path temporary;

    @Test
    void virtualGamepadConnectsReadsInputsVibratesAndDisconnects() {
        var vibration = new AtomicInteger();
        try (var stack = MemoryStack.stackPush();
             var rumble = SDL_VirtualJoystickDescRumbleCallback.create((data, low, high) -> {
                 vibration.set(Short.toUnsignedInt(low));
                 return true;
             }); var backend = new GamepadBackend()) {
            assertNull(backend.error());
            var description = SDL_VirtualJoystickDesc.calloc(stack)
                    .version(SDL_VirtualJoystickDesc.SIZEOF)
                    .type((short) SDL_JOYSTICK_TYPE_GAMEPAD)
                    .name(stack.UTF8("TouEmu Test Controller"))
                    .naxes((short) SDL_GAMEPAD_AXIS_COUNT)
                    .nbuttons((short) SDL_GAMEPAD_BUTTON_MISC1)
                    .Rumble(rumble);
            int id = SDL_AttachVirtualJoystick(description);
            assertNotEquals(0, id, SDL_GetError());
            try {
                var pad = backend.poll().stream().filter(p -> p.id() == id).findFirst().orElseThrow();
                assertTrue(pad.standardized());
                assertTrue(pad.rumble());
                assertEquals("TouEmu Test Controller", pad.device().name());
                assertTrue(pad.device().key().matches("[0-9a-f]{32}(-[A-Za-z0-9_-]+)?"));
                long joystick = SDL_GetJoystickFromID(id);
                assertTrue(SDL_SetJoystickVirtualButton(joystick, SDL_GAMEPAD_BUTTON_SOUTH, true), SDL_GetError());
                assertTrue(SDL_SetJoystickVirtualButton(joystick, SDL_GAMEPAD_BUTTON_DPAD_RIGHT, true), SDL_GetError());
                assertTrue(SDL_SetJoystickVirtualAxis(joystick, SDL_GAMEPAD_AXIS_LEFT_TRIGGER, Short.MAX_VALUE), SDL_GetError());
                pad = backend.poll().stream().filter(p -> p.id() == id).findFirst().orElseThrow();
                var binding = InputBindings.defaults(1);
                var pressed = EnumSet.noneOf(ControlAction.class);
                binding.collectPad(pad, pressed);
                assertTrue(pressed.containsAll(EnumSet.of(A, RIGHT)));
                assertTrue(pad.controls(binding).contains(new PadControl(PadControl.Kind.AXIS_POSITIVE, 4)));

                assertTrue(backend.rumble(id, 0x5000, 100));
                assertEquals(0x5000, vibration.get());
            } finally {
                assertTrue(SDL_DetachVirtualJoystick(id), SDL_GetError());
            }
            assertTrue(backend.poll().stream().noneMatch(pad -> pad.id() == id));
        }
    }

    @Test
    void unmappedJoystickReadsADiagonalHatAndAButton() {
        try (var backend = new GamepadBackend(); var stack = MemoryStack.stackPush()) {
            assertNull(backend.error());
            var description = SDL_VirtualJoystickDesc.calloc(stack)
                    .version(SDL_VirtualJoystickDesc.SIZEOF)
                    .type((short) SDL_JOYSTICK_TYPE_FLIGHT_STICK)
                    .name(stack.UTF8("TouEmu Unmapped Joystick"))
                    .nbuttons((short) 1)
                    .nhats((short) 1);
            int id = SDL_AttachVirtualJoystick(description);
            assertNotEquals(0, id, SDL_GetError());
            try {
                var pad = backend.poll().stream().filter(p -> p.id() == id).findFirst().orElseThrow();
                assertFalse(pad.standardized());
                long joystick = SDL_GetJoystickFromID(id);
                assertTrue(SDL_SetJoystickVirtualHat(joystick, 0, (byte) SDL_HAT_LEFTUP), SDL_GetError());
                assertTrue(SDL_SetJoystickVirtualButton(joystick, 0, true), SDL_GetError());
                pad = backend.poll().stream().filter(p -> p.id() == id).findFirst().orElseThrow();
                var pressed = EnumSet.noneOf(ControlAction.class);
                InputBindings.defaults(1).collectPad(pad, pressed);
                assertEquals(EnumSet.of(A, UP, LEFT), pressed);
            } finally {
                assertTrue(SDL_DetachVirtualJoystick(id), SDL_GetError());
            }
        }
    }

    @Test
    void gbcCartridgeRumbleReachesTheFrontendAndStopsOnReset() throws IOException {
        byte[] rom = AudioTestCartridges.gbc();
        rom[0x147] = 0x1C; // MBC5 with rumble.
        rom[0x14D] -= 0x1C; // The original cartridge type was zero.
        byte[] motorOn = {0x3E, 0x08, (byte) 0xEA, 0x00, 0x40, 0x18, (byte) 0xFE};
        System.arraycopy(motorOn, 0, rom, 0x150, motorOn.length);
        Path path = Files.write(temporary.resolve("motor.gbc"), rom);
        try (var gbc = new GbcConsole(RomLoader.load(path), temporary.resolve("missing.bin"))) {
            assertFalse(gbc.rumbleActive());
            gbc.runFrame();
            assertTrue(gbc.rumbleActive());
            gbc.reset();
            assertFalse(gbc.rumbleActive());
        }
    }
}
