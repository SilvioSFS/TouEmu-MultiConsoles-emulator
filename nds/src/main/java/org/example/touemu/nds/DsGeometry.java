package org.example.touemu.nds;

import org.example.touemu.core.StateCodec;

import java.util.Arrays;

/** Synchronous geometry engine. Coordinates and matrix parameters arrive as fixed-point values. */
final class DsGeometry {
    private static final int WIDTH = DsVideo.WIDTH, HEIGHT = DsVideo.HEIGHT;
    private final DsVideo video;
    private final int[] args = new int[32];
    private int packed, command, used, required;
    private final float[] projection = new float[16], model = new float[16], texture = new float[16];
    private final float[] clip = new float[16], operand = new float[16], product = new float[16];
    private final float[][] stack = new float[34][16];
    private int mode, pointer, viewport;
    private final Vertex[] vertices = { new Vertex(), new Vertex(), new Vertex(), new Vertex() };
    private int[] front = new int[WIDTH * HEIGHT], back = new int[WIDTH * HEIGHT];
    private final float[] depth = new float[WIDTH * HEIGHT];
    private int color, count, primitive, x, y, z, tex, palette, attributes, material;
    private float s, t;
    private boolean swapPending;

    DsGeometry(DsVideo video) { this.video = video; }

    void reset() {
        Arrays.fill(front, 0);
        Arrays.fill(back, 0);
        Arrays.fill(depth, Float.POSITIVE_INFINITY);
        identity(model);
        identity(projection);
        identity(texture);
        identity(clip);
        for (float[] matrix : stack) identity(matrix);
        packed = command = used = required = mode = pointer = count = 0;
        x = y = z = tex = palette = 0;
        s = t = 0;
        primitive = -1;
        swapPending = false;
        viewport = 0xbfff0000;
        color = material = 0xffffffff;
        attributes = 31 << 16;
    }

    // Packed FIFO words contain up to four opcodes followed by their argument words.
    void command(int offset, int value) {
        if (offset < 0x440) {
            if (required == 0) packed = value;
            else if (!parameter(value)) return;
            while (packed != 0) {
                command = packed & 255;
                packed >>>= 8;
                required = words(command);
                if (required != 0) return;
                execute();
            }
        } else {
            int op = (offset - 0x400) >>> 2;
            if (required == 0 || command != op) {
                packed = used = 0;
                command = op;
                required = words(op);
            }
            if (required == 0) execute();
            else parameter(value);
        }
    }

    private boolean parameter(int value) {
        args[used++] = value;
        if (used < required) return false;
        execute();
        required = used = 0;
        return true;
    }

    private static int words(int op) {
        return switch (op) {
            case 0, 0x11, 0x15, 0x41 -> 0;
            case 0x16, 0x18 -> 16;
            case 0x17, 0x19 -> 12;
            case 0x1a -> 9;
            case 0x1b, 0x1c, 0x70 -> 3;
            case 0x23, 0x71 -> 2;
            case 0x34 -> 32;
            default -> 1;
        };
    }

    private void execute() {
        int a = args[0];
        if (command >= 0x10 && command <= 0x1c) {
            matrixCommand(a);
            return;
        }
        switch (command) {
            case 0x20 -> color = DsVideo.color(a);
            case 0x21 -> color = material;
            case 0x22 -> {
                s = (short) a / 16f;
                t = (short) (a >>> 16) / 16f;
                if (tex >>> 30 == 1) {
                    float old = s;
                    s = old * texture[0] + t * texture[4] + (texture[8] + texture[12]) / 16;
                    t = old * texture[1] + t * texture[5] + (texture[9] + texture[13]) / 16;
                }
            }
            case 0x23 -> vertex((short) a, (short) (a >>> 16), (short) args[1]);
            case 0x24 -> vertex((short) (a << 6), (short) (a >> 4), (short) (a >> 14));
            case 0x25 -> vertex((short) a, (short) (a >>> 16), z);
            case 0x26 -> vertex((short) a, y, (short) (a >>> 16));
            case 0x27 -> vertex(x, (short) a, (short) (a >>> 16));
            case 0x28 -> vertex(x + (a << 22 >> 22), y + (a << 12 >> 22), z + (a << 2 >> 22));
            case 0x29 -> attributes = a;
            case 0x2a -> tex = a;
            case 0x2b -> palette = a & 0x1fff;
            case 0x30 -> {
                material = DsVideo.color(a);
                if ((a & 0x8000) != 0) color = material;
            }
            case 0x40 -> { primitive = a & 3; count = 0; }
            case 0x41 -> primitive = -1;
            case 0x50 -> {
                if (swapPending) performSwap();
                swapPending = true;
            }
            case 0x60 -> viewport = a;
            default -> { }
        }
    }

    private void matrixCommand(int a) {
        if (command == 0x10) { mode = a & 3; return; }
        float[] matrix = mode == 0 ? projection : mode == 3 ? texture : model;
        int slot = mode == 0 ? 32 : mode == 3 ? 33 : pointer;
        switch (command) {
            case 0x11 -> {
                copy(matrix, stack[slot]);
                if (matrix == model) pointer = (pointer + 1) & 31;
            }
            case 0x12 -> {
                if (matrix == model) pointer = (pointer - (a << 26 >> 26)) & 31;
                copy(stack[matrix == model ? pointer : slot], matrix);
            }
            case 0x13 -> copy(matrix, stack[matrix == model ? a & 31 : slot]);
            case 0x14 -> copy(stack[matrix == model ? a & 31 : slot], matrix);
            case 0x15 -> identity(matrix);
            default -> {
                identity(operand);
                if (command >= 0x1b) {
                    for (int i = 0; i < 3; i++) operand[command == 0x1b ? i * 5 : 12 + i] = args[i] / 4096f;
                } else {
                    int columns = required == 16 ? 4 : 3;
                    for (int i = 0; i < required; i++) operand[i / columns * 4 + i % columns] = args[i] / 4096f;
                }
                if (command <= 0x17) copy(operand, matrix);
                else {
                    multiply(operand, matrix, product);
                    copy(product, matrix);
                }
            }
        }
        if (matrix != texture) multiply(model, projection, clip);
    }

    int result(int word) {
        return (int) ((word < 16 ? clip[word] : model[(word - 16) / 3 * 4 + (word - 16) % 3]) * 4096);
    }

    private static void identity(float[] m) {
        Arrays.fill(m, 0);
        m[0] = m[5] = m[10] = m[15] = 1;
    }

    private static void copy(float[] from, float[] to) { System.arraycopy(from, 0, to, 0, 16); }

    private static void multiply(float[] a, float[] b, float[] out) {
        for (int i = 0; i < 16; i += 4) {
            for (int j = 0; j < 4; j++) {
                out[i + j] = a[i] * b[j] + a[i + 1] * b[j + 4] + a[i + 2] * b[j + 8] + a[i + 3] * b[j + 12];
            }
        }
    }

    private float transform(int col) {
        return x * clip[col] + y * clip[col + 4] + z * clip[col + 8] + 4096 * clip[col + 12];
    }

    private void vertex(int vx, int vy, int vz) {
        x = (short) vx;
        y = (short) vy;
        z = (short) vz;
        if (primitive < 0) return;
        Vertex v = vertices[count++];
        v.w = transform(3);
        int left = viewport & 255, bottom = viewport >>> 8 & 255;
        int width = (viewport >>> 16 & 255) - left + 1, height = (viewport >>> 24) - bottom + 1;
        v.x = left + (transform(0) / v.w + 1) * width * 0.5f;
        v.y = HEIGHT - bottom - (transform(1) / v.w + 1) * height * 0.5f;
        v.z = transform(2) / v.w;
        v.color = color;
        v.s = s;
        v.t = t;
        if (count < 3 + (primitive & 1)) return;
        Vertex a = vertices[0], b = vertices[1], c = vertices[2], d = vertices[3];
        triangle(a, b, c);
        if (primitive == 1) triangle(a, c, d);
        if (primitive == 3) triangle(b, c, d);
        count = 0;
        if (primitive == 2) {
            vertices[0] = b; vertices[1] = c; vertices[2] = a;
            count = 2;
        } else if (primitive == 3) {
            vertices[0] = c; vertices[1] = d; vertices[2] = a; vertices[3] = b;
            count = 2;
        }
    }

    void overlay(int[] pixels) {
        for (int i = 0; i < pixels.length; i++) {
            if (front[i] != 0) pixels[i] = front[i];
        }
    }

    int[] frontBuffer() { return front; }

    void flushSwap() {
        if (!swapPending) return;
        performSwap();
        swapPending = false;
    }

    private void performSwap() {
        int[] swap = front;
        front = back;
        back = swap;
        Arrays.fill(back, 0);
        Arrays.fill(depth, Float.POSITIVE_INFINITY);
    }

    private void triangle(Vertex a, Vertex b, Vertex c) {
        if (a.w <= 0 || b.w <= 0 || c.w <= 0) return;
        float area = edge(a, b, c.x, c.y);
        if (!Float.isFinite(area) || Math.abs(area) < 0.001f) return;
        float inverse = 1f / area;
        int minX = Math.max(0, (int) Math.min(a.x, Math.min(b.x, c.x)));
        int maxX = Math.min(WIDTH - 1, (int) Math.max(a.x, Math.max(b.x, c.x)));
        int minY = Math.max(0, (int) Math.min(a.y, Math.min(b.y, c.y)));
        int maxY = Math.min(HEIGHT - 1, (int) Math.max(a.y, Math.max(b.y, c.y)));
        if (minX > maxX || minY > maxY) return;
        int format = (tex >>> 26) & 7;
        float duDx = (c.y - b.y) * inverse;
        float dvDx = (a.y - c.y) * inverse;
        float dwDx = -duDx - dvDx;
        float dzDx = (a.z - c.z) * duDx + (b.z - c.z) * dvDx;
        float startPx = minX + 0.5f;
        int spanMax = maxX - minX;
        int aColor = a.color;
        float[] zBuf = depth;
        int[] outBuf = back;

        float invAW = 0f, invBW = 0f, invCW = 0f;
        float aS = 0f, bS = 0f, cS = 0f, aT = 0f, bT = 0f, cT = 0f;
        float dsNumDx = 0f, dtNumDx = 0f, dDenDx = 0f;
        int texW = 0, texH = 0, texBase = 0, palBase = 0, wrapX = 0, wrapY = 0;
        boolean transparent0 = false, modulateTex = false;
        boolean flatColor = false;
        if (format != 0) {
            invAW = 1f / a.w;
            invBW = 1f / b.w;
            invCW = 1f / c.w;
            aS = a.s * invAW;
            bS = b.s * invBW;
            cS = c.s * invCW;
            aT = a.t * invAW;
            bT = b.t * invBW;
            cT = c.t * invCW;
            dsNumDx = (aS - cS) * duDx + (bS - cS) * dvDx;
            dtNumDx = (aT - cT) * duDx + (bT - cT) * dvDx;
            dDenDx = (invAW - invCW) * duDx + (invBW - invCW) * dvDx;
            texW = 8 << ((tex >>> 20) & 7);
            texH = 8 << ((tex >>> 23) & 7);
            texBase = (tex & 65535) << 3;
            wrapX = tex >>> 16;
            wrapY = tex >>> 17;
            transparent0 = (tex & (1 << 29)) != 0;
            palBase = palette * (format == 2 ? 8 : 16);
            modulateTex = (attributes & 48) == 0 && aColor != -1;
        } else {
            flatColor = aColor == b.color && aColor == c.color;
        }

        for (int py = minY; py <= maxY; py++) {
            float fy = py + 0.5f;
            float u0 = edge(b, c, startPx, fy) * inverse;
            float v0 = edge(c, a, startPx, fy) * inverse;
            float w0 = 1f - u0 - v0;
            int dxMin = 0, dxMax = spanMax;
            if (duDx == 0f) {
                if (u0 < 0f) continue;
            } else if (duDx > 0f) {
                if (u0 < 0f) {
                    int req = (int) (-u0 / duDx);
                    if (req > dxMin) dxMin = req;
                }
            } else {
                if (u0 < 0f) continue;
                int lim = (int) (-u0 / duDx) + 1;
                if (lim < dxMax) dxMax = lim;
            }
            if (dvDx == 0f) {
                if (v0 < 0f) continue;
            } else if (dvDx > 0f) {
                if (v0 < 0f) {
                    int req = (int) (-v0 / dvDx);
                    if (req > dxMin) dxMin = req;
                }
            } else {
                if (v0 < 0f) continue;
                int lim = (int) (-v0 / dvDx) + 1;
                if (lim < dxMax) dxMax = lim;
            }
            if (dwDx == 0f) {
                if (w0 < -0.00001f) continue;
            } else if (dwDx > 0f) {
                if (w0 < -0.00001f) {
                    int req = (int) ((-0.00001f - w0) / dwDx);
                    if (req > dxMin) dxMin = req;
                }
            } else {
                if (w0 < -0.00001f) continue;
                int lim = (int) ((-0.00001f - w0) / dwDx) + 1;
                if (lim < dxMax) dxMax = lim;
            }
            if (dxMin > dxMax) continue;
            float u = u0 + dxMin * duDx;
            float v = v0 + dxMin * dvDx;
            float w = w0 + dxMin * dwDx;
            float z = a.z * u + b.z * v + c.z * w;
            int index = py * WIDTH + minX + dxMin;
            int countPx = dxMax - dxMin + 1;
            if (format != 0) {
                float sNum = aS * u + bS * v + cS * w;
                float tNum = aT * u + bT * v + cT * w;
                float den = invAW * u + invBW * v + invCW * w;
                for (int k = 0; k < countPx; k++, index++, u += duDx, v += dvDx, w += dwDx, z += dzDx,
                        sNum += dsNumDx, tNum += dtNumDx, den += dDenDx) {
                    if (u < 0f || v < 0f || w < -0.00001f) continue;
                    if (z > zBuf[index]) continue;
                    float scale = 1f / den;
                    float sf = sNum * scale;
                    int tx = (int) sf;
                    if (sf < tx) tx--;
                    float tf = tNum * scale;
                    int ty = (int) tf;
                    if (tf < ty) ty--;
                    int result = sampleFast(format, tx, ty, texW, texH, texBase, wrapX, wrapY, transparent0, palBase);
                    if (result == 0) continue;
                    if (modulateTex) result = modulate(result, aColor);
                    zBuf[index] = z;
                    outBuf[index] = result;
                }
            } else if (flatColor) {
                for (int k = 0; k < countPx; k++, index++, u += duDx, v += dvDx, w += dwDx, z += dzDx) {
                    if (u < 0f || v < 0f || w < -0.00001f) continue;
                    if (z > zBuf[index]) continue;
                    zBuf[index] = z;
                    outBuf[index] = aColor;
                }
            } else {
                int ar = aColor >>> 16 & 255, ag = aColor >>> 8 & 255, ab = aColor & 255;
                int br = b.color >>> 16 & 255, bg = b.color >>> 8 & 255, bb = b.color & 255;
                int cr = c.color >>> 16 & 255, cg = c.color >>> 8 & 255, cb = c.color & 255;
                for (int k = 0; k < countPx; k++, index++, u += duDx, v += dvDx, w += dwDx, z += dzDx) {
                    if (u < 0f || v < 0f || w < -0.00001f) continue;
                    if (z > zBuf[index]) continue;
                    int r = (int) (ar * u + br * v + cr * w + 0.5f);
                    int g = (int) (ag * u + bg * v + cg * w + 0.5f);
                    int bl = (int) (ab * u + bb * v + cb * w + 0.5f);
                    zBuf[index] = z;
                    outBuf[index] = 0xff000000 | (r << 16) | (g << 8) | bl;
                }
            }
        }
    }

    private static int modulate(int a, int b) {
        int r = ((a >>> 16) & 255) * ((b >>> 16) & 255);
        int g = ((a >>> 8) & 255) * ((b >>> 8) & 255);
        int bl = (a & 255) * (b & 255);
        r = (r + (r >>> 8) + 1) >>> 8;
        g = (g + (g >>> 8) + 1) >>> 8;
        bl = (bl + (bl >>> 8) + 1) >>> 8;
        return 0xff000000 | (r << 16) | (g << 8) | bl;
    }

    private static int wrap(int value, int size, int flags) {
        if ((flags & 1) == 0) return value < 0 ? 0 : value >= size ? size - 1 : value;
        if ((flags & 4) != 0 && (value & size) != 0) value = ~value;
        return value & (size - 1);
    }

    private int sampleFast(int format, int tx, int ty, int width, int height, int base,
            int wrapX, int wrapY, boolean transparent0, int palBase) {
        tx = wrap(tx, width, wrapX);
        ty = wrap(ty, height, wrapY);
        int pixel = ty * width + tx;
        if (format == 7) {
            int direct = textureWord(base + (pixel << 1));
            return direct < 32768 ? 0 : DsVideo.color(direct);
        }
        if (format == 5) {
            int block = base + (((ty >>> 2) * (width >>> 2) + (tx >>> 2)) << 2);
            int code = (video.textureByte(block + (ty & 3)) >>> ((tx & 3) << 1)) & 3;
            int info = textureWord(0x20000 + ((block & 0x40000) >>> 2) + ((block & 0x1ffff) >>> 1));
            int address = palBase + ((info & 0x3fff) << 2);
            if (code == 3 && info < 0x8000) return 0;
            if (code >= 2 && (info & 0x4000) != 0) {
                int a = video.texturePalette(address), b = video.texturePalette(address + 2);
                int weight = info < 0x8000 ? 4 : code == 2 ? 5 : 3;
                int invW = 8 - weight;
                int r = (((a >>> 16 & 255) * weight + (b >>> 16 & 255) * invW) >>> 3);
                int g = (((a >>> 8 & 255) * weight + (b >>> 8 & 255) * invW) >>> 3);
                int bl = (((a & 255) * weight + (b & 255) * invW) >>> 3);
                return 0xff000000 | (r << 16) | (g << 8) | bl;
            }
            return video.texturePalette(address + (code << 1));
        }
        int bits = format == 2 ? 2 : format == 3 ? 4 : 8;
        int bitPos = pixel * bits;
        int code = (video.textureByte(base + (bitPos >>> 3)) >>> (bitPos & 7)) & ((1 << bits) - 1);
        if (format == 1 || format == 6) {
            int mask = format == 1 ? 31 : 7;
            if (code <= mask) return 0;
            code &= mask;
        } else if (code == 0 && transparent0) return 0;
        return video.texturePalette(palBase + (code << 1));
    }

    private int textureWord(int address) {
        return video.textureByte(address) | (video.textureByte(address + 1) << 8);
    }

    private static float edge(Vertex a, Vertex b, float x, float y) {
        return (x - a.x) * (b.y - a.y) - (y - a.y) * (b.x - a.x);
    }

    private static final class Vertex {
        float x, y, z, w, s, t;
        int color;
    }

    void saveState(StateCodec.Writer out) {
        out.writeInts(args);
        out.writeInt(packed);
        out.writeInt(command);
        out.writeInt(used);
        out.writeInt(required);
        out.writeFloats(projection);
        out.writeFloats(model);
        out.writeFloats(texture);
        out.writeFloats(clip);
        out.writeFloats(operand);
        out.writeFloats(product);
        for (float[] matrix : stack) out.writeFloats(matrix);
        out.writeInt(mode);
        out.writeInt(pointer);
        out.writeInt(viewport);
        for (Vertex v : vertices) {
            out.writeFloat(v.x);
            out.writeFloat(v.y);
            out.writeFloat(v.z);
            out.writeFloat(v.w);
            out.writeFloat(v.s);
            out.writeFloat(v.t);
            out.writeInt(v.color);
        }
        out.writeSparseInts(front, 0);
        out.writeSparseInts(back, 0);
        out.writeSparseFloats(depth, Float.POSITIVE_INFINITY);
        out.writeInt(color);
        out.writeInt(count);
        out.writeInt((primitive & 0xff) | (swapPending ? 0x100 : 0));
        out.writeInt(x);
        out.writeInt(y);
        out.writeInt(z);
        out.writeInt(tex);
        out.writeInt(palette);
        out.writeInt(attributes);
        out.writeInt(material);
        out.writeFloat(s);
        out.writeFloat(t);
    }

    void loadState(StateCodec.Reader in) {
        in.readInts(args);
        packed = in.readInt();
        command = in.readInt();
        used = in.readInt();
        required = in.readInt();
        if (used < 0 || used > args.length || required < 0 || required > args.length) {
            throw new IllegalArgumentException("Estado 3D DS inválido.");
        }
        in.readFloats(projection);
        in.readFloats(model);
        in.readFloats(texture);
        in.readFloats(clip);
        in.readFloats(operand);
        in.readFloats(product);
        for (float[] matrix : stack) in.readFloats(matrix);
        mode = in.readInt();
        pointer = in.readInt();
        if (pointer < 0 || pointer > 31) throw new IllegalArgumentException("Pilha 3D DS inválida.");
        viewport = in.readInt();
        for (Vertex v : vertices) {
            v.x = in.readFloat();
            v.y = in.readFloat();
            v.z = in.readFloat();
            v.w = in.readFloat();
            v.s = in.readFloat();
            v.t = in.readFloat();
            v.color = in.readInt();
        }
        in.readSparseInts(front, 0);
        in.readSparseInts(back, 0);
        in.readSparseFloats(depth, Float.POSITIVE_INFINITY);
        color = in.readInt();
        count = in.readInt();
        if (count < 0 || count > vertices.length) throw new IllegalArgumentException("Vértices 3D DS inválidos.");
        int prim = in.readInt();
        if (prim == -1) {
            primitive = -1;
            swapPending = false;
        } else {
            swapPending = (prim & 0x100) != 0;
            primitive = (byte) prim;
        }
        x = in.readInt();
        y = in.readInt();
        z = in.readInt();
        tex = in.readInt();
        palette = in.readInt();
        attributes = in.readInt();
        material = in.readInt();
        s = in.readFloat();
        t = in.readFloat();
    }
}
