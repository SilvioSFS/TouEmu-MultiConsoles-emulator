package org.example.touemu.ui.gl;

import org.example.touemu.core.Console;
import org.example.touemu.core.GpuRendererConfig;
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
        if (console instanceof GameCubeConsole gc) {
            GameCubeGlBackend gl = GameCubeGlBackend.tryCreate();
            if (gl != null) {
                gc.gpu().attachGlBackend(gl);
                return true;
            }
        } else if (console instanceof N3dsConsole n3ds) {
            N3dsGlBackend gl = N3dsGlBackend.tryCreate();
            if (gl != null) {
                n3ds.gpu().attachGlBackend(gl);
                return true;
            }
        } else if (console instanceof N64Console n64) {
            N64GlBackend gl = N64GlBackend.tryCreate();
            if (gl != null) {
                n64.attachGlBackend(gl);
                return true;
            }
        } else if (console instanceof NdsConsole ds) {
            NdsGlBackend gl = NdsGlBackend.tryCreate();
            if (gl != null) {
                ds.attachGlBackend(gl);
                return true;
            }
        }
        return false;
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
