// SPDX-License-Identifier: MIT
package org.emu.android;

import org.emu.core.ConsoleType;
import org.emu.core.Input.Button;
import org.emu.core.RomLoader;
import org.emu.n64.N64Console;
import org.emu.nds.NdsConsole;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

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

        // Inverted vertical puts bottom touch screen on the top half; single screen only accepts touch when inverted.
        var invertedPortrait = Preview.Viewport.fit(256, 384, 256, 384, false, true);
        assertEquals(new Preview.Point(10, 20), invertedPortrait.stylus(10, 20));
        assertNull(invertedPortrait.stylus(10, 200));

        var singleTop = Preview.Viewport.fit(256, 192, 256, 192, true, false);
        assertNull(singleTop.stylus(50, 50));
        var singleBottom = Preview.Viewport.fit(256, 192, 256, 192, true, true);
        assertEquals(new Preview.Point(50, 50), singleBottom.stylus(50, 50));
    }

    @Test public void analogStickClampsDiagonalsAndInvertsY() {
        assertEquals(Preview.Point.CENTER, Preview.Point.stick(0, 0));
        assertEquals(new Preview.Point(40, 40), Preview.Point.stick(.5f, -.5f));
        assertEquals(new Preview.Point(-80, 0), Preview.Point.stick(-2, 0));
        assertEquals(new Preview.Point(57, -57), Preview.Point.stick(1, 1));
    }

    @Test public void dsRunsBothLayoutsAndReadsTheTouchBitOnArm7() throws IOException {
        var root = temporary.getRoot().toPath();
        var rom = RomLoader.load(Files.write(root.resolve("touch.nds"), sampleDsRom()));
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
        var rom = RomLoader.load(Files.write(root.resolve("sample.z64"), sampleN64Rom()));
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

        // GameCube and 3DS preserve true analog left stick, C-stick (rightStick) and normalized triggers
        var gc = AndroidGamepadMapper.mapMotion(ConsoleType.GAMECUBE, 0f, 0f, -0.75f, 0.5f, 0.6f, -0.6f, 0.7f, 0.25f);
        assertTrue(gc.stick().x() < -40 && gc.stick().y() < -20);
        assertTrue(gc.rightStick().x() > 35 && gc.rightStick().y() > 35);
        assertEquals(0.7f, gc.leftTrigger(), 1e-4f);
        assertEquals(0.25f, gc.rightTrigger(), 1e-4f);
        var n3ds = AndroidGamepadMapper.mapMotion(ConsoleType.N3DS, 0f, 0f, 0.8f, 0f, -0.5f, 0.5f, 0.9f, 0.1f);
        assertTrue(n3ds.stick().x() > 50);
        assertTrue(n3ds.rightStick().x() < -25 && n3ds.rightStick().y() < -25);
        assertEquals(0.9f, n3ds.leftTrigger(), 1e-4f);
    }

    @Test public void gamepadRegistryClassifiesModelsReassignsReconnectAndPersistsCustomProfiles() {
        Path profileFile = temporary.getRoot().toPath().resolve("gamepads.properties");
        var reg = new AndroidGamepadRegistry(profileFile);

        assertEquals(AndroidGamepadRegistry.Kind.XBOX, AndroidGamepadRegistry.classify("Xbox Wireless Controller", 0x045e, 0x02fd));
        assertEquals(AndroidGamepadRegistry.Kind.XBOX, AndroidGamepadRegistry.classify("GameSir-Nova Lite", 0x3537, 0x1040));
        assertEquals(AndroidGamepadRegistry.Kind.PLAYSTATION, AndroidGamepadRegistry.classify("Wireless Controller", 0x054c, 0x09cc));
        assertEquals(AndroidGamepadRegistry.Kind.SWITCH, AndroidGamepadRegistry.classify("Pro Controller", 0x057e, 0x2009));
        assertEquals(AndroidGamepadRegistry.Kind.GENERIC, AndroidGamepadRegistry.classify("GameSir-Nova Lite Android", 0x3537, 0x1041));

        // Register Switch Pro (Player 1) and Generic pad (Player 2).
        var sw = reg.register(10, "desc-switch", "Pro Controller", 0x057e, 0x2009, "Bluetooth", 85);
        var gen = reg.register(11, "desc-generic", "Generic BT Pad", 0x1234, 0x5678, "Bluetooth", -1);
        assertEquals(1, sw.player);
        assertEquals(2, gen.player);
        assertFalse(reg.needsAutoWizard(sw));
        assertTrue(reg.needsAutoWizard(gen));

        // Switch mode swaps A/B so GBA/NES feel natural.
        assertEquals(Button.B, reg.mapKey(10, ConsoleType.GBA, AndroidGamepadRegistry.KEYCODE_BUTTON_A));
        assertEquals(Button.A, reg.mapKey(10, ConsoleType.GBA, AndroidGamepadRegistry.KEYCODE_BUTTON_B));

        // Bluetooth sleep/disconnect + reconnect with a NEW Android deviceId keeps Player 2!
        reg.unregister(11);
        var genReconnected = reg.register(42, "desc-generic", "Generic BT Pad", 0x1234, 0x5678, "Bluetooth", 70);
        assertEquals(2, genReconnected.player);

        // Save custom mapping for generic controller and reload from disk.
        reg.setCustomMapping("desc-generic", Map.of(Button.A, AndroidGamepadRegistry.KEYCODE_BUTTON_Y));
        assertFalse(reg.needsAutoWizard(genReconnected));
        var reloaded = new AndroidGamepadRegistry(profileFile);
        reloaded.register(99, "desc-generic", "Generic BT Pad", 0x1234, 0x5678, "Bluetooth", 70);
        assertEquals(Button.A, reloaded.mapKey(99, ConsoleType.GBA, AndroidGamepadRegistry.KEYCODE_BUTTON_Y));
        assertTrue(reloaded.diagnosticReport(ConsoleType.NDS).contains("Bateria        : 70%"));
    }

    @Test public void stateStoreAndRewindRoundTripDsAndN64AndRejectCorruption() throws IOException {
        Path root = temporary.getRoot().toPath();
        var store = new AndroidStateStore(root.resolve("games"));
        var dsRom = RomLoader.load(Files.write(root.resolve("state.nds"), sampleDsRom()));
        try (var ds = new NdsConsole(dsRom, root)) {
            ds.reset();
            var rewind = new AndroidRewind(32);
            for (int i = 0; i < AndroidRewind.LARGE_FRAME_INTERVAL + 2; i++) {
                rewind.beforeFrame(ds);
                ds.runFrame();
            }
            assertEquals(AndroidRewind.LARGE_FRAME_INTERVAL, rewind.interval());
            assertTrue(rewind.rewind(ds));

            int[] thumb = AndroidStateStore.scaleThumbnail(new int[256 * 384], 256, 384);
            byte[] snap = ds.captureState();
            store.save(dsRom, 1, thumb, snap);
            assertTrue(store.exists(dsRom, 1));
            assertArrayEquals(snap, store.load(dsRom, 1).data());

            // Corrupt saved file and verify SHA-256 rejection.
            Path slotFile = store.slotPath(dsRom, 1);
            byte[] bytes = Files.readAllBytes(slotFile);
            bytes[bytes.length - 5] ^= 0x55;
            Files.write(slotFile, bytes);
            assertThrows(IOException.class, () -> store.load(dsRom, 1));
        }
    }

    @Test public void cheatsLibraryBiosSettingsThemeAndSpeedWorkEndToEnd() throws IOException {
        Path root = temporary.getRoot().toPath();

        // Settings persistence
        var settings = new AndroidSettings(root.resolve("android.properties"));
        settings.set("performance.mode", true);
        settings.set("audio.volume", 75);
        settings.set("nds.layout", Preview.DsLayoutMode.HORIZONTAL);
        var reloadedSettings = new AndroidSettings(root.resolve("android.properties"));
        assertTrue(reloadedSettings.flag("performance.mode", false));
        assertEquals(75, reloadedSettings.number("audio.volume", 100, 0, 100));
        assertEquals(Preview.DsLayoutMode.HORIZONTAL, reloadedSettings.option("nds.layout", Preview.DsLayoutMode.AUTO));

        // Speed & Turbo
        assertEquals(0L, AndroidSpeed.UNLIMITED.period(16_666_667L, 4));
        assertNotEquals(0, AndroidSpeed.applyTurbo(0, true, false, 0L) & AndroidGamepadMapper.bit(Button.A));
        assertEquals(0, AndroidSpeed.applyTurbo(0, true, false, AndroidSpeed.TURBO_HALF_PERIOD_NANOS));

        // Cheats on DS
        var dsRom = RomLoader.load(Files.write(root.resolve("cheat.nds"), sampleDsRom()));
        try (var ds = new NdsConsole(dsRom, root)) {
            ds.reset();
            var cheats = new AndroidCheats();
            cheats.applyTo(ds, "# test\n22000120 0000007B\n");
            assertEquals(1, cheats.activeRamPatchCount());
            cheats.applyFramePatches(ds);
            assertEquals(0x7B, ds.read8(0x02000120));
        }

        // Library
        var library = new AndroidLibrary(root.resolve("library.properties"));
        String id = library.recordOpened(dsRom, "Metroid Test.nds", "/tmp/metroid.nds", null);
        library.setFavorite(id, true);
        library.addPlaytime(id, 125_000L);
        var favs = library.query("metroid", ConsoleType.NDS, true);
        assertEquals(1, favs.size());
        assertEquals("2 min", favs.get(0).formattedPlaytime());

        // BIOS Manager (including DS ZIP bundle extraction)
        var bios = new AndroidBiosManager(root.resolve("bios"));
        Path gbaBios = Files.write(root.resolve("gba.bin"), new byte[AndroidBiosManager.GBA_BIOS_BYTES]);
        assertTrue(bios.importFile(ConsoleType.GBA, gbaBios, "gba.bin").contains("importada"));
        assertNotNull(bios.optionalPathFor(ConsoleType.GBA));
        Path dsZip = root.resolve("ds_bios.zip");
        try (var zos = new ZipOutputStream(Files.newOutputStream(dsZip))) {
            zos.putNextEntry(new ZipEntry("biosnds9.rom"));
            zos.write(new byte[AndroidBiosManager.DS_BIOS9_BYTES]);
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("biosnds7.rom"));
            zos.write(new byte[AndroidBiosManager.DS_BIOS7_BYTES]);
            zos.closeEntry();
        }
        String dsImported = bios.importFile(ConsoleType.NDS, dsZip, "ds_bios.zip");
        assertTrue(dsImported.contains("bios9.bin") && dsImported.contains("bios7.bin"));
        assertTrue(bios.statusReport().contains("DS BIOS ARM9 (4 KiB): carregada"));

        // Themes & Language
        assertEquals(0xFFC5A7FF, AndroidTheme.resolve(ConsoleType.GBA, reloadedSettings).accent());
        reloadedSettings.set(AndroidTheme.keyFor(ConsoleType.GBA), AndroidTheme.Preset.MIDNIGHT);
        assertEquals(0xFF000000, AndroidTheme.resolve(ConsoleType.GBA, reloadedSettings).desk());
        AndroidText.use("en");
        assertEquals("Open ROM", AndroidText.text("Abrir ROM"));
        AndroidText.use("pt");
        assertEquals("Abrir ROM", AndroidText.text("Abrir ROM"));
    }

    @Test public void mediaCaptureWritesValidWavAndAviFilesAndNetplayProtocolRoundTrips() throws Exception {
        Path root = temporary.getRoot().toPath();
        CountDownLatch wavDone = new CountDownLatch(1);
        AtomicReference<String> wavErr = new AtomicReference<>();
        Path wavPath = root.resolve("out.wav");
        var wav = AndroidMediaCapture.startAudio(wavPath, 48_000, 2, err -> {
            wavErr.set(err);
            wavDone.countDown();
        });
        wav.offerAudio(new short[]{1000, -1000, 2000, -2000}, 4);
        wav.finish();
        assertTrue(wavDone.await(5, TimeUnit.SECONDS));
        assertNull(wavErr.get());
        byte[] wavBytes = Files.readAllBytes(wavPath);
        assertEquals('R', wavBytes[0]);
        assertEquals('W', wavBytes[8]);
        assertEquals(44 + 8, wavBytes.length);

        CountDownLatch aviDone = new CountDownLatch(1);
        AtomicReference<String> aviErr = new AtomicReference<>();
        Path aviPath = root.resolve("out.avi");
        var avi = AndroidMediaCapture.startVideo(aviPath, 8, 4, 60.0, err -> {
            aviErr.set(err);
            aviDone.countDown();
        });
        avi.offerVideo(new int[8 * 4], 8, 4);
        avi.finish();
        assertTrue(aviDone.await(5, TimeUnit.SECONDS));
        assertNull(aviErr.get());
        byte[] aviBytes = Files.readAllBytes(aviPath);
        assertEquals('R', aviBytes[0]);
        assertEquals('A', aviBytes[8]);
        assertTrue(aviBytes.length > 200);

        // Netplay protocol Hello + Frame round-trip
        byte[] hash = new byte[32];
        hash[0] = 7;
        var game = new AndroidNetplay.Game(ConsoleType.NES, hash, new byte[0], 0L, 12345L);
        var hostHello = AndroidNetplay.localHello(true, 3, game);
        var guestHello = AndroidNetplay.localHello(false, 2, game);
        var baos = new ByteArrayOutputStream();
        try (var dos = new DataOutputStream(baos)) {
            AndroidNetplay.writeHello(dos, hostHello);
            AndroidNetplay.writeFrame(dos, new AndroidNetplay.Frame(42, 0x15, 0, 0, 999L));
        }
        try (var dis = new DataInputStream(new ByteArrayInputStream(baos.toByteArray()))) {
            var readHello = AndroidNetplay.readHello(dis);
            assertEquals(3, AndroidNetplay.negotiate(guestHello, readHello));
            var readFrame = AndroidNetplay.readFrame(dis);
            assertEquals(42, readFrame.number());
            assertEquals(0x15, readFrame.buttons());
            assertEquals(999L, readFrame.state());
        }
    }

    private static byte[] sampleDsRom() {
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
        return cart.array();
    }

    private static byte[] sampleN64Rom() {
        return ByteBuffer.allocate(0x1100).putInt(0, 0x80371240).putInt(0x40, 0x1000ffff).array();
    }
}
