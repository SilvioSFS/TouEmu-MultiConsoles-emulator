/* SPDX-License-Identifier: MIT */
/*
 * TouEmu clean-room native Vulkan 1.1+ loader & hardware probe (MIT).
 * Dynamically loads libvulkan.so.1 (Linux/Android) or vulkan-1.dll (Windows)
 * using only public Khronos Vulkan C ABI definitions — zero compile-time SDK
 * dependency for CI runners, while fully compatible with Mesa RADV (RX 580),
 * Windows GPU drivers, and Android NDK API 28+.
 */
#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#if defined(_WIN32)
#  define WIN32_LEAN_AND_MEAN
#  include <windows.h>
   typedef HMODULE vk_lib_t;
#  define VK_CALL __stdcall
static vk_lib_t vk_open_lib(void) { return LoadLibraryA("vulkan-1.dll"); }
static void *vk_sym(vk_lib_t lib, const char *name) { return (void *)GetProcAddress(lib, name); }
static void vk_close_lib(vk_lib_t lib) { if (lib) FreeLibrary(lib); }
#else
#  include <dlfcn.h>
   typedef void *vk_lib_t;
#  define VK_CALL
static vk_lib_t vk_open_lib(void) {
    vk_lib_t h = dlopen("libvulkan.so.1", RTLD_NOW | RTLD_LOCAL);
    if (!h) h = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    return h;
}
static void *vk_sym(vk_lib_t lib, const char *name) { return dlsym(lib, name); }
static void vk_close_lib(vk_lib_t lib) { if (lib) dlclose(lib); }
#endif

/* Minimal Khronos Vulkan 1.3 C ABI declarations (public Khronos specification). */
typedef int32_t  VkResult;
typedef uint32_t VkFlags;
typedef uint64_t VkDeviceSize;
typedef void    *VkInstance;
typedef void    *VkPhysicalDevice;

#define VK_SUCCESS 0
#define VK_STRUCTURE_TYPE_APPLICATION_INFO     0
#define VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO 1
#define VK_MAKE_API_VERSION(v, maj, min, pat) ((((uint32_t)(v)) << 29) | (((uint32_t)(maj)) << 22) | (((uint32_t)(min)) << 12) | ((uint32_t)(pat)))
#define VK_API_VERSION_MAJOR(v) (((uint32_t)(v) >> 22) & 0x7FU)
#define VK_API_VERSION_MINOR(v) (((uint32_t)(v) >> 12) & 0x3FFU)
#define VK_API_VERSION_PATCH(v) ((uint32_t)(v) & 0xFFFU)

#define VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU 1
#define VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU   2
#define VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU    3
#define VK_PHYSICAL_DEVICE_TYPE_CPU            4

#define VK_QUEUE_GRAPHICS_BIT 0x00000001U
#define VK_QUEUE_COMPUTE_BIT  0x00000002U
#define VK_QUEUE_TRANSFER_BIT 0x00000004U
#define VK_MEMORY_HEAP_DEVICE_LOCAL_BIT 0x00000001U

typedef struct {
    uint32_t    sType;
    const void *pNext;
    const char *pApplicationName;
    uint32_t    applicationVersion;
    const char *pEngineName;
    uint32_t    engineVersion;
    uint32_t    apiVersion;
} VkApplicationInfo;

typedef struct {
    uint32_t                 sType;
    const void              *pNext;
    VkFlags                  flags;
    const VkApplicationInfo *pApplicationInfo;
    uint32_t                 enabledLayerCount;
    const char *const       *ppEnabledLayerNames;
    uint32_t                 enabledExtensionCount;
    const char *const       *ppEnabledExtensionNames;
} VkInstanceCreateInfo;

typedef struct {
    uint32_t apiVersion;
    uint32_t driverVersion;
    uint32_t vendorID;
    uint32_t deviceID;
    uint32_t deviceType;
    char     deviceName[256];
    uint8_t  pipelineCacheUUID[16];
    uint8_t  limitsAndSparsePad[1024]; /* Oversized safe padding for VkPhysicalDeviceLimits + SparseProperties */
} VkPhysicalDevicePropertiesHead;

typedef struct {
    uint32_t width;
    uint32_t height;
    uint32_t depth;
} VkExtent3D;

typedef struct {
    VkFlags    queueFlags;
    uint32_t   queueCount;
    uint32_t   timestampValidBits;
    VkExtent3D minImageTransferGranularity;
} VkQueueFamilyProperties;

typedef struct {
    VkFlags  propertyFlags;
    uint32_t heapIndex;
} VkMemoryType;

typedef struct {
    VkDeviceSize size;
    VkFlags      flags;
} VkMemoryHeap;

typedef struct {
    uint32_t     memoryTypeCount;
    VkMemoryType memoryTypes[32];
    uint32_t     memoryHeapCount;
    VkMemoryHeap memoryHeaps[16];
} VkPhysicalDeviceMemoryProperties;

typedef struct {
    char     extensionName[256];
    uint32_t specVersion;
} VkExtensionProperties;

typedef void *(VK_CALL *PFN_vkGetInstanceProcAddr)(VkInstance, const char *);
typedef VkResult (VK_CALL *PFN_vkCreateInstance)(const VkInstanceCreateInfo *, const void *, VkInstance *);
typedef void (VK_CALL *PFN_vkDestroyInstance)(VkInstance, const void *);
typedef VkResult (VK_CALL *PFN_vkEnumerateInstanceVersion)(uint32_t *);
typedef VkResult (VK_CALL *PFN_vkEnumeratePhysicalDevices)(VkInstance, uint32_t *, VkPhysicalDevice *);
typedef void (VK_CALL *PFN_vkGetPhysicalDeviceProperties)(VkPhysicalDevice, void *);
typedef void (VK_CALL *PFN_vkGetPhysicalDeviceQueueFamilyProperties)(VkPhysicalDevice, uint32_t *, VkQueueFamilyProperties *);
typedef void (VK_CALL *PFN_vkGetPhysicalDeviceMemoryProperties)(VkPhysicalDevice, VkPhysicalDeviceMemoryProperties *);
typedef VkResult (VK_CALL *PFN_vkEnumerateDeviceExtensionProperties)(VkPhysicalDevice, const char *, uint32_t *, VkExtensionProperties *);

static const char *device_type_name(uint32_t t) {
    switch (t) {
        case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU:   return "DISCRETE";
        case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU: return "INTEGRATED";
        case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU:    return "VIRTUAL";
        case VK_PHYSICAL_DEVICE_TYPE_CPU:            return "CPU";
        default:                                     return "OTHER";
    }
}

static int device_rank(uint32_t t) {
    switch (t) {
        case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU:   return 4;
        case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU: return 3;
        case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU:    return 2;
        case VK_PHYSICAL_DEVICE_TYPE_CPU:            return 1;
        default:                                     return 0;
    }
}

JNIEXPORT jstring JNICALL Java_org_emu_core_NativeVulkan_nativeProbe(JNIEnv *env, jclass clazz) {
    (void)clazz;
    vk_lib_t lib = vk_open_lib();
    if (!lib) {
        return (*env)->NewStringUTF(env, "UNAVAILABLE|libvulkan não encontrada");
    }

    PFN_vkGetInstanceProcAddr getProc =
            (PFN_vkGetInstanceProcAddr)vk_sym(lib, "vkGetInstanceProcAddr");
    if (!getProc) {
        vk_close_lib(lib);
        return (*env)->NewStringUTF(env, "UNAVAILABLE|vkGetInstanceProcAddr ausente");
    }

    PFN_vkCreateInstance createInstance = (PFN_vkCreateInstance)getProc(NULL, "vkCreateInstance");
    PFN_vkEnumerateInstanceVersion enumVer = (PFN_vkEnumerateInstanceVersion)getProc(NULL, "vkEnumerateInstanceVersion");
    if (!createInstance) {
        vk_close_lib(lib);
        return (*env)->NewStringUTF(env, "UNAVAILABLE|vkCreateInstance ausente");
    }

    uint32_t loaderVer = VK_MAKE_API_VERSION(0, 1, 0, 0);
    if (enumVer) {
        enumVer(&loaderVer);
    }

    VkApplicationInfo appInfo;
    memset(&appInfo, 0, sizeof(appInfo));
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "TouEmu";
    appInfo.applicationVersion = VK_MAKE_API_VERSION(0, 1, 0, 0);
    appInfo.pEngineName = "TouEmuVk";
    appInfo.engineVersion = VK_MAKE_API_VERSION(0, 1, 0, 0);
    appInfo.apiVersion = (VK_API_VERSION_MAJOR(loaderVer) > 1 || VK_API_VERSION_MINOR(loaderVer) >= 1)
            ? VK_MAKE_API_VERSION(0, 1, 1, 0)
            : VK_MAKE_API_VERSION(0, 1, 0, 0);

    VkInstanceCreateInfo createInfo;
    memset(&createInfo, 0, sizeof(createInfo));
    createInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    createInfo.pApplicationInfo = &appInfo;

    VkInstance instance = NULL;
    VkResult res = createInstance(&createInfo, NULL, &instance);
    if (res != VK_SUCCESS || !instance) {
        char err[128];
        snprintf(err, sizeof(err), "UNAVAILABLE|vkCreateInstance falhou (%d)", (int)res);
        vk_close_lib(lib);
        return (*env)->NewStringUTF(env, err);
    }

    PFN_vkDestroyInstance destroyInstance =
            (PFN_vkDestroyInstance)getProc(instance, "vkDestroyInstance");
    PFN_vkEnumeratePhysicalDevices enumDevs =
            (PFN_vkEnumeratePhysicalDevices)getProc(instance, "vkEnumeratePhysicalDevices");
    PFN_vkGetPhysicalDeviceProperties getProps =
            (PFN_vkGetPhysicalDeviceProperties)getProc(instance, "vkGetPhysicalDeviceProperties");
    PFN_vkGetPhysicalDeviceQueueFamilyProperties getQueues =
            (PFN_vkGetPhysicalDeviceQueueFamilyProperties)getProc(instance, "vkGetPhysicalDeviceQueueFamilyProperties");
    PFN_vkGetPhysicalDeviceMemoryProperties getMem =
            (PFN_vkGetPhysicalDeviceMemoryProperties)getProc(instance, "vkGetPhysicalDeviceMemoryProperties");
    PFN_vkEnumerateDeviceExtensionProperties enumExt =
            (PFN_vkEnumerateDeviceExtensionProperties)getProc(instance, "vkEnumerateDeviceExtensionProperties");

    uint32_t devCount = 0;
    if (!enumDevs || !getProps || enumDevs(instance, &devCount, NULL) != VK_SUCCESS || devCount == 0) {
        if (destroyInstance) destroyInstance(instance, NULL);
        vk_close_lib(lib);
        return (*env)->NewStringUTF(env, "UNAVAILABLE|nenhuma GPU Vulkan física encontrada");
    }
    if (devCount > 16) devCount = 16;
    VkPhysicalDevice devs[16];
    if (enumDevs(instance, &devCount, devs) != VK_SUCCESS || devCount == 0) {
        if (destroyInstance) destroyInstance(instance, NULL);
        vk_close_lib(lib);
        return (*env)->NewStringUTF(env, "UNAVAILABLE|falha ao listar GPUs Vulkan");
    }

    VkPhysicalDevice bestDev = devs[0];
    VkPhysicalDevicePropertiesHead bestProps;
    memset(&bestProps, 0, sizeof(bestProps));
    getProps(bestDev, &bestProps);
    int bestRank = device_rank(bestProps.deviceType);

    for (uint32_t i = 1; i < devCount; i++) {
        VkPhysicalDevicePropertiesHead p;
        memset(&p, 0, sizeof(p));
        getProps(devs[i], &p);
        int rank = device_rank(p.deviceType);
        if (rank > bestRank) {
            bestRank = rank;
            bestDev = devs[i];
            bestProps = p;
        }
    }

    int gfxQueue = -1;
    int xferQueue = -1;
    if (getQueues) {
        uint32_t qCount = 0;
        getQueues(bestDev, &qCount, NULL);
        if (qCount > 32) qCount = 32;
        VkQueueFamilyProperties qProps[32];
        if (qCount > 0) {
            getQueues(bestDev, &qCount, qProps);
            for (uint32_t i = 0; i < qCount; i++) {
                if (gfxQueue < 0 && (qProps[i].queueFlags & VK_QUEUE_GRAPHICS_BIT)) {
                    gfxQueue = (int)i;
                }
                if ((qProps[i].queueFlags & VK_QUEUE_TRANSFER_BIT) &&
                    !(qProps[i].queueFlags & VK_QUEUE_GRAPHICS_BIT)) {
                    xferQueue = (int)i;
                }
            }
            if (xferQueue < 0) xferQueue = gfxQueue;
        }
    }

    uint64_t vramMiB = 0;
    if (getMem) {
        VkPhysicalDeviceMemoryProperties mp;
        memset(&mp, 0, sizeof(mp));
        getMem(bestDev, &mp);
        uint32_t hc = mp.memoryHeapCount > 16 ? 16 : mp.memoryHeapCount;
        for (uint32_t i = 0; i < hc; i++) {
            if (mp.memoryHeaps[i].flags & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) {
                vramMiB += mp.memoryHeaps[i].size / (1024ULL * 1024ULL);
            }
        }
    }

    int hasDynRender = (VK_API_VERSION_MAJOR(bestProps.apiVersion) > 1 ||
                        VK_API_VERSION_MINOR(bestProps.apiVersion) >= 3) ? 1 : 0;
    int hasGpl = 0;
    int hasDescIdx = (VK_API_VERSION_MAJOR(bestProps.apiVersion) > 1 ||
                      VK_API_VERSION_MINOR(bestProps.apiVersion) >= 2) ? 1 : 0;

    if (enumExt) {
        uint32_t extCount = 0;
        if (enumExt(bestDev, NULL, &extCount, NULL) == VK_SUCCESS && extCount > 0 && extCount <= 2048) {
            VkExtensionProperties *exts = (VkExtensionProperties *)calloc(extCount, sizeof(VkExtensionProperties));
            if (exts) {
                if (enumExt(bestDev, NULL, &extCount, exts) == VK_SUCCESS) {
                    for (uint32_t i = 0; i < extCount; i++) {
                        if (strcmp(exts[i].extensionName, "VK_KHR_dynamic_rendering") == 0) hasDynRender = 1;
                        else if (strcmp(exts[i].extensionName, "VK_EXT_graphics_pipeline_library") == 0) hasGpl = 1;
                        else if (strcmp(exts[i].extensionName, "VK_EXT_descriptor_indexing") == 0) hasDescIdx = 1;
                    }
                }
                free(exts);
            }
        }
    }

    /* Sanitize pipe characters in GPU name */
    bestProps.deviceName[255] = '\0';
    for (int i = 0; bestProps.deviceName[i]; i++) {
        if (bestProps.deviceName[i] == '|') bestProps.deviceName[i] = ' ';
    }

    char out[512];
    snprintf(out, sizeof(out), "OK|%s|%u.%u.%u|%s|%llu|%d|%d|%d|%d|%d",
             bestProps.deviceName,
             VK_API_VERSION_MAJOR(bestProps.apiVersion),
             VK_API_VERSION_MINOR(bestProps.apiVersion),
             VK_API_VERSION_PATCH(bestProps.apiVersion),
             device_type_name(bestProps.deviceType),
             (unsigned long long)vramMiB,
             gfxQueue, xferQueue, hasDynRender, hasGpl, hasDescIdx);

    if (destroyInstance) destroyInstance(instance, NULL);
    vk_close_lib(lib);
    return (*env)->NewStringUTF(env, out);
}
