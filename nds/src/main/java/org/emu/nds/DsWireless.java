// SPDX-License-Identifier: MIT
package org.emu.nds;

import org.emu.core.StateCodec;

import java.util.Arrays;

/**
 * Local in-process Nintendo DS Wi-Fi MAC transport between two {@link NdsConsole} instances.
 * <p>
 * Based on public GBATEK DS Wi-Fi register documentation (clean-room implementation): supports
 * standard TX slots ({@code W_TXBUF_LOC1..3}), local multiplayer parent/child frames
 * ({@code W_TXBUF_CMD} + automatic {@code W_TXBUF_REPLY1}), periodic/on-demand beacons
 * ({@code W_TXBUF_BEACON}), distinct per-console MAC addresses ({@code W_MACADDR}), power state
 * transitions ({@code W_POWERFORCE}/{@code W_POWERSTATE}/{@code W_RF_STATUS}), and the 64-bit
 * microsecond timer ({@code W_US_COUNT}/{@code W_US_COMPARE} IRQ bit 14).
 */
final class DsWireless {
    private static final int RAM_BASE = 0x04804000;
    private static final int RAM_SIZE = 8192;
    private static final int HEADER_SIZE = 12;
    private static final int[] TX_SLOTS = {0xa0, 0xa4, 0xa8};
    private static final int[] REQUEST_BITS = {1, 4, 8};

    private static final int REG_W_ID = 0x000;
    private static final int REG_W_IF = 0x010;
    private static final int REG_W_IE = 0x012;
    private static final int REG_W_MACADDR0 = 0x018;
    private static final int REG_W_MACADDR1 = 0x01a;
    private static final int REG_W_MACADDR2 = 0x01c;
    private static final int REG_W_RXCNT = 0x030;
    private static final int REG_W_POWERSTATE = 0x03c;
    private static final int REG_W_POWERFORCE = 0x040;
    private static final int REG_W_RXBUF_BEGIN = 0x050;
    private static final int REG_W_RXBUF_END = 0x052;
    private static final int REG_W_RXBUF_WRCSR = 0x054;
    private static final int REG_W_RXBUF_WR_ADDR = 0x056;
    private static final int REG_W_RXBUF_READCSR = 0x05a;
    private static final int REG_W_TXBUF_BEACON = 0x080;
    private static final int REG_W_BEACONINT = 0x08c;
    private static final int REG_W_TXBUF_CMD = 0x090;
    private static final int REG_W_TXBUF_REPLY1 = 0x094;
    private static final int REG_W_TXBUF_REPLY2 = 0x098;
    private static final int REG_W_TXREQ_RESET = 0x0ac;
    private static final int REG_W_TXREQ_SET = 0x0ae;
    private static final int REG_W_TXREQ_READ = 0x0b0;
    private static final int REG_W_TXBUSY = 0x0b6;
    private static final int REG_W_TXSTAT = 0x0b8;
    private static final int REG_W_US_COUNTCNT = 0x0e8;
    private static final int REG_W_US_COMPARECNT = 0x0ea;
    private static final int REG_W_US_COMPARE0 = 0x0f0;
    private static final int REG_W_US_COUNT0 = 0x0f8;
    private static final int REG_W_BEACONCOUNT1 = 0x110;
    private static final int REG_W_RF_STATUS = 0x214;

    private static final int IRQ_RX_COMPLETE = 1 << 0;
    private static final int IRQ_TX_COMPLETE = 1 << 1;
    private static final int IRQ_POST_BEACON = 1 << 12;
    private static final int IRQ_TIME_BEACON = 1 << 14;

    private final byte[] ram = new byte[RAM_SIZE];
    private final byte[] registers = new byte[0x1000];
    private final Runnable interrupt;
    private DsWireless peer;
    private long txPackets;
    private long rxPackets;
    private int beaconAccumMicros;

    DsWireless(Runnable interrupt) {
        this.interrupt = interrupt;
    }

    void reset() {
        Arrays.fill(ram, (byte) 0);
        Arrays.fill(registers, (byte) 0);
        set(REG_W_ID, 0x1440);
        set(REG_W_RXBUF_BEGIN, 0x4000);
        set(REG_W_RXBUF_END, 0x4800);
        set(REG_W_POWERSTATE, 0x0200);
        set(REG_W_RF_STATUS, 0x0000);
        set(REG_W_BEACONINT, 100);
        txPackets = 0;
        rxPackets = 0;
        beaconAccumMicros = 0;
        if (peer != null) {
            assignDefaultMacIfEmpty(1);
            peer.assignDefaultMacIfEmpty(2);
        }
    }

    void link(DsWireless other) {
        if (this == other) throw new IllegalArgumentException("São necessários dois consoles DS.");
        unlink();
        other.unlink();
        peer = other;
        other.peer = this;
        assignDefaultMacIfEmpty(1);
        other.assignDefaultMacIfEmpty(2);
    }

    void unlink() {
        if (peer != null) {
            peer.peer = null;
            peer = null;
        }
    }

    boolean isLinked() {
        return peer != null;
    }

    long txPackets() {
        return txPackets;
    }

    long rxPackets() {
        return rxPackets;
    }

    String macAddressString() {
        int m0 = reg(REG_W_MACADDR0);
        int m1 = reg(REG_W_MACADDR1);
        int m2 = reg(REG_W_MACADDR2);
        return String.format("%02X:%02X:%02X:%02X:%02X:%02X",
                m0 & 0xFF, (m0 >>> 8) & 0xFF,
                m1 & 0xFF, (m1 >>> 8) & 0xFF,
                m2 & 0xFF, (m2 >>> 8) & 0xFF);
    }

    private void assignDefaultMacIfEmpty(int nodeId) {
        if (reg(REG_W_MACADDR0) == 0 && reg(REG_W_MACADDR1) == 0 && reg(REG_W_MACADDR2) == 0) {
            // Nintendo DS OUI prefix 00:09:BF with distinct low byte per local instance
            set(REG_W_MACADDR0, 0x0900);
            set(REG_W_MACADDR1, 0x00BF);
            set(REG_W_MACADDR2, (nodeId & 0xFF) << 8);
        }
    }

    static boolean contains(int address, int size) {
        return address >= RAM_BASE && address <= RAM_BASE + RAM_SIZE - size
                || address >= 0x04800000 && address <= 0x04801000 - size
                || address >= 0x04808000 && address <= 0x04809000 - size;
    }

    /** Fast scanline-granularity tick (zero cost when Wi-Fi timers and beacon TX are idle). */
    void tickMicros(int micros) {
        boolean countEnabled = (reg(REG_W_US_COUNTCNT) & 1) != 0;
        boolean beaconArmed = peer != null && (reg(REG_W_TXBUF_BEACON) & 0x8000) != 0;
        if (!countEnabled && !beaconArmed) return;

        if (countEnabled) {
            long cur = readU64(REG_W_US_COUNT0);
            long next = cur + micros;
            writeU64(REG_W_US_COUNT0, next);
            if ((reg(REG_W_US_COMPARECNT) & 1) != 0) {
                long target = readU64(REG_W_US_COMPARE0);
                if (Long.compareUnsigned(cur, target) < 0 && Long.compareUnsigned(next, target) >= 0) {
                    raise(IRQ_TIME_BEACON);
                }
            }
        }
        if (beaconArmed) {
            int intervalTu = Math.max(1, reg(REG_W_BEACONINT) & 0x3FF);
            int intervalMicros = intervalTu * 1024;
            beaconAccumMicros += micros;
            if (beaconAccumMicros >= intervalMicros) {
                beaconAccumMicros -= intervalMicros;
                transmitBeacon();
            }
            int remainingTu = Math.max(0, (intervalMicros - beaconAccumMicros) / 1024);
            set(REG_W_BEACONCOUNT1, remainingTu & 0xFFFF);
        }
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
            case REG_W_ID, REG_W_RXBUF_WRCSR, REG_W_TXREQ_READ, REG_W_TXBUSY -> { }
            case REG_W_IF -> set(REG_W_IF, reg(REG_W_IF) & ~value);
            case REG_W_IE -> {
                set(offset, value);
                signalIfEnabled();
            }
            case REG_W_RXCNT -> {
                set(offset, value & ~1);
                if ((value & 1) != 0) set(REG_W_RXBUF_WRCSR, reg(REG_W_RXBUF_WR_ADDR) & 0x0fff);
            }
            case REG_W_POWERFORCE -> {
                set(offset, value);
                if ((value & 0x8000) != 0) {
                    boolean off = (value & 1) != 0;
                    set(REG_W_POWERSTATE, off ? 0x0200 : 0x0000);
                    set(REG_W_RF_STATUS, off ? 0x0000 : 0x0003);
                }
            }
            case REG_W_US_COMPARECNT -> {
                set(offset, value & 1);
                if ((value & 2) != 0) {
                    raise(IRQ_TIME_BEACON);
                }
            }
            case REG_W_TXREQ_RESET -> set(REG_W_TXREQ_READ, reg(REG_W_TXREQ_READ) & ~value);
            case REG_W_TXREQ_SET -> set(REG_W_TXREQ_READ, reg(REG_W_TXREQ_READ) | (value & 0x1F));
            default -> set(offset, value);
        }
        if (offset == REG_W_TXREQ_SET
                || offset == REG_W_TXBUF_CMD
                || offset == REG_W_TXBUF_BEACON
                || offset == 0xa0 || offset == 0xa4 || offset == 0xa8) {
            transmit();
        }
    }

    private void transmit() {
        // 1) Local multiplayer CMD slot (W_TXBUF_CMD = 0x090, TXREQ bit 1 = 0x02)
        int cmdLoc = reg(REG_W_TXBUF_CMD);
        if ((cmdLoc & 0x8000) != 0 && (reg(REG_W_TXREQ_READ) & 0x02) != 0) {
            set(REG_W_TXBUF_CMD, cmdLoc & 0x7fff);
            boolean accepted = sendSlot(cmdLoc, 0x1C);
            if (accepted && peer != null) {
                peer.sendAutoReplyTo(this);
            }
            raise(IRQ_TX_COMPLETE | IRQ_POST_BEACON);
        }

        // 2) On-demand Beacon transmission when TXREQ bit 4 (0x10) is explicitly requested
        int beaconLoc = reg(REG_W_TXBUF_BEACON);
        if ((beaconLoc & 0x8000) != 0 && (reg(REG_W_TXREQ_READ) & 0x10) != 0) {
            set(REG_W_TXREQ_READ, reg(REG_W_TXREQ_READ) & ~0x10);
            transmitBeacon();
        }

        // 3) Standard TX slots LOC3, LOC2, LOC1 (0xA8, 0xA4, 0xA0)
        for (int slot = TX_SLOTS.length - 1; slot >= 0; slot--) {
            int register = TX_SLOTS[slot];
            int location = reg(register);
            if ((location & 0x8000) == 0 || (reg(REG_W_TXREQ_READ) & REQUEST_BITS[slot]) == 0) continue;
            set(register, location & 0x7fff);
            sendSlot(location, -1);
            raise(IRQ_TX_COMPLETE);
        }
    }

    private void transmitBeacon() {
        int location = reg(REG_W_TXBUF_BEACON);
        if ((location & 0x8000) == 0) return;
        sendSlot(location, 0x11);
        raise(IRQ_TIME_BEACON);
    }

    private void sendAutoReplyTo(DsWireless host) {
        int replyReg = (reg(REG_W_TXBUF_REPLY1) & 0x8000) != 0 ? REG_W_TXBUF_REPLY1
                : (reg(REG_W_TXBUF_REPLY2) & 0x8000) != 0 ? REG_W_TXBUF_REPLY2 : -1;
        if (replyReg < 0) return;
        int location = reg(replyReg);
        set(replyReg, location & 0x7fff);
        int address = (location & 0x0fff) * 2;
        if (address > RAM_SIZE - HEADER_SIZE) return;
        int length = (get(ram, address + 10, 2) & 0x3fff) - 4;
        int payload = address + HEADER_SIZE;
        boolean accepted = length >= 24 && length <= RAM_SIZE - payload
                && (ram[payload + 1] & 0x40) == 0
                && host.receive(ram, payload, length, ram[address + 8] & 255, 0x1E);
        if (accepted) {
            txPackets++;
        }
        put(ram, address, 2, accepted ? 1 : 3);
        set(REG_W_TXSTAT, accepted ? 1 : 3);
        raise(IRQ_TX_COMPLETE);
    }

    private boolean sendSlot(int location, int forcedRxType) {
        int address = (location & 0x0fff) * 2;
        if (address > RAM_SIZE - HEADER_SIZE) {
            return false;
        }
        int length = (get(ram, address + 10, 2) & 0x3fff) - 4;
        int payload = address + HEADER_SIZE;
        boolean accepted = peer != null && length >= 24 && length <= RAM_SIZE - payload
                && (ram[payload + 1] & 0x40) == 0
                && peer.receive(ram, payload, length, ram[address + 8] & 255, forcedRxType);
        if (accepted) {
            txPackets++;
        }
        put(ram, address, 2, accepted ? 1 : 3);
        set(REG_W_TXSTAT, accepted ? 1 : 3);
        return accepted;
    }

    private boolean receive(byte[] source, int payload, int length, int rate, int forcedRxType) {
        if ((reg(REG_W_RXCNT) & 0x8000) == 0) return false;
        int start = (reg(REG_W_RXBUF_BEGIN) & ~1) - 0x4000;
        int end = (reg(REG_W_RXBUF_END) & ~1) - 0x4000;
        if (start < 0 || end > RAM_SIZE || end <= start) return false;
        int write = (reg(REG_W_RXBUF_WRCSR) & 0xfff) * 2;
        int read = (reg(REG_W_RXBUF_READCSR) & 0xfff) * 2;
        if (write < start || write >= end) write = start;
        if (read < start || read >= end) read = start;
        int available = read > write ? read - write : end - write + read - start;
        int total = (HEADER_SIZE + length + 3) & ~3;
        if (total >= available) return false;
        byte[] packet = new byte[total];
        int rxType = forcedRxType >= 0 ? forcedRxType : ((source[payload] & 12) == 8 ? 0x18 : 0x10);
        put(packet, 0, 2, rxType);
        put(packet, 2, 2, 0x40);
        put(packet, 6, 2, rate);
        put(packet, 8, 2, length);
        put(packet, 10, 2, 0x8080);
        System.arraycopy(source, payload, packet, HEADER_SIZE, length);
        int first = Math.min(total, end - write);
        System.arraycopy(packet, 0, ram, write, first);
        System.arraycopy(packet, first, ram, start, total - first);
        set(REG_W_RXBUF_WRCSR, (start + (write - start + total) % (end - start)) / 2);
        rxPackets++;
        raise(IRQ_RX_COMPLETE);
        return true;
    }

    private void raise(int flags) {
        set(REG_W_IF, reg(REG_W_IF) | flags);
        signalIfEnabled();
    }

    private void signalIfEnabled() {
        if ((reg(REG_W_IF) & reg(REG_W_IE)) != 0) interrupt.run();
    }

    private long readU64(int base) {
        return (reg(base) & 0xFFFFL)
                | ((reg(base + 2) & 0xFFFFL) << 16)
                | ((reg(base + 4) & 0xFFFFL) << 32)
                | ((reg(base + 6) & 0xFFFFL) << 48);
    }

    private void writeU64(int base, long value) {
        set(base, (int) (value & 0xFFFFL));
        set(base + 2, (int) ((value >>> 16) & 0xFFFFL));
        set(base + 4, (int) ((value >>> 32) & 0xFFFFL));
        set(base + 6, (int) ((value >>> 48) & 0xFFFFL));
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
