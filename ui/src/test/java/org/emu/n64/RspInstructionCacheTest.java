// SPDX-License-Identifier: MIT
package org.emu.n64;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RspInstructionCacheTest {
    @Test
    void changedImemWordRunsAfterInvalidation() {
        byte[] sp = new byte[8192];
        var bus = new N64Memory(new byte[0x1100], N64Console.SaveType.SRAM);
        var rsp = new Rsp(bus, sp);
        rsp.reset();
        putWord(sp, 0x1000, 0x24080001); // addiu t0, zero, 1
        putWord(sp, 0x1004, 0xac080100); // sw t0, 0x100(zero)
        rsp.command(1);

        rsp.step(); // Populate the cached IMEM word at PC 0.
        putWord(sp, 0x1000, 0x2408002a); // Replace it with addiu t0, zero, 42.
        rsp.invalidateInstructions(0x1000, 4);
        rsp.setPc(0);
        rsp.step();
        rsp.step();

        assertEquals(42, sp[0x103] & 255);
    }

    @Test
    void sentinelEncodingIsFetchedAndRejectedAsUnsupported() {
        byte[] sp = new byte[8192];
        var bus = new N64Memory(new byte[0x1100], N64Console.SaveType.SRAM);
        var rsp = new Rsp(bus, sp);
        rsp.reset();
        putWord(sp, 0x1000, -1); // An unsupported word may remain a cache miss, but must still fault.
        rsp.command(1);

        assertThrows(UnsupportedOperationException.class, rsp::step);
    }

    private static void putWord(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) (value >>> 24);
        bytes[offset + 1] = (byte) (value >>> 16);
        bytes[offset + 2] = (byte) (value >>> 8);
        bytes[offset + 3] = (byte) value;
    }
}
