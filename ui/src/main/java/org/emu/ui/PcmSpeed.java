// SPDX-License-Identifier: MIT
package org.emu.ui;

import java.util.Arrays;

/** Changes the PCM duration at a fixed device sample rate, preserving channel interleaving. */
final class PcmSpeed {
    private final int channels;
    private final short[] output;
    private final short[] previous;
    private final long[] sums;
    private int accumulated;
    private double phase;
    private boolean hasPrevious;

    PcmSpeed(int channels, int sampleCapacity) {
        this.channels = channels;
        output = new short[2 * sampleCapacity];
        previous = new short[channels];
        sums = new long[channels];
    }

    void reset() {
        Arrays.fill(sums, 0);
        accumulated = 0;
        phase = 0;
        hasPrevious = false;
    }

    short[] output() {
        return output;
    }

    int convert(short[] input, int count, double speed) {
        if (speed == EmulationSpeed.SLOW.multiplier()) {
            return stretch(input, count);
        }

        double step = 1 / speed;
        int written = 0;
        for (int offset = 0; offset < count; offset += channels) {
            for (int channel = 0; channel < channels; channel++) {
                sums[channel] += input[offset + channel];
            }
            accumulated++;
            phase += step;
            if (phase >= 1) {
                // Average the source frames to reduce aliasing when speeding up.
                for (int channel = 0; channel < channels; channel++) {
                    output[written++] = (short) (sums[channel] / accumulated);
                    sums[channel] = 0;
                }
                accumulated = 0;
                phase -= 1;
            }
        }
        return written;
    }

    /** Follow the N64's measured field duration, with at most two output samples per input sample. */
    int adaptPlayback(short[] input, int count, double duration) {
        double scale = Math.max(1, Math.min(2, duration));
        int written = 0;
        for (int offset = 0; offset < count; offset += channels) {
            phase += scale;
            while (phase >= 1) {
                phase -= 1;
                double weight = hasPrevious ? phase / scale : 0;
                for (int ch = 0; ch < channels; ch++) {
                    int current = input[offset + ch];
                    output[written++] = (short) Math.round(current + (previous[ch] - current) * weight);
                }
            }
            System.arraycopy(input, offset, previous, 0, channels);
            hasPrevious = true;
        }
        return written;
    }

    private int stretch(short[] input, int count) {
        int written = 0;
        for (int offset = 0; offset < count; offset += channels) {
            for (int channel = 0; channel < channels; channel++) {
                short current = input[offset + channel];
                output[written + channel] = hasPrevious ? (short) ((previous[channel] + current) / 2) : current;
                output[written + channels + channel] = current;
                previous[channel] = current;
            }
            written += 2 * channels;
            hasPrevious = true;
        }
        return written;
    }
}
