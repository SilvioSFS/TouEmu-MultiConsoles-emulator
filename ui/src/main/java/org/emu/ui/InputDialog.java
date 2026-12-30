// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.ConsoleType;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTable;
import javax.swing.ListSelectionModel;
import javax.swing.SpinnerNumberModel;
import javax.swing.Timer;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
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
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

final class InputDialog extends JDialog {
    private static final ControlAction[] ACTIONS = ControlAction.values();
    private static final ConsoleType[] CONSOLES = ConsoleType.values();
    private static final int KEYBOARD = 1;
    private static final int STANDARD = 2;
    private static final int RAW = 3;
    private static final ControlSettings.Device COMMON = new ControlSettings.Device("", "Mapeamento geral");

    private final InputController controller;
    private final ControlSettings settings;
    private final Map<ControlAction, Integer> keys = new EnumMap<>(ControlAction.class);
    private final Map<ControlAction, PadControl> standard = new EnumMap<>(ControlAction.class);
    private final Map<ControlAction, PadControl> raw = new EnumMap<>(ControlAction.class);
    private final Set<Integer> testKeys = new HashSet<>();
    private Set<PadControl> previousStandard = Set.of();
    private Set<PadControl> previousRaw = Set.of();
    private EnumSet<ControlAction> testActions = EnumSet.noneOf(ControlAction.class);
    private List<ControlSettings.Device> availableProfiles = List.of();
    private InputBindings draft;
    private ControlAction waitingAction;
    private int waitingColumn;
    private boolean updating;

    private final JComboBox<String> consoles = new JComboBox<>();
    private final JComboBox<Integer> players = new JComboBox<>(new Integer[] {1, 2, 3, 4});
    private final JComboBox<ControlSettings.Device> profiles = new JComboBox<>();
    private final JSpinner deadZone = new JSpinner(new SpinnerNumberModel(InputBindings.DEFAULT_DEAD_ZONE, 5, 95, 1));
    private final JSpinner deadZoneRight = new JSpinner(new SpinnerNumberModel(InputBindings.DEFAULT_DEAD_ZONE, 5, 95, 1));
    private final JSpinner triggers = new JSpinner(new SpinnerNumberModel(InputBindings.DEFAULT_TRIGGER_THRESHOLD, 5, 95, 1));
    private final JSpinner rumble = new JSpinner(new SpinnerNumberModel(ControlSettings.DEFAULT_RUMBLE_INTENSITY, 0, 100, 5));
    private final DefaultTableModel model = new DefaultTableModel(
            new String[] {"Ação", "Teclado", "Gamepad padrão", "Controle genérico"}, ACTIONS.length) {
        @Override
        public boolean isCellEditable(int row, int column) {
            return false;
        }
    };
    private final JTable table = new JTable(model);
    private final JLabel devices = label();
    private final JLabel physical = label();
    private final JLabel pressed = label();
    private final JLabel hint = label();
    private final KeyEventDispatcher keyDispatcher = this::dispatchKey;
    private final Timer timer = new Timer(25, event -> refreshTest());

    InputDialog(JFrame owner, InputController controller, Color accent) {
        super(owner, "Controles", true);
        this.controller = controller;
        settings = controller.settings();
        rumble.setValue(settings.rumbleIntensity());
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        table.setCellSelectionEnabled(true);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.getColumnModel().getSelectionModel().setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.getTableHeader().setReorderingAllowed(false);
        table.setRowHeight(24);
        table.setPreferredScrollableViewportSize(new Dimension(595, table.getRowHeight() * 13));
        table.setDefaultRenderer(Object.class, new DefaultTableCellRenderer() {
            @Override
            public Component getTableCellRendererComponent(JTable view, Object value, boolean selected,
                                                           boolean focused, int row, int column) {
                super.getTableCellRendererComponent(view, value, selected, focused, row, column);
                if (!selected) {
                    var background = testActions.contains(ACTIONS[row]) ? accent : view.getBackground();
                    setBackground(background);
                    setForeground(RetroTheme.readable(view.getForeground(), background, 4.5));
                }
                return this;
            }
        });
        table.changeSelection(0, KEYBOARD, false, false);

        JPanel content = new JPanel(new BorderLayout(0, 8));
        content.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
        JPanel status = new JPanel(new GridLayout(6, 1, 0, 3));
        JPanel scope = new JPanel(new FlowLayout(FlowLayout.LEADING));
        consoles.addItem(UiText.text("Todos"));
        for (ConsoleType type : CONSOLES) {
            consoles.addItem(type == ConsoleType.GBC ? "GB/GBC" : type.name());
        }
        if (controller.consoleType() != null) {
            consoles.setSelectedIndex(controller.consoleType().ordinal() + 1);
        }
        profiles.setPrototypeDisplayValue(new ControlSettings.Device("", "Controle conectado ou perfil salvo"));
        profiles.addItem(COMMON);
        addField(scope, "Console", consoles);
        addField(scope, "Jogador", players);
        addField(scope, "Perfil", profiles);
        JPanel axes = new JPanel(new FlowLayout(FlowLayout.LEADING));
        addField(axes, "Zona morta esquerda (%)", deadZone);
        addField(axes, "Zona morta direita (%)", deadZoneRight);
        addField(axes, "Limiar dos gatilhos (%)", triggers);
        addField(axes, "Intensidade da vibração (%)", rumble);
        addButton(axes, "Testar vibração", this::testRumble);
        status.add(scope);
        status.add(axes);
        status.add(devices);
        status.add(physical);
        status.add(pressed);
        status.add(hint);
        content.add(status, BorderLayout.NORTH);
        content.add(new JScrollPane(table), BorderLayout.CENTER);

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.TRAILING));
        addButton(actions, "Remapear…", this::beginCapture);
        addButton(actions, "Desvincular", this::unbind);
        addButton(actions, "Restaurar padrões", this::restoreDefaults);
        addButton(actions, "Salvar", this::save);
        addButton(actions, "Cancelar", this::dispose);
        content.add(actions, BorderLayout.SOUTH);
        setContentPane(content);
        consoles.addActionListener(event -> loadScope());
        players.addActionListener(event -> loadScope());
        profiles.addActionListener(event -> loadScope());
        deadZone.addChangeListener(event -> applyDraft());
        deadZoneRight.addChangeListener(event -> applyDraft());
        triggers.addChangeListener(event -> applyDraft());
        rumble.addChangeListener(event -> settings.setRumbleIntensity((Integer) rumble.getValue()));
        loadScope();
        refreshTest();
        UiText.translate(this);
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

    private ConsoleType console() {
        int selection = consoles.getSelectedIndex();
        return selection <= 0 ? null : CONSOLES[selection - 1];
    }

    private int player() {
        return (Integer) players.getSelectedItem();
    }

    private ControlSettings.Device device() {
        ControlSettings.Device selected = (ControlSettings.Device) profiles.getSelectedItem();
        return selected == COMMON ? null : selected;
    }

    private void loadScope() {
        if (!updating) {
            replaceDraft(settings.bindings(console(), player(), device()));
        }
    }

    private void replaceDraft(InputBindings bindings) {
        updating = true;
        keys.clear();
        keys.putAll(bindings.keys());
        standard.clear();
        standard.putAll(bindings.standard());
        raw.clear();
        raw.putAll(bindings.raw());
        deadZone.setValue(bindings.deadZoneLeft());
        deadZoneRight.setValue(bindings.deadZoneRight());
        triggers.setValue(bindings.triggerThreshold());
        updating = false;
        stopCapture();
        updateRows();
    }

    private void restoreDefaults() {
        replaceDraft(InputBindings.defaults(console(), player()));
        applyDraft();
    }

    private void applyDraft() {
        if (!updating) {
            updateRows();
            settings.setBindings(console(), player(), device(), draft);
        }
    }

    private void updateRows() {
        draft = new InputBindings(keys, standard, raw, (Integer) deadZone.getValue(),
                (Integer) deadZoneRight.getValue(), (Integer) triggers.getValue());
        for (int row = 0; row < ACTIONS.length; row++) {
            ControlAction action = ACTIONS[row];
            Integer key = keys.get(action);
            model.setValueAt(UiText.text(action.label()), row, 0);
            model.setValueAt(device() != null || key == null ? "—" : KeyEvent.getKeyText(key), row, KEYBOARD);
            model.setValueAt(UiText.text(padLabel(standard.get(action))), row, STANDARD);
            model.setValueAt(UiText.text(padLabel(raw.get(action))), row, RAW);
        }
        updatePressed();
    }

    private boolean editable(int row, int column) {
        if (row < 0 || column <= 0 || (column == KEYBOARD && device() != null)) {
            hint.setText(UiText.text("Selecione uma célula de entrada. O teclado fica no mapeamento geral."));
            return false;
        }
        return true;
    }

    private void beginCapture() {
        int row = table.getSelectedRow();
        int column = table.getSelectedColumn();
        if (!editable(row, column)) {
            return;
        }
        stopCapture();
        refreshTest();
        waitingAction = ACTIONS[row];
        waitingColumn = column;
        hint.setText(UiText.text(switch (column) {
            case KEYBOARD -> "Pressione uma tecla para " + UiText.text(waitingAction.label()) + " " + UiText.text("(Esc cancela).");
            case STANDARD -> "Use um botão ou eixo do gamepad padrão (Esc cancela).";
            default -> "Use um botão, eixo ou direcional do controle genérico (Esc cancela).";
        }));
    }

    private void unbind() {
        int row = table.getSelectedRow();
        int column = table.getSelectedColumn();
        if (!editable(row, column)) {
            return;
        }
        ControlAction action = ACTIONS[row];
        switch (column) {
            case KEYBOARD -> keys.remove(action);
            case STANDARD -> standard.remove(action);
            case RAW -> raw.remove(action);
        }
        stopCapture();
        applyDraft();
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
        if (waitingAction != null && code == KeyEvent.VK_ESCAPE) {
            stopCapture();
            return true;
        }
        if (event.isControlDown() || event.isAltDown() || event.isMetaDown() || code == KeyEvent.VK_UNDEFINED) {
            return waitingAction != null;
        }
        testKeys.add(code);
        if (waitingAction != null && waitingColumn == KEYBOARD) {
            keys.put(waitingAction, code);
            stopCapture();
            applyDraft();
            return true;
        }
        updatePressed();
        return false;
    }

    private void refreshTest() {
        refreshProfiles();
        String names = controller.gamepads().stream().map(GamepadBackend.Gamepad::describe)
                .collect(Collectors.joining(", "));
        String deviceText = controller.backendError();
        if (deviceText == null) {
            deviceText = names.isEmpty()
                    ? "Nenhum controle detectado. Conecte por USB ou Bluetooth; a lista atualiza automaticamente."
                    : "Controles detectados: " + names;
        }
        devices.setText(UiText.text(deviceText));
        devices.setToolTipText(deviceText);

        Set<PadControl> standardDown = new HashSet<>();
        Set<PadControl> rawDown = new HashSet<>();
        for (GamepadBackend.Gamepad pad : selectedPads()) {
            (pad.standardized() ? standardDown : rawDown).addAll(pad.controls(draft));
        }
        String rawInput = java.util.stream.Stream.concat(standardDown.stream(), rawDown.stream())
                .distinct().sorted(Comparator.comparing(PadControl::kind).thenComparingInt(PadControl::index))
                .map(PadControl::label).collect(Collectors.joining(", "));
        String physicalText = "Entradas do controle: " + (rawInput.isEmpty() ? "—" : rawInput);
        physical.setText(UiText.text(physicalText));
        physical.setToolTipText(physicalText);
        if (waitingAction != null && isFocused()) {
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

    private void refreshProfiles() {
        Map<String, ControlSettings.Device> discovered = new LinkedHashMap<>();
        settings.savedDevices().forEach(device -> discovered.put(device.key(), device));
        controller.gamepads().forEach(pad -> discovered.put(pad.device().key(), pad.device()));
        List<ControlSettings.Device> devices = List.copyOf(discovered.values());
        if (!availableProfiles.equals(devices)) {
            ControlSettings.Device selected = device();
            updating = true;
            profiles.removeAllItems();
            profiles.addItem(COMMON);
            devices.forEach(profiles::addItem);
            if (selected != null && discovered.containsKey(selected.key())) {
                profiles.setSelectedItem(discovered.get(selected.key()));
            }
            updating = false;
            availableProfiles = devices;
            if (selected != null && device() == null) {
                loadScope();
            }
        }
    }

    private List<GamepadBackend.Gamepad> selectedPads() {
        ControlSettings.Device selected = device();
        return controller.gamepads().stream()
                .filter(pad -> selected == null || selected.key().equals(pad.device().key())).toList();
    }

    private void capturePad(Map<ControlAction, PadControl> mapping, Set<PadControl> current, Set<PadControl> previous) {
        current.stream().filter(control -> !previous.contains(control))
                .min(Comparator.comparing(PadControl::kind).thenComparingInt(PadControl::index))
                .ifPresent(control -> {
                    mapping.put(waitingAction, control);
                    stopCapture();
                    applyDraft();
                });
    }

    private void testRumble() {
        boolean sent = false;
        for (GamepadBackend.Gamepad pad : selectedPads()) {
            sent |= controller.testRumble(pad);
        }
        hint.setText(UiText.text(sent ? "Pulso de vibração enviado." : "Vibração indisponível para os controles selecionados."));
    }

    private void stopCapture() {
        waitingAction = null;
        String error = controller.settingsError();
        hint.setText(UiText.text(error == null ? "Selecione uma célula para remapear." : error));
        hint.setToolTipText(error);
    }

    private void updatePressed() {
        EnumSet<ControlAction> down = EnumSet.noneOf(ControlAction.class);
        if (device() == null) {
            draft.collectKeys(testKeys, down);
        }
        for (GamepadBackend.Gamepad pad : selectedPads()) {
            draft.collectPad(pad, down);
        }
        if (!down.equals(testActions)) {
            testActions = down;
            table.repaint();
        }
        String held = down.stream().map(ControlAction::label).map(UiText::text).collect(Collectors.joining(", "));
        pressed.setText(UiText.text("Pressionados: " + (held.isEmpty() ? "—" : held)));
    }

    private void save() {
        try {
            controller.saveSettings(settings);
            dispose();
        } catch (IOException e) {
            JOptionPane.showMessageDialog(this, e.getMessage(), "Não foi possível salvar os controles",
                    JOptionPane.ERROR_MESSAGE);
        }
    }

    private static String padLabel(PadControl control) {
        return control == null ? "—" : control.label();
    }

    private static JLabel label() {
        JLabel label = new JLabel();
        label.putClientProperty("html.disable", true);
        label.setPreferredSize(new Dimension(1, 21));
        return label;
    }

    private static void addField(JPanel panel, String text, Component target) {
        JLabel label = new JLabel(text);
        label.setLabelFor(target);
        panel.add(label);
        panel.add(target);
    }

    private static void addButton(JPanel panel, String text, Runnable action) {
        JButton button = new JButton(text);
        button.addActionListener(event -> action.run());
        panel.add(button);
    }
}
