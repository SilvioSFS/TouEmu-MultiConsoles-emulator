// SPDX-License-Identifier: MIT
package org.emu.core;

public interface Cpu {
    void reset();

    /** Steps the CPU and returns the number of elapsed CPU clock cycles. */
    int step();
}
