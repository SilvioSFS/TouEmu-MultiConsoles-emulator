package org.example.touemu.core;

public interface Audio {
    int sampleRate();

    int channels();

    /** Copies available interleaved signed PCM samples and returns the number copied. */
    int drainSamples(short[] destination);
}
