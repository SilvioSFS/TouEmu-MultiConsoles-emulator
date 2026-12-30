// SPDX-License-Identifier: MIT
package org.emu.ui.vulkan;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCreateInfo;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;

/**
 * Per-frame-in-flight persistently mapped VMA staging/vertex/uniform ring buffer.
 * Eliminates per-draw buffer creation and {@code vkMapMemory}/{@code vkUnmapMemory} stalls
 * by partitioning a single mapped VMA buffer into {@code framesInFlight} disjoint regions.
 */
public final class VkStagingRing implements AutoCloseable {
    private final VkContext ctx;
    private final long buffer;
    private final long allocation;
    private final long mappedPtr;
    private final int regionSize;
    private final int framesInFlight;
    private final int[] regionCursor;
    private volatile boolean closed;

    public VkStagingRing(VkContext ctx, int bytesPerFrame, int usageFlags) {
        this.ctx = ctx;
        this.framesInFlight = ctx.framesInFlight();
        int align = (int) Math.max(256L, ctx.minUboAlignment());
        this.regionSize = ((bytesPerFrame + align - 1) / align) * align;
        long totalSize = (long) this.regionSize * this.framesInFlight;
        this.regionCursor = new int[this.framesInFlight];

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCreateInfo bufInfo = VkBufferCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                    .size(totalSize)
                    .usage(usageFlags)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo allocInfo = VmaAllocationCreateInfo.calloc(stack)
                    .usage(Vma.VMA_MEMORY_USAGE_CPU_TO_GPU)
                    .flags(Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT
                            | Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT);
            LongBuffer pBuf = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            VmaAllocationInfo outInfo = VmaAllocationInfo.calloc(stack);
            VkContext.check(Vma.vmaCreateBuffer(ctx.vmaAllocator(), bufInfo, allocInfo, pBuf, pAlloc, outInfo),
                    "vmaCreateBuffer(VkStagingRing)");
            this.buffer = pBuf.get(0);
            this.allocation = pAlloc.get(0);
            this.mappedPtr = outInfo.pMappedData();
            if (this.mappedPtr == 0L) {
                throw new IllegalStateException("VMA staging buffer não retornou ponteiro mapeado.");
            }
        }
    }

    public long buffer() { return buffer; }
    public int regionSize() { return regionSize; }

    public void resetSlot(int slot) {
        regionCursor[slot % framesInFlight] = 0;
    }

    /** Allocates {@code byteLen} aligned bytes inside the given frame slot, or -1 if exhausted. */
    public long allocate(int slot, int byteLen, int alignment) {
        int s = slot % framesInFlight;
        int align = Math.max(16, alignment);
        int cur = (regionCursor[s] + align - 1) & ~(align - 1);
        if (cur + byteLen > regionSize) {
            return -1L;
        }
        regionCursor[s] = cur + byteLen;
        return (long) s * regionSize + cur;
    }

    public long writeFloats(int slot, float[] src, int floatCount, int alignment) {
        int byteLen = floatCount * Float.BYTES;
        long offset = allocate(slot, byteLen, alignment);
        if (offset < 0L) return -1L;
        FloatBuffer fb = MemoryUtil.memFloatBuffer(mappedPtr + offset, floatCount);
        fb.put(src, 0, floatCount);
        return offset;
    }

    /** Zero-swizzle bulk upload of Java ARGB8888 (little-endian BGRA bytes) for {@code VK_FORMAT_B8G8R8A8_UNORM}. */
    public long writeArgbAsRgbaBytes(int slot, int[] argb, int pixelCount, int alignment) {
        int byteLen = pixelCount * Integer.BYTES;
        long offset = allocate(slot, byteLen, alignment);
        if (offset < 0L) return -1L;
        IntBuffer ib = MemoryUtil.memIntBuffer(mappedPtr + offset, pixelCount);
        ib.put(argb, 0, pixelCount);
        return offset;
    }

    public long writeBytes(int slot, byte[] src, int srcOff, int byteLen, int alignment) {
        long offset = allocate(slot, byteLen, alignment);
        if (offset < 0L) return -1L;
        ByteBuffer bb = MemoryUtil.memByteBuffer(mappedPtr + offset, byteLen);
        bb.put(src, srcOff, byteLen);
        return offset;
    }

    public long writeInts(int slot, int[] src, int intCount, int alignment) {
        int byteLen = intCount * Integer.BYTES;
        long offset = allocate(slot, byteLen, alignment);
        if (offset < 0L) return -1L;
        IntBuffer ib = MemoryUtil.memIntBuffer(mappedPtr + offset, intCount);
        ib.put(src, 0, intCount);
        return offset;
    }

    public long mappedAddress(long offset) {
        return mappedPtr + offset;
    }

    public void flushSlot(int slot) {
        if (!closed && allocation != 0L) {
            Vma.vmaFlushAllocation(ctx.vmaAllocator(), allocation, (long) (slot % framesInFlight) * regionSize, regionSize);
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (buffer != VK10.VK_NULL_HANDLE && ctx.vmaAllocator() != 0L) {
            Vma.vmaDestroyBuffer(ctx.vmaAllocator(), buffer, allocation);
        }
    }
}
