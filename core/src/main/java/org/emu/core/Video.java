// SPDX-License-Identifier: MIT
package org.emu.core;

public interface Video {
    int width();

    int height();

    /** Copies width × height pixels in row-major order, from the top-left pixel. */
    void copyArgbTo(int[] destination);
}
