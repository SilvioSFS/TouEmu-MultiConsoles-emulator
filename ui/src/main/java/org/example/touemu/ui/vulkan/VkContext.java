package org.example.touemu.ui.vulkan;

import org.example.touemu.core.CoreThreadPolicy;
import org.example.touemu.core.GpuRendererConfig;
import org.example.touemu.core.GraphicsBackend;
import org.example.touemu.ui.gl.GlCommandQueue;
import org.lwjgl.PointerBuffer;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWVulkan;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocatorCreateInfo;
import org.lwjgl.util.vma.VmaVulkanFunctions;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkApplicationInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkInstanceCreateInfo;
import org.lwjgl.vulkan.VkLayerProperties;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.lwjgl.vulkan.VkSubmitInfo;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/**
 * Clean-room native Vulkan 1.1+ context built on LWJGL Vulkan + VMA (MIT):
 * <ul>
 *   <li>Uses the system Vulkan loader ({@code libvulkan.so.1} / {@code vulkan-1.dll}) via LWJGL —
 *       zero SDK bundled in installers;</li>
 *   <li>Enables {@code VK_LAYER_KHRONOS_validation} ONLY in debug mode
 *       ({@code -Dtouemu.vk.validation=true} or {@code -Dtouemu.gl.debug=true}) when installed;</li>
 *   <li>Selects the highest-tier physical GPU (discrete GPUs such as AMD Radeon RX 580 first);</li>
 *   <li>Initializes VMA ({@code VmaAllocator}) for all images, staging rings, and readback buffers;</li>
 *   <li>Manages 2–3 frames in flight with per-frame command pools, fences, and GPU timestamp queries
 *       ({@code VK_QUERY_TYPE_TIMESTAMP}) for zero-stall real GPU timing;</li>
 *   <li>Runs all Vulkan submissions on a dedicated {@code TouEmu-VK-N} thread fed by a lock-free
 *       {@link GlCommandQueue} using {@link LockSupport#parkNanos(long)} (4-core friendly).</li>
 * </ul>
 */
public final class VkContext implements AutoCloseable, GraphicsBackend.TimingSource {
    public static final boolean DEBUG_VALIDATION =
            Boolean.getBoolean("touemu.vk.validation") || Boolean.getBoolean("touemu.gl.debug");
    private static final AtomicInteger THREAD_SEQ = new AtomicInteger(1);
    private static volatile String lastFailureReason = "";

    private final Thread vkThread;
    private final boolean surfaceRequested;
    private final int framesInFlight;

    private volatile VkInstance instance;
    private volatile VkPhysicalDevice physicalDevice;
    private volatile VkDevice device;
    private volatile VkQueue graphicsQueue;
    private volatile VkQueue transferQueue;
    private volatile long vmaAllocator;
    private volatile int graphicsQueueFamily = -1;
    private volatile int transferQueueFamily = -1;
    private volatile boolean swapchainExtensionEnabled;
    private volatile boolean validationActive;
    private volatile boolean glfwInitializedHere;

    private volatile String deviceName = "";
    private volatile String apiVersion = "";
    private volatile String deviceTypeName = "";
    private volatile int vendorId;
    private volatile int deviceId;
    private volatile long vramMiB;
    private volatile float timestampPeriodNs;
    private volatile long minUboAlignment = 256L;
    private volatile int depthFormat = VK10.VK_FORMAT_D32_SFLOAT;

    private long[] commandPools;
    private VkCommandBuffer[] commandBuffers;
    private long[] inFlightFences;
    private long timestampQueryPool;
    private boolean[] timestampSlotWritten;
    private int currentFrameSlot;
    private boolean frameRecording;

    // Dedicated thread command handoff (same lock-free SPSC + sync pattern as GlContext)
    private final Object syncLock = new Object();
    private volatile Runnable pendingTask;
    private volatile Throwable pendingError;
    private volatile boolean taskDone;
    private final GlCommandQueue asyncQueue = new GlCommandQueue(GlCommandQueue.DEFAULT_CAPACITY);
    private volatile boolean ready;
    private volatile boolean shutdown;
    private volatile Throwable initError;

    // Per-frame telemetry (zero allocation)
    private volatile long lastGpuRealNanos;
    private volatile long frameTexUploadNanos;
    private volatile long frameShaderCompileNanos;
    private volatile long frameReadbackNanos;
    private volatile long totalReadbackNanos;

    private VkContext(boolean surfaceRequested, int framesInFlight) {
        this.surfaceRequested = surfaceRequested;
        this.framesInFlight = Math.max(2, Math.min(3, framesInFlight));
        int id = THREAD_SEQ.getAndIncrement();
        this.vkThread = new Thread(this::vkThreadMain, "TouEmu-VK-" + id);
        this.vkThread.setDaemon(true);
        CoreThreadPolicy.applyGpuPriority(this.vkThread);
        this.vkThread.start();
        waitUntilReady();
    }

    public static int defaultFramesInFlight() {
        String prop = System.getProperty("touemu.vk.framesInFlight");
        if (prop != null && !prop.isBlank()) {
            try {
                return Math.max(2, Math.min(3, Integer.parseInt(prop.trim())));
            } catch (NumberFormatException ignored) { }
        }
        return 2;
    }

    public static String lastFailureReason() {
        return lastFailureReason;
    }

    public static VkContext tryCreate(boolean withSurface) {
        try {
            VkContext ctx = new VkContext(withSurface, defaultFramesInFlight());
            if (ctx.initError != null || ctx.device == null) {
                String msg = ctx.initError != null ? ctx.initError.getMessage() : "dispositivo Vulkan nulo";
                lastFailureReason = msg != null && !msg.isBlank() ? msg : "falha ao inicializar Vulkan";
                ctx.close();
                return null;
            }
            lastFailureReason = "";
            GpuRendererConfig.reportVulkanInfo(true, ctx.deviceName, ctx.apiVersion, ctx.deviceTypeName, ctx.vramMiB);
            return ctx;
        } catch (Throwable t) {
            lastFailureReason = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            return null;
        }
    }

    private void waitUntilReady() {
        synchronized (syncLock) {
            while (!ready && vkThread.isAlive()) {
                try {
                    syncLock.wait(25);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private void vkThreadMain() {
        try {
            initVulkanOnThread();
        } catch (Throwable t) {
            initError = t;
            cleanupOnThread();
        } finally {
            synchronized (syncLock) {
                ready = true;
                syncLock.notifyAll();
            }
        }
        if (initError != null || device == null) {
            return;
        }

        int idleSpins = 0;
        while (!shutdown) {
            Runnable async = asyncQueue.poll();
            if (async != null) {
                idleSpins = 0;
                try {
                    async.run();
                } catch (Throwable t) {
                    System.err.println("[TouEmu-VK async error] " + t);
                    t.printStackTrace(System.err);
                }
                continue;
            }
            Runnable sync = pendingTask;
            if (sync != null) {
                idleSpins = 0;
                Throwable err = null;
                try {
                    sync.run();
                } catch (Throwable t) {
                    err = t;
                }
                synchronized (syncLock) {
                    pendingError = err;
                    pendingTask = null;
                    taskDone = true;
                    syncLock.notifyAll();
                }
                continue;
            }
            if (++idleSpins < 32) {
                Thread.onSpinWait();
            } else {
                LockSupport.parkNanos(250_000L);
            }
        }
        drainAsyncOnThread();
        cleanupOnThread();
    }

    private void drainAsyncOnThread() {
        Runnable r;
        while ((r = asyncQueue.poll()) != null) {
            try {
                r.run();
            } catch (Throwable ignored) { }
        }
    }

    private void initVulkanOnThread() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Enumerate available instance layers
            IntBuffer pLayerCount = stack.mallocInt(1);
            int res = VK10.vkEnumerateInstanceLayerProperties(pLayerCount, null);
            Set<String> availableLayers = new HashSet<>();
            if (res == VK10.VK_SUCCESS && pLayerCount.get(0) > 0) {
                VkLayerProperties.Buffer layers = VkLayerProperties.malloc(pLayerCount.get(0), stack);
                if (VK10.vkEnumerateInstanceLayerProperties(pLayerCount, layers) == VK10.VK_SUCCESS) {
                    for (int i = 0; i < layers.capacity(); i++) {
                        availableLayers.add(layers.get(i).layerNameString());
                    }
                }
            }

            List<String> enabledLayers = new ArrayList<>();
            if (DEBUG_VALIDATION && availableLayers.contains("VK_LAYER_KHRONOS_validation")) {
                enabledLayers.add("VK_LAYER_KHRONOS_validation");
                validationActive = true;
            }

            // Instance extensions (add GLFW surface extensions when direct window is requested and available)
            List<String> enabledExts = new ArrayList<>();
            if (surfaceRequested && !java.awt.GraphicsEnvironment.isHeadless()) {
                try {
                    if (GLFW.glfwInit()) {
                        glfwInitializedHere = true;
                        if (GLFWVulkan.glfwVulkanSupported()) {
                            PointerBuffer req = GLFWVulkan.glfwGetRequiredInstanceExtensions();
                            if (req != null) {
                                for (int i = 0; i < req.remaining(); i++) {
                                    enabledExts.add(req.getStringUTF8(i));
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) { }
            }

            VkApplicationInfo appInfo = VkApplicationInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_APPLICATION_INFO)
                    .pApplicationName(stack.UTF8("TouEmu"))
                    .applicationVersion(VK10.VK_MAKE_VERSION(0, 1, 0))
                    .pEngineName(stack.UTF8("TouEmuVulkan"))
                    .engineVersion(VK10.VK_MAKE_VERSION(0, 1, 0))
                    .apiVersion(VK11.VK_API_VERSION_1_1);

            PointerBuffer ppLayers = null;
            if (!enabledLayers.isEmpty()) {
                ppLayers = stack.mallocPointer(enabledLayers.size());
                for (String l : enabledLayers) ppLayers.put(stack.UTF8(l));
                ppLayers.flip();
            }
            PointerBuffer ppExts = null;
            if (!enabledExts.isEmpty()) {
                ppExts = stack.mallocPointer(enabledExts.size());
                for (String e : enabledExts) ppExts.put(stack.UTF8(e));
                ppExts.flip();
            }

            VkInstanceCreateInfo instInfo = VkInstanceCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                    .pApplicationInfo(appInfo)
                    .ppEnabledLayerNames(ppLayers)
                    .ppEnabledExtensionNames(ppExts);

            PointerBuffer pInst = stack.mallocPointer(1);
            int ci = VK10.vkCreateInstance(instInfo, null, pInst);
            if (ci != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkCreateInstance falhou (código " + ci + ")");
            }
            instance = new VkInstance(pInst.get(0), instInfo);

            // Pick best physical device (discrete GPU first, e.g. RX 580)
            IntBuffer pDevCount = stack.mallocInt(1);
            check(VK10.vkEnumeratePhysicalDevices(instance, pDevCount, null), "vkEnumeratePhysicalDevices");
            int devCount = pDevCount.get(0);
            if (devCount <= 0) {
                throw new IllegalStateException("Nenhuma GPU Vulkan física encontrada");
            }
            PointerBuffer pDevs = stack.mallocPointer(devCount);
            check(VK10.vkEnumeratePhysicalDevices(instance, pDevCount, pDevs), "vkEnumeratePhysicalDevices");

            VkPhysicalDevice best = null;
            int bestScore = -1;
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.malloc(stack);
            for (int i = 0; i < devCount; i++) {
                VkPhysicalDevice cand = new VkPhysicalDevice(pDevs.get(i), instance);
                VK10.vkGetPhysicalDeviceProperties(cand, props);
                int qf = findQueueFamily(cand, VK10.VK_QUEUE_GRAPHICS_BIT, stack);
                if (qf < 0) continue;
                int score = switch (props.deviceType()) {
                    case VK10.VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU -> 400;
                    case VK10.VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU -> 300;
                    case VK10.VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU -> 200;
                    case VK10.VK_PHYSICAL_DEVICE_TYPE_CPU -> 100;
                    default -> 50;
                };
                if (score > bestScore) {
                    bestScore = score;
                    best = cand;
                }
            }
            if (best == null) {
                throw new IllegalStateException("Nenhuma GPU Vulkan com fila gráfica encontrada");
            }
            physicalDevice = best;

            VK10.vkGetPhysicalDeviceProperties(physicalDevice, props);
            deviceName = props.deviceNameString();
            int ver = props.apiVersion();
            apiVersion = VK10.VK_VERSION_MAJOR(ver) + "." + VK10.VK_VERSION_MINOR(ver) + "." + VK10.VK_VERSION_PATCH(ver);
            vendorId = props.vendorID();
            deviceId = props.deviceID();
            timestampPeriodNs = props.limits().timestampPeriod();
            minUboAlignment = Math.max(64L, props.limits().minUniformBufferOffsetAlignment());
            deviceTypeName = switch (props.deviceType()) {
                case VK10.VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU -> "DISCRETE";
                case VK10.VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU -> "INTEGRATED";
                case VK10.VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU -> "VIRTUAL";
                case VK10.VK_PHYSICAL_DEVICE_TYPE_CPU -> "CPU";
                default -> "OTHER";
            };

            VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.malloc(stack);
            VK10.vkGetPhysicalDeviceMemoryProperties(physicalDevice, memProps);
            long totalDeviceLocal = 0L;
            for (int i = 0; i < memProps.memoryHeapCount(); i++) {
                if ((memProps.memoryHeaps(i).flags() & VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0) {
                    totalDeviceLocal += memProps.memoryHeaps(i).size();
                }
            }
            vramMiB = totalDeviceLocal / (1024L * 1024L);

            // Queue families: graphics + optional dedicated transfer queue
            graphicsQueueFamily = findQueueFamily(physicalDevice, VK10.VK_QUEUE_GRAPHICS_BIT, stack);
            transferQueueFamily = findDedicatedTransferQueueFamily(physicalDevice, stack);
            if (transferQueueFamily < 0) transferQueueFamily = graphicsQueueFamily;

            // Check device extensions (VK_KHR_swapchain)
            Set<String> devExts = enumerateDeviceExtensions(physicalDevice, stack);
            List<String> reqDevExts = new ArrayList<>();
            if (devExts.contains(KHRSwapchain.VK_KHR_SWAPCHAIN_EXTENSION_NAME)) {
                reqDevExts.add(KHRSwapchain.VK_KHR_SWAPCHAIN_EXTENSION_NAME);
                swapchainExtensionEnabled = true;
            }

            // Build queue create infos
            boolean separateTransfer = transferQueueFamily != graphicsQueueFamily;
            VkDeviceQueueCreateInfo.Buffer queueInfos = VkDeviceQueueCreateInfo.calloc(separateTransfer ? 2 : 1, stack);
            FloatBuffer prio = stack.floats(1.0f);
            queueInfos.get(0)
                    .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                    .queueFamilyIndex(graphicsQueueFamily)
                    .pQueuePriorities(prio);
            if (separateTransfer) {
                queueInfos.get(1)
                        .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                        .queueFamilyIndex(transferQueueFamily)
                        .pQueuePriorities(prio);
            }

            PointerBuffer ppDevExts = null;
            if (!reqDevExts.isEmpty()) {
                ppDevExts = stack.mallocPointer(reqDevExts.size());
                for (String e : reqDevExts) ppDevExts.put(stack.UTF8(e));
                ppDevExts.flip();
            }

            VkPhysicalDeviceFeatures features = VkPhysicalDeviceFeatures.calloc(stack);
            VkDeviceCreateInfo devInfo = VkDeviceCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                    .pQueueCreateInfos(queueInfos)
                    .ppEnabledExtensionNames(ppDevExts)
                    .pEnabledFeatures(features);

            PointerBuffer pDev = stack.mallocPointer(1);
            check(VK10.vkCreateDevice(physicalDevice, devInfo, null, pDev), "vkCreateDevice");
            device = new VkDevice(pDev.get(0), physicalDevice, devInfo);

            PointerBuffer pQ = stack.mallocPointer(1);
            VK10.vkGetDeviceQueue(device, graphicsQueueFamily, 0, pQ);
            graphicsQueue = new VkQueue(pQ.get(0), device);
            if (separateTransfer) {
                VK10.vkGetDeviceQueue(device, transferQueueFamily, 0, pQ);
                transferQueue = new VkQueue(pQ.get(0), device);
            } else {
                transferQueue = graphicsQueue;
            }

            // Pick supported depth format
            depthFormat = pickDepthFormat(stack);

            // Create VMA allocator
            VmaVulkanFunctions vmaFuncs = VmaVulkanFunctions.calloc(stack).set(instance, device);
            VmaAllocatorCreateInfo vmaInfo = VmaAllocatorCreateInfo.calloc(stack)
                    .physicalDevice(physicalDevice)
                    .device(device)
                    .instance(instance)
                    .vulkanApiVersion(VK11.VK_API_VERSION_1_1)
                    .pVulkanFunctions(vmaFuncs);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            check(Vma.vmaCreateAllocator(vmaInfo, pAlloc), "vmaCreateAllocator");
            vmaAllocator = pAlloc.get(0);

            // Create per-frame command pools, command buffers and fences (2-3 frames in flight)
            commandPools = new long[framesInFlight];
            commandBuffers = new VkCommandBuffer[framesInFlight];
            inFlightFences = new long[framesInFlight];
            timestampSlotWritten = new boolean[framesInFlight];

            for (int i = 0; i < framesInFlight; i++) {
                VkCommandPoolCreateInfo poolInfo = VkCommandPoolCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                        .flags(VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                        .queueFamilyIndex(graphicsQueueFamily);
                LongBuffer pPool = stack.mallocLong(1);
                check(VK10.vkCreateCommandPool(device, poolInfo, null, pPool), "vkCreateCommandPool");
                commandPools[i] = pPool.get(0);

                VkCommandBufferAllocateInfo allocInfo = VkCommandBufferAllocateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                        .commandPool(commandPools[i])
                        .level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                        .commandBufferCount(1);
                PointerBuffer pCmd = stack.mallocPointer(1);
                check(VK10.vkAllocateCommandBuffers(device, allocInfo, pCmd), "vkAllocateCommandBuffers");
                commandBuffers[i] = new VkCommandBuffer(pCmd.get(0), device);

                VkFenceCreateInfo fenceInfo = VkFenceCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_FENCE_CREATE_INFO)
                        .flags(VK10.VK_FENCE_CREATE_SIGNALED_BIT);
                LongBuffer pFence = stack.mallocLong(1);
                check(VK10.vkCreateFence(device, fenceInfo, null, pFence), "vkCreateFence");
                inFlightFences[i] = pFence.get(0);
            }

            // Optional GPU timestamp query pool (2 queries per frame in flight)
            if (timestampPeriodNs > 0f) {
                VkQueryPoolCreateInfo qpInfo = VkQueryPoolCreateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO)
                        .queryType(VK10.VK_QUERY_TYPE_TIMESTAMP)
                        .queryCount(framesInFlight * 2);
                LongBuffer pQp = stack.mallocLong(1);
                if (VK10.vkCreateQueryPool(device, qpInfo, null, pQp) == VK10.VK_SUCCESS) {
                    timestampQueryPool = pQp.get(0);
                }
            }
        }
    }

    private int pickDepthFormat(MemoryStack stack) {
        int[] candidates = {
                VK10.VK_FORMAT_D32_SFLOAT,
                VK10.VK_FORMAT_D24_UNORM_S8_UINT,
                VK10.VK_FORMAT_D16_UNORM
        };
        var fp = org.lwjgl.vulkan.VkFormatProperties.malloc(stack);
        for (int fmt : candidates) {
            VK10.vkGetPhysicalDeviceFormatProperties(physicalDevice, fmt, fp);
            if ((fp.optimalTilingFeatures() & VK10.VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT) != 0) {
                return fmt;
            }
        }
        return VK10.VK_FORMAT_D32_SFLOAT;
    }

    private static int findQueueFamily(VkPhysicalDevice dev, int requiredBits, MemoryStack stack) {
        IntBuffer count = stack.mallocInt(1);
        VK10.vkGetPhysicalDeviceQueueFamilyProperties(dev, count, null);
        if (count.get(0) <= 0) return -1;
        VkQueueFamilyProperties.Buffer props = VkQueueFamilyProperties.malloc(count.get(0), stack);
        VK10.vkGetPhysicalDeviceQueueFamilyProperties(dev, count, props);
        for (int i = 0; i < props.capacity(); i++) {
            if ((props.get(i).queueFlags() & requiredBits) == requiredBits) {
                return i;
            }
        }
        return -1;
    }

    private static int findDedicatedTransferQueueFamily(VkPhysicalDevice dev, MemoryStack stack) {
        IntBuffer count = stack.mallocInt(1);
        VK10.vkGetPhysicalDeviceQueueFamilyProperties(dev, count, null);
        if (count.get(0) <= 0) return -1;
        VkQueueFamilyProperties.Buffer props = VkQueueFamilyProperties.malloc(count.get(0), stack);
        VK10.vkGetPhysicalDeviceQueueFamilyProperties(dev, count, props);
        for (int i = 0; i < props.capacity(); i++) {
            int f = props.get(i).queueFlags();
            if ((f & VK10.VK_QUEUE_TRANSFER_BIT) != 0 && (f & VK10.VK_QUEUE_GRAPHICS_BIT) == 0) {
                return i;
            }
        }
        return -1;
    }

    private static Set<String> enumerateDeviceExtensions(VkPhysicalDevice dev, MemoryStack stack) {
        Set<String> set = new HashSet<>();
        IntBuffer count = stack.mallocInt(1);
        if (VK10.vkEnumerateDeviceExtensionProperties(dev, (ByteBuffer) null, count, null) == VK10.VK_SUCCESS
                && count.get(0) > 0) {
            VkExtensionProperties.Buffer exts = VkExtensionProperties.malloc(count.get(0), stack);
            if (VK10.vkEnumerateDeviceExtensionProperties(dev, (ByteBuffer) null, count, exts) == VK10.VK_SUCCESS) {
                for (int i = 0; i < exts.capacity(); i++) {
                    set.add(exts.get(i).extensionNameString());
                }
            }
        }
        return set;
    }

    // ---- Command Buffer Lifecycle (called on TouEmu-VK thread) ----

    /** Ensures the current frame slot's command buffer is open for recording, waiting on its fence first. */
    public VkCommandBuffer ensureRecording() {
        if (frameRecording) {
            return commandBuffers[currentFrameSlot];
        }
        int slot = currentFrameSlot;
        VK10.vkWaitForFences(device, inFlightFences[slot], true, Long.MAX_VALUE);

        // Harvest GPU timestamp result from the completed previous use of this slot (zero stall!)
        if (timestampQueryPool != VK10.VK_NULL_HANDLE && timestampSlotWritten[slot]) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                LongBuffer res = stack.mallocLong(2);
                int qr = VK10.vkGetQueryPoolResults(device, timestampQueryPool, slot * 2, 2,
                        res, Long.BYTES, VK10.VK_QUERY_RESULT_64_BIT);
                if (qr == VK10.VK_SUCCESS) {
                    long delta = res.get(1) - res.get(0);
                    if (delta >= 0) {
                        lastGpuRealNanos = Math.round(delta * (double) timestampPeriodNs);
                    }
                }
            }
            timestampSlotWritten[slot] = false;
        }

        VK10.vkResetFences(device, inFlightFences[slot]);
        VK10.vkResetCommandPool(device, commandPools[slot], 0);
        VkCommandBuffer cmd = commandBuffers[slot];
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkCommandBufferBeginInfo bi = VkCommandBufferBeginInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            check(VK10.vkBeginCommandBuffer(cmd, bi), "vkBeginCommandBuffer");
        }
        if (timestampQueryPool != VK10.VK_NULL_HANDLE) {
            VK10.vkCmdResetQueryPool(cmd, timestampQueryPool, slot * 2, 2);
            VK10.vkCmdWriteTimestamp(cmd, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, timestampQueryPool, slot * 2);
        }
        frameRecording = true;
        return cmd;
    }

    /** Submits the currently recorded command buffer and advances to the next frame-in-flight slot. */
    public int submitCurrentFrame(boolean waitComplete) {
        return submitCurrentFrame(VK10.VK_NULL_HANDLE, VK10.VK_NULL_HANDLE, waitComplete);
    }

    /** Submits with optional swapchain wait/signal semaphores and advances the frame-in-flight slot. */
    public int submitCurrentFrame(long waitSemaphore, long signalSemaphore, boolean waitComplete) {
        int slot = currentFrameSlot;
        if (!frameRecording) {
            return slot;
        }
        VkCommandBuffer cmd = commandBuffers[slot];
        if (timestampQueryPool != VK10.VK_NULL_HANDLE) {
            VK10.vkCmdWriteTimestamp(cmd, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, timestampQueryPool, slot * 2 + 1);
            timestampSlotWritten[slot] = true;
        }
        check(VK10.vkEndCommandBuffer(cmd), "vkEndCommandBuffer");
        frameRecording = false;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSubmitInfo si = VkSubmitInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                    .pCommandBuffers(stack.pointers(cmd));
            if (waitSemaphore != VK10.VK_NULL_HANDLE) {
                si.waitSemaphoreCount(1)
                        .pWaitSemaphores(stack.longs(waitSemaphore))
                        .pWaitDstStageMask(stack.ints(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT));
            }
            if (signalSemaphore != VK10.VK_NULL_HANDLE) {
                si.pSignalSemaphores(stack.longs(signalSemaphore));
            }
            check(VK10.vkQueueSubmit(graphicsQueue, si, inFlightFences[slot]), "vkQueueSubmit");
        }
        if (waitComplete) {
            VK10.vkWaitForFences(device, inFlightFences[slot], true, Long.MAX_VALUE);
        }
        currentFrameSlot = (slot + 1) % framesInFlight;
        return slot;
    }

    public void waitSlotFence(int slot) {
        if (device != null && inFlightFences != null && slot >= 0 && slot < inFlightFences.length) {
            VK10.vkWaitForFences(device, inFlightFences[slot], true, Long.MAX_VALUE);
        }
    }

    public void waitDeviceIdle() {
        if (device != null) {
            VK10.vkDeviceWaitIdle(device);
        }
    }

    public int currentFrameSlot() {
        return currentFrameSlot;
    }

    public boolean isFrameRecording() {
        return frameRecording;
    }

    // ---- Thread Dispatch (matches GlContext dual-core semantics) ----

    public boolean isOnVkThread() {
        return Thread.currentThread() == vkThread;
    }

    public void submitAsync(Runnable task) {
        if (shutdown || device == null || task == null) return;
        if (isOnVkThread()) {
            task.run();
            return;
        }
        if (!CoreThreadPolicy.isDualCoreGpuEnabled()) {
            runSync(task);
            return;
        }
        asyncQueue.offerWithBackpressure(task, vkThread);
    }

    public void drainAsync() {
        if (shutdown || device == null || isOnVkThread()) return;
        if (asyncQueue.isEmpty()) return;
        runSync(() -> { });
    }

    public void runSync(Runnable task) {
        if (shutdown || device == null) return;
        if (isOnVkThread()) {
            task.run();
            return;
        }
        synchronized (syncLock) {
            while (pendingTask != null && !shutdown) {
                try {
                    syncLock.wait(2);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (shutdown) return;
            taskDone = false;
            pendingError = null;
            pendingTask = task;
            LockSupport.unpark(vkThread);
            while (!taskDone && !shutdown && vkThread.isAlive()) {
                try {
                    syncLock.wait(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            Throwable err = pendingError;
            if (err != null) {
                if (err instanceof RuntimeException re) throw re;
                throw new RuntimeException(err);
            }
        }
    }

    public boolean callSyncBoolean(BooleanSupplier task) {
        boolean[] box = new boolean[1];
        runSync(() -> box[0] = task.getAsBoolean());
        return box[0];
    }

    // ---- Telemetry (GraphicsBackend.TimingSource) ----

    public void recordTextureUploadNanos(long nanos) {
        if (nanos > 0) frameTexUploadNanos += nanos;
    }

    public void recordShaderCompileNanos(long nanos) {
        if (nanos > 0) frameShaderCompileNanos += nanos;
    }

    public void recordReadbackNanos(long nanos) {
        if (nanos > 0) {
            frameReadbackNanos += nanos;
            totalReadbackNanos += nanos;
        }
    }

    @Override
    public void beginFrameTiming() {
        frameTexUploadNanos = 0L;
        frameShaderCompileNanos = 0L;
        frameReadbackNanos = 0L;
    }

    @Override
    public void endFrameTiming(long[] out4) {
        if (out4 == null || out4.length < 4) return;
        out4[0] = lastGpuRealNanos;
        out4[1] = frameTexUploadNanos;
        out4[2] = frameShaderCompileNanos;
        out4[3] = frameReadbackNanos;
    }

    @Override
    public long currentReadbackNanos() {
        return totalReadbackNanos;
    }

    // ---- Getters ----

    public VkInstance instance() { return instance; }
    public VkPhysicalDevice physicalDevice() { return physicalDevice; }
    public VkDevice device() { return device; }
    public VkQueue graphicsQueue() { return graphicsQueue; }
    public VkQueue transferQueue() { return transferQueue; }
    public int graphicsQueueFamily() { return graphicsQueueFamily; }
    public int transferQueueFamily() { return transferQueueFamily; }
    public long vmaAllocator() { return vmaAllocator; }
    public int framesInFlight() { return framesInFlight; }
    public String deviceName() { return deviceName; }
    public String apiVersion() { return apiVersion; }
    public String deviceTypeName() { return deviceTypeName; }
    public int vendorId() { return vendorId; }
    public int deviceId() { return deviceId; }
    public long vramMiB() { return vramMiB; }
    public long minUboAlignment() { return minUboAlignment; }
    public int depthFormat() { return depthFormat; }
    public boolean isSwapchainExtensionEnabled() { return swapchainExtensionEnabled; }
    public boolean isValidationActive() { return validationActive; }
    public boolean isClosed() { return shutdown; }

    public static void check(int vkResult, String op) {
        if (vkResult != VK10.VK_SUCCESS) {
            throw new IllegalStateException("Vulkan " + op + " falhou (VkResult=" + vkResult + ")");
        }
    }

    private void cleanupOnThread() {
        try {
            if (device != null) {
                VK10.vkDeviceWaitIdle(device);
                if (timestampQueryPool != VK10.VK_NULL_HANDLE) {
                    VK10.vkDestroyQueryPool(device, timestampQueryPool, null);
                    timestampQueryPool = VK10.VK_NULL_HANDLE;
                }
                if (inFlightFences != null) {
                    for (int i = 0; i < inFlightFences.length; i++) {
                        if (inFlightFences[i] != VK10.VK_NULL_HANDLE) {
                            VK10.vkDestroyFence(device, inFlightFences[i], null);
                            inFlightFences[i] = VK10.VK_NULL_HANDLE;
                        }
                    }
                }
                if (commandPools != null) {
                    for (int i = 0; i < commandPools.length; i++) {
                        if (commandPools[i] != VK10.VK_NULL_HANDLE) {
                            VK10.vkDestroyCommandPool(device, commandPools[i], null);
                            commandPools[i] = VK10.VK_NULL_HANDLE;
                        }
                    }
                }
                if (vmaAllocator != 0L) {
                    Vma.vmaDestroyAllocator(vmaAllocator);
                    vmaAllocator = 0L;
                }
                VK10.vkDestroyDevice(device, null);
                device = null;
            }
            if (instance != null) {
                VK10.vkDestroyInstance(instance, null);
                instance = null;
            }
            if (glfwInitializedHere) {
                glfwInitializedHere = false;
                try {
                    GLFW.glfwTerminate();
                } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
    }

    @Override
    public void close() {
        if (shutdown) return;
        shutdown = true;
        LockSupport.unpark(vkThread);
        synchronized (syncLock) {
            syncLock.notifyAll();
        }
        if (Thread.currentThread() != vkThread) {
            try {
                vkThread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
