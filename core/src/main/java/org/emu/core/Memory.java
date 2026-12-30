// SPDX-License-Identifier: MIT
package org.emu.core;

public interface Memory {
    /** Returns an unsigned byte in the range 0 to 255. */
    int read8(int address);

    void write8(int address, int value);
}
