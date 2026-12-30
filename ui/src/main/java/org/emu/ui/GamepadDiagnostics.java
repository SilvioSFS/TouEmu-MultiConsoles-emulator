// SPDX-License-Identifier: MIT
package org.emu.ui;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.Timer;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.List;
import java.util.Objects;

/** Real time view of a connected controller, with a copyable text report. */
final class GamepadDiagnostics extends JDialog {
    private final InputController controller;
    private final JComboBox<ControlSettings.Device> devices = new JComboBox<>();
    private final JTextArea report = new JTextArea(20, 58);
    private final JLabel hint = new JLabel();
    private final Timer timer = new Timer(50, event -> refresh());
    private List<ControlSettings.Device> available = List.of();
    private String selectedKey;

    GamepadDiagnostics(JFrame owner, InputController controller) {
        super(owner, "Diagnóstico do controle", true);
        this.controller = controller;
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);

        report.setEditable(false);
        report.setFont(new Font(Font.MONOSPACED, Font.PLAIN, report.getFont().getSize()));
        report.setLineWrap(false);

        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEADING));
        top.add(new JLabel("Controle"));
        top.add(devices);
        devices.addActionListener(event -> {
            ControlSettings.Device device = (ControlSettings.Device) devices.getSelectedItem();
            if (device != null) {
                selectedKey = device.key();
            }
        });

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.TRAILING));
        JButton copy = new JButton("Copiar relatório");
        copy.addActionListener(event -> copyReport());
        JButton close = new JButton("Fechar");
        close.addActionListener(event -> dispose());
        actions.add(copy);
        actions.add(close);

        JPanel content = new JPanel(new BorderLayout(0, 8));
        content.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
        content.add(top, BorderLayout.NORTH);
        content.add(new JScrollPane(report), BorderLayout.CENTER);
        hint.setPreferredSize(new Dimension(1, 21));
        JPanel south = new JPanel(new BorderLayout());
        south.add(hint, BorderLayout.CENTER);
        south.add(actions, BorderLayout.SOUTH);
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
        refresh();
        timer.start();
        try {
            setVisible(true);
        } finally {
            timer.stop();
        }
    }

    private void refresh() {
        List<ControlSettings.Device> devicesFound = controller.gamepads().stream()
                .map(GamepadBackend.Gamepad::device).toList();
        if (!devicesFound.equals(available)) {
            available = devicesFound;
            devices.removeAllItems();
            for (ControlSettings.Device device : devicesFound) {
                devices.addItem(device);
            }
            for (int index = 0; index < devices.getItemCount(); index++) {
                if (Objects.equals(devices.getItemAt(index).key(), selectedKey)) {
                    devices.setSelectedIndex(index);
                    break;
                }
            }
        }
        GamepadBackend.Gamepad pad = selected();
        if (pad == null) {
            report.setText(UiText.text("Nenhum controle conectado. Conecte por USB ou Bluetooth; esta tela atualiza sozinha."));
        } else {
            selectedKey = pad.device().key();
            report.setText(formatReport(pad, controller.assignedPlayerLabel(pad), controller.hasSavedProfile(pad)));
        }
    }

    private GamepadBackend.Gamepad selected() {
        String key = selectedKey;
        if (key == null) {
            return controller.gamepads().stream().findFirst().orElse(null);
        }
        return controller.gamepads().stream()
                .filter(pad -> pad.device().key().equals(key)).findFirst()
                .orElseGet(() -> controller.gamepads().stream().findFirst().orElse(null));
    }

    static String formatReport(GamepadBackend.Gamepad pad, String assignedPlayer, boolean hasSavedProfile) {
        StringBuilder text = new StringBuilder();
        text.append("Nome:            ").append(pad.device().name()).append('\n');
        text.append("Tipo detectado:  ").append(pad.family()).append('\n');
        text.append("Modo / Dica:     ").append(GamepadBackend.modeHint(pad)).append('\n');
        text.append("Conexão:         ").append(switch (pad.connection()) {
            case WIRED -> "USB (com fio)";
            case WIRELESS -> "Bluetooth (sem fio)";
            case UNKNOWN -> "desconhecida";
        }).append('\n');
        text.append("Instância SDL:   ").append(Integer.toUnsignedString(pad.id())).append('\n');
        text.append("VID:PID:         ").append(GamepadBackend.formatVidPid(pad.guid())).append('\n');
        text.append("GUID:            ").append(pad.guid()).append('\n');
        text.append("Chave do perfil: ").append(pad.device().key()).append('\n');
        text.append("Jogador:         ").append(assignedPlayer == null || assignedPlayer.isBlank() ? "Automático (Jogador 1)" : assignedPlayer).append('\n');
        text.append("Perfil ativo:    ").append(hasSavedProfile ? "Personalizado (salvo)" : "Padrão").append('\n');
        text.append("Mapeamento SDL:  ").append(pad.standardized() ? "padrão da biblioteca" : "genérico (bruto)").append('\n');
        text.append("Vibração:        ").append(pad.rumble() ? "suportada" : "não suportada").append('\n');
        text.append("Bateria:         ").append(pad.batteryPercent() < 0 ? "desconhecida"
                : pad.batteryPercent() + "%" + (pad.charging() ? " (carregando)" : "")).append("\n\n");

        StringBuilder buttons = new StringBuilder();
        StringBuilder hats = new StringBuilder();
        for (PadControl control : pad.digital()) {
            if (control.kind() == PadControl.Kind.BUTTON) {
                buttons.append(control.index()).append(' ');
            } else {
                hats.append(control.label()).append("  ");
            }
        }
        text.append("Botões pressionados: ").append(buttons.isEmpty() ? "—" : buttons.toString().strip()).append('\n');
        text.append("Direcional:          ").append(hats.isEmpty() ? "—" : hats.toString().strip()).append("\n\n");

        text.append("Eixos:\n");
        float[] axes = pad.axes();
        if (axes.length == 0) {
            text.append("  (o controle não reporta eixos)\n");
        }
        for (int i = 0; i < axes.length; i++) {
            boolean trigger = i < Integer.SIZE && (pad.triggerAxes() & (1 << i)) != 0;
            text.append(String.format("  eixo %d: %+.3f%s%n", i, axes[i], trigger ? "  (gatilho analógico)" : ""));
        }
        return text.toString();
    }

    private void copyReport() {
        Toolkit.getDefaultToolkit().getSystemClipboard()
                .setContents(new StringSelection(report.getText()), null);
        hint.setText(UiText.text("Relatório copiado para a área de transferência."));
    }
}
