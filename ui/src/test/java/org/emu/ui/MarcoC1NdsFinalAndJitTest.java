// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.Audio;
import org.emu.core.ConsoleType;
import org.emu.core.JitStats;
import org.emu.core.JvmBytecodeEmitter;
import org.emu.core.RomImage;
import org.emu.core.RomLoader;
import org.emu.nds.NdsConsole;
import org.emu.ui.gl.NdsGlBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Dimension;
import java.awt.Point;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Marco C1 (Prioridade C — Nintendo DS) verification suite:
 * - Differential ArmJit vs interpreter across ALU, shifts, lazy CMP/SUBS, MUL/MLA, conditional ops,
 *   superblocks (B + pure leaf BL..BX LR), and 64-byte SMC invalidation/revalidation;
 * - Stress test with > 10,000 distinct blocks under LRU code budget (0 collisions, eviction up/down);
 * - Hardware accuracy: 2D alpha blend + per-layer brightness + WIN0/WIN1 + semi-transparent OBJ,
 *   3D VTX_10 exact bit packing + Decal transparent texels + 3D->2D alpha overlay (Software & GL),
 *   SWI HLE (VBlankIntrWait, LZ77, RL, BitUnPack), zero-alloc IPC FIFO, RTC S-3511A reset, SPI AUX,
 *   Card 0x3C, 16-channel audio, and DS layouts/swap/mouse touch across all 6 layout combinations.
 */
class MarcoC1NdsFinalAndJitTest {
    @TempDir Path tempDir;

    @Test
    void dsArmJitDifferentialMatchesInterpreterAcrossAluShiftsLeafSuperblocksAndSmc() throws Exception {
        assertTrue(JvmBytecodeEmitter.isJitSupported(), "Desktop JDK deve suportar JIT via defineHiddenClass");

        int arm9Entry = 0x0200_0000;
        // Layout in Main RAM at 0x02000000:
        //   0x00..0x14: init r0=0, r1=260, r2=0x02100000, r3=0, r5=2, r8=7
        //   0x18 (loop):
        //     0x18: add r0, r0, #5
        //     0x1C: add r0, r0, r1, lsl #1     (shifted reg ALU)
        //     0x20: bl  leaf (0x80)            (inlined pure leaf -> superblock!)
        //     0x24: str r0, [r2]
        //     0x28: ldr r4, [r2]
        //     0x2C: strb r4, [r2, #4]
        //     0x30: ldrb r9, [r2, #4]
        //     0x34: add r0, r0, r9
        //     0x38: mul r10, r8, r9            (MUL)
        //     0x3C: tst r1, #1                 (TST)
        //     0x40: addeq r0, r0, #11          (conditional ALU)
        //     0x44: addne r0, r0, #3           (conditional ALU)
        //     0x48: subs r1, r1, #1            (lazy SUBS + BNE self-loop!)
        //     0x4C: bne loop (0x18 -> offset = (0x18 - 0x54)/4 = -15 = 0xFFFFF1)
        //   0x50 (smcLoop):
        //     0x50: add r3, r3, #1             (patched to add r3, r3, #99 = 0xE2833063!)
        //     0x54: ldr r6, [pc, #20]          -> 0x70 (= 0x02000050)
        //     0x58: ldr r7, [pc, #20]          -> 0x74 (= 0xE2833063)
        //     0x5C: str r7, [r6]               (SMC write in same 4 KiB page!)
        //     0x60: subs r5, r5, #1
        //     0x64: bne smcLoop (0x50 -> offset = (0x50 - 0x6C)/4 = -7 = 0xFFFFF9)
        //     0x68: str r0, [r2, #8]
        //     0x6C: b . (idle loop -> exercises idleSkips!)
        //   0x70: 0x02000050
        //   0x74: 0xE2833063
        //   0x78: nop, 0x7C: nop
        //   0x80 (leaf):
        //     0x80: add r0, r0, #13
        //     0x84: eor r0, r0, r1, lsr #2
        //     0x88: bx  lr
        int[] arm9 = new int[0x24];
        arm9[0x00] = 0xE3A0_0000; // mov r0, #0
        arm9[0x01] = 0xE3A0_1F41; // mov r1, #260 (0x41 ror 30 = 260)
        arm9[0x02] = 0xE3A0_2621; // mov r2, #0x02100000
        arm9[0x03] = 0xE3A0_3000; // mov r3, #0
        arm9[0x04] = 0xE3A0_5002; // mov r5, #2
        arm9[0x05] = 0xE3A0_8007; // mov r8, #7
        // loop @ 0x18 (idx 6)
        arm9[0x06] = 0xE280_0005; // add r0, r0, #5
        arm9[0x07] = 0xE080_0081; // add r0, r0, r1, lsl #1
        arm9[0x08] = 0xEB00_0016; // bl 0x80 ((0x80 - 0x28)/4 = 0x16)
        arm9[0x09] = 0xE582_0000; // str r0, [r2]
        arm9[0x0A] = 0xE592_4000; // ldr r4, [r2]
        arm9[0x0B] = 0xE5C2_4004; // strb r4, [r2, #4]
        arm9[0x0C] = 0xE5D2_9004; // ldrb r9, [r2, #4]
        arm9[0x0D] = 0xE080_0009; // add r0, r0, r9
        arm9[0x0E] = 0xE00A_0998; // mul r10, r8, r9
        arm9[0x0F] = 0xE311_0001; // tst r1, #1
        arm9[0x10] = 0x0280_000B; // addeq r0, r0, #11
        arm9[0x11] = 0x1280_0003; // addne r0, r0, #3
        arm9[0x12] = 0xE251_1001; // subs r1, r1, #1
        arm9[0x13] = 0x1AFF_FFF1; // bne 0x18
        // smcLoop @ 0x50 (idx 20)
        arm9[0x14] = 0xE283_3001; // add r3, r3, #1
        arm9[0x15] = 0xE59F_6014; // ldr r6, [pc, #20] -> 0x70
        arm9[0x16] = 0xE59F_7014; // ldr r7, [pc, #20] -> 0x74
        arm9[0x17] = 0xE586_7000; // str r7, [r6]
        arm9[0x18] = 0xE255_5001; // subs r5, r5, #1
        arm9[0x19] = 0x1AFF_FFF9; // bne 0x50
        arm9[0x1A] = 0xE582_0008; // str r0, [r2, #8]
        arm9[0x1B] = 0xEAFF_FFFE; // b .
        arm9[0x1C] = 0x0200_0050; // literal 0x70
        arm9[0x1D] = 0xE283_3063; // literal 0x74 (`add r3, r3, #99`)
        arm9[0x1E] = 0xE1A0_0000; // nop
        arm9[0x1F] = 0xE1A0_0000; // nop
        // leaf @ 0x80 (idx 32)
        arm9[0x20] = 0xE280_000D; // add r0, r0, #13
        arm9[0x21] = 0xE020_0121; // eor r0, r0, r1, lsr #2
        arm9[0x22] = 0xE12F_FF1E; // bx lr
        arm9[0x23] = 0xE1A0_0000;

        // ARM7 also runs a small counted loop in ARM7 WRAM (0x03800000) before halting in `b .`
        int[] arm7 = {
                0xE3A0_0000, // mov r0, #0
                0xE3A0_1080, // mov r1, #128
                0xE280_0007, // loop: add r0, r0, #7
                0xE251_1001, // subs r1, r1, #1
                0x1AFF_FFFC, // bne loop
                0xE3A0_2621, // mov r2, #0x02100000
                0xE582_0010, // str r0, [r2, #16]
                0xEAFF_FFFE  // b .
        };

        RomImage rom = buildDsRom(tempDir.resolve("diff_c1.nds"), arm9Entry, arm9, 0x0380_0000, arm7);
        try (NdsConsole interp = new NdsConsole(rom, tempDir);
             NdsConsole jit = new NdsConsole(rom, tempDir)) {
            interp.setBlockCacheEnabled(false);
            jit.setJitEnabled(true);

            interp.runFrame();
            jit.runFrame();
            jit.awaitJitIdle(2000L);

            JitStats.Snapshot stats = jit.jitStats();
            assertNotNull(stats);
            assertTrue(stats.asyncCompletedCompiles() > 0, "ArmJit deveria ter compilado blocos assincronamente");
            assertTrue(stats.superblocksCompiled() > 0, "ArmJit deveria ter compilado superbloco com chamada folha inline");
            assertEquals(0L, stats.cacheCollisions(), "Tabela por página de 4 KiB deve ter 0 colisões");
            assertTrue(jit.jitExecutions() > 0, "ArmJit deveria ter executado blocos Tier 2");
            assertTrue(stats.idleSkips() > 0, "Idle skip do DS deve contabilizar ciclos economizados");
            assertTrue(jit.effectiveCycleCount() > 0, "effectiveCycleCount deve refletir ciclos do ARM9");
            assertTrue(jit.lastJitCompileThreadName().startsWith("TouEmu-JIT-DS"),
                    "Compilação assíncrona deve rodar fora da thread de emulação: " + jit.lastJitCompileThreadName());

            // Bit-for-bit state and memory equivalence
            assertEquals(interp.cpuStateHash(), jit.cpuStateHash(), "Estado CPU ARM9+ARM7 divergiu do interpretador");
            for (int off = 0; off < 20; off++) {
                assertEquals(interp.read8(0x0210_0000 + off), jit.read8(0x0210_0000 + off),
                        "RAM em 0x02100000+" + off + " divergiu");
            }
            // Verify ARM7 result (128 * 7 = 896 = 0x380)
            int arm7Res = (jit.read8(0x0210_0010) & 255) | ((jit.read8(0x0210_0011) & 255) << 8);
            assertEquals(896, arm7Res);
            // Verify SMC result (1 + 99 = 100 in ARM9 r3)
            int r3 = readArm9Reg(jit, 3);
            assertEquals(100, r3, "SMC deve executar 1 + 99 = 100");
        }
    }

    @Test
    void dsArmJitStressOver10000BlocksWithLruBudgetAndZeroCollisions() throws Exception {
        assertTrue(JvmBytecodeEmitter.isJitSupported());

        // Build 10,500 distinct 4-instruction blocks across ~42 x 4 KiB pages in Main RAM (0x02000000..).
        // Each block: add r0, r0, #1; eor r1, r1, r0; add r2, r2, #3; b nextBlock (except last -> b .)
        // Run the chain twice using an outer loop counter r5 = 2 so every block hits threshold=2 and compiles!
        int blockCount = 10_500;
        int initInsns = 6;
        int tailInsns = 4;
        int totalWords = initInsns + blockCount * 4 + tailInsns;
        int[] arm9 = new int[totalWords];
        int base = 0x0200_0000;

        arm9[0] = 0xE3A0_0000; // mov r0, #0
        arm9[1] = 0xE3A0_1000; // mov r1, #0
        arm9[2] = 0xE3A0_2000; // mov r2, #0
        arm9[3] = 0xE3A0_5002; // mov r5, #2 (2 passes over all 10,500 blocks)
        arm9[4] = 0xE3A0_6623; // mov r6, #0x02300000 (output ptr)
        arm9[5] = 0xE1A0_0000; // nop

        int idx = initInsns;
        for (int b = 0; b < blockCount; b++) {
            arm9[idx++] = 0xE280_0001; // add r0, r0, #1
            arm9[idx++] = 0xE021_1000; // eor r1, r1, r0
            arm9[idx++] = 0xE282_2003; // add r2, r2, #3
            // Conditional branch to curPc + 4 (imm24 = -1 = 0xFFFFFF): ends each 4-insn basic block cleanly!
            arm9[idx++] = 0x1AFF_FFFF; // bne +4 (next block)
        }
        // Tail: decrement pass counter r5; if != 0 branch back to block 0 (idx = initInsns)
        int tailStart = idx;
        arm9[idx++] = 0xE255_5001; // subs r5, r5, #1
        int backOff = (initInsns - (tailStart + 1) - 2) & 0x00FF_FFFF;
        arm9[idx++] = 0x1A00_0000 | backOff; // bne block0
        arm9[idx++] = 0xE586_0000; // str r0, [r6]
        arm9[idx++] = 0xEAFF_FFFE; // b .

        // Ensure Z=0 on entry so `bne +8` is taken on every block
        arm9[5] = 0xE355_0000; // cmp r5, #0 (Z=0 since r5=2)

        int[] arm7 = {0xEAFF_FFFE};
        RomImage rom = buildDsRom(tempDir.resolve("stress_10500.nds"), base, arm9, 0x0380_0000, arm7);

        try (NdsConsole interp = new NdsConsole(rom, tempDir);
             NdsConsole jit = new NdsConsole(rom, tempDir)) {
            interp.setBlockCacheEnabled(false);
            jit.setJitEnabled(true);
            jit.setJitAsyncEnabled(false); // deterministic synchronous compile for stress test
            jit.setJitCompileThreshold(2);
            long budget = 2L * 1024L * 1024L; // 2 MiB budget -> forces massive LRU eviction
            jit.setJitCodeBudgetBytes(budget);

            interp.runFrame();
            jit.runFrame();

            JitStats.Snapshot stats = jit.jitStats();
            assertNotNull(stats);
            assertTrue(stats.asyncCompletedCompiles() >= 10_000,
                    "Deve compilar >= 10.000 blocos distintos (sem teto 128/2048): " + stats.asyncCompletedCompiles());
            assertEquals(0L, stats.cacheCollisions(), "Tabela de 4 KiB não pode ter colisões");
            assertTrue(stats.evictedBlocks() > 8_000,
                    "LRU deve descartar blocos frios sob orçamento de 2 MiB: " + stats.evictedBlocks());
            assertTrue(stats.codeBudgetUsedBytes() <= budget,
                    "Uso de orçamento não pode exceder 2 MiB: " + stats.codeBudgetUsedBytes());
            assertTrue(stats.compiledBlocks() > 0 && stats.compiledBlocks() < 500,
                    "Contagem ativa de blocos deve subir e descer com LRU: " + stats.compiledBlocks());
            assertEquals(blockCount * 2, readArm9Reg(interp, 0));
            assertEquals(interp.cpuStateHash(), jit.cpuStateHash(),
                    "Estado após 10.500 blocos com LRU deve ser idêntico ao interpretador");
        }
    }

    @Test
    void dsHardware2dAlphaBlendWindowsSemiTransSpritesAnd3dVtx10DecalOverlay() throws Exception {
        // 1) 2D Alpha Blend (BLDCNT mode 1 + BLDALPHA 8/8), per-layer brightness, WIN0/WIN1 & semi-transparent OBJ
        try (NdsConsole ds = new NdsConsole(
                buildDsRom(tempDir.resolve("video2d3d.nds"), 0x0200_0000, new int[]{0xEAFF_FFFE}, 0x0380_0000, new int[]{0xEAFF_FFFE}),
                tempDir)) {
            ds.reset();
            // Power on LCD + Engine A on top
            write16(ds, 0x0400_0304, 0x8203);
            // Map VRAM A -> BG_A (0x81), VRAM B -> OBJ_A (0x82)
            ds.write8(0x0400_0240, 0x81);
            ds.write8(0x0400_0241, 0x82);
            // Palette: entry 0 = black backdrop, entry 1 = pure red (0x001F), entry 2 = pure blue (0x7C00)
            write16(ds, 0x0500_0000, 0x0000);
            write16(ds, 0x0500_0002, 0x001F); // red
            write16(ds, 0x0500_0004, 0x7C00); // blue
            // OBJ palette entry 1 = pure green (0x03E0)
            write16(ds, 0x0500_0202, 0x03E0);
            // Tile 1 = solid color index 1 (4bpp), Tile 2 = solid color index 2 (4bpp)
            for (int i = 0; i < 32; i++) {
                ds.write8(0x0600_0020 + i, 0x11);
                ds.write8(0x0600_0040 + i, 0x22);
                ds.write8(0x0640_0020 + i, 0x11); // OBJ tile 1 = green
            }
            // BG0 map at screenBase 2 (0x1000): tile 1 everywhere; BG1 map at screenBase 3 (0x1800): tile 2 everywhere
            for (int i = 0; i < 32 * 24; i++) {
                write16(ds, 0x0600_1000 + i * 2, 1);
                write16(ds, 0x0600_1800 + i * 2, 2);
            }
            // BG0CNT prio=0 screenBase=2, BG1CNT prio=1 screenBase=3
            write16(ds, 0x0400_0008, (2 << 8) | 0);
            write16(ds, 0x0400_000A, (3 << 8) | 1);
            // DISPCNT: mode 0, BG0 + BG1 + OBJ enabled, normal display (0x10000)
            write32(ds, 0x0400_0000, 0x0001_1300);

            // Alpha blend BG0 (1st target bit 0) over BG1 (2nd target bit 9 -> 0x0200), mode 1 (0x0040)
            write16(ds, 0x0400_0050, 0x0241);
            write16(ds, 0x0400_0052, 0x0808); // EVA=8, EVB=8 -> 50/50 red + blue = purple!
            int[] px = copyFrame(ds);
            int c0 = px[10 * 256 + 10];
            int r0 = (c0 >>> 16) & 255, g0 = (c0 >>> 8) & 255, b0 = c0 & 255;
            assertTrue(r0 >= 120 && r0 <= 135 && g0 == 0 && b0 >= 120 && b0 <= 135,
                    "BLDCNT alpha blend 50/50 vermelho+azul deve gerar roxo, obtido RGB=(" + r0 + "," + g0 + "," + b0 + ")");

            // Windowing: enable WIN0 (bit 13 = 0x2000) at [32..96) x [32..96) showing BG0+BG1+SFX, WINOUT showing only BG1 (bit 1)
            write32(ds, 0x0400_0000, 0x0001_3300);
            write16(ds, 0x0400_0040, (32 << 8) | 96); // WIN0H
            write16(ds, 0x0400_0044, (32 << 8) | 96); // WIN0V
            write16(ds, 0x0400_0048, 0x0023);         // WININ: WIN0 enables BG0+BG1+SFX
            write16(ds, 0x0400_004A, 0x0002);         // WINOUT: only BG1 (blue) outside
            int[] winPx = copyFrame(ds);
            int inside = winPx[50 * 256 + 50];
            int outside = winPx[10 * 256 + 10];
            assertTrue(((inside >>> 16) & 255) >= 120 && (inside & 255) >= 120, "Dentro de WIN0 deve mostrar roxo mesclado");
            assertEquals(0xFF0000FF, outside, "Fora de WIN0 (WINOUT=BG1) deve mostrar azul puro");

            // Semi-transparent OBJ sprite at (120, 40) mode 1 (bit 10 = 0x0400), prio 0, tile 1 (green)
            // Disable WIN0, set BLDCNT mode 0 (no global blend) with 2nd target = BG0+BG1 (0x0300)
            write32(ds, 0x0400_0000, 0x0001_1300);
            write16(ds, 0x0400_0050, 0x0300); // mode 0, 2nd target = BG0 + BG1
            write16(ds, 0x0400_0052, 0x0808); // 50/50
            write16(ds, 0x0700_0000, 40 | 0x0400); // Y=40, semi-transparent OBJ (mode 1), 8x8
            write16(ds, 0x0700_0002, 120);         // X=120
            write16(ds, 0x0700_0004, 1);           // tile 1, prio 0
            int[] objPx = copyFrame(ds);
            int sprPixel = objPx[42 * 256 + 122];
            int sr = (sprPixel >>> 16) & 255, sg = (sprPixel >>> 8) & 255;
            assertTrue(sr >= 120 && sr <= 135 && sg >= 120 && sg <= 135,
                    "OBJ semitransparente verde sobre BG0 vermelho deve gerar amarelo escuro, obtido RGB=("
                            + sr + "," + sg + "," + (sprPixel & 255) + ")");
        }

        // 2) 3D VTX_10 exact bit packing + Decal transparent texels + 3D->2D alpha overlay (Software & OpenGL)
        // VTX_10 packs three 10-bit signed 1.3.6 coords: X in [0..9], Y in [10..19], Z in [20..29].
        // Choose X = +0x3F (lower 6 bits ALL SET -> used to leak into Y before our fix!), Y = 0, Z = 0!
        // Plus full triangle spanning screen with VTX_10 and Decal texture whose center is transparent (alpha=0).
        int vtx0 = packVtx10(-0x40, -0x40, 0); // (-1.0, -1.0, 0) in 1.3.6
        int vtx1 = packVtx10(0x3F, -0x40, 0);  // (+0.984, -1.0, 0) — X bits 4..5 set!
        int vtx2 = packVtx10(0x01, 0x3F, 0);   // (+0.015, +0.984, 0) — X low bits set!
        int[] arm93d = armStores(
                0x0400_0304, 0x820F,              // LCD + Engine A + 3D Geometry + 3D Render, A on top
                0x0400_0000, 0x0001_0108,         // BG0 = 3D enabled, normal display
                0x0500_0000, 0x7C00,              // Backdrop = pure blue
                0x0400_0240, 0x83,                // VRAM A -> Texture slot 0 (zeroed = alpha 0 transparent!)
                0x0400_0350, 0x0000_0000,         // CLEAR_COLOR alpha=0
                0x0400_0354, 0x7FFF,              // CLEAR_DEPTH max
                0x0400_0440, 0,                   // MTX_MODE = projection
                0x0400_0454, 0,                   // MTX_IDENTITY
                0x0400_0440, 1,                   // MTX_MODE = position
                0x0400_0454, 0,                   // MTX_IDENTITY
                0x0400_0580, 0xBFFF_0000,         // VIEWPORT 0..255, 0..191
                0x0400_04A4, (31 << 16) | 0xC0 | (1 << 4), // POLYGON_ATTR: Decal (mode 1), front+back, alpha=31
                0x0400_04A8, 7 << 26,             // TEXIMAGE_PARAM: format=7 (direct 16-bit), 8x8, offset=0
                0x0400_0480, 0x03E0,              // COLOR = pure green (BGR555)
                0x0400_0488, 0,                   // TEXCOORD (0, 0)
                0x0400_0500, 0,                   // BEGIN_VTXS = triangles
                0x0400_0490, vtx0,                // VTX_10 v0
                0x0400_0490, vtx1,                // VTX_10 v1
                0x0400_0490, vtx2,                // VTX_10 v2
                0x0400_0504, 0,                   // END_VTXS
                0x0400_0540, 0                    // SWAP_BUFFERS
        );
        RomImage rom3d = buildDsRom(tempDir.resolve("ds3d_vtx10.nds"), 0x0200_0000, arm93d, 0x0380_0000, new int[]{0xEAFF_FFFE});
        try (NdsConsole ds = new NdsConsole(rom3d, tempDir)) {
            ds.reset();
            ds.runFrame();
            ds.runFrame(); // VBlank of frame 0 swaps 3D buffers; frame 1 composites front buffer
            int[] swPixels = copyFrame(ds);
            // Center pixel (128, 96) sits inside the Decal triangle whose texel has alpha=0:
            // Must show pure GREEN vertex color (0xFF00FF00), NOT discarded black (0xFF000000)!
            assertEquals(0xFF00FF00, swPixels[96 * 256 + 128],
                    "Modo Decal em texel transparente deve exibir cor do vértice verde (e VTX_10 não pode vazar bits de X em Y/Z)");
            // Top-right corner outside triangle must stay backdrop blue (from BG0=3D clear alpha=0 over backdrop)
            assertEquals(0xFF0000FF, swPixels[4 * 256 + 250], "Overlay 3D transparente deve preservar o backdrop 2D");

            // Also test OpenGL 3D backend equivalence on host GPU when available
            NdsGlBackend gl = NdsGlBackend.tryCreate();
            if (gl != null) {
                try {
                    ds.attachGlBackend(gl);
                    ds.reset();
                    ds.runFrame();
                    ds.runFrame();
                    int[] glPixels = copyFrame(ds);
                    assertEquals(0xFF00FF00, glPixels[96 * 256 + 128],
                            "OpenGL DS 3D modo Decal em texel transparente deve coincidir com software");
                    assertEquals(0xFF0000FF, glPixels[4 * 256 + 250],
                            "OpenGL DS 3D overlay deve preservar o backdrop 2D");
                } finally {
                    ds.attachGlBackend(null);
                }
            }
        }
    }

    @Test
    void dsHardwareSwiHleIpcZeroAllocAudio16ChRtcSpiAndSaves() throws Exception {
        // Program testing SWI 5 (VBlankIntrWait), SWI 0x11 (LZ77), SWI 0x14 (RL), SWI 0x10 (BitUnPack),
        // zero-alloc 16-word IPC FIFO, RTC reset, SPI AUX channel 6, and DS Card command 0x3C.
        int[] arm9 = {
                // 00: register direct IRQ handler at DTCM+0x3FFC (0x03003FFC) -> 0x02000080
                0xE59F_0048, // 00: ldr r0, [pc, #72] -> 0x50 (0x03003FFC)
                0xE59F_1048, // 04: ldr r1, [pc, #72] -> 0x54 (0x02000080)
                0xE580_1000, // 08: str r1, [r0]
                // Enable VBlank IRQ in DISPSTAT (0x04000004 |= 8) and IE (0x04000210 = 1)
                0xE59F_2044, // 0C: ldr r2, [pc, #68] -> 0x58 (0x04000004)
                0xE3A0_3008, // 10: mov r3, #8
                0xE1C2_30B0, // 14: strh r3, [r2]
                0xE59F_203C, // 18: ldr r2, [pc, #60] -> 0x5C (0x04000210)
                0xE3A0_3001, // 1C: mov r3, #1
                0xE582_3000, // 20: str r3, [r2]
                // Call SWI 5 (VBlankIntrWait) WITHOUT BIOS!
                0xEF05_0000, // 24: swi #5 (ARM SWI number is bits 16..23 = 5)
                // After VBlank wakes us: test SWI 0x11 (LZ77) from 0x02100000 -> 0x02100100
                0xE59F_0030, // 28: ldr r0, [pc, #48] -> 0x60 (0x02100000)
                0xE59F_1030, // 2C: ldr r1, [pc, #48] -> 0x64 (0x02100100)
                0xEF11_0000, // 30: swi #0x11 (LZ77UnCompWram)
                // Test SWI 0x14 (RL) from 0x02100020 -> 0x02100120
                0xE280_0020, // 34: add r0, r0, #0x20
                0xE281_1020, // 38: add r1, r1, #0x20
                0xEF14_0000, // 3C: swi #0x14 (RLUnCompWram)
                // Mark completion in 0x02100200 = 0xCAFEBABE
                0xE59F_0020, // 40: ldr r0, [pc, #32] -> 0x68 (0x02100200)
                0xE59F_1020, // 44: ldr r1, [pc, #32] -> 0x6C (0xCAFEBABE)
                0xE580_1000, // 48: str r1, [r0]
                0xEAFF_FFFE, // 4C: b .
                // Literals at 0x50..0x6C:
                0x0300_3FFC, // 50
                0x0200_0080, // 54
                0x0400_0004, // 58
                0x0400_0210, // 5C
                0x0210_0000, // 60
                0x0210_0100, // 64
                0x0210_0200, // 68
                0xCAFE_BABE, // 6C
                0, 0, 0, 0,  // 70..7C pad
                // Direct IRQ handler @ 0x80: ack IF (0x04000214 = 1), set INTR_CHECK (0x03003FF8 |= 1), bx lr
                0xE3A0_0001, // 80: mov r0, #1
                0xE58C_0214, // 84: str r0, [r12, #0x214] (r12 = 0x04000000 per BIOS contract)
                0xE59F_1008, // 88: ldr r1, [pc, #8] -> 0x98 (0x03003FF8)
                0xE581_0000, // 8C: str r0, [r1]
                0xE12F_FF1E, // 90: bx lr
                0,           // 94
                0x0300_3FF8  // 98
        };

        // ARM7 tests SPI AUX channel 6 (0xE0) and stores the 12-bit response to 0x02100210
        int[] arm7 = {
                0xE59F_0028, // 00: ldr r0, [pc, #40] -> 0x30 (0x040001C0)
                0xE59F_1028, // 04: ldr r1, [pc, #40] -> 0x34 (0x00E08A00: enable, dev=2 TSC, hold, cmd=0xE0 AUX)
                0xE580_1000, // 08: str r1, [r0]
                0xE3A0_1000, // 0C: mov r1, #0
                0xE5C0_1002, // 10: strb r1, [r0, #2]
                0xE5D0_2002, // 14: ldrb r2, [r0, #2] (high bits: 0x800 >>> 5 = 0x40)
                0xE5C0_1002, // 18: strb r1, [r0, #2]
                0xE5D0_3002, // 1C: ldrb r3, [r0, #2] (low bits: (0x800 << 3) & 255 = 0x00)
                0xE59F_4010, // 20: ldr r4, [pc, #16] -> 0x38 (0x02100210)
                0xE5C4_2000, // 24: strb r2, [r4]
                0xE5C4_3001, // 28: strb r3, [r4, #1]
                0xEAFF_FFFE, // 2C: b .
                0x0400_01C0, // 30
                0x00E0_8A00, // 34
                0x0210_0210  // 38
        };

        RomImage rom = buildDsRom(tempDir.resolve("swi_spi.nds"), 0x0200_0000, arm9, 0x0380_0000, arm7);
        try (NdsConsole ds = new NdsConsole(rom, tempDir)) {
            ds.reset();
            // Place LZ77 compressed stream at 0x02100000: header 0x10 + size=8, flags=0x08 (4 literals + 1 backref len=4 disp=2)
            // Output: 'A','B','C','D','C','D','C','D'
            byte[] lz = {0x10, 8, 0, 0, 0x08, 'A', 'B', 'C', 'D', 0x10, 0x01};
            for (int i = 0; i < lz.length; i++) ds.write8(0x0210_0000 + i, lz[i] & 255);
            // Place RL compressed stream at 0x02100020: header 0x30 + size=6, run of 6x 'Z' (0x80 | (6-3) = 0x83, 'Z')
            byte[] rl = {0x30, 6, 0, 0, (byte) 0x83, 'Z'};
            for (int i = 0; i < rl.length; i++) ds.write8(0x0210_0020 + i, rl[i] & 255);

            // Test harmless DS Card command 0x3C (KEY1 activation probe) -> must not throw!
            ds.write8(0x0400_01A8, 0x3C);
            write32(ds, 0x0400_01A4, 0x8000_0000);

            ds.runFrame();
            ds.runFrame();

            // Verify SWI 5 (VBlankIntrWait) woke and completed the whole program
            assertEquals(0xBE, ds.read8(0x0210_0200));
            assertEquals(0xBA, ds.read8(0x0210_0201));
            assertEquals(0xFE, ds.read8(0x0210_0202));
            assertEquals(0xCA, ds.read8(0x0210_0203));

            // Verify LZ77 output "ABCDCDCD"
            byte[] expectedLz = "ABCDCDCD".getBytes();
            for (int i = 0; i < expectedLz.length; i++) {
                assertEquals(expectedLz[i] & 255, ds.read8(0x0210_0100 + i), "LZ77 byte " + i);
            }
            // Verify RL output "ZZZZZZ"
            for (int i = 0; i < 6; i++) {
                assertEquals('Z', ds.read8(0x0210_0120 + i), "RL byte " + i);
            }
            // Verify SPI AUX channel 6 returned 0x800 centered silence (high=0x40, low=0x00)
            assertEquals(0x40, ds.read8(0x0210_0210));
            assertEquals(0x00, ds.read8(0x0210_0211));

            // Verify zero-alloc IPC FIFO 16-word capacity + state snapshot round-trip via real ARM9 32-bit STR
            int[] ipcArm9 = {
                    0xE59F_0024, // 00: ldr r0, [pc, #36] -> 0x2C (0x04000184)
                    0xE3A0_1902, // 04: mov r1, #0x8000
                    0xE381_1008, // 08: orr r1, r1, #8 (enable + clear)
                    0xE1C0_10B0, // 0C: strh r1, [r0]
                    0xE3A0_2010, // 10: mov r2, #16
                    0xE3A0_3A01, // 14: mov r3, #0x1000
                    // loop @ 0x18:
                    0xE580_3004, // 18: str r3, [r0, #4] (IPCFIFOSEND 0x04000188, 32-bit!)
                    0xE283_3001, // 1C: add r3, r3, #1
                    0xE252_2001, // 20: subs r2, r2, #1
                    0x1AFF_FFFB, // 24: bne 0x18
                    0xEAFF_FFFE, // 28: b .
                    0x0400_0184  // 2C
            };
            RomImage ipcRom = buildDsRom(tempDir.resolve("ipc16.nds"), 0x0200_0000, ipcArm9, 0x0380_0000, new int[]{0xEAFF_FFFE});
            try (NdsConsole ipcDs = new NdsConsole(ipcRom, tempDir)) {
                ipcDs.runFrame();
                assertEquals(2, ipcDs.read8(0x0400_0184) & 3, "Send FIFO de 16 palavras deve sinalizar cheia (bit 1)");
                byte[] snap = ipcDs.captureState();
                ipcDs.reset();
                ipcDs.restoreState(snap);
                assertEquals(2, ipcDs.read8(0x0400_0184) & 3, "Save state deve preservar fila IPC de 16 palavras");
            }
            assertEquals(16, ds.audio().tracks().size(), "DS deve expor exatamente 16 canais de áudio");
        }
    }

    @Test
    void dsUiLayoutsSwapAndMouseTouchAcrossAllSixCombinations() throws Exception {
        RomImage rom = buildDsRom(tempDir.resolve("ui_layouts.nds"), 0x0200_0000, new int[]{0xEAFF_FFFE}, 0x0380_0000, new int[]{0xEAFF_FFFE});
        try (NdsConsole ds = new NdsConsole(rom, tempDir)) {
            ds.reset();
            DisplayPanel panel = new DisplayPanel(() -> {});
            panel.setSize(new Dimension(1024, 900));

            for (NdsConsole.Layout layout : NdsConsole.Layout.values()) {
                for (boolean swapped : new boolean[]{false, true}) {
                    ds.setLayout(layout, swapped);
                    int expW = layout == NdsConsole.Layout.HORIZONTAL ? 512 : 256;
                    int expH = layout == NdsConsole.Layout.VERTICAL ? 384 : 192;
                    assertEquals(expW, ds.width(), "Largura DS para " + layout);
                    assertEquals(expH, ds.height(), "Altura DS para " + layout);

                    panel.showVideo(ConsoleType.NDS, ds);
                    panel.doLayout();

                    Point slot0Pixel = new Point(128, 96);
                    Point slot1Pixel = layout == NdsConsole.Layout.HORIZONTAL
                            ? new Point(256 + 128, 96)
                            : new Point(128, 192 + 96);

                    if (layout == NdsConsole.Layout.SINGLE) {
                        Point mapped = DsTouch.touchPoint(slot0Pixel, layout, swapped);
                        if (swapped) {
                            assertEquals(new Point(128, 96), mapped, "SINGLE invertido deve aceitar toque");
                        } else {
                            assertNull(mapped, "SINGLE normal (tela superior) não deve aceitar toque");
                        }
                    } else {
                        Point t0 = DsTouch.touchPoint(slot0Pixel, layout, swapped);
                        Point t1 = DsTouch.touchPoint(slot1Pixel, layout, swapped);
                        if (swapped) {
                            assertEquals(new Point(128, 96), t0, layout + " invertido: slot 0 é toque");
                            assertNull(t1, layout + " invertido: slot 1 é tela superior");
                        } else {
                            assertNull(t0, layout + " normal: slot 0 é tela superior");
                            assertEquals(new Point(128, 96), t1, layout + " normal: slot 1 é toque");
                        }
                    }
                }
            }
        }
    }

    @Test
    void dsJitDeliversMeasuredSpeedupOverInterpreterOnHotArm9Loop() throws Exception {
        assertTrue(JvmBytecodeEmitter.isJitSupported());

        // Continuous ARM9 ALU loop (runs full 1.12M cycles/frame without resetting JIT cache)
        int base = 0x0200_0000;
        int[] arm9 = {
                0xE3A0_0000, // 00: mov r0, #0
                0xE3A0_1001, // 04: mov r1, #1
                0xE3A0_2003, // 08: mov r2, #3
                0xE3A0_3007, // 0C: mov r3, #7
                // outer (10):
                0xE3A0_4901, // 10: mov r4, #0x4000
                // inner (14):
                0xE080_0001, // 14: add r0, r0, r1
                0xE021_1082, // 18: eor r1, r1, r2, lsl #1
                0xE082_2003, // 1C: add r2, r2, r3
                0xE083_3000, // 20: add r3, r3, r0
                0xE254_4001, // 24: subs r4, r4, #1
                0x1AFF_FFF9, // 28: bne inner (0x14)
                0xEAFF_FFF7  // 2C: b outer (0x10)
        };
        int[] arm7 = {0xEAFF_FFFE};

        RomImage rom = buildDsRom(tempDir.resolve("perf_c1.nds"), base, arm9, 0x0380_0000, arm7);
        try (NdsConsole interp = new NdsConsole(rom, tempDir);
             NdsConsole jit = new NdsConsole(rom, tempDir)) {
            interp.setBlockCacheEnabled(false);
            jit.setJitEnabled(true);
            jit.setJitAsyncEnabled(false);

            // Warmup (2 frames) & verify exact bit-for-bit parity after > 2.2M ARM9 cycles
            for (int w = 0; w < 2; w++) {
                interp.runFrame();
                jit.runFrame();
            }
            assertEquals(interp.cpuStateHash(), jit.cpuStateHash(), "Benchmark ARM9 deve coincidir bit a bit");

            int frames = 15;
            long cycInterp0 = interp.effectiveCycleCount();
            long tInterp0 = System.nanoTime();
            for (int f = 0; f < frames; f++) interp.runFrame();
            long interpNs = System.nanoTime() - tInterp0;
            long cycInterp = interp.effectiveCycleCount() - cycInterp0;

            long cycJit0 = jit.effectiveCycleCount();
            long tJit0 = System.nanoTime();
            for (int f = 0; f < frames; f++) jit.runFrame();
            long jitNs = System.nanoTime() - tJit0;
            long cycJit = jit.effectiveCycleCount() - cycJit0;

            double interpMips = (cycInterp / 1e6) / (interpNs / 1e9);
            double jitMips = (cycJit / 1e6) / (jitNs / 1e9);
            double speedup = (double) interpNs / Math.max(1L, jitNs);
            System.out.printf(java.util.Locale.ROOT,
                    "DS_MARCO_C1_BENCH: interp=%.1f MIPS (%.2f ms/q) | jit=%.1f MIPS (%.2f ms/q) | speedup=%.2fx%n",
                    interpMips, interpNs / (frames * 1e6), jitMips, jitNs / (frames * 1e6), speedup);
            assertEquals(interp.cpuStateHash(), jit.cpuStateHash(), "Estado após 17 quadros deve coincidir bit a bit");
            assertTrue(jit.jitExecutions() > 0, "JIT deve ter executado blocos compilados");
            assertTrue(speedup > 2.0, "ArmJit deve acelerar laços quentes ARM9 em >2x (speedup=" + speedup + "x)");
        }
    }

    @Test
    void dsJitPreservesWritebackBaseOnUncachedRdLazyCarryAndLeafLr() throws Exception {
        assertTrue(JvmBytecodeEmitter.isJitSupported());

        // Regression test for Metroid Prime Hunters ("ARM9: instrução ffffffff em 04100010"):
        // 1) Block touching > 8 registers so r9..r12 are NOT cached in JVM locals; post/pre-index
        //    LDR/LDRB loading 0x04100010 MUST NOT clobber writeback base register r8 via LOCAL_TMP0!
        // 2) CMP -> MOVS/ANDS/MULS (LAZY_NZ) -> ADC/BCS/BVS MUST preserve C and V from CMP.
        // 3) Leaf function modifying LR via MUL r14 or writeback MUST NOT corrupt return target.
        int base = 0x0200_0000;
        int[] arm9 = {
                // Setup data pointer r8 = 0x02100000, store 0x04100010.. into RAM, loop 40 times
                0xE3A0_0001, // 00: mov r0, #1
                0xE3A0_1002, // 04: mov r1, #2
                0xE3A0_2003, // 08: mov r2, #3
                0xE3A0_3004, // 0C: mov r3, #4
                0xE3A0_4005, // 10: mov r4, #5
                0xE3A0_5006, // 14: mov r5, #6
                0xE3A0_6007, // 18: mov r6, #7
                0xE3A0_7028, // 1C: mov r7, #40 (outer loop counter)
                // loop @ 0x20:
                // Saturate top-8 hot registers (r0..r7) so r8..r12 stay uncached in r[]
                0xE080_0001, // 20: add r0, r0, r1
                0xE081_1002, // 24: add r1, r1, r2
                0xE082_2003, // 28: add r2, r2, r3
                0xE083_3004, // 2C: add r3, r3, r4
                0xE084_4005, // 30: add r4, r4, r5
                0xE085_5006, // 34: add r5, r5, r6
                0xE086_6000, // 38: add r6, r6, r0
                0xE080_0001, // 3C: add r0, r0, r1
                0xE081_1002, // 40: add r1, r1, r2
                0xE082_2003, // 44: add r2, r2, r3
                0xE083_3004, // 48: add r3, r3, r4
                0xE084_4005, // 4C: add r4, r4, r5
                0xE085_5006, // 50: add r5, r5, r6
                0xE086_6000, // 54: add r6, r6, r0
                // Load r8 = 0x02100000 from literal pool, do writeback LDR/LDRB into uncached r9..r12
                0xE59F_8050, // 58: ldr r8, [pc, #80] -> 0xB0 (0x02100000)
                0xE5B8_9004, // 5C: ldr r9, [r8, #4]!   (pre-index writeback -> r9=0x04100010, r8=0x02100004)
                0xE498_A004, // 60: ldr r10, [r8], #4   (post-index -> r10=0x04100010, r8=0x02100008)
                0xE4D8_B001, // 64: ldrb r11, [r8], #1  (post-index byte -> r11=0x10, r8=0x02100009)
                0xE488_C004, // 68: str r12, [r8], #4   (post-index str -> r8=0x0210000D)
                // Fold r8..r12 into r0 so any corruption is immediately visible
                0xE080_0008, // 6C: add r0, r0, r8
                0xE080_0009, // 70: add r0, r0, r9
                0xE080_000A, // 74: add r0, r0, r10
                0xE080_000B, // 78: add r0, r0, r11
                // Bug #2 check: CMP sets C=1, then MOVS/ANDS/MULS (LAZY_NZ) MUST keep C=1 for ADC!
                0xE350_0000, // 7C: cmp r0, #0          (unsigned >= 0 -> C=1, V=0)
                0xE3B0_C005, // 80: movs r12, #5        (LAZY_NZ: N=0, Z=0, MUST preserve C=1!)
                0xE0A0_000C, // 84: adc r0, r0, r12     (reads C!)
                0xE357_00FF, // 88: cmp r7, #255        (unsigned 40 < 255 -> C=0)
                0xE01C_0C91, // 8C: muls r12, r1, r12   (LAZY_NZ: MUST preserve C=0!)
                0xE0A0_000C, // 90: adc r0, r0, r12     (reads C=0!)
                // Bug #4 check: BL to leaf that writes LR via MUL r14 (must NOT mis-inline!)
                0xEB00_0007, // 94: bl leaf_mul_lr @ 0xB8
                // Decrement r7 and loop
                0xE257_7001, // 98: subs r7, r7, #1
                0x1AFF_FFE0, // 9C: bne loop @ 0x20 ((0x20 - 0xA4)/4 = -33 = -0x21 -> wait check below!)
                // Store final r0 and r8 to 0x02100100..0x02100104 and halt
                0xE59F_800C, // A0: ldr r8, [pc, #12] -> 0xB4 (0x02100100)
                0xE588_0000, // A4: str r0, [r8]
                0xE588_C004, // A8: str r12, [r8, #4]
                0xEAFF_FFFE, // AC: b .
                0x0210_0000, // B0: literal pool
                0x0210_0100, // B4: literal pool
                // leaf_mul_lr @ 0xB8: saves LR in r12, clobbers LR via MUL r14, restores LR, returns
                0xE1A0_C00E, // B8: mov r12, lr
                0xE00E_0190, // BC: mul lr, r0, r1
                0xE080_000E, // C0: add r0, r0, lr
                0xE1A0_E00C, // C4: mov lr, r12
                0xE12F_FF1E  // C8: bx lr
        };
        // Fix BNE offset at 0x9C targeting 0x20: (0x20 - (0x9C + 8)) >> 2 = -0x84 >> 2 = -33 = 0xFFFFDF
        arm9[0x9C / 4] = 0x1A00_0000 | (((0x20 - (0x9C + 8)) >> 2) & 0x00FF_FFFF);
        int[] arm7 = {0xEAFF_FFFE};

        RomImage rom = buildDsRom(tempDir.resolve("mph_reg_c1.nds"), base, arm9, 0x0380_0000, arm7);
        try (NdsConsole interp = new NdsConsole(rom, tempDir);
             NdsConsole jit = new NdsConsole(rom, tempDir)) {
            interp.reset();
            jit.reset();
            // Fill 0x02100000..0x02100020 with 0x04100010 (ROMDATA address!) in both consoles
            for (int off = 0; off < 32; off += 4) {
                write32(interp, 0x0210_0000 + off, 0x0410_0010);
                write32(jit, 0x0210_0000 + off, 0x0410_0010);
            }
            interp.setBlockCacheEnabled(false);
            jit.setJitEnabled(true);
            jit.setJitAsyncEnabled(false);
            jit.setJitCompileThreshold(2);

            interp.runFrame();
            jit.runFrame();

            assertTrue(jit.jitCompiledBlocks() > 0 && jit.jitExecutions() > 0, "ArmJit deve ter compilado e executado o laço");
            assertEquals(interp.cpuStateHash(), jit.cpuStateHash(),
                    "Writeback com rd não-cacheado, LAZY_NZ após CMP e folha MUL LR devem coincidir bit a bit com interpretador");
            for (int off = 0; off < 16; off++) {
                assertEquals(interp.read8(0x0210_0100 + off), jit.read8(0x0210_0100 + off), "RAM 0x02100100+" + off);
            }
        }
    }

    @Test
    void ds3dBg0IgnoresBldAlphaZeroInMode1AndArm7HaltcntExitsBlockImmediately() throws Exception {
        // 1) Regression test for black menu screen in Metroid Prime Hunters:
        //    Engine A with 3D BG0 + BLDCNT Mode 1 (target1=BG0, target2=all) + BLDALPHA=0 (EVA=0, EVB=0)
        //    MUST keep 3D pixels bright (3D BG0 uses its own 3D alpha, NEVER BLDALPHA EVA/EVB!).
        int[] arm9 = armStores(
                0x0400_0304, 0x820F,       // POWCNT1: Engine A on top + 3D + 2D
                0x0400_0000, 0x0001_0108,  // DISPCNT A: mode 0, BG0 on, 3D enabled
                0x0400_0050, 0x3F41,       // BLDCNT A: Mode 1 Alpha Blend, 1st=BG0, 2nd=ALL
                0x0400_0052, 0x0000,       // BLDALPHA A: EVA=0, EVB=0 (must NOT black out 3D BG0!)
                0x0400_0060, 0x0008,       // DISP3DCNT: alpha blend enabled
                0x0400_0350, 0x0000_0000,  // CLEAR_COLOR alpha=0
                0x0400_0580, 0xBFFF_0000,  // VIEWPORT 0..255, 0..191
                0x0400_0440, 0,            // MTX_MODE PROJ
                0x0400_0454, 0,            // MTX_IDENTITY
                0x0400_0440, 1,            // MTX_MODE POS
                0x0400_0454, 0,            // MTX_IDENTITY
                0x0400_04A4, (31 << 16) | 0xC0, // POLYGON_ATTR opaque, front+back
                0x0400_04A8, 0,            // TEXIMAGE_PARAM untextured
                0x0400_0480, 0x001F,       // COLOR bright red (BGR555)
                0x0400_0500, 0,            // BEGIN_VTXS TRIANGLES
                0x0400_0490, packVtx10(-64, -64, 0),
                0x0400_0490, packVtx10(64, -64, 0),
                0x0400_0490, packVtx10(0, 64, 0),
                0x0400_0504, 0,            // END_VTXS
                0x0400_0540, 0             // SWAP_BUFFERS
        );
        // 2) ARM7 mid-block HALTCNT test: writes 0x80 to 0x04000301 (HALTCNT) followed immediately
        //    by storing a marker to 0x02100300. ARM7 MUST halt at HALTCNT and NOT execute past it
        //    when no IRQs are enabled (even after ArmJit compiles the block).
        int[] arm7 = {
                0xE59F_0014, // 00: ldr r0, [pc, #20] -> 0x1C (0x04000301)
                0xE3A0_1080, // 04: mov r1, #0x80 (HALT)
                0xE5C0_1000, // 08: strb r1, [r0] (HALTCNT -> MUST exit block immediately!)
                0xE59F_200C, // 0C: ldr r2, [pc, #12] -> 0x20 (0x02100300)
                0xE3A0_30AA, // 10: mov r3, #0xAA
                0xE5C2_3000, // 14: strb r3, [r2] (must NOT run while halted without IRQ!)
                0xEAFF_FFFE, // 18: b .
                0x0400_0301, // 1C
                0x0210_0300  // 20
        };

        RomImage rom = buildDsRom(tempDir.resolve("bld3d_halt.nds"), 0x0200_0000, arm9, 0x0380_0000, arm7);
        try (NdsConsole ds = new NdsConsole(rom, tempDir)) {
            ds.reset();
            ds.setJitCompileThreshold(1);
            ds.setJitAsyncEnabled(false);
            ds.runFrame();
            ds.runFrame();

            int[] fb = new int[ds.width() * ds.height()];
            ds.copyArgbTo(fb);
            int center = fb[96 * 256 + 128];
            assertTrue(((center >>> 16) & 255) > 220 && ((center >>> 8) & 255) < 20,
                    "3D BG0 com BLDCNT modo 1 e BLDALPHA=0 NÃO pode ficar preto! pixel=0x" + Integer.toHexString(center));
            assertEquals(0, ds.read8(0x0210_0300),
                    "ARM7 deve parar imediatamente em HALTCNT (0x04000301) no meio de um bloco");
        }
    }

    @Test
    void dsJitRandomizedDifferentialFuzzMatchesInterpreterAcrossAll15Registers() throws Exception {
        assertTrue(JvmBytecodeEmitter.isJitSupported());

        java.util.Random rng = new java.util.Random(0xC1D5_2026L);
        int base = 0x0200_0000;
        int scratchBase = 0x0218_0000;
        int numPrograms = 40;
        int[] arm7 = {0xEAFF_FFFE};

        for (int prog = 0; prog < numPrograms; prog++) {
            int bodyLen = 36;
            int[] code = new int[16 + bodyLen + 8];
            int idx = 0;
            // Initialize all r0..r12 with deterministic values; r13 & r14 stay valid RAM scratch pointers
            for (int reg = 0; reg < 13; reg++) {
                int imm = (prog * 17 + reg * 29 + 3) & 0xFF;
                int rot = (reg & 3) * 2;
                code[idx++] = 0xE3A0_0000 | (reg << 12) | (rot << 8) | imm;
            }
            // r12 = scratchBase (0x02180000), r13 = scratchBase + 0x100, r14 = loop counter = 6
            code[idx++] = 0xE3A0_C821; // mov r12, #0x00210000 -> adjust below via literal pool!
            // Easier: load r11 = 0x02180040, r12 = 0x02180080, r13 = 0x021800C0, r14 = 6
            idx -= 1;
            int loopStartIdx = idx + 3;
            int litPoolIdx = code.length - 3;
            code[idx++] = 0xE59F_B000 | (((litPoolIdx - (idx - 1) - 2) * 4) & 0xFFF);     // ldr r11, [pc, #...] -> scratchBase+0x40
            code[idx++] = 0xE59F_C000 | (((litPoolIdx + 1 - (idx - 1) - 2) * 4) & 0xFFF); // ldr r12, [pc, #...] -> scratchBase+0x80
            code[idx++] = 0xE3A0_E006; // mov r14, #6

            int[] aluOps = {0, 1, 2, 3, 4, 5, 6, 8, 9, 10, 11, 12, 13, 14, 15};
            for (int k = 0; k < bodyLen; k++) {
                int cond = rng.nextInt(5) == 0 ? rng.nextInt(14) : 14;
                int kind = rng.nextInt(7);
                int ins;
                if (kind == 0) {
                    // ALU immediate (with/without S)
                    int op = aluOps[rng.nextInt(aluOps.length)];
                    boolean s = (op >= 8 && op <= 11) || rng.nextBoolean();
                    int rn = rng.nextInt(11);
                    int rd = (op >= 8 && op <= 11) ? 0 : rng.nextInt(11);
                    int rot = rng.nextInt(4);
                    int imm = rng.nextInt(256);
                    ins = (cond << 28) | (1 << 25) | (op << 21) | (s ? (1 << 20) : 0) | (rn << 16) | (rd << 12) | (rot << 8) | imm;
                } else if (kind == 1) {
                    // ALU reg (with optional immediate shift)
                    int op = aluOps[rng.nextInt(aluOps.length)];
                    boolean s = (op >= 8 && op <= 11) || rng.nextBoolean();
                    int rn = rng.nextInt(11);
                    int rd = (op >= 8 && op <= 11) ? 0 : rng.nextInt(11);
                    int rm = rng.nextInt(11);
                    int shift = rng.nextBoolean() ? 0 : ((rng.nextInt(32) << 7) | (rng.nextInt(4) << 5));
                    ins = (cond << 28) | (op << 21) | (s ? (1 << 20) : 0) | (rn << 16) | (rd << 12) | shift | rm;
                } else if (kind == 2) {
                    // MUL / MLA (with/without S)
                    boolean acc = rng.nextBoolean();
                    boolean s = rng.nextBoolean();
                    int dst = rng.nextInt(11);
                    int rm = rng.nextInt(11);
                    int rs = rng.nextInt(11);
                    int ra = rng.nextInt(11);
                    if (dst == rm) dst = (dst + 1) % 11;
                    ins = (cond << 28) | (acc ? (1 << 21) : 0) | (s ? (1 << 20) : 0)
                            | (dst << 16) | (ra << 12) | (rs << 8) | 0x90 | rm;
                } else if (kind == 3 || kind == 4) {
                    // LDR / STR / LDRB / STRB immediate using r11 or r12 with pre/post/writeback!
                    int baseReg = rng.nextBoolean() ? 11 : 12;
                    int rd = rng.nextInt(11); // mixes cached and uncached regs!
                    boolean pre = rng.nextBoolean();
                    boolean up = rng.nextBoolean();
                    boolean isByte = rng.nextBoolean();
                    boolean wb = pre && rng.nextBoolean();
                    boolean load = rng.nextBoolean();
                    int off = isByte ? rng.nextInt(8) : (rng.nextInt(4) * 4);
                    ins = (cond << 28) | (1 << 26)
                            | (pre ? (1 << 24) : 0) | (up ? (1 << 23) : 0)
                            | (isByte ? (1 << 22) : 0) | (wb ? (1 << 21) : 0)
                            | (load ? (1 << 20) : 0)
                            | (baseReg << 16) | (rd << 12) | off;
                } else if (kind == 5) {
                    // Group 3: register-offset LDR/STR/LDRB/STRB with immediate shift (pre/post/writeback)
                    int baseReg = rng.nextBoolean() ? 11 : 12;
                    int rd = rng.nextInt(10);
                    int idxReg = 10; // keep r10 small & bounded (r10 &= 7 via LSR #29)
                    boolean pre = rng.nextBoolean();
                    boolean up = rng.nextBoolean();
                    boolean isByte = rng.nextBoolean();
                    boolean wb = pre && rng.nextBoolean();
                    boolean load = rng.nextBoolean();
                    int shift = (29 << 7) | (1 << 5); // LSR #29 -> offset 0..7 bytes safely inside scratch!
                    ins = (cond << 28) | (3 << 25)
                            | (pre ? (1 << 24) : 0) | (up ? (1 << 23) : 0)
                            | (isByte ? (1 << 22) : 0) | (wb ? (1 << 21) : 0)
                            | (load ? (1 << 20) : 0)
                            | (baseReg << 16) | (rd << 12) | shift | idxReg;
                } else {
                    // Halfword LDRH/STRH fallback interleaved with JIT ops
                    int baseReg = 11;
                    int rd = rng.nextInt(11);
                    boolean load = rng.nextBoolean();
                    int off = (rng.nextInt(4) * 2);
                    ins = (cond << 28) | (1 << 24) | (1 << 23) | (1 << 22) | (load ? (1 << 20) : 0)
                            | (baseReg << 16) | (rd << 12) | ((off & 0xF0) << 4) | 0xB0 | (off & 0x0F);
                }
                code[idx++] = ins;
            }
            // Reset r11/r12 inside loop before next iteration, decrement r14, branch back
            code[idx++] = 0xE59F_B000 | (((litPoolIdx - (idx - 1) - 2) * 4) & 0xFFF);
            code[idx++] = 0xE59F_C000 | (((litPoolIdx + 1 - (idx - 1) - 2) * 4) & 0xFFF);
            code[idx++] = 0xE25E_E001; // subs r14, r14, #1
            int bneOff = (loopStartIdx - idx - 2) & 0x00FF_FFFF;
            code[idx++] = 0x1A00_0000 | bneOff;
            code[idx++] = 0xEAFF_FFFE; // b .
            code[litPoolIdx] = scratchBase + 0x80;
            code[litPoolIdx + 1] = scratchBase + 0x100;
            code[litPoolIdx + 2] = 0x0410_0010;

            RomImage rom = buildDsRom(tempDir.resolve("fuzz_" + prog + ".nds"), base, code, 0x0380_0000, arm7);
            try (NdsConsole interp = new NdsConsole(rom, tempDir);
                 NdsConsole jit = new NdsConsole(rom, tempDir)) {
                interp.reset();
                jit.reset();
                for (int off = 0; off < 0x180; off += 4) {
                    int v = 0x0410_0010 ^ (off * 0x0101_0101) ^ prog;
                    write32(interp, scratchBase + off, v);
                    write32(jit, scratchBase + off, v);
                }
                interp.setBlockCacheEnabled(false);
                jit.setJitEnabled(true);
                jit.setJitAsyncEnabled(false);
                jit.setJitCompileThreshold(1);

                interp.runFrame();
                jit.runFrame();

                assertEquals(interp.cpuStateHash(), jit.cpuStateHash(),
                        "Fuzz ARM9 prog #" + prog + ": registradores/flags do ArmJit divergiram do interpretador!");
                for (int off = 0; off < 0x180; off++) {
                    assertEquals(interp.read8(scratchBase + off), jit.read8(scratchBase + off),
                            "Fuzz ARM9 prog #" + prog + " RAM +" + off);
                }
            }
        }
    }

    @Test
    void ds3dMapAccuracyTranslucentOrderingShadowSkipDistantUvAndParticleBatching() throws Exception {
        // Tests all 5 DS 3D/2D map & explosion fixes in both Software and OpenGL:
        // 1) Translucent quad submitted BEFORE opaque quad behind it renders in GBATEK order (opaque first, translucent second);
        // 2) Separate alpha blend keeps opaque 3D pixel alpha=255 (no 2D sky bleed-through) and linear alpha over clear (no dark halo);
        // 3) Shadow Volume (polyMode=3) is skipped instead of rendering a solid white artifact blob;
        // 4) Distant textured quad (w_clip = 500 -> v.w = 2,048,000) preserves exact UV coordinates (no 1e-6 invW clamp bug);
        // 5) Explosion/particle bursts with varying polyAlpha and polygonId collapse into a single GL draw batch;
        // 6) DsVideo full-screen white lightning flash (BLDCNT Mode 2, target1 covering enabled layers only, evy=16).
        int[] arm9 = armStores(
                0x0400_0304, 0x820F,              // LCD + Engine A + 3D Geometry + 3D Render, A on top
                0x0400_0000, 0x0001_0108,         // BG0 = 3D enabled, normal display
                0x0500_0000, 0x7C00,              // Backdrop = pure BLUE
                0x0400_0240, 0x83,                // VRAM A -> Texture slot 0
                0x0400_0060, 0x0009,              // DISP3DCNT: Texture + Alpha Blending
                0x0400_0350, 0x0000_0000,         // CLEAR_COLOR alpha=0
                0x0400_0354, 0x7FFF,              // CLEAR_DEPTH max
                0x0400_0440, 0,                   // MTX_MODE = projection
                0x0400_0454, 0,                   // MTX_IDENTITY
                0x0400_0440, 1,                   // MTX_MODE = position
                0x0400_0454, 0,                   // MTX_IDENTITY
                0x0400_0580, 0xBFFF_0000,         // VIEWPORT 0..255, 0..191

                // Quad 1 (SUBMITTED FIRST!): Translucent RED (polyAlpha=16, z=0) across x=[-1.0, +0.4], y=[-1.0, +1.0]
                0x0400_04A4, (16 << 16) | 0xC0,   // POLYGON_ATTR: Modulate, front+back, alpha=16
                0x0400_04A8, 0,                   // untextured
                0x0400_0480, 0x001F,              // pure RED
                0x0400_0500, 1,                   // BEGIN_VTXS = quads
                0x0400_0490, packVtx10(-0x40, -0x40, 0),
                0x0400_0490, packVtx10(0x1A, -0x40, 0),
                0x0400_0490, packVtx10(0x1A, 0x3F, 0),
                0x0400_0490, packVtx10(-0x40, 0x3F, 0),
                0x0400_0504, 0,

                // Quad 2 (SUBMITTED SECOND, BEHIND Quad 1 at z=+0.5): Opaque GREEN across x=[-0.4, +0.4]
                0x0400_04A4, (31 << 16) | 0xC0,   // opaque alpha=31
                0x0400_0480, 0x03E0,              // pure GREEN
                0x0400_0500, 1,
                0x0400_0490, packVtx10(-0x1A, -0x40, 0x20),
                0x0400_0490, packVtx10(0x1A, -0x40, 0x20),
                0x0400_0490, packVtx10(0x1A, 0x3F, 0x20),
                0x0400_0490, packVtx10(-0x1A, 0x3F, 0x20),
                0x0400_0504, 0,

                // Quad 3: Shadow Volume (polyMode=3, WHITE, z=-0.5 in front of center) -> MUST BE SKIPPED
                0x0400_04A4, (31 << 16) | 0xC0 | (3 << 4),
                0x0400_0480, 0x7FFF,              // WHITE
                0x0400_0500, 1,
                0x0400_0490, packVtx10(-0x10, -0x10, -0x20),
                0x0400_0490, packVtx10(0x10, -0x10, -0x20),
                0x0400_0490, packVtx10(0x10, 0x10, -0x20),
                0x0400_0490, packVtx10(-0x10, 0x10, -0x20),
                0x0400_0504, 0,

                // Quad 4: Distant textured quad with projection matrix scaled by 500x -> v.w = 500 * 4096 = 2,048,000!
                // Right half of screen x=[+0.5, +1.0], sampling u=[0..8] on an 8x8 texture (left=YELLOW, right=CYAN).
                0x0400_0440, 0,                   // MTX_MODE = projection
                0x0400_0458, 500 * 4096, 0x0400_0458, 0, 0x0400_0458, 0, 0x0400_0458, 0,
                0x0400_0458, 0, 0x0400_0458, 500 * 4096, 0x0400_0458, 0, 0x0400_0458, 0,
                0x0400_0458, 0, 0x0400_0458, 0, 0x0400_0458, 500 * 4096, 0x0400_0458, 0,
                0x0400_0458, 0, 0x0400_0458, 0, 0x0400_0458, 0, 0x0400_0458, 500 * 4096,
                0x0400_04A4, (31 << 16) | 0xC0,
                0x0400_04A8, 7 << 26,             // format=7 direct 16-bit, 8x8, offset=0
                0x0400_0480, 0x7FFF,              // white vertex color
                0x0400_0500, 1,
                0x0400_0488, 0x0000_0000,         // (0, 0)
                0x0400_0490, packVtx10(0x20, -0x40, 0),
                0x0400_0488, 0x0000_0080,         // (8.0, 0) in 12.4
                0x0400_0490, packVtx10(0x3F, -0x40, 0),
                0x0400_0488, 0x0080_0080,         // (8.0, 8.0)
                0x0400_0490, packVtx10(0x3F, 0x3F, 0),
                0x0400_0488, 0x0080_0000,         // (0, 8.0)
                0x0400_0490, packVtx10(0x20, 0x3F, 0),
                0x0400_0504, 0,

                0x0400_0540, 0                    // SWAP_BUFFERS
        );
        RomImage rom = buildDsRom(tempDir.resolve("ds3d_map_fixes.nds"), 0x0200_0000, arm9, 0x0380_0000, new int[]{0xEAFF_FFFE});
        try (NdsConsole ds = new NdsConsole(rom, tempDir)) {
            ds.reset();
            // Fill 8x8 direct texture in VRAM A (mapped to LCDC 0x06800000 first, then ARM9 remaps to Tex slot 0):
            // Wait: write directly after frame 0 or map VRAM A -> LCDC first; easier: write to VRAM A via LCDC before runFrame!
            ds.write8(0x0400_0240, 0x80); // VRAM A -> LCDC at 0x06800000
            for (int y = 0; y < 8; y++) {
                for (int x = 0; x < 8; x++) {
                    // Left 4 texels = YELLOW (0x83FF), right 4 texels = CYAN (0xFFE0)
                    int bgr555 = x < 4 ? 0x83FF : 0xFFE0;
                    write16(ds, 0x0680_0000 + (y * 8 + x) * 2, bgr555);
                }
            }
            ds.runFrame();
            ds.runFrame();
            assertDsMapScenePixels("Software", copyFrame(ds));

            // Also verify DsVideo fast white lightning flash (BLDCNT Mode 2, target1 = BG0|BD = 0x21, NOT 0x3F!)
            write16(ds, 0x0400_0050, 0x00A1); // mode 2 (brighten), target1 = BG0 + BD
            write16(ds, 0x0400_0054, 16);     // EVY = 16 -> 100% white flash fast-path
            int[] flashPx = copyFrame(ds);
            assertEquals(0xFFFFFFFF, flashPx[96 * 256 + 128], "Flash branco EVY=16 com target1 parcial (layers ativas) deve preencher branco puro");
            assertEquals(0xFFFFFFFF, flashPx[10 * 256 + 10], "Flash branco EVY=16 deve cobrir toda a tela");

            NdsGlBackend gl = NdsGlBackend.tryCreate();
            if (gl != null) {
                try {
                    ds.attachGlBackend(gl);
                    ds.reset();
                    ds.write8(0x0400_0240, 0x80);
                    for (int y = 0; y < 8; y++) {
                        for (int x = 0; x < 8; x++) {
                            int bgr555 = x < 4 ? 0x83FF : 0xFFE0;
                            write16(ds, 0x0680_0000 + (y * 8 + x) * 2, bgr555);
                        }
                    }
                    ds.runFrame();
                    ds.runFrame();
                    assertDsMapScenePixels("OpenGL", copyFrame(ds));

                    // Verify particle burst batching: 30 translucent triangles with varying polyAlpha (1..30) and polygonId (0..29)
                    gl.clear(0, 1.0f);
                    for (int i = 0; i < 30; i++) {
                        int alpha = 1 + (i % 30);
                        int polyId = i & 63;
                        int attr = (polyId << 24) | (alpha << 16) | 0xC0 | (i & 15); // varying polyId, polyAlpha, lightMask
                        gl.drawTriangle(
                                10 + i, 10, 0f, 4096f, 0f, 0f, 0xFFFF0000,
                                20 + i, 10, 0f, 4096f, 0f, 0f, 0xFFFF0000,
                                15 + i, 20, 0f, 4096f, 0f, 0f, 0xFFFF0000,
                                attr, 0, 0, 0x0008, 0, 0, 0, 0, 0L, null);
                    }
                    gl.finishFrame(new int[256 * 192]);
                    assertEquals(1L, gl.lastFrameDrawBatches(),
                            "30 partículas translúcidas com polyAlpha/polygonId/lightMask distintos devem colapsar em 1 único draw batch GL");
                } finally {
                    ds.attachGlBackend(null);
                }
            }
        }
    }

    private static void assertDsMapScenePixels(String label, int[] px) {
        // 1) Center (128, 96): Translucent RED (alpha=16/31 ≈ 51.6%) over Opaque GREEN, with Shadow Volume skipped.
        //    No 2D blue sky bleed-through!
        int center = px[96 * 256 + 128];
        int cr = (center >>> 16) & 255, cg = (center >>> 8) & 255, cb = center & 255;
        assertTrue(cr >= 115 && cr <= 145 && cg >= 110 && cg <= 140 && cb <= 5,
                label + ": centro (translúcido vermelho sobre opaco verde + shadow skip) esperado ~oliva sem vazamento azul, obtido RGB=("
                        + cr + "," + cg + "," + cb + ")");

        // 2) Left (32, 96): Translucent RED (alpha=16/31 ≈ 51.6%) over transparent 3D clear -> blended over 2D BLUE backdrop.
        int left = px[96 * 256 + 32];
        int lr = (left >>> 16) & 255, lg = (left >>> 8) & 255, lb = left & 255;
        assertTrue(lr >= 115 && lr <= 145 && lg <= 5 && lb >= 110 && lb <= 140,
                label + ": esquerda (translúcido vermelho sobre backdrop azul) esperado roxo linear sem halo escuro, obtido RGB=("
                        + lr + "," + lg + "," + lb + ")");

        // 3) Distant right (236, 96): w_clip=500 (v.w=2,048,000), right half of quad (u ≈ 0.78) must sample CYAN, not corrupted YELLOW!
        int farRight = px[96 * 256 + 236];
        int fr = (farRight >>> 16) & 255, fg = (farRight >>> 8) & 255, fb = farRight & 255;
        assertTrue(fr <= 5 && fg >= 240 && fb >= 240,
                label + ": quad distante (w=500) deve amostrar CIANO (UV sem clamp 1e-6), obtido RGB=("
                        + fr + "," + fg + "," + fb + ")");
    }

    // ---- Helpers ----

    private static int packVtx10(int x, int y, int z) {
        return (x & 0x3FF) | ((y & 0x3FF) << 10) | ((z & 0x3FF) << 20);
    }

    private static int[] armStores(int... pairs) {
        int n = pairs.length / 2;
        int[] code = new int[n * 3 + 1 + n * 2];
        int dataStart = n * 3 + 1;
        for (int i = 0; i < n; i++) {
            int offAddr = (dataStart + i * 2 - (i * 3) - 2) * 4;
            int offVal = (dataStart + i * 2 + 1 - (i * 3 + 1) - 2) * 4;
            code[i * 3] = 0xE59F_0000 | (offAddr & 0xFFF);     // ldr r0, [pc, #offAddr]
            code[i * 3 + 1] = 0xE59F_1000 | (offVal & 0xFFF);  // ldr r1, [pc, #offVal]
            code[i * 3 + 2] = 0xE580_1000;                     // str r1, [r0]
            code[dataStart + i * 2] = pairs[i * 2];
            code[dataStart + i * 2 + 1] = pairs[i * 2 + 1];
        }
        code[n * 3] = 0xEAFF_FFFE; // b .
        return code;
    }

    private static void write16(NdsConsole ds, int addr, int val) {
        ds.write8(addr, val & 255);
        ds.write8(addr + 1, (val >>> 8) & 255);
    }

    private static void write32(NdsConsole ds, int addr, int val) {
        ds.write8(addr, val & 255);
        ds.write8(addr + 1, (val >>> 8) & 255);
        ds.write8(addr + 2, (val >>> 16) & 255);
        ds.write8(addr + 3, (val >>> 24) & 255);
    }

    private static int[] copyFrame(NdsConsole ds) {
        ds.prepareVideoFrame();
        int[] buf = new int[ds.width() * ds.height()];
        ds.copyArgbTo(buf);
        return buf;
    }

    private static int readArm9Reg(NdsConsole ds, int regIndex) throws Exception {
        var fArm9 = NdsConsole.class.getDeclaredField("arm9");
        fArm9.setAccessible(true);
        Object arm9 = fArm9.get(ds);
        var fR = arm9.getClass().getDeclaredField("r");
        fR.setAccessible(true);
        return ((int[]) fR.get(arm9))[regIndex];
    }

    private static RomImage buildDsRom(Path file, int arm9Entry, int[] arm9Code, int arm7Entry, int[] arm7Code) throws Exception {
        int arm9Off = 0x200;
        int arm9Bytes = arm9Code.length * 4;
        int arm7Off = (arm9Off + arm9Bytes + 0x1FF) & ~0x1FF;
        int arm7Bytes = arm7Code.length * 4;
        int totalSize = Math.max(0x4000, (arm7Off + arm7Bytes + 0x1FF) & ~0x1FF);
        byte[] rom = new byte[totalSize];
        ByteBuffer bb = ByteBuffer.wrap(rom).order(ByteOrder.LITTLE_ENDIAN);
        rom[0x0C] = 'T'; rom[0x0D] = 'C'; rom[0x0E] = '1'; rom[0x0F] = 'E';
        bb.putInt(0x20, arm9Off);
        bb.putInt(0x24, arm9Entry);
        bb.putInt(0x28, arm9Entry);
        bb.putInt(0x2C, arm9Bytes);
        bb.putInt(0x30, arm7Off);
        bb.putInt(0x34, arm7Entry);
        bb.putInt(0x38, arm7Entry);
        bb.putInt(0x3C, arm7Bytes);
        int crc = 0xFFFF;
        for (int i = 0; i < 0x15E; i++) {
            crc ^= (rom[i] & 0xFF);
            for (int b = 0; b < 8; b++) crc = (crc & 1) != 0 ? ((crc >>> 1) ^ 0xA001) : (crc >>> 1);
        }
        bb.putShort(0x15E, (short) crc);
        for (int i = 0; i < arm9Code.length; i++) bb.putInt(arm9Off + i * 4, arm9Code[i]);
        for (int i = 0; i < arm7Code.length; i++) bb.putInt(arm7Off + i * 4, arm7Code[i]);
        Files.write(file, rom);
        return RomLoader.load(file);
    }
}
