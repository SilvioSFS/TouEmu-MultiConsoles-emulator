// SPDX-License-Identifier: MIT
package org.emu.ui.vulkan;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkPipelineCacheCreateInfo;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages Vulkan {@code VkPipelineCache} persistence on disk
 * ({@code ~/.emulador/shader-cache/vk-pipelines/}) plus an in-memory map of compiled
 * {@code VkPipeline} handles keyed by console state, minimizing shader/pipeline creation stutter.
 */
public final class VkPipelineCacheStore implements AutoCloseable {
    private final VkContext ctx;
    private final Path cacheFile;
    private final long pipelineCache;
    private final ConcurrentHashMap<String, Long> pipelines = new ConcurrentHashMap<>();
    private final boolean loadedFromDisk;
    private volatile boolean closed;

    public VkPipelineCacheStore(VkContext ctx, String consoleId) {
        this(ctx, consoleId, defaultCacheDir());
    }

    public VkPipelineCacheStore(VkContext ctx, String consoleId, Path cacheDir) {
        this.ctx = ctx;
        try {
            Files.createDirectories(cacheDir);
        } catch (IOException ignored) { }
        String fileName = String.format("%04x_%04x_%s.vkcache", ctx.vendorId(), ctx.deviceId(), consoleId);
        this.cacheFile = cacheDir.resolve(fileName);

        byte[] initialBytes = null;
        if (Files.isRegularFile(cacheFile)) {
            try {
                byte[] raw = Files.readAllBytes(cacheFile);
                if (raw.length >= 32) {
                    initialBytes = raw;
                }
            } catch (IOException ignored) { }
        }
        this.loadedFromDisk = initialBytes != null;

        ByteBuffer initBuf = initialBytes != null ? MemoryUtil.memAlloc(initialBytes.length) : null;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPipelineCacheCreateInfo info = VkPipelineCacheCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO);
            if (initBuf != null) {
                initBuf.put(initialBytes).flip();
                info.pInitialData(initBuf);
            }
            LongBuffer pCache = stack.mallocLong(1);
            int res = VK10.vkCreatePipelineCache(ctx.device(), info, null, pCache);
            if (res != VK10.VK_SUCCESS) {
                // Retry empty cache if driver rejected stale binary header
                info.pInitialData(null);
                VkContext.check(VK10.vkCreatePipelineCache(ctx.device(), info, null, pCache), "vkCreatePipelineCache");
            }
            this.pipelineCache = pCache.get(0);
        } finally {
            if (initBuf != null) MemoryUtil.memFree(initBuf);
        }
    }

    public static Path defaultCacheDir() {
        return Path.of(System.getProperty("user.home", "."), ".emulador", "shader-cache", "vk-pipelines");
    }

    public long handle() { return pipelineCache; }
    public boolean loadedFromDisk() { return loadedFromDisk; }
    public int pipelineCount() { return pipelines.size(); }

    public long getPipeline(String key) {
        Long h = pipelines.get(key);
        return h != null ? h : VK10.VK_NULL_HANDLE;
    }

    public void putPipeline(String key, long pipeline) {
        if (pipeline == VK10.VK_NULL_HANDLE) return;
        Long prev = pipelines.put(key, pipeline);
        if (prev != null && prev != VK10.VK_NULL_HANDLE && prev != pipeline) {
            VK10.vkDestroyPipeline(ctx.device(), prev, null);
        }
    }

    public void saveToDisk() {
        if (closed || pipelineCache == VK10.VK_NULL_HANDLE || ctx.device() == null) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer pSize = stack.mallocPointer(1);
            if (VK10.vkGetPipelineCacheData(ctx.device(), pipelineCache, pSize, null) != VK10.VK_SUCCESS) return;
            long size = pSize.get(0);
            if (size <= 0 || size > 64L * 1024L * 1024L) return;
            ByteBuffer data = MemoryUtil.memAlloc((int) size);
            try {
                if (VK10.vkGetPipelineCacheData(ctx.device(), pipelineCache, pSize, data) == VK10.VK_SUCCESS) {
                    byte[] out = new byte[(int) pSize.get(0)];
                    data.limit(out.length);
                    data.get(out);
                    Path tmp = cacheFile.resolveSibling(cacheFile.getFileName() + ".tmp");
                    Files.write(tmp, out);
                    Files.move(tmp, cacheFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                }
            } finally {
                MemoryUtil.memFree(data);
            }
        } catch (Throwable ignored) { }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        saveToDisk();
        if (ctx.device() != null) {
            for (Map.Entry<String, Long> e : pipelines.entrySet()) {
                if (e.getValue() != VK10.VK_NULL_HANDLE) {
                    VK10.vkDestroyPipeline(ctx.device(), e.getValue(), null);
                }
            }
            pipelines.clear();
            if (pipelineCache != VK10.VK_NULL_HANDLE) {
                VK10.vkDestroyPipelineCache(ctx.device(), pipelineCache, null);
            }
        }
    }
}
