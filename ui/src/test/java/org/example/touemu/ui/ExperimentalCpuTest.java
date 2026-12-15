package org.example.touemu.ui;

import org.example.touemu.core.Audio;
import org.example.touemu.core.Input.Button;
import org.example.touemu.n64.N64Controller;
import org.example.touemu.core.RomLoader;
import org.example.touemu.n64.N64Console;
import org.example.touemu.nds.NdsConsole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ExperimentalCpuTest {
    @TempDir Path directory;

    @Test
    void dsHomebrewRunsFullFramesWithKeysTwoDisplaysAndStereoWithoutBios() throws IOException {
        // Original test program. ARM9 displays active-low keys as a background color.
        int[] init = armStores(0x04000304, 0x8203, 0x04000000, 0x10000,
                0x04001000, 0x10000, 0x05000400, 0x7c00, 0x04000004, 8);
        int[] loop = {0xe59f000c, 0xe59f100c, 0xe5902000, 0xe5812000, 0xeafffffc, 0x04000130, 0x05000000};
        int[] arm9 = java.util.Arrays.copyOf(init, init.length - 1 + loop.length);
        System.arraycopy(loop, 0, arm9, init.length - 1, loop.length);
        int[] arm7 = armStores(0x04000500, 0x807f, 0x04000488, 0xf000,
                0x04000480, 0xe340007f, 0x04000300, 0x8000);
        try (var console = ds(arm9, arm7)) {
            assertEquals(59.826, console.frameRate(), .01);
            var pcm = new short[2048];
            console.runFrame();
            assertEquals(1, console.read8(0x04000214) & 1);
            assertEquals(0, console.read8(0x04000006));
            int[] before = pixels(console.video());
            assertEquals(0xffffff00, before[0]);
            assertEquals(0xff0000ff, before[256 * 192]);
            int samples = console.audio().drainSamples(pcm);
            assertEquals(2 * (int) (console.audio().sampleRate() / console.frameRate()), samples);
            assertNotEquals(0, pcm[0]);
            assertNotEquals(0, pcm[1]);
            console.setPressed(Button.A, true);
            console.setPressed(Button.RIGHT, true);
            console.runFrame();
            assertEquals(0xee, console.read8(0x04000130));
            assertNotEquals(before[0], pixels(console.video())[0]);
        }
    }

    @Test
    void dsFifoTranslatesAndTexturesAQuadAndRestoresMatrix() throws IOException {
        int fifo = 0x04000400;
        int[] commands = armStores(
                0x04000304, 0x820f, 0x04000000, 0x10108,
                0x04000240, 0x80, 0x06800000, 0x801f, 0x04000240, 0x83,
                fifo, 0x1c111510, fifo, 1, fifo, 2048, fifo, 0, fifo, 0,
                fifo, 0x2525402a, fifo, 7 << 26, fifo, 1, fifo, 0xf800f800, fifo, 0xf8000800,
                fifo, 0x12412525, fifo, 0x08000800, fifo, 0x0800f800, fifo, 1,
                fifo, 0x50, fifo, 0);
        try (var console = ds(commands, new int[]{0xeafffffe})) {
            for (int i = 0; i < 120; i++) console.step();
            int[] image = pixels(console);
            assertEquals(0xffff0000, image[96 * 256 + 192]);
            assertEquals(0xff000000, image[96 * 256 + 80]);
            assertEquals(0, console.read8(0x04000671)); // no translation after POP
            assertEquals(16, console.read8(0x04000641)); // 1.0 in 20.12 format
        }
    }

    @Test
    void dsBatteryFileRetainsExistingCapacityAndRejectsTruncation() throws IOException {
        int[] loop = {0xeafffffe};
        try (var console = ds(loop, loop)) {
            byte[] flash = new byte[512 * 1024];
            flash[flash.length - 1] = 27;
            console.store(directory, flash);
            console.restoreBatteryData(console.load(directory).orElseThrow());
            console.reset();
            assertArrayEquals(flash, console.batteryData());
            assertThrows(IOException.class, () -> console.store(directory, new byte[513]));
            assertArrayEquals(flash, console.load(directory).orElseThrow());
        }
    }

    @Test
    void dsTouchFollowsThePhysicalScreenWhenSwapped() {
        var left = new java.awt.Point(30, 30);
        assertFalse(DsTouch.isTouchScreen(left, NdsConsole.Layout.VERTICAL, false));
        assertTrue(DsTouch.isTouchScreen(new java.awt.Point(10, 192), NdsConsole.Layout.VERTICAL, false));
        assertTrue(DsTouch.isTouchScreen(new java.awt.Point(256, 0), NdsConsole.Layout.HORIZONTAL, false));
        assertTrue(DsTouch.isTouchScreen(left, NdsConsole.Layout.HORIZONTAL, true));
        assertTrue(DsTouch.isTouchScreen(left, NdsConsole.Layout.SINGLE, true));
        assertFalse(DsTouch.isTouchScreen(left, NdsConsole.Layout.SINGLE, false));
    }

    @Test
    void dsRunsBothCpusAndExchangesWordsThroughFifo() throws IOException {
        // ARM9 enables FIFO, sends 42, switches to Thumb, then loops.
        int[] arm9 = {
                0xe59f101c, 0xe3a02902, 0xe28f0001, 0xe12fff10,
                0x222a800a, // Thumb: STRH r2,[r1]; MOVS r2,#42
                0xe7fe604a, // Thumb: STR r2,[r1,#4]; B .
                0, 0, 0, 0x04000184
        };
        // ARM7 enables FIFO and saves the incoming word in main RAM.
        int[] arm7 = {
                0xe59f1014, 0xe3a02902, 0xe28f0001, 0xe12fff10,
                0x4903800a, 0x4b03680a, 0xe7fe601a,
                0x04000184, 0x04100000, 0x02000100
        };
        try (var console = ds(arm9, arm7)) {
            console.reset();
            for (int i = 0; i < 30; i++) assertEquals(1, console.step());
            assertEquals(42, console.read8(0x02000100));
            assertEquals(42, console.read8(0x02400100));
            console.reset();
            assertEquals(0, console.read8(0x02000100));
        }
    }

    @Test
    void dsCopiesDmaWordsTicksTimerAndReadsCartridgeHeader() throws IOException {
        int[] arm9 = {
                0xe59f004c, 0xe59f104c, 0xe5801000, // main RAM source word
                0xe59f0048, 0xe59f103c, 0xe5801000, // DMA source
                0xe2811004, 0xe5801004,             // DMA destination
                0xe59f1038, 0xe5801008,             // start word DMA and request IRQ
                0xe59f0034, 0xe59f1034, 0xe5801000, // start timer with reload 0xfffe
                0xe59f0030, 0xe59f1030, 0xe5801000, // ROMCTRL: command 0, block 4 bytes
                0xe59f002c, 0xe5901000,             // read card data
                0xe59f0028, 0xe5801000, 0xeafffffe,
                0x02000200, 0x12345678, 0x040000b0, 0xc4000001,
                0x04000100, 0x00c0fffe, 0x040001a4, 0x87000000, 0x04100010, 0x02000208
        };
        try (var console = ds(arm9, new int[] {0xeafffffe})) {
            for (int i = 0; i < 40; i++) console.step();
            assertEquals(0x78, console.read8(0x02000204));
            assertEquals(0x54, console.read8(0x02000208));
            assertEquals(8, console.read8(0x04000214) & 8);
            assertEquals(1, console.read8(0x04000215) & 1);
            console.write8(0x04000214, 8);
            assertEquals(0, console.read8(0x04000214) & 8);
        }
    }

    @Test
    void dsWritesAndReadsUpperEepromBankAcrossReset() throws IOException {
        int control = 0x040001a0;
        int data = 0x040001a2;
        try (var console = ds(new int[] {0xeafffffe}, new int[] {0xeafffffe})) {
            console.write8(control + 1, 0xa0);
            console.write8(data, 6); // WREN
            console.write8(control, 0x40);
            console.write8(data, 10); // WRITE in second bank
            console.write8(data, 0x21);
            console.write8(data, 0x5a);
            console.write8(control, 0);
            console.reset();
            console.write8(control + 1, 0xa0);
            console.write8(control, 0x40);
            console.write8(data, 11); // READ in second bank
            console.write8(data, 0x21);
            console.write8(data, 0);
            assertEquals(0x5a, console.read8(data));
        }
    }

    @Test
    void n64CustomBootUsesTheSpBaseAndStillRejectsUnmappedTlbReads() throws IOException {
        // LW t2,0x44(t3) expects t3 to point at the start of the bootstrap in SP DMEM.
        try (var console = n64(new int[]{0x8d6a0044, 0x3c088000, 0xad0a0100, 0x1000ffff, 0})) {
            console.write8(0xa4000087, 42);
            assertEquals(256, console.advancePreview(false));
            assertEquals(42, console.read8(0x80000103));
            assertThrows(UnsupportedOperationException.class, () -> console.read8(0x44));
        }
    }

    @Test
    void n64StandardBootCopiesTheProgramAndChecksBoundsOnEveryReset() throws IOException {
        var cart = ByteBuffer.allocate(0x101000).putInt(0, 0x80371240).putInt(8, 0x80000400);
        // A zero-filled synthetic boot block with a four-byte CRC32 suffix matching IPL3 6105.
        cart.putInt(0xffc, 0x8fe65e21);
        putInstructions(cart, 0x1000, new int[]{0x3c088000, 0x2409002a, 0xad090100, 0x1000ffff, 0});
        cart.putInt(0x100ffc, 0x12345678);
        Path path = directory.resolve("synthetic.z64");
        try (var console = new N64Console(RomLoader.load(Files.write(path, cart.array())), directory)) {
            for (int i = 0; i < 2; i++) {
                assertEquals(0, console.read8(0x80000103));
                assertEquals(0x40, console.read8(0x800003f1));
                assertEquals(0x78, console.read8(0x801003ff));
                assertTrue(console.advancePreview(false) > 256);
                assertEquals(42, console.read8(0x80000103));
                console.reset();
            }
        }
        var shortRom = RomLoader.load(Files.write(path, java.util.Arrays.copyOf(cart.array(), 0x2000)));
        assertThrows(IOException.class, () -> new N64Console(shortRom, directory));
        cart.putInt(8, 0x803ffffc);
        var badAddress = RomLoader.load(Files.write(path, cart.array()));
        assertThrows(IOException.class, () -> new N64Console(badAddress, directory));
    }

    @Test
    void n64InterruptWakesAnIdleLoopAndAcknowledgesVi() throws IOException {
        int[] program = {
                0x3c088000, 0x3c09a430, 0x240a0080, 0xad2a000c, // MI unmasks VI
                0x3c09a440, 0x240a0002, 0xad2a000c, 0x240a020d, 0xad2a0018,
                0x240a0401, 0x408a6000, 0x1000ffff, 0 // enable IP2, wait for interrupt
        };
        byte[] handler = ByteBuffer.allocate(16).putInt(0xad200010).putInt(0x240a0037)
                .putInt(0xad0a0200).putInt(0x42000018).array();
        try (var console = n64(program)) {
            for (int i = 0; i < handler.length; i++) console.write8(0x80000180 + i, handler[i]);
            for (int i = 0; i < 11; i++) console.advancePreview(false);
            assertEquals(0, console.read8(0x80000203));
            console.advancePreview(false);
            assertEquals(55, console.read8(0x80000203));
            console.write8(0x80000203, 0);
            console.advancePreview(false);
            assertEquals(0, console.read8(0x80000203));
        }
    }

    @Test
    void n64MergesUnalignedWordsAndConvertsFloats() throws IOException {
        int[] program = {
                0x3c088000, 0x3c091234, 0x35295678,
                0xa9090101, 0xb9090104, 0x890a0101, 0x990a0104, 0xad0a0108,
                0x3c0b2000, 0x408b6000, 0x240c0015, 0x448c0000, // enable CU1 and MTC1
                0x468000a0, 0x46021100, 0x4600218d, 0x440d3000, 0xad0d010c
        };
        try (var console = n64(program)) {
            for (int ignored : program) console.step();
            for (int i = 0; i < 4; i++) assertEquals((0x12345678 >>> (24 - 8 * i)) & 255, console.read8(0x80000108 + i));
            assertEquals(42, console.read8(0x8000010f));
        }
    }

    @Test
    void n64ExecutesDelaySlotsAndMapsTlbPages() throws IOException {
        int[] program = {
                0x3c088000, // LUI t0,0x8000
                0x24090001, 0x11290002, 0x25290002, // taken BEQ, ADDIU in delay slot
                0x25290040, 0xad090100,
                0x240a0007, 0x408a1000, // EntryLo0 = PFN 0, global, valid, writable
                0x240a0047, 0x408a1800, // EntryLo1 = PFN 1
                0x42000002, 0xad090104,
                0x8c0b0100, 0xad0b0108, 0xac091000
        };
        try (var console = n64(program)) {
            for (int ignored : program) assertEquals(1, console.step());
            assertEquals(3, console.read8(0xa0000103));
            assertEquals(3, console.read8(0x0000010b));
            assertEquals(3, console.read8(0x80001003));
            assertThrows(UnsupportedOperationException.class, () -> console.read8(0x2000));
            console.reset();
            assertEquals(0, console.read8(0x80000103));
        }
    }

    @Test
    void n64CopiesCartAndRunsScalarRspMicrocode() throws IOException {
        int[] program = {
                0x3c08a460, 0x24090200, 0xad090000, // PI_DRAM_ADDR
                0x3c091000, 0x35291000, 0xad090004, // PI_CART_ADDR
                0x2409000f, 0xad09000c,             // PI_WR_LEN = 16 bytes
                0x3c08a404, 0x24091000, 0xad090000, // SP_MEM_ADDR = IMEM
                0x24090200, 0xad090004,             // SP_DRAM_ADDR
                0x2409000f, 0xad090008,             // SP_RD_LEN
                0x24090101, 0xad090010,             // clear HALT, set interrupt on BREAK
                0, 0, 0,
                0x3c08a430, 0x8d090008, 0x3c088000, 0xad090300
        };
        int[] rsp = {0x2408002a, 0xac080100, 0x0000000d, 0};
        try (var console = n64(program, rsp)) {
            for (int ignored : program) console.step();
            assertEquals(0x24, console.read8(0x80000200));
            assertEquals(42, console.read8(0xa4000103));
            assertEquals(0x11, console.read8(0x80000303)); // PI + SP interrupts
        }
    }

    @Test
    void n64TransfersPifRamAndKeepsCartridgeSramAcrossReset() throws IOException {
        int[] program = {
                0x3c08a480, 0x24090400, 0xad090000, // SI_DRAM_ADDR
                0x3c091fc0, 0x352907c0, 0xad090010, // RDRAM to PIF
                0x24090500, 0xad090000, 0x3c091fc0, 0x352907c0, 0xad090004, // PIF to RDRAM
                0x3c08a460, 0x24090400, 0xad090000,
                0x3c090800, 0xad090004, 0x24090001, 0xad090008 // PI DMA to SRAM
        };
        try (var console = n64(program)) {
            console.write8(0x80000400, 0x78);
            for (int ignored : program) console.step();
            assertEquals(0x78, console.read8(0xbfc007c0));
            assertEquals(0x78, console.read8(0x80000500));
            console.reset();
            assertEquals(0x78, console.read8(0xa8000000));
        }
    }

    @Test
    void dsRendersTwoScreensAndRearrangesThePhysicalTouchScreen() throws IOException {
        try (var console = ds(new int[] {0xeafffffe}, new int[] {0xeafffffe})) {
            console.write8(0x04000304, 3); // LCD and Engine A
            console.write8(0x04000305, 0x82); // Engine B, Engine A on top
            console.write8(0x04000240, 0x80); // LCDC bank A
            console.write8(0x04000002, 2); // A direct VRAM mode
            console.write8(0x06800000, 31); // red at A (0,0)
            console.write8(0x04001002, 1); // B normal graphics mode
            console.write8(0x05000400, 0xe0); // green backdrop at B
            console.write8(0x05000401, 3);
            int[] vertical = pixels(console.video());
            assertEquals(0xffff0000, vertical[0]);
            assertEquals(0xff00ff00, vertical[256 * 192]);
            console.setLayout(NdsConsole.Layout.HORIZONTAL, true);
            assertEquals(512, console.width());
            assertEquals(192, console.height());
            int[] horizontal = pixels(console.video());
            assertEquals(0xff00ff00, horizontal[0]);
            assertEquals(0xffff0000, horizontal[256]);
            console.setLayout(NdsConsole.Layout.SINGLE, true);
            assertEquals(256 * 192, pixels(console.video()).length);
            assertEquals(0xff00ff00, pixels(console.video())[0]);

            console.write8(0x04000242, 0x84); // bank C assigned to sub-engine backgrounds
            console.write8(0x04001001, 1); // B BG0
            console.write8(0x04001009, 1); // map at 0x800
            console.write8(0x06200000, 1); // tile 0, pixel 0 = palette entry 1
            console.write8(0x05000403, 0x7c); // entry 1 = blue
            assertEquals(0xff0000ff, pixels(console.video())[0]);
            assertEquals(0xff00ff00, pixels(console.video())[1]); // transparent texel
        }
    }

    @Test
    void dsRasterizesTriangleThroughGeometryRegisters() throws IOException {
        int[] geometry = armStores(
                0x04000480, 0x03e0, 0x04000500, 0,
                0x0400048c, 0xf800f800, 0x0400048c, 0,
                0x0400048c, 0xf8000800, 0x0400048c, 0,
                0x0400048c, 0x08000000, 0x0400048c, 0,
                0x04000504, 0, 0x04000540, 0);
        try (var console = ds(geometry, new int[] {0xeafffffe})) {
            console.write8(0x04000304, 3);
            console.write8(0x04000305, 0x80);
            console.write8(0x04000000, 8);
            console.write8(0x04000001, 1);
            console.write8(0x04000002, 1);
            for (int i = 0; i < 45; i++) console.step();
            int[] frame = pixels(console.video());
            assertEquals(0xff00ff00, frame[96 * 256 + 128]);
            assertEquals(0xff000000, frame[0]);
        }
    }

    @Test
    void dsTouchProducesAnArm7SpiCoordinate() throws IOException {
        int[] arm7 = {
                0xe59f002c, 0xe59f102c, 0xe5801000, // full word: enable, hold, X command
                0xe3a01000, 0xe5c01002, 0xe5d01002, // first response byte
                0xe59f201c, 0xe5c21000,            // store response in common RAM
                0xe3a01000, 0xe5c01002, 0xe5d01002, 0xe5c21001,
                0xeafffffe, 0x040001c0, 0x00d08a00, 0x02000100
        };
        try (var console = ds(new int[] {0xeafffffe}, arm7)) {
            console.reset();
            console.setTouch(101, 80, true);
            for (int i = 0; i < 32; i++) console.step();
            assertEquals(50, console.read8(0x02000100));
            assertEquals(128, console.read8(0x02000101));
        }
    }

    @Test
    void n64RdpFillPassesThroughViInBothColorFormats() throws IOException {
        for (int bytes : new int[] {2, 4}) {
            int type = bytes == 2 ? 2 : 3;
            int[] instructions = mipsStores(0xa4100000, 0x300, 0xa4100004, 0x328,
                    0xa4400000, type, 0xa4400004, 0x400, 0xa4400008, 2);
            try (var console = n64(instructions)) {
                int[] commands = {0xff000001 | (type << 19), 0x400, 0xef300000, 0,
                        0xf7000000, bytes == 2 ? 0xf80107c1 : 0xff0000ff,
                        0xf6004004, 0, 0xe9000000, 0};
                for (int i = 0; i < commands.length; i++) {
                    for (int b = 0; b < 4; b++) console.write8(0x80000300 + i * 4 + b, commands[i] >>> (24 - b * 8));
                }
                for (int ignored : instructions) console.step();
                int[] frame = pixels(console.video());
                assertEquals(0xffff0000, frame[0]);
                assertEquals(bytes == 2 ? 0xff00ff00 : 0xffff0000, frame[319]);
            }
        }
    }

    @Test
    void dsMixesTwoArm7ChannelsAndMutesEachIndependently() throws IOException {
        int[] arm7 = armStores(
                0x02000200, 0x40004000, 0x02000204, 0x20202020,
                0x04000404, 0x02000200, 0x04000408, 0xfe00, 0x0400040c, 1,
                0x04000414, 0x02000204, 0x04000418, 0xfe00, 0x0400041c, 1,
                0x04000500, 0x807f, 0x04000400, 0xa800007f, 0x04000410, 0x887f007f);
        try (var console = ds(new int[] {0xeafffffe}, arm7)) {
            for (int i = 0; i < 100; i++) console.step();
            var audio = console.audio();
            var pcm = new short[4];
            assertEquals(16, audio.tracks().size());
            audio.advance(2);
            assertEquals(4, audio.drainSamples(pcm));
            assertArrayEquals(new short[] {0x4000, 0x2000, 0x4000, 0x2000}, pcm);
            audio.setTrackEnabled(Audio.Track.DS_0, false);
            audio.setSampleRate(44100);
            audio.advance(2);
            assertEquals(4, audio.drainSamples(pcm));
            assertArrayEquals(new short[] {0, 0x2000, 0, 0x2000}, pcm);
            console.reset();
            audio.advance(2);
            assertEquals(4, audio.drainSamples(pcm));
            assertArrayEquals(new short[4], pcm);
        }
    }

    @Test
    void dsDecodesAdpcmAndLoopsProgrammableSquareWave() throws IOException {
        int[] arm7 = armStores(
                0x02000200, 0x00325000, 0x02000204, 0x11111111,
                0x04000404, 0x02000200, 0x04000408, 0x01fea3, 0x0400040c, 1,
                0x04000488, 0xfea3, 0x04000500, 0x807f,
                0x04000400, 0xc800007f, 0x04000480, 0xe37f007f);
        try (var console = ds(new int[] {0xeafffffe}, arm7)) {
            for (int i = 0; i < 100; i++) console.step();
            var audio = console.audio();
            var pcm = new short[32];
            audio.advance(16);
            assertEquals(32, audio.drainSamples(pcm));
            assertEquals(0x5000, pcm[0]);
            assertTrue(pcm[4] > pcm[0]);
            assertTrue(pcm[1] < 0);
            boolean positive = false;
            for (int i = 1; i < pcm.length; i += 2) positive |= pcm[i] > 0;
            assertTrue(positive);
        }
    }

    @Test
    void n64DrainsBothAiDmaSlotsAndSignalsInterrupt() throws IOException {
        int[] setup = mipsStores(
                0x80000300, 0x1000e000, 0x80000304, 0x2000c000,
                0x80000308, 0x3000a000, 0x8000030c, 0x40008000,
                0xa4500010, 1013, 0xa4500008, 1, 0xa4500000, 0x300, 0xa4500004, 8,
                0xa4500000, 0x308, 0xa4500004, 8);
        int[] after = {
                0x3c08a430, 0x8d090008, 0x3c088000, 0xad090100,
                0x3c08a450, 0xad00000c, 0x3c08a430, 0x8d090008, 0x3c088000, 0xad090104
        };
        int[] program = java.util.Arrays.copyOf(setup, setup.length + after.length);
        System.arraycopy(after, 0, program, setup.length, after.length);
        try (var console = n64(program)) {
            for (int ignored : setup) console.step();
            var audio = console.audio();
            var pcm = new short[12];
            audio.advance(6);
            assertEquals(12, audio.drainSamples(pcm));
            assertArrayEquals(new short[] {0x1000, (short) 0xe000, 0x2000, (short) 0xc000,
                    0x3000, (short) 0xa000, 0x4000, (short) 0x8000, 0, 0, 0, 0}, pcm);
            for (int ignored : after) console.step();
            assertEquals(4, console.read8(0x80000103));
            assertEquals(0, console.read8(0x80000107));
        }
    }

    @Test
    void n64PlaysPcmGeneratedBySyntheticRspMicrocode() throws IOException {
        int[] program = mipsStores(
                0xa4600000, 0x200, 0xa4600004, 0x10001000, 0xa460000c, 31,
                0xa4040000, 0x1000, 0xa4040004, 0x200, 0xa4040008, 31,
                0xa4040010, 1, // let the RSP run while the CPU prepares the DMA
                0xa4040000, 0x400, 0xa4040004, 0x300, 0xa404000c, 7,
                0xa4500010, 1013, 0xa4500008, 1, 0xa4500000, 0x300, 0xa4500004, 8);
        int[] rsp = {0x3c081020, 0x3508ef00, 0xac080400, 0xac080404, 0x0000000d, 0, 0, 0};
        try (var console = n64(program, rsp)) {
            for (int ignored : program) console.step();
            var audio = console.audio();
            short[] pcm = new short[4];
            audio.advance(2);
            assertEquals(4, audio.drainSamples(pcm));
            assertArrayEquals(new short[] {0x1020, (short) 0xef00, 0x1020, (short) 0xef00}, pcm);
        }
    }

    @Test
    void dsExposesButtonAndTouchBitsToTheArmCores() throws IOException {
        int[] arm7 = {0xe59f000c, 0xe5d01000, 0xe59f2008, 0xe5c21000, 0xeafffffe,
                0x04000136, 0x02000100};
        try (var console = ds(new int[] {0xeafffffe}, arm7)) {
            console.input().setPressed(Button.A, true);
            console.input().setPressed(Button.L, true);
            console.input().setPressed(Button.X, true);
            console.setTouch(50, 50, true);
            assertEquals(0xfe, console.read8(0x04000130));
            assertEquals(1, console.read8(0x04000131));
            for (int i = 0; i < 12; i++) console.step();
            assertEquals(0x3e, console.read8(0x02000100));
        }
    }

    @Test
    void dsExchangesADataFrameBetweenLocalArm7WifiBuffers() throws IOException {
        int[] setup = armStores(0x04808030, 0x8000, 0x04808010, 0x00010000);
        int[] read = {0xe59f0020, 0xe5901000, 0xe59f201c, 0xe5821000,
                0xe59f0018, 0xe5901000, 0xe5821004, 0xeafffffe,
                0, 0, 0x04804024, 0x02000100, 0x04000214};
        int[] receiving = java.util.Arrays.copyOf(setup, setup.length - 1 + read.length);
        System.arraycopy(read, 0, receiving, setup.length - 1, read.length);
        int[] sending = armStores(0x04804808, 0x00200014, 0x0480480c, 8,
                0x04804824, 0x44434241, 0x048080a0, 0x8400, 0x048080ac, 0x00010000);
        int[] loop = {0xeafffffe};
        try (var receiver = ds(loop, receiving); var sender = ds(loop, sending)) {
            sender.linkLocal(receiver);
            for (int i = 0; i < 16; i++) receiver.step();
            for (int i = 0; i < 40; i++) sender.step();
            for (int i = 0; i < 16; i++) receiver.step();
            assertEquals(0x41, receiver.read8(0x02000100));
            assertEquals(0x44, receiver.read8(0x02000103));
            assertEquals(1, receiver.read8(0x02000107));
        }
    }

    @Test
    void n64PollsFourJoybusPortsAndDistinguishesDisconnectedControllers() throws IOException {
        int[] program = joybusProgram();
        try (var console = n64(program)) {
            byte[] transaction = new byte[64];
            for (int port = 1; port <= 4; port++) {
                int offset = (port - 1) * 7;
                transaction[offset] = 1;
                transaction[offset + 1] = 4;
                transaction[offset + 2] = 1;
                console.port(port).setConnected(true);
                console.port(port).setStick(port * 10, port * -10);
            }
            transaction[28] = (byte) 0xfe;
            transaction[63] = 1;
            console.port(1).setPressed(Button.A, true);
            console.port(2).setPressed(Button.Z, true);
            console.port(3).setPressed(Button.C_UP, true);
            console.port(4).setPressed(Button.R, true);
            runJoybus(console, program, transaction);
            assertEquals(0x80, console.read8(0x80000503));
            assertEquals(0x20, console.read8(0x8000050a));
            assertEquals(8, console.read8(0x80000512));
            assertEquals(0x10, console.read8(0x80000519));
            assertEquals(40, console.read8(0x8000051a));
            assertEquals(216, console.read8(0x8000051b));
            console.reset();
            console.port(4).setConnected(false);
            runJoybus(console, program, transaction);
            assertEquals(0x84, console.read8(0x80000516));
        }
    }

    @Test
    void n64ControllerPakPersistsAndRumblePakChangesMotorState() throws IOException {
        int[] program = joybusProgram();
        try (var console = n64(program)) {
            var port = console.port(1);
            port.setAccessory(N64Controller.Accessory.CONTROLLER_PAK);
            byte[] write = new byte[64];
            write[0] = 35;
            write[1] = 1;
            write[2] = 3;
            write[36] = 1;
            write[38] = (byte) 0xfe;
            write[63] = 1;
            runJoybus(console, program, write);
            assertEquals(0x85, console.read8(0x80000525));
            console.reset();
            byte[] read = new byte[64];
            read[0] = 3;
            read[1] = 33;
            read[2] = 2;
            read[38] = (byte) 0xfe;
            read[63] = 1;
            runJoybus(console, program, read);
            assertEquals(1, console.read8(0x80000524));
            assertEquals(0x85, console.read8(0x80000525));

            console.reset();
            port.setAccessory(N64Controller.Accessory.RUMBLE_PAK);
            write[3] = (byte) 0xc0;
            write[4] = 0x1b;
            write[5] = 1;
            runJoybus(console, program, write);
            assertTrue(port.rumbling());
            console.reset();
            write[5] = 0;
            runJoybus(console, program, write);
            assertFalse(port.rumbling());
        }
    }

    @Test
    void savesPersistInNewSessionsAndCheatWritesUseConsoleByteOrder() throws IOException {
        String savedHome = System.getProperty("user.home");
        System.setProperty("user.home", directory.toString());
        int[] arm = {0xeafffffe};
        int[] mips = {0};
        try {
            try (var ds = ds(arm, arm); var n64 = n64(mips)) {
                assertTrue(ds.load().isEmpty());
                assertTrue(n64.load().isEmpty());
                byte[] eeprom = ds.batteryData();
                byte[] pak = n64.batteryData();
                eeprom[511] = 42;
                pak[0] = 44;
                pak[pak.length - 1] = 45;
                ds.store(eeprom);
                n64.store(pak);
            }
            try (var ds = ds(arm, arm); var n64 = n64(mips)) {
                ds.restoreBatteryData(ds.load().orElseThrow());
                n64.restoreBatteryData(n64.load().orElseThrow());
                assertEquals(42, ds.batteryData()[511]);
                assertEquals(44, n64.read8(0xa8000000));
                assertEquals(45, n64.batteryData()[n64.batteryData().length - 1]);
                ExperimentalCheats.parse(ds.type(), "12000100 00001234").apply(ds);
                ExperimentalCheats.parse(n64.type(), "81000100 1234").apply(n64);
                assertEquals(0x34, ds.read8(0x02000100));
                assertEquals(0x12, n64.read8(0x80000100));
                assertThrows(IllegalArgumentException.class, () -> ExperimentalCheats.parse(ds.type(), "14000000 00000000"));
                assertThrows(IllegalArgumentException.class, () -> ExperimentalCheats.parse(n64.type(), "81000101 1234"));
            }
        } finally {
            System.setProperty("user.home", savedHome);
        }
    }

    private static int[] joybusProgram() {
        return mipsStores(0xa4800000, 0x400, 0xa4800010, 0x1fc007c0,
                0xa4800000, 0x500, 0xa4800004, 0x1fc007c0);
    }

    private static void runJoybus(N64Console console, int[] program, byte[] data) {
        for (int i = 0; i < data.length; i++) console.write8(0x80000400 + i, data[i]);
        for (int ignored : program) console.step();
    }

    private static int[] pixels(org.example.touemu.core.Video video) {
        int[] pixels = new int[video.width() * video.height()];
        video.copyArgbTo(pixels);
        return pixels;
    }

    private static int[] armStores(int... pairs) {
        int[] program = new int[pairs.length / 2 * 6 + 1];
        for (int i = 0; i < pairs.length; i += 2) {
            int offset = i * 3;
            program[offset] = 0xe59f0008;
            program[offset + 1] = 0xe59f1008;
            program[offset + 2] = 0xe5801000;
            program[offset + 3] = 0xea000001;
            program[offset + 4] = pairs[i];
            program[offset + 5] = pairs[i + 1];
        }
        program[program.length - 1] = 0xeafffffe;
        return program;
    }

    private static int[] mipsStores(int... pairs) {
        int[] program = new int[pairs.length / 2 * 5];
        for (int i = 0; i < pairs.length; i += 2) {
            int address = pairs[i];
            int value = pairs[i + 1];
            int offset = i / 2 * 5;
            program[offset] = 0x3c080000 | (address >>> 16);
            program[offset + 1] = 0x35080000 | (address & 0xffff);
            program[offset + 2] = 0x3c090000 | (value >>> 16);
            program[offset + 3] = 0x35290000 | (value & 0xffff);
            program[offset + 4] = 0xad090000;
        }
        return program;
    }

    private NdsConsole ds(int[] arm9, int[] arm7) throws IOException {
        ByteBuffer image = ByteBuffer.allocate(0x800).order(ByteOrder.LITTLE_ENDIAN);
        image.putInt(0, 0x53455454);
        image.putInt(0x20, 0x200).putInt(0x24, 0x02000000).putInt(0x28, 0x02000000).putInt(0x2c, arm9.length * 4);
        image.putInt(0x30, 0x600).putInt(0x34, 0x03800000).putInt(0x38, 0x03800000).putInt(0x3c, arm7.length * 4);
        int crc = 0xffff;
        for (int offset = 0; offset < 0x15e; offset++) {
            crc ^= image.get(offset) & 255;
            for (int bit = 0; bit < 8; bit++) crc = (crc >>> 1) ^ ((crc & 1) != 0 ? 0xa001 : 0);
        }
        image.putShort(0x15e, (short) crc);
        putInstructions(image, 0x200, arm9);
        putInstructions(image, 0x600, arm7);
        return new NdsConsole(RomLoader.load(Files.write(directory.resolve("test.nds"), image.array())), directory);
    }

    private N64Console n64(int[] code, int... rsp) throws IOException {
        ByteBuffer image = ByteBuffer.allocate(0x1100);
        image.putInt(0, 0x80371240);
        putInstructions(image, 0x40, code);
        putInstructions(image, 0x1000, rsp);
        return new N64Console(RomLoader.load(Files.write(directory.resolve("test.z64"), image.array())), directory);
    }

    private static void putInstructions(ByteBuffer image, int offset, int[] instructions) {
        image.position(offset);
        for (int instruction : instructions) image.putInt(instruction);
    }
}
