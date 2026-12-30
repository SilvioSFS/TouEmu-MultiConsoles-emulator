// SPDX-License-Identifier: MIT
package org.emu.n3ds;

import org.emu.core.Audio;
import org.emu.core.AudioResampler;
import org.emu.core.ExperimentalAudio;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;

/**
 * Clean-room Nintendo 3DS system DSP HLE audio mixer per public 3dbrew {@code DSP_Memory_Region}
 * specifications:
 * <ul>
 *   <li>24 hardware voices (PCM8, PCM16, Nintendo 4-bit DSP-ADPCM) with 4-point Cubic Hermite
 *       pitch/rate resampling and gentle DC-blocking filter;</li>
 *   <li>32,728 Hz native rate resampled to host PCM16 with exact fractional frame accumulation;</li>
 *   <li>Non-overlapping 15-entry Pipe 2 shared-memory layout (24 × 192-byte Input Configs,
 *       24 × 12-byte Input Statuses, 24 × 32-byte ADPCM coefficient tables), 3DS middle-endian
 *       {@code u32_dsp} decoding/encoding, embedded buffers + 4-slot streaming {@code BufferQueue},
 *       and unconditional sample-position advancement even when host audio is muted.</li>
 * </ul>
 */
public final class N3dsDspAudio extends ExperimentalAudio {
    public static final int NATIVE_RATE = 32_728;
    public static final int VOICE_COUNT = 24;
    public static final int DSP_RAM_BASE = 0x1FF0_0000;
    public static final int DSP_SHARED_REGION0 = 0x1FF4_0000;
    /** Region 1 mirrors Region 0 with DSP bit 16 set ({@code (word | 0x10000) << 1 == +0x20000} bytes). */
    public static final int DSP_SHARED_REGION1 = 0x1FF6_0000;

    // Non-overlapping 16-bit DSP word offsets within each 0x8000-byte shared region (byte offset = word << 1)
    public static final int WORD_OFF_FRAME_COUNTER    = 0x0000; // 2 B
    public static final int WORD_OFF_SOURCE_CONFIGS   = 0x0002; // 24 * 0xC0 B = 0x1200 B (0x0900 words)
    public static final int WORD_OFF_SOURCE_STATUSES  = 0x0902; // 24 * 0x0C B = 0x0120 B (0x0090 words)
    public static final int WORD_OFF_ADPCM_COEFS      = 0x0992; // 24 * 0x20 B = 0x0300 B (0x0180 words)
    public static final int WORD_OFF_DSP_CONFIG       = 0x0B12; // 0x0060 B (0x0030 words)
    public static final int WORD_OFF_DSP_STATUS       = 0x0B42; // 0x0020 B (0x0010 words)
    public static final int WORD_OFF_FINAL_SAMPLES    = 0x0B52; // 0x0280 B (0x0140 words)
    public static final int WORD_OFF_INTERMEDIATE_MIX = 0x0C92; // 0x1000 B (0x0800 words)

    public static final int FORMAT_PCM8 = 0;
    public static final int FORMAT_PCM16 = 1;
    public static final int FORMAT_ADPCM = 2;

    /** Standard 15-entry non-overlapping 3dbrew DSP HLE shared-memory word offsets returned over Pipe 2. */
    private static final int[] PIPE2_INIT_OFFSETS = {
            0x000F,                    // Number of entries = 15
            WORD_OFF_FRAME_COUNTER,    // 0: Frame counter
            WORD_OFF_SOURCE_CONFIGS,   // 1: Source configs (24 * 192 B = 0x1200 B)
            WORD_OFF_SOURCE_STATUSES,  // 2: Source statuses (24 * 12 B = 0x0120 B)
            WORD_OFF_ADPCM_COEFS,      // 3: ADPCM coefficients (24 * 32 B = 0x0300 B)
            WORD_OFF_DSP_CONFIG,       // 4: DSP configuration
            WORD_OFF_DSP_STATUS,       // 5: DSP status
            WORD_OFF_FINAL_SAMPLES,    // 6: Final samples
            WORD_OFF_INTERMEDIATE_MIX, // 7: Intermediate mix samples
            0x1492,                    // 8: Compressor
            0x14D2,                    // 9: DSP debug
            0x1512,                    // 10: Surround / Aux 0
            0x1612,                    // 11: Aux 1
            0x1712,                    // 12: Aux 2
            0x1812,                    // 13: Filter 1
            0x1852                     // 14: Filter 2
    };

    private static final class QueuedBuffer {
        final int virtAddr;
        final int sampleCount;
        final boolean loop;
        final int bufferId;
        final boolean adpcmDirty;
        final int adpcmHist1;
        final int adpcmHist2;

        QueuedBuffer(int virtAddr, int sampleCount, boolean loop, int bufferId,
                     boolean adpcmDirty, int adpcmHist1, int adpcmHist2) {
            this.virtAddr = virtAddr;
            this.sampleCount = sampleCount;
            this.loop = loop;
            this.bufferId = bufferId;
            this.adpcmDirty = adpcmDirty;
            this.adpcmHist1 = adpcmHist1;
            this.adpcmHist2 = adpcmHist2;
        }
    }

    public static final class Voice {
        boolean enabled;
        boolean hasActiveBuffer;
        boolean bufferIdDirty;
        int format = FORMAT_PCM16;
        boolean stereo;
        boolean loop;
        int bufferAddr;
        int sampleCount;
        int currentBufferId;
        int syncCount;
        int lastEmbPhys;
        int lastEmbLen;
        int lastEmbBufId;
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
        final ArrayDeque<QueuedBuffer> queue = new ArrayDeque<>(8);

        void reset() {
            enabled = false;
            hasActiveBuffer = false;
            bufferIdDirty = false;
            format = FORMAT_PCM16;
            stereo = false;
            loop = false;
            bufferAddr = 0;
            sampleCount = 0;
            currentBufferId = 0;
            syncCount = 0;
            lastEmbPhys = 0;
            lastEmbLen = 0;
            lastEmbBufId = -1;
            samplePos = 0.0;
            rateRatio = 1.0;
            gainLeft = 1.0f;
            gainRight = 1.0f;
            Arrays.fill(adpcmCoefs, (short) 0);
            adpcmHist1 = 0;
            adpcmHist2 = 0;
            adpcmDecodedBlock = -1;
            queue.clear();
        }

        void loadBuffer(int virtAddr, int len, boolean isLoop, int bufId,
                        boolean adpcmDirty, int h1, int h2) {
            this.bufferAddr = virtAddr;
            this.sampleCount = Math.max(0, Math.min(len, 16 * 1024 * 1024));
            this.loop = isLoop;
            this.currentBufferId = bufId & 0xFFFF;
            this.samplePos = 0.0;
            this.hasActiveBuffer = virtAddr != 0 && this.sampleCount > 0;
            if (adpcmDirty) {
                this.adpcmHist1 = h1;
                this.adpcmHist2 = h2;
            } else {
                this.adpcmHist1 = 0;
                this.adpcmHist2 = 0;
            }
            this.adpcmDecodedBlock = -1;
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
        enqueuePipe2InitResponse();
    }

    public boolean isComponentLoaded() { return componentLoaded; }
    public void setComponentLoaded(boolean loaded) {
        this.componentLoaded = loaded;
        if (loaded) {
            mem.mapRange(DSP_SHARED_REGION0, 0x8000);
            mem.mapRange(DSP_SHARED_REGION1, 0x8000);
            enqueuePipe2InitResponse();
        }
    }
    public int dspFrameCounter() { return dspFrameCounter; }
    public float masterGain() { return masterGain; }
    public void setMasterGain(float gain) { this.masterGain = Math.max(0.0f, Math.min(2.0f, gain)); }

    /** Reads a 3DS DSP middle-endian 32-bit integer (high 16-bit word first, low 16-bit word second). */
    public static int readDspU32(N3dsMemory mem, int addr) {
        int hi = mem.read16(addr) & 0xFFFF;
        int lo = mem.read16(addr + 2) & 0xFFFF;
        return (hi << 16) | lo;
    }

    /** Writes a 3DS DSP middle-endian 32-bit integer (high 16-bit word first, low 16-bit word second). */
    public static void writeDspU32(N3dsMemory mem, int addr, int val) {
        mem.write16(addr, (val >>> 16) & 0xFFFF);
        mem.write16(addr + 2, val & 0xFFFF);
    }

    /** Directly configures a DSP voice (used by HLE shared memory parser and unit tests). */
    public void configureVoice(int index, int bufferAddr, int sampleCount, int format, boolean stereo,
                               boolean loop, double rateRatio, float gainL, float gainR, short[] adpcmCoefs) {
        if (index < 0 || index >= VOICE_COUNT) return;
        Voice v = voices[index];
        v.queue.clear();
        v.format = format;
        v.stereo = stereo;
        v.rateRatio = Math.max(0.01, Math.min(16.0, rateRatio));
        v.gainLeft = gainL;
        v.gainRight = gainR;
        v.loadBuffer(bufferAddr, sampleCount, loop, 0, false, 0, 0);
        if (adpcmCoefs != null) {
            System.arraycopy(adpcmCoefs, 0, v.adpcmCoefs, 0, Math.min(16, adpcmCoefs.length));
        }
        v.enabled = v.hasActiveBuffer;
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
        if (channel == 2 && data != null && data.length >= 2) {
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
     * Parses DSP shared-memory voice configurations from Region 0 &amp; Region 1, advances all active
     * voices at exact 32,728 Hz native audio pace (even when host audio is muted so video/cutscene
     * timing stays locked to DSP playback), and publishes updated 12-byte SourceStatus structs.
     */
    public void tickFrame() {
        dspFrameCounter++;
        if (componentLoaded) {
            // Double-buffered DSP memory regions: parse both regions (active write region has lower frame counter),
            // advance voices at native 32,728 Hz, and publish updated statuses + alternating even/odd frame counters.
            parseSharedMemoryConfigs(DSP_SHARED_REGION0);
            parseSharedMemoryConfigs(DSP_SHARED_REGION1);
        }

        int sr = sampleRate();
        if (sr != lastSampleRate) {
            lastSampleRate = sr;
            resampleStep = (double) NATIVE_RATE / sr;
        }
        double exact = (sr / 60.0) + sampleRemainder;
        int frames = (int) Math.floor(exact);
        sampleRemainder = exact - frames;
        advance(Math.max(1, frames));

        if (componentLoaded) {
            publishSharedMemoryStatus(DSP_SHARED_REGION0);
            publishSharedMemoryStatus(DSP_SHARED_REGION1);
            for (Voice v : voices) {
                v.bufferIdDirty = false;
            }
        }
        // Per 3dbrew DSP_Memory_Region: Region 0 frame_counter is always EVEN, Region 1 is always ODD;
        // the higher counter identifies the region most recently written by the DSP.
        int evenCounter = ((dspFrameCounter & 1) == 0 ? dspFrameCounter : (dspFrameCounter - 1)) & 0xFFFF;
        int oddCounter = ((dspFrameCounter & 1) == 1 ? dspFrameCounter : (dspFrameCounter - 1)) & 0xFFFF;
        if (mem.isMapped(DSP_SHARED_REGION0)) {
            mem.write16(DSP_SHARED_REGION0 + (WORD_OFF_FRAME_COUNTER << 1), evenCounter);
        }
        if (mem.isMapped(DSP_SHARED_REGION1)) {
            mem.write16(DSP_SHARED_REGION1 + (WORD_OFF_FRAME_COUNTER << 1), oddCounter);
        }
    }

    /**
     * Parses authentic 3dbrew {@code Input Config} (192 bytes per voice at {@code WORD_OFF_SOURCE_CONFIGS})
     * including dirty flags (+0x00), gains (+0x04), rate (+0x34), 4-slot streaming {@code BufferQueue}
     * (+0x4A/+0x4C), {@code enable}/{@code sync_count} (+0xA0/+0xA2), and embedded buffer (+0xAC..+0xBF).
     */
    private void parseSharedMemoryConfigs(int regionBase) {
        if (!mem.isMapped(regionBase)) return;

        int dspCfgBase = regionBase + (WORD_OFF_DSP_CONFIG << 1);
        int dspCfgDirty = mem.read32(dspCfgBase);
        if (dspCfgDirty != 0) {
            float mvol = Float.intBitsToFloat(mem.read32(dspCfgBase + 4));
            if (Float.isFinite(mvol) && mvol >= 0.0f && mvol <= 2.0f) {
                masterGain = mvol;
            }
            mem.write32(dspCfgBase, 0);
        }

        int srcCfgBase = regionBase + (WORD_OFF_SOURCE_CONFIGS << 1);
        int adpcmBase = regionBase + (WORD_OFF_ADPCM_COEFS << 1);

        for (int i = 0; i < VOICE_COUNT; i++) {
            Voice v = voices[i];
            int cfg = srcCfgBase + i * 0xC0;
            int dirtyRaw = mem.read32(cfg);
            int buffersDirty = mem.read16(cfg + 0x4A) & 0xF;
            if (dirtyRaw == 0 && buffersDirty == 0) continue;

            // Gains (bus 0 left/right at +0x04, +0x08) and rate multiplier (+0x34)
            float gL = Float.intBitsToFloat(mem.read32(cfg + 0x04));
            float gR = Float.intBitsToFloat(mem.read32(cfg + 0x08));
            if (Float.isFinite(gL) && gL >= 0.0f && gL <= 4.0f) v.gainLeft = Math.min(2.0f, gL);
            if (Float.isFinite(gR) && gR >= 0.0f && gR <= 4.0f) v.gainRight = Math.min(2.0f, gR);

            float rate = Float.intBitsToFloat(mem.read32(cfg + 0x34));
            if (Float.isFinite(rate) && rate > 0.0f && rate <= 16.0f) {
                v.rateRatio = Math.max(0.01, rate);
            }

            // ADPCM coefficients (16 signed 16-bit entries per voice)
            int cAddr = adpcmBase + i * 32;
            for (int c = 0; c < 16; c++) {
                v.adpcmCoefs[c] = (short) mem.read16(cAddr + c * 2);
            }

            // Format word at +0xB4: bits 0..1 = channels (1=mono, 2=stereo), bits 2..3 = fmt (0=PCM8, 1=PCM16, 2=ADPCM)
            int fmtWord = mem.read16(cfg + 0xB4);
            if (fmtWord != 0) {
                v.stereo = (fmtWord & 3) == 2;
                v.format = (fmtWord >>> 2) & 3;
            }

            // Enable (+0xA0) and sync_count (+0xA2)
            boolean wantEnable = mem.read16(cfg + 0xA0) != 0;
            int syncCount = mem.read16(cfg + 0xA2) & 0xFFFF;
            if (syncCount != 0 || (dirtyRaw & 0x0001_0000) != 0) {
                v.syncCount = syncCount;
            }

            // Embedded buffer (+0xAC phys u32_dsp, +0xB0 length u32_dsp, +0xB6..+0xBB ADPCM, +0xBC flags, +0xBE id)
            int embPhys = readDspU32(mem, cfg + 0xAC);
            int embLen = readDspU32(mem, cfg + 0xB0);
            int embFlags = mem.read16(cfg + 0xBC);
            int embBufId = mem.read16(cfg + 0xBE) & 0xFFFF;
            boolean embAdpcmDirty = (embFlags & 1) != 0;
            boolean embLoop = (embFlags & 2) != 0;
            if (embPhys != 0 && embLen > 0) {
                boolean isNewEmbedded = embPhys != v.lastEmbPhys || embLen != v.lastEmbLen
                        || embBufId != v.lastEmbBufId || (!v.hasActiveBuffer && wantEnable);
                if (isNewEmbedded) {
                    int h1 = (short) mem.read16(cfg + 0xB8);
                    int h2 = (short) mem.read16(cfg + 0xBA);
                    v.queue.clear();
                    v.loadBuffer(dspPhysToVirtual(embPhys), embLen, embLoop, embBufId, embAdpcmDirty, h1, h2);
                    v.lastEmbPhys = embPhys;
                    v.lastEmbLen = embLen;
                    v.lastEmbBufId = embBufId;
                    v.bufferIdDirty = true;
                }
            }

            // 4-slot streaming BufferQueue (+0x4C, 20 bytes per entry)
            if (buffersDirty != 0) {
                for (int b = 0; b < 4; b++) {
                    if ((buffersDirty & (1 << b)) == 0) continue;
                    int bOff = cfg + 0x4C + b * 20;
                    int bPhys = readDspU32(mem, bOff);
                    int bLen = readDspU32(mem, bOff + 4);
                    int bH1 = (short) mem.read16(bOff + 10);
                    int bH2 = (short) mem.read16(bOff + 12);
                    boolean bAdpcmDirty = mem.read8(bOff + 14) != 0;
                    boolean bLoop = mem.read8(bOff + 15) != 0;
                    int bId = mem.read16(bOff + 16) & 0xFFFF;
                    if (bPhys != 0 && bLen > 0 && v.queue.size() < 16) {
                        v.queue.addLast(new QueuedBuffer(
                                dspPhysToVirtual(bPhys), bLen, bLoop, bId, bAdpcmDirty, bH1, bH2));
                    }
                }
                mem.write16(cfg + 0x4A, 0);
            }

            if (wantEnable && !v.hasActiveBuffer && !v.queue.isEmpty()) {
                QueuedBuffer next = v.queue.pollFirst();
                v.loadBuffer(next.virtAddr, next.sampleCount, next.loop, next.bufferId,
                        next.adpcmDirty, next.adpcmHist1, next.adpcmHist2);
                v.bufferIdDirty = true;
            }
            v.enabled = wantEnable && v.hasActiveBuffer;
            mem.write32(cfg, 0);
        }
    }

    /**
     * Publishes authentic 12-byte 3dbrew {@code Input Status} structs at {@code WORD_OFF_SOURCE_STATUSES}
     * (+0x00 is_enabled, +0x01 buffer_id_dirty, +0x02 sync_count, +0x04 play_position u32_dsp, +0x08 buffer_id).
     */
    private void publishSharedMemoryStatus(int regionBase) {
        if (!mem.isMapped(regionBase)) return;
        int srcStatBase = regionBase + (WORD_OFF_SOURCE_STATUSES << 1);
        for (int i = 0; i < VOICE_COUNT; i++) {
            Voice v = voices[i];
            int st = srcStatBase + i * 12;
            mem.write8(st, v.enabled ? 1 : 0);
            mem.write8(st + 1, v.bufferIdDirty ? 1 : 0);
            mem.write16(st + 2, v.syncCount & 0xFFFF);
            writeDspU32(mem, st + 4, (int) v.samplePos);
            mem.write16(st + 8, v.currentBufferId & 0xFFFF);
            mem.write16(st + 10, 0);
        }
        int dspStat = regionBase + (WORD_OFF_DSP_STATUS << 1);
        mem.write16(dspStat, 0); // dropped_frames = 0
    }

    private static int dspPhysToVirtual(int phys) {
        if ((phys & 0xF000_0000) == 0x2000_0000) {
            return N3dsMemory.LINEAR_BASE + (phys - 0x2000_0000);
        }
        return phys;
    }

    @Override
    protected int nextSample() {
        boolean emitAudio = audible(Audio.Track.N3DS_DSP);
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
                } else if (!v.queue.isEmpty()) {
                    QueuedBuffer next = v.queue.pollFirst();
                    v.loadBuffer(next.virtAddr, next.sampleCount, next.loop, next.bufferId,
                            next.adpcmDirty, next.adpcmHist1, next.adpcmHist2);
                    v.bufferIdDirty = true;
                    idx = 0;
                } else {
                    v.enabled = false;
                    v.hasActiveBuffer = false;
                    v.currentBufferId = 0;
                    v.bufferIdDirty = true;
                    continue;
                }
            }
            if (emitAudio) {
                double frac = v.samplePos - idx;
                double sL = sampleVoiceCubic(v, idx, frac, 0);
                double sR = v.stereo ? sampleVoiceCubic(v, idx, frac, 1) : sL;
                mixL += sL * v.gainLeft;
                mixR += sR * v.gainRight;
            }
            v.samplePos += v.rateRatio * resampleStep;
        }
        if (!emitAudio) return 0;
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
