// SPDX-License-Identifier: MIT
package org.emu.core;

/**
 * Clean-room pixel-art upscalers and edge anti-aliasing operating on ARGB int[] buffers
 * with zero per-frame allocations (callers reuse the destination buffer).
 */
public final class PixelScaler {
    private PixelScaler() { }

    /**
     * Classic Scale2x / EPX (Eric's Pixel Expansion, 2x): sharp pixel-art scaling
     * that smooths 45-degree diagonal edges without introducing blur.
     */
    public static void scale2x(int[] src, int width, int height, int[] dst) {
        int dstW = width << 1;
        for (int y = 0; y < height; y++) {
            int row = y * width;
            int up = (y > 0 ? y - 1 : 0) * width;
            int down = (y + 1 < height ? y + 1 : height - 1) * width;
            int dstRow0 = (y << 1) * dstW;
            int dstRow1 = dstRow0 + dstW;
            for (int x = 0; x < width; x++) {
                int p = src[row + x];
                int n = src[up + x];
                int s = src[down + x];
                int w = x > 0 ? src[row + x - 1] : p;
                int e = x + 1 < width ? src[row + x + 1] : p;
                int dx = x << 1;
                if (n != s && w != e) {
                    dst[dstRow0 + dx] = (n == w) ? n : p;
                    dst[dstRow0 + dx + 1] = (n == e) ? n : p;
                    dst[dstRow1 + dx] = (s == w) ? s : p;
                    dst[dstRow1 + dx + 1] = (s == e) ? s : p;
                } else {
                    dst[dstRow0 + dx] = p;
                    dst[dstRow0 + dx + 1] = p;
                    dst[dstRow1 + dx] = p;
                    dst[dstRow1 + dx + 1] = p;
                }
            }
        }
    }

    /**
     * Clean-room edge-directed 2x smoother: evaluates color similarity across the 3x3 neighborhood
     * and softly blends diagonal corner subpixels while keeping crisp orthogonal contours.
     */
    public static void edgeSmooth2x(int[] src, int width, int height, int[] dst) {
        int dstW = width << 1;
        for (int y = 0; y < height; y++) {
            int row = y * width;
            int up = (y > 0 ? y - 1 : 0) * width;
            int down = (y + 1 < height ? y + 1 : height - 1) * width;
            int dstRow0 = (y << 1) * dstW;
            int dstRow1 = dstRow0 + dstW;
            for (int x = 0; x < width; x++) {
                int xm = x > 0 ? x - 1 : 0;
                int xp = x + 1 < width ? x + 1 : width - 1;

                int p = src[row + x];
                int n = src[up + x];
                int s = src[down + x];
                int w = src[row + xm];
                int e = src[row + xp];

                int dx = x << 1;
                if (similar(n, s) || similar(w, e)) {
                    dst[dstRow0 + dx] = p;
                    dst[dstRow0 + dx + 1] = p;
                    dst[dstRow1 + dx] = p;
                    dst[dstRow1 + dx + 1] = p;
                    continue;
                }

                int nw = src[up + xm];
                int ne = src[up + xp];
                int sw = src[down + xm];
                int se = src[down + xp];

                dst[dstRow0 + dx] = cornerPixel(p, n, w, nw, s, e);
                dst[dstRow0 + dx + 1] = cornerPixel(p, n, e, ne, s, w);
                dst[dstRow1 + dx] = cornerPixel(p, s, w, sw, n, e);
                dst[dstRow1 + dx + 1] = cornerPixel(p, s, e, se, n, w);
            }
        }
    }

    /**
     * Clean-room edge-aware 1x anti-aliasing (for 3D consoles): blends only high-contrast edges
     * along their dominant gradient direction, preserving flat regions and fine texture interiors.
     */
    public static void antiAlias(int[] src, int width, int height, int[] dst) {
        if (width < 3 || height < 3) {
            System.arraycopy(src, 0, dst, 0, width * height);
            return;
        }
        System.arraycopy(src, 0, dst, 0, width);
        int lastRow = (height - 1) * width;
        System.arraycopy(src, lastRow, dst, lastRow, width);
        for (int y = 1; y < height - 1; y++) {
            int row = y * width;
            dst[row] = src[row];
            dst[row + width - 1] = src[row + width - 1];
            for (int x = 1; x < width - 1; x++) {
                int idx = row + x;
                int c = src[idx];
                int n = src[idx - width];
                int s = src[idx + width];
                int w = src[idx - 1];
                int e = src[idx + 1];

                int lc = luma(c);
                int ln = luma(n);
                int ls = luma(s);
                int lw = luma(w);
                int le = luma(e);

                int lMin = Math.min(lc, Math.min(Math.min(ln, ls), Math.min(lw, le)));
                int lMax = Math.max(lc, Math.max(Math.max(ln, ls), Math.max(lw, le)));
                int contrast = lMax - lMin;
                if (contrast < 28) {
                    dst[idx] = c;
                    continue;
                }
                int diffH = Math.abs(ln - ls);
                int diffV = Math.abs(lw - le);
                int avg = diffH >= diffV ? blend50(n, s) : blend50(w, e);
                // Blend 25% of directional neighbor average into edge pixel.
                dst[idx] = blend25(c, avg);
            }
        }
    }

    private static int cornerPixel(int p, int v, int h, int diag, int oppV, int oppH) {
        if (!similar(v, h)) return p;
        // Strong diagonal when orthogonal neighbors match each other and differ from center.
        int edgeColor = blend50(v, h);
        if (similar(p, edgeColor)) return p;
        // Stronger fill when the diagonal continues outside the corner and opposes the opposite sides.
        boolean strong = similar(edgeColor, diag) && !similar(edgeColor, oppV) && !similar(edgeColor, oppH);
        return strong ? blend75(edgeColor, p) : blend50(edgeColor, p);
    }

    private static boolean similar(int a, int b) {
        if (a == b) return true;
        int dr = ((a >>> 16) & 255) - ((b >>> 16) & 255);
        int dg = ((a >>> 8) & 255) - ((b >>> 8) & 255);
        int db = (a & 255) - (b & 255);
        return Math.abs(dr) + Math.abs(dg) + Math.abs(db) <= 36;
    }

    private static int luma(int argb) {
        return (((argb >>> 16) & 255) * 54 + ((argb >>> 8) & 255) * 183 + (argb & 255) * 19) >>> 8;
    }

    private static int blend50(int a, int b) {
        int r = (((a >>> 16) & 255) + ((b >>> 16) & 255)) >>> 1;
        int g = (((a >>> 8) & 255) + ((b >>> 8) & 255)) >>> 1;
        int bl = ((a & 255) + (b & 255)) >>> 1;
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    private static int blend75(int a, int b) {
        int r = (((a >>> 16) & 255) * 3 + ((b >>> 16) & 255)) >>> 2;
        int g = (((a >>> 8) & 255) * 3 + ((b >>> 8) & 255)) >>> 2;
        int bl = ((a & 255) * 3 + (b & 255)) >>> 2;
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    private static int blend25(int base, int other) {
        return blend75(base, other);
    }
}
