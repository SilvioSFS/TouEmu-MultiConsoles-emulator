package org.example.touemu.nds;

import java.util.Arrays;

/** 4-Kbit cartridge EEPROM with a one-byte address and a command-selected bank. */
final class Eeprom {
    static final int SIZE = 512;
    private final byte[] data = new byte[SIZE];
    private int command, address, phase;
    private boolean writeEnabled, wroteData;

    Eeprom() {
        Arrays.fill(data, (byte) 0xff);
    }

    void reset() {
        phase = 0;
        writeEnabled = false;
        wroteData = false;
    }

    void endTransfer() {
        if (wroteData) writeEnabled = false;
        phase = 0;
        wroteData = false;
    }

    byte[] contents() { return data.clone(); }

    void restore(byte[] saved) {
        if (saved.length != SIZE) throw new IllegalArgumentException("Tamanho inválido para EEPROM do DS.");
        System.arraycopy(saved, 0, data, 0, SIZE);
        reset();
    }

    int transfer(int value) {
        if (phase == 0) {
            command = value;
            phase = 1;
            if (command == 6) writeEnabled = true;
            if (command == 4) writeEnabled = false;
            return 0xff;
        }
        if (command == 5) return writeEnabled ? 0xf2 : 0xf0;
        if (command == 4 || command == 6) return 0xff;
        if (command != 2 && command != 3 && command != 10 && command != 11) {
            throw new UnsupportedOperationException(String.format("Comando EEPROM DS ainda indisponível: %02x", command));
        }
        if (phase == 1) {
            address = ((command & 8) << 5) | value;
            phase = 2;
            return 0xff;
        }
        if ((command & 1) != 0) {
            int result = data[address] & 0xff;
            address = (address + 1) & 0x1ff;
            return result;
        }
        if (writeEnabled) {
            data[address] = (byte) value;
            address = (address & ~15) | ((address + 1) & 15);
            wroteData = true;
        }
        return 0xff;
    }
}
