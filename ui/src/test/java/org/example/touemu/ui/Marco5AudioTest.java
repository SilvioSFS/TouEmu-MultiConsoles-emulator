package org.example.touemu.ui;

import org.example.touemu.core.AudioResampler;
import org.example.touemu.core.DynamicRateControl;
import org.example.touemu.gamecube.GameCubeAudio;
import org.example.touemu.gamecube.GameCubeDsp;
import org.example.touemu.gamecube.GameCubeDvd;
import org.example.touemu.gamecube.GameCubeMemory;
import org.example.touemu.gamecube.GameCubeMemoryCard;
import org.example.touemu.n3ds.N3dsDspAudio;
import org.example.touemu.n3ds.N3dsMemory;
import org.example.touemu.ui.gl.GlContext;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Marco 5 audio DSP HLE, Cubic Hermite resampling, Dynamic Rate Control (0 underruns),
 * GameCube fractional frame cadence + AX HLE voices, 3DS shared-memory DSP HLE, and the Linux
 * non-blocking OpenGL EGL creation fix from background SwingWorker threads.
 */
final class Marco5AudioTest {

    @Test
    void cubicHermiteResamplerUpsamplesSmoothlyWithoutBoundaryClicks() {
        AudioResampler resampler = new AudioResampler();
        resampler.setDcFilterEnabled(false);

        // 440 Hz sine wave at 32 kHz -> 48 kHz (stepRatio = 32000 / 48000 = 2/3)
        int inFrames = 640;
        short[] in = new short[inFrames * 2];
        for (int i = 0; i < inFrames; i++) {
            short v = (short) Math.round(16000.0 * Math.sin(2.0 * Math.PI * 440.0 * i / 32000.0));
            in[i * 2] = v;
            in[i * 2 + 1] = (short) -v;
        }

        // Resample in two separate blocks to verify continuous 4-frame history across boundaries
        short[] out1 = new short[480 * 2];
        short[] out2 = new short[480 * 2];
        double step = 32000.0 / 48000.0;
        int n1 = resampler.resample(in, 0, 320, 2, step, out1, 0, 480);
        int c1 = resampler.lastInputConsumed();
        int n2 = resampler.resample(in, c1, inFrames - c1, 2, step, out2, 0, 480);

        assertTrue(n1 > 400 && n2 > 400, "Both resampled blocks must produce audio");
        // Verify smooth transition across the block boundary (max adjacent sample delta for 440 Hz @ 48 kHz is ~925)
        int boundaryJump = Math.abs(out2[0] - out1[(n1 - 1) * 2]);
        assertTrue(boundaryJump < 1600, "Boundary jump too large (click): " + boundaryJump);
        // Verify stereo inversion preserved
        assertTrue(Math.abs(out1[100 * 2] + out1[100 * 2 + 1]) <= 2);
    }

    @Test
    void dynamicRateControlMaintainsZeroUnderrunsAcrossClockSkewAndJitter() {
        // Simulate 10 seconds (600 frames) of DS 59.83 Hz into a 60.00 Hz / 48 kHz host with jitter
        int rate = 48_000;
        int targetFrames = rate / 30; // ~33 ms cushion
        int capFrames = rate / 6;
        DynamicRateControl drc = new DynamicRateControl(capFrames, targetFrames);

        double bufferFrames = targetFrames;
        double producedPerFrame = rate / 59.8261; // ~802.33 frames per DS frame
        double hostConsumedPerFrame = rate / 60.0; // 800.00 frames per 60 Hz host frame

        for (int f = 0; f < 600; f++) {
            // Simulate realistic zero-mean jitter (+14 ms spike followed by immediate catch-up frame)
            // on top of the permanent 59.8261 Hz -> 60.00 Hz clock skew (-0.29%)
            double jitterFactor = (f % 40 == 0) ? 1.85 : (f % 40 == 1 ? 0.15 : 1.0);
            double ratio = drc.update((int) Math.round(bufferFrames));
            assertTrue(ratio >= 0.995 - 1e-6 && ratio <= 1.005 + 1e-6, "Ratio out of +/-0.5% bounds: " + ratio);
            bufferFrames = Math.min(capFrames, bufferFrames + producedPerFrame)
                    - hostConsumedPerFrame * jitterFactor * ratio;
            if (bufferFrames < 0.0) {
                drc.recordUnderrun();
                bufferFrames = 0.0;
            }
        }
        assertEquals(0, drc.underrunCount(), "DRC must prevent underruns in normal playback");
        assertTrue(bufferFrames > targetFrames * 0.4 && bufferFrames < capFrames * 0.95);
    }

    @Test
    void gameCubeAudioExactFractionalCadenceAndMultiVoiceAxHle() {
        GameCubeDsp dsp = new GameCubeDsp();
        GameCubeMemory mem = new GameCubeMemory(dsp, new GameCubeDvd(null, null), new GameCubeMemoryCard());
        GameCubeAudio audio = new GameCubeAudio(mem, dsp);
        dsp.attachAudio(audio);
        mem.attachAudio(audio);
        audio.resetAudio();

        // 1) Verify exact fractional sample cadence across 300 NTSC frames × 15 slices
        // Previously 15 * 53 = 795 frames = 1590 samples/frame (losing 11.6 samples/frame -> 175 underruns!).
        short[] drain = new short[4096];
        long totalSamples = 0;
        double ntscRate = 60_000.0 / 1001.0;
        for (int f = 0; f < 300; f++) {
            for (int s = 0; s < 15; s++) {
                audio.tickSlice(ntscRate, 15);
            }
            int n;
            while ((n = audio.drainSamples(drain)) > 0) totalSamples += n;
        }
        double expected = (48_000.0 * 2.0 / ntscRate) * 300.0;
        assertEquals(expected, totalSamples, 4.0, "GameCube slice cadence must match exact 48 kHz / 59.94 Hz");

        // 2) Verify AX DSP HLE multi-voice command list (0xBABE_0000 -> MEM1 list -> PB_LIST -> PCM16 voice in ARAM)
        // Put a loud PCM16 tone in ARAM at 0x1000
        for (int i = 0; i < 128; i++) {
            short v = (short) ((i & 4) == 0 ? 12000 : -12000);
            dsp.writeAramByte(0x1000 + i * 2, (byte) (v >>> 8));
            dsp.writeAramByte(0x1000 + i * 2 + 1, (byte) v);
        }
        // Build AXPB at physical MEM1 0x0002_0000
        int pb = 0x8002_0000;
        mem.write16(pb + 0, 0); mem.write16(pb + 2, 0);   // next = 0
        mem.write16(pb + 12, 1);                          // running = 1
        mem.write16(pb + 24, 0x8000); mem.write16(pb + 28, 0x8000); // vol L/R = 1.0
        mem.write16(pb + 64, 0x000A);                     // PCM16
        mem.write16(pb + 66, 1);                          // loop = true
        mem.write16(pb + 70, 0); mem.write16(pb + 72, 0x1000); // loopAddr
        mem.write16(pb + 74, 0); mem.write16(pb + 76, 0x1080); // endAddr (128 samples)
        mem.write16(pb + 78, 0); mem.write16(pb + 80, 0x1000); // curAddr
        mem.write16(pb + 126, 0x8000);                    // pitch 0.5x

        // Build AX command list at physical MEM1 0x0001_0000: PB_LIST (0x0002) + 0x00020000 + END (0x000F)
        int cl = 0x8001_0000;
        mem.write16(cl, 0x0002);
        mem.write16(cl + 2, 0x0002);
        mem.write16(cl + 4, 0x0000);
        mem.write16(cl + 6, 0x000F);

        // Send AX mailbox header + list address
        dsp.write16(0x00, 0xBABE, mem);
        dsp.write16(0x02, 0x0001, mem);
        dsp.write16(0x00, 0x0001, mem);
        dsp.write16(0x02, 0x0000, mem);

        assertEquals(1, audio.axListsProcessed());
        assertEquals(1, audio.activeDspVoiceCount());

        audio.tickFrame(ntscRate);
        int got = audio.drainSamples(drain);
        assertTrue(got > 100);
        int peak = 0;
        for (int i = 0; i < got; i++) peak = Math.max(peak, Math.abs(drain[i]));
        assertTrue(peak > 3000, "AX HLE voice must produce audible PCM output (peak=" + peak + ")");
    }

    @Test
    void n3dsDspAudioParsesSharedMemoryRegionAndWritesSourceStatus() {
        N3dsMemory mem = new N3dsMemory();
        N3dsDspAudio dsp = new N3dsDspAudio(mem);
        dsp.resetAudio();
        dsp.setComponentLoaded(true);

        // Write a 256-sample PCM16 sine wave into 3DS linear RAM (physical 0x20001000 -> virtual 0x14001000)
        int pcmVirt = N3dsMemory.LINEAR_BASE + 0x1000;
        for (int i = 0; i < 256; i++) {
            short v = (short) Math.round(18000.0 * Math.sin(2.0 * Math.PI * i / 32.0));
            mem.write16(pcmVirt + i * 2, v & 0xFFFF);
        }

        // Configure Voice 0 in DSP Shared Memory Region 1 (first tickFrame increments counter 0 -> 1 -> Region 1)
        int region1 = N3dsDspAudio.DSP_SHARED_REGION1;
        int cfg0 = region1 + (0x0002 << 1);
        mem.write32(cfg0 + 0x08, 0x2000_1000);                          // physical address
        mem.write32(cfg0 + 0x0C, 256);                                  // sample length
        mem.write16(cfg0 + 0x14, 7);                                    // buffer id = 7
        mem.write32(cfg0 + 0x60, Float.floatToRawIntBits(0.9f));        // gain L
        mem.write32(cfg0 + 0x64, Float.floatToRawIntBits(0.9f));        // gain R
        mem.write32(cfg0 + 0xA8, Float.floatToRawIntBits(1.0f));        // rate multiplier
        mem.write8(cfg0 + 0xB4, 1);                                     // enable = 1
        mem.write16(cfg0 + 0xB6, (N3dsDspAudio.FORMAT_PCM16 << 2) | 0x10 | 1); // mono PCM16 + loop
        mem.write32(cfg0 + 0xB8, 0x0152);                               // dirty bits (enable + buffer + rate + gain)

        dsp.tickFrame();
        assertTrue(dsp.isVoiceActive(0), "Shared-memory SourceConfiguration must activate Voice 0");

        short[] out = new short[4096];
        int n = dsp.drainSamples(out);
        assertEquals(1600, n, "Exact 48000 / 60 * 2 = 1600 samples per frame");
        int peak = 0;
        for (int i = 0; i < n; i++) peak = Math.max(peak, Math.abs(out[i]));
        assertTrue(peak > 5000, "3DS shared-memory voice must produce audible cubic-resampled audio");

        // Second tick writes updated SourceStatus back to Region 0/1
        dsp.tickFrame();
        int stat0 = N3dsDspAudio.DSP_SHARED_REGION0 + (0x03C2 << 1);
        assertEquals(1, mem.read8(stat0));
        assertEquals(7, mem.read16(stat0 + 2));
        assertTrue(mem.read32(stat0 + 4) > 0, "SourceStatus sample_position must advance");
    }

    @Test
    void glContextTryCreateNeverDeadlocksFromBackgroundThread() throws Exception {
        // Simulates EmulatorWindow SwingWorker calling GlContext.tryCreate() off the main thread
        CompletableFuture<String> fut = CompletableFuture.supplyAsync(() -> {
            try (GlContext ctx = GlContext.tryCreate()) {
                return ctx == null ? "SOFTWARE" : ctx.renderer();
            }
        });
        String result = fut.get(5, TimeUnit.SECONDS);
        assertNotNull(result);
    }
}
