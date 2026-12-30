// SPDX-License-Identifier: MIT
package org.emu.core;

import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;

/**
 * Zero-allocation ring buffer of per-frame stage timings (up to 10 seconds of history by default)
 * shared across desktop and Android. Tracks 9 stages per frame, computes FPS, 1% low, p99,
 * spikes above 2x target frame time, CSV export, and automatic "principal culpado por cena" reports.
 */
public final class FrameStageMetrics {
    public enum Stage {
        CPU("CPU", "Emulação da CPU", false),
        GPU_CMD("Comandos GPU", "Tradução de comandos gráficos", false),
        GPU_REAL("GPU real", "Tempo real na GPU (OpenGL)", true),
        TEXTURE_UPLOAD("Texturas", "Envio de texturas", false),
        SHADER_COMPILE("Shaders", "Compilação de shaders", false),
        FB_READBACK("Readback FB", "Leitura de framebuffer (GPU→CPU)", false),
        AUDIO("Áudio", "Áudio (DSP/mixer/saída)", false),
        GC("GC", "Coleta de lixo (JVM)", false),
        PRESENT("Apresentação", "Apresentação na tela", false);

        public static final int COUNT = values().length;
        private final String shortLabel;
        private final String description;
        private final boolean asyncGpu;

        Stage(String shortLabel, String description, boolean asyncGpu) {
            this.shortLabel = shortLabel;
            this.description = description;
            this.asyncGpu = asyncGpu;
        }

        public String shortLabel() { return shortLabel; }
        public String description() { return description; }
        /** True when measured asynchronously on the GPU hardware clock (overlaps CPU stages). */
        public boolean isAsyncGpu() { return asyncGpu; }
    }

    public record CulpritReport(
            Stage primaryAvgCulprit,
            double primaryAvgMs,
            double primaryAvgPercent,
            Stage primarySpikeCulprit,
            double primarySpikeMs,
            double primarySpikePercent,
            String headline,
            String recommendation
    ) { }

    public record Summary(
            int frameCount,
            double targetFrameRate,
            double targetFrameMs,
            double avgFps,
            double onePercentLowFps,
            double avgFrameMs,
            double p99FrameMs,
            double maxFrameMs,
            int spikesOver2xCount,
            double spikesOver2xPercent,
            double[] stageAvgMs,
            double[] stageMaxMs,
            double[] stageSpikeAvgMs,
            double[] stagePercentOfFrame,
            CulpritReport culprit
    ) { }

    /** Immutable snapshot of ordered recent frames for thread-safe UI painting and CSV export. */
    public record Snapshot(
            int count,
            double targetFrameRate,
            long targetFrameNs,
            long[] totalNs,
            long[][] stageNs,
            int[] inputMasks
    ) { }

    public static final int DEFAULT_CAPACITY = 600; // 10 seconds at 60 Hz

    private final int capacity;
    private final long[] totalNs;
    private final long[][] stageNs;
    private final int[] inputMasks;
    private double targetFrameRate = 60.0;
    private long targetFrameNs = Math.round(1_000_000_000.0 / 60.0);
    private int writeIndex;
    private int count;

    public FrameStageMetrics() {
        this(DEFAULT_CAPACITY);
    }

    public FrameStageMetrics(int capacity) {
        this.capacity = Math.max(16, capacity);
        this.totalNs = new long[this.capacity];
        this.stageNs = new long[Stage.COUNT][this.capacity];
        this.inputMasks = new int[this.capacity];
    }

    public synchronized void reset(double targetFrameRate) {
        this.targetFrameRate = targetFrameRate > 1.0 ? targetFrameRate : 60.0;
        this.targetFrameNs = Math.round(1_000_000_000.0 / this.targetFrameRate);
        this.writeIndex = 0;
        this.count = 0;
    }

    public synchronized double targetFrameRate() {
        return targetFrameRate;
    }

    public synchronized int count() {
        return count;
    }

    /**
     * Records a single frame's stage timings in nanoseconds (zero heap allocations).
     */
    public synchronized void record(
            long totalFrameNs,
            long cpuNs,
            long gpuCmdNs,
            long gpuRealNs,
            long textureUploadNs,
            long shaderCompileNs,
            long fbReadbackNs,
            long audioNs,
            long gcNs,
            long presentNs,
            int inputMask
    ) {
        int idx = writeIndex;
        totalNs[idx] = Math.max(0L, totalFrameNs);
        stageNs[Stage.CPU.ordinal()][idx] = Math.max(0L, cpuNs);
        stageNs[Stage.GPU_CMD.ordinal()][idx] = Math.max(0L, gpuCmdNs);
        stageNs[Stage.GPU_REAL.ordinal()][idx] = Math.max(0L, gpuRealNs);
        stageNs[Stage.TEXTURE_UPLOAD.ordinal()][idx] = Math.max(0L, textureUploadNs);
        stageNs[Stage.SHADER_COMPILE.ordinal()][idx] = Math.max(0L, shaderCompileNs);
        stageNs[Stage.FB_READBACK.ordinal()][idx] = Math.max(0L, fbReadbackNs);
        stageNs[Stage.AUDIO.ordinal()][idx] = Math.max(0L, audioNs);
        stageNs[Stage.GC.ordinal()][idx] = Math.max(0L, gcNs);
        stageNs[Stage.PRESENT.ordinal()][idx] = Math.max(0L, presentNs);
        inputMasks[idx] = inputMask;
        writeIndex = (idx + 1) % capacity;
        if (count < capacity) {
            count++;
        }
    }

    /** Copies the ordered history (oldest -> newest) for UI painting, CSV export, or scene capture. */
    public synchronized Snapshot snapshot() {
        int n = count;
        long[] tot = new long[n];
        long[][] stages = new long[Stage.COUNT][n];
        int[] masks = new int[n];
        int start = (writeIndex - n + capacity) % capacity;
        for (int i = 0; i < n; i++) {
            int src = (start + i) % capacity;
            tot[i] = totalNs[src];
            masks[i] = inputMasks[src];
            for (int s = 0; s < Stage.COUNT; s++) {
                stages[s][i] = stageNs[s][src];
            }
        }
        return new Snapshot(n, targetFrameRate, targetFrameNs, tot, stages, masks);
    }

    /** Computes summary statistics and automatic culprit report over all recorded frames. */
    public Summary summarize() {
        return summarize(snapshot());
    }

    public static Summary summarize(Snapshot snap) {
        int n = snap.count();
        double targetRate = snap.targetFrameRate();
        double targetMs = 1000.0 / targetRate;
        if (n == 0) {
            CulpritReport emptyCulprit = new CulpritReport(
                    Stage.CPU, 0, 0, Stage.CPU, 0, 0,
                    "Sem quadros medidos.", "Execute a emulação antes de analisar.");
            return new Summary(0, targetRate, targetMs, 0, 0, 0, 0, 0, 0, 0,
                    new double[Stage.COUNT], new double[Stage.COUNT],
                    new double[Stage.COUNT], new double[Stage.COUNT], emptyCulprit);
        }

        long[] sortedTotal = Arrays.copyOf(snap.totalNs(), n);
        Arrays.sort(sortedTotal);
        long sumTotal = 0L;
        long spikeThresholdNs = snap.targetFrameNs() * 2L;
        int spikeCount = 0;

        long[] stageSum = new long[Stage.COUNT];
        long[] stageMax = new long[Stage.COUNT];
        long[] stageSpikeSum = new long[Stage.COUNT];
        long spikeTotalSum = 0L;

        for (int i = 0; i < n; i++) {
            long tot = snap.totalNs()[i];
            sumTotal += tot;
            boolean isSpike = tot > spikeThresholdNs;
            if (isSpike) {
                spikeCount++;
                spikeTotalSum += tot;
            }
            for (int s = 0; s < Stage.COUNT; s++) {
                long v = snap.stageNs()[s][i];
                stageSum[s] += v;
                if (v > stageMax[s]) stageMax[s] = v;
                if (isSpike) stageSpikeSum[s] += v;
            }
        }

        double avgFrameMs = (sumTotal / (double) n) / 1e6;
        double avgFps = avgFrameMs > 1e-6 ? 1000.0 / avgFrameMs : 0.0;
        int slowCount = Math.max(1, n / 100);
        long slowSum = 0L;
        for (int i = n - slowCount; i < n; i++) {
            slowSum += sortedTotal[i];
        }
        double slowAvgMs = (slowSum / (double) slowCount) / 1e6;
        double onePercentLow = slowAvgMs > 1e-6 ? 1000.0 / slowAvgMs : avgFps;
        double p99Ms = sortedTotal[Math.min(n - 1, (int) Math.ceil(n * 0.99) - 1)] / 1e6;
        double maxMs = sortedTotal[n - 1] / 1e6;
        double spikePct = (100.0 * spikeCount) / n;

        double[] avgMs = new double[Stage.COUNT];
        double[] maxStageMs = new double[Stage.COUNT];
        double[] spikeAvgMs = new double[Stage.COUNT];
        double[] pctOfFrame = new double[Stage.COUNT];
        double denom = Math.max(1e-6, avgFrameMs);
        double spikeDenom = spikeCount > 0 ? Math.max(1e-6, (spikeTotalSum / (double) spikeCount) / 1e6) : denom;

        for (int s = 0; s < Stage.COUNT; s++) {
            avgMs[s] = (stageSum[s] / (double) n) / 1e6;
            maxStageMs[s] = stageMax[s] / 1e6;
            spikeAvgMs[s] = spikeCount > 0 ? (stageSpikeSum[s] / (double) spikeCount) / 1e6 : 0.0;
            pctOfFrame[s] = (100.0 * avgMs[s]) / denom;
        }

        // Identify primary culprit on average (CPU-side stages, or GPU_REAL if GPU exceeds CPU total)
        Stage primaryAvg = Stage.CPU;
        double bestAvg = -1.0;
        for (Stage st : Stage.values()) {
            if (st.isAsyncGpu()) continue;
            double v = avgMs[st.ordinal()];
            if (v > bestAvg) {
                bestAvg = v;
                primaryAvg = st;
            }
        }
        if (avgMs[Stage.GPU_REAL.ordinal()] > Math.max(bestAvg, targetMs * 0.85)) {
            primaryAvg = Stage.GPU_REAL;
            bestAvg = avgMs[Stage.GPU_REAL.ordinal()];
        }
        double primaryAvgPct = pctOfFrame[primaryAvg.ordinal()];

        // Identify primary culprit during >2x spikes (or fall back to max-spike stage if no >2x spikes)
        Stage primarySpike = primaryAvg;
        double bestSpike = -1.0;
        if (spikeCount > 0) {
            for (Stage st : Stage.values()) {
                if (st.isAsyncGpu()) continue;
                double v = spikeAvgMs[st.ordinal()];
                if (v > bestSpike) {
                    bestSpike = v;
                    primarySpike = st;
                }
            }
            if (spikeAvgMs[Stage.GPU_REAL.ordinal()] > bestSpike) {
                primarySpike = Stage.GPU_REAL;
                bestSpike = spikeAvgMs[Stage.GPU_REAL.ordinal()];
            }
        } else {
            for (Stage st : Stage.values()) {
                if (st.isAsyncGpu()) continue;
                double v = maxStageMs[st.ordinal()];
                if (v > bestSpike) {
                    bestSpike = v;
                    primarySpike = st;
                }
            }
        }
        double primarySpikePct = spikeCount > 0
                ? (100.0 * bestSpike) / spikeDenom
                : (maxMs > 1e-6 ? (100.0 * bestSpike) / maxMs : 0.0);

        String headline = spikeCount > 0
                ? String.format(Locale.ROOT,
                "Principal culpado: %s na média (%.2f ms/q, %.1f%%) | nos picos >2x: %s (%.2f ms/q, %.1f%%)",
                primaryAvg.shortLabel(), bestAvg, primaryAvgPct,
                primarySpike.shortLabel(), bestSpike, primarySpikePct)
                : String.format(Locale.ROOT,
                "Principal culpado: %s (%.2f ms/q, %.1f%%) | 0 picos >2x (máx: %.2f ms, pico em %s)",
                primaryAvg.shortLabel(), bestAvg, primaryAvgPct, maxMs, primarySpike.shortLabel());

        String rec = recommendFor(spikeCount > 0 ? primarySpike : primaryAvg);

        CulpritReport culprit = new CulpritReport(
                primaryAvg, bestAvg, primaryAvgPct,
                primarySpike, bestSpike, primarySpikePct,
                headline, rec);

        return new Summary(n, targetRate, targetMs, avgFps, onePercentLow, avgFrameMs, p99Ms, maxMs,
                spikeCount, spikePct, avgMs, maxStageMs, spikeAvgMs, pctOfFrame, culprit);
    }

    private static String recommendFor(Stage stage) {
        return switch (stage) {
            case CPU -> "Reduzir custo de CPU emulada: otimizar JIT/ligação de blocos, idle skipping e separar thread da GPU.";
            case GPU_CMD -> "Reduzir custo por chamada de desenho na CPU: agrupar batches, mover transformação de vértices para GPU e usar UBO/VBO persistentes.";
            case GPU_REAL -> "Cena limitada pela GPU real: reduzir escala interna/MSAA ou simplificar shader pesado (preenchimento/neblina).";
            case TEXTURE_UPLOAD -> "Otimizar cache/hash de texturas, decodificar em thread de trabalho/GPU e usar buffers persistentes.";
            case SHADER_COMPILE -> "Compilar shaders assincronamente com uber-shader, pré-aquecer variantes previsíveis e usar cache binário em disco.";
            case FB_READBACK -> "Eliminar glReadPixels síncronos: manter cópias EFB/XFB/framebuffer na GPU e usar PBO assíncrono só quando a CPU precisar.";
            case AUDIO -> "Desacoplar decodificação de áudio/FMV e manter buffer com controle dinâmico da taxa (DRC).";
            case GC -> "Eliminar alocações no laço quente (comprovar com JFR) e ajustar coletor (G1 pausa baixa vs ZGC geracional).";
            case PRESENT -> "Reduzir cópia de pixels na apresentação (evitar conversões extras na CPU/EDT).";
        };
    }

    public static String csvHeader() {
        return "frame,total_ms,cpu_ms,gpu_cmd_ms,gpu_real_ms,tex_upload_ms,shader_compile_ms,fb_readback_ms,audio_ms,gc_ms,present_ms,spike_2x";
    }

    public static void writeCsv(Snapshot snap, Appendable out) throws IOException {
        out.append(csvHeader()).append('\n');
        long threshold = snap.targetFrameNs() * 2L;
        for (int i = 0; i < snap.count(); i++) {
            long tot = snap.totalNs()[i];
            out.append(String.format(Locale.ROOT,
                    "%d,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%d%n",
                    i,
                    tot / 1e6,
                    snap.stageNs()[Stage.CPU.ordinal()][i] / 1e6,
                    snap.stageNs()[Stage.GPU_CMD.ordinal()][i] / 1e6,
                    snap.stageNs()[Stage.GPU_REAL.ordinal()][i] / 1e6,
                    snap.stageNs()[Stage.TEXTURE_UPLOAD.ordinal()][i] / 1e6,
                    snap.stageNs()[Stage.SHADER_COMPILE.ordinal()][i] / 1e6,
                    snap.stageNs()[Stage.FB_READBACK.ordinal()][i] / 1e6,
                    snap.stageNs()[Stage.AUDIO.ordinal()][i] / 1e6,
                    snap.stageNs()[Stage.GC.ordinal()][i] / 1e6,
                    snap.stageNs()[Stage.PRESENT.ordinal()][i] / 1e6,
                    tot > threshold ? 1 : 0));
        }
    }

    public static String formatStageTable(Summary s) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT,
                "  %-15s | %9s | %7s | %9s | %12s%n",
                "Etapa", "Média(ms)", "% Quadro", "Máx(ms)", "Picos>2x(ms)"));
        sb.append("  ----------------+-----------+---------+-----------+-------------\n");
        for (Stage st : Stage.values()) {
            int i = st.ordinal();
            String suffix = st.isAsyncGpu() ? "*" : " ";
            sb.append(String.format(Locale.ROOT,
                    "  %-14s%s | %9.3f | %6.1f%% | %9.3f | %12.3f%n",
                    st.shortLabel(), suffix,
                    s.stageAvgMs()[i],
                    s.stagePercentOfFrame()[i],
                    s.stageMaxMs()[i],
                    s.stageSpikeAvgMs()[i]));
        }
        sb.append("  (* GPU real é medido de forma assíncrona no relógio da GPU via GL_TIME_ELAPSED)\n");
        sb.append("  ").append(s.culprit().headline()).append('\n');
        sb.append("  Diagnóstico     : ").append(s.culprit().recommendation()).append('\n');
        return sb.toString();
    }
}
