package org.example.touemu.ui;

import org.example.touemu.core.ExperimentalConsole;
import org.example.touemu.core.RomLoader;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.n64.N64Console;
import org.example.touemu.nds.NdsConsole;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JMenuBar;
import javax.swing.JMenu;
import javax.swing.JMenuItem;
import javax.swing.JFileChooser;
import javax.swing.JOptionPane;
import javax.swing.JScrollPane;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.Timer;
import java.awt.BorderLayout;
import java.awt.Frame;
import java.awt.GridLayout;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.List;
import java.nio.charset.StandardCharsets;

import static org.example.touemu.ui.RetroTheme.Role.*;

final class ExperimentalVideoDialog extends JDialog {
    private static final int STEPS_PER_UPDATE = 256;
    private static final int PREVIEW_INTERVAL = 33;
    private final ExperimentalConsole console;
    private final RetroTheme theme;
    private final DisplayPanel display = new DisplayPanel(() -> {});
    private final JPanel displays = new JPanel(new GridLayout(1, 0, 8, 0));
    private final JMenuItem disconnectDs = new JMenuItem("Desconectar segundo DS");
    private NdsConsole peer;
    private DisplayPanel peerDisplay;
    private final JLabel status = new JLabel(" ");
    private final JButton play = new JButton("Executar");
    private final JButton step = new JButton("Avançar 256 instruções");
    private final Timer timer = new Timer(PREVIEW_INTERVAL, event -> advance());
    private final short[] pcm = new short[4096];
    private final AudioMenu audioMenu;
    private final AudioOutput audioOutput;
    private AudioOutput.Playback playback;
    private long audioTime;
    private long audioFraction;
    private long startedAt;
    private long playedNanos;
    private final int preferredScale;
    private final ExperimentalControls controls;
    private final JMenuItem recordVideo = new JMenuItem("Gravar vídeo…");
    private final JMenuItem recordAudio = new JMenuItem("Gravar áudio…");
    private final JMenuItem finishCapture = new JMenuItem("Encerrar gravação");
    private MediaCapture capture;
    private final Path cheatsPath;
    private List<ExperimentalCheats> cheats = List.of();
    private byte[] previousBattery;
    private boolean batteryReadable;
    private long instructions;

    ExperimentalVideoDialog(Frame owner, ExperimentalConsole console, DesktopSettings settings,
                            RetroTheme theme, String inspection, InputController input, GameFiles gameFiles) {
        super(owner, UiText.text("Console experimental"), true);
        this.console = console;
        this.theme = theme;
        setIconImage(theme.icon());
        cheatsPath = gameFiles.cheats(console.rom());
        audioOutput = new AudioOutput(this::audioError);
        audioMenu = new AudioMenu(audioOutput, this::changeSampleRate,
                (track, enabled) -> {
                    console.audio().setTrackEnabled(track, enabled);
                    if (playback != null) playback.discardQueuedSamples();
                }, settings);
        audioMenu.setConsole(console);
        audioMenu.apply(console);
        JMenuBar menuBar = new JMenuBar();
        menuBar.add(audioMenu);
        setJMenuBar(menuBar);
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        controls = new ExperimentalControls(this, console, input, this::shortcut, timer::isRunning, settings);
        addMenus(menuBar);
        theme.applyMenus(menuBar);
        preferredScale = settings.number("display.scale", 2, 1, 6);
        display.setFilter(settings.option("display.filter", DisplayPanel.Filter.PIXEL));
        display.setAspect(settings.option("display.aspect", DisplayPanel.Aspect.NATIVE));
        display.setIntegerScale(settings.flag("display.integer", true));
        display.setTheme(theme);

        JTextArea details = new JTextArea(inspection);
        details.setEditable(false);
        details.setLineWrap(true);
        details.setWrapStyleWord(true);
        details.setFont(theme.font(16));
        details.setColumns(48);
        details.setBackground(theme.color(DESK));
        details.setForeground(theme.text(INK, DESK));
        details.setBorder(BorderFactory.createEmptyBorder(10, 14, 10, 14));
        if (console instanceof NdsConsole) {
            int screenHeight = owner.getGraphicsConfiguration().getBounds().height;
            details.setRows(screenHeight <= 768 ? 4 : 6);
            details.setCaretPosition(0);
            var report = new JScrollPane(details);
            report.setBorder(null);
            add(report, BorderLayout.NORTH);
        } else {
            add(details, BorderLayout.NORTH);
        }
        displays.setBackground(theme.color(DESK));
        displays.setBorder(BorderFactory.createEmptyBorder(0, 12, 12, 12));
        displays.add(display);
        add(displays, BorderLayout.CENTER);

        JPanel controls = new JPanel();
        play.addActionListener(event -> toggleRun());
        step.addActionListener(event -> {
            stop();
            advance();
        });
        JButton reset = new JButton("Reiniciar");
        reset.addActionListener(event -> reset());
        controls.setBackground(theme.color(PANEL));
        theme.button(play);
        theme.button(step);
        theme.button(reset);
        controls.add(play);
        controls.add(step);
        controls.add(reset);
        if (console instanceof NdsConsole ds) addDsControls(controls, ds, settings);
        JPanel footer = new JPanel(new BorderLayout());
        footer.setBackground(theme.color(PANEL));
        status.setForeground(theme.text(MUTED, PANEL));
        status.setFont(theme.font(16));
        status.setBorder(BorderFactory.createEmptyBorder(0, 14, 6, 14));
        footer.add(controls, BorderLayout.NORTH);
        footer.add(status, BorderLayout.SOUTH);
        add(footer, BorderLayout.SOUTH);
    }

    private void addMenus(JMenuBar bar) {
        JMenu session = new JMenu("Sessão");
        JMenuItem assign = new JMenuItem("Atribuir controles…");
        assign.addActionListener(event -> controls.assign());
        JMenuItem save = new JMenuItem("Salvar dados do cartucho");
        save.addActionListener(event -> saveBattery());
        JMenuItem load = new JMenuItem("Carregar dados do cartucho");
        load.addActionListener(event -> loadBattery());
        session.add(assign);
        session.add(save);
        session.add(load);
        JMenuItem codes = new JMenuItem("Trapaças…");
        codes.addActionListener(event -> editCheats());
        session.add(codes);
        if (console instanceof NdsConsole ds) {
            JMenuItem connect = new JMenuItem("Conectar segundo DS…");
            connect.addActionListener(event -> connectPeer(ds));
            disconnectDs.addActionListener(event -> {
                disconnectPeer();
                packToScreen();
            });
            disconnectDs.setEnabled(false);
            session.add(connect);
            session.add(disconnectDs);
        }
        JMenu media = new JMenu("Captura");
        JMenuItem screenshot = new JMenuItem("Capturar imagem…");
        screenshot.addActionListener(event -> EmulatorWindow.saveScreenshot(this, display));
        recordVideo.addActionListener(event -> record(MediaCapture.Kind.VIDEO));
        recordAudio.addActionListener(event -> record(MediaCapture.Kind.AUDIO));
        finishCapture.addActionListener(event -> finishRecording());
        media.add(screenshot);
        media.add(recordVideo);
        media.add(recordAudio);
        media.add(finishCapture);
        recordButtons();
        bar.add(session);
        bar.add(media);
        UiText.translate(bar);
    }

    private void connectPeer(NdsConsole ds) {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Abrir cartucho do segundo DS");
        chooser.setFileFilter(new FileNameExtensionFilter("Nintendo DS (.nds, .srl, .bin, .rom)", "nds", "srl", "bin", "rom"));
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        try {
            var image = RomLoader.load(chooser.getSelectedFile().toPath());
            if (image.type() != ConsoleType.NDS) throw new IOException("Escolha uma ROM de Nintendo DS.");
            disconnectPeer();
            peer = ds.openLocalPeer(image);
            peer.audio().setSampleRate(console.audio().sampleRate());
            peerDisplay = new DisplayPanel(() -> {});
            peerDisplay.setTheme(theme);
            peerDisplay.setIntegerScale(false);
            peerDisplay.showVideo(ConsoleType.NDS, peer.video());
            var touch = new MouseAdapter() {
                @Override public void mousePressed(MouseEvent event) { move(event); }
                @Override public void mouseDragged(MouseEvent event) { move(event); }
                @Override public void mouseReleased(MouseEvent event) {
                    if (peer != null) peer.setTouch(0, 0, false);
                }

                private void move(MouseEvent event) {
                    if (peer == null) return;
                    Point pixel = peerDisplay.videoPoint(event.getPoint());
                    if (pixel == null || pixel.y < 192) peer.setTouch(0, 0, false);
                    else peer.setTouch(pixel.x, pixel.y - 192, true);
                }
            };
            peerDisplay.addMouseListener(touch);
            peerDisplay.addMouseMotionListener(touch);
            displays.add(peerDisplay);
            controls.setDsPeer(peer.input());
            disconnectDs.setEnabled(true);
            packToScreen();
        } catch (IOException | UnsupportedOperationException error) {
            JOptionPane.showMessageDialog(this, error.getMessage(), "Conexão local do DS", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void disconnectPeer() {
        if (peer == null) return;
        peer.close();
        controls.setDsPeer(null);
        displays.remove(peerDisplay);
        peerDisplay = null;
        peer = null;
        disconnectDs.setEnabled(false);
        displays.revalidate();
        displays.repaint();
    }

    private void shortcut(ControlAction action) {
        switch (action) {
            case PAUSE -> toggleRun();
            case SCREENSHOT -> EmulatorWindow.saveScreenshot(this, display);
            default -> { }
        }
    }

    private void toggleRun() {
        if (timer.isRunning()) stop();
        else if (play.isEnabled()) {
            startAudio();
            startedAt = System.nanoTime();
            timer.start();
            play.setText("Pausar");
        }
    }

    private void loadBattery() {
        try {
            var data = console.load();
            if (data.isPresent()) {
                console.restoreBatteryData(data.get());
                status.setText("Save do cartucho carregado.");
                previousBattery = console.batteryData();
            } else if (previousBattery == null) {
                previousBattery = console.batteryData();
            } else status.setText("Ainda não há save para este cartucho.");
            batteryReadable = true;
        } catch (IOException error) {
            batteryReadable = false;
            JOptionPane.showMessageDialog(this, error.getMessage(), "Save do cartucho", JOptionPane.ERROR_MESSAGE);
        }
    }

    private boolean saveBattery() {
        if (!batteryReadable) return false;
        byte[] data = console.batteryData();
        if (Arrays.equals(data, previousBattery)) return true;
        try {
            console.store(data);
            previousBattery = data;
            status.setText("Save do cartucho gravado.");
            return true;
        } catch (IOException error) {
            JOptionPane.showMessageDialog(this, error.getMessage(), "Save do cartucho", JOptionPane.ERROR_MESSAGE);
            return false;
        }
    }

    private List<ExperimentalCheats> parseCheats(String text) {
        return EmulatorWindow.activeCodes(text).stream().map(line -> ExperimentalCheats.parse(console.type(), line)).toList();
    }

    private void editCheats() {
        String format = console instanceof NdsConsole ? "Action Replay · escritas 0, 1 e 2 em RAM"
                : "GameShark · escritas 80, 81, A0 e A1 em RDRAM";
        try {
            JTextArea codes = new JTextArea(EmulatorWindow.readCheats(cheatsPath), 10, 40);
            JPanel panel = new JPanel(new BorderLayout());
            panel.add(new JLabel(format + " · # desativa a linha"), BorderLayout.NORTH);
            panel.add(new JScrollPane(codes), BorderLayout.CENTER);
            while (JOptionPane.showConfirmDialog(this, panel, "Trapaças",
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION) {
                try {
                    String text = codes.getText();
                    List<ExperimentalCheats> updated = parseCheats(text);
                    DesktopFiles.replace(cheatsPath, output -> output.write(text.getBytes(StandardCharsets.UTF_8)));
                    cheats = updated;
                    return;
                } catch (IllegalArgumentException error) {
                    JOptionPane.showMessageDialog(this, error.getMessage(), "Trapaças", JOptionPane.ERROR_MESSAGE);
                }
            }
        } catch (IOException error) {
            JOptionPane.showMessageDialog(this, error.getMessage(), "Trapaças", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void record(MediaCapture.Kind kind) {
        if (capture != null) return;
        JFileChooser chooser = new JFileChooser();
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        Path path = chooser.getSelectedFile().toPath();
        String extension = "." + kind.extension;
        if (!path.toString().toLowerCase(Locale.ROOT).endsWith(extension)) {
            path = path.resolveSibling(path.getFileName() + extension);
        }
        boolean overwrite = Files.exists(path);
        if (overwrite && JOptionPane.showConfirmDialog(this, "Substituir o arquivo existente?",
                "Gravação", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
        try {
            capture = new MediaCapture(kind, path, overwrite, console, 1000.0 / PREVIEW_INTERVAL, error -> {
                capture = null;
                if (isDisplayable()) {
                    recordButtons();
                    if (error != null) JOptionPane.showMessageDialog(this, error, "Gravação", JOptionPane.ERROR_MESSAGE);
                }
            });
            recordButtons();
        } catch (IOException error) {
            JOptionPane.showMessageDialog(this, error.getMessage(), "Gravação", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void recordButtons() {
        recordVideo.setEnabled(capture == null);
        recordAudio.setEnabled(capture == null);
        finishCapture.setEnabled(capture != null);
    }

    private void finishRecording() {
        if (capture != null) capture.finish();
    }

    private void addDsControls(JPanel controls, NdsConsole ds, DesktopSettings settings) {
        String[] names = {"Vertical", "Horizontal", "Uma tela"};
        JComboBox<String> layout = new JComboBox<>(names);
        layout.getAccessibleContext().setAccessibleName("Layout das telas");
        layout.setSelectedIndex(settings.option("nds.layout", NdsConsole.Layout.VERTICAL).ordinal());
        JCheckBox swap = new JCheckBox("Inverter telas", settings.flag("nds.swapScreens", false));
        swap.setOpaque(false);
        swap.setFont(theme.font(16));
        swap.setForeground(theme.text(INK, PANEL));
        layout.setFont(theme.font(16));
        Runnable update = () -> {
            finishRecording();
            NdsConsole.Layout mode = NdsConsole.Layout.values()[layout.getSelectedIndex()];
            ds.setLayout(mode, swap.isSelected());
            refresh();
            packToScreen();
        };
        layout.addActionListener(event -> {
            settings.set("nds.layout", NdsConsole.Layout.values()[layout.getSelectedIndex()]);
            update.run();
        });
        swap.addActionListener(event -> {
            settings.set("nds.swapScreens", swap.isSelected());
            update.run();
        });
        controls.add(layout);
        controls.add(swap);
        ds.setLayout(NdsConsole.Layout.values()[layout.getSelectedIndex()], swap.isSelected());

        MouseAdapter touch = new MouseAdapter() {
            @Override public void mousePressed(MouseEvent event) { updateTouch(event); }
            @Override public void mouseDragged(MouseEvent event) { updateTouch(event); }
            @Override public void mouseReleased(MouseEvent event) { ds.setTouch(0, 0, false); }

            private void updateTouch(MouseEvent event) {
                Point pixel = display.videoPoint(event.getPoint());
                if (pixel == null) {
                    ds.setTouch(0, 0, false);
                    return;
                }
                int screen = switch (layout.getSelectedIndex()) {
                    case 0 -> pixel.y / 192;
                    case 1 -> pixel.x / 256;
                    default -> 0;
                };
                ds.setTouch(pixel.x % 256, pixel.y % 192, screen == (swap.isSelected() ? 0 : 1));
            }
        };
        display.addMouseListener(touch);
        display.addMouseMotionListener(touch);
    }

    long showPreview() {
        reset();
        loadBattery();
        try {
            cheats = parseCheats(EmulatorWindow.readCheats(cheatsPath));
        } catch (IOException | IllegalArgumentException error) {
            status.setText(error.getMessage());
        }
        packToScreen();
        setLocationRelativeTo(getOwner());
        setVisible(true);
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(playedNanos);
    }

    private void packToScreen() {
        Rectangle screen = getOwner().getGraphicsConfiguration().getBounds();
        for (int scale = preferredScale; scale >= 1; scale--) {
            display.setScale(scale);
            if (peerDisplay != null) peerDisplay.setScale(scale);
            pack();
            if (getWidth() <= screen.width && getHeight() <= screen.height) break;
        }
    }

    private void reset() {
        stop();
        instructions = 0;
        try {
            console.reset();
            if (peer != null) peer.reset();
            play.setEnabled(true);
            step.setEnabled(true);
            status.setText(" ");
        } catch (UnsupportedOperationException error) {
            unavailable(error);
        }
        refresh();
    }

    private void advance() {
        try {
            for (ExperimentalCheats cheat : cheats) cheat.apply(console);
            if (timer.isRunning() && console instanceof N64Console n64) {
                instructions += n64.advancePreview(controls.fast());
            } else {
                int steps = timer.isRunning() && controls.fast() ? STEPS_PER_UPDATE * 2 : STEPS_PER_UPDATE;
                for (int i = 0; i < steps; i++) {
                    console.step();
                    if (peer != null) peer.step();
                    instructions++;
                }
            }
            if (timer.isRunning()) {
                renderAudio();
                if (capture != null) capture.video(console.video());
            }
            status.setText("Instruções executadas: " + instructions);
        } catch (UnsupportedOperationException | ArithmeticException error) {
            unavailable(error);
        }
        refresh();
    }

    private void unavailable(RuntimeException error) {
        stop();
        play.setEnabled(false);
        step.setEnabled(false);
        status.setText(error.getMessage());
    }

    private void refresh() {
        display.showVideo(console.type(), console.video());
        if (peerDisplay != null) peerDisplay.showVideo(ConsoleType.NDS, peer.video());
    }

    private void startAudio() {
        audioMenu.outputError(null);
        audioTime = System.nanoTime();
        audioFraction = 0;
        var audio = console.audio();
        playback = audioOutput.start(audio.sampleRate(), audio.channels());
    }

    private void changeSampleRate() {
        finishRecording();
        audioMenu.apply(console);
        if (peer != null) peer.audio().setSampleRate(console.audio().sampleRate());
        if (timer.isRunning()) startAudio();
    }

    private void renderAudio() {
        var audio = console.audio();
        long now = System.nanoTime();
        long budget = Math.min(now - audioTime, 42_000_000L) * audio.sampleRate() + audioFraction;
        int frames = (int) (budget / 1_000_000_000L);
        audioFraction = budget % 1_000_000_000L;
        audioTime = now;
        audio.advance(frames);
        int available = audio.drainSamples(pcm);
        playback.write(pcm, available);
        if (capture != null) capture.audio(pcm, available);
        if (peer != null) {
            peer.audio().advance(frames);
            peer.audio().drainSamples(pcm);
        }
    }

    private void audioError(String error) {
        audioMenu.outputError(error);
    }

    private void stop() {
        if (timer.isRunning()) playedNanos += System.nanoTime() - startedAt;
        timer.stop();
        audioOutput.stop();
        playback = null;
        play.setText("Executar");
    }

    @Override
    public void dispose() {
        stop();
        if (batteryReadable && !saveBattery()) return;
        finishRecording();
        disconnectPeer();
        controls.close();
        audioOutput.close();
        super.dispose();
    }
}
