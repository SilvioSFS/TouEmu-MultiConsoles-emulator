package org.example.touemu.android;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.Input.Button;
import org.example.touemu.core.RomLoader;
import org.example.touemu.n64.N64Console;
import org.example.touemu.nds.NdsConsole;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;

import static org.junit.Assert.*;

public class PreviewTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void stylusIgnoresBordersAndTheOtherScreen() {
        var portrait = Preview.Viewport.fit(600, 768, 256, 384);
        assertNull(portrait.stylus(43, 384));
        assertNull(portrait.stylus(44, 383));
        assertEquals(new Preview.Point(0, 0), portrait.stylus(44, 384));
        assertEquals(new Preview.Point(255, 191), portrait.stylus(555, 767));
        assertNull(portrait.stylus(556, 767));
        var landscape = Preview.Viewport.fit(1024, 480, 512, 192);
        assertNull(landscape.stylus(511, 48));
        assertNull(landscape.stylus(512, 47));
        assertEquals(new Preview.Point(0, 0), landscape.stylus(512, 48));
        assertEquals(new Preview.Point(255, 191), landscape.stylus(1023, 431));
        assertNull(landscape.stylus(1023, 432));
    }

    @Test public void analogStickClampsDiagonalsAndInvertsY() {
        assertEquals(Preview.Point.CENTER, Preview.Point.stick(0, 0));
        assertEquals(new Preview.Point(40, 40), Preview.Point.stick(.5f, -.5f));
        assertEquals(new Preview.Point(-80, 0), Preview.Point.stick(-2, 0));
        assertEquals(new Preview.Point(57, -57), Preview.Point.stick(1, 1));
    }

    @Test public void dsRunsBothLayoutsAndReadsTheTouchBitOnArm7() throws IOException {
        var root = temporary.getRoot().toPath();
        ByteBuffer cart = ByteBuffer.allocate(0x800).order(ByteOrder.LITTLE_ENDIAN);
        cart.putInt(0x20, 0x200).putInt(0x24, 0x02000000).putInt(0x28, 0x02000000).putInt(0x2c, 4);
        cart.putInt(0x30, 0x600).putInt(0x34, 0x03800000).putInt(0x38, 0x03800000).putInt(0x3c, 28);
        int crc = 0xffff;
        for (int i = 0; i < 0x15e; i++) {
            crc ^= cart.get(i) & 255;
            for (int b = 0; b < 8; b++) crc = (crc >>> 1) ^ ((crc & 1) == 0 ? 0 : 0xa001);
        }
        cart.putShort(0x15e, (short) crc).putInt(0x200, 0xeafffffe);
        cart.position(0x600);
        for (int word : new int[]{0xe59f000c, 0xe5d01000, 0xe59f2008, 0xe5c21000, 0xeafffffa,
                0x04000136, 0x02000100}) cart.putInt(word);
        var rom = RomLoader.load(Files.write(root.resolve("touch.nds"), cart.array()));
        try (var ds = new NdsConsole(rom, root)) {
            ds.reset();
            var preview = new Preview();
            preview.applyInput(ds, new Preview.Point(50, 120), Preview.Point.CENTER, false);
            ds.runFrame();
            assertEquals(384, ds.height());
            assertEquals(0, ds.read8(0x02000100) & 64);
            preview.applyInput(ds, null, Preview.Point.CENTER, true);
            ds.runFrame();
            assertEquals(512, ds.width());
            assertEquals(64, ds.read8(0x02000100) & 64);
            assertEquals(3208, ds.audio().drainSamples(new short[8192]));
        }
    }

    @Test public void n64AdvancesAndPersistsBatteryInTheAppDirectory() throws IOException {
        var root = temporary.getRoot().toPath();
        var cart = ByteBuffer.allocate(0x1100).putInt(0, 0x80371240).putInt(0x40, 0x1000ffff);
        var rom = RomLoader.load(Files.write(root.resolve("sample.z64"), cart.array()));
        var saves = root.resolve("saves");
        try (var n64 = new N64Console(rom, root)) {
            n64.reset();
            new Preview().applyInput(n64, null, Preview.Point.stick(1, 0), false);
            n64.runFrame();
            assertEquals(1600, n64.audio().drainSamples(new short[4096]));
            assertTrue(n64.load(saves).isEmpty());
            byte[] data = n64.batteryData();
            data[42] = 99;
            n64.store(saves, data);
            assertArrayEquals(data, n64.load(saves).orElseThrow());
        }
    }

    @Test public void androidGamepadMapperNormalizesTriggersAndMapsN64Z() {
        assertEquals(0.0f, AndroidGamepadMapper.normalizeTrigger(-1.0f, -1.0f, 1.0f), 1e-4f);
        assertEquals(0.5f, AndroidGamepadMapper.normalizeTrigger(0.0f, -1.0f, 1.0f), 1e-4f);
        assertEquals(1.0f, AndroidGamepadMapper.normalizeTrigger(1.0f, -1.0f, 1.0f), 1e-4f);
        assertEquals(0.6f, AndroidGamepadMapper.normalizeTrigger(0.6f, 0.0f, 1.0f), 1e-4f);

        var n64 = AndroidGamepadMapper.mapMotion(ConsoleType.N64, -1.0f, 0f, 0.5f, -0.5f, 1.0f, -1.0f, 0.8f, 0.9f);
        assertNotEquals(0, n64.buttonMask() & AndroidGamepadMapper.bit(Button.LEFT));
        assertNotEquals(0, n64.buttonMask() & AndroidGamepadMapper.bit(Button.Z));
        assertEquals(0, n64.buttonMask() & AndroidGamepadMapper.bit(Button.L));
        assertNotEquals(0, n64.buttonMask() & AndroidGamepadMapper.bit(Button.R));
        assertNotEquals(0, n64.buttonMask() & AndroidGamepadMapper.bit(Button.C_RIGHT));
        assertNotEquals(0, n64.buttonMask() & AndroidGamepadMapper.bit(Button.C_UP));
        assertEquals(new Preview.Point(40, 40), n64.stick());

        var gba = AndroidGamepadMapper.mapMotion(ConsoleType.GBA, 0f, 1.0f, -0.8f, 0f, 0f, 0f, 0.8f, 0.9f);
        assertNotEquals(0, gba.buttonMask() & AndroidGamepadMapper.bit(Button.DOWN));
        assertNotEquals(0, gba.buttonMask() & AndroidGamepadMapper.bit(Button.LEFT));
        assertNotEquals(0, gba.buttonMask() & AndroidGamepadMapper.bit(Button.L));
        assertNotEquals(0, gba.buttonMask() & AndroidGamepadMapper.bit(Button.R));
    }
}
