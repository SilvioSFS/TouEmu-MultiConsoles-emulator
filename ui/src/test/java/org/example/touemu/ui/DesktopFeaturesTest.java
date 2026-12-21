package org.example.touemu.ui;

import org.example.touemu.core.AppInfo;
import org.example.touemu.core.Console;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gba.GbaConsole;
import org.example.touemu.gbc.GbcConsole;
import org.example.touemu.nes.NesConsole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class DesktopFeaturesTest {
    @TempDir
    Path temp;

    @Test
    void slotsHaveIndependentThumbnailsAndRejectCorruptedPayloads() throws IOException {
        var rom = rom("game.nes", LocalMultiplayerTest.twoPlayerNes());
        var other = rom("other/game.nes", AudioTestCartridges.nes());
        var store = new GameFiles(temp.resolve("saves"));
        int[] thumb = new int[GameFiles.THUMBNAIL_HEIGHT * GameFiles.THUMBNAIL_WIDTH];
        thumb[0] = 0xFF334455;
        byte[] data;
        int savedColor;
        int continuedColor;
        try (var console = new NesConsole(rom)) {
            advance(console, 6);
            data = console.captureState();
            savedColor = pixel(console);
            console.secondInput().setPressed(org.example.touemu.core.Input.Button.A, true);
            advance(console, 5);
            continuedColor = pixel(console);
        }
        store.save(rom, 1, thumb, data);
        thumb[0] = 0xFF123456;
        store.save(rom, 0, thumb, data);
        assertArrayEquals(data, store.load(rom, 1).data());
        try (var reopened = new NesConsole(rom)) {
            reopened.restoreState(store.load(rom, 1).data());
            assertEquals(savedColor, pixel(reopened));
            reopened.secondInput().setPressed(org.example.touemu.core.Input.Button.A, true);
            advance(reopened, 5);
            assertEquals(continuedColor, pixel(reopened));
        }
        assertEquals(0xFF334455, store.preview(rom, 1).thumbnail()[0]);
        assertEquals(0xFF123456, store.preview(rom, 0).thumbnail()[0]);
        assertFalse(store.exists(rom, 2));
        assertFalse(store.exists(other, 1));

        Path path = temp.resolve("saves").resolve(GameFiles.identifier(rom)).resolve("slot1.state");
        byte[] file = Files.readAllBytes(path);
        file[file.length - 1] ^= 1;
        Files.write(path, file);
        assertThrows(IOException.class, () -> store.load(rom, 1));
    }

    @Test
    void favoritesPlaytimeAndPreferencesSurviveReloadByContent() throws IOException {
        byte[] game = AudioTestCartridges.nes();
        var first = rom("first.nes", game);
        var renamed = rom("renamed.nes", game);
        Path libraryFile = temp.resolve("library.properties");
        var library = new GameLibrary(libraryFile);
        var otherWindow = new GameLibrary(libraryFile);
        library.opened(first);
        otherWindow.opened(renamed);
        library.favorite(library.recent().get(0), true);
        library.played(GameFiles.identifier(first), 65_000);
        otherWindow.played(GameFiles.identifier(first), 25_000);
        Path archive = temp.resolve("cartridges.zip");
        String zipEntry = "nes/another-game.nes";
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry(zipEntry));
            zip.write(LocalMultiplayerTest.twoPlayerNes());
        }
        otherWindow.opened(RomLoader.loadZipEntry(archive, zipEntry));
        var reopened = new GameLibrary(libraryFile).recent();
        assertEquals(2, reopened.size());
        var renamedEntry = reopened.stream().filter(entry -> entry.name().equals("renamed.nes")).findFirst().orElseThrow();
        assertEquals(90_000, renamedEntry.playedMillis());
        assertTrue(renamedEntry.favorite());
        var archived = reopened.stream().filter(entry -> entry.path().equals(archive)).findFirst().orElseThrow();
        assertEquals(zipEntry, archived.zipEntry());
        assertEquals(archived.id(), GameFiles.identifier(RomLoader.loadZipEntry(archived.path(), archived.zipEntry())));

        Path desktop = temp.resolve("desktop.properties");
        var original = new DesktopSettings(desktop, DesktopFeaturesTest::failSetting);
        var otherSettings = new DesktopSettings(desktop, DesktopFeaturesTest::failSetting);
        original.set("display.filter", DisplayPanel.Filter.LCD);
        original.set("display.scale", 4);
        otherSettings.set("auto.state", true);
        otherSettings.set("language", "en");
        var prefs = new DesktopSettings(desktop, DesktopFeaturesTest::failSetting);
        assertEquals(DisplayPanel.Filter.LCD, prefs.option("display.filter", DisplayPanel.Filter.PIXEL));
        assertEquals(4, prefs.number("display.scale", 2, 1, 6));
        assertTrue(prefs.flag("auto.state", false));
        try {
            UiText.use(prefs.text("language", "pt"));
            assertEquals("Game library", UiText.text("Biblioteca de jogos"));
            assertEquals("Loading first.nes", UiText.text("Carregando first.nes"));
        } finally {
            UiText.use("pt");
        }
    }

    @Test
    void gameGenieAffectsOnlyAMatchingByteAtTheMappedPrgAddress() throws IOException {
        byte[] image = LocalMultiplayerTest.twoPlayerNes();
        int offset = 16;
        while (!(image[offset] == (byte) 0x8A && image[offset + 1] == 0x09 && image[offset + 2] == 0x14)) {
            offset++;
        }
        int address = 0x8000 + offset - 16 + 2;
        try (var console = new NesConsole(rom("genie.nes", image))) {
            advance(console, 5);
            int original = pixel(console);
            console.setCheats(List.of(gameGenie(address, 0x2A, 0x15)));
            advance(console, 3);
            assertEquals(original, pixel(console));
            console.setCheats(List.of(gameGenie(address, 0x2A, 0x14)));
            advance(console, 3);
            assertNotEquals(original, pixel(console));
            console.setCheats(List.of());
            advance(console, 3);
            assertEquals(original, pixel(console));
        }
    }

    @Test
    void gbcGameSharkAndCodeBreakerWriteTheCartridgesRamAddress() throws IOException {
        byte[] image = AudioTestCartridges.gbc();
        ByteBuffer code = ByteBuffer.wrap(image).position(0x150);
        bytes(code, 0x3E, 0x91, 0xE0, 0x40, // LCD on.
                0xF0, 0x44, 0xFE, 144, 0x38, 0xFA, // Wait for VBlank.
                0x3E, 0x80, 0xE0, 0x68, 0xFA, 0, 0xC0, 0xE0, 0x69, 0xAF, 0xE0, 0x69,
                0xF0, 0x44, 0xFE, 144, 0x30, 0xFA, 0x18, 0xE7);
        RomImage cartridge = rom("cheat.gbc", image);
        Path boot = temp.resolve("missing.bin");
        var saves = new GameFiles(temp.resolve("saves"));
        int savedColor;
        try (var console = new GbcConsole(cartridge, boot)) {
            console.setCheats(List.of("011F00C0"));
            advance(console, 8);
            savedColor = pixel(console);
            int red = (savedColor >>> 16) & 255;
            assertTrue(red > 200);
            saves.save(cartridge, 1, new int[GameFiles.THUMBNAIL_WIDTH * GameFiles.THUMBNAIL_HEIGHT], console.captureState());
            console.setCheats(List.of("00C000-03"));
            advance(console, 8);
            assertTrue(((pixel(console) >>> 16) & 255) < red - 100);
        }
        try (var reopened = new GbcConsole(cartridge, boot)) {
            reopened.restoreState(saves.load(cartridge, 1).data());
            advance(reopened, 6);
            assertEquals(savedColor, pixel(reopened));
        }
    }

    @Test
    void gbaCodeBreakerAndGameSharkWriteTheColorUsedByTheGame() throws IOException {
        byte[] image = AudioTestCartridges.gba();
        ByteBuffer code = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN).position(0xC0);
        for (int instruction : new int[] {
                0xE3A01301, 0xE3A02405, 0xE3A03402, 0xE3A00000, 0xE1C100B0,
                0xE1D300B0, 0xE1C200B0, 0xEAFFFFFC
        }) {
            code.putInt(instruction);
        }
        RomImage cartridge = rom("cheat.gba", image);
        Path bios = temp.resolve("missing.bin");
        var saves = new GameFiles(temp.resolve("saves"));
        try (var console = new GbaConsole(cartridge, bios)) {
            advance(console, 4);
            int original = pixel(console);
            console.setCheats(List.of("82000000 001F"));
            advance(console, 6);
            assertNotEquals(original, pixel(console));
            assertEquals(0xFFFF0000, pixel(console));
            console.setCheats(List.of("E32751F2 99233DCB")); // GameShark v1, RAM halfword 0x03E0.
            advance(console, 6);
            assertEquals(0xFF00FF00, pixel(console));
            saves.save(cartridge, 1, new int[GameFiles.THUMBNAIL_WIDTH * GameFiles.THUMBNAIL_HEIGHT], console.captureState());
        }
        try (var reopened = new GbaConsole(cartridge, bios)) {
            reopened.restoreState(saves.load(cartridge, 1).data());
            advance(reopened, 6);
            assertEquals(0xFF00FF00, pixel(reopened));
        }
    }

    @Test
    void recordingWritesReadableWaveAndJpegFramesInAvi() throws Exception {
        try (var console = new NesConsole(rom("capture.nes", AudioTestCartridges.nes()))) {
            Path wav = temp.resolve("sound.wav");
            Path avi = temp.resolve("picture.avi");
            var completed = new CountDownLatch(2);
            var error = new AtomicReference<String>();
            var audio = new MediaCapture(MediaCapture.Kind.AUDIO, wav, false, console, problem -> {
                if (problem != null) error.set(problem);
                completed.countDown();
            });
            var video = new MediaCapture(MediaCapture.Kind.VIDEO, avi, false, console, problem -> {
                if (problem != null) error.set(problem);
                completed.countDown();
            });
            try {
                short[] pcm = new short[4096];
                for (int i = 0; i < 3; i++) {
                    console.runFrame();
                    video.video(console.video());
                    audio.audio(pcm, console.audio().drainSamples(pcm));
                }
            } finally {
                audio.finish();
                video.finish();
            }
            assertTrue(completed.await(5, TimeUnit.SECONDS));
            assertNull(error.get());
            try (var stream = AudioSystem.getAudioInputStream(wav.toFile())) {
                assertEquals(48_000, stream.getFormat().getSampleRate());
                assertEquals(1, stream.getFormat().getChannels());
                assertTrue(stream.getFrameLength() > 1_000);
            }
            byte[] aviBytes = Files.readAllBytes(avi);
            int marker = indexOf(aviBytes, "movi");
            assertTrue(marker > 0);
            int length = ByteBuffer.wrap(aviBytes).order(ByteOrder.LITTLE_ENDIAN).getInt(marker + 8);
            var picture = ImageIO.read(new ByteArrayInputStream(aviBytes, marker + 12, length));
            assertEquals(256, picture.getWidth());
            assertEquals(240, picture.getHeight());
            assertTrue(indexOf(aviBytes, "idx1") > marker);
            assertEquals(aviBytes.length - 8, ByteBuffer.wrap(aviBytes).order(ByteOrder.LITTLE_ENDIAN).getInt(4));
        }
    }

    private static void failSetting(String message) {
        fail(message);
    }

    private RomImage rom(String name, byte[] bytes) throws IOException {
        Path path = temp.resolve(name);
        Files.createDirectories(path.getParent());
        return RomLoader.load(Files.write(path, bytes));
    }

    private static int pixel(Console console) {
        var video = console.video();
        int[] pixels = new int[video.width() * video.height()];
        video.copyArgbTo(pixels);
        return pixels[0];
    }

    private static void advance(Console console, int frames) {
        short[] audio = new short[4096];
        for (int i = 0; i < frames; i++) {
            console.runFrame();
            console.audio().drainSamples(audio);
        }
    }

    private static void bytes(ByteBuffer target, int... values) {
        for (int value : values) {
            target.put((byte) value);
        }
    }

    private static String gameGenie(int address, int value, int compare) {
        int[] nibbles = { (value & 7) | (value >>> 4 & 8), (value >>> 4 & 7) | (address >>> 4 & 8),
                address >>> 4 & 7 | 8, (address >>> 12 & 7) | (address & 8),
                (address & 7) | (address >>> 8 & 8), (address >>> 8 & 7) | (compare & 8),
                (compare & 7) | (compare >>> 4 & 8), (compare >>> 4 & 7) | (value & 8) };
        StringBuilder result = new StringBuilder();
        for (int nibble : nibbles) {
            result.append("APZLGITYEOXUKSVN".charAt(nibble));
        }
        return result.toString();
    }

    @Test
    void welcomeScreenAndBrandingUseOfficialSloganWithoutChangingAppName() {
        assertEquals("TouEmu", AppInfo.NAME);
        assertEquals("TouEmu, o emulador da nostalgia", AppInfo.SLOGAN);
        var panel = new DisplayPanel(() -> { });
        panel.setSize(panel.getPreferredSize());
        assertTrue(panel.getAccessibleContext().getAccessibleName().contains(AppInfo.SLOGAN));
        var canvas = new java.awt.image.BufferedImage(panel.getWidth(), panel.getHeight(), java.awt.image.BufferedImage.TYPE_INT_ARGB);
        var g = canvas.createGraphics();
        try {
            panel.paintComponent(g);
        } finally {
            g.dispose();
        }
        try {
            UiText.use("en");
            assertEquals("Help", UiText.text("Ajuda"));
            assertEquals("About TouEmu…", UiText.text("Sobre o TouEmu…"));
        } finally {
            UiText.use("pt");
        }
    }

    private static int indexOf(byte[] bytes, String marker) {
        byte[] code = marker.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        for (int i = 0; i <= bytes.length - code.length; i++) {
            if (java.util.Arrays.equals(bytes, i, i + code.length, code, 0, code.length)) {
                return i;
            }
        }
        return -1;
    }
}
