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
}
