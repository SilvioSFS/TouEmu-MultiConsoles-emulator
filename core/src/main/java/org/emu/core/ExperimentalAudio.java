// SPDX-License-Identifier: MIT
package org.emu.core;

import java.util.EnumSet;
import java.util.List;

/** Bounded stereo PCM queue for the manually clocked desktop preview. */
public abstract class ExperimentalAudio implements Audio {
    private static final int BUFFER_FRAMES = 4096;
    private final short[] pcm = new short[BUFFER_FRAMES * 2];
    private final List<Track> tracks;
    private final EnumSet<Track> muted = EnumSet.noneOf(Track.class);
    private int sampleRate = DEFAULT_SAMPLE_RATE;
    private int read, frames;

    protected ExperimentalAudio(List<Track> tracks) {
        this.tracks = List.copyOf(tracks);
    }

    @Override public final List<Track> tracks() { return tracks; }
    @Override public final int channels() { return 2; }
    @Override public final int sampleRate() { return sampleRate; }

    @Override
    public final void setSampleRate(int rate) {
        Audio.checkSampleRate(rate);
        if (rate != sampleRate) {
            sampleRate = rate;
            clear();
        }
    }

    @Override
    public final void setTrackEnabled(Track track, boolean enabled) {
        if (!tracks.contains(track)) throw new IllegalArgumentException("Canal de áudio indisponível: " + track);
        if (enabled) muted.remove(track);
        else muted.add(track);
        clear();
    }

    protected final boolean audible(Track track) {
        return !muted.contains(track);
    }

    protected final void clear() {
        read = frames = 0;
    }

    public final void advance(int count) {
        if (count < 0 || count > BUFFER_FRAMES) throw new IllegalArgumentException("Lote de áudio fora do limite.");
        for (int frame = 0; frame < count; frame++) {
            int offset = ((read + frames) % BUFFER_FRAMES) * 2;
            int stereo = nextSample();
            pcm[offset] = (short) (stereo >> 16);
            pcm[offset + 1] = (short) stereo;
            if (frames == BUFFER_FRAMES) read = (read + 1) % BUFFER_FRAMES;
            else frames++;
        }
    }

    @Override
    public final int drainSamples(short[] destination) {
        int count = Math.min(destination.length / 2, frames);
        int first = Math.min(count, BUFFER_FRAMES - read);
        System.arraycopy(pcm, read * 2, destination, 0, first * 2);
        System.arraycopy(pcm, 0, destination, first * 2, (count - first) * 2);
        read = (read + count) % BUFFER_FRAMES;
        frames -= count;
        return count * 2;
    }

    /** Returns left PCM16 in the upper half and right PCM16 in the lower half. */
    protected abstract int nextSample();
}
