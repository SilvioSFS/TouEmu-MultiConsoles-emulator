// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.DeveloperDiagnostics;
import org.emu.core.Input;
import org.emu.core.RomImage;
import org.emu.core.RomLoader;
import org.emu.n3ds.N3dsConsole;
import org.emu.n3ds.N3dsInput;
import org.emu.n3ds.N3dsKernelHle;
import org.emu.n3ds.N3dsMemory;
import org.emu.n3ds.Pica200Gpu;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Marco 3 tests: Nintendo 3DS GSP shared-memory interrupt relay queue (per-thread base + idx*0x40,
 * exact 3dbrew IRQ IDs 0..6, 52-entry capacity, overflow/missed flags, LDREX/STREX consumption),
 * TriggerCmdReqQueue &amp; GSP IPC commands, HID pad event signaling &amp; consistent ring index,
 * and 3DS diagnostic report GSP queue telemetry.
 */
final class Marco3N3dsGspHidTest {

    private static RomImage build3dsx(Path temp, int... armCodeWords) throws IOException {
        int codeLen = Math.max(0x40, armCodeWords.length * 4);
        byte[] rom = new byte[0x38 + codeLen];
        ByteBuffer hdr = ByteBuffer.wrap(rom).order(ByteOrder.LITTLE_ENDIAN);
        rom[0] = '3';
        rom[1] = 'D';
        rom[2] = 'S';
        rom[3] = 'X';
        hdr.putShort(0x04, (short) 0x20); // headerSize
        hdr.putShort(0x06, (short) 0x08); // relocHdrSize (3 * 0x08 = 0x18 -> code starts at 0x38)
        hdr.putInt(0x10, codeLen);        // codeSegSize
        for (int i = 0; i < armCodeWords.length; i++) {
            hdr.putInt(0x38 + i * 4, armCodeWords[i]);
        }
        Path romFile = temp.resolve("marco3_gsp_test.3dsx");
        Files.write(romFile, rom);
        return RomLoader.load(romFile);
    }

    private static int openService(N3dsConsole n3ds, int srvHandle, String serviceName) {
        int cmdBuf = N3dsMemory.TLS_BASE + 0x80;
        byte[] name = serviceName.getBytes(StandardCharsets.US_ASCII);
        n3ds.memory().write32(cmdBuf + 0, 0x0005_00C0);
        n3ds.memory().zeroRange(cmdBuf + 4, 8);
        n3ds.memory().writeBytes(cmdBuf + 4, name, 0, Math.min(8, name.length));
        n3ds.memory().write32(cmdBuf + 12, name.length);
        n3ds.arm11(0).setReg(0, srvHandle);
        n3ds.kernel().handleSvc(n3ds.arm11(0), 0x32);
        assertEquals(0, n3ds.memory().read32(cmdBuf + 4), "GetServiceHandle(" + serviceName + ") must succeed");
        return n3ds.memory().read32(cmdBuf + 12);
    }

    private static int connectSrv(N3dsConsole n3ds) {
        int nameAddr = 0x0800_0100;
        n3ds.memory().mapRange(nameAddr, 0x1000);
        byte[] srv = "srv:\0".getBytes(StandardCharsets.US_ASCII);
        n3ds.memory().writeBytes(nameAddr, srv, 0, srv.length);
        n3ds.arm11(0).setReg(1, nameAddr);
        n3ds.kernel().handleSvc(n3ds.arm11(0), 0x2D);
        return n3ds.arm11(0).reg(1);
    }

    private static int createEvent(N3dsConsole n3ds, int resetType) {
        n3ds.arm11(0).setReg(1, resetType);
        n3ds.kernel().handleSvc(n3ds.arm11(0), 0x17);
        return n3ds.arm11(0).reg(1);
    }

    private static int registerGspRelay(N3dsConsole n3ds, int gspHandle, int flags, int evHandle) {
        int cmdBuf = N3dsMemory.TLS_BASE + 0x80;
        n3ds.memory().write32(cmdBuf + 0, 0x0013_0042);
        n3ds.memory().write32(cmdBuf + 4, flags);
        n3ds.memory().write32(cmdBuf + 8, 0);
        n3ds.memory().write32(cmdBuf + 12, evHandle);
        n3ds.arm11(0).setReg(0, gspHandle);
        n3ds.kernel().handleSvc(n3ds.arm11(0), 0x32);
        assertEquals(0, n3ds.memory().read32(cmdBuf + 4), "RegisterInterruptRelayQueue must succeed");
        return n3ds.memory().read32(cmdBuf + 8);
    }

    @Test
    void gspRegisterPerThreadQueueOffsetsAndInterruptIdsMatch3dbrew(@TempDir Path temp) throws IOException {
        RomImage rom = build3dsx(temp, 0xEAFF_FFFE); // b .
        try (N3dsConsole n3ds = new N3dsConsole(rom, temp)) {
            N3dsMemory mem = n3ds.memory();
            int srv = connectSrv(n3ds);
            int gsp0 = openService(n3ds, srv, "gsp::Gpu");
            int gsp1 = openService(n3ds, srv, "gsp::Gpu");
            int ev0 = createEvent(n3ds, 1); // STICKY
            int ev1 = createEvent(n3ds, 1);

            int tid0 = registerGspRelay(n3ds, gsp0, 0, ev0);
            int tid1 = registerGspRelay(n3ds, gsp1, 0, ev1);
            assertEquals(0, tid0, "First GSP registration must assign thread index 0");
            assertEquals(1, tid1, "Second GSP registration must assign thread index 1");

            // Queue 6 GX commands on thread 1 (base + 0x800 + 1*0x200 = +0xA00):
            // 0: MemoryFill (both buf0 & buf1 -> PSC0=0, PSC1=1)
            // 1: DisplayTransfer (-> PPF=4)
            // 2: TextureCopy (-> PPF=4, verifying duplicates are preserved in order!)
            // 3: SubmitCmdList (-> P3D=5)
            // 4: RequestDma (-> DMA=6)
            // 5: FlushCacheRegions (-> no IRQ)
            int base = n3ds.kernel().gspSharedAddr();
            int cmdQ = base + 0x800 + tid1 * 0x200;
            mem.mapRange(0x1800_0000, 0x10000);
            // Set non-zero status/processing bits in bytes 2 & 3 to verify TriggerCmdReqQueue clears them
            mem.write32(cmdQ, (6 << 8) | (0x01 << 16) | (0x01 << 24));
            mem.write32(cmdQ + 4, 0xDEAD_BEEF);

            // Slot 0: MemoryFill (PSC0 + PSC1)
            int c0 = cmdQ + 0x20;
            mem.write32(c0 + 0, 0x02);
            mem.write32(c0 + 4, 0x1800_0000);
            mem.write32(c0 + 8, 0x1234_5678);
            mem.write32(c0 + 12, 0x1800_0010);
            mem.write32(c0 + 16, 0x1800_0100);
            mem.write32(c0 + 20, 0xAABB_CCDD);
            mem.write32(c0 + 24, 0x1800_0110);
            mem.write32(c0 + 28, (0x0200 << 16) | 0x0200);

            // Slot 1: DisplayTransfer (PPF = 4)
            int c1 = cmdQ + 0x40;
            mem.write32(c1 + 0, 0x03);
            mem.write32(c1 + 4, 0x1800_0000);
            mem.write32(c1 + 8, 0x1800_2000);
            mem.write32(c1 + 12, (4 << 16) | 4);
            mem.write32(c1 + 16, (4 << 16) | 4);
            mem.write32(c1 + 20, 0);

            // Slot 2: TextureCopy (PPF = 4)
            int c2 = cmdQ + 0x60;
            mem.write32(c2 + 0, 0x04);
            mem.write32(c2 + 4, 0x1800_0000);
            mem.write32(c2 + 8, 0x1800_3000);
            mem.write32(c2 + 12, 16);

            // Slot 3: SubmitCmdList (P3D = 5)
            int c3 = cmdQ + 0x80;
            mem.write32(c3 + 0, 0x01);
            mem.write32(c3 + 4, 0x1800_4000);
            mem.write32(c3 + 8, 8);

            // Slot 4: RequestDma (DMA = 6)
            int c4 = cmdQ + 0xA0;
            mem.write32(c4 + 0, 0x00);
            mem.write32(c4 + 4, 0x1800_0000);
            mem.write32(c4 + 8, 0x1800_5000);
            mem.write32(c4 + 12, 16);

            // Slot 5: FlushCacheRegions (0x05 -> no IRQ)
            int c5 = cmdQ + 0xC0;
            mem.write32(c5 + 0, 0x05);
            mem.write32(c5 + 4, 0x1800_0000);
            mem.write32(c5 + 8, 64);

            int cmdBuf = N3dsMemory.TLS_BASE + 0x80;
            mem.write32(cmdBuf + 0, 0x000C_0000); // TriggerCmdReqQueue
            n3ds.arm11(0).setReg(0, gsp1);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x32);
            assertEquals(0, mem.read32(cmdBuf + 4), "TriggerCmdReqQueue must succeed");

            // Verify command queue header was cleared cleanly (index=6, count=0, status=0, flags=0, err=0)
            int postCmdHdr = mem.read32(cmdQ);
            assertEquals(6, postCmdHdr & 0xFF, "Command index must advance by 6");
            assertEquals(0, (postCmdHdr >>> 8) & 0xFF, "Command count must be cleared to 0");
            assertEquals(0, (postCmdHdr >>> 16) & 0xFFFF, "Status and processing/halt flags must be cleared");
            assertEquals(0, mem.read32(cmdQ + 4), "Error word must be cleared");
            assertEquals(0x1234_5678, mem.read32(0x1800_5000), "RequestDma must copy filled buffer");

            // Verify Thread 1 IRQ queue at base + 0x40 received exact 3dbrew IDs in FIFO order: [0,1,4,4,5,6]
            int q0 = base + tid0 * 0x40;
            int q1 = base + tid1 * 0x40;
            assertEquals(0, mem.read8(q0 + 1), "Thread 0 must NOT receive Thread 1 non-PDC GPU interrupts");
            assertEquals(6, mem.read8(q1 + 1), "Thread 1 must receive all 6 GPU interrupts (including duplicate PPF)");
            int[] expected = {
                    Pica200Gpu.GSP_IRQ_PSC0,
                    Pica200Gpu.GSP_IRQ_PSC1,
                    Pica200Gpu.GSP_IRQ_PPF,
                    Pica200Gpu.GSP_IRQ_PPF,
                    Pica200Gpu.GSP_IRQ_P3D,
                    Pica200Gpu.GSP_IRQ_DMA
            };
            for (int i = 0; i < expected.length; i++) {
                assertEquals(expected[i], mem.read8(q1 + 0x0C + i), "IRQ order mismatch at slot " + i);
            }

            // VBlank (PDC0 + PDC1) must broadcast to BOTH Thread 0 (+0x00) and Thread 1 (+0x40)
            n3ds.kernel().signalVBlank(n3ds.input());
            assertEquals(2, mem.read8(q0 + 1), "Thread 0 must receive PDC0 + PDC1 on VBlank");
            assertEquals(Pica200Gpu.GSP_IRQ_PDC0, mem.read8(q0 + 0x0C));
            assertEquals(Pica200Gpu.GSP_IRQ_PDC1, mem.read8(q0 + 0x0D));
            assertEquals(8, mem.read8(q1 + 1), "Thread 1 must append PDC0 + PDC1 after the 6 GPU IRQs");
            assertEquals(Pica200Gpu.GSP_IRQ_PDC0, mem.read8(q1 + 0x0C + 6));
            assertEquals(Pica200Gpu.GSP_IRQ_PDC1, mem.read8(q1 + 0x0C + 7));

            // Unregister Thread 1 (0x0014) and verify slot 1 is freed and reused on re-register
            mem.write32(cmdBuf + 0, 0x0014_0000);
            n3ds.arm11(0).setReg(0, gsp1);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x32);
            assertEquals(0, mem.read32(cmdBuf + 4));
            assertEquals(1, registerGspRelay(n3ds, gsp1, 0, ev1), "Freed thread slot 1 must be reusable");
        }
    }

    @Test
    void gspQueueOverflowMarksMissedFlagsAndSkipPdcHonored(@TempDir Path temp) throws IOException {
        RomImage rom = build3dsx(temp, 0xEAFF_FFFE);
        try (N3dsConsole n3ds = new N3dsConsole(rom, temp)) {
            N3dsMemory mem = n3ds.memory();
            int srv = connectSrv(n3ds);
            int gsp = openService(n3ds, srv, "gsp::Gpu");
            int ev = createEvent(n3ds, 0);
            int tid = registerGspRelay(n3ds, gsp, 0, ev);
            int q = n3ds.kernel().gspSharedAddr() + tid * 0x40;

            // Fill 32 entries (0x20) with P3D -> then PDC0 & PDC1 must increment missed_pdc0/1 without dropping P3D room
            for (int i = 0; i < N3dsKernelHle.GSP_IRQ_PDC_MAX_COUNT; i++) {
                n3ds.kernel().pushGspInterrupt(Pica200Gpu.GSP_IRQ_P3D);
            }
            assertEquals(0x20, mem.read8(q + 1));
            n3ds.kernel().pushGspInterrupt(Pica200Gpu.GSP_IRQ_PDC0);
            n3ds.kernel().pushGspInterrupt(Pica200Gpu.GSP_IRQ_PDC1);
            assertEquals(0x20, mem.read8(q + 1), "PDC must not enqueue past 0x20 cap");
            assertEquals(1, mem.read32(q + 4), "missed_pdc0 (+0x04) must be incremented");
            assertEquals(1, mem.read32(q + 8), "missed_pdc1 (+0x08) must be incremented");

            // Fill remaining 20 entries up to 52 (0x34), then overflow by 3 more -> byte +0x02 error flag must be 1
            for (int i = 0; i < 23; i++) {
                n3ds.kernel().pushGspInterrupt(Pica200Gpu.GSP_IRQ_PPF);
            }
            assertEquals(0x34, mem.read8(q + 1), "Queue count must clamp at 52 (0x34)");
            assertEquals(1, mem.read8(q + 2), "Missed other interrupts flag (+0x02) must be set to 1");
            DeveloperDiagnostics.GspQueueStatus st = n3ds.kernel().gspQueueStatus();
            assertEquals(3L, st.missedOther());
            assertEquals(1L, st.missedPdc0());
            assertEquals(1L, st.missedPdc1());

            // Verify flags.bit0 = 1 (skip PDC) suppresses PDC0/PDC1 delivery cleanly
            mem.write32(q, 1 << 24); // idx=0, cnt=0, err=0, flags=0x01
            mem.write32(q + 4, 0);
            mem.write32(q + 8, 0);
            n3ds.kernel().pushGspInterrupt(Pica200Gpu.GSP_IRQ_PDC0);
            n3ds.kernel().pushGspInterrupt(Pica200Gpu.GSP_IRQ_PDC1);
            assertEquals(0, mem.read8(q + 1), "flags.bit0=1 must skip PDC interrupts");
            assertEquals(0, mem.read32(q + 4));
            assertEquals(0, mem.read32(q + 8));
        }
    }

    @Test
    void gspArm11LdrexStrexConsumptionIsTrackedAccuratelyInDiagnostics(@TempDir Path temp) throws IOException {
        // ARM11 routine matching libctru / nn::gx atomic GSP queue drain using LDREX/STREX:
        // r4 = GSP_SHARED_MEM (0x10002000)
        // r5 = count of popped IRQs
        // loop:
        //   0x00: ldr r4, [pc, #0x40]    ; r4 = 0x10002000
        //   0x04: mov r5, #0
        //   retry (0x08):
        //   0x08: ldrex r0, [r4]         ; load [idx | (cnt<<8) | (err<<16) | (flags<<24)]
        //   0x0C: ubfx/lsr+and: mov r1, r0, lsr #8
        //   0x10: and r1, r1, #0xFF      ; r1 = cnt
        //   0x14: cmp r1, #0
        //   0x18: beq done (0x44)
        //   0x1C: and r2, r0, #0xFF      ; r2 = idx
        //   0x20: add r2, r2, r1         ; newIdx = idx + cnt
        //   0x24: cmp r2, #52
        //   0x28: subge r2, r2, #52      ; wrap mod 52
        //   0x2C: bic r3, r0, #0xFF00    ; clear count to 0
        //   0x30: bic r3, r3, #0x00FF    ; clear old idx
        //   0x34: orr r3, r3, r2         ; insert newIdx
        //   0x38: strex r6, r3, [r4]     ; atomic store!
        //   0x3C: cmp r6, #0
        //   0x40: bne retry (0x08)
        //   0x44: add r5, r5, r1         ; record drained count
        //   0x48: b done (0x48)          ; park
        //   0x4C: .word 0x10002000
        RomImage rom = build3dsx(temp,
                0xE59F_4044, // 0x00: ldr r4, [pc, #0x44] -> 0x4C
                0xE3A0_5000, // 0x04: mov r5, #0
                0xE194_0F9F, // 0x08: ldrex r0, [r4]
                0xE1A0_1420, // 0x0C: mov r1, r0, lsr #8
                0xE201_10FF, // 0x10: and r1, r1, #0xFF
                0xE351_0000, // 0x14: cmp r1, #0
                0x0A00_000A, // 0x18: beq +0x28 (0x48)
                0xE200_20FF, // 0x1C: and r2, r0, #0xFF
                0xE082_2001, // 0x20: add r2, r2, r1
                0xE352_0034, // 0x24: cmp r2, #52
                0xA242_2034, // 0x28: subge r2, r2, #52
                0xE3C0_3CFF, // 0x2C: bic r3, r0, #0xFF00
                0xE3C3_30FF, // 0x30: bic r3, r3, #0x00FF
                0xE183_3002, // 0x34: orr r3, r3, r2
                0xE184_6F93, // 0x38: strex r6, r3, [r4]
                0xE356_0000, // 0x3C: cmp r6, #0
                0x1AFF_FFF0, // 0x40: bne 0x08
                0xE085_5001, // 0x44: add r5, r5, r1
                0xEAFF_FFFE, // 0x48: b .
                N3dsMemory.GSP_SHARED_MEM // 0x4C
        );
        try (N3dsConsole n3ds = new N3dsConsole(rom, temp)) {
            n3ds.setDeveloperDiagnosticsEnabled(true);
            int srv = connectSrv(n3ds);
            int gsp = openService(n3ds, srv, "gsp::Gpu");
            int ev = createEvent(n3ds, 1);
            assertEquals(0, registerGspRelay(n3ds, gsp, 0, ev));

            // Push all 7 GSP IRQ types!
            for (int id = 0; id < 7; id++) {
                n3ds.kernel().pushGspInterrupt(id);
            }
            assertEquals(7, n3ds.memory().read8(N3dsMemory.GSP_SHARED_MEM + 1));

            // Run ARM11 Core 0 to execute the LDREX/STREX drain loop
            n3ds.arm11(0).runSlice(256, true);
            assertEquals(7, n3ds.arm11(0).reg(5), "ARM11 LDREX/STREX loop must pop all 7 interrupts");
            assertEquals(7, n3ds.memory().read8(N3dsMemory.GSP_SHARED_MEM + 0), "Queue index must advance to 7");
            assertEquals(0, n3ds.memory().read8(N3dsMemory.GSP_SHARED_MEM + 1), "Queue count must drop to 0");

            // Verify diagnostic telemetry accurately reports all 7 IRQ types as consumed by the game
            DeveloperDiagnostics.GspQueueStatus qs = n3ds.kernel().gspQueueStatus();
            assertEquals(7L, qs.totalConsumedByGame());
            assertEquals(7, qs.irqQueueIndex());
            assertEquals(0, qs.irqQueueCount());
            for (int id = 0; id < 7; id++) {
                assertEquals(1L, qs.consumedByIrq()[id], "IRQ " + id + " must show 1 consumed");
            }

            List<DeveloperDiagnostics.InterruptCounter> counters = n3ds.kernel().interruptCounters();
            for (int id = 0; id < 7; id++) {
                assertEquals(1L, counters.get(id).generated(), "IRQ " + id + " generated");
                assertEquals(1L, counters.get(id).serviced(), "IRQ " + id + " serviced");
                assertFalse(counters.get(id).pendingNow(), "IRQ " + id + " must not be pending after drain");
            }

            String report = FrameDumpExporter.buildDiagnosticReport(
                    n3ds, n3ds, DeveloperDiagnostics.HostInputTrace.NONE);
            assertTrue(report.contains("Estado da fila GSP (3DS):"), "Report must include 3DS GSP queue state");
            assertTrue(report.contains("índice=7 | total=0/52"), "Report must show queue index and total");
            assertTrue(report.contains("Interrupções GSP lidas pelo jogo: 7 (PSC0=1, PSC1=1, PDC0=1, PDC1=1, PPF=1, P3D=1, DMA=1)"),
                    "Report must show exact per-IRQ consumed counts:\n" + report);
            assertTrue(report.contains("Fila de comandos GX"), "Report must show GX command queue header");
        }
    }

    @Test
    void gspIpcCommandsSetBufferSwapForceBlackFlushAndWriteHWRegsWithMask(@TempDir Path temp) throws IOException {
        RomImage rom = build3dsx(temp, 0xEAFF_FFFE);
        try (N3dsConsole n3ds = new N3dsConsole(rom, temp)) {
            N3dsMemory mem = n3ds.memory();
            int srv = connectSrv(n3ds);
            int gsp = openService(n3ds, srv, "gsp::Gpu");
            int cmdBuf = N3dsMemory.TLS_BASE + 0x80;

            // Paint a bright white top framebuffer at 0x14100000 (BGR8, stride 240*3)
            int fbAddr = 0x1410_0000;
            mem.mapRange(fbAddr, 400 * 240 * 3);
            for (int i = 0; i < 400 * 240 * 3; i++) mem.write8(fbAddr + i, 0xFF);

            // SetBufferSwap (0x0005)
            mem.write32(cmdBuf + 0, 0x0005_0200);
            mem.write32(cmdBuf + 4, 0); // Top screen
            mem.write32(cmdBuf + 8, 0);
            mem.write32(cmdBuf + 12, fbAddr);
            mem.write32(cmdBuf + 16, fbAddr);
            mem.write32(cmdBuf + 20, 240 * 3);
            mem.write32(cmdBuf + 24, 1); // BGR8
            n3ds.arm11(0).setReg(0, gsp);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x32);
            assertEquals(0, mem.read32(cmdBuf + 4));
            assertEquals(fbAddr, n3ds.kernel().topFbAddr());

            // FlushDataCache (0x0008)
            mem.write32(cmdBuf + 0, 0x0008_0082);
            mem.write32(cmdBuf + 4, fbAddr);
            mem.write32(cmdBuf + 8, 4096);
            n3ds.arm11(0).setReg(0, gsp);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x32);
            assertEquals(0, mem.read32(cmdBuf + 4));

            // WriteHWRegs (0x0001) + WriteHWRegsWithMask (0x0002) + ReadHWRegs (0x0004)
            int dataPtr = 0x0800_1000;
            int maskPtr = 0x0800_1100;
            int outPtr = 0x0800_1200;
            mem.mapRange(dataPtr, 0x1000);
            mem.write32(dataPtr, 0x0000_02D0); // stride = 720
            mem.write32(cmdBuf + 0, 0x0001_0082);
            mem.write32(cmdBuf + 4, 0x400490);
            mem.write32(cmdBuf + 8, 4);
            mem.write32(cmdBuf + 16, dataPtr);
            n3ds.arm11(0).setReg(0, gsp);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x32);
            assertEquals(720, n3ds.kernel().topFbStride());

            // WriteHWRegsWithMask: change only low nibble (0x0F) from 0x02D0 -> 0x02D4
            mem.write32(dataPtr, 0x0000_0004);
            mem.write32(maskPtr, 0x0000_000F);
            mem.write32(cmdBuf + 0, 0x0002_0084);
            mem.write32(cmdBuf + 4, 0x400490);
            mem.write32(cmdBuf + 8, 4);
            mem.write32(cmdBuf + 16, dataPtr);
            mem.write32(cmdBuf + 24, maskPtr);
            n3ds.arm11(0).setReg(0, gsp);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x32);
            assertEquals(0x02D4, n3ds.kernel().topFbStride(), "WriteHWRegsWithMask must preserve unmasked bits");

            mem.write32(cmdBuf + 0, 0x0004_0080);
            mem.write32(cmdBuf + 4, 0x400490);
            mem.write32(cmdBuf + 8, 4);
            mem.write32(cmdBuf + 0x104, outPtr);
            n3ds.arm11(0).setReg(0, gsp);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x32);
            assertEquals(0x02D4, mem.read32(outPtr), "ReadHWRegs must read back updated register");

            // Restore valid stride and verify SetLcdForceBlack (0x0010) blacks out output then restores
            mem.write32(dataPtr, 240 * 3);
            mem.write32(cmdBuf + 0, 0x0001_0082);
            mem.write32(cmdBuf + 4, 0x400490);
            mem.write32(cmdBuf + 8, 4);
            mem.write32(cmdBuf + 16, dataPtr);
            n3ds.arm11(0).setReg(0, gsp);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x32);

            mem.write32(cmdBuf + 0, 0x0010_0040);
            mem.write32(cmdBuf + 4, 1); // force black ON
            n3ds.arm11(0).setReg(0, gsp);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x32);
            assertTrue(n3ds.kernel().isLcdForceBlack());
            n3ds.runFrame();
            int[] px = new int[N3dsConsole.WIDTH * N3dsConsole.HEIGHT];
            n3ds.copyArgbTo(px);
            assertEquals(0xFF00_0000, px[10 * N3dsConsole.WIDTH + 10], "SetLcdForceBlack(1) must present black");

            mem.write32(cmdBuf + 0, 0x0010_0040);
            mem.write32(cmdBuf + 4, 0); // force black OFF
            n3ds.arm11(0).setReg(0, gsp);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x32);
            n3ds.runFrame();
            n3ds.copyArgbTo(px);
            assertEquals(0xFFFF_FFFF, px[10 * N3dsConsole.WIDTH + 10], "SetLcdForceBlack(0) must restore screen");
        }
    }

    @Test
    void hidSignalsPadEventsAndMaintainsConsistentSharedMemoryIndex(@TempDir Path temp) throws IOException {
        RomImage rom = build3dsx(temp, 0xEAFF_FFFE);
        try (N3dsConsole n3ds = new N3dsConsole(rom, temp)) {
            N3dsMemory mem = n3ds.memory();
            int srv = connectSrv(n3ds);
            int hidSvc = openService(n3ds, srv, "hid:USER");
            int cmdBuf = N3dsMemory.TLS_BASE + 0x80;

            // HID:GetIPCHandles (0x000A)
            mem.write32(cmdBuf + 0, 0x000A_0000);
            n3ds.arm11(0).setReg(0, hidSvc);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x32);
            assertEquals(0, mem.read32(cmdBuf + 4));
            int hidMemHandle = mem.read32(cmdBuf + 12);
            int pad0Event = mem.read32(cmdBuf + 16);
            int pad1Event = mem.read32(cmdBuf + 20);

            // Remap HID shared memory to a custom address via svcMapMemoryBlock (0x1F)
            int customHidBase = 0x1001_0000;
            n3ds.arm11(0).setReg(0, hidMemHandle);
            n3ds.arm11(0).setReg(1, customHidBase);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x1F);
            assertEquals(customHidBase, n3ds.kernel().hidSharedAddr());
            assertEquals(customHidBase, mem.hidSharedMemAddress());

            // Initially unsignaled -> WaitSync1 with 0 timeout returns TIMEOUT
            n3ds.arm11(0).setReg(0, pad0Event);
            n3ds.arm11(0).setReg(2, 0);
            n3ds.arm11(0).setReg(3, 0);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x24);
            assertEquals(0x0940_1BFE, n3ds.arm11(0).reg(0), "pad0 event must start unsignaled");

            // Press A -> updateHidIfInputChanged must write entry 0 at customHidBase AND signal pad0 + pad1
            n3ds.kernel().advanceTicks(10_000L);
            n3ds.input().setPressed(Input.Button.A, true);
            n3ds.kernel().updateHidIfInputChanged(n3ds.input());

            assertEquals(0, mem.read32(customHidBase + 0x10), "First write must publish ring index 0");
            assertEquals(10_000L, mem.read64(customHidBase + 0x00), "Index 0 tick must match SystemTick");
            assertEquals(1, mem.read32(customHidBase + 0x28), "Entry 0 pad must contain A=1");
            assertEquals(1, mem.read32(customHidBase + 0x2C), "Entry 0 pressed must contain rising edge A=1");

            // Both pad0 and pad1 events must be signaled, and ONESHOT auto-resets after wait
            n3ds.arm11(0).setReg(0, pad0Event);
            n3ds.arm11(0).setReg(2, 0);
            n3ds.arm11(0).setReg(3, 0);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x24);
            assertEquals(0, n3ds.arm11(0).reg(0), "pad0 event must be signaled on input update");
            assertFalse(n3ds.arm11(0).isSleeping(), "Thread waking from signaled HID event must keep running");

            // Second immediate wait without new update must time out (ONESHOT cleared)
            n3ds.arm11(0).setReg(0, pad0Event);
            n3ds.arm11(0).setReg(2, 0);
            n3ds.arm11(0).setReg(3, 0);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x24);
            assertEquals(0x0940_1BFE, n3ds.arm11(0).reg(0), "ONESHOT pad0 event must auto-reset after wakeup");

            // pad1 must also have been signaled
            n3ds.arm11(0).setReg(0, pad1Event);
            n3ds.arm11(0).setReg(2, 0);
            n3ds.arm11(0).setReg(3, 0);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x24);
            assertEquals(0, n3ds.arm11(0).reg(0), "pad1 event must also be signaled on input update");

            // Advance 8 more updates to verify consistent ring wrap 1..7 -> 0 and monotonic index0Tick / prevIndex0Tick
            for (int step = 1; step <= 8; step++) {
                n3ds.kernel().advanceTicks(5_000L);
                n3ds.kernel().updateHidState(n3ds.input());
                int expectedIdx = step & 7;
                assertEquals(expectedIdx, mem.read32(customHidBase + 0x10), "Pad index mismatch at step " + step);
                assertEquals(expectedIdx, mem.read32(customHidBase + 0xB8), "Touch index mismatch at step " + step);
            }
            assertEquals(50_000L, mem.read64(customHidBase + 0x00), "index0Tick must update when wrapping back to 0");
            assertEquals(10_000L, mem.read64(customHidBase + 0x08), "prevIndex0Tick must preserve previous index 0 tick");
            assertEquals(N3dsInput.decodeHidPadWord(1), N3dsInput.decodeHidPadWord(mem.read32(customHidBase + 0x1C)));
        }
    }
}
