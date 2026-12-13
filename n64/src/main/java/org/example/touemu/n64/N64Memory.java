package org.example.touemu.n64;

import java.util.Arrays;

/** Big-endian physical bus for the CPU and the supported DMA engines. */
final class N64Memory {
    private static final int SRAM = 0x08000000;
    private static final int CART = 0x10000000;
    private static final int SP = 0x04000000;
    private static final int MI = 0x04300000;
    private static final int PI = 0x04600000;
    private static final int SI = 0x04800000;
    private static final int PIF_RAM = 0x1fc007c0;
    private final byte[] rdram = new byte[4 << 20];
    private final byte[] sp = new byte[8192];
    private final byte[] pifRam = new byte[64];
    final Pif pif = new Pif();
    private final byte[] rom;
    private final byte[] sram = new byte[32 << 10];
    static final int BATTERY_SIZE = (32 << 10) + 4 * N64Controller.PAK_SIZE;
    private final int[] pi = new int[13];
    private final int[] vi = new int[14];
    final N64Video video = new N64Video(rdram, vi);
    private final Rdp rdp = new Rdp(rdram);
    final N64Audio audio = new N64Audio(rdram, this::signalAudio);
    private int siAddress, siStatus, interrupts, interruptMask;
    private int spAddress, spDramAddress;
    private final Rsp rsp = new Rsp(this);

    N64Memory(byte[] rom) {
        this.rom = rom;
    }

    void reset() {
        for (byte[] bytes : new byte[][] {rdram, sp, pifRam}) Arrays.fill(bytes, (byte) 0);
        for (int[] registers : new int[][] {pi, vi}) Arrays.fill(registers, 0);
        siAddress = siStatus = interrupts = interruptMask = 0;
        spAddress = spDramAddress = 0;
        rsp.reset();
        pif.reset();
        rdp.reset();
        audio.reset();
        System.arraycopy(rom, 0, sp, 0, 4096);
    }

    byte[] batteryData() {
        byte[] result = Arrays.copyOf(sram, BATTERY_SIZE);
        for (int port = 0; port < 4; port++) pif.port(port).copyPak(result, sram.length + port * N64Controller.PAK_SIZE);
        return result;
    }

    void restoreBatteryData(byte[] data) {
        if (data.length != BATTERY_SIZE) throw new IllegalArgumentException("Tamanho inválido para o save do N64.");
        System.arraycopy(data, 0, sram, 0, sram.length);
        for (int port = 0; port < 4; port++) pif.port(port).restorePak(data, sram.length + port * N64Controller.PAK_SIZE);
    }

    long read(int address, int size) {
        if (size == 4 && isIo(address)) return Integer.toUnsignedLong(readRegister(address));
        long value = 0;
        for (int i = 0; i < size; i++) value = (value << 8) | readByte(address + i);
        return value;
    }

    void write(int address, int size, long value) {
        if (size == 4 && isIo(address)) {
            writeRegister(address, (int) value);
            return;
        }
        for (int i = 0; i < size; i++) writeByte(address + i, (int) (value >>> ((size - 1 - i) * 8)));
    }

    private int readByte(int address) {
        if (address >= 0 && address < rdram.length) return rdram[address] & 255;
        if (address >= SP && address < SP + sp.length) return sp[address - SP] & 255;
        if (address >= PIF_RAM && address < PIF_RAM + pifRam.length) return pifRam[address - PIF_RAM] & 255;
        if (address >= SRAM && address < SRAM + sram.length) return sram[address - SRAM] & 255;
        if (address >= CART && address - CART < rom.length) return rom[address - CART] & 255;
        throw unmapped(address);
    }

    private void writeByte(int address, int value) {
        if (address >= 0 && address < rdram.length) rdram[address] = (byte) value;
        else if (address >= SP && address < SP + sp.length) sp[address - SP] = (byte) value;
        else if (address >= PIF_RAM && address < PIF_RAM + pifRam.length) pifRam[address - PIF_RAM] = (byte) value;
        else if (address >= SRAM && address < SRAM + sram.length) sram[address - SRAM] = (byte) value;
        else throw unmapped(address);
    }

    private static boolean isIo(int address) {
        return address >= 0x04040000 && address < 0x04900000;
    }

    private int readRegister(int address) {
        if (address >= 0x04500000 && address < 0x04500018) return audio.read(address & 31);
        if (address >= 0x04100000 && address < 0x04100020) return rdp.read(address & 31);
        return switch (address) {
            case 0x04040000 -> spAddress;
            case 0x04040004 -> spDramAddress;
            case 0x04040010 -> rsp.status();
            case 0x04040014, 0x04040018 -> 0;
            case 0x04080000 -> rsp.pc();
            case MI + 4 -> 0x02020102;
            case MI + 8 -> interrupts;
            case MI + 12 -> interruptMask;
            case SI -> siAddress;
            case SI + 0x18 -> siStatus;
            default -> {
                int[] bank = bank(address);
                if (bank == null) throw unmapped(address);
                yield bank[(address & 0xff) >>> 2];
            }
        };
    }

    private void writeRegister(int address, int value) {
        if (address >= 0x04500000 && address < 0x04500018) {
            if (address == 0x0450000c) interrupts &= ~(1 << 2);
            else audio.write(address & 31, value);
            return;
        }
        if (address >= 0x04100000 && address < 0x04100020) {
            if (rdp.write(address & 31, value)) interrupts |= 1 << 5;
            return;
        }
        switch (address) {
            case 0x04040000 -> spAddress = value & 0x1ff8;
            case 0x04040004 -> spDramAddress = value & 0x00fffff8;
            case 0x04040008, 0x0404000c -> spDma(address == 0x04040008, value);
            case 0x04040010 -> {
                if ((value & 8) != 0) interrupts &= ~1;
                if ((value & 16) != 0) interrupts |= 1;
                rsp.command(value);
            }
            case 0x04080000 -> rsp.setPc(value);
            case MI -> {
                if ((value & 0x800) != 0) interrupts &= ~(1 << 5);
            }
            case MI + 12 -> {
                for (int bit = 0; bit < 6; bit++) {
                    if ((value & (1 << (bit * 2))) != 0) interruptMask &= ~(1 << bit);
                    if ((value & (2 << (bit * 2))) != 0) interruptMask |= 1 << bit;
                }
            }
            case PI + 8, PI + 12 -> piDma(address == PI + 12, value);
            case PI + 16 -> {
                if ((value & 2) != 0) {
                    pi[4] &= ~8;
                    interrupts &= ~(1 << 4);
                }
            }
            case SI -> siAddress = value & 0x00fffff8;
            case SI + 4, SI + 0x10 -> {
                if (value != PIF_RAM || siAddress > rdram.length - pifRam.length) throw unmapped(value);
                if (address == SI + 4) {
                    pif.execute(pifRam);
                    System.arraycopy(pifRam, 0, rdram, siAddress, pifRam.length);
                } else {
                    System.arraycopy(rdram, siAddress, pifRam, 0, pifRam.length);
                    pif.execute(pifRam);
                }
                siStatus |= 0x1000;
                interrupts |= 1 << 1;
            }
            case SI + 0x18 -> {
                siStatus &= ~0x1000;
                interrupts &= ~(1 << 1);
            }
            default -> {
                int[] bank = bank(address);
                if (bank == null) throw unmapped(address);
                bank[(address & 0xff) >>> 2] = value;
            }
        }
    }

    private void piDma(boolean toDram, int control) {
        int dram = pi[0] & 0x00fffffe;
        int address = pi[1] & ~1;
        int length = (control & 0xffffff) + 1;
        byte[] device = address >= CART && toDram ? rom : sram;
        int offset = address - (device == rom ? CART : SRAM);
        if (offset < 0 || length > device.length - offset || length > rdram.length - dram) throw unmapped(address);
        if (toDram) System.arraycopy(device, offset, rdram, dram, length);
        else System.arraycopy(rdram, dram, device, offset, length);
        pi[0] = dram + length;
        pi[1] = address + length;
        pi[4] |= 8;
        interrupts |= 1 << 4;
    }

    private void signalAudio() { interrupts |= 1 << 2; }

    void tick() {
        if (rsp.step()) interrupts |= 1;
    }

    private void spDma(boolean toSp, int control) {
        int length = ((control & 0xfff) | 7) + 1;
        int count = ((control >>> 12) & 255) + 1;
        int skip = (control >>> 20) & 0xff8;
        int dram = spDramAddress;
        if (dram + length * count + skip * (count - 1) > rdram.length) throw unmapped(dram);
        int bank = spAddress & 0x1000;
        int offset = spAddress & 0xfff;
        for (int block = 0; block < count; block++) {
            for (int i = 0; i < length; i++) {
                int index = bank | (offset & 0xfff);
                if (toSp) sp[index] = rdram[dram + i];
                else rdram[dram + i] = sp[index];
                offset++;
            }
            dram += length + skip;
        }
        spAddress = bank | (offset & 0xfff);
        spDramAddress = dram & 0x00ffffff;
    }

    private int[] bank(int address) {
        if (address >= PI && address < PI + pi.length * 4) return pi;
        if (address >= 0x04400000 && address < 0x04400000 + vi.length * 4) return vi;
        return null;
    }

    private static UnsupportedOperationException unmapped(int address) {
        return new UnsupportedOperationException(String.format("Endereço N64 ainda indisponível: %08x", address));
    }
}
