package org.example.touemu.core;

import java.util.Arrays;

/**
 * Lightweight, zero-allocation page-version tracker for self-modifying code (SMC) and DMA
 * invalidation across cached basic blocks and dynamically recompiled JVM bytecode blocks.
 *
 * <p>Data writes to non-code pages perform only a single primitive boolean array check
 * ({@code hasCode[page]}), keeping write overhead negligible while guaranteeing immediate
 * invalidation whenever CPU stores or DMA transfers modify any page containing cached code.
 */
public final class CodePageInvalidator {
    public static final int DEFAULT_PAGE_SHIFT = 12; // 4 KiB pages

    private final int pageShift;
    private final int pageCount;
    private final int[] pageVersion;
    private final boolean[] hasCode;
    private int globalVersion = 1;
    private long invalidationCount;

    public CodePageInvalidator(int addressSpaceBytes) {
        this(addressSpaceBytes, DEFAULT_PAGE_SHIFT);
    }

    public CodePageInvalidator(int addressSpaceBytes, int pageShift) {
        if (pageShift < 8 || pageShift > 16) {
            throw new IllegalArgumentException("Invalid pageShift: " + pageShift);
        }
        this.pageShift = pageShift;
        int pageSize = 1 << pageShift;
        this.pageCount = Math.max(1, (addressSpaceBytes + pageSize - 1) >>> pageShift);
        this.pageVersion = new int[pageCount];
        this.hasCode = new boolean[pageCount];
        Arrays.fill(pageVersion, 1);
    }

    public int pageShift() { return pageShift; }
    public int pageCount() { return pageCount; }
    public int globalVersion() { return globalVersion; }
    public long invalidationCount() { return invalidationCount; }

    /** Marks a page as containing cached/compiled code and returns its current version stamp. */
    public int markCodePage(int pageIndex) {
        if (pageIndex < 0 || pageIndex >= pageCount) return 0;
        hasCode[pageIndex] = true;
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

    /** Fast single-address write notification (hot path for CPU stores). */
    public void onWrite(int physOffset) {
        int page = physOffset >>> pageShift;
        if (page >= 0 && page < pageCount && hasCode[page]) {
            pageVersion[page]++;
            hasCode[page] = false;
            invalidationCount++;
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
            if (hasCode[p]) {
                pageVersion[p]++;
                hasCode[p] = false;
                invalidationCount++;
            }
        }
    }

    /** Invalidates every cached/compiled page (reset, loadState, ICache flush-all). */
    public void invalidateAll() {
        globalVersion++;
        Arrays.fill(hasCode, false);
        invalidationCount++;
    }
}
