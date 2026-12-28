package org.example.touemu.ui;

import org.example.touemu.core.Console;
import org.example.touemu.core.DeveloperDiagnostics;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.ListSelectionModel;
import javax.swing.Timer;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridLayout;
import java.awt.RenderingHints;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Developer Mode diagnostic window (opt-in, off by default) for GameCube and Nintendo 3DS:
 * <ol>
 *   <li>"Onde o jogo parou": boot stage, CPU state (executing/waiting/halted), PC/LR, last call,
 *       unsupported SVC/IPC/GX/register counters, and live call log;</li>
 *   <li>Visualizador de texturas: decoded textures with format, address, dimensions, and palette/TLUT;</li>
 *   <li>Depurador de chamadas de desenho & Despejo de quadro: step call-by-call (0, -1, +1, Todas),
 *       step 1 frame, and export full PNG + CSV + report dump outside the repository.</li>
 * </ol>
 */
final class DeveloperDiagnosticsDialog extends JDialog {
    private final Supplier<Console> consoleSupplier;
    private final Runnable stepFrameAction;
    private final Supplier<Path> dumpAction;
    private final Timer refreshTimer;

    // Tab 1: Where the game stopped + Unsupported counters + Call log
    private final JLabel lblConsole = new JLabel("-");
    private final JLabel lblBootStage = new JLabel("-");
    private final JLabel lblCpuState = new JLabel("-");
    private final JLabel lblPcLr = new JLabel("-");
    private final JLabel lblLastCall = new JLabel("-");
    private final JLabel lblExtra = new JLabel("-");
    private final DefaultTableModel unsupportedModel = new DefaultTableModel(
            new Object[]{"Categoria / Item", "Ocorrências", "Último detalhe"}, 0) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
    };
    private final DefaultTableModel logModel = new DefaultTableModel(
            new Object[]{"Quadro", "Categoria", "Serviço / Comando", "Detalhe", "Status"}, 0) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
    };
    private final JTable logTable = new JTable(logModel);
    private final JCheckBox onlyUnsupportedCheck = new JCheckBox("Apenas não suportados", false);

    // Tab 2: Texture Viewer
    private final DefaultTableModel textureModel = new DefaultTableModel(
            new Object[]{"#", "Formato", "Endereço", "Tamanho", "Paleta / TLUT", "Quadro"}, 0) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
    };
    private final JTable textureTable = new JTable(textureModel);
    private final TexturePreviewPanel texturePreview = new TexturePreviewPanel();
    private final JTextArea textureMeta = new JTextArea(6, 26);
    private final JComboBox<String> zoomBox = new JComboBox<>(new String[]{"Ajustar", "1x", "2x", "4x"});
    private List<DeveloperDiagnostics.TextureInfo> lastTextures = List.of();

    // Tab 3: Draw-call debugger & frame dump
    private final JLabel lblDrawLimit = new JLabel("Limite: Todas");
    private final DefaultTableModel drawModel = new DefaultTableModel(
            new Object[]{"#", "Primitiva", "Vértices", "Textura", "Formato", "Tamanho", "Estado"}, 0) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
    };
    private final JTable drawTable = new JTable(drawModel);
    private List<DeveloperDiagnostics.DrawCallInfo> lastDraws = List.of();

    DeveloperDiagnosticsDialog(JFrame owner, Supplier<Console> consoleSupplier,
                               Runnable stepFrameAction, Supplier<Path> dumpAction) {
        super(owner, "Modo Desenvolvedor — Diagnóstico (GameCube / 3DS)", false);
        this.consoleSupplier = consoleSupplier;
        this.stepFrameAction = stepFrameAction;
        this.dumpAction = dumpAction;

        setDefaultCloseOperation(HIDE_ON_CLOSE);
        setPreferredSize(new Dimension(980, 680));

        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Onde o jogo parou & Log", buildStatusTab());
        tabs.addTab("Visualizador de texturas", buildTexturesTab());
        tabs.addTab("Chamadas de desenho & Despejo", buildDrawCallsTab());
        add(tabs, BorderLayout.CENTER);

        JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 6));
        JButton dumpBtn = new JButton("Despejar quadro + diagnóstico…");
        dumpBtn.addActionListener(e -> performDump());
        JButton closeBtn = new JButton("Fechar");
        closeBtn.addActionListener(e -> hideAndReset());
        footer.add(dumpBtn);
        footer.add(closeBtn);
        add(footer, BorderLayout.SOUTH);

        pack();
        setLocationRelativeTo(owner);

        refreshTimer = new Timer(250, e -> refreshNow());
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                hideAndReset();
            }
        });
    }

    void openAndStart() {
        refreshNow();
        if (!refreshTimer.isRunning()) {
            refreshTimer.start();
        }
        setVisible(true);
        toFront();
    }

    void hideAndReset() {
        refreshTimer.stop();
        DeveloperDiagnostics.Target target = activeTarget();
        if (target != null) {
            target.setDrawCallDebugLimit(-1);
        }
        setVisible(false);
    }

    private DeveloperDiagnostics.Target activeTarget() {
        Console c = consoleSupplier.get();
        return c instanceof DeveloperDiagnostics.Target t ? t : null;
    }

    private JPanel buildStatusTab() {
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));

        JPanel statusGrid = new JPanel(new GridLayout(6, 2, 8, 4));
        statusGrid.setBorder(BorderFactory.createTitledBorder("Estado atual — onde o jogo parou"));
        Font mono = new Font(Font.MONOSPACED, Font.PLAIN, 12);
        for (JLabel v : List.of(lblConsole, lblBootStage, lblCpuState, lblPcLr, lblLastCall, lblExtra)) {
            v.setFont(mono);
        }
        statusGrid.add(new JLabel("Console:"));
        statusGrid.add(lblConsole);
        statusGrid.add(new JLabel("Etapa do boot:"));
        statusGrid.add(lblBootStage);
        statusGrid.add(new JLabel("Estado da CPU:"));
        statusGrid.add(lblCpuState);
        statusGrid.add(new JLabel("PC / LR:"));
        statusGrid.add(lblPcLr);
        statusGrid.add(new JLabel("Último serviço / comando:"));
        statusGrid.add(lblLastCall);
        statusGrid.add(new JLabel("Resumo:"));
        statusGrid.add(lblExtra);
        root.add(statusGrid, BorderLayout.NORTH);

        // Unsupported counters table
        JTable unsupportedTable = new JTable(unsupportedModel);
        unsupportedTable.setAutoCreateRowSorter(true);
        unsupportedTable.getColumnModel().getColumn(0).setPreferredWidth(220);
        unsupportedTable.getColumnModel().getColumn(1).setPreferredWidth(90);
        unsupportedTable.getColumnModel().getColumn(2).setPreferredWidth(360);

        JPanel unsPanel = new JPanel(new BorderLayout(4, 4));
        JPanel unsHeader = new JPanel(new BorderLayout());
        unsHeader.add(new JLabel("Contadores de 'não suportado' (o que falta implementar)"), BorderLayout.WEST);
        JButton clearBtn = new JButton("Limpar contadores");
        clearBtn.addActionListener(e -> {
            var t = activeTarget();
            if (t != null) {
                t.clearDiagnosticCounters();
                refreshNow();
            }
        });
        unsHeader.add(clearBtn, BorderLayout.EAST);
        unsPanel.add(unsHeader, BorderLayout.NORTH);
        unsPanel.add(new JScrollPane(unsupportedTable), BorderLayout.CENTER);

        // Live call log
        logTable.getColumnModel().getColumn(0).setPreferredWidth(60);
        logTable.getColumnModel().getColumn(1).setPreferredWidth(85);
        logTable.getColumnModel().getColumn(2).setPreferredWidth(180);
        logTable.getColumnModel().getColumn(3).setPreferredWidth(340);
        logTable.getColumnModel().getColumn(4).setPreferredWidth(100);
        onlyUnsupportedCheck.addActionListener(e -> refreshNow());

        JPanel logPanel = new JPanel(new BorderLayout(4, 4));
        JPanel logHeader = new JPanel(new BorderLayout());
        logHeader.add(new JLabel("Log recente de chamadas (SVCs/serviços 3DS e comandos GX/regs GC)"), BorderLayout.WEST);
        logHeader.add(onlyUnsupportedCheck, BorderLayout.EAST);
        logPanel.add(logHeader, BorderLayout.NORTH);
        logPanel.add(new JScrollPane(logTable), BorderLayout.CENTER);

        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, unsPanel, logPanel);
        split.setResizeWeight(0.45);
        root.add(split, BorderLayout.CENTER);
        return root;
    }

    private JPanel buildTexturesTab() {
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));

        textureTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        textureTable.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                updateSelectedTexture();
            }
        });

        JPanel right = new JPanel(new BorderLayout(6, 6));
        JPanel zoomBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        zoomBar.add(new JLabel("Zoom:"));
        zoomBox.addActionListener(e -> {
            texturePreview.setZoomMode((String) zoomBox.getSelectedItem());
            texturePreview.repaint();
        });
        zoomBar.add(zoomBox);
        right.add(zoomBar, BorderLayout.NORTH);
        right.add(new JScrollPane(texturePreview), BorderLayout.CENTER);

        textureMeta.setEditable(false);
        textureMeta.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        textureMeta.setBorder(BorderFactory.createTitledBorder("Metadados da textura"));
        right.add(textureMeta, BorderLayout.SOUTH);

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, new JScrollPane(textureTable), right);
        split.setResizeWeight(0.55);
        root.add(split, BorderLayout.CENTER);
        return root;
    }

    private JPanel buildDrawCallsTab() {
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));

        JPanel controls = new JPanel();
        controls.setLayout(new BoxLayout(controls, BoxLayout.X_AXIS));
        JButton btnZero = new JButton("0");
        JButton btnPrev = new JButton("-1");
        JButton btnNext = new JButton("+1");
        JButton btnAll = new JButton("Todas");
        JButton btnStepFrame = new JButton("Avançar 1 quadro");
        JButton btnDump = new JButton("Despejar quadro…");

        btnZero.addActionListener(e -> adjustDrawLimit(0));
        btnPrev.addActionListener(e -> stepDrawLimit(-1));
        btnNext.addActionListener(e -> stepDrawLimit(+1));
        btnAll.addActionListener(e -> adjustDrawLimit(-1));
        btnStepFrame.addActionListener(e -> {
            stepFrameAction.run();
            refreshNow();
        });
        btnDump.addActionListener(e -> performDump());

        controls.add(lblDrawLimit);
        controls.add(Box.createHorizontalStrut(12));
        controls.add(btnZero);
        controls.add(Box.createHorizontalStrut(4));
        controls.add(btnPrev);
        controls.add(Box.createHorizontalStrut(4));
        controls.add(btnNext);
        controls.add(Box.createHorizontalStrut(4));
        controls.add(btnAll);
        controls.add(Box.createHorizontalStrut(12));
        controls.add(btnStepFrame);
        controls.add(Box.createHorizontalGlue());
        controls.add(btnDump);
        root.add(controls, BorderLayout.NORTH);

        drawTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        drawTable.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                int row = drawTable.getSelectedRow();
                if (row >= 0 && row < lastDraws.size()) {
                    // Clicking a row lets the user inspect up to that draw call on the next frame
                    var t = activeTarget();
                    if (t != null && t.drawCallDebugLimit() >= 0) {
                        t.setDrawCallDebugLimit(row + 1);
                        updateDrawLimitLabel(t);
                    }
                }
            }
        });
        root.add(new JScrollPane(drawTable), BorderLayout.CENTER);
        return root;
    }

    private void adjustDrawLimit(int newLimit) {
        var t = activeTarget();
        if (t == null) return;
        t.setDrawCallDebugLimit(newLimit);
        updateDrawLimitLabel(t);
        stepFrameAction.run();
        refreshNow();
    }

    private void stepDrawLimit(int delta) {
        var t = activeTarget();
        if (t == null) return;
        int total = lastDraws.size();
        int current = t.drawCallDebugLimit();
        int next;
        if (current < 0) {
            next = delta < 0 ? Math.max(0, total - 1) : 1;
        } else {
            next = Math.max(0, Math.min(Math.max(total, current + 1), current + delta));
        }
        t.setDrawCallDebugLimit(next);
        updateDrawLimitLabel(t);
        stepFrameAction.run();
        refreshNow();
    }

    private void updateDrawLimitLabel(DeveloperDiagnostics.Target t) {
        int lim = t.drawCallDebugLimit();
        int total = lastDraws.size();
        lblDrawLimit.setText(lim < 0
                ? "Limite: Todas (" + total + " chamadas)"
                : "Limite: " + lim + " / " + total + " chamadas");
    }

    private void performDump() {
        try {
            Path dir = dumpAction.get();
            if (dir == null) {
                JOptionPane.showMessageDialog(this, "Nenhum jogo de GameCube ou 3DS está aberto.",
                        "Despejo de quadro", JOptionPane.WARNING_MESSAGE);
                return;
            }
            JOptionPane.showMessageDialog(this,
                    "Despejo salvo em:\n" + dir.toAbsolutePath()
                            + "\n\nArquivos: frame.png, diagnostico.txt, nao_suportados.csv, chamadas_desenho.csv, texturas.csv e texturas/.",
                    "Despejo de quadro concluído", JOptionPane.INFORMATION_MESSAGE);
        } catch (RuntimeException ex) {
            Throwable cause = ex.getCause() instanceof IOException ? ex.getCause() : ex;
            JOptionPane.showMessageDialog(this, "Falha ao despejar quadro: " + cause.getMessage(),
                    "Erro no despejo", JOptionPane.ERROR_MESSAGE);
        }
    }

    void refreshNow() {
        DeveloperDiagnostics.Target target = activeTarget();
        if (target == null) {
            lblConsole.setText("Nenhum jogo de GameCube ou 3DS aberto");
            lblBootStage.setText("-");
            lblCpuState.setText("-");
            lblPcLr.setText("-");
            lblLastCall.setText("-");
            lblExtra.setText("Abra um jogo de GameCube ou 3DS com o Modo Desenvolvedor ativo.");
            return;
        }
        DeveloperDiagnostics.BootStatus boot = target.diagnosticBootStatus();
        lblConsole.setText(boot.consoleName());
        lblBootStage.setText(boot.bootStage());
        lblCpuState.setText(boot.cpuState() + "  (threads: " + boot.activeThreads()
                + ", instr: " + boot.totalInstructions() + ")");
        lblPcLr.setText("PC=" + boot.pcHex() + "  LR=" + boot.lrHex());
        lblLastCall.setText(boot.lastCall());
        lblExtra.setText(boot.extraSummary());

        // Refresh unsupported counters
        var uns = target.unsupportedCounters();
        unsupportedModel.setRowCount(0);
        for (var u : uns) {
            unsupportedModel.addRow(new Object[]{u.key(), u.count(), u.lastDetail()});
        }

        // Refresh log
        var logs = target.recentDiagnosticLog();
        boolean onlyUns = onlyUnsupportedCheck.isSelected();
        logModel.setRowCount(0);
        for (int i = logs.size() - 1; i >= 0; i--) {
            var e = logs.get(i);
            if (onlyUns && !e.unsupported()) continue;
            logModel.addRow(new Object[]{e.frame(), e.category(), e.name(), e.detail(),
                    e.unsupported() ? "NÃO SUPORTADO" : "OK"});
        }

        // Refresh textures while keeping selection by address+format
        int prevRow = textureTable.getSelectedRow();
        long prevKey = -1L;
        if (prevRow >= 0 && prevRow < lastTextures.size()) {
            var prev = lastTextures.get(prevRow);
            prevKey = (((long) prev.address()) << 16) ^ prev.formatCode();
        }
        lastTextures = new ArrayList<>(target.capturedTextures());
        textureModel.setRowCount(0);
        int restoreRow = -1;
        for (int i = 0; i < lastTextures.size(); i++) {
            var t = lastTextures.get(i);
            long k = (((long) t.address()) << 16) ^ t.formatCode();
            if (k == prevKey) restoreRow = i;
            String pal = t.paletteAddress() == 0
                    ? t.paletteFormat()
                    : String.format(Locale.ROOT, "%s @ 0x%08X", t.paletteFormat(), t.paletteAddress());
            textureModel.addRow(new Object[]{
                    t.index(),
                    t.formatName(),
                    String.format(Locale.ROOT, "0x%08X", t.address()),
                    t.width() + "x" + t.height(),
                    pal,
                    t.lastFrame()
            });
        }
        if (restoreRow >= 0) {
            textureTable.setRowSelectionInterval(restoreRow, restoreRow);
        } else if (!lastTextures.isEmpty() && prevRow < 0) {
            textureTable.setRowSelectionInterval(0, 0);
        }
        updateSelectedTexture();

        // Refresh draw calls
        lastDraws = new ArrayList<>(target.frameDrawCalls());
        drawModel.setRowCount(0);
        for (var d : lastDraws) {
            drawModel.addRow(new Object[]{
                    d.callIndex(),
                    d.primitive(),
                    d.vertexCount(),
                    String.format(Locale.ROOT, "0x%08X", d.texAddress()),
                    d.texFormat(),
                    d.texWidth() + "x" + d.texHeight(),
                    d.stateSummary()
            });
        }
        updateDrawLimitLabel(target);
    }

    private void updateSelectedTexture() {
        int row = textureTable.getSelectedRow();
        if (row < 0 || row >= lastTextures.size()) {
            texturePreview.setTexture(null);
            textureMeta.setText("Selecione uma textura na tabela.");
            return;
        }
        var t = lastTextures.get(row);
        texturePreview.setTexture(t);
        textureMeta.setText(String.format(Locale.ROOT,
                "Formato:  %s (código 0x%02X)%n"
                        + "Endereço: 0x%08X%n"
                        + "Tamanho:  %d x %d px%n"
                        + "Paleta:   %s (end. 0x%08X)%n"
                        + "Quadro:   %d",
                t.formatName(), t.formatCode(), t.address(), t.width(), t.height(),
                t.paletteFormat(), t.paletteAddress(), t.lastFrame()));
    }

    private static final class TexturePreviewPanel extends JPanel {
        private BufferedImage image;
        private String zoomMode = "Ajustar";

        TexturePreviewPanel() {
            setPreferredSize(new Dimension(280, 280));
        }

        void setZoomMode(String mode) {
            this.zoomMode = mode == null ? "Ajustar" : mode;
            revalidate();
        }

        void setTexture(DeveloperDiagnostics.TextureInfo tex) {
            if (tex == null || tex.width() <= 0 || tex.height() <= 0
                    || tex.argbPreview() == null || tex.argbPreview().length < tex.width() * tex.height()) {
                this.image = null;
            } else {
                BufferedImage img = new BufferedImage(tex.width(), tex.height(), BufferedImage.TYPE_INT_ARGB);
                int[] pixels = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
                System.arraycopy(tex.argbPreview(), 0, pixels, 0, tex.width() * tex.height());
                this.image = img;
            }
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g;
            // Checkerboard background to make alpha transparency obvious
            int tile = 12;
            for (int y = 0; y < getHeight(); y += tile) {
                for (int x = 0; x < getWidth(); x += tile) {
                    boolean light = (((x / tile) + (y / tile)) & 1) == 0;
                    g2.setColor(light ? new Color(210, 210, 210) : new Color(160, 160, 160));
                    g2.fillRect(x, y, tile, tile);
                }
            }
            if (image == null) {
                g2.setColor(Color.DARK_GRAY);
                g2.drawString("Sem prévia", 16, 24);
                return;
            }
            int drawW;
            int drawH;
            switch (zoomMode) {
                case "1x" -> { drawW = image.getWidth(); drawH = image.getHeight(); }
                case "2x" -> { drawW = image.getWidth() * 2; drawH = image.getHeight() * 2; }
                case "4x" -> { drawW = image.getWidth() * 4; drawH = image.getHeight() * 4; }
                default -> {
                    double scale = Math.min((double) (getWidth() - 16) / image.getWidth(),
                            (double) (getHeight() - 16) / image.getHeight());
                    scale = Math.max(0.25, scale);
                    drawW = Math.max(1, (int) Math.round(image.getWidth() * scale));
                    drawH = Math.max(1, (int) Math.round(image.getHeight() * scale));
                }
            }
            int x = (getWidth() - drawW) / 2;
            int y = (getHeight() - drawH) / 2;
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            g2.drawImage(image, x, y, drawW, drawH, null);
        }
    }
}
