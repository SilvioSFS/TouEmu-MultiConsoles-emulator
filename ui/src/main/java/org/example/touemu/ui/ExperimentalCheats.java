package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.Memory;

import java.util.regex.Pattern;

record ExperimentalCheats(int address, int width, int value, boolean littleEndian) {
    private static final Pattern PAIR = Pattern.compile("([0-9a-fA-F]{8})[ \\t]+([0-9a-fA-F]{4}|[0-9a-fA-F]{8})");

    static ExperimentalCheats parse(ConsoleType console, String text) {
        var pair = PAIR.matcher(text);
        if (!pair.matches()) throw invalid(text);
        int command = Integer.parseUnsignedInt(pair.group(1), 16);
        int value = Integer.parseUnsignedInt(pair.group(2), 16);
        if (console == ConsoleType.NDS && pair.group(2).length() == 8) {
            int width = switch (command >>> 28) {
                case 0 -> 4;
                case 1 -> 2;
                case 2 -> 1;
                default -> throw invalid(text);
            };
            int address = command & 0x0fffffff;
            if (address >= 0x02000000 && address <= 0x02400000 - width && (address & (width - 1)) == 0) {
                return new ExperimentalCheats(address, width, value, true);
            }
        } else if (console == ConsoleType.N64 && pair.group(2).length() == 4) {
            int width = switch (command >>> 24) {
                case 0x80, 0xa0 -> 1;
                case 0x81, 0xa1 -> 2;
                default -> throw invalid(text);
            };
            int offset = command & 0x00ffffff;
            if (offset <= 0x00400000 - width && (offset & (width - 1)) == 0) {
                return new ExperimentalCheats(0x80000000 | offset, width, value, false);
            }
        } else if (console == ConsoleType.GAMECUBE && pair.group(2).length() == 8) {
            // GameCube Gecko / Action Replay RAM write (00=8-bit, 02=16-bit, 04=32-bit, big-endian)
            int width = switch (command >>> 24) {
                case 0x00 -> 1;
                case 0x02 -> 2;
                case 0x04 -> 4;
                default -> throw invalid(text);
            };
            int offset = command & 0x01ffffff;
            if (offset <= 0x01800000 - width && (offset & (width - 1)) == 0) {
                return new ExperimentalCheats(0x80000000 | offset, width, value, false);
            }
        } else if (console == ConsoleType.N3DS && pair.group(2).length() == 8) {
            // 3DS Gateway / AR RAM write (0=32-bit, 1=16-bit, 2=8-bit, little-endian)
            int width = switch (command >>> 28) {
                case 0 -> 4;
                case 1 -> 2;
                case 2 -> 1;
                default -> throw invalid(text);
            };
            int address = command & 0x0fffffff;
            if (address >= 0x00100000 && address <= 0x1f000000 - width && (address & (width - 1)) == 0) {
                return new ExperimentalCheats(address, width, value, true);
            }
        }
        throw invalid(text);
    }

    void apply(Memory bus) {
        for (int byteIndex = 0; byteIndex < width; byteIndex++) {
            int shift = 8 * (littleEndian ? byteIndex : width - 1 - byteIndex);
            bus.write8(address + byteIndex, (value >>> shift) & 255);
        }
    }

    private static IllegalArgumentException invalid(String text) {
        return new IllegalArgumentException("Código experimental incompatível: " + text);
    }
}
