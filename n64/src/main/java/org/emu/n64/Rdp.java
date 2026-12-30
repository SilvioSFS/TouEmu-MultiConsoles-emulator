// SPDX-License-Identifier: MIT
package org.emu.n64;

import org.emu.core.StateCodec;

/** Synchronous software subset of the RDP. Coordinates are sampled at pixel centers. */
final class Rdp {
    private static final int[] EXPAND_5 = new int[32];
    static {
        for (int i = 0; i < 32; i++) EXPAND_5[i] = i * 255 / 31;
    }
    private final byte[] ram, dmem;
    private byte[][] samples;
    private boolean doubleResolution;
    private boolean forceTextureFiltering;

    void setForceTextureFiltering(boolean enabled) {
        forceTextureFiltering = enabled;
    }
    private byte[] target;
    private final double[] base = new double[7], stepX = new double[7], stepEdge = new double[7];
    private final CombineCycle firstCycle = new CombineCycle(), lastCycle = new CombineCycle();
    private final int[] colors = new int[16];
    private int start, end, current, status;
    private int colorAddress, colorFormat, stride, bytes, color, cycleType;
    private int minX, minY, maxX, maxY;
    private final RdpTextures textures = new RdpTextures();
    private int modes, render, blend, depthAddress;
    private int fog, primitiveDepth;
    private RdpGlBackend glBackend;
    private final float[] glVx = new float[12];
    private final float[] glVy = new float[12];
    private final float[] glVz = new float[12];
    private final float[] glVr = new float[12];
    private final float[] glVg = new float[12];
    private final float[] glVb = new float[12];
    private final float[] glVa = new float[12];
    private final float[] glVs = new float[12];
    private final float[] glVt = new float[12];
    private final float[] glVw = new float[12];

    void attachGlBackend(RdpGlBackend backend) {
        if (this.glBackend != null && this.glBackend != backend) {
            this.glBackend.close();
        }
        this.glBackend = backend;
    }

    RdpGlBackend glBackend() { return glBackend; }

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
        if (enabled == doubleResolution) return;
        doubleResolution = enabled;
        samples = enabled ? new byte[][] {ram, ram.clone(), ram.clone(), ram.clone()} : new byte[][] {ram};
        target = ram;
    }

    boolean isDoubleResolution() { return doubleResolution; }
    byte[][] samples() { return samples; }

    void copyFromCpu(int address, int count) {
        for (int i = 1; i < samples.length; i++) System.arraycopy(ram, address, samples[i], address, count);
    }

    void reset() {
        target = ram;
        copyFromCpu(0, ram.length);
        start = end = current = status = 0;
        colorAddress = colorFormat = stride = bytes = color = cycleType = 0;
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
        if (glBackend != null) glBackend.reset();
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
                case 0, 0x26, 0x27, 0x28, 0x2a, 0x2b, 0x2c -> { }
                case 8, 9, 10, 11, 12, 13, 14, 15, 0x24, 0x25, 0x36 -> {
                    if (glBackend != null && colorAddress == depthAddress && op == 0x36) {
                        glBackend.clearDepth();
                    }
                    if (useGlForCurrentTarget()) {
                        if (op == 0x36) glFill(first, second);
                        else if (op >= 0x24) glTextureRectangle(first, second, op == 0x25);
                        else glTriangle(op, first, second);
                    } else {
                        for (int i = 0; i < samples.length; i++) {
                            target = samples[i];
                            if (op == 0x36) fill(first, second);
                            else if (op >= 0x24) textureRectangle(first, second, op == 0x25);
                            else if (samples.length == 1) triangle(op, first, second, 0.5, 0.5);
                            else triangle(op, first, second, 0.25 + (i & 1) * 0.5, 0.25 + (i >> 1) * 0.5);
                        }
                    }
                }
                case 0x29 -> {
                    sync = true;
                    if (glBackend != null) glBackend.flush();
                }
                case 0x2d -> {
                    minX = (first >>> 14) & 1023;
                    minY = (first >>> 2) & 1023;
                    maxX = (second >>> 14) & 1023;
                    maxY = (second >>> 2) & 1023;
                    if (glBackend != null) glBackend.setScissor(minX, minY, maxX, maxY);
                }
                case 0x2e -> primitiveDepth = second >>> 16;
                case 0x2f -> {
                    modes = first;
                    render = second;
                    cycleType = (first >>> 20) & 3;
                }
                case 0x30, 0x32, 0x33, 0x34, 0x35, 0x3d -> {
                    if (glBackend != null) {
                        glBackend.flush();
                        if (op != 0x3d) glBackend.syncPending();
                    }
                    if (op == 0x3d && glBackend != null) {
                        int texImgAddr = second & 0x00ffffff;
                        if (glBackend.hasColorSurface(texImgAddr)) {
                            int imgW = (first & 1023) + 1;
                            int imgBytes = ((first >>> 19) & 3) == 3 ? 4 : 2;
                            glBackend.syncSurfaceToRdram(texImgAddr, ram, imgW, imgBytes, Math.max(240, imgW * 3 / 4));
                        }
                    }
                    textures.command(op, first, second, ram);
                }
                case 0x37 -> color = second;
                case 0x38 -> fog = second;
                case 0x39 -> blend = second;
                case 0x3a -> {
                    colors[3] = second; // Primitive
                    colors[14] = (first & 255) * 0x01010101; // Primitive LOD fraction
                }
                case 0x3b -> colors[5] = second; // Environment
                case 0x3c -> {
                    firstCycle.configure(first, second, false);
                    lastCycle.configure(first, second, true);
                    if (glBackend != null) glBackend.setCombineMode(first, second);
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
        boolean supported = (format == 0 && (size == 2 || size == 3)) // RGBA16, RGBA32
                || ((format == 4 || format == 2) && size == 1)        // I8, CI8
                || (format == 3 && (size == 1 || size == 2));         // IA44, IA88
        if (!supported) {
            throw new UnsupportedOperationException(String.format(
                    "Formato RDP ainda indisponível (formato %d, %d bits; comando %08x %08x).",
                    format, 4 << size, first, second));
        }
        colorAddress = second & 0x00fffff8;
        colorFormat = format;
        stride = (first & 1023) + 1;
        bytes = size == 1 ? 1 : size == 2 ? 2 : 4;
        if (useGlForCurrentTarget()) {
            glBackend.setColorImage(colorAddress, stride, bytes);
        }
    }

    private boolean useGlForCurrentTarget() {
        return glBackend != null && colorFormat == 0 && bytes >= 2 && stride >= 160 && colorAddress != depthAddress;
    }

    private void glFill(int first, int second) {
        if (bytes == 0 || cycleType == 2) return;
        int inclusive = cycleType == 3 ? 1 : 0;
        int right = Math.min(Math.min(maxX, stride), ((first >>> 14) & 1023) + inclusive);
        int bottom = Math.min(maxY, ((first >>> 2) & 1023) + inclusive);
        int left = Math.max(minX, (second >>> 14) & 1023);
        int top = Math.max(minY, (second >>> 2) & 1023);
        if (left < right && top < bottom) {
            glBackend.fillRect(left, top, right, bottom, cycleType, color, bytes, render, blend, fog, colors);
        }
    }

    private void glTextureRectangle(int first, int second, boolean flip) {
        int s = word(current + 8), delta = word(current + 12);
        int ds = (short) (delta >>> 16), dt = (short) delta;
        int left = (second >>> 14) & 1023, top = (second >>> 2) & 1023;
        int right = ((first >>> 14) & 1023) + (cycleType == 2 ? 1 : 0);
        int bottom = ((first >>> 2) & 1023) + (cycleType == 2 ? 1 : 0);
        if (cycleType == 2) ds >>= 2;
        if (left >= right || top >= bottom) return;
        int tile = (second >>> 24) & 7;
        float s0 = (short) (s >>> 16) / 32.0f;
        float t0 = (short) s / 32.0f;
        float dsf = ds / 1024.0f;
        float dtf = dt / 1024.0f;
        glBackend.textureRect(left, top, right, bottom, tile, flip, s0, t0, dsf, dtf,
                cycleType, modes, render, blend, fog, colors, textures);
    }

    private void glTriangle(int op, int first, int second) {
        boolean shaded = (op & 4) != 0, textured = (op & 2) != 0;
        int rgba = current + 32, stw = rgba + (shaded ? 64 : 0), zOff = stw + (textured ? 64 : 0);
        if (shaded) coefficients(rgba, 0, 4);
        if (textured) coefficients(stw, 4, 3);
        boolean zBuffer = (op & 1) != 0;
        int z0 = zBuffer ? word(zOff) : 0, dzdx = zBuffer ? word(zOff + 4) : 0, dzde = zBuffer ? word(zOff + 8) : 0;
        int tile = (first >>> 16) & 7;
        boolean perspective = (modes & 0x80000) != 0;
        double top = yCoordinate(second), mid = yCoordinate(second >>> 16), bottom = yCoordinate(first);
        double floorTop = Math.floor(top);
        int vCount = 0;

        if (mid > top) {
            double dy0 = top - floorTop;
            double dy1 = mid - floorTop;
            double xm0 = edge(16, dy0), xn0 = edge(24, dy0);
            double xm1 = edge(16, dy1), xn1 = edge(24, dy1);
            vCount = emitGlTrapezoid(vCount, top, mid, dy0, dy1, xm0, xn0, xm1, xn1,
                    shaded, textured, zBuffer, perspective, z0, dzdx, dzde);
        }
        if (bottom > mid) {
            double dy1 = mid - floorTop;
            double dy2 = bottom - floorTop;
            double xm1 = edge(16, dy1), xn1 = edge(8, 0.0);
            double xm2 = edge(16, dy2), xn2 = edge(8, bottom - mid);
            vCount = emitGlTrapezoid(vCount, mid, bottom, dy1, dy2, xm1, xn1, xm2, xn2,
                    shaded, textured, zBuffer, perspective, z0, dzdx, dzde);
        }
        if (vCount >= 3) {
            glBackend.drawTriangle(vCount, glVx, glVy, glVz, glVr, glVg, glVb, glVa, glVs, glVt, glVw,
                    shaded, textured, zBuffer, perspective, tile, cycleType, modes, render, blend, fog, colors, textures);
        }
    }

    private int emitGlTrapezoid(int idx, double y0, double y1, double dy0, double dy1,
                                double xm0, double xn0, double xm1, double xn1,
                                boolean shaded, boolean textured, boolean zBuffer, boolean perspective,
                                int z0, int dzdx, int dzde) {
        if (idx + 6 > glVx.length) return idx;
        boolean topDeg = Math.abs(xn0 - xm0) < 1e-4;
        boolean botDeg = Math.abs(xn1 - xm1) < 1e-4;
        if (topDeg && botDeg) return idx;
        if (!topDeg) {
            putGlVertex(idx++, xm0, y0, 0.0, dy0, shaded, textured, zBuffer, perspective, z0, dzdx, dzde);
            putGlVertex(idx++, xn0, y0, xn0 - xm0, dy0, shaded, textured, zBuffer, perspective, z0, dzdx, dzde);
            putGlVertex(idx++, xm1, y1, 0.0, dy1, shaded, textured, zBuffer, perspective, z0, dzdx, dzde);
        }
        if (!botDeg) {
            putGlVertex(idx++, xn0, y0, xn0 - xm0, dy0, shaded, textured, zBuffer, perspective, z0, dzdx, dzde);
            putGlVertex(idx++, xn1, y1, xn1 - xm1, dy1, shaded, textured, zBuffer, perspective, z0, dzdx, dzde);
            putGlVertex(idx++, xm1, y1, 0.0, dy1, shaded, textured, zBuffer, perspective, z0, dzdx, dzde);
        }
        return idx;
    }

    private void putGlVertex(int idx, double x, double y, double dx, double dy,
                             boolean shaded, boolean textured, boolean zBuffer, boolean perspective,
                             int z0, int dzdx, int dzde) {
        glVx[idx] = (float) x;
        glVy[idx] = (float) y;
        if ((render & 4) != 0) {
            glVz[idx] = (primitiveDepth & 0xFFFF) / 65535.0f;
        } else if (zBuffer) {
            double cz = z0 + dx * dzdx + dy * dzde;
            glVz[idx] = (float) Math.max(0.0, Math.min(1.0, (cz / 32768.0) / 65535.0));
        } else {
            glVz[idx] = 0.0f;
        }
        if (shaded) {
            glVr[idx] = clamp((int) interpolate(0, dx, dy)) / 255.0f;
            glVg[idx] = clamp((int) interpolate(1, dx, dy)) / 255.0f;
            glVb[idx] = clamp((int) interpolate(2, dx, dy)) / 255.0f;
            glVa[idx] = clamp((int) interpolate(3, dx, dy)) / 255.0f;
        } else {
            glVr[idx] = glVg[idx] = glVb[idx] = glVa[idx] = 1.0f;
        }
        if (textured) {
            double cs = interpolate(4, dx, dy);
            double ct = interpolate(5, dx, dy);
            double cw = interpolate(6, dx, dy);
            double scale = perspective && cw > 0 ? 1024.0 / cw : 1.0 / 32.0;
            glVs[idx] = (float) (cs * scale);
            glVt[idx] = (float) (ct * scale);
            // Normalized 1/W for hardware perspective-correct UV/color interpolation in OpenGL
            glVw[idx] = (perspective && cw > 1e-3) ? (float) (cw / 32768.0) : 1.0f;
        } else {
            glVs[idx] = glVt[idx] = 0.0f;
            glVw[idx] = 1.0f;
        }
    }

    private void fill(int first, int second) {
        if (bytes == 0 || cycleType == 2) throw new UnsupportedOperationException("RDP: configuração de preenchimento inválida.");
        int inclusive = cycleType == 3 ? 1 : 0;
        int right = Math.min(Math.min(maxX, stride), ((first >>> 14) & 1023) + inclusive);
        int bottom = Math.min(maxY, ((first >>> 2) & 1023) + inclusive);
        int left = Math.max(minX, (second >>> 14) & 1023);
        int top = Math.max(minY, (second >>> 2) & 1023);
        long wideColor = ((long) color << 32) | Integer.toUnsignedLong(color);
        for (int y = top; y < bottom; y++) {
            int line = colorAddress + y * stride * bytes;
            if (cycleType == 3 && left < right && line >= 0 && line + right * bytes <= target.length) {
                if (color == (color & 255) * 0x01010101) {
                    java.util.Arrays.fill(target, line + left * bytes, line + right * bytes, (byte) color);
                    continue;
                }
                if (bytes == 2 && (color >>> 16) == (color & 0xffff)) {
                    int pos = line + left * 2;
                    int endPos = line + right * 2;
                    if ((pos & 3) != 0 && pos < endPos) {
                        N64Memory.BE_SHORT.set(target, pos, (short) color);
                        pos += 2;
                    }
                    while (pos <= endPos - 8) {
                        N64Memory.BE_LONG.set(target, pos, wideColor);
                        pos += 8;
                    }
                    while (pos <= endPos - 4) {
                        N64Memory.BE_INT.set(target, pos, color);
                        pos += 4;
                    }
                    if (pos < endPos) {
                        N64Memory.BE_SHORT.set(target, pos, (short) color);
                    }
                    continue;
                }
            }
            for (int x = left; x < right; x++) {
                if (cycleType != 3) {
                    pixel(x, y, -1, -1, -1, -1);
                    continue;
                }
                int address = line + x * bytes;
                if (address < 0 || address > ram.length - bytes) continue;
                if (bytes == 1) {
                    target[address] = (byte) (color >>> ((3 - (address & 3)) * 8));
                } else {
                    int pixel = bytes == 4 || (address & 2) != 0 ? color : color >>> 16;
                    for (int i = 0; i < bytes; i++) target[address + i] = (byte) (pixel >>> ((bytes - 1 - i) * 8));
                }
            }
        }
    }

    private int word(int address) {
        if ((status & 1) != 0) {
            return (int) N64Memory.BE_INT.get(dmem, address & 4095);
        }
        return (int) N64Memory.BE_INT.get(ram, address);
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
        boolean filter = forceTextureFiltering || (samples.length > 1 && (modes & 0x2000) != 0);
        int z0 = zBuffer ? word(z) : 0, dzdx = zBuffer ? word(z + 4) : 0, dzde = zBuffer ? word(z + 8) : 0;
        int tile = (first >>> 16) & 7;
        boolean perspective = (modes & 0x80000) != 0;
        double top = yCoordinate(second), mid = yCoordinate(second >>> 16), bottom = yCoordinate(first);
        double floorTop = Math.floor(top);
        boolean left = (first & 0x800000) != 0;
        int limitX = Math.min(stride, maxX);
        double drdx = stepX[0], dgdx = stepX[1], dbdx = stepX[2], dadx = stepX[3];
        double dsdx = stepX[4], dtdx = stepX[5], dwdx = stepX[6];
        for (int y = Math.max(minY, (int) Math.ceil(top - centerY)); y < maxY && y + centerY < bottom; y++) {
            double dy = y + centerY - floorTop;
            double major = edge(16, dy);
            double minor = y + centerY < mid ? edge(24, dy) : edge(8, y + centerY - mid);
            int startX = Math.max(minX, (int) Math.ceil((left ? major : minor) - centerX));
            double stopX = Math.min(limitX, left ? minor : major);
            if (startX + centerX >= stopX) continue;
            double dx0 = startX + centerX - major;
            double cr = shaded ? base[0] + dx0 * drdx + dy * stepEdge[0] : 0;
            double cg = shaded ? base[1] + dx0 * dgdx + dy * stepEdge[1] : 0;
            double cb = shaded ? base[2] + dx0 * dbdx + dy * stepEdge[2] : 0;
            double ca = shaded ? base[3] + dx0 * dadx + dy * stepEdge[3] : 0;
            double cs = textured ? base[4] + dx0 * dsdx + dy * stepEdge[4] : 0;
            double ct = textured ? base[5] + dx0 * dtdx + dy * stepEdge[5] : 0;
            double cw = textured ? base[6] + dx0 * dwdx + dy * stepEdge[6] : 0;
            double cz = zBuffer ? z0 + dx0 * dzdx + dy * dzde : 0;
            boolean earlyZCompare = (render & 16) != 0 && depthAddress >= 0;
            boolean usePrimDepth = (render & 4) != 0;
            int rowIndexBase = y * stride;
            int ramLen = ram.length;
            byte[] dst = target;
            for (int x = startX; x + centerX < stopX; x++) {
                int depth = -1;
                if (zBuffer) {
                    depth = Math.max(0, Math.min(65535, (int) (cz / 32768)));
                    cz += dzdx;
                }
                int effDepth = usePrimDepth ? primitiveDepth : depth;
                if (earlyZCompare && effDepth >= 0) {
                    int zOff = depthAddress + (rowIndexBase + x) * 2;
                    if (zOff <= ramLen - 2 && effDepth > (((short) N64Memory.BE_SHORT.get(dst, zOff)) & 0xffff)) {
                        if (shaded) { cr += drdx; cg += dgdx; cb += dbdx; ca += dadx; }
                        if (textured) { cs += dsdx; ct += dtdx; cw += dwdx; }
                        continue;
                    }
                }
                int shade = -1, texel = -1, detail = -1;
                if (shaded) {
                    shade = (clamp((int) cr) << 24) | (clamp((int) cg) << 16)
                            | (clamp((int) cb) << 8) | clamp((int) ca);
                    cr += drdx; cg += dgdx; cb += dbdx; ca += dadx;
                }
                if (textured) {
                    double scale = perspective && cw > 0 ? 1024.0 / cw : 1.0 / 32;
                    if (filter) scale *= 32;
                    int u = (int) Math.floor(cs * scale);
                    int v = (int) Math.floor(ct * scale);
                    texel = filter ? textures.filtered(tile, u, v, modes) : textures.sample(tile, u, v, modes);
                    if (cycleType == 1 && firstCycle.usesDetail) {
                        int next = (tile + 1) & 7;
                        detail = filter ? textures.filtered(next, u, v, modes) : textures.sample(next, u, v, modes);
                    } else detail = texel;
                    cs += dsdx; ct += dtdx; cw += dwdx;
                }
                pixel(x, y, texel, detail, shade, depth);
            }
        }
    }

    private void pixel(int x, int y, int texel, int detail, int shade, int depth) {
        int index = y * stride + x, at = colorAddress + index * bytes;
        if (bytes == 0 || at < 0 || at > ram.length - bytes) return;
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
        if ((render & 0x4000) != 0 && (rgba & 255) < 255) {
            int alpha = rgba & 255;
            int invAlpha = 255 - alpha;
            if (bytes == 2 && colorFormat == 0) {
                int old = ((short) N64Memory.BE_SHORT.get(target, at)) & 0xffff;
                int rSum = ((rgba >>> 24) & 255) * alpha + EXPAND_5[(old >>> 11) & 31] * invAlpha;
                int gSum = ((rgba >>> 16) & 255) * alpha + EXPAND_5[(old >>> 6) & 31] * invAlpha;
                int bSum = ((rgba >>> 8) & 255) * alpha + EXPAND_5[(old >>> 1) & 31] * invAlpha;
                int r = (rSum + 1 + (rSum >>> 8)) >>> 8;
                int g = (gSum + 1 + (gSum >>> 8)) >>> 8;
                int b = (bSum + 1 + (bSum >>> 8)) >>> 8;
                rgba = (r << 24) | (g << 16) | (b << 8) | alpha;
            } else if (bytes == 1 && (colorFormat == 4 || colorFormat == 2)) {
                int sum = ((rgba >>> 24) & 255) * alpha + (target[at] & 255) * invAlpha;
                int value = (sum + 1 + (sum >>> 8)) >>> 8;
                rgba = (value << 24) | (rgba & 0x00ffffff);
            } else if (bytes == 2 && colorFormat == 3) {
                int sum = ((rgba >>> 24) & 255) * alpha + (target[at] & 255) * invAlpha;
                int value = (sum + 1 + (sum >>> 8)) >>> 8;
                rgba = (value << 24) | (rgba & 0x00ffffff);
            } else if (bytes == 4) {
                int old = (int) N64Memory.BE_INT.get(target, at);
                int rSum = ((rgba >>> 24) & 255) * alpha + ((old >>> 24) & 255) * invAlpha;
                int gSum = ((rgba >>> 16) & 255) * alpha + ((old >>> 16) & 255) * invAlpha;
                int bSum = ((rgba >>> 8) & 255) * alpha + ((old >>> 8) & 255) * invAlpha;
                int r = (rSum + 1 + (rSum >>> 8)) >>> 8;
                int g = (gSum + 1 + (gSum >>> 8)) >>> 8;
                int b = (bSum + 1 + (bSum >>> 8)) >>> 8;
                rgba = (r << 24) | (g << 16) | (b << 8) | alpha;
            }
        }
        if (hasDepth && (render & 32) != 0) {
            N64Memory.BE_SHORT.set(target, z, (short) depth);
        }
        if (bytes == 1) {
            target[at] = colorFormat == 3
                    ? (byte) (((rgba >>> 24) & 0xf0) | ((rgba >>> 4) & 0x0f))
                    : (byte) (rgba >>> 24);
        } else if (bytes == 2) {
            if (colorFormat == 3) {
                target[at] = (byte) (rgba >>> 24);
                target[at + 1] = (byte) rgba;
            } else {
                int packed = ((rgba >>> 16) & 0xf800) | ((rgba >>> 13) & 0x7c0) | ((rgba >>> 10) & 62) | 1;
                N64Memory.BE_SHORT.set(target, at, (short) packed);
            }
        } else {
            N64Memory.BE_INT.set(target, at, rgba);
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
            int result;
            if (scale == 0 || x == y) {
                result = bias & 0xffffff00;
            } else {
                int sr, sg, sb;
                if (alphaFactor) {
                    sr = sg = sb = scale & 255;
                } else {
                    sr = (scale >>> 24) & 255;
                    sg = (scale >>> 16) & 255;
                    sb = (scale >>> 8) & 255;
                }
                int r = clamp((((x >>> 24) & 255) - ((y >>> 24) & 255)) * sr / 255 + ((bias >>> 24) & 255));
                int g = clamp((((x >>> 16) & 255) - ((y >>> 16) & 255)) * sg / 255 + ((bias >>> 16) & 255));
                int bl = clamp((((x >>> 8) & 255) - ((y >>> 8) & 255)) * sb / 255 + ((bias >>> 8) & 255));
                result = (r << 24) | (g << 16) | (bl << 8);
            }
            int alpha = ((colors[aa] & 255) - (colors[ab] & 255)) * (colors[ac] & 255) / 255 + (colors[ad] & 255);
            return result | clamp(alpha);
        }

        void saveState(StateCodec.Writer out) {
            out.writeInt(a);
            out.writeInt(b);
            out.writeInt(c);
            out.writeInt(d);
            out.writeInt(aa);
            out.writeInt(ab);
            out.writeInt(ac);
            out.writeInt(ad);
            out.writeBoolean(alphaFactor);
            out.writeBoolean(usesDetail);
        }

        void loadState(StateCodec.Reader in) {
            a = in.readInt();
            b = in.readInt();
            c = in.readInt();
            d = in.readInt();
            aa = in.readInt();
            ab = in.readInt();
            ac = in.readInt();
            ad = in.readInt();
            if ((a | b | c | d | aa | ab | ac | ad) < 0 || a >= 16 || b >= 16 || c >= 16 || d >= 16
                    || aa >= 16 || ab >= 16 || ac >= 16 || ad >= 16) {
                throw new IllegalArgumentException("Estado do Color Combiner RDP inválido.");
            }
            alphaFactor = in.readBoolean();
            usesDetail = in.readBoolean();
        }
    }

    void saveState(StateCodec.Writer out) {
        out.writeInt(start);
        out.writeInt(end);
        out.writeInt(current);
        out.writeInt(status);
        out.writeInt(colorAddress);
        out.writeInt(colorFormat);
        out.writeInt(stride);
        out.writeInt(bytes);
        out.writeInt(color);
        out.writeInt(cycleType);
        out.writeInt(minX);
        out.writeInt(minY);
        out.writeInt(maxX);
        out.writeInt(maxY);
        out.writeInt(modes);
        out.writeInt(render);
        out.writeInt(blend);
        out.writeInt(depthAddress);
        out.writeInt(fog);
        out.writeInt(primitiveDepth);
        out.writeInts(colors);
        firstCycle.saveState(out);
        lastCycle.saveState(out);
        textures.saveState(out);
    }

    void loadState(StateCodec.Reader in) {
        start = in.readInt();
        end = in.readInt();
        current = in.readInt();
        status = in.readInt();
        colorAddress = in.readInt();
        colorFormat = in.readInt();
        stride = in.readInt();
        bytes = in.readInt();
        color = in.readInt();
        cycleType = in.readInt();
        minX = in.readInt();
        minY = in.readInt();
        maxX = in.readInt();
        maxY = in.readInt();
        modes = in.readInt();
        render = in.readInt();
        blend = in.readInt();
        depthAddress = in.readInt();
        fog = in.readInt();
        primitiveDepth = in.readInt();
        in.readInts(colors);
        firstCycle.loadState(in);
        lastCycle.loadState(in);
        textures.loadState(in);
        target = ram;
        copyFromCpu(0, ram.length);
    }
}
