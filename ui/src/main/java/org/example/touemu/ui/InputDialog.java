package org.example.touemu.ui;

import org.example.touemu.core.Input.Button;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.ListSelectionModel;
import javax.swing.Timer;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridLayout;
import java.awt.KeyEventDispatcher;
import java.awt.KeyboardFocusManager;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

final class InputDialog extends JDialog {
    private static final Button[] BUTTONS = Button.values();
    private static final int KEYBOARD = 1;
    private static final int STANDARD = 2;
    private static final int RAW = 3;

    private final InputController controller;
    private final Map<Button, Integer> keys = new EnumMap<>(Button.class);
    private final Map<Button, PadControl> standard = new EnumMap<>(Button.class);
    private final Map<Button, PadControl> raw = new EnumMap<>(Button.class);
    private final Set<Integer> testKeys = new HashSet<>();
    private Set<PadControl> previousStandard = Set.of();
    private Set<PadControl> previousRaw = Set.of();
    private InputBindings draft;
    private Button waitingButton;
    private int waitingColumn;
    private final DefaultTableModel model = new DefaultTableModel(
            new String[]{"Ação", "Teclado", "Gamepad padrão", "Controle genérico"}, BUTTONS.length) {
        @Override
        public boolean isCellEditable(int row, int column) {
            return false;
        }
    };
    private final JTable table = new JTable(model);
    private final JLabel devices = label();
    private final JLabel pressed = label();
    private final JLabel hint = label();
    private final KeyEventDispatcher keyDispatcher = this::dispatchKey;
    private final Timer timer = new Timer(25, event -> refreshTest());

    InputDialog(JFrame owner, InputController controller) {
        super(owner, "Controles", true);
        this.controller = controller;
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        table.setCellSelectionEnabled(true);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.getColumnModel().getSelectionModel().setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.getTableHeader().setReorderingAllowed(false);
        table.setRowHeight(24);
        table.setPreferredScrollableViewportSize(new Dimension(550, table.getRowHeight() * BUTTONS.length));
        table.changeSelection(0, KEYBOARD, false, false);

        JPanel content = new JPanel(new BorderLayout(0, 8));
        content.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
        JPanel status = new JPanel(new GridLayout(3, 1, 0, 4));
        status.add(devices);
        status.add(pressed);
        status.add(hint);
        content.add(status, BorderLayout.NORTH);
        content.add(new JScrollPane(table), BorderLayout.CENTER);

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.TRAILING));
        addButton(actions, "Remapear…", this::beginCapture);
        addButton(actions, "Desvincular", this::unbind);
        addButton(actions, "Restaurar padrões", () -> replaceDraft(InputBindings.defaults()));
        addButton(actions, "Salvar", this::save);
        addButton(actions, "Cancelar", this::dispose);
        content.add(actions, BorderLayout.SOUTH);
        setContentPane(content);

        replaceDraft(controller.bindings());
        refreshTest();
        pack();
        setLocationRelativeTo(owner);
        addWindowFocusListener(new WindowAdapter() {
            @Override
            public void windowLostFocus(WindowEvent event) {
                testKeys.clear();
            }
        });
    }

    void showDialog() {
        KeyboardFocusManager manager = KeyboardFocusManager.getCurrentKeyboardFocusManager();
        manager.addKeyEventDispatcher(keyDispatcher);
        timer.start();
        try {
            setVisible(true);
        } finally {
            timer.stop();
            manager.removeKeyEventDispatcher(keyDispatcher);
        }
    }

    private void replaceDraft(InputBindings bindings) {
        keys.clear();
        keys.putAll(bindings.keys());
        standard.clear();
        standard.putAll(bindings.standard());
        raw.clear();
        raw.putAll(bindings.raw());
        stopCapture();
        updateRows();
    }

    private void updateRows() {
        draft = new InputBindings(keys, standard, raw);
        for (int row = 0; row < BUTTONS.length; row++) {
            Button button = BUTTONS[row];
            Integer key = keys.get(button);
            model.setValueAt(buttonName(button), row, 0);
            model.setValueAt(key == null ? "—" : KeyEvent.getKeyText(key), row, KEYBOARD);
            model.setValueAt(padLabel(standard.get(button)), row, STANDARD);
            model.setValueAt(padLabel(raw.get(button)), row, RAW);
        }
        updatePressed();
    }

    private void beginCapture() {
        int row = table.getSelectedRow();
        int column = table.getSelectedColumn();
        if (row < 0 || column <= 0) {
            hint.setText("Selecione uma célula de teclado ou de controle.");
            return;
        }
        refreshTest();
        waitingButton = BUTTONS[row];
        waitingColumn = column;
        hint.setText(switch (column) {
            case KEYBOARD -> "Pressione uma tecla para " + buttonName(waitingButton) + " (Esc cancela).";
            case STANDARD -> "Use um botão ou eixo do gamepad padrão (Esc cancela).";
            default -> "Use um botão, eixo ou direcional do controle genérico (Esc cancela).";
        });
    }

    private void unbind() {
        int row = table.getSelectedRow();
        int column = table.getSelectedColumn();
        if (row < 0 || column <= 0) {
            hint.setText("Selecione uma célula de teclado ou de controle.");
            return;
        }
        Button button = BUTTONS[row];
        switch (column) {
            case KEYBOARD -> keys.remove(button);
            case STANDARD -> standard.remove(button);
            case RAW -> raw.remove(button);
        }
        stopCapture();
        updateRows();
    }

    private boolean dispatchKey(KeyEvent event) {
        if (!isFocused()) {
            return false;
        }
        int code = event.getKeyCode();
        if (event.getID() == KeyEvent.KEY_RELEASED) {
            testKeys.remove(code);
            updatePressed();
            return false;
        }
        if (event.getID() != KeyEvent.KEY_PRESSED) {
            return false;
        }
        if (waitingButton != null && code == KeyEvent.VK_ESCAPE) {
            stopCapture();
            return true;
        }
        if (event.isControlDown() || event.isAltDown() || event.isMetaDown()
                || code == KeyEvent.VK_UNDEFINED) {
            return waitingButton != null;
        }
        testKeys.add(code);
        if (waitingButton != null && waitingColumn == KEYBOARD) {
            keys.put(waitingButton, code);
            stopCapture();
            updateRows();
            return true;
        }
        updatePressed();
        return false;
    }

    private void refreshTest() {
        List<GamepadBackend.Gamepad> gamepads = controller.gamepads();
        String names = gamepads.stream()
                .map(pad -> pad.name() + (pad.standardized() ? " (padrão)" : " (genérico)"))
                .collect(Collectors.joining(", "));
        String deviceText = controller.backendError();
        if (deviceText == null) {
            deviceText = "Controles detectados: " + (names.isEmpty() ? "nenhum" : names);
        }
        devices.setText(deviceText);
        devices.setToolTipText(deviceText);

        Set<PadControl> standardDown = new HashSet<>();
        Set<PadControl> rawDown = new HashSet<>();
        for (GamepadBackend.Gamepad pad : gamepads) {
            (pad.standardized() ? standardDown : rawDown).addAll(pad.pressed());
        }
        if (waitingButton != null && isFocused()) {
            if (waitingColumn == STANDARD) {
                capturePad(standard, standardDown, previousStandard);
            } else if (waitingColumn == RAW) {
                capturePad(raw, rawDown, previousRaw);
            }
        }
        previousStandard = standardDown;
        previousRaw = rawDown;
        updatePressed();
    }

    private void capturePad(Map<Button, PadControl> mapping, Set<PadControl> current, Set<PadControl> previous) {
        current.stream().filter(control -> !previous.contains(control))
                .min(Comparator.comparing(PadControl::kind).thenComparingInt(PadControl::index))
                .ifPresent(control -> {
                    mapping.put(waitingButton, control);
                    stopCapture();
                    updateRows();
                });
    }

    private void stopCapture() {
        waitingButton = null;
        String error = controller.settingsError();
        hint.setText(error == null ? "Selecione uma célula para remapear." : error);
        hint.setToolTipText(error);
    }

    private void updatePressed() {
        String held = InputController.pressedButtons(draft, testKeys, controller.gamepads())
                .stream().map(InputDialog::buttonName).collect(Collectors.joining(", "));
        pressed.setText("Pressionados: " + (held.isEmpty() ? "—" : held));
    }

    private void save() {
        try {
            controller.saveBindings(draft);
            dispose();
        } catch (IOException e) {
            JOptionPane.showMessageDialog(this, e.getMessage(), "Não foi possível salvar os controles",
                    JOptionPane.ERROR_MESSAGE);
        }
    }

    private static String buttonName(Button button) {
        return switch (button) {
            case UP -> "Cima";
            case DOWN -> "Baixo";
            case LEFT -> "Esquerda";
            case RIGHT -> "Direita";
            default -> button.name();
        };
    }

    private static String padLabel(PadControl control) {
        return control == null ? "—" : control.label();
    }

    private static JLabel label() {
        JLabel label = new JLabel();
        label.putClientProperty("html.disable", true);
        return label;
    }

    private static void addButton(JPanel panel, String text, Runnable action) {
        JButton button = new JButton(text);
        button.addActionListener(event -> action.run());
        panel.add(button);
    }
}
