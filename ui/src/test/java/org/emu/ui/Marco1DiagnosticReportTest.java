// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.DeveloperDiagnostics;
import org.emu.core.Input;
import org.emu.core.RomImage;
import org.emu.core.RomLoader;
import org.emu.gamecube.GameCubeConsole;
import org.emu.n3ds.N3dsConsole;
import org.emu.n3ds.N3dsMemory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for MARCO 1 (Stabilization cycle) — Copyable diagnostic report,
 * stall/hang detector with loop memory/MMIO read identification, per-thread PC history
 * and wait objects on 3DS, IRQ generated/serviced counters, SI/HID input tracking,
 * and file export to user data directory.
 */
class Marco1DiagnosticReportTest {
    @TempDir Path temp;

    /** Builds a minimal DOL containing the supplied PowerPC big-endian instructions at 0x80003100. */
    private RomImage buildDol(String name, int... words) throws Exception {
        byte[] dol = new byte[0x200];
        ByteBuffer bb = ByteBuffer.wrap(dol).order(ByteOrder.BIG_ENDIAN);
        bb.putInt(0x00, 0x100);          // text0 file offset
        bb.putInt(0x48, 0x8000_3100);    // text0 load address
        bb.putInt(0x90, 0x100);          // text0 size
        bb.putInt(0xE0, 0x8000_3100);    // entry point
        for (int i = 0; i < words.length; i++) {
            bb.putInt(0x100 + i * 4, words[i]);
        }
        Path dolPath = temp.resolve(name);
        Files.write(dolPath, dol);
        return RomLoader.load(dolPath);
    }

    /** Builds a minimal .3dsx containing the supplied ARM little-endian instructions at 0x00100000. */
    private RomImage build3dsx(String name, int... armWords) throws Exception {
        int codeBytes = Math.max(0x40, armWords.length * 4);
        byte[] rom = new byte[0x38 + codeBytes];
        ByteBuffer bb = ByteBuffer.wrap(rom).order(ByteOrder.LITTLE_ENDIAN);
        rom[0] = '3'; rom[1] = 'D'; rom[2] = 'S'; rom[3] = 'X';
        bb.putShort(0x04, (short) 0x20);
        bb.putShort(0x06, (short) 0x08);
        bb.putInt(0x10, codeBytes);
        for (int i = 0; i < armWords.length; i++) {
            bb.putInt(0x38 + i * 4, armWords[i]);
        }
        Path p = temp.resolve(name);
        Files.write(p, rom);
        return RomLoader.load(p);
    }

    @Test
    void gameCubeDiagnosticReportCapturesPcsHistogramIrqsSiInputTimebaseAndStallReadAddress() throws Exception {
        // PowerPC polling loop at 0x80003100:
        //   0x80003100: lis  r4, 0xCC00       (0x3C80CC00)
        //   0x80003104: ori  r4, r4, 0x6400   (0x60846400) -> r4 = 0xCC006400 (SI base)
        //   loop (0x80003108):
        //   0x80003108: lwz  r5, 0x04(r4)     (0x80A40004) -> read SI_C0INBUFH
        //   0x8000310C: lwz  r6, 0x08(r4)     (0x80C40008) -> read SI_C0INBUFL
        //   0x80003110: lwz  r7, 0x38(r4)     (0x80E40038) -> read SI_SR
        //   0x80003114: b    -12              (0x4BFFFFF4) -> jump back to 0x80003108
        RomImage dol = buildDol("gc_poll_stall.dol",
                0x3C80_CC00,
                0x6084_6400,
                0x80A4_0004,
                0x80C4_0008,
                0x80E4_0038,
                0x4BFF_FFF4);

        try (GameCubeConsole gc = new GameCubeConsole(dol, temp)) {
            // Disabled by default: no stall, no PC samples, no histogram
            assertFalse(gc.isDeveloperDiagnosticsEnabled());
            gc.runFrame();
            assertFalse(gc.diagnosticStallInfo().stalled());
            assertTrue(gc.diagnosticReportSnapshot().instructionHistogram().isEmpty());

            // Enable Developer Mode, enable VI IRQ handler (rfi at 0x80000500), press START + A
            gc.setDeveloperDiagnosticsEnabled(true);
            // Install minimal External Interrupt handler at 0x80000500: ack VI_DI0 & rfi
            gc.memory().write32(0x8000_0500, 0x4C00_0064); // rfi (0x4C000064)
            gc.memory().write32(0xCC00_3004, 1 << 8);      // PI_INTMR |= PI_IRQ_VI
            gc.memory().write16(0xCC00_2030, 0x1001);      // VI_DI0: ENB=1, VCT=1
            gc.cpu().setPc(0x8000_3100);
            gc.port(1).setPressed(Input.Button.START, true);
            gc.port(1).setPressed(Input.Button.A, true);

            // Run ~3.5 seconds of frames (210 frames @ 59.94 Hz) so stall detector triggers
            for (int f = 0; f < 210; f++) {
                // Enable MSR_EE on first frame so VI IRQ is serviced at least once, then clear to let loop run
                if (f == 1) {
                    gc.memory().write16(0xCC00_2030, 0x0000); // stop storm after proving VI IRQ generated
                }
                gc.runFrame();
            }

            DeveloperDiagnostics.ReportSnapshot snap = gc.diagnosticReportSnapshot();
            assertTrue(snap.frameCount() >= 210);
            assertTrue(snap.hasTimeBase());
            assertTrue(snap.timeBase() > 0, "Timebase must advance");

            // Last 30 PCs captured
            assertEquals(1, snap.pcHistories().size());
            assertEquals(DeveloperDiagnostics.PC_HISTORY_SIZE, snap.pcHistories().get(0).lastPcs().length,
                    "Must capture 30 recent PC values");

            // Instruction histogram populated
            assertFalse(snap.instructionHistogram().isEmpty(), "Instruction histogram must be populated");
            assertTrue(snap.instructionHistogram().stream().anyMatch(h -> h.mnemonic().contains("lwz")),
                    "Histogram must contain lwz: " + snap.instructionHistogram());

            // All GameCube IRQ sources present (VI, SI, EXI, DI, AI, DSP, PE_TOKEN, PE_FINISH, CP, DEC)
            List<String> irqNames = snap.interruptCounters().stream()
                    .map(DeveloperDiagnostics.InterruptCounter::source).toList();
            for (String expected : List.of("VI", "SI", "EXI", "DI", "AI", "DSP", "PE_TOKEN", "PE_FINISH", "CP")) {
                assertTrue(irqNames.contains(expected), "Missing IRQ source " + expected + " in " + irqNames);
            }
            var viIrq = snap.interruptCounters().stream().filter(i -> i.source().equals("VI")).findFirst().orElseThrow();
            assertTrue(viIrq.generated() > 0, "VI IRQ must be generated at least once");

            // SI read count and button state seen by the game
            var inState = snap.inputDeviceState();
            assertTrue(inState.gameReadCount() > 0, "Game must have read SI_C0INBUFH/L");
            assertTrue(inState.logicalButtons().contains("START") && inState.logicalButtons().contains("A"),
                    "Logical buttons must show START and A: " + inState.logicalButtons());
            assertTrue(inState.gameSeenState().contains("START") && inState.gameSeenState().contains("A"),
                    "Game-seen SI state must decode START and A: " + inState.gameSeenState());

            // Stall detector must have triggered AND identified SI register reads inside the loop!
            DeveloperDiagnostics.StallInfo stall = snap.stallInfo();
            assertTrue(stall.stalled(), "Stall detector must trigger after >3s in same loop: " + stall);
            assertTrue(stall.loopStartPc() >= 0x8000_3100 && stall.loopEndPc() <= 0x8000_3120,
                    "Stall PC range must match loop: " + String.format("0x%08X..0x%08X", stall.loopStartPc(), stall.loopEndPc()));
            assertTrue(stall.loopReadsSummary().contains("SI_C0INBUFH")
                            || stall.loopReadsSummary().contains("SI_SR"),
                    "Stall detector must identify MMIO register read by loop: " + stall.loopReadsSummary());

            // Format copyable report & save to temp user data dir
            var hostTrace = new DeveloperDiagnostics.HostInputTrace(
                    "Teclas[Enter, Z]", "[START, A]", "[START, A]", true, false, false, "GAMECUBE");
            String report = FrameDumpExporter.buildDiagnosticReport(gc, gc, hostTrace);
            assertTrue(report.contains("[1. AMBIENTE E EXECUÇÃO]"));
            assertTrue(report.contains("[2. DETECTOR DE TRAVAMENTO]"));
            assertTrue(report.contains("TRAVAMENTO DETECTADO"));
            assertTrue(report.contains("[3. ÚLTIMOS 30 VALORES DE PC]"));
            assertTrue(report.contains("[4. HISTOGRAMA DAS INSTRUÇÕES MAIS EXECUTADAS]"));
            assertTrue(report.contains("[5. INTERRUPÇÕES (GERADAS vs. ATENDIDAS)]"));
            assertTrue(report.contains("[6. RASTREADOR DE ENTRADA"));
            assertTrue(report.contains("[7. LEITURAS DE DVD"));
            assertTrue(report.contains("Timebase (TB):"));

            Path saved = FrameDumpExporter.saveDiagnosticReport(temp.resolve("user_diag"), gc, report);
            assertTrue(Files.exists(saved), "Report .txt must be saved to user data dir");
            assertEquals(report, Files.readString(saved, StandardCharsets.UTF_8));
        }
    }

    @Test
    void n3dsDiagnosticReportCapturesPerThreadPcsWaitObjectsServicesHidReadsAndStall() throws Exception {
        // ARM11 loop at 0x00100000:
        //   0x00100000: mov r4, #0x10000000   (0xE3A04201 -> ror(1, 4) = 0x10000000 = HID_SHARED_MEM)
        //   loop (0x00100004):
        //   0x00100004: ldr r5, [r4, #0x1C]   (0xE594501C) -> read HID pad word
        //   0x00100008: b   -12               (0xEAFFFFFD) -> branch back to 0x00100004
        // Worker code at 0x00100020:
        //   0x00100020: mov r2, #0            (0xE3A02000) -> timeoutLo = 0
        //   0x00100024: mvn r3, #0            (0xE3E03000) -> timeoutHi = -1 (infinite)
        //   0x00100028: svc #0x24             (0xEF000024) -> WaitSynchronization1(r0=eventHandle, -1)
        //   0x0010002C: b   -4                (0xEAFFFFFE)
        RomImage rom = build3dsx("n3ds_diag_test.3dsx",
                0xE3A0_4201,
                0xE594_501C,
                0xEAFF_FFFD,
                0xE1A0_0000,
                0xE1A0_0000,
                0xE1A0_0000,
                0xE1A0_0000,
                0xE1A0_0000,
                0xE3A0_2000,
                0xE3E0_3000,
                0xEF00_0024,
                0xEAFF_FFFE);

        try (N3dsConsole n3ds = new N3dsConsole(rom, temp)) {
            n3ds.setDeveloperDiagnosticsEnabled(true);

            // Connect to srv: and request gsp::Gpu so servicesCalled is populated
            int nameAddr = 0x0800_0100;
            byte[] srvBytes = "srv:\0".getBytes(StandardCharsets.US_ASCII);
            for (int i = 0; i < srvBytes.length; i++) n3ds.memory().write8(nameAddr + i, srvBytes[i]);
            n3ds.arm11(0).setReg(1, nameAddr);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x2D); // ConnectToPort("srv:")
            int srvHandle = n3ds.arm11(0).reg(1);

            int cmdBuf = N3dsMemory.TLS_BASE + 0x80;
            n3ds.memory().write32(cmdBuf + 0, 0x0005_00C0); // GetServiceHandle
            byte[] gspName = "gsp::Gpu".getBytes(StandardCharsets.US_ASCII);
            n3ds.memory().writeBytes(cmdBuf + 4, gspName, 0, gspName.length);
            n3ds.memory().write32(cmdBuf + 12, gspName.length);
            n3ds.arm11(0).setReg(0, srvHandle);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x32);

            // Create an unsignaled event and spawn a worker thread waiting on it
            n3ds.arm11(0).setReg(1, 0); // ONESHOT
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x17); // CreateEvent
            int evHandle = n3ds.arm11(0).reg(1);

            n3ds.arm11(0).setReg(0, 0x30);
            n3ds.arm11(0).setReg(1, 0x0010_0020); // worker entry
            n3ds.arm11(0).setReg(2, evHandle);    // r0 = event handle
            n3ds.arm11(0).setReg(3, 0);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x08); // CreateThread

            // Press A + START on logical input
            n3ds.input().setPressed(Input.Button.A, true);
            n3ds.input().setPressed(Input.Button.START, true);

            // Run 200 frames (~3.3 s @ 60 Hz)
            for (int f = 0; f < 200; f++) {
                n3ds.runFrame();
            }

            DeveloperDiagnostics.ReportSnapshot snap = n3ds.diagnosticReportSnapshot();
            assertTrue(snap.threads().size() >= 2, "Must list Main + Worker thread: " + snap.threads());
            assertTrue(snap.pcHistories().size() >= 2, "Must report per-thread PC history");
            assertEquals(DeveloperDiagnostics.PC_HISTORY_SIZE, snap.pcHistories().get(0).lastPcs().length);

            // Worker thread must report WaitSync1 on the unsignaled event
            var workerInfo = snap.threads().stream()
                    .filter(t -> t.name().contains("Worker"))
                    .findFirst().orElseThrow();
            assertTrue(workerInfo.waitObject().contains("WaitSync1") && workerInfo.waitObject().contains("EVENT"),
                    "Worker thread must show wait object: " + workerInfo.waitObject());

            // Services called must include srv: / gsp::Gpu
            assertTrue(snap.servicesCalled().stream().anyMatch(s -> s.service().contains("srv:")),
                    "Services called must include srv:: " + snap.servicesCalled());

            // HID input read tracking
            var inState = snap.inputDeviceState();
            assertTrue(inState.gameReadCount() > 0, "Must count CPU reads from HID_SHARED_MEM");
            assertTrue(inState.gameSeenState().contains("A") && inState.gameSeenState().contains("START"),
                    "Must decode A + START seen by 3DS game: " + inState.gameSeenState());

            // Stall detector must catch the Core 0 polling loop on HID_SHARED_MEM
            var stall = snap.stallInfo();
            assertTrue(stall.stalled(), "3DS stall detector must trigger on tight loop: " + stall);
            assertTrue(stall.loopReadsSummary().contains("HID_SHARED"),
                    "3DS stall detector must identify HID_SHARED read: " + stall.loopReadsSummary());

            String report = FrameDumpExporter.buildDiagnosticReport(n3ds, n3ds, DeveloperDiagnostics.HostInputTrace.NONE);
            assertTrue(report.contains("[8. THREADS E OBJETOS DE ESPERA]"));
            assertTrue(report.contains("[9. SERVIÇOS CHAMADOS]"));
            assertTrue(report.contains("WaitSync1"));
        }
    }
}
