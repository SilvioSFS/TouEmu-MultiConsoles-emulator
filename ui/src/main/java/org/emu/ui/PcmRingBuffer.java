// SPDX-License-Identifier: MIT
package org.emu.ui;

/** Single producer and consumer of interleaved PCM. Overflow discards the oldest whole frames. */
final class PcmRingBuffer {
    private final short[] samples;
    private final int channels;
    private int readIndex;
    private int size;
    private long droppedSamples;

    PcmRingBuffer(int capacityFrames, int channels) {
        samples = new short[capacityFrames * channels];
        this.channels = channels;
    }

    synchronized void write(short[] source, int count) {
        if (count < 0 || count > source.length || count % channels != 0) {
            throw new IllegalArgumentException("Bloco PCM incompleto.");
        }
        int skip = Math.max(0, count - samples.length);
        count -= skip;
        int overflow = Math.max(0, size + count - samples.length);
        droppedSamples += skip + overflow;
        remove(overflow);

        int writeIndex = (readIndex + size) % samples.length;
        int first = Math.min(count, samples.length - writeIndex);
        System.arraycopy(source, skip, samples, writeIndex, first);
        System.arraycopy(source, skip + first, samples, 0, count - first);
        size += count;
    }

    synchronized int read(short[] destination) {
        return readFrames(destination, destination.length / channels);
    }

    synchronized int readFrames(short[] destination, int maxFrames) {
        int limit = Math.min(maxFrames, destination.length / channels) * channels;
        int count = Math.min(size, limit);
        int first = Math.min(count, samples.length - readIndex);
        System.arraycopy(samples, readIndex, destination, 0, first);
        System.arraycopy(samples, 0, destination, first, count - first);
        remove(count);
        return count;
    }

    int capacityFrames() {
        return samples.length / channels;
    }

    synchronized int availableFrames() {
        return size / channels;
    }

    synchronized long droppedSamples() {
        return droppedSamples;
    }

    synchronized void clear() {
        droppedSamples += size;
        remove(size);
    }

    private void remove(int count) {
        readIndex = (readIndex + count) % samples.length;
        size -= count;
    }
}
