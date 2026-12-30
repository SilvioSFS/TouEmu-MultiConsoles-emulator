// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.Console;
import org.emu.core.DeveloperDiagnostics;
import org.emu.core.ExperimentalConsole;
import org.emu.core.GpuRendererConfig;
import org.emu.core.GraphicsBackend;
import org.emu.core.RuntimeTelemetry;
import org.emu.core.Video;
import org.emu.ui.gl.OpenGlBackendFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Exports Diagnostic Report v2 bundles (text report + display/internal framebuffer PNGs + luminance),
 * as well as complete diagnostic frame dumps (textures, draw-call CSV, unsupported counters CSV)
 * into the user data directory (outside the Git repository).
 */
public final class FrameDumpExporter {
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT);

    /** Immutable snapshot captured under the emulation lock so PNG/file I/O can run asynchronously. */
    public record CapturedBundle(
            String consoleTag,
            String romName,
            String api,
            String gpu,
            String driverInfo,
            DeveloperDiagnostics.ReportSnapshot reportSnapshot,
            DeveloperDiagnostics.ReportV2Extras v2Extras,
            DeveloperDiagnostics.HostInputTrace hostInput,
            RuntimeTelemetry.Snapshot telemetry,
            List<DeveloperDiagnostics.FramebufferSnapshot> framebuffers
    ) {}

    /** Result of saving a Diagnostic Report v2 bundle (.txt + framebuffer PNGs). */
    public record SavedBundle(
            Path reportFile,
            Path directory,
            List<Path> pngFiles,
            String reportText
    ) {}

    private FrameDumpExporter() { }

    public static Path defaultRootDirectory() {
        return DesktopFiles.directory().resolve("diagnosticos");
    }

    /**
     * Captures all immutable diagnostic data (v1 + v2 + display/internal framebuffers) synchronously
     * so disk writes and PNG encoding can proceed off the emulation/EDT threads without contention.
     */
    public static CapturedBundle captureDiagnosticBundle(
            Console console,
            DeveloperDiagnostics.Target target,
            DeveloperDiagnostics.HostInputTrace hostInput,
            RuntimeTelemetry.Snapshot telemetry,
            EmulationLoop.FrameStats liveStats,
            double gpuRealMs,
            double hostPresentMs) {
        if (console == null || target == null) {
            return null;
        }
        GraphicsBackend active = OpenGlBackendFactory.activeBackend(console);
        GraphicsBackend.SelectionReport sel = GpuRendererConfig.lastSelectionReport();
        String api = active != null ? active.api().displayName() : "Software (CPU — modo precisão)";
        String gpu = active != null ? active.deviceName() : "CPU (Software)";
        String driverInfo = active != null ? active.backendInfo() : OpenGlBackendFactory.activeBackendLabel(console);
        if (sel != null && sel.reason() != null && !sel.reason().isBlank()) {
            driverInfo = driverInfo + " | Seleção: " + sel.reason()
                    + (sel.fallbackUsed() ? " [fallback]" : "");
        }
        String romName = console.rom() != null ? console.rom().fileName() : "(nenhuma)";
        String consoleTag = console.type().name().toLowerCase(Locale.ROOT);
        DeveloperDiagnostics.ReportSnapshot reportSnap = target.diagnosticReportSnapshot();
        List<DeveloperDiagnostics.FramebufferSnapshot> fbs = target.captureDiagnosticFramebuffers();
        DeveloperDiagnostics.ReportV2Extras baseV2 = target.diagnosticV2Extras();
        DeveloperDiagnostics.ReportV2Extras mergedV2 = mergeHostMetrics(baseV2, liveStats, gpuRealMs, hostPresentMs, fbs, List.of());
        return new CapturedBundle(consoleTag, romName, api, gpu, driverInfo,
                reportSnap, mergedV2, hostInput, telemetry, fbs);
    }

    private static DeveloperDiagnostics.ReportV2Extras mergeHostMetrics(
            DeveloperDiagnostics.ReportV2Extras baseV2,
            EmulationLoop.FrameStats liveStats,
            double gpuRealMs,
            double hostPresentMs,
            List<DeveloperDiagnostics.FramebufferSnapshot> fbs,
            List<String> pngPaths) {
        DeveloperDiagnostics.ReportV2Extras v2 = baseV2 != null ? baseV2 : DeveloperDiagnostics.ReportV2Extras.EMPTY;
        DeveloperDiagnostics.FrameTimeBreakdown fb = v2.frameBreakdown();
        DeveloperDiagnostics.FrameTimeBreakdown mergedFb = fb;
        if (fb != null && fb.sampledFrames() > 0) {
            double mergedGpu = gpuRealMs > 0.0 ? gpuRealMs : fb.gpuRealMs();
            double extraPresent = Math.max(0.0, hostPresentMs);
            double mergedPresent = fb.presentMs() + extraPresent;
            double mergedTotal = fb.totalFrameMs() + extraPresent;
            mergedFb = new DeveloperDiagnostics.FrameTimeBreakdown(
                    fb.cpuJitMs(), fb.cpuInterpMs(), fb.gpuCmdMs(), mergedGpu,
                    fb.y2rMs(), fb.displayTransferMs(), mergedPresent,
                    fb.audioMs(), fb.devModeOverheadMs(), mergedTotal, fb.sampledFrames());
        }
        DeveloperDiagnostics.VideoCounters vc = v2.videoCounters() != null
                ? v2.videoCounters() : DeveloperDiagnostics.VideoCounters.EMPTY;
        DeveloperDiagnostics.VideoCounters mergedVc = vc;
        if (liveStats != null) {
            double fps = liveStats.fps() > 0 ? liveStats.fps() : vc.presentationFps();
            double pct = liveStats.emulationPercent() > 0 ? liveStats.emulationPercent() : vc.emulationSpeedPercent();
            double mips = liveStats.effectiveMips() > 0.0 ? liveStats.effectiveMips() : vc.effectiveMips();
            mergedVc = new DeveloperDiagnostics.VideoCounters(
                    vc.framesConverted(), vc.framesUploaded(), vc.framesPresented(), fps, pct, mips);
        }
        return v2.withHostMerge(mergedFb, mergedVc, fbs, pngPaths);
    }

    /** Writes framebuffer PNGs and the full Report v2 .txt file for a previously captured bundle. */
    public static SavedBundle writeDiagnosticBundle(Path rootDir, String prefix, CapturedBundle captured) throws IOException {
        if (captured == null) {
            throw new IllegalArgumentException("Snapshot de diagnóstico vazio.");
        }
        Files.createDirectories(rootDir);
        String safePrefix = (prefix == null || prefix.isBlank()) ? "relatorio" : prefix;
        String baseName = safePrefix + "_" + captured.consoleTag() + "_" + STAMP.format(LocalDateTime.now());
        Path outDir = rootDir.resolve(baseName);
        int suffix = 1;
        while (Files.exists(outDir)) {
            outDir = rootDir.resolve(baseName + "_" + (suffix++));
        }
        Files.createDirectories(outDir);

        List<Path> pngFiles = writeFramebufferPngs(outDir, captured.framebuffers());
        List<String> pngPaths = new ArrayList<>(pngFiles.size());
        for (Path p : pngFiles) {
            pngPaths.add(p.toAbsolutePath().toString());
        }
        DeveloperDiagnostics.ReportV2Extras finalV2 = captured.v2Extras()
                .withHostMerge(null, null, captured.framebuffers(), pngPaths);
        String reportText = DeveloperDiagnostics.formatCopyableReport(
                captured.reportSnapshot(), captured.romName(), captured.api(),
                captured.gpu(), captured.driverInfo(), captured.hostInput(),
                captured.telemetry(), finalV2);
        Path reportFile = outDir.resolve(baseName + ".txt");
        Files.writeString(reportFile, reportText, StandardCharsets.UTF_8);
        return new SavedBundle(reportFile, outDir, pngFiles, reportText);
    }

    /** Convenience synchronous capture + write of a Diagnostic Report v2 bundle (.txt + PNGs). */
    public static SavedBundle saveDiagnosticBundle(
            Path rootDir,
            Console console,
            DeveloperDiagnostics.Target target,
            String prefix,
            DeveloperDiagnostics.HostInputTrace hostInput,
            RuntimeTelemetry.Snapshot telemetry,
            EmulationLoop.FrameStats liveStats,
            double gpuRealMs,
            double hostPresentMs) throws IOException {
        CapturedBundle captured = captureDiagnosticBundle(
                console, target, hostInput, telemetry, liveStats, gpuRealMs, hostPresentMs);
        if (captured == null) {
            throw new IllegalArgumentException("Console e alvo de diagnóstico são obrigatórios.");
        }
        return writeDiagnosticBundle(rootDir, prefix, captured);
    }

    /** Writes each captured display/internal framebuffer as a PNG image in {@code outDir}. */
    public static List<Path> writeFramebufferPngs(Path outDir, List<DeveloperDiagnostics.FramebufferSnapshot> snapshots)
            throws IOException {
        List<Path> written = new ArrayList<>();
        if (snapshots == null || snapshots.isEmpty()) return written;
        Files.createDirectories(outDir);
        for (DeveloperDiagnostics.FramebufferSnapshot fb : snapshots) {
            if (fb == null || fb.width() <= 0 || fb.height() <= 0 || fb.argb() == null
                    || fb.argb().length < fb.width() * fb.height()) {
                continue;
            }
            BufferedImage img = new BufferedImage(fb.width(), fb.height(), BufferedImage.TYPE_INT_ARGB);
            int[] dst = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
            int len = fb.width() * fb.height();
            String name = fb.fileName() != null && !fb.fileName().isBlank() ? fb.fileName() : "framebuffer.png";
            // Display outputs (XFB / LCD screens) are opaque hardware scanouts; force 0xFF alpha so viewers never show transparent black.
            boolean opaqueDisplay = "xfb.png".equals(name) || "tela_superior.png".equals(name) || "tela_inferior.png".equals(name);
            int[] src = fb.argb();
            if (opaqueDisplay) {
                for (int i = 0; i < len; i++) {
                    dst[i] = src[i] | 0xFF00_0000;
                }
            } else {
                System.arraycopy(src, 0, dst, 0, len);
            }
            Path out = outDir.resolve(name);
            ImageIO.write(img, "png", out.toFile());
            written.add(out);
        }
        return written;
    }

    /**
     * Builds the complete copy-pasteable plain-text diagnostic report v2 for the active console.
     */
    public static String buildDiagnosticReport(Console console, DeveloperDiagnostics.Target target,
                                               DeveloperDiagnostics.HostInputTrace hostInput) {
        return buildDiagnosticReport(console, target, hostInput, null, null, 0.0, 0.0);
    }

    public static String buildDiagnosticReport(Console console, DeveloperDiagnostics.Target target,
                                               DeveloperDiagnostics.HostInputTrace hostInput,
                                               RuntimeTelemetry.Snapshot telemetry) {
        return buildDiagnosticReport(console, target, hostInput, telemetry, null, 0.0, 0.0);
    }

    public static String buildDiagnosticReport(Console console, DeveloperDiagnostics.Target target,
                                               DeveloperDiagnostics.HostInputTrace hostInput,
                                               RuntimeTelemetry.Snapshot telemetry,
                                               EmulationLoop.FrameStats liveStats,
                                               double gpuRealMs,
                                               double hostPresentMs) {
        if (console == null || target == null) {
            return "Nenhum jogo de GameCube ou Nintendo 3DS está aberto.";
        }
        CapturedBundle captured = captureDiagnosticBundle(
                console, target, hostInput, telemetry, liveStats, gpuRealMs, hostPresentMs);
        return DeveloperDiagnostics.formatCopyableReport(
                captured.reportSnapshot(), captured.romName(), captured.api(),
                captured.gpu(), captured.driverInfo(), captured.hostInput(),
                captured.telemetry(), captured.v2Extras());
    }

    /** Saves the copyable plain-text diagnostic report into the user data directory (outside repo). */
    public static Path saveDiagnosticReport(Path rootDir, Console console, String reportText) throws IOException {
        Files.createDirectories(rootDir);
        String consoleTag = console != null ? console.type().name().toLowerCase(Locale.ROOT) : "console";
        String baseName = "relatorio_" + consoleTag + "_" + STAMP.format(LocalDateTime.now());
        Path outFile = rootDir.resolve(baseName + ".txt");
        int suffix = 1;
        while (Files.exists(outFile)) {
            outFile = rootDir.resolve(baseName + "_" + (suffix++) + ".txt");
        }
        Files.writeString(outFile, reportText, StandardCharsets.UTF_8);
        return outFile;
    }

    public static Path exportDump(Path rootDir, Console console, DeveloperDiagnostics.Target target) throws IOException {
        if (console == null || target == null) {
            throw new IllegalArgumentException("Console e alvo de diagnóstico são obrigatórios.");
        }
        String consoleTag = console.type().name().toLowerCase(Locale.ROOT);
        String folderName = STAMP.format(LocalDateTime.now()) + "_" + consoleTag;
        Path outDir = rootDir.resolve(folderName);
        int suffix = 1;
        while (Files.exists(outDir)) {
            outDir = rootDir.resolve(folderName + "_" + (suffix++));
        }
        Files.createDirectories(outDir);

        // 1. Framebuffer PNG + per-screen & internal framebuffer PNGs (Marco A4)
        Video video = console.video();
        if (video != null && video.width() > 0 && video.height() > 0) {
            BufferedImage frameImg = new BufferedImage(video.width(), video.height(), BufferedImage.TYPE_INT_ARGB);
            int[] dst = ((DataBufferInt) frameImg.getRaster().getDataBuffer()).getData();
            video.copyArgbTo(dst);
            ImageIO.write(frameImg, "png", outDir.resolve("frame.png").toFile());
        }
        List<DeveloperDiagnostics.FramebufferSnapshot> extraFbs = target.captureDiagnosticFramebuffers();
        List<Path> writtenExtraPngs = writeFramebufferPngs(outDir, extraFbs);
        List<String> extraPngPaths = new ArrayList<>(writtenExtraPngs.size());
        for (Path p : writtenExtraPngs) {
            extraPngPaths.add(p.toAbsolutePath().toString());
        }

        // Collect diagnostic snapshots
        DeveloperDiagnostics.BootStatus boot = target.diagnosticBootStatus();
        List<DeveloperDiagnostics.UnsupportedStat> unsupported = target.unsupportedCounters();
        List<DeveloperDiagnostics.LogEntry> logs = target.recentDiagnosticLog();
        List<DeveloperDiagnostics.TextureInfo> textures = target.capturedTextures();
        List<DeveloperDiagnostics.DrawCallInfo> draws = target.frameDrawCalls();

        // 2. Human-readable report (unified rich report v2 + firmware summary + draw calls preview)
        StringBuilder txt = new StringBuilder(6144);
        CapturedBundle captured = captureDiagnosticBundle(
                console, target, DeveloperDiagnostics.HostInputTrace.NONE, null, null, 0.0, 0.0);
        if (captured != null) {
            DeveloperDiagnostics.ReportV2Extras v2WithPngs = captured.v2Extras()
                    .withHostMerge(null, null, extraFbs, extraPngPaths);
            txt.append(DeveloperDiagnostics.formatCopyableReport(
                    captured.reportSnapshot(), captured.romName(), captured.api(),
                    captured.gpu(), captured.driverInfo(), captured.hostInput(),
                    captured.telemetry(), v2WithPngs));
        } else {
            txt.append(buildDiagnosticReport(console, target, DeveloperDiagnostics.HostInputTrace.NONE));
        }
        txt.append('\n');
        txt.append("Resolução do framebuffer: ").append(video != null ? video.width() + "x" + video.height() : "-").append('\n');
        if (console instanceof ExperimentalConsole exp) {
            txt.append("Firmware/BIOS: ").append(exp.firmwareSummary()).append('\n');
        }
        txt.append("Limite do depurador de chamadas: ")
                .append(target.drawCallDebugLimit() < 0 ? "Todas" : target.drawCallDebugLimit()).append('\n');
        txt.append('\n');
        txt.append("Chamadas de desenho no quadro (").append(draws.size()).append("):\n");
        for (int i = 0; i < Math.min(draws.size(), 100); i++) {
            var d = draws.get(i);
            txt.append(String.format(Locale.ROOT, "  #%03d %-10s verts=%-4d tex=0x%08X %s %dx%d  %s%n",
                    d.callIndex(), d.primitive(), d.vertexCount(), d.texAddress(),
                    d.texFormat(), d.texWidth(), d.texHeight(), d.stateSummary()));
        }
        if (draws.size() > 100) {
            txt.append("  ... (").append(draws.size() - 100).append(" chamadas adicionais em chamadas_desenho.csv)\n");
        }
        Files.writeString(outDir.resolve("diagnostico.txt"), txt.toString(), StandardCharsets.UTF_8);

        // 3. Unsupported counters CSV
        StringBuilder unsCsv = new StringBuilder("chave,ocorrencias,ultimo_detalhe\n");
        for (var u : unsupported) {
            unsCsv.append(csv(u.key())).append(',')
                    .append(u.count()).append(',')
                    .append(csv(u.lastDetail())).append('\n');
        }
        Files.writeString(outDir.resolve("nao_suportados.csv"), unsCsv.toString(), StandardCharsets.UTF_8);

        // 4. Draw calls CSV
        StringBuilder drawCsv = new StringBuilder("quadro,chamada,primitiva,vertices,tex_endereco,tex_formato,tex_largura,tex_altura,estado\n");
        for (var d : draws) {
            drawCsv.append(d.frameIndex()).append(',')
                    .append(d.callIndex()).append(',')
                    .append(csv(d.primitive())).append(',')
                    .append(d.vertexCount()).append(',')
                    .append(String.format(Locale.ROOT, "0x%08X", d.texAddress())).append(',')
                    .append(csv(d.texFormat())).append(',')
                    .append(d.texWidth()).append(',')
                    .append(d.texHeight()).append(',')
                    .append(csv(d.stateSummary())).append('\n');
        }
        Files.writeString(outDir.resolve("chamadas_desenho.csv"), drawCsv.toString(), StandardCharsets.UTF_8);

        // 5. Textures CSV + PNG previews
        StringBuilder texCsv = new StringBuilder("indice,formato,codigo_formato,endereco,largura,altura,paleta_endereco,paleta_formato,ultimo_quadro\n");
        Path texDir = outDir.resolve("texturas");
        if (!textures.isEmpty()) {
            Files.createDirectories(texDir);
        }
        for (var t : textures) {
            texCsv.append(t.index()).append(',')
                    .append(csv(t.formatName())).append(',')
                    .append(String.format(Locale.ROOT, "0x%02X", t.formatCode())).append(',')
                    .append(String.format(Locale.ROOT, "0x%08X", t.address())).append(',')
                    .append(t.width()).append(',')
                    .append(t.height()).append(',')
                    .append(String.format(Locale.ROOT, "0x%08X", t.paletteAddress())).append(',')
                    .append(csv(t.paletteFormat())).append(',')
                    .append(t.lastFrame()).append('\n');
            if (t.width() > 0 && t.height() > 0 && t.argbPreview() != null
                    && t.argbPreview().length >= t.width() * t.height()) {
                BufferedImage img = new BufferedImage(t.width(), t.height(), BufferedImage.TYPE_INT_ARGB);
                int[] pixels = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
                System.arraycopy(t.argbPreview(), 0, pixels, 0, t.width() * t.height());
                String safeFmt = t.formatName().replaceAll("[^A-Za-z0-9_-]", "_");
                String file = String.format(Locale.ROOT, "tex_%03d_%s_%08X.png", t.index(), safeFmt, t.address());
                ImageIO.write(img, "png", texDir.resolve(file).toFile());
            }
        }
        Files.writeString(outDir.resolve("texturas.csv"), texCsv.toString(), StandardCharsets.UTF_8);

        return outDir;
    }

    private static String csv(String s) {
        if (s == null) return "";
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
            return '"' + s.replace("\"", "\"\"") + '"';
        }
        return s;
    }
}
