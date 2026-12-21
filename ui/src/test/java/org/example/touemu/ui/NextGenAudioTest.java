package org.example.touemu.ui;

import org.example.touemu.core.Audio;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.core.Video;
import org.example.touemu.gamecube.GameCubeConsole;
import org.example.touemu.gamecube.GameCubeMemory;
import org.example.touemu.n3ds.N3dsConsole;
import org.example.touemu.n3ds.N3dsDspAudio;
import org.example.touemu.n3ds.N3dsMemory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.SwingUtilities;
import java.awt.Point;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class NextGenAudioTest {
    @TempDir Path temp;

    @Test
    void n3dsDspAudioMixesPcm16AndAdpcmVoicesAndHandlesPipe2() throws Exception {
        byte[] dsx = buildMinimal3dsx(new int[]{0xEF00_0003});
        RomImage rom = RomLoader.load(Files.write(temp.resolve("audio_test.3dsx"), dsx));

        try (var console = new N3dsConsole(rom, temp.resolve("no-bios"))) {
            N3dsMemory mem = console.memory();
            N3dsDspAudio dsp = console.dspAudio();
            assertEquals(java.util.List.of(Audio.Track.N3DS_DSP), dsp.tracks());

            // 1) Verify Pipe 2 init handshake returns the 15-entry shared-memory table (32 bytes)
            assertEquals(32, dsp.readablePipeSize(2));
            byte[] pipeData = new byte[32];
            assertEquals(32, dsp.readPipe(2, pipeData, 32));
            assertEquals(15, (pipeData[0] & 0xFF) | ((pipeData[1] & 0xFF) << 8));

            // 2) Voice 0: stereo PCM16 (L=+12000, R=-6000) looping in linear RAM
            int pcmAddr = 0x1400_0000;
            for (int i = 0; i < 256; i++) {
                mem.write16(pcmAddr + i * 4, 12000);
                mem.write16(pcmAddr + i * 4 + 2, -6000);
            }
            dsp.configureVoice(0, pcmAddr, 256, N3dsDspAudio.FORMAT_PCM16, true, true, 1.0, 1.0f, 1.0f, null);

            // 3) Voice 1: 4-bit DSP-ADPCM block (scale=2^8=256, coef=0, nibbles=+4 -> +1024)
            int adpcmAddr = 0x1401_0000;
            mem.write8(adpcmAddr, 0x08); // coef 0, scale shift 8 (256)
            for (int b = 1; b < 8; b++) mem.write8(adpcmAddr + b, 0x44); // +4, +4
            dsp.configureVoice(1, adpcmAddr, 14, N3dsDspAudio.FORMAT_ADPCM, false, true, 1.0, 1.0f, 1.0f, new short[16]);

            console.runFrame();
            short[] pcm = new short[4096];
            int count = console.audio().drainSamples(pcm);
            assertTrue(count >= 1600, "Expected ~800 stereo frames (1600 samples), got " + count);
            // Left = 12000 + 1024 = 13024, Right = -6000 + 1024 = -4976
            assertEquals(13024, pcm[0], "Left channel mixed PCM16 + ADPCM");
            assertEquals(-4976, pcm[1], "Right channel mixed PCM16 + ADPCM");

            // Muting N3DS_DSP track produces silence
            console.audio().setTrackEnabled(Audio.Track.N3DS_DSP, false);
            console.runFrame();
            int mutedCount = console.audio().drainSamples(pcm);
            assertTrue(mutedCount > 0);
            assertEquals(0, pcm[0]);
            assertEquals(0, pcm[1]);
        }
    }

    @Test
    void gameCubeAudioStreamsAiDmaFromMem1WithVolumeAndRaisesAidInt() throws Exception {
        byte[] dol = buildDol(0x8000_3100, new int[]{0x4800_0000});
        RomImage rom = RomLoader.load(Files.write(temp.resolve("gc_audio.dol"), dol));

        try (var console = new GameCubeConsole(rom, temp.resolve("no-bios"))) {
            GameCubeMemory mem = console.memory();
            assertEquals(java.util.List.of(Audio.Track.GC_DSP_AI), console.audio().tracks());

            // Write 64 stereo frames (256 bytes = 8 DMA blocks of 32 bytes) into MEM1 0x80200000
            int bufPhys = 0x0020_0000;
            for (int i = 0; i < 64; i++) {
                mem.write16(0x8000_0000 | (bufPhys + i * 4), 16000);
                mem.write16(0x8000_0000 | (bufPhys + i * 4 + 2), -8000);
            }
            // Set AI volume: Left=255 (100%), Right=128 (~50%)
            mem.write32(0xCC00_6C04, (128 << 8) | 255);
            // Enable AIDINTMSK (bit 4) in DSP_CSR and start DSP AI DMA: 0xCC005030 = addr, 0xCC005036 = 0x8000 | 8 blocks
            mem.write16(0xCC00_500A, 0x0010);
            mem.write32(0xCC00_5030, bufPhys);
            mem.write16(0xCC00_5036, 0x8000 | 8);

            console.runFrame();
            short[] pcm = new short[4096];
            int count = console.audio().drainSamples(pcm);
            assertTrue(count >= 1500, "Expected ~800 stereo frames at 48 kHz / 59.94 Hz");
            assertEquals(16000, pcm[0], "Left channel at full AI volume");
            assertTrue(Math.abs(pcm[1] - (-4015)) <= 20, "Right channel scaled by 128/255, got " + pcm[1]);
            assertTrue(console.gcAudio().dmaCompletedTransfers() >= 1, "Continuous AI DMA should complete at least 1 transfer");
            assertTrue((mem.read16(0xCC00_500A) & 0x0008) != 0, "DSP_CSR AIDINT flag should be raised");
            assertTrue((mem.piIntsr() & GameCubeMemory.PI_IRQ_DSP) != 0, "PI_IRQ_DSP should be raised");
            assertTrue(mem.read32(0xCC00_6C08) >= 64, "AI sample counter should advance by at least 64 stereo frames");

            // Stop continuous AI DMA and verify standalone ARAM 4-bit ADPCM voice playback
            mem.write16(0xCC00_5036, 0);
            mem.write8(0x8021_0000, 0x07); // scale = 128
            for (int b = 1; b < 8; b++) mem.write8(0x8021_0000 + b, 0x22); // +2 -> +256
            // DMA MEM1 0x00210000 -> ARAM 0x00000000 (32 bytes)
            mem.write32(0xCC00_5020, 0x0021_0000);
            mem.write32(0xCC00_5024, 0x0000_0000);
            mem.write32(0xCC00_5028, 32);
            console.gcAudio().playAramAdpcmVoice(0, 14, new short[16]);
            console.runFrame();
            console.audio().drainSamples(pcm);
            assertEquals(256, pcm[0], "ARAM ADPCM decoded sample");
        }
    }

    @Test
    void dsDisplayPanelFillsAvailableWindowWithoutCollapsingToOneX() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            var panel = new DisplayPanel(() -> {});
            panel.setIntegerScale(true); // default setting
            panel.setScale(2);
            panel.showVideo(ConsoleType.NDS, new Video() {
                @Override public int width() { return 256; }
                @Override public int height() { return 384; }
                @Override public void copyArgbTo(int[] dst) { }
            });
            // Window height 760 is slightly less than 2x DS (837); previously floored to 1x (453 px tall)!
            panel.setSize(900, 760);
            Point topHit = panel.videoPoint(new Point(450, 20));
            Point botHit = panel.videoPoint(new Point(450, 725));
            assertNotNull(topHit, "Top of DS screen should fill near top of 760px window");
            assertNotNull(botHit, "Bottom of DS screen should fill near bottom of 760px window");
            assertTrue(botHit.y > 370, "Bottom hit should reach near row 383, got y=" + botHit.y);

            // Also grows smoothly to fill a tall/maximized window (1600x980)
            panel.setSize(1600, 980);
            Point tallBot = panel.videoPoint(new Point(800, 945));
            assertNotNull(tallBot, "DS should grow to cover vertical vacant space in maximized window");
            assertTrue(tallBot.y > 370);
        });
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
