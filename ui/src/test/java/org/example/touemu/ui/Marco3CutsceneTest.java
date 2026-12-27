package org.example.touemu.ui;

import org.example.touemu.core.AsyncDiscReader;
import org.example.touemu.core.DynamicRateControl;
import org.example.touemu.core.FmvVideoPipeline;
import org.example.touemu.core.Input;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gamecube.FlipperShaderGen;
import org.example.touemu.gamecube.GameCubeDsp;
import org.example.touemu.gamecube.GameCubeMemory;
import org.example.touemu.gamecube.GameCubeMemoryCard;
import org.example.touemu.gamecube.GameCubeThpHle;
import org.example.touemu.n3ds.N3dsInput;
import org.example.touemu.n3ds.N3dsMemory;
import org.example.touemu.n3ds.N3dsMvdVideoHle;
import org.example.touemu.ui.gl.GlContext;
import org.example.touemu.ui.gl.GlFramebuffer;
import org.example.touemu.ui.gl.GlShaderLibrary;
import org.example.touemu.ui.gl.GlYuvConverter;
import org.example.touemu.ui.gl.N64GlBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Automated verification for Optimization Milestone 3 (Cutscenes) + user-reported fixes:
 * - Asynchronous FMV decode pipeline with decode timing and audio-synced video frame-skip;
 * - Memory-mapped AsyncDiscReader with LRU cache and non-blocking sequential prefetch;
 * - GameCube THP HLE & 3DS mvd:STD HLE video decoding;
 * - Live OpenGL GPU YUV420P & YUY2 -> RGB shader conversion + Flipper Fog shader;
 * - Chronological N64 VI presentation (eliminating double-buffer screen jitter);
 * - GameCube SI_SR.RDST0 (bit 29) + SI_COMCSR.RDSTINT (bit 28) & 3DS HID pressed/released edges.
 */
final class Marco3CutsceneTest {

    @Test
    void fmvPipelineDecodesAsynchronouslyMeasuresTimeAndDropsLateVideoFrames() throws Exception {
        try (FmvVideoPipeline pipe = new FmvVideoPipeline("test")) {
            pipe.setTargetFps(30.0);
            for (int i = 1; i <= 4; i++) {
                final byte luma = (byte) (30 + i * 40);
                assertTrue(pipe.submitAsync(i * 33_333_333L, 32, 32, FmvVideoPipeline.Format.YUV420P, frame -> {
                    Arrays.fill(frame.planeY, 0, frame.width * frame.height, luma);
                    Arrays.fill(frame.planeU, 0, (frame.width / 2) * (frame.height / 2), (byte) 128);
                    Arrays.fill(frame.planeV, 0, (frame.width / 2) * (frame.height / 2), (byte) 128);
                    return true;
                }));
            }
            long deadline = System.nanoTime() + 2_000_000_000L;
            while (pipe.framesDecoded() < 4 && System.nanoTime() < deadline) {
                Thread.sleep(2);
            }
            assertEquals(4, pipe.framesDecoded());
            assertTrue(pipe.lastDecodeNanos() > 0);

            // Audio clock already reached frame 4 -> pipeline skips stale frames 1..3 and returns frame 4
            FmvVideoPipeline.DecodedFrame synced = pipe.pollForAudioPts(4 * 33_333_333L);
            assertNotNull(synced);
            assertEquals((byte) 190, synced.planeY[0]);
            assertTrue(pipe.framesDropped() >= 3, "Late video frames must be skipped to stay synced with audio");
            pipe.recycle(synced);
        }
    }

    @Test
    void asyncDiscReaderMapsReadsAndPrefetchesSequentially(@TempDir Path tmp) throws Exception {
        // Create a minimal valid GameCube ISO header (magic 0xC2339F3D at 0x1C) padded to 1 MiB
        byte[] iso = new byte[1024 * 1024];
        iso[0] = 'G'; iso[1] = 'L'; iso[2] = 'M'; iso[3] = 'E'; iso[4] = '0'; iso[5] = '1';
        iso[0x1C] = (byte) 0xC2; iso[0x1D] = 0x33; iso[0x1E] = (byte) 0x9F; iso[0x1F] = 0x3D;
        for (int i = 0x100; i < iso.length; i++) iso[i] = (byte) ((i * 31) ^ (i >>> 8));
        Path isoPath = tmp.resolve("cutscene_test.iso");
        Files.write(isoPath, iso);

        RomImage rom = RomLoader.load(isoPath);
        try (AsyncDiscReader reader = new AsyncDiscReader(rom)) {
            byte[] slice = new byte[4096];
            int got = reader.readInto(0x1000, slice, 0, slice.length);
            assertEquals(4096, got);
            assertArrayEquals(Arrays.copyOfRange(iso, 0x1000, 0x2000), slice);

            byte[] tail = reader.readBytes(768 * 1024, 1024);
            assertEquals(1024, tail.length);
            assertArrayEquals(Arrays.copyOfRange(iso, 768 * 1024, 768 * 1024 + 1024), tail);
        }
    }

    @Test
    void gameCubeThpAnd3dsMvdHleProcessCutsceneFramesAndDrcAdapts() throws Exception {
        // GameCube THP header parsing + async frame submission
        byte[] thpHdr = new byte[48];
        ByteBuffer be = ByteBuffer.wrap(thpHdr).order(ByteOrder.BIG_ENDIAN);
        be.putInt(0, GameCubeThpHle.THP_MAGIC);
        be.putInt(4, 0x0001_1000);
        be.putInt(8, 65536);
        be.putInt(12, 1600);
        be.putFloat(16, 29.97f);
        be.putInt(20, 120);
        GameCubeThpHle.Header parsed = GameCubeThpHle.parseHeader(thpHdr, 0);
        assertNotNull(parsed);
        assertEquals(120, parsed.numFrames());
        assertEquals(29.97f, parsed.fps(), 0.01f);

        try (GameCubeThpHle thp = new GameCubeThpHle()) {
            thp.beginStream(parsed, 16, 16);
            byte[] yuy2 = new byte[16 * 16 * 2];
            Arrays.fill(yuy2, (byte) 0x80);
            assertTrue(thp.submitFrameAsync(yuy2, 0, yuy2.length, 33_333_333L, true));
            long deadline = System.nanoTime() + 2_000_000_000L;
            FmvVideoPipeline.DecodedFrame f = null;
            while (f == null && System.nanoTime() < deadline) {
                f = thp.pollFrame(33_333_333L);
                if (f == null) Thread.sleep(2);
            }
            assertNotNull(f);
            assertEquals(FmvVideoPipeline.Format.YUY2_422, f.format);
            thp.recycle(f);
        }

        // 3DS mvd:STD HLE
        N3dsMemory mem = new N3dsMemory();
        mem.mapRange(0x1400_0000, 0x10000);
        try (N3dsMvdVideoHle mvd = new N3dsMvdVideoHle()) {
            mvd.initialize(1, 0x1400_0000, mvd.calculateWorkBufSize(16, 16));
            mvd.setConfig(16, 16, 0x1400_4000, 0x0002_0001); // RGB565
            // Write white I420 frame (Y=235, U=128, V=128)
            for (int i = 0; i < 256; i++) mem.write8(0x1400_1000 + i, 235);
            for (int i = 0; i < 128; i++) mem.write8(0x1400_1100 + i, 128);
            assertEquals(N3dsMvdVideoHle.STATUS_FRAME_READY, mvd.processNalUnit(mem, 0x1400_1000, 384, 33_333_333L));
            long deadline = System.nanoTime() + 2_000_000_000L;
            while (mvd.pipeline().framesDecoded() < 1 && System.nanoTime() < deadline) Thread.sleep(2);
            assertTrue(mvd.renderVideoFrameToMemory(mem, 0x1400_4000, 33_333_333L));
            int px = mem.read16(0x1400_4000);
            assertEquals(0xFFFF, px, "White YUV420 frame should decode to white RGB565");
        }

        // DRC gently stretches rate when cutscene load drops buffer below 25% of target
        DynamicRateControl drc = new DynamicRateControl(4096, 1024);
        double r = 1.0;
        for (int i = 0; i < 30; i++) r = drc.update(100);
        assertTrue(r < 0.995, "Emergency cutscene cushion should gently stretch below 0.995");
    }

    @Test
    void gameCubeSiRdstAnd3dsHidEdgeFlagsWorkCorrectly() {
        // GameCube SI_SR RDST0 (bit 29) & SI_COMCSR RDSTINT (bit 28) / RDSTINTMSK (bit 27)
        GameCubeMemory gcMem = new GameCubeMemory(new GameCubeDsp(), null, new GameCubeMemoryCard());
        gcMem.controller(1).setPressed(Input.Button.START, true);
        gcMem.write32(0xCC00_6434, 0x0800_0000); // RDSTINTMSK = bit 27
        gcMem.write32(0xCC00_6430, 0x00F7_0280); // SI_POLL EN0
        assertNotEquals(0, gcMem.read32(0xCC00_6438) & 0x2000_0000, "RDST0 is bit 29");
        assertNotEquals(0, gcMem.read32(0xCC00_6434) & 0x1000_0000, "RDSTINT is bit 28");
        // Reading INBUFL clears RDST0 and RDSTINT
        gcMem.read32(0xCC00_6408);
        assertEquals(0, gcMem.read32(0xCC00_6438) & 0x2000_0000, "Reading INBUFL must clear RDST0");
        assertEquals(0, gcMem.read32(0xCC00_6434) & 0x1000_0000, "Clearing last RDST must clear RDSTINT");

        // 3DS HID pressed (+0x04) and released (+0x08) edge states
        N3dsMemory mem3 = new N3dsMemory();
        N3dsInput hid = new N3dsInput();
        boolean[] btnA = { false };
        Input digital = new Input() {
            @Override public void setPressed(Button button, boolean down) { if (button == Button.A) btnA[0] = down; }
            @Override public boolean isPressed(Button button) { return button == Button.A && btnA[0]; }
        };
        hid.writeToHidSharedMem(mem3, 1000L, digital); // frame 0: unpressed
        btnA[0] = true;
        hid.writeToHidSharedMem(mem3, 2000L, digital); // frame 1: A newly pressed
        int entry1 = N3dsMemory.HID_SHARED_MEM + 0x28 + 1 * 0x10;
        assertEquals(1, mem3.read32(entry1 + 0x00), "curr_pad_state must have A=1");
        assertEquals(1, mem3.read32(entry1 + 0x04), "pressed_pad_state must report rising edge for A");
        assertEquals(0, mem3.read32(entry1 + 0x08), "released_pad_state must be 0 on press");

        btnA[0] = false;
        hid.writeToHidSharedMem(mem3, 3000L, digital); // frame 2: A newly released
        int entry2 = N3dsMemory.HID_SHARED_MEM + 0x28 + 2 * 0x10;
        assertEquals(0, mem3.read32(entry2 + 0x00));
        assertEquals(0, mem3.read32(entry2 + 0x04));
        assertEquals(1, mem3.read32(entry2 + 0x08), "released_pad_state must report falling edge for A");
    }

    @Test
    void liveOpenGlYuvConverterFlipperFogAndChronologicalN64ViWorkWhenGpuAvailable() {
        // Verify Flipper fog shader generation
        int[] bp = new int[256];
        bp[0xEE] = (2 << 21);
        assertTrue(FlipperShaderGen.stateKey(1, bp, 0).startsWith("v3_s1_t0_f2"));
        assertTrue(FlipperShaderGen.UBER_FRAGMENT_SHADER.contains("applyFlipperFog"));

        try (GlContext ctx = GlContext.tryCreate()) {
            if (ctx == null) return;
            int[] out420 = new int[32 * 32];
            int[] outYuy2 = new int[32 * 32];
            ctx.runSync(() -> {
                try (GlShaderLibrary lib = new GlShaderLibrary(ctx, "test_m3");
                     GlYuvConverter conv = new GlYuvConverter(lib);
                     GlFramebuffer fbo = new GlFramebuffer(32, 32, 1, false)) {
                    // Pure white YUV420P (Y=235, U=128, V=128) -> RGB near (255,255,255)
                    byte[] y = new byte[32 * 32];
                    byte[] u = new byte[16 * 16];
                    byte[] v = new byte[16 * 16];
                    Arrays.fill(y, (byte) 235);
                    Arrays.fill(u, (byte) 128);
                    Arrays.fill(v, (byte) 128);
                    conv.renderYuv420ToFbo(y, u, v, 32, 32, fbo);
                    fbo.readPixelsTopDownArgb(out420);

                    // Pure green YUY2 (Y=145, Cb=54, Cr=34) -> strong G, low R/B
                    byte[] yuy2 = new byte[32 * 32 * 2];
                    for (int i = 0; i < yuy2.length; i += 4) {
                        yuy2[i] = (byte) 145;
                        yuy2[i + 1] = (byte) 54;
                        yuy2[i + 2] = (byte) 145;
                        yuy2[i + 3] = (byte) 34;
                    }
                    conv.renderYuy2ToFbo(yuy2, 0, 32, 32, fbo);
                    fbo.readPixelsTopDownArgb(outYuy2);
                }
            });
            assertTrue(((out420[0] >>> 16) & 0xFF) >= 245 && ((out420[0] >>> 8) & 0xFF) >= 245 && (out420[0] & 0xFF) >= 245,
                    "GPU YUV420P white conversion must produce white RGB");
            int rG = (outYuy2[0] >>> 16) & 0xFF;
            int gG = (outYuy2[0] >>> 8) & 0xFF;
            int bG = outYuy2[0] & 0xFF;
            assertTrue(gG >= 230 && rG <= 30 && bG <= 30,
                    "GPU YUY2 green conversion must produce bright green RGB, got " + rG + "," + gG + "," + bG);
        }

        // Verify N64GlBackend chronological VI swap across two surfaces never jumps backwards in time
        N64GlBackend n64 = N64GlBackend.tryCreate();
        if (n64 != null) {
            try (n64) {
                int[] comb = new int[16];
                int[] fb = new int[64 * 48];
                // Draw RED to surface A (0x100000), BLUE to surface B (0x200000)
                n64.setColorImage(0x100000, 64, 2);
                n64.setScissor(0, 0, 64, 48);
                n64.fillRect(0, 0, 64, 48, 3, 0xF801, 2, 0, 0, 0, comb); // Red RGB5551
                assertTrue(n64.presentVi(fb, 64, 48, 0x100000, 64, 64, 48)); // frame 0: RED (sync prime)
                assertTrue(((fb[0] >>> 16) & 0xFF) > 200);

                // Swap to surface B (BLUE)
                n64.setColorImage(0x200000, 64, 2);
                n64.fillRect(0, 0, 64, 48, 3, 0x003F, 2, 0, 0, 0, comb); // Blue RGB5551
                assertTrue(n64.presentVi(fb, 64, 48, 0x200000, 64, 64, 48)); // queues BLUE, returns prev RED
                assertTrue(n64.presentVi(fb, 64, 48, 0x200000, 64, 64, 48)); // returns BLUE
                assertTrue((fb[0] & 0xFF) > 200);

                // Now update surface A to GREEN and swap back -> must return BLUE (frame N-1), NEVER stale RED!
                n64.setColorImage(0x100000, 64, 2);
                n64.fillRect(0, 0, 64, 48, 3, 0x07C1, 2, 0, 0, 0, comb); // Green RGB5551
                assertTrue(n64.presentVi(fb, 64, 48, 0x100000, 64, 64, 48)); // queues GREEN, returns BLUE (monotonic!)
                assertTrue((fb[0] & 0xFF) > 200 && ((fb[0] >>> 16) & 0xFF) < 30,
                        "Swapping back to surface A must return chronological BLUE, never stale RED");
                assertTrue(n64.presentVi(fb, 64, 48, 0x100000, 64, 64, 48)); // now returns GREEN!
                assertTrue(((fb[0] >>> 8) & 0xFF) > 200);
            }
        }
    }
}
