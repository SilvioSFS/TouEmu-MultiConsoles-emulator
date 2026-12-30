// SPDX-License-Identifier: MIT
package org.emu.n3ds;

import org.emu.core.CodePageInvalidator;
import org.emu.core.StateCodec;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Clean-room Nintendo 3DS virtual (ARM11 userland) and physical (ARM9) memory manager
 * per public 3dbrew memory map specifications. Uses lazy 4 KiB page allocation to avoid
 * up-front 256 MiB heap pressure on desktop and Android.
 */
public final class N3dsMemory {
    public static final int PAGE_SHIFT = 12;
    public static final int PAGE_SIZE = 1 << PAGE_SHIFT;
    public static final int PAGE_MASK = PAGE_SIZE - 1;

    // Standard 3DS ARM11 userland addresses (3dbrew Memory Layout)
    public static final int CODE_BASE = 0x0010_0000;
    public static final int HEAP_BASE = 0x0800_0000;
    public static final int STACK_TOP = 0x1000_0000;
    public static final int SHARED_MEM_BASE = 0x1000_0000;
    public static final int HID_SHARED_MEM = 0x1000_0000;
    public static final int GSP_SHARED_MEM = 0x1000_2000;
    public static final int LINEAR_BASE = 0x1400_0000;
    public static final int TLS_BASE = 0x1E80_0000;
    public static final int TLS_STRIDE = 0x200;
    public static final int CONFIG_MEM = 0x1FF8_0000;
    public static final int SHARED_PAGE = 0x1FF8_1000;

    // ARM9 physical regions
    public static final int ARM9_ITCM_BASE = 0x01FF_8000;
    public static final int ARM9_RAM_BASE = 0x0800_0000;
    public static final int ARM9_IO_BASE = 0x1000_0000;
    public static final int ARM9_DTCM_BASE = 0xFFF0_0000;
    public static final int ARM9_BOOT9_BASE = 0xFFFF_0000;

    private static final VarHandle LE_SHORT = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LE_INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LE_LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    // ARM11 two-level direct primitive page table (1024 × 1024 = 2^20 pages × 4 KiB = 4 GiB, zero boxing)
    // Plus a 1-level fast page table covering all 512 MiB userland (131,072 pages = 512 KiB compressed oops)
    // for zero-branch Arm11Jit fastmem access.
    private static final int L1_SIZE = 1024;
    private static final int L2_SIZE = 1024;
    private static final int L2_MASK = L2_SIZE - 1;
    private static final int FAST_PAGE_COUNT = 0x2000_0000 >>> PAGE_SHIFT; // 131,072 pages (512 MiB)
    private final byte[][][] pageDir = new byte[L1_SIZE][][];
    private final byte[][] fastPages = new byte[FAST_PAGE_COUNT][];
    private final byte[][] fastReadPages = new byte[FAST_PAGE_COUNT][];
    private final CodePageInvalidator codePages = new CodePageInvalidator(0x2000_0000); // 512 MiB userland
    private int mappedPages;
    private int lastPageKey = -1;
    private byte[] lastPageData;
    private byte[] sharedPageBytes;

    // ARM9 dedicated regions
    private final byte[] arm9Ram = new byte[1024 * 1024]; // 1 MiB ARM9 internal RAM
    private final byte[] arm9Itcm = new byte[32 * 1024];
    private final byte[] arm9Dtcm = new byte[16 * 1024];
    private final byte[] arm9Boot9 = new byte[64 * 1024];
    private boolean hasBoot9;

    // PXI mailbox FIFOs between ARM11 and ARM9
    private final int[] pxi11To9 = new int[16];
    private int pxi11Head, pxi11Tail, pxi11Count;
    private final int[] pxi9To11 = new int[16];
    private int pxi9Head, pxi9Tail, pxi9Count;
    private int pxiSync11To9;
    private int pxiSync9To11;

    // Opt-in HID shared-memory game read telemetry (zero overhead when diagTraceEnabled == false)
    private volatile boolean diagTraceEnabled;
    private int hidSharedMemAddr = HID_SHARED_MEM;
    private long hidGameReadCount;
    private int lastGameReadHidPadWord;
    private boolean hasGameReadHid;

    public N3dsMemory() {
        reset();
    }

    public void reset() {
        Arrays.fill(pageDir, null);
        Arrays.fill(fastPages, null);
        Arrays.fill(fastReadPages, null);
        codePages.invalidateAll();
        mappedPages = 0;
        lastPageKey = -1;
        lastPageData = null;
        Arrays.fill(arm9Ram, (byte) 0);
        Arrays.fill(arm9Itcm, (byte) 0);
        Arrays.fill(arm9Dtcm, (byte) 0);
        pxi11Head = pxi11Tail = pxi11Count = 0;
        pxi9Head = pxi9Tail = pxi9Count = 0;
        pxiSync11To9 = 0;
        pxiSync9To11 = 0;
        hidSharedMemAddr = HID_SHARED_MEM;
        hidGameReadCount = 0;
        lastGameReadHidPadWord = 0;
        hasGameReadHid = false;
        initSystemPages();
    }

    public void setDiagnosticTracing(boolean enabled) {
        this.diagTraceEnabled = enabled;
        refreshHidFastReadPages();
    }

    public void setHidSharedMemAddress(int addr) {
        int prevBase = (this.hidSharedMemAddr & 0xFFFF_E000) >>> PAGE_SHIFT;
        this.hidSharedMemAddr = addr != 0 ? addr : HID_SHARED_MEM;
        restoreFastReadPair(prevBase);
        refreshHidFastReadPages();
    }

    private void restoreFastReadPair(int basePage) {
        if (basePage >= 0 && basePage + 1 < FAST_PAGE_COUNT) {
            fastReadPages[basePage] = fastPages[basePage];
            fastReadPages[basePage + 1] = fastPages[basePage + 1];
        }
    }

    private void refreshHidFastReadPages() {
        int basePage = (hidSharedMemAddr & 0xFFFF_E000) >>> PAGE_SHIFT;
        if (basePage >= 0 && basePage + 1 < FAST_PAGE_COUNT) {
            if (diagTraceEnabled) {
                fastReadPages[basePage] = null;
                fastReadPages[basePage + 1] = null;
            } else {
                fastReadPages[basePage] = fastPages[basePage];
                fastReadPages[basePage + 1] = fastPages[basePage + 1];
            }
        }
    }

    private boolean isHidTracedPage(int pageIdx) {
        return diagTraceEnabled && (pageIdx & ~1) == ((hidSharedMemAddr & 0xFFFF_E000) >>> PAGE_SHIFT);
    }
    public int hidSharedMemAddress() { return hidSharedMemAddr; }
    public long hidGameReadCount() { return hidGameReadCount; }
    public boolean hasGameReadHid() { return hasGameReadHid; }
    public int lastGameReadHidPadWord() { return lastGameReadHidPadWord; }
    public void clearHidReadCounters() {
        hidGameReadCount = 0;
        hasGameReadHid = false;
    }

    public static String describeAddress(int addr) {
        if ((addr & 0xFFFF_E000) == HID_SHARED_MEM) return String.format(java.util.Locale.ROOT, "HID_SHARED+0x%03X", addr & 0x1FFF);
        if ((addr & 0xFFFF_E000) == GSP_SHARED_MEM) return String.format(java.util.Locale.ROOT, "GSP_SHARED+0x%03X", addr & 0x1FFF);
        if ((addr & 0xFFFF_F000) == SHARED_PAGE) return String.format(java.util.Locale.ROOT, "SHARED_PAGE+0x%03X", addr & 0xFFF);
        if ((addr & 0xFFFF_F000) == CONFIG_MEM) return String.format(java.util.Locale.ROOT, "CONFIG_MEM+0x%03X", addr & 0xFFF);
        if (Integer.compareUnsigned(addr, CODE_BASE) >= 0 && Integer.compareUnsigned(addr, HEAP_BASE) < 0) return "CODE/DATA";
        if (Integer.compareUnsigned(addr, HEAP_BASE) >= 0 && Integer.compareUnsigned(addr, STACK_TOP) < 0) return "HEAP/STACK";
        if (Integer.compareUnsigned(addr, LINEAR_BASE) >= 0 && Integer.compareUnsigned(addr, 0x1800_0000) < 0) return "LINEAR";
        if (Integer.compareUnsigned(addr, TLS_BASE) >= 0 && Integer.compareUnsigned(addr, TLS_BASE + 0x20000) < 0) return "TLS";
        return "MEM3DS";
    }

    public void loadBoot9(byte[] boot9) {
        Arrays.fill(arm9Boot9, (byte) 0);
        if (boot9 == null) {
            hasBoot9 = false;
            return;
        }
        if (boot9.length == N3dsFirmware.BOOTROM_FULL_BYTES) {
            System.arraycopy(boot9, 0, arm9Boot9, 0, boot9.length);
            hasBoot9 = true;
        } else if (boot9.length == N3dsFirmware.BOOTROM_PROT_BYTES) {
            System.arraycopy(boot9, 0, arm9Boot9, 0x8000, boot9.length);
            hasBoot9 = true;
        }
    }

    public boolean hasBoot9() { return hasBoot9; }

    private void initSystemPages() {
        // ConfigMem (0x1FF80000): Kernel version 2.50, app mem 64 MiB, O3DS retail
        write32(CONFIG_MEM + 0x00, 0x0232_0000); // Kernel version
        write32(CONFIG_MEM + 0x30, 0x0400_0000); // AppMemSize = 64 MiB
        write32(CONFIG_MEM + 0x40, 0x0400_0000); // AppMemAlloc = 64 MiB
        write8(CONFIG_MEM + 0x14, 1);            // UnitInfo: retail
        // SharedPage (0x1FF81000): 3D slider = 0.0f, battery = 100%, Wi-Fi = 0
        sharedPageBytes = getOrAllocPage(SHARED_PAGE >>> PAGE_SHIFT);
        write32(SHARED_PAGE + 0x00, 0);
        write8(SHARED_PAGE + 0x83, 0x05);        // Battery level 5/5 + adapter
        // Allocate initial main thread stack (64 KiB below STACK_TOP) & TLS page
        mapRange(STACK_TOP - 0x10000, 0x10000);
        mapRange(TLS_BASE, PAGE_SIZE);
        mapRange(HID_SHARED_MEM, 0x2000);
        mapRange(GSP_SHARED_MEM, 0x2000);
    }

    public void mapRange(int startAddress, int sizeBytes) {
        int startPage = startAddress >>> PAGE_SHIFT;
        int endPage = (startAddress + Math.max(1, sizeBytes) - 1) >>> PAGE_SHIFT;
        for (int p = startPage; p <= endPage; p++) {
            getOrAllocPage(p);
        }
    }

    public void unmapRange(int startAddress, int sizeBytes) {
        int startPage = startAddress >>> PAGE_SHIFT;
        int endPage = (startAddress + Math.max(1, sizeBytes) - 1) >>> PAGE_SHIFT;
        for (int p = startPage; p <= endPage; p++) {
            byte[][] l2 = pageDir[p >>> 10];
            if (l2 != null && l2[p & L2_MASK] != null) {
                l2[p & L2_MASK] = null;
                mappedPages--;
            }
            if (p >= 0 && p < FAST_PAGE_COUNT) {
                fastPages[p] = null;
                fastReadPages[p] = null;
            }
            if (p >= 0 && p < codePages.pageCount()) {
                codePages.onWriteRange(p << PAGE_SHIFT, PAGE_SIZE);
            }
            if (p == lastPageKey) {
                lastPageKey = -1;
                lastPageData = null;
            }
        }
    }

    public boolean isMapped(int address) {
        return getPage(address >>> PAGE_SHIFT) != null;
    }

    /** Returns true iff the entire unsigned address range {@code [startAddr, startAddr + length)} is mapped. */
    public boolean isMappedRange(int startAddr, int length) {
        if (length <= 0) return false;
        long uStart = Integer.toUnsignedLong(startAddr);
        long uEnd = uStart + length;
        if (uEnd > 0x1_0000_0000L) return false;
        int startPage = (int) (uStart >>> PAGE_SHIFT);
        int endPage = (int) ((uEnd - 1L) >>> PAGE_SHIFT);
        for (int p = startPage; p <= endPage; p++) {
            if (fastPageForRead(p) == null) return false;
        }
        return true;
    }

    public int mappedPageCount() {
        return mappedPages;
    }

    public CodePageInvalidator codePages() {
        return codePages;
    }

    void saveState(StateCodec.Writer w) {
        // Save all allocated ARM11 4 KiB pages deterministically sorted by page index (zero boxing)
        w.writeInt(mappedPages);
        for (int l1 = 0; l1 < L1_SIZE; l1++) {
            byte[][] dir = pageDir[l1];
            if (dir == null) continue;
            int base = l1 << 10;
            for (int l2 = 0; l2 < L2_SIZE; l2++) {
                byte[] page = dir[l2];
                if (page != null) {
                    w.writeInt(base | l2);
                    w.writeBytes(page);
                }
            }
        }
        w.writeSparseBytes(arm9Ram);
        w.writeSparseBytes(arm9Itcm);
        w.writeSparseBytes(arm9Dtcm);
        w.writeInts(pxi11To9);
        w.writeInt(pxi11Head); w.writeInt(pxi11Tail); w.writeInt(pxi11Count);
        w.writeInts(pxi9To11);
        w.writeInt(pxi9Head); w.writeInt(pxi9Tail); w.writeInt(pxi9Count);
        w.writeInt(pxiSync11To9);
        w.writeInt(pxiSync9To11);
    }

    void loadState(StateCodec.Reader rd) {
        Arrays.fill(pageDir, null);
        Arrays.fill(fastPages, null);
        Arrays.fill(fastReadPages, null);
        codePages.invalidateAll();
        mappedPages = 0;
        lastPageKey = -1;
        lastPageData = null;
        int pageCount = rd.readInt();
        if (pageCount < 0 || pageCount > 65536) throw new IllegalArgumentException("Estado 3DS inválido.");
        for (int i = 0; i < pageCount; i++) {
            int key = rd.readInt();
            byte[] page = getOrAllocPage(key);
            rd.readBytes(page);
        }
        sharedPageBytes = getOrAllocPage(SHARED_PAGE >>> PAGE_SHIFT);
        rd.readSparseBytes(arm9Ram);
        rd.readSparseBytes(arm9Itcm);
        rd.readSparseBytes(arm9Dtcm);
        rd.readInts(pxi11To9);
        pxi11Head = rd.readInt(); pxi11Tail = rd.readInt(); pxi11Count = rd.readInt();
        rd.readInts(pxi9To11);
        pxi9Head = rd.readInt(); pxi9Tail = rd.readInt(); pxi9Count = rd.readInt();
        pxiSync11To9 = rd.readInt();
        pxiSync9To11 = rd.readInt();
    }

    public void writeBytes(int address, byte[] src, int srcOff, int length) {
        int pos = 0;
        while (pos < length) {
            int addr = address + pos;
            byte[] page = getOrAllocPage(addr >>> PAGE_SHIFT);
            int off = addr & PAGE_MASK;
            int chunk = Math.min(length - pos, PAGE_SIZE - off);
            System.arraycopy(src, srcOff + pos, page, off, chunk);
            pos += chunk;
        }
        if ((address >>> PAGE_SHIFT) < codePages.pageCount()) {
            codePages.onWriteRange(address, length);
        }
    }

    public void readBytes(int address, byte[] dst, int dstOff, int length) {
        int pos = 0;
        while (pos < length) {
            int addr = address + pos;
            byte[] page = getPage(addr >>> PAGE_SHIFT);
            int off = addr & PAGE_MASK;
            int chunk = Math.min(length - pos, PAGE_SIZE - off);
            if (page != null) {
                System.arraycopy(page, off, dst, dstOff + pos, chunk);
            } else {
                Arrays.fill(dst, dstOff + pos, dstOff + pos + chunk, (byte) 0);
            }
            pos += chunk;
        }
    }

    /** Zero-overhead update of SHARED_PAGE + 0x20 (64-bit SystemTick), avoiding per-block code-page checks. */
    public void writeSharedPageTick(long systemTick) {
        byte[] p = sharedPageBytes;
        if (p != null) {
            LE_LONG.set(p, 0x20, systemTick);
        }
    }

    /** Direct 4 KiB page lookup for fast bulk operations (returns null if unmapped). */
    public byte[] fastPageForRead(int pageIdx) {
        if (pageIdx >= 0 && pageIdx < FAST_PAGE_COUNT) {
            return fastPages[pageIdx];
        }
        return getPage(pageIdx);
    }

    /** Direct 4 KiB page lookup allocating on demand for fast bulk writes. */
    public byte[] fastPageForWrite(int pageIdx) {
        if (pageIdx >= 0 && pageIdx < FAST_PAGE_COUNT) {
            byte[] p = fastPages[pageIdx];
            if (p != null) return p;
        }
        return getOrAllocPage(pageIdx);
    }

    /** Overlap-safe, page-chunked bulk memory copy (memcpy / memmove / GSP RequestDma / TextureCopy). */
    public void copyBytesFast(int srcAddr, int dstAddr, int length) {
        if (length <= 0 || srcAddr == dstAddr) return;
        long uSrc = Integer.toUnsignedLong(srcAddr);
        long uDst = Integer.toUnsignedLong(dstAddr);
        boolean backward = uDst > uSrc && uDst < uSrc + length;
        if (!backward) {
            int pos = 0;
            while (pos < length) {
                int sA = srcAddr + pos;
                int dA = dstAddr + pos;
                int sOff = sA & PAGE_MASK;
                int dOff = dA & PAGE_MASK;
                int chunk = Math.min(length - pos, Math.min(PAGE_SIZE - sOff, PAGE_SIZE - dOff));
                byte[] sp = fastPageForRead(sA >>> PAGE_SHIFT);
                byte[] dp = fastPageForWrite(dA >>> PAGE_SHIFT);
                if (sp != null) {
                    System.arraycopy(sp, sOff, dp, dOff, chunk);
                } else {
                    Arrays.fill(dp, dOff, dOff + chunk, (byte) 0);
                }
                pos += chunk;
            }
        } else {
            int rem = length;
            while (rem > 0) {
                int sEnd = srcAddr + rem;
                int dEnd = dstAddr + rem;
                int sOffEnd = sEnd & PAGE_MASK;
                int dOffEnd = dEnd & PAGE_MASK;
                int sAvail = sOffEnd == 0 ? PAGE_SIZE : sOffEnd;
                int dAvail = dOffEnd == 0 ? PAGE_SIZE : dOffEnd;
                int chunk = Math.min(rem, Math.min(sAvail, dAvail));
                int sA = sEnd - chunk;
                int dA = dEnd - chunk;
                byte[] sp = fastPageForRead(sA >>> PAGE_SHIFT);
                byte[] dp = fastPageForWrite(dA >>> PAGE_SHIFT);
                if (sp != null) {
                    System.arraycopy(sp, sA & PAGE_MASK, dp, dA & PAGE_MASK, chunk);
                } else {
                    Arrays.fill(dp, dA & PAGE_MASK, (dA & PAGE_MASK) + chunk, (byte) 0);
                }
                rem -= chunk;
            }
        }
        if ((dstAddr >>> PAGE_SHIFT) < codePages.pageCount()) {
            codePages.onWriteRange(dstAddr, length);
        }
    }

    /**
     * Fast page-local bulk memory fill supporting 8-bit (widthBits=3), 16-bit (widthBits=0),
     * 24-bit (widthBits=1), and 32-bit (widthBits=2) patterns with single range SMC invalidation.
     */
    public void fillMemoryFast(int startAddr, int fillVal, int length, int widthBits) {
        if (length <= 0) return;
        if (widthBits == 3) { // 8-bit memset
            byte b = (byte) fillVal;
            int pos = 0;
            while (pos < length) {
                int addr = startAddr + pos;
                int off = addr & PAGE_MASK;
                int chunk = Math.min(length - pos, PAGE_SIZE - off);
                byte[] dp = fastPageForWrite(addr >>> PAGE_SHIFT);
                Arrays.fill(dp, off, off + chunk, b);
                pos += chunk;
            }
        } else if (widthBits == 0) { // 16-bit fill
            int b0 = fillVal & 0xFF, b1 = (fillVal >>> 8) & 0xFF;
            if (b0 == b1) {
                fillMemoryFast(startAddr, b0, length & ~1, 3);
                return;
            }
            short sVal = (short) fillVal;
            int pos = 0;
            int limit = length & ~1;
            while (pos < limit) {
                int addr = startAddr + pos;
                int off = addr & PAGE_MASK;
                int endOff = Math.min(PAGE_SIZE, off + (limit - pos));
                byte[] dp = fastPageForWrite(addr >>> PAGE_SHIFT);
                if ((off & 1) == 0 && (endOff & 1) == 0) {
                    for (int p = off; p < endOff; p += 2) {
                        LE_SHORT.set(dp, p, sVal);
                    }
                    pos += (endOff - off);
                } else {
                    write16(addr, fillVal);
                    pos += 2;
                }
            }
        } else if (widthBits == 1) { // 24-bit fill
            byte b0 = (byte) (fillVal & 0xFF);
            byte b1 = (byte) ((fillVal >>> 8) & 0xFF);
            byte b2 = (byte) ((fillVal >>> 16) & 0xFF);
            if (b0 == b1 && b1 == b2) {
                fillMemoryFast(startAddr, b0 & 0xFF, (length / 3) * 3, 3);
                return;
            }
            int limit = (length / 3) * 3;
            int pos = 0;
            while (pos < limit) {
                int addr = startAddr + pos;
                int off = addr & PAGE_MASK;
                byte[] dp = fastPageForWrite(addr >>> PAGE_SHIFT);
                int maxInPage = Math.min(limit - pos, PAGE_SIZE - off);
                int triples = maxInPage / 3;
                if (triples > 0) {
                    int p = off;
                    int endP = off + triples * 3;
                    while (p < endP) {
                        dp[p] = b0;
                        dp[p + 1] = b1;
                        dp[p + 2] = b2;
                        p += 3;
                    }
                    pos += triples * 3;
                } else {
                    write8(addr, b0 & 0xFF);
                    write8(addr + 1, b1 & 0xFF);
                    write8(addr + 2, b2 & 0xFF);
                    pos += 3;
                }
            }
        } else { // 32-bit fill
            int b0 = fillVal & 0xFF;
            if (b0 == ((fillVal >>> 8) & 0xFF) && b0 == ((fillVal >>> 16) & 0xFF) && b0 == ((fillVal >>> 24) & 0xFF)) {
                fillMemoryFast(startAddr, b0, length & ~3, 3);
                return;
            }
            int limit = length & ~3;
            int pos = 0;
            while (pos < limit) {
                int addr = startAddr + pos;
                int off = addr & PAGE_MASK;
                byte[] dp = fastPageForWrite(addr >>> PAGE_SHIFT);
                int maxInPage = Math.min(limit - pos, PAGE_SIZE - off);
                int words = maxInPage >>> 2;
                if (words > 0) {
                    int endP = off + (words << 2);
                    for (int p = off; p < endP; p += 4) {
                        LE_INT.set(dp, p, fillVal);
                    }
                    pos += (words << 2);
                } else {
                    write32(addr, fillVal);
                    pos += 4;
                }
            }
        }
        if ((startAddr >>> PAGE_SHIFT) < codePages.pageCount()) {
            codePages.onWriteRange(startAddr, length);
        }
    }

    public void zeroRange(int address, int length) {
        int pos = 0;
        while (pos < length) {
            int addr = address + pos;
            byte[] page = getOrAllocPage(addr >>> PAGE_SHIFT);
            int off = addr & PAGE_MASK;
            int chunk = Math.min(length - pos, PAGE_SIZE - off);
            Arrays.fill(page, off, off + chunk, (byte) 0);
            pos += chunk;
        }
        if ((address >>> PAGE_SHIFT) < codePages.pageCount()) {
            codePages.onWriteRange(address, length);
        }
    }

    // ---- ARM11 accessors (1-level 512 MiB fast page table for Arm11Jit fastmem) ----

    public int fastRead8(int address) {
        int pageIdx = address >>> PAGE_SHIFT;
        if (pageIdx < FAST_PAGE_COUNT) {
            byte[] page = fastPages[pageIdx];
            return page == null ? 0 : (page[address & PAGE_MASK] & 0xFF);
        }
        return read8Slow(address);
    }

    public int fastRead16(int address) {
        int pageIdx = address >>> PAGE_SHIFT;
        int off = address & PAGE_MASK;
        if (pageIdx < FAST_PAGE_COUNT && off <= PAGE_SIZE - 2) {
            byte[] page = fastPages[pageIdx];
            return page == null ? 0 : ((short) LE_SHORT.get(page, off) & 0xFFFF);
        }
        return read16Slow(address);
    }

    public int fastRead32(int address) {
        int pageIdx = address >>> PAGE_SHIFT;
        int off = address & PAGE_MASK;
        if (pageIdx < FAST_PAGE_COUNT && off <= PAGE_SIZE - 4) {
            byte[] page = fastReadPages[pageIdx];
            if (page != null) {
                return (int) LE_INT.get(page, off);
            }
        }
        return read32Slow(address);
    }

    public void fastWrite8(int address, int value) {
        int pageIdx = address >>> PAGE_SHIFT;
        if (pageIdx < FAST_PAGE_COUNT) {
            byte[] page = fastPages[pageIdx];
            if (page != null) {
                int off = address & PAGE_MASK;
                page[off] = (byte) value;
                codePages.onWriteAddrFast(pageIdx, off);
                return;
            }
        }
        write8Slow(address, value);
    }

    public void fastWrite16(int address, int value) {
        int pageIdx = address >>> PAGE_SHIFT;
        int off = address & PAGE_MASK;
        if (pageIdx < FAST_PAGE_COUNT && off <= PAGE_SIZE - 2) {
            byte[] page = fastPages[pageIdx];
            if (page != null) {
                LE_SHORT.set(page, off, (short) value);
                codePages.onWriteAddrFast(pageIdx, off);
                return;
            }
        }
        write16Slow(address, value);
    }

    public void fastWrite32(int address, int value) {
        int pageIdx = address >>> PAGE_SHIFT;
        int off = address & PAGE_MASK;
        if (pageIdx < FAST_PAGE_COUNT && off <= PAGE_SIZE - 4) {
            byte[] page = fastPages[pageIdx];
            if (page != null) {
                LE_INT.set(page, off, value);
                codePages.onWriteAddrFast(pageIdx, off);
                return;
            }
        }
        write32Slow(address, value);
    }

    public int read8(int address) {
        return fastRead8(address);
    }

    private int read8Slow(int address) {
        byte[] page = getPage(address >>> PAGE_SHIFT);
        return page == null ? 0 : (page[address & PAGE_MASK] & 0xFF);
    }

    public int read16(int address) {
        return fastRead16(address);
    }

    private int read16Slow(int address) {
        int off = address & PAGE_MASK;
        if (off <= PAGE_SIZE - 2) {
            byte[] page = getPage(address >>> PAGE_SHIFT);
            return page == null ? 0 : ((short) LE_SHORT.get(page, off) & 0xFFFF);
        }
        return read8(address) | (read8(address + 1) << 8);
    }

    public int read32(int address) {
        return fastRead32(address);
    }

    private int read32Slow(int address) {
        int off = address & PAGE_MASK;
        int val;
        if (off <= PAGE_SIZE - 4) {
            byte[] page = getPage(address >>> PAGE_SHIFT);
            val = page == null ? 0 : (int) LE_INT.get(page, off);
        } else {
            val = read8(address) | (read8(address + 1) << 8)
                    | (read8(address + 2) << 16) | (read8(address + 3) << 24);
        }
        if (diagTraceEnabled && (address & 0xFFFF_E000) == (hidSharedMemAddr & 0xFFFF_E000)) {
            hidGameReadCount++;
            int rel = address - hidSharedMemAddr;
            if (rel == 0x1C || (rel >= 0x28 && rel < 0xA8 && ((rel - 0x28) & 0xF) == 0)) {
                lastGameReadHidPadWord = val;
                hasGameReadHid = true;
            }
        }
        return val;
    }

    public long read64(int address) {
        long lo = Integer.toUnsignedLong(read32(address));
        long hi = Integer.toUnsignedLong(read32(address + 4));
        return lo | (hi << 32);
    }

    public void write8(int address, int value) {
        fastWrite8(address, value);
    }

    private void write8Slow(int address, int value) {
        int pageIdx = address >>> PAGE_SHIFT;
        int off = address & PAGE_MASK;
        byte[] page = getOrAllocPage(pageIdx);
        page[off] = (byte) value;
        if (pageIdx < codePages.pageCount()) codePages.onWriteAddrFast(pageIdx, off);
    }

    public void write16(int address, int value) {
        fastWrite16(address, value);
    }

    private void write16Slow(int address, int value) {
        int off = address & PAGE_MASK;
        if (off <= PAGE_SIZE - 2) {
            int pageIdx = address >>> PAGE_SHIFT;
            byte[] page = getOrAllocPage(pageIdx);
            LE_SHORT.set(page, off, (short) value);
            if (pageIdx < codePages.pageCount()) codePages.onWriteAddrFast(pageIdx, off);
            return;
        }
        write8(address, value);
        write8(address + 1, value >>> 8);
    }

    public void write32(int address, int value) {
        fastWrite32(address, value);
    }

    private void write32Slow(int address, int value) {
        int off = address & PAGE_MASK;
        if (off <= PAGE_SIZE - 4) {
            int pageIdx = address >>> PAGE_SHIFT;
            byte[] page = getOrAllocPage(pageIdx);
            LE_INT.set(page, off, value);
            if (pageIdx < codePages.pageCount()) codePages.onWriteAddrFast(pageIdx, off);
            return;
        }
        write8(address, value);
        write8(address + 1, value >>> 8);
        write8(address + 2, value >>> 16);
        write8(address + 3, value >>> 24);
    }

    public void write64(int address, long value) {
        write32(address, (int) value);
        write32(address + 4, (int) (value >>> 32));
    }

    private byte[] getPage(int key) {
        if (key == lastPageKey) return lastPageData;
        byte[][] dir = pageDir[(key >>> 10) & L2_MASK];
        byte[] p = dir == null ? null : dir[key & L2_MASK];
        if (p != null) {
            lastPageKey = key;
            lastPageData = p;
        }
        return p;
    }

    private byte[] getPageConcurrent(int key) {
        byte[][] dir = pageDir[(key >>> 10) & L2_MASK];
        return dir == null ? null : dir[key & L2_MASK];
    }

    /** Thread-safe read-only accessors for async GL texture decoding (never mutate the CPU page cache). */
    public int read8Concurrent(int address) {
        byte[] page = getPageConcurrent(address >>> PAGE_SHIFT);
        return page == null ? 0 : (page[address & PAGE_MASK] & 0xFF);
    }

    public int read16Concurrent(int address) {
        int off = address & PAGE_MASK;
        if (off <= PAGE_SIZE - 2) {
            byte[] page = getPageConcurrent(address >>> PAGE_SHIFT);
            return page == null ? 0 : ((short) LE_SHORT.get(page, off) & 0xFFFF);
        }
        return read8Concurrent(address) | (read8Concurrent(address + 1) << 8);
    }

    public int read32Concurrent(int address) {
        int off = address & PAGE_MASK;
        if (off <= PAGE_SIZE - 4) {
            byte[] page = getPageConcurrent(address >>> PAGE_SHIFT);
            return page == null ? 0 : (int) LE_INT.get(page, off);
        }
        return read8Concurrent(address) | (read8Concurrent(address + 1) << 8)
                | (read8Concurrent(address + 2) << 16) | (read8Concurrent(address + 3) << 24);
    }

    private byte[] getOrAllocPage(int key) {
        if (key == lastPageKey && lastPageData != null) return lastPageData;
        int l1 = (key >>> 10) & L2_MASK;
        byte[][] dir = pageDir[l1];
        if (dir == null) {
            dir = new byte[L2_SIZE][];
            pageDir[l1] = dir;
        }
        int l2 = key & L2_MASK;
        byte[] p = dir[l2];
        if (p == null) {
            p = new byte[PAGE_SIZE];
            dir[l2] = p;
            mappedPages++;
            if (key >= 0 && key < FAST_PAGE_COUNT) {
                fastPages[key] = p;
                fastReadPages[key] = isHidTracedPage(key) ? null : p;
            }
        }
        lastPageKey = key;
        lastPageData = p;
        return p;
    }

    // ---- ARM9 physical bus + PXI mailbox ----

    public void pxiSendFromArm11(int word) {
        if (pxi11Count < pxi11To9.length) {
            pxi11To9[pxi11Tail] = word;
            pxi11Tail = (pxi11Tail + 1) & 15;
            pxi11Count++;
        }
    }

    public int pxiRecvByArm11() {
        if (pxi9Count == 0) return 0;
        int w = pxi9To11[pxi9Head];
        pxi9Head = (pxi9Head + 1) & 15;
        pxi9Count--;
        return w;
    }

    public int pxiArm11RecvCount() { return pxi9Count; }
    public int pxiArm9RecvCount() { return pxi11Count; }

    public int arm9Read8(int addr) {
        int word = arm9Read32(addr & ~3);
        return (word >>> ((addr & 3) * 8)) & 0xFF;
    }

    public int arm9Read16(int addr) {
        int word = arm9Read32(addr & ~3);
        return (word >>> ((addr & 2) * 8)) & 0xFFFF;
    }

    public int arm9Read32(int addr) {
        int a = addr & ~3;
        if (a >= ARM9_RAM_BASE && a < ARM9_RAM_BASE + arm9Ram.length) {
            return (int) LE_INT.get(arm9Ram, a - ARM9_RAM_BASE);
        }
        if (a >= ARM9_ITCM_BASE && a < ARM9_ITCM_BASE + arm9Itcm.length) {
            return (int) LE_INT.get(arm9Itcm, a - ARM9_ITCM_BASE);
        }
        if (a >= ARM9_DTCM_BASE && a < ARM9_DTCM_BASE + arm9Dtcm.length) {
            return (int) LE_INT.get(arm9Dtcm, a - ARM9_DTCM_BASE);
        }
        if ((a & 0xFFFF_0000) == ARM9_BOOT9_BASE) {
            return (int) LE_INT.get(arm9Boot9, a & 0xFFFF);
        }
        if (a == 0x1000_8000) { // PXI_SYNC (ARM9 side)
            return (pxiSync11To9 & 0xFF) | ((pxiSync9To11 & 0xFF) << 8);
        }
        if (a == 0x1000_8004) { // PXI_CNT (ARM9 side)
            int status = 0;
            if (pxi9Count == 0) status |= 1;
            if (pxi9Count == 16) status |= 2;
            if (pxi11Count == 0) status |= 0x100;
            if (pxi11Count == 16) status |= 0x200;
            return status;
        }
        if (a == 0x1000_800C) { // PXI_RECV (ARM9 reads word from ARM11)
            if (pxi11Count == 0) return 0;
            int w = pxi11To9[pxi11Head];
            pxi11Head = (pxi11Head + 1) & 15;
            pxi11Count--;
            return w;
        }
        return 0;
    }

    public void arm9Write8(int addr, int value) {
        if (addr >= ARM9_RAM_BASE && addr < ARM9_RAM_BASE + arm9Ram.length) {
            arm9Ram[addr - ARM9_RAM_BASE] = (byte) value;
        } else if (addr >= ARM9_ITCM_BASE && addr < ARM9_ITCM_BASE + arm9Itcm.length) {
            arm9Itcm[addr - ARM9_ITCM_BASE] = (byte) value;
        } else if (addr >= ARM9_DTCM_BASE && addr < ARM9_DTCM_BASE + arm9Dtcm.length) {
            arm9Dtcm[addr - ARM9_DTCM_BASE] = (byte) value;
        }
    }

    public void arm9Write16(int addr, int value) {
        int a = addr & ~1;
        if (a >= ARM9_RAM_BASE && a < ARM9_RAM_BASE + arm9Ram.length) {
            LE_SHORT.set(arm9Ram, a - ARM9_RAM_BASE, (short) value);
        } else if (a >= ARM9_ITCM_BASE && a < ARM9_ITCM_BASE + arm9Itcm.length) {
            LE_SHORT.set(arm9Itcm, a - ARM9_ITCM_BASE, (short) value);
        } else if (a >= ARM9_DTCM_BASE && a < ARM9_DTCM_BASE + arm9Dtcm.length) {
            LE_SHORT.set(arm9Dtcm, a - ARM9_DTCM_BASE, (short) value);
        }
    }

    public void arm9Write32(int addr, int value) {
        int a = addr & ~3;
        if (a >= ARM9_RAM_BASE && a < ARM9_RAM_BASE + arm9Ram.length) {
            LE_INT.set(arm9Ram, a - ARM9_RAM_BASE, value);
        } else if (a >= ARM9_ITCM_BASE && a < ARM9_ITCM_BASE + arm9Itcm.length) {
            LE_INT.set(arm9Itcm, a - ARM9_ITCM_BASE, value);
        } else if (a >= ARM9_DTCM_BASE && a < ARM9_DTCM_BASE + arm9Dtcm.length) {
            LE_INT.set(arm9Dtcm, a - ARM9_DTCM_BASE, value);
        } else if (a == 0x1000_8000) {
            pxiSync9To11 = (value >>> 8) & 0xFF;
        } else if (a == 0x1000_8008) { // PXI_SEND (ARM9 sends word to ARM11)
            if (pxi9Count < pxi9To11.length) {
                pxi9To11[pxi9Tail] = value;
                pxi9Tail = (pxi9Tail + 1) & 15;
                pxi9Count++;
            }
        }
    }
}
