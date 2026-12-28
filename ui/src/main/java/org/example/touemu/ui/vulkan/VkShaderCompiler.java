package org.example.touemu.ui.vulkan;

import org.example.touemu.core.CoreThreadPolicy;
import org.example.touemu.core.FastHash;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-process GLSL 450 -> SPIR-V compiler built on LWJGL {@code shaderc} (zero external binaries),
 * backed by a persistent SPIR-V disk cache ({@code ~/.emulador/shader-cache/vk-spv/}) and a
 * bounded low-priority background pool (1 thread on 4-core CPUs, max 2 on larger CPUs) for
 * asynchronous specialized shader compilation while the uber-shader renders stutter-free.
 */
public final class VkShaderCompiler implements AutoCloseable {
    private static final AtomicInteger WORKER_SEQ = new AtomicInteger(1);

    private final Path spvCacheDir;
    private final long compilerHandle;
    private final long optionsHandle;
    private final ConcurrentHashMap<String, byte[]> memoryCache = new ConcurrentHashMap<>();
    private final ExecutorService asyncPool;
    private final AtomicInteger compiledCount = new AtomicInteger();
    private final AtomicInteger diskCacheHits = new AtomicInteger();
    private volatile boolean closed;

    public VkShaderCompiler() {
        this(defaultCacheDir());
    }

    public VkShaderCompiler(Path spvCacheDir) {
        this.spvCacheDir = spvCacheDir;
        try {
            Files.createDirectories(spvCacheDir);
        } catch (IOException ignored) { }
        this.compilerHandle = Shaderc.shaderc_compiler_initialize();
        this.optionsHandle = Shaderc.shaderc_compile_options_initialize();
        if (this.optionsHandle != 0L) {
            Shaderc.shaderc_compile_options_set_optimization_level(
                    optionsHandle, Shaderc.shaderc_optimization_level_performance);
            Shaderc.shaderc_compile_options_set_target_env(
                    optionsHandle, Shaderc.shaderc_target_env_vulkan, Shaderc.shaderc_env_version_vulkan_1_1);
        }
        int workers = CoreThreadPolicy.maxBackgroundWorkers(); // 1 on 4-core i3, max 2
        this.asyncPool = Executors.newFixedThreadPool(workers, r -> {
            Thread t = new Thread(r, "TouEmu-VK-Shader-" + WORKER_SEQ.getAndIncrement());
            t.setDaemon(true);
            CoreThreadPolicy.applyBackgroundPriority(t);
            return t;
        });
    }

    public static Path defaultCacheDir() {
        return Path.of(System.getProperty("user.home", "."), ".emulador", "shader-cache", "vk-spv");
    }

    /** Compiles GLSL 450 source to SPIR-V bytes, serving from memory or disk cache when present. */
    public byte[] compileGlslToSpirv(String consoleId, String key, int shaderKind, String glslSource) {
        byte[] srcBytes = glslSource.getBytes(StandardCharsets.UTF_8);
        long srcHash = FastHash.hashBytes64(srcBytes, 0, srcBytes.length, 0x564B_5350_5601L ^ shaderKind);
        String cacheKey = consoleId + "_" + sanitize(key) + "_" + Long.toHexString(srcHash);

        byte[] mem = memoryCache.get(cacheKey);
        if (mem != null) return mem;

        Path diskFile = spvCacheDir.resolve(cacheKey + ".spv");
        if (Files.isRegularFile(diskFile)) {
            try {
                byte[] diskBytes = Files.readAllBytes(diskFile);
                if (isValidSpirv(diskBytes)) {
                    memoryCache.put(cacheKey, diskBytes);
                    diskCacheHits.incrementAndGet();
                    return diskBytes;
                }
            } catch (IOException ignored) { }
        }

        if (closed || compilerHandle == 0L) {
            throw new IllegalStateException("Shaderc compiler indisponível.");
        }
        long result = Shaderc.shaderc_compile_into_spv(
                compilerHandle, glslSource, shaderKind, cacheKey + ".glsl", "main", optionsHandle);
        if (result == 0L) {
            throw new IllegalStateException("shaderc_compile_into_spv retornou nulo para " + key);
        }
        try {
            int status = Shaderc.shaderc_result_get_compilation_status(result);
            if (status != Shaderc.shaderc_compilation_status_success) {
                String err = Shaderc.shaderc_result_get_error_message(result);
                throw new IllegalStateException("Erro SPIR-V em " + key + ": " + err);
            }
            ByteBuffer spvBuf = Shaderc.shaderc_result_get_bytes(result);
            if (spvBuf == null || spvBuf.remaining() < 20) {
                throw new IllegalStateException("SPIR-V vazio para " + key);
            }
            byte[] out = new byte[spvBuf.remaining()];
            spvBuf.get(out);
            memoryCache.put(cacheKey, out);
            compiledCount.incrementAndGet();
            writeAtomic(diskFile, out);
            return out;
        } finally {
            Shaderc.shaderc_result_release(result);
        }
    }

    /** Creates a {@code VkShaderModule} from SPIR-V bytes on the given Vulkan device. */
    public static long createShaderModule(VkContext ctx, byte[] spirv) {
        ByteBuffer nativeBuf = MemoryUtil.memAlloc(spirv.length);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            nativeBuf.put(spirv).flip();
            VkShaderModuleCreateInfo info = VkShaderModuleCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO)
                    .pCode(nativeBuf);
            LongBuffer pMod = stack.mallocLong(1);
            VkContext.check(VK10.vkCreateShaderModule(ctx.device(), info, null, pMod), "vkCreateShaderModule");
            return pMod.get(0);
        } finally {
            MemoryUtil.memFree(nativeBuf);
        }
    }

    /** Submits a low-priority background task (e.g. specialized SPIR-V + VkPipeline compilation). */
    public void submitBackground(Runnable task) {
        if (!closed && task != null) {
            try {
                asyncPool.execute(task);
            } catch (Throwable ignored) { }
        }
    }

    public int compiledCount() { return compiledCount.get(); }
    public int diskCacheHits() { return diskCacheHits.get(); }
    public int cachedCount() { return memoryCache.size(); }

    public static boolean isValidSpirv(byte[] data) {
        if (data == null || data.length < 20 || (data.length & 3) != 0) return false;
        // Official Khronos SPIR-V magic number: 0x07230203 (little-endian)
        int magic = (data[0] & 0xFF) | ((data[1] & 0xFF) << 8)
                | ((data[2] & 0xFF) << 16) | ((data[3] & 0xFF) << 24);
        return magic == 0x07230203;
    }

    private static void writeAtomic(Path dst, byte[] data) {
        try {
            Path tmp = dst.resolveSibling(dst.getFileName() + ".tmp");
            Files.write(tmp, data);
            Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ignored) { }
    }

    private static String sanitize(String s) {
        if (s == null || s.isBlank()) return "shader";
        StringBuilder sb = new StringBuilder(Math.min(48, s.length()));
        for (int i = 0; i < s.length() && sb.length() < 48; i++) {
            char c = s.charAt(i);
            sb.append(Character.isLetterOrDigit(c) || c == '_' || c == '-' ? c : '_');
        }
        return sb.toString();
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        asyncPool.shutdownNow();
        if (optionsHandle != 0L) Shaderc.shaderc_compile_options_release(optionsHandle);
        if (compilerHandle != 0L) Shaderc.shaderc_compiler_release(compilerHandle);
    }
}
