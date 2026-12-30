// SPDX-License-Identifier: MIT
package org.emu.ui.gl;

import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL44;
import org.lwjgl.opengl.GLCapabilities;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Bounded LRU OpenGL 2D texture cache shared across N64 (TMEM), GameCube (Flipper tiles),
 * 3DS (PICA200 Morton/ETC1 tiles) and DS (VRAM texture banks).
 * <p>
 * Uses a triple-buffered persistent mapped {@code GL_PIXEL_UNPACK_BUFFER} staging ring
 * ({@code glBufferStorage} + {@code glFenceSync}) when OpenGL 4.4 / {@code ARB_buffer_storage}
 * is available, falling back cleanly to direct {@code glTexSubImage2D} on older drivers,
 * and caches sampler filter/wrap state per texture to eliminate redundant {@code glTexParameteri} calls.
 */
public final class GlTextureCache implements AutoCloseable {
    private static final int STAGING_SLOTS = 3;
    private static final int STAGING_SLOT_BYTES = 4 * 1024 * 1024; // 4 MiB per slot (up to 1024x1024 RGBA8)

    private static final class Entry {
        final int texId;
        final int width;
        final int height;
        final int mipLevels;
        int contentHash;
        boolean linearFilter;
        int wrapS;
        int wrapT;

        Entry(int texId, int width, int height, int mipLevels, int contentHash, boolean linearFilter, int wrapS, int wrapT) {
            this.texId = texId;
            this.width = width;
            this.height = height;
            this.mipLevels = mipLevels;
            this.contentHash = contentHash;
            this.linearFilter = linearFilter;
            this.wrapS = wrapS;
            this.wrapT = wrapT;
        }
    }

    private final int maxEntries;
    private final LinkedHashMap<Long, Entry> entries;
    private long hits;
    private long misses;

    // 3-region persistent mapped PBO staging ring (4 MiB per region = 12 MiB total) with linear
    // 256-byte-aligned sub-allocation inside each region so bursts of hundreds of small DS/N64/3DS
    // texture uploads per frame never hit glClientWaitSync GPU stalls.
    private boolean stagingInitialized;
    private boolean persistentSupported;
    private int stagingPbo;
    private IntBuffer stagingIntView;
    private final long[] slotFences = new long[STAGING_SLOTS];
    private int stagingSlot;
    private int stagingSlotBytePos;

    public GlTextureCache(int maxEntries) {
        this.maxEntries = Math.max(16, maxEntries);
        this.entries = new LinkedHashMap<>(64, 0.75f, true);
    }

    public long hits() { return hits; }
    public long misses() { return misses; }
    public int size() { return entries.size(); }
    public boolean isPersistentStagingActive() { return persistentSupported && stagingPbo != 0; }

    /**
     * Looks up a cached GL texture by {@code key} and {@code contentHash}.
     * Returns the GL texture ID on hit, or 0 on miss/stale content.
     */
    public int lookup(long key, int width, int height, int contentHash) {
        return lookup(key, width, height, 1, contentHash);
    }

    public int lookup(long key, int width, int height, int mipLevels, int contentHash) {
        int lvls = Math.max(1, mipLevels);
        Entry e = entries.get(key);
        if (e != null && e.width == width && e.height == height && e.mipLevels == lvls && e.contentHash == contentHash) {
            hits++;
            return e.texId;
        }
        misses++;
        return 0;
    }

    /** Uploads (or updates in-place) an ARGB8888 {@code int[]} texture into the cache. */
    public int uploadArgb(long key, int width, int height, int contentHash, int[] argb, boolean linearFilter,
                          int wrapS, int wrapT) {
        long t0 = System.nanoTime();
        Entry existing = entries.get(key);
        int texId;
        boolean reallocate = true;
        boolean needParams = true;
        if (existing != null) {
            texId = existing.texId;
            if (existing.width == width && existing.height == height && existing.mipLevels == 1) {
                reallocate = false;
                existing.contentHash = contentHash;
                needParams = (existing.linearFilter != linearFilter || existing.wrapS != wrapS || existing.wrapT != wrapT);
                existing.linearFilter = linearFilter;
                existing.wrapS = wrapS;
                existing.wrapT = wrapT;
            } else {
                entries.remove(key);
                entries.put(key, new Entry(texId, width, height, 1, contentHash, linearFilter, wrapS, wrapT));
            }
        } else {
            evictIfNeeded();
            texId = GL11.glGenTextures();
            entries.put(key, new Entry(texId, width, height, 1, contentHash, linearFilter, wrapS, wrapT));
        }

        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
        if (needParams) {
            int filter = linearFilter ? GL11.GL_LINEAR : GL11.GL_NEAREST;
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, filter);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, filter);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, wrapS);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, wrapT);
        }

        int pixelCount = width * height;
        int byteCount = pixelCount * 4;
        ensureStagingBuffer();
        if (persistentSupported && stagingPbo != 0 && byteCount > 0 && byteCount <= STAGING_SLOT_BYTES) {
            int alignedBytes = (byteCount + 255) & ~255;
            if (stagingSlotBytePos + alignedBytes > STAGING_SLOT_BYTES) {
                // Seal finished region with a fence and rotate to the next 4 MiB region
                if (slotFences[stagingSlot] != 0L) {
                    GL32.glDeleteSync(slotFences[stagingSlot]);
                }
                slotFences[stagingSlot] = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
                stagingSlot = (stagingSlot + 1) % STAGING_SLOTS;
                stagingSlotBytePos = 0;
                long fence = slotFences[stagingSlot];
                if (fence != 0L) {
                    GL32.glClientWaitSync(fence, GL32.GL_SYNC_FLUSH_COMMANDS_BIT, 1_000_000_000L);
                    GL32.glDeleteSync(fence);
                    slotFences[stagingSlot] = 0L;
                }
            }
            long byteOffset = (long) stagingSlot * STAGING_SLOT_BYTES + stagingSlotBytePos;
            int intOffset = (int) (byteOffset >>> 2);
            stagingIntView.put(intOffset, argb, 0, Math.min(pixelCount, argb.length));
            stagingSlotBytePos += alignedBytes;

            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, stagingPbo);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            if (reallocate) {
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0,
                        GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, byteOffset);
            } else {
                GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, width, height,
                        GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, byteOffset);
            }
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        } else {
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            if (reallocate) {
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0,
                        GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, argb);
            } else {
                GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, width, height,
                        GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, argb);
            }
        }
        GlContext.recordTextureUploadNanos(System.nanoTime() - t0);
        return texId;
    }

    public int getOrUpload(long key, int width, int height, long contentHash, boolean linearFilter,
                           Supplier<int[]> argbSupplier) {
        return getOrUpload(key, width, height, contentHash, linearFilter,
                GL11.GL_REPEAT, GL11.GL_REPEAT, argbSupplier);
    }

    public int getOrUpload(long key, int width, int height, long contentHash, boolean linearFilter,
                           int wrapS, int wrapT, Supplier<int[]> argbSupplier) {
        int h = (int) (contentHash ^ (contentHash >>> 32));
        Entry e = entries.get(key);
        if (e != null && e.width == width && e.height == height && e.contentHash == h) {
            hits++;
            if (e.linearFilter != linearFilter || e.wrapS != wrapS || e.wrapT != wrapT) {
                e.linearFilter = linearFilter;
                e.wrapS = wrapS;
                e.wrapT = wrapT;
                updateFilterAndWrap(e.texId, linearFilter, wrapS, wrapT);
            }
            return e.texId;
        }
        misses++;
        return uploadArgb(key, width, height, h, argbSupplier.get(), linearFilter, wrapS, wrapT);
    }

    /** Uploads or updates a multi-level mipmapped ARGB8888 texture with exact LOD & filter parameters. */
    public int uploadArgbMipmaps(long key, int width, int height, int mipLevels, int contentHash, int[][] mipPixels,
                                 boolean magLinear, boolean minLinear, boolean mipLinear,
                                 int wrapS, int wrapT, float minLod, float maxLod) {
        int lvls = Math.max(1, mipLevels);
        if (lvls == 1) {
            int texId = uploadArgb(key, width, height, contentHash, mipPixels[0], magLinear || minLinear, wrapS, wrapT);
            updateSamplerParams(texId, 1, magLinear, minLinear, mipLinear, wrapS, wrapT, minLod, maxLod);
            return texId;
        }
        long t0 = System.nanoTime();
        Entry existing = entries.get(key);
        int texId;
        boolean reallocate = true;
        if (existing != null) {
            texId = existing.texId;
            if (existing.width == width && existing.height == height && existing.mipLevels == lvls) {
                reallocate = false;
                existing.contentHash = contentHash;
            } else {
                entries.remove(key);
                entries.put(key, new Entry(texId, width, height, lvls, contentHash, magLinear, wrapS, wrapT));
            }
        } else {
            evictIfNeeded();
            texId = GL11.glGenTextures();
            entries.put(key, new Entry(texId, width, height, lvls, contentHash, magLinear, wrapS, wrapT));
        }

        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
        for (int l = 0; l < lvls; l++) {
            int mw = Math.max(1, width >>> l);
            int mh = Math.max(1, height >>> l);
            if (reallocate) {
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, l, GL11.GL_RGBA8, mw, mh, 0,
                        GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, mipPixels[l]);
            } else {
                GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, l, 0, 0, mw, mh,
                        GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, mipPixels[l]);
            }
        }
        updateSamplerParams(texId, lvls, magLinear, minLinear, mipLinear, wrapS, wrapT, minLod, maxLod);
        GlContext.recordTextureUploadNanos(System.nanoTime() - t0);
        return texId;
    }

    public void updateSamplerParams(int texId, int mipLevels, boolean magLinear, boolean minLinear, boolean mipLinear,
                                    int wrapS, int wrapT, float minLod, float maxLod) {
        int lvls = Math.max(1, mipLevels);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, lvls - 1);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER,
                magLinear ? GL11.GL_LINEAR : GL11.GL_NEAREST);
        int glMin;
        if (lvls > 1) {
            if (minLinear) glMin = mipLinear ? GL11.GL_LINEAR_MIPMAP_LINEAR : GL11.GL_LINEAR_MIPMAP_NEAREST;
            else glMin = mipLinear ? GL11.GL_NEAREST_MIPMAP_LINEAR : GL11.GL_NEAREST_MIPMAP_NEAREST;
        } else {
            glMin = minLinear ? GL11.GL_LINEAR : GL11.GL_NEAREST;
        }
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, glMin);
        GL11.glTexParameterf(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MIN_LOD, minLod);
        GL11.glTexParameterf(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LOD, Math.max(minLod, maxLod));
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, wrapS);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, wrapT);
    }

    public void updateFilterAndWrap(int texId, boolean linearFilter, int wrapS, int wrapT) {
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
        int filter = linearFilter ? GL11.GL_LINEAR : GL11.GL_NEAREST;
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, filter);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, filter);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, wrapS);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, wrapT);
    }

    public void updateFilter(int texId, boolean linearFilter) {
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
        int filter = linearFilter ? GL11.GL_LINEAR : GL11.GL_NEAREST;
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, filter);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, filter);
    }

    public void clear() {
        for (Entry e : entries.values()) {
            GL11.glDeleteTextures(e.texId);
        }
        entries.clear();
    }

    private void ensureStagingBuffer() {
        if (stagingInitialized) return;
        stagingInitialized = true;
        try {
            GLCapabilities caps = GL.getCapabilities();
            if (caps == null || !caps.OpenGL44) {
                persistentSupported = false;
                return;
            }
            long totalBytes = (long) STAGING_SLOTS * STAGING_SLOT_BYTES;
            int flags = GL30.GL_MAP_WRITE_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT;
            int pbo = GL15.glGenBuffers();
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, pbo);
            GL44.glBufferStorage(GL21.GL_PIXEL_UNPACK_BUFFER, totalBytes, flags);
            ByteBuffer mapped = GL30.glMapBufferRange(GL21.GL_PIXEL_UNPACK_BUFFER, 0L, totalBytes, flags);
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
            if (mapped == null) {
                GL15.glDeleteBuffers(pbo);
                persistentSupported = false;
                return;
            }
            this.stagingPbo = pbo;
            this.stagingIntView = mapped.order(ByteOrder.nativeOrder()).asIntBuffer();
            this.persistentSupported = true;
        } catch (Throwable ignored) {
            persistentSupported = false;
        }
    }

    private void evictIfNeeded() {
        if (entries.size() < maxEntries) return;
        Iterator<Map.Entry<Long, Entry>> it = entries.entrySet().iterator();
        if (it.hasNext()) {
            Entry eldest = it.next().getValue();
            GL11.glDeleteTextures(eldest.texId);
            it.remove();
        }
    }

    @Override
    public void close() {
        clear();
        for (int i = 0; i < STAGING_SLOTS; i++) {
            if (slotFences[i] != 0L) {
                try { GL32.glDeleteSync(slotFences[i]); } catch (Throwable ignored) { }
                slotFences[i] = 0L;
            }
        }
        if (stagingPbo != 0) {
            try {
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, stagingPbo);
                GL15.glUnmapBuffer(GL21.GL_PIXEL_UNPACK_BUFFER);
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
                GL15.glDeleteBuffers(stagingPbo);
            } catch (Throwable ignored) { }
            stagingPbo = 0;
            stagingIntView = null;
            stagingSlot = 0;
            stagingSlotBytePos = 0;
        }
    }
}
