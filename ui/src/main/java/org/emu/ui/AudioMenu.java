// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.Audio;
import org.emu.core.Console;
import org.emu.core.ConsoleType;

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
import java.util.function.Consumer;

final class AudioMenu extends JMenu {
    private final Map<ConsoleType, EnumSet<Audio.Track>> disabledTracks = new EnumMap<>(ConsoleType.class);
    private final JMenu tracks = new JMenu("Canais");
    private final JMenu rates = new JMenu("Taxa de amostragem");
    private final JMenu slowSpeedMenu = new JMenu("Áudio abaixo de 90%");
    private final JMenuItem outputError = new JMenuItem("Saída indisponível");
    private final BiConsumer<Audio.Track, Boolean> setTrackAction;
    private final DesktopSettings settings;
    private int sampleRate = Audio.DEFAULT_SAMPLE_RATE;
    private SlowSpeedAudioPolicy slowSpeedPolicy = SlowSpeedAudioPolicy.MUTE_BELOW_90;
    private Consumer<SlowSpeedAudioPolicy> slowSpeedPolicyListener;
    private boolean online;

    AudioMenu(AudioOutput output, Runnable rateChanged, BiConsumer<Audio.Track, Boolean> setTrackEnabled,
              DesktopSettings settings) {
        super("Áudio");
        this.settings = settings;
        sampleRate = settings.number("audio.rate", Audio.DEFAULT_SAMPLE_RATE, 44_100, 48_000);
        if (!Audio.SAMPLE_RATES.contains(sampleRate)) {
            sampleRate = Audio.DEFAULT_SAMPLE_RATE;
        }
        JSlider volume = new JSlider(0, 100, settings.number("audio.volume", 100, 0, 100));
        volume.getAccessibleContext().setAccessibleName("Volume");
        volume.setMajorTickSpacing(25);
        volume.setPaintTicks(true);
        volume.setPaintLabels(true);
        JMenu volumeMenu = new JMenu("Volume (" + volume.getValue() + "%)");
        volumeMenu.add(volume);
        JCheckBoxMenuItem muted = new JCheckBoxMenuItem("Mudo", settings.flag("audio.muted", false));
        output.setGain(muted.isSelected() ? 0 : volume.getValue() / 100.0);
        volume.addChangeListener(event -> {
            volumeMenu.setText("Volume (" + volume.getValue() + "%)");
            output.setGain(muted.isSelected() ? 0 : volume.getValue() / 100.0);
            if (!volume.getValueIsAdjusting()) {
                settings.set("audio.volume", volume.getValue());
            }
        });
        muted.addActionListener(event -> {
            output.setGain(muted.isSelected() ? 0 : volume.getValue() / 100.0);
            settings.set("audio.muted", muted.isSelected());
        });

        ButtonGroup group = new ButtonGroup();
        for (int rate : Audio.SAMPLE_RATES) {
            JRadioButtonMenuItem choice = new JRadioButtonMenuItem(rate + " Hz", rate == sampleRate);
            choice.addActionListener(event -> {
                if (sampleRate != rate) {
                    sampleRate = rate;
                    settings.set("audio.rate", rate);
                    rateChanged.run();
                }
            });
            group.add(choice);
            rates.add(choice);
        }

        ButtonGroup slowGroup = new ButtonGroup();
        slowSpeedPolicy = settings.option("audio.slowSpeedPolicy", SlowSpeedAudioPolicy.MUTE_BELOW_90);
        for (SlowSpeedAudioPolicy option : SlowSpeedAudioPolicy.values()) {
            JRadioButtonMenuItem choice = new JRadioButtonMenuItem(option.label(), option == slowSpeedPolicy);
            choice.addActionListener(event -> {
                if (slowSpeedPolicy != option) {
                    slowSpeedPolicy = option;
                    settings.set("audio.slowSpeedPolicy", option.name());
                    if (slowSpeedPolicyListener != null) {
                        slowSpeedPolicyListener.accept(option);
                    }
                }
            });
            slowGroup.add(choice);
            slowSpeedMenu.add(choice);
        }

        setTrackAction = setTrackEnabled;
        tracks.setEnabled(false);
        outputError.setEnabled(false);
        outputError.setVisible(false);
        add(volumeMenu);
        add(muted);
        add(tracks);
        add(rates);
        add(slowSpeedMenu);
        add(outputError);
    }

    SlowSpeedAudioPolicy slowSpeedPolicy() {
        return slowSpeedPolicy;
    }

    void setSlowSpeedPolicyListener(Consumer<SlowSpeedAudioPolicy> listener) {
        this.slowSpeedPolicyListener = listener;
        if (listener != null) {
            listener.accept(slowSpeedPolicy);
        }
    }

    void setConsole(Console console) {
        tracks.removeAll();
        EnumSet<Audio.Track> disabled = online ? EnumSet.noneOf(Audio.Track.class) : disabledFor(console.type());
        for (Audio.Track track : console.audio().tracks()) {
            JCheckBoxMenuItem item = new JCheckBoxMenuItem(title(track), !disabled.contains(track));
            item.addActionListener(event -> {
                boolean enabled = item.isSelected();
                if (enabled) {
                    disabled.remove(track);
                } else {
                    disabled.add(track);
                }
                settings.set(trackKey(console.type(), track), !enabled);
                setTrackAction.accept(track, enabled);
            });
            UiText.translate(item);
            tracks.add(item);
        }
        tracks.setEnabled(!online && tracks.getItemCount() > 0);
    }

    void setOnline(boolean active) {
        online = active;
        rates.setEnabled(!active);
        tracks.setEnabled(!active && tracks.getItemCount() > 0);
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
        outputError.setToolTipText(UiText.text(message));
        outputError.setVisible(message != null);
    }

    private EnumSet<Audio.Track> disabledFor(ConsoleType type) {
        return disabledTracks.computeIfAbsent(type, ignored -> {
            EnumSet<Audio.Track> disabled = EnumSet.noneOf(Audio.Track.class);
            for (Audio.Track track : Audio.Track.values()) {
                if (settings.flag(trackKey(type, track), false)) {
                    disabled.add(track);
                }
            }
            return disabled;
        });
    }

    private static String trackKey(ConsoleType type, Audio.Track track) {
        return "audio.disable." + type + "." + track;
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
            case N64_AI -> "AI";
            case N3DS_DSP -> "DSP 3DS";
            case GC_DSP_AI -> "DSP / AI";
            default -> "Canal " + (track.ordinal() - Audio.Track.DS_0.ordinal());
        };
    }
}
