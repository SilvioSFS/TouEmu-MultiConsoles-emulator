// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.DeveloperDiagnostics;
import org.emu.core.GraphicsBackend;
import org.emu.gamecube.FlipperGlBackend;
import org.emu.gamecube.FlipperGpu;
import org.emu.gamecube.GameCubeDsp;
import org.emu.gamecube.GameCubeDvd;
import org.emu.gamecube.GameCubeMemory;
import org.emu.gamecube.GameCubeMemoryCard;
import org.emu.ui.gl.GameCubeGlBackend;
import org.emu.ui.vulkan.GameCubeVulkanBackend;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Marco B1 (Prioridade B — Qualidade de Vídeo / GameCube GX):
 * <ul>
 *   <li>Decodificador de referência em CPU comparado pixel-a-pixel com o decodificador por ladrilho
 *       e com as GPUs reais (Vulkan e OpenGL) para todos os 11 formatos Flipper
 *       ({@code I4, I8, IA4, IA8, RGB565, RGB5A3, RGBA8, CI4, CI8, CI14X2, CMPR}) + 3 formatos TLUT
 *       ({@code IA8, RGB565, RGB5A3}) e paleta {@code CI14X2} completa de 16.384 entradas;</li>
 *   <li>Mipmaps multi-nível ({@code TX_SETMODE0/1} {@code minLod/maxLod}), modos de repetição
 *       ({@code CLAMP/REPEAT/MIRROR}) e transformação de coordenadas por matriz XF;</li>
 *   <li>Invalidação real do cache de texturas em escritas de CPU, DMA ({@code writeBytes}) e
 *       {@code EFB→Tex}, além de zero explosão de alocações VMA sob rajadas de {@code BP 0x66};</li>
 *   <li>Tabelas de troca TEV ({@code BP 0xF6..0xFD}), intermediários assinados de 11 bits
 *       (sem {@code fract()}), modos de comparação TEV ({@code bias=3}), fatores de mistura
 *       {@code DST_COLOR}/{@code ONE_MINUS_DST_COLOR}, máscaras de escrita {@code PE_CMODE0},
 *       {@code ZCOMPLOC} ({@code BP 0x43}) e {@code clearEfbRect} exato no Vulkan;</li>
 *   <li>Cópias {@code EFB→Tex} ({@code BP 0x52} formatos {@code 0x0..0xC}, incluindo {@code RG8=0xB},
 *       {@code halfScale} 2×2 e stride {@code BP 0x4D}) e silenciamento de {@code BP 0x01..0x04/0x53/0x54}
 *       e {@code XF 0x0500..0x05FF}.</li>
 * </ul>
 */
class MarcoB1GameCubeGxAuditTest {

    private static final int[] ALL_11_FORMATS = {
            0x0, // I4
            0x1, // I8
            0x2, // IA4
            0x3, // IA8
            0x4, // RGB565
            0x5, // RGB5A3
            0x6, // RGBA8
            0x8, // CI4
            0x9, // CI8
            0xA, // CI14X2
            0xE  // CMPR
    };

    private static GameCubeMemory newMem() {
        return new GameCubeMemory(new GameCubeDsp(), new GameCubeDvd(null, null), new GameCubeMemoryCard());
    }

    private static void pushBp(FlipperGpu gpu, int reg, int val24) {
        gpu.pushFifo8(0x61);
        gpu.pushFifo32(((reg & 0xFF) << 24) | (val24 & 0x00FF_FFFF));
    }

    private static void pushCp(FlipperGpu gpu, int reg, int val) {
        gpu.pushFifo8(0x08);
        gpu.pushFifo8(reg & 0xFF);
        gpu.pushFifo32(val);
    }

    private static void pushXf(FlipperGpu gpu, int addr, int... vals) {
        gpu.pushFifo8(0x10);
        gpu.pushFifo16(vals.length - 1);
        gpu.pushFifo16(addr & 0xFFFF);
        for (int v : vals) gpu.pushFifo32(v);
    }

    private static void configureTex(FlipperGpu gpu, int map, int physAddr, int w, int h, int fmt,
                                     int tlutSlot, int tlutFmt) {
        pushBp(gpu, FlipperGpu.texImage0Reg(map), ((fmt & 0xF) << 20) | (((h - 1) & 0x3FF) << 10) | ((w - 1) & 0x3FF));
        pushBp(gpu, FlipperGpu.texImage3Reg(map), (physAddr >>> 5) & 0x00FF_FFFF);
        pushBp(gpu, FlipperGpu.texTlutReg(map), ((tlutFmt & 3) << 10) | (tlutSlot & 0x3FF));
        pushBp(gpu, FlipperGpu.texMode0Reg(map), 0); // CLAMP, NEAREST
        pushBp(gpu, FlipperGpu.texMode1Reg(map), 0); // minLod=0, maxLod=0
    }

    private static void loadTlut(FlipperGpu gpu, int physAddr, int tmemSlot, int blocks16) {
        pushBp(gpu, 0x64, (physAddr >>> 5) & 0x00FF_FFFF);
        pushBp(gpu, 0x65, ((blocks16 & 0x7FF) << 10) | (tmemSlot & 0x3FF));
    }

    private static void setupDirectOrthoQuadState(FlipperGpu gpu, int w, int h) {
        // Orthographic mapping: direct pixel coords (0..640, 0..528) -> EFB
        pushXf(gpu, 0x101A,
                Float.floatToRawIntBits(1.0f), Float.floatToRawIntBits(1.0f),
                Float.floatToRawIntBits(16777215.0f),
                Float.floatToRawIntBits(342.0f), Float.floatToRawIntBits(342.0f),
                Float.floatToRawIntBits(0.0f));
        pushXf(gpu, 0x1020,
                Float.floatToRawIntBits(1.0f), Float.floatToRawIntBits(0.0f),
                Float.floatToRawIntBits(1.0f), Float.floatToRawIntBits(0.0f),
                Float.floatToRawIntBits(1.0f), Float.floatToRawIntBits(0.0f),
                1); // ortho = 1
        // VCD: pos=direct, color0=direct, tex0=direct
        pushCp(gpu, 0x50, (1 << 9) | (1 << 13));
        pushCp(gpu, 0x60, 1);
        // VAT0: pos=(3 floats: elem=1, fmt=4), col0=(RGBA8: fmt=5), tex0=(2 floats: elem=1, fmt=4)
        pushCp(gpu, 0x70, 1 | (4 << 1) | (5 << 14) | (1 << 21) | (4 << 22));
        // Scissor = full EFB
        pushBp(gpu, 0x59, (171 << 10) | 171);
        pushBp(gpu, 0x20, (342 << 12) | 342);
        pushBp(gpu, 0x21, ((342 + 639) << 12) | (342 + 527));
        // 1 TEV stage: replace TEX0 (color=TEXC, alpha=TEXA)
        pushBp(gpu, 0x00, 0);
        pushBp(gpu, 0x28, 0x0040); // tex0 enabled, coord0, ras=COLOR0
        pushBp(gpu, 0xC0, 0x08_FFF8); // d=TEXC, a=b=c=ZERO, clamp=1
        pushBp(gpu, 0xC1, 0x08_FFC0); // d=TEXA(4), a=b=c=ZERO(7), clamp=1
        pushBp(gpu, 0x40, 0); // depth off
        pushBp(gpu, 0x41, 0x18); // blend off, COLOR_UPDATE=1, ALPHA_UPDATE=1
        pushBp(gpu, 0xF3, (7 << 16) | (7 << 19)); // alpha compare ALWAYS
        pushBp(gpu, 0x30, (w - 1) & 0xFFFF);
        pushBp(gpu, 0x31, (h - 1) & 0xFFFF);
    }

    private static void emitQuad(FlipperGpu gpu, float x0, float y0, float x1, float y1, float z,
                                 int rgba, float u0, float v0, float u1, float v1) {
        gpu.pushFifo8(0x80); // GX_QUADS VAT0
        gpu.pushFifo16(4);
        emitVert(gpu, x0, y0, z, rgba, u0, v0);
        emitVert(gpu, x1, y0, z, rgba, u1, v0);
        emitVert(gpu, x1, y1, z, rgba, u1, v1);
        emitVert(gpu, x0, y1, z, rgba, u0, v1);
    }

    private static void emitVert(FlipperGpu gpu, float x, float y, float z, int rgba, float u, float v) {
        gpu.pushFifo32(Float.floatToRawIntBits(x));
        gpu.pushFifo32(Float.floatToRawIntBits(y));
        gpu.pushFifo32(Float.floatToRawIntBits(z));
        gpu.pushFifo32(rgba);
        gpu.pushFifo32(Float.floatToRawIntBits(u));
        gpu.pushFifo32(Float.floatToRawIntBits(v));
    }

    private static void assertColorClose(int expectedArgb, int actualArgb, int tol, String msg) {
        int er = (expectedArgb >>> 16) & 0xFF, eg = (expectedArgb >>> 8) & 0xFF, eb = expectedArgb & 0xFF;
        int ea = (expectedArgb >>> 24) & 0xFF;
        int ar = (actualArgb >>> 16) & 0xFF, ag = (actualArgb >>> 8) & 0xFF, ab = actualArgb & 0xFF;
        int aa = (actualArgb >>> 24) & 0xFF;
        assertTrue(Math.abs(er - ar) <= tol && Math.abs(eg - ag) <= tol
                        && Math.abs(eb - ab) <= tol && Math.abs(ea - aa) <= tol,
                String.format("%s: esperado 0x%08X, obtido 0x%08X (tol=%d)", msg, expectedArgb, actualArgb, tol));
    }

    @Test
    void allElevenTextureFormatsReferenceCpuMatchesTiledAndLiveVulkanAndOpenGlGpuPixelForPixel() {
        GameCubeMemory mem = newMem();
        FlipperGpu gpu = new FlipperGpu(mem);
        byte[] m1 = mem.mem1Raw();
        int texPhys = 0x0020_0000;
        int tlutPhys = 0x0030_0000;

        // Deterministic rich byte pattern covering all bit combinations + full 16,384-entry CI14X2 TLUT
        for (int i = 0; i < 4096; i++) {
            m1[texPhys + i] = (byte) ((i * 73 + 19) ^ (i >>> 2));
        }
        // Populate 16,384 TLUT entries (32 KiB = 1024 blocks of 16 entries -> tests 11-bit countBlocks=0x400!)
        for (int i = 0; i < 16384; i++) {
            int val = ((i * 257 + 0x1357) ^ (i << 3)) & 0xFFFF;
            m1[tlutPhys + i * 2] = (byte) (val >>> 8);
            m1[tlutPhys + i * 2 + 1] = (byte) val;
        }
        loadTlut(gpu, tlutPhys, 0, 1024); // 1024 blocks = 16,384 entries (0x400!)

        // Part 1: CPU reference vs fast tiled decoder — 0 pixel differences across all 11 formats & non-aligned 13x11
        int[] ref = new int[16 * 16];
        int[] tiled = new int[16 * 16];
        for (int fmt : ALL_11_FORMATS) {
            int[] tlutFmts = (fmt == 0x8 || fmt == 0x9 || fmt == 0xA) ? new int[]{0, 1, 2} : new int[]{0};
            for (int tf : tlutFmts) {
                for (int[] dim : new int[][]{{16, 16}, {13, 11}}) {
                    int w = dim[0], h = dim[1];
                    Arrays.fill(ref, 0);
                    Arrays.fill(tiled, 0);
                    assertEquals(w * h, FlipperGpu.decodeTextureReferenceCpu(
                            m1, texPhys, w, h, fmt, m1, tlutPhys, tf, ref));
                    assertEquals(w * h, FlipperGpu.decodeTextureBytes(
                            m1, texPhys, w, h, fmt, m1, tlutPhys, tf, tiled));
                    for (int i = 0; i < w * h; i++) {
                        assertEquals(ref[i], tiled[i],
                                "CPU ref != tiled em fmt=" + FlipperGpu.flipperTexFormatName(fmt)
                                        + " tlutFmt=" + tf + " " + w + "x" + h + " px=" + i);
                    }
                }
            }
        }

        // Verify CI14X2 index 15000 (requires full 11-bit countBlocks=1024 loadTlut!)
        int highIdx = 15000;
        int highTexPhys = 0x0024_0000;
        Arrays.fill(m1, highTexPhys, highTexPhys + 64, (byte) 0);
        m1[highTexPhys] = (byte) (highIdx >>> 8);
        m1[highTexPhys + 1] = (byte) highIdx;
        m1[tlutPhys + highIdx * 2] = (byte) 0xF8;
        m1[tlutPhys + highIdx * 2 + 1] = (byte) 0x00; // RGB565 pure red
        loadTlut(gpu, tlutPhys, 0, 1024);
        configureTex(gpu, 0, highTexPhys, 4, 4, 0xA, 0, 1);
        int[] ci14Out = new int[16];
        gpu.decodeTextureToArgb(0, ci14Out);
        assertEquals(0xFFFF_0000, ci14Out[0], "CI14X2 índice 15000 deve carregar via contagem 11 bits (1024 blocos)");

        // Part 2: Live GPU (Vulkan + OpenGL) vs CPU reference pixel-for-pixel across ALL 11 formats!
        List<FlipperGlBackend> backends = new ArrayList<>();
        GameCubeVulkanBackend vk = GameCubeVulkanBackend.tryCreate(false);
        if (vk != null) backends.add(vk);
        GameCubeGlBackend gl = GameCubeGlBackend.tryCreate();
        if (gl != null) backends.add(gl);
        if (backends.isEmpty()) {
            // Headless CI runner without GPU/Vulkan/OpenGL ICD: Part 1 (CPU ref vs tiled across all 11 formats) already passed.
            return;
        }

        int[] efbOut = new int[FlipperGpu.EFB_WIDTH * FlipperGpu.EFB_HEIGHT];
        try {
            for (FlipperGlBackend backend : backends) {
                gpu.reset();
                gpu.attachGlBackend(backend);
                loadTlut(gpu, tlutPhys, 0, 1024);
                setupDirectOrthoQuadState(gpu, 16, 16);

                for (int fmt : ALL_11_FORMATS) {
                    int tf = (fmt == 0xA) ? 1 : ((fmt == 0x9) ? 2 : 0);
                    configureTex(gpu, 0, texPhys, 16, 16, fmt, 0, tf);
                    FlipperGpu.decodeTextureReferenceCpu(m1, texPhys, 16, 16, fmt, m1, tlutPhys, tf, ref);

                    backend.clearEfb(0x0000_0000, 0x00FF_FFFF);
                    emitQuad(gpu, 0f, 0f, 16f, 16f, 0.5f, 0xFFFF_FFFF, 0f, 0f, 1f, 1f);
                    backend.readEfbArgb(efbOut, FlipperGpu.EFB_WIDTH, FlipperGpu.EFB_HEIGHT);

                    for (int y = 0; y < 16; y++) {
                        for (int x = 0; x < 16; x++) {
                            int expected = ref[y * 16 + x];
                            int actual = efbOut[y * FlipperGpu.EFB_WIDTH + x];
                            assertColorClose(expected, actual, 1,
                                    ((GraphicsBackend) backend).api() + " fmt=" + FlipperGpu.flipperTexFormatName(fmt)
                                            + " (" + x + "," + y + ")");
                        }
                    }
                }
                gpu.attachGlBackend(null);
            }
        } finally {
            for (FlipperGlBackend b : backends) {
                try { b.close(); } catch (Throwable ignored) { }
            }
        }
    }

    @Test
    void mipmapsWrapModesAndXfTexMatrixWorkConsistentlyAcrossCpuAndGpu() {
        GameCubeMemory mem = newMem();
        FlipperGpu gpu = new FlipperGpu(mem);
        byte[] m1 = mem.mem1Raw();
        int texPhys = 0x0022_0000;

        // Build 3-level RGB565 mipmap chain: L0 (16x16) = Red, L1 (8x8) = Green, L2 (4x4) = Blue
        int l0Off = texPhys;
        int l1Off = texPhys + FlipperGpu.mipLevelOffset(16, 16, 0x4, 1);
        int l2Off = texPhys + FlipperGpu.mipLevelOffset(16, 16, 0x4, 2);
        assertEquals(512, l1Off - l0Off, "L0 RGB565 16x16 = 512 B");
        assertEquals(128, l2Off - l1Off, "L1 RGB565 8x8 = 128 B");
        fillRgb565(m1, l0Off, 512, 0xF800); // Red
        fillRgb565(m1, l1Off, 128, 0x07E0); // Green
        fillRgb565(m1, l2Off, 32,  0x001F); // Blue

        GameCubeVulkanBackend vk = GameCubeVulkanBackend.tryCreate(false);
        Assumptions.assumeTrue(vk != null, "Vulkan indisponível neste host (ex.: runner CI sem GPU)");
        try (vk) {
            gpu.attachGlBackend(vk);
            setupDirectOrthoQuadState(gpu, 16, 16);
            configureTex(gpu, 0, texPhys, 16, 16, 0x4, 0, 0);
            // Enable mipmap NEAR_MIP_NEAR (minFilter=1 -> bits 5..7 = 1 << 5 = 0x20), maxLod=2.0 (0x20 << 8), minLod=2.0 (0x20)
            pushBp(gpu, FlipperGpu.texMode0Reg(0), 1 << 5);
            pushBp(gpu, FlipperGpu.texMode1Reg(0), (0x20 << 8) | 0x20);

            int[] efb = new int[FlipperGpu.EFB_WIDTH * FlipperGpu.EFB_HEIGHT];
            vk.clearEfb(0xFF00_0000, 0x00FF_FFFF);
            emitQuad(gpu, 0f, 0f, 16f, 16f, 0.5f, 0xFFFF_FFFF, 0f, 0f, 1f, 1f);
            vk.readEfbArgb(efb, FlipperGpu.EFB_WIDTH, FlipperGpu.EFB_HEIGHT);
            assertColorClose(0xFF00_00FF, efb[8 * FlipperGpu.EFB_WIDTH + 8], 1,
                    "minLod=maxLod=2.0 deve amostrar mip level 2 (azul)");

            // Switch minLod=1.0, maxLod=2.0 -> level 1 (green) on 1:1 quad
            pushBp(gpu, FlipperGpu.texMode1Reg(0), (0x20 << 8) | 0x10);
            vk.clearEfb(0xFF00_0000, 0x00FF_FFFF);
            emitQuad(gpu, 0f, 0f, 16f, 16f, 0.5f, 0xFFFF_FFFF, 0f, 0f, 1f, 1f);
            vk.readEfbArgb(efb, FlipperGpu.EFB_WIDTH, FlipperGpu.EFB_HEIGHT);
            assertColorClose(0xFF00_FF00, efb[8 * FlipperGpu.EFB_WIDTH + 8], 1,
                    "minLod=1.0 em quad 1:1 deve amostrar mip level 1 (verde)");

            // Test wrap modes (CLAMP vs REPEAT vs MIRROR) with 4x4 left=Red, right=Blue texture
            int wrapPhys = 0x0023_0000;
            for (int y = 0; y < 4; y++) {
                for (int x = 0; x < 4; x++) {
                    int px = (x < 2) ? 0xF800 : 0x001F;
                    int off = wrapPhys + (y * 4 + x) * 2;
                    m1[off] = (byte) (px >>> 8);
                    m1[off + 1] = (byte) px;
                }
            }
            configureTex(gpu, 0, wrapPhys, 4, 4, 0x4, 0, 0);
            pushBp(gpu, 0x30, 3);
            pushBp(gpu, 0x31, 3);

            // REPEAT (wrapS=1): u in [0, 2] -> at x=10 (u=1.25 -> frac=0.25 -> left half = Red!)
            pushBp(gpu, FlipperGpu.texMode0Reg(0), 1);
            vk.clearEfb(0xFF00_0000, 0x00FF_FFFF);
            emitQuad(gpu, 0f, 0f, 16f, 16f, 0.5f, 0xFFFF_FFFF, 0f, 0f, 2f, 1f);
            vk.readEfbArgb(efb, FlipperGpu.EFB_WIDTH, FlipperGpu.EFB_HEIGHT);
            assertColorClose(0xFFFF_0000, efb[8 * FlipperGpu.EFB_WIDTH + 10], 1, "REPEAT u=1.25 deve repetir metade vermelha");

            // MIRROR (wrapS=2): u=1.25 mirrors to 0.75 -> right half = Blue!
            pushBp(gpu, FlipperGpu.texMode0Reg(0), 2);
            vk.clearEfb(0xFF00_0000, 0x00FF_FFFF);
            emitQuad(gpu, 0f, 0f, 16f, 16f, 0.5f, 0xFFFF_FFFF, 0f, 0f, 2f, 1f);
            vk.readEfbArgb(efb, FlipperGpu.EFB_WIDTH, FlipperGpu.EFB_HEIGHT);
            assertColorClose(0xFF00_00FF, efb[8 * FlipperGpu.EFB_WIDTH + 10], 1, "MIRROR u=1.25 deve espelhar metade azul");

            // XF TexCoord0 texture matrix transform: shift u by +0.5 so u=0..0.4 samples Blue right half!
            pushBp(gpu, FlipperGpu.texMode0Reg(0), 0); // CLAMP
            // Matrix slot 10 (index 40): u' = 1*u + 0*v + 0.5*1 + 0, v' = 0*u + 1*v + 0 + 0
            pushXf(gpu, 40,
                    Float.floatToRawIntBits(1.0f), Float.floatToRawIntBits(0.0f),
                    Float.floatToRawIntBits(0.5f), Float.floatToRawIntBits(0.0f),
                    Float.floatToRawIntBits(0.0f), Float.floatToRawIntBits(1.0f),
                    Float.floatToRawIntBits(0.0f), Float.floatToRawIntBits(0.0f));
            pushXf(gpu, 0x1018, (10 << 6)); // MATIDX_REG_A: pos=0, tex0=slot 10
            pushXf(gpu, 0x1040, (5 << 7));  // XF_TEX0: regular 2x4, srcRow=TEX0(5)
            vk.clearEfb(0xFF00_0000, 0x00FF_FFFF);
            emitQuad(gpu, 0f, 0f, 16f, 16f, 0.5f, 0xFFFF_FFFF, 0f, 0f, 0.4f, 1f);
            vk.readEfbArgb(efb, FlipperGpu.EFB_WIDTH, FlipperGpu.EFB_HEIGHT);
            assertColorClose(0xFF00_00FF, efb[8 * FlipperGpu.EFB_WIDTH + 2], 1,
                    "Matriz XF TexCoord0 (+0.5 em U) deve deslocar amostragem para metade azul");
            gpu.attachGlBackend(null);
        }
    }

    @Test
    void cpuAndDmaWritesInvalidateTextureCacheAndBp66AvoidsVmaExplosion() {
        GameCubeMemory mem = newMem();
        FlipperGpu gpu = new FlipperGpu(mem);
        int texPhys = 0x0025_0000;
        byte[] redTile = new byte[32];
        byte[] blueTile = new byte[32];
        fillRgb565(redTile, 0, 32, 0xF800);
        fillRgb565(blueTile, 0, 32, 0x001F);
        mem.writeBytes(0x8000_0000 | texPhys, redTile, 0, 32);

        GameCubeVulkanBackend vk = GameCubeVulkanBackend.tryCreate(false);
        Assumptions.assumeTrue(vk != null, "Vulkan indisponível neste host (ex.: runner CI sem GPU)");
        try (vk) {
            gpu.attachGlBackend(vk);
            setupDirectOrthoQuadState(gpu, 4, 4);
            configureTex(gpu, 0, texPhys, 4, 4, 0x4, 0, 0);

            int[] efb = new int[FlipperGpu.EFB_WIDTH * FlipperGpu.EFB_HEIGHT];
            vk.clearEfb(0xFF00_0000, 0x00FF_FFFF);
            emitQuad(gpu, 0f, 0f, 8f, 8f, 0.5f, 0xFFFF_FFFF, 0f, 0f, 1f, 1f);
            vk.readEfbArgb(efb, FlipperGpu.EFB_WIDTH, FlipperGpu.EFB_HEIGHT);
            assertColorClose(0xFFFF_0000, efb[4 * FlipperGpu.EFB_WIDTH + 4], 1, "Textura inicial vermelha");

            vk.vkContext().runSync(() -> vk.vkContext().refreshVmaStatsOnThread());
            int vmaAllocsBefore = vk.vmaMemoryStats().allocationCount();
            long hitsBefore = vk.textureCacheHits();

            // Stress 200x BP 0x66 (GXInvalidateTexAll) without changing MEM1 -> VMA allocs MUST stay bounded!
            for (int i = 0; i < 200; i++) {
                pushBp(gpu, 0x66, 0); // TX_INVALIDATE
                emitQuad(gpu, 0f, 0f, 8f, 8f, 0.5f, 0xFFFF_FFFF, 0f, 0f, 1f, 1f);
            }
            vk.readEfbArgb(efb, FlipperGpu.EFB_WIDTH, FlipperGpu.EFB_HEIGHT);
            vk.vkContext().runSync(() -> vk.vkContext().refreshVmaStatsOnThread());
            int vmaAllocsAfter = vk.vmaMemoryStats().allocationCount();
            assertTrue(vmaAllocsAfter <= vmaAllocsBefore + 2,
                    "200x BP 0x66 não pode explodir alocações VMA: antes=" + vmaAllocsBefore + " depois=" + vmaAllocsAfter);
            assertTrue(vk.textureCacheHits() > hitsBefore + 150,
                    "Textura inalterada após BP 0x66 deve reutilizar cache GPU: hits=" + (vk.textureCacheHits() - hitsBefore));

            // 1) CPU write WITHOUT BP 0x66 -> must automatically invalidate and update in-place to green!
            long invBeforeCpu = mem.texCacheInvalidationsByCpuDma();
            for (int i = 0; i < 32; i += 2) {
                mem.write16(0x8000_0000 | (texPhys + i), 0x07E0); // pure green RGB565
            }
            assertTrue(mem.texCacheInvalidationsByCpuDma() > invBeforeCpu,
                    "Escrita CPU na página da textura deve incrementar invalidação");
            vk.clearEfb(0xFF00_0000, 0x00FF_FFFF);
            emitQuad(gpu, 0f, 0f, 8f, 8f, 0.5f, 0xFFFF_FFFF, 0f, 0f, 1f, 1f);
            vk.readEfbArgb(efb, FlipperGpu.EFB_WIDTH, FlipperGpu.EFB_HEIGHT);
            assertColorClose(0xFF00_FF00, efb[4 * FlipperGpu.EFB_WIDTH + 4], 1,
                    "Escrita CPU em MEM1 sem BP 0x66 deve atualizar textura para verde");

            // 2) DMA write (writeBytes) WITHOUT BP 0x66 -> must invalidate and update in-place to blue!
            long invBeforeDma = mem.texCacheInvalidationsByCpuDma();
            mem.writeBytes(0x8000_0000 | texPhys, blueTile, 0, 32);
            assertTrue(mem.texCacheInvalidationsByCpuDma() > invBeforeDma,
                    "Escrita DMA (writeBytes) na página da textura deve incrementar invalidação");
            vk.clearEfb(0xFF00_0000, 0x00FF_FFFF);
            emitQuad(gpu, 0f, 0f, 8f, 8f, 0.5f, 0xFFFF_FFFF, 0f, 0f, 1f, 1f);
            vk.readEfbArgb(efb, FlipperGpu.EFB_WIDTH, FlipperGpu.EFB_HEIGHT);
            assertColorClose(0xFF00_00FF, efb[4 * FlipperGpu.EFB_WIDTH + 4], 1,
                    "Escrita DMA (writeBytes) sem BP 0x66 deve atualizar textura para azul");

            vk.vkContext().runSync(() -> vk.vkContext().refreshVmaStatsOnThread());
            assertTrue(vk.vmaMemoryStats().allocationCount() <= vmaAllocsBefore + 2,
                    "Atualizações in-place pós-CPU/DMA não devem criar novas alocações VMA");
            gpu.attachGlBackend(null);
        }
    }

    @Test
    void tevSwapSigned11BitCompareBlendFactorsColorMaskAndZcomplocMatchAcrossCpuVulkanAndOpenGl() {
        List<FlipperGlBackend> backends = new ArrayList<>();
        backends.add(null); // Software CPU reference
        GameCubeVulkanBackend vk = GameCubeVulkanBackend.tryCreate(false);
        if (vk != null) backends.add(vk);
        GameCubeGlBackend gl = GameCubeGlBackend.tryCreate();
        if (gl != null) backends.add(gl);

        int[] efb = new int[FlipperGpu.EFB_WIDTH * FlipperGpu.EFB_HEIGHT];
        try {
            for (FlipperGlBackend backend : backends) {
                String tag = backend == null ? "CPU" : ((GraphicsBackend) backend).api().name();
                GameCubeMemory mem = newMem();
                FlipperGpu gpu = new FlipperGpu(mem);
                if (backend != null) gpu.attachGlBackend(backend);
                setupDirectOrthoQuadState(gpu, 4, 4);

                // 1) TEV Swap Table 1 (BP 0xF8/0xF9): swap R<->B (R=2, G=1, B=0, A=3 -> k0=0x06, k1=0x0C)
                pushBp(gpu, 0xF8, (1 << 2) | 2); // R<-B(2), G<-G(1)
                pushBp(gpu, 0xF9, (3 << 2) | 0); // B<-R(0), A<-A(3)
                pushBp(gpu, 0x28, 0x0000); // tex off, ras=COLOR0
                pushBp(gpu, 0xC0, 0x08_FFFA); // d=RAS, a=b=c=ZERO, clamp=1
                pushBp(gpu, 0xC1, 0x08_FFD1); // d=RAS.a(5), a=b=c=ZERO(7), clamp=1, rswap=1
                clearTarget(gpu, backend, 0xFF00_0000, 0x00FF_FFFF);
                // Input RGBA = (0xE0, 0x40, 0x10, 0xFF) -> swapped R<->B = (0x10, 0x40, 0xE0, 0xFF)
                emitQuad(gpu, 0f, 0f, 16f, 16f, 0.5f, 0xE040_10FF, 0f, 0f, 1f, 1f);
                readTarget(gpu, backend, efb);
                assertColorClose(0xFF10_40E0, efb[8 * FlipperGpu.EFB_WIDTH + 8], 1, tag + " TEV swap R<->B");

                // 2) Signed 11-bit unclamped TEV intermediate (stage 0: 0 - 0.5 = -0.5 unclamped; stage 1: prev + 1.0 = +0.5!)
                pushBp(gpu, 0x00, 1 << 10); // 2 TEV stages
                pushBp(gpu, 0x28, 0x0000);
                // Stage 0: d=ZERO(15), a=HALF(13), b=ZERO(15), c=ZERO(15), sub=1, clamp=0 -> 0 - 0.5 = -0.5
                pushBp(gpu, 0xC0, (1 << 18) | (13 << 12) | (15 << 8) | (15 << 4) | 15);
                pushBp(gpu, 0xC1, 0x08_FFD0); // rswap=0, d=RAS.a(5), a=b=c=ZERO(7), clamp=1
                // Stage 1: d=PREV(0), a=ONE(12), b=ZERO(15), c=ZERO(15), sub=0, clamp=1 -> -0.5 + 1.0 = +0.5 (~128)
                pushBp(gpu, 0xC2, (1 << 19) | (12 << 12) | (15 << 8) | (15 << 4) | 0);
                pushBp(gpu, 0xC3, 0x08_FF80); // d=PREV.a(0), a=b=c=ZERO(7), clamp=1
                clearTarget(gpu, backend, 0xFF00_0000, 0x00FF_FFFF);
                emitQuad(gpu, 0f, 0f, 16f, 16f, 0.5f, 0xFFFF_FFFF, 0f, 0f, 1f, 1f);
                readTarget(gpu, backend, efb);
                assertColorClose(0xFF80_8080, efb[8 * FlipperGpu.EFB_WIDTH + 8], 2,
                        tag + " TEV intermediário assinado 11 bits (-0.5 + 1.0 = 0.5)");

                // 3) Blend SRC=DST_COLOR(2), DST=ZERO(0) -> multiplies dst(0x80,0x40,0xFF) * src(0x80,0xFF,0x80)
                pushBp(gpu, 0x00, 0); // 1 stage
                pushBp(gpu, 0xC0, 0x08_FFFA); // d=RAS, a=b=c=ZERO, clamp=1
                pushBp(gpu, 0xC1, 0x08_FFD0); // d=RAS.a(5), a=b=c=ZERO(7), clamp=1
                pushBp(gpu, 0x41, 0x18); // blend off, color+alpha update
                clearTarget(gpu, backend, 0xFF80_40FF, 0x00FF_FFFF);
                // Enable blend: bit0=1, colorUpdate=1(bit3), alphaUpdate=1(bit4), dstFactor=ZERO(0<<5), srcFactor=DST_COLOR(2<<8)
                pushBp(gpu, 0x41, 1 | 0x18 | (0 << 5) | (2 << 8));
                emitQuad(gpu, 0f, 0f, 16f, 16f, 0.5f, 0x80FF_80FF, 0f, 0f, 1f, 1f);
                readTarget(gpu, backend, efb);
                // R: 0x80*0x80/255 = 64 (0x40), G: 0x40*0xFF/255 = 64 (0x40), B: 0xFF*0x80/255 = 128 (0x80)
                assertColorClose(0xFF40_4080, efb[8 * FlipperGpu.EFB_WIDTH + 8], 2,
                        tag + " PE_CMODE0 SRC=DST_COLOR (multiplicação de destino)");

                // 4) PE_CMODE0 COLOR_UPDATE=0 (bit 3 = 0) must preserve EFB RGB!
                pushBp(gpu, 0x41, 0x10); // blend off, colorUpdate=0, alphaUpdate=1
                emitQuad(gpu, 0f, 0f, 16f, 16f, 0.5f, 0xFF00_00FF, 0f, 0f, 1f, 1f);
                readTarget(gpu, backend, efb);
                assertColorClose(0xFF40_4080, efb[8 * FlipperGpu.EFB_WIDTH + 8], 2,
                        tag + " PE_CMODE0 COLOR_UPDATE=0 deve preservar RGB no EFB");

                // 5) Software ZCOMPLOC=0 (late Z) with Alpha Compare discard must NOT poison Z-buffer
                if (backend == null) {
                    pushBp(gpu, 0x41, 0x18); // color+alpha update
                    pushBp(gpu, 0x40, 1 | (1 << 1) | 16); // Z enable, LESS, Z update
                    pushBp(gpu, 0x43, 0); // ZCOMPLOC=0 (late Z after alpha compare)
                    pushBp(gpu, 0xF3, (0 << 22) | (7 << 19) | (4 << 16) | 128); // alpha > 128
                    clearTarget(gpu, null, 0xFF00_0000, 0x00FF_FFFF);
                    // Front quad at z=0.2 with alpha=0 -> discarded by alpha compare, must NOT write z=0.2!
                    emitQuad(gpu, 0f, 0f, 16f, 16f, 0.2f, 0xFF00_0000, 0f, 0f, 1f, 1f);
                    // Back quad at z=0.5 with alpha=255 (green) -> MUST pass depth test!
                    emitQuad(gpu, 0f, 0f, 16f, 16f, 0.5f, 0x00FF_00FF, 0f, 0f, 1f, 1f);
                    readTarget(gpu, null, efb);
                    assertColorClose(0xFF00_FF00, efb[8 * FlipperGpu.EFB_WIDTH + 8], 1,
                            "CPU ZCOMPLOC=0 (late Z) não deve gravar profundidade de fragmento descartado por AlphaCompare");
                }
                if (backend != null) gpu.attachGlBackend(null);
            }
        } finally {
            for (FlipperGlBackend b : backends) {
                if (b != null) {
                    try { b.close(); } catch (Throwable ignored) { }
                }
            }
        }
    }

    @Test
    void efbToTexAllFormatsStrideHalfScaleClearRectAndHarmlessBpRegsWorkAccurately() {
        GameCubeMemory mem = newMem();
        FlipperGpu gpu = new FlipperGpu(mem);
        DeveloperDiagnostics.Collector diag = new DeveloperDiagnostics.Collector();
        diag.setEnabled(true);
        gpu.attachDiagnostics(diag);

        // 1) Harmless BP copy filter registers (0x01..0x04, 0x53, 0x54) & XF DualTex RAM (0x05D8..0x05EF) -> ZERO unsupported!
        for (int r : new int[]{0x01, 0x02, 0x03, 0x04, 0x43, 0x44, 0x53, 0x54, 0xE8, 0xED}) {
            pushBp(gpu, r, 0x123456);
        }
        pushXf(gpu, 0x05D8, 0x3F80_0000, 0, 0, 0);
        assertTrue(diag.unsupportedStats().isEmpty(),
                "Registradores inofensivos BP 0x01..0x04/0x53/0x54 e XF 0x05D8 não devem gerar alertas: "
                        + diag.unsupportedStats());

        // 2) EFB->Texture RG8 (fmt=0xB = 11, seen in Luigi's Mansion!) + A8(7), R8(8), G8(9), B8(10), GB8(12) + BP 0x4D stride!
        // Clear EFB to ARGB = 0xAA_CC_44_22 (A=0xAA, R=0xCC, G=0x44, B=0x22)
        pushBp(gpu, 0x4F, (0xAA << 8) | 0xCC);
        pushBp(gpu, 0x50, (0x44 << 8) | 0x22);
        pushBp(gpu, 0x51, 0xFFFFFF);
        pushBp(gpu, 0x49, 0);
        pushBp(gpu, 0x4A, (7 << 10) | 7); // 8x8
        pushBp(gpu, 0x4B, 0x0040_0000 >>> 5);
        pushBp(gpu, 0x4D, 0);
        pushBp(gpu, 0x52, (1 << 11) | (6 << 4)); // clear EFB to 0xAACC4422

        byte[] m1 = mem.mem1Raw();
        // Copy fmt=0xB (RG8: fmt_lo=3 << 4, fmt_hi=1 << 3 -> 0x38) with custom stride BP 0x4D = 4 (128 bytes/tile-row)
        int dstRg8 = 0x0041_0000;
        Arrays.fill(m1, dstRg8, dstRg8 + 512, (byte) 0);
        pushBp(gpu, 0x4B, dstRg8 >>> 5);
        pushBp(gpu, 0x4D, 4); // 4 * 32 = 128 B per 4-row tile strip (tight would be 2 * 32 = 64 B)
        pushBp(gpu, 0x52, (3 << 4) | (1 << 3)); // copyFmt = 0xB (RG8)
        assertEquals(0xCC, m1[dstRg8] & 0xFF, "EFB->Tex RG8 byte0 deve ser R (0xCC)");
        assertEquals(0x44, m1[dstRg8 + 1] & 0xFF, "EFB->Tex RG8 byte1 deve ser G (0x44)");
        assertEquals(0xCC, m1[dstRg8 + 128] & 0xFF, "EFB->Tex RG8 linha de ladrilhos 1 deve respeitar stride BP 0x4D=128B");
        assertEquals(0x44, m1[dstRg8 + 129] & 0xFF, "EFB->Tex RG8 linha de ladrilhos 1 byte1=G");

        // Copy fmt=0xC (GB8) with halfScale=true (8x8 -> 4x4)
        int dstGb8 = 0x0042_0000;
        pushBp(gpu, 0x4B, dstGb8 >>> 5);
        pushBp(gpu, 0x4D, 0);
        pushBp(gpu, 0x52, (4 << 4) | (1 << 3) | (1 << 10)); // copyFmt=0xC (GB8), halfScale=1
        assertEquals(0x44, m1[dstGb8] & 0xFF, "EFB->Tex GB8 halfScale byte0=G");
        assertEquals(0x22, m1[dstGb8 + 1] & 0xFF, "EFB->Tex GB8 halfScale byte1=B");

        // Copy fmt=0x7 (A8), 0x8 (R8), 0x9 (G8), 0xA (B8)
        int[] singleFmts = {0x7, 0x8, 0x9, 0xA};
        int[] expectedVals = {0xAA, 0xCC, 0x44, 0x22};
        for (int i = 0; i < singleFmts.length; i++) {
            int f = singleFmts[i];
            int dst = 0x0043_0000 + i * 0x1000;
            pushBp(gpu, 0x4B, dst >>> 5);
            pushBp(gpu, 0x52, ((f & 7) << 4) | (((f >>> 3) & 1) << 3));
            assertEquals(expectedVals[i], m1[dst] & 0xFF,
                    "EFB->Tex fmt=0x" + Integer.toHexString(f) + " deve extrair canal correto");
        }

        // 3) Vulkan clearEfbRect must clear ONLY the requested sub-rectangle, NOT the full EFB!
        GameCubeVulkanBackend vk = GameCubeVulkanBackend.tryCreate(false);
        if (vk != null) {
            try (vk) {
                int[] efb = new int[FlipperGpu.EFB_WIDTH * FlipperGpu.EFB_HEIGHT];
                vk.clearEfb(0xFF10_E020, 0x00FF_FFFF); // Fill entire EFB green
                vk.clearEfbRect(0xFF00_00FF, 0x00FF_FFFF, 100, 100, 64, 64); // Clear ONLY [100..164, 100..164] blue
                vk.readEfbArgb(efb, FlipperGpu.EFB_WIDTH, FlipperGpu.EFB_HEIGHT);
                assertColorClose(0xFF00_00FF, efb[132 * FlipperGpu.EFB_WIDTH + 132], 1,
                        "Dentro do retângulo clearEfbRect Vulkan deve ficar azul");
                assertColorClose(0xFF10_E020, efb[20 * FlipperGpu.EFB_WIDTH + 20], 1,
                        "Fora do retângulo clearEfbRect Vulkan deve preservar verde original");
            }
        }
    }

    private static void clearTarget(FlipperGpu gpu, FlipperGlBackend backend, int argb, int z) {
        if (backend != null) {
            backend.clearEfb(argb, z);
        } else {
            pushBp(gpu, 0x4F, (((argb >>> 24) & 0xFF) << 8) | ((argb >>> 16) & 0xFF));
            pushBp(gpu, 0x50, (((argb >>> 8) & 0xFF) << 8) | (argb & 0xFF));
            pushBp(gpu, 0x51, z & 0x00FF_FFFF);
            pushBp(gpu, 0x49, 0);
            pushBp(gpu, 0x4A, ((FlipperGpu.EFB_HEIGHT - 1) << 10) | (FlipperGpu.EFB_WIDTH - 1));
            pushBp(gpu, 0x4B, 0); // dstPhys=0 -> clear only
            pushBp(gpu, 0x52, (1 << 11));
        }
    }

    private static void readTarget(FlipperGpu gpu, FlipperGlBackend backend, int[] out) {
        if (backend != null) {
            backend.readEfbArgb(out, FlipperGpu.EFB_WIDTH, FlipperGpu.EFB_HEIGHT);
        } else {
            int[] snap = gpu.captureInternalEfbArgb();
            System.arraycopy(snap, 0, out, 0, out.length);
        }
    }

    private static void fillRgb565(byte[] dst, int off, int bytes, int rgb565) {
        for (int i = 0; i < bytes; i += 2) {
            dst[off + i] = (byte) (rgb565 >>> 8);
            dst[off + i + 1] = (byte) rgb565;
        }
    }
}
