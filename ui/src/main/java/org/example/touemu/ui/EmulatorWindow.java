package org.example.touemu.ui;

import org.example.touemu.core.Audio;
import org.example.touemu.core.BootRom;
import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.ExperimentalConsole;
import org.example.touemu.core.LinkedConsole;
import org.example.touemu.core.MgbaConsole;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gba.GbaConsole;
import org.example.touemu.gbc.GbcConsole;
import org.example.touemu.n64.N64Console;
import org.example.touemu.n64.N64Controller;
import org.example.touemu.nds.NdsConsole;
import org.example.touemu.nes.NesConsole;

import javax.imageio.ImageIO;
import javax.swing.BorderFactory;
import javax.swing.ButtonGroup;
import javax.swing.DefaultListCellRenderer;
import javax.swing.ImageIcon;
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
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.example.touemu.ui.RetroTheme.Role.*;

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
    private final JCheckBoxMenuItem n64Developer = new JCheckBoxMenuItem("Modo desenvolvedor do N64");
    private byte[] previousBattery;
    private final JPanel viewport = new GameViewport();
    private final JPanel footer = new JPanel(new BorderLayout(0, 4));
    private final JLabel status = new JLabel();
    private final JLabel fps = new JLabel("— FPS");
    private final JTextArea romName = new JTextArea(2, 1);
    private final JScrollPane romNameScroll = new JScrollPane(romName,
            ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
    private final JTextArea bootStatus = new JTextArea(3, 1);
    private final JMenuItem open = new JMenuItem("Abrir ROM…");
    private final JMenu recent = new JMenu("Recentes");
    private final JMenuItem libraryMenu = new JMenuItem("Biblioteca…");
    private final JMenu biosMenu = new JMenu("BIOS");
    private final JCheckBoxMenuItem pause = new JCheckBoxMenuItem("Pausar");
    private final JMenuItem reset = new JMenuItem("Resetar");
    private final JMenuItem saveState = new JMenuItem("Salvar estado rápido");
    private final JMenuItem loadState = new JMenuItem("Carregar estado rápido");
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
    private final SpeedMenu speedMenu = new SpeedMenu(this::changeSpeed, settings);
    private RetroTheme theme = RetroTheme.DEFAULT;
    private ConsoleType welcomeConsole;
    private Console console;
    private Console offlineConsole;
    private boolean offlinePaused;
    private NetplayTransport.Attempt pendingRoom;
    private byte[] quickState;
    private GraphicsDevice fullscreenDevice;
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
        display.setIntegerScale(settings.flag("display.integer", true));
        display.setPalette(settings.option("display.palette", DisplayPanel.Palette.ORIGINAL));

        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setResizable(true);
        setJMenuBar(createMenu());
        UiText.translate(getJMenuBar());
        UiText.translate(display);
        updateRecent();

        GridBagConstraints position = new GridBagConstraints();
        position.insets = new Insets(18, 24, 18, 24);
        position.weightx = 1;
        position.weighty = 1;
        position.fill = GridBagConstraints.BOTH;
        viewport.add(display, position);
        JScrollPane scroll = new JScrollPane(viewport);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.getVerticalScrollBar().setUnitIncrement(24);
        scroll.getHorizontalScrollBar().setUnitIncrement(24);
        add(scroll, BorderLayout.CENTER);
        add(createFooter(), BorderLayout.SOUTH);
        applyTheme();

        chooser.setDialogTitle(UiText.text("Abrir ROM"));
        var extensions = RomLoader.extensions();
        chooser.setFileFilter(new FileNameExtensionFilter("ROMs (" + String.join(", ", extensions) + ")",
                extensions.stream().map(ext -> ext.substring(1)).toArray(String[]::new)));
        pause.setEnabled(false);
        reset.setEnabled(false);
        setGameActionsEnabled(false);
        updateStatus();

        fitWindow();
        setLocationRelativeTo(null);
        Path inputSettings = Path.of(System.getProperty("user.home"), ".emulador", "controles.properties");
        Path mappingOverrides = DesktopFiles.directory().resolve("controles-sdl.txt");
        controls = new InputController(this, inputSettings, new GamepadBackend(mappingOverrides), speedMenu::updateShortcuts,
                this::handleShortcut);
        emulation.setBeforeFrame(controls::deliverBeforeFrame);
        applyPerformanceSettings();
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
                stopEmulation();
                saveAutomatically();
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
        fps.setOpaque(true);
        fps.setToolTipText("Quadros emulados por segundo");
        sessionLine.add(status, BorderLayout.CENTER);
        sessionLine.add(fps, BorderLayout.EAST);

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
        footer.add(sessionLine, BorderLayout.NORTH);
        footer.add(romNameScroll, BorderLayout.CENTER);
        footer.add(bootStatus, BorderLayout.SOUTH);
        return footer;
    }

    private void applyTheme() {
        ConsoleType active = console == null ? null : console.type();
        theme = themes.selected(active == null ? welcomeConsole : active, settings, this::backgroundWarning)
                .appearance(active);
        theme.applyMenus(getJMenuBar());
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
        fps.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(theme.color(LINE)),
                BorderFactory.createEmptyBorder(2, 8, 2, 8)));
        romName.setFont(theme.font(16));
        romName.setForeground(theme.text(INK, PANEL));
        bootStatus.setFont(theme.font(16));
        bootStatus.setForeground(theme.text(MUTED, PANEL));
        bootStatus.setPreferredSize(null);
        bootStatus.setPreferredSize(bootStatus.getPreferredSize());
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

        JMenu multiplayer = new JMenu("Multiplayer local");
        assignPlayers.addActionListener(event -> configurePlayers());
        connectLink.addActionListener(event -> chooseLinkRom());
        disconnectLink.addActionListener(event -> loadConsole(console.rom().path(), console.rom(), null, null));
        multiplayer.add(assignPlayers);
        multiplayer.add(connectLink);
        multiplayer.add(disconnectLink);
        emulationMenu.add(multiplayer);

        JMenu online = new JMenu("Netplay experimental");
        online.setToolTipText("Abra um NES ou prepare os dois cartuchos do cabo link local.");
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
        dsScreens.add(optionMenu("Disposição", "nds.layout", NdsConsole.Layout.VERTICAL,
                new String[]{"Vertical", "Horizontal", "Uma tela"}, layout -> {
                    dsLayout = layout;
                    changeDsScreens();
                }));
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
        wide.setToolTipText("Alarga a imagem sem mudar o campo de visão do jogo.");
        display.setN64Widescreen(wide.isSelected());
        wide.addActionListener(event -> {
            settings.set("n64.wide", wide.isSelected());
            display.setN64Widescreen(wide.isSelected());
            fitWindow();
        });
        n64Screen.add(wide);
        screenMenu.add(n64Screen);

        screenMenu.add(optionMenu("Filtro", "display.filter", DisplayPanel.Filter.PIXEL,
                new String[] {"Pixel perfeito", "Suavizado", "Scanlines", "Grade de LCD", "CRT"}, display::setFilter));
        screenMenu.add(optionMenu("Proporção", "display.aspect", DisplayPanel.Aspect.NATIVE,
                new String[] {"Original", "4:3", "Esticar"}, aspect -> {
                    display.setAspect(aspect);
                    fitWindow();
                }));
        screenMenu.add(optionMenu("Paleta GB/GBC", "display.palette", DisplayPanel.Palette.ORIGINAL,
                new String[] {"Original", "Verde clássico", "Cinza", "Âmbar"}, display::setPalette));
        JCheckBoxMenuItem integer = new JCheckBoxMenuItem("Escala inteira", settings.flag("display.integer", true));
        integer.addActionListener(event -> {
            display.setIntegerScale(integer.isSelected());
            settings.set("display.integer", integer.isSelected());
        });
        screenMenu.add(integer);

        JMenu preferences = preferencesMenu();

        JMenuBar menu = new JMenuBar();
        menu.add(fileMenu);
        menu.add(emulationMenu);
        menu.add(controlsMenu);
        menu.add(audioMenu);
        menu.add(screenMenu);
        menu.add(preferences);
        return menu;
    }

    private void changeDsScreens() {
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
        var saveType = optionMenu("Memória de novos cartuchos do N64", "n64.saveType", N64Console.SaveType.SRAM,
                new String[]{"SRAM 32 KiB", "EEPROM 4 Kbit", "EEPROM 16 Kbit", "FlashRAM 128 KiB"}, type -> {});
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

        JCheckBoxMenuItem detailedMetrics = new JCheckBoxMenuItem("Mostrar % de emulação e tempo de quadro",
                settings.flag("performance.detailedMetrics", false));
        detailedMetrics.addActionListener(event -> settings.set("performance.detailedMetrics", detailedMetrics.isSelected()));
        perf.add(detailedMetrics);
        return perf;
    }

    private void applyPerformanceSettings() {
        boolean perfMode = settings.flag("performance.mode", false);
        int configuredSkip = settings.number("performance.frameSkip", 0, 0, 2);
        emulation.setFrameSkip(perfMode ? Math.max(1, configuredSkip) : configuredSkip);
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

    private void fitWindow() {
        if (fullscreenDevice != null) {
            validate();
            return;
        }
        if (!isDisplayable()) {
            pack();
        }
        var screen = getGraphicsConfiguration();
        Rectangle area = screen.getBounds();
        Insets reserved = Toolkit.getDefaultToolkit().getScreenInsets(screen);
        area.x += reserved.left;
        area.y += reserved.top;
        area.width -= reserved.left + reserved.right;
        area.height -= reserved.top + reserved.bottom;
        Dimension preferred = getPreferredSize();
        int width = Math.min(preferred.width, area.width);
        int height = Math.min(preferred.height, area.height);
        int x = Math.max(area.x, Math.min(getX(), area.x + area.width - width));
        int y = Math.max(area.y, Math.min(getY(), area.y + area.height - height));
        setBounds(x, y, width, height);
        validate();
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
        return switch (rom.type()) {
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
                    settings.option("n64.saveType", N64Console.SaveType.SRAM));
        };
    }

    private Console openLink(RomImage firstRom, RomImage secondRom) throws IOException {
        if (firstRom.type() != secondRom.type()) {
            throw new IOException("Escolha outro cartucho do mesmo console para usar o cabo link.");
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
        boolean loadingBios = currentRom != null && !(console instanceof LinkedConsole);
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

        boolean debugDs = dsDeveloper.isSelected();
        boolean debugN64 = n64Developer.isSelected();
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
                        var ds = console instanceof NdsConsole active ? active : null;
                        dsTouch.attach(ds, dsLayout, dsSwap.isSelected());
                        previousBattery = console instanceof ExperimentalConsole cart ? cart.batteryData() : null;
                        emulation.cartridgeCheats(console.type(), List.of());
                        rememberThemeConsole(console.type());
                        applyTheme();
                        prepareLocalGame(currentRom == null);
                        audioMenu.setConsole(console);
                        display.showVideo(console.type(), console.video());
                        if (currentRom == null || console instanceof ExperimentalConsole) {
                            pause.setSelected(false);
                        }
                        if (console instanceof N64Console n64) controls.attachN64(n64, settings);
                        else controls.attach(console.type(), console.input(), console.secondInput());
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
                open.setEnabled(true);
                biosMenu.setEnabled(!(console instanceof LinkedConsole));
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
                    String errorTitle = linkFirst != null ? "Não foi possível abrir o cabo link"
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
        screenshot.setEnabled(enabled);
        savedStates.setEnabled(snapshots);
        boolean ds = enabled && console instanceof NdsConsole;
        dsScreens.setEnabled(ds);
        dsReport.setEnabled(ds);
        n64Screen.setEnabled(enabled && console instanceof N64Console);
        cheatMenu.setEnabled(snapshots || enabled && console instanceof ExperimentalConsole);
        recordVideo.setEnabled(enabled && !(console instanceof NetplayConsole) && !recording);
        recordAudio.setEnabled(recordVideo.isEnabled());
        libraryMenu.setEnabled(open.isEnabled());
        recent.setEnabled(open.isEnabled());
        assignPlayers.setEnabled(enabled && console.secondInput() != null);
        connectLink.setEnabled(enabled && console instanceof MgbaConsole);
        disconnectLink.setEnabled(enabled && console instanceof LinkedConsole);
        boolean canJoin = enabled && pendingRoom == null && (console.type() == ConsoleType.NES
                && !(console instanceof NetplayConsole) || console instanceof LinkedConsole || console instanceof N64Console);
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
        var n64SaveType = settings.option("n64.saveType", N64Console.SaveType.SRAM);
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
        biosMenu.setEnabled(!online && !(console instanceof LinkedConsole));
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
            if (!java.util.Arrays.equals(previousBattery, data)) {
                try {
                    cartridge.store(data);
                    previousBattery = data;
                } catch (IOException e) {
                    String system = cartridge instanceof N64Console ? "N64" : "DS";
                    JOptionPane.showMessageDialog(this, e.getMessage(), "Falha ao salvar o cartucho do " + system,
                            JOptionPane.ERROR_MESSAGE);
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
            String measured;
            if (framesPerSecond <= 0) {
                measured = "— FPS";
            } else if (settings.flag("performance.detailedMetrics", false)) {
                EmulationLoop.FrameStats stats = emulation.lastStats();
                measured = String.format(Locale.ROOT, "%d FPS · %d%% · %.1f ms",
                        framesPerSecond, stats.emulationPercent(), stats.frameTimeMs());
            } else {
                measured = framesPerSecond + " FPS";
            }
            if (!measured.equals(fps.getText())) {
                fps.setText(measured);
            }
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
        if (console == null) {
            status.setText(UiText.text("Nenhuma ROM aberta"));
            status.setToolTipText(null);
            romNameScroll.setVisible(false);
            bootStatus.setText("");
            bootStatus.setToolTipText(null);
            bootStatus.setVisible(false);
            return;
        }

        RomImage rom = console.rom();
        updateSessionStatus();
        NetplayConsole online = console instanceof NetplayConsole netplay ? netplay : null;
        status.setToolTipText(online != null ? online.roomDetails() : rom.zipEntry()
                .map(entry -> rom.path() + " → " + entry)
                .orElseGet(() -> rom.path().toString()));
        RomImage second = console instanceof LinkedConsole linked ? linked.secondRom()
                : online == null ? null : online.secondRom();
        String title = second == null ? rom.fileName() : rom.fileName() + "  ↔  " + second.fileName();
        romName.setText(title);
        romName.setToolTipText(title);
        romName.setCaretPosition(0);
        romNameScroll.setVisible(true);

        if (online != null) {
            bootStatus.setVisible(true);
            bootStatus.setForeground(theme.text(MUTED, PANEL));
            String description = UiText.text(online.roomDetails());
            if (second != null) {
                description += " · boot direto e relógio do cartucho fixo";
            }
            bootStatus.setText(description);
            bootStatus.setToolTipText(description);
            return;
        }

        if (console instanceof NdsConsole ds) {
            boolean missing = ds.bios7().status() != BootRom.Status.LOADED
                    || ds.bootRom().status() != BootRom.Status.LOADED || ds.firmware().status() != BootRom.Status.LOADED;
            bootStatus.setForeground(theme.text(WARNING, PANEL));
            bootStatus.setText(missing ? UiText.text("Confira os arquivos do DS em Arquivo → BIOS.") : "");
            bootStatus.setVisible(missing);
            bootStatus.setToolTipText(null);
            return;
        }
        if (console instanceof N64Console n64) {
            boolean invalid = n64.bootRom().status() == BootRom.Status.INVALID_SIZE;
            bootStatus.setForeground(theme.text(WARNING, PANEL));
            bootStatus.setText(invalid ? UiText.text("PIF inválida. O N64 usará a inicialização interna.") : "");
            bootStatus.setToolTipText(n64.firmwareSummary());
            bootStatus.setVisible(invalid);
            return;
        }
        BootRom boot = console.bootRom();
        bootStatus.setForeground(switch (boot.status()) {
            case LOADED, NOT_REQUIRED -> theme.text(MUTED, PANEL);
            case MISSING, INVALID_SIZE, INVALID_ARCHIVE, INVALID_CONTENT -> theme.text(WARNING, PANEL);
        });
        String bootMessage = UiText.text(switch (boot.status()) {
            case LOADED -> "";
            case MISSING -> "BIOS não encontrada em " + boot.path().orElseThrow() + ": usando inicialização direta";
            case INVALID_SIZE -> "BIOS inválida (tamanho " + boot.actualBytes() + ", esperado "
                    + boot.expectedBytes() + ")";
            case INVALID_ARCHIVE -> "ZIP de BIOS inválido em " + boot.path().orElseThrow() + ": usando inicialização direta";
            case INVALID_CONTENT -> "BIOS inválida em " + boot.path().orElseThrow() + ": usando inicialização direta";
            case NOT_REQUIRED -> "O NES inicia pelo cartucho.";
        });
        bootStatus.setText(bootMessage);
        bootStatus.setToolTipText(bootMessage.isEmpty() ? null : bootMessage);
        bootStatus.setVisible(!bootMessage.isEmpty());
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
            return console instanceof ExperimentalConsole || getParent() != null && getParent().getWidth() >= getPreferredSize().width;
        }
        @Override public boolean getScrollableTracksViewportHeight() {
            return console instanceof ExperimentalConsole || getParent() != null && getParent().getHeight() >= getPreferredSize().height;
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
        status.setText(UiText.text(state) + " · " + platform);
    }
}
