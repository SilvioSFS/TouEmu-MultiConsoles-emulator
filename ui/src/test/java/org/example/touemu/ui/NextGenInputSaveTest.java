package org.example.touemu.ui;

import org.example.touemu.core.Input;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gamecube.GameCubeConsole;
import org.example.touemu.gamecube.GameCubeController;
import org.example.touemu.gamecube.GameCubeMemory;
import org.example.touemu.n3ds.N3dsConsole;
import org.example.touemu.n3ds.N3dsFileSystem;
import org.example.touemu.n3ds.N3dsMemory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class NextGenInputSaveTest {
    @TempDir Path temp;

    @Test
    void n3dsInputWritesCirclePadCStickZlZrTouchAccelGyroAndPersistsSaveData() throws Exception {
        byte[] dsx = buildMinimal3dsx(new int[]{0xEF00_0003});
        RomImage rom = RomLoader.load(Files.write(temp.resolve("input_3ds.3dsx"), dsx));

        byte[] savedBlob;
        try (var console = new N3dsConsole(rom, temp.resolve("no-bios"))) {
            console.input().setPressed(Input.Button.A, true);
            console.input().setPressed(Input.Button.START, true);
            console.n3dsInput().setCirclePad(120, -90);
            console.n3dsInput().setCStick(-100, 80);
            console.n3dsInput().setZl(true);
            console.n3dsInput().setZr(true);
            console.n3dsInput().setTouch(160, 120, true);
            console.n3dsInput().setAccelerometerEnabled(true);
            console.n3dsInput().setAccelerometer(10, -512, 20);
            console.n3dsInput().setGyroscopeEnabled(true);
            console.n3dsInput().setGyroscope(100, -200, 300);

            console.runFrame();
            N3dsMemory mem = console.memory();
            int hidBase = N3dsMemory.HID_SHARED_MEM;
            int padWord = mem.read32(hidBase + 0x28);
            assertTrue((padWord & (1 << 0)) != 0, "A button bit");
            assertTrue((padWord & (1 << 3)) != 0, "START button bit");
            assertTrue((padWord & (1 << 14)) != 0, "ZL button bit");
            assertTrue((padWord & (1 << 15)) != 0, "ZR button bit");
            assertTrue((padWord & (1 << 20)) != 0, "Touch bit");
            assertTrue((padWord & (1 << 25)) != 0, "C-stick left bit");
            assertTrue((padWord & (1 << 26)) != 0, "C-stick up bit");
            assertTrue((padWord & (1 << 28)) != 0, "Circle Pad right bit");
            assertTrue((padWord & (1 << 31)) != 0, "Circle Pad down bit");
            assertEquals(120, (short) mem.read16(hidBase + 0x28 + 0x0C));
            assertEquals(-90, (short) mem.read16(hidBase + 0x28 + 0x0E));
            assertEquals(160, mem.read16(hidBase + 0xC8));
            assertEquals(120, mem.read16(hidBase + 0xCA));
            assertEquals(1, mem.read32(hidBase + 0xCC));
            assertEquals(-512, (short) mem.read16(hidBase + 0x12A));
            assertEquals(300, (short) mem.read16(hidBase + 0x17C));

            // SaveData persistence via batteryData()/restoreBatteryData()
            console.fileSystem().writeFile(N3dsFileSystem.ARCHIVE_SAVEDATA, "/main.sav", 0,
                    "POKEMON_TEST_SAVE".getBytes(StandardCharsets.US_ASCII));
            savedBlob = console.batteryData();
            assertTrue(savedBlob.length > 20);
        }

        try (var reopened = new N3dsConsole(rom, temp.resolve("no-bios"))) {
            reopened.restoreBatteryData(savedBlob);
            assertArrayEquals("POKEMON_TEST_SAVE".getBytes(StandardCharsets.US_ASCII),
                    reopened.fileSystem().readFile(N3dsFileSystem.ARCHIVE_SAVEDATA, "/main.sav"));
        }
    }

    @Test
    void gameCubeFourPortsAnalogSticksCStickTriggersZAndJoybusSiWork() throws Exception {
        byte[] dol = buildDol(0x8000_3100, new int[]{0x4800_0000});
        RomImage rom = RomLoader.load(Files.write(temp.resolve("input_gc.dol"), dol));

        try (var console = new GameCubeConsole(rom, temp.resolve("no-bios"))) {
            // Configure Port 1 & Port 4 with analog stick, C-stick, analog triggers and Z button
            GameCubeController p1 = console.port(1);
            p1.setPressed(Input.Button.A, true);
            p1.setPressed(Input.Button.Z, true);
            p1.setMainStick(220, 60);
            p1.setCStick(40, 210);
            p1.setTriggers(240, 100); // L >= 220 triggers digital L too!

            GameCubeController p4 = console.port(4);
            p4.setConnected(true);
            p4.setPressed(Input.Button.START, true);
            p4.setMainStick(180, 180);

            console.runFrame();
            GameCubeMemory mem = console.memory();

            // Read SI channel 0 (Port 1: 0xCC006404 INBUFH, 0xCC006408 INBUFL)
            int p1H = mem.read32(0xCC00_6404);
            int p1L = mem.read32(0xCC00_6408);
            assertTrue(((p1H >>> 24) & 0x01) != 0, "P1 A button");
            assertTrue(((p1H >>> 16) & 0x10) != 0, "P1 Z button");
            assertTrue(((p1H >>> 16) & 0x40) != 0, "P1 digital L click from analog >= 220");
            assertEquals(220, (p1H >>> 8) & 0xFF, "P1 Main Stick X");
            assertEquals(60, p1H & 0xFF, "P1 Main Stick Y");
            assertEquals(40, (p1L >>> 24) & 0xFF, "P1 C-stick X");
            assertEquals(210, (p1L >>> 16) & 0xFF, "P1 C-stick Y");
            assertEquals(240, (p1L >>> 8) & 0xFF, "P1 Analog L trigger");
            assertEquals(100, p1L & 0xFF, "P1 Analog R trigger");

            // Read SI channel 3 (Port 4: 0xCC006428 INBUFH)
            int p4H = mem.read32(0xCC00_6428);
            assertTrue(((p4H >>> 24) & 0x10) != 0, "P4 START button");
            assertEquals(180, (p4H >>> 8) & 0xFF);

            // Joybus Probe command (0x00) on Port 1 via SI_BUFFER (0xCC006480) + SICOMCSR (0xCC006434)
            mem.write32(0xCC00_6480, 0x0000_0000);
            mem.write32(0xCC00_6434, (1 << 30) | 1); // channel 0, TSTART=1, TCINTMSK=1
            assertEquals(GameCubeController.STANDARD_CONTROLLER_ID, mem.read32(0xCC00_6480));
            assertTrue((mem.piIntsr() & GameCubeMemory.PI_IRQ_SI) != 0);

            // Joybus Poll with Rumble ON (0x400301)
            mem.write32(0xCC00_6480, 0x4003_0100);
            mem.write32(0xCC00_6434, 1);
            assertTrue(p1.isRumbleActive(), "Rumble bit set via SI Joybus poll");
        }
    }

    private static byte[] buildMinimal3dsx(int[] armWords) {
        int headerSize = 0x20, relocHdrSize = 0x08, codeSize = armWords.length * 4;
        byte[] out = new byte[headerSize + 3 * relocHdrSize + codeSize];
        System.arraycopy("3DSX".getBytes(StandardCharsets.US_ASCII), 0, out, 0, 4);
        ByteBuffer le = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        le.putShort(4, (short) headerSize);
        le.putShort(6, (short) relocHdrSize);
        le.putInt(12, codeSize);
        int off = headerSize + 3 * relocHdrSize;
        for (int i = 0; i < armWords.length; i++) le.putInt(off + i * 4, armWords[i]);
        return out;
    }

    private static byte[] buildDol(int entryAddr, int[] codeWords) {
        int codeBytes = codeWords.length * 4;
        byte[] out = new byte[0x100 + codeBytes];
        ByteBuffer be = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN);
        be.putInt(0x00, 0x100);
        be.putInt(0x48, entryAddr);
        be.putInt(0x90, codeBytes);
        be.putInt(0xE0, entryAddr);
        for (int i = 0; i < codeWords.length; i++) be.putInt(0x100 + i * 4, codeWords[i]);
        return out;
    }
}
