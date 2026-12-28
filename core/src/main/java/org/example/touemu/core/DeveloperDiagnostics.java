package org.example.touemu.core;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Clean-room Developer Mode diagnostics contract (off by default, zero overhead when disabled)
 * shared across GameCube, Nintendo 3DS, and the Desktop UI (pure Java 17, Android-safe).
 *
 * <p>Provides:
 * <ul>
 *   <li>Live boot stage, CPU state, PC/LR, and last service/command called ("where the game stopped");</li>
 *   <li>Bounded ring-buffer log of 3DS SVC/IPC calls and GameCube GX/CP/XF/BP commands;</li>
 *   <li>Sorted "unsupported" counters to identify missing services, registers, or texture formats;</li>
 *   <li>MRU decoded texture snapshots (format, address, dimensions, palette/TLUT info);</li>
 *   <li>Per-frame draw-call list with interactive draw-call-by-draw-call step limit.</li>
 * </ul>
 */
public final class DeveloperDiagnostics {
    public static final int DEFAULT_LOG_CAPACITY = 256;
    public static final int DEFAULT_MAX_TEXTURES = 64;
    public static final int DEFAULT_MAX_DRAW_CALLS = 1024;

    public record BootStatus(
            String consoleName,
            String bootStage,
            String cpuState,
            String pcHex,
            String lrHex,
            String lastCall,
            long totalInstructions,
            int activeThreads,
            String extraSummary
    ) {}

    public record LogEntry(
            long frame,
            String category,
            String name,
            String detail,
            boolean unsupported
    ) {}

    public record UnsupportedStat(
            String key,
            long count,
            String lastDetail
    ) {}

    public record TextureInfo(
            int index,
            String formatName,
            int formatCode,
            int address,
            int width,
            int height,
            int paletteAddress,
            String paletteFormat,
            long lastFrame,
            int[] argbPreview
    ) {}

    public record DrawCallInfo(
            int frameIndex,
            int callIndex,
            String primitive,
            int vertexCount,
            int texAddress,
            String texFormat,
            int texWidth,
            int texHeight,
            String stateSummary
    ) {}

    /** Implemented by GameCubeConsole and N3dsConsole to expose Developer Mode diagnostics. */
    public interface Target {
        boolean isDeveloperDiagnosticsEnabled();
        void setDeveloperDiagnosticsEnabled(boolean enabled);
        BootStatus diagnosticBootStatus();
        List<LogEntry> recentDiagnosticLog();
        List<UnsupportedStat> unsupportedCounters();
        List<TextureInfo> capturedTextures();
        List<DrawCallInfo> frameDrawCalls();
        int drawCallDebugLimit();
        void setDrawCallDebugLimit(int limit);
        void clearDiagnosticCounters();
    }

    /** Thread-safe, opt-in diagnostics collector with single-boolean fast path when disabled. */
    public static final class Collector {
        private static final class Counter {
            long count;
            String lastDetail;
        }

        private volatile boolean enabled;
        private volatile int drawCallLimit = -1; // -1 = unlimited (normal rendering)
        private volatile String lastCall = "(nenhum)";
        private volatile long currentFrame;

        private final LogEntry[] logRing = new LogEntry[DEFAULT_LOG_CAPACITY];
        private int logCursor;
        private int logCount;

        private final Map<String, Counter> unsupported = new LinkedHashMap<>();
        private final Map<Long, TextureInfo> textures = new LinkedHashMap<>(64, 0.75f, true);
        private final List<DrawCallInfo> currentFrameDraws = new ArrayList<>(128);
        private List<DrawCallInfo> lastCompletedFrameDraws = List.of();
        private int frameDrawCounter;

        public boolean isEnabled() { return enabled; }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
            if (!enabled) {
                this.drawCallLimit = -1;
            }
        }

        public int drawCallLimit() { return drawCallLimit; }

        public void setDrawCallLimit(int limit) {
            this.drawCallLimit = limit < 0 ? -1 : limit;
        }

        public String lastCall() { return lastCall; }

        public void beginFrame(long frame) {
            currentFrame = frame;
            if (!enabled && drawCallLimit < 0) return;
            synchronized (this) {
                if (!currentFrameDraws.isEmpty()) {
                    lastCompletedFrameDraws = List.copyOf(currentFrameDraws);
                    currentFrameDraws.clear();
                } else if (frameDrawCounter == 0 && !lastCompletedFrameDraws.isEmpty() && frame > 1) {
                    // Keep last non-empty frame list visible when paused/idle between draws
                }
                frameDrawCounter = 0;
            }
        }

        /** Returns true if this draw call should execute (false when past the developer draw-call step limit). */
        public boolean shouldExecuteDrawCall() {
            int lim = drawCallLimit;
            if (lim < 0) return true;
            return frameDrawCounter < lim;
        }

        public int nextDrawCallIndex() {
            return frameDrawCounter++;
        }

        public void recordCall(String category, String name, String detail, boolean isUnsupported) {
            if (!enabled) return;
            String summary = category + " · " + name + (detail == null || detail.isEmpty() ? "" : " (" + detail + ")");
            lastCall = summary;
            synchronized (this) {
                logRing[logCursor] = new LogEntry(currentFrame, category, name, detail == null ? "" : detail, isUnsupported);
                logCursor = (logCursor + 1) % logRing.length;
                if (logCount < logRing.length) logCount++;
                if (isUnsupported) {
                    String key = category + ":" + name;
                    Counter c = unsupported.get(key);
                    if (c == null) {
                        if (unsupported.size() < 512) {
                            c = new Counter();
                            unsupported.put(key, c);
                        }
                    }
                    if (c != null) {
                        c.count++;
                        c.lastDetail = detail == null ? "" : detail;
                    }
                }
            }
        }

        public void recordUnsupported(String category, String name, String detail) {
            recordCall(category, name, detail, true);
        }

        public void recordDrawCall(int callIndex, String primitive, int vertexCount,
                                   int texAddress, String texFormat, int texWidth, int texHeight,
                                   String stateSummary) {
            if (!enabled) return;
            synchronized (this) {
                if (currentFrameDraws.size() < DEFAULT_MAX_DRAW_CALLS) {
                    currentFrameDraws.add(new DrawCallInfo((int) currentFrame, callIndex, primitive, vertexCount,
                            texAddress, texFormat, texWidth, texHeight, stateSummary));
                }
            }
        }

        public void captureTexture(long key, String formatName, int formatCode, int address,
                                   int width, int height, int paletteAddress, String paletteFormat,
                                   int[] argbPreview) {
            if (!enabled) return;
            synchronized (this) {
                TextureInfo existing = textures.get(key);
                if (existing != null && existing.lastFrame() == currentFrame) return;
                if (textures.size() >= DEFAULT_MAX_TEXTURES && !textures.containsKey(key)) {
                    Long oldest = textures.keySet().iterator().next();
                    textures.remove(oldest);
                }
                int[] copy = argbPreview == null ? new int[0] : argbPreview.clone();
                textures.put(key, new TextureInfo(textures.size(), formatName, formatCode, address,
                        width, height, paletteAddress, paletteFormat == null ? "-" : paletteFormat,
                        currentFrame, copy));
            }
        }

        public synchronized List<LogEntry> recentLog() {
            List<LogEntry> out = new ArrayList<>(logCount);
            int start = (logCursor - logCount + logRing.length) % logRing.length;
            for (int i = 0; i < logCount; i++) {
                LogEntry e = logRing[(start + i) % logRing.length];
                if (e != null) out.add(e);
            }
            return out;
        }

        public synchronized List<UnsupportedStat> unsupportedStats() {
            List<UnsupportedStat> out = new ArrayList<>(unsupported.size());
            for (var e : unsupported.entrySet()) {
                out.add(new UnsupportedStat(e.getKey(), e.getValue().count, e.getValue().lastDetail));
            }
            out.sort(Comparator.comparingLong(UnsupportedStat::count).reversed()
                    .thenComparing(UnsupportedStat::key));
            return out;
        }

        public synchronized List<TextureInfo> capturedTextures() {
            List<TextureInfo> out = new ArrayList<>(textures.size());
            int idx = 0;
            for (TextureInfo t : textures.values()) {
                out.add(new TextureInfo(idx++, t.formatName(), t.formatCode(), t.address(),
                        t.width(), t.height(), t.paletteAddress(), t.paletteFormat(),
                        t.lastFrame(), t.argbPreview()));
            }
            return out;
        }

        public synchronized List<DrawCallInfo> frameDrawCalls() {
            return !currentFrameDraws.isEmpty() ? List.copyOf(currentFrameDraws) : lastCompletedFrameDraws;
        }

        public synchronized void clear() {
            logCursor = 0;
            logCount = 0;
            unsupported.clear();
            textures.clear();
            currentFrameDraws.clear();
            lastCompletedFrameDraws = List.of();
            frameDrawCounter = 0;
            lastCall = "(nenhum)";
        }
    }

    private DeveloperDiagnostics() {}
}
