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
                int[] swap = front;
                front = back;
                back = swap;
                Arrays.fill(back, 0);
                Arrays.fill(depth, Float.POSITIVE_INFINITY);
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

    private void triangle(Vertex a, Vertex b, Vertex c) {
        if (a.w <= 0 || b.w <= 0 || c.w <= 0) return;
        float area = edge(a, b, c.x, c.y);
        if (!Float.isFinite(area) || Math.abs(area) < 0.001f) return;
        float inverse = 1 / area;
        int minX = Math.max(0, (int) Math.min(a.x, Math.min(b.x, c.x)));
        int maxX = Math.min(WIDTH - 1, (int) Math.max(a.x, Math.max(b.x, c.x)));
        int minY = Math.max(0, (int) Math.min(a.y, Math.min(b.y, c.y)));
        int maxY = Math.min(HEIGHT - 1, (int) Math.max(a.y, Math.max(b.y, c.y)));
        int format = (tex >>> 26) & 7;
        float invAW = 1f / a.w, invBW = 1f / b.w, invCW = 1f / c.w;
        float duDx = (c.y - b.y) * inverse;
        float dvDx = (a.y - c.y) * inverse;
        float startPx = minX + 0.5f;
        for (int py = minY; py <= maxY; py++) {
            float fy = py + 0.5f;
            float u = edge(b, c, startPx, fy) * inverse;
            float v = edge(c, a, startPx, fy) * inverse;
            int rowBase = py * WIDTH;
            for (int px = minX; px <= maxX; px++, u += duDx, v += dvDx) {
                float w = 1f - u - v;
                if (u < 0 || v < 0 || w < -0.00001f) continue;
                int index = rowBase + px;
                float z = a.z * u + b.z * v + c.z * w;
                if (z > depth[index]) continue;
                int result = a.color;
                if (format != 0) {
                    float uw = u * invAW, vw = v * invBW, ww = w * invCW;
                    float scale = 1f / (uw + vw + ww);
                    int tx = (int) Math.floor((a.s * uw + b.s * vw + c.s * ww) * scale);
                    int ty = (int) Math.floor((a.t * uw + b.t * vw + c.t * ww) * scale);
                    result = sample(format, tx, ty);
                    if (result == 0) continue;
                    if ((attributes & 48) == 0 && a.color != -1) result = modulate(result, a.color);
                } else if (a.color != b.color || a.color != c.color) {
                    result = 0xff000000;
                    for (int shift = 0; shift <= 16; shift += 8) {
                        result |= Math.round((a.color >> shift & 255) * u + (b.color >> shift & 255) * v
                                + (c.color >> shift & 255) * w) << shift;
                    }
                }
                depth[index] = z;
                back[index] = result;
            }
        }
    }

    private static int modulate(int a, int b) {
        int color = 0xff000000;
        for (int shift = 0; shift <= 16; shift += 8) {
            color |= ((a >> shift & 255) * (b >> shift & 255) / 255) << shift;
        }
        return color;
    }

    private static int wrap(int value, int size, int flags) {
        if ((flags & 1) == 0) return Math.max(0, Math.min(size - 1, value));
        if ((flags & 4) != 0 && (value & size) != 0) value = ~value;
        return value & (size - 1);
    }

    private int sample(int format, int tx, int ty) {
        int width = 8 << (tex >>> 20 & 7);
        int height = 8 << (tex >>> 23 & 7);
        tx = wrap(tx, width, tex >>> 16);
        ty = wrap(ty, height, tex >>> 17);
        int base = (tex & 65535) << 3;
        int pixel = ty * width + tx;
        if (format == 7) {
            int direct = textureWord(base + pixel * 2);
            return direct < 32768 ? 0 : DsVideo.color(direct);
        }
        if (format == 5) {
            int block = base + ((ty >>> 2) * (width >>> 2) + (tx >>> 2)) * 4;
            int code = video.textureByte(block + (ty & 3)) >> ((tx & 3) * 2) & 3;
            int info = textureWord(0x20000 + ((block & 0x40000) >>> 2) + ((block & 0x1ffff) >>> 1));
            int address = palette * 16 + (info & 0x3fff) * 4;
            if (code == 3 && info < 0x8000) return 0;
            if (code >= 2 && (info & 0x4000) != 0) {
                int a = video.texturePalette(address), b = video.texturePalette(address + 2);
                int weight = info < 0x8000 ? 4 : code == 2 ? 5 : 3;
                int mixed = 0xff000000;
                for (int shift = 0; shift <= 16; shift += 8) {
                    mixed |= (((a >> shift & 255) * weight + (b >> shift & 255) * (8 - weight)) >> 3) << shift;
                }
                return mixed;
            }
            return video.texturePalette(address + code * 2);
        }
        int bits = format == 2 ? 2 : format == 3 ? 4 : 8;
        int code = video.textureByte(base + (pixel * bits >>> 3)) >>> (pixel * bits & 7) & ((1 << bits) - 1);
        if (format == 1 || format == 6) {
            int mask = format == 1 ? 31 : 7;
            if (code <= mask) return 0;
            code &= mask;
        } else if (code == 0 && (tex & (1 << 29)) != 0) return 0;
        return video.texturePalette(palette * (format == 2 ? 8 : 16) + code * 2);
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
        out.writeInt(primitive);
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
        primitive = in.readInt();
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
