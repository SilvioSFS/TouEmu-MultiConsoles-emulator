package org.example.touemu.nds;

import org.example.touemu.core.Video;

import java.util.Arrays;
import java.util.Objects;

final class DsVideo implements Video {
    static final int WIDTH = 256;
    static final int HEIGHT = 192;
    private static final int WHITE = 0xffffffff;
    private static final int BLACK = 0xff000000;
    private final DsMemory memory;
    private final byte[][] banks = new byte[4][128 << 10];
    private final byte[] palette = new byte[2048];
    private final int[] engineA = new int[WIDTH * HEIGHT];
    private final int[] engineB = new int[WIDTH * HEIGHT];
    private final DsGeometry geometry = new DsGeometry();
    private NdsConsole.Layout layout = NdsConsole.Layout.VERTICAL;
    private boolean inverted;

    DsVideo(DsMemory memory) {
        this.memory = memory;
    }

    void reset() {
        for (byte[] bank : banks) Arrays.fill(bank, (byte) 0);
        Arrays.fill(palette, (byte) 0);
        geometry.reset();
    }

    void layout(NdsConsole.Layout layout, boolean inverted) {
        this.layout = Objects.requireNonNull(layout);
        this.inverted = inverted;
    }

    @Override
    public int width() {
        return layout == NdsConsole.Layout.HORIZONTAL ? WIDTH * 2 : WIDTH;
    }

    @Override
    public int height() {
        return layout == NdsConsole.Layout.VERTICAL ? HEIGHT * 2 : HEIGHT;
    }

    @Override
    public void copyArgbTo(int[] destination) {
        drawEngine(0, engineA);
        drawEngine(1, engineB);
        boolean aOnTop = (memory.videoRegister(0x304, 2) & 0x8000) != 0;
        int[] first = aOnTop != inverted ? engineA : engineB;
        int[] second = first == engineA ? engineB : engineA;
        if (layout == NdsConsole.Layout.HORIZONTAL) {
            for (int y = 0; y < HEIGHT; y++) {
                System.arraycopy(first, y * WIDTH, destination, y * WIDTH * 2, WIDTH);
                System.arraycopy(second, y * WIDTH, destination, y * WIDTH * 2 + WIDTH, WIDTH);
            }
        } else {
            System.arraycopy(first, 0, destination, 0, first.length);
            if (layout == NdsConsole.Layout.VERTICAL) {
                System.arraycopy(second, 0, destination, first.length, second.length);
            }
        }
    }

    private void drawEngine(int engine, int[] pixels) {
        int base = engine * 0x1000;
        int display = memory.videoRegister(base, 4);
        int mode = (display >>> 16) & 3;
        int power = memory.videoRegister(0x304, 2);
        if ((power & (engine == 0 ? 2 : 0x200)) == 0 || (power & 1) == 0) {
            Arrays.fill(pixels, BLACK);
            return;
        }
        boolean enabled = (display & 0x80) == 0;
        if (enabled && mode == 1) {
            Arrays.fill(pixels, color(rgb(palette, engine * 1024)));
            if ((display & 7) == 0) {
                for (int priority = 3; priority >= 0; priority--) {
                    for (int bg = 3; bg >= 0; bg--) {
                        int control = memory.videoRegister(base + 8 + bg * 2, 2);
                        if ((control & 3) != priority || (display & (0x100 << bg)) == 0) continue;
                        if (engine == 0 && bg == 0 && (display & 8) != 0) geometry.overlay(pixels);
                        else drawText(engine, bg, display, control, pixels);
                    }
                }
            }
        } else if (enabled && mode == 2 && engine == 0) {
            int bank = (display >>> 18) & 3;
            if (memory.videoRegister(0x240 + bank, 1) >>> 7 == 1
                    && (memory.videoRegister(0x240 + bank, 1) & 7) == 0) {
                for (int i = 0; i < pixels.length; i++) pixels[i] = color(rgb(banks[bank], i * 2));
            } else Arrays.fill(pixels, BLACK);
        } else Arrays.fill(pixels, WHITE);
    }

    private void drawText(int engine, int bg, int display, int control, int[] pixels) {
        int base = engine * 0x1000;
        int screenBase = ((control >>> 8) & 31) * 2048;
        int tileBase = ((control >>> 2) & 15) * 16384;
        if (engine == 0) {
            screenBase += ((display >>> 27) & 7) * 65536;
            tileBase += ((display >>> 24) & 7) * 65536;
        }
        int width = (control & 0x4000) == 0 ? 256 : 512;
        int height = (control & 0x8000) == 0 ? 256 : 512;
        int scrollX = memory.videoRegister(base + 0x10 + bg * 4, 2) & 511;
        int scrollY = memory.videoRegister(base + 0x12 + bg * 4, 2) & 511;
        boolean eightBit = (control & 0x80) != 0;
        for (int y = 0; y < HEIGHT; y++) {
            int sy = (y + scrollY) & (height - 1);
            for (int x = 0; x < WIDTH; x++) {
                int sx = (x + scrollX) & (width - 1);
                int block = (sx >>> 8) + (sy >>> 8) * (width >>> 8);
                int map = screenBase + block * 2048 + (((sy >>> 3) & 31) * 32 + ((sx >>> 3) & 31)) * 2;
                int tile = bgByte(engine, map) | (bgByte(engine, map + 1) << 8);
                int px = ((tile & 0x400) == 0 ? sx : ~sx) & 7;
                int py = ((tile & 0x800) == 0 ? sy : ~sy) & 7;
                int index = tileBase + (tile & 1023) * (eightBit ? 64 : 32) + (py * 8 + px) / (eightBit ? 1 : 2);
                int entry = bgByte(engine, index);
                if (!eightBit) entry = (entry >>> ((px & 1) * 4)) & 15;
                if (entry != 0) {
                    int selectedPalette = eightBit ? 0 : tile >>> 12;
                    pixels[y * WIDTH + x] = color(rgb(palette, engine * 1024 + selectedPalette * 32 + entry * 2));
                }
            }
        }
    }

    private int bgByte(int engine, int offset) {
        int value = 0;
        for (int bank = 0; bank < banks.length; bank++) {
            int control = memory.videoRegister(0x240 + bank, 1);
            if ((control & 128) == 0) continue;
            int mode = control & 7;
            int start = ((control >>> 3) & 3) * 131072;
            if (engine == 1) start = 0;
            if ((engine == 0 && mode == 1 || engine == 1 && mode == 4 && bank == 2)
                    && offset >= start && offset - start < banks[bank].length) {
                value |= banks[bank][offset - start] & 255;
            }
        }
        return value;
    }

    int readByte(int address) {
        if (address >= 0x05000000 && address < 0x05000800) return palette[address & 2047] & 255;
        if (address >= 0x06000000 && address < 0x06100000) return bgByte(0, address - 0x06000000);
        if (address >= 0x06200000 && address < 0x06300000) return bgByte(1, address - 0x06200000);
        int bank = lcdcBank(address);
        return bank < 0 ? 0 : banks[bank][address & 0x1ffff] & 255;
    }

    void writeByte(int address, int value) {
        if (address >= 0x05000000 && address < 0x05000800) {
            palette[address & 2047] = (byte) value;
            return;
        }
        int lcdc = lcdcBank(address);
        if (lcdc >= 0) {
            banks[lcdc][address & 0x1ffff] = (byte) value;
            return;
        }
        boolean engineB = address >= 0x06200000 && address < 0x06300000;
        if (!engineB && (address < 0x06000000 || address >= 0x06100000)) return;
        int offset = address - (engineB ? 0x06200000 : 0x06000000);
        for (int bank = 0; bank < banks.length; bank++) {
            int control = memory.videoRegister(0x240 + bank, 1);
            if ((control & 128) == 0) continue;
            int mode = control & 7;
            int start = engineB ? 0 : ((control >>> 3) & 3) * 131072;
            if ((engineB ? mode == 4 && bank == 2 : mode == 1)
                    && offset >= start && offset - start < banks[bank].length) {
                banks[bank][offset - start] = (byte) value;
            }
        }
    }

    private int lcdcBank(int address) {
        if (address < 0x06800000 || address >= 0x06880000) return -1;
        int bank = (address - 0x06800000) >>> 17;
        return (memory.videoRegister(0x240 + bank, 1) & 135) == 128 ? bank : -1;
    }

    void geometryCommand(int offset, int value) {
        geometry.command(offset, value);
    }

    private static int rgb(byte[] bytes, int address) {
        return (bytes[address] & 255) | ((bytes[address + 1] & 255) << 8);
    }

    static int color(int bgr) {
        int red = bgr & 31;
        int green = (bgr >>> 5) & 31;
        int blue = (bgr >>> 10) & 31;
        return BLACK | (expand(red) << 16) | (expand(green) << 8) | expand(blue);
    }

    private static int expand(int value) {
        return (value << 3) | (value >>> 2);
    }
}
