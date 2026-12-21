package org.example.touemu.gamecube;

import java.util.Arrays;

/**
 * Clean-room Nintendo GameCube Memory Card (512 KiB / 59 blocks, EXI Slot A)
 * implementing the public YAGCD EXI Memory Card protocol (Get ID, Status, Read, Erase, Program).
 */
public final class GameCubeMemoryCard {
    public static final int CARD_SIZE = 512 * 1024; // 4 Mbit = 512 KiB (59 blocks)
    public static final int SECTOR_SIZE = 8 * 1024;
    public static final int CARD_ID_59 = 0x0000_0004;

    private static final int CMD_GET_ID = 0x00;
    private static final int CMD_READ = 0x52;
    private static final int CMD_GET_STATUS = 0x83;
    private static final int CMD_CLEAR_STATUS = 0x89;
    private static final int CMD_ERASE_SECTOR = 0xF1;
    private static final int CMD_PROGRAM_PAGE = 0xF2;

    private final byte[] data = new byte[CARD_SIZE];
    private final byte[] cmdBuf = new byte[16];
    private int cmdLen;
    private int activeCmd = -1;
    private int activeAddress;
    private int status = 0x01; // Ready / unlocked
    private boolean dirty;

    public GameCubeMemoryCard() {
        formatBlank();
    }

    public void formatBlank() {
        Arrays.fill(data, (byte) 0xFF);
        // Minimal valid GameCube card header block 0 marker (clean blank card)
        Arrays.fill(data, 0, 512, (byte) 0);
        data[0x1E] = 0x00;
        data[0x1F] = 0x04; // 4 Mbit (59 blocks)
        dirty = false;
        deselect();
    }

    public int size() { return CARD_SIZE; }
    public boolean isDirty() { return dirty; }

    public byte[] snapshot() {
        return data.clone();
    }

    public void restore(byte[] saved) {
        if (saved == null || saved.length == 0) return;
        Arrays.fill(data, (byte) 0xFF);
        System.arraycopy(saved, 0, data, 0, Math.min(data.length, saved.length));
        dirty = false;
    }

    public void deselect() {
        cmdLen = 0;
        activeCmd = -1;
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
            cmdBuf[cmdLen++] = (byte) inByte;
            int op = cmdBuf[0] & 0xFF;
            if (op == CMD_GET_STATUS && cmdLen == 1) {
                activeCmd = CMD_GET_STATUS;
                return status;
            }
            if (op == CMD_CLEAR_STATUS && cmdLen == 1) {
                status = 0x01;
                cmdLen = 0;
                return 0xFF;
            }
            if (op == CMD_GET_ID && cmdLen == 2) {
                activeCmd = CMD_GET_ID;
                activeAddress = 0;
                return 0xFF;
            }
            if (op == CMD_ERASE_SECTOR && cmdLen == 3) {
                int sectorAddr = decodeAddress(cmdBuf[1], cmdBuf[2], (byte) 0, (byte) 0) & ~(SECTOR_SIZE - 1);
                if (sectorAddr >= 0 && sectorAddr + SECTOR_SIZE <= CARD_SIZE) {
                    Arrays.fill(data, sectorAddr, sectorAddr + SECTOR_SIZE, (byte) 0xFF);
                    dirty = true;
                }
                cmdLen = 0;
                return 0xFF;
            }
            if ((op == CMD_READ || op == CMD_PROGRAM_PAGE) && cmdLen == 5) {
                activeAddress = decodeAddress(cmdBuf[1], cmdBuf[2], cmdBuf[3], cmdBuf[4]);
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
                return (CARD_ID_59 >>> shift) & 0xFF;
            }
            case CMD_GET_STATUS -> {
                return status;
            }
            case CMD_READ -> {
                int out = (activeAddress >= 0 && activeAddress < CARD_SIZE) ? (data[activeAddress] & 0xFF) : 0xFF;
                activeAddress = (activeAddress + 1) % CARD_SIZE;
                return out;
            }
            case CMD_PROGRAM_PAGE -> {
                if (!readOnly && activeAddress >= 0 && activeAddress < CARD_SIZE) {
                    data[activeAddress] = (byte) inByte;
                    dirty = true;
                }
                activeAddress = (activeAddress + 1) % CARD_SIZE;
                return 0xFF;
            }
            default -> {
                return 0xFF;
            }
        }
    }

    /** Decodes GameCube Memory Card 4-byte address format per YAGCD (sector/page/byte). */
    public static int decodeAddress(byte a0, byte a1, byte a2, byte a3) {
        int sector = ((a0 & 0x7F) << 3) | ((a1 & 0xE0) >>> 5);
        int page = ((a1 & 0x1F) << 1) | ((a2 & 0x04) >>> 2);
        int off = ((a2 & 0x03) << 5) | (a3 & 0x7F);
        int addr = (sector * SECTOR_SIZE) + (page * 128) + (off & 0x7F);
        return Math.floorMod(addr, CARD_SIZE);
    }

    /** Encodes a flat byte offset into the 4-byte Memory Card address format (for tests/tools). */
    public static byte[] encodeAddress(int flatAddr) {
        int sector = (flatAddr / SECTOR_SIZE) & 0x3FF;
        int rem = flatAddr % SECTOR_SIZE;
        int page = (rem / 128) & 0x3F;
        int off = rem % 128;
        byte a0 = (byte) ((sector >>> 3) & 0x7F);
        byte a1 = (byte) (((sector & 7) << 5) | ((page >>> 1) & 0x1F));
        byte a2 = (byte) (((page & 1) << 2) | ((off >>> 5) & 0x03));
        byte a3 = (byte) (off & 0x7F);
        return new byte[]{a0, a1, a2, a3};
    }
}
