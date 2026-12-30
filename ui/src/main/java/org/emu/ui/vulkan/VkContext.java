// SPDX-License-Identifier: MIT
package org.emu.ui.vulkan;

import org.emu.core.CoreThreadPolicy;
import org.emu.core.GpuRendererConfig;
import org.emu.core.GraphicsBackend;
import org.emu.ui.gl.GlCommandQueue;
import org.lwjgl.PointerBuffer;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWVulkan;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocatorCreateInfo;
import org.lwjgl.util.vma.VmaBudget;
import org.lwjgl.util.vma.VmaStatistics;
import org.lwjgl.util.vma.VmaVulkanFunctions;
import org.lwjgl.vulkan.EXTDebugUtils;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkApplicationInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackDataEXT;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackEXT;
import org.lwjgl.vulkan.VkDebugUtilsMessengerCreateInfoEXT;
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
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import javax.swing.SwingUtilities;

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
    /** Exception thrown on fatal Vulkan runtime errors (device lost, GPU/host OOM, or fence timeout). */
    public static final class VulkanFatalException extends RuntimeException {
        private final int vkResult;
        private final String operation;

        public VulkanFatalException(int vkResult, String operation) {
            super("Vulkan " + operation + " falhou: " + vkResultName(vkResult) + " (VkResult=" + vkResult + ")");
            this.vkResult = vkResult;
            this.operation = operation;
        }

        public int vkResult() { return vkResult; }
        public String operation() { return operation; }
        public boolean isDeviceLost() { return vkResult == VK10.VK_ERROR_DEVICE_LOST || vkResult == VK10.VK_TIMEOUT; }
        public boolean isOutOfMemory() {
            return vkResult == VK10.VK_ERROR_OUT_OF_HOST_MEMORY || vkResult == VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY;
        }
    }

    public static final boolean DEBUG_VALIDATION =
            Boolean.getBoolean("touemu.vk.validation") || Boolean.getBoolean("touemu.gl.debug");

    public static boolean isDebugValidationRequested() {
        return DEBUG_VALIDATION
                || Boolean.getBoolean("touemu.vk.validation")
                || Boolean.getBoolean("touemu.gl.debug");
    }
    private static final long FENCE_TIMEOUT_NANOS =
            Long.getLong("touemu.vk.waitTimeoutMs", 2_000L) * 1_000_000L;
    private static final long SYNC_TIMEOUT_MS =
            Math.max(500L, Long.getLong("touemu.vk.syncTimeoutMs", 2_500L));
    private static final long EDT_SYNC_TIMEOUT_MS = 500L;
    private static final long VMA_REFRESH_INTERVAL_NS = 5_000_000_000L;
    private static final DateTimeFormatter ERR_TIME = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT);
    private static final AtomicInteger THREAD_SEQ = new AtomicInteger(1);
    private static volatile String lastFailureReason = "";
    private static volatile GraphicsBackend.GpuError globalLastVulkanError;

    private final Thread vkThread;
    private final boolean surfaceRequested;
    private final boolean validationRequested;
    private final int framesInFlight;

    private volatile VkInstance instance;
    private volatile long debugMessenger = VK10.VK_NULL_HANDLE;
    private VkDebugUtilsMessengerCallbackEXT debugCallback;
    private final CopyOnWriteArrayList<String> validationErrors = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<String> validationWarnings = new CopyOnWriteArrayList<>();
    private volatile IntConsumer frameSlotBeginListener;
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
    private volatile boolean vkParked;
    private volatile boolean vkBusy;
    private volatile boolean ready;
    private volatile boolean shutdown;
    private volatile Throwable initError;

    // Per-frame telemetry (zero allocation)
    private volatile long lastGpuRealNanos;
    private volatile long frameTexUploadNanos;
    private volatile long frameShaderCompileNanos;
    private volatile long frameReadbackNanos;
    private volatile long totalReadbackNanos;

    // Watchdog & fault-resilience telemetry (lock-free readable from watchdog thread)
    private volatile int memoryHeapCount = 1;
    private volatile GraphicsBackend.VmaMemoryStats cachedVmaStats = GraphicsBackend.VmaMemoryStats.UNAVAILABLE;
    private long lastVmaRefreshNs;
    private volatile GraphicsBackend.GpuError lastVulkanError;
    private volatile Throwable fatalGpuError;
    private volatile boolean deviceLost;
    private volatile String activeOperation = "IDLE";

    private VkContext(boolean surfaceRequested, int framesInFlight, boolean validationRequested) {
        this.surfaceRequested = surfaceRequested;
        this.validationRequested = validationRequested;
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
        return tryCreate(withSurface, isDebugValidationRequested());
    }

    public static VkContext tryCreate(boolean withSurface, boolean enableValidation) {
        try {
            VkContext ctx = new VkContext(withSurface, defaultFramesInFlight(), enableValidation);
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
        long deadline = System.nanoTime() + 5_000_000_000L;
        synchronized (syncLock) {
            while (!ready && vkThread.isAlive()) {
                long remMs = (deadline - System.nanoTime()) / 1_000_000L;
                if (remMs <= 0L) {
                    initError = new VulkanFatalException(VK10.VK_TIMEOUT, "initVulkan(timeout)");
                    recordVulkanError(VK10.VK_TIMEOUT, "initVulkan(timeout)");
                    break;
                }
                try {
                    syncLock.wait(Math.min(25L, remMs));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private void vkThreadMain() {
        try {
            activeOperation = "INIT_VULKAN";
            initVulkanOnThread();
            refreshVmaStatsOnThread();
            activeOperation = "IDLE";
        } catch (Throwable t) {
            initError = t;
            if (t instanceof VulkanFatalException vfe) {
                recordVulkanError(vfe.vkResult(), vfe.operation());
            }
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
                vkBusy = true;
                activeOperation = "ASYNC_TASK";
                try {
                    if (!deviceLost) {
                        async.run();
                    }
                } catch (Throwable t) {
                    handleGpuThreadThrowable("async", t);
                } finally {
                    vkBusy = false;
                    activeOperation = "IDLE";
                }
                continue;
            }
            Runnable sync = pendingTask;
            if (sync != null) {
                idleSpins = 0;
                vkBusy = true;
                Throwable err = null;
                activeOperation = "SYNC_TASK";
                try {
                    sync.run();
                } catch (Throwable t) {
                    err = t;
                    handleGpuThreadThrowable("sync", t);
                } finally {
                    vkBusy = false;
                    activeOperation = "IDLE";
                }
                synchronized (syncLock) {
                    pendingError = err;
                    pendingTask = null;
                    taskDone = true;
                    syncLock.notifyAll();
                }
                continue;
            }
            if (++idleSpins <= 2) {
                Thread.onSpinWait();
            } else {
                vkParked = true;
                if (asyncQueue.isEmpty() && pendingTask == null && !shutdown) {
                    LockSupport.parkNanos(1_000_000L);
                }
                vkParked = false;
                idleSpins = 0;
            }
        }
        drainAsyncOnThread();
        cleanupOnThread();
    }

    private void handleGpuThreadThrowable(String phase, Throwable t) {
        if (t instanceof VulkanFatalException vfe) {
            recordVulkanError(vfe.vkResult(), vfe.operation());
            deviceLost = true;
            fatalGpuError = vfe;
        } else if (t instanceof OutOfMemoryError oom) {
            recordVulkanError(VK10.VK_ERROR_OUT_OF_HOST_MEMORY, "JVM_OOM(" + phase + ")");
            deviceLost = true;
            fatalGpuError = oom;
        } else if (validationRequested || isDebugValidationRequested()) {
            System.err.println("[TouEmu-VK " + phase + " error] " + t);
            t.printStackTrace(System.err);
        }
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
            if (validationRequested && availableLayers.contains("VK_LAYER_KHRONOS_validation")) {
                enabledLayers.add("VK_LAYER_KHRONOS_validation");
                validationActive = true;
            }

            // Enumerate available instance extensions
            Set<String> availableInstExts = new HashSet<>();
            IntBuffer pExtCount = stack.mallocInt(1);
            if (VK10.vkEnumerateInstanceExtensionProperties((ByteBuffer) null, pExtCount, null) == VK10.VK_SUCCESS
                    && pExtCount.get(0) > 0) {
                VkExtensionProperties.Buffer exts = VkExtensionProperties.malloc(pExtCount.get(0), stack);
                if (VK10.vkEnumerateInstanceExtensionProperties((ByteBuffer) null, pExtCount, exts) == VK10.VK_SUCCESS) {
                    for (int i = 0; i < exts.capacity(); i++) {
                        availableInstExts.add(exts.get(i).extensionNameString());
                    }
                }
            }

            // Instance extensions (add GLFW surface extensions when direct window is requested and available)
            List<String> enabledExts = new ArrayList<>();
            boolean enableDebugUtils = validationActive
                    && availableInstExts.contains(EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME);
            if (enableDebugUtils) {
                enabledExts.add(EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME);
            }
            if (surfaceRequested && !java.awt.GraphicsEnvironment.isHeadless()) {
                try {
                    if (GLFW.glfwInit()) {
                        glfwInitializedHere = true;
                        if (GLFWVulkan.glfwVulkanSupported()) {
                            PointerBuffer req = GLFWVulkan.glfwGetRequiredInstanceExtensions();
                            if (req != null) {
                                for (int i = 0; i < req.remaining(); i++) {
                                    String ext = req.getStringUTF8(i);
                                    if (!enabledExts.contains(ext)) {
                                        enabledExts.add(ext);
                                    }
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

            VkDebugUtilsMessengerCreateInfoEXT dbgInfo = null;
            if (enableDebugUtils) {
                debugCallback = VkDebugUtilsMessengerCallbackEXT.create((severity, types, pCallbackData, pUserData) -> {
                    VkDebugUtilsMessengerCallbackDataEXT data = VkDebugUtilsMessengerCallbackDataEXT.create(pCallbackData);
                    String idName = data.pMessageIdNameString();
                    String msg = data.pMessageString();
                    String formatted = (idName != null ? "[" + idName + "] " : "") + (msg != null ? msg : "");
                    if ((severity & EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT) != 0) {
                        if (validationErrors.size() < 256) {
                            validationErrors.add(formatted);
                        }
                        System.err.println("[TouEmu-VK-Validation ERROR] " + formatted);
                    } else if ((severity & EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT) != 0) {
                        if (validationWarnings.size() < 256) {
                            validationWarnings.add(formatted);
                        }
                        System.err.println("[TouEmu-VK-Validation WARN] " + formatted);
                    }
                    return VK10.VK_FALSE;
                });
                dbgInfo = VkDebugUtilsMessengerCreateInfoEXT.calloc(stack)
                        .sType(EXTDebugUtils.VK_STRUCTURE_TYPE_DEBUG_UTILS_MESSENGER_CREATE_INFO_EXT)
                        .messageSeverity(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT
                                | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)
                        .messageType(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT
                                | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT
                                | EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_PERFORMANCE_BIT_EXT)
                        .pfnUserCallback(debugCallback);
            }

            VkInstanceCreateInfo instInfo = VkInstanceCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                    .pApplicationInfo(appInfo)
                    .ppEnabledLayerNames(ppLayers)
                    .ppEnabledExtensionNames(ppExts);
            if (dbgInfo != null) {
                instInfo.pNext(dbgInfo.address());
            }

            PointerBuffer pInst = stack.mallocPointer(1);
            int ci = VK10.vkCreateInstance(instInfo, null, pInst);
            if (ci != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkCreateInstance falhou (código " + ci + ")");
            }
            instance = new VkInstance(pInst.get(0), instInfo);

            if (dbgInfo != null && instance.getCapabilities().VK_EXT_debug_utils) {
                LongBuffer pMessenger = stack.mallocLong(1);
                if (EXTDebugUtils.vkCreateDebugUtilsMessengerEXT(instance, dbgInfo, null, pMessenger) == VK10.VK_SUCCESS) {
                    debugMessenger = pMessenger.get(0);
                }
            }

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

            // Check device extensions (enable VK_KHR_swapchain ONLY when VK_KHR_surface is enabled on the instance — VUID-vkCreateDevice-ppEnabledExtensionNames-01387)
            boolean surfaceExtEnabled = enabledExts.contains(KHRSurface.VK_KHR_SURFACE_EXTENSION_NAME);
            Set<String> devExts = enumerateDeviceExtensions(physicalDevice, stack);
            List<String> reqDevExts = new ArrayList<>();
            if (surfaceExtEnabled && devExts.contains(KHRSwapchain.VK_KHR_SWAPCHAIN_EXTENSION_NAME)) {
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
        if (deviceLost) {
            throw asFatal("ensureRecording");
        }
        if (frameRecording) {
            return commandBuffers[currentFrameSlot];
        }
        int slot = currentFrameSlot;
        activeOperation = "WAIT_FENCE(slot=" + slot + ")";
        int waitRes = VK10.vkWaitForFences(device, inFlightFences[slot], true, FENCE_TIMEOUT_NANOS);
        activeOperation = "RECORDING";
        checkInstance(waitRes, "vkWaitForFences(ensureRecording)");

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

        // Refresh VMA stats periodically on VK thread (every 5 s, lock-free snapshot for watchdog)
        refreshVmaStatsIfDueOnThread();

        checkInstance(VK10.vkResetFences(device, inFlightFences[slot]), "vkResetFences");
        checkInstance(VK10.vkResetCommandPool(device, commandPools[slot], 0), "vkResetCommandPool");
        VkCommandBuffer cmd = commandBuffers[slot];
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkCommandBufferBeginInfo bi = VkCommandBufferBeginInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            checkInstance(VK10.vkBeginCommandBuffer(cmd, bi), "vkBeginCommandBuffer");
        }
        if (timestampQueryPool != VK10.VK_NULL_HANDLE) {
            VK10.vkCmdResetQueryPool(cmd, timestampQueryPool, slot * 2, 2);
            VK10.vkCmdWriteTimestamp(cmd, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, timestampQueryPool, slot * 2);
        }
        frameRecording = true;
        IntConsumer listener = frameSlotBeginListener;
        if (listener != null) {
            listener.accept(slot);
        }
        return cmd;
    }

    /** Registers a Vulkan-thread callback invoked immediately whenever a fresh frame-in-flight slot begins recording. */
    public void setFrameSlotBeginListener(IntConsumer listener) {
        this.frameSlotBeginListener = listener;
    }

    /** Submits the currently recorded command buffer and advances to the next frame-in-flight slot. */
    public int submitCurrentFrame(boolean waitComplete) {
        return submitCurrentFrame(VK10.VK_NULL_HANDLE, VK10.VK_NULL_HANDLE, waitComplete);
    }

    /** Submits with optional swapchain wait/signal semaphores and advances the frame-in-flight slot. */
    public int submitCurrentFrame(long waitSemaphore, long signalSemaphore, boolean waitComplete) {
        if (deviceLost) {
            frameRecording = false;
            throw asFatal("submitCurrentFrame");
        }
        int slot = currentFrameSlot;
        if (!frameRecording) {
            return slot;
        }
        VkCommandBuffer cmd = commandBuffers[slot];
        if (timestampQueryPool != VK10.VK_NULL_HANDLE) {
            VK10.vkCmdWriteTimestamp(cmd, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, timestampQueryPool, slot * 2 + 1);
            timestampSlotWritten[slot] = true;
        }
        checkInstance(VK10.vkEndCommandBuffer(cmd), "vkEndCommandBuffer");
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
            activeOperation = "QUEUE_SUBMIT";
            checkInstance(VK10.vkQueueSubmit(graphicsQueue, si, inFlightFences[slot]), "vkQueueSubmit");
        }
        if (waitComplete) {
            activeOperation = "WAIT_FENCE_COMPLETE(slot=" + slot + ")";
            int waitRes = VK10.vkWaitForFences(device, inFlightFences[slot], true, FENCE_TIMEOUT_NANOS);
            activeOperation = "IDLE";
            checkInstance(waitRes, "vkWaitForFences(submitCurrentFrame)");
        }
        currentFrameSlot = (slot + 1) % framesInFlight;
        return slot;
    }

    public void waitSlotFence(int slot) {
        if (deviceLost) {
            throw asFatal("waitSlotFence");
        }
        if (device != null && inFlightFences != null && slot >= 0 && slot < inFlightFences.length) {
            activeOperation = "WAIT_SLOT_FENCE(" + slot + ")";
            int res = VK10.vkWaitForFences(device, inFlightFences[slot], true, FENCE_TIMEOUT_NANOS);
            activeOperation = "IDLE";
            checkInstance(res, "vkWaitForFences(slot=" + slot + ")");
        }
    }

    public void waitDeviceIdle() {
        if (device != null && !deviceLost) {
            activeOperation = "DEVICE_WAIT_IDLE";
            int res = VK10.vkDeviceWaitIdle(device);
            activeOperation = "IDLE";
            if (res != VK10.VK_SUCCESS) {
                recordVulkanError(res, "vkDeviceWaitIdle");
                if (isFatalResult(res)) {
                    deviceLost = true;
                }
            }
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
        if (deviceLost) {
            throw asFatal("submitAsync");
        }
        if (isOnVkThread()) {
            task.run();
            return;
        }
        if (!CoreThreadPolicy.isDualCoreGpuEnabled()) {
            runSync(task);
            return;
        }
        if (!asyncQueue.offerWithBackpressure(task, vkThread, FENCE_TIMEOUT_NANOS)) {
            recordVulkanError(VK10.VK_TIMEOUT, "asyncQueue.offerWithBackpressure");
            deviceLost = true;
            throw new VulkanFatalException(VK10.VK_TIMEOUT, "asyncQueue(GPU bloqueada)");
        }
        if (vkParked) {
            LockSupport.unpark(vkThread);
        }
    }

    public void drainAsync() {
        if (shutdown || device == null || isOnVkThread()) return;
        if (deviceLost) {
            throw asFatal("drainAsync");
        }
        if (asyncQueue.isEmpty() && !vkBusy) return;
        runSync(() -> { });
    }

    public void runSync(Runnable task) {
        if (shutdown || device == null) return;
        if (isOnVkThread()) {
            task.run();
            return;
        }
        if (deviceLost) {
            throw asFatal("runSync");
        }
        long timeoutMs = SwingUtilities.isEventDispatchThread() ? EDT_SYNC_TIMEOUT_MS : SYNC_TIMEOUT_MS;
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        synchronized (syncLock) {
            while (pendingTask != null && !shutdown) {
                long remMs = (deadline - System.nanoTime()) / 1_000_000L;
                if (remMs <= 0L) {
                    recordVulkanError(VK10.VK_TIMEOUT, "runSync(waitPrevTask)");
                    throw new VulkanFatalException(VK10.VK_TIMEOUT, "runSync(fila ocupada)");
                }
                try {
                    syncLock.wait(Math.min(5L, remMs));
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
                long remMs = (deadline - System.nanoTime()) / 1_000_000L;
                if (remMs <= 0L) {
                    recordVulkanError(VK10.VK_TIMEOUT, "runSync(timeout " + timeoutMs + "ms, op=" + activeOperation + ")");
                    deviceLost = true;
                    throw new VulkanFatalException(VK10.VK_TIMEOUT,
                            "runSync(timeout " + timeoutMs + "ms em " + activeOperation + ")");
                }
                try {
                    syncLock.wait(Math.min(5L, remMs));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            Throwable err = pendingError;
            if (err != null) {
                if (err instanceof RuntimeException re) throw re;
                if (err instanceof Error e) throw e;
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
    public int validationErrorCount() { return validationErrors.size(); }
    public int validationWarningCount() { return validationWarnings.size(); }
    public List<String> validationErrors() { return Collections.unmodifiableList(validationErrors); }
    public List<String> validationWarnings() { return Collections.unmodifiableList(validationWarnings); }
    public boolean isClosed() { return shutdown; }
    public boolean isDeviceLost() { return deviceLost; }
    public GraphicsBackend.GpuError lastVulkanError() { return lastVulkanError; }
    public static GraphicsBackend.GpuError globalLastVulkanError() { return globalLastVulkanError; }
    public GraphicsBackend.VmaMemoryStats vmaMemoryStats() { return cachedVmaStats; }

    public String queueLockStateSummary() {
        return String.format(Locale.ROOT,
                "VK thread=%s(%s), asyncQ=%d/%d(drop=%d), syncPending=%s, op=%s, deviceLost=%s%s",
                vkThread.getName(), vkThread.getState(),
                asyncQueue.approxSize(), asyncQueue.capacity(), asyncQueue.droppedOnTimeoutCount(),
                pendingTask != null, activeOperation, deviceLost,
                lastVulkanError != null ? (", lastErr=" + lastVulkanError.formattedSummary()) : "");
    }

    /** Refreshes VMA heap budget statistics on the Vulkan thread every 5 seconds. */
    public void refreshVmaStatsIfDueOnThread() {
        long now = System.nanoTime();
        if (now - lastVmaRefreshNs >= VMA_REFRESH_INTERVAL_NS) {
            refreshVmaStatsOnThread();
        }
    }

    /** Queries VMA memory heap usage & allocation counts on the Vulkan thread (safe, cached for watchdog). */
    public void refreshVmaStatsOnThread() {
        lastVmaRefreshNs = System.nanoTime();
        if (vmaAllocator == 0L || physicalDevice == null || deviceLost) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceMemoryProperties mp = VkPhysicalDeviceMemoryProperties.malloc(stack);
            VK10.vkGetPhysicalDeviceMemoryProperties(physicalDevice, mp);
            int heaps = Math.max(1, Math.min(VK10.VK_MAX_MEMORY_HEAPS, mp.memoryHeapCount()));
            memoryHeapCount = heaps;
            VmaBudget.Buffer budgets = VmaBudget.calloc(VK10.VK_MAX_MEMORY_HEAPS, stack);
            Vma.vmaGetHeapBudgets(vmaAllocator, budgets);
            int blocks = 0;
            int allocs = 0;
            long blockBytes = 0L;
            long allocBytes = 0L;
            long usage = 0L;
            long budget = 0L;
            for (int i = 0; i < heaps; i++) {
                VmaBudget b = budgets.get(i);
                VmaStatistics st = b.statistics();
                blocks += st.blockCount();
                allocs += st.allocationCount();
                blockBytes += st.blockBytes();
                allocBytes += st.allocationBytes();
                usage += b.usage();
                budget += b.budget();
            }
            cachedVmaStats = new GraphicsBackend.VmaMemoryStats(
                    true, blocks, allocs, blockBytes, allocBytes, usage, budget);
        } catch (Throwable ignored) { }
    }

    public void recordVulkanError(int vkResult, String op) {
        GraphicsBackend.GpuError err = new GraphicsBackend.GpuError(
                vkResult,
                vkResultName(vkResult),
                op != null ? op : "unknown",
                ERR_TIME.format(LocalTime.now()),
                vkResult == VK10.VK_ERROR_DEVICE_LOST || vkResult == VK10.VK_TIMEOUT,
                vkResult == VK10.VK_ERROR_OUT_OF_HOST_MEMORY || vkResult == VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY);
        this.lastVulkanError = err;
        globalLastVulkanError = err;
    }

    public void checkInstance(int vkResult, String op) {
        if (vkResult == VK10.VK_SUCCESS) return;
        recordVulkanError(vkResult, op);
        if (isFatalResult(vkResult)) {
            deviceLost = true;
            VulkanFatalException vfe = new VulkanFatalException(vkResult, op);
            fatalGpuError = vfe;
            throw vfe;
        }
        throw new IllegalStateException("Vulkan " + op + " falhou: " + vkResultName(vkResult) + " (VkResult=" + vkResult + ")");
    }

    private VulkanFatalException asFatal(String op) {
        if (fatalGpuError instanceof VulkanFatalException vfe) {
            return vfe;
        }
        int code = lastVulkanError != null ? lastVulkanError.code() : VK10.VK_ERROR_DEVICE_LOST;
        return new VulkanFatalException(code, op);
    }

    public static boolean isFatalResult(int vkResult) {
        return vkResult == VK10.VK_ERROR_DEVICE_LOST
                || vkResult == VK10.VK_ERROR_OUT_OF_HOST_MEMORY
                || vkResult == VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY
                || vkResult == VK10.VK_TIMEOUT;
    }

    public static String vkResultName(int vkResult) {
        return switch (vkResult) {
            case VK10.VK_SUCCESS -> "VK_SUCCESS";
            case VK10.VK_NOT_READY -> "VK_NOT_READY";
            case VK10.VK_TIMEOUT -> "VK_TIMEOUT";
            case VK10.VK_ERROR_OUT_OF_HOST_MEMORY -> "VK_ERROR_OUT_OF_HOST_MEMORY";
            case VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY -> "VK_ERROR_OUT_OF_DEVICE_MEMORY";
            case VK10.VK_ERROR_INITIALIZATION_FAILED -> "VK_ERROR_INITIALIZATION_FAILED";
            case VK10.VK_ERROR_DEVICE_LOST -> "VK_ERROR_DEVICE_LOST";
            case VK10.VK_ERROR_MEMORY_MAP_FAILED -> "VK_ERROR_MEMORY_MAP_FAILED";
            case KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR -> "VK_ERROR_OUT_OF_DATE_KHR";
            case KHRSwapchain.VK_SUBOPTIMAL_KHR -> "VK_SUBOPTIMAL_KHR";
            case KHRSurface.VK_ERROR_SURFACE_LOST_KHR -> "VK_ERROR_SURFACE_LOST_KHR";
            default -> "VK_RESULT_" + vkResult;
        };
    }

    public static void check(int vkResult, String op) {
        if (vkResult != VK10.VK_SUCCESS) {
            GraphicsBackend.GpuError err = new GraphicsBackend.GpuError(
                    vkResult,
                    vkResultName(vkResult),
                    op != null ? op : "unknown",
                    ERR_TIME.format(LocalTime.now()),
                    vkResult == VK10.VK_ERROR_DEVICE_LOST || vkResult == VK10.VK_TIMEOUT,
                    vkResult == VK10.VK_ERROR_OUT_OF_HOST_MEMORY || vkResult == VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY);
            globalLastVulkanError = err;
            if (isFatalResult(vkResult)) {
                throw new VulkanFatalException(vkResult, op);
            }
            throw new IllegalStateException("Vulkan " + op + " falhou: " + vkResultName(vkResult) + " (VkResult=" + vkResult + ")");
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
                if (debugMessenger != VK10.VK_NULL_HANDLE) {
                    EXTDebugUtils.vkDestroyDebugUtilsMessengerEXT(instance, debugMessenger, null);
                    debugMessenger = VK10.VK_NULL_HANDLE;
                }
                VK10.vkDestroyInstance(instance, null);
                instance = null;
            }
            if (debugCallback != null) {
                debugCallback.free();
                debugCallback = null;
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
