// SPDX-License-Identifier: MIT
package org.emu.n64;

import org.emu.core.RomLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class N64SessionTest {
    @TempDir Path directory;

    private N64Console open(char region, N64Console.SaveType type) throws IOException {
        ByteBuffer cart = ByteBuffer.allocate(4096);
        cart.putInt(0, 0x80371240).put(0x3e, (byte) region);
        cart.putInt(0x40, 0x1000ffff); // Self-branch and NOP.
        var rom = RomLoader.load(Files.write(directory.resolve("clock.z64"), cart.array()));
        return new N64Console(rom, directory, type);
    }

    @Test
    void normalExecutionClocksStereoAudioWithoutHelpFromTheFrontend() throws IOException {
        int frames = 120;
        for (char region : new char[]{'P', 'E', 'B'}) {
            try (var console = open(region, N64Console.SaveType.SRAM)) {
                boolean pal = region == 'P';
                assertEquals(pal ? 50 : 60_000.0 / 1001.0, console.frameRate(), 0.000001);
                for (int hz : new int[]{44100, 48000}) {
                    console.reset();
                    console.audio().setSampleRate(hz);
                    short[] pcm = new short[4096];
                    long samples = 0;
                    for (int frame = 0; frame < frames; frame++) {
                        console.runFrame();
                        samples += console.audio().drainSamples(pcm);
                    }
                    long cycles = pal ? (long) 46_875_000 * frames / 50
                            : (long) 46_875_000 * 1001 * frames / 60_000;
                    assertEquals(2 * (cycles * hz / 46_875_000), samples);
                }
                console.reset();
                assertEquals(0, console.audio().drainSamples(new short[4096]));
            }
        }
    }

    @Test
    void allSaveTypesKeepTheirSizeAndControllerPaksWhenReopened() throws IOException {
        for (var type : N64Console.SaveType.values()) {
            int expectedCapacity = type == N64Console.SaveType.AUTO ? N64Console.SaveType.SRAM.capacity : type.capacity;
            byte[] data;
            try (var console = open('E', type)) {
                data = console.batteryData();
                assertEquals(expectedCapacity + 4 * 32768, data.length);
                data[expectedCapacity - 1] = 77;
                data[data.length - 1] = 45;
                console.store(directory, data);
            }
            try (var reopened = open('E', N64Console.SaveType.SRAM)) {
                reopened.restoreBatteryData(reopened.load(directory).orElseThrow());
                reopened.reset();
                assertArrayEquals(data, reopened.batteryData());
                assertThrows(IllegalArgumentException.class, () -> reopened.restoreBatteryData(new byte[768]));
            }
        }
    }

    @Test
    void autoDetectsSaveTypeFromAdvancedHeaderAndCommercialGameIds() throws IOException {
        byte[] sm64 = headerRom('N', 'S', 'M', 'E', 0);
        assertEquals(N64Console.SaveType.EEPROM_4K, N64SaveDetector.detect(sm64));

        byte[] dk64 = headerRom('N', 'D', 'O', 'E', 0);
        assertEquals(N64Console.SaveType.EEPROM_16K, N64SaveDetector.detect(dk64));

        byte[] oot = headerRom('N', 'Z', 'L', 'E', 0);
        assertEquals(N64Console.SaveType.SRAM, N64SaveDetector.detect(oot));

        byte[] mm = headerRom('N', 'Z', 'S', 'E', 0);
        assertEquals(N64Console.SaveType.FLASHRAM, N64SaveDetector.detect(mm));

        byte[] homebrewFlash = headerRom('N', 'E', 'D', 'E', 0x50);
        assertEquals(N64Console.SaveType.FLASHRAM, N64SaveDetector.detect(homebrewFlash));

        byte[] homebrewEep16 = headerRom('N', 'E', 'D', 'E', 0x20);
        assertEquals(N64Console.SaveType.EEPROM_16K, N64SaveDetector.detect(homebrewEep16));

        byte[] unknown = headerRom('N', 'Q', 'Q', 'E', 0);
        assertEquals(N64Console.SaveType.SRAM, N64SaveDetector.detect(unknown));

        var rom = RomLoader.load(Files.write(directory.resolve("mm.z64"), mm));
        try (var console = new N64Console(rom, directory, N64Console.SaveType.AUTO)) {
            assertEquals(N64Console.SaveType.FLASHRAM, console.activeSaveType());
            assertEquals(N64Console.SaveType.FLASHRAM.capacity + 4 * 32768, console.batteryData().length);
        }
    }

    private static byte[] headerRom(char category, char id0, char id1, char region, int version) {
        ByteBuffer cart = ByteBuffer.allocate(4096);
        cart.putInt(0, 0x80371240);
        cart.put(0x3b, (byte) category);
        cart.put(0x3c, (byte) id0);
        cart.put(0x3d, (byte) id1);
        cart.put(0x3e, (byte) region);
        cart.put(0x3f, (byte) version);
        cart.putInt(0x40, 0x1000ffff);
        return cart.array();
    }

    @Test
    void audioStatusReportsFullMirrorAndDmaEnableBits() {
        byte[] ram = new byte[4096];
        var audio = new N64Audio(ram, () -> { }, 1);
        assertEquals(0, audio.read(12));
        audio.write(8, 1); // AI_CONTROL DMA enable
        assertEquals(0x02000000, audio.read(12));
        audio.write(0, 0);
        audio.write(4, 16); // Queue slot 1 -> busy
        assertEquals(0x42000000, audio.read(12));
        audio.write(4, 16); // Queue slot 2 -> busy + full (bit 31 and bit 0)
        assertEquals(0xc2000001, audio.read(12));
    }

    @Test
    void joybusEepromUsesEightByteBlocksOnTheFifthChannel() {
        for (int capacity : new int[]{512, 2048}) {
            var pif = new Pif(new CartridgeSave(capacity));
            byte[] ram = new byte[64];
            send(pif, ram, 1, 3, 0);
            assertEquals(capacity == 512 ? 0x80 : 0xc0, ram[8] & 255);
            byte[] payload = {1, 2, 3, 4, 5, 6, 7, 8};
            ram[7] = (byte) (capacity / 8 - 1);
            System.arraycopy(payload, 0, ram, 8, 8);
            send(pif, ram, 10, 1, 5);
            assertEquals(0, ram[16]);
            pif.reset();
            Arrays.fill(ram, 8, 16, (byte) 0);
            send(pif, ram, 2, 8, 4);
            assertArrayEquals(payload, Arrays.copyOfRange(ram, 8, 16));
            if (capacity == 512) {
                ram[7] = 64;
                send(pif, ram, 2, 8, 4);
                assertEquals(0x88, ram[5] & 255);
            }
        }
    }

    private static void send(Pif pif, byte[] ram, int tx, int rx, int command) {
        ram[4] = (byte) tx;
        ram[5] = (byte) rx;
        ram[6] = (byte) command;
        ram[6 + tx + rx] = (byte) 0xfe;
        ram[63] = 1;
        pif.execute(ram);
    }

    @Test
    void flashRamProgramsByPiDmaAndErasesOnlyTheSelectedSector() {
        var bus = new N64Memory(new byte[4096], N64Console.SaveType.FLASHRAM);
        bus.reset();
        int command = 0x08010000;
        bus.write(command, 4, 0xe1000000);
        assertEquals(0x1111800100c2001eL, bus.read(0x08000000, 8));
        for (int page : new int[]{0, 128}) {
            bus.write(command, 4, 0xb4000000);
            bus.write(0x100, 4, 0x12345678);
            dma(bus, false, 0);
            bus.write(command, 4, 0xa5000000 | page);
        }
        bus.write(command, 4, 0x4b000081);
        bus.write(command, 4, 0x78000000);
        bus.write(command, 4, 0xd2000000);
        assertEquals(0x008c008c, bus.read(0x08000000, 4));
        bus.write(command, 4, 0xf0000000);
        dma(bus, true, 128 * 64);
        assertEquals(0xffffffffL, bus.read(0x100, 4));
        dma(bus, true, 0);
        assertEquals(0x12345678, bus.read(0x100, 4));
    }

    private static void dma(N64Memory bus, boolean read, int offset) {
        bus.write(0x04600000, 4, 0x100);
        bus.write(0x04600004, 4, 0x08000000 + offset);
        bus.write(read ? 0x0460000c : 0x04600008, 4, 127);
    }

    @Test
    void translationMissEntersGuestRefillHandlerWithBadAddressAndEpc() {
        var bus = new N64Memory(new byte[4096], N64Console.SaveType.SRAM);
        var cpu = new MipsCpu(bus);
        cpu.reset(0x80000400);
        bus.write(0x400, 4, 0x8c080044); // lw t0, 68(zero)
        int[] handler = {0x3c088000, 0x40094000, 0xad090200, 0x40097000, 0xad090204};
        for (int i = 0; i < handler.length; i++) bus.write(4 * i, 4, handler[i]);
        cpu.run(6);
        assertEquals(0x44, bus.read(0x200, 4));
        assertEquals(0x80000400L, bus.read(0x204, 4));
    }

    @Test
    void storeConditionalRequiresAnActiveReservation() {
        var bus = new N64Memory(new byte[4096], N64Console.SaveType.SRAM);
        var cpu = new MipsCpu(bus);
        cpu.reset(0x80000000);
        int[] code = {0x3c088000, 0xc1090200, 0x25290001, 0xe1090200, 0xad090204, 0xe1090200, 0xad090208};
        for (int i = 0; i < code.length; i++) bus.write(4 * i, 4, code[i]);
        bus.write(0x200, 4, 41);
        cpu.run(code.length);
        assertEquals(42, bus.read(0x200, 4));
        assertEquals(1, bus.read(0x204, 4));
        assertEquals(0, bus.read(0x208, 4));
    }
}
