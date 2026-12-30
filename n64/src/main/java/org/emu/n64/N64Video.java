// SPDX-License-Identifier: MIT
package org.emu.n64;

import org.emu.core.Video;

import java.util.Arrays;

/** Software scanout for the VI's two RGBA framebuffer formats. */
final class N64Video implements Video {
    private final Rdp rdp;
    private final int[] vi;
    private final int[] colSx = new int[640];
    private final int[] colSub = new int[640];

    N64Video(Rdp rdp, int[] vi) {
        this.rdp = rdp;
        this.vi = vi;
    }

    void setDoubleResolution(boolean enabled) { rdp.setDoubleResolution(enabled); }

    @Override public int width() {
        RdpGlBackend gl = rdp.glBackend();
        if (gl != null && gl.internalScale() > 1) return 640;
        return rdp.samples().length == 1 ? 320 : 640;
    }
    @Override public int height() {
        RdpGlBackend gl = rdp.glBackend();
        if (gl != null && gl.internalScale() > 1) return 480;
        return rdp.samples().length == 1 ? 240 : 480;
    }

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
        RdpGlBackend gl = rdp.glBackend();
        if (gl != null && gl.hasColorSurface(origin)
                && gl.presentVi(destination, width, height, origin, stride, sourceWidth, sourceHeight)) {
            return;
        }
        int bytes = type == 2 ? 2 : 4;
        if (samples.length == 1 && sourceWidth == width && sourceHeight == height
                && xOffset == 0 && yOffset == 0) {
            copyNative(samples[0], destination, origin, stride, bytes, width, height);
            return;
        }
        boolean singleSample = samples.length == 1;
        for (int x = 0; x < width; x++) {
            int column = x * sourceWidth * 1024 / width + xOffset;
            colSx[x] = column >>> 10;
            if (!singleSample) colSub[x] = (column >>> 9) & 1;
        }
        byte[] ram0 = samples[0];
        for (int y = 0; y < height; y++) {
            int row = y * sourceHeight * 1024 / height + yOffset;
            int sy = row >>> 10;
            int half = (row >>> 8) & 2;
            long line = origin + (long) sy * stride * bytes;
            int outRow = y * width;
            if (singleSample) {
                for (int x = 0; x < width; x++) {
                    int sx = colSx[x];
                    long address = line + (long) sx * bytes;
                    int color = 0xff000000;
                    if (sx < stride && address <= ram0.length - bytes) {
                        int p = (int) address;
                        int red = ram0[p] & 255;
                        int green = ram0[p + 1] & 255;
                        if (type == 3) color |= (red << 16) | (green << 8) | (ram0[p + 2] & 255);
                        else {
                            int packed = (red << 8) | green;
                            color |= (expand(packed >>> 11) << 16) | (expand((packed >>> 6) & 31) << 8)
                                    | expand((packed >>> 1) & 31);
                        }
                    }
                    destination[outRow + x] = color;
                }
            } else {
                for (int x = 0; x < width; x++) {
                    int sx = colSx[x];
                    byte[] ram = samples[half | colSub[x]];
                    long address = line + (long) sx * bytes;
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
                    destination[outRow + x] = color;
                }
            }
        }
    }

    private static void copyNative(byte[] ram, int[] destination, int origin, int stride,
                                   int bytes, int width, int height) {
        long row = origin;
        for (int y = 0; y < height; y++, row += (long) stride * bytes) {
            int out = y * width;
            int available = row >= ram.length ? 0 : (int) Math.min(width, (ram.length - row) / bytes);
            available = Math.min(available, stride);
            if (bytes == 2) {
                for (int x = 0, at = (int) row; x < available; x++, at += 2) {
                    int packed = ((ram[at] & 255) << 8) | (ram[at + 1] & 255);
                    destination[out + x] = 0xff000000 | (expand(packed >>> 11) << 16)
                            | (expand((packed >>> 6) & 31) << 8) | expand((packed >>> 1) & 31);
                }
            } else {
                for (int x = 0, at = (int) row; x < available; x++, at += 4) {
                    destination[out + x] = 0xff000000 | ((ram[at] & 255) << 16)
                            | ((ram[at + 1] & 255) << 8) | (ram[at + 2] & 255);
                }
            }
            Arrays.fill(destination, out + available, out + width, 0xff000000);
        }
    }

    private static int expand(int value) {
        return (value << 3) | (value >>> 2);
    }
}
