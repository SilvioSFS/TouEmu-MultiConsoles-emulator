// SPDX-License-Identifier: MIT
package org.emu.ui;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.Timer;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.Window;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Step by step assistant that captures an unknown controller into a saved per-device profile. */
final class MappingWizard extends JDialog {
    private final InputController controller;
    private final ControlSettings settings;
    private final JComboBox<ControlSettings.Device> devices = new JComboBox<>();
    private final JLabel stepLabel = new JLabel();
    private final JLabel prompt = new JLabel();
    private final JTextArea captured = new JTextArea(10, 48);
    private final JLabel hint = new JLabel();
    private final Timer timer = new Timer(25, event -> poll());
    private List<ControlSettings.Device> available = List.of();
    private String deviceKey;
    private List<ControlAction> actions = List.of();
    private InputBindings working = InputBindings.defaults(1);
    private boolean standardized;
    private final EdgeDetector edgeDetector = new EdgeDetector();
    private int step;

    MappingWizard(Window owner, InputController controller) {
        super(owner, "Mapear controle", ModalityType.APPLICATION_MODAL);
        this.controller = controller;
        settings = controller.settings();

        captured.setEditable(false);
        captured.setFont(new Font(Font.MONOSPACED, Font.PLAIN, captured.getFont().getSize()));
        hint.setPreferredSize(new Dimension(1, 21));

        JPanel scope = new JPanel(new FlowLayout(FlowLayout.LEADING));
        scope.add(new JLabel("Controle"));
        scope.add(devices);
        devices.addActionListener(event -> reset());

        JPanel text = new JPanel(new GridLayout(2, 1, 0, 3));
        text.add(stepLabel);
        text.add(prompt);

        JPanel actionsPanel = new JPanel(new FlowLayout(FlowLayout.TRAILING));
        addButton(actionsPanel, "Pular", this::skip);
        addButton(actionsPanel, "Desfazer", this::undo);
        addButton(actionsPanel, "Salvar perfil", this::save);
        addButton(actionsPanel, "Cancelar", this::dispose);

        JPanel content = new JPanel(new BorderLayout(0, 8));
        content.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
        content.add(scope, BorderLayout.NORTH);
        JPanel middle = new JPanel(new BorderLayout(0, 8));
        middle.add(text, BorderLayout.NORTH);
        middle.add(new JScrollPane(captured), BorderLayout.CENTER);
        content.add(middle, BorderLayout.CENTER);
        JPanel south = new JPanel(new BorderLayout());
        south.add(hint, BorderLayout.CENTER);
        south.add(actionsPanel, BorderLayout.SOUTH);
        content.add(south, BorderLayout.SOUTH);
        setContentPane(content);
        UiText.translate(this);
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowOpened(WindowEvent event) {
                timer.start();
            }
        });
        pack();
        setLocationRelativeTo(owner);
    }

    void showDialog() {
        refreshDevices();
        selectFirstUnknown();
        refreshDevices();
        reset();
        try {
            setVisible(true);
        } finally {
            timer.stop();
        }
    }

    private void refreshDevices() {
        List<ControlSettings.Device> found = controller.gamepads().stream()
                .map(GamepadBackend.Gamepad::device).toList();
        if (found.equals(available)) {
            return;
        }
        available = found;
        ControlSettings.Device selected = (ControlSettings.Device) devices.getSelectedItem();
        devices.removeAllItems();
        for (ControlSettings.Device device : found) {
            devices.addItem(device);
        }
        if (selected != null) {
            for (int index = 0; index < devices.getItemCount(); index++) {
                if (devices.getItemAt(index).key().equals(selected.key())) {
                    devices.setSelectedIndex(index);
                    break;
                }
            }
        }
    }

    private void selectFirstUnknown() {
        if (devices.getItemCount() == 0 || deviceKey != null) {
            return;
        }
        for (int index = 0; index < devices.getItemCount(); index++) {
            if (!standardized(index)) {
                devices.setSelectedIndex(index);
                return;
            }
        }
    }

    private boolean standardized(int index) {
        String key = devices.getItemAt(index).key();
        return controller.gamepads().stream().anyMatch(pad -> pad.device().key().equals(key) && pad.standardized());
    }

    private void reset() {
        ControlSettings.Device device = (ControlSettings.Device) devices.getSelectedItem();
        if (device == null) {
            deviceKey = null;
            actions = List.of();
            updateUi();
            return;
        }
        deviceKey = device.key();
        GamepadBackend.Gamepad pad = pad();
        standardized = pad != null && pad.standardized();
        working = settings.bindings(null, 1, device);
        actions = actionList();
        step = 0;
        edgeDetector.reset();
        updateUi();
    }

    static List<ControlAction> actionList() {
        InputBindings base = InputBindings.defaults(null, 1);
        List<ControlAction> list = new ArrayList<>();
        for (ControlAction action : ControlAction.values()) {
            if (ControlAction.SHORTCUTS.contains(action) || action == ControlAction.STICK_UP
                    || action == ControlAction.STICK_DOWN || action == ControlAction.STICK_LEFT
                    || action == ControlAction.STICK_RIGHT || action == ControlAction.C_UP
                    || action == ControlAction.C_DOWN || action == ControlAction.C_LEFT
                    || action == ControlAction.C_RIGHT) {
                continue;
            }
            if (base.standard().containsKey(action) || base.raw().containsKey(action)
                    || action == ControlAction.X || action == ControlAction.Y || action == ControlAction.Z) {
                list.add(action);
            }
        }
        return list;
    }

    private GamepadBackend.Gamepad pad() {
        if (deviceKey == null) {
            return null;
        }
        return controller.gamepads().stream()
                .filter(item -> item.device().key().equals(deviceKey)).findFirst().orElse(null);
    }

    private void poll() {
        refreshDevices();
        GamepadBackend.Gamepad pad = pad();
        if (pad == null) {
            hint.setText(UiText.text("Controle desconectado. Reconecte para continuar o mapeamento."));
            return;
        }
        hint.setText(UiText.text(standardized
                ? "Este controle tem mapeamento padrão da biblioteca; ajuste apenas o que precisar."
                : "Controle genérico: siga as etapas para criar um perfil."));
        if (step >= actions.size()) {
            return;
        }
        PadControl capturedNow = edgeDetector.next(pad.controls(working));
        if (capturedNow != null) {
            apply(capturedNow);
        }
    }

    /** Edge-triggered capture keeping {@code previous = now} so holding a button never cascades across steps. */
    static final class EdgeDetector {
        private Set<PadControl> previous = Set.of();

        void reset() {
            previous = Set.of();
        }

        PadControl next(Set<PadControl> now) {
            Set<PadControl> fresh = new HashSet<>(now);
            fresh.removeAll(previous);
            previous = Set.copyOf(now);
            if (fresh.isEmpty()) {
                return null;
            }
            return fresh.stream()
                    .min(Comparator.comparing(PadControl::kind).thenComparingInt(PadControl::index)).orElseThrow();
        }
    }

    private void apply(PadControl control) {
        if (step >= actions.size()) {
            return;
        }
        write(actions.get(step), control);
        step++;
        updateUi();
    }

    private void write(ControlAction action, PadControl control) {
        EnumMap<ControlAction, PadControl> standard = new EnumMap<>(working.standard());
        EnumMap<ControlAction, PadControl> raw = new EnumMap<>(working.raw());
        (standardized ? standard : raw).put(action, control);
        working = new InputBindings(working.keys(), standard, raw, working.deadZoneLeft(), working.deadZoneRight(),
                working.triggerThreshold());
    }

    private void undo() {
        if (step == 0) {
            return;
        }
        step--;
        ControlAction action = actions.get(step);
        EnumMap<ControlAction, PadControl> standard = new EnumMap<>(working.standard());
        EnumMap<ControlAction, PadControl> raw = new EnumMap<>(working.raw());
        (standardized ? standard : raw).remove(action);
        working = new InputBindings(working.keys(), standard, raw, working.deadZoneLeft(), working.deadZoneRight(),
                working.triggerThreshold());
        edgeDetector.reset();
        updateUi();
    }

    private void skip() {
        if (step < actions.size()) {
            step++;
            edgeDetector.reset();
            updateUi();
        }
    }

    private void updateUi() {
        if (actions.isEmpty()) {
            stepLabel.setText(UiText.text("Nenhum controle conectado."));
            prompt.setText(UiText.text("Conecte um controle por USB ou Bluetooth para mapear."));
            captured.setText("");
            return;
        }
        if (step >= actions.size()) {
            stepLabel.setText(UiText.text("Mapeamento concluído"));
            prompt.setText(UiText.text("Clique em \"Salvar perfil\" para gravar o perfil deste controle."));
        } else {
            ControlAction action = actions.get(step);
            stepLabel.setText(UiText.text("Etapa " + (step + 1) + " de " + actions.size()));
            prompt.setText(UiText.text("Pressione o botão, eixo ou direcional para: " + action.label()));
        }
        StringBuilder text = new StringBuilder();
        for (ControlAction action : actions) {
            PadControl control = (standardized ? working.standard() : working.raw()).get(action);
            text.append(String.format("%-16s %s%n", action.label(), control == null ? "—" : control.label()));
        }
        captured.setText(text.toString());
    }

    private void save() {
        ControlSettings.Device device = (ControlSettings.Device) devices.getSelectedItem();
        if (device == null) {
            hint.setText(UiText.text("Conecte um controle antes de salvar."));
            return;
        }
        try {
            settings.setBindings(null, 1, device, working);
            controller.saveSettings(settings);
            dispose();
        } catch (IOException e) {
            JOptionPane.showMessageDialog(this, e.getMessage(), "Não foi possível salvar o perfil",
                    JOptionPane.ERROR_MESSAGE);
        }
    }

    private static void addButton(JPanel panel, String text, Runnable action) {
        JButton button = new JButton(text);
        button.addActionListener(event -> action.run());
        panel.add(button);
    }
}
