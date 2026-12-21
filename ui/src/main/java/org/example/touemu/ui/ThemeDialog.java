package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.VisualGeneration;
import org.example.touemu.ui.RetroTheme.Role;

import javax.swing.BorderFactory;
import javax.swing.DefaultListCellRenderer;
import javax.swing.JButton;
import javax.swing.JColorChooser;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JSlider;
import javax.swing.JTextField;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.FlowLayout;
import java.awt.GridLayout;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Locale;
import java.util.function.Consumer;

final class ThemeDialog extends JDialog {
    private final JComboBox<ConsoleType> consoles = new JComboBox<>(ConsoleType.values());
    private final JComboBox<ThemeFiles.Entry> choices = new JComboBox<>();
    private final ThemeFiles files;
    private final DesktopSettings settings;

    ThemeDialog(JFrame owner, ThemeFiles files, DesktopSettings settings, ConsoleType current,
                Consumer<String> warning, Consumer<ConsoleType> applied) {
        super(owner, UiText.text("Temas por console"), true);
        this.files = files;
        this.settings = settings;
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);

        consoles.setRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                                                          boolean selected, boolean focus) {
                Object label = value instanceof ConsoleType c ? c.displayName() : value;
                return super.getListCellRendererComponent(list, label, index, selected, focus);
            }
        });
        choices.setRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                                                          boolean selected, boolean focus) {
                String text = value instanceof ThemeFiles.Entry entry ? displayName(entry) : "";
                JLabel label = (JLabel) super.getListCellRendererComponent(list, text, index, selected, focus);
                label.putClientProperty("html.disable", true);
                return label;
            }
        });
        files.entries(warning).forEach(choices::addItem);
        if (current != null) {
            consoles.setSelectedItem(current);
        }
        consoles.addActionListener(event -> selectAssigned());
        selectAssigned();

        JPanel fields = new JPanel(new GridLayout(2, 2, 10, 8));
        addField(fields, "Console", consoles);
        addField(fields, "Tema", choices);
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.TRAILING));
        addButton(actions, "Editar cores…", this::edit);
        addButton(actions, "Importar JSON…", this::importTheme);
        addButton(actions, "Exportar JSON…", this::exportTheme);
        addButton(actions, "Aplicar", () -> {
            ConsoleType console = selectedConsole();
            settings.set(ThemeFiles.key(console), selectedEntry().id());
            applied.accept(console);
        });
        addButton(actions, "Fechar", this::dispose);

        JPanel content = new JPanel(new BorderLayout(0, 12));
        content.setBorder(BorderFactory.createEmptyBorder(14, 14, 10, 14));
        content.add(fields, BorderLayout.CENTER);
        content.add(actions, BorderLayout.SOUTH);
        setContentPane(content);
        pack();
        setLocationRelativeTo(owner);
    }

    private void selectAssigned() {
        String id = ThemeFiles.selectedId(selectedConsole(), settings);
        for (int i = 0; i < choices.getItemCount(); i++) {
            if (choices.getItemAt(i).id().equals(id)) {
                choices.setSelectedIndex(i);
                return;
            }
        }
        choices.setSelectedItem(ThemeFiles.BUILTIN);
    }

    private void edit() {
        var entry = selectedEntry();
        RetroTheme base = entry.theme().appearance(selectedConsole());
        EnumMap<Role, Color> overrides = new EnumMap<>(Role.class);
        overrides.putAll(entry.theme().colors());
        String name = entry.theme().name();
        JTextField title = new JTextField(name.length() <= 52 ? name + UiText.text(" (cópia)") : name, 28);
        JPanel naming = new JPanel(new FlowLayout(FlowLayout.LEADING, 8, 4));
        addField(naming, "Nome do tema", title);
        JPanel palette = new JPanel(new GridLayout(0, 4, 12, 5));
        for (Role role : Role.values()) {
            JButton swatch = new JButton();
            styleSwatch(swatch, base.color(role));
            swatch.addActionListener(event -> {
                Color chosen = JColorChooser.showDialog(swatch, UiText.text(role.label), swatch.getBackground());
                if (chosen != null) {
                    Color result = new Color(chosen.getRGB());
                    if (result.equals(base.color(role)) && !entry.theme().colors().containsKey(role)) {
                        overrides.remove(role);
                    } else {
                        overrides.put(role, result);
                    }
                    styleSwatch(swatch, result);
                }
            });
            addField(palette, role.label, swatch);
        }
        JPanel visualPanel = new JPanel(new GridLayout(0, 4, 8, 4));
        visualPanel.setBorder(BorderFactory.createTitledBorder(UiText.text("Nível de geração visual")));
        VisualGeneration.Style baseStyle = entry.theme().visual() != null
                ? entry.theme().visual() : VisualGeneration.forConsole(selectedConsole());
        String[] genLabels = new String[VisualGeneration.Level.values().length];
        for (int i = 0; i < genLabels.length; i++) genLabels[i] = VisualGeneration.Level.values()[i].label();
        JComboBox<String> genBox = new JComboBox<>(genLabels);
        genBox.setSelectedIndex(Math.max(0, Math.min(genLabels.length - 1, baseStyle.generation() - 1)));
        String[] fontLabels = new String[VisualGeneration.FontStyle.values().length];
        for (int i = 0; i < fontLabels.length; i++) fontLabels[i] = VisualGeneration.FontStyle.values()[i].label();
        JComboBox<String> fontBox = new JComboBox<>(fontLabels);
        fontBox.setSelectedIndex(baseStyle.fontStyle().ordinal());
        JSlider sPixel = new JSlider(0, 100, Math.round(baseStyle.pixelation() * 100));
        JSlider sDepth = new JSlider(0, 100, Math.round(baseStyle.depth() * 100));
        JSlider sBevel = new JSlider(0, 100, Math.round(baseStyle.bevel() * 100));
        JSlider sShadow = new JSlider(0, 100, Math.round(baseStyle.shadow() * 100));
        JSlider sGloss = new JSlider(0, 100, Math.round(baseStyle.gloss() * 100));
        JSlider sAnim = new JSlider(0, 100, Math.round(baseStyle.animation() * 100));
        genBox.addActionListener(e -> {
            VisualGeneration.Style preset = VisualGeneration.Level.values()[genBox.getSelectedIndex()].style();
            sPixel.setValue(Math.round(preset.pixelation() * 100));
            sDepth.setValue(Math.round(preset.depth() * 100));
            sBevel.setValue(Math.round(preset.bevel() * 100));
            sShadow.setValue(Math.round(preset.shadow() * 100));
            sGloss.setValue(Math.round(preset.gloss() * 100));
            sAnim.setValue(Math.round(preset.animation() * 100));
            fontBox.setSelectedIndex(preset.fontStyle().ordinal());
        });
        addField(visualPanel, "Geração", genBox);
        addField(visualPanel, "Fonte", fontBox);
        addField(visualPanel, "Pixelação", sPixel);
        addField(visualPanel, "Profundidade", sDepth);
        addField(visualPanel, "Bisel", sBevel);
        addField(visualPanel, "Sombra", sShadow);
        addField(visualPanel, "Brilho", sGloss);
        addField(visualPanel, "Animação", sAnim);

        JPanel form = new JPanel(new BorderLayout(0, 8));
        form.add(naming, BorderLayout.NORTH);
        form.add(palette, BorderLayout.CENTER);
        form.add(visualPanel, BorderLayout.SOUTH);
        while (JOptionPane.showConfirmDialog(this, form, UiText.text("Editar cores do tema"),
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION) {
            try {
                VisualGeneration.Style editedStyle = new VisualGeneration.Style(
                        genBox.getSelectedIndex() + 1,
                        sPixel.getValue() / 100f,
                        sDepth.getValue() / 100f,
                        sBevel.getValue() / 100f,
                        sShadow.getValue() / 100f,
                        sGloss.getValue() / 100f,
                        VisualGeneration.FontStyle.values()[fontBox.getSelectedIndex()],
                        sAnim.getValue() / 100f
                );
                addChoice(files.add(entry.theme().withColorsAndVisual(title.getText(), overrides, editedStyle)));
                return;
            } catch (IOException e) {
                showError(e);
            }
        }
    }

    private void importTheme() {
        JFileChooser chooser = chooser("Importar JSON…");
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            try {
                addChoice(files.add(ThemeFiles.read(chooser.getSelectedFile().toPath())));
            } catch (IOException e) {
                showError(e);
            }
        }
    }

    private void exportTheme() {
        JFileChooser chooser = chooser("Exportar JSON…");
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        Path path = chooser.getSelectedFile().toPath();
        if (!path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json")) {
            path = path.resolveSibling(path.getFileName() + ".json");
        }
        if (Files.exists(path) && JOptionPane.showConfirmDialog(this, UiText.text("O arquivo já existe. Substituir?"),
                UiText.text("Temas por console"), JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) {
            return;
        }
        try {
            ThemeFiles.write(path, selectedEntry().theme());
        } catch (IOException e) {
            showError(e);
        }
    }

    private void addChoice(ThemeFiles.Entry entry) {
        choices.addItem(entry);
        choices.setSelectedItem(entry);
        pack();
    }

    private ConsoleType selectedConsole() {
        return (ConsoleType) consoles.getSelectedItem();
    }

    private ThemeFiles.Entry selectedEntry() {
        return (ThemeFiles.Entry) choices.getSelectedItem();
    }

    private void showError(IOException e) {
        JOptionPane.showMessageDialog(this, UiText.text(e.getMessage()), UiText.text("Temas por console"),
                JOptionPane.ERROR_MESSAGE);
    }

    private String displayName(ThemeFiles.Entry entry) {
        if (!entry.equals(ThemeFiles.BUILTIN)) return entry.theme().name();
        return UiText.text(selectedConsole().experimental() ? "Retrô" : "Retrô (padrão)");
    }

    private static JFileChooser chooser(String title) {
        var chooser = new JFileChooser();
        chooser.setDialogTitle(UiText.text(title));
        chooser.setFileFilter(new FileNameExtensionFilter("JSON (*.json)", "json"));
        return chooser;
    }

    private static void addField(JPanel panel, String title, Component component) {
        JLabel label = new JLabel(UiText.text(title));
        label.setLabelFor(component);
        panel.add(label);
        panel.add(component);
    }

    private static void addButton(JPanel panel, String title, Runnable action) {
        JButton button = new JButton(UiText.text(title));
        button.addActionListener(event -> action.run());
        panel.add(button);
    }

    private static void styleSwatch(JButton swatch, Color color) {
        swatch.setText(ThemeFiles.hex(color));
        swatch.setOpaque(true);
        swatch.setBackground(color);
        swatch.setForeground(RetroTheme.readable(Color.WHITE, color, 4.5));
    }
}
