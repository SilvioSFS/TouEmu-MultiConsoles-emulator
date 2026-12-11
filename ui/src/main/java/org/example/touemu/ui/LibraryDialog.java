package org.example.touemu.ui;

import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.io.IOException;
import java.util.Locale;
import java.util.function.Consumer;

final class LibraryDialog extends JDialog {
    private final GameLibrary library;
    private final DefaultListModel<GameLibrary.Entry> model = new DefaultListModel<>();
    private final JList<GameLibrary.Entry> games = new JList<>(model);
    private final JTextField search = new JTextField(24);
    private final JCheckBox favorites = new JCheckBox("Só favoritos");
    private final JButton favorite = new JButton("Favorito");

    LibraryDialog(JFrame owner, GameLibrary library, Consumer<GameLibrary.Entry> open, Runnable add) {
        super(owner, "Biblioteca de jogos", true);
        this.library = library;
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        games.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        games.setCellRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                                                          boolean selected, boolean focus) {
                var game = (GameLibrary.Entry) value;
                String name = game == null ? "" : (game.favorite() ? "★  " : "") + game.name() + "  ·  "
                        + game.console() + "  ·  " + playedTime(game.playedMillis());
                JLabel label = (JLabel) super.getListCellRendererComponent(list, name, index, selected, focus);
                label.putClientProperty("html.disable", true);
                return label;
            }
        });
        JPanel filters = new JPanel(new FlowLayout(FlowLayout.LEADING));
        var label = new JLabel("Buscar");
        label.setLabelFor(search);
        filters.add(label);
        filters.add(search);
        filters.add(favorites);
        add(filters, BorderLayout.NORTH);
        JScrollPane scroll = new JScrollPane(games);
        scroll.setPreferredSize(new Dimension(540, 290));
        add(scroll, BorderLayout.CENTER);
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.TRAILING));
        var openButton = new JButton("Abrir jogo");
        var addButton = new JButton("Adicionar jogo…");
        actions.add(favorite);
        actions.add(addButton);
        actions.add(openButton);
        add(actions, BorderLayout.SOUTH);
        favorite.addActionListener(event -> toggleFavorite());
        openButton.addActionListener(event -> {
            GameLibrary.Entry selected = games.getSelectedValue();
            if (selected != null) {
                dispose();
                open.accept(selected);
            }
        });
        addButton.addActionListener(event -> {
            dispose();
            add.run();
        });
        games.addListSelectionListener(event -> {
            GameLibrary.Entry selected = games.getSelectedValue();
            favorite.setEnabled(selected != null);
            openButton.setEnabled(selected != null);
            favorite.setText(UiText.text(selected != null && selected.favorite() ? "Remover favorito" : "Marcar favorito"));
        });
        search.getDocument().addDocumentListener(new DocumentListener() {
            public void insertUpdate(DocumentEvent event) { refresh(); }
            public void removeUpdate(DocumentEvent event) { refresh(); }
            public void changedUpdate(DocumentEvent event) { refresh(); }
        });
        favorites.addActionListener(event -> refresh());
        openButton.setEnabled(false);
        favorite.setEnabled(false);
        refresh();
        UiText.translate(this);
        pack();
        setLocationRelativeTo(owner);
    }

    private void toggleFavorite() {
        GameLibrary.Entry selected = games.getSelectedValue();
        if (selected != null) {
            try {
                library.favorite(selected, !selected.favorite());
                refresh();
            } catch (IOException e) {
                JOptionPane.showMessageDialog(this, e.getMessage(), UiText.text("Biblioteca de jogos"), JOptionPane.ERROR_MESSAGE);
            }
        }
    }

    private void refresh() {
        GameLibrary.Entry selected = games.getSelectedValue();
        var term = search.getText().strip().toLowerCase(Locale.ROOT);
        model.clear();
        for (GameLibrary.Entry entry : library.recent()) {
            if ((!favorites.isSelected() || entry.favorite())
                    && (entry.name() + " " + entry.console()).toLowerCase(Locale.ROOT).contains(term)) {
                model.addElement(entry);
                if (selected != null && selected.id().equals(entry.id())) {
                    games.setSelectedIndex(model.size() - 1);
                }
            }
        }
        if (games.isSelectionEmpty() && !model.isEmpty()) {
            games.setSelectedIndex(0);
        }
    }

    private static String playedTime(long millis) {
        long seconds = millis / 1000;
        return seconds >= 3600 ? "%dh %02dm".formatted(seconds / 3600, seconds / 60 % 60)
                : "%dm %02ds".formatted(seconds / 60, seconds % 60);
    }
}
