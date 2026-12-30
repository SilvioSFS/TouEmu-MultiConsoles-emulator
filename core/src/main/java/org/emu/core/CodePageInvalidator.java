// SPDX-License-Identifier: MIT
package org.emu.core;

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
    private final int lineShift;
    private final int pageSize;
    private final int pageCount;
    private final int[] pageVersion;
    private final long[] hasCodeBits;
    private final long[] codeLineMask;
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
        this.lineShift = Math.max(0, pageShift - 6); // 64 sub-lines per page (= 64 B lines for 4 KiB pages)
        this.pageSize = 1 << pageShift;
        this.pageCount = Math.max(1, (addressSpaceBytes + pageSize - 1) >>> pageShift);
        this.pageVersion = new int[pageCount];
        this.hasCodeBits = new long[(pageCount + 63) >>> 6];
        this.codeLineMask = new long[pageCount];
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

    /** Marks an entire page as containing cached/compiled code and returns its current version stamp. */
    public int markCodePage(int pageIndex) {
        if (pageIndex < 0 || pageIndex >= pageCount) return 0;
        hasCodeBits[pageIndex >>> 6] |= (1L << (pageIndex & 63));
        codeLineMask[pageIndex] = -1L;
        hasContentHash[pageIndex] = false;
        return pageVersion[pageIndex];
    }

    /**
     * Marks an entire page as containing cached/compiled code and records its 64-bit content hash from
     * {@code backingRam} so unchanged overlay reloads during cutscenes avoid unnecessary invalidation.
     */
    public int markCodePage(int pageIndex, byte[] backingRam) {
        if (pageIndex < 0 || pageIndex >= pageCount) return 0;
        int word = pageIndex >>> 6;
        long mask = 1L << (pageIndex & 63);
        boolean wasMarked = (hasCodeBits[word] & mask) != 0L;
        hasCodeBits[word] |= mask;
        codeLineMask[pageIndex] = -1L;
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

    /**
     * Marks only the exact 64-byte cache line containing {@code physOffset} as containing code.
     * Prevents false-sharing invalidations when data variables share a 4 KiB page with code.
     */
    public int markCodeLine(int physOffset, byte[] backingRam) {
        int pageIndex = physOffset >>> pageShift;
        if (pageIndex < 0 || pageIndex >= pageCount) return 0;
        int word = pageIndex >>> 6;
        long mask = 1L << (pageIndex & 63);
        boolean wasMarked = (hasCodeBits[word] & mask) != 0L;
        hasCodeBits[word] |= mask;
        codeLineMask[pageIndex] |= (1L << ((physOffset >>> lineShift) & 63));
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

    /** Unchecked fast page version read for pre-validated page indices on the JIT hot path. */
    public int pageVersionFast(int pageIndex) {
        return pageVersion[pageIndex];
    }

    /** Returns true if a block spanning [startPage..endPage] is still valid. */
    public boolean isValid(int startPage, int endPage, int startVer, int endVer, int globalVer) {
        if (globalVer != globalVersion) return false;
        if (startPage < 0 || endPage >= pageCount) return false;
        if (pageVersion[startPage] != startVer) return false;
        return endPage == startPage || pageVersion[endPage] == endVer;
    }

    /** Unchecked fast validity check for single-page or two-page blocks with pre-validated indices. */
    public boolean isValidFast(int startPage, int endPage, int startVer, int endVer, int globalVer) {
        return globalVer == globalVersion
                && pageVersion[startPage] == startVer
                && (endPage == startPage || pageVersion[endPage] == endVer);
    }

    /** Multi-page validity check for superblocks spanning 3+ non-contiguous 4 KiB pages. */
    public boolean isValidPages(int[] pages, int[] vers, int globalVer) {
        if (globalVer != globalVersion) return false;
        int[] pv = this.pageVersion;
        for (int i = 0; i < pages.length; i++) {
            if (pv[pages[i]] != vers[i]) return false;
        }
        return true;
    }

    /** Fast single-address write notification (hot path for CPU stores — 64-byte line precision). */
    public void onWrite(int physOffset) {
        int page = physOffset >>> pageShift;
        if (page >= 0 && page < pageCount) {
            long lineBit = 1L << ((physOffset >>> lineShift) & 63);
            if ((codeLineMask[page] & lineBit) != 0L) {
                invalidateCodePageSlow(page, page >>> 6, 1L << (page & 63));
            }
        }
    }

    /** Fast single-page write notification when {@code page} is already bounds-checked. */
    public void onWritePageFast(int page) {
        int word = page >>> 6;
        long mask = 1L << (page & 63);
        if ((hasCodeBits[word] & mask) != 0L) {
            invalidateCodePageSlow(page, word, mask);
        }
    }

    /** Fast single-address write notification with 64-byte cache-line precision (pre-bounds-checked). */
    public void onWriteAddrFast(int page, int offsetInPage) {
        long lineBit = 1L << ((offsetInPage >>> lineShift) & 63);
        if ((codeLineMask[page] & lineBit) != 0L) {
            invalidateCodePageSlow(page, page >>> 6, 1L << (page & 63));
        }
    }

    /** Fast single-address write notification when {@code physOffset} is already bounds-checked. */
    public void onWriteFast(int physOffset) {
        int page = physOffset >>> pageShift;
        long lineBit = 1L << ((physOffset >>> lineShift) & 63);
        if ((codeLineMask[page] & lineBit) != 0L) {
            invalidateCodePageSlow(page, page >>> 6, 1L << (page & 63));
        }
    }

    private void invalidateCodePageSlow(int page, int word, long mask) {
        pageVersion[page]++;
        hasCodeBits[word] &= ~mask;
        codeLineMask[page] = 0L;
        hasContentHash[page] = false;
        invalidationCount++;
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
                codeLineMask[p] = 0L;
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
            codeLineMask[p] = 0L;
            hasContentHash[p] = false;
            invalidationCount++;
        }
    }

    /** Invalidates every cached/compiled page (reset, loadState, ICache flush-all). */
    public void invalidateAll() {
        globalVersion++;
        Arrays.fill(hasCodeBits, 0L);
        Arrays.fill(codeLineMask, 0L);
        Arrays.fill(hasContentHash, false);
        invalidationCount++;
    }
}
