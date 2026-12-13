package org.example.touemu.nds;

import org.example.touemu.core.Input;
import org.example.touemu.core.Input.Button;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;

/** Address space for ARM9 (0) and ARM7 (1). */
final class DsMemory {
    private final byte[] main = new byte[4 << 20];
    private final byte[] shared = new byte[32 << 10];
    private final byte[] arm7 = new byte[64 << 10];
    private static final Button[] KEYS = {Button.A, Button.B, Button.SELECT, Button.START,
            Button.RIGHT, Button.LEFT, Button.UP, Button.DOWN, Button.R, Button.L};
    private final byte[] rom;
    private final Input input;
    private final boolean[] keypadMatch = new boolean[2];
    final DsWireless wireless = new DsWireless(() -> requestInterrupt(1, 24));
    final DsVideo video = new DsVideo(this);
    final DsAudio audio = new DsAudio(this);
    private int touchX, touchY, touchResult, touchPhase, touchResponse;
    private boolean touched;
    final Eeprom eeprom = new Eeprom();
    private int spiResponse;
    private final byte[][] io = new byte[][] {new byte[0x2000], new byte[0x1000]};
    private final List<ArrayDeque<Integer>> fifo = List.of(new ArrayDeque<>(), new ArrayDeque<>());
    private final int[] fifoLast = new int[2];
    private final int[][] timerCount = new int[2][4];
    private final int[][] timerDivider = new int[2][4];
    private final int[] cardOffset = new int[2];
    private final int[] cardRemaining = new int[2];
    private int wramControl;

    DsMemory(byte[] rom, Input input) {
        this.rom = rom;
        this.input = input;
    }

    int[] reset() {
        for (byte[] ram : new byte[][] {main, shared, arm7, io[0], io[1]}) Arrays.fill(ram, (byte) 0);
        fifo.forEach(ArrayDeque::clear);
        Arrays.fill(fifoLast, 0);
        for (int[] timers : timerCount) Arrays.fill(timers, 0);
        for (int[] dividers : timerDivider) Arrays.fill(dividers, 0);
        Arrays.fill(cardOffset, 0);
        Arrays.fill(cardRemaining, 0);
        wramControl = 3;
        eeprom.reset();
        Arrays.fill(keypadMatch, false);
        video.reset();
        wireless.reset();
        audio.reset();
        touchResult = touchPhase = touchResponse = 0;
        spiResponse = 0;
        var header = ByteBuffer.wrap(rom).order(ByteOrder.LITTLE_ENDIAN);
        int[] entry = new int[2];
        for (int core = 0; core < 2; core++) {
            int section = 0x20 + core * 0x10;
            int offset = header.getInt(section);
            entry[core] = header.getInt(section + 4);
            int address = header.getInt(section + 8);
            int size = header.getInt(section + 12);
            byte[] target = ram(core, address);
            if (target != null && (target != shared || wramControl == 3) && ram(core, address + size - 1) == target
                    && size <= target.length - (address & (target.length - 1))) {
                System.arraycopy(rom, offset, target, address & (target.length - 1), size);
            } else {
                throw new UnsupportedOperationException(String.format("Destino de boot DS ainda indisponível: %08x", address));
            }
        }
        return entry;
    }

    int videoRegister(int address, int size) {
        return get(io[0], address, size);
    }

    void touch(int x, int y, boolean pressed) {
        touchX = Math.max(0, Math.min(255, x)) << 4;
        touchY = Math.max(0, Math.min(191, y)) * 4095 / 191;
        touched = pressed;
    }

    int soundSample(int address, int size) {
        byte[] bytes = ram(1, address);
        if (bytes == shared) return get(bytes, sharedOffset(1, address), size);
        return bytes == null ? 0 : get(bytes, address & (bytes.length - 1), size);
    }

    private static boolean isSoundRegister(int core, int address, int size) {
        return core == 1 && address >= 0x04000400 && address <= 0x0400050c - size;
    }

    private int keypad() {
        int keys = 0x3ff;
        for (int bit = 0; bit < KEYS.length; bit++) {
            if (input.isPressed(KEYS[bit])) keys &= ~(1 << bit);
        }
        return keys;
    }

    private int extendedKeys() {
        int keys = touched ? 0x3f : 0x7f;
        if (input.isPressed(Button.X)) keys &= ~1;
        if (input.isPressed(Button.Y)) keys &= ~2;
        return keys;
    }

    int read(int core, int address, int size) {
        if (core == 1 && DsWireless.contains(address, size)) return wireless.read(address, size);
        if (address == 0x04000130 && size == 4) return keypad() | (get(io[core], 0x132, 2) << 16);
        if (address >= 0x04000130 && address <= 0x04000132 - size) {
            return address == 0x04000131 ? keypad() >>> 8 : size == 1 ? keypad() & 255 : keypad();
        }
        if (isSoundRegister(core, address, size)) return audio.read(address - 0x04000400, size);
        if (core == 0 && isVideoMemory(address)) {
            int value = 0;
            for (int i = 0; i < size; i++) value |= video.readByte(address + i) << (i * 8);
            return value;
        }
        if (core == 1 && address == 0x040001c2 && size <= 2) return touchResponse;
        if (core == 1 && address == 0x04000136 && size <= 2) return extendedKeys();
        if (address == 0x040001a2 && size <= 2) return spiResponse;
        if (address == 0x04100010 && size == 4) return readCard(core);
        if (address >= 0x04000100 && address < 0x04000110 && (address & 3) == 0 && size == 2) {
            return timerCount[core][(address & 15) >>> 2];
        }
        if (address == 0x04100000 && size == 4) {
            var queue = fifo.get(core ^ 1);
            if ((get(io[core], 0x184, 2) & 0x8000) != 0) {
                if (queue.isEmpty()) fifoError(core);
                else {
                    fifoLast[core] = queue.removeFirst();
                    if (queue.isEmpty() && (get(io[core ^ 1], 0x184, 2) & 4) != 0) requestInterrupt(core ^ 1, 17);
                }
            }
            return fifoLast[core];
        }
        if (address == 0x04000184 && size == 2) {
            return get(io[core], 0x184, 2) | queueFlags(fifo.get(core)) | (queueFlags(fifo.get(core ^ 1)) << 8);
        }
        if ((core == 0 && address == 0x04000247) || (core == 1 && address == 0x04000241)) return wramControl;
        byte[] bytes = ram(core, address);
        if (bytes == shared) return get(bytes, sharedOffset(core, address), size);
        if (bytes != null) return get(bytes, address & (bytes.length - 1), size);
        if (address >= 0x04000000 && address <= 0x04000000 + io[core].length - size) return get(io[core], address - 0x04000000, size);
        throw unmapped(address);
    }

    void write(int core, int address, int size, int value) {
        if (core == 1 && DsWireless.contains(address, size)) {
            wireless.write(address, size, value);
            return;
        }
        if (isSoundRegister(core, address, size)) {
            audio.write(address - 0x04000400, size, value);
            return;
        }
        if (core == 0 && isVideoMemory(address)) {
            for (int i = 0; i < size; i++) video.writeByte(address + i, value >>> (i * 8));
            return;
        }
        if (address == 0x04000188 && size == 4) {
            var queue = fifo.get(core);
            if ((get(io[core], 0x184, 2) & 0x8000) != 0) {
                if (queue.size() == 16) fifoError(core);
                else {
                    boolean wasEmpty = queue.isEmpty();
                    queue.addLast(value);
                    if (wasEmpty && (get(io[core ^ 1], 0x184, 2) & 0x400) != 0) requestInterrupt(core ^ 1, 18);
                }
            }
            return;
        }
        if (address == 0x04000184 && size == 2) {
            if ((value & 8) != 0) fifo.get(core).clear();
            int error = get(io[core], 0x184, 2) & 0x4000 & ~value;
            put(io[core], 0x184, 2, error | (value & 0x8404));
            return;
        }
        if (core == 0 && address == 0x04000247 && size == 1) {
            wramControl = value & 3;
            return;
        }
        if (address >= 0x04000000 && address <= 0x04000000 + io[core].length - size) {
            writeIo(core, address - 0x04000000, size, value);
            return;
        }
        byte[] bytes = ram(core, address);
        if (bytes == shared) put(bytes, sharedOffset(core, address), size, value);
        else if (bytes != null) put(bytes, address & (bytes.length - 1), size, value);
        else throw unmapped(address);
    }

    private static boolean isVideoMemory(int address) {
        return (address >>> 24) == 5 || (address >>> 24) == 6;
    }

    private void touchSpi(int control, int data) {
        if ((control & 0x8300) != 0x8200) return;
        if ((data & 128) != 0) {
            touchResult = switch ((data >>> 4) & 7) {
                case 1 -> touched ? touchY : 4095;
                case 5 -> touched ? touchX : 0;
                default -> 0;
            };
            touchPhase = 1;
            touchResponse = 0;
        } else if (touchPhase == 1) {
            touchResponse = touchResult >>> 5;
            touchPhase = 2;
        } else {
            touchResponse = (touchResult << 3) & 255;
            touchPhase = 0;
        }
    }

    private void writeIo(int core, int offset, int size, int value) {
        byte[] registers = io[core];
        if (core == 0 && size == 4 && offset >= 0x480 && offset <= 0x540) {
            video.geometryCommand(offset, value);
            return;
        }
        if (core == 1 && offset >= 0x1c0 && offset + size <= 0x1c4) {
            if (offset < 0x1c2) put(registers, offset, Math.min(size, 0x1c2 - offset), value);
            int control = get(registers, 0x1c0, 2);
            if (offset <= 0x1c2 && offset + size > 0x1c2) touchSpi(control, value >>> ((0x1c2 - offset) * 8) & 255);
            if ((control & 0x8800) != 0x8800) touchPhase = 0;
            return;
        }
        if (offset >= 0x214 && offset + size <= 0x218) {
            put(registers, offset, size, get(registers, offset, size) & ~value);
            return;
        }
        if (offset >= 0x1a0 && offset + size <= 0x1a4) {
            if (offset < 0x1a2) put(registers, offset, Math.min(size, 0x1a2 - offset), value);
            int control = get(registers, 0x1a0, 2);
            if ((control & 0xa000) == 0xa000 && offset + size > 0x1a2 && offset <= 0x1a2) {
                spiResponse = eeprom.transfer((value >>> ((0x1a2 - offset) * 8)) & 255);
            }
            if ((control & 0xa040) != 0xa040) eeprom.endTransfer();
            return;
        }
        if (offset >= 0x100 && offset < 0x110) {
            int timer = (offset - 0x100) >>> 2;
            int base = 0x100 + timer * 4;
            int previous = get(registers, base + 2, 2);
            put(registers, offset, size, value);
            if ((previous & 0x80) == 0 && (get(registers, base + 2, 2) & 0x80) != 0) {
                timerCount[core][timer] = get(registers, base, 2);
                timerDivider[core][timer] = 0;
            }
            return;
        }
        put(registers, offset, size, value);
        if (offset >= 0xb0 && offset < 0xe0) {
            int channel = (offset - 0xb0) / 12;
            int base = 0xb0 + channel * 12;
            if (offset + size == base + 12) immediateDma(core, channel, base);
        }
        if (offset >= 0x1a4 && offset + size == 0x1a8) startCard(core);
    }

    void tick(int core) {
        int keyControl = get(io[core], 0x132, 2);
        int selected = keyControl & 0x3ff;
        int pressed = selected & ~keypad();
        boolean match = (keyControl & 0x4000) != 0 && selected != 0
                && ((keyControl & 0x8000) != 0 ? pressed == selected : pressed != 0);
        if (match && !keypadMatch[core]) requestInterrupt(core, 12);
        keypadMatch[core] = match;
        boolean overflow = false;
        for (int timer = 0; timer < 4; timer++) {
            int offset = 0x100 + timer * 4;
            int control = get(io[core], offset + 2, 2);
            boolean chained = timer > 0 && (control & 4) != 0;
            int divider = switch (control & 3) {
                case 0 -> 1;
                case 1 -> 64;
                case 2 -> 256;
                default -> 1024;
            };
            boolean increment = (control & 0x80) != 0
                    && (chained ? overflow : ++timerDivider[core][timer] >= divider);
            overflow = false;
            if (!increment) continue;
            timerDivider[core][timer] = 0;
            if (++timerCount[core][timer] == 0x10000) {
                overflow = true;
                timerCount[core][timer] = get(io[core], offset, 2);
                if ((control & 0x40) != 0) requestInterrupt(core, 3 + timer);
            }
        }
    }

    private void immediateDma(int core, int channel, int base) {
        byte[] registers = io[core];
        int control = get(registers, base + 8, 4);
        if (control >= 0) return;
        int timingMask = core == 0 ? 0x38000000 : 0x30000000;
        if ((control & timingMask) != 0) return;
        int size = (control & 0x04000000) != 0 ? 4 : 2;
        int source = get(registers, base, 4) & -size;
        int destination = get(registers, base + 4, 4) & -size;
        int sourceMode = (control >>> 23) & 3;
        int destinationMode = (control >>> 21) & 3;
        if (sourceMode == 3) throw new UnsupportedOperationException("Modo de origem DMA inválido no DS.");
        put(registers, base + 8, 4, control & 0x7fffffff);
        int limit = core == 0 ? 0x200000 : channel == 3 ? 0x10000 : 0x4000;
        int count = ((control - 1) & (limit - 1)) + 1;
        for (int i = 0; i < count; i++) {
            write(core, destination, size, read(core, source, size));
            source += dmaStride(sourceMode, size);
            destination += dmaStride(destinationMode, size);
        }
        if ((control & 0x40000000) != 0) requestInterrupt(core, 8 + channel);
    }

    private static int dmaStride(int mode, int size) {
        return mode == 1 ? -size : mode == 2 ? 0 : size;
    }

    private void startCard(int core) {
        byte[] registers = io[core];
        int control = get(registers, 0x1a4, 4);
        if (control >= 0) return;
        int command = registers[0x1a8] & 255;
        if (command != 0 && command != 0xb7) {
            throw new UnsupportedOperationException(String.format("Comando do cartão DS ainda indisponível: %02x", command));
        }
        cardOffset[core] = command == 0 ? 0 : Integer.reverseBytes(get(registers, 0x1a9, 4));
        int block = (control >>> 24) & 7;
        cardRemaining[core] = block == 0 ? 0 : block == 7 ? 4 : 0x100 << block;
        put(registers, 0x1a4, 4, cardRemaining[core] == 0 ? control & 0x7f7fffff : control | 0x00800000);
    }

    private int readCard(int core) {
        if (cardRemaining[core] == 0) return -1;
        int result = 0;
        for (int i = 0; i < 4; i++) {
            int offset = cardOffset[core]++;
            result |= (offset >= 0 && offset < rom.length ? rom[offset] & 255 : 255) << (i * 8);
        }
        cardRemaining[core] -= 4;
        byte[] registers = io[core];
        if (cardRemaining[core] == 0) {
            put(registers, 0x1a4, 4, get(registers, 0x1a4, 4) & 0x7f7fffff);
            if ((get(registers, 0x1a0, 2) & 0x4000) != 0) requestInterrupt(core, 19);
        }
        return result;
    }

    private void requestInterrupt(int core, int bit) {
        put(io[core], 0x214, 4, get(io[core], 0x214, 4) | (1 << bit));
    }

    private byte[] ram(int core, int address) {
        if ((address >>> 24) == 2) return main;
        if ((address >>> 24) != 3) return null;
        if (core == 1 && (address >= 0x03800000 || wramControl == 0)) return arm7;
        return core == 0 && wramControl == 3 ? null : shared;
    }

    private int sharedOffset(int core, int address) {
        if (wramControl == 0 || wramControl == 3) return address & 0x7fff;
        int bank = wramControl == 1 ? core ^ 1 : core;
        return (address & 0x3fff) | (bank << 14);
    }

    private static int queueFlags(ArrayDeque<Integer> queue) {
        return queue.isEmpty() ? 1 : queue.size() == 16 ? 2 : 0;
    }

    private void fifoError(int core) {
        put(io[core], 0x184, 2, get(io[core], 0x184, 2) | 0x4000);
    }

    private static int get(byte[] bytes, int offset, int size) {
        int value = 0;
        for (int i = 0; i < size; i++) value |= (bytes[(offset + i) & (bytes.length - 1)] & 255) << (i * 8);
        return value;
    }

    private static void put(byte[] bytes, int offset, int size, int value) {
        for (int i = 0; i < size; i++) bytes[(offset + i) & (bytes.length - 1)] = (byte) (value >>> (i * 8));
    }

    private static UnsupportedOperationException unmapped(int address) {
        return new UnsupportedOperationException(String.format("Endereço DS ainda indisponível: %08x", address));
    }
}
