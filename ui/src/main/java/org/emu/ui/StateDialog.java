// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.RomImage;

import javax.swing.ImageIcon;
import javax.swing.JComboBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import java.awt.BorderLayout;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;

final class StateDialog {
    record Selection(int slot, boolean restore) { }

    static Selection choose(JFrame owner, GameFiles files, RomImage game) {
        JComboBox<String> names = new JComboBox<>();
        names.addItem(UiText.text("Automático"));
        for (int i = 1; i <= GameFiles.SLOT_COUNT; i++) {
            names.addItem("Slot " + i);
        }
        names.setSelectedIndex(1);
        JLabel preview = new JLabel();
        var panel = new JPanel(new BorderLayout(10, 8));
        panel.add(names, BorderLayout.NORTH);
        panel.add(preview, BorderLayout.CENTER);
        names.addActionListener(event -> updatePreview(preview, files, game, names.getSelectedIndex()));
        updatePreview(preview, files, game, names.getSelectedIndex());
        String save = UiText.text("Salvar");
        String load = UiText.text("Carregar");
        while (true) {
            int choice = JOptionPane.showOptionDialog(owner, panel, UiText.text("Estados salvos"),
                    JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null,
                    new String[] {save, load, UiText.text("Cancelar")}, save);
            int slot = names.getSelectedIndex();
            if (choice == 1 && !files.exists(game, slot)) {
                JOptionPane.showMessageDialog(owner, UiText.text("O slot está vazio."));
            } else if (choice == 0 && files.exists(game, slot)
                    && JOptionPane.showConfirmDialog(owner, UiText.text("Substituir o estado deste slot?"),
                    UiText.text("Estados salvos"), JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) {
                // Keep the selector open.
            } else {
                return choice == 0 || choice == 1 ? new Selection(slot, choice == 1) : null;
            }
        }
    }

    private static void updatePreview(JLabel label, GameFiles files, RomImage game, int slot) {
        label.setIcon(null);
        try {
            if (!files.exists(game, slot)) {
                label.setText(UiText.text("Slot vazio"));
                return;
            }
            var saved = files.preview(game, slot);
            var image = new BufferedImage(GameFiles.THUMBNAIL_WIDTH, GameFiles.THUMBNAIL_HEIGHT, BufferedImage.TYPE_INT_ARGB);
            image.setRGB(0, 0, image.getWidth(), image.getHeight(), saved.thumbnail(), 0, image.getWidth());
            label.setIcon(new ImageIcon(image));
            var date = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withLocale(UiText.locale())
                    .withZone(ZoneId.systemDefault());
            label.setText(date.format(saved.timestamp()));
        } catch (IOException e) {
            label.setText(UiText.text("Estado incompatível ou corrompido"));
        }
    }

    private StateDialog() { }
}
