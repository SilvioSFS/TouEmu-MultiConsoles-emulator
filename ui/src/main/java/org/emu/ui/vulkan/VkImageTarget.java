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
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkClearColorValue;
import org.lwjgl.vulkan.VkClearDepthStencilValue;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkFramebufferCreateInfo;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkImageViewCreateInfo;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

/**
 * VMA-backed Vulkan offscreen render target (EFB, XFB, or 3DS color/depth surface).
 * Supports GPU-to-GPU {@code vkCmdBlitImage} copies, layout tracking, and an asynchronous
 * {@code framesInFlight}-slot {@code GPU_TO_CPU} mapped readback ring so CPU readbacks
 * avoid blocking when presenting through Swing or headless benchmarks.
 */
public final class VkImageTarget implements AutoCloseable {
    // Little-endian BGRA bytes match Java int[] ARGB8888 directly -> zero-swizzle bulk memcpy!
    public static final int COLOR_FORMAT = VK10.VK_FORMAT_B8G8R8A8_UNORM;

    private final VkContext ctx;
    private final int width;
    private final int height;
    private final boolean withDepth;

    private final long colorImage;
    private final long colorAlloc;
    private final long colorView;
    private int colorLayout = VK10.VK_IMAGE_LAYOUT_UNDEFINED;

    private final long depthImage;
    private final long depthAlloc;
    private final long depthView;
    private int depthLayout = VK10.VK_IMAGE_LAYOUT_UNDEFINED;

    private long framebuffer;
    private long colorOnlyFramebuffer;

    // Async GPU -> CPU readback ring (lazily created only if CPU readback is ever requested)
    private long[] readbackBuffers;
    private long[] readbackAllocs;
    private long[] readbackMapped;
    private boolean[] readbackReady;
    private boolean closed;

    public VkImageTarget(VkContext ctx, int width, int height, boolean withDepth, long renderPass) {
        this.ctx = ctx;
        this.width = Math.max(1, width);
        this.height = Math.max(1, height);
        this.withDepth = withDepth;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageCreateInfo ci = VkImageCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                    .imageType(VK10.VK_IMAGE_TYPE_2D)
                    .format(COLOR_FORMAT)
                    .mipLevels(1)
                    .arrayLayers(1)
                    .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                    .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                    .usage(VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                            | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                            | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT
                            | VK10.VK_IMAGE_USAGE_SAMPLED_BIT)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                    .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
            ci.extent().set(this.width, this.height, 1);

            VmaAllocationCreateInfo ai = VmaAllocationCreateInfo.calloc(stack)
                    .usage(Vma.VMA_MEMORY_USAGE_GPU_ONLY);
            LongBuffer pImg = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            VkContext.check(Vma.vmaCreateImage(ctx.vmaAllocator(), ci, ai, pImg, pAlloc, null),
                    "vmaCreateImage(color)");
            this.colorImage = pImg.get(0);
            this.colorAlloc = pAlloc.get(0);

            VkImageViewCreateInfo cvi = VkImageViewCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                    .image(colorImage)
                    .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
                    .format(COLOR_FORMAT);
            cvi.subresourceRange()
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0).levelCount(1)
                    .baseArrayLayer(0).layerCount(1);
            LongBuffer pView = stack.mallocLong(1);
            VkContext.check(VK10.vkCreateImageView(ctx.device(), cvi, null, pView), "vkCreateImageView(color)");
            this.colorView = pView.get(0);

            if (withDepth) {
                VkImageCreateInfo di = VkImageCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                        .imageType(VK10.VK_IMAGE_TYPE_2D)
                        .format(ctx.depthFormat())
                        .mipLevels(1)
                        .arrayLayers(1)
                        .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                        .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                        .usage(VK10.VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT
                                | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT)
                        .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                        .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
                di.extent().set(this.width, this.height, 1);
                VkContext.check(Vma.vmaCreateImage(ctx.vmaAllocator(), di, ai, pImg, pAlloc, null),
                        "vmaCreateImage(depth)");
                this.depthImage = pImg.get(0);
                this.depthAlloc = pAlloc.get(0);

                int depthAspect = ctx.depthFormat() == VK10.VK_FORMAT_D24_UNORM_S8_UINT
                        ? (VK10.VK_IMAGE_ASPECT_DEPTH_BIT | VK10.VK_IMAGE_ASPECT_STENCIL_BIT)
                        : VK10.VK_IMAGE_ASPECT_DEPTH_BIT;
                VkImageViewCreateInfo dvi = VkImageViewCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                        .image(depthImage)
                        .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
                        .format(ctx.depthFormat());
                dvi.subresourceRange()
                        .aspectMask(depthAspect)
                        .baseMipLevel(0).levelCount(1)
                        .baseArrayLayer(0).layerCount(1);
                VkContext.check(VK10.vkCreateImageView(ctx.device(), dvi, null, pView), "vkCreateImageView(depth)");
                this.depthView = pView.get(0);
            } else {
                this.depthImage = VK10.VK_NULL_HANDLE;
                this.depthAlloc = 0L;
                this.depthView = VK10.VK_NULL_HANDLE;
            }

            if (renderPass != VK10.VK_NULL_HANDLE) {
                LongBuffer atts = withDepth ? stack.longs(colorView, depthView) : stack.longs(colorView);
                VkFramebufferCreateInfo fbi = VkFramebufferCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO)
                        .renderPass(renderPass)
                        .pAttachments(atts)
                        .width(this.width)
                        .height(this.height)
                        .layers(1);
                LongBuffer pFb = stack.mallocLong(1);
                VkContext.check(VK10.vkCreateFramebuffer(ctx.device(), fbi, null, pFb), "vkCreateFramebuffer");
                this.framebuffer = pFb.get(0);
            }
        }
    }

    public int width() { return width; }
    public int height() { return height; }
    public long colorImage() { return colorImage; }
    public long colorView() { return colorView; }
    public long framebuffer() { return framebuffer; }

    /** Returns a 1-attachment color-only framebuffer compatible with {@code colorOnlyRenderPass}. */
    public long colorOnlyFramebuffer(long colorOnlyRenderPass) {
        if (!withDepth && framebuffer != VK10.VK_NULL_HANDLE) return framebuffer;
        if (colorOnlyFramebuffer != VK10.VK_NULL_HANDLE) return colorOnlyFramebuffer;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkFramebufferCreateInfo fbi = VkFramebufferCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO)
                    .renderPass(colorOnlyRenderPass)
                    .pAttachments(stack.longs(colorView))
                    .width(this.width)
                    .height(this.height)
                    .layers(1);
            LongBuffer pFb = stack.mallocLong(1);
            VkContext.check(VK10.vkCreateFramebuffer(ctx.device(), fbi, null, pFb), "vkCreateFramebuffer(colorOnly)");
            colorOnlyFramebuffer = pFb.get(0);
            return colorOnlyFramebuffer;
        }
    }
    public int colorLayout() { return colorLayout; }
    public void assumeColorLayout(int layout) { this.colorLayout = layout; }
    public void assumeDepthLayout(int layout) { this.depthLayout = layout; }

    public void transitionColor(VkCommandBuffer cmd, int newLayout) {
        if (colorLayout == newLayout) return;
        transitionImage(cmd, colorImage, VK10.VK_IMAGE_ASPECT_COLOR_BIT, colorLayout, newLayout);
        colorLayout = newLayout;
    }

    public void transitionDepth(VkCommandBuffer cmd, int newLayout) {
        if (!withDepth || depthLayout == newLayout) return;
        int aspect = VK10.VK_IMAGE_ASPECT_DEPTH_BIT;
        if (ctx.depthFormat() == VK10.VK_FORMAT_D24_UNORM_S8_UINT) {
            aspect |= VK10.VK_IMAGE_ASPECT_STENCIL_BIT;
        }
        transitionImage(cmd, depthImage, aspect, depthLayout, newLayout);
        depthLayout = newLayout;
    }

    public static void transitionImage(VkCommandBuffer cmd, long image, int aspectMask, int oldLayout, int newLayout) {
        transitionImage(cmd, image, aspectMask, oldLayout, newLayout, 1);
    }

    public static void transitionImage(VkCommandBuffer cmd, long image, int aspectMask, int oldLayout, int newLayout,
                                       int mipLevels) {
        if (oldLayout == newLayout) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            int srcStage, dstStage, srcAccess, dstAccess;
            switch (oldLayout) {
                case VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL -> {
                    srcStage = VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
                    srcAccess = VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
                }
                case VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL -> {
                    srcStage = VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                            | VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
                    srcAccess = VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
                }
                case VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL -> {
                    srcStage = VK10.VK_PIPELINE_STAGE_TRANSFER_BIT;
                    srcAccess = VK10.VK_ACCESS_TRANSFER_READ_BIT;
                }
                case VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL -> {
                    srcStage = VK10.VK_PIPELINE_STAGE_TRANSFER_BIT;
                    srcAccess = VK10.VK_ACCESS_TRANSFER_WRITE_BIT;
                }
                case VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL -> {
                    srcStage = VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
                    srcAccess = VK10.VK_ACCESS_SHADER_READ_BIT;
                }
                default -> {
                    srcStage = VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
                    srcAccess = 0;
                }
            }
            switch (newLayout) {
                case VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL -> {
                    dstStage = VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
                    dstAccess = VK10.VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
                }
                case VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL -> {
                    dstStage = VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                            | VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
                    dstAccess = VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
                            | VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
                }
                case VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL -> {
                    dstStage = VK10.VK_PIPELINE_STAGE_TRANSFER_BIT;
                    dstAccess = VK10.VK_ACCESS_TRANSFER_READ_BIT;
                }
                case VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL -> {
                    dstStage = VK10.VK_PIPELINE_STAGE_TRANSFER_BIT;
                    dstAccess = VK10.VK_ACCESS_TRANSFER_WRITE_BIT;
                }
                case VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL -> {
                    dstStage = VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
                    dstAccess = VK10.VK_ACCESS_SHADER_READ_BIT;
                }
                default -> {
                    dstStage = VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT;
                    dstAccess = 0;
                }
            }
            VkImageMemoryBarrier.Buffer bar = VkImageMemoryBarrier.calloc(1, stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                    .srcAccessMask(srcAccess)
                    .dstAccessMask(dstAccess)
                    .oldLayout(oldLayout)
                    .newLayout(newLayout)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(image);
            bar.subresourceRange()
                    .aspectMask(aspectMask)
                    .baseMipLevel(0).levelCount(Math.max(1, mipLevels))
                    .baseArrayLayer(0).layerCount(1);
            VK10.vkCmdPipelineBarrier(cmd, srcStage, dstStage, 0, null, null, bar);
        }
    }

    public void clear(VkCommandBuffer cmd, int argb, float depthValue) {
        clear(cmd, argb, depthValue, withDepth);
    }

    public void clear(VkCommandBuffer cmd, int argb, float depthValue, boolean clearDepth) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (colorLayout == VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL) {
                transferWriteBarrier(cmd, colorImage, VK10.VK_IMAGE_ASPECT_COLOR_BIT);
            } else {
                transitionColor(cmd, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            }
            VkClearColorValue cc = VkClearColorValue.calloc(stack);
            cc.float32(0, ((argb >>> 16) & 0xFF) / 255f);
            cc.float32(1, ((argb >>> 8) & 0xFF) / 255f);
            cc.float32(2, (argb & 0xFF) / 255f);
            cc.float32(3, ((argb >>> 24) & 0xFF) / 255f);
            VkImageSubresourceRange cr = VkImageSubresourceRange.calloc(stack)
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0).levelCount(1)
                    .baseArrayLayer(0).layerCount(1);
            VK10.vkCmdClearColorImage(cmd, colorImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, cc, cr);

            if (withDepth && clearDepth) {
                int aspect = VK10.VK_IMAGE_ASPECT_DEPTH_BIT;
                if (ctx.depthFormat() == VK10.VK_FORMAT_D24_UNORM_S8_UINT) {
                    aspect |= VK10.VK_IMAGE_ASPECT_STENCIL_BIT;
                }
                if (depthLayout == VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL) {
                    transferWriteBarrier(cmd, depthImage, aspect);
                } else {
                    transitionDepth(cmd, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
                }
                VkClearDepthStencilValue cd = VkClearDepthStencilValue.calloc(stack)
                        .depth(depthValue).stencil(0);
                VkImageSubresourceRange dr = VkImageSubresourceRange.calloc(stack)
                        .aspectMask(aspect)
                        .baseMipLevel(0).levelCount(1)
                        .baseArrayLayer(0).layerCount(1);
                VK10.vkCmdClearDepthStencilImage(cmd, depthImage,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, cd, dr);
            }
        }
    }

    private static void transferWriteBarrier(VkCommandBuffer cmd, long image, int aspectMask) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageMemoryBarrier.Buffer bar = VkImageMemoryBarrier.calloc(1, stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                    .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(image);
            bar.subresourceRange()
                    .aspectMask(aspectMask)
                    .baseMipLevel(0).levelCount(1)
                    .baseArrayLayer(0).layerCount(1);
            VK10.vkCmdPipelineBarrier(cmd,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0, null, null, bar);
        }
    }

    /** GPU-to-GPU blit from this target into {@code dst} (supports scaling and optional Y-flip). */
    public void blitTo(VkCommandBuffer cmd, VkImageTarget dst,
                       int sx0, int sy0, int sx1, int sy1,
                       int dx0, int dy0, int dx1, int dy1, boolean linear) {
        transitionColor(cmd, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
        if (dst.colorLayout == VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL) {
            transferWriteBarrier(cmd, dst.colorImage, VK10.VK_IMAGE_ASPECT_COLOR_BIT);
        } else {
            dst.transitionColor(cmd, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageBlit.Buffer blit = VkImageBlit.calloc(1, stack);
            blit.srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            blit.srcOffsets(0).set(sx0, sy0, 0);
            blit.srcOffsets(1).set(sx1, sy1, 1);
            blit.dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            blit.dstOffsets(0).set(dx0, dy0, 0);
            blit.dstOffsets(1).set(dx1, dy1, 1);
            VK10.vkCmdBlitImage(cmd,
                    colorImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    dst.colorImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    blit, linear ? VK10.VK_FILTER_LINEAR : VK10.VK_FILTER_NEAREST);
        }
    }

    private void ensureReadbackRing() {
        if (readbackBuffers != null) return;
        int slots = ctx.framesInFlight();
        long byteSize = (long) width * height * 4L;
        readbackBuffers = new long[slots];
        readbackAllocs = new long[slots];
        readbackMapped = new long[slots];
        readbackReady = new boolean[slots];
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCreateInfo bi = VkBufferCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                    .size(byteSize)
                    .usage(VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo ai = VmaAllocationCreateInfo.calloc(stack)
                    .usage(Vma.VMA_MEMORY_USAGE_GPU_TO_CPU)
                    .flags(Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT
                            | Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT);
            LongBuffer pBuf = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            VmaAllocationInfo out = VmaAllocationInfo.calloc(stack);
            for (int i = 0; i < slots; i++) {
                VkContext.check(Vma.vmaCreateBuffer(ctx.vmaAllocator(), bi, ai, pBuf, pAlloc, out),
                        "vmaCreateBuffer(readback)");
                readbackBuffers[i] = pBuf.get(0);
                readbackAllocs[i] = pAlloc.get(0);
                readbackMapped[i] = out.pMappedData();
            }
        }
    }

    /**
     * Records an asynchronous {@code vkCmdCopyImageToBuffer} into the ring slot for the current frame.
     * When {@code syncRead} is false and a previous slot already completed, reads that slot without
     * stalling the current GPU submission; otherwise waits for this submission and reads immediately.
     */
    public void copyToArgb(int[] dstArgb, int dstW, int dstH, boolean syncRead) {
        long t0 = System.nanoTime();
        ensureReadbackRing();
        int slots = readbackBuffers.length;
        int writeSlot = ctx.currentFrameSlot() % slots;

        VkCommandBuffer cmd = ctx.ensureRecording();
        transitionColor(cmd, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack)
                    .bufferOffset(0L)
                    .bufferRowLength(0)
                    .bufferImageHeight(0);
            region.imageSubresource()
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.imageOffset().set(0, 0, 0);
            region.imageExtent().set(width, height, 1);
            VK10.vkCmdCopyImageToBuffer(cmd, colorImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    readbackBuffers[writeSlot], region);
        }

        int readSlot;
        if (syncRead || !readbackReady[(writeSlot + 1) % slots]) {
            int submitted = ctx.submitCurrentFrame(true);
            readbackReady[writeSlot] = true;
            readSlot = writeSlot;
            ctx.waitSlotFence(submitted);
        } else {
            ctx.submitCurrentFrame(false);
            readbackReady[writeSlot] = true;
            readSlot = (writeSlot + 1) % slots;
            ctx.waitSlotFence(readSlot);
        }

        Vma.vmaInvalidateAllocation(ctx.vmaAllocator(), readbackAllocs[readSlot], 0L, VK10.VK_WHOLE_SIZE);
        java.nio.IntBuffer src = MemoryUtil.memIntBuffer(readbackMapped[readSlot], width * height);
        if (dstW == width && dstH == height) {
            int count = Math.min(dstArgb.length, width * height);
            src.get(dstArgb, 0, count);
        } else {
            for (int y = 0; y < dstH; y++) {
                int sy = (y * height) / dstH;
                int rowOff = sy * width;
                int dstRow = y * dstW;
                for (int x = 0; x < dstW; x++) {
                    int sx = (x * width) / dstW;
                    dstArgb[dstRow + x] = src.get(rowOff + sx);
                }
            }
        }
        ctx.recordReadbackNanos(System.nanoTime() - t0);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (ctx.device() == null) return;
        if (colorOnlyFramebuffer != VK10.VK_NULL_HANDLE) {
            VK10.vkDestroyFramebuffer(ctx.device(), colorOnlyFramebuffer, null);
            colorOnlyFramebuffer = VK10.VK_NULL_HANDLE;
        }
        if (framebuffer != VK10.VK_NULL_HANDLE) {
            VK10.vkDestroyFramebuffer(ctx.device(), framebuffer, null);
            framebuffer = VK10.VK_NULL_HANDLE;
        }
        if (readbackBuffers != null && ctx.vmaAllocator() != 0L) {
            for (int i = 0; i < readbackBuffers.length; i++) {
                if (readbackBuffers[i] != VK10.VK_NULL_HANDLE) {
                    Vma.vmaDestroyBuffer(ctx.vmaAllocator(), readbackBuffers[i], readbackAllocs[i]);
                }
            }
            readbackBuffers = null;
        }
        if (colorView != VK10.VK_NULL_HANDLE) VK10.vkDestroyImageView(ctx.device(), colorView, null);
        if (colorImage != VK10.VK_NULL_HANDLE && ctx.vmaAllocator() != 0L) {
            Vma.vmaDestroyImage(ctx.vmaAllocator(), colorImage, colorAlloc);
        }
        if (depthView != VK10.VK_NULL_HANDLE) VK10.vkDestroyImageView(ctx.device(), depthView, null);
        if (depthImage != VK10.VK_NULL_HANDLE && ctx.vmaAllocator() != 0L) {
            Vma.vmaDestroyImage(ctx.vmaAllocator(), depthImage, depthAlloc);
        }
    }
}
