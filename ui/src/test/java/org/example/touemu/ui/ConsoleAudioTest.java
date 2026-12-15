package org.example.touemu.ui;

import org.example.touemu.core.Audio;
import org.example.touemu.core.Console;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gba.GbaConsole;
import org.example.touemu.gbc.GbcConsole;
import org.example.touemu.nes.NesConsole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConsoleAudioTest {
    @TempDir
    Path temporary;

    @Test
    void nativeCoresExecuteAlternativeFileNamesAfterHeaderDetection() throws IOException {
        var gba = RomLoader.load(Files.write(temporary.resolve("audio.agb"), AudioTestCartridges.gba()));
        var gb = RomLoader.load(Files.write(temporary.resolve("audio.rom"), AudioTestCartridges.gbc()));
        var nes = RomLoader.load(Files.write(temporary.resolve("audio.bin"), AudioTestCartridges.nes()));
        try (var advance = new GbaConsole(gba, temporary.resolve("missing-gba.bin"));
             var color = new GbcConsole(gb, temporary.resolve("missing-gbc.bin"));
             var home = new NesConsole(nes)) {
            for (Console console : java.util.List.of(advance, color, home)) {
                assertTrue(readFrames(console, new short[4097], 25).peak() > 16, console.type().name());
            }
        }
    }

    @Test
    void gbaProducesBothDirectSoundChannelsAndFourPsgChannels() throws IOException {
        Path cartridge = Files.write(temporary.resolve("audio.gba"), AudioTestCartridges.gba());
        try (Console console = new GbaConsole(RomLoader.load(cartridge), temporary.resolve("missing-gba.bin"))) {
            assertEquals(6, console.audio().tracks().size());
            assertEquals(2, console.audio().channels());
            verifyAudio(console);
        }
    }

    @Test
    void gbcProducesFourChannels() throws IOException {
        Path cartridge = Files.write(temporary.resolve("audio.gbc"), AudioTestCartridges.gbc());
        try (Console console = new GbcConsole(RomLoader.load(cartridge), temporary.resolve("missing-gbc.bin"))) {
            assertEquals(4, console.audio().tracks().size());
            assertEquals(2, console.audio().channels());
            verifyAudio(console);
        }
    }

    @Test
    void nesRuns6502AndProducesAllFiveApuChannels() throws IOException {
        Path cartridge = Files.write(temporary.resolve("audio.nes"), AudioTestCartridges.nes());
        try (Console console = new NesConsole(RomLoader.load(cartridge))) {
            assertTrue(console.frameRate() > 59 && console.frameRate() < 61);
            assertEquals(5, console.audio().tracks().size());
            assertEquals(1, console.audio().channels());
            verifyAudio(console);
            int[] pixels = new int[256 * 240];
            console.video().copyArgbTo(pixels);
            assertTrue(pixels[0] != 0xFF000000);
        }
    }

    @Test
    void nesReportsUnsupportedMapperAsLoadError() throws IOException {
        byte[] rom = AudioTestCartridges.nes();
        rom[6] = (byte) 0xF0;
        rom[7] = (byte) 0xF0;
        Path cartridge = Files.write(temporary.resolve("mapper-255.nes"), rom);
        assertThrows(IOException.class, () -> new NesConsole(RomLoader.load(cartridge)));
    }

    private static void verifyAudio(Console console) {
        Audio audio = console.audio();
        short[] pcm = new short[4097];
        assertEquals(Audio.DEFAULT_SAMPLE_RATE, audio.sampleRate());
        readFrames(console, pcm, 25);

        audio.tracks().forEach(track -> audio.setTrackEnabled(track, false));
        readFrames(console, pcm, 18);
        assertEquals(0, readFrames(console, pcm, 2).peak(), "Todos os canais desligados");

        for (Audio.Track track : audio.tracks()) {
            audio.setTrackEnabled(track, true);
            assertTrue(readFrames(console, pcm, 8).peak() > 16, "Canal isolado: " + track);
            audio.setTrackEnabled(track, false);
            readFrames(console, pcm, 18);
            assertEquals(0, readFrames(console, pcm, 2).peak(), "Canal desligado: " + track);
        }

        audio.setTrackEnabled(Audio.Track.PULSE_1, true);
        for (int rate : Audio.SAMPLE_RATES) {
            audio.setSampleRate(rate);
            assertEquals(rate, audio.sampleRate());
            Measurement measured = readFrames(console, pcm, 90);
            int expected = (int) Math.round(rate * 90 / console.frameRate());
            assertEquals(expected, measured.frames(), 130, "Amostras por taxa para " + console.type());
            assertTrue(measured.peak() > 16);
        }

        byte[] sounding = console.captureState();
        audio.setTrackEnabled(Audio.Track.PULSE_1, false);
        console.restoreState(sounding);
        readFrames(console, pcm, 18);
        assertEquals(0, readFrames(console, pcm, 2).peak(), "A rebobinagem preserva a seleção atual do canal");
        audio.setTrackEnabled(Audio.Track.PULSE_1, true);
        console.reset();
        assertEquals(0, audio.drainSamples(pcm));
        assertTrue(readFrames(console, pcm, 25).peak() > 16);
    }

    private static Measurement readFrames(Console console, short[] pcm, int frames) {
        Audio audio = console.audio();
        int samples = 0;
        int peak = 0;
        for (int frame = 0; frame < frames; frame++) {
            console.runFrame();
            int count;
            while ((count = audio.drainSamples(pcm)) > 0) {
                assertEquals(0, count % audio.channels());
                samples += count;
                for (int sample = 0; sample < count; sample++) {
                    peak = Math.max(peak, Math.abs((int) pcm[sample]));
                }
            }
        }
        return new Measurement(samples / audio.channels(), peak);
    }

    private record Measurement(int frames, int peak) { }
}
