package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.GraphicsQuality;

import javax.swing.BorderFactory;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JTextArea;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;

/** Modal dialog for advanced per-console and per-game graphics quality configuration. */
final class QualityDialog {
    record Result(GraphicsQuality.Settings settings, boolean perGame, boolean clearGameOverride) {}

    private QualityDialog() { }

    static Result show(JFrame owner, ConsoleType type, GraphicsQuality.Policy policy, String gameName,
            GraphicsQuality.Settings initial, boolean hasGameOverride) {
        JDialog dialog = new JDialog(owner, UiText.text("Qualidade gráfica") + " — " + type, true);
        JPanel root = new JPanel(new BorderLayout(10, 10));
        root.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));

        JTextArea warning = new JTextArea(UiText.text(GraphicsQuality.PERFORMANCE_WARNING));
        warning.setEditable(false);
        warning.setLineWrap(true);
        warning.setWrapStyleWord(true);
        warning.setOpaque(false);
        root.add(warning, BorderLayout.NORTH);

        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 4, 4, 4);
        gbc.anchor = GridBagConstraints.WEST;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        int row = 0;

        String[] presetLabels = {
                UiText.text("Original"),
                UiText.text("Melhorada"),
                UiText.text("Alta")
        };
        JComboBox<String> presetBox = new JComboBox<>(presetLabels);
        presetBox.setSelectedIndex(initial.preset().ordinal());
        addRow(form, gbc, row++, new JLabel(UiText.text("Preset")), presetBox);

        // 2D controls
        String[] upLabels = {
                UiText.text("Nenhum (Original)"),
                UiText.text("Scale2x / EPX"),
                UiText.text("Ampliação suavizada de bordas 2×")
        };
        JComboBox<String> upscalerBox = new JComboBox<>(upLabels);
        upscalerBox.setSelectedIndex(initial.upscaler2d().ordinal());

        String[] overlayLabels = {
                UiText.text("Nenhum"),
                "Scanlines",
                UiText.text("Grade de LCD"),
                "CRT"
        };
        JComboBox<String> overlayBox = new JComboBox<>(overlayLabels);
        overlayBox.setSelectedIndex(initial.overlay().ordinal());

        JCheckBox bilinear = new JCheckBox(UiText.text("Filtro bilinear"), initial.bilinear());
        JCheckBox integerScale = new JCheckBox(UiText.text("Escala inteira"), initial.integerScale());

        // 3D controls (active when a 3D console is enabled by policy)
        JComboBox<String> scale3dBox = new JComboBox<>(new String[]{"1× (Original)", "2× (Alta resolução)"});
        scale3dBox.setSelectedIndex(initial.internalScale3d() >= 2 ? 1 : 0);
        JCheckBox texFilter3d = new JCheckBox(UiText.text("Filtragem de texturas 3D"), initial.textureFiltering3d());
        JCheckBox aa3d = new JCheckBox(UiText.text("Suavização de bordas (AA)"), initial.antiAliasing3d());
        JCheckBox wideN64 = new JCheckBox(UiText.text("Tela larga 16:9"), initial.widescreenN64());

        if (policy.mode() == GraphicsQuality.Mode.TWO_D) {
            addRow(form, gbc, row++, new JLabel(UiText.text("Ampliação de pixel art")), upscalerBox);
            addRow(form, gbc, row++, new JLabel(UiText.text("Efeito de tela")), overlayBox);
            addSpan(form, gbc, row++, bilinear);
            addSpan(form, gbc, row++, integerScale);
        } else {
            addRow(form, gbc, row++, new JLabel(UiText.text("Resolução interna")), scale3dBox);
            addSpan(form, gbc, row++, texFilter3d);
            addSpan(form, gbc, row++, aa3d);
            if (type == ConsoleType.N64) {
                addSpan(form, gbc, row++, wideN64);
            }
            addSpan(form, gbc, row++, bilinear);
        }

        JCheckBox autoDowngrade = new JCheckBox(
                UiText.text("Reduzir qualidade automaticamente quando o FPS cair"),
                initial.autoDowngrade());
        addSpan(form, gbc, row++, autoDowngrade);

        presetBox.addActionListener(e -> {
            GraphicsQuality.Preset chosen = GraphicsQuality.Preset.values()[presetBox.getSelectedIndex()];
            GraphicsQuality.Settings s = GraphicsQuality.forPreset(chosen, type, false);
            upscalerBox.setSelectedIndex(s.upscaler2d().ordinal());
            overlayBox.setSelectedIndex(s.overlay().ordinal());
            bilinear.setSelected(s.bilinear());
            integerScale.setSelected(s.integerScale());
            scale3dBox.setSelectedIndex(s.internalScale3d() >= 2 ? 1 : 0);
            texFilter3d.setSelected(s.textureFiltering3d());
            aa3d.setSelected(s.antiAliasing3d());
            wideN64.setSelected(s.widescreenN64());
        });

        JRadioButton scopeConsole = new JRadioButton(UiText.text("Salvar para o console ") + type, !hasGameOverride);
        JRadioButton scopeGame = new JRadioButton(
                UiText.text("Salvar apenas para este jogo") + (gameName == null ? "" : " (" + gameName + ")"),
                hasGameOverride);
        scopeGame.setEnabled(gameName != null);
        ButtonGroup scopes = new ButtonGroup();
        scopes.add(scopeConsole);
        scopes.add(scopeGame);
        addSpan(form, gbc, row++, scopeConsole);
        addSpan(form, gbc, row++, scopeGame);

        root.add(form, BorderLayout.CENTER);

        Result[] out = new Result[1];
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        if (hasGameOverride) {
            JButton resetGame = new JButton(UiText.text("Usar padrão do console"));
            resetGame.addActionListener(e -> {
                out[0] = new Result(initial, false, true);
                dialog.dispose();
            });
            actions.add(resetGame);
        }
        JButton cancel = new JButton(UiText.text("Cancelar"));
        cancel.addActionListener(e -> dialog.dispose());
        JButton save = new JButton(UiText.text("Aplicar"));
        save.addActionListener(e -> {
            GraphicsQuality.Settings configured = new GraphicsQuality.Settings(
                    GraphicsQuality.Preset.values()[presetBox.getSelectedIndex()],
                    GraphicsQuality.Upscaler2D.values()[upscalerBox.getSelectedIndex()],
                    bilinear.isSelected(),
                    integerScale.isSelected(),
                    GraphicsQuality.Overlay.values()[overlayBox.getSelectedIndex()],
                    scale3dBox.getSelectedIndex() == 1 ? 2 : 1,
                    texFilter3d.isSelected(),
                    aa3d.isSelected(),
                    type == ConsoleType.N64 && wideN64.isSelected(),
                    autoDowngrade.isSelected()
            );
            out[0] = new Result(configured, scopeGame.isSelected(), false);
            dialog.dispose();
        });
        actions.add(cancel);
        actions.add(save);
        root.add(actions, BorderLayout.SOUTH);

        dialog.setContentPane(root);
        dialog.pack();
        dialog.setLocationRelativeTo(owner);
        dialog.setVisible(true);
        return out[0];
    }

    private static void addRow(JPanel panel, GridBagConstraints gbc, int row, JLabel label, java.awt.Component field) {
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 1; gbc.weightx = 0;
        panel.add(label, gbc);
        gbc.gridx = 1; gbc.weightx = 1;
        panel.add(field, gbc);
    }

    private static void addSpan(JPanel panel, GridBagConstraints gbc, int row, java.awt.Component comp) {
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2; gbc.weightx = 1;
        panel.add(comp, gbc);
    }
}
