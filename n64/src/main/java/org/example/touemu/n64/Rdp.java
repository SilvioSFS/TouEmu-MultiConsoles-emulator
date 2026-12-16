package org.example.touemu.n64;

/** Synchronous software subset of the RDP. Coordinates are sampled at pixel centers. */
final class Rdp {
    private final byte[] ram, dmem;
    private byte[][] samples;
    private byte[] target;
    private final double[] base = new double[7], stepX = new double[7], stepEdge = new double[7];
    private final CombineCycle firstCycle = new CombineCycle(), lastCycle = new CombineCycle();
    private final int[] colors = new int[16];
    private int start, end, current, status;
    private int colorAddress, stride, bytes, color, cycleType;
    private int minX, minY, maxX, maxY;
    private final RdpTextures textures = new RdpTextures();
    private int modes, render, blend, depthAddress;
    private int fog, primitiveDepth;

    Rdp(byte[] ram) {
        this(ram, null);
    }

    Rdp(byte[] ram, byte[] dmem) {
        this.ram = ram;
        this.dmem = dmem;
        samples = new byte[][] {ram};
        reset();
    }

    // The first colour/depth sample is the emulated RDRAM. Extra samples are display-only.
    void setDoubleResolution(boolean enabled) {
        if (enabled == (samples.length == 4)) return;
        samples = enabled ? new byte[][] {ram, ram.clone(), ram.clone(), ram.clone()} : new byte[][] {ram};
        target = ram;
    }

    byte[][] samples() { return samples; }

    void copyFromCpu(int address, int count) {
        for (int i = 1; i < samples.length; i++) System.arraycopy(ram, address, samples[i], address, count);
    }

    void reset() {
        target = ram;
        copyFromCpu(0, ram.length);
        start = end = current = status = 0;
        colorAddress = stride = bytes = color = cycleType = 0;
        minX = minY = 0;
        maxX = maxY = 1024;
        modes = render = blend = 0;
        depthAddress = -1;
        fog = primitiveDepth = 0;
        java.util.Arrays.fill(colors, 0);
        colors[6] = -1;
        firstCycle.configure(0, 0, false);
        lastCycle.configure(0, 0, true);
        textures.reset();
    }

    int read(int offset) {
        return switch (offset) {
            case 0 -> start;
            case 4 -> end;
            case 8 -> current;
            case 12 -> status;
            default -> 0;
        };
    }

    /** Returns whether the submitted commands contain a Full Sync. */
    boolean write(int offset, int value) {
        switch (offset) {
            case 0 -> current = start = value & 0x00fffff8;
            case 4 -> {
                end = value & 0x00fffff8;
                return execute();
            }
            case 12 -> {
                if ((value & 1) != 0) status &= ~1;
                if ((value & 2) != 0) status |= 1;
                if ((value & 4) != 0) status &= ~2;
                if ((value & 8) != 0) status |= 2;
                if ((status & 2) == 0) return execute();
            }
            default -> { }
        }
        return false;
    }

    private boolean execute() {
        if ((status & 2) != 0 || current >= end) return false;
        if ((status & 1) != 0 ? dmem == null : end > ram.length) throw new UnsupportedOperationException("Origem RDP ainda indisponível.");
        boolean sync = false;
        while (current < end) {
            int first = word(current);
            int second = word(current + 4);
            int op = (first >>> 24) & 63;
            int length = 8;
            if (op >= 8 && op <= 15) {
                length = 32 + ((op & 4) != 0 ? 64 : 0) + ((op & 2) != 0 ? 64 : 0) + ((op & 1) != 0 ? 16 : 0);
            } else if (op == 0x24 || op == 0x25) length = 16;
            if (length > end - current) break; // Wait for the rest of a command split between DMA submissions.
            switch (op) {
                case 0, 0x26, 0x27, 0x28 -> { }
                case 8, 9, 10, 11, 12, 13, 14, 15, 0x24, 0x25, 0x36 -> {
                    for (int i = 0; i < samples.length; i++) {
                        target = samples[i];
                        if (op == 0x36) fill(first, second);
                        else if (op >= 0x24) textureRectangle(first, second, op == 0x25);
                        else if (samples.length == 1) triangle(op, first, second, 0.5, 0.5);
                        else triangle(op, first, second, 0.25 + (i & 1) * 0.5, 0.25 + (i >> 1) * 0.5);
                    }
                }
                case 0x29 -> sync = true;
                case 0x2d -> {
                    minX = (first >>> 14) & 1023;
                    minY = (first >>> 2) & 1023;
                    maxX = (second >>> 14) & 1023;
                    maxY = (second >>> 2) & 1023;
                }
                case 0x2e -> primitiveDepth = second >>> 16;
                case 0x2f -> {
                    modes = first;
                    render = second;
                    cycleType = (first >>> 20) & 3;
                }
                case 0x30, 0x32, 0x33, 0x34, 0x35, 0x3d -> textures.command(op, first, second, ram);
                case 0x37 -> color = second;
                case 0x38 -> fog = second;
                case 0x39 -> blend = second;
                case 0x3a -> colors[3] = second; // Primitive
                case 0x3b -> colors[5] = second; // Environment
                case 0x3c -> {
                    firstCycle.configure(first, second, false);
                    lastCycle.configure(first, second, true);
                }
                case 0x3e -> depthAddress = second & 0x00fffff8;
                case 0x3f -> setColorImage(first, second);
                default -> throw new UnsupportedOperationException(String.format("Comando RDP ainda indisponível: %02x", (first >>> 24) & 63));
            }
            current += length;
        }
        return sync;
    }

    private void setColorImage(int first, int second) {
        int format = (first >>> 21) & 7;
        int size = (first >>> 19) & 3;
        if (format != 0 || size < 2) {
            throw new UnsupportedOperationException(String.format(
                    "Formato RDP ainda indisponível (formato %d, %d bits; comando %08x %08x).",
                    format, 4 << size, first, second));
        }
        colorAddress = second & 0x00fffff8;
        stride = (first & 1023) + 1;
        bytes = size == 2 ? 2 : 4;
    }

    private void fill(int first, int second) {
        if (bytes == 0 || cycleType == 2) throw new UnsupportedOperationException("RDP: configuração de preenchimento inválida.");
        int inclusive = cycleType == 3 ? 1 : 0;
        int right = Math.min(Math.min(maxX, stride), ((first >>> 14) & 1023) + inclusive);
        int bottom = Math.min(maxY, ((first >>> 2) & 1023) + inclusive);
        int left = Math.max(minX, (second >>> 14) & 1023);
        int top = Math.max(minY, (second >>> 2) & 1023);
        for (int y = top; y < bottom; y++) {
            int line = colorAddress + y * stride * bytes;
            if (cycleType == 3 && left < right && line + right * bytes <= target.length
                    && color == (color & 255) * 0x01010101) {
                java.util.Arrays.fill(target, line + left * bytes, line + right * bytes, (byte) color);
                continue;
            }
            for (int x = left; x < right; x++) {
                if (cycleType != 3) {
                    pixel(x, y, -1, -1, -1, -1);
                    continue;
                }
                int address = line + x * bytes;
                if (address > ram.length - bytes) continue;
                int pixel = bytes == 4 || (address & 2) != 0 ? color : color >>> 16;
                for (int i = 0; i < bytes; i++) target[address + i] = (byte) (pixel >>> ((bytes - 1 - i) * 8));
            }
        }
    }

    private int word(int address) {
        byte[] source = ram;
        if ((status & 1) != 0) {
            source = dmem;
            address &= 4095;
        }
        return ((source[address] & 255) << 24) | ((source[address + 1] & 255) << 16)
                | ((source[address + 2] & 255) << 8) | (source[address + 3] & 255);
    }

    private void textureRectangle(int first, int second, boolean flip) {
        int s = word(current + 8), delta = word(current + 12);
        int ds = (short) (delta >>> 16), dt = (short) delta;
        int left = (second >>> 14) & 1023, top = (second >>> 2) & 1023;
        int right = ((first >>> 14) & 1023) + (cycleType == 2 ? 1 : 0);
        int bottom = ((first >>> 2) & 1023) + (cycleType == 2 ? 1 : 0);
        if (cycleType == 2) ds >>= 2;
        for (int y = Math.max(top, minY); y < Math.min(bottom, maxY); y++) {
            for (int x = Math.max(left, minX); x < Math.min(right, Math.min(stride, maxX)); x++) {
                int u = ((short) (s >>> 16) * 32 + ds * (flip ? y - top : x - left)) >> 10;
                int v = ((short) s * 32 + dt * (flip ? x - left : y - top)) >> 10;
                int tile = (second >>> 24) & 7;
                int texel = textures.sample(tile, u, v, modes);
                int detail = cycleType == 1 && firstCycle.usesDetail ? textures.sample((tile + 1) & 7, u, v, modes) : texel;
                pixel(x, y, texel, detail, -1, -1);
            }
        }
    }

    private static double yCoordinate(int raw) {
        return ((raw << 18) >> 18) * 0.25;
    }

    private double edge(int offset, double dy) {
        return (word(current + offset) + word(current + offset + 4) * dy) / 65536.0;
    }

    // RGBA and STW coefficients store their integer and fractional halfwords 16 bytes apart.
    private double coefficient(int at, int channel) {
        int offset = at + (channel & 2) * 2;
        int shift = (channel & 1) == 0 ? 16 : 0;
        int high = (short) (word(offset) >>> shift);
        return high + ((word(offset + 16) >>> shift) & 65535) / 65536.0;
    }

    private void coefficients(int at, int first, int count) {
        for (int c = 0; c < count; c++) {
            base[first + c] = coefficient(at, c);
            stepX[first + c] = coefficient(at + 8, c);
            stepEdge[first + c] = coefficient(at + 32, c);
        }
    }

    private double interpolate(int channel, double dx, double dy) {
        return base[channel] + dx * stepX[channel] + dy * stepEdge[channel];
    }

    private void triangle(int op, int first, int second, double centerX, double centerY) {
        boolean shaded = (op & 4) != 0, textured = (op & 2) != 0;
        int rgba = current + 32, stw = rgba + (shaded ? 64 : 0), z = stw + (textured ? 64 : 0);
        if (shaded) coefficients(rgba, 0, 4);
        if (textured) coefficients(stw, 4, 3);
        boolean zBuffer = (op & 1) != 0;
        boolean filter = samples.length > 1 && (modes & 0x2000) != 0;
        int z0 = zBuffer ? word(z) : 0, dzdx = zBuffer ? word(z + 4) : 0, dzde = zBuffer ? word(z + 8) : 0;
        int tile = (first >>> 16) & 7;
        double top = yCoordinate(second), mid = yCoordinate(second >>> 16), bottom = yCoordinate(first);
        for (int y = Math.max(minY, (int) Math.ceil(top - centerY)); y < maxY && y + centerY < bottom; y++) {
            double dy = y + centerY - Math.floor(top);
            double major = edge(16, dy);
            double minor = y + centerY < mid ? edge(24, dy) : edge(8, y + centerY - mid);
            boolean left = (first & 0x800000) != 0;
            int startX = Math.max(minX, (int) Math.ceil((left ? major : minor) - centerX));
            double stopX = Math.min(Math.min(stride, maxX), left ? minor : major);
            for (int x = startX; x + centerX < stopX; x++) {
                double dx = x + centerX - major;
                int shade = -1, texel = -1, detail = -1, depth = -1;
                if (shaded) {
                    shade = 0;
                    for (int c = 0; c < 4; c++) shade = (shade << 8) | clamp((int) interpolate(c, dx, dy));
                }
                if (textured) {
                    double w = interpolate(6, dx, dy);
                    double scale = (modes & 0x80000) != 0 && w > 0 ? 1024.0 / w : 1.0 / 32;
                    if (filter) scale *= 32;
                    int u = (int) Math.floor(interpolate(4, dx, dy) * scale);
                    int v = (int) Math.floor(interpolate(5, dx, dy) * scale);
                    texel = filter ? textures.filtered(tile, u, v, modes) : textures.sample(tile, u, v, modes);
                    if (cycleType == 1 && firstCycle.usesDetail) {
                        int next = (tile + 1) & 7;
                        detail = filter ? textures.filtered(next, u, v, modes) : textures.sample(next, u, v, modes);
                    } else detail = texel;
                }
                if (zBuffer) {
                    double value = z0 + dx * dzdx + dy * dzde;
                    depth = Math.max(0, Math.min(65535, (int) (value / 32768)));
                }
                pixel(x, y, texel, detail, shade, depth);
            }
        }
    }

    private void pixel(int x, int y, int texel, int detail, int shade, int depth) {
        int index = y * stride + x, at = colorAddress + index * bytes;
        if (bytes == 0 || at > ram.length - bytes) return;
        if ((render & 4) != 0) depth = primitiveDepth;
        int z = depthAddress + index * 2;
        boolean hasDepth = depth >= 0 && depthAddress >= 0 && z <= ram.length - 2;
        if (hasDepth && (render & 16) != 0 && depth > (((target[z] & 255) << 8) | (target[z + 1] & 255))) return;
        int rgba = texel;
        if (cycleType != 2) {
            colors[0] = 0;
            colors[1] = texel;
            colors[2] = detail;
            colors[4] = shade;
            if (cycleType == 1) colors[0] = firstCycle.apply(colors);
            rgba = lastCycle.apply(colors);
        }
        if ((render & 1) != 0 && (rgba & 255) < (blend & 255)) return;
        if (cycleType == 1 && (render >>> 30) == 3) {
            int factor = ((render >>> 26) & 3) == 2 ? shade & 255 : fog & 255;
            for (int shift = 24; shift > 0; shift -= 8) {
                int value = (((fog >>> shift) & 255) * factor + ((rgba >>> shift) & 255) * (255 - factor)) / 255;
                rgba = (rgba & ~(255 << shift)) | (value << shift);
            }
        }
        if ((render & 0x4000) != 0 && bytes == 2 && (rgba & 255) < 255) {
            int old = ((target[at] & 255) << 8) | (target[at + 1] & 255);
            int alpha = rgba & 255;
            for (int i = 0; i < 3; i++) {
                int shift = 24 - i * 8;
                int background = ((old >>> (11 - 5 * i)) & 31) * 255 / 31;
                int value = (((rgba >>> shift) & 255) * alpha + background * (255 - alpha)) / 255;
                rgba = (rgba & ~(255 << shift)) | (value << shift);
            }
        }
        if (hasDepth && (render & 32) != 0) {
            target[z] = (byte) (depth >> 8);
            target[z + 1] = (byte) depth;
        }
        if (bytes == 2) {
            int packed = ((rgba >>> 16) & 0xf800) | ((rgba >>> 13) & 0x7c0) | ((rgba >>> 10) & 62) | 1;
            target[at] = (byte) (packed >>> 8);
            target[at + 1] = (byte) packed;
        } else {
            for (int i = 0; i < 4; i++) target[at + i] = (byte) (rgba >>> (24 - 8 * i));
        }
    }

    private static int clamp(int value) { return Math.max(0, Math.min(255, value)); }

    /** Decode the RGB and alpha selectors once per command, outside the rasterizer loops. */
    private static final class CombineCycle {
        private int a, b, c, d, aa, ab, ac, ad;
        private boolean alphaFactor, usesDetail;

        void configure(int high, int low, boolean last) {
            a = (high >>> (last ? 5 : 20)) & 15;
            b = (low >>> (last ? 24 : 28)) & 15;
            int factor = (high >>> (last ? 0 : 15)) & 31;
            alphaFactor = factor >= 7 && factor <= 12;
            c = alphaFactor ? factor - 7 : Math.min(15, factor);
            d = (low >>> (last ? 6 : 15)) & 7;
            aa = (last ? low >>> 21 : high >>> 12) & 7;
            ab = (low >>> (last ? 3 : 12)) & 7;
            ac = (last ? low >>> 18 : high >>> 9) & 7;
            ad = (low >>> (last ? 0 : 9)) & 7;
            usesDetail = a == 2 || b == 2 || c == 2 || d == 2 || aa == 2 || ab == 2 || ac == 2 || ad == 2;
        }

        int apply(int[] colors) {
            int x = colors[a], y = colors[b], scale = colors[c], bias = colors[d];
            int result = bias & 0xffffff00;
            if (scale != 0 && x != y) {
                if (alphaFactor) scale = (scale & 255) * 0x01010101;
                result = 0;
                for (int shift = 24; shift > 0; shift -= 8) {
                    int diff = ((x >>> shift) & 255) - ((y >>> shift) & 255);
                    int value = diff * ((scale >>> shift) & 255) / 255 + ((bias >>> shift) & 255);
                    result |= clamp(value) << shift;
                }
            }
            int alpha = ((colors[aa] & 255) - (colors[ab] & 255)) * (colors[ac] & 255) / 255 + (colors[ad] & 255);
            return result | clamp(alpha);
        }
    }
}
