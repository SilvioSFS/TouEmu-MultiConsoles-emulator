// SPDX-License-Identifier: MIT
package org.emu.n64;

import org.emu.core.StateCodec;

import java.util.Arrays;

/** Cartridge storage on Joybus (EEPROM) or PI (SRAM and word-addressed MX29L1100). */
final class CartridgeSave {
    private static final int PAGE = 128, SECTOR = 128 * PAGE;
    private static final long SILICON_ID = 0x11118001_00c2001eL;
    private enum Mode { READ, ID, STATUS, BUFFER }

    private Mode mode;
    private int eraseStart;
    private final byte[] buffer = new byte[PAGE];
    private byte[] data;

    CartridgeSave(int capacity) {
        data = new byte[capacity];
        if (flash()) Arrays.fill(data, (byte) 0xff);
        reset();
    }

    void reset() {
        mode = Mode.READ;
        eraseStart = -1;
        Arrays.fill(buffer, (byte) 0xff);
    }

    int size() { return data.length; }
    boolean sram() { return size() == 32768; }
    boolean flash() { return size() == 131072; }

    void copyTo(byte[] target) { System.arraycopy(data, 0, target, 0, size()); }

    void restore(byte[] source, int capacity) {
        data = Arrays.copyOf(source, capacity);
        reset();
    }

    boolean joybus(byte[] ram, int cmd, int tx, int reply, int rx) {
        if (size() != 512 && size() != 2048) return false;
        int op = ram[cmd] & 255;
        if (op == 0 || op == 255) {
            if (tx != 1 || rx != 3) return false;
            ram[reply] = 0;
            ram[reply + 1] = (byte) (size() == 512 ? 0x80 : 0xc0);
            ram[reply + 2] = 0;
            return true;
        }
        if (tx < 2) return false;
        int address = (ram[cmd + 1] & 255) * 8;
        if (address >= size()) return false;
        if (op == 4 && tx == 2 && rx == 8) {
            System.arraycopy(data, address, ram, reply, 8);
        } else if (op == 5 && tx == 10 && rx == 1) {
            System.arraycopy(ram, cmd + 2, data, address, 8);
            ram[reply] = 0;
        } else return false;
        return true;
    }

    // Erase and program complete synchronously. Status reports ready, erase OK and program OK.
    void command(int command) {
        int page = (command & 1023) * PAGE;
        switch (command >>> 24) {
            case 0x3c -> eraseStart = -2;
            case 0x4b -> eraseStart = page & -SECTOR;
            case 0x78 -> {
                if (eraseStart == -2) Arrays.fill(data, (byte) 0xff);
                else if (eraseStart >= 0) Arrays.fill(data, eraseStart, eraseStart + SECTOR, (byte) 0xff);
                eraseStart = -1;
                mode = Mode.STATUS;
            }
            case 0xb4 -> mode = Mode.BUFFER;
            case 0xa5 -> {
                if (mode != Mode.BUFFER) return;
                for (int i = 0; i < PAGE; i++) data[page + i] &= buffer[i];
                Arrays.fill(buffer, (byte) 0xff);
                mode = Mode.STATUS;
            }
            case 0xd2 -> mode = Mode.STATUS;
            case 0xe1 -> mode = Mode.ID;
            case 0xf0 -> mode = Mode.READ;
            default -> { }
        }
    }

    int read(int offset, int index) {
        if (sram()) return data[(offset + index) & 32767] & 255;
        if (!flash()) return 0xff;
        return switch (mode) {
            case ID -> (int) (SILICON_ID >>> (56 - (index & 7) * 8)) & 255;
            case STATUS -> (index & 1) == 0 ? 0 : 0x8c;
            case BUFFER -> buffer[(offset + index) & 127] & 255;
            case READ -> {
                int start = offset * 2;
                yield data[(start & 0x18000) | ((start + index) & 0x7fff)] & 255;
            }
        };
    }

    void write(int offset, int value) {
        if (sram()) data[offset & 32767] = (byte) value;
        else if (flash() && mode == Mode.BUFFER && offset < PAGE) buffer[offset] = (byte) value;
    }

    void saveState(StateCodec.Writer out) {
        out.writeInt(mode.ordinal());
        out.writeInt(eraseStart);
        out.writeBytes(buffer);
        out.writeSparseBytes(data);
    }

    void loadState(StateCodec.Reader in) {
        int ordinal = in.readInt();
        Mode[] values = Mode.values();
        if (ordinal < 0 || ordinal >= values.length) {
            throw new IllegalArgumentException("Modo de save N64 inválido no estado salvo.");
        }
        mode = values[ordinal];
        eraseStart = in.readInt();
        in.readBytes(buffer);
        byte[] loaded = in.readSparseBytesSized(131072);
        if (loaded.length != 512 && loaded.length != 2048 && loaded.length != 32768 && loaded.length != 131072) {
            throw new IllegalArgumentException("Tamanho de save N64 inválido no estado salvo.");
        }
        data = loaded;
    }
}
