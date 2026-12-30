// SPDX-License-Identifier: MIT
package org.emu.ui.gl;

import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL44;
import org.lwjgl.opengl.GLCapabilities;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Clean-room triple-buffered persistent coherent mapped OpenGL 4.4 buffer
 * ({@code glBufferStorage} + {@code GL_MAP_WRITE_BIT | GL_MAP_PERSISTENT_BIT | GL_MAP_COHERENT_BIT}
 * with per-region {@code glFenceSync}) for zero-copy streaming of vertex, index, and uniform data.
 *
 * <p>Automatically falls back to {@code glBufferData}/{@code glBufferSubData} on OpenGL 3.3–4.3 drivers
 * without {@code GL_ARB_buffer_storage}. Must be used on the owning GL thread.</p>
 */
public final class GlPersistentRingBuffer implements AutoCloseable {
    private static final int REGIONS = 3;
    // Multiple of 256, 48 (N64 12f), 40 (DS/3DS 10f), 36 (GC 9f), 32, and 16 so region starts are ALWAYS stride-aligned.
    private static final int REGION_ALIGN = 23040;

    private final int target;
    private final int regionBytes;
    private final int totalBytes;
    private final int bufferId;
    private final boolean persistent;

    private final ByteBuffer mappedBytes;
    private final FloatBuffer mappedFloats;
    private final long[] regionFences = new long[REGIONS];
    private int regionIndex;
    private int regionOffsetBytes;
    private boolean closed;

    /**
     * Creates a persistent ring buffer of {@code 3 × regionBytes} bytes.
     *
     * @param target      e.g. {@link GL15#GL_ARRAY_BUFFER}, {@link GL15#GL_ELEMENT_ARRAY_BUFFER},
     *                    or {@code GL31.GL_UNIFORM_BUFFER}
     * @param regionBytes size in bytes of each of the 3 triple-buffered regions (aligned to 256 B)
     */
    public GlPersistentRingBuffer(int target, int regionBytes) {
        this.target = target;
        this.regionBytes = ((Math.max(REGION_ALIGN, regionBytes) + REGION_ALIGN - 1) / REGION_ALIGN) * REGION_ALIGN;
        this.totalBytes = this.regionBytes * REGIONS;
        this.bufferId = GL15.glGenBuffers();

        GLCapabilities caps = GL.getCapabilities();
        boolean canPersist = caps != null && (caps.OpenGL44 || caps.GL_ARB_buffer_storage);
        ByteBuffer mapped = null;
        if (canPersist) {
            GL15.glBindBuffer(target, bufferId);
            int flags = GL30.GL_MAP_WRITE_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT;
            GL44.glBufferStorage(target, totalBytes, flags);
            mapped = GL30.glMapBufferRange(target, 0L, totalBytes, flags);
            if (mapped == null) {
                canPersist = false;
            }
        }
        if (!canPersist) {
            GL15.glBindBuffer(target, bufferId);
            GL15.glBufferData(target, this.regionBytes, GL15.GL_STREAM_DRAW);
            this.persistent = false;
            this.mappedBytes = null;
            this.mappedFloats = null;
        } else {
            this.persistent = true;
            this.mappedBytes = mapped.order(ByteOrder.nativeOrder());
            this.mappedFloats = this.mappedBytes.asFloatBuffer();
        }
        GL15.glBindBuffer(target, 0);
    }

    public int bufferId() { return bufferId; }
    public boolean isPersistent() { return persistent; }
    public int regionBytes() { return regionBytes; }

    /**
     * Writes {@code floatCount} floats from {@code src[0..floatCount)} into the persistent ring
     * buffer (or {@code glBufferSubData} fallback) and returns the starting byte offset inside
     * the OpenGL buffer for direct drawing (e.g. {@code firstVertex = byteOffset / vertexStride}).
     */
    public int writeFloats(float[] src, int floatCount, int alignBytes) {
        if (closed || floatCount <= 0) return 0;
        int bytes = floatCount * Float.BYTES;
        int align = Math.max(4, alignBytes);
        if (!persistent) {
            GL15.glBindBuffer(target, bufferId);
            if (bytes > regionBytes) {
                GL15.glBufferData(target, bytes, GL15.GL_STREAM_DRAW);
            }
            FloatBuffer tmp = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()).asFloatBuffer();
            tmp.put(src, 0, floatCount).flip();
            GL15.glBufferSubData(target, 0L, tmp);
            return 0;
        }

        int regionBase = regionIndex * regionBytes;
        int globalByteOffset = ((regionBase + regionOffsetBytes + align - 1) / align) * align;
        if (globalByteOffset + bytes > regionBase + regionBytes) {
            advanceRegion();
            regionBase = regionIndex * regionBytes;
            globalByteOffset = ((regionBase + align - 1) / align) * align;
        }
        int floatOffset = globalByteOffset >>> 2;
        if (floatOffset + floatCount <= mappedFloats.capacity()) {
            mappedFloats.put(floatOffset, src, 0, floatCount);
        }
        regionOffsetBytes = (globalByteOffset - regionBase) + bytes;
        return globalByteOffset;
    }

    /**
     * Writes floats from a ready-to-read {@link FloatBuffer} into the persistent ring buffer and
     * returns the starting byte offset in the GL buffer.
     */
    public int writeFloatBuffer(FloatBuffer src, int alignBytes) {
        if (closed || src == null || !src.hasRemaining()) return 0;
        int floatCount = src.remaining();
        int bytes = floatCount * Float.BYTES;
        int align = Math.max(4, alignBytes);
        if (!persistent) {
            GL15.glBindBuffer(target, bufferId);
            GL15.glBufferSubData(target, 0L, src);
            return 0;
        }
        int regionBase = regionIndex * regionBytes;
        int globalByteOffset = ((regionBase + regionOffsetBytes + align - 1) / align) * align;
        if (globalByteOffset + bytes > regionBase + regionBytes) {
            advanceRegion();
            regionBase = regionIndex * regionBytes;
            globalByteOffset = ((regionBase + align - 1) / align) * align;
        }
        int floatOffset = globalByteOffset >>> 2;
        if (floatOffset + floatCount <= mappedFloats.capacity()) {
            mappedFloats.put(floatOffset, src, src.position(), floatCount);
        }
        regionOffsetBytes = (globalByteOffset - regionBase) + bytes;
        return globalByteOffset;
    }

    /** Places a GPU fence on the current region and rotates to the next free region (non-stalling). */
    public void advanceRegion() {
        if (!persistent || closed) return;
        if (regionFences[regionIndex] != 0L) {
            GL32.glDeleteSync(regionFences[regionIndex]);
        }
        regionFences[regionIndex] = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        regionIndex = (regionIndex + 1) % REGIONS;
        regionOffsetBytes = 0;
        long nextFence = regionFences[regionIndex];
        if (nextFence != 0L) {
            GL32.glClientWaitSync(nextFence, GL32.GL_SYNC_FLUSH_COMMANDS_BIT, 50_000_000L);
            GL32.glDeleteSync(nextFence);
            regionFences[regionIndex] = 0L;
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        for (int i = 0; i < REGIONS; i++) {
            if (regionFences[i] != 0L) {
                GL32.glDeleteSync(regionFences[i]);
                regionFences[i] = 0L;
            }
        }
        if (persistent) {
            GL15.glBindBuffer(target, bufferId);
            GL15.glUnmapBuffer(target);
            GL15.glBindBuffer(target, 0);
        }
        GL15.glDeleteBuffers(bufferId);
    }
}
