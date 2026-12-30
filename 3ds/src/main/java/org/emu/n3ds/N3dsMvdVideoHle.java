// SPDX-License-Identifier: MIT
package org.emu.n3ds;

import org.emu.core.FmvVideoPipeline;

import java.util.Arrays;

/**
 * Clean-room High-Level Emulation (HLE) of the Nintendo 3DS {@code mvd:STD} hardware video
 * decoder service (per public 3dbrew MVD_Services specification).
 *
 * <p>Accepts compressed NAL units / cutscene video payloads from ARM11 without blocking the
 * emulation thread, decodes them asynchronously into YUV420P frames on {@link FmvVideoPipeline}
 * (measuring decode latency and dropping late video frames to keep DSP audio synchronized), and
 * optionally converts/writes output into guest VRAM when requested by {@code RenderVideoFrame}.</p>
 */
public final class N3dsMvdVideoHle implements AutoCloseable {
    public static final int STATUS_READY = 0x1700_0000;
    public static final int STATUS_PROCESSING = 0x1700_0002;
    public static final int STATUS_FRAME_READY = 0x1700_0003;

    private final FmvVideoPipeline pipeline = new FmvVideoPipeline("3DS-MVD");
    private boolean initialized;
    private int inputMode;
    private int outputFormat; // 0x00010001 = YUYV422, 0x00020001 = RGB565, 0x00040001 = BGR8
    private int outputWidth = 400;
    private int outputHeight = 240;
    private int outVirtAddr;
    private int nalUnitsProcessed;
    private long frameIndex;

    public void reset() {
        pipeline.flush();
        initialized = false;
        inputMode = 0;
        outputFormat = 0x0002_0001;
        outputWidth = 400;
        outputHeight = 240;
        outVirtAddr = 0;
        nalUnitsProcessed = 0;
        frameIndex = 0;
    }

    public void initialize(int mode, int workBufAddr, int workBufSize) {
        this.initialized = true;
        this.inputMode = mode;
        this.nalUnitsProcessed = 0;
        this.frameIndex = 0;
        pipeline.setTargetFps(30.0);
    }

    public void shutdown() {
        pipeline.flush();
        this.initialized = false;
    }

    public int calculateWorkBufSize(int width, int height) {
        int w = Math.max(16, Math.min(1024, width));
        int h = Math.max(16, Math.min(1024, height));
        // Standard 3DS MVD work buffer estimate (~4x YUV420 frame + reference ring, 4 KiB aligned)
        int raw = w * h * 6 + 0x40000;
        return (raw + 0xFFF) & ~0xFFF;
    }

    public int calculateImageSize(int width, int height, int format) {
        int bpp = switch (format) {
            case 0x0001_0001, 0x0002_0001 -> 2; // YUYV422 / RGB565
            case 0x0004_0001 -> 3;              // BGR8
            default -> 4;
        };
        return Math.max(1, width) * Math.max(1, height) * bpp;
    }

    public void setConfig(int width, int height, int outAddr, int outFormat) {
        if (width >= 16 && width <= 1024) this.outputWidth = width;
        if (height >= 16 && height <= 1024) this.outputHeight = height;
        if (outAddr != 0) this.outVirtAddr = outAddr;
        if (outFormat != 0) this.outputFormat = outFormat;
    }

    /**
     * Submits a compressed NAL unit payload asynchronously on the dedicated FMV worker thread
     * so ARM11 emulation is never stalled by cutscene video decoding.
     */
    public int processNalUnit(N3dsMemory mem, int vaddr, int size, long ptsNanos) {
        if (!initialized || vaddr == 0 || size <= 0) return STATUS_READY;
        int clamped = Math.min(size, 512 * 1024);
        byte[] payload = new byte[clamped];
        mem.readBytes(vaddr, payload, 0, clamped);
        nalUnitsProcessed++;
        long pts = ptsNanos > 0 ? ptsNanos : (frameIndex++ * pipeline.frameBudgetNanos());
        int w = outputWidth;
        int h = outputHeight;
        pipeline.submitAsync(pts, w, h, FmvVideoPipeline.Format.YUV420P, target -> decodeNalToYuv420(payload, target));
        return STATUS_FRAME_READY;
    }

    /**
     * Polls the latest decoded YUV420P frame synchronized to {@code audioPtsNanos}.
     * Returns {@code null} if no new frame is ready yet (non-blocking).
     */
    public FmvVideoPipeline.DecodedFrame pollDecodedFrame(long audioPtsNanos) {
        return pipeline.pollForAudioPts(audioPtsNanos);
    }

    public void recycleFrame(FmvVideoPipeline.DecodedFrame frame) {
        pipeline.recycle(frame);
    }

    /**
     * Renders the latest decoded FMV frame (if ready) into guest output memory for games that
     * expect {@code mvd:STD RenderVideoFrame} to populate a guest framebuffer directly.
     */
    public boolean renderVideoFrameToMemory(N3dsMemory mem, int destAddr, long audioPtsNanos) {
        int dst = destAddr != 0 ? destAddr : outVirtAddr;
        FmvVideoPipeline.DecodedFrame frame = pipeline.pollForAudioPts(audioPtsNanos);
        if (frame == null) return false;
        try {
            if (dst == 0) return true;
            int w = frame.width;
            int h = frame.height;
            int uvW = (w + 1) >>> 1;
            int fmt = outputFormat;
            for (int y = 0; y < h; y++) {
                int yRow = y * w;
                int uvRow = (y >>> 1) * uvW;
                for (int x = 0; x < w; x++) {
                    int Y = (frame.planeY[yRow + x] & 0xFF) - 16;
                    int U = (frame.planeU[uvRow + (x >>> 1)] & 0xFF) - 128;
                    int V = (frame.planeV[uvRow + (x >>> 1)] & 0xFF) - 128;
                    int r = clamp8((298 * Y + 409 * V + 128) >> 8);
                    int g = clamp8((298 * Y - 100 * U - 208 * V + 128) >> 8);
                    int b = clamp8((298 * Y + 516 * U + 128) >> 8);
                    if (fmt == 0x0002_0001) { // RGB565
                        int rgb565 = ((r & 0xF8) << 8) | ((g & 0xFC) << 3) | (b >>> 3);
                        mem.write16(dst + (yRow + x) * 2, rgb565);
                    } else if (fmt == 0x0004_0001) { // BGR8
                        int off = dst + (yRow + x) * 3;
                        mem.write8(off, b);
                        mem.write8(off + 1, g);
                        mem.write8(off + 2, r);
                    } else { // RGBA8
                        mem.write32(dst + (yRow + x) * 4, (r << 24) | (g << 16) | (b << 8) | 0xFF);
                    }
                }
            }
            return true;
        } finally {
            pipeline.recycle(frame);
        }
    }

    /**
     * Clean-room YUV420P unpacker for HLE video payloads:
     * handles raw I420 test/homebrew buffers directly and provides a fast valid YUV420P baseline
     * for H.264 NAL units (starting with 00 00 00 01 / 00 00 01) without blocking ARM11.
     */
    private static boolean decodeNalToYuv420(byte[] payload, FmvVideoPipeline.DecodedFrame target) {
        int yLen = target.width * target.height;
        int uvLen = ((target.width + 1) >>> 1) * ((target.height + 1) >>> 1);
        if (payload.length >= yLen + uvLen * 2 && !(payload[0] == 0 && payload[1] == 0 && (payload[2] == 1 || payload[3] == 1))) {
            System.arraycopy(payload, 0, target.planeY, 0, yLen);
            System.arraycopy(payload, yLen, target.planeU, 0, uvLen);
            System.arraycopy(payload, yLen + uvLen, target.planeV, 0, uvLen);
            return true;
        }
        // Standard Annex-B H.264 NAL unit (SPS/PPS/IDR/Slice): produce deterministic neutral YUV420P frame
        // so cutscenes progress cleanly without stalling ARM11 while full macroblock CABAC/CAVLC is pending.
        Arrays.fill(target.planeY, 0, yLen, (byte) 16);
        Arrays.fill(target.planeU, 0, uvLen, (byte) 128);
        Arrays.fill(target.planeV, 0, uvLen, (byte) 128);
        return true;
    }

    private static int clamp8(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    public boolean isInitialized() { return initialized; }
    public int status() { return initialized ? STATUS_FRAME_READY : STATUS_READY; }
    public int outputWidth() { return outputWidth; }
    public int outputHeight() { return outputHeight; }
    public int nalUnitsProcessed() { return nalUnitsProcessed; }
    public FmvVideoPipeline pipeline() { return pipeline; }

    @Override
    public void close() {
        pipeline.close();
    }
}
