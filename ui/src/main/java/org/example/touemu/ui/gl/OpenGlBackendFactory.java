package org.example.touemu.ui.gl;

import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.GpuRendererConfig;
import org.example.touemu.core.HardwareProfile;
import org.example.touemu.core.NativeVulkan;
import org.example.touemu.gamecube.GameCubeConsole;
import org.example.touemu.n3ds.N3dsConsole;
import org.example.touemu.n64.N64Console;
import org.example.touemu.nds.NdsConsole;

/**
 * Central factory that attaches the appropriate OpenGL 3.3 Core GPU backend to any 3D console
 * (N64, GameCube, 3DS, DS) when {@link GpuRendererConfig#wantsOpenGl()} is enabled and an
 * OpenGL 3.3+ driver is available, falling back silently to the precision software renderer.
 */
public final class OpenGlBackendFactory {
    private OpenGlBackendFactory() {}

    public static boolean attachIfEnabled(Console console) {
        if (console == null || !GpuRendererConfig.wantsOpenGl()) {
            return false;
        }
        NativeVulkan.probe();
        boolean attached = false;
        if (console instanceof GameCubeConsole gc) {
            GameCubeGlBackend gl = GameCubeGlBackend.tryCreate();
            if (gl != null) {
                gc.gpu().attachGlBackend(gl);
                applyProfileQuality(ConsoleType.GAMECUBE, gl::setQuality);
                attached = true;
            }
        } else if (console instanceof N3dsConsole n3ds) {
            N3dsGlBackend gl = N3dsGlBackend.tryCreate();
            if (gl != null) {
                n3ds.gpu().attachGlBackend(gl);
                applyProfileQuality(ConsoleType.N3DS, gl::setQuality);
                attached = true;
            }
        } else if (console instanceof N64Console n64) {
            N64GlBackend gl = N64GlBackend.tryCreate();
            if (gl != null) {
                n64.attachGlBackend(gl);
                HardwareProfile.ConsoleTuning t = tuningForSession(ConsoleType.N64);
                if (t.internalScale() > 1 || t.textureFiltering()) {
                    gl.setQuality(t.internalScale(), t.textureFiltering(), t.antiAliasing(), false);
                }
                attached = true;
            }
        } else if (console instanceof NdsConsole ds) {
            NdsGlBackend gl = NdsGlBackend.tryCreate();
            if (gl != null) {
                ds.attachGlBackend(gl);
                applyProfileQuality(ConsoleType.NDS, gl::setQuality);
                attached = true;
            }
        }
        return attached;
    }

    @FunctionalInterface
    private interface QualitySetter {
        void set(int scale, boolean filtering, boolean msaa);
    }

    private static void applyProfileQuality(ConsoleType console, QualitySetter setter) {
        HardwareProfile.ConsoleTuning t = tuningForSession(console);
        if (t.internalScale() > 1 || t.textureFiltering() || t.antiAliasing()) {
            setter.set(t.internalScale(), t.textureFiltering(), t.antiAliasing());
        }
    }

    private static HardwareProfile.ConsoleTuning tuningForSession(ConsoleType console) {
        HardwareProfile.Spec spec = HardwareProfile.detectWithGpu(GpuRendererConfig.activeGpuName());
        HardwareProfile.ConsoleTuning base = spec.tuningFor(console);
        int scale = defaultScaleForSession(base.internalScale());
        return new HardwareProfile.ConsoleTuning(
                console, scale, base.textureFiltering(), base.antiAliasing(),
                base.dualCoreGpu(), base.backgroundWorkers(), base.jitClassCap(), base.adaptiveFrameSkip());
    }

    private static int defaultScaleForSession(int profileScale) {
        String explicit = System.getProperty("touemu.gl.scale");
        if (explicit != null && !explicit.isBlank()) {
            return GpuRendererConfig.recommended3dInternalScale();
        }
        // Keep headless CLI benchmarks at 1x by default unless -Dtouemu.gl.scale=2 is passed,
        // while applying the hardware profile's 2x default in interactive desktop sessions.
        if (java.awt.GraphicsEnvironment.isHeadless()) return 1;
        return Math.max(profileScale, GpuRendererConfig.recommended3dInternalScale());
    }

    public static GlContext glContext(Console console) {
        if (console instanceof GameCubeConsole gc && gc.gpu().glBackend() instanceof GameCubeGlBackend b) {
            return b.glContext();
        }
        if (console instanceof N3dsConsole n3ds && n3ds.gpu().glBackend() instanceof N3dsGlBackend b) {
            return b.glContext();
        }
        if (console instanceof N64Console n64 && n64.glBackend() instanceof N64GlBackend b) {
            return b.glContext();
        }
        if (console instanceof NdsConsole ds && ds.glBackend() instanceof NdsGlBackend b) {
            return b.glContext();
        }
        return null;
    }

    public static String activeBackendLabel(Console console) {
        if (console instanceof GameCubeConsole gc && gc.gpu().glBackend() != null) {
            return gc.gpu().glBackend().backendInfo();
        }
        if (console instanceof N3dsConsole n3ds && n3ds.gpu().glBackend() != null) {
            return n3ds.gpu().glBackend().backendInfo();
        }
        if (console instanceof N64Console n64 && n64.glBackend() != null) {
            return n64.glBackend().backendInfo();
        }
        if (console instanceof NdsConsole ds && ds.glBackend() != null) {
            return ds.glBackend().backendInfo();
        }
        return "Software (CPU — modo precisão)";
    }
}
