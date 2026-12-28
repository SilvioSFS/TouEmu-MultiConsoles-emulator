package org.example.touemu.ui;

import org.example.touemu.core.Console;
import org.example.touemu.core.DeveloperDiagnostics;
import org.example.touemu.core.ExperimentalConsole;
import org.example.touemu.core.Video;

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

        // 2. Human-readable report
        StringBuilder txt = new StringBuilder(4096);
        txt.append("TouEmu — Despejo de Quadro e Diagnóstico (Modo Desenvolvedor)\n");
        txt.append("=============================================================\n");
        txt.append("Console: ").append(boot.consoleName()).append('\n');
        txt.append("ROM: ").append(console.rom() != null ? console.rom().fileName() : "(nenhuma)").append('\n');
        txt.append("Resolução do framebuffer: ").append(video != null ? video.width() + "x" + video.height() : "-").append('\n');
        txt.append("Etapa do boot: ").append(boot.bootStage()).append('\n');
        txt.append("Estado da CPU: ").append(boot.cpuState()).append('\n');
        txt.append("PC / LR: ").append(boot.pcHex()).append(" / ").append(boot.lrHex()).append('\n');
        txt.append("Último serviço/comando: ").append(boot.lastCall()).append('\n');
        txt.append("Instruções totais: ").append(boot.totalInstructions()).append('\n');
        txt.append("Threads ativas: ").append(boot.activeThreads()).append('\n');
        txt.append("Detalhes: ").append(boot.extraSummary()).append('\n');
        if (console instanceof ExperimentalConsole exp) {
            txt.append("Firmware/BIOS: ").append(exp.firmwareSummary()).append('\n');
        }
        txt.append("Limite do depurador de chamadas: ")
                .append(target.drawCallDebugLimit() < 0 ? "Todas" : target.drawCallDebugLimit()).append('\n');
        txt.append('\n');

        txt.append("Contadores de 'não suportado' (").append(unsupported.size()).append(" tipos):\n");
        if (unsupported.isEmpty()) {
            txt.append("  (nenhum registrado)\n");
        } else {
            for (var u : unsupported) {
                txt.append(String.format(Locale.ROOT, "  %-34s x%-8d  %s%n", u.key(), u.count(), u.lastDetail()));
            }
        }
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
        txt.append('\n');

        txt.append("Log recente (").append(logs.size()).append(" entradas):\n");
        for (var e : logs) {
            txt.append(String.format(Locale.ROOT, "  [Q%d] %-8s %-24s %s%s%n",
                    e.frame(), e.category(), e.name(), e.detail(), e.unsupported() ? "  [NAO SUPORTADO]" : ""));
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
