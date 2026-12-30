// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.Audio;
import org.emu.core.BootRom;
import org.emu.core.Console;
import org.emu.core.ConsoleType;
import org.emu.core.DeveloperDiagnostics;
import org.emu.core.GraphicsBackend;
import org.emu.core.Input;
import org.emu.core.RomImage;
import org.emu.core.RomLoader;
import org.emu.core.RuntimeTelemetry;
import org.emu.core.Video;
import org.emu.gamecube.GameCubeConsole;
import org.emu.n3ds.N3dsConsole;
import org.emu.ui.gl.GlCommandQueue;
import org.emu.ui.gl.OpenGlBackendFactory;
import org.emu.ui.vulkan.GameCubeVulkanBackend;
import org.emu.ui.vulkan.VkContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.vulkan.VK10;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Marco A1 tests: freeze watchdog (5 s dump with threads, queues/locks, memory/GC/alloc rate,
 * JIT hidden classes, VMA stats, GPU cache sizes, last Vulkan error), non-blocking UI stop on
 * hung frames, uncaught/fatal emulation exception capture, VK_ERROR_DEVICE_LOST/OOM fallback,
 * bounded GlCommandQueue backpressure, and optional continuous JFR recording.
 */
final class MarcoA1WatchdogTelemetryTest {

    @Test
    void watchdogDetectsFreezeWritesCompleteDumpAndRearms(@TempDir Path tempDir) throws Exception {
        AtomicLong frames = new AtomicLong(10);
        AtomicLong lastProgress = new AtomicLong(System.nanoTime());
        AtomicBoolean active = new AtomicBoolean(true);
        CountDownLatch freezeLatch = new CountDownLatch(1);
        AtomicReference<FreezeWatchdog.FreezeEvent> eventRef = new AtomicReference<>();

        FreezeWatchdog.Source src = new FreezeWatchdog.Source() {
            @Override public boolean isRunning() { return active.get(); }
            @Override public long completedFrameCount() { return frames.get(); }
            @Override public long lastFrameProgressNanos() { return lastProgress.get(); }
            @Override public Console activeConsole() { return null; }
            @Override public String emulationStateSummary() { return "thread=TouEmu(RUNNABLE), fase=RUN_FRAME"; }
            @Override public String audioStateSummary() { return "thread=TouEmu-Audio(TIMED_WAITING), fila=0"; }
            @Override public int gpuRecoveryCount() { return 1; }
            @Override public String lastExceptionSummary() { return ""; }
        };

        try (FreezeWatchdog wd = new FreezeWatchdog(src, tempDir, 350L, 200L, ev -> {
            eventRef.set(ev);
            freezeLatch.countDown();
        })) {
            assertTrue(freezeLatch.await(4, TimeUnit.SECONDS), "Watchdog deve disparar ao travar quadros");
            FreezeWatchdog.FreezeEvent ev = eventRef.get();
            assertNotNull(ev);
            assertNotNull(ev.dumpFile());
            assertTrue(Files.isRegularFile(ev.dumpFile()), "Arquivo de despejo deve existir em disco");
            String text = Files.readString(ev.dumpFile(), StandardCharsets.UTF_8);
            assertTrue(text.contains("TRAVAMENTO DETECTADO"), text);
            assertTrue(text.contains("[12. TELEMETRIA PERIÓDICA"), text);
            assertTrue(text.contains("Heap JVM:"), text);
            assertTrue(text.contains("Metaspace:"), text);
            assertTrue(text.contains("Code Cache JVM:"), text);
            assertTrue(text.contains("Alocação / GC:"), text);
            assertTrue(text.contains("Classes JIT:"), text);
            assertTrue(text.contains("VMA (Vulkan):"), text);
            assertTrue(text.contains("Caches GPU:"), text);
            assertTrue(text.contains("Último erro VK:"), text);
            assertTrue(text.contains("Filas/Travas:"), text);
            assertTrue(text.contains("[DETECÇÃO DE DEADLOCK JVM]"), text);
            assertTrue(text.contains("[DESPEJO COMPLETO DE TODAS AS THREADS DA JVM]"), text);
            assertEquals(1, wd.freezeTriggerCount());

            // Advance frames to re-arm watchdog cleanly
            frames.incrementAndGet();
            lastProgress.set(System.nanoTime());
            active.set(false);
        }
    }

    @Test
    void emulationLoopStopNeverBlocksOnHungFrameAndCapturesFatalError(@TempDir Path tempDir) throws Exception {
        CountDownLatch enteredFrame = new CountDownLatch(1);
        CountDownLatch releaseHungFrame = new CountDownLatch(1);
        CountDownLatch fatalCaptured = new CountDownLatch(1);
        CountDownLatch uiErrorNotified = new CountDownLatch(1);
        AtomicReference<Path> errorDumpRef = new AtomicReference<>();
        RomImage stubRom = createSyntheticDolRom(tempDir);

        try (AudioOutput audio = new AudioOutput(msg -> { });
             EmulationLoop loop = new EmulationLoop(audio, snap -> { }, err -> uiErrorNotified.countDown());
             FreezeWatchdog wd = new FreezeWatchdog(FreezeWatchdog.forLoop(loop, audio), tempDir, 5_000L, 5_000L, null)) {

            loop.setDiagnosticsCallbacks(msg -> { }, (th, ex) -> {
                errorDumpRef.set(wd.recordAndDumpException(th, ex));
                fatalCaptured.countDown();
            });

            // 1. Hung frame must NOT freeze caller of stopWithTimeout
            Console hungConsole = new StubConsole(stubRom, () -> {
                enteredFrame.countDown();
                try {
                    releaseHungFrame.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) { }
            });
            loop.start(hungConsole);
            assertTrue(enteredFrame.await(2, TimeUnit.SECONDS), "Frame travado deve iniciar");
            long t0 = System.nanoTime();
            boolean stoppedCleanly = loop.stopWithTimeout(150L);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            assertFalse(stoppedCleanly, "Stop deve sinalizar timeout sem travar a interface");
            assertTrue(loop.lastStopTimedOut());
            assertTrue(elapsedMs < 1500L, "Stop não deve congelar a interface (demorou " + elapsedMs + " ms)");
            releaseHungFrame.countDown();
            Thread.sleep(60);

            // 2. Fatal Error (non-RuntimeException) on emulation thread must be captured & dumped
            Console crashingConsole = new StubConsole(stubRom, () -> {
                throw new AssertionError("Simulação de erro fatal na emulação");
            });
            loop.start(crashingConsole);
            assertTrue(fatalCaptured.await(3, TimeUnit.SECONDS), "Erro fatal deve ser capturado pelo handler");
            assertTrue(uiErrorNotified.await(3, TimeUnit.SECONDS), "UI deve receber notificação do erro");
            Path dump = errorDumpRef.get();
            assertNotNull(dump);
            assertTrue(Files.isRegularFile(dump));
            String dumpText = Files.readString(dump, StandardCharsets.UTF_8);
            assertTrue(dumpText.contains("[EXCEÇÃO CAPTURADA]"), dumpText);
            assertTrue(dumpText.contains("AssertionError"), dumpText);
        }
    }

    @Test
    void vulkanErrorClassificationVmaStatsAndAutomaticFallbackToOpenGl(@TempDir Path tempDir) throws Exception {
        assertEquals("VK_ERROR_DEVICE_LOST", VkContext.vkResultName(VK10.VK_ERROR_DEVICE_LOST));
        assertEquals("VK_ERROR_OUT_OF_DEVICE_MEMORY", VkContext.vkResultName(VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY));
        assertEquals("VK_ERROR_OUT_OF_HOST_MEMORY", VkContext.vkResultName(VK10.VK_ERROR_OUT_OF_HOST_MEMORY));
        assertTrue(VkContext.isFatalResult(VK10.VK_ERROR_DEVICE_LOST));
        assertTrue(VkContext.isFatalResult(VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY));
        assertTrue(VkContext.isFatalResult(VK10.VK_TIMEOUT));

        VkContext.VulkanFatalException thrown = assertThrows(VkContext.VulkanFatalException.class,
                () -> VkContext.check(VK10.VK_ERROR_DEVICE_LOST, "testeUnitario"));
        assertTrue(thrown.isDeviceLost());
        assertFalse(thrown.isOutOfMemory());
        assertNotNull(VkContext.globalLastVulkanError());
        assertEquals(VK10.VK_ERROR_DEVICE_LOST, VkContext.globalLastVulkanError().code());

        // Validate live VMA stats + recovery to OpenGL on OOM when Vulkan is present on host
        GameCubeConsole gc = new GameCubeConsole(createSyntheticDolRom(tempDir), null);
        try {
            GameCubeVulkanBackend vk = GameCubeVulkanBackend.tryCreate(false);
            if (vk != null) {
                gc.gpu().attachGlBackend(vk);
                GraphicsBackend.VmaMemoryStats vma = vk.vmaMemoryStats();
                assertTrue(vma.available(), "VMA stats devem estar disponíveis no backend Vulkan");
                assertTrue(vma.allocationCount() > 0 && vma.blockBytes() > 0,
                        "VMA deve reportar alocações reais: " + vma.formattedSummary());
                GraphicsBackend.CacheStats cs = vk.cacheStats();
                assertTrue(cs.shaderCount() >= 2, "CacheStats deve reportar shaders carregados");

                // Simulate GPU OOM -> must recover automatically to OpenGL (or Software) without crashing
                OpenGlBackendFactory.RecoveryResult rec = OpenGlBackendFactory.recoverFromGpuError(
                        gc, new VkContext.VulkanFatalException(VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY, "simOOM"), true);
                assertTrue(rec.recovered(), "Recuperação após OOM Vulkan deve ser bem-sucedida");
                assertNotEquals(GraphicsBackend.Api.VULKAN, rec.activeApi(),
                        "Em OOM, recuperação deve cair automaticamente para OpenGL/Software");
            }
        } finally {
            gc.close();
        }
    }

    @Test
    void normalReportIncludesPeriodicTelemetryAndContinuousJfrDumps(@TempDir Path tempDir) throws Exception {
        GameCubeConsole gc = new GameCubeConsole(createSyntheticDolRom(tempDir), null);
        try (FreezeWatchdog wd = new FreezeWatchdog(new FreezeWatchdog.Source() {
            @Override public boolean isRunning() { return false; }
            @Override public long completedFrameCount() { return 5; }
            @Override public long lastFrameProgressNanos() { return System.nanoTime(); }
            @Override public Console activeConsole() { return gc; }
            @Override public String emulationStateSummary() { return "ok"; }
            @Override public String audioStateSummary() { return "ok"; }
            @Override public int gpuRecoveryCount() { return 0; }
            @Override public String lastExceptionSummary() { return ""; }
        }, tempDir, 5_000L, 5_000L, null)) {
            gc.setDeveloperDiagnosticsEnabled(true);
            gc.runFrame();
            wd.sampleNow();
            RuntimeTelemetry.Snapshot snap = wd.telemetrySnapshot();
            String report = FrameDumpExporter.buildDiagnosticReport(
                    gc, gc, DeveloperDiagnostics.HostInputTrace.NONE, snap);
            assertTrue(report.contains("[12. TELEMETRIA PERIÓDICA (5 s)"), report);
            assertTrue(report.contains("Heap JVM:"), report);
            assertTrue(report.contains("Alocação / GC:"), report);

            // Optional continuous JFR recording should start and dump a valid .jfr file
            boolean jfrStarted = wd.setContinuousJfrEnabled(true);
            assertTrue(jfrStarted, "jdk.jfr deve estar disponível e iniciar gravação contínua");
            Path jfrFile = wd.dumpContinuousJfrIfActive("unit");
            assertNotNull(jfrFile);
            assertTrue(Files.isRegularFile(jfrFile) && Files.size(jfrFile) > 0, "Arquivo JFR deve ser gravado");
        } finally {
            gc.close();
        }
    }

    @Test
    void glCommandQueueBackpressureTimesOutInsteadOfHangingForever() {
        GlCommandQueue q = new GlCommandQueue(16);
        for (int i = 0; i < 16; i++) {
            assertTrue(q.offer(() -> { }));
        }
        long t0 = System.nanoTime();
        boolean enqueued = q.offerWithBackpressure(() -> { }, Thread.currentThread(), 60_000_000L);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertFalse(enqueued, "Fila cheia sem consumidor deve expirar por timeout em vez de travar");
        assertEquals(1L, q.droppedOnTimeoutCount());
        assertTrue(elapsedMs >= 45L && elapsedMs < 1500L, "Timeout fora da janela esperada: " + elapsedMs + " ms");
    }

    private static RomImage createSyntheticDolRom(Path tempDir) throws Exception {
        byte[] dol = new byte[0x120];
        // Valid minimal DOL header: text0 off=0x100, addr=0x80003100, size=0x20, entry=0x80003100
        putBe32(dol, 0x00, 0x00000100);
        putBe32(dol, 0x48, 0x80003100);
        putBe32(dol, 0x90, 0x00000020);
        putBe32(dol, 0xE0, 0x80003100);
        // Simple branch-to-self loop (0x48000000)
        putBe32(dol, 0x100, 0x48000000);
        Path dolFile = tempDir.resolve("synthetic_a1.dol");
        Files.write(dolFile, dol);
        return RomLoader.load(dolFile);
    }

    private static void putBe32(byte[] buf, int off, int val) {
        buf[off] = (byte) (val >>> 24);
        buf[off + 1] = (byte) (val >>> 16);
        buf[off + 2] = (byte) (val >>> 8);
        buf[off + 3] = (byte) val;
    }

    private static final class StubConsole implements Console {
        private final RomImage rom;
        private final Runnable frameAction;
        private final Video video = new Video() {
            @Override public int width() { return 16; }
            @Override public int height() { return 16; }
            @Override public void copyArgbTo(int[] dst) { }
        };
        private final Audio audio = new Audio() {
            @Override public int sampleRate() { return 48_000; }
            @Override public int channels() { return 2; }
            @Override public int drainSamples(short[] dst) { return 0; }
            @Override public void setSampleRate(int rate) { }
            @Override public List<Track> tracks() { return List.of(); }
            @Override public void setTrackEnabled(Track track, boolean enabled) { }
        };
        private final Input input = new Input() {
            @Override public boolean isPressed(Button b) { return false; }
            @Override public void setPressed(Button b, boolean pressed) { }
        };

        StubConsole(RomImage rom, Runnable frameAction) {
            this.rom = rom;
            this.frameAction = frameAction;
        }
        @Override public ConsoleType type() { return rom.type(); }
        @Override public RomImage rom() { return rom; }
        @Override public BootRom bootRom() { return BootRom.notRequired(); }
        @Override public double frameRate() { return 60.0; }
        @Override public boolean supportsSnapshots() { return false; }
        @Override public byte[] captureState() { return new byte[0]; }
        @Override public void restoreState(byte[] snapshot) { }
        @Override public void runFrame() { frameAction.run(); }
        @Override public void reset() { }
        @Override public Video video() { return video; }
        @Override public Audio audio() { return audio; }
        @Override public Input input() { return input; }
        @Override public void close() { }
    }
}
