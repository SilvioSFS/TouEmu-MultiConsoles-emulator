package org.example.touemu.ui;

import org.example.touemu.core.BootRom;
import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gba.GbaConsole;
import org.example.touemu.gbc.GbcConsole;
import org.example.touemu.nes.NesConsole;

import javax.swing.BorderFactory;
import javax.swing.ButtonGroup;
import javax.swing.DefaultListCellRenderer;
import javax.swing.ImageIcon;
import javax.swing.JCheckBoxMenuItem;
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
import javax.swing.JTextArea;
import javax.swing.KeyStroke;
import javax.swing.ListSelectionModel;
import javax.swing.SwingWorker;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutionException;

final class EmulatorWindow extends JFrame {
    private final BiosSettings biosSettings;
    private final DisplayPanel display = new DisplayPanel(this::chooseRom);
    private final JLabel status = new JLabel();
    private final JLabel fps = new JLabel("— FPS");
    private final JTextArea bootStatus = new JTextArea(3, 1);
    private final JMenuItem open = new JMenuItem("Abrir ROM…");
    private final JMenu biosMenu = new JMenu("BIOS");
    private final JCheckBoxMenuItem pause = new JCheckBoxMenuItem("Pausar");
    private final JMenuItem reset = new JMenuItem("Resetar");
    private final JFileChooser chooser = new JFileChooser();
    private Console console;

    EmulatorWindow(BiosSettings biosSettings) {
        super("TouEmu");
        this.biosSettings = biosSettings;

        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setResizable(false);
        setIconImage(new ImageIcon(EmulatorWindow.class.getResource("art/touemu-icon.png")).getImage());
        setJMenuBar(createMenu());

        JPanel viewport = new JPanel(new GridBagLayout());
        viewport.setBackground(RetroTheme.DESK);
        GridBagConstraints position = new GridBagConstraints();
        position.insets = new Insets(18, 24, 18, 24);
        viewport.add(display, position);
        JScrollPane scroll = new JScrollPane(viewport);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.getVerticalScrollBar().setUnitIncrement(24);
        scroll.getHorizontalScrollBar().setUnitIncrement(24);
        add(scroll, BorderLayout.CENTER);
        add(createFooter(), BorderLayout.SOUTH);

        chooser.setDialogTitle("Abrir ROM");
        chooser.setFileFilter(new FileNameExtensionFilter("ROMs (.gba, .gb, .gbc, .nes, .zip)",
                "gba", "gb", "gbc", "nes", "zip"));
        pause.setEnabled(false);
        reset.setEnabled(false);
        updateStatus();

        fitWindow();
        setLocationRelativeTo(null);
    }

    private JPanel createFooter() {
        JPanel footer = new JPanel(new BorderLayout(0, 4));
        footer.setBackground(RetroTheme.PANEL);
        footer.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(2, 0, 0, 0, RetroTheme.LINE),
                BorderFactory.createEmptyBorder(8, 16, 8, 16)));

        JPanel sessionLine = new JPanel(new BorderLayout(8, 0));
        sessionLine.setOpaque(false);
        status.setFont(RetroTheme.font(17));
        status.setForeground(RetroTheme.INK);
        status.putClientProperty("html.disable", true);
        status.setPreferredSize(new Dimension(405, status.getFontMetrics(status.getFont()).getHeight()));
        fps.setFont(RetroTheme.font(16));
        fps.setForeground(RetroTheme.ACCENT);
        fps.setBackground(RetroTheme.EDGE);
        fps.setOpaque(true);
        fps.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(RetroTheme.LINE),
                BorderFactory.createEmptyBorder(2, 8, 2, 8)));
        fps.setToolTipText("Taxa de quadros indisponível sem o núcleo de emulação.");
        sessionLine.add(status, BorderLayout.CENTER);
        sessionLine.add(fps, BorderLayout.EAST);

        bootStatus.setFont(RetroTheme.font(16));
        bootStatus.setForeground(RetroTheme.MUTED);
        bootStatus.setEditable(false);
        bootStatus.setFocusable(false);
        bootStatus.setOpaque(false);
        bootStatus.setLineWrap(true);
        bootStatus.setWrapStyleWord(true);
        bootStatus.setPreferredSize(bootStatus.getPreferredSize());
        footer.add(sessionLine, BorderLayout.NORTH);
        footer.add(bootStatus, BorderLayout.CENTER);
        return footer;
    }

    private JMenuBar createMenu() {
        JMenu fileMenu = new JMenu("Arquivo");
        open.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_O, InputEvent.CTRL_DOWN_MASK));
        open.addActionListener(event -> chooseRom());
        fileMenu.add(open);
        biosMenu.add(biosMenuItem("Selecionar BIOS do GBA…", ConsoleType.GBA));
        biosMenu.add(biosMenuItem("Selecionar boot ROM do GBC…", ConsoleType.GBC));
        fileMenu.add(biosMenu);

        JMenu emulationMenu = new JMenu("Emulação");
        pause.addActionListener(event -> updateStatus());
        reset.addActionListener(event -> {
            console.reset();
            display.showVideo(console.type(), console.video());
            pause.setSelected(false);
            updateStatus();
        });
        emulationMenu.add(pause);
        emulationMenu.add(reset);

        JMenu screenMenu = new JMenu("Tela");
        JMenu scaleMenu = new JMenu("Escala");
        ButtonGroup scales = new ButtonGroup();
        for (int scale = 1; scale <= 6; scale++) {
            int selectedScale = scale;
            JRadioButtonMenuItem size = new JRadioButtonMenuItem(scale + "×", scale == display.scale());
            size.addActionListener(event -> {
                display.setScale(selectedScale);
                fitWindow();
            });
            scales.add(size);
            scaleMenu.add(size);
        }
        screenMenu.add(scaleMenu);

        JMenu filterMenu = new JMenu("Filtro");
        ButtonGroup filters = new ButtonGroup();
        JRadioButtonMenuItem pixelPerfect = new JRadioButtonMenuItem("Pixel perfeito", true);
        pixelPerfect.addActionListener(event -> display.setSmoothFilter(false));
        JRadioButtonMenuItem smooth = new JRadioButtonMenuItem("Suavizado");
        smooth.addActionListener(event -> display.setSmoothFilter(true));
        filters.add(pixelPerfect);
        filters.add(smooth);
        filterMenu.add(pixelPerfect);
        filterMenu.add(smooth);
        screenMenu.add(filterMenu);

        JCheckBoxMenuItem scanlines = new JCheckBoxMenuItem("Scanlines");
        scanlines.addActionListener(event -> display.setScanlines(scanlines.isSelected()));
        screenMenu.add(scanlines);

        JMenuBar menu = new JMenuBar();
        menu.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 2, 0, RetroTheme.EDGE),
                BorderFactory.createEmptyBorder(5, 10, 5, 10)));
        menu.setBackground(RetroTheme.SHELL);
        RetroTheme.topMenu(fileMenu);
        RetroTheme.topMenu(emulationMenu);
        RetroTheme.topMenu(screenMenu);
        menu.add(fileMenu);
        menu.add(emulationMenu);
        menu.add(screenMenu);
        return menu;
    }

    private void chooseRom() {
        if (open.isEnabled() && chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            openRom(chooser.getSelectedFile().toPath());
        }
    }

    private void fitWindow() {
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
            biosChooser.setDialogTitle(title);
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
                loadConsole(console.rom().path(), console.rom(), null);
            }
        });
        return item;
    }

    void openRom(Path path) {
        loadConsole(path, null, null);
    }

    private void loadConsole(Path path, RomImage currentRom, String archiveEntry) {
        open.setEnabled(false);
        biosMenu.setEnabled(false);
        pause.setEnabled(false);
        reset.setEnabled(false);
        status.setText(currentRom == null ? "Carregando " + path.getFileName() + "…" : "Carregando BIOS…");
        status.setToolTipText(path.toString());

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
                                return new RomLoad(null, entries);
                            }
                            entry = entries.get(0);
                        }
                        rom = RomLoader.loadZipEntry(path, entry);
                    } else {
                        rom = RomLoader.load(path);
                    }
                }
                Console loaded = switch (rom.type()) {
                    case GBA -> new GbaConsole(rom, biosSettings.pathFor(rom.type()));
                    case GBC -> new GbcConsole(rom, biosSettings.pathFor(rom.type()));
                    case NES -> new NesConsole(rom);
                };
                return new RomLoad(loaded, List.of());
            }

            @Override
            protected void done() {
                if (!isDisplayable()) {
                    return;
                }
                String error = null;
                try {
                    RomLoad result = get();
                    if (!result.entries().isEmpty()) {
                        String selected = chooseArchiveEntry(result.entries());
                        if (selected != null && isDisplayable()) {
                            loadConsole(path, null, selected);
                            return;
                        }
                    } else {
                        result.console().reset();
                        console = result.console();
                        display.showVideo(console.type(), console.video());
                        if (currentRom == null) {
                            pause.setSelected(false);
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    error = "O carregamento foi interrompido.";
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    error = cause.getMessage() == null ? cause.toString() : cause.getMessage();
                }

                open.setEnabled(true);
                biosMenu.setEnabled(true);
                pause.setEnabled(console != null);
                reset.setEnabled(console != null);
                updateStatus();
                if (error == null) {
                    fitWindow();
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
                    JOptionPane.showMessageDialog(EmulatorWindow.this, message,
                            currentRom == null ? "Não foi possível abrir a ROM" : "Não foi possível carregar a BIOS",
                            JOptionPane.ERROR_MESSAGE);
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
        int answer = JOptionPane.showConfirmDialog(this, choices, "Escolher ROM do ZIP",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        return answer == JOptionPane.OK_OPTION ? list.getSelectedValue() : null;
    }

    private record RomLoad(Console console, List<String> entries) { }

    private void updateStatus() {
        if (console == null) {
            status.setText("Nenhuma ROM aberta");
            status.setToolTipText(null);
            bootStatus.setText("");
            bootStatus.setToolTipText(null);
            bootStatus.setVisible(false);
            return;
        }

        String platform = switch (console.type()) {
            case GBA -> "Game Boy Advance";
            case GBC -> "Game Boy / Game Boy Color";
            case NES -> "NES";
        };
        String state = pause.isSelected() ? "Pausado" : "ROM carregada";
        RomImage rom = console.rom();
        status.setText(state + " · " + platform + " · " + rom.fileName());
        status.setToolTipText(rom.zipEntry()
                .map(entry -> rom.path() + " → " + entry)
                .orElseGet(() -> rom.path().toString()));

        BootRom boot = console.bootRom();
        bootStatus.setVisible(true);
        bootStatus.setForeground(switch (boot.status()) {
            case LOADED, NOT_REQUIRED -> RetroTheme.MUTED;
            case MISSING, INVALID_SIZE, INVALID_ARCHIVE -> RetroTheme.WARNING;
        });
        bootStatus.setText(switch (boot.status()) {
            case LOADED -> "BIOS carregada: " + boot.path().orElseThrow();
            case MISSING -> "BIOS não encontrada em " + boot.path().orElseThrow() + ": usando inicialização direta";
            case INVALID_SIZE -> "BIOS inválida (tamanho " + boot.actualBytes() + ", esperado "
                    + boot.expectedBytes() + ")";
            case INVALID_ARCHIVE -> "ZIP de BIOS inválido em " + boot.path().orElseThrow() + ": usando inicialização direta";
            case NOT_REQUIRED -> "O NES inicia pelo cartucho.";
        });
        bootStatus.setToolTipText(bootStatus.getText());
    }
}
