package org.example.touemu.ui;

import org.example.touemu.core.BootRom;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.Input;
import org.example.touemu.core.RomLoader;
import org.example.touemu.n64.N64Console;
import org.example.touemu.nds.NdsConsole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ExperimentalConsoleTest {
    @TempDir Path directory;

    @Test
    void detectsDsFromHeaderAndRejectsBadCrcAndOutOfBoundsArmSection() throws IOException {
        Path path = directory.resolve("example.NDS");
        byte[] cart = ndsImage(false);
        assertEquals(ConsoleType.NDS, RomLoader.load(Files.write(path, cart)).type());
        cart[0] = 1;
        var badCrc = assertThrows(IOException.class, () -> RomLoader.load(Files.write(path, cart)));
        assertTrue(badCrc.getMessage().contains("CRC"));
        var badRange = assertThrows(IOException.class, () -> RomLoader.load(Files.write(path, ndsImage(true))));
        assertTrue(badRange.getMessage().contains("ARM7"));
    }

    @Test
    void canonicalizesThreeN64ByteOrdersInFilesAndMixedZip() throws IOException {
        byte[] original = n64Image();
        var big = RomLoader.load(Files.write(directory.resolve("a.z64"), original));
        byte[] pairs = swapped(original, 1);
        byte[] words = swapped(original, 3);
        assertArrayEquals(original, RomLoader.load(Files.write(directory.resolve("b.v64"), pairs)).bytes());
        assertArrayEquals(big.sha256(), RomLoader.load(Files.write(directory.resolve("c.N64"), words)).sha256());
        Path archive = directory.resolve("games.zip");
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            write(zip, "DS/a.nds", ndsImage(false));
            write(zip, "N64/a.n64", words);
        }
        assertEquals(List.of("DS/a.nds", "N64/a.n64"), RomLoader.listZipEntries(archive));
        assertEquals(ConsoleType.NDS, RomLoader.loadZipEntry(archive, "DS/a.nds").type());
        assertArrayEquals(original, RomLoader.loadZipEntry(archive, "N64/a.n64").bytes());

        Path invalid = directory.resolve("bad.z64");
        assertThrows(IOException.class, () -> RomLoader.load(Files.write(invalid, new byte[0x1000])));
        assertThrows(IOException.class, () -> RomLoader.load(Files.write(invalid, java.util.Arrays.copyOf(original, original.length - 1))));
    }

    @Test
    void libraryFindsBothPreviewsAndPreservesZipSelectionAcrossReloads() throws IOException {
        Path archive = directory.resolve("cartuchos.zip");
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            write(zip, "test/one.nds", ndsImage(false));
            write(zip, "test/two.v64", swapped(n64Image(), 1));
        }
        var file = directory.resolve("library.properties");
        var library = new GameLibrary(file);
        for (String entry : RomLoader.listZipEntries(archive)) {
            var rom = RomLoader.loadZipEntry(archive, entry);
            library.opened(rom);
            library.played(GameFiles.identifier(rom), 1200);
        }
        var games = new GameLibrary(file).recent();
        assertEquals(2, games.size());
        for (var game : games) {
            assertEquals(1200, game.playedMillis());
            assertEquals(archive, game.path());
            assertEquals(game.console(), RomLoader.loadZipEntry(game.path(), game.zipEntry()).type());
            assertTrue(game.matches(game.console().name()));
            assertTrue(game.matches(game.console() == ConsoleType.NDS ? "nintendo ds" : "Nintendo 64"));
        }
        var n64 = games.stream().filter(game -> game.matches("N64")).findFirst().orElseThrow();
        library.favorite(n64, true);
        library.opened(RomLoader.load(Files.write(directory.resolve("copy.z64"), n64Image())));
        var updated = new GameLibrary(file).recent();
        assertEquals(2, updated.size());
        assertTrue(updated.stream().anyMatch(entry -> entry.favorite() && entry.name().equals("copy.z64")));
    }

    @Test
    void validatesDsFirmwareAndAcceptsTheProvidedArchiveNames() throws IOException {
        var rom = RomLoader.load(Files.write(directory.resolve("cart.nds"), ndsImage(false)));
        Files.write(directory.resolve("biosnds7.rom"), new byte[16384]);
        Files.write(directory.resolve("biosnds9.rom"), new byte[4096]);
        Files.write(directory.resolve("firmware.bin"), new byte[262144]);
        try (var console = new NdsConsole(rom, directory)) {
            assertEquals(BootRom.Status.LOADED, console.bios7().status());
            assertEquals(BootRom.Status.LOADED, console.bootRom().status());
            assertEquals(BootRom.Status.LOADED, console.firmware().status());
            assertEquals(384, console.video().height());
            console.input().setPressed(Input.Button.A, true);
            assertTrue(console.input().isPressed(Input.Button.A));
            assertFalse(console.supportsSnapshots());
            assertThrows(UnsupportedOperationException.class, console::runFrame);
        }
        Files.write(directory.resolve("bios7.bin"), new byte[2]);
        Files.delete(directory.resolve("firmware.bin"));
        try (var console = new NdsConsole(rom, directory)) {
            assertEquals(BootRom.Status.INVALID_SIZE, console.bios7().status());
            assertEquals(BootRom.Status.MISSING, console.firmware().status());
            assertTrue(console.firmwareSummary().contains("Inicialização direta experimental"));
        }
    }

    @Test
    void acceptsTheOptionalPifRomAndDistinguishesAbsenceFromInvalidSize() throws IOException {
        var rom = RomLoader.load(Files.write(directory.resolve("cart.z64"), n64Image()));
        try (var console = new N64Console(rom, directory)) {
            assertEquals(BootRom.Status.MISSING, console.bootRom().status());
            assertTrue(console.firmwareSummary().contains("HLE"));
            assertEquals(5 * 32 * 1024, console.batteryData().length);
        }
        Path pif = directory.resolve("pif.rom");
        Files.write(pif, new byte[2048]);
        try (var console = new N64Console(rom, directory)) {
            assertEquals(BootRom.Status.INVALID_SIZE, console.bootRom().status());
        }
        Files.write(pif, new byte[1984]);
        try (var console = new N64Console(rom, directory)) {
            assertEquals(BootRom.Status.LOADED, console.bootRom().status());
        }
    }

    private static byte[] ndsImage(boolean invalidArm7) {
        var image = ByteBuffer.allocate(0x400).order(ByteOrder.LITTLE_ENDIAN);
        image.putInt(0x20, 0x200).putInt(0x2C, 4);
        image.putInt(0x30, 0x300).putInt(0x3C, invalidArm7 ? -1 : 4);
        image.putShort(0x15E, (short) (invalidArm7 ? 0xBA91 : 0x807E));
        return image.array();
    }

    private static byte[] n64Image() {
        var image = ByteBuffer.allocate(0x1004);
        image.putInt(0, 0x80371240).putInt(0x1000, 0x12345678);
        return image.array();
    }

    private static byte[] swapped(byte[] original, int mask) {
        byte[] result = new byte[original.length];
        for (int i = 0; i < result.length; i++) result[i] = original[i ^ mask];
        return result;
    }

    private static void write(ZipOutputStream zip, String name, byte[] data) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(data);
        zip.closeEntry();
    }
}
