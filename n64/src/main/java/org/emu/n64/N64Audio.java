// SPDX-License-Identifier: MIT
package org.emu.n64;

import org.emu.core.ExperimentalAudio;
import org.emu.core.StateCodec;

import java.util.List;

/** Audio Interface with two DMA slots (zero-allocation ring buffer) and stereo PCM16 from RDRAM. */
final class N64Audio extends ExperimentalAudio {
    private final int dacClock;
    private final byte[] ram;
    private final Runnable completed;
    private final int[] dmaStart = new int[2];
    private final int[] dmaLen = new int[2];
    private int dmaHead;
    private int dmaCount;
    private int address, control, rate, bitrate, position;
    private long phase;

    N64Audio(byte[] ram, Runnable completed, int tv) {
        super(List.of(Track.N64_AI));
        this.ram = ram;
        dacClock = tv == 0 ? 49_656_530 : tv == 2 ? 48_628_316 : 48_681_812;
        this.completed = completed;
    }

    void reset() {
        address = control = rate = bitrate = position = 0;
        phase = 0;
        dmaHead = dmaCount = 0;
        clear();
    }

    int read(int register) {
        return switch (register) {
            case 0 -> address;
            case 4 -> dmaCount == 0 ? 0 : dmaLen[dmaHead] - position;
            case 8 -> control;
            case 12 -> (dmaCount == 0 ? 0 : 0x40000000)
                    | (dmaCount == 2 ? 0x80000001 : 0)
                    | (control != 0 ? 0x02000000 : 0);
            case 16 -> rate;
            case 20 -> bitrate;
            default -> 0;
        };
    }

    void write(int register, int value) {
        switch (register) {
            case 0 -> address = value & 0x00fffff8;
            case 4 -> {
                int length = value & 0x3fff8;
                if (length != 0 && dmaCount < 2) {
                    if (address > ram.length - length) throw new UnsupportedOperationException("DMA de áudio fora da RDRAM.");
                    int slot = (dmaHead + dmaCount) & 1;
                    dmaStart[slot] = address;
                    dmaLen[slot] = length;
                    dmaCount++;
                }
            }
            case 8 -> control = value & 1;
            case 16 -> rate = value & 0x3fff;
            case 20 -> bitrate = value & 15;
            default -> { }
        }
    }

    @Override
    protected int nextSample() {
        if (control == 0 || dmaCount == 0) return 0;
        int offset = dmaStart[dmaHead] + position;
        int stereo = ((ram[offset] & 255) << 24) | ((ram[offset + 1] & 255) << 16)
                | ((ram[offset + 2] & 255) << 8) | (ram[offset + 3] & 255);
        long divider = (long) (rate + 1) * sampleRate();
        phase += dacClock;
        while (phase >= divider && dmaCount > 0) {
            phase -= divider;
            position += 4;
            if (position == dmaLen[dmaHead]) {
                dmaHead ^= 1;
                dmaCount--;
                position = 0;
                completed.run();
            }
        }
        if (dmaCount == 0) phase = 0;
        return audible(Track.N64_AI) ? stereo : 0;
    }

    void saveState(StateCodec.Writer out) {
        out.writeInt(address);
        out.writeInt(control);
        out.writeInt(rate);
        out.writeInt(bitrate);
        out.writeInt(position);
        out.writeLong(phase);
        out.writeInt(dmaCount);
        for (int i = 0; i < dmaCount; i++) {
            int slot = (dmaHead + i) & 1;
            out.writeInt(dmaStart[slot]);
            out.writeInt(dmaLen[slot]);
        }
    }

    void loadState(StateCodec.Reader in) {
        address = in.readInt();
        control = in.readInt();
        rate = in.readInt();
        bitrate = in.readInt();
        position = in.readInt();
        phase = in.readLong();
        int count = in.readInt();
        if (count < 0 || count > 2) throw new IllegalArgumentException("Fila de áudio N64 inválida no estado salvo.");
        dmaHead = 0;
        dmaCount = 0;
        for (int i = 0; i < count; i++) {
            int start = in.readInt();
            int length = in.readInt();
            if (start < 0 || length <= 0 || start > ram.length - length) {
                throw new IllegalArgumentException("DMA de áudio N64 inválido no estado salvo.");
            }
            dmaStart[i] = start;
            dmaLen[i] = length;
            dmaCount++;
        }
        if (position < 0 || (dmaCount > 0 && position > dmaLen[dmaHead])) {
            throw new IllegalArgumentException("Posição de áudio N64 inválida no estado salvo.");
        }
        clear();
    }
}
