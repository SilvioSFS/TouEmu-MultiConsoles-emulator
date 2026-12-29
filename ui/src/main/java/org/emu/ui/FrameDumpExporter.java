package org.emu.ui;

import org.emu.core.Console;
import org.emu.core.DeveloperDiagnostics;
import org.emu.core.ExperimentalConsole;
import org.emu.core.GpuRendererConfig;
import org.emu.core.GraphicsBackend;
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
import java.util.List;
import java.util.Locale;

/**
 * Exports a complete diagnostic frame dump (PNG framebuffer, decoded texture previews,
 * unsupported counters CSV, draw-call list CSV, and boot/CPU status report) into the
 * user data directory (outside the Git repository).
 */
public final class FrameDumpExporter {
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT);

    private FrameDumpExporter() { }

    public static Path defaultRootDirectory() {
        return DesktopFiles.directory().resolve("diagnosticos");
    }

    /**
     * Builds the complete copy-pasteable plain-text diagnostic report for the active console,
     * including active graphics backend (OpenGL/Vulkan/Software, GPU, driver), execution uptime,
     * last 30 PCs (per thread on 3DS), instruction histogram, interrupts, SI/HID input trace,
     * DVD reads, Timebase/Decrementer, threads/wait objects, services, and unsupported counters.
     */
    public static String buildDiagnosticReport(Console console, DeveloperDiagnostics.Target target,
                                               DeveloperDiagnostics.HostInputTrace hostInput) {
        if (console == null || target == null) {
            return "Nenhum jogo de GameCube ou Nintendo 3DS está aberto.";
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
        return DeveloperDiagnostics.formatCopyableReport(
                target.diagnosticReportSnapshot(), romName, api, gpu, driverInfo, hostInput);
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

        // 1. Framebuffer PNG
        Video video = console.video();
        if (video != null && video.width() > 0 && video.height() > 0) {
            BufferedImage frameImg = new BufferedImage(video.width(), video.height(), BufferedImage.TYPE_INT_ARGB);
            int[] dst = ((DataBufferInt) frameImg.getRaster().getDataBuffer()).getData();
            video.copyArgbTo(dst);
            ImageIO.write(frameImg, "png", outDir.resolve("frame.png").toFile());
        }

        // Collect diagnostic snapshots
        DeveloperDiagnostics.BootStatus boot = target.diagnosticBootStatus();
        List<DeveloperDiagnostics.UnsupportedStat> unsupported = target.unsupportedCounters();
        List<DeveloperDiagnostics.LogEntry> logs = target.recentDiagnosticLog();
        List<DeveloperDiagnostics.TextureInfo> textures = target.capturedTextures();
        List<DeveloperDiagnostics.DrawCallInfo> draws = target.frameDrawCalls();

        // 2. Human-readable report (unified rich report + firmware summary + draw calls preview)
        StringBuilder txt = new StringBuilder(6144);
        txt.append(buildDiagnosticReport(console, target, DeveloperDiagnostics.HostInputTrace.NONE));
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
