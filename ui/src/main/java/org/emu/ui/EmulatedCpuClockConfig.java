// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.Console;
import org.emu.core.ConsoleClock;
import org.emu.core.ConsoleType;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JSlider;
import javax.swing.JSpinner;
import javax.swing.JTextArea;
import javax.swing.SpinnerNumberModel;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.util.Locale;

/**
 * Per-console and per-game configuration &amp; Swing dialog for Marco A6 optional performance mode
 * ("Relógio da CPU emulada", 25%..100%, default 100% / OFF) for Nintendo GameCube and Nintendo 3DS.
 */
final class EmulatedCpuClockConfig {
    enum GameOverrideMode {
        INHERIT("Seguir padrão do console"),
        OFF("Desligado neste jogo (100% fiel ao hardware)"),
        ON("Personalizar para este jogo (25%–100%)");

        private final String label;
        GameOverrideMode(String label) { this.label = label; }
        String label() { return label; }
    }

    private EmulatedCpuClockConfig() {}

    /**
     * Resolves the effective emulated CPU clock percentage (25..100) for a console &amp; optional game ID.
     * Always returns 100 for consoles that do not support the override, and defaults to 100 (OFF).
     */
    static int resolveEffectivePercent(DesktopSettings settings, ConsoleType type, String gameId) {
        if (settings == null || !ConsoleClock.supportsClockOverride(type)) {
            return ConsoleClock.DEFAULT_CLOCK_PERCENT;
        }
        if (gameId != null && !gameId.isBlank()) {
            GameOverrideMode mode = readGameMode(settings, gameId);
            if (mode == GameOverrideMode.OFF) {
                return ConsoleClock.DEFAULT_CLOCK_PERCENT;
            }
            if (mode == GameOverrideMode.ON) {
                return readGamePercent(settings, gameId);
            }
        }
        boolean consoleEnabled = isConsoleOverrideEnabled(settings, type);
        int consolePct = readConsolePercent(settings, type);
        return ConsoleClock.normalizeClockPercent(consoleEnabled, consolePct);
    }

    static boolean isConsoleOverrideEnabled(DesktopSettings settings, ConsoleType type) {
        if (settings == null || !ConsoleClock.supportsClockOverride(type)) return false;
        return settings.flag(ConsoleClock.consoleClockEnabledKey(type), false);
    }

    static int readConsolePercent(DesktopSettings settings, ConsoleType type) {
        if (settings == null || !ConsoleClock.supportsClockOverride(type)) return ConsoleClock.DEFAULT_CLOCK_PERCENT;
        return settings.number(ConsoleClock.consoleClockPercentKey(type),
                ConsoleClock.DEFAULT_CLOCK_PERCENT,
                ConsoleClock.MIN_CLOCK_PERCENT, ConsoleClock.MAX_CLOCK_PERCENT);
    }

    static GameOverrideMode readGameMode(DesktopSettings settings, String gameId) {
        if (settings == null || gameId == null || gameId.isBlank()) return GameOverrideMode.INHERIT;
        return settings.option(ConsoleClock.gameClockOverrideKey(gameId), GameOverrideMode.INHERIT);
    }

    static int readGamePercent(DesktopSettings settings, String gameId) {
        if (settings == null || gameId == null || gameId.isBlank()) return ConsoleClock.DEFAULT_CLOCK_PERCENT;
        return settings.number(ConsoleClock.gameClockPercentKey(gameId),
                ConsoleClock.DEFAULT_CLOCK_PERCENT,
                ConsoleClock.MIN_CLOCK_PERCENT, ConsoleClock.MAX_CLOCK_PERCENT);
    }

    static void saveConsoleSetting(DesktopSettings settings, ConsoleType type, boolean enabled, int percent) {
        if (settings == null || !ConsoleClock.supportsClockOverride(type)) return;
        int clamped = ConsoleClock.clampClockPercent(percent);
        boolean effectiveEnabled = enabled && clamped < ConsoleClock.DEFAULT_CLOCK_PERCENT;
        settings.set(ConsoleClock.consoleClockEnabledKey(type), effectiveEnabled);
        settings.set(ConsoleClock.consoleClockPercentKey(type), clamped);
    }

    static void saveGameSetting(DesktopSettings settings, String gameId, GameOverrideMode mode, int percent) {
        if (settings == null || gameId == null || gameId.isBlank()) return;
        GameOverrideMode safeMode = mode == null ? GameOverrideMode.INHERIT : mode;
        int clamped = ConsoleClock.clampClockPercent(percent);
        if (safeMode == GameOverrideMode.ON && clamped >= ConsoleClock.DEFAULT_CLOCK_PERCENT) {
            safeMode = GameOverrideMode.OFF;
        }
        if (safeMode == GameOverrideMode.INHERIT) {
            settings.remove(ConsoleClock.gameClockOverrideKey(gameId));
            settings.remove(ConsoleClock.gameClockPercentKey(gameId));
        } else {
            settings.set(ConsoleClock.gameClockOverrideKey(gameId), safeMode.name());
            settings.set(ConsoleClock.gameClockPercentKey(gameId), clamped);
        }
    }

    /** Formats the status bar suffix (" · relógio emulado: N%") when overridden below 100%, or "". */
    static String formatStatusSuffix(Console console) {
        if (console == null || !console.supportsEmulatedCpuClockOverride()) return "";
        int pct = console.emulatedCpuClockPercent();
        return pct < ConsoleClock.DEFAULT_CLOCK_PERCENT
                ? (" · relógio emulado: " + pct + "%")
                : "";
    }

    static String formatEffectiveClockSummary(ConsoleType type, int percent) {
        int clamped = ConsoleClock.clampClockPercent(percent);
        long baseHz = type == ConsoleType.GAMECUBE ? ConsoleClock.GAMECUBE_CPU_HZ : ConsoleClock.N3DS_CPU_HZ;
        double baseMHz = baseHz / 1_000_000.0;
        double effMHz = (baseHz * (clamped / 100.0)) / 1_000_000.0;
        double cpi = type == ConsoleType.GAMECUBE ? ConsoleClock.gameCubeCpi() : ConsoleClock.n3dsCpi();
        return String.format(Locale.ROOT,
                "Frequência efetiva: %.1f MHz / %.1f MHz (%d%%) · CPI atual: %.2f (padrão 1,00)",
                effMHz, baseMHz, clamped, cpi);
    }

    static void showDialog(JFrame owner, DesktopSettings settings, Console activeConsole,
                           String activeGameId, Runnable onApplied) {
        JDialog dialog = new JDialog(owner, UiText.text("Relógio da CPU emulada (GameCube e 3DS)"), true);
        dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);

        JPanel root = new JPanel(new BorderLayout(10, 10));
        root.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));

        // Prominent warning box
        JTextArea warning = new JTextArea(UiText.text(ConsoleClock.CLOCK_OVERRIDE_WARNING));
        warning.setLineWrap(true);
        warning.setWrapStyleWord(true);
        warning.setEditable(false);
        warning.setOpaque(true);
        warning.setBackground(new Color(255, 243, 214));
        warning.setForeground(new Color(120, 62, 0));
        warning.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
        warning.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(205, 130, 30)),
                BorderFactory.createEmptyBorder(8, 10, 8, 10)));
        root.add(warning, BorderLayout.NORTH);

        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));

        // Console selector
        ConsoleType initialConsole = (activeConsole != null && ConsoleClock.supportsClockOverride(activeConsole.type()))
                ? activeConsole.type() : ConsoleType.GAMECUBE;
        JPanel consoleRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        consoleRow.add(new JLabel("Console:"));
        JComboBox<ConsoleType> consoleCombo = new JComboBox<>(new ConsoleType[]{ConsoleType.GAMECUBE, ConsoleType.N3DS});
        consoleCombo.setSelectedItem(initialConsole);
        consoleCombo.setRenderer((list, val, idx, sel, foc) -> new JLabel(
                val == ConsoleType.GAMECUBE ? "Nintendo GameCube (486 MHz)" : "Nintendo 3DS (268,12 MHz)"));
        consoleRow.add(consoleCombo);
        body.add(consoleRow);

        // Section 1: Per-console override
        JPanel consolePanel = new JPanel(new GridBagLayout());
        consolePanel.setBorder(BorderFactory.createTitledBorder("Configuração padrão do console"));
        GridBagConstraints gc = new GridBagConstraints();
        gc.insets = new Insets(4, 6, 4, 6);
        gc.anchor = GridBagConstraints.WEST;
        gc.fill = GridBagConstraints.HORIZONTAL;
        gc.weightx = 1.0;

        JCheckBox consoleEnableCheck = new JCheckBox("Ativar modo desempenho opcional (reduzir relógio da CPU emulada)");
        JSlider consoleSlider = new JSlider(ConsoleClock.MIN_CLOCK_PERCENT, ConsoleClock.MAX_CLOCK_PERCENT, 100);
        consoleSlider.setMajorTickSpacing(25);
        consoleSlider.setMinorTickSpacing(5);
        consoleSlider.setPaintTicks(true);
        consoleSlider.setPaintLabels(true);
        JSpinner consoleSpinner = new JSpinner(new SpinnerNumberModel(100,
                ConsoleClock.MIN_CLOCK_PERCENT, ConsoleClock.MAX_CLOCK_PERCENT, 5));
        JLabel consoleSummary = new JLabel();

        JPanel consolePresets = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        for (int p : ConsoleClock.CLOCK_PERCENT_PRESETS) {
            JButton btn = new JButton(p == 100 ? "100% (Fiel)" : (p + "%"));
            btn.addActionListener(e -> {
                consoleEnableCheck.setSelected(p < 100);
                consoleSlider.setValue(p);
                consoleSpinner.setValue(p);
            });
            consolePresets.add(btn);
        }

        gc.gridx = 0; gc.gridy = 0; gc.gridwidth = 2;
        consolePanel.add(consoleEnableCheck, gc);
        gc.gridy = 1; gc.gridwidth = 1; gc.weightx = 1.0;
        consolePanel.add(consoleSlider, gc);
        gc.gridx = 1; gc.weightx = 0.0;
        consolePanel.add(consoleSpinner, gc);
        gc.gridx = 0; gc.gridy = 2; gc.gridwidth = 2; gc.weightx = 1.0;
        consolePanel.add(consolePresets, gc);
        gc.gridy = 3;
        consolePanel.add(consoleSummary, gc);
        body.add(consolePanel);
        body.add(Box.createVerticalStrut(8));

        // Section 2: Per-game override (active GC/3DS game)
        boolean hasGame = activeConsole != null && ConsoleClock.supportsClockOverride(activeConsole.type())
                && activeGameId != null && !activeGameId.isBlank();
        String gameTitle = hasGame && activeConsole.rom() != null ? activeConsole.rom().fileName() : "(nenhum jogo GC/3DS aberto)";
        JPanel gamePanel = new JPanel(new GridBagLayout());
        gamePanel.setBorder(BorderFactory.createTitledBorder("Configuração somente para este jogo: " + gameTitle));

        JRadioButton rbInherit = new JRadioButton(GameOverrideMode.INHERIT.label());
        JRadioButton rbOff = new JRadioButton(GameOverrideMode.OFF.label());
        JRadioButton rbOn = new JRadioButton(GameOverrideMode.ON.label());
        ButtonGroup gameGroup = new ButtonGroup();
        gameGroup.add(rbInherit);
        gameGroup.add(rbOff);
        gameGroup.add(rbOn);

        JSlider gameSlider = new JSlider(ConsoleClock.MIN_CLOCK_PERCENT, ConsoleClock.MAX_CLOCK_PERCENT, 100);
        gameSlider.setMajorTickSpacing(25);
        gameSlider.setMinorTickSpacing(5);
        gameSlider.setPaintTicks(true);
        gameSlider.setPaintLabels(true);
        JSpinner gameSpinner = new JSpinner(new SpinnerNumberModel(100,
                ConsoleClock.MIN_CLOCK_PERCENT, ConsoleClock.MAX_CLOCK_PERCENT, 5));
        JLabel gameSummary = new JLabel();

        GridBagConstraints gg = new GridBagConstraints();
        gg.insets = new Insets(3, 6, 3, 6);
        gg.anchor = GridBagConstraints.WEST;
        gg.fill = GridBagConstraints.HORIZONTAL;
        gg.weightx = 1.0;
        gg.gridx = 0; gg.gridy = 0; gg.gridwidth = 2;
        gamePanel.add(rbInherit, gg);
        gg.gridy = 1;
        gamePanel.add(rbOff, gg);
        gg.gridy = 2;
        gamePanel.add(rbOn, gg);
        gg.gridy = 3; gg.gridwidth = 1; gg.weightx = 1.0;
        gamePanel.add(gameSlider, gg);
        gg.gridx = 1; gg.weightx = 0.0;
        gamePanel.add(gameSpinner, gg);
        gg.gridx = 0; gg.gridy = 4; gg.gridwidth = 2; gg.weightx = 1.0;
        gamePanel.add(gameSummary, gg);
        body.add(gamePanel);

        // Sync helpers
        Runnable refreshControlStates = () -> {
            ConsoleType selType = (ConsoleType) consoleCombo.getSelectedItem();
            if (selType == null) selType = ConsoleType.GAMECUBE;
            boolean en = consoleEnableCheck.isSelected();
            consoleSlider.setEnabled(en);
            consoleSpinner.setEnabled(en);
            int cPct = en ? consoleSlider.getValue() : 100;
            consoleSummary.setText(formatEffectiveClockSummary(selType, cPct));

            boolean gameMatchesSelectedConsole = hasGame && activeConsole.type() == selType;
            rbInherit.setEnabled(gameMatchesSelectedConsole);
            rbOff.setEnabled(gameMatchesSelectedConsole);
            rbOn.setEnabled(gameMatchesSelectedConsole);
            boolean gCustom = gameMatchesSelectedConsole && rbOn.isSelected();
            gameSlider.setEnabled(gCustom);
            gameSpinner.setEnabled(gCustom);
            if (gameMatchesSelectedConsole) {
                int effGamePct = rbOff.isSelected() ? 100 : (rbOn.isSelected() ? gameSlider.getValue() : cPct);
                gameSummary.setText("Efetivo neste jogo: " + formatEffectiveClockSummary(selType, effGamePct));
            } else {
                gameSummary.setText(hasGame
                        ? "Selecione " + activeConsole.type().name() + " acima para ajustar a exceção deste jogo."
                        : "Abra um jogo de GameCube ou 3DS para configurar uma exceção individual por jogo.");
            }
        };

        Runnable loadConsoleFields = () -> {
            ConsoleType selType = (ConsoleType) consoleCombo.getSelectedItem();
            if (selType == null) selType = ConsoleType.GAMECUBE;
            boolean en = isConsoleOverrideEnabled(settings, selType);
            int pct = readConsolePercent(settings, selType);
            consoleEnableCheck.setSelected(en);
            consoleSlider.setValue(en ? pct : 100);
            consoleSpinner.setValue(en ? pct : 100);

            if (hasGame && activeConsole.type() == selType) {
                GameOverrideMode gm = readGameMode(settings, activeGameId);
                int gp = readGamePercent(settings, activeGameId);
                rbInherit.setSelected(gm == GameOverrideMode.INHERIT);
                rbOff.setSelected(gm == GameOverrideMode.OFF);
                rbOn.setSelected(gm == GameOverrideMode.ON);
                gameSlider.setValue(gp);
                gameSpinner.setValue(gp);
            } else {
                rbInherit.setSelected(true);
                gameSlider.setValue(100);
                gameSpinner.setValue(100);
            }
            refreshControlStates.run();
        };

        consoleCombo.addActionListener(e -> loadConsoleFields.run());
        consoleEnableCheck.addActionListener(e -> {
            if (consoleEnableCheck.isSelected() && consoleSlider.getValue() == 100) {
                consoleSlider.setValue(50);
                consoleSpinner.setValue(50);
            }
            refreshControlStates.run();
        });
        consoleSlider.addChangeListener(e -> {
            if ((Integer) consoleSpinner.getValue() != consoleSlider.getValue()) {
                consoleSpinner.setValue(consoleSlider.getValue());
            }
            refreshControlStates.run();
        });
        consoleSpinner.addChangeListener(e -> {
            int v = (Integer) consoleSpinner.getValue();
            if (consoleSlider.getValue() != v) consoleSlider.setValue(v);
            refreshControlStates.run();
        });
        rbInherit.addActionListener(e -> refreshControlStates.run());
        rbOff.addActionListener(e -> refreshControlStates.run());
        rbOn.addActionListener(e -> {
            if (gameSlider.getValue() == 100) {
                gameSlider.setValue(50);
                gameSpinner.setValue(50);
            }
            refreshControlStates.run();
        });
        gameSlider.addChangeListener(e -> {
            if ((Integer) gameSpinner.getValue() != gameSlider.getValue()) {
                gameSpinner.setValue(gameSlider.getValue());
            }
            refreshControlStates.run();
        });
        gameSpinner.addChangeListener(e -> {
            int v = (Integer) gameSpinner.getValue();
            if (gameSlider.getValue() != v) gameSlider.setValue(v);
            refreshControlStates.run();
        });

        loadConsoleFields.run();
        root.add(body, BorderLayout.CENTER);

        // Bottom buttons
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 4));
        JButton restoreBtn = new JButton("Restaurar 100% (Desligar)");
        restoreBtn.addActionListener(e -> {
            ConsoleType selType = (ConsoleType) consoleCombo.getSelectedItem();
            if (selType == null) selType = ConsoleType.GAMECUBE;
            saveConsoleSetting(settings, selType, false, 100);
            if (hasGame && activeConsole.type() == selType) {
                saveGameSetting(settings, activeGameId, GameOverrideMode.INHERIT, 100);
            }
            if (onApplied != null) onApplied.run();
            dialog.dispose();
        });
        JButton cancelBtn = new JButton("Cancelar");
        cancelBtn.addActionListener(e -> dialog.dispose());
        JButton applyBtn = new JButton("Aplicar");
        applyBtn.addActionListener(e -> {
            ConsoleType selType = (ConsoleType) consoleCombo.getSelectedItem();
            if (selType == null) selType = ConsoleType.GAMECUBE;
            saveConsoleSetting(settings, selType, consoleEnableCheck.isSelected(), consoleSlider.getValue());
            if (hasGame && activeConsole.type() == selType) {
                GameOverrideMode gm = rbOn.isSelected() ? GameOverrideMode.ON
                        : (rbOff.isSelected() ? GameOverrideMode.OFF : GameOverrideMode.INHERIT);
                saveGameSetting(settings, activeGameId, gm, gameSlider.getValue());
            }
            if (onApplied != null) onApplied.run();
            dialog.dispose();
        });
        buttons.add(restoreBtn);
        buttons.add(cancelBtn);
        buttons.add(applyBtn);
        root.add(buttons, BorderLayout.SOUTH);

        dialog.setContentPane(root);
        dialog.pack();
        dialog.setMinimumSize(new java.awt.Dimension(560, dialog.getHeight()));
        dialog.setLocationRelativeTo(owner);
        dialog.setVisible(true);
    }
}
