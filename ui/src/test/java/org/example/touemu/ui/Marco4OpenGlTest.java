package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.GpuRendererConfig;
import org.example.touemu.core.GraphicsQuality;
import org.example.touemu.core.ShaderDiskCache;
import org.example.touemu.gamecube.FlipperShaderGen;
import org.example.touemu.n3ds.PicaShaderGen;
import org.example.touemu.n64.RdpShaderGen;
import org.example.touemu.nds.DsShaderGen;
import org.example.touemu.ui.gl.GameCubeGlBackend;
import org.example.touemu.ui.gl.GlContext;
import org.example.touemu.ui.gl.GlFramebuffer;
import org.example.touemu.ui.gl.GlShaderLibrary;
import org.example.touemu.ui.gl.GlTextureCache;
import org.example.touemu.ui.gl.NdsGlBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.opengl.GL11;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Marco 4 GPU OpenGL infrastructure: disk shader cache, GLSL 330 Core shader generators
 * for N64 / GameCube / 3DS / DS, GraphicsQuality policy gating, and (when an OpenGL 3.3+ driver
 * is reachable) live shader compilation, disk binary caching, MSAA FBO readback and texture cache.
 */
final class Marco4OpenGlTest {

    @Test
    void shaderDiskCachePersistsValidatesAndRejectsCorruption(@TempDir Path dir) throws Exception {
        ShaderDiskCache cache = new ShaderDiskCache(dir, "TestGPU|1.0");
        String src = "#version 330 core\nvoid main(){}";
        assertNull(cache.loadBinary("gc", "tev_test", src));
        assertEquals(1, cache.misses());

        byte[] payload = {1, 2, 3, 4, 5, 6, 7, 8};
        cache.saveBinarySync("gc", "tev_test", src, 0x8741, payload);
        ShaderDiskCache.BinaryEntry loaded = cache.loadBinary("gc", "tev_test", src);
        assertNotNull(loaded);
        assertEquals(0x8741, loaded.format());
        assertArrayEquals(payload, loaded.bytes());
        assertEquals(1, cache.hits());

        // Different driver key must miss (driver upgrade safety)
        ShaderDiskCache otherDriver = new ShaderDiskCache(dir, "OtherGPU|2.0");
        assertNull(otherDriver.loadBinary("gc", "tev_test", src));

        // Corrupted file must be rejected cleanly
        String hash = cache.computeHash("gc", "tev_test", src);
        Files.write(dir.resolve("gc_" + hash + ".shbin"), new byte[]{0, 0, 0, 0, 1, 2});
        assertNull(cache.loadBinary("gc", "tev_test", src));
    }

    @Test
    void gpuRendererConfigParsesModesCleanly() {
        GpuRendererConfig.Backend prev = GpuRendererConfig.preferredBackend();
        try {
            assertEquals(GpuRendererConfig.Backend.OPENGL, GpuRendererConfig.Backend.parse("opengl"));
            assertEquals(GpuRendererConfig.Backend.SOFTWARE, GpuRendererConfig.Backend.parse("software"));
            assertEquals(GpuRendererConfig.Backend.AUTO, GpuRendererConfig.Backend.parse("auto"));

            GpuRendererConfig.setPreferredBackend(GpuRendererConfig.Backend.SOFTWARE);
            assertFalse(GpuRendererConfig.wantsOpenGl());
            GpuRendererConfig.setPreferredBackend(GpuRendererConfig.Backend.AUTO);
            assertTrue(GpuRendererConfig.wantsOpenGl());
        } finally {
            GpuRendererConfig.setPreferredBackend(prev);
        }
    }

    @Test
    void allFourConsolesGenerateValidGlsl330CoreShaders() {
        // GameCube Flipper TEV
        int[] bp = new int[256];
        bp[0xF6] = 0; // 1 stage
        bp[0xC0] = 0x0008_FA00; // TEV color stage 0
        bp[0xC1] = 0x0008_7000;
        bp[0x28] = 0x040; // tex0 enabled
        int[] colEnv = new int[16];
        int[] alpEnv = new int[16];
        int[] tref = new int[16];
        colEnv[0] = bp[0xC0];
        alpEnv[0] = bp[0xC1];
        tref[0] = bp[0x28];
        String gcKey = FlipperShaderGen.stateKey(1, bp, 1);
        assertFalse(gcKey.isBlank());
        assertTrue(FlipperShaderGen.VERTEX_SHADER.contains("#version 330 core"));
        assertTrue(FlipperShaderGen.UBER_FRAGMENT_SHADER.contains("#version 330 core"));
        String gcSpec = FlipperShaderGen.generateSpecializedFragment(1, colEnv, alpEnv, tref, 1);
        assertTrue(gcSpec.contains("#version 330 core"));
        assertTrue(gcSpec.contains("fragColor"));

        // 3DS PICA200 TEV + Stereoscopic 3D
        int[] pica = new int[0x400];
        pica[0x080] = 1;
        pica[0x0C0] = 0x0003_0030;
        pica[0x0C2] = 0x0001_0001;
        assertTrue(PicaShaderGen.vertexShader().contains("#version 330 core"));
        assertTrue(PicaShaderGen.uberFragmentShader().contains("#version 330 core"));
        assertTrue(PicaShaderGen.stereoFragmentShader().contains("uStereoMode"));
        assertTrue(PicaShaderGen.specializedFragmentShader(pica).contains("#version 330 core"));

        // N64 RDP 1-cycle & 2-cycle Color Combiner
        assertTrue(RdpShaderGen.vertexShader().contains("#version 330 core"));
        assertTrue(RdpShaderGen.uberFragmentShader().contains("#version 330 core"));
        assertTrue(RdpShaderGen.specializedFragmentShader(0x0012_1824, 0xFFFF_3338, 1, true).contains("#version 330 core"));

        // DS 3D
        assertTrue(DsShaderGen.vertexShader().contains("#version 330 core"));
        assertTrue(DsShaderGen.fragmentShader().contains("#version 330 core"));
    }

    @Test
    void graphicsQualityRemainsGatedForExperimentalConsoles() {
        assertTrue(GraphicsQuality.policyFor(ConsoleType.NES).enabled());
        assertTrue(GraphicsQuality.policyFor(ConsoleType.GBC).enabled());
        assertTrue(GraphicsQuality.policyFor(ConsoleType.GBA).enabled());
        assertFalse(GraphicsQuality.policyFor(ConsoleType.NDS).enabled());
        assertFalse(GraphicsQuality.policyFor(ConsoleType.N64).enabled());
        assertFalse(GraphicsQuality.policyFor(ConsoleType.GAMECUBE).enabled());
        assertFalse(GraphicsQuality.policyFor(ConsoleType.N3DS).enabled());

        var overrides = new java.util.Properties();
        overrides.setProperty("NDS.enabled", "true");
        overrides.setProperty("N64.enabled", "true");
        overrides.setProperty("GAMECUBE.enabled", "true");
        overrides.setProperty("N3DS.enabled", "true");
        assertTrue(GraphicsQuality.policyFor(ConsoleType.NDS, overrides).enabled());
        assertTrue(GraphicsQuality.policyFor(ConsoleType.N64, overrides).enabled());
        assertTrue(GraphicsQuality.policyFor(ConsoleType.GAMECUBE, overrides).enabled());
        assertTrue(GraphicsQuality.policyFor(ConsoleType.N3DS, overrides).enabled());
    }

    @Test
    void liveOpenGlCompilesAllFourConsolesShadersAndDiskCacheWhenGpuAvailable(@TempDir Path cacheDir) {
        GpuRendererConfig.Backend prev = GpuRendererConfig.preferredBackend();
        GpuRendererConfig.setPreferredBackend(GpuRendererConfig.Backend.AUTO);
        try (GlContext ctx = GlContext.tryCreate()) {
            if (ctx == null) {
                // Inside sandbox or headless CI without GPU: must degrade cleanly to software with zero exceptions.
                return;
            }
            ctx.runSync(() -> {
                ShaderDiskCache disk = new ShaderDiskCache(cacheDir, ctx.driverCacheKey());
                try (GlShaderLibrary lib = new GlShaderLibrary(ctx, disk)) {
                    int[] colEnv = new int[16];
                    int[] alpEnv = new int[16];
                    int[] tref = new int[16];
                    colEnv[0] = 0x0008_FA00;
                    tref[0] = 0x040;
                    int[] pica = new int[0x400];
                    pica[0x080] = 1;
                    pica[0x0C0] = 0x0003_0030;
                    pica[0x0C2] = 0x0001_0001;

                    assertNotEquals(0, lib.getOrCompileSync("gc", "uber",
                            FlipperShaderGen.VERTEX_SHADER, FlipperShaderGen.UBER_FRAGMENT_SHADER), "GC uber");
                    assertNotEquals(0, lib.getOrCompileSync("gc", "spec",
                            FlipperShaderGen.VERTEX_SHADER,
                            FlipperShaderGen.generateSpecializedFragment(1, colEnv, alpEnv, tref, 1)), "GC spec");

                    assertNotEquals(0, lib.getOrCompileSync("3ds", "uber",
                            PicaShaderGen.vertexShader(), PicaShaderGen.uberFragmentShader()), "3DS uber");
                    assertNotEquals(0, lib.getOrCompileSync("3ds", "spec",
                            PicaShaderGen.vertexShader(), PicaShaderGen.specializedFragmentShader(pica)), "3DS spec");
                    assertNotEquals(0, lib.getOrCompileSync("3ds", "blit",
                            PicaShaderGen.blitVertexShader(), PicaShaderGen.blitFragmentShader()), "3DS blit");
                    assertNotEquals(0, lib.getOrCompileSync("3ds", "stereo",
                            PicaShaderGen.blitVertexShader(), PicaShaderGen.stereoFragmentShader()), "3DS stereo");

                    assertNotEquals(0, lib.getOrCompileSync("n64", "uber",
                            RdpShaderGen.vertexShader(), RdpShaderGen.uberFragmentShader()), "N64 uber");
                    assertNotEquals(0, lib.getOrCompileSync("n64", "spec",
                            RdpShaderGen.vertexShader(), RdpShaderGen.specializedFragmentShader(0x0012_1824, 0xFFFF_3338, 1, true)), "N64 spec");

                    assertNotEquals(0, lib.getOrCompileSync("nds", "main",
                            DsShaderGen.vertexShader(), DsShaderGen.fragmentShader()), "DS 3D");
                }

                // Exercise MSAA FBO clear + readback + texture cache
                try (GlFramebuffer fbo = new GlFramebuffer(32, 32, 2, true);
                     GlTextureCache texCache = new GlTextureCache(16)) {
                    fbo.bindForDraw();
                    GL11.glClearColor(0.25f, 0.5f, 0.75f, 1.0f);
                    GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);
                    int[] pixels = new int[32 * 32];
                    fbo.readPixelsTopDownArgb(pixels);
                    assertEquals(0xFF4080BF, pixels[0]);

                    int[] texData = new int[16];
                    int t1 = texCache.getOrUpload(1L, 4, 4, 42L, true, () -> texData);
                    int t2 = texCache.getOrUpload(1L, 4, 4, 42L, true, () -> texData);
                    assertTrue(t1 != 0);
                    assertEquals(t1, t2);
                    assertEquals(1, texCache.hits());
                }
            });
        } finally {
            GpuRendererConfig.setPreferredBackend(prev);
        }
    }

    @Test
    void openGlBackendsSurviveMultiThreadSwingWorkerEdtAndEmulationLifecycle() throws Exception {
        GpuRendererConfig.Backend prev = GpuRendererConfig.preferredBackend();
        GpuRendererConfig.setPreferredBackend(GpuRendererConfig.Backend.AUTO);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        ExecutorService edt = Executors.newSingleThreadExecutor();
        ExecutorService emu = Executors.newSingleThreadExecutor();
        try {
            // Simulate SwingWorker opening GameCube + DS backends, EDT calling reset(),
            // EmulationThread rendering & reading back, and EDT closing them.
            GameCubeGlBackend gc = worker.submit(GameCubeGlBackend::tryCreate).get(10, TimeUnit.SECONDS);
            NdsGlBackend ds = worker.submit(NdsGlBackend::tryCreate).get(10, TimeUnit.SECONDS);
            if (gc != null) {
                edt.submit(gc::reset).get(10, TimeUnit.SECONDS);
                emu.submit(() -> {
                    gc.clearEfb(0xFF204080, 0x00FF_FFFF);
                    int[] efb = new int[640 * 528];
                    gc.readEfbArgb(efb, 640, 528);
                    assertEquals(0xFF204080, efb[0]);
                }).get(10, TimeUnit.SECONDS);
                edt.submit(gc::close).get(10, TimeUnit.SECONDS);
            }
            if (ds != null) {
                edt.submit(ds::reset).get(10, TimeUnit.SECONDS);
                emu.submit(() -> {
                    ds.clear(0xFF103050, 1.0f);
                    int[] fb = new int[256 * 192];
                    ds.finishFrame(fb);
                    assertEquals(0xFF103050, fb[0]);
                }).get(10, TimeUnit.SECONDS);
                edt.submit(ds::close).get(10, TimeUnit.SECONDS);
            }
        } finally {
            worker.shutdownNow();
            edt.shutdownNow();
            emu.shutdownNow();
            GpuRendererConfig.setPreferredBackend(prev);
        }
    }
}
