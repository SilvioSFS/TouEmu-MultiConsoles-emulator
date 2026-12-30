// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.Console;
import org.emu.core.DeveloperDiagnostics;
import org.emu.core.RomImage;
import org.emu.core.RomLoader;
import org.emu.gamecube.GameCubeConsole;
import org.emu.gamecube.GameCubeController;
import org.emu.n3ds.N3dsConsole;
import org.emu.n3ds.N3dsMemory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Marco A4 tests:
 * <ul>
 *   <li>Diagnostic Report v2 sections [13..16] (per-frame breakdown, JIT/HLE stats,
 *       per-thread instr/frame + blocked % + Top 20 PC regions, video counters &amp; framebuffer luminance);</li>
 *   <li>Display &amp; internal framebuffer PNG export for GameCube (XFB + EFB) and 3DS (top + bottom + internal);</li>
 *   <li>Automatic one-shot timed report trigger even when Developer Mode is OFF;</li>
 *   <li>Separated presentation FPS, emulation speed (%), and effective MIPS in EmulationLoop;</li>
 *   <li>Developer Mode background input retention &amp; virtual button pulse injection (Start/A/B/D-pad+Stick).</li>
 * </ul>
 */
final class MarcoA4MetricsReportV2Test {
    @TempDir Path temp;

    private RomImage buildDol(String name, int... words) throws Exception {
        byte[] dol = new byte[0x200];
        ByteBuffer bb = ByteBuffer.wrap(dol).order(ByteOrder.BIG_ENDIAN);
        bb.putInt(0x00, 0x100);
        bb.putInt(0x48, 0x8000_3100);
        bb.putInt(0x90, 0x100);
        bb.putInt(0xE0, 0x8000_3100);
        for (int i = 0; i < words.length; i++) {
            bb.putInt(0x100 + i * 4, words[i]);
        }
        Path p = temp.resolve(name);
        Files.write(p, dol);
        return RomLoader.load(p);
    }

    private RomImage build3dsx(String name, int... armWords) throws Exception {
        int codeBytes = Math.max(0x60, armWords.length * 4);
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
    void meanLuminanceBt709MatchesReferenceFormula() {
        assertEquals(0.0, DeveloperDiagnostics.meanLuminance(new int[]{0xFF000000}, 1, 1), 0.01);
        assertEquals(255.0, DeveloperDiagnostics.meanLuminance(new int[]{0xFFFFFFFF}, 1, 1), 0.01);
        assertEquals(0.2126 * 255.0, DeveloperDiagnostics.meanLuminance(new int[]{0xFFFF0000}, 1, 1), 0.05);
        assertEquals(0.7152 * 255.0, DeveloperDiagnostics.meanLuminance(new int[]{0xFF00FF00}, 1, 1), 0.05);
        assertEquals(0.0722 * 255.0, DeveloperDiagnostics.meanLuminance(new int[]{0xFF0000FF}, 1, 1), 0.05);
    }

    @Test
    void gameCubeReportV2IncludesPerFrameBreakdownJitStatsPcRegionsAndFramebufferPngLuminance() throws Exception {
        // Hot PowerPC loop at 0x80003100: addi r3, r3, 1; addi r4, r4, 2; b -8
        RomImage dol = buildDol("gc_a4_v2.dol",
                0x3863_0001,
                0x3884_0002,
                0x4BFF_FFF8);

        try (GameCubeConsole gc = new GameCubeConsole(dol, temp)) {
            assertFalse(gc.isDeveloperDiagnosticsEnabled(), "Modo Desenvolvedor deve começar desligado");

            // Paint bright grey/white YUY2 pixels in XFB at physical 0x00100000 and point VI TFBL there
            int xfbPhys = 0x0010_0000;
            byte[] mem1 = gc.memory().mem1Raw();
            for (int i = 0; i < 640 * 480 * 2; i += 4) {
                mem1[xfbPhys + i]     = (byte) 0xD0; // Y0
                mem1[xfbPhys + i + 1] = (byte) 0x80; // U
                mem1[xfbPhys + i + 2] = (byte) 0xD0; // Y1
                mem1[xfbPhys + i + 3] = (byte) 0x80; // V
            }
            gc.memory().write32(0xCC00_201C, xfbPhys >>> 5); // VI_TFBL

            // Also issue a real GX FIFO BP clear EFB with green-bright color so internal EFB luminance > 0
            pushBp(gc, 0x4F, 0xFF40); // AR: A=0xFF, R=0x40
            pushBp(gc, 0x50, 0xE040); // GB: G=0xE0, B=0x40
            pushBp(gc, 0x51, 0xFFFFFF);
            pushBp(gc, 0x52, 0x4800); // copyToXfb=1, clearEfb=1

            for (int i = 0; i < 12; i++) {
                gc.runFrame();
            }
            assertTrue(gc.effectiveCycleCount() > 0L, "effectiveCycleCount deve avançar");

            var liveStats = new EmulationLoop.FrameStats(25, 42, 185.5, 40.0);
            FrameDumpExporter.SavedBundle bundle = FrameDumpExporter.saveDiagnosticBundle(
                    temp.resolve("diag_gc"), gc, gc, "relatorio_60s",
                    DeveloperDiagnostics.HostInputTrace.NONE, null, liveStats, 1.25, 0.45);

            assertTrue(Files.isRegularFile(bundle.reportFile()));
            assertEquals(2, bundle.pngFiles().size(), "GameCube deve exportar xfb.png e framebuffer_interno.png");

            Path xfbPng = bundle.directory().resolve("xfb.png");
            Path efbPng = bundle.directory().resolve("framebuffer_interno.png");
            assertTrue(Files.isRegularFile(xfbPng), "xfb.png deve existir");
            assertTrue(Files.isRegularFile(efbPng), "framebuffer_interno.png deve existir");

            BufferedImage xfbImg = ImageIO.read(xfbPng.toFile());
            BufferedImage efbImg = ImageIO.read(efbPng.toFile());
            assertEquals(640, xfbImg.getWidth());
            assertEquals(480, xfbImg.getHeight());
            assertEquals(640, efbImg.getWidth());
            assertTrue(efbImg.getHeight() >= 480);

            String report = bundle.reportText();
            assertTrue(report.contains("TouEmu — Relatório de Diagnóstico v2"), report);
            assertTrue(report.contains("Modo Desenvolvedor: DESLIGADO"), report);
            assertTrue(report.contains("[13. DIVISÃO DO TEMPO POR QUADRO"), report);
            assertTrue(report.contains("CPU em JIT (Tier 2)"), report);
            assertTrue(report.contains("CPU em interpretador"), report);
            assertTrue(report.contains("GPU (tempo real HW)"), report);
            assertTrue(report.contains("DisplayTransfer / EFB"), report);
            assertTrue(report.contains("Apresentação"), report);
            assertTrue(report.contains("Custo Modo Desenvolvedor"), report);
            assertTrue(report.contains("[14. ESTATÍSTICAS DO JIT & HLE]"), report);
            assertTrue(report.contains("Acertos cache:"), report);
            assertTrue(report.contains("descartados(LRU)="), report);
            assertTrue(report.contains("Execução em JIT:"), report);
            assertTrue(report.contains("Geração classes:"), report);
            assertTrue(report.contains("[15. PERFIL POR THREAD"), report);
            assertTrue(report.contains("instr/q="), report);
            assertTrue(report.contains("0x80003100"), "Top 20 regiões de PC deve incluir o laço quente: " + report);
            assertTrue(report.contains("[16. CONTADORES DE VÍDEO & LUMINÂNCIA DOS FRAMEBUFFERS]"), report);
            assertTrue(report.contains("MIPS efetivos=185.50"), report);
            assertTrue(report.contains("xfb.png"), report);
            assertTrue(report.contains("framebuffer_interno.png"), report);

            var fbs = gc.captureDiagnosticFramebuffers();
            assertEquals(2, fbs.size());
            assertTrue(fbs.get(0).meanLuminance() > 50.0, "XFB luminância deve refletir pixels claros: " + fbs.get(0));
            assertTrue(fbs.get(1).meanLuminance() > 50.0, "EFB luminância deve refletir cor limpa: " + fbs.get(1));

            // Now toggle DevMode ON and verify prominent warning appears in header
            gc.setDeveloperDiagnosticsEnabled(true);
            gc.runFrame();
            String devReport = FrameDumpExporter.buildDiagnosticReport(
                    gc, gc, DeveloperDiagnostics.HostInputTrace.NONE, null, liveStats, 0.5, 0.2);
            assertTrue(devReport.contains("Modo Desenvolvedor: LIGADO (ATENÇÃO:"), devReport);
        }
    }

    @Test
    void n3dsReportV2CapturesMultiThreadProfileBlockedReasonAndThreeFramebufferPngs() throws Exception {
        // ARM11 main loop at 0x00100000: add r0, r0, #1; add r1, r1, #2; b -8
        // Worker code at 0x00100020: svc #0x24 (WaitSynchronization1 on event handle in r0, timeout=-1); b -4
        RomImage rom = build3dsx("n3ds_a4_v2.3dsx",
                0xE280_0001, // 0x100000: add r0, r0, #1
                0xE281_1002, // 0x100004: add r1, r1, #2
                0xEAFF_FFFC, // 0x100008: b 0x100000
                0xE1A0_0000, // 0x10000C: nop
                0xE1A0_0000, // 0x100010: nop
                0xE1A0_0000, // 0x100014: nop
                0xE1A0_0000, // 0x100018: nop
                0xE1A0_0000, // 0x10001C: nop
                0xE3A0_2000, // 0x100020: mov r2, #0
                0xE3E0_3000, // 0x100024: mvn r3, #0
                0xEF00_0024, // 0x100028: svc #0x24 (WaitSynchronization1)
                0xEAFF_FFFE  // 0x10002C: b .
        );

        try (N3dsConsole n3ds = new N3dsConsole(rom, temp)) {
            // Paint bright pixels in LINEAR_BASE (0x14000000) & verify diagnostic/GSP screen luminance > 15
            for (int i = 0; i < 4096; i += 4) {
                n3ds.memory().write32(N3dsMemory.LINEAR_BASE + i, 0xFFF0B020);
            }

            // Create an unsignaled event and spawn a worker thread waiting on it via real SVCs
            n3ds.arm11(0).setReg(1, 0); // ONESHOT
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x17); // CreateEvent
            int evHandle = n3ds.arm11(0).reg(1);

            n3ds.arm11(0).setReg(0, 0x30);
            n3ds.arm11(0).setReg(1, 0x0010_0020);
            n3ds.arm11(0).setReg(2, evHandle);
            n3ds.arm11(0).setReg(3, 0);
            n3ds.kernel().handleSvc(n3ds.arm11(0), 0x08); // CreateThread
            int workerHandle = n3ds.arm11(0).reg(1);
            assertTrue(workerHandle > 0);

            for (int i = 0; i < 10; i++) {
                n3ds.runFrame();
            }
            assertTrue(n3ds.effectiveCycleCount() > 0L);

            var liveStats = new EmulationLoop.FrameStats(18, 30, 82.4, 55.0);
            FrameDumpExporter.SavedBundle bundle = FrameDumpExporter.saveDiagnosticBundle(
                    temp.resolve("diag_3ds"), n3ds, n3ds, "relatorio_60s",
                    DeveloperDiagnostics.HostInputTrace.NONE, null, liveStats, 0.80, 0.30);

            assertEquals(3, bundle.pngFiles().size(),
                    "3DS deve exportar tela_superior.png, tela_inferior.png e framebuffer_interno.png");
            BufferedImage topImg = ImageIO.read(bundle.directory().resolve("tela_superior.png").toFile());
            BufferedImage botImg = ImageIO.read(bundle.directory().resolve("tela_inferior.png").toFile());
            BufferedImage intImg = ImageIO.read(bundle.directory().resolve("framebuffer_interno.png").toFile());
            assertEquals(400, topImg.getWidth());
            assertEquals(240, topImg.getHeight());
            assertEquals(320, botImg.getWidth());
            assertEquals(240, botImg.getHeight());
            assertTrue(intImg.getWidth() > 0 && intImg.getHeight() > 0);

            String report = bundle.reportText();
            assertTrue(report.contains("[13. DIVISÃO DO TEMPO POR QUADRO"), report);
            assertTrue(report.contains("Y2R (YUV->RGB 3DS)"), report);
            assertTrue(report.contains("[14. ESTATÍSTICAS DO JIT & HLE]"), report);
            assertTrue(report.contains("[15. PERFIL POR THREAD"), report);
            assertTrue(report.contains("0x00100000"), "Top 20 regiões de PC do 3DS deve incluir 0x00100000: " + report);
            assertTrue(report.contains("Worker #"), "Perfil deve listar worker bloqueada: " + report);
            assertTrue(report.contains("EVENT") || report.contains("WaitSync"),
                    "Perfil deve incluir motivo de bloqueio da worker: " + report);
            assertTrue(report.contains("[16. CONTADORES DE VÍDEO & LUMINÂNCIA DOS FRAMEBUFFERS]"), report);
            assertTrue(report.contains("tela_superior.png"), report);
            assertTrue(report.contains("tela_inferior.png"), report);
            assertTrue(report.contains("framebuffer_interno.png"), report);

            var v2 = n3ds.diagnosticV2Extras();
            var workerProfile = v2.threadProfiles().stream()
                    .filter(tp -> tp.name().contains("Worker")).findFirst().orElseThrow();
            assertTrue(workerProfile.blockedPercent() > 10.0,
                    "Worker esperando evento deve registrar tempo bloqueado > 10%: " + workerProfile);

            var fbs = n3ds.captureDiagnosticFramebuffers();
            assertEquals(3, fbs.size());
            assertTrue(fbs.get(0).meanLuminance() > 15.0, "Tela superior deve ter luminância > 15: " + fbs.get(0));
            assertTrue(fbs.get(1).meanLuminance() > 15.0, "Tela inferior deve ter luminância > 15: " + fbs.get(1));
        }
    }

    @Test
    void emulationLoopComputesSeparatedFpsSpeedMipsAndFiresOneShotAutoReportWithDevModeOff() throws Exception {
        RomImage dol = buildDol("gc_loop_a4.dol",
                0x3863_0001,
                0x4BFF_FFFC);

        AtomicInteger autoReportCalls = new AtomicInteger();
        CountDownLatch autoReportLatch = new CountDownLatch(1);
        AtomicReference<FrameDumpExporter.SavedBundle> savedBundleRef = new AtomicReference<>();

        try (GameCubeConsole gc = new GameCubeConsole(dol, temp);
             AudioOutput audio = new AudioOutput(msg -> { });
             EmulationLoop loop = new EmulationLoop(audio, snap -> { }, err -> fail("Erro inesperado: " + err))) {
            assertFalse(gc.isDeveloperDiagnosticsEnabled());

            // Use 1-second threshold in unit test to verify the exact same 60 s auto-report trigger path
            loop.setAutoReportCallback(1L, active -> {
                autoReportCalls.incrementAndGet();
                try {
                    var bundle = FrameDumpExporter.saveDiagnosticBundle(
                            temp.resolve("auto_diag"), active, (DeveloperDiagnostics.Target) active,
                            "relatorio_60s", DeveloperDiagnostics.HostInputTrace.NONE, null,
                            loop.lastStats(), loop.averageGpuRealMs(), loop.averageHostPresentMs());
                    savedBundleRef.set(bundle);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                } finally {
                    autoReportLatch.countDown();
                }
            });

            loop.start(gc);
            assertTrue(autoReportLatch.await(8, TimeUnit.SECONDS),
                    "Relatório automático deve disparar mesmo com Modo Desenvolvedor DESLIGADO");
            // Keep running briefly to verify one-shot semantics
            Thread.sleep(250);
            EmulationLoop.FrameStats stats = loop.lastStats();
            loop.stop();

            assertEquals(1, autoReportCalls.get(), "Relatório automático deve disparar exatamente uma vez por sessão");
            assertTrue(stats.fps() > 0, "FPS de apresentação deve ser medido: " + stats);
            assertTrue(stats.emulationPercent() > 0, "% de emulação deve ser medida: " + stats);
            assertTrue(stats.effectiveMips() > 0.0, "MIPS efetivos devem ser medidos: " + stats);

            FrameDumpExporter.SavedBundle bundle = savedBundleRef.get();
            assertNotNull(bundle);
            assertTrue(Files.isRegularFile(bundle.reportFile()));
            assertEquals(2, bundle.pngFiles().size());
            assertTrue(bundle.reportText().contains("Modo Desenvolvedor: DESLIGADO"));
        }
    }

    @Test
    void inputControllerBackgroundModeAndInjectPulseDeliverWithoutMainWindowFocus() throws Exception {
        InputController.Gamepads emptyPads = new InputController.Gamepads() {
            @Override public List<GamepadBackend.Gamepad> poll() { return List.of(); }
            @Override public String error() { return null; }
            @Override public boolean rumble(int id, int strength, int milliseconds) { return false; }
            @Override public void close() { }
        };

        RomImage gcRom = buildDol("gc_input_a4.dol", 0x6000_0000, 0x4BFF_FFFC);
        RomImage n3dsRom = build3dsx("n3ds_input_a4.3dsx", 0xE1A0_0000, 0xEAFF_FFFD);

        try (InputController ic = new InputController(null, temp.resolve("ctrl.properties"),
                     emptyPads, (f, fp, r) -> { }, cmd -> { });
             GameCubeConsole gc = new GameCubeConsole(gcRom, temp);
             N3dsConsole n3ds = new N3dsConsole(n3dsRom, temp)) {

            ic.setAllowBackgroundInput(true);
            assertTrue(ic.allowBackgroundInput());

            // 1. GameCube: inject Start, A, and directional UP+RIGHT without window focus
            ic.attachGameCube(gc);
            ic.injectPulse(ControlAction.START, 400);
            ic.injectPulse(ControlAction.A, 400);
            ic.injectPulse(ControlAction.UP, 400);
            ic.injectPulse(ControlAction.RIGHT, 400);
            ic.deliverBeforeFrame();

            GameCubeController p1 = gc.port(1);
            int highWord = p1.pollWordHigh();
            assertNotEquals(0, highWord & (1 << 28), "Botão START injetado deve chegar ao SI do GameCube");
            assertNotEquals(0, highWord & (1 << 24), "Botão A injetado deve chegar ao SI do GameCube");
            assertNotEquals(0, highWord & (1 << 19), "D-Pad UP injetado deve chegar ao SI do GameCube");
            assertNotEquals(0, highWord & (1 << 17), "D-Pad RIGHT injetado deve chegar ao SI do GameCube");
            assertTrue(p1.stickX() > GameCubeController.CENTER,
                    "Direcional RIGHT injetado também deve mover o Main Stick: x=" + p1.stickX());
            assertTrue(p1.stickY() > GameCubeController.CENTER,
                    "Direcional UP injetado também deve mover o Main Stick: y=" + p1.stickY());

            DeveloperDiagnostics.HostInputTrace trace = ic.captureInputTrace();
            assertTrue(trace.hostRawInput().contains("Injetado"), "Trace deve exibir entrada injetada: " + trace);
            assertTrue(trace.targetConsole().contains("2º plano ativo"), "Trace deve indicar 2º plano ativo: " + trace);

            // 2. 3DS: inject Start, B, LEFT without window focus
            ic.attach3ds(n3ds);
            ic.injectPulse(ControlAction.START, 400);
            ic.injectPulse(ControlAction.B, 400);
            ic.injectPulse(ControlAction.LEFT, 400);
            ic.deliverBeforeFrame();

            int hidMask = n3ds.n3dsInput().buildHidPadWord(n3ds.input());
            assertNotEquals(0, hidMask & (1 << 3), "Botão START injetado deve chegar ao HID do 3DS");
            assertNotEquals(0, hidMask & (1 << 1), "Botão B injetado deve chegar ao HID do 3DS");
            assertNotEquals(0, hidMask & (1 << 5), "D-Pad LEFT injetado deve chegar ao HID do 3DS");
            assertTrue(n3ds.n3dsInput().circleX() < 0,
                    "Direcional LEFT injetado também deve mover o Circle Pad: x=" + n3ds.n3dsInput().circleX());
        }
    }

    private static void pushBp(GameCubeConsole gc, int reg, int val24) {
        gc.gpu().pushFifo8(0x61);
        gc.gpu().pushFifo32(((reg & 0xFF) << 24) | (val24 & 0x00FF_FFFF));
    }
}
