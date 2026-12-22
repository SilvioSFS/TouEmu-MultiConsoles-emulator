package org.example.touemu.nds;

import org.example.touemu.core.BootRom;
import org.example.touemu.core.InputState;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.*;

class DsHardwareTest {
    private static DsMemory memory() {
        var image = ByteBuffer.allocate(0x400).order(ByteOrder.LITTLE_ENDIAN);
        for (int offset : new int[]{0x20, 0x30}) {
            int address = offset == 0x20 ? 0x02000000 : 0x03800000;
            image.putInt(offset, 0x200).putInt(offset + 4, address).putInt(offset + 8, address).putInt(offset + 12, 4);
        }
        var none = BootRom.notRequired();
        var bus = new DsMemory(image.array(), new InputState(), new DsFirmware(none, none, none, ""), 512);
        bus.reset();
        return bus;
    }

    @Test
    void instructionInvalidationAndWriteBackAreVisibleAcrossCpus() {
        DsMemory bus = memory();
        int address = 0x02000100;
        bus.cpWrite(0x600, 0x0200002b);
        bus.cpWrite(0x201, 1);
        bus.cpWrite(0x200, 1);
        bus.cpWrite(0x300, 1);
        bus.write(1, address, 4, 123);
        assertEquals(123, bus.fetch(0, address, 4));
        assertEquals(123, bus.read(0, address, 4));
        bus.write(0, address, 4, 456);
        assertEquals(123, bus.read(1, address, 4));
        bus.cpWrite(0x7a1, address);
        assertEquals(456, bus.read(1, address, 4));
        assertEquals(123, bus.fetch(0, address, 4));
        bus.cpWrite(0x751, address);
        assertEquals(456, bus.fetch(0, address, 4));
        bus.cpWrite(0x910, 0x0200000a);
        bus.write(0, address, 4, 789);
        assertEquals(789, bus.read(0, address, 4));
        assertEquals(456, bus.read(1, address, 4));
    }

    @Test
    void remappedOverlappingVramPagesKeepBitwiseOrReads() {
        var bus = memory();
        bus.write(0, 0x04000240, 1, 0x81); // Bank A -> BG A at offset zero.
        bus.write(0, 0x04000242, 1, 0x82); // Bank C -> ARM7 VRAM.
        bus.write(0, 0x06000000, 1, 0x35);
        bus.video.arm7Write(0, 0xca);

        bus.write(0, 0x04000242, 1, 0x81); // Bank C now overlaps bank A in BG A.

        assertEquals(0xff, bus.video.readByte(0x06000000));
    }

    @Test
    void directBootCanWakeFromCp15WaitAndReturnFromVblankWithoutExternalBios() {
        var bus = memory();
        var cpu = new ArmCpu(bus, 0);
        int entry = 0x02000000;
        bus.write(0, entry, 4, 0xee070f90); // MCR p15,0,r0,c7,c0,4
        bus.write(0, entry + 4, 4, 0xe3a0102a); // MOV r1,#42
        bus.write(0, entry + 8, 4, 0xe58c1000); // STR r1,[ip]
        bus.write(0, 0x03003ffc, 4, entry + 16);
        bus.write(0, entry + 16, 4, 0xe12fff1e); // BX lr
        bus.write(0, 0x04000208, 4, 1);
        bus.write(0, 0x04000210, 4, 1);
        bus.write(0, 0x04000004, 2, 8);
        cpu.reset(entry);
        cpu.step();
        assertTrue(bus.halted[0]);
        for (int i = 0; i < 192 * 2; i++) bus.idle(2130);
        assertTrue(bus.pending[0]);
        cpu.step();
        assertFalse(bus.halted[0]);
        bus.write(0, 0x04000214, 4, 1);
        cpu.step();
        cpu.step();
        assertEquals(42, bus.read(0, entry, 4));
    }

    @Test
    void armAndThumbUnconditionalSelfBranchesAreRecognizedAsIdleLoops() {
        var armBus = memory();
        int armEntry = 0x02000100;
        armBus.write(0, armEntry, 4, 0xeafffffe); // ARM B .
        var arm = new ArmCpu(armBus, 0);
        arm.reset(armEntry);
        arm.step();
        assertTrue(arm.canFastForward());
        armBus.pending[0] = true;
        assertFalse(arm.canFastForward()); // An IRQ must return the core to the scheduler.

        var thumbBus = memory();
        int thumbEntry = 0x02000100;
        thumbBus.write(0, thumbEntry, 2, 0xe7fe); // Thumb B .
        var thumb = new ArmCpu(thumbBus, 0);
        thumb.reset(thumbEntry | 1);
        thumb.step();
        assertTrue(thumb.canFastForward());
    }

    @Test
    void timerDeadlineAndCascadeSurvivePartialReads() {
        var bus = memory();
        bus.write(0, 0x04000100, 4, 0x0081fffe); // two ticks at 1/64
        bus.write(0, 0x04000104, 4, 0x00c4ffff);
        assertEquals(75, bus.idle(75));
        assertEquals(0xffff, bus.read(0, 0x04000100, 2));
        assertEquals(53, bus.idle(128));
        assertEquals(16, bus.read(0, 0x04000214, 4) & 16);
        assertEquals(0xfffe, bus.read(0, 0x04000100, 2));
    }

    @Test
    void pendingFifoWordRaisesInterruptWhenReceiverEnablesIrq() {
        var bus = memory();
        bus.write(0, 0x04000184, 2, 0x8000);
        bus.write(0, 0x04000188, 4, 1234);
        bus.write(1, 0x04000185, 1, 0x84);
        assertEquals(1 << 18, bus.read(1, 0x04000214, 4));
        assertEquals(1234, bus.read(1, 0x04100000, 4));
    }

    @Test
    void spiReadsSequentialFirmwareBytesAndPowerRegisters() {
        byte[] firmware = new byte[262144];
        firmware[0x12345] = 42;
        firmware[0x12346] = 43;
        var serial = new DsSerial(firmware);
        serial.reset();
        serial.select(0x8900);
        for (int data : new int[]{3, 1, 0x23, 0x45, 0}) serial.transfer(0x8900, data);
        assertEquals(42, serial.response());
        serial.transfer(0x8100, 0);
        assertEquals(43, serial.response());
        serial.select(0x8800);
        serial.transfer(0x8800, 4);
        serial.transfer(0x8000, 2);
        serial.transfer(0x8800, 0x84);
        serial.transfer(0x8000, 0);
        assertEquals(2, serial.response());
    }

    @Test
    void rtcShiftsBothCommandOrdersAndBcdTime() {
        var serial = new DsSerial(null);
        serial.reset();
        assertEquals(2, rtc(serial, 0x61, 1));
        assertEquals(2, rtc(serial, 0x86, 1));
        int time = rtc(serial, 0x67, 3);
        for (int i = 0; i < 3; i++, time >>>= 8) {
            assertTrue((time & 15) <= 9);
            assertTrue((time & (i == 0 ? 63 : 255)) <= (i == 0 ? 0x23 : 0x59));
        }
    }

    private static int rtc(DsSerial serial, int command, int bytes) {
        serial.clockPins(0x72);
        serial.clockPins(0x76);
        for (int bit = 7; bit >= 0; bit--) {
            int data = command >>> bit & 1;
            serial.clockPins(0x74 | data);
            serial.clockPins(0x76 | data);
        }
        int result = 0;
        for (int bit = 0; bit < bytes * 8; bit++) {
            serial.clockPins(0x64);
            serial.clockPins(0x66);
            result |= (serial.clockPins() & 1) << bit;
        }
        return result;
    }

    @Test
    void serialFlashErasesOnlyTheSelectedSectorAndRestoresCapacity() {
        var device = new Eeprom(262144);
        for (int high : new int[]{1, 2}) {
            device.transfer(6);
            device.endTransfer();
            for (int data : new int[]{2, high, 0, 5, 123}) device.transfer(data);
            device.endTransfer();
        }
        device.transfer(6);
        device.endTransfer();
        for (int data : new int[]{0xd8, 1, 0, 0}) device.transfer(data);
        device.endTransfer();
        var restored = new Eeprom(512);
        restored.restore(device.contents());
        assertEquals(262144, restored.contents().length);
        assertEquals(255, restored.contents()[0x10005] & 255);
        assertEquals(123, restored.contents()[0x20005]);
        assertThrows(IllegalArgumentException.class, () -> restored.restore(new byte[3000]));
    }

    @Test
    void cartridgeRepeatDmaDrainsFull512ByteBlockAndRaisesCardIrq() {
        var rom = ByteBuffer.allocate(0x1000).order(ByteOrder.LITTLE_ENDIAN);
        for (int offset : new int[]{0x20, 0x30}) {
            int address = offset == 0x20 ? 0x02000000 : 0x03800000;
            rom.putInt(offset, 0x200).putInt(offset + 4, address).putInt(offset + 8, address).putInt(offset + 12, 4);
        }
        for (int i = 0; i < 512; i += 4) {
            rom.putInt(0x800 + i, 0x10000000 + i);
        }
        var none = BootRom.notRequired();
        var bus = new DsMemory(rom.array(), new InputState(), new DsFirmware(none, none, none, ""), 512);
        bus.reset();

        // Configure ARM9 DMA1 in DS cartridge slot mode (5), repeat, 32-bit, 1 word per trigger.
        bus.write(0, 0x040000bc, 4, 0x04100010);
        bus.write(0, 0x040000c0, 4, 0x02010000);
        bus.write(0, 0x040000c4, 4, 0xaf000001);

        // Enable card completion IRQ (AUXSPICNT bit 14) and issue 512-byte B7 read from 0x00000800.
        bus.write(0, 0x040001a0, 2, 0xc000);
        bus.write(0, 0x040001a8, 4, 0x080000b7); // cmd=B7, addr=00 00 08 00 (big-endian at 0x1a9..0x1ac)
        bus.write(0, 0x040001ac, 4, 0);
        bus.write(0, 0x040001a4, 4, 0xa1416017); // bit 31 busy, block size 1 (512 bytes)

        assertEquals(0, bus.read(0, 0x040001a4, 4) & 0x80800000);
        assertEquals(1 << 19, bus.read(0, 0x04000214, 4) & (1 << 19));
        assertEquals(0x10000000, bus.read(0, 0x02010000, 4));
        assertEquals(0x100001fc, bus.read(0, 0x020101fc, 4));
    }

    @Test
    void twoDimensionalBitmapSpriteUses256PixelStrideWhenBit6IsZero() {
        var bus = memory();
        bus.write(0, 0x04000304, 2, 0x820f); // Engine A on top, both 2D engines on.
        bus.write(0, 0x04000240, 1, 0x82);   // Bank A -> OBJ A.
        bus.write(0, 0x04000000, 4, 0x00011020); // Mode 0, display mode 1, OBJ on, 2D 256px bitmap (bit5=1, bit6=0).

        // OAM entry 0: 8x8 bitmap OBJ at (0,0), tile index 1 (tileX=8, tileY=0), alpha=15.
        bus.write(0, 0x07000000, 2, 0x0c00);
        bus.write(0, 0x07000002, 2, 0x0000);
        bus.write(0, 0x07000004, 2, 0xf001);

        // Row 0, col 8 -> green (0x83e0); Row 1, col 8 (256px stride = +512 bytes) -> red (0x801f).
        bus.write(0, 0x06400000 + 8 * 2, 2, 0x83e0);
        bus.write(0, 0x06400000 + (256 + 8) * 2, 2, 0x801f);

        int[] pixels = new int[256 * 384];
        bus.video.copyArgbTo(pixels);
        assertEquals(0xff00ff00, pixels[0]);
        assertEquals(0xffff0000, pixels[256]);
    }

    @Test
    void displayCaptureCopiesEngineAToLcdcVramAtVblankAndClearsEnableBit() {
        var bus = memory();
        bus.write(0, 0x04000304, 2, 0x820f); // Engine A on top.
        bus.write(0, 0x04000000, 4, 0x00010000); // Normal display, backdrop color from palette 0.
        bus.write(0, 0x05000000, 2, 0x001f); // Pure red backdrop.
        bus.write(0, 0x04000242, 1, 0x80);   // Bank C -> LCDC.
        bus.write(0, 0x04000064, 4, 0x80320010); // Capture 256x192 Source A -> Bank C, EVA=16.

        // Advance to line 192 (VBlank).
        for (int i = 0; i < 192 * 2; i++) bus.idle(2130);

        assertEquals(0, bus.read(0, 0x04000064, 4) & 0x80000000); // Bit 31 cleared at VBlank.
        // Bank C LCDC starts at 0x06840000; pixel (0,0) should be BGR555 red with bit 15 set (0x801f).
        int captured = bus.video.readByte(0x06840000) | (bus.video.readByte(0x06840001) << 8);
        assertEquals(0x801f, captured);
    }

    @Test
    void ds3dBoxPosAndVecTestUpdateHardwareResultRegisters() {
        var bus = memory();
        // Reset projection & position matrices to identity.
        bus.write(0, 0x04000440, 4, 0); // MTX_MODE = Projection
        bus.write(0, 0x04000454, 4, 0); // MTX_IDENTITY
        bus.write(0, 0x04000440, 4, 2); // MTX_MODE = Position + Vector
        bus.write(0, 0x04000454, 4, 0); // MTX_IDENTITY

        // BOX_TEST inside view frustum: origin (-0.25, -0.25, -0.25), size (0.5, 0.5, 0.5) in 4.12 fixed point.
        int negQuarter = (-1024) & 0xffff;
        int half = 2048;
        bus.write(0, 0x040005c0, 4, (negQuarter << 16) | negQuarter);
        bus.write(0, 0x040005c0, 4, (half << 16) | negQuarter);
        bus.write(0, 0x040005c0, 4, (half << 16) | half);
        assertEquals(2, bus.read(0, 0x04000600, 4) & 2);

        // BOX_TEST completely outside view frustum: origin (2.0, 2.0, 0.0), size (0.5, 0.5, 0.5).
        int two = 8192;
        bus.write(0, 0x040005c0, 4, (two << 16) | two);
        bus.write(0, 0x040005c0, 4, (half << 16) | 0);
        bus.write(0, 0x040005c0, 4, (half << 16) | half);
        assertEquals(0, bus.read(0, 0x04000600, 4) & 2);

        // POS_TEST at (0.5, -0.25, 0.25) -> clip coords should match identity transform.
        bus.write(0, 0x040005c4, 4, (negQuarter << 16) | half);
        bus.write(0, 0x040005c4, 4, 1024);
        assertEquals(2048, bus.read(0, 0x04000620, 4));
        assertEquals(-1024, bus.read(0, 0x04000624, 4));
        assertEquals(1024, bus.read(0, 0x04000628, 4));
        assertEquals(4096, bus.read(0, 0x0400062c, 4));

        // VEC_TEST with 10-bit signed normal (0, 0, +0.5 -> +256) under identity direction matrix.
        bus.write(0, 0x040005c8, 4, (256 & 0x3ff) << 20);
        assertEquals(0, (short) bus.read(0, 0x04000630, 2));
        assertEquals(0, (short) bus.read(0, 0x04000632, 2));
        assertEquals(2048, (short) bus.read(0, 0x04000634, 2));
    }

    @Test
    void ds3dLightingCullingAlphaBlendClearColorAndNearClippingWork() {
        var bus = memory();
        // Configure 2D+3D output: Engine A on top, BG0 enabled with 3D bit (bit 3).
        bus.write(0, 0x04000304, 2, 0x820f);
        bus.write(0, 0x04000000, 4, 0x00010108); // BG0 on + 3D on
        bus.write(0, 0x04000060, 2, 0x0008);     // DISP3DCNT: alpha blending enabled (bit 3)
        bus.write(0, 0x04000350, 4, 0x001f7c00); // CLEAR_COLOR: opaque pure blue (B=31, alpha=31)
        bus.write(0, 0x04000354, 2, 0x7fff);     // CLEAR_DEPTH: max depth

        // Identity matrices + full screen viewport (0,0)-(255,191).
        bus.write(0, 0x04000440, 4, 0);
        bus.write(0, 0x04000454, 4, 0);
        bus.write(0, 0x04000440, 4, 2);
        bus.write(0, 0x04000454, 4, 0);
        bus.write(0, 0x04000580, 4, (191 << 24) | (255 << 16));

        // Light 0 pointing along (0, 0, -1), pure white; diffuse pure red, ambient black.
        int negHalf = (-256) & 0x3ff;
        bus.write(0, 0x040004c8, 4, negHalf << 20); // LIGHT_VECTOR 0: (0,0,-0.5)
        bus.write(0, 0x040004cc, 4, 0x7fff);        // LIGHT_COLOR 0: white
        bus.write(0, 0x040004c0, 4, 0x001f);        // DIF_AMB: diffuse red (31,0,0), ambient 0
        bus.write(0, 0x040004c4, 4, 0x0000);        // SPE_EMI: 0

        // Draw translucent front+back triangle with light 0 enabled, alpha=16 (~50% blend with blue clear color).
        // Vertex 0 is behind near plane (z=-2.0) to exercise clip-space clipping too.
        bus.write(0, 0x040004a4, 4, (16 << 16) | 0xc1); // alpha=16, front+back, light 0
        bus.write(0, 0x04000500, 4, 0); // BEGIN_VTXS: triangles
        int posHalf = 256 & 0x3ff;
        bus.write(0, 0x04000484, 4, posHalf << 20); // NORMAL (0,0,+0.5) facing light 0 -> dot = 0.25..1 -> lit!
        // Use full unit-ish normal (0,0,+511) & light (0,0,-511) for strong red.
        bus.write(0, 0x040004c8, 4, ((-511) & 0x3ff) << 20);
        bus.write(0, 0x04000484, 4, (511 & 0x3ff) << 20);
        // Fullscreen-covering triangle with one vertex at z = -1.5 (behind w=1 near plane).
        bus.write(0, 0x0400048c, 4, ((-4096 & 0xffff) << 16) | (-4096 & 0xffff)); // (-1, -1)
        bus.write(0, 0x0400048c, 4, (-6144) & 0xffff);                           // z = -1.5
        bus.write(0, 0x0400048c, 4, ((-4096 & 0xffff) << 16) | (4096 & 0xffff)); // (+1, -1)
        bus.write(0, 0x0400048c, 4, 0);                                          // z = 0
        bus.write(0, 0x0400048c, 4, ((4096 & 0xffff) << 16) | (0 & 0xffff));     // (0, +1)
        bus.write(0, 0x0400048c, 4, 0);                                          // z = 0
        bus.write(0, 0x04000504, 4, 0); // END_VTXS
        bus.write(0, 0x04000540, 4, 0); // SWAP_BUFFERS

        // First VBlank promotes SWAP_BUFFERS back->front; second VBlank renders the new front buffer.
        for (int i = 0; i < (192 + 263) * 2; i++) bus.idle(2130);
        int[] pixels = new int[256 * 384];
        bus.video.copyArgbTo(pixels);

        // Corner (0, 0) outside triangle should show CLEAR_COLOR blue.
        assertEquals(0xff0000ff, pixels[0]);
        // Center (128, 96) inside clipped translucent lit triangle should blend red over blue (both R > 80 and B > 80).
        int center = pixels[96 * 256 + 128];
        int r = (center >>> 16) & 0xff;
        int b = center & 0xff;
        assertTrue(r > 80 && b > 80, String.format("Expected red+blue blend at center, got %08x", center));

        // Now verify culling: draw same-winding triangle with both front & back disabled -> pixel stays clear blue.
        bus.write(0, 0x040004a4, 4, (31 << 16) | 0x00); // neither front nor back rendered
        bus.write(0, 0x04000500, 4, 0);
        bus.write(0, 0x04000480, 4, 0x03e0); // bright green
        bus.write(0, 0x0400048c, 4, ((-4096 & 0xffff) << 16) | (-4096 & 0xffff));
        bus.write(0, 0x0400048c, 4, 0);
        bus.write(0, 0x0400048c, 4, ((-4096 & 0xffff) << 16) | (4096 & 0xffff));
        bus.write(0, 0x0400048c, 4, 0);
        bus.write(0, 0x0400048c, 4, ((4096 & 0xffff) << 16) | 0);
        bus.write(0, 0x0400048c, 4, 0);
        bus.write(0, 0x04000504, 4, 0);
        bus.write(0, 0x04000540, 4, 0);
        for (int i = 0; i < 263 * 4; i++) bus.idle(2130);
        bus.video.copyArgbTo(pixels);
        assertEquals(0xff0000ff, pixels[96 * 256 + 128]);
    }

    @Test
    void flash256KiBPageErasePageWriteAndStaleEepromMigrationWork() {
        Eeprom flash = new Eeprom(262144);
        // Simulate stale 64 KiB EEPROM save file on disk for a known 256 KiB Flash game (e.g. Metroid Prime Hunters)
        byte[] staleEeprom = new byte[65536];
        staleEeprom[0] = 0x12;
        flash.restore(staleEeprom, true);
        assertEquals(262144, flash.contents().length, "Flash chip must not shrink back to 64 KiB EEPROM");
        assertEquals((byte) 0xff, flash.contents()[0], "Incompatible EEPROM->Flash migration must start clean 0xFF");

        // Verify JEDEC ID 0x9F returns 0x20 0x40 0x12 for 256 KiB ST M45PE20
        flash.transfer(0x9f);
        assertEquals(0x20, flash.transfer(0));
        assertEquals(0x40, flash.transfer(0));
        assertEquals(0x12, flash.transfer(0));
        flash.endTransfer();

        // Write 0x5A at offset 0x000100 with Page Program (0x02), then partial Page Write (0x0A) at 0x000110 -> must NOT wipe 0x000100!
        flash.transfer(0x06); flash.endTransfer(); // WREN
        flash.transfer(0x02); flash.transfer(0x00); flash.transfer(0x01); flash.transfer(0x00); flash.transfer(0x5a); flash.endTransfer();
        flash.transfer(0x06); flash.endTransfer(); // WREN
        flash.transfer(0x0a); flash.transfer(0x00); flash.transfer(0x01); flash.transfer(0x10); flash.transfer(0xa5); flash.endTransfer();
        assertEquals(0x5a, flash.contents()[0x100] & 0xff, "Partial Page Write 0x0A must preserve earlier bytes in page");
        assertEquals(0xa5, flash.contents()[0x110] & 0xff, "Page Write 0x0A must write target byte");

        // Page Erase (0xDB) erases the 256-byte page back to 0xFF without affecting the next page
        flash.transfer(0x06); flash.endTransfer(); // WREN
        flash.transfer(0x02); flash.transfer(0x00); flash.transfer(0x02); flash.transfer(0x00); flash.transfer(0x33); flash.endTransfer();
        flash.transfer(0x06); flash.endTransfer(); // WREN
        flash.transfer(0xdb); flash.transfer(0x00); flash.transfer(0x01); flash.transfer(0x00); flash.endTransfer();
        assertEquals(0xff, flash.contents()[0x100] & 0xff, "Page Erase 0xDB must erase page 0x100");
        assertEquals(0xff, flash.contents()[0x110] & 0xff, "Page Erase 0xDB must erase full 256-byte page");
        assertEquals(0x33, flash.contents()[0x200] & 0xff, "Page Erase 0xDB must not touch adjacent page 0x200");
    }
}
