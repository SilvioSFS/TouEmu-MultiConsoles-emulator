package org.example.touemu.ui;

import org.example.touemu.core.Console;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gba.GbaConsole;
import org.example.touemu.gbc.GbcConsole;
import org.example.touemu.nes.NesConsole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RewindTest {
    @TempDir
    Path temporary;

    @Test
    void gbaRestoresTheFrameAndContinuesFromTheSavedCpuState() throws IOException {
        byte[] rom = AudioTestCartridges.gba();
        ByteBuffer code = ByteBuffer.wrap(rom).order(ByteOrder.LITTLE_ENDIAN).position(0xC0);
        for (int instruction : new int[] {
                0xE3A01301, 0xE3A02405, // MOV R1, #0x04000000; MOV R2, #0x05000000
                0xE3A00000, 0xE1C100B0, // Clear forced blank and disable layers.
                0xE3A0440E, 0xE3A03001, 0xE5C43000, // Keep the current color at the start of SRAM.
                0xE1D100B6, 0xE35000A0, 0x3AFFFFFC, // Wait for VCOUNT >= 160.
                0xE5D43000, 0xE1C230B0, 0xE2833001, 0xE5C43000, // Draw the color and store the next value.
                0xE1D100B6, 0xE35000A0, 0x2AFFFFFC, // Wait for VCOUNT < 160.
                0xEAFFFFF4
        }) {
            code.putInt(instruction);
        }
        Path cartridge = Files.write(temporary.resolve("cores.gba"), rom);
        try (Console console = new GbaConsole(RomLoader.load(cartridge), temporary.resolve("missing.bin"))) {
            verifyRestoration(console);
        }
    }

    @Test
    void gbcRestoresTheFrameAndContinuesFromTheSavedCpuState() throws IOException {
        byte[] rom = AudioTestCartridges.gbc();
        put(rom, 0x150,
                0x3E, 0x91, 0xE0, 0x40, // Enable LCD and background.
                0x06, 0x01, // LD B, 1
                0xF0, 0x44, 0xFE, 0x90, 0x38, 0xFA, // Wait for LY >= 144.
                0x3E, 0x80, 0xE0, 0x68, // Select palette color zero with auto-increment.
                0x78, 0xE0, 0x69, 0xAF, 0xE0, 0x69, 0x04, // Write B as the color, increment B.
                0xF0, 0x44, 0xFE, 0x90, 0x30, 0xFA, // Wait for LY < 144.
                0x18, 0xE7);
        Path cartridge = Files.write(temporary.resolve("cores.gbc"), rom);
        try (Console console = new GbcConsole(RomLoader.load(cartridge), temporary.resolve("missing.bin"))) {
            verifyRestoration(console);
        }
    }

    @Test
    void nesRestoresTheFrameAndContinuesFromTheSavedCpuState() throws IOException {
        try (Console console = openNes()) {
            verifyRestoration(console);
        }
    }

    @Test
    void historyEvictsOldStatesAndKeepsOnlyTheCurrentTimeline() throws IOException {
        try (Console console = openNes()) {
            advance(console, 1);
            int snapshotsPerMiB = 1024 * 1024 / console.captureState().length;
            assertTrue(snapshotsPerMiB > 0);

            var history = new RewindHistory(2);
            List<Integer> checkpointColors = new ArrayList<>();
            int frames = 4 * (2 * snapshotsPerMiB + 3);
            for (int i = 0; i < frames; i++) {
                if (i % RewindHistory.FRAME_INTERVAL == 1) {
                    checkpointColors.add(pixels(console)[0]);
                }
                history.beforeFrame(console);
                advance(console, 1);
            }

            history.setLimit(1);
            for (int i = 0; i < snapshotsPerMiB; i++) {
                assertTrue(history.rewind(console));
                int expected = checkpointColors.get(checkpointColors.size() - 1 - i);
                assertEquals(expected, pixels(console)[0]);
            }
            assertFalse(history.rewind(console));

            int branchPoint = pixels(console)[0];
            history.beforeFrame(console);
            advance(console, 1);
            assertTrue(history.rewind(console));
            assertEquals(branchPoint, pixels(console)[0]);
            assertFalse(history.rewind(console));

            history.beforeFrame(console);
            advance(console, 1);
            history.setLimit(0);
            assertFalse(history.rewind(console));
            history.beforeFrame(console);
            advance(console, RewindHistory.FRAME_INTERVAL + 1);
            assertFalse(history.rewind(console));
        }
    }

    private Console openNes() throws IOException {
        byte[] rom = AudioTestCartridges.nes();
        put(rom, 16,
                0x78, 0xA2, 0x01, // SEI; LDX #1
                0xAD, 0x02, 0x20, 0x10, 0xFB, // Wait for VBlank.
                0xA9, 0x3F, 0x8D, 0x06, 0x20, 0xA9, 0x00, 0x8D, 0x06, 0x20,
                0x8A, 0x29, 0x3F, 0x8D, 0x07, 0x20, // Write X to backdrop palette entry.
                0xA9, 0x00, 0x8D, 0x06, 0x20, 0x8D, 0x06, 0x20,
                0xE8, 0x4C, 0x03, 0x80); // INX; JMP $8003
        Path cartridge = Files.write(temporary.resolve("cores.nes"), rom);
        return new NesConsole(RomLoader.load(cartridge));
    }

    private static void verifyRestoration(Console console) {
        advance(console, 8);
        int[] savedFrame = pixels(console);
        byte[] snapshot = console.captureState();
        advance(console, 4);
        int[] expectedLater = pixels(console);
        assertNotEquals(savedFrame[0], expectedLater[0], "O cartucho de teste deve mudar de cor");

        advance(console, 7);
        console.audio().setSampleRate(44_100);
        console.runFrame(); // Leave samples from the newer timeline pending.
        assertNotEquals(savedFrame[0], pixels(console)[0]);

        console.restoreState(snapshot);
        assertArrayEquals(savedFrame, pixels(console));
        assertEquals(44_100, console.audio().sampleRate());
        assertEquals(0, console.audio().drainSamples(new short[4096]));
        advance(console, 4);
        assertArrayEquals(expectedLater, pixels(console));
    }

    private static void advance(Console console, int frames) {
        short[] pcm = new short[4096];
        for (int i = 0; i < frames; i++) {
            console.runFrame();
            console.audio().drainSamples(pcm);
        }
    }

    private static int[] pixels(Console console) {
        int[] colors = new int[console.video().width() * console.video().height()];
        console.video().copyArgbTo(colors);
        return colors;
    }

    private static void put(byte[] rom, int start, int... bytes) {
        for (int value : bytes) {
            rom[start++] = (byte) value;
        }
    }
}
