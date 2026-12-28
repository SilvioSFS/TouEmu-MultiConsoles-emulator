package org.example.touemu.ui;

import org.example.touemu.core.Console;
import org.example.touemu.core.FrameStageMetrics;
import org.example.touemu.core.GraphicsBackend;
import org.example.touemu.core.Input;
import org.example.touemu.gamecube.GameCubeConsole;
import org.example.touemu.n3ds.N3dsConsole;
import org.example.touemu.n64.N64Console;
import org.example.touemu.nds.NdsConsole;
import org.example.touemu.ui.gl.OpenGlBackendFactory;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.List;

/**
 * Shared zero-allocation per-frame stage timing collector used by {@link EmulationLoop},
 * {@link Benchmark}, and {@link SceneBenchmark}. Splits each frame into the 9 stages of
 * {@link FrameStageMetrics} without double-counting GL readbacks or GPU-side timings.
 */
final class FrameStageCollector {
    private static final Input.Button[] BUTTONS = Input.Button.values();
    private final List<GarbageCollectorMXBean> gcBeans = ManagementFactory.getGarbageCollectorMXBeans();
    private final long[] glOut = new long[4];

    private GraphicsBackend.TimingSource gpuTiming;
    private long frameStartNs;
    private long gcTimeBeforeMs;
    private long runWallNs;
    private long audioDrainNs;
    private long presentWallNs;
    private long rbBeforePresentNs;
    private long rbDuringPresentNs;
    private int inputMask;

    void attach(Console console, boolean enableComponentTiming) {
        setComponentTiming(console, enableComponentTiming);
        this.gpuTiming = OpenGlBackendFactory.timingSource(console);
    }

    void detach(Console console) {
        setComponentTiming(console, false);
        this.gpuTiming = null;
    }

    void beginFrame(Console console) {
        if (gpuTiming == null) {
            gpuTiming = OpenGlBackendFactory.timingSource(console);
        }
        gcTimeBeforeMs = totalGcTimeMs();
        if (gpuTiming != null) {
            gpuTiming.beginFrameTiming();
        }
        runWallNs = 0L;
        audioDrainNs = 0L;
        presentWallNs = 0L;
        rbBeforePresentNs = 0L;
        rbDuringPresentNs = 0L;
        inputMask = captureInputMask(console);
        frameStartNs = System.nanoTime();
    }

    void recordRunWall(long nanos) {
        runWallNs += Math.max(0L, nanos);
    }

    void recordAudioDrain(long nanos) {
        audioDrainNs += Math.max(0L, nanos);
    }

    void beginPresent() {
        rbBeforePresentNs = gpuTiming != null ? gpuTiming.currentReadbackNanos() : 0L;
    }

    void endPresent(long wallNanos) {
        presentWallNs += Math.max(0L, wallNanos);
        if (gpuTiming != null) {
            long after = gpuTiming.currentReadbackNanos();
            if (after >= rbBeforePresentNs) {
                rbDuringPresentNs += (after - rbBeforePresentNs);
            }
        }
    }

    /**
     * Finalizes the current frame, queries OpenGL/Vulkan counters/timer queries non-blockingly,
     * and records all 9 stages into {@code target}.
     */
    long endFrame(Console console, FrameStageMetrics target) {
        long totalFrameNs = Math.max(1L, System.nanoTime() - frameStartNs);
        if (gpuTiming != null) {
            gpuTiming.endFrameTiming(glOut);
        } else {
            glOut[0] = glOut[1] = glOut[2] = glOut[3] = 0L;
        }
        long gpuRealNs = glOut[0];
        long texUploadNs = glOut[1];
        long shaderCompileNs = glOut[2];
        long fbReadbackNs = glOut[3];

        long internalAudioNs = takeInternalAudioNanos(console);
        long internalVideoNs = takeInternalVideoNanos(console);
        long gcDeltaMs = Math.max(0L, totalGcTimeMs() - gcTimeBeforeMs);
        long gcNs = Math.min(totalFrameNs, gcDeltaMs * 1_000_000L);

        long audioNs = internalAudioNs + audioDrainNs;
        long rbInPresent = Math.min(presentWallNs, Math.min(fbReadbackNs, rbDuringPresentNs));
        long presentNs = Math.max(0L, presentWallNs - rbInPresent);
        long rbInRun = Math.max(0L, fbReadbackNs - rbInPresent);
        long glOverheadInRun = texUploadNs + shaderCompileNs + rbInRun;

        long gpuCmdNs = Math.max(0L, internalVideoNs - glOverheadInRun);
        long extraGlOutsideVideo = Math.max(0L, glOverheadInRun - internalVideoNs);
        long cpuNs = Math.max(0L, runWallNs - internalVideoNs - internalAudioNs - extraGlOutsideVideo);

        if (gcNs > 0L) {
            // Avoid double-counting GC pause inside CPU/GPU-cmd wall time
            long deductCpu = Math.min(cpuNs, gcNs);
            cpuNs -= deductCpu;
            long rem = gcNs - deductCpu;
            if (rem > 0L) {
                gpuCmdNs = Math.max(0L, gpuCmdNs - rem);
            }
        }

        if (target != null) {
            target.record(totalFrameNs, cpuNs, gpuCmdNs, gpuRealNs,
                    texUploadNs, shaderCompileNs, fbReadbackNs,
                    audioNs, gcNs, presentNs, inputMask);
        }
        return totalFrameNs;
    }

    static int captureInputMask(Console console) {
        Input in = console != null ? console.input() : null;
        if (in == null) return 0;
        int mask = 0;
        for (int i = 0; i < BUTTONS.length && i < 31; i++) {
            if (in.isPressed(BUTTONS[i])) {
                mask |= (1 << i);
            }
        }
        return mask;
    }

    static void applyInputMask(Console console, int mask) {
        Input in = console != null ? console.input() : null;
        if (in == null) return;
        for (int i = 0; i < BUTTONS.length && i < 31; i++) {
            in.setPressed(BUTTONS[i], (mask & (1 << i)) != 0);
        }
    }

    static void setComponentTiming(Console console, boolean enabled) {
        if (console instanceof NdsConsole ds) ds.setComponentTiming(enabled);
        else if (console instanceof N64Console n64) n64.setComponentTiming(enabled);
        else if (console instanceof GameCubeConsole gc) gc.setComponentTiming(enabled);
        else if (console instanceof N3dsConsole n3ds) n3ds.setComponentTiming(enabled);
    }

    static long takeInternalAudioNanos(Console console) {
        if (console instanceof NdsConsole ds) return ds.takeAudioAdvanceNanos();
        if (console instanceof N64Console n64) return n64.takeAudioAdvanceNanos();
        if (console instanceof GameCubeConsole gc) return gc.takeAudioAdvanceNanos();
        if (console instanceof N3dsConsole n3ds) return n3ds.takeAudioAdvanceNanos();
        return 0L;
    }

    static long takeInternalVideoNanos(Console console) {
        if (console instanceof NdsConsole ds) return ds.takeVideoRenderNanos();
        if (console instanceof N64Console n64) return n64.takeVideoRenderNanos();
        if (console instanceof GameCubeConsole gc) return gc.takeVideoRenderNanos();
        if (console instanceof N3dsConsole n3ds) return n3ds.takeVideoRenderNanos();
        return 0L;
    }

    private long totalGcTimeMs() {
        long sum = 0L;
        for (int i = 0, n = gcBeans.size(); i < n; i++) {
            long t = gcBeans.get(i).getCollectionTime();
            if (t > 0L) sum += t;
        }
        return sum;
    }
}
