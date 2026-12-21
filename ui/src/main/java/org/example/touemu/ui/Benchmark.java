package org.example.touemu.ui;

import org.example.touemu.core.Console;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gba.GbaConsole;
import org.example.touemu.gbc.GbcConsole;
import org.example.touemu.gamecube.GameCubeConsole;
import org.example.touemu.n3ds.N3dsConsole;
import org.example.touemu.n64.N64Console;
import org.example.touemu.nds.NdsConsole;
import org.example.touemu.nes.NesConsole;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.zip.CRC32;

/**
 * Benchmark de quadros sem interface, para comparar uma rodada antes e depois de uma otimização.
 * Reproduz o método das rodadas anteriores: aquecimento, depois a emulação sem limite de
 * velocidade, copiando a imagem e drenando o PCM a cada quadro.
 */
final class Benchmark {
    static final int DEFAULT_WARMUP_FRAMES = 120;
    static final int DEFAULT_MEASURED_FRAMES = 1200;
    private static final int BLOCK_FRAMES = 120;
    private static final int PCM_SAMPLES = 8192;

    private Benchmark() {
    }

    /** Executa o benchmark e devolve o código de saída do processo. */
    static int run(Path path, String biosDirectory, int warmupFrames, int measuredFrames) {
        RomImage rom;
        try {
            rom = loadRom(path);
        } catch (IOException e) {
            System.err.println(e.getMessage());
            return 1;
        }
        try (Console console = open(rom, biosDirectory)) {
            return measure(rom, console, warmupFrames, measuredFrames);
        } catch (IOException | RuntimeException e) {
            System.err.println("Falha ao executar o benchmark: " + e.getMessage());
            return 1;
        }
    }

    private static RomImage loadRom(Path path) throws IOException {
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

    private static Console open(RomImage rom, String biosDirectory) throws IOException {
        BiosSettings bios = new BiosSettings(biosDirectory);
        return switch (rom.type()) {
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
    }

    private static int measure(RomImage rom, Console console, int warmupFrames, int measuredFrames) {
        int width = console.video().width();
        int height = console.video().height();
        int[] pixels = new int[width * height];
        short[] pcm = new short[PCM_SAMPLES];
        ByteBuffer frame = ByteBuffer.allocate(pixels.length * 4).order(ByteOrder.LITTLE_ENDIAN);

        System.out.println("TouEmu benchmark");
        System.out.println("  ROM             : " + rom.fileName() + "  [" + rom.type() + "]");
        System.out.println("  Arquivo         : " + rom.path());
        System.out.println("  Vídeo           : " + width + " x " + height);
        System.out.printf(Locale.ROOT, "  Cadência nativa : %.2f Hz%n", console.frameRate());
        System.out.println("  Aquecimento     : " + warmupFrames + " quadros");
        System.out.println("  Medição         : " + measuredFrames + " quadros em blocos de " + BLOCK_FRAMES);
        System.out.println();

        long heapBefore = usedHeap();
        for (int frameNumber = 0; frameNumber < warmupFrames; frameNumber++) {
            render(console, pixels, pcm);
        }

        if (console instanceof NdsConsole ds) ds.setComponentTiming(true);
        else if (console instanceof N64Console n64) n64.setComponentTiming(true);

        CRC32 checksum = new CRC32();
        int samples = 0;
        long cpuComponentNanos = 0;
        long videoComponentNanos = 0;
        long audioComponentNanos = 0;
        long cpuBefore = processCpuNanos();
        long startedAt = System.nanoTime();
        long blockStartedAt = startedAt;
        int inBlock = 0;
        int block = 0;
        for (int frameNumber = 1; frameNumber <= measuredFrames; frameNumber++) {
            long t0 = System.nanoTime();
            console.runFrame();
            long t1 = System.nanoTime();
            console.video().copyArgbTo(pixels);
            long t2 = System.nanoTime();
            while (console.audio().drainSamples(pcm) > 0) {
                // Drain every sample produced in this frame.
            }
            long t3 = System.nanoTime();
            long internalAudio = takeInternalAudioNanos(console);
            long internalVideo = takeInternalVideoNanos(console);
            long runNanos = t1 - t0;
            cpuComponentNanos += Math.max(0L, runNanos - internalAudio - internalVideo);
            videoComponentNanos += internalVideo + (t2 - t1);
            audioComponentNanos += internalAudio + (t3 - t2);
            inBlock++;
            if (inBlock == BLOCK_FRAMES || frameNumber == measuredFrames) {
                long now = System.nanoTime();
                block++;
                System.out.printf(Locale.ROOT, "  Bloco %2d: %8.2f FPS%n", block, inBlock * 1e9 / (now - blockStartedAt));
                // Amostra a imagem no fim de cada bloco para detectar regressão visual.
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

        if (console instanceof NdsConsole ds) ds.setComponentTiming(false);
        else if (console instanceof N64Console n64) n64.setComponentTiming(false);

        double seconds = (finishedAt - startedAt) / 1e9;
        double totalComponent = Math.max(1.0, (double) (cpuComponentNanos + videoComponentNanos + audioComponentNanos));
        System.out.println();
        System.out.printf(Locale.ROOT, "  Média           : %.2f FPS  (%d quadros em %.3f s)%n",
                measuredFrames / seconds, measuredFrames, seconds);
        System.out.printf(Locale.ROOT, "  Tempo por comp. : CPU %.2f ms/q (%.1f%%) | Vídeo %.2f ms/q (%.1f%%) | Áudio %.2f ms/q (%.1f%%)%n",
                cpuComponentNanos / 1e6 / measuredFrames, 100.0 * cpuComponentNanos / totalComponent,
                videoComponentNanos / 1e6 / measuredFrames, 100.0 * videoComponentNanos / totalComponent,
                audioComponentNanos / 1e6 / measuredFrames, 100.0 * audioComponentNanos / totalComponent);
        long cpuNanos = cpuAfter < 0 || cpuBefore < 0 ? -1 : cpuAfter - cpuBefore;
        if (cpuNanos < 0) {
            System.out.println("  CPU do processo : indisponível nesta plataforma");
        } else {
            System.out.printf(Locale.ROOT, "  CPU do processo : %.3f s  (%.1f%% de um núcleo)%n",
                    cpuNanos / 1e9, 100.0 * cpuNanos / (finishedAt - startedAt));
        }
        System.out.printf(Locale.ROOT, "  Memória (heap)  : %.1f MiB antes, %.1f MiB depois%n",
                heapBefore / 1048576.0, usedHeap() / 1048576.0);
        System.out.printf(Locale.ROOT, "  Checksum quadro : 0x%08x  (%d amostras)%n", checksum.getValue(), samples);
        if (console instanceof NdsConsole ds) {
            System.out.printf(Locale.ROOT, "  Estado CPU      : 0x%016x%n", ds.cpuStateHash());
        } else if (console instanceof N64Console n64) {
            System.out.printf(Locale.ROOT, "  Estado CPU      : 0x%016x%n", n64.cpuStateHash());
        }
        return 0;
    }

    private static long takeInternalAudioNanos(Console console) {
        if (console instanceof NdsConsole ds) return ds.takeAudioAdvanceNanos();
        if (console instanceof N64Console n64) return n64.takeAudioAdvanceNanos();
        return 0L;
    }

    private static long takeInternalVideoNanos(Console console) {
        if (console instanceof NdsConsole ds) return ds.takeVideoRenderNanos();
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

    private static long processCpuNanos() {
        try {
            return ProcessHandle.current().info().totalCpuDuration().map(Duration::toNanos).orElse(-1L);
        } catch (UnsupportedOperationException | SecurityException e) {
            return -1L;
        }
    }
}
