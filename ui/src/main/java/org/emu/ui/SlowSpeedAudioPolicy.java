// SPDX-License-Identifier: MIT
package org.emu.ui;

/**
 * Audio behavior when real-time emulation speed drops below 90% of the real console clock.
 */
public enum SlowSpeedAudioPolicy {
    MUTE_BELOW_90("Silenciar abaixo de 90% (padrão)"),
    SLOW_DOWN("Desacelerar o áudio"),
    KEEP_AS_IS("Deixar como está");

    private final String label;

    SlowSpeedAudioPolicy(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
