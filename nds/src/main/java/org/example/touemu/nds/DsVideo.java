package org.example.touemu.nds;

import org.example.touemu.core.StateCodec;
import org.example.touemu.core.Video;

import java.util.Arrays;
import java.util.Objects;

final class DsVideo implements Video {
    static final int WIDTH = 256;
    static final int HEIGHT = 192;
    private static final int WHITE = 0xffffffff;
    private static final int BLACK = 0xff000000;
    private final DsMemory memory;
    // Each page selects the banks wired to that 16 KiB region. Overlapping banks read as a bitwise OR.
    private static final int[] LCD = {0, 8, 16, 24, 32, 36, 37, 38, 40};
    private static final int BG_A = 0, BG_B = 32, OBJ_A = 40, OBJ_B = 56, LCDC = 64;
    private static final int TEXTURE = 105, TEX_PAL = 137, ARM7 = 143;
    private static final byte[][] BANKS_BY_MASK = bankIndices();
    private final byte[][] banks = new byte[9][];
    private final int[] pages = new int[159];
    private final byte[][] direct = new byte[159][];
    // Overlapping VRAM mappings are resolved when bank controls change, not once per pixel.
    private final byte[][][] mappedBanks = new byte[159][][];
    private final byte[][][] banksByMask = new byte[BANKS_BY_MASK.length][][];
    // Address masks for pages wired to a single VRAM bank; avoids loading each bank's length per pixel.
    private final int[] directMasks = new int[159];
    private final byte[] oam = new byte[2048];
    private final int[] spriteColor = new int[WIDTH * HEIGHT];
    private final byte[] spritePriority = new byte[WIDTH * HEIGHT];
    private final byte[] palette = new byte[2048];
    private final int[] engineA = new int[WIDTH * HEIGHT];
    private final int[] engineB = new int[WIDTH * HEIGHT];
    private final DsGeometry geometry = new DsGeometry(this);
    private boolean rendered;
    private NdsConsole.Layout layout = NdsConsole.Layout.VERTICAL;
    private boolean inverted;

    DsVideo(DsMemory memory) {
        this.memory = memory;
        for (int i = 0; i < banks.length; i++) {
            int end = i == 8 ? 41 : LCD[i + 1];
            banks[i] = new byte[(end - LCD[i]) << 14];
        }
        banksByMask[0] = new byte[0][];
        Arrays.fill(mappedBanks, banksByMask[0]);
    }

    void reset() {
        for (byte[] bank : banks) Arrays.fill(bank, (byte) 0);
        Arrays.fill(palette, (byte) 0);
        Arrays.fill(oam, (byte) 0);
        Arrays.fill(pages, 0);
        Arrays.fill(direct, null);
        Arrays.fill(mappedBanks, banksByMask[0]);
        Arrays.fill(directMasks, 0);
        geometry.reset();
        invalidate();
    }

    void layout(NdsConsole.Layout layout, boolean inverted) {
        this.layout = Objects.requireNonNull(layout);
        this.inverted = inverted;
        invalidate();
    }

    @Override
    public int width() {
        return layout == NdsConsole.Layout.HORIZONTAL ? WIDTH * 2 : WIDTH;
    }

    @Override
    public int height() {
        return layout == NdsConsole.Layout.VERTICAL ? HEIGHT * 2 : HEIGHT;
    }

    void invalidate() { rendered = false; }

    void render() {
        if (layout == NdsConsole.Layout.SINGLE) {
            boolean aOnTop = (memory.videoRegister(0x304, 2) & 0x8000) != 0;
            drawEngine(aOnTop != inverted ? 0 : 1, aOnTop != inverted ? engineA : engineB);
        } else {
            drawEngine(0, engineA);
            drawEngine(1, engineB);
        }
        rendered = true;
    }

    @Override
    public void copyArgbTo(int[] destination) {
        if (!rendered) render();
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
            boolean objects = (display & 4096) != 0;
            if (objects) drawSprites(engine, display);
            int bgMode = display & 7;
            for (int priority = 3; priority >= 0; priority--) {
                for (int bg = 3; bg >= 0; bg--) {
                    int control = memory.videoRegister(base + 8 + bg * 2, 2);
                    if ((control & 3) != priority || (display & (0x100 << bg)) == 0) continue;
                    if (engine == 0 && bg == 0 && (display & 8) != 0) geometry.overlay(pixels);
                    else if (bg < 2 || bgMode == 0 || (bg == 2 && (bgMode == 1 || bgMode == 3))) {
                        drawText(engine, bg, display, control, pixels);
                    } else drawAffine(engine, bg, display, control, pixels, bgMode >= 3 && (bg == 3 || bgMode == 5));
                }
                if (objects) {
                    for (int i = 0; i < pixels.length; i++) {
                        if (spritePriority[i] == priority) pixels[i] = spriteColor[i];
                    }
                }
            }
            int brighten = memory.videoRegister(base + 0x6c, 2);
            int blend = memory.videoRegister(base + 0x50, 2);
            if ((brighten & 0xc000) == 0 && (blend & 63) == 63 && (blend & 128) != 0) {
                brighten = ((blend & 64) == 0 ? 0x4000 : 0x8000) | (memory.videoRegister(base + 0x54, 2) & 31);
            }
            int factor = Math.min(16, brighten & 31);
            if (factor > 0 && (brighten & 0xc000) != 0) {
                boolean white = (brighten & 0x4000) != 0;
                for (int i = 0; i < pixels.length; i++) {
                    int bgr = white ? ~pixels[i] : pixels[i];
                    int rgb = (((bgr & 0xff00ff) * (16 - factor) >>> 4) & 0xff00ff)
                            | (((bgr & 0xff00) * (16 - factor) >>> 4) & 0xff00);
                    pixels[i] = BLACK | (white ? ~rgb : rgb);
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
        int slot = bg < 2 && (control & 8192) != 0 ? bg + 2 : bg;
        boolean extended = eightBit && (display & 0x40000000) != 0;
        for (int y = 0; y < HEIGHT; y++) {
            int sy = (y + scrollY) & (height - 1);
            int row = screenBase + (sy >>> 8) * (width >>> 8) * 2048 + (sy >>> 3 & 31) * 64;
            int rowBase = y * WIDTH;
            // Resolve the tilemap and palette once per visible run of up to eight pixels.
            for (int x = 0; x < WIDTH;) {
                int sx = (x + scrollX) & (width - 1);
                int map = row + (sx >>> 8) * 2048 + (sx >>> 3 & 31) * 2;
                int tile = bgByte(engine, map) | (bgByte(engine, map + 1) << 8);
                int py = ((tile & 0x800) == 0 ? sy : ~sy) & 7;
                int start = tileBase + ((tile & 1023) * 8 + py) * (eightBit ? 8 : 4);
                int colors = engine * 1024 + (eightBit ? 0 : (tile >>> 12) * 32);
                int flip = (tile & 0x400) == 0 ? 0 : 7;
                for (int i = sx & 7; i < 8 && x < WIDTH; i++, x++) {
                    int px = i ^ flip;
                    int entry = bgByte(engine, start + (eightBit ? px : px >>> 1));
                    if (!eightBit) entry = (entry >>> ((px & 1) * 4)) & 15;
                    if (entry != 0) pixels[rowBase + x] = extended ? extended(engine, slot, tile >>> 12, entry)
                            : color(rgb(palette, colors + entry * 2));
                }
            }
        }
    }

    private int extended(int engine, int slot, int number, int index) {
        int offset = number * 512 + index * 2;
        if (slot == 4) {
            for (int i = engine == 0 ? 5 : 8; i <= (engine == 0 ? 6 : 8); i++) {
                if ((bankControl(i) & 135) == (engine == 0 ? 133 : 131)) return color(rgb(banks[i], offset));
            }
        } else if (engine == 1) {
            if ((bankControl(7) & 135) == 130) return color(rgb(banks[7], slot * 8192 + offset));
        } else {
            if ((bankControl(4) & 135) == 132) return color(rgb(banks[4], slot * 8192 + offset));
            for (int i = 5; i <= 6; i++) {
                if ((bankControl(i) & 143) == (132 | ((slot >>> 1) << 3))) {
                    return color(rgb(banks[i], (slot & 1) * 8192 + offset));
                }
            }
        }
        return BLACK;
    }

    private void drawAffine(int engine, int bg, int display, int control, int[] pixels, boolean ext) {
        int base = engine * 4096 + 0x20 + (bg - 2) * 16;
        int a = (short) memory.videoRegister(base, 2), b = (short) memory.videoRegister(base + 2, 2);
        int c = (short) memory.videoRegister(base + 4, 2), d = (short) memory.videoRegister(base + 6, 2);
        int x0 = memory.videoRegister(base + 8, 4) << 4 >> 4;
        int y0 = memory.videoRegister(base + 12, 4) << 4 >> 4;
        int size = control >>> 14;
        boolean bitmap = ext && (control & 128) != 0;
        boolean direct = (control & 4) != 0;
        int width = bitmap ? (size == 0 ? 128 : size == 1 ? 256 : 512) : 128 << size;
        int height = bitmap && size == 2 ? 256 : width;
        int map = (control >>> 8 & 31) * (bitmap ? 16384 : 2048);
        int tiles = (control >>> 2 & 15) * 16384;
        if (!bitmap && engine == 0) {
            map += (display >>> 27 & 7) * 65536;
            tiles += (display >>> 24 & 7) * 65536;
        }
        for (int y = 0; y < HEIGHT; y++, x0 += b, y0 += d) {
            for (int x = 0; x < WIDTH; x++) {
                int u = (x0 + a * x) >> 8, v = (y0 + c * x) >> 8;
                if ((control & 8192) == 0 && (u < 0 || u >= width || v < 0 || v >= height)) continue;
                u &= width - 1;
                v &= height - 1;
                int index, number = 0;
                if (bitmap) {
                    int addr = map + (v * width + u) * (direct ? 2 : 1);
                    index = bgByte(engine, addr);
                    if (direct) {
                        int pixel = index | bgByte(engine, addr + 1) << 8;
                        if ((pixel & 32768) != 0) pixels[y * WIDTH + x] = color(pixel);
                        continue;
                    }
                } else {
                    int addr = map + ((v >>> 3) * (width >>> 3) + (u >>> 3)) * (ext ? 2 : 1);
                    int tile = bgByte(engine, addr);
                    if (ext) tile |= bgByte(engine, addr + 1) << 8;
                    if ((tile & 1024) != 0) u ^= 7;
                    if ((tile & 2048) != 0) v ^= 7;
                    number = tile >>> 12;
                    index = bgByte(engine, tiles + (tile & 1023) * 64 + (v & 7) * 8 + (u & 7));
                }
                if (index != 0) pixels[y * WIDTH + x] = ext && !bitmap && (display & 0x40000000) != 0
                        ? extended(engine, bg, number, index) : color(rgb(palette, engine * 1024 + index * 2));
            }
        }
    }

    private static final int[] WIDTHS = {8,16,32,64,16,32,32,64,8,8,16,32};
    private static final int[] HEIGHTS = {8,16,32,64,8,8,16,32,16,32,32,64};

    private void drawSprites(int engine, int display) {
        Arrays.fill(spritePriority, (byte) 4);
        int base = engine * 1024;
        for (int sprite = 0; sprite < 128; sprite++) {
            int addr = base + sprite * 8;
            int attr = rgb(oam, addr), pos = rgb(oam, addr + 2), tile = rgb(oam, addr + 4);
            int shape = (attr >>> 14) * 4 + (pos >>> 14);
            boolean affine = (attr & 256) != 0;
            if (shape >= 12 || (attr & 768) == 512 || (attr & 3072) == 2048) continue;
            int w = WIDTHS[shape], h = HEIGHTS[shape];
            boolean doubled = affine && (attr & 512) != 0;
            int dw = doubled ? 2*w : w, dh = doubled ? 2*h : h;
            int left = pos << 23 >> 23, top = attr & 255;
            if (top >= HEIGHT) top -= 256;
            boolean eight = (attr & 8192) != 0;
            boolean bitmap = (attr & 3072) == 3072;
            boolean linear = (display & 16) != 0;
            int first = (tile & 1023) << (5 + (linear ? display >>> 20 & 3 : 0));
            int matrix = base + (pos >>> 9 & 31) * 32;
            int a = (short) rgb(oam, matrix + 6), b = (short) rgb(oam, matrix + 14);
            int c = (short) rgb(oam, matrix + 22), d = (short) rgb(oam, matrix + 30);
            int priority = tile >>> 10 & 3;
            for (int y = Math.max(0, -top); y < dh && top + y < HEIGHT; y++) {
                for (int x = Math.max(0, -left); x < dw && left + x < WIDTH; x++) {
                    int dest = (top+y)*WIDTH+left+x;
                    if (spritePriority[dest] <= priority) continue;
                    int u = x, v = y;
                    if (affine) {
                        u = ((a*(x-dw/2) + b*(y-dh/2)) >> 8) + w/2;
                        v = ((c*(x-dw/2) + d*(y-dh/2)) >> 8) + h/2;
                        if (u < 0 || u >= w || v < 0 || v >= h) continue;
                    } else {
                        if ((pos & 4096) != 0) u = w - x - 1;
                        if ((pos & 8192) != 0) v = h - y - 1;
                    }
                    int pixel;
                    if (bitmap) {
                        int offset = ((tile & 1023) << (7 + (display >>> 22 & 1))) + (v*w+u)*2;
                        pixel = objByte(engine, offset) | objByte(engine, offset+1) << 8;
                        if ((pixel & 32768) == 0 || tile >>> 12 == 0) continue;
                        pixel = color(pixel);
                    } else {
                        int stride = linear ? w * (eight ? 8 : 4) : 1024;
                        int offset = first + (v >>> 3)*stride + (u >>> 3)*(eight ? 64 : 32);
                        int px = (v & 7)*8 + (u & 7);
                        int index = objByte(engine, offset + (eight ? px : px >>> 1));
                        if (!eight) index = index >>> ((px & 1) * 4) & 15;
                        if (index == 0) continue;
                        pixel = eight && display < 0 ? extended(engine, 4, tile >>> 12, index)
                                : color(rgb(palette, base + 512 + (eight ? 0 : (tile >>> 12)*32) + index*2));
                    }
                    spritePriority[dest] = (byte) priority;
                    spriteColor[dest] = pixel;
                }
            }
        }
    }

    private int bankControl(int i) {
        return memory.videoRegister(0x240 + i + (i >= 7 ? 1 : 0), 1);
    }

    void mapBanks() {
        Arrays.fill(pages, 0);
        for (int i = 0; i < 9; i++) {
            int control = bankControl(i);
            if ((control & 128) == 0) continue;
            int ofs = control >>> 3 & 3;
            int page = switch (control & 7) {
                case 0 -> LCDC + LCD[i];
                case 1 -> i < 4 ? BG_A + ofs * 8 : i == 4 ? BG_A : i < 7 ? BG_A + smallPage(ofs) : BG_B + (i-7)*2;
                case 2 -> i < 2 ? OBJ_A + (ofs & 1)*8 : i < 4 ? ARM7 + (ofs & 1)*8
                        : i == 4 ? OBJ_A : i < 7 ? OBJ_A + smallPage(ofs) : i == 8 ? OBJ_B : -1;
                case 3 -> i < 4 ? TEXTURE + ofs*8 : i == 4 ? TEX_PAL : i < 7 ? TEX_PAL + smallPage(ofs) : -1;
                case 4 -> i == 2 ? BG_B : i == 3 ? OBJ_B : -1;
                default -> -1;
            };
            if (page >= 0) {
                for (int n = 0; n < banks[i].length >>> 14; n++) pages[page+n] |= 1 << i;
            }
        }
        for (int i = 0; i < pages.length; i++) {
            int mask = pages[i];
            byte[][] mapped = banksByMask[mask];
            if (mapped == null) {
                byte[] indices = BANKS_BY_MASK[mask];
                mapped = new byte[indices.length][];
                for (int bank = 0; bank < indices.length; bank++) mapped[bank] = banks[indices[bank] & 255];
                banksByMask[mask] = mapped;
            }
            mappedBanks[i] = mapped;
            if (Integer.bitCount(mask) == 1) {
                byte[] bank = banks[Integer.numberOfTrailingZeros(mask)];
                direct[i] = bank;
                directMasks[i] = bank.length - 1;
            } else {
                direct[i] = null;
                directMasks[i] = 0;
            }
        }
    }

    private static int smallPage(int slot) { return (slot & 1) | ((slot & 2) << 1); }

    private int mapped(int page, int offset) {
        int slot = page + (offset >>> 14);
        byte[] single = direct[slot];
        if (single != null) return single[offset & directMasks[slot]] & 255;
        if (pages[slot] == 0) return 0;
        return overlapping(mappedBanks[slot], offset);
    }

    private static int overlapping(byte[][] mapped, int offset) {
        if (mapped.length == 2) {
            byte[] first = mapped[0];
            byte[] second = mapped[1];
            return (first[offset & (first.length - 1)] | second[offset & (second.length - 1)]) & 255;
        }
        if (mapped.length == 3) {
            byte[] first = mapped[0];
            byte[] second = mapped[1];
            byte[] third = mapped[2];
            return (first[offset & (first.length - 1)] | second[offset & (second.length - 1)]
                    | third[offset & (third.length - 1)]) & 255;
        }
        if (mapped.length == 4) {
            byte[] first = mapped[0];
            byte[] second = mapped[1];
            byte[] third = mapped[2];
            byte[] fourth = mapped[3];
            return (first[offset & (first.length - 1)] | second[offset & (second.length - 1)]
                    | third[offset & (third.length - 1)] | fourth[offset & (fourth.length - 1)]) & 255;
        }
        int value = 0;
        for (byte[] bank : mapped) {
            value |= bank[offset & (bank.length - 1)] & 255;
        }
        return value;
    }

    private static byte[][] bankIndices() {
        byte[][] result = new byte[1 << 9][];
        for (int mask = 0; mask < result.length; mask++) {
            byte[] indices = new byte[Integer.bitCount(mask)];
            int next = 0;
            for (int bank = 0; bank < 9; bank++) {
                if ((mask & (1 << bank)) != 0) indices[next++] = (byte) bank;
            }
            result[mask] = indices;
        }
        return result;
    }

    private void store(int page, int offset, int value) {
        for (int mask = pages[page + (offset >>> 14)]; mask != 0; mask &= mask - 1) {
            byte[] bank = banks[Integer.numberOfTrailingZeros(mask)];
            bank[offset & (bank.length - 1)] = (byte) value;
        }
    }

    private int bgByte(int engine, int offset) {
        return engine == 0 ? mapped(BG_A, offset & 0x7ffff) : mapped(BG_B, offset & 0x1ffff);
    }

    private int objByte(int engine, int offset) {
        return engine == 0 ? mapped(OBJ_A, offset & 0x3ffff) : mapped(OBJ_B, offset & 0x1ffff);
    }

    int arm7Read(int address) { return mapped(ARM7, address & 0x3ffff); }
    void arm7Write(int address, int value) { store(ARM7, address & 0x3ffff, value); }

    int readByte(int address) {
        if (address >>> 24 == 5) return palette[address & 2047] & 255;
        if (address >>> 24 == 7) return oam[address & 2047] & 255;
        return switch (address >>> 21 & 7) {
            case 0 -> bgByte(0, address);
            case 1 -> bgByte(1, address);
            case 2 -> objByte(0, address);
            case 3 -> objByte(1, address);
            default -> (address & 0xfffff) < 0xa4000 ? mapped(LCDC, address & 0xfffff) : 0;
        };
    }

    void writeByte(int address, int value) {
        if (address >>> 24 == 5) palette[address & 2047] = (byte) value;
        else if (address >>> 24 == 7) oam[address & 2047] = (byte) value;
        else switch (address >>> 21 & 7) {
            case 0 -> store(BG_A, address & 0x7ffff, value);
            case 1 -> store(BG_B, address & 0x1ffff, value);
            case 2 -> store(OBJ_A, address & 0x3ffff, value);
            case 3 -> store(OBJ_B, address & 0x1ffff, value);
            default -> {
                if ((address & 0xfffff) < 0xa4000) store(LCDC, address & 0xfffff, value);
            }
        }
    }

    int textureByte(int address) { return mapped(TEXTURE, address & 0x7ffff); }

    int texturePalette(int address) {
        int offset = address & 0x1fffe;
        if (offset >= 0x18000) return 0;
        return color(mapped(TEX_PAL, offset) | (mapped(TEX_PAL, offset + 1) << 8));
    }

    int geometryResult(int offset) { return geometry.result(offset); }

    void geometryCommand(int offset, int value) {
        geometry.command(offset, value);
    }

    private static int rgb(byte[] bytes, int address) {
        return (bytes[address] & 255) | ((bytes[address + 1] & 255) << 8);
    }

    private static final int[] COLOR_LUT = buildColorLut();

    private static int[] buildColorLut() {
        int[] table = new int[32768];
        for (int bgr = 0; bgr < table.length; bgr++) {
            int red = bgr & 31;
            int green = (bgr >>> 5) & 31;
            int blue = (bgr >>> 10) & 31;
            table[bgr] = BLACK | (expand(red) << 16) | (expand(green) << 8) | expand(blue);
        }
        return table;
    }

    static int color(int bgr) {
        return COLOR_LUT[bgr & 0x7fff];
    }

    private static int expand(int value) {
        return (value << 3) | (value >>> 2);
    }

    void saveState(StateCodec.Writer out) {
        for (byte[] bank : banks) out.writeSparseBytes(bank);
        out.writeBytes(oam);
        out.writeBytes(palette);
        geometry.saveState(out);
    }

    void loadState(StateCodec.Reader in) {
        for (byte[] bank : banks) in.readSparseBytes(bank);
        in.readBytes(oam);
        in.readBytes(palette);
        geometry.loadState(in);
        mapBanks();
        invalidate();
    }
}
