// SPDX-License-Identifier: MIT
package org.emu.gamecube;

import org.emu.core.FmvVideoPipeline;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Clean-room High-Level Emulation (HLE) helper for Nintendo GameCube THP cutscene videos
 * (public THP header magic {@code "THP\0"} + frame rate/dimensions + asynchronous YUV decoding
 * via {@link FmvVideoPipeline} with adaptive frame-skip keeping audio synchronized).
 */
public final class GameCubeThpHle implements AutoCloseable {
    public static final int THP_MAGIC = 0x5448_5000; // "THP\0"

    public record Header(int version, int maxBufferSize, int maxAudioSamples,
                         float fps, int numFrames, int firstFrameSize, int totalDataSize,
                         int componentDataOffset, int firstFrameOffset, int lastFrameOffset) {}

    private final FmvVideoPipeline pipeline = new FmvVideoPipeline("GC-THP");
    private Header activeHeader;
    private int videoWidth = 640;
    private int videoHeight = 480;
    private long submittedFrames;

    /** Parses a public 48-byte GameCube THP file header, or returns {@code null} if not THP. */
    public static Header parseHeader(byte[] bytes, int offset) {
        if (bytes == null || offset < 0 || offset + 48 > bytes.length) return null;
        ByteBuffer be = ByteBuffer.wrap(bytes, offset, 48).order(ByteOrder.BIG_ENDIAN);
        if (be.getInt(0) != THP_MAGIC) return null;
        int version = be.getInt(4);
        int maxBuf = be.getInt(8);
        int maxAudio = be.getInt(12);
        float fps = be.getFloat(16);
        int numFrames = be.getInt(20);
        int firstSize = be.getInt(24);
        int dataSize = be.getInt(28);
        int compOff = be.getInt(32);
        int firstOff = be.getInt(40);
        int lastOff = be.getInt(44);
        return new Header(version, maxBuf, maxAudio, fps, numFrames, firstSize, dataSize, compOff, firstOff, lastOff);
    }

    public void beginStream(Header header, int width, int height) {
        pipeline.flush();
        this.activeHeader = header;
        this.videoWidth = Math.max(16, Math.min(640, width));
        this.videoHeight = Math.max(16, Math.min(480, height));
        this.submittedFrames = 0;
        if (header != null && header.fps() > 1.0f && header.fps() <= 120.0f) {
            pipeline.setTargetFps(header.fps());
        } else {
            pipeline.setTargetFps(29.97);
        }
    }

    /**
     * Submits a raw YUY2 or THP frame chunk for non-blocking asynchronous decoding on the
     * dedicated FMV worker thread.
     */
    public boolean submitFrameAsync(byte[] data, int offset, int length, long ptsNanos, boolean yuy2) {
        if (data == null || length <= 0 || offset < 0 || offset + length > data.length) return false;
        byte[] copy = Arrays.copyOfRange(data, offset, offset + length);
        long pts = ptsNanos > 0 ? ptsNanos : (submittedFrames++ * pipeline.frameBudgetNanos());
        FmvVideoPipeline.Format fmt = yuy2 ? FmvVideoPipeline.Format.YUY2_422 : FmvVideoPipeline.Format.YUV420P;
        int w = videoWidth;
        int h = videoHeight;
        return pipeline.submitAsync(pts, w, h, fmt, target -> {
            if (fmt == FmvVideoPipeline.Format.YUY2_422) {
                int len = Math.min(copy.length, target.width * target.height * 2);
                System.arraycopy(copy, 0, target.planeY, 0, len);
                return true;
            }
            int yLen = target.width * target.height;
            int uvLen = ((target.width + 1) >>> 1) * ((target.height + 1) >>> 1);
            if (copy.length >= yLen + uvLen * 2) {
                System.arraycopy(copy, 0, target.planeY, 0, yLen);
                System.arraycopy(copy, yLen, target.planeU, 0, uvLen);
                System.arraycopy(copy, yLen + uvLen, target.planeV, 0, uvLen);
            } else {
                Arrays.fill(target.planeY, 0, yLen, (byte) 16);
                Arrays.fill(target.planeU, 0, uvLen, (byte) 128);
                Arrays.fill(target.planeV, 0, uvLen, (byte) 128);
            }
            return true;
        });
    }

    public FmvVideoPipeline.DecodedFrame pollFrame(long audioPtsNanos) {
        return pipeline.pollForAudioPts(audioPtsNanos);
    }

    public void recycle(FmvVideoPipeline.DecodedFrame frame) {
        pipeline.recycle(frame);
    }

    public void reset() {
        pipeline.flush();
        activeHeader = null;
        submittedFrames = 0;
    }

    public Header activeHeader() { return activeHeader; }
    public FmvVideoPipeline pipeline() { return pipeline; }

    @Override
    public void close() {
        pipeline.close();
    }
}
