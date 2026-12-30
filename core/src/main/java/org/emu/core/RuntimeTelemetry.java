// SPDX-License-Identifier: MIT
package org.emu.core;

import java.util.List;
import java.util.Locale;

/**
 * Pure Java 17 (Android-safe, zero {@code java.lang.management} / LWJGL imports) telemetry data
 * contracts and formatting helpers for Marco A1: periodic 5-second runtime telemetry (heap,
 * metaspace, JVM code cache, GC pauses, allocation rate, JIT hidden classes, VMA memory stats,
 * GPU texture/shader/pipeline cache sizes, last Vulkan error, and subsystem queue/lock states).
 */
public final class RuntimeTelemetry {
    public static final long SAMPLE_INTERVAL_NANOS = 5_000_000_000L;
    public static final int HISTORY_CAPACITY = 12; // 12 x 5 s = 60 s window

    public record Sample(
            String timestamp,
            double uptimeSeconds,
            long heapUsedBytes,
            long heapCommittedBytes,
            long heapMaxBytes,
            long metaspaceUsedBytes,
            long metaspaceCommittedBytes,
            long codeCacheUsedBytes,
            long codeCacheCommittedBytes,
            long codeCacheMaxBytes,
            long gcTotalCount,
            long gcTotalTimeMs,
            long gcDeltaCount,
            long gcDeltaTimeMs,
            long gcMaxDeltaPauseMs,
            double allocRateMiBPerSec,
            int loadedClassCount,
            long unloadedClassCount,
            long jitHiddenLiveCount,
            long jitHiddenDefinedTotal,
            long jitHiddenUnloadedTotal,
            long jitHiddenBytesTotal,
            int consoleCompiledBlocks,
            GraphicsBackend.VmaMemoryStats vmaStats,
            GraphicsBackend.CacheStats gpuCacheStats,
            GraphicsBackend.GpuError lastVulkanError
    ) {
        public String oneLineSummary() {
            return String.format(Locale.ROOT,
                    "[%s t=%.0fs] Heap=%.1f/%.1fMiB | Meta=%.1fMiB | CodeCache=%.1f/%.1fMiB | "
                            + "Aloc=%.1fMiB/s | GC=+%d(+%dms, tot=%d/%dms) | JITcls=%d(def=%d,unl=%d,blk=%d) | "
                            + "Caches[%s] | VMA[%s]%s",
                    timestamp, uptimeSeconds,
                    toMiB(heapUsedBytes), toMiB(heapMaxBytes),
                    toMiB(metaspaceUsedBytes),
                    toMiB(codeCacheUsedBytes), toMiB(codeCacheMaxBytes),
                    allocRateMiBPerSec,
                    gcDeltaCount, gcDeltaTimeMs, gcTotalCount, gcTotalTimeMs,
                    jitHiddenLiveCount, jitHiddenDefinedTotal, jitHiddenUnloadedTotal, consoleCompiledBlocks,
                    gpuCacheStats != null ? gpuCacheStats.formattedSummary() : "-",
                    vmaStats != null ? vmaStats.formattedSummary() : "-",
                    lastVulkanError != null ? (" | VkErr=" + lastVulkanError.formattedSummary()) : "");
        }
    }

    public record SubsystemStates(
            String emulationState,
            String gpuState,
            String audioState,
            String uiState,
            String lastExceptionSummary
    ) {}

    public record Snapshot(
            Sample latest,
            List<Sample> history,
            SubsystemStates subsystems,
            int watchdogFreezeTriggers,
            int gpuRecoveryCount,
            String lastFreezeDumpPath
    ) {}

    public static String formatTelemetrySection(Snapshot snap) {
        if (snap == null || snap.latest() == null) {
            return "";
        }
        Sample s = snap.latest();
        StringBuilder sb = new StringBuilder(1024);
        sb.append("[12. TELEMETRIA PERIÓDICA (5 s) — MEMÓRIA, ALOCAÇÃO, JIT, VMA, CACHES E VULKAN]\n");
        sb.append(String.format(Locale.ROOT,
                "  Heap JVM:       %.1f MiB usados / %.1f MiB comprometidos / %.1f MiB máx%n",
                toMiB(s.heapUsedBytes()), toMiB(s.heapCommittedBytes()), toMiB(s.heapMaxBytes())));
        sb.append(String.format(Locale.ROOT,
                "  Metaspace:      %.1f MiB usados / %.1f MiB comprometidos | Classes carregadas=%d (descarregadas=%d)%n",
                toMiB(s.metaspaceUsedBytes()), toMiB(s.metaspaceCommittedBytes()),
                s.loadedClassCount(), s.unloadedClassCount()));
        sb.append(String.format(Locale.ROOT,
                "  Code Cache JVM: %.1f MiB usados / %.1f MiB comprometidos / %.1f MiB máx%n",
                toMiB(s.codeCacheUsedBytes()), toMiB(s.codeCacheCommittedBytes()), toMiB(s.codeCacheMaxBytes())));
        sb.append(String.format(Locale.ROOT,
                "  Alocação / GC:  taxa=%.2f MiB/s | GC total=%d (%d ms) | últimos 5s=+%d (+%d ms, pico janela=%d ms)%n",
                s.allocRateMiBPerSec(), s.gcTotalCount(), s.gcTotalTimeMs(),
                s.gcDeltaCount(), s.gcDeltaTimeMs(), s.gcMaxDeltaPauseMs()));
        sb.append(String.format(Locale.ROOT,
                "  Classes JIT:    ocultas ativas=%d (definidas=%d, descarregadas=%d, bytecode=%.1f KiB) | blocos console=%d%n",
                s.jitHiddenLiveCount(), s.jitHiddenDefinedTotal(), s.jitHiddenUnloadedTotal(),
                s.jitHiddenBytesTotal() / 1024.0, s.consoleCompiledBlocks()));
        sb.append("  VMA (Vulkan):   ")
                .append(s.vmaStats() != null ? s.vmaStats().formattedSummary() : "indisponível").append('\n');
        sb.append("  Caches GPU:     ")
                .append(s.gpuCacheStats() != null ? s.gpuCacheStats().formattedSummary() : "texturas=0, shaders=0, pipelines=0").append('\n');
        sb.append("  Último erro VK: ")
                .append(s.lastVulkanError() != null ? s.lastVulkanError().formattedSummary() : "nenhum").append('\n');
        sb.append(String.format(Locale.ROOT,
                "  Vigia/Recup.:   travamentos detectados=%d | recuperações GPU=%d%s%n",
                snap.watchdogFreezeTriggers(), snap.gpuRecoveryCount(),
                (snap.lastFreezeDumpPath() != null && !snap.lastFreezeDumpPath().isBlank())
                        ? (" | último despejo=" + snap.lastFreezeDumpPath()) : ""));
        if (snap.subsystems() != null) {
            SubsystemStates st = snap.subsystems();
            sb.append("  Filas/Travas:\n");
            sb.append("    Emulação: ").append(st.emulationState()).append('\n');
            sb.append("    GPU:      ").append(st.gpuState()).append('\n');
            sb.append("    Áudio:    ").append(st.audioState()).append('\n');
            sb.append("    Interface:").append(' ').append(st.uiState()).append('\n');
            if (st.lastExceptionSummary() != null && !st.lastExceptionSummary().isBlank()) {
                sb.append("    Última exceção capturada: ").append(st.lastExceptionSummary()).append('\n');
            }
        }
        if (snap.history() != null && snap.history().size() > 1) {
            sb.append("  Histórico recente (amostras a cada 5 s):\n");
            for (Sample h : snap.history()) {
                sb.append("    ").append(h.oneLineSummary()).append('\n');
            }
        }
        return sb.toString();
    }

    public static double toMiB(long bytes) {
        return bytes <= 0L ? 0.0 : bytes / (1024.0 * 1024.0);
    }

    private RuntimeTelemetry() { }
}
