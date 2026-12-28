package org.example.touemu.ui.gl;

import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.GpuRendererConfig;
import org.example.touemu.core.GraphicsBackend;
import org.example.touemu.core.HardwareProfile;
import org.example.touemu.core.NativeVulkan;
import org.example.touemu.gamecube.GameCubeConsole;
import org.example.touemu.n3ds.N3dsConsole;
import org.example.touemu.n64.N64Console;
import org.example.touemu.nds.NdsConsole;
import org.example.touemu.ui.vulkan.GameCubeVulkanBackend;
import org.example.touemu.ui.vulkan.N3dsVulkanBackend;
import org.example.touemu.ui.vulkan.VkContext;

import java.util.logging.Logger;

/**
 * Central factory that attaches the selected hardware {@link GraphicsBackend} (native Vulkan 1.1+
 * or OpenGL 3.3 Core) to 3D consoles (GameCube, 3DS, N64, DS) according to
 * {@link GpuRendererConfig#preferredBackend()}, with automatic fallback to OpenGL (recording the
 * exact reason) when Vulkan is unavailable or not yet implemented for a console, and to the
 * precision software renderer when no GPU driver is available.
 */
public final class OpenGlBackendFactory {
    private static final Logger LOG = Logger.getLogger(OpenGlBackendFactory.class.getName());

    private OpenGlBackendFactory() {}

    public static boolean attachIfEnabled(Console console) {
        if (console == null) return false;
        GpuRendererConfig.Backend requested = GpuRendererConfig.preferredBackend();
        if (requested == GpuRendererConfig.Backend.SOFTWARE) {
            GpuRendererConfig.reportSelection(new GraphicsBackend.SelectionReport(
                    requested, null, false, "Modo Software (Precisão) selecionado nas preferências"));
            return false;
        }
        NativeVulkan.Info vkProbe = NativeVulkan.probe();
        boolean tryVulkan = GpuRendererConfig.wantsVulkan();
        boolean directWindow = GpuRendererConfig.isVulkanDirectWindow();

        if (console instanceof GameCubeConsole gc) {
            String vkFailReason = null;
            if (tryVulkan) {
                if (vkProbe.available()) {
                    GameCubeVulkanBackend vk = GameCubeVulkanBackend.tryCreate(directWindow);
                    if (vk != null) {
                        gc.gpu().attachGlBackend(vk);
                        applyProfileQuality(ConsoleType.GAMECUBE, vk::setQuality);
                        GpuRendererConfig.reportSelection(new GraphicsBackend.SelectionReport(
                                requested, GraphicsBackend.Api.VULKAN, false,
                                "Vulkan " + vk.apiVersion() + " em " + vk.deviceName()));
                        return true;
                    }
                    vkFailReason = VkContext.lastFailureReason();
                } else {
                    vkFailReason = vkProbe.detail() != null && !vkProbe.detail().isBlank()
                            ? vkProbe.detail() : "driver Vulkan indisponível";
                }
                LOG.info("TouEmu Vulkan fallback para OpenGL (GameCube): " + vkFailReason);
            }
            GameCubeGlBackend gl = GameCubeGlBackend.tryCreate();
            if (gl != null) {
                gc.gpu().attachGlBackend(gl);
                applyProfileQuality(ConsoleType.GAMECUBE, gl::setQuality);
                boolean fallback = tryVulkan && vkFailReason != null;
                GpuRendererConfig.reportSelection(new GraphicsBackend.SelectionReport(
                        requested, GraphicsBackend.Api.OPENGL, fallback,
                        fallback ? vkFailReason : "OpenGL 3.3+ em " + gl.deviceName()));
                return true;
            }
            GpuRendererConfig.reportSelection(new GraphicsBackend.SelectionReport(
                    requested, null, true, "Vulkan e OpenGL indisponíveis — usando Software"));
            return false;
        }

        if (console instanceof N3dsConsole n3ds) {
            String vkFailReason = null;
            if (tryVulkan) {
                if (vkProbe.available()) {
                    N3dsVulkanBackend vk = N3dsVulkanBackend.tryCreate(directWindow);
                    if (vk != null) {
                        n3ds.gpu().attachGlBackend(vk);
                        applyProfileQuality(ConsoleType.N3DS, vk::setQuality);
                        GpuRendererConfig.reportSelection(new GraphicsBackend.SelectionReport(
                                requested, GraphicsBackend.Api.VULKAN, false,
                                "Vulkan " + vk.apiVersion() + " em " + vk.deviceName()));
                        return true;
                    }
                    vkFailReason = VkContext.lastFailureReason();
                } else {
                    vkFailReason = vkProbe.detail() != null && !vkProbe.detail().isBlank()
                            ? vkProbe.detail() : "driver Vulkan indisponível";
                }
                LOG.info("TouEmu Vulkan fallback para OpenGL (3DS): " + vkFailReason);
            }
            N3dsGlBackend gl = N3dsGlBackend.tryCreate();
            if (gl != null) {
                n3ds.gpu().attachGlBackend(gl);
                applyProfileQuality(ConsoleType.N3DS, gl::setQuality);
                boolean fallback = tryVulkan && vkFailReason != null;
                GpuRendererConfig.reportSelection(new GraphicsBackend.SelectionReport(
                        requested, GraphicsBackend.Api.OPENGL, fallback,
                        fallback ? vkFailReason : "OpenGL 3.3+ em " + gl.deviceName()));
                return true;
            }
            GpuRendererConfig.reportSelection(new GraphicsBackend.SelectionReport(
                    requested, null, true, "Vulkan e OpenGL indisponíveis — usando Software"));
            return false;
        }

        if (console instanceof N64Console n64) {
            N64GlBackend gl = N64GlBackend.tryCreate();
            if (gl != null) {
                n64.attachGlBackend(gl);
                HardwareProfile.ConsoleTuning t = tuningForSession(ConsoleType.N64);
                if (t.internalScale() > 1 || t.textureFiltering()) {
                    gl.setQuality(t.internalScale(), t.textureFiltering(), t.antiAliasing(), false);
                }
                boolean fallback = requested == GpuRendererConfig.Backend.VULKAN;
                GpuRendererConfig.reportSelection(new GraphicsBackend.SelectionReport(
                        requested, GraphicsBackend.Api.OPENGL, fallback,
                        fallback ? "N64 utiliza OpenGL no Marco 4 (Vulkan planejado em proposta futura)"
                                : "OpenGL 3.3+ em " + gl.deviceName()));
                return true;
            }
            return false;
        }

        if (console instanceof NdsConsole ds) {
            NdsGlBackend gl = NdsGlBackend.tryCreate();
            if (gl != null) {
                ds.attachGlBackend(gl);
                applyProfileQuality(ConsoleType.NDS, gl::setQuality);
                boolean fallback = requested == GpuRendererConfig.Backend.VULKAN;
                GpuRendererConfig.reportSelection(new GraphicsBackend.SelectionReport(
                        requested, GraphicsBackend.Api.OPENGL, fallback,
                        fallback ? "DS utiliza OpenGL no Marco 4 (Vulkan planejado em proposta futura)"
                                : "OpenGL 3.3+ em " + gl.deviceName()));
                return true;
            }
            return false;
        }
        return false;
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
        if (java.awt.GraphicsEnvironment.isHeadless()) return 1;
        return Math.max(profileScale, GpuRendererConfig.recommended3dInternalScale());
    }

    public static GraphicsBackend activeBackend(Console console) {
        if (console instanceof GameCubeConsole gc && gc.gpu().glBackend() instanceof GraphicsBackend gb) return gb;
        if (console instanceof N3dsConsole n3ds && n3ds.gpu().glBackend() instanceof GraphicsBackend gb) return gb;
        if (console instanceof N64Console n64 && n64.glBackend() instanceof GraphicsBackend gb) return gb;
        if (console instanceof NdsConsole ds && ds.glBackend() instanceof GraphicsBackend gb) return gb;
        return null;
    }

    public static GraphicsBackend.TimingSource timingSource(Console console) {
        GraphicsBackend gb = activeBackend(console);
        return gb != null ? gb.timingSource() : null;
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
        GraphicsBackend gb = activeBackend(console);
        if (gb != null) {
            return gb.backendInfo();
        }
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
