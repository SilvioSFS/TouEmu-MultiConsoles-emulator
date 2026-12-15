package org.example.touemu.n64;

import org.example.touemu.core.Video;

import java.util.Arrays;

/** Software scanout for the VI's two RGBA framebuffer formats. */
final class N64Video implements Video {
    private final Rdp rdp;
    private final int[] vi;

    N64Video(Rdp rdp, int[] vi) {
        this.rdp = rdp;
        this.vi = vi;
    }

    void setDoubleResolution(boolean enabled) { rdp.setDoubleResolution(enabled); }

    @Override public int width() { return rdp.samples().length == 1 ? 320 : 640; }
    @Override public int height() { return rdp.samples().length == 1 ? 240 : 480; }

    @Override
    public void copyArgbTo(int[] destination) {
        byte[][] samples = rdp.samples();
        int width = width(), height = height();
        int type = vi[0] & 3;
        int origin = vi[1] & 0x00ffffff;
        int stride = vi[2] & 0x0fff;
        if (type < 2 || stride == 0 || origin >= samples[0].length || (vi[6] != 0 && vi[9] == 0)) {
            Arrays.fill(destination, 0, width() * height(), 0xff000000);
            return;
        }
        int hSpan = (vi[9] & 1023) - ((vi[9] >>> 16) & 1023);
        int vSpan = (vi[10] & 1023) - ((vi[10] >>> 16) & 1023);
        int xScale = vi[12] & 4095;
        int yScale = vi[13] & 4095;
        int xOffset = (vi[12] >>> 16) & 4095;
        int yOffset = (vi[13] >>> 16) & 4095;
        int sourceWidth = hSpan > 0 && xScale > 0 ? (hSpan * xScale + 1023) / 1024 : stride;
        int sourceHeight = vSpan > 0 && yScale > 0 ? (vSpan * yScale + 2047) / 2048 : Math.max(1, stride * 3 / 4);
        int bytes = type == 2 ? 2 : 4;
        for (int y = 0; y < height; y++) {
            int row = y * sourceHeight * 1024 / height + yOffset;
            int sy = row >>> 10;
            int half = (row >>> 8) & 2;
            long line = origin + (long) sy * stride * bytes;
            for (int x = 0; x < width; x++) {
                int column = x * sourceWidth * 1024 / width + xOffset;
                int sx = column >>> 10;
                byte[] ram = samples.length == 1 ? samples[0] : samples[half | ((column >>> 9) & 1)];
                long address = line + sx * bytes;
                int color = 0xff000000;
                if (sx < stride && address <= ram.length - bytes) {
                    int p = (int) address;
                    int red = ram[p] & 255;
                    int green = ram[p + 1] & 255;
                    if (type == 3) color |= (red << 16) | (green << 8) | (ram[p + 2] & 255);
                    else {
                        int packed = (red << 8) | green;
                        color |= (expand(packed >>> 11) << 16) | (expand((packed >>> 6) & 31) << 8)
                                | expand((packed >>> 1) & 31);
                    }
                }
                destination[y * width + x] = color;
            }
        }
    }

    private static int expand(int value) {
        return (value << 3) | (value >>> 2);
    }
}
