// SPDX-License-Identifier: MIT
package org.emu.nds;

import org.emu.core.ExperimentalAudio;
import org.emu.core.StateCodec;

import java.util.Arrays;
import java.util.List;

/** ARM7 sound unit with stereo mixing of the sixteen sample and PSG channels. */
final class DsAudio extends ExperimentalAudio {
    private static final int SOUND_CLOCK = 16_756_991;
    private static final List<Track> CHANNELS = List.of(Track.DS_0, Track.DS_1, Track.DS_2, Track.DS_3,
            Track.DS_4, Track.DS_5, Track.DS_6, Track.DS_7, Track.DS_8, Track.DS_9,
            Track.DS_10, Track.DS_11, Track.DS_12, Track.DS_13, Track.DS_14, Track.DS_15);
    private static final int[] DIVIDERS = {1, 2, 4, 16};
    private static final int[] IMA_STEPS = {
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66,
            73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408,
            449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878,
            2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845,
            8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    };
    private static final int[] IMA_INDEX = {-1, -1, -1, -1, 2, 4, 6, 8};
    private final DsMemory bus;
    private final Channel[] channels = new Channel[16];
    private final byte[] registers = new byte[0x20c];
    private int masterControl;
    private double dcPrevInL, dcPrevOutL;
    private double dcPrevInR, dcPrevOutR;

    DsAudio(DsMemory bus) {
        super(CHANNELS);
        this.bus = bus;
        Arrays.setAll(channels, ignored -> new Channel());
    }

    void reset() {
        Arrays.fill(registers, (byte) 0);
        masterControl = 0;
        for (Channel channel : channels) {
            channel.active = false;
            channel.prevSample = 0;
            channel.control = 0;
            channel.timerPeriod = 65536;
        }
        dcPrevInL = dcPrevOutL = 0.0;
        dcPrevInR = dcPrevOutR = 0.0;
        clear();
    }

    int read(int offset, int size) {
        int value = 0;
        for (int byteIndex = 0; byteIndex < size; byteIndex++) {
            value |= (registers[offset + byteIndex] & 255) << (8 * byteIndex);
        }
        return value;
    }

    void write(int offset, int size, int value) {
        int channel = offset >>> 4;
        int previous = channel < 16 ? read(channel * 16, 4) : 0;
        for (int byteIndex = 0; byteIndex < size; byteIndex++) {
            registers[offset + byteIndex] = (byte) (value >>> (8 * byteIndex));
        }
        if (channel < 16) {
            int sub = offset & 15;
            if (sub < 4) {
                int control = read(channel * 16, 4);
                channels[channel].control = control;
                if (control >= 0) channels[channel].active = false;
                else if (previous >= 0) start(channel, control);
            } else if (sub <= 9 && sub + size > 8) {
                channels[channel].timerPeriod = 65536 - read(channel * 16 + 8, 2);
            }
        } else if (offset <= 0x101 && offset + size > 0x100) {
            masterControl = read(0x100, 2);
        }
    }

    private void start(int index, int control) {
        int base = index * 16;
        Channel channel = channels[index];
        channel.address = read(base + 4, 4) & 0x07fffffc;
        channel.control = control;
        channel.timerPeriod = 65536 - read(base + 8, 2);
        channel.loop = read(base + 10, 2) * 4;
        channel.end = channel.loop + (read(base + 12, 4) & 0x3fffff) * 4;
        channel.format = (control >>> 29) & 3;
        channel.repeat = (control >>> 27) & 3;
        channel.phase = 0;
        channel.position = 0;
        channel.prevSample = 0;
        channel.noise = 0x7fff;
        channel.active = channel.format == 3 ? index >= 8 : channel.end > 0;
        if (channel.format == 2 && channel.end >= 4) {
            channel.predictor = (short) bus.soundSample(channel.address, 2);
            channel.stepIndex = Math.min(88, bus.soundSample(channel.address + 2, 1) & 127);
            channel.position = 8;
            channel.loopPredictor = channel.predictor;
            channel.loopStepIndex = channel.stepIndex;
        }
        if (channel.active) {
            channel.prevSample = voice(index, channel, control);
        } else {
            stop(index);
        }
    }

    @Override
    protected int nextSample() {
        int master = masterControl;
        if ((master & 0x8000) == 0) return 0;
        int left = 0;
        int right = 0;
        double rateClock = (double) SOUND_CLOCK / sampleRate();
        for (int index = 0; index < channels.length; index++) {
            Channel channel = channels[index];
            if (!channel.active) continue;
            int control = channel.control;
            int sample = voice(index, channel, control);
            // Smooth linear interpolation between previous and current PCM/ADPCM sample eliminates
            // metallic nearest-neighbor pitch aliasing while keeping PSG/noise waveforms crisp.
            if (channel.format != 3 && channel.phase > 0.0 && channel.phase < 1.0) {
                sample = channel.prevSample + (int) ((sample - channel.prevSample) * channel.phase);
            }
            if (audible(CHANNELS.get(index))) {
                int volume = control & 127;
                int pan = (control >>> 16) & 127;
                int weighted = sample * volume / (127 * DIVIDERS[(control >>> 8) & 3]);
                left += weighted * (127 - pan) / 127;
                right += weighted * pan / 127;
            }
            channel.phase += rateClock / channel.timerPeriod;
            while (channel.active && channel.phase >= 1) {
                channel.prevSample = voice(index, channel, control);
                channel.phase--;
                advanceVoice(index, channel);
            }
        }
        return (clamp(left * (master & 127) / 127) << 16) | (clamp(right * (master & 127) / 127) & 0xffff);
    }

    private int voice(int index, Channel channel, int control) {
        return switch (channel.format) {
            case 0 -> (byte) bus.soundSample(channel.address + channel.position, 1) << 8;
            case 1 -> (short) bus.soundSample(channel.address + channel.position, 2);
            case 2 -> channel.predictor;
            default -> {
                boolean high = index >= 14 ? (channel.noise & 1) == 0
                        : (channel.position & 7) >= 7 - ((control >>> 24) & 7);
                yield high ? 32767 : -32768;
            }
        };
    }

    private void advanceVoice(int index, Channel channel) {
        if (channel.format == 3) {
            channel.position = (channel.position + 1) & 7;
            int feedback = channel.noise & 1;
            channel.noise = (channel.noise >>> 1) ^ (feedback == 0 ? 0 : 0x6000);
            return;
        }
        if (channel.format == 2) {
            if (channel.position >= channel.end * 2) {
                if (channel.repeat != 1 || channel.loop >= channel.end || channel.end <= 4) {
                    stop(index);
                    return;
                }
                channel.position = Math.max(8, channel.loop * 2);
                channel.predictor = channel.loopPredictor;
                channel.stepIndex = channel.loopStepIndex;
            }
            if (channel.position == channel.loop * 2) {
                channel.loopPredictor = channel.predictor;
                channel.loopStepIndex = channel.stepIndex;
            }
            int byteValue = bus.soundSample(channel.address + channel.position / 2, 1);
            int code = (byteValue >>> ((channel.position++ & 1) * 4)) & 15;
            int step = IMA_STEPS[channel.stepIndex];
            int delta = ((2 * (code & 7) + 1) * step) / 8;
            channel.predictor = Math.max(-32767, Math.min(32767, channel.predictor + ((code & 8) == 0 ? delta : -delta)));
            channel.stepIndex = Math.max(0, Math.min(88, channel.stepIndex + IMA_INDEX[code & 7]));
            return;
        }
        channel.position += channel.format == 0 ? 1 : 2;
        if (channel.position >= channel.end) {
            if (channel.repeat == 1 && channel.loop < channel.end) channel.position = channel.loop;
            else stop(index);
        }
    }

    private void stop(int index) {
        channels[index].active = false;
        registers[index * 16 + 3] &= 0x7f;
        channels[index].control &= 0x7fffffff;
    }

    private static int clamp(int sample) {
        return Math.max(-32768, Math.min(32767, sample));
    }

    private static final class Channel {
        int format, repeat, address, loop, end, position, noise;
        int predictor, stepIndex, loopPredictor, loopStepIndex;
        int control, timerPeriod = 65536;
        int prevSample;
        double phase;
        boolean active;
    }

    void saveState(StateCodec.Writer out) {
        out.writeBytes(registers);
        for (Channel ch : channels) {
            out.writeInt(ch.format);
            out.writeInt(ch.repeat);
            out.writeInt(ch.address);
            out.writeInt(ch.loop);
            out.writeInt(ch.end);
            out.writeInt(ch.position);
            out.writeInt(ch.noise);
            out.writeInt(ch.predictor);
            out.writeInt(ch.stepIndex);
            out.writeInt(ch.loopPredictor);
            out.writeInt(ch.loopStepIndex);
            out.writeDouble(ch.phase);
            out.writeBoolean(ch.active);
        }
    }

    void loadState(StateCodec.Reader in) {
        in.readBytes(registers);
        masterControl = read(0x100, 2);
        for (int index = 0; index < channels.length; index++) {
            Channel ch = channels[index];
            ch.format = in.readInt();
            ch.repeat = in.readInt();
            ch.address = in.readInt();
            ch.loop = in.readInt();
            ch.end = in.readInt();
            ch.position = in.readInt();
            ch.noise = in.readInt();
            ch.predictor = in.readInt();
            ch.stepIndex = in.readInt();
            ch.loopPredictor = in.readInt();
            ch.loopStepIndex = in.readInt();
            if (ch.stepIndex < 0 || ch.stepIndex > 88 || ch.loopStepIndex < 0 || ch.loopStepIndex > 88) {
                throw new IllegalArgumentException("Estado de áudio DS inválido.");
            }
            ch.phase = in.readDouble();
            ch.active = in.readBoolean();
            ch.control = read(index * 16, 4);
            ch.timerPeriod = 65536 - read(index * 16 + 8, 2);
        }
        clear();
    }
}
