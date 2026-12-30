// SPDX-License-Identifier: MIT
package org.emu.ui.vulkan;

import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWVulkan;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSurfaceCapabilitiesKHR;
import org.lwjgl.vulkan.VkSurfaceFormatKHR;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;

import java.nio.IntBuffer;
import java.nio.LongBuffer;

/**
 * Optional dedicated GLFW Vulkan presentation surface + swapchain window:
 * <ul>
 *   <li>Presents Vulkan EFB/XFB/3DS images directly to the screen via {@code vkCmdBlitImage}
 *       and {@code vkQueuePresentKHR} — <strong>zero per-frame GPU-to-CPU readback</strong>;</li>
 *   <li>Uses a dedicated GLFW window ({@code GLFW_NO_API}) to avoid AWT/Swing X11/Wayland JAWT
 *       conflicts with {@code sun.java2d.opengl=true};</li>
 *   <li>Handles safe swapchain recreation on window resize, {@code VK_ERROR_OUT_OF_DATE_KHR},
 *       and {@code VK_SUBOPTIMAL_KHR} (gracefully skipping minimized {@code 0×0} frames).</li>
 * </ul>
 */
public final class VkSwapchainWindow implements AutoCloseable {
    private final VkContext ctx;
    private final long glfwWindow;
    private final long surface;
    private final boolean vsync;

    private long swapchain = VK10.VK_NULL_HANDLE;
    private long[] swapchainImages = new long[0];
    private int swapchainFormat = VK10.VK_FORMAT_B8G8R8A8_UNORM;
    private int swapchainWidth;
    private int swapchainHeight;
    private volatile boolean framebufferResized;

    private final long[] imageAvailableSemaphores;
    private long[] renderFinishedSemaphores = new long[0];
    private int syncCursor;
    private int recreations;
    private boolean closed;

    private VkSwapchainWindow(VkContext ctx, String title, int width, int height, boolean vsync) {
        this.ctx = ctx;
        this.vsync = vsync;
        GLFW.glfwDefaultWindowHints();
        GLFW.glfwWindowHint(GLFW.GLFW_CLIENT_API, GLFW.GLFW_NO_API);
        GLFW.glfwWindowHint(GLFW.GLFW_RESIZABLE, GLFW.GLFW_TRUE);
        long win = GLFW.glfwCreateWindow(Math.max(320, width), Math.max(240, height), title, 0L, 0L);
        if (win == 0L) {
            throw new IllegalStateException("glfwCreateWindow falhou para superfície Vulkan.");
        }
        this.glfwWindow = win;
        GLFW.glfwSetFramebufferSizeCallback(win, (w, fbW, fbH) -> framebufferResized = true);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer pSurf = stack.mallocLong(1);
            VkContext.check(GLFWVulkan.glfwCreateWindowSurface(ctx.instance(), win, null, pSurf),
                    "glfwCreateWindowSurface");
            this.surface = pSurf.get(0);

            IntBuffer supported = stack.mallocInt(1);
            VkContext.check(KHRSurface.vkGetPhysicalDeviceSurfaceSupportKHR(
                    ctx.physicalDevice(), ctx.graphicsQueueFamily(), surface, supported),
                    "vkGetPhysicalDeviceSurfaceSupportKHR");
            if (supported.get(0) == 0) {
                throw new IllegalStateException("Fila gráfica Vulkan não suporta apresentação nesta superfície.");
            }

            int slots = ctx.framesInFlight();
            this.imageAvailableSemaphores = new long[slots];
            VkSemaphoreCreateInfo si = VkSemaphoreCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO);
            LongBuffer pSem = stack.mallocLong(1);
            for (int i = 0; i < slots; i++) {
                VkContext.check(VK10.vkCreateSemaphore(ctx.device(), si, null, pSem), "vkCreateSemaphore(avail)");
                imageAvailableSemaphores[i] = pSem.get(0);
            }
        }
        recreateSwapchain();
    }

    public static VkSwapchainWindow tryCreate(VkContext ctx, String title, int width, int height, boolean vsync) {
        if (ctx == null || !ctx.isSwapchainExtensionEnabled() || java.awt.GraphicsEnvironment.isHeadless()) {
            return null;
        }
        try {
            return new VkSwapchainWindow(ctx, title, width, height, vsync);
        } catch (Throwable t) {
            return null;
        }
    }

    public int swapchainWidth() { return swapchainWidth; }
    public int swapchainHeight() { return swapchainHeight; }
    public int recreationCount() { return recreations; }
    public boolean shouldClose() { return closed || GLFW.glfwWindowShouldClose(glfwWindow); }

    /**
     * Blits {@code source} directly onto the next Vulkan swapchain image and presents it
     * without any GPU-to-CPU readback. Automatically handles resize/out-of-date swapchains.
     */
    public boolean presentImage(VkImageTarget source) {
        if (closed || source == null) return false;
        GLFW.glfwPollEvents();
        if (GLFW.glfwWindowShouldClose(glfwWindow)) {
            return false;
        }
        if (framebufferResized || swapchain == VK10.VK_NULL_HANDLE) {
            if (!recreateSwapchain()) {
                return false; // Minimized (0x0)
            }
        }

        int s = syncCursor;
        syncCursor = (syncCursor + 1) % imageAvailableSemaphores.length;
        long imgAvail = imageAvailableSemaphores[s];

        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer pImageIndex = stack.mallocInt(1);
            int acq = KHRSwapchain.vkAcquireNextImageKHR(
                    ctx.device(), swapchain, 2_000_000_000L, imgAvail, VK10.VK_NULL_HANDLE, pImageIndex);
            if (acq == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) {
                recreateSwapchain();
                return false;
            }
            if (VkContext.isFatalResult(acq)) {
                ctx.checkInstance(acq, "vkAcquireNextImageKHR");
            }
            if (acq != VK10.VK_SUCCESS && acq != KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                ctx.recordVulkanError(acq, "vkAcquireNextImageKHR");
                return false;
            }
            int imageIndex = pImageIndex.get(0);
            long dstImg = swapchainImages[imageIndex];
            long renderDone = renderFinishedSemaphores[imageIndex % renderFinishedSemaphores.length];

            VkCommandBuffer cmd = ctx.ensureRecording();
            source.transitionColor(cmd, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
            // Wait at TRANSFER stage (matching submitCurrentFrame pWaitDstStageMask) before transitioning acquired image
            transitionSwapchainAcquireToTransferDst(cmd, dstImg, stack);

            VkImageBlit.Buffer blit = VkImageBlit.calloc(1, stack);
            blit.srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            blit.srcOffsets(0).set(0, 0, 0);
            blit.srcOffsets(1).set(source.width(), source.height(), 1);
            blit.dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            blit.dstOffsets(0).set(0, 0, 0);
            blit.dstOffsets(1).set(swapchainWidth, swapchainHeight, 1);
            VK10.vkCmdBlitImage(cmd,
                    source.colorImage(), VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    dstImg, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    blit, VK10.VK_FILTER_LINEAR);

            VkImageTarget.transitionImage(cmd, dstImg, VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);

            ctx.submitCurrentFrame(imgAvail, renderDone, false);

            VkPresentInfoKHR pi = VkPresentInfoKHR.calloc(stack)
                    .sType(KHRSwapchain.VK_STRUCTURE_TYPE_PRESENT_INFO_KHR)
                    .pWaitSemaphores(stack.longs(renderDone))
                    .swapchainCount(1)
                    .pSwapchains(stack.longs(swapchain))
                    .pImageIndices(pImageIndex);
            int pres = KHRSwapchain.vkQueuePresentKHR(ctx.graphicsQueue(), pi);
            if (VkContext.isFatalResult(pres)) {
                ctx.checkInstance(pres, "vkQueuePresentKHR");
            }
            if (pres == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR || pres == KHRSwapchain.VK_SUBOPTIMAL_KHR || framebufferResized) {
                recreateSwapchain();
            }
            return true;
        }
    }

    /** Safely recreates the Vulkan swapchain on resize or out-of-date notifications. */
    public boolean recreateSwapchain() {
        if (closed) return false;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer pW = stack.mallocInt(1);
            IntBuffer pH = stack.mallocInt(1);
            GLFW.glfwGetFramebufferSize(glfwWindow, pW, pH);
            int w = pW.get(0);
            int h = pH.get(0);
            if (w <= 0 || h <= 0) {
                return false; // Window minimized
            }
            ctx.waitDeviceIdle();
            framebufferResized = false;

            VkSurfaceCapabilitiesKHR caps = VkSurfaceCapabilitiesKHR.malloc(stack);
            VkContext.check(KHRSurface.vkGetPhysicalDeviceSurfaceCapabilitiesKHR(
                    ctx.physicalDevice(), surface, caps), "vkGetPhysicalDeviceSurfaceCapabilitiesKHR");

            int extW = caps.currentExtent().width() != 0xFFFF_FFFF ? caps.currentExtent().width()
                    : Math.max(caps.minImageExtent().width(), Math.min(caps.maxImageExtent().width(), w));
            int extH = caps.currentExtent().height() != 0xFFFF_FFFF ? caps.currentExtent().height()
                    : Math.max(caps.minImageExtent().height(), Math.min(caps.maxImageExtent().height(), h));
            if (extW <= 0 || extH <= 0) return false;

            // Pick surface format
            IntBuffer fmtCount = stack.mallocInt(1);
            KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(ctx.physicalDevice(), surface, fmtCount, null);
            int chosenFmt = VK10.VK_FORMAT_B8G8R8A8_UNORM;
            int chosenSpace = KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR;
            if (fmtCount.get(0) > 0) {
                VkSurfaceFormatKHR.Buffer fmts = VkSurfaceFormatKHR.malloc(fmtCount.get(0), stack);
                KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(ctx.physicalDevice(), surface, fmtCount, fmts);
                chosenFmt = fmts.get(0).format();
                chosenSpace = fmts.get(0).colorSpace();
                for (int i = 0; i < fmts.capacity(); i++) {
                    int f = fmts.get(i).format();
                    if ((f == VK10.VK_FORMAT_B8G8R8A8_UNORM || f == VK10.VK_FORMAT_R8G8B8A8_UNORM)
                            && fmts.get(i).colorSpace() == KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) {
                        chosenFmt = f;
                        chosenSpace = fmts.get(i).colorSpace();
                        break;
                    }
                }
            }

            // Pick present mode: MAILBOX (low-latency tear-free) -> IMMEDIATE (if !vsync) -> FIFO
            int chosenMode = KHRSurface.VK_PRESENT_MODE_FIFO_KHR;
            IntBuffer pmCount = stack.mallocInt(1);
            KHRSurface.vkGetPhysicalDeviceSurfacePresentModesKHR(ctx.physicalDevice(), surface, pmCount, null);
            if (pmCount.get(0) > 0) {
                IntBuffer modes = stack.mallocInt(pmCount.get(0));
                KHRSurface.vkGetPhysicalDeviceSurfacePresentModesKHR(ctx.physicalDevice(), surface, pmCount, modes);
                for (int i = 0; i < modes.capacity(); i++) {
                    int m = modes.get(i);
                    if (m == KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR) {
                        chosenMode = m;
                        break;
                    }
                    if (!vsync && m == KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR) {
                        chosenMode = m;
                    }
                }
            }

            int imageCount = Math.max(caps.minImageCount(), ctx.framesInFlight() + 1);
            if (caps.maxImageCount() > 0 && imageCount > caps.maxImageCount()) {
                imageCount = caps.maxImageCount();
            }

            if ((caps.supportedUsageFlags() & VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT) == 0) {
                throw new IllegalStateException("Superfície Vulkan não suporta VK_IMAGE_USAGE_TRANSFER_DST_BIT.");
            }
            int compositeAlpha = KHRSurface.VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
            int supportedAlpha = caps.supportedCompositeAlpha();
            if ((supportedAlpha & compositeAlpha) == 0) {
                if ((supportedAlpha & KHRSurface.VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR) != 0) {
                    compositeAlpha = KHRSurface.VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR;
                } else if ((supportedAlpha & KHRSurface.VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR) != 0) {
                    compositeAlpha = KHRSurface.VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR;
                } else {
                    compositeAlpha = KHRSurface.VK_COMPOSITE_ALPHA_POST_MULTIPLIED_BIT_KHR;
                }
            }
            int usage = VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT;
            if ((caps.supportedUsageFlags() & VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT) != 0) {
                usage |= VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
            }

            long oldSwap = swapchain;
            VkSwapchainCreateInfoKHR sci = VkSwapchainCreateInfoKHR.calloc(stack)
                    .sType(KHRSwapchain.VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR)
                    .surface(surface)
                    .minImageCount(imageCount)
                    .imageFormat(chosenFmt)
                    .imageColorSpace(chosenSpace)
                    .imageArrayLayers(1)
                    .imageUsage(usage)
                    .imageSharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                    .preTransform(caps.currentTransform())
                    .compositeAlpha(compositeAlpha)
                    .presentMode(chosenMode)
                    .clipped(true)
                    .oldSwapchain(oldSwap);
            sci.imageExtent().set(extW, extH);

            LongBuffer pSwap = stack.mallocLong(1);
            VkContext.check(KHRSwapchain.vkCreateSwapchainKHR(ctx.device(), sci, null, pSwap), "vkCreateSwapchainKHR");
            swapchain = pSwap.get(0);
            swapchainFormat = chosenFmt;
            swapchainWidth = extW;
            swapchainHeight = extH;
            if (oldSwap != VK10.VK_NULL_HANDLE) {
                KHRSwapchain.vkDestroySwapchainKHR(ctx.device(), oldSwap, null);
            }

            IntBuffer imgCnt = stack.mallocInt(1);
            VkContext.check(KHRSwapchain.vkGetSwapchainImagesKHR(ctx.device(), swapchain, imgCnt, null),
                    "vkGetSwapchainImagesKHR");
            LongBuffer pImgs = stack.mallocLong(imgCnt.get(0));
            VkContext.check(KHRSwapchain.vkGetSwapchainImagesKHR(ctx.device(), swapchain, imgCnt, pImgs),
                    "vkGetSwapchainImagesKHR");
            swapchainImages = new long[imgCnt.get(0)];
            for (int i = 0; i < swapchainImages.length; i++) swapchainImages[i] = pImgs.get(i);
            // Per-swapchain-image render-finished semaphores avoid VUID-vkQueueSubmit-pSignalSemaphores-00067
            for (long sem : renderFinishedSemaphores) {
                if (sem != VK10.VK_NULL_HANDLE) VK10.vkDestroySemaphore(ctx.device(), sem, null);
            }
            renderFinishedSemaphores = new long[swapchainImages.length];
            VkSemaphoreCreateInfo si = VkSemaphoreCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO);
            LongBuffer pSem = stack.mallocLong(1);
            for (int i = 0; i < renderFinishedSemaphores.length; i++) {
                VkContext.check(VK10.vkCreateSemaphore(ctx.device(), si, null, pSem), "vkCreateSemaphore(done)");
                renderFinishedSemaphores[i] = pSem.get(0);
            }
            recreations++;
            return true;
        }
    }

    private static void transitionSwapchainAcquireToTransferDst(VkCommandBuffer cmd, long image, MemoryStack stack) {
        var bar = org.lwjgl.vulkan.VkImageMemoryBarrier.calloc(1, stack)
                .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                .srcAccessMask(0)
                .dstAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                .newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(image);
        bar.subresourceRange()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .baseMipLevel(0).levelCount(1)
                .baseArrayLayer(0).layerCount(1);
        VK10.vkCmdPipelineBarrier(cmd,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                0, null, null, bar);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (ctx.device() != null) {
            ctx.waitDeviceIdle();
            for (long sem : imageAvailableSemaphores) {
                if (sem != VK10.VK_NULL_HANDLE) VK10.vkDestroySemaphore(ctx.device(), sem, null);
            }
            for (long sem : renderFinishedSemaphores) {
                if (sem != VK10.VK_NULL_HANDLE) VK10.vkDestroySemaphore(ctx.device(), sem, null);
            }
            if (swapchain != VK10.VK_NULL_HANDLE) {
                KHRSwapchain.vkDestroySwapchainKHR(ctx.device(), swapchain, null);
                swapchain = VK10.VK_NULL_HANDLE;
            }
        }
        if (surface != VK10.VK_NULL_HANDLE && ctx.instance() != null) {
            KHRSurface.vkDestroySurfaceKHR(ctx.instance(), surface, null);
        }
        if (glfwWindow != 0L) {
            GLFW.glfwDestroyWindow(glfwWindow);
        }
    }
}
