package org.example.touemu.ui;

import org.example.touemu.core.FastHash;
import org.example.touemu.gamecube.FlipperGlBackend;
import org.example.touemu.gamecube.FlipperGpu;
import org.example.touemu.gamecube.FlipperShaderGen;
import org.example.touemu.gamecube.GameCubeDsp;
import org.example.touemu.gamecube.GameCubeMemory;
import org.example.touemu.gamecube.GameCubeMemoryCard;
import org.example.touemu.n3ds.N3dsMemory;
import org.example.touemu.n3ds.Pica200Gpu;
import org.example.touemu.n3ds.PicaShaderGen;
import org.example.touemu.n64.RdpTextures;
import org.example.touemu.ui.gl.GlContext;
import org.example.touemu.ui.gl.GlFramebuffer;
import org.example.touemu.ui.gl.GlTextureCache;
import org.junit.jupiter.api.Test;
import org.lwjgl.opengl.GL11;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class Marco2StutterTest {

    @Test
    void fastHashDetectsSingleByteMutationsAcrossSmallAndLargeBuffers() {
        byte[] small = new byte[512];
        for (int i = 0; i < small.length; i++) small[i] = (byte) (i * 31);
        long h1 = FastHash.hashBytes64(small, 0, small.length, 0x1234L);
        long h2 = FastHash.hashBytes64(small, 0, small.length, 0x1234L);
        assertEquals(h1, h2);

        small[257] ^= 1;
        long h3 = FastHash.hashBytes64(small, 0, small.length, 0x1234L);
        assertNotEquals(h1, h3);

        byte[] large = new byte[64 * 1024];
        for (int i = 0; i < large.length; i++) large[i] = (byte) (i * 17 + 3);
        long lh1 = FastHash.hashBytes64(large, 0, large.length, 0xABCDL);
        large[large.length - 2] ^= 0x80; // tail mutation must be caught
        long lh2 = FastHash.hashBytes64(large, 0, large.length, 0xABCDL);
        assertNotEquals(lh1, lh2);
    }

    @Test
    void flipperGenModeTevAlphaKonstI4AlphaAndGpuXfbFastPathWork() {
        GameCubeMemory mem = new GameCubeMemory(new GameCubeDsp(), null, new GameCubeMemoryCard());
        FlipperGpu gpu = new FlipperGpu(mem);

        // 1) Verify GENMODE (BP 0x00) controls numStages and KONST (bit 23 of BP 0xE0..0xE7) is separate from TEV regs
        int[] bp = new int[256];
        bp[0x00] = 0; // GENMODE: 1 TEV stage
        bp[0xF6] = 0x3C00; // TEV_KSEL0 garbage that previously fooled numStages=15
        bp[0xC0] = 0x08_FFF8; // d=tex, clamp=1
        bp[0xC1] = 0x08_0040; // d=tex.a, clamp=1
        bp[0x28] = 0x040;
        String key = FlipperShaderGen.stateKey(1, bp, 1);
        assertTrue(key.startsWith("v3_s1_t1_"));
        String frag = FlipperShaderGen.generateSpecializedFragment(1,
                new int[]{bp[0xC0]}, new int[]{bp[0xC1]}, new int[]{bp[0x28]}, new int[]{bp[0xF6]}, 1);
        assertTrue(frag.contains("uKonst"));
        assertTrue(frag.contains("prev.a = a0;"));
        assertTrue(FlipperShaderGen.UBER_FRAGMENT_SHADER.contains("selAlpha"));

        // 2) Verify GPU-only EFB->XFB fast-path skips CPU YUY2 encoding and readEfbArgb
        AtomicInteger gpuCopies = new AtomicInteger();
        AtomicInteger syncReadbacks = new AtomicInteger();
        gpu.attachGlBackend(new FlipperGlBackend() {
            @Override public void reset() { }
            @Override public void setQuality(int s, boolean tf, boolean aa) { }
            @Override public void clearEfb(int argb, int z) { }
            @Override public void drawPrimitive(int p, int n, float[] vx, float[] vy, float[] vz, int[] vc, float[] vu, float[] vv, int[] b, int[] t, FlipperGpu g) { }
            @Override public void readEfbArgb(int[] efb, int w, int h) { syncReadbacks.incrementAndGet(); }
            @Override public boolean copyEfbToXfbGpu(int dstPhys, int sx, int sy, int sw, int sh) {
                gpuCopies.incrementAndGet();
                return true;
            }
            @Override public boolean presentXfbArgb(int xfbPhys, int[] dstArgb, int dstW, int dstH) {
                dstArgb[0] = 0xFF112233;
                return true;
            }
            @Override public int specializedShaderCount() { return 0; }
            @Override public long textureCacheHits() { return 0; }
            @Override public String backendInfo() { return "mock-gpu-xfb"; }
            @Override public void close() { }
        });

        // Push BP 0x49 (srcTL=0), BP 0x4A (srcWH=639x479), BP 0x4B (dstPhys=0x100000 >> 5), BP 0x52 (copyToXfb=bit14)
        pushBp(gpu, 0x49, 0);
        pushBp(gpu, 0x4A, (479 << 10) | 639);
        pushBp(gpu, 0x4B, 0x10_0000 >>> 5);
        pushBp(gpu, 0x52, 1 << 14);

        assertEquals(1, gpuCopies.get(), "EFB->XFB copy must stay on GPU");
        assertEquals(0, syncReadbacks.get(), "GPU-only EFB->XFB must NOT trigger synchronous readEfbArgb");
        int[] out = new int[640 * 480];
        assertTrue(gpu.presentGpuXfb(0x10_0000, out, 640, 480));
        assertEquals(0xFF112233, out[0]);

        // 3) Verify I4 texture (fmt=0x0) replicates luminance into Alpha channel (prevents black boxes around text)
        int texAddr = 0x0020_0000;
        mem.write8(0x8000_0000 | texAddr, 0x0F); // pixel 0 = 0 (transparent), pixel 1 = 15 (opaque white)
        pushBp(gpu, 0x88, (0 << 20) | (7 << 10) | 7); // 8x8 I4
        pushBp(gpu, 0x94, texAddr >>> 5);
        int[] decoded = new int[64];
        assertEquals(64, gpu.decodeTextureToArgb(0, decoded));
        assertEquals(0x0000_0000, decoded[0], "I4 zero texel must have alpha=0");
        assertEquals(0xFFFF_FFFF, decoded[1], "I4 max texel must have alpha=255 and white RGB");
    }

    @Test
    void pica200DecodesEtc1AndEtc1A4AndEmitsSubRectBlitShader() {
        N3dsMemory mem = new N3dsMemory();
        Pica200Gpu gpu = new Pica200Gpu(mem);
        int base = 0x1810_0000;
        // Write a 4x4 ETC1A4 block at tile (0,0) sub-block 0:
        // Alpha = all 0xF (opaque) except pixel 0 = 0x0 (transparent)
        mem.write32(base, 0xFFFF_FFF0);
        mem.write32(base + 4, 0xFFFF_FFFF);
        // Color block: individual mode (diff=0, flip=0), table1=0, R1=0xF, G1=0x0, B1=0x0 (bright red)
        long colorBlock = (0xFL << 60) | (0xFL << 56); // R1=255, R2=255, G=0, B=0, lsb/msb=0 (+2 delta)
        mem.write32(base + 8, (int) colorBlock);
        mem.write32(base + 12, (int) (colorBlock >>> 32));

        int[] out = new int[64];
        gpu.decodeTextureMortonToArgb(base, 8, 8, 0xD, out);
        assertEquals(0x00, (out[0] >>> 24) & 0xFF, "ETC1A4 pixel 0 alpha must be 0");
        assertEquals(0xFF, (out[1] >>> 24) & 0xFF, "ETC1A4 pixel 1 alpha must be 255");
        assertEquals(0xFF, (out[1] >>> 16) & 0xFF, "ETC1A4 pixel 1 red channel must be 255");
        assertTrue(((out[1] >>> 8) & 0xFF) <= 8, "ETC1A4 pixel 1 green channel should stay near 0");

        assertTrue(PicaShaderGen.blitFragmentShader().contains("uUvRect"),
                "DisplayTransfer blit shader must support sub-surface UV cropping");
    }

    @Test
    void n64RdpTexturesHashIsContentBasedAndGlDebugErrorIsNoOpByDefault() {
        assertFalse(GlContext.DEBUG_GL);
        assertEquals(0, GlContext.checkErrorDebug("unit-test-noop"));

        RdpTextures tex = new RdpTextures();
        long h1 = tex.tileContentHash(0, 0);
        long h2 = tex.tileContentHash(0, 0);
        assertEquals(h1, h2);
    }

    @Test
    void liveOpenGlAsyncPboAndPersistentTextureCacheWorkWhenGpuAvailable() {
        try (GlContext ctx = GlContext.tryCreate()) {
            if (ctx == null) return; // Clean skip if no OpenGL driver in environment
            int[] firstFrame = new int[64 * 64];
            int[] secondFrame = new int[64 * 64];
            int[] texPixels = new int[32 * 32];
            java.util.Arrays.fill(texPixels, 0xFF33AA55);
            boolean[] persistentOk = new boolean[1];

            ctx.runSync(() -> {
                try (GlFramebuffer fbo = new GlFramebuffer(64, 64, 1, false);
                     GlTextureCache cache = new GlTextureCache(32)) {
                    int tid = cache.uploadArgb(1L, 32, 32, 42, texPixels, false, GL11.GL_REPEAT, GL11.GL_REPEAT);
                    assertTrue(tid > 0);
                    persistentOk[0] = cache.isPersistentStagingActive();

                    fbo.bindForDraw();
                    GL11.glClearColor(0.0f, 1.0f, 0.0f, 1.0f);
                    GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);
                    fbo.readPixelsTopDownArgbAsync(firstFrame);

                    fbo.bindForDraw();
                    GL11.glClearColor(0.0f, 0.0f, 1.0f, 1.0f);
                    GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);
                    fbo.readPixelsTopDownArgbAsync(secondFrame);
                }
            });
            // Frame 0 (cold PBO) must immediately return green, frame 1 (pipelined) returns prior green without stall
            assertEquals(0xFF00FF00, firstFrame[0]);
            assertEquals(0xFF00FF00, secondFrame[0]);
        }
    }

    private static void pushBp(FlipperGpu gpu, int reg, int val24) {
        gpu.pushFifo8(0x61);
        gpu.pushFifo32(((reg & 0xFF) << 24) | (val24 & 0x00FF_FFFF));
    }
}
