// SPDX-License-Identifier: MIT
package org.emu.nds;

import org.emu.core.StateCodec;

import java.util.Arrays;

/** Cartridge SPI backup device. A transaction ends after the last byte without chip select hold. */
final class Eeprom {
    static final int MAX_SIZE = 1 << 20;
    private byte[] data;
    private int command, address, phase, protection;
    private boolean writeEnabled, wroteData;

    Eeprom(int capacity) {
        if (!supported(capacity)) throw new IllegalArgumentException("Capacidade de save inválida para o DS.");
        data = new byte[capacity];
        Arrays.fill(data, (byte) 0xff);
    }

    static boolean supported(int capacity) {
        return switch (capacity) {
            case 512, 8192, 32768, 65536, 262144, 524288, MAX_SIZE -> true;
            default -> false;
        };
    }

    void reset() {
        phase = 0;
        writeEnabled = wroteData = false;
    }

    void endTransfer() {
        if (wroteData) writeEnabled = false;
        phase = 0;
        wroteData = false;
    }

    byte[] contents() { return data.clone(); }

    void restore(byte[] saved) {
        restore(saved, false);
    }

    void restore(byte[] saved, boolean enforceMinimumCapacity) {
        if (!supported(saved.length)) throw new IllegalArgumentException("Tamanho inválido para o save do DS.");
        if (enforceMinimumCapacity && saved.length < data.length) {
            boolean savedIsFlash = saved.length > 65536;
            boolean targetIsFlash = data.length > 65536;
            Arrays.fill(data, (byte) 0xff);
            // Incompatible EEPROM (2-byte addr) -> Flash (3-byte addr) save files from older versions
            // must start clean so NitroSDK formats the 256+ KiB Flash chip instead of failing verification.
            if (savedIsFlash == targetIsFlash) {
                System.arraycopy(saved, 0, data, 0, saved.length);
            }
            reset();
            return;
        }
        data = saved.clone();
        reset();
    }

    int transfer(int value) {
        boolean flash = data.length > 65536;
        if (phase == 0) {
            command = value;
            phase = 1;
            address = data.length == 512 ? (command & 8) << 5 : 0;
            if (command == 6) writeEnabled = true;
            if (command == 4) writeEnabled = false;
            if (flash && writeEnabled && command == 0xc7) {
                Arrays.fill(data, (byte) 255);
                wroteData = true;
            }
            return 255;
        }
        if (command == 5) return (data.length == 512 ? 0xf0 : 0) | protection | (writeEnabled ? 2 : 0);
        if (command == 1 && writeEnabled) {
            protection = value & 12;
            wroteData = true;
            return 255;
        }
        if (flash && (command == 0xab || command == 0xb9)) {
            return 255; // Release/Enter Deep Power-Down
        }
        if (flash && command == 0x9f) {
            return switch (phase++) {
                case 1 -> 0x20;
                case 2 -> 0x40;
                case 3 -> Integer.numberOfTrailingZeros(data.length);
                default -> 255;
            };
        }
        int addressBytes = flash ? 3 : data.length == 512 ? 1 : 2;
        if (phase <= addressBytes) {
            address = ((addressBytes == 1 ? address : address << 8) | value) & (data.length - 1);
            if (phase++ == addressBytes && flash && writeEnabled
                    && (command == 0xd8 || command == 0x20 || command == 0xdb)) {
                int size = command == 0xd8 ? 65536 : command == 0x20 ? 4096 : 256;
                int base = address & -size;
                Arrays.fill(data, base, base + size, (byte) 255);
                wroteData = true;
            }
            return 255;
        }
        if (command == 3 || command == 11) {
            if (flash && command == 11 && phase++ == 4) return 255;
            int result = data[address] & 255;
            address = (address + 1) & (data.length - 1);
            return result;
        }
        if (writeEnabled && (command == 2 || command == 10)) {
            int page = flash ? 256 : data.length == 512 ? 16 : data.length == 8192 ? 32 : 128;
            int protectedSize = switch (protection) {
                case 4 -> data.length / 4;
                case 8 -> data.length / 2;
                case 12 -> data.length;
                default -> 0;
            };
            if (address < data.length - protectedSize) {
                if (flash && command == 10) {
                    // Page Write (0x0A) on ST M45PE/Sanyo Flash erases+programs the written bytes
                    // without destroying unwritten bytes elsewhere in the 256-byte page.
                    data[address] = (byte) value;
                } else {
                    data[address] = (byte) (flash ? data[address] & value : value);
                }
            }
            address = (address & -page) | ((address + 1) & (page - 1));
            wroteData = true;
        }
        return 255;
    }

    void saveState(StateCodec.Writer out) {
        out.writeSparseBytes(data);
        out.writeInt(command);
        out.writeInt(address);
        out.writeInt(phase);
        out.writeInt(protection);
        out.writeBoolean(writeEnabled);
        out.writeBoolean(wroteData);
    }

    void loadState(StateCodec.Reader in) {
        byte[] loaded = in.readSparseBytesSized(MAX_SIZE);
        if (!supported(loaded.length)) {
            throw new IllegalArgumentException("Tamanho de EEPROM/Flash DS inválido no estado salvo.");
        }
        data = loaded;
        command = in.readInt();
        address = in.readInt();
        phase = in.readInt();
        protection = in.readInt();
        writeEnabled = in.readBoolean();
        wroteData = in.readBoolean();
    }
}
