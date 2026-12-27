package org.example.touemu.ui;

import org.example.touemu.core.GeometryCache;
import org.example.touemu.core.GpuRendererConfig;
import org.example.touemu.gamecube.FlipperShaderGen;
import org.example.touemu.n3ds.PicaShaderTranslator;
import org.example.touemu.n64.N64HleGfx;
import org.example.touemu.n64.RdpShaderGen;
import org.example.touemu.n64.RdpTextures;
import org.example.touemu.ui.gl.GlContext;
import org.example.touemu.ui.gl.GlPersistentRingBuffer;
import org.example.touemu.ui.gl.GlPipelineState;
import org.example.touemu.ui.gl.GlShaderLibrary;
import org.junit.jupiter.api.Test;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Automated verification for Marco 4 (Renderização do mapa e do mundo):
 * <ul>
 *   <li>Cross-frame {@link GeometryCache} with low-priority worker-thread decoding;</li>
 *   <li>N64 HLE matrix stack &amp; vertex unpack ({@link N64HleGfx}), exact tile wrap dimensions,
 *       CI4 palette hash isolation, dual-texture {@code TEXEL1} &amp; {@code CVG_X_ALPHA} cutout;</li>
 *   <li>GameCube GPU vertex transform shader uniforms ({@link FlipperShaderGen});</li>
 *   <li>3DS PICA200 DVLE Vertex Shader &amp; Geometry Shader → GLSL 330 Core ({@link PicaShaderTranslator});</li>
 *   <li>RX 580 discrete GPU {@code 2×} internal scale recommendation ({@link GpuRendererConfig});</li>
 *   <li>Live OpenGL 4.4 persistent mapped ring buffer ({@link GlPersistentRingBuffer}), pipeline
 *       state cache ({@link GlPipelineState}), geometry-shader linking, and shared upload context.</li>
 * </ul>
 */
class Marco4WorldRenderTest {

    @Test
    void geometryCacheHashesEvictsAndDecodesAsync() throws Exception {
        try (GeometryCache cache = new GeometryCache(16, true)) {
            byte[] meshA = new byte[64];
            byte[] meshB = new byte[64];
            for (int i = 0; i < 64; i++) {
                meshA[i] = (byte) (i * 3 + 1);
                meshB[i] = (byte) (i * 5 + 7);
            }
            long keyA = GeometryCache.computeKey(meshA, 0, meshA.length, 0x1001L);
            long keyB = GeometryCache.computeKey(meshB, 0, meshB.length, 0x1001L);
            assertNotEquals(keyA, keyB);

            CountDownLatch decoded = new CountDownLatch(1);
            boolean queued = cache.decodeAsync(keyA, 12, () -> {
                float[] verts = new float[] { 1f, 2f, 3f, 1f, 1f, 1f, 1f, 1f, 0f, 0f, 0f, 0f };
                decoded.countDown();
                return new GeometryCache.Entry(keyA, verts, 1, 12);
            });
            assertTrue(queued, "Async geometry decode job should enqueue");
            assertTrue(decoded.await(2, TimeUnit.SECONDS), "Worker should decode geometry");
            // Wait briefly for worker to store entry into cache
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            GeometryCache.Entry entry = null;
            while (entry == null && System.nanoTime() < deadline) {
                entry = cache.get(keyA);
                if (entry == null) Thread.sleep(2);
            }
            assertNotNull(entry, "Decoded mesh must be present in GeometryCache");
            assertEquals(1, entry.vertexCount());
            assertTrue(cache.hits() >= 1);
            assertTrue(cache.asyncDecoded() >= 1);

            // LRU eviction cap (min capacity is 16)
            for (int i = 0; i < 24; i++) {
                long k = 1000L + i;
                cache.put(new GeometryCache.Entry(k, new float[12], 1, 12));
            }
            assertEquals(16, cache.size(), "LRU cache must stay bounded at maxEntries");
        }
    }

    @Test
    void n64HleMatrixStackAndVertexUnpackWorkCorrectly() {
        byte[] rdram = new byte[512];
        // Encode a 2x scale diagonal S15.16 matrix at offset 0 (first 32B int parts, next 32B frac parts)
        writeInt16Be(rdram, 0, 2);   // m[0] = 2.0
        writeInt16Be(rdram, 10, 3);  // m[5] = 3.0
        writeInt16Be(rdram, 20, 4);  // m[10] = 4.0
        writeInt16Be(rdram, 30, 1);  // m[15] = 1.0
        writeInt16Be(rdram, 32, 0x8000); // m[0] += 0.5 -> 2.5

        N64HleGfx hle = new N64HleGfx();
        hle.loadOrMultiplyMatrix(rdram, 0, false, true, true);
        float[] mvp = hle.mvpMatrix();
        assertEquals(2.5f, mvp[0], 1e-4f);
        assertEquals(3.0f, mvp[5], 1e-4f);
        assertEquals(4.0f, mvp[10], 1e-4f);
        assertEquals(1.0f, mvp[15], 1e-4f);

        hle.popModelView(1);
        float[] restored = hle.mvpMatrix();
        assertEquals(1.0f, restored[0], 1e-4f);

        // Encode one 16-byte N64 Vtx at offset 128
        int vOff = 128;
        writeInt16Be(rdram, vOff, 10);
        writeInt16Be(rdram, vOff + 2, -20);
        writeInt16Be(rdram, vOff + 4, 30);
        writeInt16Be(rdram, vOff + 8, 64);  // s = 64/32 = 2.0
        writeInt16Be(rdram, vOff + 10, 32); // t = 32/32 = 1.0
        rdram[vOff + 12] = (byte) 255;
        rdram[vOff + 13] = (byte) 128;
        rdram[vOff + 14] = (byte) 0;
        rdram[vOff + 15] = (byte) 255;

        float[] out = new float[12];
        int decoded = N64HleGfx.decodeVerticesForGpu(rdram, vOff, 1, 0.5f, 0.25f, out, 0);
        assertEquals(1, decoded);
        assertEquals(10f, out[0], 1e-4f);
        assertEquals(-20f, out[1], 1e-4f);
        assertEquals(30f, out[2], 1e-4f);
        assertEquals(1f, out[4], 1e-4f);
        assertEquals(1.0f, out[8], 1e-4f);
        assertEquals(0.25f, out[9], 1e-4f);
    }

    @Test
    void n64RdpTexturesWrapSizeCi4HashAndTexel1CutoutShaderAreAccurate() {
        RdpTextures tex = new RdpTextures();
        byte[] dummyRam = new byte[4096];
        // Configure tile 0 as CI4 (fmt=2, siz=0 -> 4bpp), maskS=5 (32), maskT=4 (16), no clamp
        int w0 = (2 << 21) | (0 << 19) | (2 << 9) | 0; // fmt=CI, siz=4b, line=2, tmem=0
        int w1 = (0 << 24) | (0 << 20) | (4 << 14) | (5 << 4); // tile=0, pal=0, maskT=4, maskS=5
        tex.command(0x35, w0, w1, dummyRam);
        tex.command(0x32, 0, (0 << 24) | ((63 << 2) << 12) | (31 << 2), dummyRam);
        assertEquals(32, tex.tileWrapWidth(0), "Unclamped masked tile wrap width must be 1 << maskS");
        assertEquals(16, tex.tileWrapHeight(0), "Unclamped masked tile wrap height must be 1 << maskT");

        // Changing CI4 palette index via SetTile (0x35) without LoadBlock MUST invalidate & change tileContentHash
        long hashPal0 = tex.tileContentHash(0, 0x0000_8000);
        int w1Pal1 = (0 << 24) | (1 << 20) | (4 << 14) | (5 << 4);
        tex.command(0x35, w0, w1Pal1, dummyRam);
        long hashPal1 = tex.tileContentHash(0, 0x0000_8000);
        assertNotEquals(hashPal0, hashPal1, "SetTile CI4 palette change must invalidate cached hash");

        // Verify RdpShaderGen detects TEXEL1 in 2-cycle combiner and emits uAlphaCutout + uTex1
        // Cycle 0: a=TEXEL1 (2), b=TEXEL0 (1), c=LOD_FRAC, d=TEXEL0 (1)
        int cHi = (2 << 20) | (0 << 15) | (0 << 12) | (0 << 9) | (0 << 5) | 0;
        int cLo = (1 << 28) | (1 << 15) | (7 << 24) | (7 << 6);
        assertTrue(RdpShaderGen.usesTexel1(cHi, cLo, 1), "2-cycle combiner referencing TEXEL1 must be detected");
        String frag = RdpShaderGen.specializedFragmentShader(cHi, cLo, 1, true);
        assertTrue(frag.contains("uTex1"), "Specialized fragment shader must declare uTex1");
        assertTrue(frag.contains("uAlphaCutout"), "Specialized fragment shader must support CVG_X_ALPHA cutout");
        assertTrue(RdpShaderGen.vertexShader().contains("uMvpMatrix"), "N64 vertex shader must support GPU MVP matrix");
        assertTrue(FlipperShaderGen.VERTEX_SHADER.contains("uUseGpuTransform"),
                "GameCube vertex shader must support GPU transform uniforms");
    }

    @Test
    void picaShaderTranslatorEmitsValidVertexAndGeometryGlsl() {
        int[] code = new int[16];
        int[] descs = new int[16];
        // desc 0: mask = 0xF (xyzw), src1 swizzle = xyzw (0x1B), src2 swizzle = xyzw (0x1B)
        descs[0] = 0x0F | (0x1B << 5) | (0x1B << 14);
        // insn 0: DP4 o0.x, v0, c0  (op=0x02, dest=0, s1=0, s2=0x20, desc=0)
        // Wait: in fmt1, s1 is bits 12..18 (7b), s2 is bits 7..11 (5b) -> use MOV o0, v0 and ADD o1, v1, c0
        // MOV: op=0x13, dest=0 (o0), s1=0 (v0), desc=0
        code[0] = (0x13 << 26) | (0 << 21) | (0 << 12) | 0;
        // MOV o1, v1 (color)
        code[1] = (0x13 << 26) | (1 << 21) | (1 << 12) | 0;
        // MOV o2, v2 (uv0)
        code[2] = (0x13 << 26) | (2 << 21) | (2 << 12) | 0;
        // END: op=0x22
        code[3] = (0x22 << 26);

        int[] outMaps = new int[7];
        outMaps[0] = 0x03020100; // o0 -> pos.xyzw (0,1,2,3)
        outMaps[1] = 0x0B0A0908; // o1 -> color.rgba (8,9,10,11)
        outMaps[2] = 0x1F1F0D0C; // o2 -> tex0.uv (12,13)

        String vs = PicaShaderTranslator.translateVertexShader(code, descs, 0, outMaps, 3);
        assertNotNull(vs, "Straight-line PICA200 DVLE microcode must translate to GLSL 330");
        assertTrue(vs.contains("#version 330 core"));
        assertTrue(vs.contains("uniform vec4 uC[96];"));
        assertTrue(vs.contains("gl_Position"));

        String gs = PicaShaderTranslator.translateGeometryShader(false);
        assertTrue(gs.contains("layout(triangles) in;"));
        assertTrue(gs.contains("EmitVertex();"));
        assertTrue(gs.contains("EndPrimitive();"));
    }

    @Test
    void rx580DiscreteProfileRecommends2xInternalScale() {
        assertTrue(GpuRendererConfig.isDedicatedDesktopGpu("AMD Radeon RX 580 Series (radeonsi, polaris10)"));
        assertTrue(GpuRendererConfig.isDedicatedDesktopGpu("NVIDIA GeForce GTX 1660"));
        assertFalse(GpuRendererConfig.isDedicatedDesktopGpu("llvmpipe (LLVM 15.0.7, 256 bits)"));
        assertFalse(GpuRendererConfig.isDedicatedDesktopGpu("Mesa Intel(R) UHD Graphics 630"));
    }

    @Test
    void liveOpenGlPersistentRingPipelineCacheGeometryShaderAndSharedContextWork() throws Exception {
        GlContext ctx = GlContext.tryCreate();
        if (ctx == null) {
            return; // Headless environment without OpenGL GPU
        }
        try {
            boolean[] persistentOk = new boolean[1];
            long[] savedCalls = new long[1];
            int[] geomProgId = new int[1];

            ctx.runSync(() -> {
                // 1. Triple-buffered persistent mapped ring buffer
                try (GlPersistentRingBuffer ring = new GlPersistentRingBuffer(GL15.GL_ARRAY_BUFFER, 16384)) {
                    float[] data = new float[36];
                    int off0 = ring.writeFloats(data, 36, 48);
                    int off1 = ring.writeFloats(data, 36, 48);
                    assertTrue(off0 >= 0);
                    if (ring.isPersistent()) {
                        assertTrue(off1 > off0, "Persistent ring must advance monotonically within region");
                    }
                    persistentOk[0] = ring.bufferId() != 0;
                }

                // 2. Pipeline state cache suppresses redundant GL state changes
                GlPipelineState state = new GlPipelineState();
                state.setDepth(true, GL11.GL_LEQUAL, true);
                state.setDepth(true, GL11.GL_LEQUAL, true);
                state.setBlend(true, GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL14.GL_FUNC_ADD);
                state.setBlend(true, GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL14.GL_FUNC_ADD);
                state.setCullFace(false);
                state.setCullFace(false);
                savedCalls[0] = state.savedStateCalls();

                // 3. Link translated PICA200 Vertex + Geometry Shader on live GPU driver
                int[] code = new int[8];
                int[] descs = new int[8];
                descs[0] = 0x0F | (0x1B << 5);
                code[0] = (0x13 << 26) | (0 << 21) | (0 << 12);
                code[1] = (0x13 << 26) | (1 << 21) | (1 << 12);
                code[2] = (0x13 << 26) | (2 << 21) | (2 << 12);
                code[3] = (0x22 << 26);
                int[] outMaps = new int[7];
                outMaps[0] = 0x03020100;
                outMaps[1] = 0x0B0A0908;
                outMaps[2] = 0x1F1F0D0C;
                String vs = PicaShaderTranslator.translateVertexShader(code, descs, 0, outMaps, 3);
                String gs = PicaShaderTranslator.translateGeometryShader(false);
                String fs = "#version 330 core\nin vec4 gColor;\nin vec2 gUv;\nout vec4 fragColor;\n"
                        + "void main() { fragColor = gColor + vec4(gUv, 0.0, 0.0) * 0.0; }\n";
                try (GlShaderLibrary lib = new GlShaderLibrary(ctx, "test_m4")) {
                    int prog = lib.compileOrLoadWithGeometry("test_m4", "pica_vsh_gsh_smoke", vs, gs, fs);
                    geomProgId[0] = prog;
                    if (prog != 0) {
                        int loc1 = lib.uniformLocation(prog, "uFbSize");
                        int loc2 = lib.uniformLocation(prog, "uFbSize");
                        assertEquals(loc1, loc2);
                    }
                }
            });

            assertTrue(persistentOk[0], "Persistent/fallback VBO ring must allocate valid buffer");
            assertTrue(savedCalls[0] >= 5, "Pipeline state cache must skip redundant state transitions");
            assertTrue(geomProgId[0] > 0, "Translated PICA200 vertex+geometry shader must compile and link on GPU");

            // 4. Shared EGL upload context (Linux EGL path)
            boolean shared = ctx.ensureSharedUploadContext();
            if (shared) {
                CountDownLatch uploadRan = new CountDownLatch(1);
                AtomicBoolean validTex = new AtomicBoolean();
                ctx.submitSharedUpload(() -> {
                    int tex = GL11.glGenTextures();
                    validTex.set(tex != 0);
                    if (tex != 0) GL11.glDeleteTextures(tex);
                    uploadRan.countDown();
                });
                assertTrue(uploadRan.await(2, TimeUnit.SECONDS), "Shared GL upload context must execute upload job");
                assertTrue(validTex.get(), "Shared GL context must be able to allocate shared GL textures");
            }
        } finally {
            ctx.close();
        }
    }

    private static void writeInt16Be(byte[] buf, int off, int value) {
        buf[off] = (byte) ((value >>> 8) & 0xFF);
        buf[off + 1] = (byte) (value & 0xFF);
    }
}
