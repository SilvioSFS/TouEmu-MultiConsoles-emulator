package org.example.touemu.ui.gl;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Bounded LRU OpenGL 2D texture cache shared across N64 (TMEM), GameCube (Flipper tiles),
 * 3DS (PICA200 Morton tiles) and DS (VRAM texture banks).
 */
public final class GlTextureCache implements AutoCloseable {
    private static final class Entry {
        final int texId;
        final int width;
        final int height;
        int contentHash;

        Entry(int texId, int width, int height, int contentHash) {
            this.texId = texId;
            this.width = width;
            this.height = height;
            this.contentHash = contentHash;
        }
    }

    private final int maxEntries;
    private final LinkedHashMap<Long, Entry> entries;
    private long hits;
    private long misses;

    public GlTextureCache(int maxEntries) {
        this.maxEntries = Math.max(16, maxEntries);
        this.entries = new LinkedHashMap<>(64, 0.75f, true);
    }

    public long hits() { return hits; }
    public long misses() { return misses; }
    public int size() { return entries.size(); }

    /**
     * Looks up a cached GL texture by {@code key} and {@code contentHash}.
     * Returns the GL texture ID on hit, or 0 on miss/stale content.
     */
    public int lookup(long key, int width, int height, int contentHash) {
        Entry e = entries.get(key);
        if (e != null && e.width == width && e.height == height && e.contentHash == contentHash) {
            hits++;
            return e.texId;
        }
        misses++;
        return 0;
    }

    /** Uploads (or updates in-place) an ARGB8888 {@code int[]} texture into the cache. */
    public int uploadArgb(long key, int width, int height, int contentHash, int[] argb, boolean linearFilter,
                          int wrapS, int wrapT) {
        Entry existing = entries.get(key);
        int texId;
        boolean reallocate = true;
        if (existing != null) {
            texId = existing.texId;
            if (existing.width == width && existing.height == height) {
                reallocate = false;
                existing.contentHash = contentHash;
            } else {
                entries.remove(key);
                entries.put(key, new Entry(texId, width, height, contentHash));
            }
        } else {
            evictIfNeeded();
            texId = GL11.glGenTextures();
            entries.put(key, new Entry(texId, width, height, contentHash));
        }

        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
        int filter = linearFilter ? GL11.GL_LINEAR : GL11.GL_NEAREST;
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, filter);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, filter);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, wrapS);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, wrapT);
        if (reallocate) {
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0,
                    GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, argb);
        } else {
            GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, width, height,
                    GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, argb);
        }
        return texId;
    }

    public int getOrUpload(long key, int width, int height, long contentHash, boolean linearFilter,
                           Supplier<int[]> argbSupplier) {
        int h = (int) (contentHash ^ (contentHash >>> 32));
        int existing = lookup(key, width, height, h);
        if (existing != 0) {
            updateFilter(existing, linearFilter);
            return existing;
        }
        return uploadArgb(key, width, height, h, argbSupplier.get(), linearFilter, GL11.GL_REPEAT, GL11.GL_REPEAT);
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
    }
}
