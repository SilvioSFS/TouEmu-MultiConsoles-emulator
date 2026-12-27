package org.example.touemu.ui;

import org.example.touemu.core.CodePageInvalidator;
import org.example.touemu.core.CoreThreadPolicy;
import org.example.touemu.core.JitStats;
import org.example.touemu.gamecube.GameCubeDsp;
import org.example.touemu.gamecube.GameCubeDvd;
import org.example.touemu.gamecube.GameCubeMemory;
import org.example.touemu.gamecube.GameCubeMemoryCard;
import org.example.touemu.gamecube.GekkoCpu;
import org.example.touemu.n3ds.Arm11Cpu;
import org.example.touemu.n3ds.N3dsMemory;
import org.example.touemu.ui.gl.GlCommandQueue;
import org.example.touemu.ui.gl.GlContext;
import org.example.touemu.ui.gl.GlPersistentRingBuffer;
import org.junit.jupiter.api.Test;
import org.lwjgl.opengl.GL15;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Automated verification for Marco 5 (CPU e threads em 4 núcleos) + N64/DS ring-alignment regression:
 * <ul>
 *   <li>Lock-free SPSC {@link GlCommandQueue} and live Dual-Core {@link GlContext#submitAsync} FIFO ordering;</li>
 *   <li>{@link GlPersistentRingBuffer} exact stride alignment across all 3 regions (48 B N64, 40 B DS/3DS, 36 B GC);</li>
 *   <li>{@link CodePageInvalidator} L1 bitset &amp; cutscene overlay invalidation suppression;</li>
 *   <li>Differential Interpreter vs. JIT (block linking + idle skipping + cache hit-rate metrics) on
 *       PowerPC Gekko and ARM11;</li>
 *   <li>{@link CoreThreadPolicy} 4-core thread budgeting and priority enforcement.</li>
 * </ul>
 */
class Marco5CpuThreadsTest {

    @Test
    void codePageInvalidatorBitsetAndOverlaySuppressionWork() {
        byte[] ram = new byte[64 * 1024];
        for (int i = 0; i < ram.length; i++) ram[i] = (byte) (i * 13 + 5);

        CodePageInvalidator inv = new CodePageInvalidator(ram.length);
        int g0 = inv.globalVersion();
        int v3 = inv.markCodePage(3, ram);
        assertTrue(inv.pageHasCode(3));
        assertFalse(inv.pageHasCode(4));
        assertTrue(inv.isValid(3, 3, v3, v3, g0));

        // Identical cutscene overlay DMA reload over page 3 MUST suppress false invalidation
        inv.onOverlayWriteRange(ram, 0x2000, 0x4000);
        assertTrue(inv.isValid(3, 3, v3, v3, g0), "Unchanged overlay page must NOT invalidate compiled JIT blocks");
        assertEquals(1, inv.suppressedOverlayInvalidations());
        assertEquals(0, inv.invalidationCount());

        // Modifying 1 byte inside page 3 and notifying overlay DMA MUST invalidate immediately
        ram[0x3123] ^= 0x5A;
        inv.onOverlayWriteRange(ram, 0x2000, 0x4000);
        assertFalse(inv.isValid(3, 3, v3, v3, g0), "Changed overlay page MUST invalidate immediately");
        assertEquals(1, inv.invalidationCount());
        assertFalse(inv.pageHasCode(3));
    }

    @Test
    void lockFreeGlCommandQueuePreservesStrictFifoOrderAcrossThreads() throws Exception {
        GlCommandQueue queue = new GlCommandQueue(64);
        AtomicInteger nextExpected = new AtomicInteger(0);
        AtomicInteger outOfOrder = new AtomicInteger(0);
        int total = 2000;

        Thread consumer = new Thread(() -> {
            int done = 0;
            while (done < total) {
                Runnable r = queue.poll();
                if (r != null) {
                    r.run();
                    done++;
                } else {
                    Thread.onSpinWait();
                }
            }
        }, "Test-SPSC-Consumer");
        consumer.start();

        for (int i = 0; i < total; i++) {
            final int id = i;
            assertTrue(queue.offerWithBackpressure(() -> {
                if (nextExpected.getAndIncrement() != id) {
                    outOfOrder.incrementAndGet();
                }
            }, consumer));
        }
        consumer.join(5000);
        assertFalse(consumer.isAlive(), "Consumer must drain all SPSC commands");
        assertEquals(total, nextExpected.get());
        assertEquals(0, outOfOrder.get(), "Lock-free SPSC queue must preserve strict FIFO order");
    }

    @Test
    void gekkoJitBlockLinkingAndIdleSkipMatchInterpreterDifferentially() {
        int base = 0x8000_3000;
        // Program:
        //   r3 = 0, r4 = 400 (exceeds COMPILE_THRESHOLD), r5 = 0x80010000
        // loop (0x0C):
        //   addi r3, r3, 3
        //   add  r3, r3, r4
        //   addi r4, r4, -1
        //   cmpwi r4, 0
        //   bne loop
        //   stw r3, 0(r5)
        // idle (0x24):
        //   b .  (0x48000000 -> idle loop waiting for IRQ/DEC)
        int[] code = {
                0x3860_0000, // 00: li r3, 0
                0x3880_0190, // 04: li r4, 400
                0x3CA0_8001, // 08: lis r5, 0x8001
                0x3863_0003, // 0C: addi r3, r3, 3
                0x7C63_2214, // 10: add r3, r3, r4
                0x3884_FFFF, // 14: addi r4, r4, -1
                0x2C04_0000, // 18: cmpwi r4, 0
                0x4082_FFF0, // 1C: bne -16 -> 0x0C
                0x9065_0000, // 20: stw r3, 0(r5)
                0x4800_0000  // 24: b .
        };

        GameCubeMemory memInterp = new GameCubeMemory(new GameCubeDsp(), new GameCubeDvd(null, null), new GameCubeMemoryCard());
        GameCubeMemory memJit = new GameCubeMemory(new GameCubeDsp(), new GameCubeDvd(null, null), new GameCubeMemoryCard());
        for (int i = 0; i < code.length; i++) {
            memInterp.write32(base + i * 4, code[i]);
            memJit.write32(base + i * 4, code[i]);
        }

        GekkoCpu cpuInterp = new GekkoCpu(memInterp);
        cpuInterp.reset(base, false);
        cpuInterp.setBlockCacheEnabled(false);

        GekkoCpu cpuJit = new GekkoCpu(memJit);
        cpuJit.reset(base, false);
        cpuJit.setBlockCacheEnabled(true);
        cpuJit.setJitEnabled(true);

        cpuInterp.runSlice(4000);
        cpuJit.runSlice(4000);

        assertEquals(cpuInterp.pc(), cpuJit.pc(), "PC must match interpreter");
        assertEquals(memInterp.read32(0x8001_0000), memJit.read32(0x8001_0000), "MEM1 result must match interpreter");
        assertEquals(cpuInterp.stateHash(), cpuJit.stateHash(), "Full Gekko CPU state must match interpreter");

        JitStats.Snapshot stats = cpuJit.jitStats();
        assertTrue(stats.hitRatePercent() >= 90.0, "Gekko JIT cache hit rate should exceed 90%: " + stats.formatSummary());
        assertTrue(stats.linkedJumps() >= 300, "Gekko JIT block linking must trigger across hot loop: " + stats.formatSummary());
        assertTrue(stats.idleSkips() >= 1, "Gekko CPU must detect and skip idle wait loop: " + stats.formatSummary());
        assertTrue(stats.idleCyclesSaved() > 500, "Gekko idle skip must save cycles: " + stats.formatSummary());
    }

    @Test
    void arm11JitBlockLinkingAndIdleSkipMatchInterpreterDifferentially() {
        int base = 0x0010_0000;
        // ARMv6K program:
        //   r0 = 0
        //   r1 = 350
        // loop (0x08):
        //   add r0, r0, r1
        //   subs r1, r1, #1
        //   bne loop (-16 -> imm24 = 0xFFFFFC -> 0x1AFFFFFC)
        //   b . (0xEAFFFFFE -> idle loop)
        int[] code = {
                0xE3A0_0000, // 00: mov r0, #0
                0xE3A0_1F57, // 04: mov r1, #348 (0x57 << 2 = 348)
                0xE080_0001, // 08: add r0, r0, r1
                0xE251_1001, // 0C: subs r1, r1, #1
                0x1AFF_FFFC, // 10: bne 0x08 (pc+8 = 0x18; 0x08-0x18 = -16 = -4 words -> 0xFFFFFC)
                0xEAFF_FFFE  // 14: b .
        };

        N3dsMemory memInterp = new N3dsMemory();
        N3dsMemory memJit = new N3dsMemory();
        for (int i = 0; i < code.length; i++) {
            memInterp.write32(base + i * 4, code[i]);
            memJit.write32(base + i * 4, code[i]);
        }

        Arm11Cpu cpuInterp = new Arm11Cpu(0, memInterp, (c, s) -> {});
        cpuInterp.reset(base, 0x1000_0000, 0x1FF0_0000, false);
        cpuInterp.setBlockCacheEnabled(false);

        Arm11Cpu cpuJit = new Arm11Cpu(0, memJit, (c, s) -> {});
        cpuJit.reset(base, 0x1000_0000, 0x1FF0_0000, false);
        cpuJit.setBlockCacheEnabled(true);
        cpuJit.setJitEnabled(true);

        cpuInterp.runSlice(2500);
        cpuJit.runSlice(2500);

        assertEquals(cpuInterp.reg(0), cpuJit.reg(0), "ARM11 r0 sum must match interpreter");
        assertEquals(cpuInterp.reg(1), cpuJit.reg(1), "ARM11 r1 counter must match interpreter");
        assertEquals(cpuInterp.pc(), cpuJit.pc(), "ARM11 PC must match interpreter");

        JitStats.Snapshot stats = cpuJit.jitStats();
        assertTrue(stats.hitRatePercent() >= 90.0, "ARM11 JIT cache hit rate should exceed 90%: " + stats.formatSummary());
        assertTrue(stats.linkedJumps() >= 250, "ARM11 JIT block linking must trigger: " + stats.formatSummary());
        assertTrue(stats.idleSkips() >= 1, "ARM11 CPU must detect and skip idle wait loop: " + stats.formatSummary());
    }

    @Test
    void coreThreadPolicyEnforces4CoreBudget() {
        assertTrue(CoreThreadPolicy.availableCores() >= 1);
        int bg = CoreThreadPolicy.maxBackgroundWorkers();
        assertTrue(bg >= 1 && bg <= 2, "Background workers must stay within 1..2");
        if (CoreThreadPolicy.availableCores() <= 4) {
            assertEquals(1, bg, "On <= 4 cores, background workers must be capped at 1");
        }
        Thread t = new Thread(() -> {});
        CoreThreadPolicy.applyBackgroundPriority(t);
        assertTrue(t.getPriority() < Thread.NORM_PRIORITY);
    }

    @Test
    void liveOpenGlDualCoreFifoAndPersistentRingStrideAlignmentAcrossAllRegions() {
        GlContext ctx = GlContext.tryCreate();
        if (ctx == null) return;
        try {
            // 1. Verify strict FIFO order across async GPU commands + sync barrier
            AtomicInteger seq = new AtomicInteger(0);
            AtomicInteger errors = new AtomicInteger(0);
            for (int i = 0; i < 64; i++) {
                final int expected = i;
                ctx.submitAsync(() -> {
                    if (seq.getAndIncrement() != expected) {
                        errors.incrementAndGet();
                    }
                });
            }
            ctx.runSync(() -> {
                if (seq.get() != 64) errors.incrementAndGet();
            });
            assertEquals(0, errors.get(), "Dual-core GPU submitAsync + runSync must be strictly FIFO");

            // 2. Regression test for Zelda (48B stride) & Metroid (40B stride) flicker:
            //    verify GlPersistentRingBuffer offsets remain EXACT multiples of stride across all 3 regions!
            int[] strides = { 48, 40, 36 };
            ctx.runSync(() -> {
                for (int stride : strides) {
                    try (GlPersistentRingBuffer ring = new GlPersistentRingBuffer(GL15.GL_ARRAY_BUFFER, 32768)) {
                        int floatsPerWrite = (stride / 4) * 64;
                        float[] dummy = new float[floatsPerWrite];
                        // Write enough batches to rotate through Region 0 -> Region 1 -> Region 2 -> Region 0
                        for (int k = 0; k < 40; k++) {
                            int byteOffset = ring.writeFloats(dummy, floatsPerWrite, stride);
                            assertEquals(0, byteOffset % stride,
                                    "Persistent ring byteOffset=" + byteOffset + " MUST be exact multiple of stride=" + stride);
                        }
                    }
                }
            });
        } finally {
            ctx.close();
        }
    }
}
