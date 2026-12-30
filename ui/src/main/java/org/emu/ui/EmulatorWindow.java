// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.Audio;
import org.emu.core.AppInfo;
import org.emu.core.BootRom;
import org.emu.core.Console;
import org.emu.core.ConsoleClock;
import org.emu.core.ConsoleType;
import org.emu.core.DeveloperDiagnostics;
import org.emu.core.ExperimentalConsole;
import org.emu.core.GraphicsQuality;
import org.emu.core.LinkedConsole;
import org.emu.core.MgbaConsole;
import org.emu.core.RomImage;
import org.emu.core.RomLoader;
import org.emu.gba.GbaConsole;
import org.emu.gbc.GbcConsole;
import org.emu.core.GpuRendererConfig;
import org.emu.ui.gl.OpenGlBackendFactory;
import org.emu.gamecube.GameCubeConsole;
import org.emu.n3ds.N3dsConsole;
import org.emu.n3ds.Pica200Gpu;
import org.emu.n64.N64Console;
import org.emu.n64.N64Controller;
import org.emu.nds.LinkedNdsConsole;
import org.emu.nds.NdsConsole;
import org.emu.nes.NesConsole;

import javax.imageio.ImageIO;
import javax.swing.BorderFactory;
import javax.swing.ButtonGroup;
import javax.swing.DefaultListCellRenderer;
import javax.swing.ImageIcon;
import javax.swing.JCheckBox;
import javax.swing.JCheckBoxMenuItem;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JMenu;
import javax.swing.JMenuBar;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JRadioButtonMenuItem;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.ListSelectionModel;
import javax.swing.MenuElement;
import javax.swing.MenuSelectionManager;
import javax.swing.ScrollPaneConstants;
import javax.swing.SwingWorker;
import javax.swing.SwingUtilities;
import javax.swing.SpinnerNumberModel;
import javax.swing.Timer;
import javax.swing.event.MenuEvent;
import javax.swing.event.MenuListener;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.GraphicsDevice;
import java.awt.GridLayout;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.emu.ui.RetroTheme.Role.*;

final class EmulatorWindow extends JFrame {
    private final BiosSettings biosSettings;
    private final DesktopSettings settings = new DesktopSettings(DesktopFiles.directory().resolve("desktop.properties"),
            this::backgroundWarning);
    private final GameFiles gameFiles = new GameFiles(DesktopFiles.directory().resolve("games"));
    private final ThemeFiles themes = new ThemeFiles(DesktopFiles.directory().resolve("themes"));
    private final GameLibrary library;
    private final InputController controls;
    private final DisplayPanel display = new DisplayPanel(this::chooseRom);
    private final DsTouch dsTouch = new DsTouch(display);
    private final JMenu dsScreens = new JMenu("Telas do DS");
    private final JMenuItem dsReport = new JMenuItem("Verificar BIOS do DS…");
    private final JCheckBoxMenuItem dsDeveloper = new JCheckBoxMenuItem("Modo desenvolvedor do DS");
    private final JCheckBoxMenuItem dsSwap = new JCheckBoxMenuItem("Inverter telas", settings.flag("nds.swapScreens", false));
    private NdsConsole.Layout dsLayout = settings.option("nds.layout", NdsConsole.Layout.VERTICAL);
    private final JMenu n64Screen = new JMenu("Nintendo 64");
    private JCheckBoxMenuItem n64WideItem;
    private final JMenu qualityMenu = new JMenu("Qualidade gráfica");
    private final JRadioButtonMenuItem[] qualityPresetItems = new JRadioButtonMenuItem[GraphicsQuality.Preset.values().length];
    private final java.util.Properties qualityPolicyOverrides = GraphicsQuality.loadOverrides(
            DesktopFiles.directory().resolve("console-quality.properties"));
    private final GraphicsQuality.Governor qualityGovernor = new GraphicsQuality.Governor();
    private GraphicsQuality.Settings activeQuality;
    private long lastQualityCheckSecond;
    private final JCheckBoxMenuItem n64Developer = new JCheckBoxMenuItem("Modo desenvolvedor do N64");
    private final JCheckBoxMenuItem gcDeveloper = new JCheckBoxMenuItem("Modo desenvolvedor do GameCube");
    private final JCheckBoxMenuItem n3dsDeveloper = new JCheckBoxMenuItem("Modo desenvolvedor do 3DS");
    private byte[] previousBattery;
    private boolean batterySaveErrorShown;
    private final JPanel viewport = new GameViewport();
    private final JPanel footer = new JPanel(new BorderLayout(0, 4));
    private final JLabel status = new JLabel();
    private final javax.swing.JProgressBar loadingBar = new javax.swing.JProgressBar();
    private final JLabel fps = new JLabel("— FPS");
    private final JTextArea romName = new JTextArea(2, 1);
    private final JScrollPane romNameScroll = new JScrollPane(romName,
            ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
    private final JPanel bootStatusBar = new JPanel(new BorderLayout(8, 0));
    private final JTextArea bootStatus = new JTextArea(3, 1);
    private final javax.swing.JButton bootActionButton = new javax.swing.JButton("Selecionar pasta da BIOS…");
    private final JLabel controlHintsLabel = new JLabel();
    private boolean customWindowSize;
    private boolean programmaticResize;
    private final JMenuItem open = new JMenuItem("Abrir ROM…");
    private final JMenu recent = new JMenu("Recentes");
    private final JMenuItem libraryMenu = new JMenuItem("Biblioteca…");
    private final JMenu biosMenu = new JMenu("BIOS");
    private final JCheckBoxMenuItem pause = new JCheckBoxMenuItem("Pausar");
    private final JMenuItem reset = new JMenuItem("Resetar");
    private final JMenuItem saveState = new JMenuItem("Salvar estado rápido");
    private final JMenuItem loadState = new JMenuItem("Carregar estado rápido");
    private final JMenuItem markProblemScene = new JMenuItem("Marcar cena problemática…");
    private final JCheckBoxMenuItem devDiagnostics = new JCheckBoxMenuItem("Modo desenvolvedor (diagnóstico GC/3DS)");
    private final JCheckBoxMenuItem continuousJfrMenu = new JCheckBoxMenuItem("Gravação contínua JFR (diagnóstico)");
    private final JMenuItem openDevDiagnostics = new JMenuItem("Ferramentas de desenvolvedor (GC/3DS)…");
    private DeveloperDiagnosticsDialog devDiagnosticsDialog;
    private final JPanel stallBanner = new JPanel(new BorderLayout(8, 2));
    private final JLabel stallBannerLabel = new JLabel();
    private final JPanel freezeBanner = new JPanel(new BorderLayout(8, 2));
    private final JLabel freezeBannerLabel = new JLabel();
    private volatile FreezeWatchdog.FreezeEvent activeFreezeEvent;
    private final JPanel slowSpeedBanner = new JPanel(new BorderLayout(8, 2));
    private final JLabel slowSpeedBannerLabel = new JLabel();
    private final ConsoleClock.SlowSpeedAdvisor slowSpeedAdvisor = new ConsoleClock.SlowSpeedAdvisor();
    private final JMenuItem emuCpuClockMenuItem = new JMenuItem("Relógio da CPU emulada (GC/3DS)…");
    private final Timer stallCheckTimer = new Timer(500, event -> refreshStallBanner());
    private final JCheckBoxMenuItem showPerfPanel = new JCheckBoxMenuItem("Painel de desempenho (gráfico por etapa)");
    private final PerformancePanel perfPanel = new PerformancePanel();
    private final ProblematicSceneStore sceneStore = new ProblematicSceneStore();
    private final Timer perfPanelTimer = new Timer(125, event -> refreshPerfPanel());
    private final JMenuItem screenshot = new JMenuItem("Capturar imagem…");
    private final JMenuItem savedStates = new JMenuItem("Estados salvos…");
    private final JMenuItem cheatMenu = new JMenuItem("Códigos de trapaça…");
    private final JMenuItem recordVideo = new JMenuItem("Gravar vídeo…");
    private final JMenuItem recordAudio = new JMenuItem("Gravar áudio…");
    private final JMenuItem stopRecording = new JMenuItem("Encerrar gravação");
    private final JCheckBoxMenuItem fullscreen = new JCheckBoxMenuItem("Tela cheia");
    private final JMenuItem assignPlayers = new JMenuItem("Atribuir controles…");
    private final JMenuItem connectLink = new JMenuItem("Abrir segundo cartucho…");
    private final JMenuItem disconnectLink = new JMenuItem("Encerrar cabo link");
    private final JMenuItem hostOnline = new JMenuItem("Criar sala…");
    private final JMenuItem joinOnline = new JMenuItem("Entrar por IP…");
    private final JMenuItem leaveOnline = new JMenuItem("Sair da sala");
    private final JFileChooser chooser;
    private final AudioOutput audioOutput = new AudioOutput(this::showAudioError);
    private final AudioMenu audioMenu = new AudioMenu(audioOutput, this::changeSampleRate, this::changeAudioTrack, settings);
    private final EmulationLoop emulation = new EmulationLoop(audioOutput, this::presentFrame, this::showEmulationError);
    private final FreezeWatchdog watchdog = new FreezeWatchdog(
            FreezeWatchdog.forLoop(emulation, audioOutput),
            FrameDumpExporter.defaultRootDirectory(),
            this::onWatchdogFreezeDetected);
    private final SpeedMenu speedMenu = new SpeedMenu(this::changeSpeed, settings);
    private RetroTheme theme = RetroTheme.DEFAULT;
    private Timer themeTransition;
    private ConsoleType welcomeConsole;
    private Console console;
    private Console offlineConsole;
    private boolean offlinePaused;
    private NetplayTransport.Attempt pendingRoom;
    private byte[] quickState;
    private GraphicsDevice fullscreenDevice;
    private int lastDisplayedSpeedPercent = -1;
    private boolean recording;
    private long playingSince;
    private String playingId;
    private final Timer housekeeping = new Timer(30_000, event -> {
        flushPlaytime();
        if (playingSince != 0) {
            saveAutomatically();
        }
    });

    EmulatorWindow(BiosSettings biosSettings) {
        super("TouEmu");
        this.biosSettings = biosSettings;
        UiText.use(settings.text("language", "pt"));
        chooser = new JFileChooser();
        library = loadLibrary();
        String lastConsole = settings.text("theme.lastConsole", "");
        for (ConsoleType type : ConsoleType.values()) {
            if (type.name().equals(lastConsole)) {
                welcomeConsole = type;
            }
        }
        display.setScale(settings.number("display.scale", 2, 1, 6));
        display.setFilter(settings.option("display.filter", DisplayPanel.Filter.PIXEL));
        display.setAspect(settings.option("display.aspect", DisplayPanel.Aspect.NATIVE));
        display.setIntegerScale(settings.flag("display.integer", false));
        display.setPalette(settings.option("display.palette", DisplayPanel.Palette.ORIGINAL));

        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setResizable(true);
        setJMenuBar(createMenu());
        UiText.translate(getJMenuBar());
        UiText.translate(display);
        updateRecent();

        GridBagConstraints position = new GridBagConstraints();
        position.insets = new Insets(8, 10, 8, 10);
        position.weightx = 1;
        position.weighty = 1;
        position.fill = GridBagConstraints.BOTH;
        viewport.add(display, position);
        JScrollPane scroll = new JScrollPane(viewport);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.getVerticalScrollBar().setUnitIncrement(24);
        scroll.getHorizontalScrollBar().setUnitIncrement(24);
        add(scroll, BorderLayout.CENTER);
        JPanel southContainer = new JPanel(new BorderLayout());
        southContainer.setOpaque(false);
        boolean panelVisible = settings.flag("performance.panel", false);
        perfPanel.setVisible(panelVisible);
        showPerfPanel.setSelected(panelVisible);
        initStallBanner();
        initFreezeBanner();
        initSlowSpeedBanner();
        JPanel alertsStack = new JPanel();
        alertsStack.setLayout(new javax.swing.BoxLayout(alertsStack, javax.swing.BoxLayout.Y_AXIS));
        alertsStack.setOpaque(false);
        alertsStack.add(freezeBanner);
        alertsStack.add(stallBanner);
        alertsStack.add(slowSpeedBanner);
        southContainer.add(perfPanel, BorderLayout.NORTH);
        southContainer.add(alertsStack, BorderLayout.CENTER);
        southContainer.add(createFooter(), BorderLayout.SOUTH);
        add(southContainer, BorderLayout.SOUTH);
        if (panelVisible) {
            perfPanelTimer.start();
        }
        if (devDiagnostics.isSelected()) {
            stallCheckTimer.start();
        }
        applyTheme();

        chooser.setDialogTitle(UiText.text("Abrir ROM"));
        var extensions = RomLoader.extensions();
        chooser.setFileFilter(new FileNameExtensionFilter("ROMs (" + String.join(", ", extensions) + ")",
                extensions.stream().map(ext -> ext.substring(1)).toArray(String[]::new)));
        pause.setEnabled(false);
        reset.setEnabled(false);
        setGameActionsEnabled(false);
        updateStatus();

        customWindowSize = settings.flag("window.customSize", false);
        restoreWindowSizeOrFit();
        setLocationRelativeTo(null);
        addComponentListener(new java.awt.event.ComponentAdapter() {
            @Override
            public void componentResized(java.awt.event.ComponentEvent event) {
                if (programmaticResize || fullscreenDevice != null || !isShowing()) {
                    return;
                }
                if ((getExtendedState() & JFrame.MAXIMIZED_BOTH) != 0) {
                    return;
                }
                if (getWidth() >= ControlHints.MIN_WINDOW_WIDTH && getHeight() >= ControlHints.MIN_WINDOW_HEIGHT) {
                    customWindowSize = true;
                    settings.set("window.customSize", true);
                    settings.set("window.width", getWidth());
                    settings.set("window.height", getHeight());
                }
            }
        });
        Path inputSettings = Path.of(System.getProperty("user.home"), ".emulador", "controles.properties");
        Path mappingOverrides = DesktopFiles.directory().resolve("controles-sdl.txt");
        controls = new InputController(this, inputSettings, new GamepadBackend(mappingOverrides), speedMenu::updateShortcuts,
                this::handleShortcut);
        controls.setAllowBackgroundInput(devDiagnostics.isSelected());
        emulation.setBeforeFrame(controls::deliverBeforeFrame);
        emulation.setDiagnosticsCallbacks(this::onGpuRecoveryWarning, watchdog::recordAndDumpException);
        long autoReportSec = Math.max(1L, Long.getLong("touemu.diag.autoReportSeconds", 60L));
        emulation.setAutoReportCallback(autoReportSec, this::onAuto60sDiagnosticTrigger);
        audioMenu.setSlowSpeedPolicyListener(emulation::setSlowAudioPolicy);
        applyPerformanceSettings();
        if (Boolean.getBoolean("touemu.diag.jfr") || settings.flag("developer.continuousJfr", false)) {
            boolean started = watchdog.setContinuousJfrEnabled(true);
            continuousJfrMenu.setSelected(started);
        }
        speedMenu.applySettings();
        housekeeping.start();
        WindowAdapter sessionListener = new WindowAdapter() {
            @Override
            public void windowLostFocus(WindowEvent event) {
                dsTouch.release();
                for (java.awt.Window window = event.getOppositeWindow(); window != null; window = window.getOwner()) {
                    if (window == EmulatorWindow.this) {
                        return;
                    }
                }
                if (devDiagnostics.isSelected() || (devDiagnosticsDialog != null && devDiagnosticsDialog.isVisible())) {
                    return;
                }
                if (settings.flag("pauseOnBlur", false) && pendingRoom == null && pause.isEnabled()
                        && !pause.isSelected()) {
                    pause.doClick(0);
                }
            }

            @Override
            public void windowClosed(WindowEvent event) {
                if (pendingRoom != null) {
                    pendingRoom.close();
                }
                if (fullscreenDevice != null && fullscreenDevice.getFullScreenWindow() == EmulatorWindow.this) {
                    fullscreenDevice.setFullScreenWindow(null);
                }
                housekeeping.stop();
                perfPanelTimer.stop();
                stallCheckTimer.stop();
                if (devDiagnosticsDialog != null) {
                    devDiagnosticsDialog.hideAndReset();
                    devDiagnosticsDialog.dispose();
                    devDiagnosticsDialog = null;
                }
                if (themeTransition != null) {
                    themeTransition.stop();
                    themeTransition = null;
                }
                stopEmulation();
                saveAutomatically();
                watchdog.close();
                emulation.close();
                audioOutput.close();
                controls.close();
                if (console != null) {
                    console.close();
                    console = null;
                }
                if (offlineConsole != null) {
                    offlineConsole.close();
                    offlineConsole = null;
                }
            }
        };
        addWindowListener(sessionListener);
        addWindowFocusListener(sessionListener);
    }

    private JPanel createFooter() {
        JPanel sessionLine = new JPanel(new BorderLayout(8, 0));
        sessionLine.setOpaque(false);
        status.putClientProperty("html.disable", true);
        loadingBar.setVisible(false);
        loadingBar.setPreferredSize(new Dimension(110, 14));
        loadingBar.setMinimum(0);
        loadingBar.setMaximum(100);
        loadingBar.setStringPainted(false);
        fps.setOpaque(true);
        fps.setToolTipText("Quadros emulados por segundo");
        fps.setVisible(settings.flag("display.showFps", true));
        JPanel rightIndicators = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 8, 0));
        rightIndicators.setOpaque(false);
        rightIndicators.add(loadingBar);
        rightIndicators.add(fps);
        sessionLine.add(status, BorderLayout.CENTER);
        sessionLine.add(rightIndicators, BorderLayout.EAST);

        romName.setEditable(false);
        romName.setFocusable(false);
        romName.setOpaque(false);
        romName.setLineWrap(true);
        romName.setWrapStyleWord(true);
        romName.getAccessibleContext().setAccessibleName("Nome da ROM");
        romNameScroll.setBorder(BorderFactory.createEmptyBorder());
        romNameScroll.setOpaque(false);
        romNameScroll.getViewport().setOpaque(false);

        bootStatus.setEditable(false);
        bootStatus.setFocusable(false);
        bootStatus.setOpaque(false);
        bootStatus.setLineWrap(true);
        bootStatus.setWrapStyleWord(true);
        bootActionButton.setVisible(false);
        bootActionButton.addActionListener(event -> openBiosActionForActiveConsole());
        bootStatusBar.setOpaque(false);
        bootStatusBar.add(bootStatus, BorderLayout.CENTER);
        bootStatusBar.add(bootActionButton, BorderLayout.EAST);
        bootStatusBar.setVisible(false);

        controlHintsLabel.putClientProperty("html.disable", true);
        controlHintsLabel.setVisible(settings.flag("ui.controlHints", true));

        JPanel southStack = new JPanel();
        southStack.setLayout(new javax.swing.BoxLayout(southStack, javax.swing.BoxLayout.Y_AXIS));
        southStack.setOpaque(false);
        southStack.add(bootStatusBar);
        southStack.add(controlHintsLabel);

        footer.add(sessionLine, BorderLayout.NORTH);
        footer.add(romNameScroll, BorderLayout.CENTER);
        footer.add(southStack, BorderLayout.SOUTH);
        return footer;
    }

    private void setLoading(boolean active) {
        if (active) {
            boolean reduce = settings.flag("visual.reduceMotion", false);
            loadingBar.setIndeterminate(!reduce);
            if (reduce) loadingBar.setValue(60);
            loadingBar.setVisible(true);
        } else {
            loadingBar.setIndeterminate(false);
            loadingBar.setVisible(false);
        }
        footer.revalidate();
        footer.repaint();
    }

    private void openBiosActionForActiveConsole() {
        if (console == null) {
            BiosAssistantDialog.show(this, biosSettings);
            return;
        }
        ConsoleType type = console.type();
        boolean changed = BiosAssistantDialog.showForConsole(this, biosSettings, settings, type, false);
        if (changed && console != null && !(console instanceof NetplayConsole)) {
            loadConsole(console.rom().path(), console.rom(), null, null);
        } else {
            updateStatus();
        }
    }

    private void showBootNotice(String text, String tooltip, boolean warning, boolean offerBiosAction) {
        String clean = text == null ? "" : text;
        boolean visible = !clean.isEmpty();
        bootStatus.setForeground(theme.text(warning ? WARNING : MUTED, PANEL));
        bootStatus.setText(clean);
        bootStatus.setToolTipText(tooltip == null || tooltip.isEmpty() ? (visible ? clean : null) : tooltip);
        bootStatus.setVisible(visible);
        bootActionButton.setText(UiText.text("Selecionar pasta da BIOS…"));
        bootActionButton.setVisible(visible && offerBiosAction);
        bootStatusBar.setVisible(visible);
    }

    private void refreshControlHints() {
        boolean show = settings.flag("ui.controlHints", true);
        controlHintsLabel.setVisible(show);
        if (show) {
            ConsoleType activeType = console == null ? null : console.type();
            boolean linkedDs = console instanceof LinkedNdsConsole;
            String text = ControlHints.forConsole(activeType, linkedDs);
            controlHintsLabel.setText(text);
            controlHintsLabel.setToolTipText(text);
        }
    }

    private void applyTheme() {
        ConsoleType active = console == null ? null : console.type();
        boolean evolution = settings.flag("visual.evolution", true);
        boolean reduceMotion = settings.flag("visual.reduceMotion", false);
        float fontScale = settings.flag("ui.largeFont", false) ? 1.25f : 1.0f;
        display.setReduceMotion(reduceMotion);
        RetroTheme target = themes.selected(active == null ? welcomeConsole : active, settings, this::backgroundWarning)
                .appearance(active, evolution).withFontScale(fontScale);
        if (themeTransition != null) {
            themeTransition.stop();
            themeTransition = null;
        }
        boolean shouldAnimate = evolution && !reduceMotion && isShowing() && theme != null && theme != target
                && target.visual().animation() > 0.05f;
        if (!shouldAnimate) {
            applyThemeImmediate(target, true);
            return;
        }
        RetroTheme from = theme;
        long startNanos = System.nanoTime();
        long durationNanos = Math.round((240.0 + 140.0 * target.visual().animation()) * 1_000_000.0);
        themeTransition = new Timer(16, null);
        themeTransition.addActionListener(event -> {
            float progress = Math.min(1f, (float) (System.nanoTime() - startNanos) / durationNanos);
            if (progress >= 1f) {
                if (themeTransition != null) {
                    themeTransition.stop();
                    themeTransition = null;
                }
                applyThemeImmediate(target, true);
            } else {
                applyThemeImmediate(RetroTheme.interpolate(from, target, progress), false);
            }
        });
        themeTransition.start();
    }

    private void applyThemeImmediate(RetroTheme next, boolean updateMenus) {
        theme = next;
        if (updateMenus) {
            theme.applyMenus(getJMenuBar());
        }
        display.setTheme(theme);
        setIconImage(theme.icon());
        viewport.setBackground(theme.color(DESK));
        footer.setBackground(theme.color(PANEL));
        footer.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(2, 0, 0, 0, theme.color(LINE)),
                BorderFactory.createEmptyBorder(8, 16, 8, 16)));
        status.setFont(theme.font(17));
        status.setForeground(theme.text(INK, PANEL));
        status.setPreferredSize(new Dimension(405, status.getFontMetrics(status.getFont()).getHeight()));
        fps.setFont(theme.font(16));
        fps.setForeground(theme.text(ACCENT, EDGE));
        fps.setBackground(theme.color(EDGE));
        fps.setBorder(theme.indicatorBorder(2, 8));
        romName.setFont(theme.font(16));
        romName.setForeground(theme.text(INK, PANEL));
        bootStatus.setFont(theme.font(16));
        bootStatus.setForeground(theme.text(MUTED, PANEL));
        bootStatus.setPreferredSize(null);
        bootStatus.setPreferredSize(bootStatus.getPreferredSize());
        theme.button(bootActionButton);
        bootActionButton.setFont(theme.font(14));
        controlHintsLabel.setFont(theme.font(14));
        controlHintsLabel.setForeground(theme.text(MUTED, PANEL));
        loadingBar.setForeground(theme.color(ACCENT));
        loadingBar.setBackground(theme.color(EDGE));
        refreshControlHints();
        revalidate();
        repaint();
    }

    private JMenuBar createMenu() {
        JMenu fileMenu = new JMenu("Arquivo");
        open.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_O, InputEvent.CTRL_DOWN_MASK));
        open.addActionListener(event -> chooseRom());
        fileMenu.add(open);
        libraryMenu.addActionListener(event -> showLibrary());
        fileMenu.add(libraryMenu);
        recent.addMenuListener(new MenuListener() {
            @Override public void menuSelected(MenuEvent event) {
                refreshLibrary();
                updateRecent();
            }
            @Override public void menuDeselected(MenuEvent event) { }
            @Override public void menuCanceled(MenuEvent event) { }
        });
        fileMenu.add(recent);
        biosMenu.add(biosMenuItem("Selecionar BIOS do GBA…", ConsoleType.GBA));
        biosMenu.add(biosMenuItem("Selecionar boot ROM do GBC…", ConsoleType.GBC));
        biosMenu.add(biosMenuItem("Selecionar pasta de firmware do DS…", ConsoleType.NDS));
        biosMenu.add(biosMenuItem("Selecionar pasta de firmware do N64…", ConsoleType.N64));
        biosMenu.add(biosMenuItem("Selecionar pasta de BIOS do GameCube…", ConsoleType.GAMECUBE));
        biosMenu.add(biosMenuItem("Selecionar pasta de BIOS/chaves do 3DS…", ConsoleType.N3DS));
        JMenuItem biosAssistant = new JMenuItem("Assistente de BIOS e chaves…");
        biosAssistant.addActionListener(event -> BiosAssistantDialog.show(this, biosSettings, () -> {
            if (console != null && !(console instanceof NetplayConsole)) {
                loadConsole(console.rom().path(), console.rom(), null, null);
            } else {
                updateStatus();
            }
        }));
        biosMenu.addSeparator();
        biosMenu.add(biosAssistant);
        dsReport.addActionListener(event -> {
            if (console instanceof NdsConsole ds) {
                var report = new JTextArea(ds.firmwareSummary(), 10, 52);
                report.setEditable(false);
                report.setLineWrap(true);
                report.setWrapStyleWord(true);
                JOptionPane.showMessageDialog(this, new JScrollPane(report), "BIOS do DS", JOptionPane.INFORMATION_MESSAGE);
            }
        });
        biosMenu.add(dsReport);
        fileMenu.add(biosMenu);

        JMenu emulationMenu = new JMenu("Emulação");
        pause.addActionListener(event -> {
            controls.setPaused(pause.isSelected());
            restartEmulation();
            updateStatus();
        });
        reset.addActionListener(event -> {
            stopEmulation();
            emulation.clearHistory();
            speedMenu.clearModes();
            controls.setRumble(false);
            console.reset();
            display.showVideo(console.type(), console.video());
            pause.setSelected(false);
            controls.setPaused(false);
            restartEmulation();
            updateStatus();
        });
        emulationMenu.add(pause);
        emulationMenu.add(reset);
        saveState.addActionListener(event -> quickState(false));
        loadState.addActionListener(event -> quickState(true));
        emulationMenu.add(saveState);
        emulationMenu.add(loadState);
        savedStates.addActionListener(event -> showSavedStates());
        cheatMenu.addActionListener(event -> editCheats());
        emulationMenu.add(savedStates);
        emulationMenu.add(cheatMenu);
        emulationMenu.add(speedMenu);

        JMenu emuPerfMenu = new JMenu("Desempenho");
        emuCpuClockMenuItem.setToolTipText(ConsoleClock.CLOCK_OVERRIDE_WARNING);
        emuCpuClockMenuItem.addActionListener(event -> openEmulatedCpuClockDialog());
        emuPerfMenu.add(emuCpuClockMenuItem);
        JMenu quickClockMenu = new JMenu("Relógio da CPU emulada (atalho rápido)");
        quickClockMenu.setToolTipText(ConsoleClock.CLOCK_OVERRIDE_WARNING);
        for (int pct : ConsoleClock.CLOCK_PERCENT_PRESETS) {
            String label = pct == 100
                    ? "Desligado — 100% (padrão fiel ao hardware)"
                    : (pct + "% (modo desempenho opcional — altera o tempo do jogo)");
            JMenuItem presetItem = new JMenuItem(label);
            presetItem.addActionListener(event -> applyQuickEmulatedCpuClock(pct));
            quickClockMenu.add(presetItem);
        }
        emuPerfMenu.add(quickClockMenu);
        emulationMenu.add(emuPerfMenu);

        JMenu multiplayer = new JMenu("Multiplayer local");
        assignPlayers.addActionListener(event -> configurePlayers());
        connectLink.addActionListener(event -> chooseLinkRom());
        disconnectLink.addActionListener(event -> loadConsole(console.rom().path(), console.rom(), null, null));
        multiplayer.add(assignPlayers);
        multiplayer.add(connectLink);
        multiplayer.add(disconnectLink);
        emulationMenu.add(multiplayer);

        JMenu online = new JMenu("Netplay experimental");
        online.setToolTipText("Abra NES, N64, GameCube ou prepare dois cartuchos GBA/GBC em cabo link.");
        hostOnline.addActionListener(event -> promptOnline(true));
        joinOnline.addActionListener(event -> promptOnline(false));
        leaveOnline.addActionListener(event -> leaveRoom());
        online.add(hostOnline);
        online.add(joinOnline);
        online.add(leaveOnline);
        emulationMenu.add(online);

        JMenu controlsMenu = new JMenu("Controles");
        JMenuItem configure = new JMenuItem("Configurar e testar…");
        configure.addActionListener(event -> new InputDialog(this, controls, theme.color(ACCENT)).showDialog());
        controlsMenu.add(configure);
        JMenuItem diagnostics = new JMenuItem("Diagnóstico do controle…");
        diagnostics.addActionListener(event -> new GamepadDiagnostics(this, controls).showDialog());
        controlsMenu.add(diagnostics);
        JMenuItem mapper = new JMenuItem("Mapear controle…");
        mapper.addActionListener(event -> controls.mapController(this));
        controlsMenu.add(mapper);

        JMenu screenMenu = new JMenu("Tela");
        fullscreen.addActionListener(event -> changeFullscreen());
        screenshot.addActionListener(event -> saveScreenshot());
        screenMenu.add(fullscreen);
        screenMenu.add(screenshot);
        recordVideo.addActionListener(event -> startRecording(MediaCapture.Kind.VIDEO));
        recordAudio.addActionListener(event -> startRecording(MediaCapture.Kind.AUDIO));
        stopRecording.addActionListener(event -> finishRecording());
        stopRecording.setEnabled(false);
        screenMenu.add(recordVideo);
        screenMenu.add(recordAudio);
        screenMenu.add(stopRecording);
        JMenu scaleMenu = new JMenu("Escala");
        ButtonGroup scales = new ButtonGroup();
        for (int scale = 1; scale <= 6; scale++) {
            int selectedScale = scale;
            JRadioButtonMenuItem size = new JRadioButtonMenuItem(scale + "×", scale == display.scale());
            size.addActionListener(event -> {
                display.setScale(selectedScale);
                settings.set("display.scale", selectedScale);
                fitWindow();
            });
            scales.add(size);
            scaleMenu.add(size);
        }
        screenMenu.add(scaleMenu);
        ButtonGroup qualityGroup = new ButtonGroup();
        GraphicsQuality.Preset[] presets = GraphicsQuality.Preset.values();
        for (int i = 0; i < presets.length; i++) {
            GraphicsQuality.Preset preset = presets[i];
            JRadioButtonMenuItem item = new JRadioButtonMenuItem(preset.label(), i == 0);
            item.setToolTipText(preset.description());
            item.addActionListener(event -> selectQualityPreset(preset));
            qualityGroup.add(item);
            qualityPresetItems[i] = item;
            qualityMenu.add(item);
        }
        qualityMenu.addSeparator();
        JMenuItem qualityAdvanced = new JMenuItem("Ajustes avançados…");
        qualityAdvanced.setToolTipText(GraphicsQuality.PERFORMANCE_WARNING);
        qualityAdvanced.addActionListener(event -> openQualityDialog());
        qualityMenu.add(qualityAdvanced);
        screenMenu.add(qualityMenu);
        dsScreens.add(optionMenu("Disposição", "nds.layout", NdsConsole.Layout.VERTICAL,
                new String[]{"Vertical", "Horizontal", "Uma tela"}, layout -> {
                    dsLayout = layout;
                    changeDsScreens();
                }));
        dsSwap.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_I,
                InputEvent.CTRL_DOWN_MASK | InputEvent.SHIFT_DOWN_MASK));
        dsSwap.setToolTipText("Inverte a tela superior com a inferior; em Uma tela alterna entre tela superior e tela de toque (Ctrl+Shift+I).");
        dsSwap.addActionListener(event -> {
            settings.set("nds.swapScreens", dsSwap.isSelected());
            changeDsScreens();
        });
        dsScreens.add(dsSwap);
        screenMenu.add(dsScreens);
        n64Screen.add(optionMenu("Resolução interna", "n64.resolution", N64Console.Resolution.NATIVE,
                new String[]{"320 × 240", "640 × 480 (mais exigente)"}, resolution -> {
                    if (!(console instanceof N64Console n64)) return;
                    finishRecording();
                    synchronized (emulation) {
                        n64.setResolution(resolution);
                        display.showVideo(n64.type(), n64);
                    }
                    fitWindow();
                }));
        var wide = new JCheckBoxMenuItem("Tela larga 16:9", settings.flag("n64.wide", false));
        n64WideItem = wide;
        wide.setToolTipText("Alarga a imagem para 16:9 (proporção de exibição e backend gráfico do N64).");
        display.setN64Widescreen(wide.isSelected());
        wide.addActionListener(event -> {
            boolean enabled = wide.isSelected();
            settings.set("n64.wide", enabled);
            display.setN64Widescreen(enabled);
            if (console instanceof N64Console n64) {
                boolean perfMode = settings.flag("performance.mode", false);
                int scale = activeQuality != null && !perfMode ? activeQuality.internalScale3d() : 1;
                boolean filter = activeQuality != null && activeQuality.textureFiltering3d();
                boolean aa = activeQuality != null && !perfMode && activeQuality.antiAliasing3d();
                synchronized (emulation) {
                    n64.setGraphicsQuality(scale, filter, aa, enabled);
                }
            }
            fitWindow();
        });
        n64Screen.add(wide);
        screenMenu.add(n64Screen);

        screenMenu.add(optionMenu("3D estereoscópico (3DS)", "n3ds.stereo3d", Pica200Gpu.Stereo3DMode.OFF,
                new String[] {"Desligado", "Anaglifo (vermelho/ciano)", "Lado a lado (SBS)"}, mode -> {
                    if (console instanceof N3dsConsole n3ds) {
                        synchronized (emulation) {
                            n3ds.setStereo3DMode(mode);
                            display.showVideo(n3ds.type(), n3ds);
                        }
                    }
                }));

        screenMenu.add(optionMenu("Filtro", "display.filter", DisplayPanel.Filter.PIXEL,
                new String[] {"Pixel perfeito", "Suavizado", "Scanlines", "Grade de LCD", "CRT"}, display::setFilter));
        screenMenu.add(optionMenu("Proporção", "display.aspect", DisplayPanel.Aspect.NATIVE,
                new String[] {"Original", "4:3", "Esticar"}, aspect -> {
                    display.setAspect(aspect);
                    fitWindow();
                }));
        screenMenu.add(optionMenu("Paleta GB/GBC", "display.palette", DisplayPanel.Palette.ORIGINAL,
                new String[] {"Original", "Verde clássico", "Cinza", "Âmbar"}, display::setPalette));
        JCheckBoxMenuItem integer = new JCheckBoxMenuItem("Escala inteira", settings.flag("display.integer", false));
        integer.addActionListener(event -> {
            display.setIntegerScale(integer.isSelected());
            settings.set("display.integer", integer.isSelected());
        });
        screenMenu.add(integer);
        screenMenu.addSeparator();
        JCheckBoxMenuItem showFpsItem = new JCheckBoxMenuItem("Mostrar FPS", settings.flag("display.showFps", true));
        showFpsItem.addActionListener(event -> {
            boolean show = showFpsItem.isSelected();
            settings.set("display.showFps", show);
            fps.setVisible(show);
            footer.revalidate();
            footer.repaint();
        });
        screenMenu.add(showFpsItem);
        JCheckBoxMenuItem controlHintsItem = new JCheckBoxMenuItem("Dicas de controle", settings.flag("ui.controlHints", true));
        controlHintsItem.addActionListener(event -> {
            settings.set("ui.controlHints", controlHintsItem.isSelected());
            refreshControlHints();
            footer.revalidate();
            footer.repaint();
        });
        screenMenu.add(controlHintsItem);
        JMenuItem fitWindowReset = new JMenuItem("Ajustar janela ao jogo");
        fitWindowReset.addActionListener(event -> {
            customWindowSize = false;
            settings.set("window.customSize", false);
            fitWindowNow();
        });
        screenMenu.add(fitWindowReset);

        JMenu preferences = preferencesMenu();
        JMenu help = new JMenu("Ajuda");
        JMenuItem licensesItem = new JMenuItem("Licenças…");
        licensesItem.addActionListener(event -> LicensesDialog.show(this));
        help.add(licensesItem);
        JMenuItem about = new JMenuItem("Sobre o TouEmu…");
        about.addActionListener(event -> showAboutDialog());
        help.add(about);

        JMenuBar menu = new JMenuBar();
        menu.add(fileMenu);
        menu.add(emulationMenu);
        menu.add(controlsMenu);
        menu.add(audioMenu);
        menu.add(screenMenu);
        menu.add(preferences);
        menu.add(help);
        return menu;
    }

    private void showAboutDialog() {
        String version = "desenvolvimento";
        try (var stream = EmulatorWindow.class.getResourceAsStream("/touemu-version.properties")) {
            if (stream != null) {
                var props = new java.util.Properties();
                props.load(stream);
                version = props.getProperty("version", version);
            }
        } catch (IOException ignored) { }
        String message = AppInfo.NAME + " " + version + "\n"
                + AppInfo.SLOGAN + "\n"
                + "Copyright (c) 2026 SilvioSFS · Licença MIT (SPDX: MIT)\n\n"
                + "Consoles: NES, GB/GBC, GBA, Nintendo DS, Nintendo 64, GameCube e Nintendo 3DS.\n\n"
                + "Componentes de terceiros mantêm as próprias licenças (mGBA MPL-2.0, blip_buf LGPL-2.1,\n"
                + "inih BSD-3-Clause, binjnes MIT, LWJGL/GLFW/SDL3/VMA/shaderc, Jackson Core Apache-2.0\n"
                + "e Pixelify Sans OFL-1.1). Veja detalhes em Ajuda → Licenças…\n\n"
                + "O TouEmu não inclui ROMs, BIOS, chaves nem firmwares proprietários.";
        JOptionPane.showMessageDialog(this, message, UiText.text("Sobre o TouEmu"), JOptionPane.INFORMATION_MESSAGE);
    }

    private void changeDsScreens() {
        if (console instanceof LinkedNdsConsole linked) {
            finishRecording();
            synchronized (emulation) {
                dsTouch.attachLinked(linked, dsSwap.isSelected());
                display.showVideo(linked.type(), linked);
            }
            fitWindow();
            return;
        }
        if (!(console instanceof NdsConsole ds)) return;
        finishRecording();
        synchronized (emulation) {
            dsTouch.attach(ds, dsLayout, dsSwap.isSelected());
            display.showVideo(ds.type(), ds);
        }
        fitWindow();
    }

    private void chooseRom() {
        if (open.isEnabled() && chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            openRom(chooser.getSelectedFile().toPath());
        }
    }

    private JMenu preferencesMenu() {
        JMenu menu = new JMenu("Preferências");
        JCheckBoxMenuItem autosave = new JCheckBoxMenuItem("Estado automático", settings.flag("auto.state", false));
        autosave.addActionListener(event -> settings.set("auto.state", autosave.isSelected()));
        menu.add(autosave);
        JCheckBoxMenuItem blur = new JCheckBoxMenuItem("Pausar ao perder o foco", settings.flag("pauseOnBlur", false));
        blur.addActionListener(event -> settings.set("pauseOnBlur", blur.isSelected()));
        menu.add(blur);
        dsDeveloper.setToolTipText("Abra a próxima ROM do DS com o depurador e o avanço manual de instruções.");
        menu.add(dsDeveloper);
        n64Developer.setToolTipText("Abra a próxima ROM do N64 com diagnóstico e avanço manual.");
        menu.add(n64Developer);
        gcDeveloper.setToolTipText("Abra o próximo disco de GameCube no painel de diagnóstico e avanço manual.");
        menu.add(gcDeveloper);
        n3dsDeveloper.setToolTipText("Abra a próxima ROM de 3DS no painel de diagnóstico e avanço manual.");
        menu.add(n3dsDeveloper);
        var saveType = optionMenu("Memória de novos cartuchos do N64", "n64.saveType", N64Console.SaveType.AUTO,
                new String[]{"Automática", "SRAM 32 KiB", "EEPROM 4 Kbit", "EEPROM 16 Kbit", "FlashRAM 128 KiB"}, type -> {});
        saveType.setToolTipText("Escolha antes de abrir o jogo. Um save existente mantém o tipo original.");
        menu.add(saveType);
        JMenu saveSize = new JMenu("Memória de novos cartuchos do DS");
        saveSize.setToolTipText("O tamanho de um save existente tem prioridade. A mudança vale ao abrir o próximo jogo.");
        int[] capacities = {0, 512, 8192, 32768, 65536, 262144, 524288, 1048576};
        String[] labels = {"Automática", "EEPROM 512 B", "EEPROM 8 KiB", "EEPROM 32 KiB", "EEPROM 64 KiB",
                "Flash 256 KiB", "Flash 512 KiB", "Flash 1 MiB"};
        var group = new ButtonGroup();
        int selected = settings.number("nds.saveBytes", 0, 0, 1048576);
        for (int i = 0; i < capacities.length; i++) {
            int bytes = capacities[i];
            var option = new JRadioButtonMenuItem(labels[i], bytes == selected);
            option.addActionListener(event -> settings.set("nds.saveBytes", bytes));
            group.add(option);
            saveSize.add(option);
        }
        menu.add(saveSize);
        menu.add(performanceMenu());
        JMenuItem appearance = new JMenuItem("Temas por console…");
        appearance.addActionListener(event -> configureThemes());
        menu.add(appearance);
        JCheckBoxMenuItem visualEvolution = new JCheckBoxMenuItem("Evolução visual",
                settings.flag("visual.evolution", true));
        visualEvolution.setToolTipText("Adapta moldura, botões, menus e fontes conforme a geração do console (do pixel ao 3D).");
        visualEvolution.addActionListener(event -> {
            settings.set("visual.evolution", visualEvolution.isSelected());
            applyTheme();
        });
        menu.add(visualEvolution);
        JCheckBoxMenuItem reduceMotion = new JCheckBoxMenuItem("Reduzir movimento",
                settings.flag("visual.reduceMotion", false));
        reduceMotion.setToolTipText("Desativa animações de transição entre consoles e efeitos de paralaxe.");
        reduceMotion.addActionListener(event -> {
            settings.set("visual.reduceMotion", reduceMotion.isSelected());
            applyTheme();
        });
        menu.add(reduceMotion);
        JCheckBoxMenuItem largeFont = new JCheckBoxMenuItem("Fonte maior",
                settings.flag("ui.largeFont", false));
        largeFont.setToolTipText("Aumenta o tamanho das fontes nos menus, rodapé e avisos para melhorar a leitura.");
        largeFont.addActionListener(event -> {
            settings.set("ui.largeFont", largeFont.isSelected());
            applyTheme();
        });
        menu.add(largeFont);
        JMenu language = new JMenu("Idioma");
        ButtonGroup choices = new ButtonGroup();
        for (String code : List.of("pt", "en")) {
            String name = code.equals("pt") ? "Português" : "English";
            JRadioButtonMenuItem item = new JRadioButtonMenuItem(name, code.equals(settings.text("language", "pt")));
            item.addActionListener(event -> {
                if (!code.equals(settings.text("language", "pt"))) {
                    settings.set("language", code);
                    JOptionPane.showMessageDialog(this, UiText.text("O idioma será aplicado ao reabrir o TouEmu."));
                }
            });
            choices.add(item);
            language.add(item);
        }
        menu.add(language);
        return menu;
    }

    private JMenu performanceMenu() {
        JMenu perf = new JMenu("Desempenho");
        JCheckBoxMenuItem perfMode = new JCheckBoxMenuItem("Modo desempenho",
                settings.flag("performance.mode", false));
        perfMode.setToolTipText("Força 320 × 240 no N64, desativa filtros pesados e pula 1 quadro de vídeo quando o pulo estiver desligado.");
        perfMode.addActionListener(event -> {
            settings.set("performance.mode", perfMode.isSelected());
            applyPerformanceSettings();
        });
        perf.add(perfMode);

        JMenu skipMenu = new JMenu("Pular quadros (vídeo)");
        ButtonGroup skipGroup = new ButtonGroup();
        int currentSkip = settings.number("performance.frameSkip", 0, 0, 2);
        String[] skipLabels = {"Desligado (0)", "Pular 1 a cada 2 quadros", "Pular 2 a cada 3 quadros"};
        for (int i = 0; i < skipLabels.length; i++) {
            int value = i;
            JRadioButtonMenuItem item = new JRadioButtonMenuItem(skipLabels[i], value == currentSkip);
            item.addActionListener(event -> {
                settings.set("performance.frameSkip", value);
                applyPerformanceSettings();
            });
            skipGroup.add(item);
            skipMenu.add(item);
        }
        perf.add(skipMenu);

        JCheckBoxMenuItem noHeavyFilters = new JCheckBoxMenuItem("Desativar filtros pesados",
                settings.flag("performance.disableHeavyFilters", false));
        noHeavyFilters.setToolTipText("Usa pixel perfeito enquanto ativo, ignorando suavização, scanlines, grade de LCD e CRT.");
        noHeavyFilters.addActionListener(event -> {
            settings.set("performance.disableHeavyFilters", noHeavyFilters.isSelected());
            applyPerformanceSettings();
        });
        perf.add(noHeavyFilters);

        if (!settings.flag("performance.hardwareDetected", false)) {
            var spec = org.emu.core.HardwareProfile.detect();
            settings.set("performance.hardwareDetected", true);
            settings.set("performance.hardwareTier", spec.tier().name());
            settings.set("performance.adaptiveFrameSkip", spec.defaultAdaptiveFrameSkip());
            settings.set("performance.vsync", spec.defaultVsync());
        }

        JCheckBoxMenuItem adaptiveSkip = new JCheckBoxMenuItem("Pulo de quadros adaptativo",
                settings.flag("performance.adaptiveFrameSkip", true));
        adaptiveSkip.setToolTipText("Pula quadros de vídeo automaticamente quando o FPS cair, mantendo CPU e áudio.");
        adaptiveSkip.addActionListener(event -> {
            settings.set("performance.adaptiveFrameSkip", adaptiveSkip.isSelected());
            applyPerformanceSettings();
        });
        perf.add(adaptiveSkip);

        JCheckBoxMenuItem vsyncItem = new JCheckBoxMenuItem("Sincronizar com a tela (VSync)",
                settings.flag("performance.vsync", false));
        vsyncItem.setToolTipText("Alinha a apresentação de quadros ao monitor para reduzir rasgos.");
        vsyncItem.addActionListener(event -> {
            settings.set("performance.vsync", vsyncItem.isSelected());
            applyPerformanceSettings();
        });
        perf.add(vsyncItem);

        JCheckBoxMenuItem detailedMetrics = new JCheckBoxMenuItem("Mostrar % de emulação e tempo de quadro",
                settings.flag("performance.detailedMetrics", false));
        detailedMetrics.addActionListener(event -> settings.set("performance.detailedMetrics", detailedMetrics.isSelected()));
        perf.add(detailedMetrics);

        boolean savedHleMemOps = System.getProperty("touemu.hle.memops") != null
                ? org.emu.core.HleMemOpsConfig.isEnabled()
                : settings.flag("performance.hleMemOps", true);
        org.emu.core.HleMemOpsConfig.setEnabled(savedHleMemOps);
        JCheckBoxMenuItem hleMemOpsItem = new JCheckBoxMenuItem("Aceleração HLE de cópia/memória (GC/3DS)", savedHleMemOps);
        hleMemOpsItem.setToolTipText("Acelera em bloco laços exatos de memcpy, memset, memmove e cache (DCFlush/DCZero) preservando ciclos e registradores. Desligue para executar instrução por instrução.");
        hleMemOpsItem.addActionListener(event -> {
            boolean on = hleMemOpsItem.isSelected();
            org.emu.core.HleMemOpsConfig.setEnabled(on);
            settings.set("performance.hleMemOps", on);
        });
        perf.add(hleMemOpsItem);

        JMenuItem prefCpuClockItem = new JMenuItem("Relógio da CPU emulada (GC/3DS)…");
        prefCpuClockItem.setToolTipText(ConsoleClock.CLOCK_OVERRIDE_WARNING);
        prefCpuClockItem.addActionListener(event -> openEmulatedCpuClockDialog());
        perf.add(prefCpuClockItem);

        showPerfPanel.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_F8, 0));
        showPerfPanel.setToolTipText("Exibe o gráfico empilhado de tempo por quadro (9 etapas), FPS, 1% mais lento e picos >2x.");
        showPerfPanel.addActionListener(event -> togglePerfPanel(showPerfPanel.isSelected()));
        perf.add(showPerfPanel);

        markProblemScene.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_M,
                InputEvent.CTRL_DOWN_MASK | InputEvent.SHIFT_DOWN_MASK));
        markProblemScene.setToolTipText("Salva save state, descrição e últimos 10s de telemetria em ~/.emulador/cenas-problematicas/.");
        markProblemScene.addActionListener(event -> markProblematicScene());
        perf.add(markProblemScene);

        perf.addSeparator();
        devDiagnostics.setSelected(settings.flag("developer.diagnostics", false));
        devDiagnostics.setToolTipText("Desligado por padrão. Ativa log de SVCs/serviços (3DS), comandos GX/registradores não implementados (GC), texturas e depurador de chamadas.");
        devDiagnostics.addActionListener(event -> toggleDeveloperDiagnostics(devDiagnostics.isSelected()));
        perf.add(devDiagnostics);

        openDevDiagnostics.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_D,
                InputEvent.CTRL_DOWN_MASK | InputEvent.SHIFT_DOWN_MASK));
        openDevDiagnostics.setToolTipText("Abre o painel de diagnóstico: onde o jogo parou, não suportados, visualizador de texturas, depurador de chamadas e despejo de quadro.");
        openDevDiagnostics.addActionListener(event -> openDeveloperDiagnosticsDialog());
        perf.add(openDevDiagnostics);

        continuousJfrMenu.setSelected(settings.flag("developer.continuousJfr", false));
        continuousJfrMenu.setToolTipText("Desligado por padrão. Mantém gravação JFR contínua (5 min / 64 MiB) e salva automaticamente em ~/.emulador/diagnosticos/ em caso de travamento, erro ou ao fechar.");
        continuousJfrMenu.addActionListener(event -> {
            boolean want = continuousJfrMenu.isSelected();
            boolean actual = watchdog.setContinuousJfrEnabled(want);
            continuousJfrMenu.setSelected(actual);
            settings.set("developer.continuousJfr", actual);
            if (want && !actual) {
                JOptionPane.showMessageDialog(this,
                        "Gravação JFR (jdk.jfr) indisponível neste runtime Java.",
                        "Diagnóstico JFR", JOptionPane.WARNING_MESSAGE);
            }
        });
        perf.add(continuousJfrMenu);

        perf.addSeparator();
        JMenu gpuMenu = new JMenu("Renderizador 3D (N64, DS, GC, 3DS)");
        ButtonGroup gpuGroup = new ButtonGroup();
        GpuRendererConfig.Backend savedBackend = settings.option("performance.gpuBackend", GpuRendererConfig.Backend.AUTO);
        if (System.getProperty("touemu.gpu") == null) {
            GpuRendererConfig.setPreferredBackend(savedBackend);
        }
        for (GpuRendererConfig.Backend b : GpuRendererConfig.Backend.values()) {
            JRadioButtonMenuItem item = new JRadioButtonMenuItem(b.label(), b == savedBackend);
            item.setToolTipText("Aplica na próxima abertura de jogo (Vulkan nativo para GC/3DS com fallback automático para OpenGL 3.3+; Software prioriza precisão).");
            item.addActionListener(event -> {
                settings.set("performance.gpuBackend", b.name());
                GpuRendererConfig.setPreferredBackend(b);
            });
            gpuGroup.add(item);
            gpuMenu.add(item);
        }
        gpuMenu.addSeparator();
        boolean savedDirectVk = settings.flag("performance.vulkanDirectWindow", GpuRendererConfig.isVulkanDirectWindow());
        if (System.getProperty("touemu.vk.directWindow") == null) {
            GpuRendererConfig.setVulkanDirectWindow(savedDirectVk);
        }
        JCheckBoxMenuItem directVk = new JCheckBoxMenuItem("Janela Vulkan direta (GLFW sem readback)", savedDirectVk);
        directVk.setToolTipText("Abre janela de renderização Vulkan GLFW dedicada para GameCube/3DS eliminando leitura GPU→CPU a cada quadro (aplica na próxima abertura).");
        directVk.addActionListener(event -> {
            settings.set("performance.vulkanDirectWindow", directVk.isSelected());
            GpuRendererConfig.setVulkanDirectWindow(directVk.isSelected());
        });
        gpuMenu.add(directVk);
        perf.add(gpuMenu);
        return perf;
    }

    private void initStallBanner() {
        stallBanner.setVisible(false);
        stallBanner.setBackground(new java.awt.Color(255, 232, 210));
        stallBanner.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 1, 0, new java.awt.Color(195, 70, 30)),
                BorderFactory.createEmptyBorder(4, 12, 4, 12)));
        stallBannerLabel.setForeground(new java.awt.Color(145, 25, 10));
        stallBannerLabel.setFont(new java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.BOLD, 12));
        stallBanner.add(stallBannerLabel, BorderLayout.CENTER);
        JPanel actions = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 6, 0));
        actions.setOpaque(false);
        javax.swing.JButton copyBtn = new javax.swing.JButton("Copiar relatório");
        copyBtn.addActionListener(e -> {
            var res = copyAndSaveDiagnosticReport();
            if (res != null && res.savedFile() != null) {
                stallBannerLabel.setText("Relatório copiado e salvo em: " + res.savedFile().toAbsolutePath());
            }
        });
        javax.swing.JButton openBtn = new javax.swing.JButton("Abrir diagnóstico");
        openBtn.addActionListener(e -> openDeveloperDiagnosticsDialog());
        actions.add(copyBtn);
        actions.add(openBtn);
        stallBanner.add(actions, BorderLayout.EAST);
    }

    private void initFreezeBanner() {
        freezeBanner.setVisible(false);
        freezeBanner.setBackground(new java.awt.Color(255, 214, 214));
        freezeBanner.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 1, 0, new java.awt.Color(180, 30, 30)),
                BorderFactory.createEmptyBorder(5, 12, 5, 12)));
        freezeBannerLabel.setForeground(new java.awt.Color(125, 12, 12));
        freezeBannerLabel.setFont(new java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.BOLD, 12));
        freezeBanner.add(freezeBannerLabel, BorderLayout.CENTER);
        JPanel actions = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 6, 0));
        actions.setOpaque(false);
        javax.swing.JButton saveCopyBtn = new javax.swing.JButton("Salvar / Copiar relatório");
        saveCopyBtn.addActionListener(e -> copyActiveFreezeReport());
        javax.swing.JButton abortBtn = new javax.swing.JButton("Interromper jogo");
        abortBtn.addActionListener(e -> abortFrozenGame());
        javax.swing.JButton dismissBtn = new javax.swing.JButton("Fechar aviso");
        dismissBtn.addActionListener(e -> {
            freezeBanner.setVisible(false);
            revalidate();
        });
        actions.add(saveCopyBtn);
        actions.add(abortBtn);
        actions.add(dismissBtn);
        freezeBanner.add(actions, BorderLayout.EAST);
    }

    private void initSlowSpeedBanner() {
        slowSpeedBanner.setVisible(false);
        slowSpeedBanner.setBackground(new java.awt.Color(255, 245, 212));
        slowSpeedBanner.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 1, 0, new java.awt.Color(200, 140, 30)),
                BorderFactory.createEmptyBorder(4, 12, 4, 12)));
        slowSpeedBannerLabel.setForeground(new java.awt.Color(115, 65, 5));
        slowSpeedBannerLabel.setFont(new java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.BOLD, 12));
        slowSpeedBanner.add(slowSpeedBannerLabel, BorderLayout.CENTER);
        JPanel actions = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 6, 0));
        actions.setOpaque(false);
        javax.swing.JButton cfgBtn = new javax.swing.JButton("Configurar relógio…");
        cfgBtn.addActionListener(e -> {
            slowSpeedBanner.setVisible(false);
            openEmulatedCpuClockDialog();
        });
        javax.swing.JButton dismissBtn = new javax.swing.JButton("Dispensar");
        dismissBtn.addActionListener(e -> {
            slowSpeedAdvisor.dismiss();
            slowSpeedBanner.setVisible(false);
            revalidate();
        });
        actions.add(cfgBtn);
        actions.add(dismissBtn);
        slowSpeedBanner.add(actions, BorderLayout.EAST);
    }

    private void showSlowSpeedSuggestion(int speedPct) {
        if (!isDisplayable() || console == null || !console.supportsEmulatedCpuClockOverride()) return;
        slowSpeedBannerLabel.setText(String.format(Locale.ROOT,
                "Velocidade em %d%% (< 50%%). Dica opcional: Emulação → Desempenho → Relógio da CPU emulada (25%%–100%%; altera o tempo do jogo, nunca ativado sozinho).",
                speedPct));
        slowSpeedBanner.setVisible(true);
        revalidate();
        repaint();
    }

    private void openEmulatedCpuClockDialog() {
        EmulatedCpuClockConfig.showDialog(this, settings, console, playingId,
                this::applySavedEmulatedCpuClockForActiveConsole);
    }

    private void applyQuickEmulatedCpuClock(int percent) {
        if (console == null || !console.supportsEmulatedCpuClockOverride()) {
            openEmulatedCpuClockDialog();
            return;
        }
        if (percent < ConsoleClock.DEFAULT_CLOCK_PERCENT) {
            int confirm = JOptionPane.showConfirmDialog(
                    this,
                    UiText.text(ConsoleClock.CLOCK_OVERRIDE_WARNING
                            + "\n\nDeseja aplicar relógio da CPU emulada em " + percent
                            + "% somente para este jogo?"),
                    UiText.text("Modo desempenho opcional — Relógio da CPU emulada"),
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE);
            if (confirm != JOptionPane.YES_OPTION) {
                return;
            }
            EmulatedCpuClockConfig.saveGameSetting(settings, playingId,
                    EmulatedCpuClockConfig.GameOverrideMode.ON, percent);
        } else {
            EmulatedCpuClockConfig.saveGameSetting(settings, playingId,
                    EmulatedCpuClockConfig.GameOverrideMode.OFF, 100);
        }
        applySavedEmulatedCpuClockForActiveConsole();
    }

    private void applySavedEmulatedCpuClockForActiveConsole() {
        slowSpeedAdvisor.reset();
        if (slowSpeedBanner.isVisible()) {
            slowSpeedBanner.setVisible(false);
            revalidate();
        }
        if (console == null || !console.supportsEmulatedCpuClockOverride()) {
            if (console != null) updateSessionStatus();
            return;
        }
        int effectivePct = EmulatedCpuClockConfig.resolveEffectivePercent(settings, console.type(), playingId);
        console.setEmulatedCpuClockPercent(effectivePct);
        updateSessionStatus();
    }

    private void onWatchdogFreezeDetected(FreezeWatchdog.FreezeEvent event) {
        activeFreezeEvent = event;
        SwingUtilities.invokeLater(() -> {
            if (!isDisplayable()) return;
            freezeBannerLabel.setText("Vigia de travamento: " + event.summary());
            freezeBanner.setVisible(true);
            revalidate();
            repaint();
        });
    }

    private void copyActiveFreezeReport() {
        FreezeWatchdog.FreezeEvent ev = activeFreezeEvent;
        if (ev == null) return;
        try {
            java.awt.Toolkit.getDefaultToolkit().getSystemClipboard()
                    .setContents(new java.awt.datatransfer.StringSelection(ev.reportText()), null);
        } catch (RuntimeException ignored) { }
        String msg = ev.dumpFile() != null
                ? "Relatório de travamento copiado e salvo em:\n" + ev.dumpFile().toAbsolutePath()
                : "Relatório de travamento copiado para a área de transferência.";
        JOptionPane.showMessageDialog(this, msg, "Relatório de travamento (Vigia)", JOptionPane.INFORMATION_MESSAGE);
    }

    private void abortFrozenGame() {
        emulation.forceAbortSession();
        pause.setSelected(true);
        controls.setPaused(true);
        fps.setText("— FPS");
        freezeBanner.setVisible(false);
        updateStatus();
        revalidate();
    }

    private void onGpuRecoveryWarning(String message) {
        if (!isDisplayable() || message == null || message.isBlank()) return;
        showBootNotice("Recuperação automática de GPU: " + message, message, true, false);
    }

    private void refreshStallBanner() {
        if (!devDiagnostics.isSelected() || !(console instanceof DeveloperDiagnostics.Target target)) {
            if (stallBanner.isVisible()) {
                stallBanner.setVisible(false);
            }
            return;
        }
        DeveloperDiagnostics.StallInfo stall = target.diagnosticStallInfo();
        if (stall != null && stall.stalled()) {
            stallBannerLabel.setText("Possível travamento detectado: " + stall.detail());
            if (!stallBanner.isVisible()) {
                stallBanner.setVisible(true);
                revalidate();
            }
        } else if (stallBanner.isVisible()) {
            stallBanner.setVisible(false);
            revalidate();
        }
    }

    private void toggleDeveloperDiagnostics(boolean enabled) {
        settings.set("developer.diagnostics", enabled);
        if (controls != null) {
            controls.setAllowBackgroundInput(enabled);
        }
        if (console instanceof DeveloperDiagnostics.Target target) {
            target.setDeveloperDiagnosticsEnabled(enabled);
        }
        if (enabled) {
            if (!stallCheckTimer.isRunning()) stallCheckTimer.start();
        } else {
            stallCheckTimer.stop();
            stallBanner.setVisible(false);
        }
        if (!enabled && devDiagnosticsDialog != null && devDiagnosticsDialog.isVisible()) {
            devDiagnosticsDialog.hideAndReset();
        } else if (enabled && devDiagnosticsDialog != null && devDiagnosticsDialog.isVisible()) {
            devDiagnosticsDialog.refreshNow();
        }
    }

    private void openDeveloperDiagnosticsDialog() {
        if (!(console instanceof DeveloperDiagnostics.Target target)) {
            JOptionPane.showMessageDialog(this,
                    UiText.text("Abra um jogo de GameCube ou Nintendo 3DS para usar as ferramentas de desenvolvedor."),
                    UiText.text("Modo Desenvolvedor"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (!devDiagnostics.isSelected()) {
            devDiagnostics.setSelected(true);
            settings.set("developer.diagnostics", true);
        }
        if (controls != null) {
            controls.setAllowBackgroundInput(true);
        }
        target.setDeveloperDiagnosticsEnabled(true);
        if (!stallCheckTimer.isRunning()) stallCheckTimer.start();
        if (devDiagnosticsDialog == null) {
            devDiagnosticsDialog = new DeveloperDiagnosticsDialog(
                    this,
                    () -> console,
                    this::stepOneFrameForDebugger,
                    this::exportDeveloperFrameDump,
                    this::copyAndSaveDiagnosticReport,
                    () -> controls != null ? controls.captureInputTrace() : DeveloperDiagnostics.HostInputTrace.NONE,
                    action -> {
                        if (controls != null) controls.injectPulse(action, 180);
                    });
            if (controls != null) {
                controls.setCompanionWindow(devDiagnosticsDialog);
            }
        }
        devDiagnosticsDialog.openAndStart();
    }

    private DeveloperDiagnosticsDialog.CopyResult copyAndSaveDiagnosticReport() {
        if (!(console instanceof DeveloperDiagnostics.Target target)) {
            return null;
        }
        try {
            DeveloperDiagnostics.HostInputTrace hostTrace = controls != null
                    ? controls.captureInputTrace() : DeveloperDiagnostics.HostInputTrace.NONE;
            var telemetry = watchdog.telemetrySnapshot();
            FrameDumpExporter.CapturedBundle captured;
            synchronized (emulation) {
                captured = FrameDumpExporter.captureDiagnosticBundle(
                        console, target, hostTrace, telemetry,
                        emulation.lastStats(), emulation.averageGpuRealMs(), emulation.averageHostPresentMs());
            }
            FrameDumpExporter.SavedBundle saved = FrameDumpExporter.writeDiagnosticBundle(
                    FrameDumpExporter.defaultRootDirectory(), "relatorio", captured);
            boolean copied = false;
            try {
                java.awt.Toolkit.getDefaultToolkit().getSystemClipboard()
                        .setContents(new java.awt.datatransfer.StringSelection(saved.reportText()), null);
                copied = true;
            } catch (RuntimeException ignored) {
                // Headless or unavailable clipboard: still save file to user data dir
            }
            return new DeveloperDiagnosticsDialog.CopyResult(saved.reportFile(), saved.pngFiles().size(), copied);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Triggered automatically on the emulation thread after 60 s of active GC/3DS execution
     * (even when Developer Mode is OFF) to capture clean performance & framebuffer diagnostics.
     */
    private void onAuto60sDiagnosticTrigger(Console activeConsole) {
        if (!(activeConsole instanceof DeveloperDiagnostics.Target target)) {
            return;
        }
        DeveloperDiagnostics.HostInputTrace hostTrace = controls != null
                ? controls.captureInputTrace() : DeveloperDiagnostics.HostInputTrace.NONE;
        var telemetry = watchdog.telemetrySnapshot();
        FrameDumpExporter.CapturedBundle captured = FrameDumpExporter.captureDiagnosticBundle(
                activeConsole, target, hostTrace, telemetry,
                emulation.lastStats(), emulation.averageGpuRealMs(), emulation.averageHostPresentMs());
        if (captured == null) return;
        Thread writer = new Thread(() -> {
            try {
                FrameDumpExporter.SavedBundle saved = FrameDumpExporter.writeDiagnosticBundle(
                        FrameDumpExporter.defaultRootDirectory(), "relatorio_60s", captured);
                SwingUtilities.invokeLater(() -> {
                    if (!isDisplayable()) return;
                    String msg = "Relatório automático (60 s) salvo em " + saved.directory().getFileName()
                            + " (+" + saved.pngFiles().size() + " PNGs).";
                    showBootNotice(msg, saved.reportFile().toAbsolutePath().toString(), false, false);
                });
            } catch (IOException ignored) { }
        }, "TouEmu-Diag60s");
        writer.setDaemon(true);
        writer.start();
    }

    private void stepOneFrameForDebugger() {
        if (console == null) return;
        if (!pause.isSelected()) {
            pause.setSelected(true);
            stopEmulation();
            controls.setPaused(true);
            updateStatus();
        }
        synchronized (emulation) {
            console.runFrame();
            display.showVideo(console.type(), console.video());
        }
    }

    private Path exportDeveloperFrameDump() {
        if (!(console instanceof DeveloperDiagnostics.Target target)) {
            return null;
        }
        try {
            synchronized (emulation) {
                return FrameDumpExporter.exportDump(FrameDumpExporter.defaultRootDirectory(), console, target);
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private void applyPerformanceSettings() {
        boolean perfMode = settings.flag("performance.mode", false);
        int configuredSkip = settings.number("performance.frameSkip", 0, 0, 2);
        emulation.setFrameSkip(perfMode ? Math.max(1, configuredSkip) : configuredSkip);
        emulation.setAdaptiveFrameSkip(perfMode || settings.flag("performance.adaptiveFrameSkip", true));
        emulation.setVsync(settings.flag("performance.vsync", false));
        display.setDisableHeavyFilters(perfMode || settings.flag("performance.disableHeavyFilters", false));
        if (console instanceof N64Console n64) {
            N64Console.Resolution target = perfMode
                    ? N64Console.Resolution.NATIVE
                    : settings.option("n64.resolution", N64Console.Resolution.NATIVE);
            emulation.stop();
            n64.setResolution(target);
            if (!pause.isSelected()) {
                emulation.start(console);
            }
        }
    }

    private void configureThemes() {
        ConsoleType initial = console == null ? welcomeConsole : console.type();
        new ThemeDialog(this, themes, settings, initial, this::backgroundWarning, chosen -> {
            if (console == null) {
                rememberThemeConsole(chosen);
            }
            if (console == null || console.type() == chosen) {
                applyTheme();
                updateStatus();
                fitWindow();
            }
        }).setVisible(true);
    }

    private void rememberThemeConsole(ConsoleType type) {
        welcomeConsole = type;
        settings.set("theme.lastConsole", type.name());
    }

    private <T extends Enum<T>> JMenu optionMenu(String title, String key, T fallback,
                                                   String[] labels, Consumer<T> apply) {
        JMenu menu = new JMenu(title);
        ButtonGroup choices = new ButtonGroup();
        T selected = settings.option(key, fallback);
        for (T option : fallback.getDeclaringClass().getEnumConstants()) {
            JRadioButtonMenuItem choice = new JRadioButtonMenuItem(labels[option.ordinal()], option == selected);
            choice.addActionListener(event -> {
                apply.accept(option);
                settings.set(key, option);
            });
            choices.add(choice);
            menu.add(choice);
        }
        return menu;
    }

    private void backgroundWarning(String message) {
        SwingUtilities.invokeLater(() -> status.setToolTipText(UiText.text(message)));
    }

    private GameLibrary loadLibrary() {
        try {
            return new GameLibrary(DesktopFiles.directory().resolve("library.properties"));
        } catch (IOException e) {
            backgroundWarning(e.getMessage());
            try {
                return new GameLibrary(null);
            } catch (IOException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    }

    private void showLibrary() {
        flushPlaytime();
        refreshLibrary();
        new LibraryDialog(this, library, this::openLibraryEntry, this::chooseRom).setVisible(true);
    }

    private void refreshLibrary() {
        try {
            library.refresh();
        } catch (IOException e) {
            backgroundWarning(e.getMessage());
        }
    }

    private void openLibraryEntry(GameLibrary.Entry entry) {
        if (open.isEnabled()) {
            loadConsole(entry.path(), null, entry.zipEntry(), null);
        }
    }

    private void updateRecent() {
        recent.removeAll();
        for (GameLibrary.Entry entry : library.recent().stream().limit(8).toList()) {
            var item = new JMenuItem(entry.name() + (entry.console().experimental() ? " · " + entry.consoleLabel() : ""));
            item.putClientProperty("html.disable", true);
            item.addActionListener(event -> openLibraryEntry(entry));
            recent.add(item);
        }
        if (recent.getItemCount() == 0) {
            var empty = new JMenuItem(UiText.text("Nenhum jogo recente"));
            empty.setEnabled(false);
            recent.add(empty);
        }
    }

    private void flushPlaytime() {
        if (playingSince != 0) {
            long now = System.nanoTime();
            long millis = TimeUnit.NANOSECONDS.toMillis(now - playingSince);
            playingSince = now;
            try {
                library.played(playingId, millis);
            } catch (IOException e) {
                backgroundWarning(e.getMessage());
            }
        }
    }

    private void stopEmulation() {
        flushPlaytime();
        playingSince = 0;
        emulation.stop();
    }

    private void restoreWindowSizeOrFit() {
        if (!customWindowSize) {
            fitWindowNow();
            return;
        }
        if (!isDisplayable()) {
            pack();
        }
        Rectangle area = workArea();
        int savedW = settings.number("window.width", getPreferredSize().width, ControlHints.MIN_WINDOW_WIDTH, 16384);
        int savedH = settings.number("window.height", getPreferredSize().height, ControlHints.MIN_WINDOW_HEIGHT, 16384);
        Dimension clamped = ControlHints.clampWindowSize(savedW, savedH, area);
        programmaticResize = true;
        try {
            setSize(clamped);
            validate();
        } finally {
            programmaticResize = false;
        }
    }

    private Rectangle workArea() {
        var screen = getGraphicsConfiguration();
        Rectangle area = screen.getBounds();
        Insets reserved = Toolkit.getDefaultToolkit().getScreenInsets(screen);
        area.x += reserved.left;
        area.y += reserved.top;
        area.width -= reserved.left + reserved.right;
        area.height -= reserved.top + reserved.bottom;
        return area;
    }

    private void fitWindow() {
        if (fullscreenDevice != null || customWindowSize) {
            validate();
            return;
        }
        fitWindowNow();
    }

    private void fitWindowNow() {
        if (fullscreenDevice != null) {
            validate();
            return;
        }
        if (!isDisplayable()) {
            pack();
        }
        Rectangle area = workArea();
        Dimension preferred = getPreferredSize();
        int width = Math.min(preferred.width, area.width);
        int height = Math.min(preferred.height, area.height);
        int x = Math.max(area.x, Math.min(getX(), area.x + area.width - width));
        int y = Math.max(area.y, Math.min(getY(), area.y + area.height - height));
        programmaticResize = true;
        try {
            setBounds(x, y, width, height);
            validate();
        } finally {
            programmaticResize = false;
        }
    }

    private JMenuItem biosMenuItem(String title, ConsoleType type) {
        JMenuItem item = new JMenuItem(title);
        item.addActionListener(event -> {
            JFileChooser biosChooser = new JFileChooser();
            biosChooser.setDialogTitle(UiText.text(title));
            if (type.experimental()) {
                biosChooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            }
            if (biosChooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) {
                return;
            }
            try {
                biosSettings.select(type, biosChooser.getSelectedFile().toPath());
            } catch (IOException e) {
                JOptionPane.showMessageDialog(this, e.getMessage(), "Não foi possível salvar o caminho da BIOS",
                        JOptionPane.ERROR_MESSAGE);
                return;
            }
            if (console != null && console.type() == type) {
                loadConsole(console.rom().path(), console.rom(), null, null);
            }
        });
        return item;
    }

    void openRom(Path path) {
        if (pendingRoom == null && !(console instanceof NetplayConsole)) {
            loadConsole(path, null, null, null);
        }
    }

    private void chooseLinkRom() {
        RomImage first = console.rom();
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            loadConsole(chooser.getSelectedFile().toPath(), null, null, first);
        }
    }

    private Console openConsole(RomImage rom) throws IOException {
        Console opened = switch (rom.type()) {
            case GBA -> new GbaConsole(rom, biosSettings.pathFor(rom.type()));
            case GBC -> new GbcConsole(rom, biosSettings.pathFor(rom.type()));
            case NES -> new NesConsole(rom);
            case NDS -> {
                Path folder = biosSettings.firmwareDirectoryFor(rom.type());
                try (var archive = new DsBiosArchive(folder)) {
                    yield new NdsConsole(rom, folder, archive::read, settings.number("nds.saveBytes", 0, 0, 1048576));
                }
            }
            case N64 -> new N64Console(rom, biosSettings.firmwareDirectoryFor(rom.type()),
                    settings.option("n64.saveType", N64Console.SaveType.AUTO));
            case GAMECUBE -> new GameCubeConsole(rom, biosSettings.firmwareDirectoryFor(rom.type()));
            case N3DS -> {
                N3dsConsole n3ds = new N3dsConsole(rom, biosSettings.firmwareDirectoryFor(rom.type()));
                n3ds.setStereo3DMode(settings.option("n3ds.stereo3d", Pica200Gpu.Stereo3DMode.OFF));
                yield n3ds;
            }
        };
        OpenGlBackendFactory.attachIfEnabled(opened);
        warmup3dConsoleIfEnabled(opened);
        return opened;
    }

    /**
     * Runs a brief bounded silent JIT/shader warmup (up to 12 frames / 250 ms) on 3D consoles
     * during background loading and restores the exact frame-0 state before gameplay begins,
     * cutting cold-start worst-frame spikes without skipping intros.
     */
    private static void warmup3dConsoleIfEnabled(Console console) {
        if ("false".equalsIgnoreCase(System.getProperty("touemu.jit.warmup"))) return;
        ConsoleType type = console.type();
        if ((type != ConsoleType.NDS && type != ConsoleType.N64
                && type != ConsoleType.GAMECUBE && type != ConsoleType.N3DS)
                || !console.supportsSnapshots()) {
            return;
        }
        try {
            short[] pcmScratch = new short[4096];
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250);
            for (int i = 0; i < 12 && System.nanoTime() < deadline; i++) {
                console.runFrame();
                while (console.audio().drainSamples(pcmScratch) > 0) {
                    // discard warmup audio
                }
            }
            // Full reset guarantees HLE kernel handles, GPU FBO surfaces, DVD and audio start cleanly at frame 0.
            console.reset();
            while (console.audio().drainSamples(pcmScratch) > 0) {
                // ensure clean audio FIFO at frame 0
            }
        } catch (RuntimeException ignored) {
            // Best-effort warmup; never fail ROM open
        }
    }

    private Console openLink(RomImage firstRom, RomImage secondRom) throws IOException {
        if (firstRom.type() != secondRom.type()) {
            throw new IOException(firstRom.type() == ConsoleType.NDS
                    ? "Escolha outro cartucho de Nintendo DS para a conexão sem fio local."
                    : "Escolha outro cartucho do mesmo console para usar o cabo link.");
        }
        if (firstRom.type() == ConsoleType.NDS) {
            Path folder = biosSettings.firmwareDirectoryFor(ConsoleType.NDS);
            int saveBytes = settings.number("nds.saveBytes", 0, 0, 1048576);
            NdsConsole first;
            try (var archive = new DsBiosArchive(folder)) {
                first = new NdsConsole(firstRom, folder, archive::read, saveBytes);
            }
            NdsConsole second = null;
            try {
                first.reset();
                first.load().ifPresent(first::restoreBatteryData);
                second = first.openLocalPeer(secondRom);
                return new LinkedNdsConsole(first, second);
            } catch (IOException | RuntimeException | Error e) {
                first.close();
                if (second != null) {
                    second.close();
                }
                throw e;
            }
        }
        return openLink(firstRom, secondRom, false);
    }

    private MgbaConsole openMgba(RomImage rom, boolean online) throws IOException {
        Path bios = online ? null : biosSettings.pathFor(rom.type());
        return rom.type() == ConsoleType.GBA ? new GbaConsole(rom, bios) : new GbcConsole(rom, bios);
    }

    private Console openLink(RomImage firstRom, RomImage secondRom, boolean online) throws IOException {
        MgbaConsole first = openMgba(firstRom, online);
        MgbaConsole second = null;
        try {
            second = openMgba(secondRom, online);
            if (online) {
                first.useFixedClockForNetplay();
                second.useFixedClockForNetplay();
            }
            return new LinkedConsole(first, second);
        } catch (IOException | RuntimeException | Error e) {
            first.close();
            if (second != null) {
                second.close();
            }
            throw e;
        }
    }

    private void loadConsole(Path path, RomImage currentRom, String archiveEntry, RomImage linkFirst) {
        boolean loadingBios = currentRom != null && !(console instanceof LinkedConsole) && !(console instanceof LinkedNdsConsole);
        stopEmulation();
        saveAutomatically();
        finishRecording();
        open.setEnabled(false);
        biosMenu.setEnabled(false);
        pause.setEnabled(false);
        reset.setEnabled(false);
        setGameActionsEnabled(false);
        speedMenu.setGameAvailable(false);
        controls.setPaused(true);
        status.setText(UiText.text(loadingBios ? "Carregando BIOS…" : "Carregando " + path.getFileName() + "…"));
        status.setToolTipText(path.toString());
        setLoading(true);

        boolean debugDs = dsDeveloper.isSelected();
        boolean debugN64 = n64Developer.isSelected();
        boolean debugGc = gcDeveloper.isSelected();
        boolean debug3ds = n3dsDeveloper.isSelected();
        new SwingWorker<RomLoad, Void>() {
            @Override
            protected RomLoad doInBackground() throws IOException {
                RomImage rom = currentRom;
                if (rom == null) {
                    if (RomLoader.isZip(path)) {
                        String entry = archiveEntry;
                        if (entry == null) {
                            List<String> entries = RomLoader.listZipEntries(path);
                            if (entries.size() > 1) {
                                return new RomLoad(null, entries, null);
                            }
                            entry = entries.get(0);
                        }
                        rom = RomLoader.loadZipEntry(path, entry);
                    } else {
                        rom = RomLoader.load(path);
                    }
                }
                Console loaded = linkFirst == null ? openConsole(rom) : openLink(linkFirst, rom);
                if (loaded instanceof NdsConsole ds && !debugDs) {
                    ds.reset();
                    ds.load().ifPresent(ds::restoreBatteryData);
                    return new RomLoad(ds, List.of(), null);
                }
                if (loaded instanceof N64Console n64 && !debugN64) {
                    n64.load().ifPresent(n64::restoreBatteryData);
                    N64Console.Resolution res = settings.flag("performance.mode", false)
                            ? N64Console.Resolution.NATIVE
                            : settings.option("n64.resolution", N64Console.Resolution.NATIVE);
                    n64.setResolution(res);
                    return new RomLoad(n64, List.of(), null);
                }
                if (loaded instanceof GameCubeConsole gc && !debugGc) {
                    try {
                        var savedA = gc.load();
                        if (savedA.isPresent()) {
                            gc.restoreBatteryData(savedA.get());
                        } else {
                            gc.store(gc.batteryData());
                        }
                        var savedB = gc.loadAuxiliary(".slotb.raw");
                        if (savedB.isPresent()) {
                            gc.memoryCardB().restore(savedB.get());
                        } else {
                            gc.storeAuxiliary(".slotb.raw", gc.memoryCardB().snapshot());
                        }
                    } catch (IOException e) {
                        backgroundWarning("Memory Card do GameCube não carregado: " + e.getMessage());
                    }
                    if (!gc.disc().formatWarning().isEmpty()) {
                        backgroundWarning(gc.disc().formatWarning());
                    }
                    if (gc.disc().format() == org.emu.gamecube.GameCubeDisc.Format.RVZ) {
                        return new RomLoad(gc, List.of(), gc.disc().formatWarning() + "\n\n" + gc.firmwareSummary());
                    }
                    return new RomLoad(gc, List.of(), null);
                }
                if (loaded instanceof N3dsConsole n3ds && !debug3ds) {
                    try {
                        var saved = n3ds.load();
                        if (saved.isPresent()) {
                            n3ds.restoreBatteryData(saved.get());
                        } else {
                            byte[] initial = n3ds.initialSaveData();
                            if (initial.length > 0) {
                                n3ds.store(initial);
                            }
                        }
                    } catch (IOException e) {
                        backgroundWarning("Save do 3DS não carregado: " + e.getMessage());
                    }
                    return new RomLoad(n3ds, List.of(), null);
                }
                if (loaded instanceof ExperimentalConsole experimental) {
                    String report = "Cartucho " + rom.type() + " validado: " + rom.fileName()
                            + "\n" + experimental.firmwareSummary();
                    return new RomLoad(experimental, List.of(), report);
                }
                return new RomLoad(loaded, List.of(), null);
            }

            @Override
            protected void done() {
                String error = null;
                String inspection = null;
                ExperimentalConsole preview = null;
                try {
                    RomLoad result = get();
                    if (!isDisplayable()) {
                        if (result.console() != null) {
                            result.console().close();
                        }
                        return;
                    }
                    if (!result.entries().isEmpty()) {
                        String selected = chooseArchiveEntry(result.entries());
                        if (!isDisplayable()) {
                            return;
                        }
                        if (selected != null) {
                            loadConsole(path, null, selected, linkFirst);
                            return;
                        }
                    } else if (result.inspection() != null) {
                        inspection = result.inspection();
                        preview = (ExperimentalConsole) result.console();
                        rememberThemeConsole(preview.type());
                        if (console == null) applyTheme();
                    } else {
                        emulation.clearHistory();
                        speedMenu.clearModes();
                        quickState = null;
                        if (console != null) {
                            console.close();
                        }
                        console = result.console();
                        if (console instanceof NdsConsole active) {
                            dsTouch.attach(active, dsLayout, dsSwap.isSelected());
                        } else if (console instanceof LinkedNdsConsole activeLinkedDs) {
                            dsTouch.attachLinked(activeLinkedDs, dsSwap.isSelected());
                        } else if (console instanceof N3dsConsole active3ds) {
                            dsTouch.attach3ds(active3ds);
                        } else {
                            dsTouch.attach(null, dsLayout, dsSwap.isSelected());
                        }
                        previousBattery = console instanceof ExperimentalConsole cart ? cart.batteryData()
                                : console instanceof LinkedNdsConsole linkedDs ? linkedDs.firstBatteryData() : null;
                        batterySaveErrorShown = false;
                        emulation.cartridgeCheats(console.type(), List.of());
                        rememberThemeConsole(console.type());
                        applyTheme();
                        prepareLocalGame(currentRom == null);
                        audioMenu.setConsole(console);
                        display.showVideo(console.type(), console.video());
                        applySavedQualityForActiveConsole();
                        applySavedEmulatedCpuClockForActiveConsole();
                        if (currentRom == null || console instanceof ExperimentalConsole) {
                            pause.setSelected(false);
                        }
                        if (console instanceof N64Console n64) controls.attachN64(n64, settings);
                        else if (console instanceof N3dsConsole active3ds) controls.attach3ds(active3ds);
                        else if (console instanceof GameCubeConsole activeGc) controls.attachGameCube(activeGc);
                        else controls.attach(console.type(), console.input(), console.secondInput());
                        if (console instanceof DeveloperDiagnostics.Target devTarget) {
                            devTarget.setDeveloperDiagnosticsEnabled(devDiagnostics.isSelected());
                        }
                        if (devDiagnosticsDialog != null && devDiagnosticsDialog.isVisible()) {
                            devDiagnosticsDialog.refreshNow();
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    error = "O carregamento foi interrompido.";
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    error = cause.getMessage() == null ? cause.toString() : cause.getMessage();
                }

                if (!isDisplayable()) {
                    return;
                }
                setLoading(false);
                open.setEnabled(true);
                biosMenu.setEnabled(!(console instanceof LinkedConsole) && !(console instanceof LinkedNdsConsole));
                pause.setEnabled(console != null);
                reset.setEnabled(console != null);
                setGameActionsEnabled(console != null);
                speedMenu.setGameAvailable(console != null);
                speedMenu.setRewindAvailable(console == null || console.supportsSnapshots());
                controls.setPaused(pause.isSelected());
                restartEmulation();
                updateStatus();
                if (error == null) {
                    fitWindow();
                    if (inspection != null) {
                        stopEmulation();
                        try (ExperimentalConsole experimental = preview) {
                            registerGame(experimental.rom());
                            RetroTheme previewTheme = console == null ? theme
                                    : themes.selected(experimental.type(), settings, EmulatorWindow.this::backgroundWarning)
                                            .appearance(experimental.type());
                            long played = new ExperimentalVideoDialog(EmulatorWindow.this, experimental, settings, previewTheme,
                                    inspection, controls, gameFiles).showPreview();
                            library.played(GameFiles.identifier(experimental.rom()), played);
                        } catch (IOException e) {
                            backgroundWarning(e.getMessage());
                        } finally {
                            // Swing shares menu defaults between the preview and the paused game.
                            if (console != null) theme.applyMenus(getJMenuBar());
                            restartEmulation();
                        }
                    } else if (console != null && currentRom == null && linkFirst == null
                            && BiosAssistantDialog.shouldPromptFirstRun(biosSettings, settings, console.type())) {
                        stopEmulation();
                        boolean folderUpdated = BiosAssistantDialog.showFirstRunIfNeeded(
                                EmulatorWindow.this, biosSettings, settings, console.type());
                        if (folderUpdated && console != null) {
                            loadConsole(console.rom().path(), console.rom(), null, null);
                            return;
                        }
                        restartEmulation();
                    }
                } else {
                    if (currentRom == null && RomLoader.isZip(path)) {
                        status.setText(error);
                        status.setToolTipText(error);
                    }
                    JTextArea message = new JTextArea(error, 0, 44);
                    message.setLineWrap(true);
                    message.setWrapStyleWord(true);
                    message.setEditable(false);
                    message.setOpaque(false);
                    String errorTitle = linkFirst != null
                            ? (linkFirst.type() == ConsoleType.NDS ? "Não foi possível conectar o segundo DS" : "Não foi possível abrir o cabo link")
                            : loadingBios ? "Não foi possível carregar a BIOS" : "Não foi possível abrir a ROM";
                    JOptionPane.showMessageDialog(EmulatorWindow.this, message, UiText.text(errorTitle), JOptionPane.ERROR_MESSAGE);
                }
            }
        }.execute();
    }

    private String chooseArchiveEntry(List<String> names) {
        JList<String> list = new JList<>(names.toArray(String[]::new));
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setSelectedIndex(0);
        DefaultListCellRenderer renderer = new DefaultListCellRenderer();
        renderer.putClientProperty("html.disable", true);
        list.setCellRenderer(renderer);

        JScrollPane choices = new JScrollPane(list);
        choices.setPreferredSize(new Dimension(440, Math.min(8, names.size() + 1) * 24));
        int answer = JOptionPane.showConfirmDialog(this, choices, UiText.text("Escolher ROM do ZIP"),
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        return answer == JOptionPane.OK_OPTION ? list.getSelectedValue() : null;
    }

    private record RomLoad(Console console, List<String> entries, String inspection) { }

    private void setGameActionsEnabled(boolean enabled) {
        boolean snapshots = enabled && console.supportsSnapshots();
        saveState.setEnabled(snapshots);
        loadState.setEnabled(snapshots && quickState != null);
        markProblemScene.setEnabled(snapshots);
        openDevDiagnostics.setEnabled(enabled && console instanceof DeveloperDiagnostics.Target);
        screenshot.setEnabled(enabled);
        savedStates.setEnabled(snapshots);
        boolean ds = enabled && console instanceof NdsConsole;
        boolean linkedDs = enabled && console instanceof LinkedNdsConsole;
        dsScreens.setEnabled(ds || linkedDs);
        dsReport.setEnabled(ds);
        n64Screen.setEnabled(enabled && console instanceof N64Console);
        refreshQualityMenu();
        cheatMenu.setEnabled(snapshots || enabled && console instanceof ExperimentalConsole);
        recordVideo.setEnabled(enabled && !(console instanceof NetplayConsole) && !recording);
        recordAudio.setEnabled(recordVideo.isEnabled());
        libraryMenu.setEnabled(open.isEnabled());
        recent.setEnabled(open.isEnabled());
        assignPlayers.setEnabled(enabled && console.secondInput() != null);
        connectLink.setEnabled(enabled && (console instanceof MgbaConsole || console instanceof NdsConsole));
        connectLink.setText(UiText.text(console instanceof NdsConsole ? "Conectar segundo DS…" : "Abrir segundo cartucho…"));
        disconnectLink.setEnabled(enabled && (console instanceof LinkedConsole || console instanceof LinkedNdsConsole));
        disconnectLink.setText(UiText.text(console instanceof LinkedNdsConsole ? "Desconectar segundo DS" : "Encerrar cabo link"));
        boolean canJoin = enabled && pendingRoom == null && (console.type() == ConsoleType.NES
                && !(console instanceof NetplayConsole) || console instanceof LinkedConsole
                || console instanceof N64Console || console instanceof GameCubeConsole);
        hostOnline.setEnabled(canJoin);
        joinOnline.setEnabled(canJoin);
        leaveOnline.setEnabled(pendingRoom != null || console instanceof NetplayConsole);
        leaveOnline.setText(UiText.text(pendingRoom != null ? "Cancelar conexão" : "Sair da sala"));
    }

    private void promptOnline(boolean host) {
        var port = new JSpinner(new SpinnerNumberModel(27886, 1, 65535, 1));
        var delay = new JSpinner(new SpinnerNumberModel(3, 0, NetplayProtocol.MAX_DELAY, 1));
        var address = new JTextField("127.0.0.1", 20);
        JPanel form = new JPanel(new GridLayout(2, 2, 8, 5));
        form.add(new JLabel(host ? "Atraso de entrada (quadros)" : "IP do anfitrião"));
        form.add(host ? delay : address);
        form.add(new JLabel("Porta TCP"));
        form.add(port);
        UiText.translate(form);
        if (JOptionPane.showConfirmDialog(this, form, UiText.text(host ? "Criar sala experimental" : "Entrar na sala experimental"),
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION) {
            String ip = address.getText().strip();
            if (!host && ip.isEmpty()) {
                JOptionPane.showMessageDialog(this, "Informe o IP do anfitrião.");
                return;
            }
            openRoom(host, host ? "" : ip, (Integer) port.getValue(), host ? (Integer) delay.getValue() : 0);
        }
    }

    private void openRoom(boolean host, String address, int port, int delay) {
        RomImage first = console.rom();
        RomImage second = console instanceof LinkedConsole link ? link.secondRom() : null;
        byte[] n64Battery = console instanceof N64Console n64 ? n64.batteryData() : null;
        byte[] gcBattery = console instanceof GameCubeConsole gc ? gc.batteryData() : null;
        var n64SaveType = settings.option("n64.saveType", N64Console.SaveType.AUTO);
        var n64Accessories = new N64Controller.Accessory[] {
                settings.option("n64.port.1.accessory", N64Controller.Accessory.NONE),
                settings.option("n64.port.2.accessory", N64Controller.Accessory.NONE)
        };
        var attempt = new NetplayTransport.Attempt();
        pendingRoom = attempt;
        stopEmulation();
        finishRecording();
        controls.setPaused(true);
        open.setEnabled(false);
        biosMenu.setEnabled(false);
        pause.setEnabled(false);
        reset.setEnabled(false);
        speedMenu.setEnabled(false);
        setGameActionsEnabled(false);
        fps.setText("— FPS");
        status.setText(UiText.text(host ? "Sala experimental · aguardando na porta " + port : "Conectando a " + address + "…"));
        setLoading(true);

        new SwingWorker<NetplayConsole, Void>() {
            @Override
            protected NetplayConsole doInBackground() throws IOException {
                Console machine;
                if (second != null) {
                    machine = openLink(first, second, true);
                } else if (first.type() == ConsoleType.N64) {
                    N64Console n64 = new N64Console(first, biosSettings.firmwareDirectoryFor(ConsoleType.N64), n64SaveType);
                    n64.port(1).setConnected(true);
                    n64.port(2).setConnected(true);
                    n64.port(1).setAccessory(n64Accessories[0]);
                    n64.port(2).setAccessory(n64Accessories[1]);
                    if (n64Battery != null) n64.restoreBatteryData(n64Battery);
                    machine = n64;
                } else if (first.type() == ConsoleType.GAMECUBE) {
                    GameCubeConsole gc = new GameCubeConsole(first, biosSettings.firmwareDirectoryFor(ConsoleType.GAMECUBE));
                    gc.port(1).setConnected(true);
                    gc.port(2).setConnected(true);
                    if (gcBattery != null) gc.restoreBatteryData(gcBattery);
                    machine = gc;
                } else {
                    machine = new NesConsole(first);
                }
                try {
                    var hello = NetplayProtocol.localHello(host, delay, NetplayConsole.game(machine));
                    return new NetplayConsole(machine, attempt.connect(address, port, hello));
                } catch (IOException | RuntimeException | Error e) {
                    machine.close();
                    throw e;
                }
            }

            @Override
            protected void done() {
                NetplayConsole joined = null;
                Throwable failure = null;
                boolean cancelled = attempt.cancelled();
                try {
                    joined = get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    failure = e;
                } catch (ExecutionException e) {
                    failure = e.getCause();
                } finally {
                    attempt.close();
                    pendingRoom = null;
                    setLoading(false);
                }
                if (!isDisplayable() || cancelled) {
                    if (joined != null) {
                        joined.close();
                    }
                    if (isDisplayable()) {
                        updateRoomControls();
                    }
                    return;
                }
                if (joined != null) {
                    offlineConsole = console;
                    offlinePaused = pause.isSelected();
                    console = joined;
                    pause.setSelected(false);
                }
                updateRoomControls();
                if (failure != null) {
                    JOptionPane.showMessageDialog(EmulatorWindow.this, UiText.text(failure.getLocalizedMessage()),
                            UiText.text("Não foi possível abrir a sala"), JOptionPane.ERROR_MESSAGE);
                }
            }
        }.execute();
    }

    private void leaveRoom() {
        if (pendingRoom != null) {
            pendingRoom.close();
            return;
        }
        if (console instanceof NetplayConsole online) {
            stopEmulation();
            if (offlineConsole instanceof ExperimentalConsole saved && online.batteryData() != null) {
                try {
                    saved.restoreBatteryData(online.batteryData());
                } catch (IllegalArgumentException e) {
                    backgroundWarning(e.getMessage());
                }
            }
            online.close();
            console = offlineConsole;
            offlineConsole = null;
            pause.setSelected(offlinePaused);
            updateRoomControls();
        }
    }

    private void updateRoomControls() {
        boolean online = console instanceof NetplayConsole;
        audioMenu.setOnline(online);
        audioMenu.setConsole(console);
        open.setEnabled(!online);
        biosMenu.setEnabled(!online && !(console instanceof LinkedConsole) && !(console instanceof LinkedNdsConsole));
        pause.setEnabled(!online);
        reset.setEnabled(!online);
        speedMenu.clearModes();
        speedMenu.setEnabled(!online);
        speedMenu.setRewindAvailable(console.supportsSnapshots());
        if (console instanceof NetplayConsole session && session.n64Input() != null) {
            controls.attachN64Pad(session.n64Input(), settings);
        } else {
            controls.attach(console.type(), console.input(), console.secondInput());
        }
        controls.setPaused(pause.isSelected());
        setGameActionsEnabled(true);
        display.showVideo(console.type(), console.video());
        restartEmulation();
        updateStatus();
    }

    private void configurePlayers() {
        if (console instanceof N64Console) {
            controls.assignN64();
            return;
        }
        if (console instanceof GameCubeConsole) {
            configureGameCubePlayers();
            return;
        }
        JComboBox<PadChoice> first = padChoices(true, controls.firstKey());
        JComboBox<PadChoice> second = padChoices(false, controls.secondKey());
        JPanel panel = new JPanel(new GridLayout(2, 2, 8, 4));
        panel.add(new JLabel("Jogador 1"));
        panel.add(first);
        panel.add(new JLabel("Jogador 2"));
        panel.add(second);
        UiText.translate(panel);
        while (JOptionPane.showConfirmDialog(this, panel, UiText.text("Atribuir controles"),
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION) {
            String firstKey = ((PadChoice) first.getSelectedItem()).key();
            String secondKey = ((PadChoice) second.getSelectedItem()).key();
            if (secondKey != null && !secondKey.isEmpty() && Objects.equals(firstKey, secondKey)) {
                JOptionPane.showMessageDialog(this, "Escolha um controle diferente para cada jogador.");
            } else {
                controls.assignPads(firstKey, secondKey);
                return;
            }
        }
    }

    private void configureGameCubePlayers() {
        JPanel panel = new JPanel(new GridLayout(4, 3, 8, 6));
        @SuppressWarnings("unchecked")
        JComboBox<PadChoice>[] choosers = new JComboBox[4];
        JCheckBox[] checks = new JCheckBox[4];
        for (int p = 1; p <= 4; p++) {
            panel.add(new JLabel("Jogador " + p));
            choosers[p - 1] = padChoices(p == 1, controls.gameCubePortKey(p));
            panel.add(choosers[p - 1]);
            checks[p - 1] = new JCheckBox("Conectado", p == 1 || controls.gameCubePortConnected(p));
            if (p == 1) checks[p - 1].setEnabled(false);
            panel.add(checks[p - 1]);
        }
        UiText.translate(panel);
        while (JOptionPane.showConfirmDialog(this, panel, UiText.text("Atribuir controles"),
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION) {
            String[] keys = new String[4];
            boolean[] connected = new boolean[4];
            Set<String> used = new HashSet<>();
            boolean duplicate = false;
            for (int i = 0; i < 4; i++) {
                keys[i] = ((PadChoice) choosers[i].getSelectedItem()).key();
                connected[i] = i == 0 || checks[i].isSelected();
                if (keys[i] != null && !keys[i].isEmpty() && !used.add(keys[i])) {
                    duplicate = true;
                    break;
                }
            }
            if (duplicate) {
                JOptionPane.showMessageDialog(this, UiText.text("Escolha um controle diferente para cada jogador."));
            } else {
                controls.assignGameCubePorts(keys, connected);
                return;
            }
        }
    }

    private JComboBox<PadChoice> padChoices(boolean automatic, String selected) {
        JComboBox<PadChoice> choices = new JComboBox<>();
        if (automatic) {
            choices.addItem(new PadChoice(null, "Teclado e controles sem atribuição"));
        }
        choices.addItem(new PadChoice("", "Teclado"));
        for (GamepadBackend.Gamepad pad : controls.gamepads()) {
            choices.addItem(new PadChoice(pad.device().key(), "Teclado e " + pad.describe()));
        }
        for (int i = 0; i < choices.getItemCount(); ++i) {
            if (Objects.equals(choices.getItemAt(i).key(), selected)) {
                choices.setSelectedIndex(i);
                return choices;
            }
        }
        PadChoice disconnected = new PadChoice(selected, "Teclado e controle desconectado");
        choices.addItem(disconnected);
        choices.setSelectedItem(disconnected);
        return choices;
    }

    private record PadChoice(String key, String label) {
        @Override
        public String toString() {
            return UiText.text(label);
        }
    }

    private void handleShortcut(ControlAction action) {
        switch (action) {
            case SAVE -> saveState.doClick(0);
            case LOAD -> loadState.doClick(0);
            case SCREENSHOT -> screenshot.doClick(0);
            case PAUSE -> pause.doClick(0);
            case FULLSCREEN -> fullscreen.doClick(0);
            case MENU -> toggleMenu();
            default -> { }
        }
    }

    private void toggleMenu() {
        var selection = MenuSelectionManager.defaultManager();
        if (selection.getSelectedPath().length == 0) {
            JMenuBar bar = getJMenuBar();
            JMenu menu = bar.getMenu(0);
            selection.setSelectedPath(new MenuElement[] {bar, menu, menu.getPopupMenu()});
        } else {
            selection.clearSelectedPath();
        }
    }

    private void quickState(boolean restore) {
        stopEmulation();
        controls.setRumble(false);
        try {
            if (restore) {
                console.restoreState(quickState);
                emulation.clearHistory();
                display.showVideo(console.type(), console.video());
            } else {
                quickState = console.captureState();
                loadState.setEnabled(true);
            }
        } catch (RuntimeException e) {
            showEmulationError(e);
        } finally {
            restartEmulation();
        }
    }

    private void togglePerfPanel(boolean visible) {
        settings.set("performance.panel", visible);
        perfPanel.setVisible(visible);
        if (visible) {
            refreshPerfPanel();
            perfPanelTimer.start();
        } else {
            perfPanelTimer.stop();
        }
        revalidate();
        repaint();
    }

    private void refreshPerfPanel() {
        if (!perfPanel.isVisible()) return;
        var snap = emulation.stageMetricsSnapshot();
        var summary = org.emu.core.FrameStageMetrics.summarize(snap);
        perfPanel.update(snap, summary);
    }

    private void markProblematicScene() {
        if (console == null || !console.supportsSnapshots()) {
            JOptionPane.showMessageDialog(this,
                    UiText.text("O console atual não suporta save state para marcar cena problemática."),
                    UiText.text("Marcar cena problemática"), JOptionPane.WARNING_MESSAGE);
            return;
        }
        stopEmulation();
        controls.setRumble(false);
        try {
            var last10s = emulation.stageMetricsSnapshot();
            byte[] stateBytes = console.captureState();
            String description = JOptionPane.showInputDialog(this,
                    UiText.text("Descrição curta da cena (ex.: Cutscene inicial da mansão / Mapa Hyrule Field):"),
                    UiText.text("Marcar cena problemática"),
                    JOptionPane.QUESTION_MESSAGE);
            if (description == null) {
                return;
            }
            Path savedDir = sceneStore.save(
                    console.rom(),
                    console.frameRate(),
                    OpenGlBackendFactory.activeBackendLabel(console),
                    description,
                    stateBytes,
                    last10s
            );
            var summary = org.emu.core.FrameStageMetrics.summarize(last10s);
            String msg = "Cena problemática salva em:\n" + savedDir.toAbsolutePath() + "\n\n"
                    + summary.culprit().headline() + "\n"
                    + "Diagnóstico: " + summary.culprit().recommendation() + "\n\n"
                    + "Para reproduzir no benchmark sem interface:\n"
                    + "java -jar ui/target/ui-1.0.0-jar-with-dependencies.jar --benchmark-scene \""
                    + savedDir.toAbsolutePath() + "\" --frames 300";
            JOptionPane.showMessageDialog(this, msg, UiText.text("Cena problemática salva"),
                    JOptionPane.INFORMATION_MESSAGE);
        } catch (IOException | RuntimeException e) {
            JOptionPane.showMessageDialog(this,
                    UiText.text("Não foi possível salvar a cena problemática: ") + e.getMessage(),
                    UiText.text("Marcar cena problemática"), JOptionPane.ERROR_MESSAGE);
        } finally {
            restartEmulation();
        }
    }

    private void registerGame(RomImage rom) {
        try {
            library.opened(rom);
            updateRecent();
        } catch (IOException e) {
            backgroundWarning(e.getMessage());
        }
    }

    private void prepareLocalGame(boolean restoreAutomatic) {
        registerGame(console.rom());
        if (!console.supportsSnapshots() && !(console instanceof ExperimentalConsole)) return;
        if (console.supportsSnapshots() && restoreAutomatic && settings.flag("auto.state", false) && gameFiles.exists(console.rom(), 0)) {
            try {
                console.restoreState(gameFiles.load(console.rom(), 0).data());
            } catch (IOException | RuntimeException e) {
                console.reset();
                backgroundWarning(e.getMessage());
            }
        }
        try {
            List<String> codes = activeCodes(readCheats(gameFiles.cheats(console.rom())));
            if (!codes.isEmpty()) {
                applyCheats(codes);
            }
        } catch (IOException | RuntimeException e) {
            backgroundWarning(e.getMessage());
        }
    }

    private void showSavedStates() {
        StateDialog.Selection selection = StateDialog.choose(this, gameFiles, console.rom());
        if (selection == null) {
            return;
        }
        try {
            if (selection.restore()) {
                byte[] state = gameFiles.load(console.rom(), selection.slot()).data();
                stopEmulation();
                try {
                    console.restoreState(state);
                    emulation.clearHistory();
                    display.showVideo(console.type(), console.video());
                } finally {
                    restartEmulation();
                }
            } else {
                savePersistentState(selection.slot());
            }
        } catch (IOException | RuntimeException e) {
            JOptionPane.showMessageDialog(this, UiText.text(e.getMessage()), UiText.text("Estados salvos"),
                    JOptionPane.ERROR_MESSAGE);
        }
    }

    private void saveAutomatically() {
        if (console instanceof ExperimentalConsole cartridge && previousBattery != null) {
            byte[] data;
            synchronized (emulation) { data = cartridge.batteryData(); }
            if (data.length > 0 && !java.util.Arrays.equals(previousBattery, data)) {
                try {
                    cartridge.store(data);
                    previousBattery = data;
                    batterySaveErrorShown = false;
                } catch (IOException e) {
                    String system = switch (cartridge.type()) {
                        case N64 -> "N64";
                        case GAMECUBE -> "GameCube";
                        case N3DS -> "3DS";
                        case NDS -> "DS";
                        default -> cartridge.type().name();
                    };
                    backgroundWarning("Falha ao salvar o cartucho do " + system + ": " + e.getMessage());
                    if (!batterySaveErrorShown) {
                        batterySaveErrorShown = true;
                        JOptionPane.showMessageDialog(this, e.getMessage(),
                                "Falha ao salvar o cartucho do " + system,
                                JOptionPane.ERROR_MESSAGE);
                    }
                }
            }
            if (console instanceof GameCubeConsole gc && gc.memoryCardB().isDirty()) {
                byte[] slotB;
                synchronized (emulation) { slotB = gc.memoryCardB().snapshot(); }
                try {
                    gc.storeAuxiliary(".slotb.raw", slotB);
                } catch (IOException e) {
                    backgroundWarning("Falha ao salvar Memory Card Slot B do GameCube: " + e.getMessage());
                }
            }
        } else if (console instanceof LinkedNdsConsole linkedDs && previousBattery != null) {
            byte[] data;
            synchronized (emulation) { data = linkedDs.firstBatteryData(); }
            if (data.length > 0 && !java.util.Arrays.equals(previousBattery, data)) {
                try {
                    linkedDs.storeFirstBattery(data);
                    previousBattery = data;
                    batterySaveErrorShown = false;
                } catch (IOException e) {
                    backgroundWarning("Falha ao salvar o cartucho do DS: " + e.getMessage());
                }
            }
        }
        if (settings.flag("auto.state", false) && console != null && console.supportsSnapshots()) {
            try {
                savePersistentState(0);
            } catch (IOException | RuntimeException e) {
                backgroundWarning(e.getMessage());
            }
        }
    }

    private void savePersistentState(int slot) throws IOException {
        byte[] data;
        BufferedImage original;
        synchronized (emulation) {
            data = console.captureState();
            var video = console.video();
            original = new BufferedImage(video.width(), video.height(), BufferedImage.TYPE_INT_ARGB);
            video.copyArgbTo(((java.awt.image.DataBufferInt) original.getRaster().getDataBuffer()).getData());
        }
        int width = GameFiles.THUMBNAIL_WIDTH;
        int height = GameFiles.THUMBNAIL_HEIGHT;
        var thumbnail = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var graphics = thumbnail.createGraphics();
        try {
            double factor = Math.min((double) width / original.getWidth(), (double) height / original.getHeight());
            int scaledWidth = (int) (original.getWidth() * factor);
            int scaledHeight = (int) (original.getHeight() * factor);
            graphics.drawImage(original, (width - scaledWidth) / 2, (height - scaledHeight) / 2,
                    scaledWidth, scaledHeight, null);
        } finally {
            graphics.dispose();
        }
        gameFiles.save(console.rom(), slot, thumbnail.getRGB(0, 0, width, height, null, 0, width), data);
    }

    static String readCheats(Path path) throws IOException {
        if (!Files.exists(path)) {
            return "";
        }
        if (Files.size(path) > 64 * 1024) {
            throw new IOException("A lista de códigos excede 64 KiB.");
        }
        return Files.readString(path);
    }

    static List<String> activeCodes(String text) {
        if (text.length() > 32_000) {
            throw new IllegalArgumentException("A lista de códigos é muito longa.");
        }
        return text.lines().map(String::strip).filter(line -> !line.isEmpty() && !line.startsWith("#")).toList();
    }

    private void applyCheats(List<String> codes) {
        if (console instanceof ExperimentalConsole) emulation.cartridgeCheats(console.type(), codes);
        else console.setCheats(codes);
    }

    private void editCheats() {
        try {
            String previous = readCheats(gameFiles.cheats(console.rom()));
            JTextArea codes = new JTextArea(previous, 12, 44);
            JPanel panel = new JPanel(new BorderLayout(0, 6));
            String format = switch (console.type()) {
                case NES -> "Game Genie (6 / 8)";
                case GBA -> "GameShark · CodeBreaker";
                case GBC -> "GameShark · CodeBreaker (XXXXXX-XX)";
                case NDS -> "Action Replay (XXXXXXXX XXXXXXXX)";
                case N64 -> "GameShark (XXXXXXXX XXXX)";
                case GAMECUBE -> "Gecko / Action Replay (experimental)";
                case N3DS -> "Gateway / CTRPF (experimental)";
            };
            panel.add(new JLabel(format), BorderLayout.NORTH);
            panel.add(new JScrollPane(codes), BorderLayout.CENTER);
            panel.add(new JLabel(UiText.text("Use um código por linha. Linhas iniciadas por # ficam desativadas.")),
                    BorderLayout.SOUTH);
            while (JOptionPane.showConfirmDialog(this, panel, UiText.text("Lista de códigos deste jogo"),
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION) {
                String updated = codes.getText();
                try {
                    List<String> active = activeCodes(updated);
                    synchronized (emulation) {
                        applyCheats(active);
                        try {
                            DesktopFiles.replace(gameFiles.cheats(console.rom()), output ->
                                    output.write(updated.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                        } catch (IOException e) {
                            applyCheats(activeCodes(previous));
                            throw e;
                        }
                        emulation.clearHistory();
                        quickState = null;
                        loadState.setEnabled(false);
                    }
                    return;
                } catch (IOException | RuntimeException e) {
                    JOptionPane.showMessageDialog(this, UiText.text(e.getMessage()), UiText.text("Trapaças"),
                            JOptionPane.ERROR_MESSAGE);
                }
            }
        } catch (IOException e) {
            backgroundWarning(e.getMessage());
        }
    }

    private void startRecording(MediaCapture.Kind kind) {
        JFileChooser target = new JFileChooser();
        target.setDialogTitle(UiText.text(kind == MediaCapture.Kind.VIDEO ? "Gravar vídeo…" : "Gravar áudio…"));
        target.setFileFilter(new FileNameExtensionFilter(kind.extension.toUpperCase(Locale.ROOT), kind.extension));
        if (target.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        Path path = target.getSelectedFile().toPath();
        String extension = "." + kind.extension;
        if (!path.toString().toLowerCase(Locale.ROOT).endsWith(extension)) {
            path = path.resolveSibling(path.getFileName() + extension);
        }
        boolean overwrite = Files.exists(path);
        if (overwrite && JOptionPane.showConfirmDialog(this, UiText.text("O arquivo já existe. Substituir?"),
                UiText.text("Gravação"), JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) {
            return;
        }
        try {
            var capture = new MediaCapture(kind, path, overwrite, console, message -> {
                recording = false;
                emulation.finishRecording();
                stopRecording.setEnabled(false);
                setGameActionsEnabled(console != null && pendingRoom == null
                        && (open.isEnabled() || console instanceof NetplayConsole));
                if (message != null && isDisplayable()) {
                    JOptionPane.showMessageDialog(this, UiText.text(message), UiText.text("Gravação"),
                            JOptionPane.WARNING_MESSAGE);
                }
            });
            recording = true;
            emulation.record(capture);
            recordVideo.setEnabled(false);
            recordAudio.setEnabled(false);
            stopRecording.setEnabled(true);
        } catch (IOException e) {
            JOptionPane.showMessageDialog(this, e.getMessage(), UiText.text("Não foi possível iniciar a gravação"),
                    JOptionPane.ERROR_MESSAGE);
        }
    }

    private void finishRecording() {
        emulation.finishRecording();
        stopRecording.setEnabled(false);
    }

    private void saveScreenshot() {
        saveScreenshot(this, display);
    }

    static void saveScreenshot(java.awt.Component owner, DisplayPanel display) {
        var frame = display.copyFrame();
        JFileChooser png = new JFileChooser();
        png.setDialogTitle(UiText.text("Salvar captura de tela"));
        png.setFileFilter(new FileNameExtensionFilter("Imagem PNG", "png"));
        if (png.showSaveDialog(owner) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        Path path = png.getSelectedFile().toPath();
        if (!path.toString().toLowerCase(Locale.ROOT).endsWith(".png")) {
            path = path.resolveSibling(path.getFileName() + ".png");
        }
        boolean overwrite = Files.exists(path);
        if (overwrite && JOptionPane.showConfirmDialog(owner, "Substituir " + path.getFileName() + "?",
                "Salvar captura de tela", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) {
            return;
        }
        try {
            Path temporary = Files.createTempFile(path.toAbsolutePath().getParent(), "touemu-", ".png");
            try {
                if (!ImageIO.write(frame, "png", temporary.toFile())) {
                    throw new IOException("Gravador de PNG indisponível.");
                }
                if (overwrite) {
                    Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Files.move(temporary, path);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            JOptionPane.showMessageDialog(owner, e.getMessage(), "Não foi possível salvar a captura",
                    JOptionPane.ERROR_MESSAGE);
        }
    }

    private void changeFullscreen() {
        display.setFullscreen(fullscreen.isSelected());
        if (fullscreen.isSelected()) {
            fullscreenDevice = getGraphicsConfiguration().getDevice();
            fullscreenDevice.setFullScreenWindow(this);
        } else if (fullscreenDevice != null) {
            fullscreenDevice.setFullScreenWindow(null);
            fullscreenDevice = null;
            fitWindow();
        }
    }

    private void restartEmulation() {
        stopEmulation();
        fps.setText("— FPS");
        if (console != null) {
            if (!(console instanceof NetplayConsole)) {
                audioMenu.apply(console);
            }
            if (!pause.isSelected() && console.frameRate() > 0) {
                audioMenu.outputError(null);
                emulation.start(console);
                playingId = GameFiles.identifier(console.rom());
                playingSince = System.nanoTime();
            }
        }
    }

    private void changeSampleRate() {
        if (console != null && open.isEnabled()) {
            finishRecording();
            restartEmulation();
        }
    }

    private void changeAudioTrack(Audio.Track track, boolean enabled) {
        if (console != null) {
            emulation.setTrackEnabled(console, track, enabled);
        }
    }

    private void changeSpeed(EmulationSpeed speed, boolean fastAudio, int rewindMiB) {
        emulation.configure(console instanceof NetplayConsole ? EmulationSpeed.NORMAL : speed, fastAudio, rewindMiB);
        if (console != null && pendingRoom == null) {
            updateSessionStatus();
        }
    }

    private void presentFrame(EmulationLoop.FrameSnapshot snapshot) {
        if (isDisplayable()) {
            controls.setRumble(speedMenu.mode() != EmulationSpeed.REWIND && snapshot.rumbleActive());
            display.showPixels(snapshot.type(), snapshot.width(), snapshot.height(), snapshot.pixels());
            int framesPerSecond = snapshot.fps();
            int speedPct = snapshot.speedPercent();
            double mips = snapshot.effectiveMips();
            String measured;
            if (framesPerSecond <= 0 && speedPct <= 0) {
                measured = "— FPS";
            } else if (mips > 0.05) {
                if (settings.flag("performance.detailedMetrics", false)) {
                    EmulationLoop.FrameStats stats = emulation.lastStats();
                    measured = String.format(Locale.ROOT, "%d FPS · %d%% · %.1f MIPS · %.1f ms",
                            framesPerSecond, speedPct, mips, stats.frameTimeMs());
                } else {
                    measured = String.format(Locale.ROOT, "%d FPS · %d%% · %.1f MIPS",
                            framesPerSecond, speedPct, mips);
                }
            } else if (settings.flag("performance.detailedMetrics", false)) {
                EmulationLoop.FrameStats stats = emulation.lastStats();
                measured = String.format(Locale.ROOT, "%d FPS · %d%% · %.1f ms",
                        framesPerSecond, stats.emulationPercent(), stats.frameTimeMs());
            } else {
                measured = speedPct > 0
                        ? String.format(Locale.ROOT, "%d FPS · %d%%", framesPerSecond, speedPct)
                        : (framesPerSecond + " FPS");
            }
            if (!measured.equals(fps.getText())) {
                fps.setText(measured);
                String clkTip = (console != null && console.supportsEmulatedCpuClockOverride()
                        && console.emulatedCpuClockPercent() < ConsoleClock.DEFAULT_CLOCK_PERCENT)
                        ? (" | Relógio da CPU emulada: " + console.emulatedCpuClockPercent() + "% (opcional)")
                        : "";
                fps.setToolTipText((mips > 0.05
                        ? String.format(Locale.ROOT,
                        "Apresentação: %d FPS | Velocidade da emulação: %d%% do console real | CPU: %.2f MIPS efetivos",
                        framesPerSecond, speedPct, mips)
                        : String.format(Locale.ROOT,
                        "Apresentação: %d FPS | Velocidade da emulação: %d%% do console real",
                        framesPerSecond, speedPct)) + clkTip);
            }
            if (speedPct != lastDisplayedSpeedPercent) {
                lastDisplayedSpeedPercent = speedPct;
                updateSessionStatus();
            }
            boolean eligibleForSlowSuggest = console != null
                    && console.supportsEmulatedCpuClockOverride()
                    && console.emulatedCpuClockPercent() >= ConsoleClock.DEFAULT_CLOCK_PERCENT
                    && !pause.isSelected()
                    && speedMenu.mode() == EmulationSpeed.NORMAL;
            if (slowSpeedAdvisor.observe(speedPct, System.nanoTime(), eligibleForSlowSuggest)) {
                showSlowSpeedSuggestion(speedPct);
            }
            checkQualityAutoDowngrade(framesPerSecond);
        }
    }

    private GraphicsQuality.Policy qualityPolicyFor(ConsoleType type) {
        return GraphicsQuality.policyFor(type, qualityPolicyOverrides);
    }

    private void refreshQualityMenu() {
        if (console == null) {
            qualityMenu.setEnabled(false);
            qualityMenu.setToolTipText(UiText.text(
                    "Abra uma ROM para configurar (disponível em GBA, GBC e NES; DS, N64, GameCube e 3DS seguem em desenvolvimento)."));
            activeQuality = null;
            display.setQuality(null);
            return;
        }
        GraphicsQuality.Policy policy = qualityPolicyFor(console.type());
        if (!policy.enabled()) {
            qualityMenu.setEnabled(false);
            qualityMenu.setToolTipText(policy.disabledReason());
            activeQuality = GraphicsQuality.forPreset(GraphicsQuality.Preset.ORIGINAL, console.type(), false);
            display.setQuality(activeQuality);
            qualityPresetItems[0].setSelected(true);
            return;
        }
        qualityMenu.setEnabled(true);
        qualityMenu.setToolTipText(GraphicsQuality.PERFORMANCE_WARNING);
        if (activeQuality != null) {
            qualityPresetItems[activeQuality.preset().ordinal()].setSelected(true);
        }
    }

    private void applySavedQualityForActiveConsole() {
        qualityGovernor.reset();
        lastQualityCheckSecond = 0;
        if (console == null) {
            refreshQualityMenu();
            return;
        }
        ConsoleType type = console.type();
        GraphicsQuality.Policy policy = qualityPolicyFor(type);
        if (!policy.enabled()) {
            activeQuality = GraphicsQuality.forPreset(GraphicsQuality.Preset.ORIGINAL, type, false);
            display.setQuality(activeQuality);
            refreshQualityMenu();
            return;
        }
        String gameKey = playingId == null ? "" : GraphicsQuality.gameSettingKey(playingId);
        String encoded = gameKey.isEmpty() ? "" : settings.text(gameKey, "");
        if (encoded.isEmpty()) {
            encoded = settings.text(GraphicsQuality.consoleSettingKey(type), "");
        }
        GraphicsQuality.Settings resolved = GraphicsQuality.Settings.parse(encoded, type, false);
        applyActiveQuality(resolved);
        refreshQualityMenu();
    }

    private void selectQualityPreset(GraphicsQuality.Preset preset) {
        if (console == null) return;
        ConsoleType type = console.type();
        if (!qualityPolicyFor(type).enabled()) return;
        boolean keepAuto = activeQuality == null || activeQuality.autoDowngrade();
        GraphicsQuality.Settings chosen = GraphicsQuality.forPreset(preset, type, false).withAutoDowngrade(keepAuto);
        if (playingId != null && !settings.text(GraphicsQuality.gameSettingKey(playingId), "").isEmpty()) {
            settings.set(GraphicsQuality.gameSettingKey(playingId), chosen.serialize());
        } else {
            settings.set(GraphicsQuality.consoleSettingKey(type), chosen.serialize());
        }
        qualityGovernor.reset();
        applyActiveQuality(chosen);
        refreshQualityMenu();
        fitWindow();
    }

    private void openQualityDialog() {
        if (console == null) return;
        ConsoleType type = console.type();
        GraphicsQuality.Policy policy = qualityPolicyFor(type);
        if (!policy.enabled()) return;
        boolean hasGameOverride = playingId != null && !settings.text(GraphicsQuality.gameSettingKey(playingId), "").isEmpty();
        GraphicsQuality.Settings initial = activeQuality != null
                ? activeQuality
                : GraphicsQuality.forPreset(GraphicsQuality.Preset.ORIGINAL, type, false);
        String gameName = console.rom() == null ? null : console.rom().fileName();
        QualityDialog.Result result = QualityDialog.show(this, type, policy, gameName, initial, hasGameOverride);
        if (result == null) return;
        if (result.clearGameOverride() && playingId != null) {
            settings.remove(GraphicsQuality.gameSettingKey(playingId));
            applySavedQualityForActiveConsole();
            fitWindow();
            return;
        }
        if (result.perGame() && playingId != null) {
            settings.set(GraphicsQuality.gameSettingKey(playingId), result.settings().serialize());
        } else {
            settings.set(GraphicsQuality.consoleSettingKey(type), result.settings().serialize());
        }
        qualityGovernor.reset();
        applyActiveQuality(result.settings());
        refreshQualityMenu();
        fitWindow();
    }

    private void applyActiveQuality(GraphicsQuality.Settings next) {
        activeQuality = next;
        display.setQuality(next);
        if (console instanceof NdsConsole ds && qualityPolicyFor(ConsoleType.NDS).enabled()) {
            boolean perfMode = settings.flag("performance.mode", false);
            int scale = perfMode ? 1 : next.internalScale3d();
            synchronized (emulation) {
                ds.setGraphicsQuality(scale, next.textureFiltering3d(), !perfMode && next.antiAliasing3d());
            }
        } else if (console instanceof N64Console n64 && qualityPolicyFor(ConsoleType.N64).enabled()) {
            boolean perfMode = settings.flag("performance.mode", false);
            int scale = perfMode ? 1 : next.internalScale3d();
            boolean wideActive = next.widescreenN64() || settings.flag("n64.wide", false);
            synchronized (emulation) {
                n64.setGraphicsQuality(scale, next.textureFiltering3d(), !perfMode && next.antiAliasing3d(),
                        wideActive);
            }
            if (n64WideItem != null) {
                n64WideItem.setSelected(wideActive);
            }
            display.setN64Widescreen(wideActive);
        } else if (console instanceof GameCubeConsole gc && qualityPolicyFor(ConsoleType.GAMECUBE).enabled()) {
            boolean perfMode = settings.flag("performance.mode", false);
            int scale = perfMode ? 1 : next.internalScale3d();
            synchronized (emulation) {
                gc.setGraphicsQuality(scale, next.textureFiltering3d(), !perfMode && next.antiAliasing3d());
            }
        } else if (console instanceof N3dsConsole n3ds && qualityPolicyFor(ConsoleType.N3DS).enabled()) {
            boolean perfMode = settings.flag("performance.mode", false);
            int scale = perfMode ? 1 : next.internalScale3d();
            synchronized (emulation) {
                n3ds.setGraphicsQuality(scale, next.textureFiltering3d(), !perfMode && next.antiAliasing3d());
            }
        }
    }

    private void checkQualityAutoDowngrade(int measuredFps) {
        if (console == null || activeQuality == null || speedMenu.mode() != EmulationSpeed.NORMAL
                || pause.isSelected() || !qualityPolicyFor(console.type()).enabled()) {
            return;
        }
        long sec = System.nanoTime() / 1_000_000_000L;
        if (sec == lastQualityCheckSecond) return;
        lastQualityCheckSecond = sec;
        if (qualityGovernor.recordSecond(measuredFps, console.frameRate(), activeQuality)) {
            GraphicsQuality.Settings lowered = activeQuality.downgrade(console.type(), false);
            applyActiveQuality(lowered);
            refreshQualityMenu();
            showBootNotice("Qualidade reduzida automaticamente para " + lowered.preset().label()
                    + " devido à queda de FPS.", null, true, false);
        }
    }

    private void showAudioError(String message) {
        if (isDisplayable()) {
            audioMenu.outputError(message);
        }
    }

    private void showEmulationError(RuntimeException error) {
        if (isDisplayable()) {
            stopEmulation();
            finishRecording();
            if (console instanceof NetplayConsole online) {
                online.disconnect();
            }
            pause.setSelected(true);
            controls.setPaused(true);
            fps.setText("— FPS");
            updateStatus();
            JOptionPane.showMessageDialog(this, UiText.text(error.getLocalizedMessage()),
                    UiText.text("Falha na emulação"), JOptionPane.ERROR_MESSAGE);
        }
    }

    private void updateStatus() {
        refreshControlHints();
        if (console == null) {
            status.setText(UiText.text("Nenhuma ROM aberta"));
            status.setToolTipText(null);
            romNameScroll.setVisible(false);
            showBootNotice("", null, false, false);
            return;
        }

        RomImage rom = console.rom();
        updateSessionStatus();
        NetplayConsole online = console instanceof NetplayConsole netplay ? netplay : null;
        status.setToolTipText(online != null ? online.roomDetails() : rom.zipEntry()
                .map(entry -> rom.path() + " → " + entry)
                .orElseGet(() -> rom.path().toString()));
        RomImage second = console instanceof LinkedConsole linked ? linked.secondRom()
                : console instanceof LinkedNdsConsole linkedDs ? linkedDs.secondRom()
                : online == null ? null : online.secondRom();
        String title = second == null ? rom.fileName() : rom.fileName() + "  ↔  " + second.fileName();
        romName.setText(title);
        romName.setToolTipText(title);
        romName.setCaretPosition(0);
        romNameScroll.setVisible(true);

        if (online != null) {
            String description = UiText.text(online.roomDetails());
            if (second != null) {
                description += " · boot direto e relógio do cartucho fixo";
            }
            showBootNotice(description, description, false, false);
            return;
        }

        if (console instanceof LinkedNdsConsole linkedDs) {
            boolean missing = linkedDs.bios7().status() != BootRom.Status.LOADED
                    || linkedDs.bootRom().status() != BootRom.Status.LOADED
                    || linkedDs.firmware().status() != BootRom.Status.LOADED;
            String info = missing
                    ? UiText.text("Faltam arquivos de BIOS/firmware do Nintendo DS.") + " · " + linkedDs.wirelessSummary()
                    : linkedDs.wirelessSummary();
            showBootNotice(info, info, missing, missing);
            return;
        }

        if (console instanceof NdsConsole ds) {
            boolean missing = ds.bios7().status() != BootRom.Status.LOADED
                    || ds.bootRom().status() != BootRom.Status.LOADED || ds.firmware().status() != BootRom.Status.LOADED;
            showBootNotice(missing ? UiText.text("Faltam arquivos de BIOS/firmware do Nintendo DS.") : "",
                    null, true, missing);
            return;
        }
        if (console instanceof N64Console n64) {
            boolean invalid = n64.bootRom().status() == BootRom.Status.INVALID_SIZE;
            showBootNotice(invalid ? UiText.text("PIF inválida. O N64 usará a inicialização interna.") : "",
                    n64.firmwareSummary(), true, invalid);
            return;
        }
        if (console instanceof GameCubeConsole || console instanceof N3dsConsole) {
            BiosAssistantDialog.ConsoleBiosCheck check = BiosAssistantDialog.inspectConsole(biosSettings, console.type());
            showBootNotice(check.needsAttention() ? UiText.text(check.plainWarning()) : "",
                    check.needsAttention() ? check.plainWarning() : null, true, check.needsAttention());
            return;
        }
        BootRom boot = console.bootRom();
        boolean isWarning = boot.status() == BootRom.Status.MISSING
                || boot.status() == BootRom.Status.INVALID_SIZE
                || boot.status() == BootRom.Status.INVALID_ARCHIVE
                || boot.status() == BootRom.Status.INVALID_CONTENT;
        String bootMessage = UiText.text(switch (boot.status()) {
            case LOADED, NOT_REQUIRED -> "";
            case MISSING -> "BIOS não encontrada em " + boot.path().orElseThrow() + ": usando inicialização direta";
            case INVALID_SIZE -> "BIOS inválida (tamanho " + boot.actualBytes() + ", esperado "
                    + boot.expectedBytes() + ")";
            case INVALID_ARCHIVE -> "ZIP de BIOS inválido em " + boot.path().orElseThrow() + ": usando inicialização direta";
            case INVALID_CONTENT -> "BIOS inválida em " + boot.path().orElseThrow() + ": usando inicialização direta";
        });
        showBootNotice(bootMessage, bootMessage.isEmpty() ? null : bootMessage, isWarning, isWarning);
    }

    // Keep both DS screens and the hinge in the visible area, even on a short desktop.
    private final class GameViewport extends JPanel implements javax.swing.Scrollable {
        GameViewport() { super(new GridBagLayout()); }

        @Override public Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }
        @Override public int getScrollableUnitIncrement(Rectangle area, int axis, int direction) { return 24; }
        @Override public int getScrollableBlockIncrement(Rectangle area, int axis, int direction) {
            return axis == javax.swing.SwingConstants.VERTICAL ? area.height : area.width;
        }
        @Override public boolean getScrollableTracksViewportWidth() {
            return console != null || (getParent() != null && getParent().getWidth() >= getPreferredSize().width);
        }
        @Override public boolean getScrollableTracksViewportHeight() {
            return console != null || (getParent() != null && getParent().getHeight() >= getPreferredSize().height);
        }
    }

    private void updateSessionStatus() {
        pause.setText(UiText.text(console instanceof ExperimentalConsole && pause.isSelected() ? "Executar" : "Pausar"));
        String platform = switch (console.type()) {
            case GBA -> "Game Boy Advance";
            case GBC -> "Game Boy / Game Boy Color";
            case NES -> "NES";
            case NDS -> "Nintendo DS";
            case N64 -> "Nintendo 64";
            case GAMECUBE -> "Nintendo GameCube";
            case N3DS -> "Nintendo 3DS";
        };
        if (console instanceof NetplayConsole online) {
            status.setText(UiText.text(pause.isSelected() ? "Netplay interrompido · " + platform
                    : online.roomStatus() + " · " + platform));
            return;
        }
        EmulationSpeed mode = speedMenu.mode();
        String state = pause.isSelected() ? "Pausado" : switch (mode) {
            case NORMAL -> console instanceof ExperimentalConsole ? "Em execução" : "ROM carregada";
            case REWIND -> "Rebobinando";
            case UNLIMITED -> "Avanço sem limite";
            default -> "Velocidade " + mode.label();
        };
        String speedSuffix = (!pause.isSelected() && lastDisplayedSpeedPercent > 0)
                ? (" · " + lastDisplayedSpeedPercent + "%") : "";
        String clockSuffix = EmulatedCpuClockConfig.formatStatusSuffix(console);
        status.setText(UiText.text(state) + " · " + platform + speedSuffix + clockSuffix);
    }
}
