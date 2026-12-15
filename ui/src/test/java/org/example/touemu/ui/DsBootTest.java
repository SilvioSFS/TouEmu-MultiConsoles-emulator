package org.example.touemu.ui;

import org.example.touemu.core.BootRom;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.nds.NdsConsole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.*;

class DsBootTest {
    @TempDir Path root;

    @Test
    void readsOnlyTheChosenFolderAndReportsAcceptedNames() throws IOException {
        Path project = Files.createDirectory(root.resolve("BIOS"));
        Files.write(root.resolve("bios7.bin"), fakeBios());
        Files.write(Files.createDirectory(project.resolve("nds")).resolve("bios7.bin"), fakeBios());
        RomImage image = load(encrypted());
        assertThrows(IOException.class, () -> new NdsConsole(image, project));
        Path arm7 = Files.write(project.resolve("NDS_BIOS_ARM7.BIN"), fakeBios());
        Path arm9 = Files.write(project.resolve("Bios-ARM9.RoM"), new byte[4096]);
        Path firmware = Files.write(project.resolve("Nintendo DS Firmware.BIN"), new byte[262144]);
        try (var ds = new NdsConsole(image, project)) {
            assertEquals(arm7, ds.bios7().path().orElseThrow());
            assertEquals(arm9, ds.bootRom().path().orElseThrow());
            assertEquals(firmware, ds.firmware().path().orElseThrow());
            assertTrue(ds.firmwareSummary().contains(project.toString()));
            assertTrue(ds.firmwareSummary().contains(arm9.getFileName().toString()));
        }
    }

    @Test
    void readsOnlyTheRequestedRarEntryInMemoryAndPrefersLooseFiles() throws IOException {
        RomImage image = load(encrypted());
        Path path = Files.write(root.resolve(DsBiosArchive.NAME), storedRar("biosnds7.rom", fakeBios()));
        try (var archive = new DsBiosArchive(root);
             var ds = new NdsConsole(image, root, archive::read)) {
            assertEquals(path, ds.bios7().path().orElseThrow());
            assertArrayEquals(fakeBios(), ds.bios7().bytes().orElseThrow());
            assertEquals(BootRom.Status.MISSING, ds.bootRom().status());
            assertTrue(ds.firmwareSummary().contains(DsBiosArchive.NAME));
            assertFalse(Files.exists(root.resolve("biosnds7.rom")));
        }
        Path loose = Files.write(root.resolve("bios7.bin"), fakeBios());
        Files.write(path, storedRar("biosnds7.rom", new byte[2]));
        try (var archive = new DsBiosArchive(root);
             var ds = new NdsConsole(image, root, archive::read)) {
            assertEquals(loose, ds.bios7().path().orElseThrow());
            var error = assertThrows(IOException.class, () -> archive.read("biosnds7.rom", 16384));
            assertTrue(error.getMessage().contains("2 bytes"));
        }
    }

    @Test
    void ignoresNestedRarPathsAndReportsCorruptArchives() throws IOException {
        Path path = Files.write(root.resolve(DsBiosArchive.NAME), storedRar("../biosnds7.rom", fakeBios()));
        try (var archive = new DsBiosArchive(root)) {
            assertTrue(archive.read("biosnds7.rom", 16384).isEmpty());
        }
        Files.writeString(path, "inválido");
        try (var archive = new DsBiosArchive(root)) {
            assertThrows(IOException.class, () -> archive.read("biosnds7.rom", 16384));
        }
    }

    // RAR4 with one stored entry. No firmware files or external tools are needed.
    private static byte[] storedRar(String name, byte[] data) {
        byte[] filename = name.getBytes(StandardCharsets.US_ASCII);
        var bytes = ByteBuffer.allocate(7 + 13 + 32 + filename.length + data.length + 7).order(ByteOrder.LITTLE_ENDIAN);
        bytes.put(new byte[]{'R','a','r','!', 0x1a, 7, 0});
        bytes.putShort((short) 0).put((byte) 0x73).putShort((short) 0).putShort((short) 13).putShort((short) 0).putInt(0);
        headerCrc(bytes, 7);
        CRC32 crc = new CRC32();
        crc.update(data);
        bytes.putShort((short) 0).put((byte) 0x74).putShort((short) 0x8000).putShort((short) (32 + filename.length));
        bytes.putInt(data.length).putInt(data.length).put((byte) 2).putInt((int) crc.getValue()).putInt(0);
        bytes.put((byte) 20).put((byte) 0x30).putShort((short) filename.length).putInt(32).put(filename);
        headerCrc(bytes, 20);
        bytes.put(data);
        int end = bytes.position();
        bytes.putShort((short) 0).put((byte) 0x7b).putShort((short) 0).putShort((short) 7);
        headerCrc(bytes, end);
        return bytes.array();
    }

    private static void headerCrc(ByteBuffer data, int offset) {
        CRC32 crc = new CRC32();
        crc.update(data.array(), offset + 2, data.position() - offset - 2);
        data.putShort(offset, (short) crc.getValue());
    }

    @Test
    void explainsWhenTheConfiguredPathIsAnArchiveInsteadOfAFolder() throws IOException {
        RomImage image = load(encrypted());
        Path archive = Files.createFile(root.resolve("BIOS.rar"));
        var failure = assertThrows(IOException.class, () -> new NdsConsole(image, archive));
        assertTrue(failure.getMessage().contains("extraia"));
        assertTrue(failure.getMessage().contains("BIOS.rar"));
    }

    @Test
    void desktopUsesOneDirectoryForBothConsolesUnlessExplicitlyChanged() throws IOException {
        String old = System.getProperty("user.home");
        String launcher = System.getProperty("jpackage.app-path");
        try {
            System.setProperty("user.home", root.toString());
            Files.createDirectories(root.resolve(".emulador/bios/nds"));
            Files.createDirectories(root.resolve(".emulador/bios/n64"));
            var defaults = new BiosSettings(null);
            for (String executable : new String[]{"bin/TouEmu", "TouEmu.exe"}) {
                System.setProperty("jpackage.app-path", root.resolve("My Games").resolve(executable).toString());
                assertEquals(root.resolve("My Games/BIOS"), defaults.firmwareDirectoryFor(ConsoleType.NDS));
                assertEquals(root.resolve("My Games/BIOS"), defaults.firmwareDirectoryFor(ConsoleType.N64));
            }
            var settings = new BiosSettings(root.resolve("override").toString());
            assertEquals(root.resolve("override"), settings.firmwareDirectoryFor(ConsoleType.NDS));
            settings.select(ConsoleType.NDS, root.resolve("selected"));
            assertEquals(root.resolve("selected"), settings.firmwareDirectoryFor(ConsoleType.NDS));
            assertEquals(root.resolve("selected"), defaults.firmwareDirectoryFor(ConsoleType.NDS));
            assertEquals(root.resolve("override"), settings.firmwareDirectoryFor(ConsoleType.N64));
        } finally {
            System.setProperty("user.home", old);
            if (launcher == null) System.clearProperty("jpackage.app-path");
            else System.setProperty("jpackage.app-path", launcher);
        }
    }

    @Test
    void findsTheProjectOrPortableJarFolderIndependentlyOfTheWorkingDirectory() {
        assertEquals(root.resolve("BIOS"), BiosSettings.directoryForCode(root.resolve("ui/target/classes")));
        assertEquals(root.resolve("BIOS"), BiosSettings.directoryForCode(root.resolve("ui/target/ui-0.1.0.jar")));
        assertEquals(root.resolve("Tou Emu/BIOS"), BiosSettings.directoryForCode(root.resolve("Tou Emu/TouEmu.jar")));
    }

    @Test
    void decryptsTheFirstTwoKiBOnlyAndLeavesTheOriginalImageAndSaveIdentityAlone() throws IOException {
        Files.write(root.resolve("bios7.bin"), fakeBios());
        byte[] cart = encrypted();
        RomImage image = load(cart);
        byte[] hash = image.sha256();
        try (var ds = new NdsConsole(image, root)) {
            assertTrue(ds.firmwareSummary().contains("decifrada pela BIOS ARM7"));
            for (int reset = 0; reset < 2; reset++) {
                ds.reset();
                assertEquals(0xff, ds.read8(0x02000000));
                assertEquals(0xe7, ds.read8(0x02000007));
                for (int i = 8; i < 2048; i++) assertEquals('1' + (i & 7), ds.read8(0x02000000 + i));
                assertEquals(0, ds.read8(0x02000800));
                assertEquals(1, ds.step());
                ds.write8(0x02000008, 0);
            }
        }
        assertArrayEquals(cart, image.bytes());
        assertArrayEquals(cart, Files.readAllBytes(image.path()));
        assertArrayEquals(hash, image.sha256());
    }

    @Test
    void refusesEncryptedCartWithMissingTruncatedOrWrongArm7AndDetectsDamagedData() throws IOException {
        byte[] cart = encrypted();
        RomImage image = load(cart);
        var missing = assertThrows(IOException.class, () -> new NdsConsole(image, root));
        assertTrue(missing.getMessage().contains("BIOS ARM7"));
        Path bios7 = Files.write(root.resolve("bios7.bin"), new byte[40]);
        var truncated = assertThrows(IOException.class, () -> new NdsConsole(image, root));
        assertTrue(truncated.getMessage().contains("40 bytes"));
        assertTrue(truncated.getMessage().contains("16384 bytes"));
        Files.write(bios7, new byte[16384]);
        var wrong = assertThrows(IOException.class, () -> new NdsConsole(image, root));
        assertTrue(wrong.getMessage().contains("decifrar"));
        Files.write(bios7, fakeBios());
        cart[0x7fff] ^= 1;
        RomImage damaged = load(cart);
        var error = assertThrows(IOException.class, () -> new NdsConsole(damaged, root));
        assertTrue(error.getMessage().contains("integridade"));
    }

    @Test
    void alreadyDecryptedMarkersAndHomebrewDoNotRequireBios() throws IOException {
        for (long marker : new long[]{0xe7ffdeffe7ffdeffL, 0x6a624f7972636e65L, 0L}) {
            byte[] cart = encrypted();
            ByteBuffer.wrap(cart).order(ByteOrder.LITTLE_ENDIAN).putLong(0x4000, marker);
            if (marker == 0) java.util.Arrays.fill(cart, 0x4000, 0x4800, (byte) 0);
            try (var ds = new NdsConsole(load(cart), root)) {
                assertEquals(BootRom.Status.MISSING, ds.bios7().status());
                ds.reset();
                assertEquals(marker == 0 ? 0 : 0xff, ds.read8(0x02000000));
                assertEquals(1, ds.step());
            }
        }
    }

    private RomImage load(byte[] cart) throws IOException {
        return RomLoader.load(Files.write(root.resolve("test.nds"), cart));
    }

    private static byte[] fakeBios() {
        byte[] bytes = new byte[16384];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) i;
        return bytes;
    }

    private static byte[] encrypted() {
        var data = ByteBuffer.allocate(0x8004).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(0x0c, 0x44434241); // Synthetic game code ABCD
        data.putInt(0x20, 0x4000).putInt(0x24, 0x02000800).putInt(0x28, 0x02000000).putInt(0x2c, 0x4000);
        data.putInt(0x30, 0x8000).putInt(0x34, 0x03800000).putInt(0x38, 0x03800000).putInt(0x3c, 4);
        // Independent KEY1 test vector using fakeBios(), the ID and 255 copies of "12345678".
        data.putLong(0x4000, 0x960da7958fc49baaL);
        for (int i = 0x4008; i < 0x4800; i += 8) data.putLong(i, 0x683248662494f5b0L);
        data.putShort(0x6c, (short) 0xb39c);
        int crc = 0xffff;
        for (int i = 0; i < 0x15e; i++) {
            crc ^= data.get(i) & 255;
            for (int bit = 0; bit < 8; bit++) crc = (crc >>> 1) ^ ((crc & 1) == 0 ? 0 : 0xa001);
        }
        return data.putShort(0x15e, (short) crc).array();
    }
}
