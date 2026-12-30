// SPDX-License-Identifier: MIT
package org.emu.gamecube;

import java.util.Arrays;

/**
 * Clean-room Nintendo GameCube Virtual Memory Card (512 KiB / 59 blocks default, EXI Slots A &amp; B)
 * implementing the public YAGCD §12.1-§12.3 card filesystem format (Header, Directory + Backup,
 * Block Allocation Table + Backup with additive 16-bit checksums) and Macronix Flash EXI protocol
 * (Get ID, Get ID2, Get Status, Clear Status, Enable Int, Wakeup, Read with dummy latency bytes,
 * Sector Erase, Chip Erase, Page Program, and EXIINT completion interrupt).
 */
public final class GameCubeMemoryCard {
    public static final int CARD_SIZE = 512 * 1024; // 4 Mbit = 512 KiB (64 blocks = 5 system + 59 user)
    public static final int SECTOR_SIZE = 8 * 1024;
    public static final int PAGE_SIZE = 128;
    public static final int CARD_ID_59 = 0x0000_0004;
    public static final int CARD_ID_251 = 0x0000_0010;

    // Status bits per YAGCD §12.3 (bit 6 = UNLOCKED, bit 7 = READY/IDLE, bit 0 = BUSY)
    public static final int STATUS_BUSY     = 0x01;
    public static final int STATUS_READY    = 0x04;
    public static final int STATUS_PROG_ERR = 0x08;
    public static final int STATUS_ERASE_ERR = 0x10;
    public static final int STATUS_SLEEP    = 0x20;
    public static final int STATUS_UNLOCKED = 0x40;
    public static final int STATUS_IDLE     = 0x80;

    private static final int CMD_GET_ID       = 0x00;
    private static final int CMD_READ         = 0x52;
    private static final int CMD_ENABLE_INT   = 0x81;
    private static final int CMD_GET_STATUS   = 0x83;
    private static final int CMD_GET_ID2      = 0x85;
    private static final int CMD_WAKEUP       = 0x87;
    private static final int CMD_CLEAR_STATUS = 0x89;
    private static final int CMD_ERASE_SECTOR = 0xF1;
    private static final int CMD_PROGRAM_PAGE = 0xF2;
    private static final int CMD_CHIP_ERASE   = 0xF4;

    private final int slotIndex;
    private final byte[] data;
    private final int sizeMb;
    private final byte[] cmdBuf = new byte[16];
    private int cmdLen;
    private int activeCmd = -1;
    private int activeAddress;
    private int status = STATUS_IDLE | STATUS_UNLOCKED; // 0xC0: ready & unlocked (not busy)
    private boolean interruptEnabled = true;
    private boolean pendingCompletionIrq;
    private boolean dirty;
    private boolean inserted = true;

    public GameCubeMemoryCard() {
        this(0, CARD_SIZE);
    }

    public GameCubeMemoryCard(int slotIndex) {
        this(slotIndex, CARD_SIZE);
    }

    public GameCubeMemoryCard(int slotIndex, int cardSizeBytes) {
        this.slotIndex = slotIndex;
        int validSize = Math.max(CARD_SIZE, cardSizeBytes);
        this.data = new byte[validSize];
        this.sizeMb = Math.max(4, validSize / (128 * 1024));
        formatBlank();
    }

    /** Formats the virtual Memory Card with valid YAGCD Block 0 Header, Dir/Backup (Blocks 1-2) and BAT/Backup (Blocks 3-4). */
    public void formatBlank() {
        Arrays.fill(data, (byte) 0xFF);

        // --- Block 0 (0x0000..0x1FFF): Header block ---
        // Bytes 0x000..0x025 hold header fields; 0x026..0x1FB are 0xFF padding per Nintendo CARDFormat / YAGCD §12.1.1
        Arrays.fill(data, 0, 0x026, (byte) 0x00);
        // 0x00C..0x013: 8-byte formatTime (Gekko timebase tick, high word 0 so lo == hi ^ lo)
        long formatTime = 0x0000_0000_2026_0001L + slotIndex;
        writeBe32(data, 0x00C, (int) (formatTime >>> 32));
        writeBe32(data, 0x010, (int) formatTime);
        // 0x000..0x00B: 12-byte serial derived from flashId scrambled with formatTime per YAGCD §12.1.1
        byte[] fid = flashId();
        long rand = formatTime;
        for (int i = 0; i < 12; i++) {
            rand = (rand * 1103515245L + 12345L) >>> 16;
            data[i] = (byte) ((fid[i] & 0xFF) + (int) (rand & 0xFF));
            rand = (((rand & 0xFFFF_FFFFL) * 1103515245L + 12345L) >>> 16) & 0x7FFFL;
        }
        // 0x014..0x017: sramBias = 0, 0x018..0x01B: sramLang = 0 (English), 0x01C..0x01F: 0
        // 0x020..0x021: deviceId = 0x0000
        // 0x022..0x023: sizeMb (0x0004 for 59 blocks / 512 KiB, 0x0010 for 251 blocks / 2 MiB)
        writeBe16(data, 0x022, sizeMb);
        // 0x024..0x025: encoding (0 = Western/ANSI)
        writeBe16(data, 0x024, 0x0000);
        writeChecksums(data, 0x000, 0x1FC, 0x1FC);

        // --- Blocks 1 & 2 (0x2000..0x3FFF, 0x4000..0x5FFF): Directory & Directory Backup ---
        formatDirectoryBlock(SECTOR_SIZE, 0);
        formatDirectoryBlock(SECTOR_SIZE * 2, 1);

        // --- Blocks 3 & 4 (0x6000..0x7FFF, 0x8000..0x9FFF): BAT & BAT Backup ---
        int totalBlocks = data.length / SECTOR_SIZE;
        int freeBlocks = Math.max(0, totalBlocks - 5);
        formatBatBlock(SECTOR_SIZE * 3, 0, freeBlocks);
        formatBatBlock(SECTOR_SIZE * 4, 1, freeBlocks);

        dirty = false;
        status = STATUS_IDLE | STATUS_UNLOCKED;
        deselect();
    }

    /** Returns the 12-byte unscrambled card flash ID stored in OSSramEx (0x14 Slot A, 0x20 Slot B). */
    public byte[] flashId() {
        return new byte[]{
                0x54, 0x4F, 0x55, 0x45, 0x4D, 0x55, // "TOUEMU"
                0x47, 0x43, 0x4D, 0x43, (byte) ('A' + (slotIndex & 3)), 0x01
        };
    }

    /** Returns the 8-bit OSSramEx flashID checksum (~sum of the 12 flashID bytes) at SRAM 0x34/0x35. */
    public byte flashIdChecksum() {
        byte[] fid = flashId();
        int sum = 0;
        for (byte b : fid) sum += (b & 0xFF);
        return (byte) (~sum & 0xFF);
    }

    private void formatDirectoryBlock(int base, int updateCounter) {
        Arrays.fill(data, base, base + SECTOR_SIZE, (byte) 0xFF);
        writeBe16(data, base + 0x1FFA, updateCounter & 0xFFFF);
        writeChecksums(data, base, 0x1FFC, base + 0x1FFC);
    }

    private void formatBatBlock(int base, int updateCounter, int freeBlocks) {
        Arrays.fill(data, base, base + SECTOR_SIZE, (byte) 0x00);
        writeBe16(data, base + 0x0004, updateCounter & 0xFFFF);
        writeBe16(data, base + 0x0006, freeBlocks & 0xFFFF);
        writeBe16(data, base + 0x0008, 0x0004); // lastAllocatedBlock = last system block (4)
        writeChecksums(data, base + 0x0004, 0x1FFC, base);
    }

    /** Computes GameCube Memory Card additive 16-bit checksum pair per YAGCD §12.1.4. */
    public static int[] computeChecksums(byte[] buf, int offset, int length) {
        int c1 = 0;
        int c2 = 0;
        for (int i = 0; i + 1 < length; i += 2) {
            int w = ((buf[offset + i] & 0xFF) << 8) | (buf[offset + i + 1] & 0xFF);
            c1 = (c1 + w) & 0xFFFF;
            c2 = (c2 + (w ^ 0xFFFF)) & 0xFFFF;
        }
        if (c1 == 0xFFFF) c1 = 0;
        if (c2 == 0xFFFF) c2 = 0;
        return new int[]{c1, c2};
    }

    private static void writeChecksums(byte[] buf, int dataOff, int dataLen, int dstOff) {
        int[] cs = computeChecksums(buf, dataOff, dataLen);
        writeBe16(buf, dstOff, cs[0]);
        writeBe16(buf, dstOff + 2, cs[1]);
    }

    /** Returns true when Block 0 header has valid sizeMb and valid additive checksums. */
    public static boolean hasValidHeader(byte[] card) {
        if (card == null || card.length < SECTOR_SIZE * 5) return false;
        int sz = ((card[0x22] & 0xFF) << 8) | (card[0x23] & 0xFF);
        if (sz != 4 && sz != 8 && sz != 16 && sz != 32 && sz != 64 && sz != 128) return false;
        int[] cs = computeChecksums(card, 0x000, 0x1FC);
        int stored1 = ((card[0x1FC] & 0xFF) << 8) | (card[0x1FD] & 0xFF);
        int stored2 = ((card[0x1FE] & 0xFF) << 8) | (card[0x1FF] & 0xFF);
        return cs[0] == stored1 && cs[1] == stored2;
    }

    public int size() { return data.length; }
    public int cardId() { return sizeMb; }
    public int slotIndex() { return slotIndex; }
    public boolean isDirty() { return dirty; }
    public boolean isInserted() { return inserted; }
    public void setInserted(boolean inserted) { this.inserted = inserted; }

    public byte[] snapshot() {
        return data.clone();
    }

    public void restore(byte[] saved) {
        if (saved == null || saved.length == 0) return;
        // Auto-heal legacy unformatted blank cards (e.g., pre-Marco-3 saves that had invalid Block 0
        // and no user data in blocks 5..end) so games never complain about corrupted blank saves.
        if (!hasValidHeader(saved) && isUserAreaBlank(saved)) {
            formatBlank();
            return;
        }
        Arrays.fill(data, (byte) 0xFF);
        System.arraycopy(saved, 0, data, 0, Math.min(data.length, saved.length));
        dirty = false;
    }

    private static boolean isUserAreaBlank(byte[] card) {
        int start = SECTOR_SIZE * 5;
        if (card.length <= start) return true;
        for (int i = start; i < card.length; i++) {
            int b = card[i] & 0xFF;
            if (b != 0xFF && b != 0x00) return false;
        }
        return true;
    }

    /**
     * Deselects the Memory Card on the EXI bus.
     *
     * @return {@code true} if an erase or page program completed and should assert EXIINT.
     */
    public boolean deselect() {
        boolean fireIrq = pendingCompletionIrq && interruptEnabled;
        pendingCompletionIrq = false;
        cmdLen = 0;
        activeCmd = -1;
        return fireIrq;
    }

    /** Transfers {@code len} bytes (1..4) in EXI immediate mode. */
    public int transferImm(int writeWord, int len, int mode) {
        // mode: 0 = Read, 1 = Write, 2 = Read/Write
        int readWord = 0;
        for (int i = 0; i < len; i++) {
            int inByte = (writeWord >>> (24 - i * 8)) & 0xFF;
            int outByte = transferByte(inByte, mode == 0);
            readWord |= (outByte & 0xFF) << (24 - i * 8);
        }
        return readWord;
    }

    /** Transfers a block in EXI DMA mode directly to/from MEM1. */
    public void transferDma(GameCubeMemory mem, int memAddr, int length, boolean writeToCard) {
        for (int i = 0; i < length; i++) {
            if (writeToCard) {
                transferByte(mem.read8(memAddr + i), false);
            } else {
                mem.write8(memAddr + i, transferByte(0, true));
            }
        }
    }

    private int transferByte(int inByte, boolean readOnly) {
        if (activeCmd == -1) {
            if (readOnly) return 0xFF;
            if (cmdLen < cmdBuf.length) {
                cmdBuf[cmdLen++] = (byte) inByte;
            }
            int op = cmdBuf[0] & 0xFF;
            if (op == CMD_GET_STATUS && cmdLen == 1) {
                activeCmd = CMD_GET_STATUS;
                return status;
            }
            if (op == CMD_CLEAR_STATUS && cmdLen == 1) {
                status &= ~(STATUS_PROG_ERR | STATUS_ERASE_ERR | STATUS_BUSY);
                cmdLen = 0;
                return 0xFF;
            }
            if (op == CMD_WAKEUP && cmdLen == 1) {
                status = (status & ~STATUS_SLEEP) | STATUS_UNLOCKED | STATUS_READY;
                cmdLen = 0;
                return 0xFF;
            }
            if (op == CMD_ENABLE_INT && cmdLen == 2) {
                interruptEnabled = (cmdBuf[1] & 1) != 0;
                cmdLen = 0;
                return 0xFF;
            }
            if ((op == CMD_GET_ID || op == CMD_GET_ID2) && cmdLen == 2) {
                activeCmd = op;
                activeAddress = 0;
                return 0xFF;
            }
            if (op == CMD_ERASE_SECTOR && cmdLen == 3) {
                int sectorAddr = decodeSectorAddress(cmdBuf[1], cmdBuf[2], data.length);
                if (sectorAddr >= 0 && sectorAddr + SECTOR_SIZE <= data.length) {
                    Arrays.fill(data, sectorAddr, sectorAddr + SECTOR_SIZE, (byte) 0xFF);
                    dirty = true;
                }
                pendingCompletionIrq = true;
                cmdLen = 0;
                return 0xFF;
            }
            if (op == CMD_CHIP_ERASE && cmdLen == 1) {
                Arrays.fill(data, (byte) 0xFF);
                dirty = true;
                pendingCompletionIrq = true;
                cmdLen = 0;
                return 0xFF;
            }
            if ((op == CMD_READ || op == CMD_PROGRAM_PAGE) && cmdLen == 5) {
                activeAddress = decodeAddress(cmdBuf[1], cmdBuf[2], cmdBuf[3], cmdBuf[4], data.length);
                activeCmd = op;
                cmdLen = 0;
                return 0xFF;
            }
            return 0xFF;
        }
        switch (activeCmd) {
            case CMD_GET_ID -> {
                int shift = 24 - (activeAddress & 3) * 8;
                activeAddress++;
                return (sizeMb >>> shift) & 0xFF;
            }
            case CMD_GET_ID2 -> {
                // YAGCD §12.3.2: Macronix manufacturer (0xC2) + density code (0x21=4Mb, 0x22=8Mb, 0x43=16Mb)
                int id2 = (sizeMb >= 16) ? 0xC243_0000 : ((sizeMb >= 8) ? 0xC222_0000 : 0xC221_0000);
                int shift = 24 - (activeAddress & 3) * 8;
                activeAddress++;
                return (id2 >>> shift) & 0xFF;
            }
            case CMD_GET_STATUS -> {
                // Nintendo CARD SDK sends 1 dummy write byte (0x83 0x00) before reading status byte;
                // ignoring extra write bytes allows both 1-byte and 2-byte status sequences cleanly.
                return readOnly ? status : 0xFF;
            }
            case CMD_READ -> {
                // Per YAGCD §12.3.4, after the 5-byte command (0x52 a0 a1 a2 a3) the host clocks
                // 4 dummy latency bytes (EXI_WRITE) before DMA/IMM EXI_READ of card data.
                if (!readOnly) return 0xFF;
                int out = (activeAddress >= 0 && activeAddress < data.length) ? (data[activeAddress] & 0xFF) : 0xFF;
                activeAddress = (activeAddress + 1) % data.length;
                return out;
            }
            case CMD_PROGRAM_PAGE -> {
                if (!readOnly && activeAddress >= 0 && activeAddress < data.length) {
                    data[activeAddress] = (byte) inByte;
                    dirty = true;
                    pendingCompletionIrq = true;
                }
                activeAddress = (activeAddress + 1) % data.length;
                return 0xFF;
            }
            default -> {
                return 0xFF;
            }
        }
    }

    /** Decodes GameCube Memory Card 4-byte address format per YAGCD §12.3: a0[6:0]<<17 | a1[7:0]<<9 | a2[1:0]<<7 | a3[6:0]. */
    public static int decodeAddress(byte a0, byte a1, byte a2, byte a3) {
        return decodeAddress(a0, a1, a2, a3, CARD_SIZE);
    }

    public static int decodeAddress(byte a0, byte a1, byte a2, byte a3, int cardSize) {
        int addr = ((a0 & 0x7F) << 17)
                | ((a1 & 0xFF) << 9)
                | ((a2 & 0x03) << 7)
                | (a3 & 0x7F);
        return Math.floorMod(addr, cardSize);
    }

    /** Decodes GameCube Memory Card 2-byte sector erase address (0xF1 a0 a1) per YAGCD §12.3. */
    public static int decodeSectorAddress(byte a0, byte a1, int cardSize) {
        int addr = (((a0 & 0x7F) << 17) | ((a1 & 0xFF) << 9)) & ~(SECTOR_SIZE - 1);
        return Math.floorMod(addr, cardSize);
    }

    /** Encodes a flat byte offset into the 4-byte YAGCD Memory Card address format. */
    public static byte[] encodeAddress(int flatAddr) {
        int a = Math.max(0, flatAddr);
        byte a0 = (byte) ((a >>> 17) & 0x7F);
        byte a1 = (byte) ((a >>> 9) & 0xFF);
        byte a2 = (byte) ((a >>> 7) & 0x03);
        byte a3 = (byte) (a & 0x7F);
        return new byte[]{a0, a1, a2, a3};
    }

    private static void writeBe16(byte[] buf, int off, int value) {
        buf[off] = (byte) ((value >>> 8) & 0xFF);
        buf[off + 1] = (byte) (value & 0xFF);
    }

    private static void writeBe32(byte[] buf, int off, int value) {
        buf[off] = (byte) ((value >>> 24) & 0xFF);
        buf[off + 1] = (byte) ((value >>> 16) & 0xFF);
        buf[off + 2] = (byte) ((value >>> 8) & 0xFF);
        buf[off + 3] = (byte) (value & 0xFF);
    }
}
