package org.example.touemu.ui;

import org.example.touemu.core.GpuRendererConfig;
import org.example.touemu.core.GraphicsBackend;
import org.example.touemu.gamecube.FlipperGpu;
import org.example.touemu.gamecube.GameCubeDsp;
import org.example.touemu.gamecube.GameCubeDvd;
import org.example.touemu.gamecube.GameCubeMemory;
import org.example.touemu.gamecube.GameCubeMemoryCard;
import org.example.touemu.n3ds.N3dsMemory;
import org.example.touemu.n3ds.Pica200Gpu;
import org.example.touemu.ui.vulkan.GameCubeVulkanBackend;
import org.example.touemu.ui.vulkan.N3dsVulkanBackend;
import org.example.touemu.ui.vulkan.VkContext;
import org.example.touemu.ui.vulkan.VkImageTarget;
import org.example.touemu.ui.vulkan.VkPipelineCacheStore;
import org.example.touemu.ui.vulkan.VkShaderCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.VK10;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Marco 4 native Vulkan backend verification suite:
 * - GraphicsBackend contract, selection reports, and fallback semantics;
 * - LWJGL shaderc GLSL 450 -> SPIR-V compilation + persistent disk cache hit;
 * - Live VkContext (VMA allocator, 2+ frames in flight, VkPipelineCache disk persistence,
 *   GPU-to-GPU image blit, async readback ring);
 * - Live GameCubeVulkanBackend (Flipper TEV + Scissor + EFB->XFB GPU blit + pixel verification);
 * - Live N3dsVulkanBackend (PICA200 TEV + DisplayTransfer GPU->GPU + Stereo 3D presentation).
 */
class Marco4VulkanBackendTest {

    @Test
    void graphicsBackendSelectionReportFormatsFallbackClearly() {
        var direct = new GraphicsBackend.SelectionReport(
                GpuRendererConfig.Backend.VULKAN, GraphicsBackend.Api.VULKAN, false,
                "Vulkan 1.4 em AMD Radeon RX 580");
        assertTrue(direct.formattedSummary().contains("Vulkan 1.1+"));
        assertFalse(direct.fallbackUsed());

        var fb = new GraphicsBackend.SelectionReport(
                GpuRendererConfig.Backend.VULKAN, GraphicsBackend.Api.OPENGL, true,
                "libvulkan ausente");
        assertTrue(fb.formattedSummary().contains("fallback automático"));
        assertTrue(fb.formattedSummary().contains("libvulkan ausente"));

        GpuRendererConfig.Backend prev = GpuRendererConfig.preferredBackend();
        try {
            GpuRendererConfig.setPreferredBackend(GpuRendererConfig.Backend.VULKAN);
            assertTrue(GpuRendererConfig.wantsVulkan());
            assertTrue(GpuRendererConfig.wantsOpenGl());
            GpuRendererConfig.setPreferredBackend(GpuRendererConfig.Backend.OPENGL);
            assertFalse(GpuRendererConfig.wantsVulkan());
            assertTrue(GpuRendererConfig.wantsOpenGl());
            GpuRendererConfig.setPreferredBackend(GpuRendererConfig.Backend.SOFTWARE);
            assertFalse(GpuRendererConfig.wantsVulkan());
            assertFalse(GpuRendererConfig.wantsOpenGl());
        } finally {
            GpuRendererConfig.setPreferredBackend(prev);
        }
    }

    @Test
    void shadercCompilesGlsl450ToSpirvAndCachesOnDisk(@TempDir Path temp) {
        String glsl = """
                #version 450
                layout(location = 0) out vec4 outColor;
                void main() { outColor = vec4(0.25, 0.5, 0.75, 1.0); }
                """;
        byte[] spv1;
        try (VkShaderCompiler c1 = new VkShaderCompiler(temp)) {
            spv1 = c1.compileGlslToSpirv("test", "solid_fs", Shaderc.shaderc_glsl_fragment_shader, glsl);
            assertTrue(VkShaderCompiler.isValidSpirv(spv1), "Compiled output must have SPIR-V magic 0x07230203");
            assertEquals(1, c1.compiledCount());
            assertEquals(0, c1.diskCacheHits());
        }
        try (VkShaderCompiler c2 = new VkShaderCompiler(temp)) {
            byte[] spv2 = c2.compileGlslToSpirv("test", "solid_fs", Shaderc.shaderc_glsl_fragment_shader, glsl);
            assertArrayEquals(spv1, spv2, "Disk-cached SPIR-V must match byte-for-byte");
            assertEquals(0, c2.compiledCount(), "Second run must hit SPIR-V disk cache without invoking shaderc");
            assertEquals(1, c2.diskCacheHits());
        }
    }

    @Test
    void liveVulkanContextVmaPipelineCacheAndImageBlitWorkWhenVulkanAvailable(@TempDir Path temp) {
        VkContext ctx = VkContext.tryCreate(false);
        if (ctx == null) {
            // Headless environment without Vulkan ICD — fallback reason must be recorded cleanly
            assertFalse(VkContext.lastFailureReason().isBlank());
            return;
        }
        try (ctx) {
            assertTrue(ctx.framesInFlight() >= 2 && ctx.framesInFlight() <= 3);
            assertNotEquals(0L, ctx.vmaAllocator(), "VMA allocator must be initialized");
            assertFalse(ctx.deviceName().isBlank());
            assertFalse(ctx.apiVersion().isBlank());

            ctx.runSync(() -> {
                try (VkPipelineCacheStore store1 = new VkPipelineCacheStore(ctx, "unit", temp)) {
                    assertNotEquals(VK10.VK_NULL_HANDLE, store1.handle());
                    store1.saveToDisk();
                }
                long cacheFiles;
                try {
                    cacheFiles = Files.list(temp).filter(p -> p.toString().endsWith(".vkcache")).count();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                assertTrue(cacheFiles >= 1, "VkPipelineCache binary must be written to disk");

                try (VkPipelineCacheStore store2 = new VkPipelineCacheStore(ctx, "unit", temp)) {
                    assertTrue(store2.loadedFromDisk(), "Second VkPipelineCacheStore must reload disk cache");
                }

                try (VkImageTarget src = new VkImageTarget(ctx, 32, 32, false, VK10.VK_NULL_HANDLE);
                     VkImageTarget dst = new VkImageTarget(ctx, 32, 32, false, VK10.VK_NULL_HANDLE)) {
                    var cmd = ctx.ensureRecording();
                    src.clear(cmd, 0xFF20_80E0, 1.0f);
                    src.blitTo(cmd, dst, 0, 0, 32, 32, 0, 0, 32, 32, false);
                    int[] pixels = new int[32 * 32];
                    dst.copyToArgb(pixels, 32, 32, true);
                    int center = pixels[16 * 32 + 16];
                    assertEquals(0x20, (center >>> 16) & 0xFF, 2);
                    assertEquals(0x80, (center >>> 8) & 0xFF, 2);
                    assertEquals(0xE0, center & 0xFF, 2);
                }
            });
        }
    }

    @Test
    void liveGameCubeVulkanBackendRendersTevQuadScissorAndBlitsEfbToXfb() {
        GameCubeVulkanBackend vk = GameCubeVulkanBackend.tryCreate(false);
        if (vk == null) return;
        try (vk) {
            assertEquals(GraphicsBackend.Api.VULKAN, vk.api());
            assertTrue(vk.framesInFlight() >= 2);
            assertTrue(vk.backendInfo().contains("Vulkan"));

            GameCubeMemory mem = new GameCubeMemory(new GameCubeDsp(), new GameCubeDvd(null, null), new GameCubeMemoryCard());
            FlipperGpu gpu = new FlipperGpu(mem);
            gpu.attachGlBackend(vk);

            vk.clearEfb(0xFF00_0000, 0x00FF_FFFF);
            int[] bp = new int[256];
            bp[0x00] = 0; // 1 TEV stage
            bp[0x20] = (342 << 12) | 342; // Scissor TL (0,0)
            bp[0x21] = ((342 + 639) << 12) | (342 + 479); // Scissor BR (639,479)
            bp[0x59] = (171 << 10) | 171; // Scissor offset (342,342)
            bp[0x40] = 0; // depth off
            bp[0x41] = 0; // blend off
            bp[0xC0] = 0x08_FFFA; // TEV color: d = RAS, clamp=1
            bp[0xC1] = 0x08_0050; // TEV alpha: d = RAS.a, clamp=1
            bp[0xF3] = (7 << 16) | (7 << 19); // Alpha compare ALWAYS && ALWAYS

            // Fullscreen bright green quad (0xFF10E030)
            float[] vx = { 40f, 600f, 600f, 40f };
            float[] vy = { 40f, 40f, 440f, 440f };
            float[] vz = { 0.5f, 0.5f, 0.5f, 0.5f };
            int[] vcol = { 0xFF10_E030, 0xFF10_E030, 0xFF10_E030, 0xFF10_E030 };
            float[] vu = { 0f, 1f, 1f, 0f };
            float[] vv = { 0f, 0f, 1f, 1f };

            vk.drawPrimitive(0x80, 4, vx, vy, vz, vcol, vu, vv, bp, new int[4], gpu);
            assertTrue(vk.copyEfbToXfbGpu(0x0010_0000, 0, 0, 640, 480));

            int[] xfb = new int[640 * 480];
            assertTrue(vk.presentXfbArgb(0x0010_0000, xfb, 640, 480));
            int center = xfb[240 * 640 + 320];
            int corner = xfb[5 * 640 + 5];
            assertEquals(0x10, (center >>> 16) & 0xFF, 2, "Center R must match green quad");
            assertEquals(0xE0, (center >>> 8) & 0xFF, 2, "Center G must match green quad");
            assertEquals(0x30, center & 0xFF, 2, "Center B must match green quad");
            assertEquals(0x00, (corner >>> 8) & 0xFF, 2, "Outside quad must remain clear black");
        }
    }

    @Test
    void liveN3dsVulkanBackendRendersPicaQuadDisplayTransferAndStereoScreens() {
        N3dsVulkanBackend vk = N3dsVulkanBackend.tryCreate(false);
        if (vk == null) return;
        try (vk) {
            assertEquals(GraphicsBackend.Api.VULKAN, vk.api());
            assertTrue(vk.framesInFlight() >= 2);
            assertTrue(vk.backendInfo().contains("Vulkan"));

            N3dsMemory mem = new N3dsMemory();
            Pica200Gpu gpu = new Pica200Gpu(mem);
            gpu.attachGlBackend(vk);

            int renderAddr = 0x1800_0000;
            int displayAddr = 0x1810_0000;
            vk.clearSurface(renderAddr, 240, 400, 0xFF00_0000, true);

            int[] regs = new int[0x300];
            regs[0x0C0] = 0x0000_0000; // TEV0 primary
            regs[0x0C2] = 0x0000_0000; // replace
            float[] vx = { 20f, 220f, 220f, 20f };
            float[] vy = { 40f, 40f, 360f, 360f };
            float[] vz = { 0.5f, 0.5f, 0.5f, 0.5f };
            float[] vw = { 1f, 1f, 1f, 1f };
            float[] vr = { 0.9f, 0.9f, 0.9f, 0.9f };
            float[] vg = { 0.2f, 0.2f, 0.2f, 0.2f };
            float[] vb = { 0.4f, 0.4f, 0.4f, 0.4f };
            float[] va = { 1f, 1f, 1f, 1f };
            float[] vu = { 0f, 1f, 1f, 0f };
            float[] vv = { 0f, 0f, 1f, 1f };

            // Draw as TRIANGLE_FAN (primMode=2)
            vk.drawPrimitives(renderAddr, 240, 400, 2, 4, vx, vy, vz, vw, vr, vg, vb, va, vu, vv, regs, gpu);
            int[] surfA = new int[240 * 400];
            assertTrue(vk.readSurfaceArgb(renderAddr, surfA, 240, 400));
            int midA = surfA[200 * 240 + 120];
            assertTrue(vk.displayTransfer(renderAddr, displayAddr, 240, 400, 240, 400, false));
            int[] surfB = new int[240 * 400];
            assertTrue(vk.readSurfaceArgb(displayAddr, surfB, 240, 400));
            int midB = surfB[200 * 240 + 120];

            int[] out = new int[400 * 480];
            int mask = vk.presentScreens(out, 400, displayAddr, 0, 0, 0);
            assertEquals(1, mask, "Top screen must be presented by Vulkan backend");
            int center = out[120 * 400 + 200];
            assertTrue(((center >>> 16) & 0xFF) > 200,
                    "Top screen center R must reflect drawn quad: center=0x" + Integer.toHexString(center)
                            + " surfA=0x" + Integer.toHexString(midA)
                            + " surfB=0x" + Integer.toHexString(midB));
            assertTrue(((center >>> 8) & 0xFF) < 70, "Top screen center G must reflect drawn quad: 0x" + Integer.toHexString(center));
            assertTrue((center & 0xFF) > 80, "Top screen center B must reflect drawn quad: 0x" + Integer.toHexString(center));
        }
    }
}
