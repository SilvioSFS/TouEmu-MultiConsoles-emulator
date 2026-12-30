// SPDX-License-Identifier: MIT
package org.emu.ui.vulkan;

import org.emu.core.GraphicsBackend;
import org.emu.n3ds.Pica200GlBackend;
import org.emu.n3ds.Pica200Gpu;
import org.emu.n3ds.PicaShaderGen;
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
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderPassBeginInfo;
import org.lwjgl.vulkan.VkRenderPassCreateInfo;
import org.lwjgl.vulkan.VkSubpassDescription;
import org.lwjgl.vulkan.VkVertexInputAttributeDescription;
import org.lwjgl.vulkan.VkVertexInputBindingDescription;
import org.lwjgl.vulkan.VkViewport;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Native Vulkan 1.1+ backend for the Nintendo 3DS DMP PICA200 GPU (clean-room MIT):
 * <ul>
 *   <li>2–3 frames in flight with VMA-backed per-address PICA surfaces, persistent staging rings,
 *       and per-frame descriptor pools;</li>
 *   <li>GLSL 450 -> SPIR-V compilation via LWJGL {@code shaderc} with persistent SPIR-V and
 *       {@code VkPipelineCache} disk caching;</li>
 *   <li>6-stage PICA200 TEV uber-shader (with alpha test, blend modes, and Morton 8×8 texture cache),
 *       GPU-to-GPU {@code DisplayTransfer} with sub-surface UV crop, and SPIR-V stereoscopic 3D
 *       dual-screen compositor (Off / Anaglyph / Side-by-Side);</li>
 *   <li>Optional direct GLFW Vulkan swapchain presentation (zero per-frame CPU readback) or
 *       asynchronous VMA readback ring for Swing/headless.</li>
 * </ul>
 */
public final class N3dsVulkanBackend implements Pica200GlBackend, GraphicsBackend {
    private static final int MAX_VERTS = 4096;
    private static final int FLOATS_PER_VERTEX = 10; // x, y, z, w, r, g, b, a, u, v
    private static final int VERTEX_STRIDE = FLOATS_PER_VERTEX * Float.BYTES;
    private static final int MAX_SURFACES = 16;
    private static final int ASYNC_SLOTS = 16;
    private static final int MAX_DESC_SETS_PER_FRAME = 4096;
    private static final int UBO_SIZE_BYTES = 256; // fbSize+tex0+alphaTest(16) + tevSrc[6](96) + tevConst[6](96) = 208 -> 256 B

    private static final String VK_PICA_VS = """
            #version 450
            layout(location = 0) in vec4 aPosW;
            layout(location = 1) in vec4 aColor;
            layout(location = 2) in vec2 aUv;
            layout(std140, set = 0, binding = 0) uniform PicaUbo {
                vec4  uFbAndFlags;  // x=fbW, y=fbH, z=tex0Enabled, w=alphaTestBits
                ivec4 uTevSrc[6];
                vec4  uTevConst[6];
            } ubo;
            layout(location = 0) out vec4 vColor;
            layout(location = 1) out vec2 vUv;
            void main() {
                float ndcX = (aPosW.x / ubo.uFbAndFlags.x) * 2.0 - 1.0;
                float ndcY = 1.0 - (aPosW.y / ubo.uFbAndFlags.y) * 2.0;
                float ndcZ = clamp(aPosW.z, 0.0, 1.0);
                gl_Position = vec4(ndcX, ndcY, ndcZ, 1.0);
                vColor = aColor;
                vUv = aUv;
            }
            """;

    private static final String VK_PICA_UBER_FS = """
            #version 450
            layout(location = 0) in vec4 vColor;
            layout(location = 1) in vec2 vUv;
            layout(location = 0) out vec4 fragColor;

            layout(std140, set = 0, binding = 0) uniform PicaUbo {
                vec4  uFbAndFlags;  // x=fbW, y=fbH, z=tex0Enabled, w=alphaTest (floatBitsToInt)
                ivec4 uTevSrc[6];   // x=srcReg, y=combReg, z=opReg, w=scaleReg
                vec4  uTevConst[6];
            } ubo;
            layout(set = 0, binding = 1) uniform sampler2D uTex0;

            vec4 selectSrc(int id, vec4 primary, vec4 tex0, vec4 kcol, vec4 prev) {
                if (id == 0) return primary;
                if (id == 3) return tex0;
                if (id == 14) return kcol;
                if (id == 15) return prev;
                return primary;
            }

            vec3 applyRgbOp(vec4 s, int op) {
                if (op == 1) return vec3(1.0) - s.rgb;
                if (op == 2) return vec3(s.a);
                if (op == 3) return vec3(1.0 - s.a);
                if (op == 4) return vec3(s.r);
                if (op == 5) return vec3(1.0 - s.r);
                if (op == 8) return vec3(s.g);
                if (op == 9) return vec3(1.0 - s.g);
                if (op == 12) return vec3(s.b);
                if (op == 13) return vec3(1.0 - s.b);
                return s.rgb;
            }

            float applyAlphaOp(vec4 s, int op) {
                if (op == 1) return 1.0 - s.a;
                if (op == 2) return s.r;
                if (op == 3) return 1.0 - s.r;
                if (op == 4) return s.g;
                if (op == 5) return 1.0 - s.g;
                if (op == 6) return s.b;
                if (op == 7) return 1.0 - s.b;
                return s.a;
            }

            vec3 combineRgb(int op, vec3 c0, vec3 c1, vec3 c2) {
                if (op == 1) return c0 * c1;
                if (op == 2) return clamp(c0 + c1, 0.0, 1.0);
                if (op == 3) return clamp(c0 + c1 - vec3(0.5), 0.0, 1.0);
                if (op == 4) return mix(c1, c0, c2);
                if (op == 5) return clamp(c0 - c1, 0.0, 1.0);
                if (op == 6 || op == 7) return vec3(clamp(4.0 * dot(c0 - vec3(0.5), c1 - vec3(0.5)), 0.0, 1.0));
                if (op == 8) return clamp(c0 * c1 + c2, 0.0, 1.0);
                if (op == 9) return clamp((c0 + c1) * c2, 0.0, 1.0);
                return c0;
            }

            float combineAlpha(int op, float a0, float a1, float a2) {
                if (op == 1) return a0 * a1;
                if (op == 2) return clamp(a0 + a1, 0.0, 1.0);
                if (op == 3) return clamp(a0 + a1 - 0.5, 0.0, 1.0);
                if (op == 4) return mix(a1, a0, a2);
                if (op == 5) return clamp(a0 - a1, 0.0, 1.0);
                if (op == 8) return clamp(a0 * a1 + a2, 0.0, 1.0);
                if (op == 9) return clamp((a0 + a1) * a2, 0.0, 1.0);
                return a0;
            }

            void main() {
                vec4 primary = clamp(vColor, 0.0, 1.0);
                vec4 tex0 = ubo.uFbAndFlags.z > 0.5 ? texture(uTex0, vec2(vUv.x, 1.0 - vUv.y)) : vec4(1.0);
                vec4 prev = primary;
                bool anyCfg = false;
                for (int s = 0; s < 6; s++) {
                    int srcReg = ubo.uTevSrc[s].x;
                    int combReg = ubo.uTevSrc[s].y;
                    int opReg = ubo.uTevSrc[s].z;
                    int scaleReg = ubo.uTevSrc[s].w;
                    if (srcReg == 0 && combReg == 0) continue;
                    anyCfg = true;
                    vec4 kcol = ubo.uTevConst[s];
                    vec3 c0 = applyRgbOp(selectSrc(srcReg & 15, primary, tex0, kcol, prev), opReg & 15);
                    vec3 c1 = applyRgbOp(selectSrc((srcReg >> 4) & 15, primary, tex0, kcol, prev), (opReg >> 4) & 15);
                    vec3 c2 = applyRgbOp(selectSrc((srcReg >> 8) & 15, primary, tex0, kcol, prev), (opReg >> 8) & 15);
                    float rgbScale = float(1 << min(2, scaleReg & 3));
                    vec3 rgb = clamp(combineRgb(combReg & 15, c0, c1, c2) * rgbScale, 0.0, 1.0);

                    float a0 = applyAlphaOp(selectSrc((srcReg >> 16) & 15, primary, tex0, kcol, prev), (opReg >> 12) & 7);
                    float a1 = applyAlphaOp(selectSrc((srcReg >> 20) & 15, primary, tex0, kcol, prev), (opReg >> 15) & 7);
                    float a2 = applyAlphaOp(selectSrc((srcReg >> 24) & 15, primary, tex0, kcol, prev), (opReg >> 18) & 7);
                    float aScale = float(1 << min(2, (scaleReg >> 16) & 3));
                    float a = clamp(combineAlpha((combReg >> 16) & 15, a0, a1, a2) * aScale, 0.0, 1.0);
                    prev = vec4(rgb, a);
                }
                vec4 outCol = anyCfg ? prev : (ubo.uFbAndFlags.z > 0.5 ? primary * tex0 : primary);
                int alphaTest = floatBitsToInt(ubo.uFbAndFlags.w);
                if ((alphaTest & 1) != 0) {
                    int fn = (alphaTest >> 4) & 7;
                    int aByte = int(clamp(outCol.a, 0.0, 1.0) * 255.0 + 0.5);
                    int ref = (alphaTest >> 8) & 255;
                    bool pass = (fn == 1)
                            || (fn == 2 && aByte == ref)
                            || (fn == 3 && aByte != ref)
                            || (fn == 4 && aByte < ref)
                            || (fn == 5 && aByte <= ref)
                            || (fn == 6 && aByte > ref)
                            || (fn == 7 && aByte >= ref);
                    if (!pass) discard;
                }
                fragColor = outCol;
            }
            """;

    private static final String VK_QUAD_VS = """
            #version 450
            layout(location = 0) out vec2 vUv;
            void main() {
                vec2 pos = vec2((gl_VertexIndex & 1) != 0 ? 1.0 : -1.0,
                                (gl_VertexIndex & 2) != 0 ? 1.0 : -1.0);
                gl_Position = vec4(pos, 0.0, 1.0);
                vUv = pos * 0.5 + 0.5;
            }
            """;

    private static final String VK_BLIT_FS = """
            #version 450
            layout(location = 0) in vec2 vUv;
            layout(location = 0) out vec4 fragColor;
            layout(set = 0, binding = 0) uniform sampler2D uTex;
            layout(push_constant) uniform BlitPc {
                vec4 uUvRect;
                int  uFlipY;
            } pc;
            void main() {
                vec2 local = vec2(vUv.x, pc.uFlipY != 0 ? (1.0 - vUv.y) : vUv.y);
                fragColor = texture(uTex, pc.uUvRect.xy + local * pc.uUvRect.zw);
            }
            """;

    private static final String VK_STEREO_FS = """
            #version 450
            layout(location = 0) in vec2 vUv;
            layout(location = 0) out vec4 fragColor;
            layout(set = 0, binding = 0) uniform sampler2D uLeftTex;
            layout(set = 0, binding = 1) uniform sampler2D uRightTex;
            layout(push_constant) uniform StereoPc {
                int uStereoMode;
                int uHasRight;
                int uRotate;
            } pc;
            vec2 mapUv(vec2 uv) {
                if (pc.uRotate != 0) {
                    return vec2(1.0 - uv.y, uv.x);
                }
                return uv;
            }
            void main() {
                if (pc.uStereoMode == 1) {
                    vec2 uvL = mapUv(vUv);
                    vec2 uvR = mapUv(pc.uHasRight != 0 ? vUv : vec2(min(1.0, vUv.x + 0.01), vUv.y));
                    vec4 left = texture(uLeftTex, uvL);
                    vec4 right = pc.uHasRight != 0 ? texture(uRightTex, uvR) : texture(uLeftTex, uvR);
                    fragColor = vec4(left.r, right.g, right.b, 1.0);
                } else if (pc.uStereoMode == 2) {
                    if (vUv.x < 0.5) {
                        fragColor = vec4(texture(uLeftTex, mapUv(vec2(vUv.x * 2.0, vUv.y))).rgb, 1.0);
                    } else {
                        vec2 uv = mapUv(vec2((vUv.x - 0.5) * 2.0, vUv.y));
                        fragColor = pc.uHasRight != 0
                                ? vec4(texture(uRightTex, uv).rgb, 1.0)
                                : vec4(texture(uLeftTex, uv).rgb, 1.0);
                    }
                } else {
                    fragColor = vec4(texture(uLeftTex, mapUv(vUv)).rgb, 1.0);
                }
            }
            """;

    private static final class PicaPacket {
        float[] verts = new float[2048];
        final int[] regs = new int[0x300];
    }

    private static final class Surface {
        final int baseAddr;
        VkImageTarget target;
        int width;
        int height;
        int bpp = 4;

        Surface(int baseAddr, int w, int h, VkImageTarget target) {
            this.baseAddr = baseAddr;
            this.width = w;
            this.height = h;
            this.target = target;
        }

        int byteSize() {
            return Math.max(1, width) * Math.max(1, height) * bpp;
        }
    }

    private final VkContext ctx;
    private final VkShaderCompiler shaderCompiler;
    private final VkPipelineCacheStore pipelineStore;
    private final VkStagingRing vertexRing;
    private final VkStagingRing uboRing;
    private final VkStagingRing texStagingRing;
    private final VkTextureCache texCache;
    private final VkSwapchainWindow swapchainWindow;

    private final long drawRenderPass;
    private final long blitRenderPass;
    private final long drawDescLayout;
    private final long drawPipeLayout;
    private final long blitDescLayout;
    private final long blitPipeLayout;
    private final long stereoDescLayout;
    private final long stereoPipeLayout;
    private final long[] descriptorPools;
    private final int[] descPoolUsed;

    private final long picaVsMod;
    private final long picaUberFsMod;
    private final long quadVsMod;
    private final long blitFsMod;
    private final long stereoFsMod;
    private final long blitPipeline;
    private final long stereoPipeline;

    private final Map<Integer, Surface> surfaces = new ConcurrentHashMap<>();
    private final VkImageTarget presentTopTarget;
    private final VkImageTarget presentBotTarget;
    private final VkImageTarget combinedSwapTarget;

    private final Set<String> bgCompiling = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Long> specializedFragModules = new ConcurrentHashMap<>();
    private final AtomicInteger specializedCount = new AtomicInteger();
    // Zero-allocation primitive lookup caches on the Vulkan thread (avoid per-draw stateKey/pipeKey Strings)
    private static final int FAST_CACHE_SIZE = 256;
    private static final int FAST_CACHE_MASK = FAST_CACHE_SIZE - 1;
    private final long[] fastSpecHashes = new long[FAST_CACHE_SIZE];
    private final String[] fastSpecKeys = new String[FAST_CACHE_SIZE];
    private final long[] fastSpecMods = new long[FAST_CACHE_SIZE];
    private final long[] fastPipeHashes = new long[FAST_CACHE_SIZE];
    private final long[] fastPipeHandles = new long[FAST_CACHE_SIZE];

    // Emulation-thread shadow of live GPU surface address ranges (zero-stall async hasSurface & DisplayTransfer)
    private final int[] emulSurfBase = new int[MAX_SURFACES];
    private final int[] emulSurfSize = new int[MAX_SURFACES];
    private int emulSurfCount;
    private int presentMaskResult;

    // Open draw-render-pass & state cache on Vulkan thread (avoids Begin/EndRenderPass per draw!)
    private Surface openDrawSurface;
    private int openDrawSlot = -1;
    private long boundPipeline = VK10.VK_NULL_HANDLE;
    private boolean viewportBound;
    private long renderPassOpens;

    // Emulation-thread TRIANGLE_LIST same-state draw batcher
    private final PicaPacket[] asyncPackets = new PicaPacket[ASYNC_SLOTS];
    private PicaPacket batchPkt;
    private int batchColorAddr;
    private int batchFbW, batchFbH;
    private int batchPrimMode;
    private int batchVertCount;
    private Pica200Gpu batchGpu;
    private long batchedDrawMerges;

    private final int[] combinedScratch = new int[400 * 480];
    private int[] texScratch = new int[256 * 256];
    private int asyncSlotCursor;
    private int inFlightAsync;
    private boolean firstTopSync = true;
    private boolean firstBotSync = true;

    private volatile int internalScale = 1;
    private volatile boolean textureFiltering = false;
    private volatile boolean antiAliasing = false;
    private volatile boolean closed;

    private N3dsVulkanBackend(VkContext ctx, boolean enableDirectWindow) {
        this.ctx = ctx;
        this.shaderCompiler = new VkShaderCompiler();

        long[] h = new long[15];
        VkPipelineCacheStore[] storeBox = new VkPipelineCacheStore[1];
        VkStagingRing[] rings = new VkStagingRing[3];
        VkTextureCache[] texBox = new VkTextureCache[1];
        VkImageTarget[] targets = new VkImageTarget[3];
        VkSwapchainWindow[] swapBox = new VkSwapchainWindow[1];
        long[][] poolsBox = new long[1][];

        ctx.runSync(() -> {
            storeBox[0] = new VkPipelineCacheStore(ctx, "3ds");
            rings[0] = new VkStagingRing(ctx, 8 * 1024 * 1024, VK10.VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
            rings[1] = new VkStagingRing(ctx, 2 * 1024 * 1024, VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT);
            rings[2] = new VkStagingRing(ctx, 16 * 1024 * 1024, VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT);
            texBox[0] = new VkTextureCache(ctx, 512, rings[2]);

            h[0] = createDrawRenderPass();
            h[1] = createBlitRenderPass();
            h[2] = createDrawDescLayout();
            h[3] = createPipeLayout(h[2], 0);
            h[4] = createBlitDescLayout(1);
            h[5] = createPipeLayout(h[4], 20); // vec4 + int
            h[6] = createBlitDescLayout(2);
            h[7] = createPipeLayout(h[6], 12); // 3 ints

            long t0 = System.nanoTime();
            h[8]  = VkShaderCompiler.createShaderModule(ctx, shaderCompiler.compileGlslToSpirv("3ds", "vk_pica_vs_v1", Shaderc.shaderc_glsl_vertex_shader, VK_PICA_VS));
            h[9]  = VkShaderCompiler.createShaderModule(ctx, shaderCompiler.compileGlslToSpirv("3ds", "vk_pica_uber_fs_v2", Shaderc.shaderc_glsl_fragment_shader, VK_PICA_UBER_FS));
            h[10] = VkShaderCompiler.createShaderModule(ctx, shaderCompiler.compileGlslToSpirv("3ds", "vk_quad_vs_v1", Shaderc.shaderc_glsl_vertex_shader, VK_QUAD_VS));
            h[11] = VkShaderCompiler.createShaderModule(ctx, shaderCompiler.compileGlslToSpirv("3ds", "vk_blit_fs_v1", Shaderc.shaderc_glsl_fragment_shader, VK_BLIT_FS));
            h[12] = VkShaderCompiler.createShaderModule(ctx, shaderCompiler.compileGlslToSpirv("3ds", "vk_stereo_fs_v1", Shaderc.shaderc_glsl_fragment_shader, VK_STEREO_FS));
            h[13] = createQuadPipeline(storeBox[0], h[1], h[5], h[10], h[11]);
            h[14] = createQuadPipeline(storeBox[0], h[1], h[7], h[10], h[12]);
            ctx.recordShaderCompileNanos(System.nanoTime() - t0);

            int slots = ctx.framesInFlight();
            long[] pools = new long[slots];
            for (int i = 0; i < slots; i++) pools[i] = createDescriptorPool();
            poolsBox[0] = pools;

            targets[0] = new VkImageTarget(ctx, 400, 240, false, h[1]);
            targets[1] = new VkImageTarget(ctx, 320, 240, false, h[1]);
            targets[2] = new VkImageTarget(ctx, 400, 480, false, VK10.VK_NULL_HANDLE);
            VkCommandBuffer cmd = ctx.ensureRecording();
            targets[0].clear(cmd, 0xFF00_0000, 1.0f);
            targets[1].clear(cmd, 0xFF00_0000, 1.0f);
            targets[2].clear(cmd, 0xFF00_0000, 1.0f);
            ctx.submitCurrentFrame(true);
            rings[0].resetSlot(ctx.currentFrameSlot());
            rings[1].resetSlot(ctx.currentFrameSlot());
            rings[2].resetSlot(ctx.currentFrameSlot());

            if (enableDirectWindow) {
                swapBox[0] = VkSwapchainWindow.tryCreate(ctx, "TouEmu Vulkan — Nintendo 3DS", 600, 720, true);
            }
            ctx.refreshVmaStatsOnThread();
        });

        this.pipelineStore = storeBox[0];
        this.vertexRing = rings[0];
        this.uboRing = rings[1];
        this.texStagingRing = rings[2];
        this.texCache = texBox[0];
        this.presentTopTarget = targets[0];
        this.presentBotTarget = targets[1];
        this.combinedSwapTarget = targets[2];
        this.swapchainWindow = swapBox[0];
        this.drawRenderPass = h[0];
        this.blitRenderPass = h[1];
        this.drawDescLayout = h[2];
        this.drawPipeLayout = h[3];
        this.blitDescLayout = h[4];
        this.blitPipeLayout = h[5];
        this.stereoDescLayout = h[6];
        this.stereoPipeLayout = h[7];
        this.picaVsMod = h[8];
        this.picaUberFsMod = h[9];
        this.quadVsMod = h[10];
        this.blitFsMod = h[11];
        this.stereoFsMod = h[12];
        this.blitPipeline = h[13];
        this.stereoPipeline = h[14];
        this.descriptorPools = poolsBox[0];
        this.descPoolUsed = new int[ctx.framesInFlight()];
        ctx.setFrameSlotBeginListener(this::onFrameSlotBeginOnVkThread);
        for (int i = 0; i < ASYNC_SLOTS; i++) asyncPackets[i] = new PicaPacket();
        precompileCommonPicaTevAsync();
    }

    private void onFrameSlotBeginOnVkThread(int slot) {
        vertexRing.resetSlot(slot);
        uboRing.resetSlot(slot);
        texStagingRing.resetSlot(slot);
        texCache.collectRetired(slot);
        VK10.vkResetDescriptorPool(ctx.device(), descriptorPools[slot], 0);
        descPoolUsed[slot] = 0;
    }

    /** Pre-compiles common PICA200 TEV variants to SPIR-V on the low-priority background worker. */
    private void precompileCommonPicaTevAsync() {
        int[][] common = {
                { 0, 0x0000_0000, 0x0000_0000 }, // Primary color only (no tex0)
                { 1, 0x0003_0003, 0x0000_0000 }, // Replace TEX0 (2D UI / fonts)
                { 1, 0x0003_0003, 0x0001_0001 }  // Modulate TEX0 * primary (3D meshes)
        };
        for (int[] cfg : common) {
            int[] regs = new int[0x300];
            regs[0x080] = cfg[0];
            regs[0x0C0] = cfg[1];
            regs[0x0C2] = cfg[2];
            String key = PicaShaderGen.stateKey(regs);
            scheduleSpecializedTevCompile(key, regs);
        }
    }

    private void scheduleSpecializedTevCompile(String specKey, int[] regs) {
        if (specializedFragModules.containsKey(specKey) || !bgCompiling.add(specKey)) return;
        int[] copy = regs.clone();
        shaderCompiler.submitBackground(() -> {
            try {
                String glsl450 = PicaShaderGen.specializedVulkanFragmentShader(copy);
                byte[] spv = shaderCompiler.compileGlslToSpirv("3ds", "spec_v2_" + specKey,
                        Shaderc.shaderc_glsl_fragment_shader, glsl450);
                ctx.submitAsync(() -> {
                    if (!closed && !specializedFragModules.containsKey(specKey)) {
                        long mod = VkShaderCompiler.createShaderModule(ctx, spv);
                        specializedFragModules.put(specKey, mod);
                        specializedCount.incrementAndGet();
                    }
                });
            } catch (Throwable ignored) { }
        });
    }

    public static N3dsVulkanBackend tryCreate(boolean directWindow) {
        VkContext ctx = VkContext.tryCreate(directWindow);
        if (ctx == null) return null;
        try {
            return new N3dsVulkanBackend(ctx, directWindow);
        } catch (Throwable t) {
            ctx.close();
            return null;
        }
    }

    private long createDrawRenderPass() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAttachmentDescription.Buffer atts = VkAttachmentDescription.calloc(2, stack);
            atts.get(0).format(VkImageTarget.COLOR_FORMAT).samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                    .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_LOAD).storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE)
                    .stencilLoadOp(VK10.VK_ATTACHMENT_LOAD_OP_DONT_CARE).stencilStoreOp(VK10.VK_ATTACHMENT_STORE_OP_DONT_CARE)
                    .initialLayout(VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                    .finalLayout(VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            atts.get(1).format(ctx.depthFormat()).samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                    .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_LOAD).storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE)
                    .stencilLoadOp(VK10.VK_ATTACHMENT_LOAD_OP_DONT_CARE).stencilStoreOp(VK10.VK_ATTACHMENT_STORE_OP_DONT_CARE)
                    .initialLayout(VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                    .finalLayout(VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
            VkAttachmentReference.Buffer colRef = VkAttachmentReference.calloc(1, stack)
                    .attachment(0).layout(VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            VkAttachmentReference depthRef = VkAttachmentReference.calloc(stack)
                    .attachment(1).layout(VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
            VkSubpassDescription.Buffer sub = VkSubpassDescription.calloc(1, stack)
                    .pipelineBindPoint(VK10.VK_PIPELINE_BIND_POINT_GRAPHICS)
                    .colorAttachmentCount(1).pColorAttachments(colRef).pDepthStencilAttachment(depthRef);
            VkRenderPassCreateInfo info = VkRenderPassCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO).pAttachments(atts).pSubpasses(sub);
            LongBuffer pRp = stack.mallocLong(1);
            VkContext.check(VK10.vkCreateRenderPass(ctx.device(), info, null, pRp), "vkCreateRenderPass(3DS-draw)");
            return pRp.get(0);
        }
    }

    private long createBlitRenderPass() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAttachmentDescription.Buffer atts = VkAttachmentDescription.calloc(1, stack);
            atts.get(0).format(VkImageTarget.COLOR_FORMAT).samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                    .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_DONT_CARE).storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE)
                    .stencilLoadOp(VK10.VK_ATTACHMENT_LOAD_OP_DONT_CARE).stencilStoreOp(VK10.VK_ATTACHMENT_STORE_OP_DONT_CARE)
                    .initialLayout(VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                    .finalLayout(VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            VkAttachmentReference.Buffer colRef = VkAttachmentReference.calloc(1, stack)
                    .attachment(0).layout(VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            VkSubpassDescription.Buffer sub = VkSubpassDescription.calloc(1, stack)
                    .pipelineBindPoint(VK10.VK_PIPELINE_BIND_POINT_GRAPHICS)
                    .colorAttachmentCount(1).pColorAttachments(colRef);
            VkRenderPassCreateInfo info = VkRenderPassCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO).pAttachments(atts).pSubpasses(sub);
            LongBuffer pRp = stack.mallocLong(1);
            VkContext.check(VK10.vkCreateRenderPass(ctx.device(), info, null, pRp), "vkCreateRenderPass(3DS-blit)");
            return pRp.get(0);
        }
    }

    private long createDrawDescLayout() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(2, stack);
            b.get(0).binding(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_VERTEX_BIT | VK10.VK_SHADER_STAGE_FRAGMENT_BIT);
            b.get(1).binding(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_FRAGMENT_BIT);
            VkDescriptorSetLayoutCreateInfo info = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO).pBindings(b);
            LongBuffer p = stack.mallocLong(1);
            VkContext.check(VK10.vkCreateDescriptorSetLayout(ctx.device(), info, null, p), "vkCreateDescriptorSetLayout(3DS)");
            return p.get(0);
        }
    }

    private long createBlitDescLayout(int samplers) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(samplers, stack);
            for (int i = 0; i < samplers; i++) {
                b.get(i).binding(i).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
                        .stageFlags(VK10.VK_SHADER_STAGE_FRAGMENT_BIT);
            }
            VkDescriptorSetLayoutCreateInfo info = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO).pBindings(b);
            LongBuffer p = stack.mallocLong(1);
            VkContext.check(VK10.vkCreateDescriptorSetLayout(ctx.device(), info, null, p), "vkCreateDescriptorSetLayout(blit)");
            return p.get(0);
        }
    }

    private long createPipeLayout(long descLayout, int pushConstBytes) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPipelineLayoutCreateInfo info = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                    .pSetLayouts(stack.longs(descLayout));
            if (pushConstBytes > 0) {
                VkPushConstantRange.Buffer pc = VkPushConstantRange.calloc(1, stack)
                        .stageFlags(VK10.VK_SHADER_STAGE_FRAGMENT_BIT).offset(0).size(pushConstBytes);
                info.pPushConstantRanges(pc);
            }
            LongBuffer p = stack.mallocLong(1);
            VkContext.check(VK10.vkCreatePipelineLayout(ctx.device(), info, null, p), "vkCreatePipelineLayout(3DS)");
            return p.get(0);
        }
    }

    private long createDescriptorPool() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(2, stack);
            sizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(MAX_DESC_SETS_PER_FRAME);
            sizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(MAX_DESC_SETS_PER_FRAME * 2);
            VkDescriptorPoolCreateInfo info = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
                    .maxSets(MAX_DESC_SETS_PER_FRAME).pPoolSizes(sizes);
            LongBuffer p = stack.mallocLong(1);
            VkContext.check(VK10.vkCreateDescriptorPool(ctx.device(), info, null, p), "vkCreateDescriptorPool(3DS)");
            return p.get(0);
        }
    }

    private long createQuadPipeline(VkPipelineCacheStore store, long rp, long layout, long vs, long fs) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
            stages.get(0).sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                    .stage(VK10.VK_SHADER_STAGE_VERTEX_BIT).module(vs).pName(stack.UTF8("main"));
            stages.get(1).sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                    .stage(VK10.VK_SHADER_STAGE_FRAGMENT_BIT).module(fs).pName(stack.UTF8("main"));
            VkPipelineVertexInputStateCreateInfo vi = VkPipelineVertexInputStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO);
            VkPipelineInputAssemblyStateCreateInfo ia = VkPipelineInputAssemblyStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO)
                    .topology(VK10.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP);
            VkPipelineViewportStateCreateInfo vp = VkPipelineViewportStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO).viewportCount(1).scissorCount(1);
            VkPipelineRasterizationStateCreateInfo rast = VkPipelineRasterizationStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO)
                    .polygonMode(VK10.VK_POLYGON_MODE_FILL).cullMode(VK10.VK_CULL_MODE_NONE).lineWidth(1.0f);
            VkPipelineMultisampleStateCreateInfo ms = VkPipelineMultisampleStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO)
                    .rasterizationSamples(VK10.VK_SAMPLE_COUNT_1_BIT);
            VkPipelineColorBlendAttachmentState.Buffer ba = VkPipelineColorBlendAttachmentState.calloc(1, stack)
                    .colorWriteMask(0xF).blendEnable(false);
            VkPipelineColorBlendStateCreateInfo bl = VkPipelineColorBlendStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO).pAttachments(ba);
            VkPipelineDynamicStateCreateInfo dyn = VkPipelineDynamicStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO)
                    .pDynamicStates(stack.ints(VK10.VK_DYNAMIC_STATE_VIEWPORT, VK10.VK_DYNAMIC_STATE_SCISSOR));
            VkGraphicsPipelineCreateInfo.Buffer pi = VkGraphicsPipelineCreateInfo.calloc(1, stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO)
                    .pStages(stages).pVertexInputState(vi).pInputAssemblyState(ia).pViewportState(vp)
                    .pRasterizationState(rast).pMultisampleState(ms).pColorBlendState(bl).pDynamicState(dyn)
                    .layout(layout).renderPass(rp).subpass(0);
            LongBuffer pPipe = stack.mallocLong(1);
            VkContext.check(VK10.vkCreateGraphicsPipelines(ctx.device(), store.handle(), pi, null, pPipe),
                    "vkCreateGraphicsPipelines(quad)");
            return pPipe.get(0);
        }
    }

    private void closeDrawRenderPassIfOpen() {
        if (openDrawSurface != null && ctx.isFrameRecording()) {
            VK10.vkCmdEndRenderPass(ctx.ensureRecording());
            openDrawSurface = null;
            openDrawSlot = -1;
            boundPipeline = VK10.VK_NULL_HANDLE;
            viewportBound = false;
        }
    }

    private void ensureDrawRenderPassOpen(VkCommandBuffer cmd, Surface s) {
        int slot = ctx.currentFrameSlot();
        if (openDrawSurface == s && openDrawSlot == slot) return;
        closeDrawRenderPassIfOpen();
        s.target.transitionColor(cmd, VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        s.target.transitionDepth(cmd, VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkRenderPassBeginInfo bi = VkRenderPassBeginInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO)
                    .renderPass(drawRenderPass)
                    .framebuffer(s.target.framebuffer());
            bi.renderArea().offset(VkOffset2D.calloc(stack).set(0, 0));
            bi.renderArea().extent().set(s.target.width(), s.target.height());
            VK10.vkCmdBeginRenderPass(cmd, bi, VK10.VK_SUBPASS_CONTENTS_INLINE);
            openDrawSurface = s;
            openDrawSlot = slot;
            boundPipeline = VK10.VK_NULL_HANDLE;
            viewportBound = false;
            renderPassOpens++;
        }
    }

    private long getOrCreateDrawPipelineFast(int primMode, int[] regs, long specHash, long fragMod, String specKey) {
        int depthReg = regs[0x107];
        boolean depthTest = (depthReg & 1) != 0;
        boolean depthWrite = depthTest && (depthReg & (1 << 12)) != 0;
        int depthFunc = (depthReg >>> 4) & 7;
        boolean blendEnable = (regs[0x100] & 0x100) != 0;
        int bf = regs[0x101];
        int topo = switch (primMode & 3) {
            case 1 -> VK10.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP;
            case 2 -> VK10.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_FAN;
            default -> VK10.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
        };
        long pipeHash = (fragMod != picaUberFsMod ? specHash : 0x55AA_1234_9876_5431L);
        pipeHash = (pipeHash ^ (topo * 31L) ^ ((depthTest ? 1L : 0L) << 8) ^ ((long) depthFunc << 12)
                ^ ((depthWrite ? 1L : 0L) << 16) ^ ((blendEnable ? 1L : 0L) << 20)
                ^ (Integer.toUnsignedLong(bf) << 24)) * 0x9E3779B97F4A7C15L;
        if (pipeHash == 0L) pipeHash = 1L;
        int slot = ((int) (pipeHash ^ (pipeHash >>> 32))) & FAST_CACHE_MASK;
        if (fastPipeHashes[slot] == pipeHash) {
            long p = fastPipeHandles[slot];
            if (p != VK10.VK_NULL_HANDLE) return p;
        }
        String shaderTag = (fragMod != picaUberFsMod && specKey != null) ? specKey : "uber";
        long pipe = getOrCreateDrawPipeline(primMode, regs, shaderTag, fragMod);
        fastPipeHashes[slot] = pipeHash;
        fastPipeHandles[slot] = pipe;
        return pipe;
    }

    private long getOrCreateDrawPipeline(int primMode, int[] regs, String shaderTag, long fragMod) {
        int depthReg = regs[0x107];
        boolean depthTest = (depthReg & 1) != 0;
        boolean depthWrite = depthTest && (depthReg & (1 << 12)) != 0;
        int depthFunc = (depthReg >>> 4) & 7;
        boolean blendEnable = (regs[0x100] & 0x100) != 0;
        int bf = regs[0x101];
        int topo = switch (primMode & 3) {
            case 1 -> VK10.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP;
            case 2 -> VK10.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_FAN;
            default -> VK10.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
        };
        String key = "p3d_" + shaderTag + "_t" + topo + "_z" + (depthTest ? 1 : 0) + depthFunc + (depthWrite ? 1 : 0)
                + "_b" + (blendEnable ? ("1_" + Integer.toHexString(bf)) : "0");
        long cached = pipelineStore.getPipeline(key);
        if (cached != VK10.VK_NULL_HANDLE) return cached;

        long t0 = System.nanoTime();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
            stages.get(0).sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                    .stage(VK10.VK_SHADER_STAGE_VERTEX_BIT).module(picaVsMod).pName(stack.UTF8("main"));
            stages.get(1).sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                    .stage(VK10.VK_SHADER_STAGE_FRAGMENT_BIT).module(fragMod).pName(stack.UTF8("main"));

            VkVertexInputBindingDescription.Buffer bind = VkVertexInputBindingDescription.calloc(1, stack)
                    .binding(0).stride(VERTEX_STRIDE).inputRate(VK10.VK_VERTEX_INPUT_RATE_VERTEX);
            VkVertexInputAttributeDescription.Buffer attrs = VkVertexInputAttributeDescription.calloc(3, stack);
            attrs.get(0).binding(0).location(0).format(VK10.VK_FORMAT_R32G32B32A32_SFLOAT).offset(0);
            attrs.get(1).binding(0).location(1).format(VK10.VK_FORMAT_R32G32B32A32_SFLOAT).offset(16);
            attrs.get(2).binding(0).location(2).format(VK10.VK_FORMAT_R32G32_SFLOAT).offset(32);
            VkPipelineVertexInputStateCreateInfo vi = VkPipelineVertexInputStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO)
                    .pVertexBindingDescriptions(bind).pVertexAttributeDescriptions(attrs);
            VkPipelineInputAssemblyStateCreateInfo ia = VkPipelineInputAssemblyStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO).topology(topo);
            VkPipelineViewportStateCreateInfo vp = VkPipelineViewportStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO).viewportCount(1).scissorCount(1);
            VkPipelineRasterizationStateCreateInfo rast = VkPipelineRasterizationStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO)
                    .polygonMode(VK10.VK_POLYGON_MODE_FILL).cullMode(VK10.VK_CULL_MODE_NONE).lineWidth(1.0f);
            VkPipelineMultisampleStateCreateInfo ms = VkPipelineMultisampleStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO)
                    .rasterizationSamples(VK10.VK_SAMPLE_COUNT_1_BIT);
            VkPipelineDepthStencilStateCreateInfo ds = VkPipelineDepthStencilStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO)
                    .depthTestEnable(depthTest).depthWriteEnable(depthWrite)
                    .depthCompareOp(mapDepthOp(depthFunc));

            int eqRgb = bf == 0 ? VK10.VK_BLEND_OP_ADD : mapBlendOp(bf & 7);
            int eqA = bf == 0 ? VK10.VK_BLEND_OP_ADD : mapBlendOp((bf >>> 8) & 7);
            int srcRgb = bf == 0 ? VK10.VK_BLEND_FACTOR_SRC_ALPHA : mapBlendFactor((bf >>> 16) & 15);
            int dstRgb = bf == 0 ? VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA : mapBlendFactor((bf >>> 20) & 15);
            int srcA = bf == 0 ? VK10.VK_BLEND_FACTOR_ONE : mapBlendFactor((bf >>> 24) & 15);
            int dstA = bf == 0 ? VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA : mapBlendFactor((bf >>> 28) & 15);
            VkPipelineColorBlendAttachmentState.Buffer ba = VkPipelineColorBlendAttachmentState.calloc(1, stack)
                    .colorWriteMask(0xF).blendEnable(blendEnable)
                    .srcColorBlendFactor(srcRgb).dstColorBlendFactor(dstRgb).colorBlendOp(eqRgb)
                    .srcAlphaBlendFactor(srcA).dstAlphaBlendFactor(dstA).alphaBlendOp(eqA);
            VkPipelineColorBlendStateCreateInfo bl = VkPipelineColorBlendStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO).pAttachments(ba);
            VkPipelineDynamicStateCreateInfo dyn = VkPipelineDynamicStateCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO)
                    .pDynamicStates(stack.ints(VK10.VK_DYNAMIC_STATE_VIEWPORT, VK10.VK_DYNAMIC_STATE_SCISSOR));

            VkGraphicsPipelineCreateInfo.Buffer pi = VkGraphicsPipelineCreateInfo.calloc(1, stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO)
                    .pStages(stages).pVertexInputState(vi).pInputAssemblyState(ia).pViewportState(vp)
                    .pRasterizationState(rast).pMultisampleState(ms).pDepthStencilState(ds)
                    .pColorBlendState(bl).pDynamicState(dyn).layout(drawPipeLayout).renderPass(drawRenderPass).subpass(0);
            LongBuffer pPipe = stack.mallocLong(1);
            VkContext.check(VK10.vkCreateGraphicsPipelines(ctx.device(), pipelineStore.handle(), pi, null, pPipe),
                    "vkCreateGraphicsPipelines(3DS)");
            long pipe = pPipe.get(0);
            pipelineStore.putPipeline(key, pipe);
            ctx.recordShaderCompileNanos(System.nanoTime() - t0);
            return pipe;
        }
    }

    private void ensureFrameStartedOnVkThread() {
        if (!ctx.isFrameRecording()) {
            ctx.ensureRecording();
        }
    }

    private Surface getOrCreateSurface(int colorAddr, int w, int h) {
        return getOrCreateSurface(colorAddr, w, h, true);
    }

    private Surface getOrCreateSurface(int colorAddr, int w, int h, boolean initialClear) {
        Surface s = surfaces.get(colorAddr);
        int sw = Math.max(1, w) * internalScale;
        int sh = Math.max(1, h) * internalScale;
        if (s != null) {
            if (s.width != w || s.height != h || s.target.width() != sw || s.target.height() != sh) {
                closeDrawRenderPassIfOpen();
                ctx.submitCurrentFrame(true);
                ctx.waitDeviceIdle();
                s.target.close();
                s.width = w;
                s.height = h;
                s.target = new VkImageTarget(ctx, sw, sh, true, drawRenderPass);
                ensureFrameStartedOnVkThread();
                if (initialClear) {
                    s.target.clear(ctx.ensureRecording(), 0xFF00_0000, 1.0f);
                }
            }
            return s;
        }
        if (surfaces.size() >= MAX_SURFACES) {
            Integer oldest = surfaces.keySet().iterator().next();
            Surface ev = surfaces.remove(oldest);
            if (ev != null) {
                closeDrawRenderPassIfOpen();
                ctx.submitCurrentFrame(true);
                ctx.waitDeviceIdle();
                ev.target.close();
            }
        }
        closeDrawRenderPassIfOpen();
        VkImageTarget t = new VkImageTarget(ctx, sw, sh, true, drawRenderPass);
        ensureFrameStartedOnVkThread();
        if (initialClear) {
            t.clear(ctx.ensureRecording(), 0xFF00_0000, 1.0f);
        }
        s = new Surface(colorAddr, w, h, t);
        surfaces.put(colorAddr, s);
        return s;
    }

    private Surface findContainingSurface(int addr) {
        Surface exact = surfaces.get(addr);
        if (exact != null) return exact;
        long target = Integer.toUnsignedLong(addr);
        for (Surface s : surfaces.values()) {
            long base = Integer.toUnsignedLong(s.baseAddr);
            if (target >= base && target < base + s.byteSize()) return s;
        }
        return null;
    }

    private void flushBatch() {
        if (batchPkt == null || batchVertCount <= 0) {
            batchPkt = null;
            batchVertCount = 0;
            return;
        }
        final PicaPacket pkt = batchPkt;
        final int cAddr = batchColorAddr;
        final int fw = batchFbW;
        final int fh = batchFbH;
        final int pm = batchPrimMode;
        final int n = batchVertCount;
        final Pica200Gpu g = batchGpu;
        batchPkt = null;
        batchVertCount = 0;
        inFlightAsync++;
        ctx.submitAsync(() -> drawOnVkThread(pkt.verts, cAddr, fw, fh, pm, n, pkt.regs, g));
    }

    private boolean canMergeIntoBatch(int colorAddr, int fbW, int fbH, int primMode, int vertexCount, int[] regs) {
        if (batchPkt == null || (primMode & 3) != 0 || (batchPrimMode & 3) != 0) return false;
        if (colorAddr != batchColorAddr || fbW != batchFbW || fbH != batchFbH) return false;
        if (batchVertCount + vertexCount > MAX_VERTS) return false;
        int[] prev = batchPkt.regs;
        if (regs[0x080] != prev[0x080] || regs[0x100] != prev[0x100] || regs[0x101] != prev[0x101]
                || regs[0x104] != prev[0x104] || regs[0x107] != prev[0x107]) {
            return false;
        }
        if ((regs[0x080] & 1) != 0) {
            if (regs[0x082] != prev[0x082] || regs[0x083] != prev[0x083]
                    || regs[0x085] != prev[0x085] || regs[0x08E] != prev[0x08E]) {
                return false;
            }
        }
        for (int s = 0; s < 6; s++) {
            int base = s < 4 ? (0x0C0 + s * 8) : (0x0F0 + (s - 4) * 8);
            if (regs[base] != prev[base] || regs[base + 1] != prev[base + 1]
                    || regs[base + 2] != prev[base + 2] || regs[base + 3] != prev[base + 3]
                    || regs[base + 4] != prev[base + 4]) {
                return false;
            }
        }
        return true;
    }

    private boolean hasEmulSurface(int addr) {
        long target = Integer.toUnsignedLong(addr);
        for (int i = 0; i < emulSurfCount; i++) {
            int baseInt = emulSurfBase[i];
            if (baseInt == addr) return true;
            long base = Integer.toUnsignedLong(baseInt);
            if (target >= base && target < base + emulSurfSize[i]) return true;
        }
        return false;
    }

    private void trackEmulSurface(int addr, int w, int h) {
        int bytes = Math.max(1, w) * Math.max(1, h) * 4;
        for (int i = 0; i < emulSurfCount; i++) {
            if (emulSurfBase[i] == addr) {
                emulSurfSize[i] = bytes;
                return;
            }
        }
        if (emulSurfCount >= MAX_SURFACES) {
            System.arraycopy(emulSurfBase, 1, emulSurfBase, 0, MAX_SURFACES - 1);
            System.arraycopy(emulSurfSize, 1, emulSurfSize, 0, MAX_SURFACES - 1);
            emulSurfCount = MAX_SURFACES - 1;
        }
        emulSurfBase[emulSurfCount] = addr;
        emulSurfSize[emulSurfCount] = bytes;
        emulSurfCount++;
    }

    private void untrackEmulSurface(int addr) {
        for (int i = 0; i < emulSurfCount; i++) {
            if (emulSurfBase[i] == addr) {
                int last = --emulSurfCount;
                emulSurfBase[i] = emulSurfBase[last];
                emulSurfSize[i] = emulSurfSize[last];
                return;
            }
        }
    }

    @Override
    public void reset() {
        if (closed) return;
        batchPkt = null;
        batchVertCount = 0;
        emulSurfCount = 0;
        inFlightAsync = 0;
        firstTopSync = true;
        firstBotSync = true;
        ctx.runSync(() -> {
            closeDrawRenderPassIfOpen();
            ctx.submitCurrentFrame(true);
            ctx.waitDeviceIdle();
            for (Surface s : surfaces.values()) s.target.close();
            surfaces.clear();
            texCache.clearAllDeferred();
        });
    }

    @Override
    public void setQuality(int internalScale, boolean textureFiltering, boolean antiAliasing) {
        flushBatch();
        this.internalScale = Math.max(1, Math.min(2, internalScale));
        this.textureFiltering = textureFiltering;
        this.antiAliasing = antiAliasing;
    }

    @Override
    public boolean hasSurface(int colorAddr) {
        if (closed || colorAddr == 0) return false;
        return hasEmulSurface(colorAddr);
    }

    @Override
    public void clearSurface(int colorAddr, int width, int height, int clearArgb, boolean clearDepth) {
        if (closed || colorAddr == 0) return;
        flushBatch();
        int w = Math.max(1, width);
        int h = Math.max(1, height);
        trackEmulSurface(colorAddr, w, h);
        inFlightAsync++;
        ctx.submitAsync(() -> {
            ensureFrameStartedOnVkThread();
            closeDrawRenderPassIfOpen();
            boolean existed = surfaces.containsKey(colorAddr);
            Surface s = getOrCreateSurface(colorAddr, w, h, false);
            s.target.clear(ctx.ensureRecording(), clearArgb, 1.0f, clearDepth || !existed);
        });
    }

    @Override
    public void invalidateSurface(int colorAddr) {
        if (closed || colorAddr == 0 || !hasEmulSurface(colorAddr)) return;
        flushBatch();
        untrackEmulSurface(colorAddr);
        ctx.submitAsync(() -> {
            closeDrawRenderPassIfOpen();
            Surface rem = surfaces.remove(colorAddr);
            if (rem != null) {
                ctx.submitCurrentFrame(true);
                ctx.waitDeviceIdle();
                rem.target.close();
            }
        });
    }

    @Override
    public void drawPrimitives(int colorAddr, int fbW, int fbH, int primMode, int vertexCount,
                               float[] vx, float[] vy, float[] vz, float[] vw,
                               float[] vr, float[] vg, float[] vb, float[] va,
                               float[] vu, float[] vv,
                               int[] picaRegs, Pica200Gpu gpu) {
        if (closed || vertexCount < 3 || colorAddr == 0) return;
        int n = Math.min(MAX_VERTS, vertexCount);
        trackEmulSurface(colorAddr, fbW, fbH);

        if (canMergeIntoBatch(colorAddr, fbW, fbH, primMode, n, picaRegs)) {
            PicaPacket pkt = batchPkt;
            int totalFloats = (batchVertCount + n) * FLOATS_PER_VERTEX;
            if (pkt.verts.length < totalFloats) {
                pkt.verts = java.util.Arrays.copyOf(pkt.verts, Math.min(MAX_VERTS * FLOATS_PER_VERTEX,
                        Math.max(pkt.verts.length * 2, totalFloats)));
            }
            packVerts(pkt.verts, batchVertCount * FLOATS_PER_VERTEX, n, vx, vy, vz, vw, vr, vg, vb, va, vu, vv);
            batchVertCount += n;
            batchedDrawMerges++;
            return;
        }

        flushBatch();
        if (inFlightAsync >= ASYNC_SLOTS - 1) {
            ctx.drainAsync();
            inFlightAsync = 0;
        }
        PicaPacket pkt = asyncPackets[(asyncSlotCursor++) & (ASYNC_SLOTS - 1)];
        int floatCount = n * FLOATS_PER_VERTEX;
        if (pkt.verts.length < floatCount) pkt.verts = new float[Math.max(2048, floatCount)];
        packVerts(pkt.verts, 0, n, vx, vy, vz, vw, vr, vg, vb, va, vu, vv);
        System.arraycopy(picaRegs, 0, pkt.regs, 0, Math.min(picaRegs.length, pkt.regs.length));

        if ((primMode & 3) == 0 && n < MAX_VERTS) {
            batchPkt = pkt;
            batchColorAddr = colorAddr;
            batchFbW = fbW;
            batchFbH = fbH;
            batchPrimMode = primMode;
            batchVertCount = n;
            batchGpu = gpu;
        } else {
            inFlightAsync++;
            ctx.submitAsync(() -> drawOnVkThread(pkt.verts, colorAddr, fbW, fbH, primMode, n, pkt.regs, gpu));
        }
    }

    private static void packVerts(float[] dst, int startPos, int n,
                                  float[] vx, float[] vy, float[] vz, float[] vw,
                                  float[] vr, float[] vg, float[] vb, float[] va,
                                  float[] vu, float[] vv) {
        int p = startPos;
        for (int i = 0; i < n; i++, p += FLOATS_PER_VERTEX) {
            dst[p]     = vx[i]; dst[p + 1] = vy[i]; dst[p + 2] = vz[i]; dst[p + 3] = vw[i];
            dst[p + 4] = vr[i]; dst[p + 5] = vg[i]; dst[p + 6] = vb[i]; dst[p + 7] = va[i];
            dst[p + 8] = vu[i]; dst[p + 9] = vv[i];
        }
    }

    private void drawOnVkThread(float[] verts, int colorAddr, int fbW, int fbH, int primMode, int n,
                                int[] regs, Pica200Gpu gpu) {
        ensureFrameStartedOnVkThread();
        Surface s = getOrCreateSurface(colorAddr, fbW, fbH);

        // Texture unit 0 (Morton 8x8 decoded via Pica200Gpu concurrent memory reader)
        boolean tex0Enabled = (regs[0x080] & 1) != 0 && regs[0x085] != 0;
        VkTextureCache.TexEntry texEntry = texCache.dummyWhite();
        int wrapS = 0, wrapT = 0;
        boolean texLinear = textureFiltering;
        if (tex0Enabled) {
            int texAddr = Pica200Gpu.picaPhysToVirtual(regs[0x085] << 3);
            int dim = regs[0x082];
            int tw = (dim >>> 16) & 0x7FF;
            int th = dim & 0x7FF;
            int fmt = regs[0x08E] & 0xF;
            if (texAddr != 0 && tw > 0 && th > 0 && tw <= 1024 && th <= 1024) {
                int param = regs[0x083];
                wrapT = mapPicaWrap((param >>> 8) & 7);
                wrapS = mapPicaWrap((param >>> 12) & 7);
                texLinear = textureFiltering || ((param & 0x06) != 0);
                long key = (((long) texAddr) << 24) ^ (((long) tw) << 12) ^ th ^ ((long) fmt << 56);
                long hash = gpu.textureContentHash(texAddr, tw, th, fmt);
                VkTextureCache.TexEntry cached = texCache.getIfPresent(key, tw, th, hash);
                if (cached != null) {
                    texEntry = cached;
                } else {
                    closeDrawRenderPassIfOpen();
                    if (texScratch.length < tw * th) texScratch = new int[tw * th];
                    gpu.decodeTextureMortonToArgb(texAddr, tw, th, fmt, texScratch);
                    texEntry = texCache.getOrUpload(key, tw, th, hash, texScratch, texStagingRing);
                }
            } else {
                tex0Enabled = false;
            }
        }

        // Refresh frame slot AFTER getOrCreateSurface / texture upload (either may have submitted & advanced the slot)
        ensureFrameStartedOnVkThread();
        int slot = ctx.currentFrameSlot();
        if (descPoolUsed[slot] >= MAX_DESC_SETS_PER_FRAME - 4) {
            closeDrawRenderPassIfOpen();
            ctx.submitCurrentFrame(true);
            ensureFrameStartedOnVkThread();
            slot = ctx.currentFrameSlot();
        }

        long vboOff = vertexRing.writeFloats(slot, verts, n * FLOATS_PER_VERTEX, 16);
        long uboOff = uboRing.allocate(slot, UBO_SIZE_BYTES, (int) ctx.minUboAlignment());
        if (vboOff < 0L || uboOff < 0L) {
            closeDrawRenderPassIfOpen();
            ctx.submitCurrentFrame(true);
            ensureFrameStartedOnVkThread();
            slot = ctx.currentFrameSlot();
            vboOff = vertexRing.writeFloats(slot, verts, n * FLOATS_PER_VERTEX, 16);
            uboOff = uboRing.allocate(slot, UBO_SIZE_BYTES, (int) ctx.minUboAlignment());
            if (vboOff < 0L || uboOff < 0L) return;
        }
        writePicaUbo(uboRing.mappedAddress(uboOff), fbW, fbH, tex0Enabled, regs);

        long specHash = PicaShaderGen.stateHash(regs);
        int specSlot = ((int) (specHash ^ (specHash >>> 32))) & FAST_CACHE_MASK;
        long fragMod = picaUberFsMod;
        String specKey = null;
        if (fastSpecHashes[specSlot] == specHash) {
            long cachedMod = fastSpecMods[specSlot];
            if (cachedMod != VK10.VK_NULL_HANDLE) {
                fragMod = cachedMod;
                specKey = fastSpecKeys[specSlot];
            } else {
                specKey = fastSpecKeys[specSlot];
                Long sm = specKey != null ? specializedFragModules.get(specKey) : null;
                if (sm != null && sm != VK10.VK_NULL_HANDLE) {
                    fragMod = sm;
                    fastSpecMods[specSlot] = sm;
                }
            }
        } else {
            specKey = PicaShaderGen.stateKey(regs);
            Long sm = specializedFragModules.get(specKey);
            if (sm != null && sm != VK10.VK_NULL_HANDLE) {
                fragMod = sm;
            } else {
                scheduleSpecializedTevCompile(specKey, regs);
            }
            fastSpecHashes[specSlot] = specHash;
            fastSpecKeys[specSlot] = specKey;
            fastSpecMods[specSlot] = (sm != null && sm != VK10.VK_NULL_HANDLE) ? sm : VK10.VK_NULL_HANDLE;
        }

        VkCommandBuffer cmd = ctx.ensureRecording();
        ensureDrawRenderPassOpen(cmd, s);

        long pipe = getOrCreateDrawPipelineFast(primMode, regs, specHash, fragMod, specKey);
        if (pipe != boundPipeline) {
            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipe);
            boundPipeline = pipe;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (!viewportBound) {
                VkViewport.Buffer vp = VkViewport.calloc(1, stack)
                        .x(0f).y(0f).width(s.target.width()).height(s.target.height()).minDepth(0f).maxDepth(1f);
                VK10.vkCmdSetViewport(cmd, 0, vp);
                VkRect2D.Buffer sc = VkRect2D.calloc(1, stack);
                sc.offset().set(0, 0);
                sc.extent().set(s.target.width(), s.target.height());
                VK10.vkCmdSetScissor(cmd, 0, sc);
                viewportBound = true;
            }

            VkDescriptorSetAllocateInfo dsAi = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                    .descriptorPool(descriptorPools[slot])
                    .pSetLayouts(stack.longs(drawDescLayout));
            LongBuffer pSet = stack.mallocLong(1);
            VkContext.check(VK10.vkAllocateDescriptorSets(ctx.device(), dsAi, pSet), "vkAllocateDescriptorSets(3DS)");
            long set = pSet.get(0);
            descPoolUsed[slot]++;

            VkDescriptorBufferInfo.Buffer bufInfo = VkDescriptorBufferInfo.calloc(1, stack)
                    .buffer(uboRing.buffer()).offset(uboOff).range(UBO_SIZE_BYTES);
            VkDescriptorImageInfo.Buffer imgInfo = VkDescriptorImageInfo.calloc(1, stack)
                    .sampler(texCache.sampler(texLinear, wrapS, wrapT))
                    .imageView(texEntry.view)
                    .imageLayout(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(2, stack);
            w.get(0).sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(set).dstBinding(0)
                    .descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(bufInfo);
            w.get(1).sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(set).dstBinding(1)
                    .descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(imgInfo);
            VK10.vkUpdateDescriptorSets(ctx.device(), w, null);

            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                    drawPipeLayout, 0, stack.longs(set), null);
            VK10.vkCmdBindVertexBuffers(cmd, 0, stack.longs(vertexRing.buffer()), stack.longs(vboOff));
            VK10.vkCmdDraw(cmd, n, 1, 0, 0);
        }
    }

    private static void writePicaUbo(long addr, int fbW, int fbH, boolean tex0Enabled, int[] regs) {
        MemoryUtil.memPutFloat(addr, Math.max(1, fbW));
        MemoryUtil.memPutFloat(addr + 4, Math.max(1, fbH));
        MemoryUtil.memPutFloat(addr + 8, tex0Enabled ? 1.0f : 0.0f);
        MemoryUtil.memPutInt(addr + 12, regs[0x104]); // alphaTest bits read via floatBitsToInt
        for (int s = 0; s < 6; s++) {
            int base = s < 4 ? (0x0C0 + s * 8) : (0x0F0 + (s - 4) * 8);
            long so = addr + 16 + s * 16;
            MemoryUtil.memPutInt(so, regs[base]);
            MemoryUtil.memPutInt(so + 4, regs[base + 2]);
            MemoryUtil.memPutInt(so + 8, regs[base + 1]);
            MemoryUtil.memPutInt(so + 12, regs[base + 4]);
            int col = regs[base + 3];
            long co = addr + 112 + s * 16;
            MemoryUtil.memPutFloat(co, (col & 0xFF) * (1.0f / 255.0f));
            MemoryUtil.memPutFloat(co + 4, ((col >>> 8) & 0xFF) * (1.0f / 255.0f));
            MemoryUtil.memPutFloat(co + 8, ((col >>> 16) & 0xFF) * (1.0f / 255.0f));
            MemoryUtil.memPutFloat(co + 12, ((col >>> 24) & 0xFF) * (1.0f / 255.0f));
        }
    }

    @Override
    public boolean displayTransfer(int inAddr, int outAddr, int inW, int inH, int outW, int outH, boolean flipY) {
        if (closed || inAddr == 0 || outAddr == 0 || !hasEmulSurface(inAddr)) return false;
        flushBatch();
        int dstW = outW > 0 ? outW : inW;
        int dstH = outH > 0 ? outH : inH;
        trackEmulSurface(outAddr, dstW, dstH);
        inFlightAsync++;
        ctx.submitAsync(() -> {
            closeDrawRenderPassIfOpen();
            Surface src = findContainingSurface(inAddr);
            if (src == null) return;
            Surface dst = getOrCreateSurface(outAddr, dstW, dstH);
            ensureFrameStartedOnVkThread();
            int slot = ctx.currentFrameSlot();
            if (descPoolUsed[slot] >= MAX_DESC_SETS_PER_FRAME - 4) {
                ctx.submitCurrentFrame(true);
                ensureFrameStartedOnVkThread();
                slot = ctx.currentFrameSlot();
            }

            int byteOffset = Math.max(0, inAddr - src.baseAddr);
            int rowStride = Math.max(1, src.width) * src.bpp;
            int rowOffset = byteOffset / rowStride;
            int copyW = Math.min(inW, dstW);
            int copyH = Math.min(inH, dstH);
            float u0 = 0.0f;
            float uScale = Math.min(1.0f, (float) copyW / Math.max(1, src.width));
            float vScale = Math.min(1.0f, (float) copyH / Math.max(1, src.height));
            float v0 = Math.max(0.0f, Math.min(1.0f - vScale, (float) rowOffset / Math.max(1, src.height)));

            VkCommandBuffer cmd = ctx.ensureRecording();
            src.target.transitionColor(cmd, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            dst.target.transitionColor(cmd, VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);

            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkRenderPassBeginInfo bi = VkRenderPassBeginInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO)
                        .renderPass(blitRenderPass).framebuffer(dst.target.colorOnlyFramebuffer(blitRenderPass));
                bi.renderArea().offset(VkOffset2D.calloc(stack).set(0, 0));
                bi.renderArea().extent().set(dst.target.width(), dst.target.height());
                VK10.vkCmdBeginRenderPass(cmd, bi, VK10.VK_SUBPASS_CONTENTS_INLINE);

                VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, blitPipeline);
                VkViewport.Buffer vp = VkViewport.calloc(1, stack)
                        .x(0f).y(0f).width(dst.target.width()).height(dst.target.height()).minDepth(0f).maxDepth(1f);
                VK10.vkCmdSetViewport(cmd, 0, vp);
                VkRect2D.Buffer sc = VkRect2D.calloc(1, stack);
                sc.offset().set(0, 0);
                sc.extent().set(dst.target.width(), dst.target.height());
                VK10.vkCmdSetScissor(cmd, 0, sc);

                VkDescriptorSetAllocateInfo ai = VkDescriptorSetAllocateInfo.calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                        .descriptorPool(descriptorPools[slot]).pSetLayouts(stack.longs(blitDescLayout));
                LongBuffer pSet = stack.mallocLong(1);
                VkContext.check(VK10.vkAllocateDescriptorSets(ctx.device(), ai, pSet), "vkAllocateDescriptorSets(blit)");
                long set = pSet.get(0);
                descPoolUsed[slot]++;

                VkDescriptorImageInfo.Buffer img = VkDescriptorImageInfo.calloc(1, stack)
                        .sampler(texCache.sampler(true, 0, 0))
                        .imageView(src.target.colorView())
                        .imageLayout(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(1, stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(set).dstBinding(0)
                        .descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(img);
                VK10.vkUpdateDescriptorSets(ctx.device(), w, null);

                ByteBuffer pc = stack.malloc(20).order(ByteOrder.LITTLE_ENDIAN);
                pc.putFloat(0, u0).putFloat(4, v0).putFloat(8, uScale).putFloat(12, vScale).putInt(16, flipY ? 1 : 0);
                VK10.vkCmdPushConstants(cmd, blitPipeLayout, VK10.VK_SHADER_STAGE_FRAGMENT_BIT, 0, pc);
                VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, blitPipeLayout, 0, stack.longs(set), null);
                VK10.vkCmdDraw(cmd, 4, 1, 0, 0);
                VK10.vkCmdEndRenderPass(cmd);
            }
        });
        return true;
    }

    @Override
    public int presentScreens(int[] outArgb, int outWidth,
                              int topLeftAddr, int topRightAddr, int botAddr, int stereoModeOrdinal) {
        if (closed) return 0;
        flushBatch();
        if (!hasEmulSurface(topLeftAddr) && !hasEmulSurface(botAddr)) return 0;
        inFlightAsync = 0;
        presentMaskResult = 0;
        // VkContext.runSync drains all queued async commands before running this task (single round-trip!)
        ctx.runSync(() -> {
            closeDrawRenderPassIfOpen();
            Surface topL = surfaces.get(topLeftAddr);
            Surface topR = topRightAddr != 0 ? surfaces.get(topRightAddr) : null;
            Surface bot = surfaces.get(botAddr);
            if (topL == null && bot == null) return;
            int mask = 0;
            ensureFrameStartedOnVkThread();

            if (topL != null) {
                boolean rotate = topL.width == 240 && topL.height >= 400;
                renderStereoPass(topL.target, topR != null ? topR.target : null, presentTopTarget,
                        stereoModeOrdinal, rotate);
                mask |= 1;
            }
            if (bot != null) {
                boolean rotate = bot.width == 240 && bot.height >= 320;
                renderStereoPass(bot.target, null, presentBotTarget, 0, rotate);
                mask |= 2;
            }

            // Composite active screens onto single 400x480 GPU target so both swapchain and
            // async Swing readback require at most ONE GPU submission per frame (eliminating 2-slot stalls).
            VkCommandBuffer cmd = ctx.ensureRecording();
            if ((mask & 1) != 0) {
                presentTopTarget.blitTo(cmd, combinedSwapTarget, 0, 0, 400, 240, 0, 0, 400, 240, false);
            }
            if ((mask & 2) != 0) {
                presentBotTarget.blitTo(cmd, combinedSwapTarget, 0, 0, 320, 240, 40, 240, 360, 480, false);
            }

            if (swapchainWindow != null && !swapchainWindow.shouldClose()) {
                vertexRing.flushSlot(ctx.currentFrameSlot());
                uboRing.flushSlot(ctx.currentFrameSlot());
                texStagingRing.flushSlot(ctx.currentFrameSlot());
                swapchainWindow.presentImage(combinedSwapTarget);
                presentMaskResult = mask;
                return;
            }

            vertexRing.flushSlot(ctx.currentFrameSlot());
            uboRing.flushSlot(ctx.currentFrameSlot());
            texStagingRing.flushSlot(ctx.currentFrameSlot());
            boolean sync = firstTopSync;
            firstTopSync = false;
            firstBotSync = false;
            if (outWidth == 400 && (mask == 3)) {
                combinedSwapTarget.copyToArgb(outArgb, 400, 480, sync);
            } else {
                combinedSwapTarget.copyToArgb(combinedScratch, 400, 480, sync);
                if ((mask & 1) != 0) {
                    for (int y = 0; y < 240; y++) {
                        System.arraycopy(combinedScratch, y * 400, outArgb, y * outWidth, 400);
                    }
                }
                if ((mask & 2) != 0) {
                    for (int y = 0; y < 240; y++) {
                        System.arraycopy(combinedScratch, (240 + y) * 400 + 40, outArgb, (240 + y) * outWidth + 40, 320);
                    }
                }
            }
            presentMaskResult = mask;
        });
        return presentMaskResult;
    }

    private void renderStereoPass(VkImageTarget left, VkImageTarget right, VkImageTarget dst,
                                  int stereoMode, boolean rotate) {
        int slot = ctx.currentFrameSlot();
        if (descPoolUsed[slot] >= MAX_DESC_SETS_PER_FRAME - 4) {
            ctx.submitCurrentFrame(true);
            ensureFrameStartedOnVkThread();
            slot = ctx.currentFrameSlot();
        }
        VkCommandBuffer cmd = ctx.ensureRecording();
        left.transitionColor(cmd, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        if (right != null) right.transitionColor(cmd, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        dst.transitionColor(cmd, VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkRenderPassBeginInfo bi = VkRenderPassBeginInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO)
                    .renderPass(blitRenderPass).framebuffer(dst.framebuffer());
            bi.renderArea().offset(VkOffset2D.calloc(stack).set(0, 0));
            bi.renderArea().extent().set(dst.width(), dst.height());
            VK10.vkCmdBeginRenderPass(cmd, bi, VK10.VK_SUBPASS_CONTENTS_INLINE);

            VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, stereoPipeline);
            VkViewport.Buffer vp = VkViewport.calloc(1, stack)
                    .x(0f).y(0f).width(dst.width()).height(dst.height()).minDepth(0f).maxDepth(1f);
            VK10.vkCmdSetViewport(cmd, 0, vp);
            VkRect2D.Buffer sc = VkRect2D.calloc(1, stack);
            sc.offset().set(0, 0);
            sc.extent().set(dst.width(), dst.height());
            VK10.vkCmdSetScissor(cmd, 0, sc);

            VkDescriptorSetAllocateInfo ai = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                    .descriptorPool(descriptorPools[slot]).pSetLayouts(stack.longs(stereoDescLayout));
            LongBuffer pSet = stack.mallocLong(1);
            VkContext.check(VK10.vkAllocateDescriptorSets(ctx.device(), ai, pSet), "vkAllocateDescriptorSets(stereo)");
            long set = pSet.get(0);
            descPoolUsed[slot]++;

            long samp = texCache.sampler(true, 0, 0);
            VkDescriptorImageInfo.Buffer img0 = VkDescriptorImageInfo.calloc(1, stack)
                    .sampler(samp).imageView(left.colorView()).imageLayout(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            VkDescriptorImageInfo.Buffer img1 = VkDescriptorImageInfo.calloc(1, stack)
                    .sampler(samp).imageView(right != null ? right.colorView() : left.colorView())
                    .imageLayout(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(2, stack);
            w.get(0).sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(set).dstBinding(0)
                    .descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(img0);
            w.get(1).sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET).dstSet(set).dstBinding(1)
                    .descriptorCount(1)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(img1);
            VK10.vkUpdateDescriptorSets(ctx.device(), w, null);

            ByteBuffer pc = stack.malloc(12).order(ByteOrder.LITTLE_ENDIAN);
            pc.putInt(0, stereoMode).putInt(4, right != null ? 1 : 0).putInt(8, rotate ? 1 : 0);
            VK10.vkCmdPushConstants(cmd, stereoPipeLayout, VK10.VK_SHADER_STAGE_FRAGMENT_BIT, 0, pc);
            VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, stereoPipeLayout, 0, stack.longs(set), null);
            VK10.vkCmdDraw(cmd, 4, 1, 0, 0);
            VK10.vkCmdEndRenderPass(cmd);
        }
    }

    @Override
    public boolean readSurfaceArgb(int colorAddr, int[] dstArgb, int width, int height) {
        if (closed) return false;
        flushBatch();
        inFlightAsync = 0;
        return ctx.callSyncBoolean(() -> {
            closeDrawRenderPassIfOpen();
            Surface s = surfaces.get(colorAddr);
            if (s == null || s.width != width || s.height != height) return false;
            vertexRing.flushSlot(ctx.currentFrameSlot());
            uboRing.flushSlot(ctx.currentFrameSlot());
            texStagingRing.flushSlot(ctx.currentFrameSlot());
            s.target.copyToArgb(dstArgb, width, height, true);
            return true;
        });
    }

    private static int mapPicaWrap(int w) {
        return switch (w) {
            case 2 -> 1; // REPEAT
            case 3 -> 2; // MIRRORED_REPEAT
            default -> 0; // CLAMP_TO_EDGE
        };
    }

    private static int mapDepthOp(int f) {
        return switch (f & 7) {
            case 0 -> VK10.VK_COMPARE_OP_NEVER;
            case 1 -> VK10.VK_COMPARE_OP_ALWAYS;
            case 2 -> VK10.VK_COMPARE_OP_EQUAL;
            case 3 -> VK10.VK_COMPARE_OP_NOT_EQUAL;
            case 4 -> VK10.VK_COMPARE_OP_LESS;
            case 5 -> VK10.VK_COMPARE_OP_LESS_OR_EQUAL;
            case 6 -> VK10.VK_COMPARE_OP_GREATER;
            case 7 -> VK10.VK_COMPARE_OP_GREATER_OR_EQUAL;
            default -> VK10.VK_COMPARE_OP_LESS_OR_EQUAL;
        };
    }

    private static int mapBlendOp(int eq) {
        return switch (eq & 7) {
            case 1 -> VK10.VK_BLEND_OP_SUBTRACT;
            case 2 -> VK10.VK_BLEND_OP_REVERSE_SUBTRACT;
            case 3 -> VK10.VK_BLEND_OP_MIN;
            case 4 -> VK10.VK_BLEND_OP_MAX;
            default -> VK10.VK_BLEND_OP_ADD;
        };
    }

    private static int mapBlendFactor(int f) {
        return switch (f & 15) {
            case 0 -> VK10.VK_BLEND_FACTOR_ZERO;
            case 1 -> VK10.VK_BLEND_FACTOR_ONE;
            case 2 -> VK10.VK_BLEND_FACTOR_SRC_COLOR;
            case 3 -> VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_COLOR;
            case 4 -> VK10.VK_BLEND_FACTOR_DST_COLOR;
            case 5 -> VK10.VK_BLEND_FACTOR_ONE_MINUS_DST_COLOR;
            case 6 -> VK10.VK_BLEND_FACTOR_SRC_ALPHA;
            case 7 -> VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
            case 8 -> VK10.VK_BLEND_FACTOR_DST_ALPHA;
            case 9 -> VK10.VK_BLEND_FACTOR_ONE_MINUS_DST_ALPHA;
            case 14 -> VK10.VK_BLEND_FACTOR_SRC_ALPHA_SATURATE;
            default -> VK10.VK_BLEND_FACTOR_ONE;
        };
    }

    public VkContext vkContext() { return ctx; }
    public VkSwapchainWindow swapchainWindow() { return swapchainWindow; }
    public long batchedDrawMerges() { return batchedDrawMerges; }
    public long renderPassOpens() { return renderPassOpens; }

    @Override public Api api() { return Api.VULKAN; }
    @Override public String deviceName() { return ctx.deviceName(); }
    @Override public String apiVersion() { return ctx.apiVersion(); }
    @Override public int framesInFlight() { return ctx.framesInFlight(); }
    @Override public boolean supportsDirectPresentation() { return swapchainWindow != null; }
    @Override public TimingSource timingSource() { return ctx; }
    @Override public VmaMemoryStats vmaMemoryStats() { return ctx.vmaMemoryStats(); }
    @Override public CacheStats cacheStats() {
        int shaders = 5 + specializedCount.get();
        return new CacheStats(texCache.size(), shaders, pipelineStore.pipelineCount() + 2,
                "spvComp=" + shaderCompiler.compiledCount() + ", spvHits=" + shaderCompiler.diskCacheHits()
                        + ", surf=" + surfaces.size());
    }
    @Override public GpuError lastGpuError() { return ctx.lastVulkanError(); }
    @Override public String queueLockStateSummary() { return ctx.queueLockStateSummary(); }
    @Override public boolean hasFatalGpuError() { return ctx.isDeviceLost(); }
    public int specializedShaderCount() { return specializedCount.get(); }
    public long textureCacheHits() { return texCache.hits(); }

    @Override
    public String backendInfo() {
        return "Vulkan " + ctx.apiVersion() + " PICA200 (" + ctx.deviceName() + ", " + internalScale + "x"
                + ", fif=" + ctx.framesInFlight()
                + (swapchainWindow != null ? ", Swapchain" : ", AsyncRing")
                + ", spv=" + shaderCompiler.compiledCount()
                + ", spvHits=" + shaderCompiler.diskCacheHits()
                + ", spec=" + specializedCount.get()
                + ", merges=" + batchedDrawMerges
                + ", rp=" + renderPassOpens
                + ", pipes=" + pipelineStore.pipelineCount()
                + ", tex=" + texCache.size() + ")";
    }

    @Override
    public void close() {
        if (closed) return;
        flushBatch();
        closed = true;
        shaderCompiler.close();
        try {
            ctx.runSync(() -> {
                closeDrawRenderPassIfOpen();
                ctx.waitDeviceIdle();
                if (swapchainWindow != null) swapchainWindow.close();
                for (Surface s : surfaces.values()) s.target.close();
                surfaces.clear();
                presentTopTarget.close();
                presentBotTarget.close();
                combinedSwapTarget.close();
                texCache.close();
                vertexRing.close();
                uboRing.close();
                texStagingRing.close();
                pipelineStore.close();
                for (Long m : specializedFragModules.values()) {
                    if (m != VK10.VK_NULL_HANDLE) VK10.vkDestroyShaderModule(ctx.device(), m, null);
                }
                specializedFragModules.clear();
                if (blitPipeline != VK10.VK_NULL_HANDLE) VK10.vkDestroyPipeline(ctx.device(), blitPipeline, null);
                if (stereoPipeline != VK10.VK_NULL_HANDLE) VK10.vkDestroyPipeline(ctx.device(), stereoPipeline, null);
                if (picaVsMod != VK10.VK_NULL_HANDLE) VK10.vkDestroyShaderModule(ctx.device(), picaVsMod, null);
                if (picaUberFsMod != VK10.VK_NULL_HANDLE) VK10.vkDestroyShaderModule(ctx.device(), picaUberFsMod, null);
                if (quadVsMod != VK10.VK_NULL_HANDLE) VK10.vkDestroyShaderModule(ctx.device(), quadVsMod, null);
                if (blitFsMod != VK10.VK_NULL_HANDLE) VK10.vkDestroyShaderModule(ctx.device(), blitFsMod, null);
                if (stereoFsMod != VK10.VK_NULL_HANDLE) VK10.vkDestroyShaderModule(ctx.device(), stereoFsMod, null);
                for (long p : descriptorPools) {
                    if (p != VK10.VK_NULL_HANDLE) VK10.vkDestroyDescriptorPool(ctx.device(), p, null);
                }
                if (drawPipeLayout != VK10.VK_NULL_HANDLE) VK10.vkDestroyPipelineLayout(ctx.device(), drawPipeLayout, null);
                if (blitPipeLayout != VK10.VK_NULL_HANDLE) VK10.vkDestroyPipelineLayout(ctx.device(), blitPipeLayout, null);
                if (stereoPipeLayout != VK10.VK_NULL_HANDLE) VK10.vkDestroyPipelineLayout(ctx.device(), stereoPipeLayout, null);
                if (drawDescLayout != VK10.VK_NULL_HANDLE) VK10.vkDestroyDescriptorSetLayout(ctx.device(), drawDescLayout, null);
                if (blitDescLayout != VK10.VK_NULL_HANDLE) VK10.vkDestroyDescriptorSetLayout(ctx.device(), blitDescLayout, null);
                if (stereoDescLayout != VK10.VK_NULL_HANDLE) VK10.vkDestroyDescriptorSetLayout(ctx.device(), stereoDescLayout, null);
                if (drawRenderPass != VK10.VK_NULL_HANDLE) VK10.vkDestroyRenderPass(ctx.device(), drawRenderPass, null);
                if (blitRenderPass != VK10.VK_NULL_HANDLE) VK10.vkDestroyRenderPass(ctx.device(), blitRenderPass, null);
            });
            ctx.close();
        } catch (Throwable ignored) { }
    }
}
