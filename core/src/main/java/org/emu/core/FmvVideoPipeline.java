// SPDX-License-Identifier: MIT
package org.emu.core;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Clean-room asynchronous FMV (cutscene video) decode pipeline with a dedicated low-priority
 * worker thread, bounded lookahead queue, per-frame decode timing, and automatic video
 * frame-skipping to keep audio synchronized without ever blocking the emulation thread.
 *
 * <p>100% pure Java 17 (Android-compatible, zero LWJGL dependency). Decoded frames remain in
 * YUV (YUV420P or YUY2 4:2:2) so the desktop OpenGL backend converts YUV -> RGB on the GPU.</p>
 */
public final class FmvVideoPipeline implements AutoCloseable {
    public enum Format {
        /** Planar 4:2:0 (Y plane w*h, U plane (w/2)*(h/2), V plane (w/2)*(h/2)). */
        YUV420P,
        /** Interleaved 4:2:2 GameCube XFB/FMV format (Y0 Cb Y1 Cr, 2 bytes per pixel). */
        YUY2_422
    }

    /** Callback executed on the dedicated FMV worker thread to fill a reusable YUV frame buffer. */
    @FunctionalInterface
    public interface FrameDecoder {
        /** Decodes into {@code target}; return {@code false} to discard the frame. */
        boolean decodeInto(DecodedFrame target);
    }

    /** Reusable decoded YUV frame container (zero per-frame array allocations once warmed). */
    public static final class DecodedFrame {
        public long ptsNanos;
        public int width;
        public int height;
        public Format format = Format.YUV420P;
        public byte[] planeY = new byte[0];
        public byte[] planeU = new byte[0];
        public byte[] planeV = new byte[0];
        public long decodeNanos;
        public long sequence;

        public void ensureCapacity(int w, int h, Format fmt) {
            this.width = Math.max(2, w);
            this.height = Math.max(2, h);
            this.format = fmt;
            if (fmt == Format.YUV420P) {
                int yLen = this.width * this.height;
                int uvLen = ((this.width + 1) >>> 1) * ((this.height + 1) >>> 1);
                if (planeY.length < yLen) planeY = new byte[yLen];
                if (planeU.length < uvLen) planeU = new byte[uvLen];
                if (planeV.length < uvLen) planeV = new byte[uvLen];
            } else {
                int yuy2Len = this.width * this.height * 2;
                if (planeY.length < yuy2Len) planeY = new byte[yuy2Len];
            }
        }
    }

    private record DecodeJob(long ptsNanos, int width, int height, Format format, FrameDecoder decoder) {}

    private static final int LOOKAHEAD_CAPACITY = 4;
    private static final int READY_CAPACITY = 4;

    private final ArrayBlockingQueue<DecodeJob> pending = new ArrayBlockingQueue<>(LOOKAHEAD_CAPACITY);
    private final ArrayBlockingQueue<DecodedFrame> ready = new ArrayBlockingQueue<>(READY_CAPACITY);
    private final ArrayBlockingQueue<DecodedFrame> freePool = new ArrayBlockingQueue<>(READY_CAPACITY + 2);
    private final Thread worker;
    private volatile boolean closed;
    private volatile long frameBudgetNanos = 33_333_333L; // 30 FPS default cutscene cadence

    private final AtomicLong framesDecoded = new AtomicLong();
    private final AtomicLong framesDropped = new AtomicLong();
    private final AtomicLong totalDecodeNanos = new AtomicLong();
    private final AtomicLong lastDecodeNanos = new AtomicLong();
    private final AtomicLong sequenceGen = new AtomicLong();
    private final AtomicInteger consecutiveLate = new AtomicInteger();

    public FmvVideoPipeline(String name) {
        for (int i = 0; i < READY_CAPACITY + 2; i++) {
            freePool.offer(new DecodedFrame());
        }
        this.worker = new Thread(this::workerLoop, "TouEmu-FMV-" + name);
        this.worker.setDaemon(true);
        // Low priority so FMV decoding never starves emulation, GPU, audio, or UI on 4 cores
        this.worker.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 2));
        this.worker.start();
    }

    public void setTargetFps(double fps) {
        if (fps > 1.0 && fps <= 240.0) {
            this.frameBudgetNanos = (long) (1_000_000_000.0 / fps);
        }
    }

    public long frameBudgetNanos() { return frameBudgetNanos; }

    /**
     * Submits a compressed/encoded FMV frame for asynchronous decoding on the dedicated thread.
     * Never blocks the emulation thread: if the queue is full (decode falling behind audio),
     * drops the oldest pending video frame while keeping audio synchronized.
     */
    public boolean submitAsync(long ptsNanos, int width, int height, Format format, FrameDecoder decoder) {
        if (closed || decoder == null || width <= 0 || height <= 0) return false;
        // Adaptive early drop when decoder is consistently slower than frame budget and backlog grows
        if (pending.size() >= 2 && lastDecodeNanos.get() > frameBudgetNanos && consecutiveLate.get() >= 2) {
            if (pending.poll() != null) {
                framesDropped.incrementAndGet();
            }
        }
        DecodeJob job = new DecodeJob(ptsNanos, width, height, format, decoder);
        while (!pending.offer(job)) {
            if (pending.poll() != null) {
                framesDropped.incrementAndGet();
            } else {
                return false;
            }
        }
        return true;
    }

    /**
     * Non-blocking poll for the best ready YUV frame synchronized to {@code audioPtsNanos}.
     * Automatically skips stale video frames that fell behind the audio clock (recording them
     * in {@link #framesDropped()}) so audio stays glitch-free and in sync.
     */
    public DecodedFrame pollForAudioPts(long audioPtsNanos) {
        DecodedFrame best = null;
        long tolerance = frameBudgetNanos;
        while (true) {
            DecodedFrame next = ready.peek();
            if (next == null) break;
            if (best == null) {
                best = ready.poll();
            } else if (audioPtsNanos <= 0 || next.ptsNanos <= audioPtsNanos + tolerance) {
                // Newer frame is already due or overdue -> drop older frame to stay synced with audio
                recycle(best);
                framesDropped.incrementAndGet();
                best = ready.poll();
            } else {
                break;
            }
        }
        return best;
    }

    /** Returns a previously polled frame to the reusable buffer pool. */
    public void recycle(DecodedFrame frame) {
        if (frame != null) {
            freePool.offer(frame);
        }
    }

    /** Flushes pending and ready queues (e.g., on cutscene seek/end or console reset). */
    public void flush() {
        pending.clear();
        DecodedFrame f;
        while ((f = ready.poll()) != null) {
            freePool.offer(f);
        }
        consecutiveLate.set(0);
    }

    public long framesDecoded() { return framesDecoded.get(); }
    public long framesDropped() { return framesDropped.get(); }
    public long lastDecodeNanos() { return lastDecodeNanos.get(); }
    public double avgDecodeMs() {
        long n = framesDecoded.get();
        return n == 0 ? 0.0 : (totalDecodeNanos.get() / (double) n) / 1_000_000.0;
    }
    public int pendingCount() { return pending.size(); }
    public int readyCount() { return ready.size(); }

    private void workerLoop() {
        while (!closed) {
            DecodeJob job;
            try {
                job = pending.take();
            } catch (InterruptedException e) {
                if (closed) return;
                continue;
            }
            if (closed) return;
            DecodedFrame frame = freePool.poll();
            if (frame == null) frame = new DecodedFrame();
            frame.ensureCapacity(job.width(), job.height(), job.format());
            frame.ptsNanos = job.ptsNanos();

            long t0 = System.nanoTime();
            boolean ok;
            try {
                ok = job.decoder().decodeInto(frame);
            } catch (RuntimeException e) {
                ok = false;
            }
            long elapsed = System.nanoTime() - t0;
            lastDecodeNanos.set(elapsed);
            frame.decodeNanos = elapsed;

            if (!ok) {
                freePool.offer(frame);
                framesDropped.incrementAndGet();
                continue;
            }
            if (elapsed > frameBudgetNanos) {
                consecutiveLate.incrementAndGet();
            } else {
                consecutiveLate.set(0);
            }
            frame.sequence = sequenceGen.incrementAndGet();
            framesDecoded.incrementAndGet();
            totalDecodeNanos.addAndGet(elapsed);

            while (!ready.offer(frame)) {
                DecodedFrame stale = ready.poll();
                if (stale != null) {
                    freePool.offer(stale);
                    framesDropped.incrementAndGet();
                } else {
                    freePool.offer(frame);
                    break;
                }
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        worker.interrupt();
        flush();
    }
}
