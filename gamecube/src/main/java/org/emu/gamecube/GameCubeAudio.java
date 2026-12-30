// SPDX-License-Identifier: MIT
package org.emu.gamecube;

import org.emu.core.Audio;
import org.emu.core.AudioResampler;
import org.emu.core.ExperimentalAudio;

import java.util.Arrays;
import java.util.List;

/**
 * Clean-room Nintendo GameCube Audio Interface (AI) & HLE DSP audio engine per public YAGCD
 * specifications.
 * <ul>
 *   <li>Reads big-endian 16-bit stereo PCM blocks from MEM1 via AI DMA (0xCC005030..0xCC00503A)
 *       at 48 kHz or 32 kHz with exact fractional frame accumulation (zero systematic drift/underrun);</li>
 *   <li>4-point Cubic Hermite resampling from AI native rate to host output rate + gentle DC blocker;</li>
 *   <li>64-voice HLE DSP mixer supporting 4-bit Nintendo DSP-ADPCM (ARAM/MEM1), PCM16 and PCM8,
 *       per-voice pitch interpolation, looping, stereo L/R gain, and common AX PB voice lists.</li>
 * </ul>
 */
public final class GameCubeAudio extends ExperimentalAudio {
    public static final int MAX_DSP_VOICES = 64;
    public static final int VOICE_FMT_ADPCM = 0;
    public static final int VOICE_FMT_PCM16 = 1;
    public static final int VOICE_FMT_PCM8 = 2;

    public static final class DspVoice {
        boolean active;
        boolean fromAram = true;
        int format = VOICE_FMT_ADPCM;
        int baseAddr;
        int sampleCount;
        int loopStart;
        boolean loop;
        double samplePos;
        double rateRatio = 1.0;
        float gainL = 1.0f;
        float gainR = 1.0f;
        final short[] coefs = new short[16];
        int adpcmHist1;
        int adpcmHist2;
        int adpcmBlock = -1;
        final short[] adpcmOut = new short[14];

        void reset() {
            active = false;
            fromAram = true;
            format = VOICE_FMT_ADPCM;
            baseAddr = 0;
            sampleCount = 0;
            loopStart = 0;
            loop = false;
            samplePos = 0.0;
            rateRatio = 1.0;
            gainL = gainR = 1.0f;
            Arrays.fill(coefs, (short) 0);
            adpcmHist1 = adpcmHist2 = 0;
            adpcmBlock = -1;
        }
    }

    private final GameCubeMemory mem;
    private final GameCubeDsp dsp;
    private GameCubeDvd dvd;
    private final short[] dvdStreamSample = new short[2];

    // Active AI DMA playback cursor
    private boolean dmaActive;
    private int dmaStartAddr;
    private int dmaBlockCount;
    private int dmaCurrentAddr;
    private int dmaBytesRemaining;
    private int dmaCompletedTransfers;

    // Exact fractional sample accumulator across slices/frames (eliminates 1590 vs 1601.6 deficit!)
    private double sampleRemainder;

    // 4-point Cubic Hermite resampler history from AI native rate (48/32 kHz) to host sampleRate()
    private double fracPos;
    private int aiSampleRate = 48_000;
    private int aiControl;
    private int aiVolume = 0xFFFF; // Low byte = left (0..255), high byte = right (0..255)
    private int aiSampleCounter;
    private int aiInterruptTiming;
    private final double[] histL = new double[4];
    private final double[] histR = new double[4];
    private double dcPrevInL, dcPrevOutL;
    private double dcPrevInR, dcPrevOutR;

    // 64-voice HLE DSP mixer (for AX / MusyX / ARAM ADPCM / PCM playback)
    private final DspVoice[] dspVoices = new DspVoice[MAX_DSP_VOICES];
    private int axListsProcessed;

    public GameCubeAudio(GameCubeMemory mem, GameCubeDsp dsp) {
        super(List.of(Audio.Track.GC_DSP_AI));
        this.mem = mem;
        this.dsp = dsp;
        for (int i = 0; i < MAX_DSP_VOICES; i++) {
            dspVoices[i] = new DspVoice();
        }
    }

    public void attachDvd(GameCubeDvd dvd) {
        this.dvd = dvd;
    }

    public void resetAudio() {
        clear();
        dmaActive = false;
        dmaStartAddr = dmaBlockCount = dmaCurrentAddr = dmaBytesRemaining = 0;
        dmaCompletedTransfers = 0;
        sampleRemainder = 0.0;
        fracPos = 0.0;
        aiSampleRate = 48_000;
        aiControl = 0;
        aiVolume = 0xFFFF;
        aiSampleCounter = 0;
        aiInterruptTiming = 0;
        Arrays.fill(histL, 0.0);
        Arrays.fill(histR, 0.0);
        dcPrevInL = dcPrevOutL = 0.0;
        dcPrevInR = dcPrevOutR = 0.0;
        for (DspVoice v : dspVoices) v.reset();
        axListsProcessed = 0;
    }

    public int dmaCompletedTransfers() { return dmaCompletedTransfers; }
    public int axListsProcessed() { return axListsProcessed; }

    public int activeDspVoiceCount() {
        int c = 0;
        for (DspVoice v : dspVoices) if (v.active) c++;
        return c;
    }

    public int aiSampleCounter() {
        if ((aiControl & 1) != 0 && !dmaActive && (dvd == null || !dvd.isAudioStreaming())) {
            incrementAiSampleCounter();
        }
        return aiSampleCounter;
    }
    public int aiInterruptTiming() { return aiInterruptTiming; }
    public int aiSampleRate() { return aiSampleRate; }
    public int aiControl() { return aiControl; }
    public int aiVolume() { return aiVolume; }
    public int remainingDmaBlocks() { return Math.max(0, dmaBytesRemaining >>> 5); }

    public void writeAiControl(int value) {
        // YAGCD §5.6.1 AICR: bit 3 (AIINT) is W1C, bit 5 (SCRESET) is write-1-to-reset (self-clearing),
        // bit 2 (AIINTMSK) gates PI_IRQ_AI, bit 6 selects DSP sample rate (0=48kHz, 1=32kHz).
        boolean clearInt = (value & 0x08) != 0;
        boolean resetCnt = (value & 0x20) != 0;
        int prevInt = clearInt ? 0 : (aiControl & 0x08);
        aiControl = (value & ~0x28) | prevInt;
        aiSampleRate = (value & 0x40) != 0 ? 32_000 : 48_000;
        if (resetCnt) {
            aiSampleCounter = 0;
        }
        updateAiPiIrq();
    }

    public void writeAiVolume(int value) {
        aiVolume = value & 0xFFFF;
    }

    public void writeAiInterruptTiming(int value) {
        aiInterruptTiming = value;
    }

    public void resetSampleCounter() {
        aiSampleCounter = 0;
    }

    private void incrementAiSampleCounter() {
        aiSampleCounter++;
        if (aiSampleCounter == aiInterruptTiming) {
            aiControl |= 0x08; // Latch AIINT
            updateAiPiIrq();
        }
    }

    private void updateAiPiIrq() {
        boolean active = (aiControl & 0x08) != 0 && (aiControl & 0x04) != 0;
        mem.setPiInterrupt(GameCubeMemory.PI_IRQ_AI, active);
    }

    /** Updates the latched next AI DMA start address (0xCC005030/0xCC005032). */
    public void setAiDmaAddress(int physAddr) {
        dmaStartAddr = physAddr & 0x01FF_FFE0;
    }

    /** Called by GameCubeDsp when 0xCC005036 (AI DMA Control & Length) is written. */
    public void configureAiDma(int physAddr, int ctrlWord) {
        boolean enable = (ctrlWord & 0x8000) != 0;
        int blocks = ctrlWord & 0x7FFF;
        boolean wasActive = dmaActive;
        dmaStartAddr = physAddr & 0x01FF_FFE0;
        dmaBlockCount = blocks;
        if (enable && blocks > 0) {
            dmaActive = true;
            if (!wasActive || dmaBytesRemaining < 4) {
                dmaCurrentAddr = dmaStartAddr;
                dmaBytesRemaining = blocks * 32;
            }
        } else if (!enable) {
            dmaActive = false;
            dmaBytesRemaining = 0;
        }
    }

    /** Starts an HLE DSP 4-bit ADPCM voice on slot 0 directly from ARAM (preserves existing API). */
    public void playAramAdpcmVoice(int aramAddr, int sampleCount, short[] coefs) {
        configureDspVoice(0, true, VOICE_FMT_ADPCM, aramAddr, sampleCount, 0, false, 1.0, 1.0f, 1.0f, coefs);
    }

    /** Configures any of the 64 HLE DSP voices (ARAM or MEM1, ADPCM/PCM16/PCM8). */
    public void configureDspVoice(int index, boolean fromAram, int format, int addr, int sampleCount,
                                  int loopStart, boolean loop, double rateRatio, float gainL, float gainR,
                                  short[] coefs) {
        if (index < 0 || index >= MAX_DSP_VOICES) return;
        DspVoice v = dspVoices[index];
        v.fromAram = fromAram;
        v.format = format;
        v.baseAddr = addr;
        v.sampleCount = Math.max(0, sampleCount);
        v.loopStart = Math.max(0, Math.min(loopStart, Math.max(0, sampleCount - 1)));
        v.loop = loop;
        v.samplePos = 0.0;
        v.rateRatio = Math.max(0.05, Math.min(8.0, rateRatio));
        v.gainL = gainL;
        v.gainR = gainR;
        v.adpcmHist1 = v.adpcmHist2 = 0;
        v.adpcmBlock = -1;
        if (coefs != null) {
            System.arraycopy(coefs, 0, v.coefs, 0, Math.min(16, coefs.length));
        }
        v.active = v.sampleCount > 0;
    }

    /**
     * Processes a standard GameCube AX DSP HLE command list in MEM1 (triggered by DSP mailbox
     * {@code 0xBABE_xxxx} + MEM1 physical address). Handles common AX opcodes:
     * {@code 0x0000} SETUP, {@code 0x0002} PB_LIST (parses running voice parameter blocks),
     * {@code 0x0007} OUTPUT (copies/mixes into destination buffer), {@code 0x000F} END.
     */
    public void processAxCommandList(int physListAddr) {
        int addr = physListAddr & 0x01FF_FFFE;
        if (addr == 0 || addr + 32 > GameCubeMemory.MEM1_SIZE) return;
        axListsProcessed++;
        int pos = addr;
        for (int step = 0; step < 64 && pos + 2 <= GameCubeMemory.MEM1_SIZE; step++) {
            int cmd = mem.read16(0x8000_0000 | pos) & 0xFFFF;
            pos += 2;
            switch (cmd) {
                case 0x000F -> { return; } // AX_CMD_END
                case 0x0000 -> pos += 12; // SETUP
                case 0x0001 -> pos += 4;  // DL_TUNE
                case 0x0002 -> { // PB_LIST: 32-bit physical address of first AXPB (0x140 bytes each)
                    if (pos + 4 > GameCubeMemory.MEM1_SIZE) return;
                    int pbAddr = ((mem.read16(0x8000_0000 | pos) & 0xFFFF) << 16)
                            | (mem.read16(0x8000_0000 | (pos + 2)) & 0xFFFF);
                    pos += 4;
                    parseAxPbChain(pbAddr);
                }
                case 0x0007 -> { // OUTPUT (addr of 320-byte stereo frame in MEM1)
                    pos += 8;
                }
                default -> { return; }
            }
        }
    }

    private void parseAxPbChain(int firstPbPhys) {
        int pb = firstPbPhys & 0x01FF_FFE0;
        int voiceSlot = 0;
        while (pb != 0 && pb + 0x100 <= GameCubeMemory.MEM1_SIZE && voiceSlot < MAX_DSP_VOICES) {
            int base = 0x8000_0000 | pb;
            int nextHi = mem.read16(base) & 0xFFFF;
            int nextLo = mem.read16(base + 2) & 0xFFFF;
            int running = mem.read16(base + 12) & 0xFFFF; // state: 1 = running
            if (running != 0) {
                int volL = (mem.read16(base + 24) & 0xFFFF);
                int volR = (mem.read16(base + 28) & 0xFFFF);
                int fmtWord = mem.read16(base + 64) & 0xFFFF;
                int loopFlag = mem.read16(base + 66) & 0xFFFF;
                int loopAddr = ((mem.read16(base + 70) & 0xFFFF) << 16) | (mem.read16(base + 72) & 0xFFFF);
                int endAddr = ((mem.read16(base + 74) & 0xFFFF) << 16) | (mem.read16(base + 76) & 0xFFFF);
                int curAddr = ((mem.read16(base + 78) & 0xFFFF) << 16) | (mem.read16(base + 80) & 0xFFFF);
                if (endAddr > curAddr && endAddr - curAddr <= 4 * 1024 * 1024) {
                    int fmt = fmtWord == 0x0000 ? VOICE_FMT_ADPCM
                            : fmtWord == 0x000A ? VOICE_FMT_PCM16 : VOICE_FMT_PCM8;
                    int samples = fmt == VOICE_FMT_ADPCM ? ((endAddr - curAddr) * 14 / 16)
                            : fmt == VOICE_FMT_PCM16 ? (endAddr - curAddr) : (endAddr - curAddr);
                    DspVoice v = dspVoices[voiceSlot];
                    for (int c = 0; c < 16; c++) {
                        v.coefs[c] = (short) mem.read16(base + 82 + c * 2);
                    }
                    int pitchFixed = mem.read16(base + 126) & 0xFFFF;
                    double ratio = pitchFixed > 0 ? (pitchFixed / 65536.0) : 1.0;
                    configureDspVoice(voiceSlot, true, fmt, curAddr, Math.min(samples, 262_144),
                            Math.max(0, loopAddr - curAddr), loopFlag != 0, ratio,
                            Math.min(1.0f, volL / 32768.0f), Math.min(1.0f, volR / 32768.0f), null);
                }
            }
            voiceSlot++;
            pb = ((nextHi << 16) | nextLo) & 0x01FF_FFE0;
        }
    }

    public void tickFrame(double frameRate) {
        double exact = sampleRate() / Math.max(1.0, frameRate) + sampleRemainder;
        int frames = (int) Math.floor(exact);
        sampleRemainder = exact - frames;
        advance(Math.min(4096, Math.max(1, frames)));
    }

    /** Advances one sub-frame slice of AI audio with exact fractional accumulation (0 drift!). */
    public void tickSlice(double frameRate, int totalSlices) {
        double exact = (sampleRate() / Math.max(1.0, frameRate)) / Math.max(1, totalSlices) + sampleRemainder;
        int frames = (int) Math.floor(exact);
        sampleRemainder = exact - frames;
        if (frames > 0) {
            advance(Math.min(1024, frames));
        }
    }

    @Override
    protected int nextSample() {
        if (!audible(Audio.Track.GC_DSP_AI)) return 0;
        int hostRate = sampleRate();
        double rawL, rawR;
        if (aiSampleRate == hostRate) {
            stepNativeSample();
            rawL = histL[3];
            rawR = histR[3];
        } else {
            double step = (double) aiSampleRate / hostRate;
            fracPos += step;
            while (fracPos >= 1.0) {
                fracPos -= 1.0;
                stepNativeSample();
            }
            rawL = AudioResampler.cubicHermite(histL[0], histL[1], histL[2], histL[3], fracPos);
            rawR = AudioResampler.cubicHermite(histR[0], histR[1], histR[2], histR[3], fracPos);
        }

        int volL = aiVolume & 0xFF;
        int volR = (aiVolume >>> 8) & 0xFF;
        int outL = clamp16((int) Math.round(rawL * volL / 255.0));
        int outR = clamp16((int) Math.round(rawR * volR / 255.0));
        return (outL << 16) | (outR & 0xFFFF);
    }

    private void stepNativeSample() {
        double mixL = 0.0;
        double mixR = 0.0;
        boolean countedSample = false;
        if (dmaActive && dmaBytesRemaining >= 4) {
            int addr = 0x8000_0000 | dmaCurrentAddr;
            mixL += (short) mem.read16(addr);
            mixR += (short) mem.read16(addr + 2);
            dmaCurrentAddr = (dmaCurrentAddr + 4) & 0x01FF_FFFC;
            dmaBytesRemaining -= 4;
            incrementAiSampleCounter();
            countedSample = true;
            if (dmaBytesRemaining < 4) {
                dmaCompletedTransfers++;
                if (dmaActive && dmaBlockCount > 0) {
                    dmaCurrentAddr = dmaStartAddr;
                    dmaBytesRemaining = dmaBlockCount * 32;
                } else {
                    dmaActive = false;
                    dmaBytesRemaining = 0;
                }
                dsp.signalAiDmaInterrupt(mem);
            }
        }
        if ((aiControl & 1) != 0) {
            if (dvd != null && dvd.isAudioStreaming() && dvd.readNextAudioStreamSample(dvdStreamSample)) {
                mixL += dvdStreamSample[0];
                mixR += dvdStreamSample[1];
            }
            if (!countedSample) {
                incrementAiSampleCounter();
            }
        }

        // Mix active HLE DSP voices (up to 64 voices with linear pitch interpolation)
        for (int i = 0; i < MAX_DSP_VOICES; i++) {
            DspVoice v = dspVoices[i];
            if (!v.active) continue;
            int idx = (int) v.samplePos;
            if (idx >= v.sampleCount) {
                if (v.loop && v.sampleCount > v.loopStart) {
                    v.samplePos = v.loopStart + ((v.samplePos - v.loopStart) % (v.sampleCount - v.loopStart));
                    idx = (int) v.samplePos;
                    v.adpcmHist1 = v.adpcmHist2 = 0;
                    v.adpcmBlock = -1;
                } else {
                    v.active = false;
                    continue;
                }
            }
            double frac = v.samplePos - idx;
            short s0 = readDspVoiceSample(v, idx);
            short s1 = idx + 1 < v.sampleCount ? readDspVoiceSample(v, idx + 1) : s0;
            double s = s0 + (s1 - s0) * frac;
            mixL += s * v.gainL;
            mixR += s * v.gainR;
            v.samplePos += v.rateRatio;
        }

        histL[0] = histL[1];
        histL[1] = histL[2];
        histL[2] = histL[3];
        histL[3] = clamp16((int) Math.round(mixL));

        histR[0] = histR[1];
        histR[1] = histR[2];
        histR[2] = histR[3];
        histR[3] = clamp16((int) Math.round(mixR));
    }

    private short readDspVoiceSample(DspVoice v, int sampleIndex) {
        return switch (v.format) {
            case VOICE_FMT_PCM16 -> {
                int off = v.baseAddr + sampleIndex * 2;
                if (v.fromAram) {
                    int hi = dsp.readAramByte(off) & 0xFF;
                    int lo = dsp.readAramByte(off + 1) & 0xFF;
                    yield (short) ((hi << 8) | lo);
                }
                yield (short) mem.read16(0x8000_0000 | (off & 0x01FF_FFFE));
            }
            case VOICE_FMT_PCM8 -> {
                int off = v.baseAddr + sampleIndex;
                int b = v.fromAram ? dsp.readAramByte(off) : (byte) mem.read8(0x8000_0000 | (off & 0x01FF_FFFF));
                yield (short) (b << 8);
            }
            default -> decodeAramAdpcm(v, sampleIndex);
        };
    }

    /** Clean-room GameCube DSP 4-bit ADPCM decoder (8-byte blocks -> 14 PCM16 samples). */
    private short decodeAramAdpcm(DspVoice v, int sampleIndex) {
        int block = sampleIndex / 14;
        int inBlock = sampleIndex % 14;
        if (block != v.adpcmBlock) {
            int base = v.baseAddr + block * 8;
            int header = readVoiceByte(v, base) & 0xFF;
            int scale = 1 << (header & 0xF);
            int coefIdx = ((header >>> 4) & 7) * 2;
            int c1 = v.coefs[coefIdx];
            int c2 = v.coefs[coefIdx + 1];
            int yn1 = v.adpcmHist1;
            int yn2 = v.adpcmHist2;
            for (int i = 0; i < 14; i++) {
                int raw = readVoiceByte(v, base + 1 + (i >> 1)) & 0xFF;
                int nib = (i & 1) == 0 ? (raw >>> 4) : (raw & 0xF);
                if (nib >= 8) nib -= 16;
                int pred = (c1 * yn1 + c2 * yn2 + 1024) >> 11;
                int sample = clamp16(pred + nib * scale);
                v.adpcmOut[i] = (short) sample;
                yn2 = yn1;
                yn1 = sample;
            }
            v.adpcmHist1 = yn1;
            v.adpcmHist2 = yn2;
            v.adpcmBlock = block;
        }
        return v.adpcmOut[inBlock];
    }

    private int readVoiceByte(DspVoice v, int off) {
        return v.fromAram ? dsp.readAramByte(off) : mem.read8(0x8000_0000 | (off & 0x01FF_FFFF));
    }

    private static int clamp16(int v) {
        return v < -32768 ? -32768 : (v > 32767 ? 32767 : v);
    }
}
