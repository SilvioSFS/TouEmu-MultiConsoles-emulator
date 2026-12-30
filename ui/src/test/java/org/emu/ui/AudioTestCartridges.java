// SPDX-License-Identifier: MIT
package org.emu.ui;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Tiny original programs assembled in memory to exercise the emulated audio registers. */
final class AudioTestCartridges {
    private AudioTestCartridges() {
    }

    static byte[] nes() {
        ByteBuffer rom = littleEndian(16 + 32 * 1024);
        rom.put(new byte[] {'N', 'E', 'S', 0x1A, 2, 0}); // NROM, 32 KiB PRG and CHR RAM.
        rom.position(16);
        bytes(rom, 0x78); // SEI
        nesWrite(rom, 0x2000, 0x00);
        nesWrite(rom, 0x2001, 0x00);
        nesWrite(rom, 0x4015, 0x0F);
        nesWrite(rom, 0x4000, 0xBF);
        nesWrite(rom, 0x4002, 0xFD);
        nesWrite(rom, 0x4003, 0x08);
        nesWrite(rom, 0x4004, 0x7C);
        nesWrite(rom, 0x4006, 0x98);
        nesWrite(rom, 0x4007, 0x08);
        nesWrite(rom, 0x4008, 0xFF);
        nesWrite(rom, 0x400A, 0x7F);
        nesWrite(rom, 0x400B, 0x08);
        nesWrite(rom, 0x400C, 0x3C);
        nesWrite(rom, 0x400E, 0x04);
        nesWrite(rom, 0x400F, 0x08);
        nesWrite(rom, 0x4010, 0x4F); // Repeat the DMC sample at $C000.
        nesWrite(rom, 0x4011, 0x40);
        nesWrite(rom, 0x4012, 0x00);
        nesWrite(rom, 0x4013, 0x04);
        nesWrite(rom, 0x4015, 0x1F);
        nesWrite(rom, 0x2006, 0x3F);
        nesWrite(rom, 0x2006, 0x00);
        nesWrite(rom, 0x2007, 0x16); // Set a visible backdrop color.
        int loop = 0x8000 + rom.position() - 16;
        bytes(rom, 0x4C, loop & 0xFF, loop >>> 8);
        for (int i = 0; i < 65; i++) {
            rom.put(16 + 0x4000 + i, (byte) (i % 2 == 0 ? 0xFF : 0));
        }
        rom.putShort(16 + 0x7FFC, (short) 0x8000);
        return rom.array();
    }

    static byte[] gbc() {
        ByteBuffer rom = littleEndian(32 * 1024);
        rom.position(0x100);
        bytes(rom, 0xC3, 0x50, 0x01); // JP $0150, leaving the cartridge header intact.
        rom.put(0x143, (byte) 0x80);
        rom.position(0x150);
        gbWrite(rom, 0x26, 0x80); // NR52: sound power.
        gbWrite(rom, 0x24, 0x77);
        gbWrite(rom, 0x25, 0xFF);
        gbWrite(rom, 0x10, 0);
        gbWrite(rom, 0x11, 0x80);
        gbWrite(rom, 0x12, 0xF0);
        gbWrite(rom, 0x13, 0x40);
        gbWrite(rom, 0x14, 0x87);
        gbWrite(rom, 0x16, 0xC0);
        gbWrite(rom, 0x17, 0xD0);
        gbWrite(rom, 0x18, 0x30);
        gbWrite(rom, 0x19, 0x87);
        gbWrite(rom, 0x1A, 0x00);
        for (int i = 0; i < 16; i++) {
            gbWrite(rom, 0x30 + i, i < 8 ? 0xFF : 0);
        }
        gbWrite(rom, 0x1A, 0x80);
        gbWrite(rom, 0x1C, 0x20);
        gbWrite(rom, 0x1D, 0xA0);
        gbWrite(rom, 0x1E, 0x87);
        gbWrite(rom, 0x21, 0xF0);
        gbWrite(rom, 0x22, 0x13);
        gbWrite(rom, 0x23, 0x80);
        bytes(rom, 0x18, 0xFE); // JR to itself while the APU keeps running.

        byte[] image = rom.array();
        int checksum = 0;
        for (int i = 0x134; i <= 0x14C; i++) {
            checksum -= (image[i] & 0xFF) + 1;
        }
        image[0x14D] = (byte) checksum;
        return image;
    }

    static byte[] gba() {
        ByteBuffer rom = littleEndian(4096);
        rom.putInt(0xEA00002E); // Branch to $080000C0.
        rom.put(0xB2, (byte) 0x96);
        rom.put(0xBD, (byte) (-0x96 - 0x19));
        rom.position(0xC0);
        rom.putInt(0xE3A01301); // MOV R1, #$04000000 (I/O registers).
        gbaWrite(rom, 0x84, 0x0080, false);
        gbaWrite(rom, 0x80, 0xFF77, false);
        gbaWrite(rom, 0x82, 0xBB0E, false);
        gbaWrite(rom, 0x88, 0x0200, false);
        gbaWrite(rom, 0x60, 0, false);
        gbaWrite(rom, 0x62, 0xF080, false);
        gbaWrite(rom, 0x64, 0x8700, false);
        gbaWrite(rom, 0x68, 0xD0C0, false);
        gbaWrite(rom, 0x6C, 0x8780, false);
        for (int bank = 0; bank < 2; bank++) {
            gbaWrite(rom, 0x70, bank << 6, false);
            for (int i = 0; i < 8; i++) {
                gbaWrite(rom, 0x90 + i * 2, i < 4 ? 0xFFFF : 0, false);
            }
        }
        gbaWrite(rom, 0x70, 0x80, false);
        gbaWrite(rom, 0x72, 0x2000, false);
        gbaWrite(rom, 0x74, 0x8700, false);
        gbaWrite(rom, 0x78, 0xF000, false);
        gbaWrite(rom, 0x7C, 0x8013, false);

        // Timed DMA refills each FIFO from its own 32-byte sample pattern in the ROM.
        int directSoundA = 0xE00;
        int directSoundB = 0xE20;
        gbaWrite(rom, 0x0BC, 0x08000000 + directSoundA, true);
        gbaWrite(rom, 0x0C0, 0x040000A0, true);
        gbaWrite(rom, 0x0C6, 0xB740, false);
        gbaWrite(rom, 0x0C8, 0x08000000 + directSoundB, true);
        gbaWrite(rom, 0x0CC, 0x040000A4, true);
        gbaWrite(rom, 0x0D2, 0xB740, false);
        gbaWrite(rom, 0x100, 0xFC00, false);
        gbaWrite(rom, 0x102, 0x80, false);
        rom.putInt(0xEAFFFFFE); // Branch to itself.
        Arrays.fill(rom.array(), directSoundA, directSoundB, (byte) 0x20);
        Arrays.fill(rom.array(), directSoundB, directSoundB + 32, (byte) 0x30);
        rom.putInt(directSoundA, 0xB0E04060);
        rom.putInt(directSoundB, 0xD060E020);
        return rom.array();
    }

    private static ByteBuffer littleEndian(int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void bytes(ByteBuffer out, int... values) {
        for (int value : values) {
            out.put((byte) value);
        }
    }

    private static void nesWrite(ByteBuffer rom, int address, int value) {
        bytes(rom, 0xA9, value, 0x8D, address & 0xFF, address >>> 8); // LDA #value; STA address.
    }

    private static void gbWrite(ByteBuffer rom, int register, int value) {
        bytes(rom, 0x3E, value, 0xE0, register); // LD A,value; LDH [$FF00+register],A.
    }

    private static void gbaWrite(ByteBuffer rom, int register, int value, boolean word) {
        rom.putInt(0xE59F0000); // LDR R0, [PC].
        rom.putInt(0xEA000000); // Skip the literal.
        rom.putInt(value);
        // ARM STRH has an eight-bit immediate offset. Add 0x100 to R1 for timer registers.
        boolean timerRegister = !word && register >= 0x100;
        if (timerRegister) {
            rom.putInt(0xE2811C01); // ADD R1,R1,#$100.
        }
        rom.putInt(word ? 0xE5810000 | register
                : 0xE1C100B0 | ((register & 0xF0) << 4) | (register & 0x0F));
        if (timerRegister) {
            rom.putInt(0xE2411C01); // SUB R1,R1,#$100.
        }
    }
}
