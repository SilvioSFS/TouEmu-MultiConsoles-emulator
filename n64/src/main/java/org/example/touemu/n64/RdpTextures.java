package org.example.touemu.n64;

import org.example.touemu.core.FastHash;
import org.example.touemu.core.StateCodec;

import java.util.Arrays;

/** Linear subset of TMEM. Uploads and reads use the same logical row order. */
public final class RdpTextures {
    private final byte[] memory = new byte[4096];
    private final int[] palette = new int[256];
    private final Tile[] tiles = new Tile[8];
    private int address, width, bits;
    private long tmemVersion = 1;
    private static final int[] RGBA_5551 = rgba5551();

    private static final class Tile {
        int format, bits, base, stride, flags;
        int left, top, right, bottom;
    }

    public RdpTextures() {
        reset();
    }

    void reset() {
        Arrays.fill(memory, (byte) 0);
        Arrays.fill(palette, 0);
        for (int i = 0; i < tiles.length; i++) tiles[i] = new Tile();
        Arrays.fill(cachedTileVersion, 0L);
        address = width = bits = 0;
        tmemVersion++;
    }

    public int tileWidth(int index) {
        Tile t = tiles[index & 7];
        return Math.max(1, Math.min(256, t.right - t.left + 1));
    }

    public int tileHeight(int index) {
        Tile t = tiles[index & 7];
        return Math.max(1, Math.min(256, t.bottom - t.top + 1));
    }

    /** Hardware wrap period in S: {@code 1 << maskS} when masked and unclamped, else {@link #tileWidth}. */
    public int tileWrapWidth(int index) {
        Tile t = tiles[index & 7];
        int mask = (t.flags >>> 4) & 15;
        boolean clamp = (t.flags & 512) != 0;
        if (mask > 0 && !clamp) return Math.max(1, Math.min(256, 1 << mask));
        return tileWidth(index);
    }

    /** Hardware wrap period in T: {@code 1 << maskT} when masked and unclamped, else {@link #tileHeight}. */
    public int tileWrapHeight(int index) {
        Tile t = tiles[index & 7];
        int mask = (t.flags >>> 14) & 15;
        boolean clamp = (t.flags & (512 << 10)) != 0;
        if (mask > 0 && !clamp) return Math.max(1, Math.min(256, 1 << mask));
        return tileHeight(index);
    }

    public int tileLeft(int index) { return tiles[index & 7].left; }
    public int tileTop(int index) { return tiles[index & 7].top; }
    public int tileFlags(int index) { return tiles[index & 7].flags; }

    public long tileCacheKey(int index, int modes) {
        Tile t = tiles[index & 7];
        return (((long) t.base) << 40) ^ (((long) t.format) << 36) ^ (((long) t.bits) << 30)
                ^ (((long) t.left) << 20) ^ (((long) t.top) << 10) ^ (t.right ^ (t.bottom << 5))
                ^ ((long) (modes & 0x4000) << 16);
    }

    private final long[] cachedTileHash = new long[8];
    private final long[] cachedTileVersion = new long[8];
    private final int[] cachedTileModes = new int[8];

    public long tileContentHash(int index, int modes) {
        int idx = index & 7;
        int modeBits = modes & 0x4000;
        if (cachedTileVersion[idx] == tmemVersion && cachedTileModes[idx] == modeBits) {
            return cachedTileHash[idx];
        }
        Tile t = tiles[idx];
        int w = tileWrapWidth(idx);
        int h = tileWrapHeight(idx);
        int bpp = Math.max(4, t.bits);
        int rowBytes = t.stride > 0 ? t.stride : Math.max(8, (w * bpp + 7) >>> 3);
        int byteLen = Math.min(memory.length, Math.max(16, rowBytes * h));
        int base = t.base & 4095;
        int palStart = (t.format == 2 && t.bits == 4) ? ((t.flags >>> 16) & 0xF0) : 0;
        long seed = (((long) t.format) << 48) ^ (((long) t.bits) << 40) ^ (((long) w) << 28)
                ^ (((long) h) << 16) ^ (((long) palStart) << 8) ^ modeBits
                ^ (((long) base) << 20) ^ (((long) t.stride) << 4) ^ (t.flags & 0x3FF_FF);
        long h64;
        if (base + byteLen <= memory.length) {
            h64 = FastHash.hashBytes64(memory, base, byteLen, seed);
        } else {
            int first = memory.length - base;
            h64 = FastHash.hashBytes64(memory, base, first, seed);
            h64 = FastHash.hashBytes64(memory, 0, Math.min(memory.length, byteLen - first), h64);
        }
        if (t.format == 2) { // CI4/CI8 paletted: fold exact active palette slice into content hash
            int palCount = t.bits == 4 ? 16 : 256;
            long ph = h64;
            for (int i = 0; i < palCount; i++) {
                ph = FastHash.mix64(ph ^ palette[(palStart + i) & 255]);
            }
            h64 = ph;
        }
        cachedTileHash[idx] = h64;
        cachedTileVersion[idx] = tmemVersion;
        cachedTileModes[idx] = modeBits;
        return h64;
    }

    /** Decodes an N64 TMEM tile at its exact hardware wrap dimensions into linear ARGB8888 pixels. */
    public void decodeTileToArgb(int index, int modes, int[] outArgb) {
        Tile tile = tiles[index & 7];
        int w = tileWrapWidth(index);
        int h = tileWrapHeight(index);
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int rgba = texel(tile, tile.left + x, tile.top + y, modes);
                outArgb[row + x] = ((rgba & 0xFF) << 24) | ((rgba >>> 8) & 0x00FF_FFFF);
            }
        }
    }

    public void command(int op, int a, int b, byte[] ram) {
        int tileIdx = (b >>> 24) & 7;
        Tile tile = tiles[tileIdx];
        int s = (a >>> 12) & 4095, t = a & 4095;
        int endS = (b >>> 12) & 4095, endT = b & 4095;
        switch (op) {
            case 0x3d -> {
                address = b & 0x00ffffff;
                width = (a & 1023) + 1;
                bits = 4 << ((a >>> 19) & 3);
            }
            case 0x35 -> {
                tile.format = (a >>> 21) & 7;
                tile.bits = 4 << ((a >>> 19) & 3);
                tile.base = (a & 511) * 8;
                tile.stride = ((a >>> 9) & 511) * 8;
                if (tile.bits == 32) tile.stride *= 2; // RG and BA use separate banks on hardware.
                tile.flags = b;
                cachedTileVersion[tileIdx] = 0L;
            }
            case 0x30 -> {
                int start = address + ((t >> 2) * width + (s >> 2)) * 2;
                int count = (endS >> 2) - (s >> 2) + 1;
                int first = (tile.base >> 3) & 255;
                if (count <= 0 || count > palette.length - first || start > ram.length - count * 2) {
                    throw new UnsupportedOperationException("RDP: paleta fora da memória.");
                }
                for (int i = 0; i < count; i++) {
                    palette[first + i] = ((ram[start + i * 2] & 255) << 8) | (ram[start + i * 2 + 1] & 255);
                }
                tmemVersion++;
            }
            case 0x33 -> {
                int start = address + ((t * width + s) * bits / 8);
                copy(ram, start, tile.base, ((endS + 1) * bits + 7) / 8);
                tmemVersion++;
            }
            case 0x32, 0x34 -> {
                tile.left = s >> 2;
                tile.top = t >> 2;
                tile.right = endS >> 2;
                tile.bottom = endT >> 2;
                cachedTileVersion[tileIdx] = 0L;
                if (op == 0x34) {
                    int count = ((tile.right - tile.left + 1) * bits + 7) / 8;
                    for (int y = tile.top; y <= tile.bottom; y++) {
                        int start = address + ((y * width + tile.left) * bits / 8);
                        copy(ram, start, tile.base + (y - tile.top) * tile.stride, count);
                    }
                    tmemVersion++;
                }
            }
            default -> throw new IllegalArgumentException();
        }
    }

    private void copy(byte[] ram, int source, int target, int count) {
        if (count <= 0 || count > ram.length - source || count > memory.length - target) {
            throw new UnsupportedOperationException("RDP: transferência de textura fora da memória.");
        }
        System.arraycopy(ram, source, memory, target, count);
    }

    private static int coordinate(int value, int start, int end, int flags) {
        int mask = (flags >>> 4) & 15;
        int local = value - start;
        if (mask == 0 || (flags & 512) != 0) local = Math.max(0, Math.min(end - start, local));
        if (mask == 0) return local;
        if ((flags & 256) != 0 && ((local >> mask) & 1) != 0) local = ~local;
        return local & ((1 << mask) - 1);
    }

    int sample(int index, int s, int t, int modes) {
        Tile tile = tiles[index];
        return texel(tile, shifted(s, tile.flags), shifted(t, tile.flags >>> 10), modes);
    }

    private static int shifted(int coordinate, int flags) {
        int shift = flags & 15;
        return shift <= 10 ? coordinate >> shift : coordinate << (16 - shift);
    }

    /** Interpolate the three corners of the texel triangle containing (s,t), in 10.5 units. */
    int filtered(int index, int s, int t, int modes) {
        Tile tile = tiles[index];
        int u = shifted(s, tile.flags), v = shifted(t, tile.flags >>> 10);
        int x = u >> 5, y = v >> 5;
        int fx = u & 31, fy = v & 31;
        int step = 1;
        if (fx + fy > 32) {
            x++;
            y++;
            fx = 32 - fx;
            fy = 32 - fy;
            step = -1;
        }
        int a = texel(tile, x, y, modes);
        if ((fx | fy) == 0) return a;
        int b = texel(tile, x + step, y, modes);
        int c = texel(tile, x, y + step, modes);
        int result = 0;
        for (int shift = 0; shift <= 24; shift += 8) {
            int value = ((a >>> shift) & 255) * (32 - fx - fy)
                    + ((b >>> shift) & 255) * fx + ((c >>> shift) & 255) * fy;
            result |= ((value + 16) >> 5) << shift;
        }
        return result;
    }

    private int texel(Tile tile, int s, int t, int modes) {
        int x = coordinate(s, tile.left, tile.right, tile.flags);
        int y = coordinate(t, tile.top, tile.bottom, tile.flags >>> 10);
        int offset = tile.base + y * tile.stride + ((x * tile.bits) >>> 3);
        int value = memory[offset & 4095] & 255;
        if (tile.bits == 4) value = (value >> ((x & 1) == 0 ? 4 : 0)) & 15;
        if (tile.bits >= 16) value = (value << 8) | (memory[(offset + 1) & 4095] & 255);
        if (tile.format == 0 && tile.bits == 32) {
            return (value << 16) | ((memory[(offset + 2) & 4095] & 255) << 8) | (memory[(offset + 3) & 4095] & 255);
        }
        boolean indexed = tile.format == 2 && (tile.bits == 4 || tile.bits == 8);
        if (indexed) {
            if (tile.bits == 4) value |= (tile.flags >>> 16) & 0xf0;
            value = palette[value];
            if ((modes & 0x4000) != 0) return (value >>> 8) * 0x01010100 | (value & 255);
        }
        if (indexed || (tile.format == 0 && tile.bits == 16)) {
            return RGBA_5551[value];
        }
        if (tile.format == 4 && tile.bits <= 8) return (tile.bits == 4 ? value * 17 : value) * 0x01010101;
        if (tile.format == 3 && tile.bits <= 16) {
            int intensity = switch (tile.bits) {
                case 4 -> (value >> 1) * 255 / 7;
                case 8 -> (value >> 4) * 17;
                default -> value >> 8;
            };
            int alpha = switch (tile.bits) {
                case 4 -> (value & 1) * 255;
                case 8 -> (value & 15) * 17;
                default -> value & 255;
            };
            return (intensity * 0x01010100) | alpha;
        }
        throw new UnsupportedOperationException("RDP: textura ainda indisponível (" + tile.format + ", " + tile.bits + " bits).");
    }

    private static int[] rgba5551() {
        int[] colors = new int[1 << 16];
        for (int value = 0; value < colors.length; value++) {
            colors[value] = (expand(value >>> 11) << 24) | (expand(value >>> 6) << 16)
                    | (expand(value >>> 1) << 8) | ((value & 1) * 255);
        }
        return colors;
    }

    private static int expand(int value) {
        return (value & 31) * 255 / 31;
    }

    void saveState(StateCodec.Writer out) {
        out.writeSparseBytes(memory);
        out.writeInts(palette);
        for (Tile tile : tiles) {
            out.writeInt(tile.format);
            out.writeInt(tile.bits);
            out.writeInt(tile.base);
            out.writeInt(tile.stride);
            out.writeInt(tile.flags);
            out.writeInt(tile.left);
            out.writeInt(tile.top);
            out.writeInt(tile.right);
            out.writeInt(tile.bottom);
        }
        out.writeInt(address);
        out.writeInt(width);
        out.writeInt(bits);
    }

    void loadState(StateCodec.Reader in) {
        in.readSparseBytes(memory);
        in.readInts(palette);
        for (Tile tile : tiles) {
            tile.format = in.readInt();
            tile.bits = in.readInt();
            tile.base = in.readInt();
            tile.stride = in.readInt();
            tile.flags = in.readInt();
            tile.left = in.readInt();
            tile.top = in.readInt();
            tile.right = in.readInt();
            tile.bottom = in.readInt();
        }
        address = in.readInt();
        width = in.readInt();
        bits = in.readInt();
    }
}
