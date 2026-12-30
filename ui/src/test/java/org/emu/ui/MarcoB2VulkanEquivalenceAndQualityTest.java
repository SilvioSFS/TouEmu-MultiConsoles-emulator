// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.ConsoleType;
import org.emu.core.CoreThreadPolicy;
import org.emu.core.GpuRendererConfig;
import org.emu.core.GraphicsBackend;
import org.emu.core.GraphicsQuality;
import org.emu.core.PixelScaler;
import org.emu.core.RomImage;
import org.emu.core.RomLoader;
import org.emu.gamecube.FlipperGlBackend;
import org.emu.gamecube.FlipperGpu;
import org.emu.gamecube.GameCubeConsole;
import org.emu.gamecube.GameCubeDsp;
import org.emu.gamecube.GameCubeDvd;
import org.emu.gamecube.GameCubeMemory;
import org.emu.gamecube.GameCubeMemoryCard;
import org.emu.n3ds.N3dsMemory;
import org.emu.n3ds.Pica200GlBackend;
import org.emu.n3ds.Pica200Gpu;
import org.emu.ui.gl.GameCubeGlBackend;
import org.emu.ui.gl.N3dsGlBackend;
import org.emu.ui.gl.OpenGlBackendFactory;
import org.emu.ui.vulkan.GameCubeVulkanBackend;
import org.emu.ui.vulkan.N3dsVulkanBackend;
import org.emu.ui.vulkan.VkContext;
import org.emu.ui.vulkan.VkPipelineCacheStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.vulkan.VK10;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Marco B2 (Prioridade B — Qualidade de Vídeo: Vulkan validation + equivalência OpenGL + Qualidade gráfica):
 * <ol>
 *   <li>Executa cargas completas de GameCube e 3DS com camadas de validação Vulkan
 *       ({@code VK_LAYER_KHRONOS_validation} + {@code VK_EXT_debug_utils}) e verifica zero erros/avisos;</li>
 *   <li>Compara pixel a pixel a saída renderizada por Vulkan vs. OpenGL na mesma cena complexa de GameCube
 *       (clear com alpha=0, clearEfbRect, textura+mipmaps, TEV swap, scissor, depth, blend, fog, alpha compare, EFB→XFB);</li>
 *   <li>Compara pixel a pixel a saída renderizada por Vulkan vs. OpenGL na mesma cena complexa de 3DS
 *       (PICA200, textura Morton, TEV multi-estágio com escala 2×, depth, alpha test, blend, DisplayTransfer, Stereo 3D);</li>
 *   <li>Valida infraestrutura Vulkan (frames in flight 2–3, VMA, cache de pipelines em disco,
 *       compilação assíncrona em 1–2 threads sobre uber-shader, fallback automático para OpenGL);</li>
 *   <li>Valida o gating de {@code Tela > Qualidade gráfica} (habilitada apenas nos consoles funcionando:
 *       NES, GBC e GBA; desativada com dica em DS, N64, GameCube e 3DS), modo Original idêntico,
 *       filtros 2D/3D e redução automática de qualidade quando o FPS cai.</li>
 * </ol>
 */
class MarcoB2VulkanEquivalenceAndQualityTest {

    // -------------------------------------------------------------------------
    // 1. Vulkan Validation Layers (GameCube + 3DS full lifecycle)
    // -------------------------------------------------------------------------

    @Test
    void vulkanValidationLayersReportZeroErrorsOnFullGameCubeAnd3dsWorkloads() throws Exception {
        String prevProp = System.getProperty("touemu.vk.validation");
        System.setProperty("touemu.vk.validation", "true");
        try {
            // 1A. GameCube full workload under validation layers
            GameCubeVulkanBackend gcVk = GameCubeVulkanBackend.tryCreate(false);
            if (gcVk != null) {
                try (gcVk) {
                    GameCubeMemory mem = new GameCubeMemory(new GameCubeDsp(), new GameCubeDvd(null, null), new GameCubeMemoryCard());
                    FlipperGpu gpu = new FlipperGpu(mem);
                    gpu.attachGlBackend(gcVk);

                    // Consecutive clears (verifies TRANSFER_WRITE -> TRANSFER_WRITE barrier)
                    gcVk.clearEfb(0x0010_2030, 0x00FF_FFFF);
                    gcVk.clearEfb(0x0017_2B26, 0x00FF_FFFF);
                    int[] xfb1 = renderComplexGameCubeScene(gcVk, mem, gpu);
                    // Wait briefly for background specialized shader compilation, then draw again
                    waitUntil(() -> gcVk.specializedShaderCount() > 0, 2_000);
                    int[] xfb2 = renderComplexGameCubeScene(gcVk, mem, gpu);
                    assertEquals(0xFF, (xfb1[240 * 640 + 320] >>> 24) & 0xFF, "XFB scanout must force opaque 0xFF alpha");
                    assertEquals(0xFF, (xfb2[240 * 640 + 320] >>> 24) & 0xFF, "XFB scanout must stay opaque after specialized pipeline");

                    // Consecutive EFB->XFB blits + EFB readback + quality resize + reset
                    assertTrue(gcVk.copyEfbToXfbGpu(0x0010_0000, 0, 0, 640, 480));
                    assertTrue(gcVk.copyEfbToXfbGpu(0x0010_0000, 0, 0, 640, 480));
                    int[] efb = new int[FlipperGpu.EFB_WIDTH * FlipperGpu.EFB_HEIGHT];
                    gcVk.readEfbArgb(efb, FlipperGpu.EFB_WIDTH, FlipperGpu.EFB_HEIGHT);
                    gcVk.setQuality(2, true, false);
                    renderComplexGameCubeScene(gcVk, mem, gpu);
                    gcVk.setQuality(1, false, false);
                    gcVk.reset();

                    VkContext ctx = gcVk.vkContext();
                    assertEquals(0, ctx.validationErrorCount(),
                            "GameCube Vulkan validation errors: " + ctx.validationErrors());
                    assertEquals(0, ctx.validationWarningCount(),
                            "GameCube Vulkan validation warnings: " + ctx.validationWarnings());
                }
            }

            // 1B. Nintendo 3DS full workload under validation layers
            N3dsVulkanBackend n3dsVk = N3dsVulkanBackend.tryCreate(false);
            if (n3dsVk != null) {
                try (n3dsVk) {
                    N3dsMemory mem = new N3dsMemory();
                    Pica200Gpu gpu = new Pica200Gpu(mem);
                    gpu.attachGlBackend(n3dsVk);

                    // Consecutive clears with clearDepth=true and clearDepth=false
                    int surf = 0x1800_0000;
                    n3dsVk.clearSurface(surf, 240, 400, 0xFF10_1820, true);
                    n3dsVk.clearSurface(surf, 240, 400, 0xFF10_1820, false);

                    int[] outOff = renderComplexN3dsScene(n3dsVk, mem, gpu, 0);
                    waitUntil(() -> n3dsVk.specializedShaderCount() > 0, 2_000);
                    int[] outAnaglyph = renderComplexN3dsScene(n3dsVk, mem, gpu, 1);
                    int[] outSbs = renderComplexN3dsScene(n3dsVk, mem, gpu, 2);
                    assertNotNull(outOff);
                    assertNotNull(outAnaglyph);
                    assertNotNull(outSbs);

                    n3dsVk.setQuality(2, true, false);
                    renderComplexN3dsScene(n3dsVk, mem, gpu, 0);
                    n3dsVk.invalidateSurface(surf);
                    n3dsVk.reset();

                    VkContext ctx = n3dsVk.vkContext();
                    assertEquals(0, ctx.validationErrorCount(),
                            "3DS Vulkan validation errors: " + ctx.validationErrors());
                    assertEquals(0, ctx.validationWarningCount(),
                            "3DS Vulkan validation warnings: " + ctx.validationWarnings());
                }
            }
        } finally {
            if (prevProp == null) System.clearProperty("touemu.vk.validation");
            else System.setProperty("touemu.vk.validation", prevProp);
        }
    }

    // -------------------------------------------------------------------------
    // 2. GameCube Pixel Equivalence: Vulkan vs. OpenGL
    // -------------------------------------------------------------------------

    @Test
    void gameCubeVulkanAndOpenGlProducePixelEquivalentImagesOnComplexScene() {
        GameCubeVulkanBackend vk = GameCubeVulkanBackend.tryCreate(false);
        GameCubeGlBackend gl = GameCubeGlBackend.tryCreate();
        if (vk == null || gl == null) {
            if (vk != null) vk.close();
            if (gl != null) gl.close();
            return;
        }
        try (vk; gl) {
            GameCubeMemory memVk = new GameCubeMemory(new GameCubeDsp(), new GameCubeDvd(null, null), new GameCubeMemoryCard());
            FlipperGpu gpuVk = new FlipperGpu(memVk);
            gpuVk.attachGlBackend(vk);

            GameCubeMemory memGl = new GameCubeMemory(new GameCubeDsp(), new GameCubeDvd(null, null), new GameCubeMemoryCard());
            FlipperGpu gpuGl = new FlipperGpu(memGl);
            gpuGl.attachGlBackend(gl);

            int[] vkImg = renderComplexGameCubeScene(vk, memVk, gpuVk);
            int[] glImg = renderComplexGameCubeScene(gl, memGl, gpuGl);

            // Both backends must output 100% opaque XFB alpha even though EFB clear alpha was 0x00 and ALPHA_UPDATE=0
            for (int i = 0; i < vkImg.length; i += 97) {
                assertEquals(0xFF, (vkImg[i] >>> 24) & 0xFF, "Vulkan XFB pixel " + i + " must be opaque");
                assertEquals(0xFF, (glImg[i] >>> 24) & 0xFF, "OpenGL XFB pixel " + i + " must be opaque");
            }

            ImageDiff diff = compareImages(vkImg, glImg, 640, 480, 3);
            assertTrue(diff.nonUniformCount > 100_000, "Scene must contain rich non-uniform rendered content");
            assertTrue(diff.meanChannelDiff < 0.5,
                    "GameCube Vulkan vs OpenGL mean RGB diff too high: " + diff);
            assertTrue(diff.withinToleranceFraction >= 0.995,
                    "GameCube Vulkan vs OpenGL pixel agreement < 99.5%: " + diff);
        }
    }

    // -------------------------------------------------------------------------
    // 3. Nintendo 3DS Pixel Equivalence: Vulkan vs. OpenGL
    // -------------------------------------------------------------------------

    @Test
    void n3dsVulkanAndOpenGlProducePixelEquivalentImagesOnComplexPicaScene() {
        N3dsVulkanBackend vk = N3dsVulkanBackend.tryCreate(false);
        N3dsGlBackend gl = N3dsGlBackend.tryCreate();
        if (vk == null || gl == null) {
            if (vk != null) vk.close();
            if (gl != null) gl.close();
            return;
        }
        try (vk; gl) {
            N3dsMemory memVk = new N3dsMemory();
            Pica200Gpu gpuVk = new Pica200Gpu(memVk);
            gpuVk.attachGlBackend(vk);

            N3dsMemory memGl = new N3dsMemory();
            Pica200Gpu gpuGl = new Pica200Gpu(memGl);
            gpuGl.attachGlBackend(gl);

            for (int stereoMode : new int[]{0, 1, 2}) {
                int[] vkImg = renderComplexN3dsScene(vk, memVk, gpuVk, stereoMode);
                int[] glImg = renderComplexN3dsScene(gl, memGl, gpuGl, stereoMode);

                ImageDiff diff = compareImages(vkImg, glImg, 400, 480, 3);
                assertTrue(diff.nonUniformCount > 20_000,
                        "3DS scene (stereo=" + stereoMode + ") must contain rendered geometry");
                assertTrue(diff.meanChannelDiff < 0.75,
                        "3DS Vulkan vs OpenGL (stereo=" + stereoMode + ") mean RGB diff too high: " + diff);
                assertTrue(diff.withinToleranceFraction >= 0.99,
                        "3DS Vulkan vs OpenGL (stereo=" + stereoMode + ") pixel agreement < 99%: " + diff);
            }
        }
    }

    // -------------------------------------------------------------------------
    // 4. Vulkan Infrastructure & Automatic OpenGL Fallback
    // -------------------------------------------------------------------------

    @Test
    void vulkanInfrastructureMeetsRoadmapInvariantsAndFallsBackCleanlyToOpenGl(@TempDir Path temp) throws Exception {
        // Background shader compiler thread budget: max 1..2 threads (4-core friendly)
        int bgWorkers = CoreThreadPolicy.maxBackgroundWorkers();
        assertTrue(bgWorkers >= 1 && bgWorkers <= 2,
                "Background shader compiler workers must stay within 1..2, got " + bgWorkers);

        GameCubeVulkanBackend vk = GameCubeVulkanBackend.tryCreate(false);
        if (vk != null) {
            try (vk) {
                VkContext ctx = vk.vkContext();
                assertTrue(vk.framesInFlight() >= 2 && vk.framesInFlight() <= 3);
                assertNotEquals(0L, ctx.vmaAllocator());
                assertTrue(vk.vmaMemoryStats().available(), "VMA memory stats must be available");
                assertTrue(vk.vmaMemoryStats().allocationCount() > 0);

                // Pipeline cache disk round-trip
                ctx.runSync(() -> {
                    try (VkPipelineCacheStore s1 = new VkPipelineCacheStore(ctx, "b2test", temp)) {
                        assertNotEquals(VK10.VK_NULL_HANDLE, s1.handle());
                        s1.saveToDisk();
                    }
                    try (VkPipelineCacheStore s2 = new VkPipelineCacheStore(ctx, "b2test", temp)) {
                        assertTrue(s2.loadedFromDisk());
                    }
                });

                // Background specialized shader compilation completes while uber-shader renders frame 0 immediately
                waitUntil(() -> vk.specializedShaderCount() > 0, 2_000);
                assertTrue(vk.specializedShaderCount() > 0,
                        "Background shader compiler must produce specialized SPIR-V modules");
            }
        }

        // OpenGL fallback via OpenGlBackendFactory when preferredBackend=OPENGL or on fatal Vulkan OOM
        GpuRendererConfig.Backend prev = GpuRendererConfig.preferredBackend();
        try (GameCubeConsole gc = new GameCubeConsole(createSyntheticGcRom(temp), null)) {
            GpuRendererConfig.setPreferredBackend(GpuRendererConfig.Backend.OPENGL);
            boolean attached = OpenGlBackendFactory.attachIfEnabled(gc);
            if (attached) {
                GraphicsBackend active = OpenGlBackendFactory.activeBackend(gc);
                assertNotNull(active);
                assertEquals(GraphicsBackend.Api.OPENGL, active.api());
            }

            GpuRendererConfig.setPreferredBackend(GpuRendererConfig.Backend.VULKAN);
            OpenGlBackendFactory.attachIfEnabled(gc);
            var recovery = OpenGlBackendFactory.recoverFromGpuError(
                    gc,
                    new VkContext.VulkanFatalException(VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY, "simOomB2"),
                    true);
            assertTrue(recovery.recovered(), "Recovery from Vulkan OOM must succeed without crashing");
            assertNotEquals(GraphicsBackend.Api.VULKAN, recovery.activeApi(),
                    "OOM recovery must fall back automatically to OpenGL (or Software)");
        } finally {
            GpuRendererConfig.setPreferredBackend(prev);
        }
    }

    // -------------------------------------------------------------------------
    // 5. Graphics Quality Policy Gating (ESTADO-DO-PROJETO.md) & Original Mode
    // -------------------------------------------------------------------------

    @Test
    void graphicsQualityMenuPolicyGatingMatchesEstadoDoProjetoAndOriginalIsBitIdentical() {
        // Working 2D consoles -> ENABLED
        for (ConsoleType working : List.of(ConsoleType.NES, ConsoleType.GBC, ConsoleType.GBA)) {
            GraphicsQuality.Policy p = GraphicsQuality.policyFor(working);
            assertTrue(p.enabled(), working + " is marked working and must have Qualidade gráfica enabled");
            assertEquals(GraphicsQuality.Mode.TWO_D, p.mode());
        }

        // Experimental / partial 3D consoles -> DISABLED with clear tooltip reason
        for (ConsoleType wip : List.of(ConsoleType.NDS, ConsoleType.N64, ConsoleType.GAMECUBE, ConsoleType.N3DS)) {
            GraphicsQuality.Policy p = GraphicsQuality.policyFor(wip);
            assertFalse(p.enabled(), wip + " is not yet marked working and must disable Qualidade gráfica");
            assertEquals(GraphicsQuality.Mode.THREE_D, p.mode());
            assertFalse(p.disabledReason().isBlank(), wip + " must provide a clear disabled tooltip reason");
        }

        // Exact 3 presets: Original, Melhorada, Alta
        GraphicsQuality.Preset[] presets = GraphicsQuality.Preset.values();
        assertEquals(3, presets.length);
        assertEquals("Original", presets[0].label());
        assertEquals("Melhorada", presets[1].label());
        assertEquals("Alta", presets[2].label());

        // Original mode must be bit-for-bit identical to unmodified framebuffer
        int w = 24, h = 16;
        int[] raw = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                raw[y * w + x] = 0xFF00_0000 | ((x * 10) << 16) | ((y * 15) << 8) | ((x ^ y) * 7);
            }
        }
        DisplayPanel panel = new DisplayPanel(() -> { });
        panel.showPixels(ConsoleType.NES, w, h, raw);
        int[] baseline = ((DataBufferInt) panel.processedFrameForTest().getRaster().getDataBuffer()).getData().clone();

        GraphicsQuality.Settings orig = GraphicsQuality.forPreset(GraphicsQuality.Preset.ORIGINAL, ConsoleType.NES, false);
        assertTrue(orig.isOriginalUnmodified());
        assertFalse(orig.hasEnhancements());
        panel.setQuality(orig);
        assertArrayEquals(baseline, ((DataBufferInt) panel.processedFrameForTest().getRaster().getDataBuffer()).getData());
    }

    // -------------------------------------------------------------------------
    // 6. 2D Filters (Scale2x/EPX, EdgeSmooth, Integer, Scanlines, LCD, CRT),
    //    3D Options (Scale, Filtering, AA, N64 Widescreen) & Auto-Downgrade
    // -------------------------------------------------------------------------

    @Test
    void graphicsQuality2dFilters3dOptionsAndAutoDowngradeWorkEndToEnd() {
        int w = 16, h = 16;
        int[] art = new int[w * h];
        Arrays.fill(art, 0xFF10_2030);
        for (int i = 0; i < w; i++) {
            art[i * w + i] = 0xFFFF_D040;
            if (i + 1 < w) art[i * w + (i + 1)] = 0xFFFF_D040;
        }

        // Clean-room 2D upscalers produce distinct 2x outputs
        int[] s2x = new int[(w * 2) * (h * 2)];
        int[] es2x = new int[(w * 2) * (h * 2)];
        PixelScaler.scale2x(art, w, h, s2x);
        PixelScaler.edgeSmooth2x(art, w, h, es2x);
        assertFalse(Arrays.equals(s2x, es2x), "Scale2x/EPX and EdgeSmooth2x must produce distinct smoothed diagonals");

        // All 2D overlays (NONE, SCANLINES, LCD, CRT) render cleanly and visibly change output
        DisplayPanel panel = new DisplayPanel(() -> { });
        panel.setScale(4);
        panel.showPixels(ConsoleType.GBA, w, h, art);
        int cw = 200, ch = 160;
        panel.setSize(cw, ch);

        int[] renderNone = paintPanelToArgb(panel, new GraphicsQuality.Settings(
                GraphicsQuality.Preset.ENHANCED, GraphicsQuality.Upscaler2D.SCALE2X, false, true,
                GraphicsQuality.Overlay.NONE, 1, false, false, false, true));
        int[] renderScan = paintPanelToArgb(panel, new GraphicsQuality.Settings(
                GraphicsQuality.Preset.ENHANCED, GraphicsQuality.Upscaler2D.SCALE2X, false, true,
                GraphicsQuality.Overlay.SCANLINES, 1, false, false, false, true));
        int[] renderLcd = paintPanelToArgb(panel, new GraphicsQuality.Settings(
                GraphicsQuality.Preset.ENHANCED, GraphicsQuality.Upscaler2D.SCALE2X, false, true,
                GraphicsQuality.Overlay.LCD, 1, false, false, false, true));
        int[] renderCrt = paintPanelToArgb(panel, new GraphicsQuality.Settings(
                GraphicsQuality.Preset.HIGH, GraphicsQuality.Upscaler2D.EDGE_SMOOTH, true, false,
                GraphicsQuality.Overlay.CRT, 1, false, false, false, true));
        assertFalse(Arrays.equals(renderNone, renderScan), "Scanlines overlay must visibly modulate rendered pixels");
        assertFalse(Arrays.equals(renderScan, renderLcd), "LCD grid overlay must differ from Scanlines");
        assertFalse(Arrays.equals(renderNone, renderCrt), "CRT overlay must visibly modulate rendered pixels");

        // 3D presets (when enabled via config override) expose internal scale, texture filtering, AA, and N64 widescreen
        Properties overrides = new Properties();
        overrides.setProperty("N64.enabled", "true");
        assertTrue(GraphicsQuality.policyFor(ConsoleType.N64, overrides).enabled());
        GraphicsQuality.Settings n64High = GraphicsQuality.forPreset(GraphicsQuality.Preset.HIGH, ConsoleType.N64, false);
        assertEquals(2, n64High.internalScale3d());
        assertTrue(n64High.textureFiltering3d());
        assertTrue(n64High.antiAliasing3d());

        // N64 widescreen widens preferred display aspect ratio to 16:9
        DisplayPanel n64Panel = new DisplayPanel(() -> { });
        n64Panel.setScale(1);
        n64Panel.showPixels(ConsoleType.N64, 320, 240, new int[320 * 240]);
        int narrowW = n64Panel.getPreferredSize().width;
        n64Panel.setN64Widescreen(true);
        int wideW = n64Panel.getPreferredSize().width;
        assertTrue(wideW > narrowW + 80, "N64 widescreen 16:9 must widen preferred display width");

        // Automatic quality downgrade when FPS drops below 85% for 3 consecutive seconds
        GraphicsQuality.Governor gov = new GraphicsQuality.Governor();
        GraphicsQuality.Settings cur = GraphicsQuality.forPreset(GraphicsQuality.Preset.HIGH, ConsoleType.GBA, false);
        assertFalse(gov.recordSecond(45, 60.0, cur));
        assertFalse(gov.recordSecond(45, 60.0, cur));
        assertTrue(gov.recordSecond(45, 60.0, cur), "3s below 85% must trigger auto-downgrade");
        cur = cur.downgrade(ConsoleType.GBA, false);
        assertEquals(GraphicsQuality.Preset.ENHANCED, cur.preset());
        assertFalse(gov.recordSecond(45, 60.0, cur));
        assertFalse(gov.recordSecond(45, 60.0, cur));
        assertTrue(gov.recordSecond(45, 60.0, cur), "Further sustained drop must step down to ORIGINAL");
        cur = cur.downgrade(ConsoleType.GBA, false);
        assertEquals(GraphicsQuality.Preset.ORIGINAL, cur.preset());
        assertTrue(cur.isOriginalUnmodified());
    }

    // -------------------------------------------------------------------------
    // Shared Complex Scene Builders & Pixel Diff Utility
    // -------------------------------------------------------------------------

    private static int[] renderComplexGameCubeScene(FlipperGlBackend backend, GameCubeMemory mem, FlipperGpu gpu) {
        // Upload a 16x16 RGB565 4-quadrant texture + mipmap level 1 (8x8) in MEM1
        int texPhys = 0x0002_0000;
        writeRgb565Quadrants(mem, texPhys, 16, 16);
        writeRgb565Solid(mem, texPhys + 16 * 16 * 2, 8, 8, 0xFFFF);

        // Clear EFB with alpha = 0x00 (reproduces Luigi's Mansion clearAlpha=0)
        backend.clearEfb(0x0017_2B26, 0x00FF_FFFF);
        // Sub-rectangle clear (verifies clearEfbRect in Vulkan & OpenGL)
        backend.clearEfbRect(0x0030_5070, 0x00FF_FFFF, 24, 24, 140, 100);

        int[] bp = new int[256];
        bp[0x20] = (342 << 12) | 342;
        bp[0x21] = ((342 + 639) << 12) | (342 + 479);
        bp[0x59] = (171 << 10) | 171;
        bp[0xF3] = (7 << 16) | (7 << 19); // Alpha compare ALWAYS && ALWAYS
        // Standard identity swap tables
        bp[0xF6] = 0x04;
        bp[0xF7] = 0x0E;
        // Swap table 1: R<->B swap (r=2, g=1, b=0, a=3)
        bp[0xF8] = (1 << 2) | 2;
        bp[0xF9] = (3 << 2) | 0;

        // Draw 1: Textured quad (RGB565 + mipmaps) modulated with vertex color, ALPHA_UPDATE = 0
        bp[0x00] = 0; // 1 TEV stage
        bp[0x28] = 0x040; // stage 0 uses tex0, ras0
        bp[0x40] = 1 | (3 << 1) | 16; // Z enable, LEQUAL, Z write
        bp[0x41] = 8; // blend off, COLOR_UPDATE=1, ALPHA_UPDATE=0
        bp[0x80] = 0; // CLAMP, nearest
        bp[0x84] = (1 << 8); // maxLod = 1.0 (2 mip levels)
        bp[0x88] = (4 << 20) | (15 << 10) | 15; // RGB565, 16x16
        bp[0x94] = texPhys >>> 5;
        bp[0xC0] = 0x08_F8AF; // tex * ras, clamp=1
        bp[0xC1] = 0x08_FFFC; // alpha = ZERO, clamp=1
        gpu.pushFifo8(0x61);
        gpu.pushFifo32((0x41 << 24) | (bp[0x41] & 0x00FF_FFFF)); // mark cmode0Written=true
        backend.drawPrimitive(0x80, 4,
                new float[]{190f, 350f, 350f, 190f},
                new float[]{30f, 30f, 190f, 190f},
                new float[]{0.5f, 0.5f, 0.5f, 0.5f},
                new int[]{0xFFFF_FFFF, 0xFFC0_FFE0, 0xFFE0_C0FF, 0xFFFF_E0C0},
                new float[]{0f, 1f, 1f, 0f},
                new float[]{0f, 0f, 1f, 1f},
                bp, new int[]{0xFFFF_FFFF, 0, 0, 0}, gpu);

        // Draw 2: Hardware-scissored quad using TEV swap table 1 (swaps R and B of vertex color)
        bp[0x20] = ((342 + 60) << 12) | (342 + 400); // scissor x=[400..560], y=[60..180]
        bp[0x21] = ((342 + 179) << 12) | (342 + 559);
        bp[0x28] = 0x000; // no tex, ras0
        bp[0x41] = 8 | 16; // COLOR_UPDATE=1, ALPHA_UPDATE=1
        bp[0xC0] = 0x08_FFFA; // d = RAS, clamp=1
        bp[0xC1] = 0x08_FFD1; // d = RAS.a, rswap=1
        backend.drawPrimitive(0x80, 4,
                new float[]{370f, 600f, 600f, 370f},
                new float[]{30f, 30f, 220f, 220f},
                new float[]{0.4f, 0.4f, 0.4f, 0.4f},
                new int[]{0xFFE0_4020, 0xFFE0_4020, 0xFFE0_4020, 0xFFE0_4020},
                new float[]{0f, 1f, 1f, 0f},
                new float[]{0f, 0f, 1f, 1f},
                bp, new int[]{0xFFFF_FFFF, 0, 0, 0}, gpu);

        // Restore full scissor for Draw 3 & Draw 4
        bp[0x20] = (342 << 12) | 342;
        bp[0x21] = ((342 + 639) << 12) | (342 + 479);

        // Draw 3: Depth-tested overlapping quads + alpha blend (SRC_ALPHA / ONE_MINUS_SRC_ALPHA)
        bp[0xC1] = 0x08_FFD0; // d = RAS.a, rswap=0
        backend.drawPrimitive(0x80, 4,
                new float[]{60f, 260f, 260f, 60f},
                new float[]{240f, 240f, 420f, 420f},
                new float[]{0.3f, 0.3f, 0.3f, 0.3f}, // nearer
                new int[]{0xFF20_60E0, 0xFF20_60E0, 0xFF20_60E0, 0xFF20_60E0},
                new float[]{0f, 1f, 1f, 0f}, new float[]{0f, 0f, 1f, 1f},
                bp, new int[]{0xFFFF_FFFF, 0, 0, 0}, gpu);
        // Farther quad should be occluded where z=0.6 > 0.3
        backend.drawPrimitive(0x80, 4,
                new float[]{120f, 320f, 320f, 120f},
                new float[]{260f, 260f, 440f, 440f},
                new float[]{0.6f, 0.6f, 0.6f, 0.6f},
                new int[]{0xFFE0_3030, 0xFFE0_3030, 0xFFE0_3030, 0xFFE0_3030},
                new float[]{0f, 1f, 1f, 0f}, new float[]{0f, 0f, 1f, 1f},
                bp, new int[]{0xFFFF_FFFF, 0, 0, 0}, gpu);
        // Semi-transparent blended quad on top (z=0.2)
        bp[0x41] = 1 | 8 | 16 | (4 << 8) | (5 << 5); // blend ON, SRC_ALPHA / ONE_MINUS_SRC_ALPHA
        backend.drawPrimitive(0x80, 4,
                new float[]{150f, 350f, 350f, 150f},
                new float[]{280f, 280f, 410f, 410f},
                new float[]{0.2f, 0.2f, 0.2f, 0.2f},
                new int[]{0x8020_E040, 0x8020_E040, 0x8020_E040, 0x8020_E040},
                new float[]{0f, 1f, 1f, 0f}, new float[]{0f, 0f, 1f, 1f},
                bp, new int[]{0xFFFF_FFFF, 0, 0, 0}, gpu);

        // Draw 4: Linear fog + Alpha Compare (discard alpha < 128)
        bp[0x41] = 8 | 16; // blend off
        bp[0xEE] = (2 << 21) | encodeFogFloat(1.0f); // linear fog, A=1.0
        bp[0xF1] = encodeFogFloat(0.25f);            // C=0.25 -> at z=0.75, f=0.5
        bp[0xF2] = 0x00D0_E0F0;                      // light blue fog
        bp[0xF3] = (6 << 16) | (7 << 19) | 128;      // GEQUAL 128 && ALWAYS
        backend.drawPrimitive(0x80, 4,
                new float[]{400f, 590f, 590f, 400f},
                new float[]{240f, 240f, 430f, 430f},
                new float[]{0.75f, 0.75f, 0.75f, 0.75f},
                new int[]{0xFF30_9030, 0xFF30_9030, 0xFF30_9030, 0xFF30_9030},
                new float[]{0f, 1f, 1f, 0f}, new float[]{0f, 0f, 1f, 1f},
                bp, new int[]{0xFFFF_FFFF, 0, 0, 0}, gpu);
        // Should be discarded completely by Alpha Compare (alpha=64 < 128)
        backend.drawPrimitive(0x80, 4,
                new float[]{430f, 550f, 550f, 430f},
                new float[]{270f, 270f, 390f, 390f},
                new float[]{0.1f, 0.1f, 0.1f, 0.1f},
                new int[]{0x40FF_00FF, 0x40FF_00FF, 0x40FF_00FF, 0x40FF_00FF},
                new float[]{0f, 1f, 1f, 0f}, new float[]{0f, 0f, 1f, 1f},
                bp, new int[]{0xFFFF_FFFF, 0, 0, 0}, gpu);

        assertTrue(backend.copyEfbToXfbGpu(0x0010_0000, 0, 0, 640, 480));
        int[] xfb = new int[640 * 480];
        // Present twice so async PBO / Vulkan readback ring returns the current rendered frame
        assertTrue(backend.presentXfbArgb(0x0010_0000, xfb, 640, 480));
        assertTrue(backend.presentXfbArgb(0x0010_0000, xfb, 640, 480));
        return xfb;
    }

    private static int[] renderComplexN3dsScene(Pica200GlBackend backend, N3dsMemory mem, Pica200Gpu gpu, int stereoMode) {
        int topRender = 0x1800_0000;
        int topDisplay = 0x1810_0000;
        int topRightDisplay = 0x1818_0000;
        int botRender = 0x1820_0000;
        int botDisplay = 0x1828_0000;

        // Upload an asymmetric 8x8 Morton RGBA8 texture into FCRAM linear space (phys 0x20010000)
        int texPhys = 0x2001_0000;
        int texVirt = Pica200Gpu.picaPhysToVirtual(texPhys);
        writeMorton8x8Quadrants(mem, texVirt);

        backend.clearSurface(topRender, 240, 400, 0xFF14_1C28, true);
        backend.clearSurface(botRender, 240, 320, 0xFF28_1C14, true);

        int[] regs = new int[0x300];
        // 1) Asymmetric colored quads on top screen (catches any rotation/Y-flip mismatch!)
        regs[0x080] = 0;
        regs[0x0C0] = 0x0000_0000; // TEV0 primary
        regs[0x0C2] = 0x0000_0000; // replace
        regs[0x107] = 1 | (5 << 4) | (1 << 12); // depth enable, LEQUAL, depth write
        // Near quadrant (px=20..100, py=30..150, red)
        drawPicaQuad(backend, topRender, 240, 400, 20f, 30f, 100f, 150f, 0.3f, 0.90f, 0.15f, 0.20f, 1.0f, regs, gpu);
        // Far overlapping quadrant (px=60..160, py=80..220, blue -> occluded where overlapping red)
        drawPicaQuad(backend, topRender, 240, 400, 60f, 80f, 160f, 220f, 0.6f, 0.15f, 0.35f, 0.95f, 1.0f, regs, gpu);

        // 2) Morton-textured quad with 2-stage TEV (stage 0: tex0 * const * 2x; stage 1: prev + primary*0.5)
        regs[0x080] = 1; // TEX0 enabled
        regs[0x082] = (8 << 16) | 8; // 8x8
        regs[0x083] = 0; // nearest, clamp
        regs[0x085] = texPhys >>> 3;
        regs[0x08E] = 0; // RGBA8
        regs[0x0C0] = 0x00E3_00E3; // src0=tex0(3), src1=const(14)
        regs[0x0C2] = 0x0001_0001; // modulate RGB & Alpha
        regs[0x0C3] = 0xFF60_8070; // const RGBA (R=0x70, G=0x80, B=0x60, A=0xFF)
        regs[0x0C4] = 0x0000_0001; // RGB scale = 2x
        drawPicaQuad(backend, topRender, 240, 400, 110f, 210f, 220f, 370f, 0.4f, 1f, 1f, 1f, 1f, regs, gpu);

        // 3) Alpha-blended + alpha-tested quad (passes alpha >= 100)
        regs[0x080] = 0;
        regs[0x0C0] = 0x0000_0000;
        regs[0x0C2] = 0x0000_0000;
        regs[0x0C4] = 0;
        regs[0x100] = 0x100; // blend ON
        regs[0x101] = 0;     // default blend (SRC_ALPHA / ONE_MINUS_SRC_ALPHA)
        regs[0x104] = 1 | (7 << 4) | (100 << 8); // alphaTest ON, GEQUAL 100
        drawPicaQuad(backend, topRender, 240, 400, 40f, 180f, 180f, 320f, 0.2f, 0.2f, 0.95f, 0.35f, 0.6f, regs, gpu);
        // Should be discarded by alphaTest (alpha=50 < 100)
        drawPicaQuad(backend, topRender, 240, 400, 50f, 190f, 170f, 310f, 0.1f, 1.0f, 0.0f, 1.0f, 50f / 255f, regs, gpu);

        // 4) Bottom screen quad
        regs[0x100] = 0;
        regs[0x104] = 0;
        drawPicaQuad(backend, botRender, 240, 320, 30f, 40f, 200f, 280f, 0.5f, 0.85f, 0.70f, 0.25f, 1.0f, regs, gpu);

        // DisplayTransfer (normal + flipY right eye)
        assertTrue(backend.displayTransfer(topRender, topDisplay, 240, 400, 240, 400, false));
        assertTrue(backend.displayTransfer(topRender, topRightDisplay, 240, 400, 240, 400, true));
        assertTrue(backend.displayTransfer(botRender, botDisplay, 240, 320, 240, 320, false));

        int[] out = new int[400 * 480];
        // Present twice so async PBO / Vulkan readback ring returns the current rendered frame
        assertEquals(3, backend.presentScreens(out, 400, topDisplay, topRightDisplay, botDisplay, stereoMode));
        assertEquals(3, backend.presentScreens(out, 400, topDisplay, topRightDisplay, botDisplay, stereoMode));
        return out;
    }

    private static void drawPicaQuad(Pica200GlBackend backend, int addr, int fbW, int fbH,
                                     float x0, float y0, float x1, float y1, float z,
                                     float r, float g, float b, float a, int[] regs, Pica200Gpu gpu) {
        float[] vx = {x0, x1, x1, x0};
        float[] vy = {y0, y0, y1, y1};
        float[] vz = {z, z, z, z};
        float[] vw = {1f, 1f, 1f, 1f};
        float[] vr = {r, r, r, r};
        float[] vg = {g, g, g, g};
        float[] vb = {b, b, b, b};
        float[] va = {a, a, a, a};
        float[] vu = {0f, 1f, 1f, 0f};
        float[] vv = {0f, 0f, 1f, 1f};
        backend.drawPrimitives(addr, fbW, fbH, 2, 4, vx, vy, vz, vw, vr, vg, vb, va, vu, vv, regs, gpu);
    }

    private static void writeRgb565Quadrants(GameCubeMemory mem, int phys, int w, int h) {
        int tilesX = w / 4, tilesY = h / 4;
        int off = phys;
        for (int ty = 0; ty < tilesY; ty++) {
            for (int tx = 0; tx < tilesX; tx++) {
                for (int py = 0; py < 4; py++) {
                    for (int px = 0; px < 4; px++) {
                        int x = tx * 4 + px;
                        int y = ty * 4 + py;
                        int rgb565;
                        if (x < w / 2 && y < h / 2) rgb565 = 0xF800;      // Red
                        else if (x >= w / 2 && y < h / 2) rgb565 = 0x07E0; // Green
                        else if (x < w / 2) rgb565 = 0x001F;               // Blue
                        else rgb565 = 0xFFE0;                              // Yellow
                        mem.write16(0x8000_0000 | off, rgb565);
                        off += 2;
                    }
                }
            }
        }
    }

    private static void writeRgb565Solid(GameCubeMemory mem, int phys, int w, int h, int rgb565) {
        int total = w * h;
        for (int i = 0; i < total; i++) {
            mem.write16(0x8000_0000 | (phys + i * 2), rgb565);
        }
    }

    private static void writeMorton8x8Quadrants(N3dsMemory mem, int virtBase) {
        for (int idx = 0; idx < 64; idx++) {
            // Decode Morton index -> (x, y) in 8x8 tile
            int x = ((idx & 1)) | ((idx & 4) >>> 1) | ((idx & 16) >>> 2);
            int y = ((idx & 2) >>> 1) | ((idx & 8) >>> 2) | ((idx & 32) >>> 3);
            int r, g, b;
            if (x < 4 && y < 4) { r = 220; g = 40; b = 40; }
            else if (x >= 4 && y < 4) { r = 40; g = 220; b = 40; }
            else if (x < 4) { r = 40; g = 80; b = 230; }
            else { r = 230; g = 210; b = 40; }
            // PICA200 RGBA8 memory byte order: A, B, G, R
            int off = virtBase + idx * 4;
            mem.write8(off, 0xFF);
            mem.write8(off + 1, b);
            mem.write8(off + 2, g);
            mem.write8(off + 3, r);
        }
    }

    private static int encodeFogFloat(float value) {
        int bits = Float.floatToRawIntBits(value);
        int sign = (bits >>> 31) & 1;
        int exp = (bits >>> 23) & 0xFF;
        int mant = (bits >>> 12) & 0x7FF;
        return (sign << 19) | (exp << 11) | mant;
    }

    private static int[] paintPanelToArgb(DisplayPanel panel, GraphicsQuality.Settings settings) {
        panel.setQuality(settings);
        BufferedImage canvas = new BufferedImage(panel.getWidth(), panel.getHeight(), BufferedImage.TYPE_INT_ARGB);
        var g = canvas.createGraphics();
        try {
            panel.paintComponent(g);
        } finally {
            g.dispose();
        }
        return ((DataBufferInt) canvas.getRaster().getDataBuffer()).getData().clone();
    }

    private record ImageDiff(double meanChannelDiff, int maxChannelDiff, double withinToleranceFraction,
                             int totalPixels, int mismatchedPixels, int nonUniformCount) {
        @Override
        public String toString() {
            return String.format(java.util.Locale.ROOT,
                    "mean=%.4f/255 max=%d agree=%.2f%% (mismatch=%d/%d, nonUniform=%d)",
                    meanChannelDiff, maxChannelDiff, withinToleranceFraction * 100.0,
                    mismatchedPixels, totalPixels, nonUniformCount);
        }
    }

    private static ImageDiff compareImages(int[] a, int[] b, int w, int h, int tol) {
        int n = w * h;
        long sumAbs = 0;
        int maxDiff = 0;
        int mismatched = 0;
        int first = a[0] & 0x00FF_FFFF;
        int nonUniform = 0;
        for (int i = 0; i < n; i++) {
            int pa = a[i];
            int pb = b[i];
            if ((pa & 0x00FF_FFFF) != first) nonUniform++;
            int dr = Math.abs(((pa >>> 16) & 0xFF) - ((pb >>> 16) & 0xFF));
            int dg = Math.abs(((pa >>> 8) & 0xFF) - ((pb >>> 8) & 0xFF));
            int db = Math.abs((pa & 0xFF) - (pb & 0xFF));
            sumAbs += dr + dg + db;
            int m = Math.max(dr, Math.max(dg, db));
            if (m > maxDiff) maxDiff = m;
            if (m > tol) mismatched++;
        }
        return new ImageDiff(sumAbs / (3.0 * n), maxDiff, (n - mismatched) / (double) n, n, mismatched, nonUniform);
    }

    private static RomImage createSyntheticGcRom(Path dir) throws Exception {
        byte[] dol = new byte[0x200];
        // Text0 file offset = 0x100, load addr = 0x80003100, size = 0x100, entry = 0x80003100
        putBe32(dol, 0x00, 0x100);
        putBe32(dol, 0x48, 0x8000_3100);
        putBe32(dol, 0x90, 0x100);
        putBe32(dol, 0xE0, 0x8000_3100);
        // Simple branch-self instruction at 0x100
        putBe32(dol, 0x100, 0x4800_0000);
        Path f = dir.resolve("b2_synth.dol");
        Files.write(f, dol);
        return RomLoader.load(f);
    }

    private static void putBe32(byte[] buf, int off, int val) {
        buf[off] = (byte) (val >>> 24);
        buf[off + 1] = (byte) (val >>> 16);
        buf[off + 2] = (byte) (val >>> 8);
        buf[off + 3] = (byte) val;
    }

    private static void waitUntil(java.util.function.BooleanSupplier cond, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (!cond.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(15);
        }
    }
}
