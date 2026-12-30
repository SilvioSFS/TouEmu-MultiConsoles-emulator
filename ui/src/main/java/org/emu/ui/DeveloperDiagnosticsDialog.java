// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.Console;
import org.emu.core.DeveloperDiagnostics;
import org.emu.core.GpuRendererConfig;
import org.emu.core.GraphicsBackend;
import org.emu.ui.gl.OpenGlBackendFactory;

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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Developer Mode diagnostic window (opt-in, off by default) for GameCube and Nintendo 3DS:
 * <ol>
 *   <li>"Onde o jogo parou": stall alert, boot stage, CPU state, PC/LR, last call, unsupported
 *       SVC/IPC/GX/register counters, and live call log;</li>
 *   <li>"Threads, IRQs & Histograma": graphics backend, uptime, Timebase/DEC, DVD reads,
 *       interrupts generated vs. serviced, threads with wait objects, instruction histogram,
 *       services called, and last 30 PCs;</li>
 *   <li>"Rastreador de entrada": live 3-stage path (Host keyboard/gamepad → Logical controller
 *       → Emulated SI/HID read by game);</li>
 *   <li>"Visualizador de texturas": decoded textures with format, address, dimensions, palette/TLUT;</li>
 *   <li>"Chamadas de desenho & Despejo": call-by-call stepper and full frame dump export.</li>
 * </ol>
 */
final class DeveloperDiagnosticsDialog extends JDialog {
    record CopyResult(Path savedFile, int pngCount, boolean copiedToClipboard) {
        CopyResult(Path savedFile, boolean copiedToClipboard) {
            this(savedFile, 0, copiedToClipboard);
        }
    }

    private final Supplier<Console> consoleSupplier;
    private final Runnable stepFrameAction;
    private final Supplier<Path> dumpAction;
    private final Supplier<CopyResult> copyReportAction;
    private final Supplier<DeveloperDiagnostics.HostInputTrace> inputTraceSupplier;
    private final Consumer<ControlAction> injectInputAction;
    private final Timer refreshTimer;

    // Tab 1: Where the game stopped + Stall alert + Unsupported counters + Call log
    private final JPanel stallBox = new JPanel(new BorderLayout(8, 4));
    private final JLabel lblStallStatus = new JLabel("Detector de travamento: sem travamento detectado.");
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

    // Tab 2: Threads, IRQs, Timebase/DEC, DVD, Histogram, Services & Last 30 PCs
    private final JLabel lblBackendInfo = new JLabel("-");
    private final JLabel lblTimingInfo = new JLabel("-");
    private final JLabel lblDvdInfo = new JLabel("-");
    private final DefaultTableModel irqModel = new DefaultTableModel(
            new Object[]{"Fonte", "Geradas", "Atendidas", "Pendente", "Habilitada"}, 0) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
    };
    private final DefaultTableModel threadModel = new DefaultTableModel(
            new Object[]{"ID", "Thread", "Estado", "PC", "LR", "Instruções", "Instr/q", "Bloqueio", "Objeto de espera"}, 0) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
    };
    private final DefaultTableModel histModel = new DefaultTableModel(
            new Object[]{"Instrução", "Contagem", "%"}, 0) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
    };
    private final DefaultTableModel servicesModel = new DefaultTableModel(
            new Object[]{"Serviço", "Chamadas", "Último comando"}, 0) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
    };
    private final JTextArea recentPcsArea = new JTextArea(5, 60);

    // Tab 3: Real-time Input Tracker
    private final JLabel lblInputVerdict = new JLabel("Aguardando sessão…");
    private final JLabel lblInputHostRaw = new JLabel("-");
    private final JLabel lblInputHostFlags = new JLabel("-");
    private final JLabel lblInputLogicalActions = new JLabel("-");
    private final JLabel lblInputLogicalButtons = new JLabel("-");
    private final JLabel lblInputLogicalAnalogs = new JLabel("-");
    private final JLabel lblInputDeviceCounts = new JLabel("-");
    private final JLabel lblInputGameSeen = new JLabel("-");
    private final JLabel lblInputDeviceRegs = new JLabel("-");

    // Tab 4: Texture Viewer
    private final DefaultTableModel textureModel = new DefaultTableModel(
            new Object[]{"#", "Formato", "Endereço", "Tamanho", "Paleta / TLUT", "Quadro"}, 0) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
    };
    private final JTable textureTable = new JTable(textureModel);
    private final TexturePreviewPanel texturePreview = new TexturePreviewPanel();
    private final JTextArea textureMeta = new JTextArea(6, 26);
    private final JComboBox<String> zoomBox = new JComboBox<>(new String[]{"Ajustar", "1x", "2x", "4x"});
    private List<DeveloperDiagnostics.TextureInfo> lastTextures = List.of();

    // Tab 5: Draw-call debugger & frame dump
    private final JLabel lblDrawLimit = new JLabel("Limite: Todas");
    private final DefaultTableModel drawModel = new DefaultTableModel(
            new Object[]{"#", "Primitiva", "Vértices", "Textura", "Formato", "Tamanho", "Estado"}, 0) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
    };
    private final JTable drawTable = new JTable(drawModel);
    private List<DeveloperDiagnostics.DrawCallInfo> lastDraws = List.of();

    // Footer status feedback
    private final JLabel lblFooterStatus = new JLabel(" ");

    DeveloperDiagnosticsDialog(JFrame owner, Supplier<Console> consoleSupplier,
                               Runnable stepFrameAction, Supplier<Path> dumpAction,
                               Supplier<CopyResult> copyReportAction,
                               Supplier<DeveloperDiagnostics.HostInputTrace> inputTraceSupplier) {
        this(owner, consoleSupplier, stepFrameAction, dumpAction, copyReportAction, inputTraceSupplier, null);
    }

    DeveloperDiagnosticsDialog(JFrame owner, Supplier<Console> consoleSupplier,
                               Runnable stepFrameAction, Supplier<Path> dumpAction,
                               Supplier<CopyResult> copyReportAction,
                               Supplier<DeveloperDiagnostics.HostInputTrace> inputTraceSupplier,
                               Consumer<ControlAction> injectInputAction) {
        super(owner, "Modo Desenvolvedor — Diagnóstico (GameCube / 3DS)", false);
        this.consoleSupplier = consoleSupplier;
        this.stepFrameAction = stepFrameAction;
        this.dumpAction = dumpAction;
        this.copyReportAction = copyReportAction;
        this.inputTraceSupplier = inputTraceSupplier;
        this.injectInputAction = injectInputAction;

        setDefaultCloseOperation(HIDE_ON_CLOSE);
        setPreferredSize(new Dimension(1080, 760));

        add(buildInputInjectionToolbar(), BorderLayout.NORTH);

        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Onde o jogo parou & Log", buildStatusTab());
        tabs.addTab("Threads, IRQs & Histograma", buildThreadsIrqsTab());
        tabs.addTab("Rastreador de entrada", buildInputTrackerTab());
        tabs.addTab("Visualizador de texturas", buildTexturesTab());
        tabs.addTab("Chamadas de desenho & Despejo", buildDrawCallsTab());
        add(tabs, BorderLayout.CENTER);

        JPanel footer = new JPanel(new BorderLayout(8, 4));
        footer.setBorder(BorderFactory.createEmptyBorder(4, 10, 6, 10));
        lblFooterStatus.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        footer.add(lblFooterStatus, BorderLayout.CENTER);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 2));
        JButton copyReportBtn = new JButton("Copiar relatório de diagnóstico");
        copyReportBtn.setToolTipText("Copia o relatório v2 completo para a área de transferência e grava .txt + PNGs dos framebuffers na pasta de dados do usuário");
        copyReportBtn.addActionListener(e -> performCopyReport());
        JButton dumpBtn = new JButton("Despejar quadro + diagnóstico…");
        dumpBtn.addActionListener(e -> performDump());
        JButton closeBtn = new JButton("Fechar");
        closeBtn.addActionListener(e -> hideAndReset());
        buttons.add(copyReportBtn);
        buttons.add(dumpBtn);
        buttons.add(closeBtn);
        footer.add(buttons, BorderLayout.EAST);
        add(footer, BorderLayout.SOUTH);

        pack();
        setLocationRelativeTo(owner);

        refreshTimer = new Timer(200, e -> refreshNow());
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                hideAndReset();
            }
        });
    }

    private JPanel buildInputInjectionToolbar() {
        JPanel bar = new JPanel(new BorderLayout(8, 2));
        bar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, new Color(195, 200, 210)),
                BorderFactory.createEmptyBorder(5, 10, 5, 10)));
        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 0));
        JLabel title = new JLabel("Injetar entrada:");
        title.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
        left.add(title);
        addInjectButton(left, "Start", ControlAction.START);
        addInjectButton(left, "A", ControlAction.A);
        addInjectButton(left, "B", ControlAction.B);
        addInjectButton(left, "↑", ControlAction.UP);
        addInjectButton(left, "↓", ControlAction.DOWN);
        addInjectButton(left, "←", ControlAction.LEFT);
        addInjectButton(left, "→", ControlAction.RIGHT);
        bar.add(left, BorderLayout.WEST);

        JLabel bgNote = new JLabel("2º plano ativo (não pausa ao trocar foco)");
        bgNote.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
        bgNote.setForeground(new Color(30, 110, 50));
        bar.add(bgNote, BorderLayout.EAST);
        return bar;
    }

    private void addInjectButton(JPanel target, String label, ControlAction action) {
        JButton btn = new JButton(label);
        btn.setFocusable(false);
        btn.setToolTipText("Envia pulso de " + label + " (~180 ms) direto para o console ativo (direcionais acionam D-Pad + analógico).");
        btn.addActionListener(e -> {
            if (injectInputAction != null) {
                injectInputAction.accept(action);
                lblFooterStatus.setText("Entrada injetada (180 ms): " + label + " — veja a resposta no jogo e no Rastreador de entrada.");
            }
        });
        target.add(btn);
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

        JPanel northWrap = new JPanel(new BorderLayout(6, 6));

        // Stall detector alert bar
        stallBox.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(110, 150, 110)),
                BorderFactory.createEmptyBorder(6, 10, 6, 10)));
        stallBox.setBackground(new Color(235, 245, 235));
        lblStallStatus.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
        stallBox.add(lblStallStatus, BorderLayout.CENTER);
        northWrap.add(stallBox, BorderLayout.NORTH);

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
        northWrap.add(statusGrid, BorderLayout.CENTER);
        root.add(northWrap, BorderLayout.NORTH);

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

    private JPanel buildThreadsIrqsTab() {
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));

        Font mono = new Font(Font.MONOSPACED, Font.PLAIN, 12);
        JPanel topGrid = new JPanel(new GridLayout(3, 1, 4, 4));
        topGrid.setBorder(BorderFactory.createTitledBorder("Backend gráfico, tempo / Timebase & DVD"));
        for (JLabel l : List.of(lblBackendInfo, lblTimingInfo, lblDvdInfo)) {
            l.setFont(mono);
            topGrid.add(l);
        }
        root.add(topGrid, BorderLayout.NORTH);

        JTable irqTable = new JTable(irqModel);
        JPanel irqPanel = new JPanel(new BorderLayout(4, 4));
        irqPanel.setBorder(BorderFactory.createTitledBorder("Interrupções (geradas vs. atendidas)"));
        irqPanel.add(new JScrollPane(irqTable), BorderLayout.CENTER);

        JTable histTable = new JTable(histModel);
        JPanel histPanel = new JPanel(new BorderLayout(4, 4));
        histPanel.setBorder(BorderFactory.createTitledBorder("Histograma das instruções mais executadas"));
        histPanel.add(new JScrollPane(histTable), BorderLayout.CENTER);

        JSplitPane upperSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, irqPanel, histPanel);
        upperSplit.setResizeWeight(0.55);

        JTable threadTable = new JTable(threadModel);
        threadTable.getColumnModel().getColumn(0).setPreferredWidth(36);
        threadTable.getColumnModel().getColumn(1).setPreferredWidth(145);
        threadTable.getColumnModel().getColumn(2).setPreferredWidth(85);
        threadTable.getColumnModel().getColumn(3).setPreferredWidth(88);
        threadTable.getColumnModel().getColumn(4).setPreferredWidth(88);
        threadTable.getColumnModel().getColumn(5).setPreferredWidth(90);
        threadTable.getColumnModel().getColumn(6).setPreferredWidth(75);
        threadTable.getColumnModel().getColumn(7).setPreferredWidth(75);
        threadTable.getColumnModel().getColumn(8).setPreferredWidth(210);
        JPanel threadPanel = new JPanel(new BorderLayout(4, 4));
        threadPanel.setBorder(BorderFactory.createTitledBorder("Threads e objeto de espera (3DS / GameCube)"));
        threadPanel.add(new JScrollPane(threadTable), BorderLayout.CENTER);

        JTable servicesTable = new JTable(servicesModel);
        JPanel servicesPanel = new JPanel(new BorderLayout(4, 4));
        servicesPanel.setBorder(BorderFactory.createTitledBorder("Serviços chamados"));
        servicesPanel.add(new JScrollPane(servicesTable), BorderLayout.CENTER);

        JSplitPane midSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, threadPanel, servicesPanel);
        midSplit.setResizeWeight(0.68);

        JSplitPane centerSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, upperSplit, midSplit);
        centerSplit.setResizeWeight(0.48);
        root.add(centerSplit, BorderLayout.CENTER);

        recentPcsArea.setEditable(false);
        recentPcsArea.setFont(mono);
        JScrollPane pcsScroll = new JScrollPane(recentPcsArea);
        pcsScroll.setBorder(BorderFactory.createTitledBorder("Últimos 30 valores de PC (por thread)"));
        root.add(pcsScroll, BorderLayout.SOUTH);
        return root;
    }

    private JPanel buildInputTrackerTab() {
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        Font mono = new Font(Font.MONOSPACED, Font.PLAIN, 12);
        lblInputVerdict.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
        JPanel verdictBar = new JPanel(new BorderLayout());
        verdictBar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createTitledBorder("Diagnóstico rápido do caminho de entrada"),
                BorderFactory.createEmptyBorder(4, 8, 4, 8)));
        verdictBar.add(lblInputVerdict, BorderLayout.CENTER);
        root.add(verdictBar, BorderLayout.NORTH);

        JPanel stages = new JPanel(new GridLayout(3, 1, 8, 10));

        // Stage 1: Host keyboard/gamepad
        JPanel stage1 = new JPanel(new GridLayout(2, 2, 8, 4));
        stage1.setBorder(BorderFactory.createTitledBorder("1. Entrada física no computador (Teclado / Gamepad)"));
        lblInputHostRaw.setFont(mono);
        lblInputHostFlags.setFont(mono);
        stage1.add(new JLabel("Teclas / Controle pressionados:"));
        stage1.add(lblInputHostRaw);
        stage1.add(new JLabel("Estado da janela:"));
        stage1.add(lblInputHostFlags);
        stages.add(stage1);

        // Stage 2: Logical controller (TouEmu Input)
        JPanel stage2 = new JPanel(new GridLayout(3, 2, 8, 4));
        stage2.setBorder(BorderFactory.createTitledBorder("2. Controle lógico (mapeado para o console)"));
        lblInputLogicalActions.setFont(mono);
        lblInputLogicalButtons.setFont(mono);
        lblInputLogicalAnalogs.setFont(mono);
        stage2.add(new JLabel("Ações mapeadas (ControlAction):"));
        stage2.add(lblInputLogicalActions);
        stage2.add(new JLabel("Botões ativos no dispositivo lógico:"));
        stage2.add(lblInputLogicalButtons);
        stage2.add(new JLabel("Analógicos / Gatilhos / Toque:"));
        stage2.add(lblInputLogicalAnalogs);
        stages.add(stage2);

        // Stage 3: What the game actually read via SI / HID
        JPanel stage3 = new JPanel(new GridLayout(3, 2, 8, 4));
        stage3.setBorder(BorderFactory.createTitledBorder("3. O que o jogo realmente leu (SI no GameCube / HID no 3DS)"));
        lblInputDeviceCounts.setFont(mono);
        lblInputGameSeen.setFont(mono);
        lblInputDeviceRegs.setFont(mono);
        stage3.add(new JLabel("Contagem de leituras / polls:"));
        stage3.add(lblInputDeviceCounts);
        stage3.add(new JLabel("Estado dos botões visto pelo jogo:"));
        stage3.add(lblInputGameSeen);
        stage3.add(new JLabel("Registradores / detalhes SI ou HID:"));
        stage3.add(lblInputDeviceRegs);
        stages.add(stage3);

        root.add(stages, BorderLayout.CENTER);
        JLabel hint = new JLabel("Dica: clique na janela principal do jogo e pressione Start (Enter) ou A (Z) observando as 3 etapas atualizarem em tempo real.");
        root.add(hint, BorderLayout.SOUTH);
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

    private void performCopyReport() {
        try {
            CopyResult res = copyReportAction.get();
            if (res == null) {
                lblFooterStatus.setText("Nenhum jogo de GameCube ou 3DS está aberto.");
                return;
            }
            String clipMsg = res.copiedToClipboard() ? "Relatório v2 copiado para a área de transferência" : "Relatório v2 gerado";
            String pngMsg = res.pngCount() > 0 ? " (+" + res.pngCount() + " PNGs)" : "";
            String fileMsg = res.savedFile() != null ? " e salvo em: " + res.savedFile().toAbsolutePath() + pngMsg : "";
            lblFooterStatus.setText(clipMsg + fileMsg);
        } catch (RuntimeException ex) {
            Throwable cause = ex.getCause() instanceof IOException ? ex.getCause() : ex;
            JOptionPane.showMessageDialog(this, "Falha ao gerar relatório de diagnóstico: " + cause.getMessage(),
                    "Erro no relatório", JOptionPane.ERROR_MESSAGE);
        }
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
        Console console = consoleSupplier.get();
        DeveloperDiagnostics.Target target = activeTarget();
        if (target == null) {
            lblConsole.setText("Nenhum jogo de GameCube ou 3DS aberto");
            lblBootStage.setText("-");
            lblCpuState.setText("-");
            lblPcLr.setText("-");
            lblLastCall.setText("-");
            lblExtra.setText("Abra um jogo de GameCube ou 3DS com o Modo Desenvolvedor ativo.");
            lblStallStatus.setText("Detector de travamento: aguardando jogo de GameCube ou 3DS.");
            return;
        }
        DeveloperDiagnostics.ReportSnapshot snap = target.diagnosticReportSnapshot();
        DeveloperDiagnostics.BootStatus boot = snap.bootStatus();
        lblConsole.setText(boot.consoleName());
        lblBootStage.setText(boot.bootStage());
        lblCpuState.setText(boot.cpuState() + "  (threads: " + boot.activeThreads()
                + ", instr: " + boot.totalInstructions() + ")");
        lblPcLr.setText("PC=" + boot.pcHex() + "  LR=" + boot.lrHex());
        lblLastCall.setText(boot.lastCall());
        lblExtra.setText(boot.extraSummary());

        // Stall box
        DeveloperDiagnostics.StallInfo stall = snap.stallInfo();
        if (stall != null && stall.stalled()) {
            stallBox.setBackground(new Color(255, 224, 210));
            stallBox.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(new Color(195, 50, 30), 2),
                    BorderFactory.createEmptyBorder(6, 10, 6, 10)));
            lblStallStatus.setForeground(new Color(150, 20, 10));
            lblStallStatus.setText("TRAVAMENTO DETECTADO: " + stall.detail());
        } else {
            stallBox.setBackground(new Color(235, 245, 235));
            stallBox.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(new Color(110, 150, 110)),
                    BorderFactory.createEmptyBorder(6, 10, 6, 10)));
            lblStallStatus.setForeground(new Color(30, 90, 40));
            lblStallStatus.setText(String.format(Locale.ROOT,
                    "Detector de travamento: normal (%.1f s · %d quadros).",
                    snap.uptimeMillis() / 1000.0, snap.frameCount()));
        }

        // Refresh unsupported counters
        var uns = snap.unsupportedCounters();
        unsupportedModel.setRowCount(0);
        for (var u : uns) {
            unsupportedModel.addRow(new Object[]{u.key(), u.count(), u.lastDetail()});
        }

        // Refresh log
        var logs = snap.recentLogs();
        boolean onlyUns = onlyUnsupportedCheck.isSelected();
        logModel.setRowCount(0);
        for (int i = logs.size() - 1; i >= 0; i--) {
            var e = logs.get(i);
            if (onlyUns && !e.unsupported()) continue;
            logModel.addRow(new Object[]{e.frame(), e.category(), e.name(), e.detail(),
                    e.unsupported() ? "NÃO SUPORTADO" : "OK"});
        }

        // Tab 2: Backend, Timing, DVD, IRQs, Threads, Histogram, Services, Last 30 PCs
        GraphicsBackend activeBackend = OpenGlBackendFactory.activeBackend(console);
        GraphicsBackend.SelectionReport sel = GpuRendererConfig.lastSelectionReport();
        String apiInfo = activeBackend != null
                ? (activeBackend.api().displayName() + " · " + activeBackend.deviceName() + " · " + activeBackend.backendInfo())
                : OpenGlBackendFactory.activeBackendLabel(console);
        if (sel != null && sel.fallbackUsed()) {
            apiInfo += " [fallback: " + sel.reason() + "]";
        }
        lblBackendInfo.setText("Gráficos: " + apiInfo);
        if (snap.hasTimeBase()) {
            lblTimingInfo.setText(String.format(Locale.ROOT,
                    "Tempo: %.2f s (%d quadros) | Timebase=0x%016X | DEC=0x%08X (%d)",
                    snap.uptimeMillis() / 1000.0, snap.frameCount(),
                    snap.timeBase(), snap.decrementer(), snap.decrementer()));
        } else {
            lblTimingInfo.setText(String.format(Locale.ROOT,
                    "Tempo: %.2f s (%d quadros) | SystemTick=0x%016X (%d)",
                    snap.uptimeMillis() / 1000.0, snap.frameCount(),
                    snap.systemTick(), snap.systemTick()));
        }
        var dvd = snap.dvdStatus();
        var gsp = snap.gspQueueStatus();
        if (dvd != null && !"-".equals(dvd.discFormat())) {
            lblDvdInfo.setText(String.format(Locale.ROOT,
                    "DVD (%s): DMAs=%d | Total=%d B | Último=%s off=0x%08X (%d B)",
                    dvd.discFormat(), dvd.dmaReadCount(), dvd.totalBytesRead(),
                    dvd.lastCommand(), dvd.lastOffset(), dvd.lastLength()));
        } else if (gsp != null && gsp.activeThreadId() >= 0) {
            lblDvdInfo.setText(String.format(Locale.ROOT,
                    "Fila GSP (T%d): idx=%d | total=%d/52 | err=%d | flags=0x%02X | lidas=%d | CmdQ idx=%d pend=%d/15",
                    gsp.activeThreadId(), gsp.irqQueueIndex(), gsp.irqQueueCount(),
                    gsp.irqErrorCode(), gsp.irqFlags(), gsp.totalConsumedByGame(),
                    gsp.cmdQueueIndex(), gsp.cmdQueueCount()));
        } else {
            lblDvdInfo.setText("DVD: N/A (console por cartucho / arquivo)");
        }

        irqModel.setRowCount(0);
        for (var ic : snap.interruptCounters()) {
            irqModel.addRow(new Object[]{
                    ic.source(), ic.generated(), ic.serviced(),
                    ic.pendingNow() ? "SIM" : "não", ic.enabledNow() ? "SIM" : "não"
            });
        }

        Map<Integer, DeveloperDiagnostics.ThreadPerfProfile> perfByTid = new HashMap<>();
        DeveloperDiagnostics.ReportV2Extras v2 = target.diagnosticV2Extras();
        if (v2 != null && v2.threadProfiles() != null) {
            for (var tp : v2.threadProfiles()) {
                perfByTid.put(tp.threadId(), tp);
            }
        }
        threadModel.setRowCount(0);
        for (var th : snap.threads()) {
            var tp = perfByTid.get(th.threadId());
            String instrPerFrame = tp != null ? String.format(Locale.ROOT, "%.0f", tp.instructionsPerFrame()) : "-";
            String blockedStr = tp != null ? String.format(Locale.ROOT, "%.1f%%", tp.blockedPercent()) : "-";
            threadModel.addRow(new Object[]{
                    th.threadId(), th.name(), th.state(),
                    String.format(Locale.ROOT, "0x%08X", th.pc()),
                    String.format(Locale.ROOT, "0x%08X", th.lr()),
                    th.instructions(),
                    instrPerFrame,
                    blockedStr,
                    th.waitObject()
            });
        }

        long histTotal = 0;
        for (var f : snap.instructionHistogram()) histTotal += f.count();
        histModel.setRowCount(0);
        for (int i = 0; i < Math.min(20, snap.instructionHistogram().size()); i++) {
            var f = snap.instructionHistogram().get(i);
            double pct = histTotal > 0 ? (100.0 * f.count() / histTotal) : 0.0;
            histModel.addRow(new Object[]{f.mnemonic(), f.count(), String.format(Locale.ROOT, "%.1f%%", pct)});
        }

        servicesModel.setRowCount(0);
        for (var sc : snap.servicesCalled()) {
            servicesModel.addRow(new Object[]{sc.service(), sc.count(), sc.lastCommand()});
        }

        StringBuilder pcSb = new StringBuilder();
        for (var ph : snap.pcHistories()) {
            pcSb.append(String.format(Locale.ROOT, "%s (id=%d, %s, atual=0x%08X): ",
                    ph.threadLabel(), ph.threadId(), ph.state(), ph.currentPc()));
            int[] pcs = ph.lastPcs();
            if (pcs == null || pcs.length == 0) {
                pcSb.append("(sem amostras)");
            } else {
                for (int i = 0; i < pcs.length; i++) {
                    if (i > 0) pcSb.append(" -> ");
                    pcSb.append(String.format(Locale.ROOT, "0x%08X", pcs[i]));
                }
            }
            pcSb.append('\n');
        }
        recentPcsArea.setText(pcSb.toString());
        recentPcsArea.setCaretPosition(0);

        // Tab 3: Real-time Input Tracker
        DeveloperDiagnostics.HostInputTrace hostTrace = inputTraceSupplier != null
                ? inputTraceSupplier.get() : DeveloperDiagnostics.HostInputTrace.NONE;
        DeveloperDiagnostics.InputDeviceState devIn = snap.inputDeviceState();
        lblInputHostRaw.setText(hostTrace.hostRawInput());
        lblInputHostFlags.setText(String.format(Locale.ROOT,
                "Foco=%s | Menu=%s | Pausado=%s | Alvo=%s",
                hostTrace.windowFocused() ? "SIM" : "NÃO (clique na janela do jogo)",
                hostTrace.menuOpen() ? "ABERTO" : "fechado",
                hostTrace.paused() ? "SIM" : "não",
                hostTrace.targetConsole()));
        lblInputLogicalActions.setText(hostTrace.logicalActions());
        lblInputLogicalButtons.setText(devIn != null ? devIn.logicalButtons() : hostTrace.logicalButtons());
        lblInputLogicalAnalogs.setText(devIn != null ? devIn.analogSummary() : "-");
        if (devIn != null) {
            lblInputDeviceCounts.setText(String.format(Locale.ROOT,
                    "Leituras feitas pelo jogo = %d | Polls/atualizações do emulador = %d",
                    devIn.gameReadCount(), devIn.hostPollCount()));
            lblInputGameSeen.setText(devIn.gameSeenState());
            lblInputDeviceRegs.setText(devIn.extraDetail());
            boolean bgActive = hostTrace.targetConsole() != null && hostTrace.targetConsole().contains("2º plano ativo");
            if (hostTrace.paused()) {
                lblInputVerdict.setForeground(new Color(180, 100, 0));
                lblInputVerdict.setText("Emulação pausada — despause para o jogo ler os controles.");
            } else if (!hostTrace.windowFocused() && !bgActive) {
                lblInputVerdict.setForeground(new Color(180, 100, 0));
                lblInputVerdict.setText("A janela principal do TouEmu não está em foco — clique na tela do jogo para enviar teclado.");
            } else if (devIn.gameReadCount() == 0) {
                lblInputVerdict.setForeground(new Color(175, 35, 25));
                lblInputVerdict.setText("ATENÇÃO: O jogo ainda fez 0 leituras de controle (SI/HID) até agora.");
            } else {
                lblInputVerdict.setForeground(new Color(25, 115, 45));
                lblInputVerdict.setText("OK: O jogo está lendo o dispositivo de entrada (" + devIn.gameReadCount() + " leituras"
                        + (bgActive ? " · 2º plano ativo" : "") + ").");
            }
        }

        // Tab 4: Textures while keeping selection by address+format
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

        // Tab 5: Draw calls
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
