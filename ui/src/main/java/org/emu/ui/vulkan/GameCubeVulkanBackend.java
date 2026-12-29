package org.emu.ui.vulkan;

import org.emu.core.GraphicsBackend;
import org.emu.gamecube.FlipperGlBackend;
import org.emu.gamecube.FlipperGpu;
import org.emu.gamecube.FlipperShaderGen;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkAttachmentDescription;
import org.lwjgl.vulkan.VkAttachmentReference;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.lwjgl.vulkan.VkOffset2D;
import org.lwjgl.vulkan.VkPipelineColorBlendAttachmentState;
import org.lwjgl.vulkan.VkPipelineColorBlendStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDepthStencilStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDynamicStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineInputAssemblyStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineMultisampleStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRasterizationStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPipelineVertexInputStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineViewportStateCreateInfo;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderPassBeginInfo;
import org.lwjgl.vulkan.VkRenderPassCreateInfo;
import org.lwjgl.vulkan.VkSubpassDescription;
import org.lwjgl.vulkan.VkVertexInputAttributeDescription;
import org.lwjgl.vulkan.VkVertexInputBindingDescription;
import org.lwjgl.vulkan.VkViewport;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Native Vulkan 1.1+ backend for the Nintendo GameCube Flipper GPU (clean-room MIT):
 * <ul>
 *   <li>2–3 frames in flight with VMA-backed EFB/XFB images, persistent staging ring, and
 *       per-frame descriptor pools;</li>
 *   <li>GLSL 450 -> SPIR-V compilation via LWJGL {@code shaderc} with persistent SPIR-V and
 *       {@code VkPipelineCache} disk caching;</li>
 *   <li>Immediate 16-stage TEV uber-shader (zero stutter) paired with low-priority background
 *       compilation of specialized TEV pipelines;</li>
 *   <li>Race-free emulation-thread texture hashing/decoding covering all 11 Flipper texture
 *       formats + TLUT across all 8 texture units, hardware scissor, alpha compare, and fog;</li>
 *   <li>GPU-only EFB->XFB {@code vkCmdBlitImage} and optional direct GLFW Vulkan swapchain
 *       presentation (zero per-frame CPU readback) or async VMA readback ring for Swing/headless.</li>
 * </ul>
 */
public final class GameCubeVulkanBackend implements FlipperGlBackend, GraphicsBackend {
    private static final int FLOATS_PER_VERTEX = 9; // x, y, z, r, g, b, a, u, v
    private static final int VERTEX_STRIDE = FLOATS_PER_VERTEX * Float.BYTES;
    private static final int MAX_TRIANGLES = 8192;
    private static final int ASYNC_SLOTS = 16;
    private static final int TEX_CACHE_CAP = 512;
    private static final int MAX_DESC_SETS_PER_FRAME = 4096;
    // UBO std140 size: header(16) + colEnv(64) + alpEnv(64) + tref(64) + ksel(32) + tevReg(64) + konst(64) + uvScale(64) + fogColor(16) + fogParams(16) = 464 B -> 512 B aligned
    private static final int UBO_SIZE_BYTES = 512;

    private static final String VK_VERTEX_SHADER = """
            #version 450
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec4 aColor;
            layout(location = 2) in vec2 aUv;
            layout(location = 0) out vec4 vColor;
            layout(location = 1) out vec2 vUv;
            void main() {
                float ndcX = (aPos.x / 320.0) - 1.0;
                float ndcY = (aPos.y / 264.0) - 1.0;
                float ndcZ = clamp(aPos.z, 0.0, 1.0);
                gl_Position = vec4(ndcX, ndcY, ndcZ, 1.0);
                vColor = aColor;
                vUv = aUv;
            }
            """;

    private static final String VK_UBER_FRAGMENT_SHADER = """
            #version 450
            layout(location = 0) in vec4 vColor;
            layout(location = 1) in vec2 vUv;
            layout(location = 0) out vec4 fragColor;

            layout(std140, set = 0, binding = 0) uniform GcUbo {
                ivec4 uHeader;      // x=numStages, y=texPresent, z=alphaComp, w=fogType
                ivec4 uColEnv[4];   // 16 ints
                ivec4 uAlpEnv[4];   // 16 ints
                ivec4 uTref[4];     // 16 ints
                ivec4 uKsel[2];     // 8 ints
                vec4  uTevReg[4];
                vec4  uKonst[4];
                vec4  uUvScale[4];  // packed pairs: [i>>1].xy or .zw
                vec4  uFogColor;    // rgb
                vec4  uFogParams;   // x=A, y=C
            } ubo;

            layout(set = 0, binding = 1) uniform sampler2D uTex[8];

            int get16(ivec4 arr[4], int i) {
                ivec4 v = arr[i >> 2];
                int c = i & 3;
                if (c == 0) return v.x;
                if (c == 1) return v.y;
                if (c == 2) return v.z;
                return v.w;
            }

            int get8(ivec4 arr[2], int i) {
                ivec4 v = arr[i >> 2];
                int c = i & 3;
                if (c == 0) return v.x;
                if (c == 1) return v.y;
                if (c == 2) return v.z;
                return v.w;
            }

            vec2 getUvScale(int idx) {
                vec4 p = ubo.uUvScale[idx >> 1];
                return ((idx & 1) == 0) ? p.xy : p.zw;
            }

            bool evalAlphaCmp(int alpha8, int ref8, int op) {
                if (op == 0) return false;
                if (op == 1) return alpha8 < ref8;
                if (op == 2) return alpha8 == ref8;
                if (op == 3) return alpha8 <= ref8;
                if (op == 4) return alpha8 > ref8;
                if (op == 5) return alpha8 != ref8;
                if (op == 6) return alpha8 >= ref8;
                return true;
            }

            bool passAlphaCompare(float aFloat) {
                int ac = ubo.uHeader.z;
                int c0 = (ac >> 16) & 7;
                int c1 = (ac >> 19) & 7;
                int logic = (ac >> 22) & 3;
                if (c0 == 7 && c1 == 7 && logic == 0) return true;
                int a8 = int(clamp(aFloat, 0.0, 1.0) * 255.0 + 0.5);
                bool r0 = evalAlphaCmp(a8, ac & 255, c0);
                bool r1 = evalAlphaCmp(a8, (ac >> 8) & 255, c1);
                if (logic == 0) return r0 && r1;
                if (logic == 1) return r0 || r1;
                if (logic == 2) return r0 != r1;
                return r0 == r1;
            }

            vec3 applyFlipperFog(vec3 col) {
                int ft = ubo.uHeader.w;
                if (ft == 0) return col;
                float z = clamp(gl_FragCoord.z, 0.0, 1.0);
                float f = clamp(ubo.uFogParams.x * z - ubo.uFogParams.y, 0.0, 1.0);
                if (ft == 4) f = 1.0 - exp2(-8.0 * f);
                else if (ft == 5) f = 1.0 - exp2(-8.0 * f * f);
                else if (ft == 6) f = exp2(-8.0 * (1.0 - f));
                else if (ft == 7) { float inv = 1.0 - f; f = exp2(-8.0 * inv * inv); }
                return mix(col, ubo.uFogColor.rgb, clamp(f, 0.0, 1.0));
            }

            vec4 sampleMap(int m, vec2 uv) {
                int idx = m & 7;
                if ((ubo.uHeader.y & (1 << idx)) == 0) return vec4(1.0);
                vec2 suv = uv * getUvScale(idx);
                if (idx == 0) return texture(uTex[0], suv);
                if (idx == 1) return texture(uTex[1], suv);
                if (idx == 2) return texture(uTex[2], suv);
                if (idx == 3) return texture(uTex[3], suv);
                if (idx == 4) return texture(uTex[4], suv);
                if (idx == 5) return texture(uTex[5], suv);
                if (idx == 6) return texture(uTex[6], suv);
                return texture(uTex[7], suv);
            }

            vec3 selKonstRgb(int stage) {
                int ksel = get8(ubo.uKsel, stage >> 1);
                int kc = ((stage & 1) == 0) ? ((ksel >> 4) & 31) : ((ksel >> 14) & 31);
                if (kc < 8) return vec3(float(8 - kc) / 8.0);
                if (kc >= 12 && kc <= 15) return ubo.uKonst[kc - 12].rgb;
                if (kc >= 16 && kc <= 19) return vec3(ubo.uKonst[kc - 16].r);
                if (kc >= 20 && kc <= 23) return vec3(ubo.uKonst[kc - 20].g);
                if (kc >= 24 && kc <= 27) return vec3(ubo.uKonst[kc - 24].b);
                if (kc >= 28 && kc <= 31) return vec3(ubo.uKonst[kc - 28].a);
                return vec3(1.0);
            }

            float selKonstAlpha(int stage) {
                int ksel = get8(ubo.uKsel, stage >> 1);
                int ka = ((stage & 1) == 0) ? ((ksel >> 9) & 31) : ((ksel >> 19) & 31);
                if (ka < 8) return float(8 - ka) / 8.0;
                if (ka >= 16 && ka <= 19) return ubo.uKonst[ka - 16].r;
                if (ka >= 20 && ka <= 23) return ubo.uKonst[ka - 20].g;
                if (ka >= 24 && ka <= 27) return ubo.uKonst[ka - 24].b;
                if (ka >= 28 && ka <= 31) return ubo.uKonst[ka - 28].a;
                return 1.0;
            }

            vec3 selColor(int sel, vec4 prev, vec4 c1, vec4 c2, vec4 c3, vec4 tex, vec4 ras, int stage) {
                if (sel == 0) return prev.rgb;
                if (sel == 1) return vec3(prev.a);
                if (sel == 2) return c1.rgb;
                if (sel == 3) return vec3(c1.a);
                if (sel == 4) return c2.rgb;
                if (sel == 5) return vec3(c2.a);
                if (sel == 6) return c3.rgb;
                if (sel == 7) return vec3(c3.a);
                if (sel == 8) return tex.rgb;
                if (sel == 9) return vec3(tex.a);
                if (sel == 10) return ras.rgb;
                if (sel == 11) return vec3(ras.a);
                if (sel == 12) return vec3(1.0);
                if (sel == 13) return vec3(0.5);
                if (sel == 14) return selKonstRgb(stage);
                return vec3(0.0);
            }

            float selAlpha(int sel, vec4 prev, vec4 c1, vec4 c2, vec4 c3, vec4 tex, vec4 ras, int stage) {
                if (sel == 0) return prev.a;
                if (sel == 1) return c1.a;
                if (sel == 2) return c2.a;
                if (sel == 3) return c3.a;
                if (sel == 4) return tex.a;
                if (sel == 5) return ras.a;
                if (sel == 6) return selKonstAlpha(stage);
                return 0.0;
            }

            float tevScale(int sh) {
                if (sh == 1) return 2.0;
                if (sh == 2) return 4.0;
                if (sh == 3) return 0.5;
                return 1.0;
            }

            void main() {
                vec4 prev = ubo.uTevReg[0];
                vec4 c1 = ubo.uTevReg[1];
                vec4 c2 = ubo.uTevReg[2];
                vec4 c3 = ubo.uTevReg[3];
                int stages = clamp(ubo.uHeader.x, 1, 16);
                for (int s = 0; s < stages; s++) {
                    int env = get16(ubo.uColEnv, s);
                    int aenv = get16(ubo.uAlpEnv, s);
                    int tr = get16(ubo.uTref, s);
                    bool texEn = (tr & 0x40) != 0;
                    int texMap = tr & 7;
                    int rasChan = (tr >> 7) & 7;
                    vec4 ras = (rasChan == 7) ? vec4(0.0) : vColor;
                    vec4 tex = texEn ? sampleMap(texMap, vUv) : vec4(1.0);

                    vec3 a = selColor((env >> 12) & 15, prev, c1, c2, c3, tex, ras, s);
                    vec3 b = selColor((env >> 8) & 15, prev, c1, c2, c3, tex, ras, s);
                    vec3 c = selColor((env >> 4) & 15, prev, c1, c2, c3, tex, ras, s);
                    vec3 d = selColor(env & 15, prev, c1, c2, c3, tex, ras, s);
                    int bias = (env >> 16) & 3;
                    bool sub = ((env >> 18) & 1) != 0;
                    vec3 res;
                    if (bias == 3) {
                        res = d + (sub ? (a == b ? c : vec3(0.0)) : (a.r > b.r ? c : vec3(0.0)));
                    } else {
                        vec3 blend = mix(a, b, c);
                        float biasF = (bias == 1) ? 0.5 : (bias == 2 ? -0.5 : 0.0);
                        res = (d + (sub ? -blend : blend) + vec3(biasF)) * tevScale((env >> 20) & 3);
                    }
                    if (((env >> 19) & 1) != 0) res = clamp(res, 0.0, 1.0);

                    float aa = selAlpha((aenv >> 13) & 7, prev, c1, c2, c3, tex, ras, s);
                    float ab = selAlpha((aenv >> 10) & 7, prev, c1, c2, c3, tex, ras, s);
                    float ac = selAlpha((aenv >> 7) & 7, prev, c1, c2, c3, tex, ras, s);
                    float ad = selAlpha((aenv >> 4) & 7, prev, c1, c2, c3, tex, ras, s);
                    int abias = (aenv >> 16) & 3;
                    bool asub = ((aenv >> 18) & 1) != 0;
                    float ares;
                    if (abias == 3) {
                        ares = ad + (asub ? (aa == ab ? ac : 0.0) : (aa > ab ? ac : 0.0));
                    } else {
                        float ablend = mix(aa, ab, ac);
                        float abiasF = (abias == 1) ? 0.5 : (abias == 2 ? -0.5 : 0.0);
                        ares = (ad + (asub ? -ablend : ablend) + abiasF) * tevScale((aenv >> 20) & 3);
                    }
                    if (((aenv >> 19) & 1) != 0) ares = clamp(ares, 0.0, 1.0);

                    int dstC = (env >> 22) & 3;
                    if (dstC == 0) prev.rgb = res;
                    else if (dstC == 1) c1.rgb = res;
                    else if (dstC == 2) c2.rgb = res;
                    else c3.rgb = res;

                    int dstA = (aenv >> 22) & 3;
                    if (dstA == 0) prev.a = ares;
                    else if (dstA == 1) c1.a = ares;
                    else if (dstA == 2) c2.a = ares;
                    else c3.a = ares;
                }
                if (!passAlphaCompare(prev.a)) discard;
                fragColor = vec4(applyFlipperFog(clamp(prev.rgb, 0.0, 1.0)), clamp(prev.a, 0.0, 1.0));
            }
            """;

    private static final class GcPacket {
        float[] verts = new float[2048];
        final int[] bpRegs = new int[256];
        final int[] tevReg = new int[4];
        final int[] konst = new int[4];
        int texMask;
        final long[] texKey = new long[8];
        final int[] texW = new int[8];
        final int[] texH = new int[8];
        final int[] texHash = new int[8];
        final int[] texWrapS = new int[8];
        final int[] texWrapT = new int[8];
        final boolean[] texUploadNeeded = new boolean[8];
        final int[][] texPixels = new int[8][];
        final float[] uvScale = new float[16];
    }

    private final VkContext ctx;
    private final VkShaderCompiler shaderCompiler;
    private final VkPipelineCacheStore pipelineStore;
    private final VkStagingRing vertexRing;
    private final VkStagingRing uboRing;
    private final VkStagingRing texStagingRing;
    private final VkTextureCache textureCache;
    private final VkSwapchainWindow swapchainWindow;

    private final long renderPass;
    private final long descriptorSetLayout;
    private final long pipelineLayout;
    private final long[] descriptorPools;
    private final int[] descPoolUsed;
    private final long uberVertModule;
    private final long uberFragModule;

    private VkImageTarget efbTarget;
    private VkImageTarget xfbTarget;
    private volatile boolean xfbHasContent;
    private boolean renderPassOpen;
    private int renderPassSlot = -1;
    private boolean firstReadbackPending = true;

    private final Set<String> bgCompiling = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Long> specializedFragModules = new ConcurrentHashMap<>();
    private final AtomicInteger specializedCount = new AtomicInteger();

    // Zero-allocation primitive lookup caches on the Vulkan thread (eliminates per-draw String allocations)
    private static final int FAST_CACHE_SIZE = 256;
    private static final int FAST_CACHE_MASK = FAST_CACHE_SIZE - 1;
    private final long[] fastSpecHashes = new long[FAST_CACHE_SIZE];
    private final String[] fastSpecKeys = new String[FAST_CACHE_SIZE];
    private final long[] fastSpecMods = new long[FAST_CACHE_SIZE];
    private final long[] fastPipeHashes = new long[FAST_CACHE_SIZE];
    private final long[] fastPipeHandles = new long[FAST_CACHE_SIZE];

    // Zero-allocation emulation-thread open-addressing shadow of uploaded texture hashes (race-free)
    private static final int EMUL_TEX_TABLE_SIZE = 1024;
    private static final int EMUL_TEX_TABLE_MASK = EMUL_TEX_TABLE_SIZE - 1;
    private final long[] emulTexKeys = new long[EMUL_TEX_TABLE_SIZE];
    private final long[] emulTexTags = new long[EMUL_TEX_TABLE_SIZE];
    private int emulTexUsed;

    // Emulation-thread same-state draw-call batcher (merges consecutive GX draws with identical BP/TEV/tex state)
    private static final int MAX_BATCH_FLOATS = MAX_TRIANGLES * 3 * FLOATS_PER_VERTEX;
    private final GcPacket[] asyncPackets = new GcPacket[ASYNC_SLOTS];
    private final int[] scissorScratch = new int[4];
    private final VkTextureCache.TexEntry[] texEntriesScratch = new VkTextureCache.TexEntry[8];
    private int asyncSlotCursor;
    private int inFlightAsync;
    private GcPacket batchPkt;
    private int batchFloatPos;
    private int batchNumStages;
    private int batchTexGen = -1;
    private long batchedDrawMerges;
    private long flushedDrawCalls;

    // Vulkan-thread render-pass state cache (avoids redundant vkCmdBindPipeline / SetViewport / SetScissor)
    private long boundPipeline = VK10.VK_NULL_HANDLE;
    private boolean viewportBound;
    private int boundScX = -1, boundScY = -1, boundScW = -1, boundScH = -1;

    private volatile int internalScale = 1;
    private volatile boolean textureFiltering = false;
    private volatile boolean antiAliasing = false;
    private volatile boolean closed;

    private GameCubeVulkanBackend(VkContext ctx, boolean enableDirectWindow) {
        this.ctx = ctx;
        this.shaderCompiler = new VkShaderCompiler();

        long[] handles = new long[5]; // renderPass, descLayout, pipeLayout, vertMod, fragMod
        VkPipelineCacheStore[] storeBox = new VkPipelineCacheStore[1];
        VkStagingRing[] rings = new VkStagingRing[3];
        VkTextureCache[] texBox = new VkTextureCache[1];
        VkSwapchainWindow[] swapBox = new VkSwapchainWindow[1];
        long[][] poolsBox = new long[1][];

        ctx.runSync(() -> {
            storeBox[0] = new VkPipelineCacheStore(ctx, "gc");
            rings[0] = new VkStagingRing(ctx, 8 * 1024 * 1024, VK10.VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
            rings[1] = new VkStagingRing(ctx, 2 * 1024 * 1024, VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT);
            rings[2] = new VkStagingRing(ctx, 16 * 1024 * 1024, VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT);
            texBox[0] = new VkTextureCache(ctx, TEX_CACHE_CAP, rings[2]);

            handles[0] = createRenderPass();
            handles[1] = createDescriptorSetLayout();
            handles[2] = createPipelineLayout(handles[1]);

            long t0 = System.nanoTime();
            byte[] vsSpv = shaderCompiler.compileGlslToSpirv("gc", "vk_vs_v1", Shaderc.shaderc_glsl_vertex_shader, VK_VERTEX_SHADER);
            byte[] fsSpv = shaderCompiler.compileGlslToSpirv("gc", "vk_uber_fs_v1", Shaderc.shaderc_glsl_fragment_shader, VK_UBER_FRAGMENT_SHADER);
            handles[3] = VkShaderCompiler.createShaderModule(ctx, vsSpv);
            handles[4] = VkShaderCompiler.createShaderModule(ctx, fsSpv);
            ctx.recordShaderCompileNanos(System.nanoTime() - t0);

            int slots = ctx.framesInFlight();
            long[] pools = new long[slots];
            for (int i = 0; i < slots; i++) {
                pools[i] = createDescriptorPool();
            }
            poolsBox[0] = pools;

            efbTarget = new VkImageTarget(ctx, FlipperGpu.EFB_WIDTH, FlipperGpu.EFB_HEIGHT, true, handles[0]);
            xfbTarget = new VkImageTarget(ctx, 640, 480, false, VK10.VK_NULL_HANDLE);
            VkCommandBuffer cmd = ctx.ensureRecording();
            efbTarget.clear(cmd, 0xFF00_0000, 1.0f);
            xfbTarget.clear(cmd, 0xFF00_0000, 1.0f);
            ctx.submitCurrentFrame(true);
            rings[0].resetSlot(ctx.currentFrameSlot());
            rings[1].resetSlot(ctx.currentFrameSlot());
            rings[2].resetSlot(ctx.currentFrameSlot());

            if (enableDirectWindow) {
                swapBox[0] = VkSwapchainWindow.tryCreate(ctx, "TouEmu Vulkan — GameCube", 960, 720, true);
            }
            ctx.refreshVmaStatsOnThread();
        });

        this.pipelineStore = storeBox[0];
        this.vertexRing = rings[0];
        this.uboRing = rings[1];
        this.texStagingRing = rings[2];
        this.textureCache = texBox[0];
        this.swapchainWindow = swapBox[0];
        this.renderPass = handles[0];
        this.descriptorSetLayout = handles[1];
        this.pipelineLayout = handles[2];
        this.uberVertModule = handles[3];
        this.uberFragModule = handles[4];
        this.descriptorPools = poolsBox[0];
        this.descPoolUsed = new int[ctx.framesInFlight()];
        for (int i = 0; i < ASYNC_SLOTS; i++) asyncPackets[i] = new GcPacket();
        precompileCommonTevAsync();
    }

    /** Pre-compiles common Flipper TEV variants into SPIR-V asynchronously on the low-priority worker. */
    private void precompileCommonTevAsync() {
        int[][] common = {
                // 1) Pass-through vertex color (RAS0)
                { 0x0008_FFF0, 0x0008_FFC0, 0x0000 },
                // 2) Modulate TEX0 * RAS0 (standard 3D lit textured mesh)
                { 0x0008_F8AF, 0x0008_F4A0, 0x0040 },
                // 3) Replace TEX0 (2D HUD / font / menus)
                { 0x0008_FFF8, 0x0008_FF80, 0x0040 }
        };
        for (int[] cfg : common) {
            int[] bp = new int[256];
            bp[0xC0] = cfg[0];
            bp[0xC1] = cfg[1];
            bp[0x28] = cfg[2];
            int tMask = (cfg[2] & 0x40) != 0 ? 1 : 0;
            String key = FlipperShaderGen.stateKey(1, bp, tMask);
            scheduleSpecializedTevCompile(key, 1, bp, tMask);
        }
    }

    public static GameCubeVulkanBackend tryCreate(boolean directWindow) {
        VkContext ctx = VkContext.tryCreate(directWindow);
        if (ctx == null) return null;
        try {
            return new GameCubeVulkanBackend(ctx, directWindow);
        } catch (Throwable t) {
            ctx.close();
            return null;
        }
    }

    private long createRenderPass() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAttachmentDescription.Buffer atts = VkAttachmentDescription.calloc(2, stack);
            atts.get(0)
                    .format(VkImageTarget.COLOR_FORMAT)
                    .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                    .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_LOAD)
                    .storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE)
                    .stencilLoadOp(VK10.VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                    .stencilStoreOp(VK10.VK_ATTACHMENT_STORE_OP_DONT_CARE)
                    .initialLayout(VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                    .finalLayout(VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            atts.get(1)
                    .format(ctx.depthFormat())
                    .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                    .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_LOAD)
                    .storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE)
                    .stencilLoadOp(VK10.VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                    .stencilStoreOp(VK10.VK_ATTACHMENT_STORE_OP_DONT_CARE)
                    .initialLayout(VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                    .finalLayout(VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);

            VkAttachmentReference.Buffer colRef = VkAttachmentReference.calloc(1, stack)
                    .attachment(0)
                    .layout(VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            VkAttachmentReference depthRef = VkAttachmentReference.calloc(stack)
                    .attachment(1)
                    .layout(VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);

            VkSubpassDescription.Buffer sub = VkSubpassDescription.calloc(1, stack)
                    .pipelineBindPoint(VK10.VK_PIPELINE_BIND_POINT_GRAPHICS)
                    .colorAttachmentCount(1)
                    .pColorAttachments(colRef)
                    .pDepthStencilAttachment(depthRef);

            VkRenderPassCreateInfo rpInfo = VkRenderPassCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO)
                    .pAttachments(atts)
                    .pSubpasses(sub);
            LongBuffer pRp = stack.mallocLong(1);
            VkContext.check(VK10.vkCreateRenderPass(ctx.device(), rpInfo, null, pRp), "vkCreateRenderPass(GC)");
            return pRp.get(0);
        }
    }

    private long createDescriptorSetLayout() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(2, stack);
            bindings.get(0)
                    .binding(0)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                    .descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_FRAGMENT_BIT);
            bindings.get(1)
                    .binding(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(8)
                    .stageFlags(VK10.VK_SHADER_STAGE_FRAGMENT_BIT);
            VkDescriptorSetLayoutCreateInfo info = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
                    .pBindings(bindings);
            LongBuffer pLayout = stack.mallocLong(1);
            VkContext.check(VK10.vkCreateDescriptorSetLayout(ctx.device(), info, null, pLayout),
                    "vkCreateDescriptorSetLayout(GC)");
            return pLayout.get(0);
        }
    }

    private long createPipelineLayout(long descLayout) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPipelineLayoutCreateInfo info = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                    .pSetLayouts(stack.longs(descLayout));
            LongBuffer pLayout = stack.mallocLong(1);
            VkContext.check(VK10.vkCreatePipelineLayout(ctx.device(), info, null, pLayout),
                    "vkCreatePipelineLayout(GC)");
            return pLayout.get(0);
        }
    }

    private long createDescriptorPool() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(2, stack);
            sizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(MAX_DESC_SETS_PER_FRAME);
            sizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(MAX_DESC_SETS_PER_FRAME * 8);
            VkDescriptorPoolCreateInfo info = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
                    .maxSets(MAX_DESC_SETS_PER_FRAME)
                    .pPoolSizes(sizes);
            LongBuffer pPool = stack.mallocLong(1);
            VkContext.check(VK10.vkCreateDescriptorPool(ctx.device(), info, null, pPool), "vkCreateDescriptorPool(GC)");
            return pPool.get(0);
        }
    }

    private void ensureFrameStartedOnVkThread() {
        if (!ctx.isFrameRecording()) {
            int slot = ctx.currentFrameSlot();
            ctx.ensureRecording();
            vertexRing.resetSlot(slot);
            uboRing.resetSlot(slot);
            texStagingRing.resetSlot(slot);
            textureCache.collectRetired(slot);
            VK10.vkResetDescriptorPool(ctx.device(), descriptorPools[slot], 0);
            descPoolUsed[slot] = 0;
        }
    }

    private void closeRenderPassIfOpen() {
        if (renderPassOpen && ctx.isFrameRecording()) {
            VK10.vkCmdEndRenderPass(ctx.ensureRecording());
            renderPassOpen = false;
            renderPassSlot = -1;
            boundPipeline = VK10.VK_NULL_HANDLE;
            viewportBound = false;
            boundScX = boundScY = boundScW = boundScH = -1;
        }
    }

    private void ensureRenderPassOpen(VkCommandBuffer cmd) {
        if (renderPassOpen && renderPassSlot == ctx.currentFrameSlot()) return;
        efbTarget.transitionColor(cmd, VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        efbTarget.transitionDepth(cmd, VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkRenderPassBeginInfo bi = VkRenderPassBeginInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO)
                    .renderPass(renderPass)
                    .framebuffer(efbTarget.framebuffer());
            bi.renderArea().offset(VkOffset2D.calloc(stack).set(0, 0));
            bi.renderArea().extent().set(efbTarget.width(), efbTarget.height());
            VK10.vkCmdBeginRenderPass(cmd, bi, VK10.VK_SUBPASS_CONTENTS_INLINE);
            renderPassOpen = true;
            renderPassSlot = ctx.currentFrameSlot();
        }
    }

    private long getOrCreatePipelineFast(int zmode, int cmode0, long specHash, long fragMod, String specKey) {
        boolean depthTest = (zmode & 1) != 0;
        int depthFunc = (zmode >>> 1) & 7;
        boolean depthWrite = depthTest && ((zmode >>> 4) & 1) != 0;
        boolean blendEnable = (cmode0 & 1) != 0;
        int srcFactor = (cmode0 >>> 8) & 7;
        int dstFactor = (cmode0 >>> 5) & 7;
        boolean subtract = ((cmode0 >>> 11) & 1) != 0;

        long pipeHash = (fragMod != uberFragModule ? specHash : 0x55AA_9876_1234_5431L);
        long stateBits = (depthTest ? 1L : 0L)
                | ((long) depthFunc << 1)
                | ((depthWrite ? 1L : 0L) << 4)
                | ((blendEnable ? 1L : 0L) << 5)
                | ((long) srcFactor << 6)
                | ((long) dstFactor << 9)
                | ((subtract ? 1L : 0L) << 12);
        pipeHash = (pipeHash ^ (stateBits * 0x9E3779B97F4A7C15L)) * 0xBF58476D1CE4E5B9L;
        if (pipeHash == 0L) pipeHash = 1L;
        int slot = ((int) (pipeHash ^ (pipeHash >>> 32))) & FAST_CACHE_MASK;
        if (fastPipeHashes[slot] == pipeHash) {
            long p = fastPipeHandles[slot];
            if (p != VK10.VK_NULL_HANDLE) return p;
        }
        String shaderTag = (fragMod != uberFragModule && specKey != null) ? specKey : "uber";
        long pipe = getOrCreatePipeline(zmode, cmode0, shaderTag, fragMod);
        fastPipeHashes[slot] = pipeHash;
        fastPipeHandles[slot] = pipe;
        return pipe;
    }

    private long getOrCreatePipeline(int zmode, int cmode0, String shaderTag, long fragMod) {
        boolean depthTest = (zmode & 1) != 0;
        int depthFunc = (zmode >>> 1) & 7;
        boolean depthWrite = depthTest && ((zmode >>> 4) & 1) != 0;
        boolean blendEnable = (cmode0 & 1) != 0;
        int srcFactor = (cmode0 >>> 8) & 7;
        int dstFactor = (cmode0 >>> 5) & 7;
        boolean subtract = ((cmode0 >>> 11) & 1) != 0;
        String pipeKey = shaderTag + "_z" + (depthTest ? 1 : 0) + depthFunc + (depthWrite ? 1 : 0)
                + "_b" + (blendEnable ? 1 : 0) + srcFactor + dstFactor + (subtract ? 1 : 0);
        long cached = pipelineStore.getPipeline(pipeKey);
        if (cached != VK10.VK_NULL_HANDLE) return cached;

        long t0 = System.nanoTime();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
            stages.get(0)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                    .stage(VK10.VK_SHADER_STAGE_VERTEX_BIT)
                    .module(uberVertModule)
                    .pName(stack.UTF8("main"));
            stages.get(1)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                    .stage(VK10.VK_SHADER_STAGE_FRAGMENT_BIT)
                    .module(fragMod)
                    .pName(stack.UTF8("main"));

            VkVertexInputBindingDescription.Buffer binding = VkVertexInputBindingDescription.calloc(1, stack)
                    .binding(0)
                    .stride(VERTEX_STRIDE)
                    .inputRate(VK10.VK_VERTEX_INPUT_RATE_VERTEX);
            VkVertexInputAttributeDescription.Buffer attrs = VkVertexInputAttributeDescription.calloc(3, stack);
            attrs.get(0).binding(0).location(0).format(VK10.VK_FORMAT_R32G32B32_SFLOAT).offset(0);
            attrs.get(1).binding(0).location(1).format(VK10.VK_FORMAT_R32G32B32A32_SFLOAT).offset(12);
            attrs.get(2).binding(0).location(2).format(VK10.VK_FORMAT_R32G32_SFLOAT).offset(28);
            VkPipelineVertexInputStateCreateInfo vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO)
                    .pVertexBindingDescriptions(binding)
                    .pVertexAttributeDescriptions(attrs);

            VkPipelineInputAssemblyStateCreateInfo ia = VkPipelineInputAssemblyStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO)
                    .topology(VK10.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST);

            VkPipelineViewportStateCreateInfo vp = VkPipelineViewportStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO)
                    .viewportCount(1)
                    .scissorCount(1);

            VkPipelineRasterizationStateCreateInfo rast = VkPipelineRasterizationStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO)
                    .polygonMode(VK10.VK_POLYGON_MODE_FILL)
                    .cullMode(VK10.VK_CULL_MODE_NONE)
                    .frontFace(VK10.VK_FRONT_FACE_CLOCKWISE)
                    .lineWidth(1.0f);

            VkPipelineMultisampleStateCreateInfo ms = VkPipelineMultisampleStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO)
                    .rasterizationSamples(VK10.VK_SAMPLE_COUNT_1_BIT);

            VkPipelineDepthStencilStateCreateInfo ds = VkPipelineDepthStencilStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO)
                    .depthTestEnable(depthTest)
                    .depthWriteEnable(depthWrite)
                    .depthCompareOp(mapCompareOp(depthFunc));

            VkPipelineColorBlendAttachmentState.Buffer blendAtt = VkPipelineColorBlendAttachmentState.calloc(1, stack)
                    .colorWriteMask(VK10.VK_COLOR_COMPONENT_R_BIT | VK10.VK_COLOR_COMPONENT_G_BIT
                            | VK10.VK_COLOR_COMPONENT_B_BIT | VK10.VK_COLOR_COMPONENT_A_BIT)
                    .blendEnable(blendEnable)
                    .srcColorBlendFactor(mapBlendFactor(srcFactor))
                    .dstColorBlendFactor(mapBlendFactor(dstFactor))
                    .colorBlendOp(subtract ? VK10.VK_BLEND_OP_REVERSE_SUBTRACT : VK10.VK_BLEND_OP_ADD)
                    .srcAlphaBlendFactor(VK10.VK_BLEND_FACTOR_ONE)
                    .dstAlphaBlendFactor(VK10.VK_BLEND_FACTOR_ZERO)
                    .alphaBlendOp(VK10.VK_BLEND_OP_ADD);
            VkPipelineColorBlendStateCreateInfo blend = VkPipelineColorBlendStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO)
                    .pAttachments(blendAtt);

            VkPipelineDynamicStateCreateInfo dyn = VkPipelineDynamicStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO)
                    .pDynamicStates(stack.ints(VK10.VK_DYNAMIC_STATE_VIEWPORT, VK10.VK_DYNAMIC_STATE_SCISSOR));

            VkGraphicsPipelineCreateInfo.Buffer pi = VkGraphicsPipelineCreateInfo.calloc(1, stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO)
                    .pStages(stages)
                    .pVertexInputState(vertexInput)
                    .pInputAssemblyState(ia)
                    .pViewportState(vp)
                    .pRasterizationState(rast)
                    .pMultisampleState(ms)
                    .pDepthStencilState(ds)
                    .pColorBlendState(blend)
                    .pDynamicState(dyn)
                    .layout(pipelineLayout)
                    .renderPass(renderPass)
                    .subpass(0);

            LongBuffer pPipe = stack.mallocLong(1);
            VkContext.check(VK10.vkCreateGraphicsPipelines(ctx.device(), pipelineStore.handle(), pi, null, pPipe),
                    "vkCreateGraphicsPipelines(GC)");
            long pipe = pPipe.get(0);
            pipelineStore.putPipeline(pipeKey, pipe);
            ctx.recordShaderCompileNanos(System.nanoTime() - t0);
            return pipe;
        }
    }

    private void scheduleSpecializedTevCompile(String specKey, int numStages, int[] bp, int texMask) {
        if (specializedFragModules.containsKey(specKey) || !bgCompiling.add(specKey)) return;
        int[] bpCopy = bp.clone();
        shaderCompiler.submitBackground(() -> {
            try {
                // Compile branch-free specialized GLSL 450 TEV shader to SPIR-V on low-priority worker
                String glsl450 = FlipperShaderGen.generateSpecializedVulkanFragment(numStages, bpCopy, texMask);
                if (glsl450 != null) {
                    byte[] spv = shaderCompiler.compileGlslToSpirv("gc", "spec_v2_" + specKey,
                            Shaderc.shaderc_glsl_fragment_shader, glsl450);
                    ctx.submitAsync(() -> {
                        if (!closed && !specializedFragModules.containsKey(specKey)) {
                            long mod = VkShaderCompiler.createShaderModule(ctx, spv);
                            specializedFragModules.put(specKey, mod);
                            specializedCount.incrementAndGet();
                        }
                    });
                }
            } catch (Throwable ignored) { }
        });
    }

    @Override
    public void reset() {
        if (closed) return;
        batchPkt = null;
        batchFloatPos = 0;
        batchTexGen = -1;
        inFlightAsync = 0;
        clearEmulTexShadow();
        firstReadbackPending = true;
        ctx.runSync(() -> {
            closeRenderPassIfOpen();
            ctx.submitCurrentFrame(true);
            ctx.waitDeviceIdle();
            textureCache.clearAllDeferred();
            xfbHasContent = false;
            ensureFrameStartedOnVkThread();
            VkCommandBuffer cmd = ctx.ensureRecording();
            efbTarget.clear(cmd, 0xFF00_0000, 1.0f);
            xfbTarget.clear(cmd, 0xFF00_0000, 1.0f);
            ctx.submitCurrentFrame(true);
        });
    }

    @Override
    public void setQuality(int internalScale, boolean textureFiltering, boolean antiAliasing) {
        int clamped = Math.max(1, Math.min(2, internalScale));
        if (this.internalScale == clamped && this.textureFiltering == textureFiltering
                && this.antiAliasing == antiAliasing) return;
        flushBatch();
        this.internalScale = clamped;
        this.textureFiltering = textureFiltering;
        this.antiAliasing = antiAliasing;
        if (closed) return;
        ctx.runSync(() -> {
            closeRenderPassIfOpen();
            ctx.submitCurrentFrame(true);
            ctx.waitDeviceIdle();
            if (efbTarget != null) efbTarget.close();
            efbTarget = new VkImageTarget(ctx,
                    FlipperGpu.EFB_WIDTH * this.internalScale,
                    FlipperGpu.EFB_HEIGHT * this.internalScale,
                    true, renderPass);
            ensureFrameStartedOnVkThread();
            efbTarget.clear(ctx.ensureRecording(), 0xFF00_0000, 1.0f);
        });
    }

    private void clearEmulTexShadow() {
        java.util.Arrays.fill(emulTexKeys, 0L);
        emulTexUsed = 0;
    }

    private boolean emulTexMatchesAndUpdate(long key, long stateTag) {
        long k = key == 0L ? 1L : key;
        int idx = ((int) (k ^ (k >>> 32))) & EMUL_TEX_TABLE_MASK;
        for (int probe = 0; probe < 16; probe++) {
            int slot = (idx + probe) & EMUL_TEX_TABLE_MASK;
            long existing = emulTexKeys[slot];
            if (existing == k) {
                if (emulTexTags[slot] == stateTag) return true;
                emulTexTags[slot] = stateTag;
                return false;
            }
            if (existing == 0L) {
                if (emulTexUsed >= TEX_CACHE_CAP - 32) {
                    clearEmulTexShadow();
                    slot = idx;
                }
                emulTexKeys[slot] = k;
                emulTexTags[slot] = stateTag;
                emulTexUsed++;
                return false;
            }
        }
        // Evict direct slot on probe chain overflow
        emulTexKeys[idx] = k;
        emulTexTags[idx] = stateTag;
        return false;
    }

    @Override
    public void invalidateTextureCache() {
        if (closed) return;
        flushBatch();
        batchTexGen = -1;
        clearEmulTexShadow();
        ctx.submitAsync(textureCache::clearAllDeferred);
    }

    @Override
    public void clearEfb(int clearArgb, int clearZ) {
        if (closed) return;
        flushBatch();
        float zNorm = (clearZ & 0x00FF_FFFF) / 16777215.0f;
        inFlightAsync++;
        ctx.submitAsync(() -> {
            ensureFrameStartedOnVkThread();
            closeRenderPassIfOpen();
            efbTarget.clear(ctx.ensureRecording(), clearArgb, zNorm);
        });
    }

    @Override
    public void clearEfbRect(int clearArgb, int clearZ, int sx, int sy, int sw, int sh) {
        if (sx <= 0 && sy <= 0 && sw >= FlipperGpu.EFB_WIDTH && sh >= FlipperGpu.EFB_HEIGHT) {
            clearEfb(clearArgb, clearZ);
            return;
        }
        clearEfb(clearArgb, clearZ);
    }

    private void flushBatch() {
        if (batchPkt == null || batchFloatPos <= 0) {
            batchPkt = null;
            batchFloatPos = 0;
            return;
        }
        final GcPacket pkt = batchPkt;
        final int fCount = batchFloatPos;
        final int vertCount = fCount / FLOATS_PER_VERTEX;
        batchPkt = null;
        batchFloatPos = 0;
        flushedDrawCalls++;
        inFlightAsync++;
        ctx.submitAsync(() -> drawPacketOnVkThread(pkt, vertCount, fCount));
    }

    private boolean canMergeIntoBatch(int numStages, int[] bpRegs, int[] tevRegArgb, int[] kSrc,
                                      FlipperGpu gpu, int neededFloats) {
        if (batchPkt == null || batchFloatPos + neededFloats > MAX_BATCH_FLOATS) return false;
        if (numStages != batchNumStages) return false;
        if (gpu.texInvalidationGen() != batchTexGen) return false;
        int[] prev = batchPkt.bpRegs;
        // Core pipeline / scissor / alpha / fog state
        if (bpRegs[0x00] != prev[0x00] || bpRegs[0x40] != prev[0x40] || bpRegs[0x41] != prev[0x41]
                || bpRegs[0x20] != prev[0x20] || bpRegs[0x21] != prev[0x21] || bpRegs[0x59] != prev[0x59]
                || bpRegs[0xF3] != prev[0xF3]
                || bpRegs[0xEE] != prev[0xEE] || bpRegs[0xF1] != prev[0xF1] || bpRegs[0xF2] != prev[0xF2]) {
            return false;
        }
        for (int r = 0; r < 4; r++) {
            if (tevRegArgb[r] != batchPkt.tevReg[r] || kSrc[r] != batchPkt.konst[r]) return false;
        }
        for (int s = 0; s < numStages; s++) {
            if (bpRegs[0xC0 + s * 2] != prev[0xC0 + s * 2]
                    || bpRegs[0xC1 + s * 2] != prev[0xC1 + s * 2]) return false;
            if ((s & 1) == 0) {
                if (bpRegs[0x28 + (s >>> 1)] != prev[0x28 + (s >>> 1)]
                        || bpRegs[0xF6 + (s >>> 1)] != prev[0xF6 + (s >>> 1)]) return false;
            }
        }
        int mask = batchPkt.texMask;
        for (int m = 0; m < 8; m++) {
            if ((mask & (1 << m)) == 0) continue;
            if (bpRegs[FlipperGpu.texImage0Reg(m)] != prev[FlipperGpu.texImage0Reg(m)]
                    || bpRegs[FlipperGpu.texImage3Reg(m)] != prev[FlipperGpu.texImage3Reg(m)]
                    || bpRegs[FlipperGpu.texTlutReg(m)] != prev[FlipperGpu.texTlutReg(m)]
                    || bpRegs[FlipperGpu.texMode0Reg(m)] != prev[FlipperGpu.texMode0Reg(m)]) {
                return false;
            }
            if (bpRegs[0x30 + m * 2] != prev[0x30 + m * 2]
                    || bpRegs[0x31 + m * 2] != prev[0x31 + m * 2]) {
                return false;
            }
        }
        return true;
    }

    private static int primitiveTriangleCount(int primType, int vertexCount) {
        return switch (primType) {
            case 0x80 -> (vertexCount / 4) * 2;
            case 0x90 -> vertexCount / 3;
            case 0x98, 0xA0 -> Math.max(0, vertexCount - 2);
            default -> 0;
        };
    }

    @Override
    public void drawPrimitive(int primType, int vertexCount,
                              float[] vx, float[] vy, float[] vz, int[] vcol, float[] vu, float[] vv,
                              int[] bpRegs, int[] tevRegArgb, FlipperGpu gpu) {
        if (closed || vertexCount < 3) return;
        int tris = primitiveTriangleCount(primType, vertexCount);
        if (tris <= 0) return;
        int neededFloats = tris * 3 * FLOATS_PER_VERTEX;
        int numStages = Math.max(1, Math.min(16, ((bpRegs[0x00] >>> 10) & 0xF) + 1));
        int[] kSrc = gpu.tevKonstArgb();

        if (canMergeIntoBatch(numStages, bpRegs, tevRegArgb, kSrc, gpu, neededFloats)) {
            GcPacket pkt = batchPkt;
            if (pkt.verts.length < batchFloatPos + neededFloats) {
                pkt.verts = java.util.Arrays.copyOf(pkt.verts, Math.min(MAX_BATCH_FLOATS,
                        Math.max(pkt.verts.length * 2, batchFloatPos + neededFloats)));
            }
            batchFloatPos = emitPrimitive(pkt.verts, batchFloatPos, primType, vertexCount, vx, vy, vz, vcol, vu, vv);
            batchedDrawMerges++;
            return;
        }

        flushBatch();
        if (inFlightAsync >= ASYNC_SLOTS - 1) {
            ctx.drainAsync();
            inFlightAsync = 0;
        }
        GcPacket pkt = asyncPackets[(asyncSlotCursor++) & (ASYNC_SLOTS - 1)];
        int cap = Math.min(MAX_BATCH_FLOATS, Math.max(2048, neededFloats));
        if (pkt.verts.length < cap) pkt.verts = new float[cap];
        int floatPos = emitPrimitive(pkt.verts, 0, primType, vertexCount, vx, vy, vz, vcol, vu, vv);
        if (floatPos == 0) return;

        System.arraycopy(bpRegs, 0, pkt.bpRegs, 0, 256);
        System.arraycopy(tevRegArgb, 0, pkt.tevReg, 0, 4);
        System.arraycopy(kSrc, 0, pkt.konst, 0, 4);

        // Race-free emulation-thread texture hashing & decoding across all 8 texture maps
        int texMask = 0;
        for (int m = 0; m < 8; m++) {
            pkt.texUploadNeeded[m] = false;
            pkt.uvScale[m * 2] = 1.0f;
            pkt.uvScale[m * 2 + 1] = 1.0f;
        }
        for (int s = 0; s < numStages; s++) {
            int tr = bpRegs[0x28 + (s >>> 1)];
            int tref = (s & 1) == 0 ? (tr & 0xFFF) : ((tr >>> 12) & 0xFFF);
            if ((tref & 0x40) == 0) continue;
            int m = tref & 7;
            int coord = (tref >>> 3) & 7;
            if ((texMask & (1 << m)) != 0) continue;
            int img0 = bpRegs[FlipperGpu.texImage0Reg(m)];
            int img3 = bpRegs[FlipperGpu.texImage3Reg(m)];
            if (img3 == 0) continue;
            int w = (img0 & 0x3FF) + 1;
            int h = ((img0 >>> 10) & 0x3FF) + 1;
            if (w <= 0 || h <= 0 || w > 1024 || h > 1024) continue;
            int tlut = bpRegs[FlipperGpu.texTlutReg(m)];
            int mode0 = bpRegs[FlipperGpu.texMode0Reg(m)];
            long key = ((long) img3 << 32) ^ Integer.toUnsignedLong(img0) ^ ((long) (tlut & 0xFFF) << 52);
            int contentHash = gpu.textureContentHash(m, bpRegs);
            long stateTag = ((long) w << 48) | ((long) h << 32) | Integer.toUnsignedLong(contentHash);
            if (!emulTexMatchesAndUpdate(key, stateTag)) {
                int needed = w * h;
                int[] pix = pkt.texPixels[m];
                if (pix == null || pix.length < needed) {
                    pix = new int[needed];
                    pkt.texPixels[m] = pix;
                }
                if (gpu.decodeTextureToArgb(m, bpRegs, pix) == 0) continue;
                pkt.texUploadNeeded[m] = true;
            }
            pkt.texKey[m] = key;
            pkt.texW[m] = w;
            pkt.texH[m] = h;
            pkt.texHash[m] = contentHash;
            pkt.texWrapS[m] = mode0 & 3;
            pkt.texWrapT[m] = (mode0 >>> 2) & 3;
            pkt.uvScale[m * 2] = gpu.uvScaleS(m, coord, bpRegs);
            pkt.uvScale[m * 2 + 1] = gpu.uvScaleT(m, coord, bpRegs);
            texMask |= (1 << m);
        }
        pkt.texMask = texMask;
        batchPkt = pkt;
        batchFloatPos = floatPos;
        batchNumStages = numStages;
        batchTexGen = gpu.texInvalidationGen();
    }

    private static int emitPrimitive(float[] dst, int pos, int primType, int vertexCount,
                                     float[] vx, float[] vy, float[] vz, int[] vcol, float[] vu, float[] vv) {
        switch (primType) {
            case 0x80 -> { // QUADS
                for (int i = 0; i + 3 < vertexCount; i += 4) {
                    pos = emitTri(dst, pos, vx, vy, vz, vcol, vu, vv, i, i + 1, i + 2);
                    pos = emitTri(dst, pos, vx, vy, vz, vcol, vu, vv, i, i + 2, i + 3);
                }
            }
            case 0x90 -> { // TRIANGLES
                for (int i = 0; i + 2 < vertexCount; i += 3) {
                    pos = emitTri(dst, pos, vx, vy, vz, vcol, vu, vv, i, i + 1, i + 2);
                }
            }
            case 0x98 -> { // TRIANGLE_STRIP
                for (int i = 0; i + 2 < vertexCount; i++) {
                    if ((i & 1) == 0) pos = emitTri(dst, pos, vx, vy, vz, vcol, vu, vv, i, i + 1, i + 2);
                    else pos = emitTri(dst, pos, vx, vy, vz, vcol, vu, vv, i + 1, i, i + 2);
                }
            }
            case 0xA0 -> { // TRIANGLE_FAN
                for (int i = 1; i + 1 < vertexCount; i++) {
                    pos = emitTri(dst, pos, vx, vy, vz, vcol, vu, vv, 0, i, i + 1);
                }
            }
            default -> { }
        }
        return pos;
    }

    private void drawPacketOnVkThread(GcPacket pkt, int vertCount, int floatCount) {
        ensureFrameStartedOnVkThread();
        int slot = ctx.currentFrameSlot();

        // Check descriptor pool capacity before recording
        if (descPoolUsed[slot] >= MAX_DESC_SETS_PER_FRAME - 4) {
            closeRenderPassIfOpen();
            ctx.submitCurrentFrame(true);
            ensureFrameStartedOnVkThread();
            slot = ctx.currentFrameSlot();
        }

        // Upload any new/dirty textures outside the render pass (zero allocation via texEntriesScratch)
        VkTextureCache.TexEntry[] texEntries = texEntriesScratch;
        for (int m = 0; m < 8; m++) {
            if ((pkt.texMask & (1 << m)) == 0) {
                texEntries[m] = textureCache.dummyWhite();
                continue;
            }
            if (pkt.texUploadNeeded[m] && pkt.texPixels[m] != null) {
                closeRenderPassIfOpen();
                texEntries[m] = textureCache.getOrUpload(pkt.texKey[m], pkt.texW[m], pkt.texH[m],
                        pkt.texHash[m], pkt.texPixels[m], texStagingRing);
            } else {
                VkTextureCache.TexEntry e = textureCache.getIfPresent(pkt.texKey[m], pkt.texW[m], pkt.texH[m], pkt.texHash[m]);
                texEntries[m] = e != null ? e : textureCache.dummyWhite();
            }
        }

        // Upload vertex data & UBO into persistent per-frame VMA rings
        long vboOff = vertexRing.writeFloats(slot, pkt.verts, floatCount, 16);
        long uboOff = uboRing.allocate(slot, UBO_SIZE_BYTES, (int) ctx.minUboAlignment());
        if (vboOff < 0L || uboOff < 0L) {
            closeRenderPassIfOpen();
            ctx.submitCurrentFrame(true);
            ensureFrameStartedOnVkThread();
            slot = ctx.currentFrameSlot();
            vboOff = vertexRing.writeFloats(slot, pkt.verts, floatCount, 16);
            uboOff = uboRing.allocate(slot, UBO_SIZE_BYTES, (int) ctx.minUboAlignment());
            if (vboOff < 0L || uboOff < 0L) return;
        }

        int[] bp = pkt.bpRegs;
        int numStages = Math.max(1, Math.min(16, ((bp[0x00] >>> 10) & 0xF) + 1));
        writeGcUbo(uboRing.mappedAddress(uboOff), numStages, pkt);

        long specHash = FlipperShaderGen.stateHash(numStages, bp, pkt.texMask);
        int specSlot = ((int) (specHash ^ (specHash >>> 32))) & FAST_CACHE_MASK;
        long fragMod = uberFragModule;
        String specKey = null;
        if (fastSpecHashes[specSlot] == specHash) {
            long cachedMod = fastSpecMods[specSlot];
            specKey = fastSpecKeys[specSlot];
            if (cachedMod != VK10.VK_NULL_HANDLE) {
                fragMod = cachedMod;
            } else if (specKey != null) {
                Long sm = specializedFragModules.get(specKey);
                if (sm != null && sm != VK10.VK_NULL_HANDLE) {
                    fragMod = sm;
                    fastSpecMods[specSlot] = sm;
                }
            }
        } else {
            specKey = FlipperShaderGen.stateKey(numStages, bp, pkt.texMask);
            Long sm = specializedFragModules.get(specKey);
            if (sm != null && sm != VK10.VK_NULL_HANDLE) {
                fragMod = sm;
            } else {
                scheduleSpecializedTevCompile(specKey, numStages, bp, pkt.texMask);
            }
            fastSpecHashes[specSlot] = specHash;
            fastSpecKeys[specSlot] = specKey;
            fastSpecMods[specSlot] = (sm != null && sm != VK10.VK_NULL_HANDLE) ? sm : VK10.VK_NULL_HANDLE;
        }

        // Dynamic viewport & hardware Flipper scissor (computeScissorRect outputs [x0, y0, x1, y1])
        int scX = 0, scY = 0, scW = efbTarget.width(), scH = efbTarget.height();
        if (FlipperGpu.computeScissorRect(bp, scissorScratch)) {
            scX = Math.max(0, Math.min(efbTarget.width(), scissorScratch[0] * internalScale));
            scY = Math.max(0, Math.min(efbTarget.height(), scissorScratch[1] * internalScale));
            int scX1 = Math.max(scX, Math.min(efbTarget.width(), scissorScratch[2] * internalScale));
            int scY1 = Math.max(scY, Math.min(efbTarget.height(), scissorScratch[3] * internalScale));
            scW = scX1 - scX;
            scH = scY1 - scY;
        }
        if (scW <= 0 || scH <= 0) return;

        VkCommandBuffer cmd = ctx.ensureRecording();
        ensureRenderPassOpen(cmd);

        long pipeline = getOrCreatePipelineFast(bp[0x40], bp[0x41], specHash, fragMod, specKey);
        if (pipeline != boundPipeline) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
            boundPipeline = pipeline;
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (!viewportBound) {
                VkViewport.Buffer vp = VkViewport.calloc(1, stack)
                        .x(0f).y(0f)
                        .width(efbTarget.width()).height(efbTarget.height())
                        .minDepth(0f).maxDepth(1f);
                VK10.vkCmdSetViewport(cmd, 0, vp);
                viewportBound = true;
            }
            if (scX != boundScX || scY != boundScY || scW != boundScW || scH != boundScH) {
                VkRect2D.Buffer sc = VkRect2D.calloc(1, stack);
                sc.offset().set(scX, scY);
                sc.extent().set(scW, scH);
                VK10.vkCmdSetScissor(cmd, 0, sc);
                boundScX = scX;
                boundScY = scY;
                boundScW = scW;
                boundScH = scH;
            }

            // Allocate & update descriptor set from current frame slot's pool
            VkDescriptorSetAllocateInfo dsAi = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                    .descriptorPool(descriptorPools[slot])
                    .pSetLayouts(stack.longs(descriptorSetLayout));
            LongBuffer pSet = stack.mallocLong(1);
            VkContext.check(VK10.vkAllocateDescriptorSets(ctx.device(), dsAi, pSet), "vkAllocateDescriptorSets(GC)");
            long descSet = pSet.get(0);
            descPoolUsed[slot]++;

            VkDescriptorBufferInfo.Buffer bufInfo = VkDescriptorBufferInfo.calloc(1, stack)
                    .buffer(uboRing.buffer())
                    .offset(uboOff)
                    .range(UBO_SIZE_BYTES);
            VkDescriptorImageInfo.Buffer imgInfos = VkDescriptorImageInfo.calloc(8, stack);
            for (int m = 0; m < 8; m++) {
                long samp = textureCache.sampler(textureFiltering, pkt.texWrapS[m], pkt.texWrapT[m]);
                imgInfos.get(m)
                        .sampler(samp)
                        .imageView(texEntries[m].view)
                        .imageLayout(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(2, stack);
            writes.get(0)
                    .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(descSet).dstBinding(0)
                    .descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                    .pBufferInfo(bufInfo);
            writes.get(1)
                    .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(descSet).dstBinding(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(8)
                    .pImageInfo(imgInfos);
            VK10.vkUpdateDescriptorSets(ctx.device(), writes, null);

            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                    pipelineLayout, 0, stack.longs(descSet), null);
            VK10.vkCmdBindVertexBuffers(cmd, 0, stack.longs(vertexRing.buffer()), stack.longs(vboOff));
            VK10.vkCmdDraw(cmd, vertCount, 1, 0, 0);
        }
    }

    private static void writeGcUbo(long addr, int numStages, GcPacket pkt) {
        int[] bp = pkt.bpRegs;
        int fogType = (bp[0xEE] >>> 21) & 7;
        // 0: uHeader (ivec4)
        MemoryUtil.memPutInt(addr, numStages);
        MemoryUtil.memPutInt(addr + 4, pkt.texMask);
        MemoryUtil.memPutInt(addr + 8, bp[0xF3]);
        MemoryUtil.memPutInt(addr + 12, fogType);
        // 16: uColEnv[16], 80: uAlpEnv[16], 144: uTref[16]
        for (int s = 0; s < 16; s++) {
            MemoryUtil.memPutInt(addr + 16 + s * 4L, bp[0xC0 + s * 2]);
            MemoryUtil.memPutInt(addr + 80 + s * 4L, bp[0xC1 + s * 2]);
            int tr = bp[0x28 + (s >>> 1)];
            int tref = (s & 1) == 0 ? (tr & 0xFFF) : ((tr >>> 12) & 0xFFF);
            MemoryUtil.memPutInt(addr + 144 + s * 4L, tref);
        }
        // 208: uKsel[8]
        for (int k = 0; k < 8; k++) {
            MemoryUtil.memPutInt(addr + 208 + k * 4L, bp[0xF6 + k]);
        }
        // 240: uTevReg[4], 304: uKonst[4]
        for (int r = 0; r < 4; r++) {
            putArgbVec4(addr + 240 + r * 16L, pkt.tevReg[r]);
            putArgbVec4(addr + 304 + r * 16L, pkt.konst[r]);
        }
        // 368: uUvScale[4] (16 floats)
        for (int i = 0; i < 16; i++) {
            MemoryUtil.memPutFloat(addr + 368 + i * 4L, pkt.uvScale[i]);
        }
        // 432: uFogColor (vec4)
        int fc = bp[0xF2];
        MemoryUtil.memPutFloat(addr + 432, ((fc >>> 16) & 0xFF) * (1.0f / 255.0f));
        MemoryUtil.memPutFloat(addr + 436, ((fc >>> 8) & 0xFF) * (1.0f / 255.0f));
        MemoryUtil.memPutFloat(addr + 440, (fc & 0xFF) * (1.0f / 255.0f));
        MemoryUtil.memPutFloat(addr + 444, 1.0f);
        // 448: uFogParams (vec4)
        float fogA = fogFloat(bp[0xEE]);
        float fogC = fogFloat(bp[0xF1]);
        MemoryUtil.memPutFloat(addr + 448, fogA);
        MemoryUtil.memPutFloat(addr + 452, fogC);
        MemoryUtil.memPutFloat(addr + 456, 0f);
        MemoryUtil.memPutFloat(addr + 460, 0f);
    }

    private static void putArgbVec4(long addr, int argb) {
        MemoryUtil.memPutFloat(addr, ((argb >>> 16) & 0xFF) * (1.0f / 255.0f));
        MemoryUtil.memPutFloat(addr + 4, ((argb >>> 8) & 0xFF) * (1.0f / 255.0f));
        MemoryUtil.memPutFloat(addr + 8, (argb & 0xFF) * (1.0f / 255.0f));
        MemoryUtil.memPutFloat(addr + 12, ((argb >>> 24) & 0xFF) * (1.0f / 255.0f));
    }

    private static float fogFloat(int bpVal) {
        int mant = bpVal & 0x7FF;
        int exp = (bpVal >>> 11) & 0xFF;
        int sign = (bpVal >>> 19) & 1;
        if (exp == 0 && mant == 0) return 0.0f;
        return Float.intBitsToFloat((sign << 31) | (exp << 23) | (mant << 12));
    }

    private static int emitTri(float[] dst, int pos, float[] vx, float[] vy, float[] vz, int[] vcol, float[] vu, float[] vv,
                               int a, int b, int c) {
        if (pos + 3 * FLOATS_PER_VERTEX > dst.length) return pos;
        pos = putVert(dst, pos, vx[a], vy[a], vz[a], vcol[a], vu[a], vv[a]);
        pos = putVert(dst, pos, vx[b], vy[b], vz[b], vcol[b], vu[b], vv[b]);
        pos = putVert(dst, pos, vx[c], vy[c], vz[c], vcol[c], vu[c], vv[c]);
        return pos;
    }

    private static int putVert(float[] dst, int pos, float x, float y, float z, int argb, float u, float v) {
        dst[pos++] = x;
        dst[pos++] = y;
        dst[pos++] = z;
        dst[pos++] = ((argb >>> 16) & 0xFF) * (1.0f / 255.0f);
        dst[pos++] = ((argb >>> 8) & 0xFF) * (1.0f / 255.0f);
        dst[pos++] = (argb & 0xFF) * (1.0f / 255.0f);
        dst[pos++] = ((argb >>> 24) & 0xFF) * (1.0f / 255.0f);
        dst[pos++] = u;
        dst[pos++] = v;
        return pos;
    }

    @Override
    public boolean copyEfbToXfbGpu(int dstPhys, int sx, int sy, int sw, int sh) {
        if (closed) return false;
        flushBatch();
        inFlightAsync++;
        ctx.submitAsync(() -> {
            ensureFrameStartedOnVkThread();
            closeRenderPassIfOpen();
            int s = internalScale;
            int x0 = Math.max(0, Math.min(efbTarget.width(), sx * s));
            int y0 = Math.max(0, Math.min(efbTarget.height(), sy * s));
            int x1 = Math.max(x0 + 1, Math.min(efbTarget.width(), (sx + sw) * s));
            int y1 = Math.max(y0 + 1, Math.min(efbTarget.height(), (sy + sh) * s));
            efbTarget.blitTo(ctx.ensureRecording(), xfbTarget,
                    x0, y0, x1, y1, 0, 0, xfbTarget.width(), xfbTarget.height(), true);
            xfbHasContent = true;
        });
        return true;
    }

    @Override
    public boolean presentXfbArgb(int xfbPhys, int[] dstArgb, int dstW, int dstH) {
        if (closed) return false;
        flushBatch();
        inFlightAsync = 0;
        return ctx.callSyncBoolean(() -> {
            if (!xfbHasContent) return false;
            closeRenderPassIfOpen();
            vertexRing.flushSlot(ctx.currentFrameSlot());
            uboRing.flushSlot(ctx.currentFrameSlot());
            texStagingRing.flushSlot(ctx.currentFrameSlot());
            // If direct GLFW Vulkan swapchain window is open, present directly on GPU with ZERO CPU readback!
            if (swapchainWindow != null && !swapchainWindow.shouldClose()) {
                swapchainWindow.presentImage(xfbTarget);
                return true;
            }
            boolean sync = firstReadbackPending;
            firstReadbackPending = false;
            xfbTarget.copyToArgb(dstArgb, dstW, dstH, sync);
            return true;
        });
    }

    @Override
    public void readEfbArgb(int[] efbColor, int width, int height) {
        if (closed) return;
        flushBatch();
        inFlightAsync = 0;
        ctx.runSync(() -> {
            closeRenderPassIfOpen();
            efbTarget.copyToArgb(efbColor, width, height, true);
        });
    }

    private static int mapCompareOp(int func) {
        return switch (func & 7) {
            case 0 -> VK10.VK_COMPARE_OP_NEVER;
            case 1 -> VK10.VK_COMPARE_OP_LESS;
            case 2 -> VK10.VK_COMPARE_OP_EQUAL;
            case 3 -> VK10.VK_COMPARE_OP_LESS_OR_EQUAL;
            case 4 -> VK10.VK_COMPARE_OP_GREATER;
            case 5 -> VK10.VK_COMPARE_OP_NOT_EQUAL;
            case 6 -> VK10.VK_COMPARE_OP_GREATER_OR_EQUAL;
            default -> VK10.VK_COMPARE_OP_ALWAYS;
        };
    }

    private static int mapBlendFactor(int f) {
        return switch (f & 7) {
            case 0 -> VK10.VK_BLEND_FACTOR_ZERO;
            case 1 -> VK10.VK_BLEND_FACTOR_ONE;
            case 2 -> VK10.VK_BLEND_FACTOR_SRC_COLOR;
            case 3 -> VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_COLOR;
            case 4 -> VK10.VK_BLEND_FACTOR_SRC_ALPHA;
            case 5 -> VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
            case 6 -> VK10.VK_BLEND_FACTOR_DST_ALPHA;
            case 7 -> VK10.VK_BLEND_FACTOR_ONE_MINUS_DST_ALPHA;
            default -> VK10.VK_BLEND_FACTOR_ONE;
        };
    }

    public VkContext vkContext() { return ctx; }
    public VkSwapchainWindow swapchainWindow() { return swapchainWindow; }
    public long batchedDrawMerges() { return batchedDrawMerges; }
    public long flushedDrawCalls() { return flushedDrawCalls; }

    @Override public Api api() { return Api.VULKAN; }
    @Override public String deviceName() { return ctx.deviceName(); }
    @Override public String apiVersion() { return ctx.apiVersion(); }
    @Override public int framesInFlight() { return ctx.framesInFlight(); }
    @Override public boolean supportsDirectPresentation() { return swapchainWindow != null; }
    @Override public TimingSource timingSource() { return ctx; }
    @Override public VmaMemoryStats vmaMemoryStats() { return ctx.vmaMemoryStats(); }
    @Override public CacheStats cacheStats() {
        int shaders = 2 + specializedCount.get();
        return new CacheStats(textureCache.size(), shaders, pipelineStore.pipelineCount(),
                "spvComp=" + shaderCompiler.compiledCount() + ", spvHits=" + shaderCompiler.diskCacheHits());
    }
    @Override public GpuError lastGpuError() { return ctx.lastVulkanError(); }
    @Override public String queueLockStateSummary() { return ctx.queueLockStateSummary(); }
    @Override public boolean hasFatalGpuError() { return ctx.isDeviceLost(); }
    @Override public int specializedShaderCount() { return specializedCount.get(); }
    @Override public long textureCacheHits() { return textureCache.hits(); }

    @Override
    public String backendInfo() {
        return "Vulkan " + ctx.apiVersion() + " Flipper TEV (" + ctx.deviceName() + ", " + internalScale + "x"
                + ", fif=" + ctx.framesInFlight()
                + (swapchainWindow != null ? ", Swapchain" : ", AsyncRing")
                + ", spv=" + shaderCompiler.compiledCount()
                + ", spvHits=" + shaderCompiler.diskCacheHits()
                + ", spec=" + specializedCount.get()
                + ", merges=" + batchedDrawMerges
                + ", pipes=" + pipelineStore.pipelineCount()
                + ", tex=" + textureCache.size() + ")";
    }

    @Override
    public void close() {
        if (closed) return;
        flushBatch();
        closed = true;
        try {
            ctx.runSync(() -> {
                closeRenderPassIfOpen();
                ctx.waitDeviceIdle();
                if (swapchainWindow != null) swapchainWindow.close();
                if (efbTarget != null) efbTarget.close();
                if (xfbTarget != null) xfbTarget.close();
                textureCache.close();
                vertexRing.close();
                uboRing.close();
                texStagingRing.close();
                pipelineStore.close();
                for (Long m : specializedFragModules.values()) {
                    if (m != VK10.VK_NULL_HANDLE) VK10.vkDestroyShaderModule(ctx.device(), m, null);
                }
                specializedFragModules.clear();
                if (uberVertModule != VK10.VK_NULL_HANDLE) VK10.vkDestroyShaderModule(ctx.device(), uberVertModule, null);
                if (uberFragModule != VK10.VK_NULL_HANDLE) VK10.vkDestroyShaderModule(ctx.device(), uberFragModule, null);
                for (long p : descriptorPools) {
                    if (p != VK10.VK_NULL_HANDLE) VK10.vkDestroyDescriptorPool(ctx.device(), p, null);
                }
                if (pipelineLayout != VK10.VK_NULL_HANDLE) VK10.vkDestroyPipelineLayout(ctx.device(), pipelineLayout, null);
                if (descriptorSetLayout != VK10.VK_NULL_HANDLE) VK10.vkDestroyDescriptorSetLayout(ctx.device(), descriptorSetLayout, null);
                if (renderPass != VK10.VK_NULL_HANDLE) VK10.vkDestroyRenderPass(ctx.device(), renderPass, null);
            });
            shaderCompiler.close();
            ctx.close();
        } catch (Throwable ignored) { }
    }
}
