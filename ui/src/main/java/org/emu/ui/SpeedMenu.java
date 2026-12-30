// SPDX-License-Identifier: MIT
package org.emu.ui;

import javax.swing.ButtonGroup;
import javax.swing.JCheckBoxMenuItem;
import javax.swing.JMenu;
import javax.swing.JRadioButtonMenuItem;
import javax.swing.KeyStroke;
import java.awt.event.KeyEvent;

final class SpeedMenu extends JMenu {
    interface Listener {
        void configure(EmulationSpeed speed, boolean fastAudio, int rewindMiB);
    }

    private final JCheckBoxMenuItem fast = new JCheckBoxMenuItem("Avanço rápido (liga/desliga)");
    private final JCheckBoxMenuItem slow = new JCheckBoxMenuItem("Câmera lenta (0,5×)");
    private final JMenu rewind = new JMenu("Memória da rebobinagem");
    private final Listener listener;
    private final DesktopSettings settings;
    private EmulationSpeed fastSpeed = EmulationSpeed.FAST_2;
    private boolean toggleShortcut;
    private boolean fastAudio = true;
    private int rewindMiB = RewindHistory.DEFAULT_MIB;
    private boolean fastHeld;
    private boolean rewindHeld;
    private boolean rewindAvailable = true;

    SpeedMenu(Listener listener) {
        this(listener, new DesktopSettings(null, ignored -> { }));
    }

    SpeedMenu(Listener listener, DesktopSettings settings) {
        super("Velocidade");
        this.listener = listener;
        this.settings = settings;
        EmulationSpeed stored = settings.option("speed.fast", EmulationSpeed.FAST_2);
        fastSpeed = stored.isFast() ? stored : EmulationSpeed.FAST_2;
        toggleShortcut = settings.flag("speed.toggle", false);
        fastAudio = settings.flag("speed.audio", true);
        int memoryMiB = settings.number("speed.rewind", RewindHistory.DEFAULT_MIB, 0, 128);
        if (memoryMiB == 0 || memoryMiB == 16 || memoryMiB == 32 || memoryMiB == 64 || memoryMiB == 128) {
            rewindMiB = memoryMiB;
        }

        fast.setToolTipText("O atalho de avanço rápido usa F6 ou R3.");
        fast.addActionListener(event -> {
            selectFast(fast.isSelected());
            apply();
        });
        slow.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_F8, 0));
        slow.addActionListener(event -> {
            if (slow.isSelected()) {
                fast.setSelected(false);
            }
            apply();
        });
        add(fast);
        add(slow);
        addSeparator();
        setGameAvailable(false);

        JMenu rates = new JMenu("Taxa de avanço rápido");
        ButtonGroup rateChoices = new ButtonGroup();
        for (EmulationSpeed rate : EmulationSpeed.values()) {
            if (rate.isFast()) {
                addOption(rates, rateChoices, rate.label(), rate == fastSpeed, () -> {
                    fastSpeed = rate;
                    settings.set("speed.fast", rate);
                    apply();
                });
            }
        }
        add(rates);

        JMenu shortcut = new JMenu("Atalho de avanço rápido");
        shortcut.setToolTipText("Use F6 ou R3 durante o jogo.");
        ButtonGroup shortcutChoices = new ButtonGroup();
        addOption(shortcut, shortcutChoices, "Segurar", !toggleShortcut, () -> setToggleShortcut(false));
        addOption(shortcut, shortcutChoices, "Alternar", toggleShortcut, () -> setToggleShortcut(true));
        add(shortcut);

        JMenu audio = new JMenu("Áudio no avanço rápido");
        ButtonGroup audioChoices = new ButtonGroup();
        addOption(audio, audioChoices, "Mudo", !fastAudio, () -> setFastAudio(false));
        addOption(audio, audioChoices, "Acelerado", fastAudio, () -> setFastAudio(true));
        add(audio);

        rewind.setToolTipText("Segure F9 ou L3 durante o jogo.");
        ButtonGroup memoryChoices = new ButtonGroup();
        for (int memory : new int[] {0, 16, 32, 64, 128}) {
            addOption(rewind, memoryChoices, memory == 0 ? "Desligada" : memory + " MiB", memory == rewindMiB, () -> {
                rewindMiB = memory;
                settings.set("speed.rewind", memory);
                apply();
            });
        }
        add(rewind);
    }

    EmulationSpeed mode() {
        if (rewindAvailable && rewindHeld && rewindMiB > 0) {
            return EmulationSpeed.REWIND;
        }
        if (fast.isSelected() || fastHeld && !toggleShortcut) {
            return fastSpeed;
        }
        return slow.isSelected() ? EmulationSpeed.SLOW : EmulationSpeed.NORMAL;
    }

    void setGameAvailable(boolean available) {
        fast.setEnabled(available);
        slow.setEnabled(available);
    }

    void applySettings() {
        apply();
    }

    void setRewindAvailable(boolean available) {
        rewindAvailable = available;
        rewind.setEnabled(available);
        apply();
    }

    void updateShortcuts(boolean fastDown, boolean fastPressed, boolean rewindDown) {
        boolean toggle = toggleShortcut && fastPressed;
        if (toggle) {
            selectFast(!fast.isSelected());
        }
        if (toggle || fastHeld != fastDown || rewindHeld != rewindDown) {
            fastHeld = fastDown;
            rewindHeld = rewindDown;
            apply();
        }
    }

    void clearModes() {
        fast.setSelected(false);
        slow.setSelected(false);
        fastHeld = false;
        rewindHeld = false;
        apply();
    }

    private void selectFast(boolean selected) {
        fast.setSelected(selected);
        if (selected) {
            slow.setSelected(false);
        }
    }

    private void setToggleShortcut(boolean toggle) {
        toggleShortcut = toggle;
        settings.set("speed.toggle", toggle);
        apply();
    }

    private void setFastAudio(boolean audible) {
        fastAudio = audible;
        settings.set("speed.audio", audible);
        apply();
    }

    private void apply() {
        listener.configure(mode(), fastAudio, rewindMiB);
    }

    private static void addOption(JMenu menu, ButtonGroup group, String label, boolean selected, Runnable select) {
        JRadioButtonMenuItem item = new JRadioButtonMenuItem(label, selected);
        item.addActionListener(event -> select.run());
        group.add(item);
        menu.add(item);
    }
}
