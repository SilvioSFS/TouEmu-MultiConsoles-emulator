// SPDX-License-Identifier: MIT
package org.emu.core;

/**
 * Clean-room zero-allocation streaming stereo audio resampler using 4-point Cubic Hermite
 * (Catmull-Rom) interpolation with continuous block-boundary history and an optional gentle
 * DC-blocking high-pass filter. Shared between desktop and Android with zero external dependencies.
 */
public final class AudioResampler {
    private static final double DC_POLE = 0.995;

    // Continuous 4-frame history window: [s(-1), s(0), s(1), s(2)]
    private final double[] histL = new double[4];
    private final double[] histR = new double[4];
    private double frac;
    private boolean primed;

    // Gentle first-order DC blocker state per channel
    private double dcPrevInL;
    private double dcPrevOutL;
    private double dcPrevInR;
    private double dcPrevOutR;
    private boolean dcFilterEnabled = true;

    private int lastInputConsumed;

    public void reset() {
        for (int i = 0; i < 4; i++) {
            histL[i] = 0.0;
            histR[i] = 0.0;
        }
        frac = 0.0;
        primed = false;
        dcPrevInL = dcPrevOutL = 0.0;
        dcPrevInR = dcPrevOutR = 0.0;
        lastInputConsumed = 0;
    }

    public void setDcFilterEnabled(boolean enabled) {
        this.dcFilterEnabled = enabled;
    }

    /** Number of input frames consumed by the most recent {@link #resample} call. */
    public int lastInputConsumed() {
        return lastInputConsumed;
    }

    /**
     * Evaluates a 4-point Cubic Hermite (Catmull-Rom) spline at fractional offset {@code t in [0, 1]}
     * between {@code y1} (at 0) and {@code y2} (at 1), using neighbors {@code y0} (-1) and {@code y3} (+2).
     */
    public static double cubicHermite(double y0, double y1, double y2, double y3, double t) {
        double c0 = y1;
        double c1 = 0.5 * (y2 - y0);
        double c2 = y0 - 2.5 * y1 + 2.0 * y2 - 0.5 * y3;
        double c3 = 0.5 * (y3 - y0) + 1.5 * (y1 - y2);
        return ((c3 * t + c2) * t + c1) * t + c0;
    }

    /**
     * Resamples interleaved PCM16 input (mono or stereo) into interleaved stereo PCM16 output
     * at the given {@code stepRatio} ({@code inputRate / outputRate}; e.g. {@code 1.0} = unity,
     * {@code 0.995} = slight stretch, {@code 1.005} = slight compression).
     *
     * @return number of stereo output frames written (each frame is 2 shorts: L, R)
     */
    public int resample(short[] in, int inOffsetFrames, int inFrames, int inChannels,
                        double stepRatio, short[] out, int outOffsetFrames, int maxOutFrames) {
        lastInputConsumed = 0;
        if (inFrames <= 0 || maxOutFrames <= 0 || inChannels <= 0) {
            return 0;
        }
        double step = Math.max(0.1, Math.min(8.0, stepRatio));
        int ch = inChannels >= 2 ? 2 : 1;
        int inIdx = 0;

        if (!primed) {
            double s0L = in[inOffsetFrames * ch];
            double s0R = ch == 2 ? in[inOffsetFrames * ch + 1] : s0L;
            histL[0] = histL[1] = histL[2] = histL[3] = s0L;
            histR[0] = histR[1] = histR[2] = histR[3] = s0R;
            primed = true;
            inIdx = 1;
        }

        int produced = 0;
        while (produced < maxOutFrames) {
            while (frac >= 1.0) {
                if (inIdx >= inFrames) {
                    lastInputConsumed = inIdx;
                    return produced;
                }
                int pos = (inOffsetFrames + inIdx) * ch;
                double sL = in[pos];
                double sR = ch == 2 ? in[pos + 1] : sL;
                histL[0] = histL[1];
                histL[1] = histL[2];
                histL[2] = histL[3];
                histL[3] = sL;
                histR[0] = histR[1];
                histR[1] = histR[2];
                histR[2] = histR[3];
                histR[3] = sR;
                inIdx++;
                frac -= 1.0;
            }

            double l = cubicHermite(histL[0], histL[1], histL[2], histL[3], frac);
            double r = cubicHermite(histR[0], histR[1], histR[2], histR[3], frac);
            if (dcFilterEnabled) {
                double outL = l - dcPrevInL + DC_POLE * dcPrevOutL;
                dcPrevInL = l;
                dcPrevOutL = outL;
                l = outL;

                double outR = r - dcPrevInR + DC_POLE * dcPrevOutR;
                dcPrevInR = r;
                dcPrevOutR = outR;
                r = outR;
            }
            int dst = (outOffsetFrames + produced) * 2;
            out[dst] = clamp16(l);
            out[dst + 1] = clamp16(r);
            produced++;
            frac += step;
        }
        lastInputConsumed = inIdx;
        return produced;
    }

    public static short clamp16(double sample) {
        if (sample >= 32767.0) return 32767;
        if (sample <= -32768.0) return -32768;
        return (short) Math.round(sample);
    }
}
