package org.example.touemu.ui;

import org.example.touemu.core.FrameStageMetrics;
import org.example.touemu.core.FrameStageMetrics.Stage;

import javax.swing.JPanel;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Stroke;
import java.util.Locale;

/**
 * Optional collapsible performance panel displaying a stacked per-frame stage time graph,
 * GPU real time overlay line, 1x / 2x budget lines, FPS, 1% low, spikes > 2x, and live culprit.
 */
final class PerformancePanel extends JPanel {
    private static final Color BG = new Color(18, 20, 26);
    private static final Color PLOT_BG = new Color(25, 28, 36);
    private static final Color GRID = new Color(56, 62, 76);
    private static final Color TEXT = new Color(232, 236, 244);
    private static final Color SUBTEXT = new Color(165, 174, 190);
    private static final Color LINE_1X = new Color(80, 200, 120, 190);
    private static final Color LINE_2X = new Color(245, 92, 92, 210);
    private static final Stroke DASHED = new BasicStroke(1.2f, BasicStroke.CAP_BUTT,
            BasicStroke.JOIN_MITER, 10f, new float[]{4f, 4f}, 0f);
    private static final Stroke GPU_STROKE = new BasicStroke(1.6f);

    private static final Color[] STAGE_COLORS = {
            new Color(78, 154, 241),  // CPU
            new Color(245, 166, 35),  // GPU_CMD
            new Color(255, 255, 255), // GPU_REAL (overlay line)
            new Color(166, 114, 240), // TEXTURE_UPLOAD
            new Color(235, 77, 130),  // SHADER_COMPILE
            new Color(239, 83, 80),   // FB_READBACK
            new Color(67, 181, 129),  // AUDIO
            new Color(255, 224, 102), // GC
            new Color(110, 198, 210)  // PRESENT
    };

    private static final int MAX_VISIBLE_FRAMES = 240;

    private FrameStageMetrics.Snapshot snapshot;
    private FrameStageMetrics.Summary summary;

    PerformancePanel() {
        setPreferredSize(new Dimension(640, 162));
        setMinimumSize(new Dimension(360, 140));
        setOpaque(true);
        setBackground(BG);
    }

    void update(FrameStageMetrics.Snapshot snapshot, FrameStageMetrics.Summary summary) {
        this.snapshot = snapshot;
        this.summary = summary;
        repaint();
    }

    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        Graphics2D g2 = (Graphics2D) g.create();
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth();
            int h = getHeight();
            g2.setColor(BG);
            g2.fillRect(0, 0, w, h);

            Font headerFont = new Font(Font.MONOSPACED, Font.BOLD, 12);
            Font smallFont = new Font(Font.SANS_SERIF, Font.PLAIN, 11);
            g2.setFont(headerFont);

            FrameStageMetrics.Summary s = summary;
            if (s == null || s.frameCount() == 0) {
                g2.setColor(SUBTEXT);
                g2.drawString("Painel de desempenho por etapa — aguardando quadros em execução…", 12, 24);
                return;
            }

            // Top summary line: FPS, 1% low, p99/max, spikes > 2x
            g2.setColor(TEXT);
            String topLine = String.format(Locale.ROOT,
                    "FPS: %.1f (meta %.1f)  |  1%% lento: %.1f FPS  |  média: %.2f ms  |  p99: %.2f ms  |  máx: %.2f ms  |  picos >2x: %d (%.1f%%)",
                    s.avgFps(), s.targetFrameRate(), s.onePercentLowFps(),
                    s.avgFrameMs(), s.p99FrameMs(), s.maxFrameMs(),
                    s.spikesOver2xCount(), s.spikesOver2xPercent());
            g2.drawString(topLine, 10, 17);

            // Second line: culprit headline
            g2.setFont(smallFont);
            g2.setColor(s.spikesOver2xCount() > 0 ? new Color(255, 190, 120) : new Color(150, 225, 175));
            g2.drawString(s.culprit().headline(), 10, 33);

            // Legend row at bottom
            int legendH = 22;
            int plotX = 44;
            int plotY = 40;
            int plotW = Math.max(40, w - plotX - 12);
            int plotH = Math.max(36, h - plotY - legendH - 6);

            g2.setColor(PLOT_BG);
            g2.fillRect(plotX, plotY, plotW, plotH);
            g2.setColor(GRID);
            g2.drawRect(plotX, plotY, plotW, plotH);

            double targetMs = s.targetFrameMs();
            double scaleMaxMs = Math.max(targetMs * 2.6, Math.min(120.0, s.maxFrameMs() * 1.1));

            // Y-axis ticks + 1x / 2x budget lines
            g2.setFont(smallFont);
            drawRefLine(g2, plotX, plotY, plotW, plotH, targetMs, scaleMaxMs, LINE_1X,
                    String.format(Locale.ROOT, "%.0fms", targetMs));
            drawRefLine(g2, plotX, plotY, plotW, plotH, targetMs * 2.0, scaleMaxMs, LINE_2X,
                    String.format(Locale.ROOT, "2x", targetMs * 2.0));
            g2.setColor(SUBTEXT);
            g2.drawString(String.format(Locale.ROOT, "%.0f", scaleMaxMs), 6, plotY + 10);
            g2.drawString("0", 24, plotY + plotH);

            FrameStageMetrics.Snapshot snap = snapshot;
            if (snap != null && snap.count() > 0) {
                int totalFrames = snap.count();
                int visible = Math.min(totalFrames, Math.min(MAX_VISIBLE_FRAMES, plotW));
                int startIdx = totalFrames - visible;
                double barW = (double) plotW / visible;

                int prevGpuX = -1;
                int prevGpuY = -1;
                int[] gpuXs = new int[visible];
                int[] gpuYs = new int[visible];
                int gpuPts = 0;

                for (int i = 0; i < visible; i++) {
                    int fi = startIdx + i;
                    int x0 = plotX + (int) Math.floor(i * barW);
                    int x1 = plotX + (int) Math.floor((i + 1) * barW);
                    int bw = Math.max(1, x1 - x0);
                    double accMs = 0.0;
                    for (Stage st : Stage.values()) {
                        if (st.isAsyncGpu()) continue;
                        double ms = snap.stageNs()[st.ordinal()][fi] / 1e6;
                        if (ms <= 0.0001) continue;
                        int yBottom = plotY + plotH - (int) Math.round(Math.min(1.0, accMs / scaleMaxMs) * plotH);
                        accMs += ms;
                        int yTop = plotY + plotH - (int) Math.round(Math.min(1.0, accMs / scaleMaxMs) * plotH);
                        int bh = Math.max(1, yBottom - yTop);
                        g2.setColor(STAGE_COLORS[st.ordinal()]);
                        g2.fillRect(x0, yTop, bw, bh);
                    }
                    double gpuMs = snap.stageNs()[Stage.GPU_REAL.ordinal()][fi] / 1e6;
                    if (gpuMs > 0.0) {
                        gpuXs[gpuPts] = x0 + bw / 2;
                        gpuYs[gpuPts] = plotY + plotH - (int) Math.round(Math.min(1.0, gpuMs / scaleMaxMs) * plotH);
                        gpuPts++;
                    }
                }
                if (gpuPts > 1) {
                    Stroke old = g2.getStroke();
                    g2.setStroke(GPU_STROKE);
                    g2.setColor(STAGE_COLORS[Stage.GPU_REAL.ordinal()]);
                    g2.drawPolyline(gpuXs, gpuYs, gpuPts);
                    g2.setStroke(old);
                }
            }

            // Legend
            int lx = 10;
            int ly = h - 7;
            g2.setFont(smallFont);
            for (Stage st : Stage.values()) {
                int idx = st.ordinal();
                g2.setColor(STAGE_COLORS[idx]);
                if (st.isAsyncGpu()) {
                    g2.drawLine(lx, ly - 4, lx + 10, ly - 4);
                } else {
                    g2.fillRect(lx, ly - 9, 9, 9);
                }
                g2.setColor(SUBTEXT);
                String label = String.format(Locale.ROOT, "%s %.1f", st.shortLabel(), s.stageAvgMs()[idx]);
                g2.drawString(label, lx + 12, ly);
                lx += g2.getFontMetrics().stringWidth(label) + 22;
                if (lx > w - 60) break;
            }
        } finally {
            g2.dispose();
        }
    }

    private static void drawRefLine(Graphics2D g2, int plotX, int plotY, int plotW, int plotH,
                                    double ms, double scaleMaxMs, Color color, String label) {
        if (ms > scaleMaxMs) return;
        int y = plotY + plotH - (int) Math.round((ms / scaleMaxMs) * plotH);
        Stroke old = g2.getStroke();
        g2.setStroke(DASHED);
        g2.setColor(color);
        g2.drawLine(plotX, y, plotX + plotW, y);
        g2.setStroke(old);
        g2.drawString(label, 4, Math.max(plotY + 10, y + 4));
    }
}
