package org.example.touemu.ui;

import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.DynamicRateControl;
import org.example.touemu.core.FrameStageMetrics;
import org.example.touemu.core.Input;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gamecube.GameCubeConsole;
import org.example.touemu.gba.GbaConsole;
import org.example.touemu.gbc.GbcConsole;
import org.example.touemu.n3ds.N3dsConsole;
import org.example.touemu.n64.N64Console;
import org.example.touemu.nds.NdsConsole;
import org.example.touemu.nes.NesConsole;
import org.example.touemu.ui.gl.OpenGlBackendFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;

/**
 * Benchmark sem interface (linha de comando) para todos os 7 consoles do TouEmu.
 * Mede FPS médio, 1% mais lento, tempo por componente (CPU, vídeo, áudio),
 * travamentos de áudio (underruns), latência de entrada, memória/GC, checksum visual
 * e hash de estado da CPU, registrando também o ambiente de hardware e versão do Java.
 */
final class Benchmark {
    static final int DEFAULT_WARMUP_FRAMES = 120;
    static final int DEFAULT_MEASURED_FRAMES = 1200;
    private static final int BLOCK_FRAMES = 120;
    private static final int PCM_SAMPLES = 8192;

    record EnvironmentInfo(String cpu, int logicalCores, String gpu, double ramGiB,
                           String os, String javaVersion, String javaVm) {
        static EnvironmentInfo detect() {
            int cores = Runtime.getRuntime().availableProcessors();
            String cpu = detectCpuModel(cores);
            String gpu = detectGpuModel();
            double ramGiB = detectRamGiB();
            String os = System.getProperty("os.name", "?") + " "
                    + System.getProperty("os.version", "") + " ("
                    + System.getProperty("os.arch", "?") + ")";
            String javaVer = System.getProperty("java.version", "?");
            String javaVm = System.getProperty("java.vm.name", "?");
            return new EnvironmentInfo(cpu, cores, gpu, ramGiB, os.trim(), javaVer, javaVm);
        }

        private static String detectCpuModel(int cores) {
            Path cpuInfo = Path.of("/proc/cpuinfo");
            if (Files.isReadable(cpuInfo)) {
                try {
                    for (String line : Files.readAllLines(cpuInfo, StandardCharsets.UTF_8)) {
                        if (line.startsWith("model name") || line.startsWith("Hardware")) {
                            int colon = line.indexOf(':');
                            if (colon >= 0) {
                                String model = line.substring(colon + 1).trim();
                                if (!model.isEmpty()) return model + " (" + cores + " threads)";
                            }
                        }
                    }
                } catch (IOException ignored) {
                }
            }
            return System.getProperty("os.arch", "CPU") + " (" + cores + " threads)";
        }

        private static String detectGpuModel() {
            if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) {
                return "não detectada (CLI)";
            }
            try {
                Process p = new ProcessBuilder("lspci").redirectErrorStream(true).start();
                if (!p.waitFor(1500, TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly();
                    return "não detectada (timeout)";
                }
                try (BufferedReader rd = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = rd.readLine()) != null) {
                        String low = line.toLowerCase(Locale.ROOT);
                        if (low.contains("vga compatible controller") || low.contains("3d controller")
                                || low.contains("display controller")) {
                            int idx = line.indexOf(": ");
                            return idx >= 0 ? line.substring(idx + 2).trim() : line.trim();
                        }
                    }
                }
            } catch (IOException | InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return "não detectada";
        }

        private static double detectRamGiB() {
            try {
                var osBean = ManagementFactory.getOperatingSystemMXBean();
                if (osBean instanceof com.sun.management.OperatingSystemMXBean sunBean) {
                    long bytes = sunBean.getTotalMemorySize();
                    if (bytes > 0) return bytes / (1024.0 * 1024.0 * 1024.0);
                }
            } catch (Throwable ignored) {
            }
            Path memInfo = Path.of("/proc/meminfo");
            if (Files.isReadable(memInfo)) {
                try {
                    for (String line : Files.readAllLines(memInfo, StandardCharsets.UTF_8)) {
                        if (line.startsWith("MemTotal:")) {
                            String[] parts = line.trim().split("\\s+");
                            if (parts.length >= 2) {
                                return Long.parseLong(parts[1]) / (1024.0 * 1024.0);
                            }
                        }
                    }
                } catch (IOException | NumberFormatException ignored) {
                }
            }
            return -1.0;
        }
    }

    record Result(
            ConsoleType consoleType,
            String romName,
            int width,
            int height,
            double nativeFrameRate,
            int warmupFrames,
            int measuredFrames,
            double totalSeconds,
            double avgFps,
            double onePercentLowFps,
            double p99FrameMs,
            double maxFrameMs,
            double cpuMsPerFrame,
            double videoMsPerFrame,
            double audioMsPerFrame,
            boolean nativeBundledTiming,
            int audioUnderruns,
            double audioSamplesPerFrame,
            double expectedAudioSamplesPerFrame,
            double inputLatencyAvgMs,
            double inputLatencyP99Ms,
            double pipelineLatencyMs,
            double heapBeforeMiB,
            double heapAfterMiB,
            double heapPeakMiB,
            long gcCount,
            long gcTimeMs,
            long frameChecksum,
            int checksumSamples,
            long cpuStateHash,
            boolean hasCpuStateHash,
            long processCpuNanos,
            EnvironmentInfo env,
            FrameStageMetrics.Summary stageSummary,
            FrameStageMetrics.Snapshot stageSnapshot
    ) {
    }

    private Benchmark() {
    }

    /** Executa o benchmark e devolve o código de saída do processo. */
    static int run(Path path, String biosDirectory, int warmupFrames, int measuredFrames) {
        return run(path, biosDirectory, warmupFrames, measuredFrames, null, null);
    }

    static int run(Path path, String biosDirectory, int warmupFrames, int measuredFrames,
                   Path csvOut, Path textOut) {
        RomImage rom;
        try {
            rom = loadRom(path);
        } catch (IOException e) {
            System.err.println(e.getMessage());
            return 1;
        }
        try (Console console = open(rom, biosDirectory)) {
            Result res = measure(rom, console, warmupFrames, measuredFrames, true);
            printSummary(rom, res);
            printJitAndThreadSummary(console);
            if (csvOut != null && res.stageSnapshot() != null) {
                if (csvOut.getParent() != null) Files.createDirectories(csvOut.getParent());
                try (var w = Files.newBufferedWriter(csvOut, StandardCharsets.UTF_8)) {
                    FrameStageMetrics.writeCsv(res.stageSnapshot(), w);
                }
                System.out.println("  Relatório CSV   : " + csvOut.toAbsolutePath());
            }
            if (textOut != null && res.stageSummary() != null) {
                if (textOut.getParent() != null) Files.createDirectories(textOut.getParent());
                Files.writeString(textOut, FrameStageMetrics.formatStageTable(res.stageSummary()), StandardCharsets.UTF_8);
                System.out.println("  Relatório texto : " + textOut.toAbsolutePath());
            }
            return 0;
        } catch (IOException | RuntimeException e) {
            System.err.println("Falha ao executar o benchmark: " + e.getMessage());
            return 1;
        }
    }

    static RomImage loadRom(Path path) throws IOException {
        if (!RomLoader.isZip(path)) {
            return RomLoader.load(path);
        }
        List<String> entries = RomLoader.listZipEntries(path);
        if (entries.size() != 1) {
            throw new IOException("O .zip tem " + entries.size()
                    + " ROMs. Use uma ROM solta ou um .zip com uma única entrada: " + String.join(", ", entries));
        }
        return RomLoader.loadZipEntry(path, entries.get(0));
    }

    static Console open(RomImage rom, String biosDirectory) throws IOException {
        BiosSettings bios = new BiosSettings(biosDirectory);
        Console opened = switch (rom.type()) {
            case GBA -> new GbaConsole(rom, bios.pathFor(rom.type()));
            case GBC -> new GbcConsole(rom, bios.pathFor(rom.type()));
            case NES -> new NesConsole(rom);
            case NDS -> {
                Path folder = bios.firmwareDirectoryFor(rom.type());
                try (var archive = new DsBiosArchive(folder)) {
                    yield new NdsConsole(rom, folder, archive::read, 0);
                }
            }
            case N64 -> new N64Console(rom, bios.firmwareDirectoryFor(rom.type()), N64Console.SaveType.AUTO);
            case GAMECUBE -> new GameCubeConsole(rom, bios.firmwareDirectoryFor(rom.type()));
            case N3DS -> new N3dsConsole(rom, bios.firmwareDirectoryFor(rom.type()));
        };
        OpenGlBackendFactory.attachIfEnabled(opened);
        return opened;
    }

    static Result measure(RomImage rom, Console console, int warmupFrames, int measuredFrames, boolean printBlocks) {
        int width = console.video().width();
        int height = console.video().height();
        int[] pixels = new int[width * height];
        short[] pcm = new short[PCM_SAMPLES];
        ByteBuffer frame = ByteBuffer.allocate(pixels.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        EnvironmentInfo env = EnvironmentInfo.detect();

        if (printBlocks) {
            System.out.println("TouEmu benchmark (Marco 1)");
            System.out.println("  Ambiente        : " + env.cpu() + " | GPU: " + env.gpu()
                    + (env.ramGiB() > 0 ? String.format(Locale.ROOT, " | RAM: %.1f GiB", env.ramGiB()) : ""));
            System.out.println("  Sistema / Java  : " + env.os() + " | Java " + env.javaVersion() + " (" + env.javaVm() + ")");
            System.out.println("  ROM             : " + rom.fileName() + "  [" + rom.type() + "]");
            System.out.println("  Arquivo         : " + rom.path());
            System.out.println("  Vídeo           : " + width + " x " + height);
            System.out.println("  Renderizador    : " + OpenGlBackendFactory.activeBackendLabel(console));
            System.out.printf(Locale.ROOT, "  Cadência nativa : %.2f Hz | Áudio: %d Hz (%d ch)%n",
                    console.frameRate(), console.audio().sampleRate(), console.audio().channels());
            System.out.println("  Aquecimento     : " + warmupFrames + " quadros");
            System.out.println("  Medição         : " + measuredFrames + " quadros em blocos de " + BLOCK_FRAMES);
            System.out.println();
        }

        long heapBefore = usedHeap();
        long heapPeak = heapBefore;
        for (int frameNumber = 0; frameNumber < warmupFrames; frameNumber++) {
            render(console, pixels, pcm);
        }

        FrameStageMetrics stageMetrics = new FrameStageMetrics(measuredFrames);
        stageMetrics.reset(console.frameRate());
        FrameStageCollector stageCollector = new FrameStageCollector();
        stageCollector.attach(console, true);

        long[] frameDurations = new long[measuredFrames];
        long[] inputLatencies = new long[measuredFrames];
        double nativeRate = console.frameRate() > 0 ? console.frameRate() : 60.0;
        double targetFrameSeconds = 1.0 / nativeRate;
        double expectedSamplesPerFrame = (console.audio().sampleRate() * console.audio().channels()) / nativeRate;
        // Real-time audio buffer model matching desktop AudioOutput (~50 ms cushion + +/-0.5% DRC).
        int ch = Math.max(1, console.audio().channels());
        int targetFrames = (int) Math.round((expectedSamplesPerFrame / ch) * 3.0);
        int maxFrames = Math.max(targetFrames * 3, console.audio().sampleRate() / 6);
        DynamicRateControl drc = new DynamicRateControl(maxFrames, targetFrames);
        double audioBufferLevel = targetFrames * (double) ch;
        double audioBufferMax = maxFrames * (double) ch;
        double simRealTimeSec = 0.0;
        double simDeadlineSec = 0.0;
        int audioUnderruns = 0;
        long totalAudioSamples = 0;

        long gcCountBefore = totalGcCount();
        long gcTimeBefore = totalGcTimeMs();
        CRC32 checksum = new CRC32();
        int samples = 0;
        long cpuBefore = processCpuNanos();
        long startedAt = System.nanoTime();
        long blockStartedAt = startedAt;
        int inBlock = 0;
        int block = 0;
        Input input = console.input();

        for (int i = 0; i < measuredFrames; i++) {
            long tInput = System.nanoTime();
            // Probe input delivery overhead right before frame execution (neutral read/write, does not alter gameplay)
            if (input != null) {
                input.setPressed(Input.Button.SELECT, input.isPressed(Input.Button.SELECT));
            }
            stageCollector.beginFrame(console);
            long t0 = System.nanoTime();
            console.runFrame();
            long t1 = System.nanoTime();
            stageCollector.recordRunWall(t1 - t0);
            stageCollector.beginPresent();
            console.video().copyArgbTo(pixels);
            long t2 = System.nanoTime();
            stageCollector.endPresent(t2 - t1);
            int producedThisFrame = 0;
            int drained;
            while ((drained = console.audio().drainSamples(pcm)) > 0) {
                producedThisFrame += drained;
            }
            long t3 = System.nanoTime();
            stageCollector.recordAudioDrain(t3 - t2);

            long frameElapsed = t3 - tInput;
            frameDurations[i] = frameElapsed;
            inputLatencies[i] = t2 - tInput;
            totalAudioSamples += producedThisFrame;

            // Accurate 1x real-time audio model matching EmulationLoop deadline pacing + +/-0.5% DRC:
            // When frames finish ahead of deadline, the emulator sleeps until deadline; after a brief
            // spike, subsequent fast frames catch up to the deadline instead of permanently draining.
            double elapsedSec = frameElapsed / 1e9;
            double prevSimTime = simRealTimeSec;
            simDeadlineSec += targetFrameSeconds;
            simRealTimeSec = Math.max(simRealTimeSec + elapsedSec, simDeadlineSec);
            // Cap catch-up lag at 4 frames (matching EmulationLoop resync after severe stalls)
            if (simRealTimeSec - simDeadlineSec > targetFrameSeconds * 4.0) {
                simDeadlineSec = simRealTimeSec;
            }
            double wallDeltaSec = simRealTimeSec - prevSimTime;
            double drcRatio = drc.update((int) Math.round(audioBufferLevel / ch));
            double consumed = (console.audio().sampleRate() * (double) ch) * wallDeltaSec * drcRatio;
            audioBufferLevel = Math.min(audioBufferMax, audioBufferLevel + producedThisFrame) - consumed;
            if (audioBufferLevel < 0.0) {
                audioUnderruns++;
                drc.recordUnderrun();
                audioBufferLevel = 0.0;
            }

            stageCollector.endFrame(console, stageMetrics);

            inBlock++;
            if (inBlock == BLOCK_FRAMES || i + 1 == measuredFrames) {
                long now = System.nanoTime();
                block++;
                long curHeap = usedHeap();
                if (curHeap > heapPeak) heapPeak = curHeap;
                if (printBlocks) {
                    System.out.printf(Locale.ROOT, "  Bloco %2d: %8.2f FPS%n",
                            block, inBlock * 1e9 / Math.max(1L, now - blockStartedAt));
                }
                frame.clear();
                frame.asIntBuffer().put(pixels);
                checksum.update(frame.array(), 0, frame.capacity());
                samples++;
                blockStartedAt = now;
                inBlock = 0;
            }
        }
        long finishedAt = System.nanoTime();
        long cpuAfter = processCpuNanos();
        long gcCountDelta = Math.max(0L, totalGcCount() - gcCountBefore);
        long gcTimeDelta = Math.max(0L, totalGcTimeMs() - gcTimeBefore);
        long heapAfter = usedHeap();
        if (heapAfter > heapPeak) heapPeak = heapAfter;

        stageCollector.detach(console);
        FrameStageMetrics.Snapshot stageSnap = stageMetrics.snapshot();
        FrameStageMetrics.Summary stageSum = FrameStageMetrics.summarize(stageSnap);
        double cpuAvgMs = stageSum.stageAvgMs()[FrameStageMetrics.Stage.CPU.ordinal()]
                + stageSum.stageAvgMs()[FrameStageMetrics.Stage.GC.ordinal()];
        double videoAvgMs = stageSum.stageAvgMs()[FrameStageMetrics.Stage.GPU_CMD.ordinal()]
                + stageSum.stageAvgMs()[FrameStageMetrics.Stage.TEXTURE_UPLOAD.ordinal()]
                + stageSum.stageAvgMs()[FrameStageMetrics.Stage.SHADER_COMPILE.ordinal()]
                + stageSum.stageAvgMs()[FrameStageMetrics.Stage.FB_READBACK.ordinal()]
                + stageSum.stageAvgMs()[FrameStageMetrics.Stage.PRESENT.ordinal()];
        double audioAvgMs = stageSum.stageAvgMs()[FrameStageMetrics.Stage.AUDIO.ordinal()];

        double seconds = Math.max(1e-9, (finishedAt - startedAt) / 1e9);
        double avgFps = measuredFrames / seconds;

        // Compute 1% low FPS, p99 and max frame time from sorted per-frame durations
        Arrays.sort(frameDurations);
        int slowCount = Math.max(1, measuredFrames / 100);
        long slowSum = 0;
        for (int k = measuredFrames - slowCount; k < measuredFrames; k++) {
            slowSum += frameDurations[k];
        }
        double slowAvgSec = (slowSum / (double) slowCount) / 1e9;
        double onePercentLowFps = slowAvgSec > 0.0 ? (1.0 / slowAvgSec) : avgFps;
        double p99FrameMs = frameDurations[Math.min(measuredFrames - 1, (int) Math.ceil(measuredFrames * 0.99) - 1)] / 1e6;
        double maxFrameMs = frameDurations[measuredFrames - 1] / 1e6;

        // Compute input-to-frame processing latency (average and p99)
        long latSum = 0;
        for (long l : inputLatencies) latSum += l;
        Arrays.sort(inputLatencies);
        double inputLatAvgMs = (latSum / (double) measuredFrames) / 1e6;
        double inputLatP99Ms = inputLatencies[Math.min(measuredFrames - 1, (int) Math.ceil(measuredFrames * 0.99) - 1)] / 1e6;
        double pipelineLatencyMs = inputLatAvgMs + (1000.0 / nativeRate);

        boolean nativeBundled = console instanceof GbaConsole || console instanceof GbcConsole || console instanceof NesConsole;
        long cpuHash = cpuStateHash(console);
        boolean hasCpuHash = console instanceof NdsConsole || console instanceof N64Console
                || console instanceof GameCubeConsole || console instanceof N3dsConsole;
        long cpuNanos = cpuAfter < 0 || cpuBefore < 0 ? -1 : cpuAfter - cpuBefore;

        return new Result(
                rom.type(),
                rom.fileName(),
                width,
                height,
                nativeRate,
                warmupFrames,
                measuredFrames,
                seconds,
                avgFps,
                onePercentLowFps,
                p99FrameMs,
                maxFrameMs,
                cpuAvgMs,
                videoAvgMs,
                audioAvgMs,
                nativeBundled,
                audioUnderruns,
                totalAudioSamples / (double) measuredFrames,
                expectedSamplesPerFrame,
                inputLatAvgMs,
                inputLatP99Ms,
                pipelineLatencyMs,
                heapBefore / 1048576.0,
                heapAfter / 1048576.0,
                heapPeak / 1048576.0,
                gcCountDelta,
                gcTimeDelta,
                checksum.getValue(),
                samples,
                cpuHash,
                hasCpuHash,
                cpuNanos,
                env,
                stageSum,
                stageSnap
        );
    }

    private static void printSummary(RomImage rom, Result r) {
        double totalComp = Math.max(1e-6, r.cpuMsPerFrame() + r.videoMsPerFrame() + r.audioMsPerFrame());
        System.out.println();
        System.out.printf(Locale.ROOT, "  FPS médio       : %.2f FPS  (%.1f%% do nativo; %d quadros em %.3f s)%n",
                r.avgFps(), 100.0 * r.avgFps() / r.nativeFrameRate(), r.measuredFrames(), r.totalSeconds());
        System.out.printf(Locale.ROOT, "  1%% mais lento   : %.2f FPS  (p99: %.2f ms | máx: %.2f ms)%n",
                r.onePercentLowFps(), r.p99FrameMs(), r.maxFrameMs());
        System.out.printf(Locale.ROOT, "  Tempo por comp. : CPU %.2f ms/q (%.1f%%) | Vídeo %.2f ms/q (%.1f%%) | Áudio %.2f ms/q (%.1f%%)%s%n",
                r.cpuMsPerFrame(), 100.0 * r.cpuMsPerFrame() / totalComp,
                r.videoMsPerFrame(), 100.0 * r.videoMsPerFrame() / totalComp,
                r.audioMsPerFrame(), 100.0 * r.audioMsPerFrame() / totalComp,
                r.nativeBundledTiming() ? "  [núcleo nativo C inclui CPU+PPU+APU em CPU]" : "");
        System.out.printf(Locale.ROOT, "  Áudio (underrun): %d travamentos simulados em 1x  (%.1f amostras/q vs %.1f esperadas)%n",
                r.audioUnderruns(), r.audioSamplesPerFrame(), r.expectedAudioSamplesPerFrame());
        System.out.printf(Locale.ROOT, "  Latência entrada: %.2f ms proc (p99: %.2f ms) | %.2f ms pipeline 1x%n",
                r.inputLatencyAvgMs(), r.inputLatencyP99Ms(), r.pipelineLatencyMs());
        if (r.processCpuNanos() < 0) {
            System.out.println("  CPU do processo : indisponível nesta plataforma");
        } else {
            System.out.printf(Locale.ROOT, "  CPU do processo : %.3f s  (%.1f%% de um núcleo)%n",
                    r.processCpuNanos() / 1e9, 100.0 * (r.processCpuNanos() / 1e9) / r.totalSeconds());
        }
        System.out.printf(Locale.ROOT, "  Memória (heap)  : %.1f MiB antes, %.1f MiB depois, %.1f MiB pico | GC: %d coletas (%d ms)%n",
                r.heapBeforeMiB(), r.heapAfterMiB(), r.heapPeakMiB(), r.gcCount(), r.gcTimeMs());
        System.out.printf(Locale.ROOT, "  Checksum quadro : 0x%08x  (%d amostras)%n", r.frameChecksum(), r.checksumSamples());
        if (r.hasCpuStateHash()) {
            System.out.printf(Locale.ROOT, "  Estado CPU      : 0x%016x%n", r.cpuStateHash());
        }
        if (r.stageSummary() != null) {
            System.out.printf(Locale.ROOT, "  Picos >2x       : %d / %d quadros (%.2f%%, limiar > %.2f ms)%n",
                    r.stageSummary().spikesOver2xCount(), r.stageSummary().frameCount(),
                    r.stageSummary().spikesOver2xPercent(), r.stageSummary().targetFrameMs() * 2.0);
            System.out.println();
            System.out.print(FrameStageMetrics.formatStageTable(r.stageSummary()));
        }
    }

    private static void printJitAndThreadSummary(Console console) {
        org.example.touemu.core.JitStats.Snapshot js = null;
        ConsoleType type = null;
        if (console instanceof NdsConsole ds) { js = ds.jitStats(); type = ConsoleType.NDS; }
        else if (console instanceof N64Console n64) { js = n64.jitStats(); type = ConsoleType.N64; }
        else if (console instanceof GameCubeConsole gc) { js = gc.jitStats(); type = ConsoleType.GAMECUBE; }
        else if (console instanceof N3dsConsole n3ds) { js = n3ds.jitStats(); type = ConsoleType.N3DS; }
        if (js != null) {
            System.out.println("  JIT / Blocos    : " + js.formatSummary());
        }
        org.example.touemu.core.NativeVulkan.Info vk = org.example.touemu.core.NativeVulkan.probe();
        org.example.touemu.core.HardwareProfile.Spec hw =
                org.example.touemu.core.HardwareProfile.detectWithGpu(org.example.touemu.core.GpuRendererConfig.activeGpuName());
        System.out.println("  Perfil hardware : " + hw.summary());
        if (type != null) {
            System.out.println("  Ajuste console  : " + hw.tuningFor(type).summary());
        }
        System.out.println("  Vulkan nativo   : " + vk.summary());
        System.out.println("  Política threads: " + org.example.touemu.core.CoreThreadPolicy.summary());
    }

    private static long cpuStateHash(Console console) {
        if (console instanceof NdsConsole ds) return ds.cpuStateHash();
        if (console instanceof N64Console n64) return n64.cpuStateHash();
        if (console instanceof GameCubeConsole gc) return gc.cpuStateHash();
        if (console instanceof N3dsConsole n3ds) return n3ds.cpuStateHash();
        return 0L;
    }

    private static void render(Console console, int[] pixels, short[] pcm) {
        console.runFrame();
        console.video().copyArgbTo(pixels);
        while (console.audio().drainSamples(pcm) > 0) {
            // Drain PCM produced during warmup.
        }
    }

    private static long usedHeap() {
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    private static long totalGcCount() {
        long sum = 0;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = bean.getCollectionCount();
            if (c > 0) sum += c;
        }
        return sum;
    }

    private static long totalGcTimeMs() {
        long sum = 0;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            long t = bean.getCollectionTime();
            if (t > 0) sum += t;
        }
        return sum;
    }

    private static long processCpuNanos() {
        try {
            return ProcessHandle.current().info().totalCpuDuration().map(Duration::toNanos).orElse(-1L);
        } catch (UnsupportedOperationException | SecurityException e) {
            return -1L;
        }
    }
}
