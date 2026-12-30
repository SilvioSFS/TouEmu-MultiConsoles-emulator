// SPDX-License-Identifier: MIT
package org.emu.nds;

import org.emu.core.CodePageInvalidator;
import org.emu.core.Input;
import org.emu.core.Input.Button;
import org.emu.core.StateCodec;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Address space for ARM9 (0) and ARM7 (1). */
final class DsMemory {
    static final VarHandle LE_INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    static final VarHandle LE_SHORT = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private final byte[] main = new byte[4 << 20];
    private final byte[] shared = new byte[32 << 10];
    private final byte[] arm7 = new byte[64 << 10];
    private final CodePageInvalidator mainCodePages = new CodePageInvalidator(main.length);
    private final CodePageInvalidator arm7CodePages = new CodePageInvalidator(arm7.length);
    private static final Button[] KEYS = {Button.A, Button.B, Button.SELECT, Button.START,
            Button.RIGHT, Button.LEFT, Button.UP, Button.DOWN, Button.R, Button.L};
    private final byte[] rom;
    private final Input input;
    private final boolean[] keypadMatch = new boolean[2];
    final DsWireless wireless = new DsWireless(() -> requestInterrupt(1, 24));
    final DsVideo video = new DsVideo(this);
    final DsAudio audio = new DsAudio(this);
    private final DsSerial serial;
    final Eeprom eeprom;
    private int spiResponse;
    private final byte[][] io = new byte[][] {new byte[0x2000], new byte[0x1000]};
    private final int[][] fifoData = new int[2][16];
    private final int[] fifoHead = new int[2];
    private final int[] fifoCount = new int[2];
    private final int[] fifoLast = new int[2];
    private final int[][] timerCount = new int[2][4];
    private final int[][] timerDivider = new int[2][4];
    private final int[] cardOffset = new int[2];
    private final int[] cardRemaining = new int[2];
    private int wramControl;

    final boolean[] pending = new boolean[2], halted = new boolean[2];
    private final byte[][] bios;
    private final byte[] firmware;
    private final byte[] itcm = new byte[32768], dtcm = new byte[16384];
    private final int[] cp = new int[4096];
    private int dataBase, dataSize, instructionSize;
    private int line, dot;
    private int timers, elapsed, deadline;
    private final Arm9Cache codeCache = new Arm9Cache(main, 8192);
    private final Arm9Cache dataCache = new Arm9Cache(main, 4096, mainCodePages);
    private final byte[] attributes = new byte[4096];
    private boolean dma;
    private boolean keypadIrq0, keypadIrq1;
    boolean syncEvent;

    Arm9Cache codeCache() { return codeCache; }
    Arm9Cache dataCache() { return dataCache; }
    CodePageInvalidator mainCodePages() { return mainCodePages; }
    CodePageInvalidator arm7CodePages() { return arm7CodePages; }

    DsMemory(byte[] rom, Input input, DsFirmware files, int capacity) {
        eeprom = new Eeprom(capacity);
        bios = new byte[][] {files.arm9().bytes().orElse(null), files.arm7().bytes().orElse(null)};
        firmware = files.flash().bytes().orElse(null);
        serial = new DsSerial(firmware);
        this.rom = rom;
        this.input = input;
    }

    int[] reset() {
        for (byte[] ram : new byte[][] {main, shared, arm7, io[0], io[1]}) Arrays.fill(ram, (byte) 0);
        Arrays.fill(fifoHead, 0);
        Arrays.fill(fifoCount, 0);
        Arrays.fill(fifoLast, 0);
        for (int[] timers : timerCount) Arrays.fill(timers, 0);
        for (int[] dividers : timerDivider) Arrays.fill(dividers, 0);
        Arrays.fill(cardOffset, 0);
        Arrays.fill(cardRemaining, 0);
        Arrays.fill(pending, false);
        Arrays.fill(halted, false);
        Arrays.fill(itcm, (byte) 0);
        Arrays.fill(dtcm, (byte) 0);
        Arrays.fill(cp, 0);
        codeCache.clear();
        codeCache.stalls = dataCache.stalls = 0;
        dataCache.clear();
        mainCodePages.invalidateAll();
        arm7CodePages.invalidateAll();
        elapsed = 0;
        deadline = Integer.MAX_VALUE;
        cp[0] = 0x41059461;
        cp[1] = 0x0f0d2112;
        cp[2] = 0x00140180;
        cp[0x910] = 0x0300000a;
        cp[0x911] = 0x20;
        cpWrite(0x100, 0x0005707d);
        line = dot = timers = 0;
        wramControl = 3;
        keypadIrq0 = keypadIrq1 = false;
        io[0][0x247] = 3;
        io[0][0x304] = 1;
        io[0][0x300] = io[1][0x300] = 1;
        put(io[0], 0x204, 2, 0xe880);
        put(io[1], 0x204, 2, 0xe880);
        directBootData();
        eeprom.reset();
        Arrays.fill(keypadMatch, false);
        video.reset();
        wireless.reset();
        audio.reset();
        serial.reset();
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

    private void directBootData() {
        // BIOS handoff area in the last page of mirrored main RAM.
        System.arraycopy(rom, 0, main, 0x3ffe00, Math.min(0x170, rom.length));
        for (int base : new int[]{0x3ff800, 0x3ffc00}) {
            put(main, base, 4, chipId());
            put(main, base + 4, 4, chipId());
            put(main, base + 8, 2, get(main, 0x3fff5e, 2));
            put(main, base + 10, 2, get(main, 0x3ffe6c, 2));
        }
        put(main, 0x3ffc40, 2, 1);
        if (firmware != null) {
            int offset = get(firmware, 0x20, 2) * 8;
            if (offset + 0x174 <= firmware.length) {
                if ((firmware[offset + 0x170] & 127) == ((firmware[offset + 0x70] + 1) & 127)) offset += 256;
                System.arraycopy(firmware, offset, main, 0x3ffc80, 0x70);
            }
        }
        // A zero-distance calibration makes some homebrew divide by zero on first touch.
        int touch = 0x3ffc80 + 0x58;
        if (main[touch + 4] == main[touch + 10] || main[touch + 5] == main[touch + 11]
                || get(main, touch, 2) == get(main, touch + 6, 2)
                || get(main, touch + 2, 2) == get(main, touch + 8, 2)) {
            put(main, touch, 4, 0);
            put(main, touch + 4, 2, 0);
            put(main, touch + 6, 2, 255 * 16);
            put(main, touch + 8, 2, 4095);
            put(main, touch + 10, 2, 255 | (191 << 8));
        }
        serial.calibrate(main, touch);
    }

    private int chipId() {
        return 0xc2 | (Math.max(0, (rom.length - 1) >>> 20) << 8);
    }

    boolean hasBios(int core) { return bios[core] != null; }
    int vector(int core) { return core == 0 && (cp[0x100] & 8192) != 0 ? 0xffff0000 : 0; }
    int irqHandler(int core) {
        return core == 0 ? get(dtcm, 0x3ffc, 4) : get(arm7, 0xfffc, 4);
    }

    int readIntrCheck(int core) {
        return core == 0 ? get(dtcm, 0x3ff8, 4) : get(arm7, 0xfff8, 4);
    }

    void writeIntrCheck(int core, int value) {
        if (core == 0) put(dtcm, 0x3ff8, 4, value);
        else put(arm7, 0xfff8, 4, value);
    }

    void enableMasterIrq(int core) {
        io[core][0x208] |= 1;
    }
    int cpRead(int key) { return cp[key]; }

    void cpWrite(int key, int value) {
        if ((key >>> 8) == 7) {
            if (key == 0x704 || key == 0x782) halted[0] = true;
            else if (key >>> 4 == 0x75) {
                codeCache.maintain(key, value);
                if (key == 0x751) mainCodePages.onWriteRange(value & 0x3fffff, 32);
                else mainCodePages.invalidateAll();
            }
            else if (key >>> 4 == 0x76 || key >>> 4 == 0x7a || key >>> 4 == 0x7e) dataCache.maintain(key, value);
            else if (key >>> 4 == 0x77) {
                codeCache.maintain(key, value);
                dataCache.maintain(key, value);
                if (key == 0x771) mainCodePages.onWriteRange(value & 0x3fffff, 32);
                else mainCodePages.invalidateAll();
            }
            return;
        }
        if (key < 0x100) return;
        int prev = cp[key];
        cp[key] = value;
        if (key >= 0x600 && key < 0x680) cp[key ^ 1] = value;
        if (prev == value) return;
        if (key == 0x100 || key == 0x200 || key == 0x201 || key == 0x300 || (key >>> 8) == 6) {
            mapCacheRegions();
            mainCodePages.invalidateAll();
        }
        if (key == 0x100 || key == 0x910 || key == 0x911) {
            dataBase = cp[0x910] & ~4095;
            dataSize = (cp[0x100] & 0x10000) == 0 ? 0 : tcmSize(cp[0x910]);
            instructionSize = (cp[0x100] & 0x40000) == 0 ? 0 : tcmSize(cp[0x911]);
            mainCodePages.invalidateAll();
        }
    }

    // Highest-numbered MPU region wins. Only the 16 MiB window of mirrored main RAM is cached.
    private void mapCacheRegions() {
        Arrays.fill(attributes, (byte) 0);
        for (int i = 0; i < 8; i++) {
            int descriptor = cp[0x600 + 16 * i];
            if ((descriptor & 1) == 0) continue;
            long length = 2L << (descriptor >>> 1 & 31);
            long base = Integer.toUnsignedLong(descriptor) & -length;
            long first = Math.max(0x02000000L, base), end = Math.min(0x03000000L, base + length);
            if (first >= end) continue;
            int flags = (cp[0x100] & 4096) != 0 ? cp[0x201] >>> i & 1 : 0;
            if ((cp[0x100] & 4) != 0 && (cp[0x200] & 1 << i) != 0) flags |= (cp[0x300] & 1 << i) != 0 ? 6 : 2;
            Arrays.fill(attributes, (int) (first - 0x02000000) >>> 12, (int) (end - 0x02000000) >>> 12, (byte) flags);
        }
    }

    private static int tcmSize(int region) {
        return 512 << Math.min(20, (region >>> 1) & 31);
    }

    boolean inDtcm(int address) {
        return Integer.compareUnsigned(address - dataBase, dataSize) < 0;
    }

    int fetch(int core, int address, int size) {
        int region = address >>> 24;
        if (region == 2) {
            if (core == 0 && (attributes[(address >>> 12) & 4095] & 1) != 0) {
                int value = codeCache.read(address, size);
                if (codeCache.stalls != 0) syncEvent = true;
                return value;
            }
            return get(main, address & 0x3fffff, size);
        }
        if (core == 1) {
            if (region == 3 && (address >= 0x03800000 || wramControl == 0)) {
                return get(arm7, address & 0xffff, size);
            }
            if ((address >>> 14) == 0 && bios[1] != null) {
                return get(bios[1], address & 0x3fff, size);
            }
        } else {
            if (Integer.compareUnsigned(address, instructionSize) < 0) {
                return get(itcm, address & 32767, size);
            }
            if ((address >>> 12) == 0xffff0 && bios[0] != null) {
                return get(bios[0], address & 0xfff, size);
            }
        }
        return read(core, address, size);
    }

    private byte[] local(int core, int address) {
        if (core == 0 && !dma) {
            if (Integer.compareUnsigned(address - dataBase, dataSize) < 0) return dtcm;
            if (Integer.compareUnsigned(address, instructionSize) < 0) return itcm;
            if (address >>> 12 == 0xffff0) return bios[0];
        }
        if (core == 1 && address >>> 14 == 0) return bios[1];
        return null;
    }

    boolean masterEnabled(int core) { return (io[core][0x208] & 1) != 0; }

    private void updateIrq(int core) {
        pending[core] = (get(io[core], 0x210, 4) & get(io[core], 0x214, 4)) != 0;
    }

    int videoRegister(int address, int size) {
        return get(io[0], address, size);
    }

    void clearDisplayCapture() {
        io[0][0x67] &= 0x7f;
    }

    void touch(int x, int y, boolean pressed) {
        serial.touch(x, y, pressed);
    }

    int soundSample(int address, int size) {
        byte[] bytes = ram(1, address);
        if (bytes == shared) return get(bytes, sharedOffset(1, address), size);
        return bytes == null ? 0 : get(bytes, address & (bytes.length - 1), size);
    }

    private static boolean isSoundRegister(int core, int address, int size) {
        return core == 1 && address >= 0x04000400 && address <= 0x04000520 - size;
    }

    private int keypad() {
        int keys = 0x3ff;
        for (int bit = 0; bit < KEYS.length; bit++) {
            if (input.isPressed(KEYS[bit])) keys &= ~(1 << bit);
        }
        return keys;
    }

    private int extendedKeys() {
        int keys = serial.pressed() ? 0x3f : 0x7f;
        if (input.isPressed(Button.X)) keys &= ~1;
        if (input.isPressed(Button.Y)) keys &= ~2;
        return keys;
    }

    int read(int core, int address, int size) {
        int region = address >>> 24;
        if (region == 2) {
            if (core == 0 && !dma) {
                if (Integer.compareUnsigned(address - dataBase, dataSize) < 0) return get(dtcm, address & 16383, size);
                if ((attributes[(address >>> 12) & 4095] & 2) != 0) {
                    return dataCache.read(address, size);
                }
            }
            return get(main, address & 0x3fffff, size);
        }
        byte[] local = local(core, address);
        if (local != null) return get(local, address & (local.length - 1), size);
        if (region == 3) {
            byte[] bytes = ram(core, address);
            if (bytes == shared) return get(bytes, sharedOffset(core, address), size);
            if (bytes != null) return get(bytes, address & (bytes.length - 1), size);
        }
        // DS software probes DSi-only SCFG registers to choose the boot path.
        if (address >= 0x04004000 && address < 0x04004020) return 0;
        if (core == 0 && address >= 0x04000620 && address < 0x04000630) {
            int result = video.geometryPosResult((address - 0x04000620) >>> 2);
            return (result >>> ((address & 3) * 8)) & (-1 >>> (32 - size * 8));
        }
        if (core == 0 && address >= 0x04000630 && address < 0x04000636) {
            int half = (address - 0x04000630) >>> 1;
            int result = size == 4 && half < 2
                    ? video.geometryVecResult(half) | (video.geometryVecResult(half + 1) << 16)
                    : video.geometryVecResult(half);
            return (result >>> ((address & 1) * 8)) & (-1 >>> (32 - size * 8));
        }
        if (core == 0 && address >= 0x04000640 && address < 0x040006a4) {
            int result = video.geometryResult((address - 0x04000640) >>> 2);
            return (result >>> ((address & 3) * 8)) & (-1 >>> (32 - size * 8));
        }
        // Geometry commands are consumed synchronously. GXSTAT reports empty FIFO + live BOX_TEST result (bit 1).
        if (core == 0 && address >= 0x04000600 && address < 0x04000604) {
            int gx = (get(io[0], 0x600, 4) & 0xc0000000) | 0x06000000 | (video.geometryBoxTestPassed() ? 2 : 0);
            return (gx >>> ((address & 3) * 8)) & (-1 >>> (32 - size * 8));
        }
        if (dma && region < 2) return 0;
        if (region == 8 || region == 9 || region == 10) return -1 >>> (32 - 8 * size);
        if (core == 1 && DsWireless.contains(address, size)) return wireless.read(address, size);
        if (address == 0x04000130 && size == 4) return keypad() | (get(io[core], 0x132, 2) << 16);
        if (address >= 0x04000130 && address <= 0x04000132 - size) {
            return address == 0x04000131 ? keypad() >>> 8 : size == 1 ? keypad() & 255 : keypad();
        }
        if (isSoundRegister(core, address, size)) return audio.read(address - 0x04000400, size);
        if (core == 1 && address >>> 24 == 6) {
            int data = 0;
            for (int i = 0; i < size; i++) data |= video.arm7Read(address + i) << (i * 8);
            return data;
        }
        if (core == 0 && isVideoMemory(address)) {
            int value = 0;
            for (int i = 0; i < size; i++) value |= video.readByte(address + i) << (i * 8);
            return value;
        }
        if (core == 1 && address == 0x040001c2 && size <= 2) return serial.response();
        if (core == 1 && address == 0x04000138) return serial.clockPins() & (size == 1 ? 255 : 65535);
        if (core == 1 && address == 0x04000136 && size <= 2) return extendedKeys();
        if (address == 0x040001a2 && size <= 2) return spiResponse;
        if (address == 0x04100010 && size == 4) return readCard(core);
        if (address >= 0x04000100 && address < 0x04000110 && (address & 3) < 2) {
            if (timers != 0) syncEvent = true;
            flushTimers();
            int count = timerCount[core][(address & 15) >>> 2];
            if (size == 1) return count >>> ((address & 1) * 8) & 255;
            return size == 2 ? count : count | (get(io[core], (address & 0xfff) + 2, 2) << 16);
        }
        if (address == 0x04100000 && size == 4) {
            int sender = core ^ 1;
            if ((get(io[core], 0x184, 2) & 0x8000) != 0) {
                if (fifoCount[sender] == 0) fifoError(core);
                else {
                    fifoLast[core] = fifoData[sender][fifoHead[sender]];
                    fifoHead[sender] = (fifoHead[sender] + 1) & 15;
                    fifoCount[sender]--;
                    if (fifoCount[sender] == 0 && (get(io[sender], 0x184, 2) & 4) != 0) requestInterrupt(sender, 17);
                }
            }
            return fifoLast[core];
        }
        if ((address & ~1) == 0x04000184) {
            int status = get(io[core], 0x184, 2) | queueFlags(fifoCount[core]) | (queueFlags(fifoCount[core ^ 1]) << 8);
            return size == 1 ? status >>> (8 * (address & 1)) & 255 : status;
        }
        if ((core == 0 && address == 0x04000247) || (core == 1 && address == 0x04000241)) return wramControl;
        byte[] bytes = ram(core, address);
        if (bytes == shared) return get(bytes, sharedOffset(core, address), size);
        if (bytes != null) return get(bytes, address & (bytes.length - 1), size);
        if (address >= 0x04000000 && address <= 0x04000000 + io[core].length - size) return get(io[core], address - 0x04000000, size);
        // Real DS hardware has no data-abort trap for unused bus regions: unmapped reads return 0.
        return 0;
    }

    void write(int core, int address, int size, int value) {
        int region = address >>> 24;
        if (region == 2) {
            if (core == 0 && !dma) {
                if (Integer.compareUnsigned(address - dataBase, dataSize) < 0) {
                    put(dtcm, address & 16383, size, value);
                    return;
                }
                int flags = attributes[(address >>> 12) & 4095];
                if ((flags & 2) != 0) {
                    if (dataCache.write(address, size, value, (flags & 4) != 0)) return;
                }
            }
            int off = address & 0x3fffff;
            put(main, off, size, value);
            mainCodePages.onWrite(off);
            return;
        }
        if (dma && region < 2) return;
        byte[] local = local(core, address);
        if (local != null) {
            if (local != bios[core]) put(local, address & (local.length - 1), size, value);
            return;
        }
        if (region == 3) {
            byte[] bytes = ram(core, address);
            if (bytes == shared) {
                put(bytes, sharedOffset(core, address), size, value);
                return;
            }
            if (bytes != null) {
                int off = address & (bytes.length - 1);
                put(bytes, off, size, value);
                if (bytes == arm7) arm7CodePages.onWrite(off);
                return;
            }
        }
        if (core == 1 && DsWireless.contains(address, size)) {
            wireless.write(address, size, value);
            return;
        }
        if (isSoundRegister(core, address, size)) {
            audio.write(address - 0x04000400, size, value);
            return;
        }
        if (core == 1 && region == 6) {
            for (int i = 0; i < size; i++) video.arm7Write(address + i, value >>> (i * 8));
            return;
        }
        if (core == 0 && isVideoMemory(address)) {
            for (int i = 0; i < size; i++) video.writeByte(address + i, value >>> (i * 8));
            return;
        }
        if (address == 0x04000188 && size == 4) {
            syncEvent = true;
            if ((get(io[core], 0x184, 2) & 0x8000) != 0) {
                int cnt = fifoCount[core];
                if (cnt == 16) fifoError(core);
                else {
                    fifoData[core][(fifoHead[core] + cnt) & 15] = value;
                    fifoCount[core] = cnt + 1;
                    if (cnt == 0 && (get(io[core ^ 1], 0x184, 2) & 0x400) != 0) requestInterrupt(core ^ 1, 18);
                }
            }
            return;
        }
        if ((address & ~1) == 0x04000184) {
            syncEvent = true;
            int old = get(io[core], 0x184, 2);
            if (size == 1) value = (address & 1) == 0 ? (old & 0x8400) | (value & 255) : (old & 4) | (value << 8);
            boolean cleared = (value & 8) != 0 && fifoCount[core] != 0;
            if ((value & 8) != 0) {
                fifoHead[core] = 0;
                fifoCount[core] = 0;
            }
            put(io[core], 0x184, 2, (old & 0x4000 & ~value) | (value & 0x8404));
            if ((value & 4) != 0 && ((old & 4) == 0 || cleared) && fifoCount[core] == 0) requestInterrupt(core, 17);
            if ((value & ~old & 0x400) != 0 && fifoCount[core ^ 1] != 0) requestInterrupt(core, 18);
            return;
        }
        if (core == 0 && address == 0x04000247 && size == 1) {
            int nextWram = value & 3;
            if (nextWram != wramControl) {
                wramControl = nextWram;
                arm7CodePages.invalidateAll();
            }
            return;
        }
        if (address >= 0x04000000 && address <= 0x04000000 + io[core].length - size) {
            writeIo(core, address - 0x04000000, size, value);
            return;
        }
        if (region == 8 || region == 9 || region == 10) return;
        byte[] bytes = ram(core, address);
        if (bytes == shared) put(bytes, sharedOffset(core, address), size, value);
        else if (bytes != null) {
            int off = address & (bytes.length - 1);
            put(bytes, off, size, value);
            if (bytes == main) mainCodePages.onWrite(off);
            else if (bytes == arm7) arm7CodePages.onWrite(off);
        }
        // Unmapped DS bus writes are silently ignored on real hardware (GBATEK DS Memory Map).
    }

    private static boolean isVideoMemory(int address) {
        return address >>> 24 >= 5 && address >>> 24 <= 7;
    }

    private void writeIo(int core, int offset, int size, int value) {
        byte[] registers = io[core];
        if (core == 0 && size == 4 && offset >= 0x400 && offset <= 0x5c8) {
            video.geometryCommand(offset, value);
            return;
        }
        if (core == 1 && offset == 0x138) {
            serial.clockPins(value);
            return;
        }
        if (core == 1 && offset >= 0x1c0 && offset + size <= 0x1c4) {
            if (offset < 0x1c2) put(registers, offset, Math.min(size, 0x1c2 - offset), value);
            int control = get(registers, 0x1c0, 2);
            serial.select(control);
            if (offset <= 0x1c2 && offset + size > 0x1c2) {
                serial.transfer(control, value >>> ((0x1c2 - offset) * 8) & 255);
                if ((control & 0xc000) == 0xc000) requestInterrupt(1, 23);
            }
            return;
        }
        if (offset == 0x180 || offset == 0x181) {
            syncEvent = true;
            int bits = value << ((offset - 0x180) * 8);
            byte[] other = io[core ^ 1];
            registers[0x181] = (byte) ((bits >>> 8) & 0x4f);
            other[0x180] = (byte) ((bits >>> 8) & 15);
            if ((bits & 0x2000) != 0 && (other[0x181] & 64) != 0) requestInterrupt(core ^ 1, 16);
            return;
        }
        if (core == 1 && offset <= 0x301 && offset + size > 0x301
                && ((value >>> ((0x301 - offset) * 8)) & 192) == 128) halted[core] = true;
        if (offset >= 0x214 && offset + size <= 0x218) {
            put(registers, offset, size, get(registers, offset, size) & ~value);
            if (core == 0 && (registers[0x603] & 0xc0) != 0) registers[0x216] |= 32;
            updateIrq(core);
            return;
        }
        if (offset >= 0x1a0 && offset + size <= 0x1a4) {
            if (offset < 0x1a2) put(registers, offset, Math.min(size, 0x1a2 - offset), value);
            int control = get(registers, 0x1a0, 2);
            if ((control & 0xa000) == 0xa000 && offset + size > 0x1a2 && offset <= 0x1a2) {
                spiResponse = eeprom.transfer((value >>> ((0x1a2 - offset) * 8)) & 255);
            }
            if ((control & 0xa000) != 0xa000 || (offset + size > 0x1a2 && (control & 64) == 0)) {
                eeprom.endTransfer();
            }
            return;
        }
        if (offset >= 0x100 && offset < 0x110) {
            syncEvent = true;
            flushTimers();
            int timer = (offset - 0x100) >>> 2;
            int base = 0x100 + timer * 4;
            int previous = get(registers, base + 2, 2);
            put(registers, offset, size, value);
            int mask = 1 << (timer + core * 4);
            if ((get(registers, base + 2, 2) & 128) != 0) timers |= mask;
            else timers &= ~mask;
            if ((previous & 0x80) == 0 && (get(registers, base + 2, 2) & 0x80) != 0) {
                timerCount[core][timer] = get(registers, base, 2);
                timerDivider[core][timer] = 0;
            }
            scheduleTimers();
            return;
        }
        int prevDmaControl = 0;
        int dmaChannel = -1;
        int dmaBase = 0;
        if (offset >= 0xb0 && offset < 0xe0) {
            dmaChannel = (offset - 0xb0) / 12;
            dmaBase = 0xb0 + dmaChannel * 12;
            prevDmaControl = get(registers, dmaBase + 8, 4);
        }
        put(registers, offset, size, value);
        if (offset <= 0x133 && offset + size > 0x132) {
            boolean enabled = (registers[0x133] & 64) != 0;
            if (core == 0) keypadIrq0 = enabled;
            else keypadIrq1 = enabled;
            checkKeys(core);
        }
        if (core == 0 && offset >= 0x280 && offset < 0x2c0) calculate(offset);
        if (core == 0 && offset >= 0x240 && offset <= 0x249) {
            video.mapBanks();
            io[1][0x240] = (byte) (((registers[0x242] & 135) == 130 ? 1 : 0)
                    | ((registers[0x243] & 135) == 130 ? 2 : 0));
        }
        if (core == 0 && offset == 0x304) registers[0x304] |= 1;
        if (core == 0 && offset >= 0x600 && offset + size == 0x604 && (registers[0x603] & 0xc0) != 0) requestInterrupt(0, 21);
        if (offset >= 0x210 && offset < 0x214) updateIrq(core);
        if (core == 0 && offset <= 0x247 && offset + size > 0x247) {
            int nextWram = registers[0x247] & 3;
            if (nextWram != wramControl) {
                wramControl = nextWram;
                arm7CodePages.invalidateAll();
            }
        }
        if (offset >= 0x204 && offset < 0x206 && core == 0) io[1][0x205] = registers[0x205];
        // Hardware DMA only starts on a 0 -> 1 rising edge of Enable (bit 31). NitroSDK MI_StopDma
        // clears start-mode bits while Enable is still 1 before clearing Enable; re-triggering on 1 -> 1
        // fires a spurious immediate DMA (corrupting memory right past Card DMA buffers).
        if (dmaChannel >= 0 && offset + size == dmaBase + 12 && prevDmaControl >= 0) {
            transferDma(core, dmaChannel, dmaBase, 0);
            if (core == 0) transferDma(0, dmaChannel, dmaBase, 7);
            if (cardRemaining[core] > 0) drainCardDma(core);
        }
        if (offset >= 0x1a4 && offset + size == 0x1a8) startCard(core);
    }

    private long readLong(int offset) {
        return Integer.toUnsignedLong(get(io[0], offset, 4)) | ((long) get(io[0], offset + 4, 4) << 32);
    }

    private void calculate(int offset) {
        if (offset >= 0x2b0) {
            long argument = readLong(0x2b8);
            if ((io[0][0x2b0] & 1) == 0) argument &= 0xffffffffL;
            long root = (long) Math.sqrt(argument >= 0 ? argument : (double) (argument >>> 1) * 2);
            if (root == 0x100000000L || Long.compareUnsigned(root * root, argument) > 0) root--;
            put(io[0], 0x2b4, 4, (int) root);
            return;
        }
        int mode = io[0][0x280] & 3;
        long a = readLong(0x290), b = readLong(0x298);
        io[0][0x281] = (byte) (b == 0 ? 64 : 0);
        if (mode == 0) a = (int) a;
        if (mode < 2) b = (int) b;
        long quotient = b == 0 ? (a < 0 ? 1 : -1) : a / b;
        if (mode == 0 && b == 0) quotient ^= 0xffffffff00000000L;
        long remainder = b == 0 ? a : a % b;
        put(io[0], 0x2a0, 4, (int) quotient);
        put(io[0], 0x2a4, 4, (int) (quotient >> 32));
        put(io[0], 0x2a8, 4, (int) remainder);
        put(io[0], 0x2ac, 4, (int) (remainder >> 32));
    }

    int cacheStalls() {
        int cycles = codeCache.stalls + dataCache.stalls;
        codeCache.stalls = dataCache.stalls = 0;
        return cycles;
    }

    int clocksUntilEvent(int max) {
        if (keypadIrq0 || keypadIrq1) return 1;
        int limit = Math.min(max, (dot < 1536 ? 1536 : 2130) - dot);
        if (timers != 0) {
            limit = Math.min(limit, Math.max(1, deadline - elapsed));
        }
        return limit;
    }

    boolean hasActiveTimers() { return timers != 0; }
    boolean hasCacheStalls() { return (codeCache.stalls | dataCache.stalls) != 0; }
    byte[] mainRam() { return main; }
    byte[] arm7Ram() { return arm7; }
    byte[] cacheAttributes() { return attributes; }
    int wramControl() { return wramControl; }

    void advanceClocks(int clocks) { advance(clocks); }

    void clock() { advance(1); }

    // While both cores wait for an IRQ, skip only up to the first timer or display event.
    int idle(int remaining) {
        int count = Math.min(remaining, (dot < 1536 ? 1536 : 2130) - dot);
        count = Math.min(count, deadline - elapsed);
        advance(count);
        return count;
    }

    // Account for elapsed time lazily up to a timer access or the next overflow.
    private void flushTimers() {
        if (elapsed == 0) return;
        if ((timers & 15) != 0) tick(0, elapsed);
        if ((timers & 240) != 0) tick(1, elapsed);
        elapsed = 0;
        scheduleTimers();
    }

    private void scheduleTimers() {
        deadline = Integer.MAX_VALUE;
        for (int mask = timers; mask != 0; mask &= mask - 1) {
            int index = Integer.numberOfTrailingZeros(mask);
            int core = index >> 2, timer = index & 3;
            int control = io[core][0x102 + timer * 4];
            if (timer > 0 && (control & 4) != 0) continue;
            int clocks = ((65536 - timerCount[core][timer]) << PRESCALE[control & 3]) - timerDivider[core][timer];
            deadline = Math.min(deadline, Math.max(1, clocks));
        }
    }

    private static final int[] PRESCALE = {0, 6, 8, 10};

    private void advance(int clocks) {
        if (timers != 0) {
            elapsed += clocks;
            if (elapsed >= deadline) flushTimers();
        }
        dot += clocks;
        if (dot == 1536) {
            for (int i = 0; i < 2; i++) {
                io[i][4] |= 2;
                if ((io[i][4] & 16) != 0) requestInterrupt(i, 1);
            }
            if (line < 192) triggerDma(0, 2);
        } else if (dot == 2130) {
            dot = 0;
            line = (line + 1) % 263;
            if (line == 192) video.onVBlank();
            for (int i = 0; i < 2; i++) {
                byte[] regs = io[i];
                put(regs, 6, 2, line);
                int status = get(regs, 4, 2) & ~7;
                if (line >= 192 && line < 262) status |= 1;
                if (line == ((status >>> 8) | ((status & 128) << 1))) status |= 4;
                put(regs, 4, 2, status);
                if ((status & 36) == 36) requestInterrupt(i, 2);
                if (line == 192) {
                    if ((status & 8) != 0) requestInterrupt(i, 0);
                    triggerDma(i, 1);
                }
            }
        }
        if (keypadIrq0) checkKeys(0);
        if (keypadIrq1) checkKeys(1);
    }

    private void checkKeys(int core) {
        int keyControl = get(io[core], 0x132, 2);
        int selected = keyControl & 0x3ff;
        int pressed = selected == 0 ? 0 : selected & ~keypad();
        boolean match = (keyControl & 0x4000) != 0 && selected != 0
                && ((keyControl & 0x8000) != 0 ? pressed == selected : pressed != 0);
        if (match && !keypadMatch[core]) requestInterrupt(core, 12);
        keypadMatch[core] = match;
    }

    private void tick(int core, int clocks) {
        boolean overflow = false;
        int active = timers >>> (core * 4) & 15;
        int previous = -1;
        for (; active != 0; active &= active - 1) {
            int timer = Integer.numberOfTrailingZeros(active);
            int offset = 0x100 + timer * 4;
            int control = io[core][offset + 2];
            int increments;
            if (timer > 0 && (control & 4) != 0) {
                increments = overflow && previous + 1 == timer ? 1 : 0;
            } else {
                int shift = PRESCALE[control & 3];
                int total = timerDivider[core][timer] + clocks;
                timerDivider[core][timer] = total & ((1 << shift) - 1);
                increments = total >>> shift;
            }
            previous = timer;
            overflow = false;
            timerCount[core][timer] += increments;
            if (timerCount[core][timer] >= 65536) {
                overflow = true;
                timerCount[core][timer] = get(io[core], offset, 2);
                if ((control & 0x40) != 0) requestInterrupt(core, 3 + timer);
            }
        }
    }

    private void triggerDma(int core, int event) {
        for (int i = 0; i < 4; i++) transferDma(core, i, 0xb0 + 12 * i, event);
    }

    private void transferDma(int core, int channel, int base, int event) {
        byte[] registers = io[core];
        int control = get(registers, base + 8, 4);
        if (control >= 0) return;
        if (dma || (core == 0 ? control >>> 27 & 7 : control >>> 28 & 3) != event) return;
        int size = (control & 0x04000000) != 0 ? 4 : 2;
        int source = get(registers, base, 4) & -size;
        int destination = get(registers, base + 4, 4) & -size;
        int sourceMode = (control >>> 23) & 3;
        int destinationMode = (control >>> 21) & 3;
        if (sourceMode == 3) throw new UnsupportedOperationException("Modo de origem DMA inválido no DS.");
        put(registers, base + 8, 4, control & 0x7fffffff);
        int limit = core == 0 ? 0x200000 : channel == 3 ? 0x10000 : 0x4000;
        int count = ((control - 1) & (limit - 1)) + 1;
        dma = true;
        try {
            for (int i = 0; i < count; i++) {
                write(core, destination, size, read(core, source, size));
                source += dmaStride(sourceMode, size);
                destination += dmaStride(destinationMode, size);
            }
        } finally {
            dma = false;
        }
        if (event != 0 && (control & 0x02000000) != 0) {
            put(registers, base, 4, source);
            if (destinationMode != 3) put(registers, base + 4, 4, destination);
            put(registers, base + 8, 4, control);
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
        if (command != 0 && command != 0x3c && command != 0xb7 && command != 0xb8 && command != 0x90 && command != 0x9f) {
            throw new UnsupportedOperationException(String.format("Comando do cartão DS ainda indisponível: %02x", command));
        }
        cardOffset[core] = command == 0 ? 0 : Integer.reverseBytes(get(registers, 0x1a9, 4));
        int block = (control >>> 24) & 7;
        cardRemaining[core] = (command == 0x3c || block == 0) ? 0 : block == 7 ? 4 : 0x100 << block;
        put(registers, 0x1a4, 4, cardRemaining[core] == 0 ? control & 0x7f7fffff : control | 0x00800000);
        if (cardRemaining[core] == 0) {
            if ((get(registers, 0x1a0, 2) & 0x4000) != 0) requestInterrupt(core, 19);
        } else {
            drainCardDma(core);
        }
    }

    private void drainCardDma(int core) {
        int event = core == 0 ? 5 : 2;
        while (cardRemaining[core] > 0) {
            int before = cardRemaining[core];
            triggerDma(core, event);
            if (cardRemaining[core] == before) break;
        }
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
        return switch (registers[0x1a8] & 255) {
            case 0xb8, 0x90 -> chipId();
            case 0x9f -> -1;
            default -> result;
        };
    }

    private void requestInterrupt(int core, int bit) {
        put(io[core], 0x214, 4, get(io[core], 0x214, 4) | (1 << bit));
        updateIrq(core);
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

    private static int queueFlags(int count) {
        return count == 0 ? 1 : count == 16 ? 2 : 0;
    }

    private void fifoError(int core) {
        put(io[core], 0x184, 2, get(io[core], 0x184, 2) | 0x4000);
    }

    static int get(byte[] bytes, int offset, int size) {
        if (offset >= 0 && offset <= bytes.length - size) {
            if (size == 4) return (int) LE_INT.get(bytes, offset);
            if (size == 2) return (short) LE_SHORT.get(bytes, offset) & 0xffff;
            if (size == 1) return bytes[offset] & 255;
        }
        int value = 0;
        int mask = bytes.length - 1;
        for (int i = 0; i < size; i++) value |= (bytes[(offset + i) & mask] & 255) << (i * 8);
        return value;
    }

    static void put(byte[] bytes, int offset, int size, int value) {
        if (offset >= 0 && offset <= bytes.length - size) {
            if (size == 4) {
                LE_INT.set(bytes, offset, value);
                return;
            }
            if (size == 2) {
                LE_SHORT.set(bytes, offset, (short) value);
                return;
            }
            if (size == 1) {
                bytes[offset] = (byte) value;
                return;
            }
        }
        int mask = bytes.length - 1;
        for (int i = 0; i < size; i++) bytes[(offset + i) & mask] = (byte) (value >>> (i * 8));
    }

    private static UnsupportedOperationException unmapped(int address) {
        return new UnsupportedOperationException(String.format("Endereço DS ainda indisponível: %08x", address));
    }

    void saveState(StateCodec.Writer out) {
        out.writeSparseBytes(main);
        out.writeSparseBytes(shared);
        out.writeSparseBytes(arm7);
        out.writeSparseBytes(itcm);
        out.writeSparseBytes(dtcm);
        out.writeBytes(io[0]);
        out.writeBytes(io[1]);
        for (int core = 0; core < 2; core++) {
            int count = fifoCount[core];
            out.writeInt(count);
            int head = fifoHead[core];
            int[] data = fifoData[core];
            for (int i = 0; i < count; i++) out.writeInt(data[(head + i) & 15]);
        }
        out.writeInts(fifoLast);
        for (int core = 0; core < 2; core++) out.writeInts(timerCount[core]);
        for (int core = 0; core < 2; core++) out.writeInts(timerDivider[core]);
        out.writeInts(cardOffset);
        out.writeInts(cardRemaining);
        out.writeInt(wramControl);
        out.writeBooleans(pending);
        out.writeBooleans(halted);
        out.writeBooleans(keypadMatch);
        out.writeInt(spiResponse);
        out.writeSparseInts(cp, 0);
        out.writeInt(line);
        out.writeInt(dot);
        out.writeInt(timers);
        out.writeInt(elapsed);
        out.writeInt(deadline);
        out.writeBoolean(dma);
        out.writeBoolean(keypadIrq0);
        out.writeBoolean(keypadIrq1);
        codeCache.saveState(out);
        dataCache.saveState(out);
        video.saveState(out);
        audio.saveState(out);
        serial.saveState(out);
        eeprom.saveState(out);
        wireless.saveState(out);
    }

    void loadState(StateCodec.Reader in) {
        in.readSparseBytes(main);
        in.readSparseBytes(shared);
        in.readSparseBytes(arm7);
        in.readSparseBytes(itcm);
        in.readSparseBytes(dtcm);
        in.readBytes(io[0]);
        in.readBytes(io[1]);
        for (int core = 0; core < 2; core++) {
            int count = in.readInt();
            if (count < 0 || count > 16) throw new IllegalArgumentException("Fila IPC DS inválida no estado salvo.");
            fifoHead[core] = 0;
            fifoCount[core] = count;
            int[] data = fifoData[core];
            for (int i = 0; i < count; i++) data[i] = in.readInt();
        }
        in.readInts(fifoLast);
        for (int core = 0; core < 2; core++) in.readInts(timerCount[core]);
        for (int core = 0; core < 2; core++) in.readInts(timerDivider[core]);
        in.readInts(cardOffset);
        in.readInts(cardRemaining);
        wramControl = in.readInt();
        in.readBooleans(pending);
        in.readBooleans(halted);
        in.readBooleans(keypadMatch);
        spiResponse = in.readInt();
        in.readSparseInts(cp, 0);
        line = in.readInt();
        dot = in.readInt();
        timers = in.readInt();
        elapsed = in.readInt();
        deadline = in.readInt();
        dma = in.readBoolean();
        keypadIrq0 = in.readBoolean();
        keypadIrq1 = in.readBoolean();
        syncEvent = false;
        mainCodePages.invalidateAll();
        arm7CodePages.invalidateAll();
        mapCacheRegions();
        dataBase = cp[0x910] & ~4095;
        dataSize = (cp[0x100] & 0x10000) == 0 ? 0 : tcmSize(cp[0x910]);
        instructionSize = (cp[0x100] & 0x40000) == 0 ? 0 : tcmSize(cp[0x911]);
        codeCache.loadState(in);
        dataCache.loadState(in);
        video.loadState(in);
        audio.loadState(in);
        serial.loadState(in);
        eeprom.loadState(in);
        wireless.loadState(in);
    }
}
