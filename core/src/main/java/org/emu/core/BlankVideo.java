// SPDX-License-Identifier: MIT
package org.emu.core;

import java.util.Arrays;

/** Native-size placeholder display for consoles whose video hardware is pending. */
public final class BlankVideo implements Video {
    private final int width;
    private final int height;
    private final int[] pixels;

    public BlankVideo(int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("As dimensões do vídeo devem ser positivas.");
        }
        this.width = width;
        this.height = height;
        pixels = new int[Math.multiplyExact(width, height)];
        clear();
    }

    @Override
    public int width() {
        return width;
    }

    @Override
    public int height() {
        return height;
    }

    @Override
    public void copyArgbTo(int[] destination) {
        System.arraycopy(pixels, 0, destination, 0, pixels.length);
    }

    public void clear() {
        Arrays.fill(pixels, 0xFF000000);
    }
}
