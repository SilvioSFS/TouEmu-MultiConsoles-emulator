package org.example.touemu.ui;

import org.example.touemu.core.Console;
import org.example.touemu.core.Input;
import org.example.touemu.core.LinkedConsole;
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

import static org.junit.jupiter.api.Assertions.*;

class LocalMultiplayerTest {
    @TempDir Path temporary;

    @Test
    void nesReadsTwoIndependentJoypadPorts() throws IOException {
        var cartridge = RomLoader.load(Files.write(temporary.resolve("dois.nes"), twoPlayerNes()));
        try (var nes = new NesConsole(cartridge)) {
            advance(nes, 5);
            int neither = pixels(nes)[0];
            nes.input().setPressed(Input.Button.A, true);
            advance(nes, 3);
            int first = pixels(nes)[0];
            nes.input().setPressed(Input.Button.A, false);
            nes.secondInput().setPressed(Input.Button.A, true);
            advance(nes, 3);
            int second = pixels(nes)[0];
            assertNotEquals(neither, first);
            assertNotEquals(neither, second);
            assertNotEquals(first, second);
        }
    }

    static byte[] twoPlayerNes() {
        byte[] rom = AudioTestCartridges.nes();
        put(ByteBuffer.wrap(rom).position(16),
                0x78, 0xA9, 0, 0x8D, 0x00, 0x20, 0x8D, 0x01, 0x20,
                0xAD, 0x02, 0x20, 0x10, 0xFB,   // Wait for VBlank.
                0xA9, 1, 0x8D, 0x16, 0x40, 0xA9, 0, 0x8D, 0x16, 0x40,
                0xAD, 0x17, 0x40, 0x29, 1, 0x0A, 0x85, 0x00,
                0xAD, 0x16, 0x40, 0x29, 1, 0x05, 0x00, 0xAA,
                0xA9, 0x3F, 0x8D, 0x06, 0x20, 0xA9, 0, 0x8D, 0x06, 0x20,
                0x8A, 0x09, 0x14, 0x8D, 0x07, 0x20, // Four distinct colors, one per input pair.
                0xA9, 0, 0x8D, 0x06, 0x20, 0x8D, 0x06, 0x20, 0x4C, 0x09, 0x80);
        return rom;
    }

    @Test
    void gbcReceivesTheOtherCartridgesSerialByteWhenEitherSideClocks() throws IOException {
        for (boolean secondClocks : new boolean[] {false, true}) {
            try (var first = gb("left.gbc", 5, !secondClocks);
                 var second = gb("right.gbc", 25, secondClocks);
                 var linked = new LinkedConsole(first, second)) {
                advance(linked, 13);
                assertGbcColors(linked);
                linked.reset();
                advance(linked, 13);
                assertGbcColors(linked);
            }
        }
    }

    private static void assertGbcColors(LinkedConsole linked) {
        int[] frame = pixels(linked);
        int left = (frame[0] >> 16) & 0xFF;
        int right = (frame[164] >> 16) & 0xFF;
        assertTrue(left > right + 50 && right > 0, () -> "RGB " + Integer.toHexString(frame[0])
                + " e " + Integer.toHexString(frame[164]));
    }

    @Test
    void gbaMultiplayerExchangesWordsOnBothConsoles() throws IOException {
        try (var first = gba("left.gba", true, 0x1234, 0x4567);
             var second = gba("right.gba", false, 0x4567, 0x1234);
             var linked = new LinkedConsole(first, second)) {
            advance(linked, 6);
            assertGbaColors(linked);
            linked.reset();
            advance(linked, 6);
            assertGbaColors(linked);
        }
    }

    private static void assertGbaColors(LinkedConsole linked) {
        int[] frame = pixels(linked);
        assertEquals(0xFFFF0000, frame[0], "word received by first GBA");
        assertEquals(0xFFFF0000, frame[244], "word received by second GBA");
    }

    private GbcConsole gb(String name, int data, boolean master) throws IOException {
        return new GbcConsole(RomLoader.load(Files.write(temporary.resolve(name), gbcLinkImage(data, master))),
                temporary.resolve("missing.bin"));
    }

    static byte[] gbcLinkImage(int data, boolean master) {
        byte[] rom = AudioTestCartridges.gbc();
        ByteBuffer code = ByteBuffer.wrap(rom).position(0x150);
        put(code, 0x3E, 0x91, 0xE0, 0x40);
        if (master) {
            put(code, 0x06, 8, 0xF0, 0x44, 0xFE, 144, 0x38, 0xFA,
                    0xF0, 0x44, 0xFE, 144, 0x30, 0xFA, 0x05, 0x20, 0xF1); // Wait eight VBlanks before sending.
        }
        put(code, 0x3E, data, 0xE0, 0x01, 0x3E, master ? 0x81 : 0x80, 0xE0, 0x02,
                0xF0, 0x02, 0xCB, 0x7F, 0x20, 0xFA,
                0xF0, 0x01, 0x47, 0xF0, 0x44, 0xFE, 144, 0x38, 0xFA, // Write the palette in VBlank.
                0x3E, 0x80, 0xE0, 0x68, 0x78, 0xE0, 0x69,
                0xAF, 0xE0, 0x69, 0x18, 0xFE);
        return rom;
    }

    private GbaConsole gba(String name, boolean master, int data, int expected) throws IOException {
        return new GbaConsole(RomLoader.load(Files.write(temporary.resolve(name), gbaLinkImage(master, data, expected))),
                temporary.resolve("missing.bin"));
    }

    static byte[] gbaLinkImage(boolean master, int data, int expected) {
        byte[] rom = AudioTestCartridges.gba();
        ByteBuffer code = ByteBuffer.wrap(rom).order(ByteOrder.LITTLE_ENDIAN).position(0xC0);
        arm(code, 0xE3A01301, 0xE2814C01, 0xE3A02405, 0xE3A00000, 0xE1C100B0, 0xE1C403B4);
        literal(code, 0, data);
        arm(code, 0xE1C402BA); // SIOMLT_SEND.
        literal(code, 0, 0x2003);
        arm(code, 0xE1C402B8); // SIOCNT multiplayer, fast baud.
        if (master) {
            arm(code, 0xE1D402B8, 0xE3100008, 0x0AFFFFFC); // Wait until both players are ready.
            literal(code, 0, 0x2083);
            arm(code, 0xE1C402B8);
        }
        literal(code, 6, expected);
        arm(code, master ? 0xE1D402B2 : 0xE1D402B0, 0xE1500006, 0x1AFFFFFC,
                0xE3A0001F, 0xE1C200B0, 0xEAFFFFFE); // Display red only when the peer word arrives.
        return rom;
    }

    private static void literal(ByteBuffer code, int register, int value) {
        arm(code, 0xE59F0000 | register << 12, 0xEA000000, value);
    }

    private static void arm(ByteBuffer code, int... instructions) {
        for (int instruction : instructions) {
            code.putInt(instruction);
        }
    }

    private static void put(ByteBuffer code, int... bytes) {
        for (int value : bytes) {
            code.put((byte) value);
        }
    }

    private static void advance(Console console, int frames) {
        short[] buffer = new short[4096];
        for (int i = 0; i < frames; ++i) {
            console.runFrame();
            console.audio().drainSamples(buffer);
        }
    }

    private static int[] pixels(Console console) {
        int[] pixels = new int[console.video().width() * console.video().height()];
        console.video().copyArgbTo(pixels);
        return pixels;
    }
}
