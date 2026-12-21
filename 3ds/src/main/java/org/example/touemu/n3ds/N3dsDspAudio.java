package org.example.touemu.n3ds;

import org.example.touemu.core.Audio;
import org.example.touemu.core.ExperimentalAudio;

import java.util.Arrays;
import java.util.List;

/**
 * Clean-room Nintendo 3DS system DSP HLE audio mixer (24 voices, PCM8/PCM16/DSP-ADPCM,
 * 32,728 Hz native rate resampled to host PCM16, plus dsp::DSP Pipe 2 handshake and
 * DSP shared-memory voice reading) per public 3dbrew DSP specifications.
 */
public final class N3dsDspAudio extends ExperimentalAudio {
    public static final int NATIVE_RATE = 32_728;
    public static final int VOICE_COUNT = 24;
    public static final int DSP_RAM_BASE = 0x1FF0_0000;
    public static final int DSP_SHARED_REGION0 = 0x1FF4_0000;

    public static final int FORMAT_PCM8 = 0;
    public static final int FORMAT_PCM16 = 1;
    public static final int FORMAT_ADPCM = 2;

    /** Standard 15-entry 3dbrew DSP HLE shared-memory word offsets returned over Pipe 2 on init. */
    private static final int[] PIPE2_INIT_OFFSETS = {
            0x000F, // Number of entries = 15
            0x0000, // Frame counter
            0x0002, // Source configs (24 voices)
            0x03C2, // Source statuses
            0x0482, // ADPCM coefficients
            0x0602, // DSP configuration
            0x0642, // DSP status
            0x0662, // Final samples
            0x0800, // Intermediate mix samples
            0x1000, // Compressor
            0x1040, // DSP debug
            0x1080, // Surround sound
            0x1100, // Auxiliary bus 0
            0x1300, // Auxiliary bus 1
            0x1500, // Filter
            0x1540  // Reserved
    };

    public static final class Voice {
        boolean enabled;
        int format = FORMAT_PCM16;
        boolean stereo;
        boolean loop;
        int bufferAddr;
        int sampleCount;
        double samplePos;
        double rateRatio = 1.0;
        float gainLeft = 1.0f;
        float gainRight = 1.0f;
        // DSP-ADPCM decoding state (16 signed coefficients + 2 history samples)
        final short[] adpcmCoefs = new short[16];
        int adpcmHist1;
        int adpcmHist2;
        int adpcmDecodedBlock = -1;
        final short[] adpcmBlockOut = new short[14];

        void reset() {
            enabled = false;
            format = FORMAT_PCM16;
            stereo = false;
            loop = false;
            bufferAddr = 0;
            sampleCount = 0;
            samplePos = 0.0;
            rateRatio = 1.0;
            gainLeft = 1.0f;
            gainRight = 1.0f;
            Arrays.fill(adpcmCoefs, (short) 0);
            adpcmHist1 = 0;
            adpcmHist2 = 0;
            adpcmDecodedBlock = -1;
        }
    }

    private final N3dsMemory mem;
    private final Voice[] voices = new Voice[VOICE_COUNT];
    private final byte[] pipe2Out = new byte[64];
    private int pipe2Read;
    private int pipe2Write;
    private boolean componentLoaded;
    private int dspFrameCounter;
    private float masterGain = 1.0f;
    private double resampleStep = (double) NATIVE_RATE / DEFAULT_SAMPLE_RATE;
    private int lastSampleRate = DEFAULT_SAMPLE_RATE;

    public N3dsDspAudio(N3dsMemory mem) {
        super(List.of(Audio.Track.N3DS_DSP));
        this.mem = mem;
        for (int i = 0; i < VOICE_COUNT; i++) voices[i] = new Voice();
    }

    public void resetAudio() {
        clear();
        for (Voice v : voices) v.reset();
        pipe2Read = pipe2Write = 0;
        componentLoaded = false;
        dspFrameCounter = 0;
        masterGain = 1.0f;
        enqueuePipe2InitResponse();
    }

    public boolean isComponentLoaded() { return componentLoaded; }
    public void setComponentLoaded(boolean loaded) {
        this.componentLoaded = loaded;
        if (loaded) enqueuePipe2InitResponse();
    }
    public int dspFrameCounter() { return dspFrameCounter; }
    public float masterGain() { return masterGain; }
    public void setMasterGain(float gain) { this.masterGain = Math.max(0.0f, Math.min(2.0f, gain)); }

    /** Directly configures a DSP voice (used by HLE shared memory parser and unit tests). */
    public void configureVoice(int index, int bufferAddr, int sampleCount, int format, boolean stereo,
                               boolean loop, double rateRatio, float gainL, float gainR, short[] adpcmCoefs) {
        if (index < 0 || index >= VOICE_COUNT) return;
        Voice v = voices[index];
        v.bufferAddr = bufferAddr;
        v.sampleCount = Math.max(0, sampleCount);
        v.format = format;
        v.stereo = stereo;
        v.loop = loop;
        v.rateRatio = Math.max(0.01, Math.min(16.0, rateRatio));
        v.gainLeft = gainL;
        v.gainRight = gainR;
        v.samplePos = 0.0;
        v.adpcmHist1 = 0;
        v.adpcmHist2 = 0;
        v.adpcmDecodedBlock = -1;
        if (adpcmCoefs != null) {
            System.arraycopy(adpcmCoefs, 0, v.adpcmCoefs, 0, Math.min(16, adpcmCoefs.length));
        }
        v.enabled = bufferAddr != 0 && sampleCount > 0;
    }

    public boolean isVoiceActive(int index) {
        return index >= 0 && index < VOICE_COUNT && voices[index].enabled;
    }

    public int activeVoiceCount() {
        int c = 0;
        for (Voice v : voices) if (v.enabled) c++;
        return c;
    }

    // ---- dsp::DSP Pipe 2 (Audio Pipe) HLE handshake ----

    public void writePipe(int channel, byte[] data) {
        if (channel == 2 && data != null && data.length >= 4) {
            int state = (data[0] & 0xFF) | ((data[1] & 0xFF) << 8);
            if (state == 0) { // Initialize -> send shared-memory offset table back over Pipe 2
                enqueuePipe2InitResponse();
            }
        }
    }

    public int readablePipeSize(int channel) {
        return channel == 2 ? Math.max(0, pipe2Write - pipe2Read) : 0;
    }

    public int readPipe(int channel, byte[] dst, int maxBytes) {
        if (channel != 2 || dst == null || maxBytes <= 0) return 0;
        int avail = Math.min(maxBytes, pipe2Write - pipe2Read);
        if (avail > 0) {
            System.arraycopy(pipe2Out, pipe2Read, dst, 0, avail);
            pipe2Read += avail;
            if (pipe2Read == pipe2Write) pipe2Read = pipe2Write = 0;
        }
        return avail;
    }

    private void enqueuePipe2InitResponse() {
        pipe2Read = 0;
        pipe2Write = 0;
        for (int word : PIPE2_INIT_OFFSETS) {
            if (pipe2Write + 2 > pipe2Out.length) break;
            pipe2Out[pipe2Write++] = (byte) (word & 0xFF);
            pipe2Out[pipe2Write++] = (byte) ((word >>> 8) & 0xFF);
        }
    }

    /** Updates DSP frame counter and shared-memory voice status each video frame. */
    public void tickFrame() {
        dspFrameCounter++;
        // Write current DSP frame counter & voice status into DSP shared region 0
        mem.write16(DSP_SHARED_REGION0, dspFrameCounter & 0xFFFF);
        int sr = sampleRate();
        if (sr != lastSampleRate) {
            lastSampleRate = sr;
            resampleStep = (double) NATIVE_RATE / sr;
        }
        advance(sr / 60);
    }

    @Override
    protected int nextSample() {
        if (!audible(Audio.Track.N3DS_DSP)) return 0;
        float mixL = 0.0f;
        float mixR = 0.0f;
        for (int i = 0; i < VOICE_COUNT; i++) {
            Voice v = voices[i];
            if (!v.enabled) continue;
            int idx = (int) v.samplePos;
            if (idx >= v.sampleCount) {
                if (v.loop && v.sampleCount > 0) {
                    v.samplePos %= v.sampleCount;
                    idx = (int) v.samplePos;
                    v.adpcmHist1 = 0;
                    v.adpcmHist2 = 0;
                    v.adpcmDecodedBlock = -1;
                } else {
                    v.enabled = false;
                    continue;
                }
            }
            short sL = readVoiceSample(v, idx, 0);
            short sR = v.stereo ? readVoiceSample(v, idx, 1) : sL;
            mixL += sL * v.gainLeft;
            mixR += sR * v.gainRight;
            v.samplePos += v.rateRatio * resampleStep;
        }
        int outL = clamp16(Math.round(mixL * masterGain));
        int outR = clamp16(Math.round(mixR * masterGain));
        return (outL << 16) | (outR & 0xFFFF);
    }

    private short readVoiceSample(Voice v, int sampleIndex, int channel) {
        return switch (v.format) {
            case FORMAT_PCM8 -> {
                int off = v.bufferAddr + (v.stereo ? (sampleIndex * 2 + channel) : sampleIndex);
                yield (short) (((byte) mem.read8(off)) << 8);
            }
            case FORMAT_ADPCM -> decodeAdpcmSample(v, sampleIndex);
            default -> { // FORMAT_PCM16
                int off = v.bufferAddr + (v.stereo ? (sampleIndex * 4 + channel * 2) : (sampleIndex * 2));
                yield (short) mem.read16(off);
            }
        };
    }

    /** Clean-room Nintendo DSP 4-bit ADPCM block decoder (8 bytes -> 14 signed PCM16 samples). */
    private short decodeAdpcmSample(Voice v, int sampleIndex) {
        int block = sampleIndex / 14;
        int inBlock = sampleIndex % 14;
        if (block != v.adpcmDecodedBlock) {
            int addr = v.bufferAddr + block * 8;
            int header = mem.read8(addr);
            int scale = 1 << (header & 0xF);
            int coefIdx = ((header >>> 4) & 7) * 2;
            int c1 = v.adpcmCoefs[coefIdx];
            int c2 = v.adpcmCoefs[coefIdx + 1];
            int yn1 = v.adpcmHist1;
            int yn2 = v.adpcmHist2;
            for (int i = 0; i < 14; i++) {
                int rawByte = mem.read8(addr + 1 + (i >> 1));
                int nib = (i & 1) == 0 ? (rawByte >>> 4) : (rawByte & 0xF);
                if (nib >= 8) nib -= 16;
                int pred = (c1 * yn1 + c2 * yn2 + 1024) >> 11;
                int sample = clamp16(pred + nib * scale);
                v.adpcmBlockOut[i] = (short) sample;
                yn2 = yn1;
                yn1 = sample;
            }
            v.adpcmHist1 = yn1;
            v.adpcmHist2 = yn2;
            v.adpcmDecodedBlock = block;
        }
        return v.adpcmBlockOut[inBlock];
    }

    private static int clamp16(int v) {
        return v < -32768 ? -32768 : (v > 32767 ? 32767 : v);
    }
}
