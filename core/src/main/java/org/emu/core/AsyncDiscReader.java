// SPDX-License-Identifier: MIT
package org.emu.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Clean-room memory-mapped asynchronous disc & cartridge stream reader with background sequential
 * prefetching and an LRU block cache (pure Java 17, Android-compatible, zero LWJGL dependency).
 *
 * <p>Eliminates per-DMA {@code open()/close()} syscalls and cutscene loading hitches by keeping a
 * persistent read-only {@link FileChannel} mapped in 256 MiB {@link MappedByteBuffer} windows
 * (with safe fallback to positional {@code pread}) plus a single low-priority background prefetch
 * thread that warms upcoming 256 KiB blocks ahead of sequential cutscene/streaming DMAs without
 * ever blocking the emulation thread.</p>
 */
public final class AsyncDiscReader implements AutoCloseable {
    public static final int BLOCK_SIZE = 256 * 1024; // 256 KiB sequential read-ahead block
    private static final int MAX_CACHED_BLOCKS = 32; // 8 MiB LRU block cache
    private static final long MMAP_WINDOW_SIZE = 256L * 1024 * 1024; // 256 MiB per mmap window
    private static final int PREFETCH_AHEAD_BLOCKS = 2;

    private final byte[] inMemoryBytes;
    private final long totalSize;
    private final FileChannel channel;
    private final MappedByteBuffer[] mmapWindows;
    private final boolean memoryMapped;

    private final Map<Long, byte[]> blockCache = new LinkedHashMap<>(MAX_CACHED_BLOCKS * 2, 0.75f, true);
    private final ArrayBlockingQueue<Long> prefetchQueue = new ArrayBlockingQueue<>(8);
    private final Thread prefetchThread;
    private volatile boolean closed;

    private final AtomicLong cacheHits = new AtomicLong();
    private final AtomicLong cacheMisses = new AtomicLong();
    private final AtomicLong prefetchesCompleted = new AtomicLong();

    public AsyncDiscReader(RomImage rom) throws IOException {
        if (rom == null) throw new IllegalArgumentException("rom == null");
        if (!rom.isStreamed()) {
            this.inMemoryBytes = rom.bytes();
            this.totalSize = inMemoryBytes.length;
            this.channel = null;
            this.mmapWindows = null;
            this.memoryMapped = false;
            this.prefetchThread = null;
        } else {
            this.inMemoryBytes = null;
            Path path = rom.path();
            this.channel = FileChannel.open(path, StandardOpenOption.READ);
            this.totalSize = channel.size();
            MappedByteBuffer[] windows = tryMapWindows(channel, totalSize);
            this.mmapWindows = windows;
            this.memoryMapped = windows != null;
            this.prefetchThread = new Thread(this::prefetchLoop, "TouEmu-IO-Prefetch");
            this.prefetchThread.setDaemon(true);
            this.prefetchThread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 2));
            this.prefetchThread.start();
        }
    }

    private static MappedByteBuffer[] tryMapWindows(FileChannel ch, long size) {
        if (size <= 0 || size > 8L * 1024 * 1024 * 1024) return null; // cap at 8 GiB
        int count = (int) ((size + MMAP_WINDOW_SIZE - 1) / MMAP_WINDOW_SIZE);
        MappedByteBuffer[] arr = new MappedByteBuffer[count];
        try {
            for (int i = 0; i < count; i++) {
                long off = i * MMAP_WINDOW_SIZE;
                long len = Math.min(MMAP_WINDOW_SIZE, size - off);
                arr[i] = ch.map(FileChannel.MapMode.READ_ONLY, off, len);
            }
            return arr;
        } catch (IOException | OutOfMemoryError | SecurityException e) {
            return null; // Clean fallback to FileChannel.read(buf, pos)
        }
    }

    public long totalSize() { return totalSize; }
    public boolean isMemoryMapped() { return memoryMapped; }
    public long cacheHits() { return cacheHits.get(); }
    public long cacheMisses() { return cacheMisses.get(); }
    public long prefetchesCompleted() { return prefetchesCompleted.get(); }

    /** Non-blocking hint to pre-warm upcoming disc/cartridge offsets on the background I/O thread. */
    public void hintPrefetch(long offset) {
        if (closed || prefetchThread == null || offset < 0 || offset >= totalSize) return;
        long baseBlock = offset / BLOCK_SIZE;
        for (int i = 0; i < PREFETCH_AHEAD_BLOCKS; i++) {
            long b = baseBlock + i;
            if (b * BLOCK_SIZE >= totalSize) break;
            synchronized (blockCache) {
                if (blockCache.containsKey(b)) continue;
            }
            prefetchQueue.offer(b);
        }
    }

    /**
     * Reads up to {@code length} bytes from {@code offset} into {@code dst[dstOff..]} without
     * allocating per-transfer buffers, triggering non-blocking background prefetch of subsequent
     * sequential blocks.
     */
    public int readInto(long offset, byte[] dst, int dstOff, int length) throws IOException {
        if (closed || length <= 0 || offset < 0 || offset >= totalSize) return 0;
        int avail = (int) Math.min(length, totalSize - offset);
        if (inMemoryBytes != null) {
            System.arraycopy(inMemoryBytes, (int) offset, dst, dstOff, avail);
            return avail;
        }

        int copied = 0;
        long lastBlock = -1;
        while (copied < avail) {
            long pos = offset + copied;
            long blockIdx = pos / BLOCK_SIZE;
            int inBlock = (int) (pos % BLOCK_SIZE);
            int chunk = Math.min(avail - copied, BLOCK_SIZE - inBlock);
            byte[] block = getOrLoadBlock(blockIdx);
            if (block == null || inBlock >= block.length) break;
            int n = Math.min(chunk, block.length - inBlock);
            System.arraycopy(block, inBlock, dst, dstOff + copied, n);
            copied += n;
            lastBlock = blockIdx;
        }
        if (lastBlock >= 0) {
            hintPrefetch((lastBlock + 1) * BLOCK_SIZE);
        }
        return copied;
    }

    /** Convenience allocation wrapper returning an exact-length slice. */
    public byte[] readBytes(long offset, int length) throws IOException {
        if (closed || length <= 0 || offset < 0 || offset >= totalSize) return new byte[0];
        int avail = (int) Math.min(length, totalSize - offset);
        byte[] out = new byte[avail];
        int got = readInto(offset, out, 0, avail);
        return got == avail ? out : java.util.Arrays.copyOf(out, got);
    }

    private byte[] getOrLoadBlock(long blockIdx) throws IOException {
        synchronized (blockCache) {
            byte[] cached = blockCache.get(blockIdx);
            if (cached != null) {
                cacheHits.incrementAndGet();
                return cached;
            }
        }
        cacheMisses.incrementAndGet();
        byte[] loaded = loadBlockDirect(blockIdx);
        if (loaded == null) return null;
        putCacheBlock(blockIdx, loaded);
        return loaded;
    }

    private void putCacheBlock(long blockIdx, byte[] data) {
        synchronized (blockCache) {
            blockCache.put(blockIdx, data);
            while (blockCache.size() > MAX_CACHED_BLOCKS) {
                Iterator<Long> it = blockCache.keySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                } else {
                    break;
                }
            }
        }
    }

    private byte[] loadBlockDirect(long blockIdx) throws IOException {
        long start = blockIdx * BLOCK_SIZE;
        if (start < 0 || start >= totalSize) return null;
        int len = (int) Math.min(BLOCK_SIZE, totalSize - start);
        byte[] buf = new byte[len];
        if (mmapWindows != null) {
            readFromMmap(start, buf, 0, len);
        } else if (channel != null) {
            ByteBuffer bb = ByteBuffer.wrap(buf);
            long p = start;
            while (bb.hasRemaining()) {
                int r = channel.read(bb, p);
                if (r < 0) break;
                p += r;
            }
        }
        return buf;
    }

    private void readFromMmap(long offset, byte[] dst, int dstOff, int len) {
        int remaining = len;
        long pos = offset;
        int out = dstOff;
        while (remaining > 0) {
            int winIdx = (int) (pos / MMAP_WINDOW_SIZE);
            int winOff = (int) (pos % MMAP_WINDOW_SIZE);
            MappedByteBuffer win = mmapWindows[winIdx];
            int chunk = Math.min(remaining, win.capacity() - winOff);
            // Absolute bulk get (Java 13+): thread-safe without mutating buffer position!
            win.get(winOff, dst, out, chunk);
            pos += chunk;
            out += chunk;
            remaining -= chunk;
        }
    }

    private void prefetchLoop() {
        while (!closed) {
            Long blockIdx;
            try {
                blockIdx = prefetchQueue.take();
            } catch (InterruptedException e) {
                if (closed) return;
                continue;
            }
            if (closed || blockIdx == null) return;
            synchronized (blockCache) {
                if (blockCache.containsKey(blockIdx)) continue;
            }
            try {
                byte[] data = loadBlockDirect(blockIdx);
                if (data != null) {
                    putCacheBlock(blockIdx, data);
                    prefetchesCompleted.incrementAndGet();
                }
            } catch (IOException ignored) {
                // Best-effort prefetch; foreground read handles errors cleanly
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        if (prefetchThread != null) {
            prefetchThread.interrupt();
        }
        prefetchQueue.clear();
        synchronized (blockCache) {
            blockCache.clear();
        }
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException ignored) { }
        }
    }
}
