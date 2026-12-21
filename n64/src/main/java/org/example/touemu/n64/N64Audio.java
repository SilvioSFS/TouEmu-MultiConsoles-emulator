package org.example.touemu.n64;

import org.example.touemu.core.ExperimentalAudio;
import org.example.touemu.core.StateCodec;

import java.util.ArrayDeque;
import java.util.List;

/** Audio Interface with two DMA slots and stereo PCM16 from RDRAM. */
final class N64Audio extends ExperimentalAudio {
    private final int dacClock;
    private final byte[] ram;
    private final Runnable completed;
    private final ArrayDeque<Dma> queue = new ArrayDeque<>(2);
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
        queue.clear();
        clear();
    }

    int read(int register) {
        return switch (register) {
            case 0 -> address;
            case 4 -> queue.isEmpty() ? 0 : queue.element().length() - position;
            case 8 -> control;
            case 12 -> (queue.isEmpty() ? 0 : 0x40000000)
                    | (queue.size() == 2 ? 0x80000001 : 0)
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
                if (length != 0 && queue.size() < 2) {
                    if (address > ram.length - length) throw new UnsupportedOperationException("DMA de áudio fora da RDRAM.");
                    queue.add(new Dma(address, length));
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
        if (control == 0 || queue.isEmpty()) return 0;
        int offset = queue.element().start() + position;
        int stereo = ((ram[offset] & 255) << 24) | ((ram[offset + 1] & 255) << 16)
                | ((ram[offset + 2] & 255) << 8) | (ram[offset + 3] & 255);
        long divider = (long) (rate + 1) * sampleRate();
        phase += dacClock;
        while (phase >= divider && !queue.isEmpty()) {
            phase -= divider;
            position += 4;
            if (position == queue.element().length()) {
                queue.remove();
                position = 0;
                completed.run();
            }
        }
        if (queue.isEmpty()) phase = 0;
        return audible(Track.N64_AI) ? stereo : 0;
    }

    private record Dma(int start, int length) {}

    void saveState(StateCodec.Writer out) {
        out.writeInt(address);
        out.writeInt(control);
        out.writeInt(rate);
        out.writeInt(bitrate);
        out.writeInt(position);
        out.writeLong(phase);
        out.writeInt(queue.size());
        for (Dma dma : queue) {
            out.writeInt(dma.start);
            out.writeInt(dma.length);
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
        queue.clear();
        for (int i = 0; i < count; i++) {
            int start = in.readInt();
            int length = in.readInt();
            if (start < 0 || length <= 0 || start > ram.length - length) {
                throw new IllegalArgumentException("DMA de áudio N64 inválido no estado salvo.");
            }
            queue.addLast(new Dma(start, length));
        }
        if (position < 0 || (!queue.isEmpty() && position > queue.element().length())) {
            throw new IllegalArgumentException("Posição de áudio N64 inválida no estado salvo.");
        }
        clear();
    }
}
