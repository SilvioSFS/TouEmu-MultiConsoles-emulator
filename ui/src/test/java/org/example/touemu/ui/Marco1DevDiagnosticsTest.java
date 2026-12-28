package org.example.touemu.ui;

import org.example.touemu.core.BootRom;
import org.example.touemu.core.DeveloperDiagnostics;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gamecube.FlipperGpu;
import org.example.touemu.gamecube.GameCubeConsole;
import org.example.touemu.n3ds.N3dsConsole;
import org.example.touemu.n3ds.N3dsFirmware;
import org.example.touemu.n3ds.N3dsKernelHle;
import org.example.touemu.n3ds.Pica200Gpu;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for MARCO 1 — Developer Mode diagnostics (off by default):
 * 3DS SVC/IPC logs & unsupported counters, GameCube GX/CP/XF/BP/texture unsupported counters,
 * texture viewer capture, draw-call-by-draw-call stepping, "where the game stopped" status,
 * shared_font.bin detection inside a ZIP archive, and frame dump export outside the repo.
 */
class Marco1DevDiagnosticsTest {
    @TempDir Path temp;

    private RomImage buildMinimalDolRom() throws Exception {
        byte[] dol = new byte[0x200];
        ByteBuffer bb = ByteBuffer.wrap(dol).order(ByteOrder.BIG_ENDIAN);
        bb.putInt(0x00, 0x100);          // text0 file offset
        bb.putInt(0x48, 0x8000_3100);    // text0 load address
        bb.putInt(0x90, 0x100);          // text0 size
        bb.putInt(0xE0, 0x8000_3100);    // entry point
        bb.putInt(0x100, 0x6000_0000);   // nop
        bb.putInt(0x104, 0x4800_0000);   // b .
        Path dolPath = temp.resolve("diag_test.dol");
        Files.write(dolPath, dol);
        return RomLoader.load(dolPath);
    }

    private RomImage buildMinimal3dsxRom() throws Exception {
        byte[] rom = new byte[0x200];
        ByteBuffer bb = ByteBuffer.wrap(rom).order(ByteOrder.LITTLE_ENDIAN);
        rom[0] = '3'; rom[1] = 'D'; rom[2] = 'S'; rom[3] = 'X';
        bb.putShort(0x04, (short) 0x20); // headerSize
        bb.putShort(0x06, (short) 0x08); // relocHdrSize
        bb.putInt(0x08, 0);              // formatVer
        bb.putInt(0x0C, 0);              // flags
        bb.putInt(0x10, 0x20);           // codeSegSize
        bb.putInt(0x14, 0);              // rodataSegSize
        bb.putInt(0x18, 0);              // dataSegSize
        bb.putInt(0x1C, 0);              // bssSize
        // 3 relocation headers (8 bytes each = 24 bytes at 0x20..0x37), code starts at 0x38
        // ARM NOP (E1A00000) + B . (EAFFFFFE)
        bb.putInt(0x38, 0xE1A0_0000);
        bb.putInt(0x3C, 0xEAFF_FFFE);
        Path p = temp.resolve("diag_test.3dsx");
        Files.write(p, rom);
        return RomLoader.load(p);
    }

    @Test
    void diagnosticsAreOffByDefaultAndRecordZeroOverheadWhenDisabled() throws Exception {
        try (GameCubeConsole gc = new GameCubeConsole(buildMinimalDolRom(), temp);
             N3dsConsole n3ds = new N3dsConsole(buildMinimal3dsxRom(), temp)) {
            assertFalse(gc.isDeveloperDiagnosticsEnabled(), "GC Developer Mode must be OFF by default");
            assertFalse(n3ds.isDeveloperDiagnosticsEnabled(), "3DS Developer Mode must be OFF by default");
            assertEquals(-1, gc.drawCallDebugLimit());
            assertEquals(-1, n3ds.drawCallDebugLimit());

            // Exercise unsupported GX/BP while OFF -> nothing should be captured
            gc.gpu().pushFifo8(0x61); // LOAD_BP_REG
            gc.gpu().pushFifo32(0xFE_123456); // unhandled BP reg 0xFE
            assertTrue(gc.unsupportedCounters().isEmpty(), "No counters should be recorded when disabled");
            assertTrue(gc.recentDiagnosticLog().isEmpty(), "No log entries should be recorded when disabled");
        }
    }

    @Test
    void n3dsDiagnosticsTrackUnsupportedSvcsIpcsTexturesDrawCallLimitAndSharedFontZip() throws Exception {
        // Create a synthetic CTRPF-SP-style ZIP containing shared_font.bin with CFNU magic at 0x80
        byte[] fontBytes = new byte[0x2000];
        ByteBuffer fbb = ByteBuffer.wrap(fontBytes).order(ByteOrder.LITTLE_ENDIAN);
        fbb.putInt(0x00, 2); // loaded flag
        fbb.putInt(0x04, 1); // region USA
        fbb.putInt(0x08, 0x1F80); // decompressed size
        fontBytes[0x80] = 'C'; fontBytes[0x81] = 'F'; fontBytes[0x82] = 'N'; fontBytes[0x83] = 'U';
        Path biosDir = temp.resolve("bios_3ds");
        Files.createDirectories(biosDir);
        Path zipPath = biosDir.resolve("CTRPF-SP.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry("shared_font.bin"));
            zos.write(fontBytes);
            zos.closeEntry();
        }
        N3dsFirmware fw = N3dsFirmware.inspect(biosDir);
        assertEquals(N3dsFirmware.Status.LOADED, fw.sharedFontItem().status(),
                "shared_font.bin inside CTRPF-SP.zip must be auto-detected and loaded");

        try (N3dsConsole n3ds = new N3dsConsole(buildMinimal3dsxRom(), biosDir)) {
            n3ds.setDeveloperDiagnosticsEnabled(true);
            assertTrue(n3ds.isDeveloperDiagnosticsEnabled());

            // Trigger an unsupported SVC (0x7E)
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x7E);

            // Trigger an unsupported IPC command on an existing service port (srv: cmd 0x00FE)
            int cmdBuf = org.example.touemu.n3ds.N3dsMemory.TLS_BASE + 0x80;
            // First get srv: handle via svcConnectToPort (0x2D)
            int nameAddr = 0x0800_0100;
            byte[] srvName = "srv:\0".getBytes(StandardCharsets.US_ASCII);
            for (int i = 0; i < srvName.length; i++) n3ds.memory().write8(nameAddr + i, srvName[i]);
            n3ds.arm11(0).setReg(1, nameAddr);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x2D);
            int srvHandle = n3ds.arm11(0).reg(1);

            // Call an unknown IPC command 0x00FE on srv:
            n3ds.memory().write32(cmdBuf, 0x00FE_0000);
            n3ds.arm11(0).setReg(0, srvHandle);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x32);

            var uns = n3ds.unsupportedCounters();
            assertTrue(uns.stream().anyMatch(u -> u.key().contains("3DS-SVC") && u.key().contains("0x7E")),
                    "Unsupported SVC 0x7E must be counted: " + uns);
            assertTrue(uns.stream().anyMatch(u -> u.key().contains("3DS-IPC") && u.key().contains("0x00FE")),
                    "Unsupported srv: IPC 0x00FE must be counted: " + uns);

            // Verify PICA200 draw call recording + texture capture + draw-call-by-draw-call limit
            Pica200Gpu gpu = n3ds.gpu();
            int texPhys = 0x2010_0000; // FCRAM physical -> virtual 0x1410_0000
            int texVirt = 0x1410_0000;
            for (int i = 0; i < 64 * 4; i += 4) {
                n3ds.memory().write32(texVirt + i, 0xFFFF_8040);
            }
            int fbPhys = 0x1800_0000;  // VRAM physical -> virtual 0x1F00_0000
            int vtxPhys = 0x2018_0000; // FCRAM physical -> virtual 0x1418_0000
            int vtxVirt = 0x1418_0000;
            float[][] tri = { {-0.5f, -0.5f, 0f}, {0.5f, -0.5f, 0f}, {0f, 0.5f, 0f} };
            for (int v = 0; v < 3; v++) {
                int base = vtxVirt + v * 36;
                n3ds.memory().write32(base, Float.floatToRawIntBits(tri[v][0]));
                n3ds.memory().write32(base + 4, Float.floatToRawIntBits(tri[v][1]));
                n3ds.memory().write32(base + 8, Float.floatToRawIntBits(tri[v][2]));
            }
            int cmdListAddr = 0x1420_0000;
            int[] picaPairs = {
                    fbPhys >>> 3,      (0xF << 16) | 0x011D, // REG_COLOR_ADDR (VRAM)
                    (239 << 12) | 400, (0xF << 16) | 0x011E, // REG_FB_DIM (400x240)
                    1,                 (0xF << 16) | 0x0080, // TEX0 enabled
                    (8 << 16) | 8,     (0xF << 16) | 0x0082, // 8x8
                    texPhys >>> 3,     (0xF << 16) | 0x0085, // addr >> 3 (FCRAM phys)
                    0,                 (0xF << 16) | 0x008E, // RGBA8
                    0,                 (0xF << 16) | 0x0041, // default viewport W (fbW*0.5)
                    0,                 (0xF << 16) | 0x0043, // default viewport H (fbH*0.5)
                    0,                 (0xF << 16) | 0x025E, // TRIANGLES
                    3,                 (0xF << 16) | 0x0228, // 3 vertices
                    vtxPhys >>> 3,     (0xF << 16) | 0x0200, // attr base (FCRAM phys)
                    3 | (2 << 2),      (0xF << 16) | 0x0201, // attr0 = FLOAT32 x 3
                    1,                 (0xF << 16) | 0x022E, // draw #0 (executes)
                    1,                 (0xF << 16) | 0x022E  // draw #1 (listed, skipped by limit=1)
            };
            for (int i = 0; i < picaPairs.length; i++) {
                n3ds.memory().write32(cmdListAddr + i * 4, picaPairs[i]);
            }
            n3ds.setDrawCallDebugLimit(1);
            gpu.submitCommandList(cmdListAddr, picaPairs.length * 4);

            assertEquals(2, n3ds.frameDrawCalls().size(), "Debugger table must list both frame draw calls");
            assertEquals(1, gpu.trianglesDrawn(), "Draw-call limit=1 must rasterize only 1 triangle");
            assertFalse(n3ds.capturedTextures().isEmpty(), "Texture viewer must capture decoded PICA200 texture");
            var tex = n3ds.capturedTextures().get(0);
            assertEquals("RGBA8", tex.formatName());
            assertEquals(8, tex.width());
            assertEquals(8, tex.height());

            DeveloperDiagnostics.BootStatus boot = n3ds.diagnosticBootStatus();
            assertEquals("Nintendo 3DS", boot.consoleName());
            assertNotNull(boot.bootStage());
            assertNotNull(boot.cpuState());
            assertTrue(boot.extraSummary().contains("Font=LOADED"),
                    "Boot status summary must confirm Font=LOADED: " + boot.extraSummary());

            // Verify FrameDumpExporter exports all required files
            Path dumpDir = FrameDumpExporter.exportDump(temp.resolve("dumps"), n3ds, n3ds);
            assertTrue(Files.exists(dumpDir.resolve("frame.png")));
            assertTrue(Files.exists(dumpDir.resolve("diagnostico.txt")));
            assertTrue(Files.exists(dumpDir.resolve("nao_suportados.csv")));
            assertTrue(Files.exists(dumpDir.resolve("chamadas_desenho.csv")));
            assertTrue(Files.exists(dumpDir.resolve("texturas.csv")));
            assertTrue(Files.isDirectory(dumpDir.resolve("texturas")));
            BufferedImage img = ImageIO.read(dumpDir.resolve("frame.png").toFile());
            assertEquals(N3dsConsole.WIDTH, img.getWidth());
            assertEquals(N3dsConsole.HEIGHT, img.getHeight());
        }
    }

    @Test
    void gameCubeDiagnosticsTrackUnsupportedGxRegsTexturesAndDrawCallStepping() throws Exception {
        try (GameCubeConsole gc = new GameCubeConsole(buildMinimalDolRom(), temp)) {
            gc.setDeveloperDiagnosticsEnabled(true);
            FlipperGpu gpu = gc.gpu();

            // 1. Unhandled BP register 0x7B (0xFE is BP_MASK which is handled)
            gpu.pushFifo8(0x61);
            gpu.pushFifo32(0x7B_001234);

            // 2. Unhandled CP register 0x33 (0x70..0x77 are VAT_A which are handled)
            gpu.pushFifo8(0x08);
            gpu.pushFifo8(0x33);
            gpu.pushFifo32(0xDEAD_BEEF);

            // 3. EFB->Tex copy (BP 0x52 with bit 14 = 0)
            gpu.pushFifo8(0x61);
            gpu.pushFifo32(0x52_000001);

            // 4. Unsupported GX FIFO opcode 0x55
            gpu.pushFifo8(0x55);

            // 5. Texture setup (RGB565 8x8) + draw 2 triangles with limit=1
            int texPhys = 0x0010_0000;
            for (int i = 0; i < 64; i++) {
                gc.memory().write16(0x8000_0000 | (texPhys + i * 2), 0xF800); // solid red RGB565
            }
            // BP 0x88 (TX_SETIMAGE0_I0): width-1=7, height-1=7, format=4 (RGB565)
            gpu.pushFifo8(0x61);
            gpu.pushFifo32((0x88 << 24) | (4 << 20) | (7 << 10) | 7);
            // BP 0x94 (TX_SETIMAGE3_I0): addr >> 5
            gpu.pushFifo8(0x61);
            gpu.pushFifo32((0x94 << 24) | ((texPhys >>> 5) & 0x00FF_FFFF));
            // CP VCD_LO (0x50): pos direct (1<<9)
            gpu.pushFifo8(0x08);
            gpu.pushFifo8(0x50);
            gpu.pushFifo32(1 << 9);
            // CP VAT_A (0x70): posCnt=1 (XYZ), posFmt=4 (F32)
            gpu.pushFifo8(0x08);
            gpu.pushFifo8(0x70);
            gpu.pushFifo32((4 << 1) | 1);

            gc.setDrawCallDebugLimit(1);
            for (int draw = 0; draw < 2; draw++) {
                gpu.pushFifo8(0x90); // GX_DRAW_TRIANGLES, VAT 0
                gpu.pushFifo16(3);
                for (int v = 0; v < 3; v++) {
                    gpu.pushFifo32(Float.floatToRawIntBits(v == 1 ? 10f : 0f));
                    gpu.pushFifo32(Float.floatToRawIntBits(v == 2 ? 10f : 0f));
                    gpu.pushFifo32(Float.floatToRawIntBits(0f));
                }
            }

            var uns = gc.unsupportedCounters();
            assertTrue(uns.stream().anyMatch(u -> u.key().equals("GC-BP:0x7B")), "Unhandled BP 0x7B must be counted: " + uns);
            assertTrue(uns.stream().anyMatch(u -> u.key().equals("GC-CP:0x33")), "Unhandled CP 0x33 must be counted: " + uns);
            assertFalse(uns.stream().anyMatch(u -> u.key().equals("GC-BP:EFB_TO_TEX(0x52)")),
                    "EFB->Tex is now implemented (Marco 3) and must not be flagged unsupported: " + uns);
            assertTrue(uns.stream().anyMatch(u -> u.key().equals("GC-GX:0x55")), "Unknown GX opcode must be counted: " + uns);

            assertEquals(2, gc.frameDrawCalls().size(), "GC debugger table must list both frame draw calls");
            assertEquals(1, gpu.trianglesDrawn(), "GC draw-call limit=1 must rasterize only 1 triangle");
            assertFalse(gc.capturedTextures().isEmpty(), "GC Texture viewer must capture decoded RGB565 texture");
            var tex = gc.capturedTextures().get(0);
            assertEquals("RGB565", tex.formatName());
            assertEquals(8, tex.width());
            assertEquals(8, tex.height());

            DeveloperDiagnostics.BootStatus boot = gc.diagnosticBootStatus();
            assertEquals("Nintendo GameCube", boot.consoleName());
            assertNotNull(boot.bootStage());
            assertNotNull(boot.cpuState());

            Path dumpDir = FrameDumpExporter.exportDump(temp.resolve("dumps_gc"), gc, gc);
            assertTrue(Files.exists(dumpDir.resolve("frame.png")));
            assertTrue(Files.exists(dumpDir.resolve("diagnostico.txt")));
            assertTrue(Files.exists(dumpDir.resolve("nao_suportados.csv")));
            assertTrue(Files.exists(dumpDir.resolve("chamadas_desenho.csv")));
            assertTrue(Files.exists(dumpDir.resolve("texturas.csv")));
            assertTrue(Files.list(dumpDir.resolve("texturas")).findAny().isPresent());
        }
    }
}
