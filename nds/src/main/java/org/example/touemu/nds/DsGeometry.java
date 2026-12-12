package org.example.touemu.nds;

import java.util.Arrays;

/** Rasterizes untextured triangles in an identity viewport. */
final class DsGeometry {
    private static final int WIDTH = DsVideo.WIDTH;
    private static final int HEIGHT = DsVideo.HEIGHT;
    private final Vertex[] vertices = new Vertex[3];
    private int[] front = new int[WIDTH * HEIGHT];
    private int[] back = new int[WIDTH * HEIGHT];
    private final int[] depth = new int[WIDTH * HEIGHT];
    private int currentColor, count, xy;
    private boolean secondWord, drawing;

    void reset() {
        Arrays.fill(front, 0);
        Arrays.fill(back, 0);
        Arrays.fill(depth, Integer.MAX_VALUE);
        currentColor = 0xffffffff;
        count = 0;
        secondWord = drawing = false;
    }

    void command(int offset, int value) {
        switch (offset) {
            case 0x480 -> currentColor = DsVideo.color(value);
            case 0x48c -> {
                if (secondWord) {
                    if (drawing) vertex((short) xy, (short) (xy >>> 16), (short) value);
                } else xy = value;
                secondWord = !secondWord;
            }
            case 0x500 -> {
                drawing = (value & 3) == 0;
                count = 0;
            }
            case 0x504 -> drawing = false;
            case 0x540 -> {
                int[] swap = front;
                front = back;
                back = swap;
                Arrays.fill(back, 0);
                Arrays.fill(depth, Integer.MAX_VALUE);
            }
            default -> { }
        }
    }

    void overlay(int[] pixels) {
        for (int i = 0; i < pixels.length; i++) {
            if (front[i] != 0) pixels[i] = front[i];
        }
    }

    private void vertex(int x, int y, int z) {
        vertices[count++] = new Vertex((x + 4096) * WIDTH / 8192, (4096 - y) * HEIGHT / 8192, z, currentColor);
        if (count == 3) {
            triangle(vertices[0], vertices[1], vertices[2]);
            count = 0;
        }
    }

    private void triangle(Vertex a, Vertex b, Vertex c) {
        int area = edge(a, b, c.x(), c.y());
        if (area == 0) return;
        if (area < 0) {
            triangle(a, c, b);
            return;
        }
        int minX = Math.max(0, Math.min(a.x(), Math.min(b.x(), c.x())));
        int maxX = Math.min(WIDTH - 1, Math.max(a.x(), Math.max(b.x(), c.x())));
        int minY = Math.max(0, Math.min(a.y(), Math.min(b.y(), c.y())));
        int maxY = Math.min(HEIGHT - 1, Math.max(a.y(), Math.max(b.y(), c.y())));
        for (int y = minY; y <= maxY; y++) {
            for (int x = minX; x <= maxX; x++) {
                int u = edge(b, c, x, y);
                int v = edge(c, a, x, y);
                int w = edge(a, b, x, y);
                if (u < 0 || v < 0 || w < 0) continue;
                int index = y * WIDTH + x;
                int z = (int) (((long) a.z() * u + (long) b.z() * v + (long) c.z() * w) / area);
                if (z < depth[index]) {
                    depth[index] = z;
                    int color = 0xff000000;
                    for (int shift = 0; shift <= 16; shift += 8) {
                        int component = (channel(a, shift) * u + channel(b, shift) * v + channel(c, shift) * w) / area;
                        color |= component << shift;
                    }
                    back[index] = color;
                }
            }
        }
    }

    private static int channel(Vertex vertex, int shift) {
        return (vertex.color() >>> shift) & 255;
    }

    private static int edge(Vertex a, Vertex b, int x, int y) {
        return (x - a.x()) * (b.y() - a.y()) - (y - a.y()) * (b.x() - a.x());
    }

    private record Vertex(int x, int y, int z, int color) {}
}
