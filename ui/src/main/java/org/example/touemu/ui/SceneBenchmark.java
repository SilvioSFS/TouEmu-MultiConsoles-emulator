package org.example.touemu.ui;

import org.example.touemu.core.Console;
import org.example.touemu.core.FrameStageMetrics;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.nds.NdsConsole;
import org.example.touemu.ui.gl.OpenGlBackendFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Headless scene benchmark loaded from a "cena problemática" bundle saved by
 * {@link ProblematicSceneStore}: opens the ROM, restores the save state, warms up optionally
 * (re-restoring the exact state before measurement), runs {@code N} frames replaying any
 * recorded inputs, instruments all 9 stages per frame, and writes both CSV and text reports
 * including the automatic "principal culpado por cena" diagnosis.
 */
final class SceneBenchmark {
    static final int DEFAULT_SCENE_FRAMES = 300;
    static final int DEFAULT_SCENE_WARMUP = 30;
    private static final int PCM_SAMPLES = 8192;

    record SceneResult(
            ProblematicSceneStore.SceneBundle scene,
            String activeRenderer,
            Benchmark.EnvironmentInfo env,
            FrameStageMetrics.Snapshot snapshot,
            FrameStageMetrics.Summary summary,
            boolean replayedInputs,
            int replayedInputFrames,
            Path csvPath,
            Path textReportPath,
            String textReport
    ) { }

    private SceneBenchmark() { }

    static int runCli(Path scenePath, Path romOverride, String biosDirectory,
                      int warmupFrames, int measuredFrames, Path csvOut, Path textOut) {
        try {
            SceneResult res = run(scenePath, romOverride, biosDirectory, warmupFrames, measuredFrames, csvOut, textOut);
            System.out.print(res.textReport());
            if (res.csvPath() != null) {
                System.out.println("  Relatório CSV   : " + res.csvPath().toAbsolutePath());
            }
            if (res.textReportPath() != null) {
                System.out.println("  Relatório texto : " + res.textReportPath().toAbsolutePath());
            }
            return 0;
        } catch (IOException | RuntimeException e) {
            System.err.println("Falha no benchmark de cena: " + e.getMessage());
            return 1;
        }
    }

    static SceneResult run(Path scenePath, Path romOverride, String biosDirectory,
                           int warmupFrames, int measuredFrames, Path csvOut, Path textOut) throws IOException {
        ProblematicSceneStore.SceneBundle scene = ProblematicSceneStore.load(scenePath);
        Path romPath = romOverride != null ? romOverride : scene.romPath();
        if (romPath == null || !Files.isRegularFile(romPath)) {
            throw new IOException("ROM não encontrada: " + romPath
                    + ". Informe o caminho atual com --rom /caminho/para/ROM.");
        }
        RomImage rom = loadSceneRom(romPath, scene.romZipEntry());
        try (Console console = Benchmark.open(rom, biosDirectory)) {
            return runWithConsole(scene, console, warmupFrames, measuredFrames, csvOut, textOut);
        }
    }

    static SceneResult runWithConsole(ProblematicSceneStore.SceneBundle scene, Console console,
                                      int warmupFrames, int measuredFrames,
                                      Path csvOut, Path textOut) throws IOException {
        if (!console.supportsSnapshots()) {
            throw new IOException("O console " + console.type() + " não suporta restauração de save state.");
        }
        int frames = Math.max(1, measuredFrames);
        int warmup = Math.max(0, warmupFrames);
        int width = console.video().width();
        int height = console.video().height();
        int[] pixels = new int[width * height];
        short[] pcm = new short[PCM_SAMPLES];
        int[] inputs = scene.recordedInputMasks();
        boolean hasInputs = inputs != null && inputs.length > 0;

        // Warmup JIT/shaders from the scene state, then re-restore exact scene state before measuring
        if (warmup > 0) {
            console.restoreState(scene.stateBytes());
            for (int w = 0; w < warmup; w++) {
                if (hasInputs) {
                    FrameStageCollector.applyInputMask(console, inputs[w % inputs.length]);
                }
                console.runFrame();
                if (console instanceof NdsConsole ds) ds.prepareVideoFrame();
                console.video().copyArgbTo(pixels);
                while (console.audio().drainSamples(pcm) > 0) {
                    // discard warmup audio
                }
            }
        }

        // Exact restore right before measurement
        console.restoreState(scene.stateBytes());
        while (console.audio().drainSamples(pcm) > 0) {
            // start with clean audio FIFO
        }

        FrameStageMetrics metrics = new FrameStageMetrics(frames);
        metrics.reset(console.frameRate());
        FrameStageCollector collector = new FrameStageCollector();
        collector.attach(console, true);

        try {
            for (int i = 0; i < frames; i++) {
                if (hasInputs) {
                    FrameStageCollector.applyInputMask(console, inputs[i % inputs.length]);
                }
                collector.beginFrame(console);
                long tRun = System.nanoTime();
                console.runFrame();
                collector.recordRunWall(System.nanoTime() - tRun);

                collector.beginPresent();
                long tPres = System.nanoTime();
                if (console instanceof NdsConsole ds) ds.prepareVideoFrame();
                console.video().copyArgbTo(pixels);
                collector.endPresent(System.nanoTime() - tPres);

                long tAud = System.nanoTime();
                while (console.audio().drainSamples(pcm) > 0) {
                    // drain produced PCM
                }
                collector.recordAudioDrain(System.nanoTime() - tAud);
                collector.endFrame(console, metrics);
            }
        } finally {
            collector.detach(console);
        }

        FrameStageMetrics.Snapshot snap = metrics.snapshot();
        FrameStageMetrics.Summary summary = FrameStageMetrics.summarize(snap);
        Benchmark.EnvironmentInfo env = Benchmark.EnvironmentInfo.detect();
        String renderer = OpenGlBackendFactory.activeBackendLabel(console);

        String report = formatReport(scene, renderer, env, warmup, frames, hasInputs,
                hasInputs ? inputs.length : 0, summary);

        Path resolvedCsv = csvOut != null ? csvOut : scene.directory().resolve("benchmark_frames.csv");
        Path resolvedTxt = textOut != null ? textOut : scene.directory().resolve("benchmark_report.txt");
        if (resolvedCsv.getParent() != null) Files.createDirectories(resolvedCsv.getParent());
        if (resolvedTxt.getParent() != null) Files.createDirectories(resolvedTxt.getParent());
        try (BufferedWriter w = Files.newBufferedWriter(resolvedCsv, StandardCharsets.UTF_8)) {
            FrameStageMetrics.writeCsv(snap, w);
        }
        Files.writeString(resolvedTxt, report, StandardCharsets.UTF_8);

        return new SceneResult(scene, renderer, env, snap, summary, hasInputs,
                hasInputs ? inputs.length : 0, resolvedCsv, resolvedTxt, report);
    }

    private static RomImage loadSceneRom(Path romPath, String zipEntry) throws IOException {
        if (!RomLoader.isZip(romPath)) {
            return RomLoader.load(romPath);
        }
        if (zipEntry != null && !zipEntry.isBlank()) {
            return RomLoader.loadZipEntry(romPath, zipEntry);
        }
        return Benchmark.loadRom(romPath);
    }

    private static String formatReport(
            ProblematicSceneStore.SceneBundle scene,
            String renderer,
            Benchmark.EnvironmentInfo env,
            int warmup,
            int frames,
            boolean replayedInputs,
            int inputFrames,
            FrameStageMetrics.Summary s
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("TouEmu — Benchmark de cena problemática (Marco 1)\n");
        sb.append("  Cena            : ").append(scene.description()).append('\n');
        sb.append("  Console / ROM   : ").append(scene.consoleType()).append(" · ").append(scene.romFileName()).append('\n');
        sb.append("  Renderizador    : ").append(renderer).append('\n');
        sb.append("  Ambiente        : ").append(env.cpu()).append(" | GPU: ").append(env.gpu());
        if (env.ramGiB() > 0) {
            sb.append(String.format(Locale.ROOT, " | RAM: %.1f GiB", env.ramGiB()));
        }
        sb.append('\n');
        sb.append("  Sistema / Java  : ").append(env.os()).append(" | Java ").append(env.javaVersion())
                .append(" (").append(env.javaVm()).append(")\n");
        sb.append(String.format(Locale.ROOT, "  Quadros         : %d aquecimento + %d medidos (meta %.2f Hz / %.2f ms)%n",
                warmup, frames, s.targetFrameRate(), s.targetFrameMs()));
        sb.append("  Entradas        : ").append(replayedInputs
                ? "repetidas (" + inputFrames + " quadros gravados)"
                : "nenhuma gravada").append('\n');
        sb.append('\n');
        sb.append(String.format(Locale.ROOT, "  FPS médio       : %.2f FPS (%.1f%% do nativo)%n",
                s.avgFps(), 100.0 * s.avgFps() / s.targetFrameRate()));
        sb.append(String.format(Locale.ROOT, "  1%% mais lento   : %.2f FPS (p99: %.2f ms | máx: %.2f ms)%n",
                s.onePercentLowFps(), s.p99FrameMs(), s.maxFrameMs()));
        sb.append(String.format(Locale.ROOT, "  Picos >2x       : %d / %d quadros (%.2f%%, limiar > %.2f ms)%n",
                s.spikesOver2xCount(), s.frameCount(), s.spikesOver2xPercent(), s.targetFrameMs() * 2.0));
        sb.append('\n');
        sb.append(FrameStageMetrics.formatStageTable(s));
        return sb.toString();
    }
}
