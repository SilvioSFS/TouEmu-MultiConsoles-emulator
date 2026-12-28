package org.example.touemu.ui.vulkan;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkSamplerCreateInfo;

import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * VMA-backed Vulkan 2D texture cache with deferred destruction (safe for 2–3 frames in flight),
 * asynchronous staging uploads via {@link VkStagingRing}, reusable {@code VkSampler} pool by
 * {@code (linear, wrapS, wrapT)}, and a built-in 1×1 white dummy texture for unbound slots.
 */
public final class VkTextureCache implements AutoCloseable {
    public static final class TexEntry {
        public final long key;
        public final int width;
        public final int height;
        public long contentHash;
        public final long image;
        public final long alloc;
        public final long view;

        TexEntry(long key, int width, int height, long contentHash, long image, long alloc, long view) {
            this.key = key;
            this.width = width;
            this.height = height;
            this.contentHash = contentHash;
            this.image = image;
            this.alloc = alloc;
            this.view = view;
        }
    }

    private final VkContext ctx;
    private final int maxEntries;
    private final LinkedHashMap<Long, TexEntry> lru;
    private final Map<Integer, Long> samplers = new HashMap<>();
    private final List<TexEntry>[] retireQueues;
    private final TexEntry dummyWhite;
    private long hits;
    private long misses;
    private boolean closed;

    @SuppressWarnings("unchecked")
    public VkTextureCache(VkContext ctx, int maxEntries, VkStagingRing staging) {
        this.ctx = ctx;
        this.maxEntries = Math.max(32, maxEntries);
        int slots = ctx.framesInFlight();
        this.retireQueues = new List[slots];
        for (int i = 0; i < slots; i++) this.retireQueues[i] = new ArrayList<>();
        this.lru = new LinkedHashMap<>(Math.min(256, this.maxEntries), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, TexEntry> eldest) {
                if (size() > VkTextureCache.this.maxEntries) {
                    retireLater(eldest.getValue());
                    return true;
                }
                return false;
            }
        };
        this.dummyWhite = createAndUpload(-1L, 1, 1, 1L, new int[]{0xFFFF_FFFF}, staging);
    }

    public TexEntry dummyWhite() { return dummyWhite; }
    public long hits() { return hits; }
    public long misses() { return misses; }
    public int size() { return lru.size(); }

    /** Reclaims textures retired on {@code frameSlot} after that slot's fence has completed. */
    public void collectRetired(int frameSlot) {
        List<TexEntry> q = retireQueues[frameSlot % retireQueues.length];
        if (q.isEmpty()) return;
        for (TexEntry e : q) {
            destroyEntry(e);
        }
        q.clear();
    }

    private void retireLater(TexEntry e) {
        if (e == null || e == dummyWhite) return;
        retireQueues[ctx.currentFrameSlot() % retireQueues.length].add(e);
    }

    public TexEntry getIfPresent(long key, int width, int height, long contentHash) {
        TexEntry e = lru.get(key);
        if (e != null && e.width == width && e.height == height && e.contentHash == contentHash) {
            hits++;
            return e;
        }
        return null;
    }

    /** Uploads or updates a cached 2D texture asynchronously via {@code staging}. */
    public TexEntry getOrUpload(long key, int width, int height, long contentHash, int[] argb, VkStagingRing staging) {
        TexEntry existing = lru.get(key);
        if (existing != null && existing.width == width && existing.height == height && existing.contentHash == contentHash) {
            hits++;
            return existing;
        }
        misses++;
        long t0 = System.nanoTime();
        // Fast path: reuse existing VkImage + VkImageView in-place when dimensions match (eliminates VMA churn on dynamic textures!)
        if (existing != null && existing.width == width && existing.height == height) {
            if (uploadIntoExisting(existing, argb, staging)) {
                existing.contentHash = contentHash;
                ctx.recordTextureUploadNanos(System.nanoTime() - t0);
                return existing;
            }
        }
        if (existing != null) {
            lru.remove(key);
            retireLater(existing);
        }
        TexEntry created = createAndUpload(key, width, height, contentHash, argb, staging);
        if (created != null) {
            lru.put(key, created);
        }
        ctx.recordTextureUploadNanos(System.nanoTime() - t0);
        return created != null ? created : dummyWhite;
    }

    private boolean uploadIntoExisting(TexEntry entry, int[] argb, VkStagingRing staging) {
        int pixels = entry.width * entry.height;
        if (argb == null || argb.length < pixels) return false;
        int slot = ctx.currentFrameSlot();
        long stagingOff = staging.writeArgbAsRgbaBytes(slot, argb, pixels, 16);
        if (stagingOff < 0L) {
            ctx.submitCurrentFrame(true);
            staging.resetSlot(ctx.currentFrameSlot());
            slot = ctx.currentFrameSlot();
            stagingOff = staging.writeArgbAsRgbaBytes(slot, argb, pixels, 16);
            if (stagingOff < 0L) return false;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkCommandBuffer cmd = ctx.ensureRecording();
            VkImageTarget.transitionImage(cmd, entry.image, VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                    VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack)
                    .bufferOffset(stagingOff)
                    .bufferRowLength(0)
                    .bufferImageHeight(0);
            region.imageSubresource()
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.imageOffset().set(0, 0, 0);
            region.imageExtent().set(entry.width, entry.height, 1);
            VK10.vkCmdCopyBufferToImage(cmd, staging.buffer(), entry.image,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
            VkImageTarget.transitionImage(cmd, entry.image, VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }
        return true;
    }

    private TexEntry createAndUpload(long key, int width, int height, long contentHash, int[] argb, VkStagingRing staging) {
        int w = Math.max(1, width);
        int h = Math.max(1, height);
        int pixels = w * h;
        if (argb == null || argb.length < pixels) return null;

        int slot = ctx.currentFrameSlot();
        long stagingOff = staging.writeArgbAsRgbaBytes(slot, argb, pixels, 16);
        if (stagingOff < 0L) {
            ctx.submitCurrentFrame(true);
            staging.resetSlot(ctx.currentFrameSlot());
            slot = ctx.currentFrameSlot();
            stagingOff = staging.writeArgbAsRgbaBytes(slot, argb, pixels, 16);
            if (stagingOff < 0L) return null;
        }

        long image, alloc, view;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageCreateInfo ci = VkImageCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                    .imageType(VK10.VK_IMAGE_TYPE_2D)
                    .format(VkImageTarget.COLOR_FORMAT)
                    .mipLevels(1)
                    .arrayLayers(1)
                    .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                    .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                    .usage(VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                    .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
            ci.extent().set(w, h, 1);

            VmaAllocationCreateInfo ai = VmaAllocationCreateInfo.calloc(stack)
                    .usage(Vma.VMA_MEMORY_USAGE_GPU_ONLY);
            LongBuffer pImg = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            VkContext.check(Vma.vmaCreateImage(ctx.vmaAllocator(), ci, ai, pImg, pAlloc, null),
                    "vmaCreateImage(tex)");
            image = pImg.get(0);
            alloc = pAlloc.get(0);

            VkImageViewCreateInfo vi = VkImageViewCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                    .image(image)
                    .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
                    .format(VkImageTarget.COLOR_FORMAT);
            vi.subresourceRange()
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0).levelCount(1)
                    .baseArrayLayer(0).layerCount(1);
            LongBuffer pView = stack.mallocLong(1);
            VkContext.check(VK10.vkCreateImageView(ctx.device(), vi, null, pView), "vkCreateImageView(tex)");
            view = pView.get(0);

            VkCommandBuffer cmd = ctx.ensureRecording();
            VkImageTarget.transitionImage(cmd, image, VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack)
                    .bufferOffset(stagingOff)
                    .bufferRowLength(0)
                    .bufferImageHeight(0);
            region.imageSubresource()
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.imageOffset().set(0, 0, 0);
            region.imageExtent().set(w, h, 1);
            VK10.vkCmdCopyBufferToImage(cmd, staging.buffer(), image,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
            VkImageTarget.transitionImage(cmd, image, VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }
        return new TexEntry(key, w, h, contentHash, image, alloc, view);
    }

    /**
     * Returns a cached {@code VkSampler} for {@code (linear, wrapS, wrapT)}.
     * Wrap codes: {@code 0 = CLAMP_TO_EDGE}, {@code 1 = REPEAT}, {@code 2 = MIRRORED_REPEAT}.
     */
    public long sampler(boolean linear, int wrapS, int wrapT) {
        int key = (linear ? 1 : 0) | ((wrapS & 3) << 1) | ((wrapT & 3) << 3);
        Long existing = samplers.get(key);
        if (existing != null) return existing;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            int filter = linear ? VK10.VK_FILTER_LINEAR : VK10.VK_FILTER_NEAREST;
            VkSamplerCreateInfo si = VkSamplerCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                    .magFilter(filter)
                    .minFilter(filter)
                    .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(mapAddressMode(wrapS))
                    .addressModeV(mapAddressMode(wrapT))
                    .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .maxLod(0.0f);
            LongBuffer pSamp = stack.mallocLong(1);
            VkContext.check(VK10.vkCreateSampler(ctx.device(), si, null, pSamp), "vkCreateSampler");
            long h = pSamp.get(0);
            samplers.put(key, h);
            return h;
        }
    }

    private static int mapAddressMode(int wrap) {
        return switch (wrap & 3) {
            case 1 -> VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT;
            case 2 -> VK10.VK_SAMPLER_ADDRESS_MODE_MIRRORED_REPEAT;
            default -> VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        };
    }

    public void clearAllDeferred() {
        for (TexEntry e : lru.values()) {
            retireLater(e);
        }
        lru.clear();
    }

    private void destroyEntry(TexEntry e) {
        if (e == null || ctx.device() == null) return;
        if (e.view != VK10.VK_NULL_HANDLE) VK10.vkDestroyImageView(ctx.device(), e.view, null);
        if (e.image != VK10.VK_NULL_HANDLE && ctx.vmaAllocator() != 0L) {
            Vma.vmaDestroyImage(ctx.vmaAllocator(), e.image, e.alloc);
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (ctx.device() == null) return;
        for (TexEntry e : lru.values()) destroyEntry(e);
        lru.clear();
        for (List<TexEntry> q : retireQueues) {
            for (TexEntry e : q) destroyEntry(e);
            q.clear();
        }
        destroyEntry(dummyWhite);
        for (Long s : samplers.values()) {
            if (s != VK10.VK_NULL_HANDLE) VK10.vkDestroySampler(ctx.device(), s, null);
        }
        samplers.clear();
    }
}
