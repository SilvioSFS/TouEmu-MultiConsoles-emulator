// SPDX-License-Identifier: MIT
package org.emu.nds;

import org.emu.core.StateCodec;

import java.time.LocalDateTime;
import java.util.Arrays;

/** ARM7 system SPI and the separate serial clock pins. Never writes to the user's firmware. */
final class DsSerial {
    private final byte[] firmware;
    private final int[] power = new int[8];
    private volatile int contact = -1;
    private final int[] adcX = new int[256], adcY = new int[192];
    private int device, phase, command, address, sample, response;
    private int pins, bit, shift, rtcCommand, status1, status2;
    private long date;

    DsSerial(byte[] firmware) { this.firmware = firmware; }

    void reset() {
        Arrays.fill(power, 0);
        power[0] = 0x0d;
        power[4] = 3;
        phase = response = sample = pins = bit = shift = status2 = 0;
        status1 = 2;
    }

    void calibrate(byte[] settings, int offset) {
        calibrateAxis(adcX, settings, offset, 0);
        calibrateAxis(adcY, settings, offset, 1);
    }

    private static void calibrateAxis(int[] axis, byte[] settings, int offset, int coord) {
        int first = DsMemory.get(settings, offset + coord * 2, 2);
        int second = DsMemory.get(settings, offset + 6 + coord * 2, 2);
        int from = settings[offset + 4 + coord] & 255;
        int to = settings[offset + 10 + coord] & 255;
        for (int i = 0; i < axis.length; i++) {
            int raw = first + (i - from) * (second - first) / (to - from);
            axis[i] = Math.max(0, Math.min(4095, raw));
        }
    }

    void touch(int x, int y, boolean pressed) {
        contact = pressed ? (Math.max(0, Math.min(255, x)) << 8) | Math.max(0, Math.min(191, y)) : -1;
    }

    boolean pressed() { return contact != -1; }
    int response() { return response; }

    void select(int control) {
        int next = control >>> 8 & 3;
        if ((control & 0x8000) == 0 || next != device) phase = 0;
        device = next;
    }

    void transfer(int control, int data) {
        if ((control & 0x8000) == 0) return;
        if (phase == 0) {
            command = data;
            address = 0;
        }
        response = switch (device) {
            case 0 -> power(data);
            case 1 -> flash(data);
            case 2 -> digitize(data);
            default -> 0;
        };
        phase = (control & 0x800) == 0 ? 0 : phase + 1;
    }

    private int power(int data) {
        if (phase == 0) return 0;
        int register = command & 7;
        if ((command & 128) == 0 && register != 1) power[register] = data;
        return power[register];
    }

    private int flash(int data) {
        // With no image, report an unconfigured device and no optional radio data.
        if (firmware == null) return 0;
        if (phase == 0 || command == 5) return 0;
        if (command == 0x9f) return switch (phase) {
            case 1 -> 0x20;
            case 2 -> 0x40;
            case 3 -> Integer.numberOfTrailingZeros(firmware.length);
            default -> 255;
        };
        if (command != 3 && command != 11) return 255;
        if (phase <= 3) {
            address = address << 8 | data;
            return 0;
        }
        if (command == 11 && phase == 4) return 0;
        return firmware[address++ & (firmware.length - 1)] & 255;
    }

    private int digitize(int data) {
        int previous = phase == 1 ? sample >>> 5 : phase == 2 ? (sample << 3) & 255 : 0;
        if ((data & 128) != 0) {
            int point = contact;
            sample = switch (data >>> 4 & 7) {
                case 1 -> point < 0 ? 4095 : adcY[point & 255];
                case 3 -> point < 0 ? 0 : 600;
                case 4 -> point < 0 ? 4095 : 1100;
                case 5 -> point < 0 ? 0 : adcX[point >>> 8];
                case 6 -> 0x800; // AUX / Microphone centered silence
                default -> 0;
            };
            phase = 0;
        }
        return previous;
    }

    int clockPins() { return pins; }

    void clockPins(int value) {
        int old = pins;
        pins = (value & 16) == 0 ? (value & ~1) | (old & 1) : value;
        if ((value & 4) == 0 || (old & 4) == 0) {
            bit = shift = 0;
            return;
        }
        if ((old & 2) == 0 || (value & 2) != 0) return;
        if (bit < 8) {
            shift |= (value & 1) << bit++;
            if (bit == 8) {
                rtcCommand = (shift & 15) == 6 ? Integer.reverse(shift) >>> 24 : shift;
                shift = 0;
                if ((rtcCommand & 1) != 0) date = rtcValue(rtcCommand >>> 1 & 7);
            }
        } else if ((rtcCommand & 1) != 0) {
            pins = (pins & ~1) | (int) (date & 1);
            date >>>= 1;
        } else if (bit < 16) {
            shift |= (value & 1) << (bit++ - 8);
            if (bit == 16 && rtcCommand == 0x60) {
                if ((shift & 1) != 0) {
                    status1 = 2;
                    status2 = 0;
                } else {
                    status1 = shift & 14;
                }
            }
            if (bit == 16 && rtcCommand == 0x62) status2 = shift;
        }
    }

    private long rtcValue(int register) {
        if (register == 0) return status1;
        if (register == 1) return status2;
        if (register != 2 && register != 3) return 0;
        LocalDateTime now = LocalDateTime.now();
        int hour = now.getHour();
        long time = bcd((status1 & 2) != 0 ? hour : hour % 12) | (hour >= 12 ? 64 : 0)
                | bcd(now.getMinute()) << 8 | bcd(now.getSecond()) << 16;
        if (register == 3) return time;
        return bcd(now.getYear() % 100) | bcd(now.getMonthValue()) << 8 | bcd(now.getDayOfMonth()) << 16
                | (now.getDayOfWeek().getValue() % 7) << 24 | time << 32;
    }

    private static int bcd(int number) { return number / 10 * 16 + number % 10; }

    void saveState(StateCodec.Writer out) {
        out.writeInts(power);
        out.writeInt(device);
        out.writeInt(phase);
        out.writeInt(command);
        out.writeInt(address);
        out.writeInt(sample);
        out.writeInt(response);
        out.writeInt(pins);
        out.writeInt(bit);
        out.writeInt(shift);
        out.writeInt(rtcCommand);
        out.writeInt(status1);
        out.writeInt(status2);
        out.writeLong(date);
    }

    void loadState(StateCodec.Reader in) {
        in.readInts(power);
        device = in.readInt();
        phase = in.readInt();
        command = in.readInt();
        address = in.readInt();
        sample = in.readInt();
        response = in.readInt();
        pins = in.readInt();
        bit = in.readInt();
        shift = in.readInt();
        rtcCommand = in.readInt();
        status1 = in.readInt();
        status2 = in.readInt();
        date = in.readLong();
    }
}
