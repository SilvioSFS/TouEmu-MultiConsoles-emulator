package org.example.touemu.ui;

import org.example.touemu.core.Console;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gba.GbaConsole;
import org.example.touemu.gbc.GbcConsole;
import org.example.touemu.n64.N64Console;
import org.example.touemu.nds.NdsConsole;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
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
    void ndsRestoresTheFrameAndContinuesFromTheSavedCpuState() throws IOException {
        try (NdsConsole console = openNds()) {
            assertTrue(console.supportsSnapshots());
            verifyRestoration(console);
        }
    }

    @Test
    void n64RestoresTheFrameAndContinuesFromTheSavedCpuState() throws IOException {
        try (N64Console console = openN64()) {
            assertTrue(console.supportsSnapshots());
            verifyRestoration(console);
        }
    }

    @Test
    void dsAndN64SnapshotsPersistThroughGameFilesRewindAndRejectCorruption() throws IOException {
        var store = new GameFiles(temporary.resolve("states"));
        byte[] dsSnapshot;
        byte[] n64Snapshot;

        // Nintendo DS: persistent slot + rewind + corruption checks.
        try (NdsConsole ds = openNds()) {
            var history = new RewindHistory(RewindHistory.DEFAULT_MIB);
            int[] firstCaptured = null;
            for (int i = 0; i < RewindHistory.LARGE_FRAME_INTERVAL * 2 + 2; i++) {
                history.beforeFrame(ds);
                if (i == 1) {
                    firstCaptured = pixels(ds);
                }
                advance(ds, 1);
            }
            assertEquals(RewindHistory.LARGE_FRAME_INTERVAL, history.interval());
            assertTrue(history.rewind(ds));
            assertTrue(history.rewind(ds));
            assertTrue(history.rewind(ds));
            assertFalse(history.rewind(ds));
            assertArrayEquals(firstCaptured, pixels(ds));

            advance(ds, 5);
            long expectedHash = ds.cpuStateHash();
            int[] expectedPixels = pixels(ds);
            dsSnapshot = ds.captureState();
            assertTrue(dsSnapshot.length < 16 * 1024 * 1024);
            store.save(ds.rom(), 1, new int[GameFiles.THUMBNAIL_WIDTH * GameFiles.THUMBNAIL_HEIGHT], dsSnapshot);

            // Corrupted and truncated snapshots must be rejected without corrupting live state.
            byte[] flipped = dsSnapshot.clone();
            flipped[flipped.length / 2] ^= 0x55;
            assertThrows(IllegalArgumentException.class, () -> ds.restoreState(flipped));
            assertThrows(IllegalArgumentException.class, () -> ds.restoreState(java.util.Arrays.copyOf(dsSnapshot, dsSnapshot.length - 8)));
            assertEquals(expectedHash, ds.cpuStateHash());
        }
        try (NdsConsole reopened = openNds()) {
            reopened.restoreState(store.load(reopened.rom(), 1).data());
            int[] restoredPixels = pixels(reopened);
            advance(reopened, 3);
            assertNotEquals(restoredPixels[0], pixels(reopened)[0]);
        }

        // Nintendo 64: persistent slot + rewind + cross-console rejection.
        try (N64Console n64 = openN64()) {
            var history = new RewindHistory(RewindHistory.DEFAULT_MIB);
            int[] firstCaptured = null;
            for (int i = 0; i < RewindHistory.LARGE_FRAME_INTERVAL * 2 + 2; i++) {
                history.beforeFrame(n64);
                if (i == 1) {
                    firstCaptured = pixels(n64);
                }
                advance(n64, 1);
            }
            assertEquals(RewindHistory.LARGE_FRAME_INTERVAL, history.interval());
            assertTrue(history.rewind(n64));
            assertTrue(history.rewind(n64));
            assertTrue(history.rewind(n64));
            assertFalse(history.rewind(n64));
            assertArrayEquals(firstCaptured, pixels(n64));

            advance(n64, 5);
            long expectedHash = n64.cpuStateHash();
            int[] expectedPixels = pixels(n64);
            n64Snapshot = n64.captureState();
            assertTrue(n64Snapshot.length < 16 * 1024 * 1024);
            store.save(n64.rom(), 1, new int[GameFiles.THUMBNAIL_WIDTH * GameFiles.THUMBNAIL_HEIGHT], n64Snapshot);

            // Cross-console snapshot and corrupted bytes must be rejected cleanly.
            assertThrows(IllegalArgumentException.class, () -> n64.restoreState(dsSnapshot));
            byte[] flipped = n64Snapshot.clone();
            flipped[16] ^= 0x33;
            assertThrows(IllegalArgumentException.class, () -> n64.restoreState(flipped));
            assertEquals(expectedHash, n64.cpuStateHash());
            assertArrayEquals(expectedPixels, pixels(n64));
        }
        try (N64Console reopened = openN64()) {
            reopened.restoreState(store.load(reopened.rom(), 1).data());
            int[] restoredPixels = pixels(reopened);
            advance(reopened, 3);
            assertNotEquals(restoredPixels[0], pixels(reopened)[0]);
        }
        try (NdsConsole ds = openNds()) {
            assertThrows(IllegalArgumentException.class, () -> ds.restoreState(n64Snapshot));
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

    private NdsConsole openNds() throws IOException {
        ByteBuffer image = ByteBuffer.allocate(0x400).order(ByteOrder.LITTLE_ENDIAN);
        int arm9Offset = 0x200;
        int arm7Offset = 0x280;
        int[] arm9Code = {
                0xE3A01301, // MOV r1, #0x04000000 (IO)
                0xE3A02405, // MOV r2, #0x05000000 (Palette)
                0xE3A00902, // MOV r0, #0x8000
                0xE3800003, // ORR r0, r0, #3 (POWCNT1: LCD + Engine A on top)
                0xE5810304, // STR r0, [r1, #0x304]
                0xE3A00801, // MOV r0, #0x00010000 (DISPCNT: mode 1 graphics)
                0xE5810000, // STR r0, [r1, #0]
                0xE3A03001, // MOV r3, #1 (color counter)
                // waitVBlank:
                0xE1D100B6, // LDRH r0, [r1, #6] (VCOUNT)
                0xE35000C0, // CMP r0, #192
                0x3AFFFFFC, // BCC waitVBlank
                0xE1C230B0, // STRH r3, [r2, #0] (backdrop color)
                0xE2833001, // ADD r3, r3, #1
                // waitActive:
                0xE1D100B6, // LDRH r0, [r1, #6]
                0xE35000C0, // CMP r0, #192
                0x2AFFFFFC, // BCS waitActive
                0xEAFFFFF6  // B waitVBlank
        };
        image.putInt(0x20, arm9Offset).putInt(0x24, 0x02000000).putInt(0x28, 0x02000000).putInt(0x2C, arm9Code.length * 4);
        image.putInt(0x30, arm7Offset).putInt(0x34, 0x03800000).putInt(0x38, 0x03800000).putInt(0x3C, 4);
        for (int i = 0; i < arm9Code.length; i++) {
            image.putInt(arm9Offset + i * 4, arm9Code[i]);
        }
        image.putInt(arm7Offset, 0xEAFFFFFE); // B .
        int crc = 0xFFFF;
        for (int i = 0; i < 0x15E; i++) {
            crc ^= image.get(i) & 0xFF;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 1) != 0 ? (crc >>> 1) ^ 0xA001 : crc >>> 1;
            }
        }
        image.putShort(0x15E, (short) crc);
        Path cartridge = Files.write(temporary.resolve("cores.nds"), image.array());
        return new NdsConsole(RomLoader.load(cartridge), temporary);
    }

    private N64Console openN64() throws IOException {
        ByteBuffer cart = ByteBuffer.allocate(4096);
        cart.putInt(0, 0x80371240).put(0x3E, (byte) 'E');
        int[] code = {
                0x3C08A440, // LUI $t0, 0xA440 (VI base)
                0x3C09A010, // LUI $t1, 0xA010 (RDRAM framebuffer at 0x00100000)
                0x240A0003, // ADDIU $t2, $zero, 3 (RGBA8888)
                0xAD0A0000, // SW $t2, 0($t0) (VI_STATUS)
                0x3C0A0010, // LUI $t2, 0x0010 (0x00100000)
                0xAD0A0004, // SW $t2, 4($t0) (VI_ORIGIN)
                0x240A0140, // ADDIU $t2, $zero, 320
                0xAD0A0008, // SW $t2, 8($t0) (VI_WIDTH)
                0xAD0A0024, // SW $t2, 0x24($t0) (VI_H_START: 0..320)
                0x240A020D, // ADDIU $t2, $zero, 525 (NTSC VI_V_SYNC)
                0xAD0A0018, // SW $t2, 0x18($t0) (VI_V_SYNC)
                0x3C0B0101, // LUI $t3, 0x0101 (color step)
                0x356B0100, // ORI $t3, $t3, 0x0100
                0x000B6021, // ADDU $t4, $zero, $t3 (current color)
                // waitHigh (index 14):
                0x8D0D0010, // LW $t5, 0x10($t0) (VI_CURRENT)
                0x29AE00C8, // SLTI $t6, $t5, 200
                0x15C0FFFD, // BNE $t6, $zero, waitHigh
                0x00000000, // NOP
                0xAD2C0000, // SW $t4, 0($t1) (write pixel 0)
                0x018B6021, // ADDU $t4, $t4, $t3 (next color)
                // waitLow (index 20):
                0x8D0D0010, // LW $t5, 0x10($t0) (VI_CURRENT)
                0x29AE00C8, // SLTI $t6, $t5, 200
                0x11C0FFFD, // BEQ $t6, $zero, waitLow
                0x00000000, // NOP
                0x1000FFF5, // B waitHigh
                0x00000000  // NOP
        };
        for (int i = 0; i < code.length; i++) {
            cart.putInt(0x40 + i * 4, code[i]);
        }
        Path cartridge = Files.write(temporary.resolve("cores.z64"), cart.array());
        return new N64Console(RomLoader.load(cartridge), temporary);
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
