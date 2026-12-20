package org.example.touemu.nds;

import org.example.touemu.core.StateCodec;

import java.util.Arrays;

/** Minimal local MAC transport between two DS instances in one process. */
final class DsWireless {
    private static final int RAM_BASE = 0x04804000;
    private static final int RAM_SIZE = 8192;
    private static final int HEADER_SIZE = 12;
    private static final int[] TX_SLOTS = {0xa0, 0xa4, 0xa8};
    private static final int[] REQUEST_BITS = {1, 4, 8};

    private final byte[] ram = new byte[RAM_SIZE];
    private final byte[] registers = new byte[0x1000];
    private final Runnable interrupt;
    private DsWireless peer;

    DsWireless(Runnable interrupt) {
        this.interrupt = interrupt;
    }

    void reset() {
        Arrays.fill(ram, (byte) 0);
        Arrays.fill(registers, (byte) 0);
        set(0, 0x1440);
        set(0x50, 0x4000);
        set(0x52, 0x4800);
    }

    void link(DsWireless other) {
        if (this == other) throw new IllegalArgumentException("São necessários dois consoles DS.");
        unlink();
        other.unlink();
        peer = other;
        other.peer = this;
    }

    void unlink() {
        if (peer != null) {
            peer.peer = null;
            peer = null;
        }
    }

    static boolean contains(int address, int size) {
        return address >= RAM_BASE && address <= RAM_BASE + RAM_SIZE - size
                || address >= 0x04800000 && address <= 0x04801000 - size
                || address >= 0x04808000 && address <= 0x04809000 - size;
    }

    int read(int address, int size) {
        if (address >= RAM_BASE && address < RAM_BASE + RAM_SIZE) return get(ram, address - RAM_BASE, size);
        return get(registers, address & 0xfff, size);
    }

    void write(int address, int size, int value) {
        if (address >= RAM_BASE && address < RAM_BASE + RAM_SIZE) {
            put(ram, address - RAM_BASE, size, value);
            return;
        }
        int offset = address & 0xfff;
        if (size == 4) {
            writeRegister(offset, value & 0xffff);
            writeRegister(offset + 2, value >>> 16);
        } else if (size == 2) {
            writeRegister(offset, value & 0xffff);
        }
    }

    private void writeRegister(int offset, int value) {
        switch (offset) {
            case 0, 0x54, 0xb0, 0xb6 -> { }
            case 0x10 -> set(0x10, reg(0x10) & ~value);
            case 0x12 -> {
                set(offset, value);
                signalIfEnabled();
            }
            case 0x30 -> {
                set(offset, value & ~1);
                if ((value & 1) != 0) set(0x54, reg(0x56) & 0x0fff);
            }
            case 0xac -> set(0xb0, reg(0xb0) & ~value);
            case 0xae -> set(0xb0, reg(0xb0) | (value & 15));
            default -> set(offset, value);
        }
        if (offset == 0xae || offset == 0xa0 || offset == 0xa4 || offset == 0xa8) transmit();
    }

    private void transmit() {
        for (int slot = TX_SLOTS.length - 1; slot >= 0; slot--) {
            int register = TX_SLOTS[slot];
            int location = reg(register);
            if ((location & 0x8000) == 0 || (reg(0xb0) & REQUEST_BITS[slot]) == 0) continue;
            set(register, location & 0x7fff);
            int address = (location & 0x0fff) * 2;
            if (address > RAM_SIZE - HEADER_SIZE) {
                raise(2);
                continue;
            }
            int length = (get(ram, address + 10, 2) & 0x3fff) - 4;
            int payload = address + HEADER_SIZE;
            boolean accepted = peer != null && length >= 24 && length <= RAM_SIZE - payload
                    && (ram[payload + 1] & 0x40) == 0
                    && peer.receive(ram, payload, length, ram[address + 8] & 255);
            put(ram, address, 2, accepted ? 1 : 3);
            set(0xb8, accepted ? 1 : 3);
            raise(2);
        }
    }

    private boolean receive(byte[] source, int payload, int length, int rate) {
        if ((reg(0x30) & 0x8000) == 0) return false;
        int start = (reg(0x50) & ~1) - 0x4000;
        int end = (reg(0x52) & ~1) - 0x4000;
        if (start < 0 || end > RAM_SIZE || end <= start) return false;
        int write = (reg(0x54) & 0xfff) * 2;
        int read = (reg(0x5a) & 0xfff) * 2;
        if (write < start || write >= end) write = start;
        if (read < start || read >= end) read = start;
        int available = read > write ? read - write : end - write + read - start;
        int total = (HEADER_SIZE + length + 3) & ~3;
        if (total >= available) return false;
        byte[] packet = new byte[total];
        boolean data = (source[payload] & 12) == 8;
        put(packet, 0, 2, data ? 0x18 : 0x10);
        put(packet, 2, 2, 0x40);
        put(packet, 6, 2, rate);
        put(packet, 8, 2, length);
        put(packet, 10, 2, 0x8080);
        System.arraycopy(source, payload, packet, HEADER_SIZE, length);
        int first = Math.min(total, end - write);
        System.arraycopy(packet, 0, ram, write, first);
        System.arraycopy(packet, first, ram, start, total - first);
        set(0x54, (start + (write - start + total) % (end - start)) / 2);
        raise(1);
        return true;
    }

    private void raise(int flags) {
        set(0x10, reg(0x10) | flags);
        signalIfEnabled();
    }

    private void signalIfEnabled() {
        if ((reg(0x10) & reg(0x12)) != 0) interrupt.run();
    }

    private int reg(int offset) { return get(registers, offset, 2); }
    private void set(int offset, int value) { put(registers, offset, 2, value); }

    private static int get(byte[] storage, int offset, int size) {
        int value = 0;
        for (int i = 0; i < size; i++) value |= (storage[offset + i] & 255) << (i * 8);
        return value;
    }

    private static void put(byte[] storage, int offset, int size, int value) {
        for (int i = 0; i < size; i++) storage[offset + i] = (byte) (value >>> (i * 8));
    }

    void saveState(StateCodec.Writer out) {
        out.writeSparseBytes(ram);
        out.writeSparseBytes(registers);
    }

    void loadState(StateCodec.Reader in) {
        in.readSparseBytes(ram);
        in.readSparseBytes(registers);
    }
}
