package org.example.touemu.ui;

import org.example.touemu.core.Audio;
import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;

import javax.swing.ButtonGroup;
import javax.swing.JCheckBoxMenuItem;
import javax.swing.JMenu;
import javax.swing.JMenuItem;
import javax.swing.JRadioButtonMenuItem;
import javax.swing.JSlider;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.function.BiConsumer;

final class AudioMenu extends JMenu {
    private final Map<ConsoleType, EnumSet<Audio.Track>> disabledTracks = new EnumMap<>(ConsoleType.class);
    private final JMenu tracks = new JMenu("Canais");
    private final JMenuItem outputError = new JMenuItem("Saída indisponível");
    private final BiConsumer<Audio.Track, Boolean> setTrackAction;
    private int sampleRate = Audio.DEFAULT_SAMPLE_RATE;

    AudioMenu(AudioOutput output, Runnable rateChanged, BiConsumer<Audio.Track, Boolean> setTrackEnabled) {
        super("Áudio");
        JSlider volume = new JSlider(0, 100, 100);
        volume.getAccessibleContext().setAccessibleName("Volume");
        volume.setMajorTickSpacing(25);
        volume.setPaintTicks(true);
        volume.setPaintLabels(true);
        JMenu volumeMenu = new JMenu("Volume (100%)");
        volumeMenu.add(volume);
        JCheckBoxMenuItem muted = new JCheckBoxMenuItem("Mudo");
        volume.addChangeListener(event -> {
            volumeMenu.setText("Volume (" + volume.getValue() + "%)");
            output.setGain(muted.isSelected() ? 0 : volume.getValue() / 100.0);
        });
        muted.addActionListener(event -> output.setGain(muted.isSelected() ? 0 : volume.getValue() / 100.0));

        JMenu rates = new JMenu("Taxa de amostragem");
        ButtonGroup group = new ButtonGroup();
        for (int rate : Audio.SAMPLE_RATES) {
            JRadioButtonMenuItem choice = new JRadioButtonMenuItem(rate + " Hz", rate == sampleRate);
            choice.addActionListener(event -> {
                if (sampleRate != rate) {
                    sampleRate = rate;
                    rateChanged.run();
                }
            });
            group.add(choice);
            rates.add(choice);
        }

        setTrackAction = setTrackEnabled;
        tracks.setEnabled(false);
        outputError.setEnabled(false);
        outputError.setVisible(false);
        add(volumeMenu);
        add(muted);
        add(tracks);
        add(rates);
        add(outputError);
    }

    void setConsole(Console console) {
        tracks.removeAll();
        EnumSet<Audio.Track> disabled = disabledFor(console.type());
        for (Audio.Track track : console.audio().tracks()) {
            JCheckBoxMenuItem item = new JCheckBoxMenuItem(title(track), !disabled.contains(track));
            item.addActionListener(event -> {
                boolean enabled = item.isSelected();
                if (enabled) {
                    disabled.remove(track);
                } else {
                    disabled.add(track);
                }
                setTrackAction.accept(track, enabled);
            });
            tracks.add(item);
        }
        tracks.setEnabled(tracks.getItemCount() > 0);
    }

    void apply(Console console) {
        Audio audio = console.audio();
        audio.setSampleRate(sampleRate);
        EnumSet<Audio.Track> disabled = disabledFor(console.type());
        for (Audio.Track track : audio.tracks()) {
            audio.setTrackEnabled(track, !disabled.contains(track));
        }
    }

    void outputError(String message) {
        outputError.setToolTipText(message);
        outputError.setVisible(message != null);
    }

    private EnumSet<Audio.Track> disabledFor(ConsoleType type) {
        return disabledTracks.computeIfAbsent(type, ignored -> EnumSet.noneOf(Audio.Track.class));
    }

    private static String title(Audio.Track track) {
        return switch (track) {
            case PULSE_1 -> "Pulso 1";
            case PULSE_2 -> "Pulso 2";
            case WAVE -> "Onda";
            case TRIANGLE -> "Triângulo";
            case NOISE -> "Ruído";
            case DIRECT_SOUND_A -> "Direct Sound A";
            case DIRECT_SOUND_B -> "Direct Sound B";
            case DMC -> "DMC";
        };
    }
}
