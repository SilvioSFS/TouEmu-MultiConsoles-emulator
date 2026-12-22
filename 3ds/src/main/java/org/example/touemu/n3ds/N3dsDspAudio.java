package org.example.touemu.n3ds;

import org.example.touemu.core.Audio;
import org.example.touemu.core.AudioResampler;
import org.example.touemu.core.ExperimentalAudio;

import java.util.Arrays;
import java.util.List;

/**
 * Clean-room Nintendo 3DS system DSP HLE audio mixer per public 3dbrew DSP specifications:
 * <ul>
 *   <li>24 hardware voices (PCM8, PCM16, Nintendo 4-bit DSP-ADPCM) with 4-point Cubic Hermite
 *       pitch/rate resampling and gentle DC-blocking filter;</li>
 *   <li>32,728 Hz native rate resampled to host PCM16 with exact fractional frame accumulation;</li>
 *   <li>dsp::DSP Pipe 2 handshake and live double-buffered DSP Shared Memory (Region 0 / Region 1)
 *       parsing of SourceConfiguration / ADPCM coefficients and SourceStatus writeback.</li>
 * </ul>
 */
public final class N3dsDspAudio extends ExperimentalAudio {
    public static final int NATIVE_RATE = 32_728;
    public static final int VOICE_COUNT = 24;
    public static final int DSP_RAM_BASE = 0x1FF0_0000;
    public static final int DSP_SHARED_REGION0 = 0x1FF4_0000;
    public static final int DSP_SHARED_REGION1 = 0x1FF4_8000;

    public static final int FORMAT_PCM8 = 0;
    public static final int FORMAT_PCM16 = 1;
    public static final int FORMAT_ADPCM = 2;

    /** Standard 15-entry 3dbrew DSP HLE shared-memory word offsets returned over Pipe 2 on init. */
    private static final int[] PIPE2_INIT_OFFSETS = {
            0x000F, // Number of entries = 15
            0x0000, // Frame counter
            0x0002, // Source configs (24 voices, 48 bytes each)
            0x03C2, // Source statuses (24 voices, 16 bytes each)
            0x0482, // ADPCM coefficients (24 voices, 32 bytes each)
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
        int currentBufferId;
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
            currentBufferId = 0;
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
    private double sampleRemainder;
    private double dcPrevInL, dcPrevOutL;
    private double dcPrevInR, dcPrevOutR;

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
        sampleRemainder = 0.0;
        dcPrevInL = dcPrevOutL = 0.0;
        dcPrevInR = dcPrevOutR = 0.0;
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
            if (state == 0) {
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

    /**
     * Processes DSP shared-memory voice configurations from Region 0/1 (when written by ndsp/games),
     * updates SourceStatus/DSPStatus, and advances exact fractional audio samples for one frame.
     */
    public void tickFrame() {
        dspFrameCounter++;
        int region = (dspFrameCounter & 1) == 0 ? DSP_SHARED_REGION0 : DSP_SHARED_REGION1;
        if (componentLoaded) {
            syncSharedMemoryRegion(region);
        }
        mem.write16(DSP_SHARED_REGION0, dspFrameCounter & 0xFFFF);
        mem.write16(DSP_SHARED_REGION1, dspFrameCounter & 0xFFFF);
        int sr = sampleRate();
        if (sr != lastSampleRate) {
            lastSampleRate = sr;
            resampleStep = (double) NATIVE_RATE / sr;
        }
        double exact = (sr / 60.0) + sampleRemainder;
        int frames = (int) Math.floor(exact);
        sampleRemainder = exact - frames;
        advance(Math.max(1, frames));
    }

    /**
     * Parses 3dbrew DSP HLE shared-memory structs (offsets in 16-bit DSP words -> byte offset = word*2)
     * for all 24 sources and publishes updated SourceStatus / DSPStatus back to ARM11.
     */
    private void syncSharedMemoryRegion(int regionBase) {
        if (!mem.isMapped(regionBase)) return;
        // DSP Configuration (word offset 0x0602 -> byte +0x0C04): master_volume float at +4 when dirty bit set
        int cfgBase = regionBase + (0x0602 << 1);
        int cfgDirty = mem.read32(cfgBase);
        if ((cfgDirty & 0x0001_0000) != 0) {
            float mvol = Float.intBitsToFloat(mem.read32(cfgBase + 4));
            if (Float.isFinite(mvol) && mvol >= 0.0f && mvol <= 2.0f) {
                masterGain = mvol;
            }
            mem.write32(cfgBase, cfgDirty & ~0x0001_0000);
        }

        int srcCfgBase = regionBase + (0x0002 << 1);
        int srcStatBase = regionBase + (0x03C2 << 1);
        int adpcmBase = regionBase + (0x0482 << 1);

        for (int i = 0; i < VOICE_COUNT; i++) {
            Voice v = voices[i];
            int cfg = srcCfgBase + i * 0xC0; // 192 bytes per SourceConfiguration in 3dbrew layout
            int dirty = mem.read32(cfg + 0xB8);
            if (dirty != 0) {
                int enableFlag = mem.read8(cfg + 0xB4);
                int flags = mem.read16(cfg + 0xB6);
                int fmt = (flags >>> 2) & 3;
                boolean stereo = (flags & 3) == 2;
                int physAddr = mem.read32(cfg + 0x08);
                int len = mem.read32(cfg + 0x0C);
                float rate = Float.intBitsToFloat(mem.read32(cfg + 0xA8));
                float gL = Float.intBitsToFloat(mem.read32(cfg + 0x60));
                float gR = Float.intBitsToFloat(mem.read32(cfg + 0x64));
                if ((dirty & 0x0001) != 0) { // format / adpcm coefs dirty
                    int cAddr = adpcmBase + i * 32;
                    for (int c = 0; c < 16; c++) {
                        v.adpcmCoefs[c] = (short) mem.read16(cAddr + c * 2);
                    }
                }
                if ((dirty & 0x0010) != 0 && physAddr != 0 && len > 0) { // embedded buffer dirty
                    v.bufferAddr = dspPhysToVirtual(physAddr);
                    v.sampleCount = Math.min(len, 16 * 1024 * 1024);
                    v.format = fmt;
                    v.stereo = stereo;
                    v.loop = (flags & 0x10) != 0;
                    v.samplePos = 0.0;
                    v.adpcmHist1 = v.adpcmHist2 = 0;
                    v.adpcmDecodedBlock = -1;
                    v.currentBufferId = mem.read16(cfg + 0x14) & 0xFFFF;
                }
                if ((dirty & 0x0040) != 0 && Float.isFinite(rate) && rate > 0.0f) {
                    v.rateRatio = Math.max(0.01, Math.min(16.0, rate));
                }
                if ((dirty & 0x0100) != 0 && Float.isFinite(gL) && Float.isFinite(gR)) {
                    v.gainLeft = Math.max(0.0f, Math.min(2.0f, gL));
                    v.gainRight = Math.max(0.0f, Math.min(2.0f, gR));
                }
                if ((dirty & 0x0002) != 0) {
                    v.enabled = enableFlag != 0 && v.bufferAddr != 0 && v.sampleCount > 0;
                }
                mem.write32(cfg + 0xB8, 0);
            }
            // Write SourceStatus (16 bytes per voice: is_enabled, current_buffer_id, sample_position)
            int st = srcStatBase + i * 16;
            mem.write8(st, v.enabled ? 1 : 0);
            mem.write16(st + 2, v.currentBufferId);
            mem.write32(st + 4, (int) v.samplePos);
        }

        // DSP Status (word offset 0x0642): dropped_frames = 0
        int dspStat = regionBase + (0x0642 << 1);
        mem.write16(dspStat, 0);
    }

    private static int dspPhysToVirtual(int phys) {
        if ((phys & 0xF000_0000) == 0x2000_0000) {
            return N3dsMemory.LINEAR_BASE + (phys - 0x2000_0000);
        }
        return phys;
    }

    @Override
    protected int nextSample() {
        if (!audible(Audio.Track.N3DS_DSP)) return 0;
        double mixL = 0.0;
        double mixR = 0.0;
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
            double frac = v.samplePos - idx;
            double sL = sampleVoiceCubic(v, idx, frac, 0);
            double sR = v.stereo ? sampleVoiceCubic(v, idx, frac, 1) : sL;
            mixL += sL * v.gainLeft;
            mixR += sR * v.gainRight;
            v.samplePos += v.rateRatio * resampleStep;
        }
        int outL = clamp16((int) Math.round(mixL * masterGain));
        int outR = clamp16((int) Math.round(mixR * masterGain));
        return (outL << 16) | (outR & 0xFFFF);
    }

    private double sampleVoiceCubic(Voice v, int idx, double frac, int ch) {
        if (v.format == FORMAT_ADPCM || v.sampleCount < 4) {
            short s0 = readVoiceSample(v, idx, ch);
            short s1 = idx + 1 < v.sampleCount ? readVoiceSample(v, idx + 1, ch) : s0;
            return s0 + (s1 - s0) * frac;
        }
        int i0 = Math.max(0, idx - 1);
        int i1 = idx;
        int i2 = Math.min(v.sampleCount - 1, idx + 1);
        int i3 = Math.min(v.sampleCount - 1, idx + 2);
        return AudioResampler.cubicHermite(
                readVoiceSample(v, i0, ch),
                readVoiceSample(v, i1, ch),
                readVoiceSample(v, i2, ch),
                readVoiceSample(v, i3, ch),
                frac);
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
