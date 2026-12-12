package org.example.touemu.ui;

import org.example.touemu.core.ExperimentalConsole;
import org.example.touemu.nds.NdsConsole;

import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.Timer;
import java.awt.BorderLayout;
import java.awt.Frame;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;

final class ExperimentalVideoDialog extends JDialog {
    private static final int STEPS_PER_UPDATE = 256;
    private final ExperimentalConsole console;
    private final DisplayPanel display = new DisplayPanel(() -> {});
    private final JLabel status = new JLabel(" ");
    private final JButton play = new JButton("Executar");
    private final JButton step = new JButton("Avançar 256 instruções");
    private final Timer timer = new Timer(33, event -> advance());
    private final int preferredScale;
    private int instructions;

    ExperimentalVideoDialog(Frame owner, ExperimentalConsole console, DesktopSettings settings,
                            RetroTheme theme, String inspection) {
        super(owner, UiText.text("Console experimental"), true);
        this.console = console;
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        preferredScale = settings.number("display.scale", 2, 1, 6);
        display.setFilter(settings.option("display.filter", DisplayPanel.Filter.PIXEL));
        display.setAspect(settings.option("display.aspect", DisplayPanel.Aspect.NATIVE));
        display.setIntegerScale(settings.flag("display.integer", true));
        display.setTheme(theme);

        JTextArea details = new JTextArea(inspection);
        details.setEditable(false);
        details.setLineWrap(true);
        details.setWrapStyleWord(true);
        details.setColumns(48);
        details.setOpaque(false);
        add(details, BorderLayout.NORTH);
        add(display, BorderLayout.CENTER);

        JPanel controls = new JPanel();
        play.addActionListener(event -> {
            if (timer.isRunning()) stop();
            else {
                timer.start();
                play.setText("Pausar");
            }
        });
        step.addActionListener(event -> {
            stop();
            advance();
        });
        JButton reset = new JButton("Reiniciar");
        reset.addActionListener(event -> reset());
        controls.add(play);
        controls.add(step);
        controls.add(reset);
        if (console instanceof NdsConsole ds) addDsControls(controls, ds, settings);
        JPanel footer = new JPanel(new BorderLayout());
        footer.add(controls, BorderLayout.NORTH);
        footer.add(status, BorderLayout.SOUTH);
        add(footer, BorderLayout.SOUTH);
    }

    private void addDsControls(JPanel controls, NdsConsole ds, DesktopSettings settings) {
        String[] names = {"Vertical", "Horizontal", "Uma tela"};
        JComboBox<String> layout = new JComboBox<>(names);
        layout.getAccessibleContext().setAccessibleName("Layout das telas");
        layout.setSelectedIndex(settings.option("nds.layout", NdsConsole.Layout.VERTICAL).ordinal());
        JCheckBox swap = new JCheckBox("Inverter telas", settings.flag("nds.swapScreens", false));
        Runnable update = () -> {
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

    void showPreview() {
        reset();
        packToScreen();
        setLocationRelativeTo(getOwner());
        setVisible(true);
    }

    private void packToScreen() {
        Rectangle screen = getOwner().getGraphicsConfiguration().getBounds();
        for (int scale = preferredScale; scale >= 1; scale--) {
            display.setScale(scale);
            pack();
            if (getWidth() <= screen.width && getHeight() <= screen.height) break;
        }
    }

    private void reset() {
        stop();
        instructions = 0;
        try {
            console.reset();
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
            for (int i = 0; i < STEPS_PER_UPDATE; i++) {
                console.step();
                instructions++;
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
    }

    private void stop() {
        timer.stop();
        play.setText("Executar");
    }

    @Override
    public void dispose() {
        stop();
        super.dispose();
    }
}
