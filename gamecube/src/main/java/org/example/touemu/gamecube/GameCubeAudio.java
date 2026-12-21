package org.example.touemu.gamecube;

import org.example.touemu.core.Audio;
import org.example.touemu.core.ExperimentalAudio;

import java.util.List;

/**
 * Clean-room Nintendo GameCube Audio Interface (AI) & DSP DMA stereo audio engine
 * per public YAGCD specifications. Reads big-endian 16-bit stereo PCM blocks from MEM1
 * via DSP AI DMA (0xCC005030..0xCC00503A), supports 48 kHz and 32 kHz AI modes, applies
 * hardware AI left/right volume, raises AIDINT on DMA completion, and includes a clean
 * Nintendo DSP 4-bit ADPCM decoder for ARAM voice playback.
 */
public final class GameCubeAudio extends ExperimentalAudio {
    private final GameCubeMemory mem;
    private final GameCubeDsp dsp;

    // Active AI DMA playback cursor
    private boolean dmaActive;
    private int dmaStartAddr;
    private int dmaBlockCount;
    private int dmaCurrentAddr;
    private int dmaBytesRemaining;
    private int dmaCompletedTransfers;

    // Resampler from AI rate (48 kHz or 32 kHz) to host sampleRate()
    private double fracPos;
    private int aiSampleRate = 48_000;
    private int aiControl;
    private int aiVolume = 0xFFFF; // Low byte = left (0..255), high byte = right (0..255)
    private int aiSampleCounter;
    private short lastL;
    private short lastR;

    // Optional DSP HLE voice (for ARAM ADPCM / PCM playback)
    private boolean dspVoiceActive;
    private int dspVoiceAramAddr;
    private int dspVoiceSamples;
    private int dspVoicePos;
    private final short[] dspVoiceCoefs = new short[16];
    private int adpcmHist1;
    private int adpcmHist2;
    private int adpcmBlock = -1;
    private final short[] adpcmOut = new short[14];

    public GameCubeAudio(GameCubeMemory mem, GameCubeDsp dsp) {
        super(List.of(Audio.Track.GC_DSP_AI));
        this.mem = mem;
        this.dsp = dsp;
    }

    public void resetAudio() {
        clear();
        dmaActive = false;
        dmaStartAddr = dmaBlockCount = dmaCurrentAddr = dmaBytesRemaining = 0;
        dmaCompletedTransfers = 0;
        fracPos = 0.0;
        aiSampleRate = 48_000;
        aiControl = 0;
        aiVolume = 0xFFFF;
        aiSampleCounter = 0;
        lastL = lastR = 0;
        dspVoiceActive = false;
        dspVoiceAramAddr = dspVoiceSamples = dspVoicePos = 0;
        adpcmHist1 = adpcmHist2 = 0;
        adpcmBlock = -1;
    }

    public int dmaCompletedTransfers() { return dmaCompletedTransfers; }
    public int aiSampleCounter() {
        // When AI streaming (PSTAT, bit 0) is enabled, the hardware counter advances continuously at 48/32 kHz.
        if ((aiControl & 1) != 0 && !dmaActive) {
            aiSampleCounter++;
        }
        return aiSampleCounter;
    }
    public int aiSampleRate() { return aiSampleRate; }
    public int aiControl() { return aiControl; }
    public int aiVolume() { return aiVolume; }
    public int remainingDmaBlocks() { return Math.max(0, dmaBytesRemaining >>> 5); }

    public void writeAiControl(int value) {
        aiControl = value;
        // Bit 6 (AUX_DSR): 0 = 48 kHz, 1 = 32 kHz (per YAGCD AI_CONTROL 0xCC006C00)
        aiSampleRate = (value & 0x40) != 0 ? 32_000 : 48_000;
        if ((value & 0x20) != 0) aiSampleCounter = 0;
    }

    public void writeAiVolume(int value) {
        aiVolume = value & 0xFFFF;
    }

    public void resetSampleCounter() {
        aiSampleCounter = 0;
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
            // Only restart cursor immediately on rising edge or if buffer was empty;
            // otherwise hardware latches the new address/length when the current transfer wraps.
            if (!wasActive || dmaBytesRemaining < 4) {
                dmaCurrentAddr = dmaStartAddr;
                dmaBytesRemaining = blocks * 32;
            }
        } else if (!enable) {
            dmaActive = false;
            dmaBytesRemaining = 0;
        }
    }

    /** Starts an HLE DSP 4-bit ADPCM voice directly from ARAM (for DSP audio playback/tests). */
    public void playAramAdpcmVoice(int aramAddr, int sampleCount, short[] coefs) {
        dspVoiceAramAddr = aramAddr;
        dspVoiceSamples = Math.max(0, sampleCount);
        dspVoicePos = 0;
        adpcmHist1 = adpcmHist2 = 0;
        adpcmBlock = -1;
        if (coefs != null) {
            System.arraycopy(coefs, 0, dspVoiceCoefs, 0, Math.min(16, coefs.length));
        }
        dspVoiceActive = dspVoiceSamples > 0;
    }

    public void tickFrame(double frameRate) {
        int frames = (int) Math.round(sampleRate() / Math.max(1.0, frameRate));
        advance(Math.min(4096, Math.max(1, frames)));
    }

    /** Advances one sub-frame slice of AI audio so AIDINT callbacks interleave with CPU execution. */
    public void tickSlice(double frameRate, int totalSlices) {
        int perFrame = (int) Math.round(sampleRate() / Math.max(1.0, frameRate));
        int frames = Math.max(1, perFrame / Math.max(1, totalSlices));
        advance(Math.min(1024, frames));
    }

    @Override
    protected int nextSample() {
        if (!audible(Audio.Track.GC_DSP_AI)) return 0;
        double step = (double) aiSampleRate / sampleRate();
        fracPos += step;
        while (fracPos >= 1.0) {
            fracPos -= 1.0;
            stepNativeSample();
        }
        int volL = aiVolume & 0xFF;
        int volR = (aiVolume >>> 8) & 0xFF;
        int outL = clamp16((lastL * volL) / 255);
        int outR = clamp16((lastR * volR) / 255);
        return (outL << 16) | (outR & 0xFFFF);
    }

    private void stepNativeSample() {
        int mixL = 0;
        int mixR = 0;
        if (dmaActive && dmaBytesRemaining >= 4) {
            int addr = 0x8000_0000 | dmaCurrentAddr;
            mixL += (short) mem.read16(addr);
            mixR += (short) mem.read16(addr + 2);
            dmaCurrentAddr = (dmaCurrentAddr + 4) & 0x01FF_FFFC;
            dmaBytesRemaining -= 4;
            aiSampleCounter++;
            if (dmaBytesRemaining < 4) {
                dmaCompletedTransfers++;
                // Continuous hardware AI DMA: reload from the latest latched start/length while enabled
                if (dmaActive && dmaBlockCount > 0) {
                    dmaCurrentAddr = dmaStartAddr;
                    dmaBytesRemaining = dmaBlockCount * 32;
                } else {
                    dmaActive = false;
                    dmaBytesRemaining = 0;
                }
                dsp.signalAiDmaInterrupt(mem);
            }
        } else if ((aiControl & 1) != 0) {
            aiSampleCounter++;
        }
        if (dspVoiceActive) {
            if (dspVoicePos < dspVoiceSamples) {
                short s = decodeAramAdpcm(dspVoicePos++);
                mixL += s;
                mixR += s;
            } else {
                dspVoiceActive = false;
            }
        }
        lastL = (short) clamp16(mixL);
        lastR = (short) clamp16(mixR);
    }

    /** Clean-room GameCube DSP 4-bit ADPCM decoder reading 8-byte frames from 16 MiB ARAM. */
    private short decodeAramAdpcm(int sampleIndex) {
        int block = sampleIndex / 14;
        int inBlock = sampleIndex % 14;
        if (block != adpcmBlock) {
            int base = dspVoiceAramAddr + block * 8;
            int header = dsp.readAramByte(base) & 0xFF;
            int scale = 1 << (header & 0xF);
            int coefIdx = ((header >>> 4) & 7) * 2;
            int c1 = dspVoiceCoefs[coefIdx];
            int c2 = dspVoiceCoefs[coefIdx + 1];
            int yn1 = adpcmHist1;
            int yn2 = adpcmHist2;
            for (int i = 0; i < 14; i++) {
                int raw = dsp.readAramByte(base + 1 + (i >> 1)) & 0xFF;
                int nib = (i & 1) == 0 ? (raw >>> 4) : (raw & 0xF);
                if (nib >= 8) nib -= 16;
                int pred = (c1 * yn1 + c2 * yn2 + 1024) >> 11;
                int sample = clamp16(pred + nib * scale);
                adpcmOut[i] = (short) sample;
                yn2 = yn1;
                yn1 = sample;
            }
            adpcmHist1 = yn1;
            adpcmHist2 = yn2;
            adpcmBlock = block;
        }
        return adpcmOut[inBlock];
    }

    private static int clamp16(int v) {
        return v < -32768 ? -32768 : (v > 32767 ? 32767 : v);
    }
}
