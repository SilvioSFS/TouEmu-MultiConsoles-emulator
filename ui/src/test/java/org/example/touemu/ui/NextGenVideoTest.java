package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.GraphicsQuality;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gamecube.FlipperGpu;
import org.example.touemu.gamecube.GameCubeConsole;
import org.example.touemu.gamecube.GameCubeMemory;
import org.example.touemu.n3ds.N3dsConsole;
import org.example.touemu.n3ds.N3dsMemory;
import org.example.touemu.n3ds.Pica200Gpu;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class NextGenVideoTest {
    @TempDir Path temp;

    @Test
    void pica200ExecutesGspCommandListTexturedMortonTriangleAndStereo3D() throws Exception {
        // Minimal valid .3dsx that exits immediately so we can drive PICA200 directly via GSP + memory
        byte[] dsx = buildMinimal3dsx(new int[]{0xEF00_0003}); // SVC 0x03 ExitProcess
        RomImage rom = RomLoader.load(Files.write(temp.resolve("pica_test.3dsx"), dsx));

        try (var console = new N3dsConsole(rom, temp.resolve("no-bios"))) {
            N3dsMemory mem = console.memory();
            Pica200Gpu gpu = console.gpu();

            // 1) Allocate render target (64x64 BGR8), 8x8 Morton RGB8 texture, vertex buffer and PICA200 cmdList
            int fbAddr = 0x1400_0000;
            int texAddr = 0x1404_0000;
            int vboAddr = 0x1405_0000;
            int cmdAddr = 0x1406_0000;

            // Fill 8x8 Morton RGB8 texture (64 pixels * 3 bytes = 192 bytes) with pure Green (B=0, G=255, R=0)
            for (int i = 0; i < 64; i++) {
                mem.write8(texAddr + i * 3 + 0, 0x00);
                mem.write8(texAddr + i * 3 + 1, 0xFF);
                mem.write8(texAddr + i * 3 + 2, 0x00);
            }

            // 3 vertices (pos 3f, color 4f, uv 2f -> stride 36 bytes) covering full NDC [-1, 1]
            float[][] verts = {
                    {-1.0f, -1.0f, 0.0f, 1.0f, 1.0f, 1.0f, 1.0f, 0.0f, 0.0f},
                    { 1.0f, -1.0f, 0.0f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 0.0f},
                    { 0.0f,  1.0f, 0.0f, 1.0f, 1.0f, 1.0f, 1.0f, 0.5f, 1.0f}
            };
            for (int v = 0; v < 3; v++) {
                for (int f = 0; f < 9; f++) {
                    mem.write32(vboAddr + v * 36 + f * 4, Float.floatToRawIntBits(verts[v][f]));
                }
            }

            // Build PICA200 command list pairs (param, header = regId | (0xF << 16))
            int[] picaCmds = {
                    // FB_DIM (0x11E): width=64, height-1=63
                    64 | (63 << 12), 0x000F_011E,
                    // COLOR_FORMAT (0x117): BGR8 (fmt=1 << 16)
                    1 << 16, 0x000F_0117,
                    // COLOR_LOC (0x11D): phys >> 3
                    fbAddr >>> 3, 0x000F_011D,
                    // Viewport 64x64 (halfW=32, halfH=32)
                    Pica200Gpu.encodeFloat24(32.0f), 0x000F_0041,
                    Pica200Gpu.encodeFloat24(32.0f), 0x000F_0043,
                    0, 0x000F_0068,
                    // TEXUNIT0 enable + 8x8 RGB8
                    1, 0x000F_0080,
                    (8 << 16) | 8, 0x000F_0082,
                    texAddr >>> 3, 0x000F_0085,
                    1, 0x000F_008E,
                    // TEV0: src0=PRIMARY(0), src1=TEX0(3), op=MODULATE(1)
                    (3 << 4), 0x000F_00C0,
                    1, 0x000F_00C2,
                    // Vertex buffer base + formats (attr0=3f, attr1=4f, attr2=2f -> 0xB, 0xF, 0x7)
                    vboAddr >>> 3, 0x000F_0200,
                    (0x0B) | (0x0F << 4) | (0x07 << 8), 0x000F_0201,
                    0, 0x000F_0203,
                    (36 << 16) | (3 << 28), 0x000F_0205,
                    3, 0x000F_0228,
                    0, 0x000F_022A,
                    // Trigger DRAW_ARRAYS
                    1, 0x000F_022E
            };
            for (int i = 0; i < picaCmds.length; i++) {
                mem.write32(cmdAddr + i * 4, picaCmds[i]);
            }

            // Enqueue GSP SubmitCmdList packet into GSP shared memory queue 0 and process
            int queueBase = N3dsMemory.GSP_SHARED_MEM + 0x800;
            mem.write32(queueBase, 1 << 8); // index=0, count=1
            mem.write32(queueBase + 0x20, 0x01); // SubmitCmdList
            mem.write32(queueBase + 0x24, cmdAddr);
            mem.write32(queueBase + 0x28, picaCmds.length * 4);
            gpu.processGspCommandQueue(N3dsMemory.GSP_SHARED_MEM, 0);

            assertEquals(1, gpu.cmdListsProcessed());
            assertEquals(1, gpu.drawCallCount());
            assertEquals(1, gpu.trianglesDrawn());
            // Center pixel (32, 16) inside triangle should be pure green (BGR = 0, 255, 0)
            int centerOff = fbAddr + (16 * 64 + 32) * 3;
            assertEquals(0, mem.read8(centerOff));
            assertEquals(255, mem.read8(centerOff + 1));
            assertEquals(0, mem.read8(centerOff + 2));

            // 2) Test Dual Screens + Stereoscopic 3D modes (OFF, ANAGLYPH, SIDE_BY_SIDE)
            int leftTop = 0x1410_0000;
            int rightTop = 0x1418_0000;
            int botFb = 0x1420_0000;
            int stride = 240 * 3;
            // Paint left eye red (BGR: 0,0,255), right eye cyan (BGR: 255,255,0), bottom blue (BGR: 255,0,0)
            paintSolidBgr8(mem, leftTop, 400, 240, 255, 0, 0);
            paintSolidBgr8(mem, rightTop, 400, 240, 0, 255, 255);
            paintSolidBgr8(mem, botFb, 320, 240, 0, 0, 255);

            int[] out = new int[N3dsConsole.WIDTH * N3dsConsole.HEIGHT];
            console.setStereo3DMode(Pica200Gpu.Stereo3DMode.OFF);
            assertEquals(0.0f, Float.intBitsToFloat(mem.read32(N3dsMemory.SHARED_PAGE + 0x80)), 1e-5f);
            gpu.presentScreens(out, N3dsConsole.WIDTH, leftTop, rightTop, stride, 1, botFb, stride, 1);
            assertEquals(0xFFFF0000, out[10 * 400 + 50], "OFF top screen should show left-eye red");
            assertEquals(0xFF0000FF, out[260 * 400 + 100], "Bottom screen should show blue");

            console.setStereo3DMode(Pica200Gpu.Stereo3DMode.ANAGLYPH);
            assertEquals(1.0f, Float.intBitsToFloat(mem.read32(N3dsMemory.SHARED_PAGE + 0x80)), 1e-5f);
            gpu.presentScreens(out, N3dsConsole.WIDTH, leftTop, rightTop, stride, 1, botFb, stride, 1);
            assertEquals(0xFFFFFFFF, out[10 * 400 + 50], "ANAGLYPH combines left R (255) + right GB (255,255)");
            assertEquals(0xFF0000FF, out[260 * 400 + 100], "Bottom screen unaffected by 3D anaglyph");

            console.setStereo3DMode(Pica200Gpu.Stereo3DMode.SIDE_BY_SIDE);
            gpu.presentScreens(out, N3dsConsole.WIDTH, leftTop, rightTop, stride, 1, botFb, stride, 1);
            assertEquals(0xFFFF0000, out[10 * 400 + 50], "SBS left half shows left-eye red");
            assertEquals(0xFF00FFFF, out[10 * 400 + 250], "SBS right half shows right-eye cyan");
            assertEquals(0xFF0000FF, out[260 * 400 + 100], "Bottom screen unaffected by 3D SBS");
        }
    }

    @Test
    void flipperExecutesGxFifoTevTexturedTriangleAndCopiesEfbToXfb() throws Exception {
        // Minimal valid .dol (infinite spin) so we can drive Flipper via real 0xCC008000 GX FIFO writes
        byte[] dol = buildDol(0x8000_3100, new int[]{0x4800_0000});
        RomImage rom = RomLoader.load(Files.write(temp.resolve("flipper_test.dol"), dol));

        try (var console = new GameCubeConsole(rom, temp.resolve("no-bios"))) {
            GameCubeMemory mem = console.memory();
            FlipperGpu gpu = console.gpu();

            // 1) Upload 4x4 Flipper tiled RGB565 texture (pure green = 0x07E0) at physical 0x00200000
            int texPhys = 0x0020_0000;
            for (int i = 0; i < 16; i++) {
                mem.write16(0x8000_0000 | (texPhys + i * 2), 0x07E0);
            }

            // 2) Configure CP VCD/VAT for direct 3D float pos + RGBA8 color0 + 2D float tex0
            gxLoadCp(mem, 0x50, (1 << 9) | (1 << 13));       // VCD_LO: POS=DIRECT, COL0=DIRECT
            gxLoadCp(mem, 0x60, 1);                           // VCD_HI: TEX0=DIRECT
            gxLoadCp(mem, 0x70, 1 | (4 << 1) | (5 << 14) | (1 << 21) | (4 << 22)); // VAT0_A: 3f pos, RGBA8, 2f uv

            // 3) Configure BP texture TX0 (4x4 RGB565), TEV0 (TEXC * RASC), EFB copy to XFB 0x00100000
            gxLoadBp(mem, 0x88, (3) | (3 << 10) | (4 << 20)); // TX0_IMAGE0: w=4, h=4, fmt=RGB565(4)
            gxLoadBp(mem, 0x94, texPhys >>> 5);               // TX0_IMAGE3: base >> 5
            gxLoadBp(mem, 0x28, 0x40);                        // RAS1_TREF0: enable texmap 0
            gxLoadBp(mem, 0xF6, 0);                           // GEN_MODE: 1 TEV stage (0+1)
            // TEV_COLOR_ENV_0: A=ZERO(15), B=TEXC(8), C=RASC(10), D=ZERO(15), clamp=1
            int tev0 = (15 << 12) | (8 << 8) | (10 << 4) | 15 | (1 << 19);
            gxLoadBp(mem, 0xC0, tev0);

            // 4) Emit GX_DRAW_TRIANGLES (0x90 | vat=0, 3 vertices) covering screen center
            mem.write8(0xCC00_8000, 0x90);
            mem.write16(0xCC00_8000, 3);
            pushGxVertex(mem, -0.8f, -0.8f, 0.0f, 0xFFFF_FFFF, 0.0f, 0.0f);
            pushGxVertex(mem,  0.8f, -0.8f, 0.0f, 0xFFFF_FFFF, 1.0f, 0.0f);
            pushGxVertex(mem,  0.0f,  0.8f, 0.0f, 0xFFFF_FFFF, 0.5f, 1.0f);

            assertEquals(1, gpu.drawCallCount());
            assertEquals(1, gpu.trianglesDrawn());
            int efbCenter = gpu.efbPixel(320, 240);
            assertTrue(((efbCenter >>> 8) & 0xFF) > 240 && ((efbCenter >>> 16) & 0xFF) < 10,
                    "EFB center should be green from TEV(TEXC * RASC), got 0x" + Integer.toHexString(efbCenter));

            // 5) Trigger BP 0x52 EFB -> XFB copy to physical 0x00100000 and set VI_TFBL
            int xfbPhys = 0x0010_0000;
            gxLoadBp(mem, 0x49, 0);                           // EFB_SRC_TOP_LEFT = (0,0)
            gxLoadBp(mem, 0x4A, (639) | (479 << 10));         // EFB_SRC_WH = 640x480
            gxLoadBp(mem, 0x4B, xfbPhys >>> 5);               // XFB_DEST_ADDR >> 5
            gxLoadBp(mem, 0x4D, (640 * 2) / 32);              // XFB_STRIDE in 32-byte units
            gxLoadBp(mem, 0x52, 1 << 14);                     // COPY_EXECUTE (copyToXfb=1)
            assertEquals(1, gpu.efbCopies());

            mem.write32(0xCC00_201C, xfbPhys);                // VI_TFBL
            console.runFrame();
            int[] out = new int[GameCubeConsole.WIDTH * GameCubeConsole.HEIGHT];
            console.copyArgbTo(out);
            int px = out[240 * GameCubeConsole.WIDTH + 320];
            int r = (px >>> 16) & 0xFF, g = (px >>> 8) & 0xFF, b = px & 0xFF;
            assertTrue(g > 200 && r < 40 && b < 40,
                    "XFB presented center pixel should be green, got RGB=" + r + "," + g + "," + b);

            // 6) Verify Parte 2 graphics quality stays disabled while experimental
            assertFalse(GraphicsQuality.policyFor(ConsoleType.GAMECUBE).enabled());
            assertFalse(GraphicsQuality.policyFor(ConsoleType.N3DS).enabled());
        }
    }

    private static void gxLoadCp(GameCubeMemory mem, int reg, int val) {
        mem.write8(0xCC00_8000, 0x08);
        mem.write8(0xCC00_8000, reg);
        mem.write32(0xCC00_8000, val);
    }

    private static void gxLoadBp(GameCubeMemory mem, int reg, int val24) {
        mem.write8(0xCC00_8000, 0x61);
        mem.write32(0xCC00_8000, ((reg & 0xFF) << 24) | (val24 & 0x00FF_FFFF));
    }

    private static void pushGxVertex(GameCubeMemory mem, float x, float y, float z, int rgba, float u, float v) {
        mem.write32(0xCC00_8000, Float.floatToRawIntBits(x));
        mem.write32(0xCC00_8000, Float.floatToRawIntBits(y));
        mem.write32(0xCC00_8000, Float.floatToRawIntBits(z));
        mem.write32(0xCC00_8000, rgba);
        mem.write32(0xCC00_8000, Float.floatToRawIntBits(u));
        mem.write32(0xCC00_8000, Float.floatToRawIntBits(v));
    }

    private static void paintSolidBgr8(N3dsMemory mem, int base, int w, int h, int r, int g, int b) {
        byte[] col = new byte[h * 3];
        for (int y = 0; y < h; y++) {
            col[y * 3] = (byte) b;
            col[y * 3 + 1] = (byte) g;
            col[y * 3 + 2] = (byte) r;
        }
        for (int x = 0; x < w; x++) {
            mem.writeBytes(base + x * h * 3, col, 0, col.length);
        }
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
