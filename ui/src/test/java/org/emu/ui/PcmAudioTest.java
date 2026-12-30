// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PcmAudioTest {
    @Test
    void ringWrapsWithoutSplittingStereoFrames() {
        var ring = new PcmRingBuffer(3, 2);
        ring.write(new short[] {1, 2, 3, 4}, 4);
        short[] first = new short[3];
        assertEquals(2, ring.read(first));
        assertArrayEquals(new short[] {1, 2, 0}, first);
        ring.write(new short[] {5, 6, 7, 8}, 4);

        short[] rest = new short[6];
        assertEquals(6, ring.read(rest));
        assertArrayEquals(new short[] {3, 4, 5, 6, 7, 8}, rest);
        assertEquals(0, ring.availableFrames());
        assertThrows(IllegalArgumentException.class, () -> ring.write(first, 3));
    }

    @Test
    void overflowKeepsTheMostRecentFrames() {
        var ring = new PcmRingBuffer(2, 2);
        ring.write(new short[] {1, 2}, 2);
        ring.write(new short[] {3, 4, 5, 6, 7, 8}, 6);
        assertEquals(4, ring.droppedSamples());

        short[] output = new short[4];
        assertEquals(4, ring.read(output));
        assertArrayEquals(new short[] {5, 6, 7, 8}, output);
    }

    @Test
    void mixerDuplicatesMonoAndRampsMuteAndUnderrun() {
        var mixer = new AudioOutput.PcmMixer(1, 4);
        short[] tone = {-4000, -4000, -4000, -4000};
        byte[] output = new byte[16];
        mixer.render(tone, 4, 1, false, output);
        assertArrayEquals(new short[] {-1000, -1000, -2000, -2000, -3000, -3000, -4000, -4000}, pcm(output));

        mixer.render(tone, 4, 0, false, output);
        assertArrayEquals(new short[] {-3000, -3000, -2000, -2000, -1000, -1000, 0, 0}, pcm(output));

        mixer.render(tone, 4, 1, false, output);
        mixer.render(tone, 1, 1, false, output);
        assertArrayEquals(new short[] {-4000, -4000, -2667, -2667, -1333, -1333, 0, 0}, pcm(output));
    }

    @Test
    void speedupKeepsPartialGroupsAndPreservesStereo() {
        var converter = new PcmSpeed(2, 8);
        assertEquals(0, converter.convert(new short[] {10, -10, 20, -20}, 4, 4));
        int count = converter.convert(new short[] {30, -30, 40, -40, 50, -50}, 6, 4);
        assertArrayEquals(new short[] {25, -25}, Arrays.copyOf(converter.output(), count));
        converter.reset();
        count = converter.convert(new short[] {30, -30, 70, -70}, 4, 2);
        assertArrayEquals(new short[] {50, -50}, Arrays.copyOf(converter.output(), count));
    }

    @Test
    void adaptiveN64AudioCarriesFractionalFramesAndBoundsStalls() {
        var converter = new PcmSpeed(2, 4);
        assertEquals(2, converter.adaptPlayback(new short[] {30, -30}, 2, 1.5));
        int count = converter.adaptPlayback(new short[] {60, -60}, 2, 1.5);
        assertArrayEquals(new short[] {40, -40, 60, -60}, Arrays.copyOf(converter.output(), count));
        assertEquals(8, converter.adaptPlayback(new short[4], 4, 12));
        converter.reset();
        assertEquals(4, converter.adaptPlayback(new short[4], 4, 0.8));
    }

    @Test
    void halfSpeedInterpolatesBetweenBlocks() {
        var converter = new PcmSpeed(1, 2);
        int count = converter.convert(new short[] {10, 20}, 2, 0.5);
        assertArrayEquals(new short[] {10, 10, 15, 20}, Arrays.copyOf(converter.output(), count));
        count = converter.convert(new short[] {40}, 1, 0.5);
        assertArrayEquals(new short[] {30, 40}, Arrays.copyOf(converter.output(), count));
    }

    private static short[] pcm(byte[] bytes) {
        short[] samples = new short[bytes.length / 2];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (short) ((bytes[i * 2] & 0xFF) | (bytes[i * 2 + 1] << 8));
        }
        return samples;
    }
}
