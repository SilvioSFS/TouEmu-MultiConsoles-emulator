// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.gamecube.FlipperGpu;
import org.emu.gamecube.FlipperShaderGen;
import org.emu.gamecube.GameCubeAudio;
import org.emu.gamecube.GameCubeDsp;
import org.emu.gamecube.GameCubeDvd;
import org.emu.gamecube.GameCubeMemory;
import org.emu.gamecube.GameCubeMemoryCard;
import org.emu.gamecube.GekkoCpu;
import org.emu.n3ds.Arm11Cpu;
import org.emu.n3ds.N3dsMemory;
import org.emu.n3ds.Pica200Gpu;
import org.emu.n3ds.PicaShaderGen;
import org.emu.ui.vulkan.GameCubeVulkanBackend;
import org.emu.ui.vulkan.N3dsVulkanBackend;
import org.emu.ui.vulkan.VkShaderCompiler;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.shaderc.Shaderc;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Marco 5 validation suite for GameCube and 3DS performance optimizations:
 * <ul>
 *   <li>Branch-free specialized Vulkan GLSL 450 -> SPIR-V TEV shader compilation (GC & 3DS);</li>
 *   <li>Same-state draw-call batching & open-renderpass state caching (bit-identical output);</li>
 *   <li>Strict differential Interpreter vs. Tier-2 JVM JIT tests (including SMC) for Gekko and ARM11;</li>
 *   <li>Deferred JAudio DSPINT slice handshake regression check.</li>
 * </ul>
 */
class Marco5Gc3dsPerfTest {

    @Test
    void specializedGcAnd3dsVulkanShadersCompileToValidSpirv() {
        try (VkShaderCompiler compiler = new VkShaderCompiler()) {
            // 1) GameCube Flipper specialized GLSL 450 variants (pass-through, textured modulate, fog + alpha compare)
            int[] bpPass = new int[256];
            bpPass[0xC0] = 0x0008_FFFA; // d = ras
            bpPass[0xC1] = 0x0008_0050; // d = ras.a
            String gcPassGlsl = FlipperShaderGen.generateSpecializedVulkanFragment(1, bpPass, 0);
            byte[] spvPass = compiler.compileGlslToSpirv("gc", "m5_test_pass",
                    Shaderc.shaderc_glsl_fragment_shader, gcPassGlsl);
            assertValidSpirv(spvPass);

            int[] bpFog = new int[256];
            bpFog[0xC0] = 0x0008_F8AF; // tex0 * ras
            bpFog[0xC1] = 0x0008_E970; // tex0.a * ras.a
            bpFog[0x28] = 0x0040;      // tex0 enabled
            bpFog[0xEE] = (4 << 21);   // Exp fog
            bpFog[0xF3] = (4 << 16) | (7 << 19) | 0x80; // alpha > 128 AND always
            String gcFogGlsl = FlipperShaderGen.generateSpecializedVulkanFragment(1, bpFog, 1);
            byte[] spvFog = compiler.compileGlslToSpirv("gc", "m5_test_fog",
                    Shaderc.shaderc_glsl_fragment_shader, gcFogGlsl);
            assertValidSpirv(spvFog);

            // 2) 3DS PICA200 specialized GLSL 450 variants
            int[] picaRegs = new int[0x300];
            picaRegs[0x080] = 1; // tex0 enabled
            picaRegs[0x0C0] = 0x0003_0003; // src0 = tex0
            picaRegs[0x0C2] = 0x0001_0001; // MODULATE
            picaRegs[0x0C4] = 0x0001_0001; // 2x scale
            String picaGlsl = PicaShaderGen.specializedVulkanFragmentShader(picaRegs);
            byte[] spvPica = compiler.compileGlslToSpirv("3ds", "m5_test_pica_mod",
                    Shaderc.shaderc_glsl_fragment_shader, picaGlsl);
            assertValidSpirv(spvPica);
        }
    }

    @Test
    void gameCubeVulkanBatchingMatchesUnbatchedPixels() {
        GameCubeDsp dsp = new GameCubeDsp();
        GameCubeMemory mem = new GameCubeMemory(dsp, new GameCubeDvd(null, null), new GameCubeMemoryCard());
        FlipperGpu gpu = new FlipperGpu(mem);

        int[] bp = new int[256];
        bp[0xC0] = 0x0008_FFFA; // ras color
        bp[0xC1] = 0x0008_0050; // ras alpha
        bp[0xF3] = (7 << 16) | (7 << 19); // ALWAYS AND ALWAYS
        int[] tevReg = { 0xFFFF_FFFF, 0xFFFF_FFFF, 0xFFFF_FFFF, 0xFFFF_FFFF };

        int[] batchedFb = new int[640 * 480];
        int[] unbatchedFb = new int[640 * 480];

        try (GameCubeVulkanBackend vk = GameCubeVulkanBackend.tryCreate(false)) {
            Assumptions.assumeTrue(vk != null, "Vulkan indisponivel neste host");
            // 1) Batched pass: 10 consecutive same-state quads covering columns across the screen
            vk.clearEfb(0xFF10_2030, 0x00FF_FFFF);
            for (int i = 0; i < 10; i++) {
                float x0 = 40f + i * 50f;
                float x1 = x0 + 40f;
                float[] vx = { x0, x1, x1, x0 };
                float[] vy = { 100f, 100f, 340f, 340f };
                float[] vz = { 0.5f, 0.5f, 0.5f, 0.5f };
                int col = 0xFF00_0000 | ((30 + i * 20) << 16) | ((200 - i * 10) << 8) | 0x80;
                int[] vcol = { col, col, col, col };
                float[] vu = { 0f, 1f, 1f, 0f };
                float[] vv = { 0f, 0f, 1f, 1f };
                vk.drawPrimitive(0x80, 4, vx, vy, vz, vcol, vu, vv, bp, tevReg, gpu);
            }
            vk.copyEfbToXfbGpu(0x0010_0000, 0, 0, 640, 480);
            assertTrue(vk.presentXfbArgb(0x0010_0000, batchedFb, 640, 480));
            assertTrue(vk.batchedDrawMerges() >= 9, "Esperava >= 9 merges no batch, obteve " + vk.batchedDrawMerges());
            assertEquals(1L, vk.flushedDrawCalls(), "10 draws com mesmo estado devem resultar em 1 flush Vulkan");

            // 2) Unbatched pass: force state break between draws by toggling tevReg[3] (unused by stage 0)
            vk.clearEfb(0xFF10_2030, 0x00FF_FFFF);
            for (int i = 0; i < 10; i++) {
                tevReg[3] = 0xFF00_0000 | i;
                float x0 = 40f + i * 50f;
                float x1 = x0 + 40f;
                float[] vx = { x0, x1, x1, x0 };
                float[] vy = { 100f, 100f, 340f, 340f };
                float[] vz = { 0.5f, 0.5f, 0.5f, 0.5f };
                int col = 0xFF00_0000 | ((30 + i * 20) << 16) | ((200 - i * 10) << 8) | 0x80;
                int[] vcol = { col, col, col, col };
                float[] vu = { 0f, 1f, 1f, 0f };
                float[] vv = { 0f, 0f, 1f, 1f };
                vk.drawPrimitive(0x80, 4, vx, vy, vz, vcol, vu, vv, bp, tevReg, gpu);
            }
            vk.copyEfbToXfbGpu(0x0010_0000, 0, 0, 640, 480);
            assertTrue(vk.presentXfbArgb(0x0010_0000, unbatchedFb, 640, 480));
            assertEquals(11L, vk.flushedDrawCalls(), "10 draws separados devem gerar 10 flushes extras");
        }

        assertArrayEquals(unbatchedFb, batchedFb, "Saida agrupada (batched) deve ser bit-identica a nao agrupada");
    }

    @Test
    void n3dsVulkanOpenRenderPassAndBatchingProducesAccuratePixels() {
        N3dsMemory mem = new N3dsMemory();
        Pica200Gpu gpu = new Pica200Gpu(mem);
        int surfAddr = 0x1F00_0000;
        int[] regs = new int[0x300];
        regs[0x0C0] = 0x0000_0000; // primary color pass-through
        regs[0x0C2] = 0x0000_0000;

        int[] fb = new int[240 * 400];
        try (N3dsVulkanBackend vk = N3dsVulkanBackend.tryCreate(false)) {
            Assumptions.assumeTrue(vk != null, "Vulkan indisponivel neste host");
            vk.clearSurface(surfAddr, 240, 400, 0xFF00_0000, true);
            // 6 consecutive TRIANGLE_LIST draws with identical state -> batched into 1 Vulkan draw & 1 render pass!
            for (int i = 0; i < 6; i++) {
                float y0 = 20f + i * 50f;
                float y1 = y0 + 30f;
                float[] vx = { 20f, 200f, 200f };
                float[] vy = { y0, y0, y1 };
                float[] vz = { 0.5f, 0.5f, 0.5f };
                float[] vw = { 1f, 1f, 1f };
                float[] vr = { 0.2f, 0.2f, 0.2f };
                float[] vg = { 0.9f, 0.9f, 0.9f };
                float[] vb = { 0.3f, 0.3f, 0.3f };
                float[] va = { 1f, 1f, 1f };
                float[] vu = { 0f, 1f, 1f };
                float[] vv = { 0f, 0f, 1f };
                vk.drawPrimitives(surfAddr, 240, 400, 0, 3, vx, vy, vz, vw, vr, vg, vb, va, vu, vv, regs, gpu);
            }
            // Add a TRIANGLE_STRIP draw on the same surface -> reuses the SAME open render pass!
            float[] sx = { 40f, 180f, 40f, 180f };
            float[] sy = { 340f, 340f, 380f, 380f };
            float[] sz = { 0.5f, 0.5f, 0.5f, 0.5f };
            float[] sw = { 1f, 1f, 1f, 1f };
            float[] sr = { 1f, 1f, 1f, 1f };
            float[] sg = { 0.1f, 0.1f, 0.1f, 0.1f };
            float[] sb = { 0.1f, 0.1f, 0.1f, 0.1f };
            float[] sa = { 1f, 1f, 1f, 1f };
            float[] su = { 0f, 1f, 0f, 1f };
            float[] sv = { 0f, 0f, 1f, 1f };
            vk.drawPrimitives(surfAddr, 240, 400, 1, 4, sx, sy, sz, sw, sr, sg, sb, sa, su, sv, regs, gpu);

            assertTrue(vk.readSurfaceArgb(surfAddr, fb, 240, 400));
            assertEquals(5L, vk.batchedDrawMerges(), "6 TRIANGLE_LIST draws devem gerar 5 merges");
            assertEquals(1L, vk.renderPassOpens(), "Mesma superficie deve abrir apenas 1 render pass");

            // Check green pixel inside first triangle & red pixel inside strip
            int greenPx = fb[(400 - 30) * 240 + 180];
            int redPx = fb[(400 - 360) * 240 + 100];
            assertTrue(((greenPx >>> 8) & 0xFF) > 180, "Esperava verde na regiao do batch: 0x" + Integer.toHexString(greenPx));
            assertTrue(((redPx >>> 16) & 0xFF) > 200, "Esperava vermelho no strip: 0x" + Integer.toHexString(redPx));
        }
    }

    @Test
    void gekkoJitDifferentialAgainstInterpreterWithSmc() {
        // PowerPC Gekko program:
        // Loop 320 iterations (> COMPILE_THRESHOLD=256 so Tier-2 JVM JIT compiles the hot block),
        // exercising addi, add, subf, ori, xor, rlwinm, stw, lwz, cmpwi, bne, plus an SMC patch at the end.
        int base = 0x8000_4000;
        int dataAddr = 0x8001_0000;
        int[] prog = {
                0x3860_0000, // li r3, 0        (accumulator)
                0x3880_0140, // li r4, 320      (loop counter > 256)
                0x3CA0_8001, // lis r5, 0x8001  (dataAddr = 0x80010000)
                0x38C0_0007, // li r6, 7
                // loop @ base + 0x10:
                0x7C63_2214, // add r3, r3, r4
                0x7C63_3278, // xor r3, r3, r6
                0x5463_083E, // rlwinm r3, r3, 1, 0, 31  (rotl32 by 1)
                0x9065_0000, // stw r3, 0(r5)
                0x80E5_0000, // lwz r7, 0(r5)
                0x3884_FFFF, // addi r4, r4, -1
                0x2C04_0000, // cmpwi cr0, r4, 0
                0x4082_FFE4, // bne loop (-28 bytes -> base + 0x10)
                // SMC check: overwrite instruction at base + 0x3C (`addi r7, r7, 1`) with `addi r7, r7, 99`
                0x3D00_8000, // lis r8, 0x8000
                0x6108_403C, // ori r8, r8, 0x403C
                0x3D20_38E7, // lis r9, 0x38E7
                0x6129_0063, // ori r9, r9, 0x0063 (addi r7, r7, 99)
                0x9128_0000, // stw r9, 0(r8)
                0x38E7_0001, // [PATCHED TO addi r7, r7, 99] @ base + 0x44? Wait: count carefully!
                0x4800_0000  // b . (halt spin)
        };
        // Fix exact patch offset: index 17 -> base + 17 * 4 = base + 0x44
        prog[13] = 0x6108_4044;

        GekkoSnapshot interp = runGekkoProgram(base, dataAddr, prog, false);
        GekkoSnapshot jit = runGekkoProgram(base, dataAddr, prog, true);

        assertTrue(jit.totalCompiled >= 1, "GekkoJit deve compilar ao menos 1 bloco Tier 2");
        assertEquals(1, jit.compiledBlocks, "Bloco compilado intacto na mesma página deve ser preservado sem recompilação");
        assertTrue(jit.jitExecutions > 0, "GekkoJit deve executar o bloco compilado");
        assertArrayEquals(interp.gpr, jit.gpr, "GPRs do GekkoJit devem ser identicos ao interpretador");
        assertEquals(interp.cr, jit.cr, "CR do GekkoJit deve ser identico ao interpretador");
        assertEquals(interp.pc, jit.pc, "PC do GekkoJit deve ser identico ao interpretador");
        assertEquals(interp.memWord, jit.memWord, "Memoria MEM1 escrita deve ser identica");
        // Verify SMC patch actually took effect (r7 == r3 + 99, not r3 + 1)
        assertEquals(interp.gpr[3] + 99, jit.gpr[7], "Invalidacao SMC do GekkoJit deve aplicar instrucao sobrescrita");
    }

    @Test
    void arm11JitDifferentialAgainstInterpreterWithSmc() {
        // ARM11 (ARMv6K) program:
        // Loop 320 iterations (> COMPILE_THRESHOLD=256) with ADD/EOR/STR/LDR/SUBS/BNE + SMC patch.
        int base = 0x0010_0000;
        int dataAddr = 0x0020_0000;
        int[] prog = {
                0xE3A0_0000, // mov r0, #0          (acc)
                0xE3A0_1040, // mov r1, #64
                0xE281_1E10, // add r1, r1, #256    -> r1 = 320
                0xE3A0_2602, // mov r2, #0x00200000 (dataAddr)
                0xE3A0_300B, // mov r3, #11
                // loop @ base + 0x14 (index 5):
                0xE080_0001, // add r0, r0, r1
                0xE020_0003, // eor r0, r0, r3
                0xE582_0000, // str r0, [r2]
                0xE592_4000, // ldr r4, [r2]
                0xE251_1001, // subs r1, r1, #1
                0x1AFF_FFF9, // bne loop (PC = base+0x28+8 = base+0x30; target = base+0x14 -> -28 = -7 words -> 0xFFFFF9)
                // SMC patch at index 14 (base + 0x38): overwrite `add r4, r4, #1` with `add r4, r4, #77` (0xE284404D)
                0xE3A0_5601, // mov r5, #0x00100000
                0xE59F_6008, // ldr r6, [pc, #8]    -> loads literal at index 16 (base + 0x40)
                0xE585_6038, // str r6, [r5, #0x38] -> overwrites index 14!
                0xE284_4001, // [PATCHED -> add r4, r4, #77] @ base + 0x38 (index 14)
                0xEAFF_FFFE, // b . (index 15)
                0xE284_404D  // literal: add r4, r4, #77 (index 16)
        };

        Arm11Snapshot interp = runArm11Program(base, dataAddr, prog, false);
        Arm11Snapshot jit = runArm11Program(base, dataAddr, prog, true);

        assertTrue(jit.totalCompiled >= 1, "Arm11Jit deve compilar ao menos 1 bloco Tier 2");
        assertEquals(1, jit.compiledBlocks, "Bloco compilado intacto na mesma página deve ser preservado sem recompilação");
        assertTrue(jit.jitExecutions > 0, "Arm11Jit deve executar o bloco compilado");
        assertArrayEquals(interp.regs, jit.regs, "Registradores r0..r15 do Arm11Jit devem ser identicos ao interpretador");
        assertEquals(interp.cpsr, jit.cpsr, "CPSR do Arm11Jit deve ser identico ao interpretador");
        assertEquals(interp.memWord, jit.memWord, "Memoria escrita pelo Arm11Jit deve ser identica");
        assertEquals(interp.regs[0] + 77, jit.regs[4], "Invalidacao SMC do Arm11Jit deve aplicar instrucao sobrescrita");
    }

    @Test
    void gameCubeJAudioDeferredDspIntHandshake() {
        GameCubeDsp dsp = new GameCubeDsp();
        GameCubeMemory mem = new GameCubeMemory(dsp, new GameCubeDvd(null, null), new GameCubeMemoryCard());
        GameCubeAudio audio = new GameCubeAudio(mem, dsp);
        dsp.attachAudio(audio);

        // Unhalt DSP + enable DSPINTMSK (bit 8) before AI DMA starts
        dsp.write16(0x0A, 0x0100, mem);
        dsp.write16(0x00, 0x0000, mem);
        dsp.write16(0x02, 0x0001, mem);
        assertEquals(0, dsp.read16(0x0A) & 0x0080, "Nao deve disparar DSPINT sincrono durante boot antes do AI DMA");
        dsp.tickSlice(mem);
        assertEquals(0, dsp.read16(0x0A) & 0x0080, "Sem AI DMA ativo ainda nao agenda DSPINT de JAudio");

        // Start AI DMA and complete at least one transfer
        dsp.write16(0x30, 0x0001, mem);
        dsp.write16(0x32, 0x0000, mem);
        dsp.write16(0x36, 0x8001, mem); // 1 block (32 bytes)
        audio.tickFrame(60.0);
        assertTrue(audio.dmaCompletedTransfers() > 0);

        // Now send a JAudio mail: must NOT fire synchronously in write16, must fire cleanly on tickSlice()
        dsp.write16(0x00, 0xF355, mem);
        dsp.write16(0x02, 0x1111, mem);
        assertEquals(0, dsp.read16(0x0A) & 0x0080, "DSPINT deve ser diferido para o proximo slice");
        dsp.tickSlice(mem);
        assertNotEquals(0, dsp.read16(0x0A) & 0x0080, "tickSlice deve entregar DSPINT diferido ao JAudio");
        assertEquals(0xF355, dsp.read16(0x04));
        assertEquals(0x1111, dsp.read16(0x06));
    }

    private record GekkoSnapshot(int[] gpr, int cr, int pc, int memWord, int compiledBlocks, long totalCompiled, long jitExecutions) {}

    private static GekkoSnapshot runGekkoProgram(int base, int dataAddr, int[] prog, boolean enableJit) {
        GameCubeDsp dsp = new GameCubeDsp();
        GameCubeMemory mem = new GameCubeMemory(dsp, new GameCubeDvd(null, null), new GameCubeMemoryCard());
        for (int i = 0; i < prog.length; i++) {
            mem.write32(base + i * 4, prog[i]);
        }
        GekkoCpu cpu = new GekkoCpu(mem);
        cpu.reset(base, false);
        cpu.setJitEnabled(enableJit);
        cpu.runSlice(10_000);
        int[] gpr = new int[32];
        for (int i = 0; i < 32; i++) gpr[i] = cpu.gpr(i);
        var st = cpu.jitStats();
        cpu.closeJit();
        return new GekkoSnapshot(gpr, cpu.cr(), cpu.pc(), mem.read32(dataAddr),
                st.compiledBlocks(), st.asyncCompletedCompiles(), st.jitExecutions());
    }

    private record Arm11Snapshot(int[] regs, int cpsr, int memWord, int compiledBlocks, long totalCompiled, long jitExecutions) {}

    private static Arm11Snapshot runArm11Program(int base, int dataAddr, int[] prog, boolean enableJit) {
        N3dsMemory mem = new N3dsMemory();
        mem.mapRange(base, 0x4000);
        mem.mapRange(dataAddr, 0x4000);
        for (int i = 0; i < prog.length; i++) {
            mem.write32(base + i * 4, prog[i]);
        }
        Arm11Cpu cpu = new Arm11Cpu(0, mem, null);
        cpu.reset(base, 0x0020_3000, 0x1FF0_0000, false);
        cpu.setJitEnabled(enableJit);
        cpu.runSlice(10_000);
        int[] regs = new int[16];
        for (int i = 0; i < 16; i++) regs[i] = cpu.reg(i);
        var st = cpu.jitStats();
        cpu.closeJit();
        return new Arm11Snapshot(regs, cpu.cpsr(), mem.read32(dataAddr),
                st.compiledBlocks(), st.asyncCompletedCompiles(), st.jitExecutions());
    }

    private static void assertValidSpirv(byte[] spv) {
        assertNotNull(spv);
        assertTrue(spv.length >= 20 && (spv.length & 3) == 0, "SPIR-V deve ser multiplo de 4 bytes");
        int magic = (spv[0] & 0xFF) | ((spv[1] & 0xFF) << 8)
                | ((spv[2] & 0xFF) << 16) | ((spv[3] & 0xFF) << 24);
        assertEquals(0x0723_0203, magic, "Magic number SPIR-V invalido");
    }
}
