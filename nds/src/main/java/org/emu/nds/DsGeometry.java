// SPDX-License-Identifier: MIT
package org.emu.nds;

import org.emu.core.StateCodec;

import java.util.Arrays;

/**
 * Synchronous DS 3D geometry & rasterizer engine (GBATEK):
 * - Projection, Position, Vector (normal) and Texture matrix stacks
 * - 4 directional lights (diffuse, ambient, specular, emission, shininess table)
 * - Texture coordinate transforms (modes 1 TexCoord, 2 Normal, 3 Vertex)
 * - BOX_TEST (GXSTAT bit 1), POS_TEST (0x620..0x62c), VEC_TEST (0x630..0x634)
 * - Near-plane clip-space clipping, backface/frontface culling, CLEAR_COLOR/CLEAR_DEPTH
 * - Translucent polygon alpha blending, A3I5/A5I3 alpha, alpha test and 3D fog.
 */
final class DsGeometry {
    private static final int WIDTH = DsVideo.WIDTH, HEIGHT = DsVideo.HEIGHT;
    private static final float NEAR_W = 0.001f;
    private final DsVideo video;
    private final int[] args = new int[32];
    private int packed, command, used, required;
    private final float[] projection = new float[16], model = new float[16], direction = new float[16], texture = new float[16];
    private final float[] clip = new float[16], operand = new float[16], product = new float[16];
    private final float[][] stack = new float[34][16];
    private final float[][] dirStack = new float[32][16];
    private int mode, pointer, viewport;

    // Lighting state (4 directional lights + material + 128-entry shininess table).
    private final float[][] lightDir = new float[4][3];
    private final float[][] lightHalf = new float[4][3];
    private final int[] lightColor = new int[4];
    private final byte[] shininess = new byte[128];
    private int difAmb, speEmi;

    // Hardware test outputs: GXSTAT bit 1, POS_RESULT[0..3], VEC_RESULT[0..2].
    private boolean boxTestResult;
    private final int[] posResult = new int[4];
    private final short[] vecResult = new short[3];

    // Clip-space vertices + clipped polygon scratch buffers (zero allocation per vertex).
    private final Vertex[] vertices = { new Vertex(), new Vertex(), new Vertex(), new Vertex() };
    private final Vertex[] clipBuf = { new Vertex(), new Vertex(), new Vertex(), new Vertex(), new Vertex() };
    private final Vertex[] clipBuf2 = { new Vertex(), new Vertex(), new Vertex(), new Vertex(), new Vertex() };
    private int[] front = new int[WIDTH * HEIGHT], back = new int[WIDTH * HEIGHT];
    private final float[] depth = new float[WIDTH * HEIGHT];
    private int color, count, primitive, stripIndex, x, y, z, tex, palette, attributes, pendingAttributes;
    private float s, t, rawS, rawT;
    private boolean swapPending;
    private boolean backCleared;
    private boolean nextWBuffering;
    private boolean activeWBuffering;
    private boolean flushingTranslucent;
    // Zero-allocation per-frame translucent triangle queue (DS renders ALL opaque before ALL translucent per GBATEK).
    private static final int TRANS_FLOATS_PER_TRI = 18; // 3 verts * (x, y, z, w, s, t)
    private static final int TRANS_INTS_PER_TRI = 12;   // aCol, bCol, cCol, attr, tex, pal, d3d, aRef, fogCol, fogOff, fogSh, flags
    private int transCap = 1024;
    private int transCount;
    private float[] transFloats = new float[1024 * TRANS_FLOATS_PER_TRI];
    private int[] transInts = new int[1024 * TRANS_INTS_PER_TRI];
    private final Vertex transVa = new Vertex(), transVb = new Vertex(), transVc = new Vertex();
    private int lastGlTexParam = -1;
    private int lastGlPalParam = -1;
    private long lastGlTexHash;
    private boolean textureFiltering;
    private DsGlBackend glBackend;
    private final DsGlBackend.TextureDecoder glTexDecoder = this::decodeTextureToArgb;

    void setTextureFiltering(boolean enabled) { textureFiltering = enabled; }
    void attachGlBackend(DsGlBackend backend) {
        if (this.glBackend != null && this.glBackend != backend) {
            this.glBackend.close();
        }
        this.glBackend = backend;
    }
    DsGlBackend glBackend() { return glBackend; }

    DsGeometry(DsVideo video) { this.video = video; }

    void reset() {
        Arrays.fill(front, 0);
        Arrays.fill(back, 0);
        Arrays.fill(depth, Float.POSITIVE_INFINITY);
        identity(model);
        identity(direction);
        identity(projection);
        identity(texture);
        identity(clip);
        for (float[] matrix : stack) identity(matrix);
        for (float[] matrix : dirStack) identity(matrix);
        for (int i = 0; i < 4; i++) {
            Arrays.fill(lightDir[i], 0f);
            Arrays.fill(lightHalf[i], 0f);
            lightColor[i] = 0;
        }
        Arrays.fill(shininess, (byte) 0);
        difAmb = 0x7fff;
        speEmi = 0;
        boxTestResult = false;
        Arrays.fill(posResult, 0);
        Arrays.fill(vecResult, (short) 0);
        packed = command = used = required = mode = pointer = count = stripIndex = 0;
        x = y = z = tex = palette = 0;
        s = t = rawS = rawT = 0;
        primitive = -1;
        swapPending = false;
        backCleared = false;
        nextWBuffering = false;
        activeWBuffering = false;
        flushingTranslucent = false;
        transCount = 0;
        lastGlTexParam = -1;
        lastGlPalParam = -1;
        lastGlTexHash = 0L;
        viewport = 0xbfff0000;
        color = 0xffffffff;
        attributes = pendingAttributes = (31 << 16) | 0xc0; // alpha=31, front+back enabled
        if (glBackend != null) glBackend.reset();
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
            case 0x21 -> computeNormal(a);
            case 0x22 -> {
                rawS = (short) a / 16f;
                rawT = (short) (a >>> 16) / 16f;
                s = rawS;
                t = rawT;
                if ((tex >>> 30) == 1) {
                    s = rawS * texture[0] + rawT * texture[4] + (texture[8] + texture[12]) * (1f / 16f);
                    t = rawS * texture[1] + rawT * texture[5] + (texture[9] + texture[13]) * (1f / 16f);
                }
            }
            case 0x23 -> vertex((short) a, (short) (a >>> 16), (short) args[1]);
            case 0x24 -> vertex((short) ((a & 0x3ff) << 6), (short) (((a >>> 10) & 0x3ff) << 6), (short) (((a >>> 20) & 0x3ff) << 6));
            case 0x25 -> vertex((short) a, (short) (a >>> 16), z);
            case 0x26 -> vertex((short) a, y, (short) (a >>> 16));
            case 0x27 -> vertex(x, (short) a, (short) (a >>> 16));
            case 0x28 -> vertex(x + (a << 22 >> 22), y + (a << 12 >> 22), z + (a << 2 >> 22));
            case 0x29 -> pendingAttributes = a;
            case 0x2a -> tex = a;
            case 0x2b -> palette = a & 0x1fff;
            case 0x30 -> {
                difAmb = a;
                if ((a & 0x8000) != 0) color = DsVideo.color(a);
            }
            case 0x31 -> speEmi = a;
            case 0x32 -> setLightVector(a);
            case 0x33 -> lightColor[(a >>> 30) & 3] = a & 0x7fff;
            case 0x34 -> {
                for (int i = 0; i < 32; i++) {
                    int w = args[i];
                    shininess[i * 4] = (byte) w;
                    shininess[i * 4 + 1] = (byte) (w >>> 8);
                    shininess[i * 4 + 2] = (byte) (w >>> 16);
                    shininess[i * 4 + 3] = (byte) (w >>> 24);
                }
            }
            case 0x40 -> {
                primitive = a & 3;
                count = 0;
                stripIndex = 0;
                attributes = pendingAttributes;
            }
            case 0x41 -> primitive = -1;
            case 0x50 -> {
                if (swapPending) performSwap();
                nextWBuffering = (a & 2) != 0;
                swapPending = true;
            }
            case 0x60 -> viewport = a;
            case 0x70 -> boxTest();
            case 0x71 -> posTest();
            case 0x72 -> vecTest(a);
            default -> { }
        }
    }

    private void setLightVector(int param) {
        int idx = (param >>> 30) & 3;
        float lx = (param << 22 >> 22) / 512f;
        float ly = (param << 12 >> 22) / 512f;
        float lz = (param << 2 >> 22) / 512f;
        float tx = lx * direction[0] + ly * direction[4] + lz * direction[8];
        float ty = lx * direction[1] + ly * direction[5] + lz * direction[9];
        float tz = lx * direction[2] + ly * direction[6] + lz * direction[10];
        lightDir[idx][0] = tx;
        lightDir[idx][1] = ty;
        lightDir[idx][2] = tz;
        // Half-angle vector H = (L + (0, 0, -1)) * 0.5 per GBATEK.
        lightHalf[idx][0] = tx * 0.5f;
        lightHalf[idx][1] = ty * 0.5f;
        lightHalf[idx][2] = (tz - 1f) * 0.5f;
    }

    private void computeNormal(int param) {
        float nx = (param << 22 >> 22) / 512f;
        float ny = (param << 12 >> 22) / 512f;
        float nz = (param << 2 >> 22) / 512f;
        // Texture Coordinate Transformation Mode 2 (Normal source).
        if ((tex >>> 30) == 2) {
            s = (nx * texture[0] + ny * texture[4] + nz * texture[8]) * 0.5f + rawS;
            t = (nx * texture[1] + ny * texture[5] + nz * texture[9]) * 0.5f + rawT;
        }
        float tx = nx * direction[0] + ny * direction[4] + nz * direction[8];
        float ty = nx * direction[1] + ny * direction[5] + nz * direction[9];
        float tz = nx * direction[2] + ny * direction[6] + nz * direction[10];

        int lightMask = pendingAttributes & 15;
        if (lightMask == 0) {
            color = DsVideo.color(speEmi >>> 16);
            return;
        }
        float r = (speEmi >>> 16) & 31;
        float g = (speEmi >>> 21) & 31;
        float b = (speEmi >>> 26) & 31;
        float difR = (difAmb & 31) / 31f, difG = ((difAmb >>> 5) & 31) / 31f, difB = ((difAmb >>> 10) & 31) / 31f;
        float ambR = ((difAmb >>> 16) & 31) / 31f, ambG = ((difAmb >>> 21) & 31) / 31f, ambB = ((difAmb >>> 26) & 31) / 31f;
        float speR = (speEmi & 31) / 31f, speG = ((speEmi >>> 5) & 31) / 31f, speB = ((speEmi >>> 10) & 31) / 31f;
        boolean useShininess = (speEmi & 0x8000) != 0;

        for (int i = 0; i < 4; i++) {
            if ((lightMask & (1 << i)) == 0) continue;
            int lc = lightColor[i];
            float lr = lc & 31, lg = (lc >>> 5) & 31, lb = (lc >>> 10) & 31;
            float diff = -(tx * lightDir[i][0] + ty * lightDir[i][1] + tz * lightDir[i][2]);
            if (diff < 0f) diff = 0f;
            else if (diff > 1f) diff = 1f;

            float specDot = -(tx * lightHalf[i][0] + ty * lightHalf[i][1] + tz * lightHalf[i][2]);
            float spec = 0f;
            if (specDot > 0f) {
                spec = specDot * specDot;
                if (spec > 1f) spec = 1f;
                if (useShininess) {
                    int idx = Math.min(127, (int) (spec * 127f));
                    spec = (shininess[idx] & 255) / 255f;
                }
            }
            r += lr * (difR * diff + speR * spec + ambR);
            g += lg * (difG * diff + speG * spec + ambG);
            b += lb * (difB * diff + speB * spec + ambB);
        }
        int ir = Math.min(31, Math.max(0, Math.round(r)));
        int ig = Math.min(31, Math.max(0, Math.round(g)));
        int ib = Math.min(31, Math.max(0, Math.round(b)));
        color = DsVideo.color(ir | (ig << 5) | (ib << 10));
    }

    private void boxTest() {
        float bx = (short) args[0];
        float by = (short) (args[0] >>> 16);
        float bz = (short) args[1];
        float bw = (short) (args[1] >>> 16);
        float bh = (short) args[2];
        float bd = (short) (args[2] >>> 16);
        // Reject only if ALL 8 corners lie outside the same clip plane (exact conservative frustum test).
        int outAll = 0x3f;
        for (int corner = 0; corner < 8; corner++) {
            float px = bx + ((corner & 1) != 0 ? bw : 0f);
            float py = by + ((corner & 2) != 0 ? bh : 0f);
            float pz = bz + ((corner & 4) != 0 ? bd : 0f);
            float cx = px * clip[0] + py * clip[4] + pz * clip[8] + 4096f * clip[12];
            float cy = px * clip[1] + py * clip[5] + pz * clip[9] + 4096f * clip[13];
            float cz = px * clip[2] + py * clip[6] + pz * clip[10] + 4096f * clip[14];
            float cw = px * clip[3] + py * clip[7] + pz * clip[11] + 4096f * clip[15];
            int mask = 0;
            if (cx < -cw) mask |= 1;
            if (cx > cw) mask |= 2;
            if (cy < -cw) mask |= 4;
            if (cy > cw) mask |= 8;
            if (cz < -cw) mask |= 16;
            if (cz > cw) mask |= 32;
            outAll &= mask;
            if (outAll == 0) {
                boxTestResult = true;
                return;
            }
        }
        boxTestResult = false;
    }

    private void posTest() {
        x = (short) args[0];
        y = (short) (args[0] >>> 16);
        z = (short) args[1];
        for (int col = 0; col < 4; col++) {
            posResult[col] = Math.round(transform(col));
        }
    }

    private void vecTest(int param) {
        float vx = (param << 22 >> 22) / 512f;
        float vy = (param << 12 >> 22) / 512f;
        float vz = (param << 2 >> 22) / 512f;
        for (int col = 0; col < 3; col++) {
            float res = vx * direction[col] + vy * direction[col + 4] + vz * direction[col + 8];
            int fixed = Math.round(res * 4096f);
            // Sign-extended 13-bit (1.12 fixed) in hardware.
            vecResult[col] = (short) ((fixed << 19) >> 19);
        }
    }

    boolean boxTestPassed() { return boxTestResult; }
    int posResult(int word) { return posResult[word & 3]; }
    int vecResult(int index) { return vecResult[index] & 0xffff; }

    private void matrixCommand(int a) {
        if (command == 0x10) { mode = a & 3; return; }
        float[] matrix = mode == 0 ? projection : mode == 3 ? texture : model;
        int slot = mode == 0 ? 32 : mode == 3 ? 33 : pointer;
        boolean withDir = mode == 2;
        switch (command) {
            case 0x11 -> {
                copy(matrix, stack[slot]);
                if (matrix == model) {
                    copy(direction, dirStack[pointer]);
                    pointer = (pointer + 1) & 31;
                }
            }
            case 0x12 -> {
                if (matrix == model) {
                    pointer = (pointer - (a << 26 >> 26)) & 31;
                    copy(dirStack[pointer], direction);
                }
                copy(stack[matrix == model ? pointer : slot], matrix);
            }
            case 0x13 -> {
                int idx = matrix == model ? a & 31 : slot;
                copy(matrix, stack[idx]);
                if (matrix == model) copy(direction, dirStack[idx]);
            }
            case 0x14 -> {
                int idx = matrix == model ? a & 31 : slot;
                copy(stack[idx], matrix);
                if (matrix == model) copy(dirStack[idx], direction);
            }
            case 0x15 -> {
                identity(matrix);
                if (withDir) identity(direction);
            }
            default -> {
                identity(operand);
                if (command >= 0x1b) {
                    for (int i = 0; i < 3; i++) operand[command == 0x1b ? i * 5 : 12 + i] = args[i] / 4096f;
                } else {
                    int columns = required == 16 ? 4 : 3;
                    for (int i = 0; i < required; i++) operand[i / columns * 4 + i % columns] = args[i] / 4096f;
                }
                if (command <= 0x17) {
                    copy(operand, matrix);
                    if (withDir) copy(operand, direction);
                } else {
                    multiply(operand, matrix, product);
                    copy(product, matrix);
                    // Per GBATEK: MTX_SCALE (0x1b) does NOT update the Vector matrix.
                    if (withDir && command != 0x1b) {
                        multiply(operand, direction, product);
                        copy(product, direction);
                    }
                }
            }
        }
        if (matrix != texture) multiply(model, projection, clip);
    }

    int result(int word) {
        return (int) ((word < 16 ? clip[word] : direction[(word - 16) / 3 * 4 + (word - 16) % 3]) * 4096);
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
        // Texture Coordinate Transformation Mode 3 (Vertex source).
        if ((tex >>> 30) == 3) {
            float fx = x / 4096f, fy = y / 4096f, fz = z / 4096f;
            s = (fx * texture[0] + fy * texture[4] + fz * texture[8]) + rawS;
            t = (fx * texture[1] + fy * texture[5] + fz * texture[9]) + rawT;
        }
        Vertex v = vertices[count++];
        v.cx = transform(0);
        v.cy = transform(1);
        v.cz = transform(2);
        v.w = transform(3);
        v.color = color;
        v.s = s;
        v.t = t;
        if (count < 3 + (primitive & 1)) return;
        Vertex a = vertices[0], b = vertices[1], c = vertices[2], d = vertices[3];
        boolean flip = primitive == 2 && (stripIndex & 1) != 0;
        submitTriangle(a, b, c, flip);
        if (primitive == 1) submitTriangle(a, c, d, false);
        if (primitive == 3) submitTriangle(b, c, d, true);
        stripIndex++;
        count = 0;
        if (primitive == 2) {
            vertices[0] = b; vertices[1] = c; vertices[2] = a;
            count = 2;
        } else if (primitive == 3) {
            vertices[0] = c; vertices[1] = d; vertices[2] = a; vertices[3] = b;
            count = 2;
        }
    }

    private void submitTriangle(Vertex a, Vertex b, Vertex c, boolean flipWinding) {
        ensureBackCleared();
        boolean aW = a.w >= NEAR_W, bW = b.w >= NEAR_W, cW = c.w >= NEAR_W;
        if (!aW && !bW && !cW) return;
        boolean needNearZ = !activeWBuffering
                && (a.cz < -a.w * 1.001f || b.cz < -b.w * 1.001f || c.cz < -c.w * 1.001f);
        if (aW && bW && cW && !needNearZ) {
            project(a);
            project(b);
            project(c);
            triangle(a, b, c, flipWinding);
            return;
        }
        // Step 1: Sutherland-Hodgman clip against w >= NEAR_W in clip space
        int outCount = 0;
        if (aW && bW && cW) {
            copyVertex(a, clipBuf[0]);
            copyVertex(b, clipBuf[1]);
            copyVertex(c, clipBuf[2]);
            outCount = 3;
        } else {
            Vertex prev = c;
            boolean prevIn = cW;
            for (int i = 0; i < 3; i++) {
                Vertex cur = i == 0 ? a : i == 1 ? b : c;
                boolean curIn = i == 0 ? aW : i == 1 ? bW : cW;
                if (curIn != prevIn) {
                    float frac = (NEAR_W - prev.w) / (cur.w - prev.w);
                    interpClip(prev, cur, frac, clipBuf[outCount++]);
                }
                if (curIn) {
                    copyVertex(cur, clipBuf[outCount++]);
                }
                prev = cur;
                prevIn = curIn;
            }
        }
        // Step 2: For Z-buffering, clip against the near frustum plane (cz + w >= 0) so foreground-crossing
        // ground/water polygons don't clamp depth to -1.0 and punch through closer objects.
        Vertex[] finalBuf = clipBuf;
        if (!activeWBuffering && outCount >= 3) {
            boolean anyBehindNear = false;
            for (int i = 0; i < outCount; i++) {
                if (clipBuf[i].cz < -clipBuf[i].w * 1.001f) {
                    anyBehindNear = true;
                    break;
                }
            }
            if (anyBehindNear) {
                int out2 = 0;
                Vertex prev = clipBuf[outCount - 1];
                float prevD = prev.cz + prev.w;
                boolean prevIn = prevD >= 0f;
                for (int i = 0; i < outCount; i++) {
                    Vertex cur = clipBuf[i];
                    float curD = cur.cz + cur.w;
                    boolean curIn = curD >= 0f;
                    if (curIn != prevIn && out2 < clipBuf2.length) {
                        float frac = prevD / (prevD - curD);
                        interpClip(prev, cur, frac, clipBuf2[out2++]);
                    }
                    if (curIn && out2 < clipBuf2.length) {
                        copyVertex(cur, clipBuf2[out2++]);
                    }
                    prev = cur;
                    prevD = curD;
                    prevIn = curIn;
                }
                finalBuf = clipBuf2;
                outCount = out2;
            }
        }
        if (outCount < 3) return;
        for (int i = 0; i < outCount; i++) project(finalBuf[i]);
        for (int i = 1; i < outCount - 1; i++) {
            triangle(finalBuf[0], finalBuf[i], finalBuf[i + 1], flipWinding);
        }
    }

    private void project(Vertex v) {
        int left = viewport & 255, bottom = (viewport >>> 8) & 255;
        int width = ((viewport >>> 16) & 255) - left + 1;
        int height = (viewport >>> 24) - bottom + 1;
        float invW = 1f / v.w;
        v.x = left + (v.cx * invW + 1f) * width * 0.5f;
        v.y = HEIGHT - bottom - (v.cy * invW + 1f) * height * 0.5f;
        if (activeWBuffering) {
            // GBATEK 24-bit W-buffer: linear clip-space W (20.12 fixed) mapped to [-1, 1] NDC
            v.z = Math.max(-1f, Math.min(1f, (v.w / 8_388_608f) - 1f));
        } else {
            v.z = v.cz * invW;
        }
    }

    private static void copyVertex(Vertex src, Vertex dst) {
        dst.cx = src.cx; dst.cy = src.cy; dst.cz = src.cz; dst.w = src.w;
        dst.s = src.s; dst.t = src.t; dst.color = src.color;
    }

    private static void interpClip(Vertex a, Vertex b, float f, Vertex out) {
        out.cx = a.cx + (b.cx - a.cx) * f;
        out.cy = a.cy + (b.cy - a.cy) * f;
        out.cz = a.cz + (b.cz - a.cz) * f;
        out.w = a.w + (b.w - a.w) * f;
        out.s = a.s + (b.s - a.s) * f;
        out.t = a.t + (b.t - a.t) * f;
        if (a.color == b.color) {
            out.color = a.color;
        } else {
            int r = (int) ((a.color >>> 16 & 255) + ((b.color >>> 16 & 255) - (a.color >>> 16 & 255)) * f);
            int g = (int) ((a.color >>> 8 & 255) + ((b.color >>> 8 & 255) - (a.color >>> 8 & 255)) * f);
            int bl = (int) ((a.color & 255) + ((b.color & 255) - (a.color & 255)) * f);
            out.color = 0xff000000 | (r << 16) | (g << 8) | bl;
        }
    }

    void overlay(int[] pixels) {
        int[] src = front;
        for (int i = 0; i < pixels.length; i++) {
            int fg = src[i];
            if (fg == 0) continue;
            int a = fg >>> 24;
            if (a >= 255) {
                pixels[i] = fg;
            } else if (a > 0) {
                int bg = pixels[i];
                int inv = 255 - a;
                int rt = ((fg >>> 16) & 255) * a + ((bg >>> 16) & 255) * inv + 128;
                int gt = ((fg >>> 8) & 255) * a + ((bg >>> 8) & 255) * inv + 128;
                int bt = (fg & 255) * a + (bg & 255) * inv + 128;
                int r = (rt + (rt >>> 8)) >>> 8;
                int g = (gt + (gt >>> 8)) >>> 8;
                int b = (bt + (bt >>> 8)) >>> 8;
                pixels[i] = 0xff000000 | (r << 16) | (g << 8) | b;
            }
        }
    }

    int[] frontBuffer() { return front; }

    void flushSwap() {
        if (!swapPending) return;
        performSwap();
        swapPending = false;
    }

    private void ensureBackCleared() {
        if (backCleared) return;
        backCleared = true;
        int clearColor = video.register3d(0x350, 4);
        int clearAlpha = (clearColor >>> 16) & 31;
        int clearArgb = clearAlpha == 0 ? 0
                : (((clearAlpha * 255 / 31) << 24) | (DsVideo.color(clearColor) & 0x00ffffff));
        int clearDepth = video.register3d(0x354, 2) & 0x7fff;
        // Map 15-bit CLEAR_DEPTH (0..0x7fff) to NDC Z (-1..1); default 0 -> +Infinity if never written.
        float clearZ = clearDepth == 0 ? Float.POSITIVE_INFINITY : (clearDepth / 16383.5f) - 1f;
        if (glBackend != null) {
            glBackend.clear(clearArgb, clearDepth == 0 ? 1.0f : clearZ);
        } else {
            Arrays.fill(back, clearArgb);
            Arrays.fill(depth, clearZ);
        }
    }

    private void performSwap() {
        ensureBackCleared();
        flushTranslucent();
        if (glBackend != null) {
            glBackend.finishFrame(front);
        } else {
            int[] swap = front;
            front = back;
            back = swap;
        }
        backCleared = false;
        activeWBuffering = nextWBuffering;
        lastGlTexParam = -1;
        lastGlPalParam = -1;
        lastGlTexHash = 0L;
    }

    private void enqueueTranslucent(Vertex a, Vertex b, Vertex c, boolean flipWinding,
                                    int attr, int texParam, int palParam, int d3d,
                                    int alphaRef, int fogColor, int fogOffset, int fogShift) {
        if (transCount >= transCap) {
            int nextCap = transCap << 1;
            transFloats = Arrays.copyOf(transFloats, nextCap * TRANS_FLOATS_PER_TRI);
            transInts = Arrays.copyOf(transInts, nextCap * TRANS_INTS_PER_TRI);
            transCap = nextCap;
        }
        int f = transCount * TRANS_FLOATS_PER_TRI;
        transFloats[f]      = a.x; transFloats[f + 1]  = a.y; transFloats[f + 2]  = a.z;
        transFloats[f + 3]  = a.w; transFloats[f + 4]  = a.s; transFloats[f + 5]  = a.t;
        transFloats[f + 6]  = b.x; transFloats[f + 7]  = b.y; transFloats[f + 8]  = b.z;
        transFloats[f + 9]  = b.w; transFloats[f + 10] = b.s; transFloats[f + 11] = b.t;
        transFloats[f + 12] = c.x; transFloats[f + 13] = c.y; transFloats[f + 14] = c.z;
        transFloats[f + 15] = c.w; transFloats[f + 16] = c.s; transFloats[f + 17] = c.t;
        int k = transCount * TRANS_INTS_PER_TRI;
        transInts[k]      = a.color;
        transInts[k + 1]  = b.color;
        transInts[k + 2]  = c.color;
        transInts[k + 3]  = attr;
        transInts[k + 4]  = texParam;
        transInts[k + 5]  = palParam;
        transInts[k + 6]  = d3d;
        transInts[k + 7]  = alphaRef;
        transInts[k + 8]  = fogColor;
        transInts[k + 9]  = fogOffset;
        transInts[k + 10] = fogShift;
        transInts[k + 11] = flipWinding ? 1 : 0;
        transCount++;
    }

    private void flushTranslucent() {
        int total = transCount;
        if (total == 0) return;
        transCount = 0;
        int savedAttr = attributes, savedTex = tex, savedPal = palette;
        flushingTranslucent = true;
        try {
            for (int i = 0; i < total; i++) {
                int f = i * TRANS_FLOATS_PER_TRI;
                transVa.x = transFloats[f];      transVa.y = transFloats[f + 1];  transVa.z = transFloats[f + 2];
                transVa.w = transFloats[f + 3];  transVa.s = transFloats[f + 4];  transVa.t = transFloats[f + 5];
                transVb.x = transFloats[f + 6];  transVb.y = transFloats[f + 7];  transVb.z = transFloats[f + 8];
                transVb.w = transFloats[f + 9];  transVb.s = transFloats[f + 10]; transVb.t = transFloats[f + 11];
                transVc.x = transFloats[f + 12]; transVc.y = transFloats[f + 13]; transVc.z = transFloats[f + 14];
                transVc.w = transFloats[f + 15]; transVc.s = transFloats[f + 16]; transVc.t = transFloats[f + 17];
                int k = i * TRANS_INTS_PER_TRI;
                transVa.color = transInts[k];
                transVb.color = transInts[k + 1];
                transVc.color = transInts[k + 2];
                attributes = transInts[k + 3];
                tex = transInts[k + 4];
                palette = transInts[k + 5];
                rasterizeTriangle(transVa, transVb, transVc, transInts[k + 11] != 0,
                        transInts[k + 6], transInts[k + 7], transInts[k + 8], transInts[k + 9], transInts[k + 10]);
            }
        } finally {
            flushingTranslucent = false;
            attributes = savedAttr;
            tex = savedTex;
            palette = savedPal;
        }
    }

    private void triangle(Vertex a, Vertex b, Vertex c, boolean flipWinding) {
        if (a.w <= 0 || b.w <= 0 || c.w <= 0) return;
        // Per GBATEK: polyMode == 3 (Shadow Volume) is a stencil-mask/shadow volume pass, never a solid polygon.
        if (((attributes >>> 4) & 3) == 3) return;
        float area = edge(a, b, c.x, c.y);
        if (!Float.isFinite(area) || Math.abs(area) < 0.001f) return;

        // Backface / frontface culling per POLYGON_ATTR bits 6 (back) and 7 (front).
        int cull = (attributes >>> 6) & 3;
        if (cull != 3) {
            boolean frontFace = flipWinding ? area < 0f : area > 0f;
            if (frontFace ? (cull & 2) == 0 : (cull & 1) == 0) return;
        }

        int disp3dcnt = video.register3d(0x060, 2);
        int polyAlpha = (attributes >>> 16) & 31;
        boolean alphaBlend = (disp3dcnt & 8) != 0;
        boolean alphaTest = (disp3dcnt & 4) != 0;
        int alphaRef = alphaTest ? (video.register3d(0x340, 1) & 31) : 0;
        if (polyAlpha > 0 && alphaTest && polyAlpha <= alphaRef) return;
        int format = (tex >>> 26) & 7;
        boolean translucent = polyAlpha > 0 && polyAlpha < 31;
        boolean fogEnabled = (disp3dcnt & 0x80) != 0 && (attributes & 0x8000) != 0;
        int fogColor = fogEnabled ? DsVideo.color(video.register3d(0x358, 4)) : 0;
        int fogOffset = fogEnabled ? (video.register3d(0x35c, 2) & 0x7fff) : 0;
        int fogShift = fogEnabled ? ((disp3dcnt >>> 8) & 15) : 0;

        // Per GBATEK: defer translucent polygons until after all opaque polygons in the frame have rendered.
        if (!flushingTranslucent && alphaBlend && (translucent || format == 1 || format == 6)) {
            enqueueTranslucent(a, b, c, flipWinding, attributes, tex, palette,
                    disp3dcnt, alphaRef, fogColor, fogOffset, fogShift);
            return;
        }
        rasterizeTriangle(a, b, c, flipWinding, disp3dcnt, alphaRef, fogColor, fogOffset, fogShift);
    }

    private void rasterizeTriangle(Vertex a, Vertex b, Vertex c, boolean flipWinding,
                                   int disp3dcnt, int alphaRef, int fogColor, int fogOffset, int fogShift) {
        float area = edge(a, b, c.x, c.y);
        if (!Float.isFinite(area) || Math.abs(area) < 0.001f) return;

        float inverse = 1f / area;
        int minX = Math.max(0, (int) Math.min(a.x, Math.min(b.x, c.x)));
        int maxX = Math.min(WIDTH - 1, (int) Math.max(a.x, Math.max(b.x, c.x)));
        int minY = Math.max(0, (int) Math.min(a.y, Math.min(b.y, c.y)));
        int maxY = Math.min(HEIGHT - 1, (int) Math.max(a.y, Math.max(b.y, c.y)));
        if (minX > maxX || minY > maxY) return;

        int polyAlpha = (attributes >>> 16) & 31;
        boolean alphaBlend = (disp3dcnt & 8) != 0;
        boolean alphaTest = (disp3dcnt & 4) != 0;
        boolean translucent = polyAlpha > 0 && polyAlpha < 31;
        boolean translucentWriteDepth = (attributes & 0x800) != 0;
        boolean depthEqual = (attributes & 0x4000) != 0;
        boolean fogEnabled = (disp3dcnt & 0x80) != 0 && (attributes & 0x8000) != 0;

        int format = (tex >>> 26) & 7;
        if (glBackend != null) {
            long texHash;
            if (format == 0) {
                texHash = 0L;
            } else if (tex == lastGlTexParam && palette == lastGlPalParam) {
                texHash = lastGlTexHash;
            } else {
                texHash = textureContentHash(format, 8 << ((tex >>> 20) & 7),
                        8 << ((tex >>> 23) & 7), (tex & 65535) << 3, palette * (format == 2 ? 8 : 16));
                lastGlTexParam = tex;
                lastGlPalParam = palette;
                lastGlTexHash = texHash;
            }
            glBackend.drawTriangle(
                    a.x, a.y, a.z, a.w, a.s, a.t, a.color,
                    b.x, b.y, b.z, b.w, b.s, b.t, b.color,
                    c.x, c.y, c.z, c.w, c.s, c.t, c.color,
                    attributes, tex, palette, disp3dcnt,
                    alphaRef, fogColor, fogOffset, fogShift, texHash, glTexDecoder);
            return;
        }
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
        boolean transparent0 = false, modulateTex = false, decalTex = false;
        boolean flatColor = aColor == b.color && aColor == c.color;
        int polyMode = (attributes >>> 4) & 3;
        if (format != 0) {
            invAW = 1f / a.w;
            invBW = 1f / b.w;
            invCW = 1f / c.w;
            aS = a.s * invAW; bS = b.s * invBW; cS = c.s * invCW;
            aT = a.t * invAW; bT = b.t * invBW; cT = c.t * invCW;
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
            decalTex = polyMode == 1;
            modulateTex = !decalTex && (!flatColor || aColor != -1);
        }

        boolean simpleWrite = !translucent && !fogEnabled && !depthEqual && format != 1 && format != 6 && !decalTex;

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
                int ar = aColor >>> 16 & 255, ag = aColor >>> 8 & 255, ab = aColor & 255;
                int br = b.color >>> 16 & 255, bg = b.color >>> 8 & 255, bb = b.color & 255;
                int cr = c.color >>> 16 & 255, cg = c.color >>> 8 & 255, cb = c.color & 255;
                for (int k = 0; k < countPx; k++, index++, u += duDx, v += dvDx, w += dwDx, z += dzDx,
                        sNum += dsNumDx, tNum += dtNumDx, den += dDenDx) {
                    if (u < 0f || v < 0f || w < -0.00001f) continue;
                    if (!passesDepth(z, zBuf[index], depthEqual)) continue;
                    float scale = 1f / den;
                    float sf = sNum * scale;
                    int tx = (int) sf;
                    if (sf < tx) tx--;
                    float tf = tNum * scale;
                    int ty = (int) tf;
                    if (tf < ty) ty--;
                    int sampled = textureFiltering
                            ? sampleBilinear(format, sf, tf, texW, texH, texBase, wrapX, wrapY, transparent0, palBase)
                            : sampleFast(format, tx, ty, texW, texH, texBase, wrapX, wrapY, transparent0, palBase);
                    if (sampled == 0 && !decalTex) continue;
                    int vertCol = flatColor ? aColor : (0xff000000
                            | ((int) (ar * u + br * v + cr * w + 0.5f) << 16)
                            | ((int) (ag * u + bg * v + cg * w + 0.5f) << 8)
                            | (int) (ab * u + bb * v + cb * w + 0.5f));
                    if (simpleWrite) {
                        int result = modulateTex ? modulate(sampled, vertCol) : sampled;
                        zBuf[index] = z;
                        outBuf[index] = result;
                    } else if (decalTex) {
                        int effAlpha = polyAlpha == 0 ? 31 : polyAlpha;
                        if (alphaTest && effAlpha <= alphaRef) continue;
                        int texAlpha = sampled == 0 ? 0 : ((sampled >>> 27) & 31);
                        int result;
                        if (texAlpha == 0) {
                            result = vertCol;
                        } else if (texAlpha >= 31) {
                            result = 0xff000000 | sampled;
                        } else {
                            int invA = 31 - texAlpha;
                            int rr = ((((sampled >>> 16) & 255) * texAlpha + ((vertCol >>> 16) & 255) * invA) * 33) >>> 10;
                            int gg = ((((sampled >>> 8) & 255) * texAlpha + ((vertCol >>> 8) & 255) * invA) * 33) >>> 10;
                            int bb2 = (((sampled & 255) * texAlpha + (vertCol & 255) * invA) * 33) >>> 10;
                            result = 0xff000000 | (Math.min(255, rr) << 16) | (Math.min(255, gg) << 8) | Math.min(255, bb2);
                        }
                        if (fogEnabled) result = applyFog(result, z, fogColor, fogOffset, fogShift);
                        writePixel(index, z, result, effAlpha, alphaBlend, translucentWriteDepth, zBuf, outBuf);
                    } else {
                        int texAlpha = (sampled >>> 27) & 31;
                        int effAlpha = (polyAlpha == 0 ? 31 : polyAlpha) * texAlpha / 31;
                        if (alphaTest && effAlpha <= alphaRef) continue;
                        int result = 0xff000000 | sampled;
                        if (modulateTex) result = modulate(result, vertCol);
                        if (fogEnabled) result = applyFog(result, z, fogColor, fogOffset, fogShift);
                        writePixel(index, z, result, effAlpha, alphaBlend, translucentWriteDepth, zBuf, outBuf);
                    }
                }
            } else if (flatColor) {
                for (int k = 0; k < countPx; k++, index++, u += duDx, v += dvDx, w += dwDx, z += dzDx) {
                    if (u < 0f || v < 0f || w < -0.00001f) continue;
                    if (!passesDepth(z, zBuf[index], depthEqual)) continue;
                    if (simpleWrite) {
                        zBuf[index] = z;
                        outBuf[index] = aColor;
                    } else {
                        int result = fogEnabled ? applyFog(aColor, z, fogColor, fogOffset, fogShift) : aColor;
                        writePixel(index, z, result, polyAlpha == 0 ? 31 : polyAlpha, alphaBlend, translucentWriteDepth, zBuf, outBuf);
                    }
                }
            } else {
                int ar = aColor >>> 16 & 255, ag = aColor >>> 8 & 255, ab = aColor & 255;
                int br = b.color >>> 16 & 255, bg = b.color >>> 8 & 255, bb = b.color & 255;
                int cr = c.color >>> 16 & 255, cg = c.color >>> 8 & 255, cb = c.color & 255;
                for (int k = 0; k < countPx; k++, index++, u += duDx, v += dvDx, w += dwDx, z += dzDx) {
                    if (u < 0f || v < 0f || w < -0.00001f) continue;
                    if (!passesDepth(z, zBuf[index], depthEqual)) continue;
                    int r = (int) (ar * u + br * v + cr * w + 0.5f);
                    int g = (int) (ag * u + bg * v + cg * w + 0.5f);
                    int bl = (int) (ab * u + bb * v + cb * w + 0.5f);
                    int result = 0xff000000 | (r << 16) | (g << 8) | bl;
                    if (simpleWrite) {
                        zBuf[index] = z;
                        outBuf[index] = result;
                    } else {
                        if (fogEnabled) result = applyFog(result, z, fogColor, fogOffset, fogShift);
                        writePixel(index, z, result, polyAlpha == 0 ? 31 : polyAlpha, alphaBlend, translucentWriteDepth, zBuf, outBuf);
                    }
                }
            }
        }
    }

    private static boolean passesDepth(float z, float cur, boolean depthEqual) {
        return depthEqual ? Math.abs(z - cur) <= 0.002f : z <= cur;
    }

    private static void writePixel(int index, float z, int result, int alpha, boolean alphaBlend,
                                   boolean translucentWriteDepth, float[] zBuf, int[] outBuf) {
        boolean pxWriteDepth = !alphaBlend || alpha >= 31 || translucentWriteDepth;
        if (alpha < 31 && alphaBlend) {
            int dst = outBuf[index];
            if (dst != 0) {
                int inv = 31 - alpha;
                int r = (((result >>> 16 & 255) * alpha + (dst >>> 16 & 255) * inv) * 33) >>> 10;
                int g = (((result >>> 8 & 255) * alpha + (dst >>> 8 & 255) * inv) * 33) >>> 10;
                int b = (((result & 255) * alpha + (dst & 255) * inv) * 33) >>> 10;
                int dstA = dst >>> 24;
                int outA = Math.max(dstA, (alpha << 3) | (alpha >>> 2));
                result = (outA << 24) | (Math.min(255, r) << 16) | (Math.min(255, g) << 8) | Math.min(255, b);
            } else {
                int a8 = (alpha << 3) | (alpha >>> 2);
                result = (a8 << 24) | (result & 0x00ffffff);
            }
        }
        if (pxWriteDepth) zBuf[index] = z;
        outBuf[index] = result;
    }

    private int applyFog(int rgb, float z, int fogColor, int fogOffset, int fogShift) {
        int z15 = Math.max(0, Math.min(0x7fff, (int) ((z + 1f) * 16383.5f)));
        int diff = z15 - fogOffset;
        int density;
        if (diff <= 0) {
            density = video.register3d(0x360, 1) & 127;
        } else {
            int scaled = (diff << fogShift) >>> 9;
            int idx = Math.min(31, scaled);
            density = video.register3d(0x360 + idx, 1) & 127;
        }
        if (density == 0) return rgb;
        if (density >= 127) return fogColor;
        int inv = 128 - density;
        int r = (((fogColor >>> 16 & 255) * density) + ((rgb >>> 16 & 255) * inv)) >>> 7;
        int g = (((fogColor >>> 8 & 255) * density) + ((rgb >>> 8 & 255) * inv)) >>> 7;
        int b = (((fogColor & 255) * density) + ((rgb & 255) * inv)) >>> 7;
        return 0xff000000 | (r << 16) | (g << 8) | b;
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

    private int sampleBilinear(int format, float sf, float tf, int width, int height, int base,
            int wrapX, int wrapY, boolean transparent0, int palBase) {
        float ux = sf - 0.5f;
        float uy = tf - 0.5f;
        int x0 = (int) Math.floor(ux);
        int y0 = (int) Math.floor(uy);
        int fx = (int) ((ux - x0) * 256f);
        int fy = (int) ((uy - y0) * 256f);
        int c00 = sampleFast(format, x0, y0, width, height, base, wrapX, wrapY, transparent0, palBase);
        int c10 = sampleFast(format, x0 + 1, y0, width, height, base, wrapX, wrapY, transparent0, palBase);
        int c01 = sampleFast(format, x0, y0 + 1, width, height, base, wrapX, wrapY, transparent0, palBase);
        int c11 = sampleFast(format, x0 + 1, y0 + 1, width, height, base, wrapX, wrapY, transparent0, palBase);
        if ((c00 | c10 | c01 | c11) == 0) return 0;
        if (c00 == 0 || c10 == 0 || c01 == 0 || c11 == 0) {
            return sampleFast(format, (int) Math.floor(sf), (int) Math.floor(tf), width, height, base, wrapX, wrapY, transparent0, palBase);
        }
        int ifx = 256 - fx;
        int ify = 256 - fy;
        int w00 = (ifx * ify) >>> 8;
        int w10 = (fx * ify) >>> 8;
        int w01 = (ifx * fy) >>> 8;
        int w11 = 256 - w00 - w10 - w01;
        int a = (((c00 >>> 24) & 255) * w00 + ((c10 >>> 24) & 255) * w10 + ((c01 >>> 24) & 255) * w01 + ((c11 >>> 24) & 255) * w11) >>> 8;
        int r = (((c00 >>> 16) & 255) * w00 + ((c10 >>> 16) & 255) * w10 + ((c01 >>> 16) & 255) * w01 + ((c11 >>> 16) & 255) * w11) >>> 8;
        int g = (((c00 >>> 8) & 255) * w00 + ((c10 >>> 8) & 255) * w10 + ((c01 >>> 8) & 255) * w01 + ((c11 >>> 8) & 255) * w11) >>> 8;
        int b = ((c00 & 255) * w00 + (c10 & 255) * w10 + (c01 & 255) * w01 + (c11 & 255) * w11) >>> 8;
        return (a << 24) | (r << 16) | (g << 8) | b;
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
            int alpha5 = format == 1 ? (((code >>> 5) & 7) * 4 + ((code >>> 5) & 7) / 2) : ((code >>> 3) & 31);
            if (alpha5 == 0) return 0;
            int rgb = video.texturePalette(palBase + ((code & (format == 1 ? 31 : 7)) << 1)) & 0x00ffffff;
            return (alpha5 << 27) | rgb;
        }
        if (code == 0 && transparent0) return 0;
        return video.texturePalette(palBase + (code << 1));
    }

    private void decodeTextureToArgb(int format, int width, int height, int base, int palBase,
                                     boolean transparent0, int[] outArgb) {
        for (int ty = 0; ty < height; ty++) {
            int row = ty * width;
            for (int tx = 0; tx < width; tx++) {
                int argb = sampleFast(format, tx, ty, width, height, base, 0, 0, transparent0, palBase);
                if (format == 1 || format == 6) {
                    int a5 = (argb >>> 27) & 31;
                    int a8 = (a5 << 3) | (a5 >>> 2);
                    argb = a5 == 0 ? 0 : ((a8 << 24) | (argb & 0x00ffffff));
                }
                outArgb[row + tx] = argb;
            }
        }
    }

    private long textureContentHash(int format, int width, int height, int base, int palBase) {
        long h = 0xcbf29ce484222325L ^ ((long) format << 56) ^ ((long) base << 20) ^ ((long) palBase << 8)
                ^ ((long) width << 4) ^ height;
        int bpp = format == 7 ? 16 : (format == 2 || format == 5) ? 2 : format == 3 ? 4 : 8;
        int bytes = Math.max(16, (width * height * bpp) >>> 3);
        int step = Math.max(4, bytes / 32);
        for (int off = 0; off < bytes; off += step) {
            h ^= video.textureByte(base + off);
            h *= 0x100000001b3L;
        }
        if (format == 5) {
            // Also hash 4x4 compressed palette-index table in Slot 1 (0x20000..0x3FFFF)
            int idxBase = 0x20000 + ((base & 0x40000) >>> 2) + ((base & 0x1ffff) >>> 1);
            int idxBytes = Math.max(8, bytes >>> 1);
            int idxStep = Math.max(2, idxBytes / 16);
            for (int off = 0; off < idxBytes; off += idxStep) {
                h ^= video.textureByte(idxBase + off);
                h *= 0x100000001b3L;
            }
        }
        if (format != 7) {
            int palEntries = format == 2 ? 4 : format == 3 ? 16 : format == 6 ? 8
                    : (format == 4 || format == 5) ? 256 : 32;
            int palStep = Math.max(2, (palEntries * 2) / 16);
            for (int off = 0; off < palEntries * 2; off += palStep) {
                h ^= video.texturePalette(palBase + off);
                h *= 0x100000001b3L;
            }
        }
        return h;
    }

    private int textureWord(int address) {
        return video.textureByte(address) | (video.textureByte(address + 1) << 8);
    }

    private static float edge(Vertex a, Vertex b, float x, float y) {
        return (x - a.x) * (b.y - a.y) - (y - a.y) * (b.x - a.x);
    }

    private static final class Vertex {
        float cx, cy, cz, x, y, z, w, s, t;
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
        out.writeFloats(direction);
        out.writeFloats(texture);
        out.writeFloats(clip);
        out.writeFloats(operand);
        out.writeFloats(product);
        for (float[] matrix : stack) out.writeFloats(matrix);
        for (float[] matrix : dirStack) out.writeFloats(matrix);
        for (float[] l : lightDir) out.writeFloats(l);
        for (float[] h : lightHalf) out.writeFloats(h);
        out.writeInts(lightColor);
        out.writeBytes(shininess);
        out.writeInt(difAmb);
        out.writeInt(speEmi);
        out.writeBoolean(boxTestResult);
        out.writeInts(posResult);
        for (short v : vecResult) out.writeShort(v);
        out.writeInt(mode);
        out.writeInt(pointer);
        out.writeInt(viewport);
        for (Vertex v : vertices) {
            out.writeFloat(v.cx); out.writeFloat(v.cy); out.writeFloat(v.cz);
            out.writeFloat(v.x); out.writeFloat(v.y); out.writeFloat(v.z); out.writeFloat(v.w);
            out.writeFloat(v.s); out.writeFloat(v.t);
            out.writeInt(v.color);
        }
        out.writeSparseInts(front, 0);
        out.writeSparseInts(back, 0);
        out.writeSparseFloats(depth, Float.POSITIVE_INFINITY);
        out.writeInt(color);
        out.writeInt(count);
        out.writeInt(stripIndex);
        out.writeInt(primitive);
        out.writeBoolean(swapPending);
        out.writeBoolean(backCleared);
        out.writeInt(x);
        out.writeInt(y);
        out.writeInt(z);
        out.writeInt(tex);
        out.writeInt(palette);
        out.writeInt(attributes);
        out.writeInt(pendingAttributes);
        out.writeFloat(s);
        out.writeFloat(t);
        out.writeFloat(rawS);
        out.writeFloat(rawT);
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
        in.readFloats(direction);
        in.readFloats(texture);
        in.readFloats(clip);
        in.readFloats(operand);
        in.readFloats(product);
        for (float[] matrix : stack) in.readFloats(matrix);
        for (float[] matrix : dirStack) in.readFloats(matrix);
        for (float[] l : lightDir) in.readFloats(l);
        for (float[] h : lightHalf) in.readFloats(h);
        in.readInts(lightColor);
        in.readBytes(shininess);
        difAmb = in.readInt();
        speEmi = in.readInt();
        boxTestResult = in.readBoolean();
        in.readInts(posResult);
        for (int i = 0; i < 3; i++) vecResult[i] = (short) in.readShort();
        mode = in.readInt();
        pointer = in.readInt();
        if (pointer < 0 || pointer > 31) throw new IllegalArgumentException("Pilha 3D DS inválida.");
        viewport = in.readInt();
        for (Vertex v : vertices) {
            v.cx = in.readFloat(); v.cy = in.readFloat(); v.cz = in.readFloat();
            v.x = in.readFloat(); v.y = in.readFloat(); v.z = in.readFloat(); v.w = in.readFloat();
            v.s = in.readFloat(); v.t = in.readFloat();
            v.color = in.readInt();
        }
        in.readSparseInts(front, 0);
        in.readSparseInts(back, 0);
        in.readSparseFloats(depth, Float.POSITIVE_INFINITY);
        color = in.readInt();
        count = in.readInt();
        stripIndex = in.readInt();
        if (count < 0 || count > vertices.length) throw new IllegalArgumentException("Vértices 3D DS inválidos.");
        primitive = in.readInt();
        swapPending = in.readBoolean();
        backCleared = in.readBoolean();
        nextWBuffering = false;
        activeWBuffering = false;
        flushingTranslucent = false;
        transCount = 0;
        x = in.readInt();
        y = in.readInt();
        z = in.readInt();
        tex = in.readInt();
        palette = in.readInt();
        attributes = in.readInt();
        pendingAttributes = in.readInt();
        s = in.readFloat();
        t = in.readFloat();
        rawS = in.readFloat();
        rawT = in.readFloat();
    }
}
