// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.AudioResampler;
import org.emu.core.DynamicRateControl;
import org.emu.gamecube.GameCubeAudio;
import org.emu.gamecube.GameCubeDsp;
import org.emu.gamecube.GameCubeDvd;
import org.emu.gamecube.GameCubeMemory;
import org.emu.gamecube.GameCubeMemoryCard;
import org.emu.n3ds.N3dsDspAudio;
import org.emu.n3ds.N3dsMemory;
import org.emu.ui.gl.GlContext;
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

        // Configure Voice 0 in DSP Shared Memory Region 1 using authentic 3dbrew DSP_Memory_Region layout
        int region1 = N3dsDspAudio.DSP_SHARED_REGION1;
        int cfg0 = region1 + (N3dsDspAudio.WORD_OFF_SOURCE_CONFIGS << 1);
        mem.write32(cfg0 + 0x04, Float.floatToRawIntBits(0.9f));          // gain L
        mem.write32(cfg0 + 0x08, Float.floatToRawIntBits(0.9f));          // gain R
        mem.write32(cfg0 + 0x34, Float.floatToRawIntBits(1.0f));          // rate multiplier
        mem.write16(cfg0 + 0xA0, 1);                                      // enable = 1
        mem.write16(cfg0 + 0xA2, 3);                                      // sync_count = 3
        N3dsDspAudio.writeDspU32(mem, cfg0 + 0xAC, 0x2000_1000);          // physical address (u32_dsp)
        N3dsDspAudio.writeDspU32(mem, cfg0 + 0xB0, 256);                  // sample length (u32_dsp)
        mem.write16(cfg0 + 0xB4, (N3dsDspAudio.FORMAT_PCM16 << 2) | 1);   // mono PCM16
        mem.write16(cfg0 + 0xBC, 2);                                      // flags: bit1 = is_looping
        mem.write16(cfg0 + 0xBE, 7);                                      // buffer_id = 7
        mem.write32(cfg0 + 0x00, 0x7E67_0014);                            // dirty_raw

        dsp.tickFrame();
        assertTrue(dsp.isVoiceActive(0), "Shared-memory SourceConfiguration must activate Voice 0");

        short[] out = new short[4096];
        int n = dsp.drainSamples(out);
        assertEquals(1600, n, "Exact 48000 / 60 * 2 = 1600 samples per frame");
        int peak = 0;
        for (int i = 0; i < n; i++) peak = Math.max(peak, Math.abs(out[i]));
        assertTrue(peak > 5000, "3DS shared-memory voice must produce audible cubic-resampled audio");

        // Second tick publishes updated 12-byte 3dbrew SourceStatus back to Region 0/1
        dsp.tickFrame();
        int stat0 = N3dsDspAudio.DSP_SHARED_REGION0 + (N3dsDspAudio.WORD_OFF_SOURCE_STATUSES << 1);
        assertEquals(1, mem.read8(stat0), "SourceStatus.is_enabled must be 1");
        assertEquals(3, mem.read16(stat0 + 2), "SourceStatus.sync_count must echo 3");
        assertTrue(N3dsDspAudio.readDspU32(mem, stat0 + 4) > 0, "SourceStatus sample_position (u32_dsp) must advance");
        assertEquals(7, mem.read16(stat0 + 8), "SourceStatus.current_buffer_id must report 7");

        // Verify even/odd frame counters on Region 0 (0x1FF40000) and Region 1 (0x1FF60000)
        int fc0 = mem.read16(N3dsDspAudio.DSP_SHARED_REGION0 + (N3dsDspAudio.WORD_OFF_FRAME_COUNTER << 1));
        int fc1 = mem.read16(N3dsDspAudio.DSP_SHARED_REGION1 + (N3dsDspAudio.WORD_OFF_FRAME_COUNTER << 1));
        assertEquals(0, fc0 & 1, "Region 0 frame_counter must always be even");
        assertEquals(1, fc1 & 1, "Region 1 frame_counter must always be odd");
        assertEquals(1, Math.abs(fc0 - fc1), "Double-buffered DSP frame counters must differ by 1");
    }

    @Test
    void n3dsDspAudioStreamingQueueAndMutedProgressAndReadPipe16BitSizeMask() {
        N3dsMemory mem = new N3dsMemory();
        N3dsDspAudio dsp = new N3dsDspAudio(mem);
        dsp.resetAudio();
        dsp.setComponentLoaded(true);

        // Two short 160-sample PCM16 buffers in linear RAM
        int buf1Phys = 0x2000_2000;
        int buf2Phys = 0x2000_3000;
        mem.mapRange(N3dsMemory.LINEAR_BASE + 0x2000, 0x2000);

        // Enqueue buffer 10 (embedded, non-looping) + buffer 11 (BufferQueue slot 0) on Voice 2
        int cfg2 = N3dsDspAudio.DSP_SHARED_REGION0 + (N3dsDspAudio.WORD_OFF_SOURCE_CONFIGS << 1) + 2 * 0xC0;
        mem.write32(cfg2 + 0x04, Float.floatToRawIntBits(1.0f));
        mem.write32(cfg2 + 0x08, Float.floatToRawIntBits(1.0f));
        mem.write32(cfg2 + 0x34, Float.floatToRawIntBits(1.0f));
        mem.write16(cfg2 + 0xA0, 1);
        mem.write16(cfg2 + 0xA2, 5);
        N3dsDspAudio.writeDspU32(mem, cfg2 + 0xAC, buf1Phys);
        N3dsDspAudio.writeDspU32(mem, cfg2 + 0xB0, 160);
        mem.write16(cfg2 + 0xB4, (N3dsDspAudio.FORMAT_PCM16 << 2) | 1);
        mem.write16(cfg2 + 0xBC, 0);  // non-looping
        mem.write16(cfg2 + 0xBE, 10); // buffer_id = 10
        // Queue slot 0 at +0x4C (20 bytes) with dirty bit 0 at +0x4A
        int q0 = cfg2 + 0x4C;
        N3dsDspAudio.writeDspU32(mem, q0, buf2Phys);
        N3dsDspAudio.writeDspU32(mem, q0 + 4, 8000);
        mem.write16(q0 + 16, 11);     // buffer_id = 11
        mem.write16(cfg2 + 0x4A, 1);  // buffers_dirty = bit 0
        mem.write32(cfg2 + 0x00, 0x7E67_0014);

        // Mute host audio: voice playback and queue handoff must STILL advance at 32,728 Hz
        dsp.setTrackEnabled(org.emu.core.Audio.Track.N3DS_DSP, false);
        dsp.tickFrame(); // advances ~545 samples -> finishes buf 10 (160) and transitions into buf 11 (8000)

        int stat2 = N3dsDspAudio.DSP_SHARED_REGION1 + (N3dsDspAudio.WORD_OFF_SOURCE_STATUSES << 1) + 2 * 12;
        assertTrue(dsp.isVoiceActive(2), "Voice 2 must remain active in queued buffer 11 even while muted");
        assertEquals(11, mem.read16(stat2 + 8), "Streaming BufferQueue must hand off from buffer_id 10 to 11");
        assertTrue(N3dsDspAudio.readDspU32(mem, stat2 + 4) > 200,
                "Voice sample_position must advance while host audio is muted");

        // Verify dsp::DSP ReadPipeIfPossible (0x0010) masks u16 size with & 0xFFFF (ignoring stack garbage in upper 16 bits)
        org.emu.n3ds.N3dsKernelHle kernel = new org.emu.n3ds.N3dsKernelHle(mem, null);
        kernel.attachDspAudio(dsp);
        org.emu.n3ds.Arm11Cpu cpu = new org.emu.n3ds.Arm11Cpu(0, mem, kernel);
        int tls = N3dsMemory.TLS_BASE;
        mem.mapRange(tls, N3dsMemory.PAGE_SIZE);
        cpu.reset(N3dsMemory.CODE_BASE, N3dsMemory.STACK_TOP, tls, false);
        int portStr = N3dsMemory.LINEAR_BASE + 0x3800;
        mem.mapRange(portStr, N3dsMemory.PAGE_SIZE);
        byte[] srvPort = "srv:\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        mem.writeBytes(portStr, srvPort, 0, srvPort.length);
        cpu.setReg(1, portStr);
        kernel.handleSvc(cpu, 0x2D); // ConnectToPort("srv:")
        int srvHandle = cpu.reg(1);
        assertTrue(srvHandle > 0);
        int cmd = tls + 0x80;
        // Open dsp::DSP session via srv: GetServiceHandle (0x0005)
        mem.write32(cmd, 0x0005_0100);
        byte[] name = "dsp::DSP".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        mem.writeBytes(cmd + 4, name, 0, name.length);
        mem.write32(cmd + 12, name.length);
        mem.write32(cmd + 16, 0);
        cpu.setReg(0, srvHandle);
        kernel.handleSvc(cpu, 0x32);
        int dspHandle = mem.read32(cmd + 12);
        assertTrue(dspHandle > 0);

        // Call ReadPipeIfPossible(channel=2, peer=0, size=0xFFFF0002 -> must read ONLY 2 bytes: 0x000F!)
        int recvBuf = N3dsMemory.LINEAR_BASE + 0x4000;
        mem.mapRange(recvBuf, N3dsMemory.PAGE_SIZE);
        mem.write32(tls + 0x180, (2 << 14) | 2);
        mem.write32(tls + 0x184, recvBuf);
        mem.write32(cmd, 0x0010_00C0);
        mem.write32(cmd + 4, 2);
        mem.write32(cmd + 8, 0);
        mem.write32(cmd + 12, 0xFFFF_0002); // upper 16 bits garbage
        cpu.setReg(0, dspHandle);
        kernel.handleSvc(cpu, 0x32);
        assertEquals(2, mem.read32(cmd + 8), "ReadPipeIfPossible must mask u16 size to 2 bytes");
        assertEquals(15, mem.read16(recvBuf), "First 2 bytes of Pipe 2 init response must be struct count 15");

        // Second ReadPipeIfPossible(size=0x1234001E -> 30 bytes: all 15 struct word offsets in exact order)
        mem.write32(tls + 0x180, (30 << 14) | 2);
        mem.write32(tls + 0x184, recvBuf + 0x20);
        mem.write32(cmd, 0x0010_00C0);
        mem.write32(cmd + 4, 2);
        mem.write32(cmd + 8, 0);
        mem.write32(cmd + 12, 0x1234_001E); // upper 16 bits garbage, low 16 = 30
        cpu.setReg(0, dspHandle);
        kernel.handleSvc(cpu, 0x32);
        assertEquals(30, mem.read32(cmd + 8), "Second ReadPipeIfPossible must read all 30 bytes (15 offsets)");
        assertEquals(N3dsDspAudio.WORD_OFF_FRAME_COUNTER, mem.read16(recvBuf + 0x20));
        assertEquals(N3dsDspAudio.WORD_OFF_SOURCE_CONFIGS, mem.read16(recvBuf + 0x22));
        assertEquals(N3dsDspAudio.WORD_OFF_SOURCE_STATUSES, mem.read16(recvBuf + 0x24));
        assertEquals(N3dsDspAudio.WORD_OFF_ADPCM_COEFS, mem.read16(recvBuf + 0x26));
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
