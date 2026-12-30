// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.ConsoleType;
import org.emu.core.Memory;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Clean-room cheat engine for Java-implemented consoles (DS Action Replay, N64 GameShark,
 * GameCube Gecko/Action Replay, and 3DS Action Replay/Gateway), supporting RAM writes,
 * conditional activators, and block terminators.
 */
record ExperimentalCheats(Op op, int address, int width, int value, int mask, boolean littleEndian) {
    enum Op { WRITE, IF_EQ, IF_NE, ENDIF, END_ALL }

    private static final Pattern PAIR = Pattern.compile("([0-9a-fA-F]{8})[ \\t]+([0-9a-fA-F]{4}|[0-9a-fA-F]{8})");

    ExperimentalCheats(int address, int width, int value, boolean littleEndian) {
        this(Op.WRITE, address, width, value, 0, littleEndian);
    }

    static ExperimentalCheats parse(ConsoleType console, String text) {
        var pair = PAIR.matcher(text);
        if (!pair.matches()) throw invalid(text);
        int command = Integer.parseUnsignedInt(pair.group(1), 16);
        int value = Integer.parseUnsignedInt(pair.group(2), 16);
        if (console == ConsoleType.NDS && pair.group(2).length() == 8) {
            int type = command >>> 28;
            if (type == 0xD) {
                int sub = (command >>> 24) & 0xF;
                if (sub == 0) return new ExperimentalCheats(Op.ENDIF, 0, 0, 0, 0, true);
                if (sub == 2) return new ExperimentalCheats(Op.END_ALL, 0, 0, 0, 0, true);
            }
            int address = command & 0x0fffffff;
            if (type == 0 || type == 1 || type == 2) {
                int width = type == 0 ? 4 : type == 1 ? 2 : 1;
                if (address >= 0x02000000 && address <= 0x02400000 - width && (address & (width - 1)) == 0) {
                    return new ExperimentalCheats(Op.WRITE, address, width, value, 0, true);
                }
            } else if (type == 5 || type == 6 || type == 9 || type == 0xA) {
                int width = (type == 5 || type == 6) ? 4 : 2;
                int cmpVal = width == 2 ? (value & 0xffff) : value;
                int cmpMask = width == 2 ? (~(value >>> 16) & 0xffff) : -1;
                if (address >= 0x02000000 && address <= 0x04000400 - width && (address & (width - 1)) == 0) {
                    Op op = (type == 5 || type == 9) ? Op.IF_EQ : Op.IF_NE;
                    return new ExperimentalCheats(op, address, width, cmpVal, cmpMask, true);
                }
            }
        } else if (console == ConsoleType.N64 && pair.group(2).length() == 4) {
            int prefix = command >>> 24;
            int offset = command & 0x00ffffff;
            if (prefix == 0x80 || prefix == 0xa0 || prefix == 0x81 || prefix == 0xa1) {
                int width = (prefix == 0x80 || prefix == 0xa0) ? 1 : 2;
                if (offset <= 0x00400000 - width && (offset & (width - 1)) == 0) {
                    return new ExperimentalCheats(Op.WRITE, 0x80000000 | offset, width, value, 0, false);
                }
            } else if (prefix == 0xd0 || prefix == 0xd1 || prefix == 0xd2 || prefix == 0xd3) {
                int width = (prefix == 0xd0 || prefix == 0xd2) ? 1 : 2;
                if (offset <= 0x00400000 - width && (offset & (width - 1)) == 0) {
                    Op op = (prefix == 0xd0 || prefix == 0xd1) ? Op.IF_EQ : Op.IF_NE;
                    return new ExperimentalCheats(op, 0x80000000 | offset, width, value, width == 1 ? 0xff : 0xffff, false);
                }
            }
        } else if (console == ConsoleType.GAMECUBE && pair.group(2).length() == 8) {
            // GameCube Gecko / Action Replay RAM write (00/02/04), if-equal (20/22/24) and terminators (E0/E2)
            int prefix = command >>> 24;
            if (prefix == 0xe0) return new ExperimentalCheats(Op.END_ALL, 0, 0, 0, 0, false);
            if (prefix == 0xe2) return new ExperimentalCheats(Op.ENDIF, 0, 0, 0, 0, false);
            int offset = command & 0x01ffffff;
            if (prefix == 0x00 || prefix == 0x02 || prefix == 0x04) {
                int width = prefix == 0x00 ? 1 : prefix == 0x02 ? 2 : 4;
                if (offset <= 0x01800000 - width && (offset & (width - 1)) == 0) {
                    return new ExperimentalCheats(Op.WRITE, 0x80000000 | offset, width, value, 0, false);
                }
            } else if (prefix == 0x20 || prefix == 0x22 || prefix == 0x24) {
                int width = prefix == 0x20 ? 1 : prefix == 0x22 ? 2 : 4;
                if (offset <= 0x01800000 - width && (offset & (width - 1)) == 0) {
                    int m = width == 1 ? 0xff : width == 2 ? 0xffff : -1;
                    return new ExperimentalCheats(Op.IF_EQ, 0x80000000 | offset, width, value & m, m, false);
                }
            }
        } else if (console == ConsoleType.N3DS && pair.group(2).length() == 8) {
            // 3DS Gateway / Action Replay RAM write (0=32-bit, 1=16-bit, 2=8-bit) and terminators (D0/D2)
            int type = command >>> 28;
            if (type == 0xD) {
                int sub = (command >>> 24) & 0xF;
                if (sub == 0) return new ExperimentalCheats(Op.ENDIF, 0, 0, 0, 0, true);
                if (sub == 2) return new ExperimentalCheats(Op.END_ALL, 0, 0, 0, 0, true);
            }
            int address = command & 0x0fffffff;
            if (type == 0 || type == 1 || type == 2) {
                int width = type == 0 ? 4 : type == 1 ? 2 : 1;
                if (address >= 0x00100000 && address <= 0x1f000000 - width && (address & (width - 1)) == 0) {
                    return new ExperimentalCheats(Op.WRITE, address, width, value, 0, true);
                }
            }
        }
        throw invalid(text);
    }

    void apply(Memory bus) {
        if (op != Op.WRITE) return;
        for (int byteIndex = 0; byteIndex < width; byteIndex++) {
            int shift = 8 * (littleEndian ? byteIndex : width - 1 - byteIndex);
            bus.write8(address + byteIndex, (value >>> shift) & 255);
        }
    }

    static void applyAll(List<ExperimentalCheats> cheats, Memory bus) {
        int skipDepth = 0;
        boolean skipNextSingle = false;
        for (int i = 0, n = cheats.size(); i < n; i++) {
            ExperimentalCheats c = cheats.get(i);
            switch (c.op) {
                case END_ALL -> {
                    skipDepth = 0;
                    skipNextSingle = false;
                }
                case ENDIF -> {
                    if (skipDepth > 0) skipDepth--;
                    skipNextSingle = false;
                }
                case IF_EQ, IF_NE -> {
                    boolean singleLine = !c.littleEndian && c.width <= 2 && c.mask != -1 && (c.address >>> 24) == 0x80;
                    if (skipDepth > 0 || skipNextSingle) {
                        if (!singleLine) skipDepth++;
                        skipNextSingle = false;
                    } else {
                        int actual = c.readValue(bus) & c.mask;
                        int expected = c.value & c.mask;
                        boolean pass = c.op == Op.IF_EQ ? (actual == expected) : (actual != expected);
                        if (!pass) {
                            if (singleLine) skipNextSingle = true;
                            else skipDepth++;
                        }
                    }
                }
                case WRITE -> {
                    if (skipDepth == 0 && !skipNextSingle) {
                        c.apply(bus);
                    }
                    skipNextSingle = false;
                }
            }
        }
    }

    private int readValue(Memory bus) {
        int result = 0;
        for (int byteIndex = 0; byteIndex < width; byteIndex++) {
            int b = bus.read8(address + byteIndex) & 255;
            int shift = 8 * (littleEndian ? byteIndex : width - 1 - byteIndex);
            result |= b << shift;
        }
        return result;
    }

    private static IllegalArgumentException invalid(String text) {
        return new IllegalArgumentException("Código experimental incompatível: " + text);
    }
}
