package org.example.touemu.core;

import java.util.Arrays;

/**
 * Lightweight, zero-allocation page-version tracker for self-modifying code (SMC) and DMA /
 * overlay invalidation across cached basic blocks and dynamically recompiled JVM bytecode blocks.
 *
 * <p>Uses a compact 1-bit-per-page {@code long[]} bitset ({@code hasCodeBits}) that fits entirely
 * inside L1 CPU cache (128 bytes for N64 4 MiB RDRAM, 768 bytes for GameCube 24 MiB MEM1) so
 * data writes to non-code pages perform only a single bit-test without touching code metadata.</p>
 *
 * <p>For cutscene and area overlay DMAs ({@link #onOverlayWriteRange(byte[], int, int)}), compares
 * a fast 64-bit content hash ({@link FastHash}) of each affected 4 KiB code page before invalidating,
 * avoiding cache-thrashing storms when identical code or overlapping segments are reloaded.</p>
 */
public final class CodePageInvalidator {
    public static final int DEFAULT_PAGE_SHIFT = 12; // 4 KiB pages

    private final int pageShift;
    private final int pageSize;
    private final int pageCount;
    private final int[] pageVersion;
    private final long[] hasCodeBits;
    private final long[] pageContentHash;
    private final boolean[] hasContentHash;
    private int globalVersion = 1;
    private long invalidationCount;
    private long suppressedOverlayInvalidations;

    public CodePageInvalidator(int addressSpaceBytes) {
        this(addressSpaceBytes, DEFAULT_PAGE_SHIFT);
    }

    public CodePageInvalidator(int addressSpaceBytes, int pageShift) {
        if (pageShift < 8 || pageShift > 16) {
            throw new IllegalArgumentException("Invalid pageShift: " + pageShift);
        }
        this.pageShift = pageShift;
        this.pageSize = 1 << pageShift;
        this.pageCount = Math.max(1, (addressSpaceBytes + pageSize - 1) >>> pageShift);
        this.pageVersion = new int[pageCount];
        this.hasCodeBits = new long[(pageCount + 63) >>> 6];
        this.pageContentHash = new long[pageCount];
        this.hasContentHash = new boolean[pageCount];
        Arrays.fill(pageVersion, 1);
    }

    public int pageShift() { return pageShift; }
    public int pageCount() { return pageCount; }
    public int globalVersion() { return globalVersion; }
    public long invalidationCount() { return invalidationCount; }
    public long suppressedOverlayInvalidations() { return suppressedOverlayInvalidations; }

    public boolean pageHasCode(int pageIndex) {
        if (pageIndex < 0 || pageIndex >= pageCount) return false;
        return (hasCodeBits[pageIndex >>> 6] & (1L << (pageIndex & 63))) != 0L;
    }

    /** Marks a page as containing cached/compiled code and returns its current version stamp. */
    public int markCodePage(int pageIndex) {
        if (pageIndex < 0 || pageIndex >= pageCount) return 0;
        hasCodeBits[pageIndex >>> 6] |= (1L << (pageIndex & 63));
        hasContentHash[pageIndex] = false;
        return pageVersion[pageIndex];
    }

    /**
     * Marks a page as containing cached/compiled code and records its 64-bit content hash from
     * {@code backingRam} so unchanged overlay reloads during cutscenes avoid unnecessary invalidation.
     */
    public int markCodePage(int pageIndex, byte[] backingRam) {
        if (pageIndex < 0 || pageIndex >= pageCount) return 0;
        int word = pageIndex >>> 6;
        long mask = 1L << (pageIndex & 63);
        boolean wasMarked = (hasCodeBits[word] & mask) != 0L;
        hasCodeBits[word] |= mask;
        if ((!wasMarked || !hasContentHash[pageIndex]) && backingRam != null) {
            int byteOff = pageIndex << pageShift;
            if (byteOff >= 0 && byteOff < backingRam.length) {
                int len = Math.min(pageSize, backingRam.length - byteOff);
                pageContentHash[pageIndex] = FastHash.hashBytes64(backingRam, byteOff, len, pageIndex);
                hasContentHash[pageIndex] = true;
            }
        }
        return pageVersion[pageIndex];
    }

    /** Returns the current version stamp of a page without marking it. */
    public int pageVersion(int pageIndex) {
        if (pageIndex < 0 || pageIndex >= pageCount) return 0;
        return pageVersion[pageIndex];
    }

    /** Returns true if a block spanning [startPage..endPage] is still valid. */
    public boolean isValid(int startPage, int endPage, int startVer, int endVer, int globalVer) {
        if (globalVer != globalVersion) return false;
        if (startPage < 0 || endPage >= pageCount) return false;
        if (pageVersion[startPage] != startVer) return false;
        return endPage == startPage || pageVersion[endPage] == endVer;
    }

    /** Fast single-address write notification (hot path for CPU stores — 1 L1-cached bit test). */
    public void onWrite(int physOffset) {
        int page = physOffset >>> pageShift;
        if (page >= 0 && page < pageCount) {
            int word = page >>> 6;
            long mask = 1L << (page & 63);
            if ((hasCodeBits[word] & mask) != 0L) {
                pageVersion[page]++;
                hasCodeBits[word] &= ~mask;
                hasContentHash[page] = false;
                invalidationCount++;
            }
        }
    }

    /** Fast range write notification (hot path for DMA transfers and memset/memcpy). */
    public void onWriteRange(int physOffset, int length) {
        if (length <= 0) return;
        int start = physOffset >>> pageShift;
        int end = (physOffset + length - 1) >>> pageShift;
        if (start < 0) start = 0;
        if (end >= pageCount) end = pageCount - 1;
        for (int p = start; p <= end; p++) {
            int word = p >>> 6;
            long mask = 1L << (p & 63);
            if ((hasCodeBits[word] & mask) != 0L) {
                pageVersion[p]++;
                hasCodeBits[word] &= ~mask;
                hasContentHash[p] = false;
                invalidationCount++;
            }
        }
    }

    /**
     * Overlay-aware range write notification (DVD/PI/Card DMA during cutscenes and area loads).
     * Only invalidates code pages whose actual 4 KiB bytes changed, suppressing false invalidations
     * when identical code segments or overlapping buffers are re-streamed.
     */
    public void onOverlayWriteRange(byte[] backingRam, int physOffset, int length) {
        if (length <= 0) return;
        if (backingRam == null) {
            onWriteRange(physOffset, length);
            return;
        }
        int start = physOffset >>> pageShift;
        int end = (physOffset + length - 1) >>> pageShift;
        if (start < 0) start = 0;
        if (end >= pageCount) end = pageCount - 1;
        for (int p = start; p <= end; p++) {
            int word = p >>> 6;
            long mask = 1L << (p & 63);
            if ((hasCodeBits[word] & mask) == 0L) continue;
            if (hasContentHash[p]) {
                int byteOff = p << pageShift;
                if (byteOff >= 0 && byteOff < backingRam.length) {
                    int len = Math.min(pageSize, backingRam.length - byteOff);
                    long currentHash = FastHash.hashBytes64(backingRam, byteOff, len, p);
                    if (currentHash == pageContentHash[p]) {
                        suppressedOverlayInvalidations++;
                        continue;
                    }
                }
            }
            pageVersion[p]++;
            hasCodeBits[word] &= ~mask;
            hasContentHash[p] = false;
            invalidationCount++;
        }
    }

    /** Invalidates every cached/compiled page (reset, loadState, ICache flush-all). */
    public void invalidateAll() {
        globalVersion++;
        Arrays.fill(hasCodeBits, 0L);
        Arrays.fill(hasContentHash, false);
        invalidationCount++;
    }
}
