// SPDX-License-Identifier: MIT
package org.emu.core;

import java.util.List;

public interface Audio {
    int DEFAULT_SAMPLE_RATE = 48_000;
    List<Integer> SAMPLE_RATES = List.of(44_100, DEFAULT_SAMPLE_RATE);

    enum Track {
        PULSE_1, PULSE_2, WAVE, TRIANGLE, NOISE, DIRECT_SOUND_A, DIRECT_SOUND_B, DMC,
        DS_0, DS_1, DS_2, DS_3, DS_4, DS_5, DS_6, DS_7,
        DS_8, DS_9, DS_10, DS_11, DS_12, DS_13, DS_14, DS_15, N64_AI, N3DS_DSP, GC_DSP_AI
    }

    int sampleRate();

    void setSampleRate(int sampleRate);

    /** Number of PCM channels, including both sides of a stereo mix. */
    int channels();

    List<Track> tracks();

    void setTrackEnabled(Track track, boolean enabled);

    /** After runFrame(), drains interleaved signed PCM16 in whole frames and returns the number of samples. */
    int drainSamples(short[] destination);

    static void checkSampleRate(int sampleRate) {
        if (!SAMPLE_RATES.contains(sampleRate)) {
            throw new IllegalArgumentException("Taxa de amostragem não suportada: " + sampleRate);
        }
    }
}
