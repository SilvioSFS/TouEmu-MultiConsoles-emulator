package org.example.touemu.n64;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.zip.CRC32;

/** Big-endian physical bus for the CPU and the supported DMA engines. */
final class N64Memory {
    private static final int SRAM = 0x08000000;
    private static final int CART = 0x10000000;
    private static final int SP = 0x04000000;
    static final int BOOTSTRAP = 0xa4000040;
    private static final int MI = 0x04300000;
    private static final int PI = 0x04600000;
    private static final int SI = 0x04800000;
    private static final int PIF_RAM = 0x1fc007c0;
    final int tv;
    private final int ticksPerLine;
    private final byte[] rdram = new byte[4 << 20];
    private final ByteBuffer words = ByteBuffer.wrap(rdram);
    private final byte[] sp = new byte[8192];
    private final byte[] pifRam = new byte[64];
    final Pif pif;
    private final byte[] rom;
    private final CartridgeSave save;
    static final int PAKS = 4 * N64Controller.PAK_SIZE;
    private final int[] pi = new int[13];
    private final int[] vi = new int[14];
    private final Rdp rdp = new Rdp(rdram, sp);
    final N64Video video = new N64Video(rdp, vi);
    final N64Audio audio;
    private int siAddress, siStatus, interrupts, interruptMask;
    private int lineTicks;
    private int spAddress, spDramAddress;
    private int semaphore;
    private final Rsp rsp = new Rsp(this, sp);

    N64Memory(byte[] rom, N64Console.SaveType type) {
        save = new CartridgeSave(type.capacity);
        pif = new Pif(save);
        this.rom = rom;
        tv = switch (rom[0x3e]) {
            case 'D', 'F', 'H', 'I', 'L', 'P', 'S', 'U', 'W', 'X', 'Y' -> 0;
            case 'B' -> 2;
            default -> 1;
        };
        ticksPerLine = tv == 0 ? 2995 : 2971;
        audio = new N64Audio(rdram, this::signalAudio, tv);
    }

    int reset() {
        for (byte[] bytes : new byte[][] {rdram, sp, pifRam}) Arrays.fill(bytes, (byte) 0);
        for (int[] registers : new int[][] {pi, vi}) Arrays.fill(registers, 0);
        siAddress = siStatus = interrupts = interruptMask = 0;
        lineTicks = 0;
        spAddress = spDramAddress = semaphore = 0;
        rsp.reset();
        pif.reset();
        rdp.reset();
        audio.reset();
        System.arraycopy(rom, 0, sp, 0, 4096);
        int entry = boot();
        rdp.copyFromCpu(0, rdram.length);
        return entry;
    }

    /** Emulate the hand-off to the program for standard IPL3 revisions only.
     * Custom bootstrap code (including test cartridges) runs in SP DMEM. */
    private int boot() {
        CRC32 crc = new CRC32();
        crc.update(rom, 0x40, 0xfc0);
        int cic = switch ((int) crc.getValue()) {
            case 0x6170a4a1 -> 6101;
            case 0x90bb6cb5 -> 6102;
            case 0x009e9ea3 -> 7102;
            case 0x0b050ee0 -> 6103;
            case 0x98bc2c86 -> 6105;
            case 0xacc8580a -> 6106;
            default -> 0;
        };
        if (cic == 0) return BOOTSTRAP;
        int header = ByteBuffer.wrap(rom).getInt(8);
        int entry = switch (cic) {
            case 6103 -> header - 0x100000;
            case 6106 -> header - 0x200000;
            case 7102 -> 0x80000480;
            default -> header;
        };
        int offset = entry & 0x1fffffff;
        int length = 1 << 20;
        if (rom.length < 0x1000 + length) {
            throw new UnsupportedOperationException("N64: programa inicial incompleto no cartucho.");
        }
        if (entry >>> 30 != 2 || (entry & 3) != 0 || offset > rdram.length - length) {
            throw new UnsupportedOperationException(String.format("N64: endereço de boot inválido %08x", entry));
        }
        System.arraycopy(rom, 0x1000, rdram, offset, length);
        words.putInt(0x300, tv);
        words.putInt(0x308, 0xb0000000);
        words.putInt(0x310, switch (cic) {
            case 6103, 6105 -> cic;
            case 6106 -> 6104;
            default -> 0;
        });
        words.putInt(cic == 6105 ? 0x3f0 : 0x318, rdram.length);
        return entry;
    }

    byte[] batteryData() {
        byte[] result = new byte[save.size() + PAKS];
        save.copyTo(result);
        for (int port = 0; port < 4; port++) pif.port(port).copyPak(result, save.size() + port * N64Controller.PAK_SIZE);
        return result;
    }

    void restoreBatteryData(byte[] data) {
        save.restore(data, data.length - PAKS);
        for (int port = 0; port < 4; port++) pif.port(port).restorePak(data, save.size() + port * N64Controller.PAK_SIZE);
    }

    int fetch(int address) {
        if (address > rdram.length - 4) return (int) read(address, 4);
        return words.getInt(address);
    }

    long read(int address, int size) {
        if (address >= 0 && address <= rdram.length - size) {
            if (size == 4) return Integer.toUnsignedLong(words.getInt(address));
            if (size == 8) return words.getLong(address);
        }
        if (address >= SRAM && address < SRAM + 0x20000) {
            long value = 0;
            for (int i = 0; i < size; i++) value = (value << 8) | save.read(address - SRAM, i);
            return value;
        }
        // PI domains for the absent 64DD return open bus on identification probes.
        if (size == 4 && address >= 0x05000000 && address < SRAM) {
            return Integer.toUnsignedLong((address & 0xffff) * 0x10001);
        }
        if (size == 4 && isIo(address)) return Integer.toUnsignedLong(readRegister(address));
        long value = 0;
        for (int i = 0; i < size; i++) value = (value << 8) | readByte(address + i);
        return value;
    }

    void write(int address, int size, long value) {
        if (address >= 0 && address <= rdram.length - size) {
            switch (size) {
                case 1 -> rdram[address] = (byte) value;
                case 2 -> words.putShort(address, (short) value);
                case 4 -> words.putInt(address, (int) value);
                case 8 -> words.putLong(address, value);
                default -> throw new IllegalArgumentException();
            }
            if (rdp.samples().length > 1) rdp.copyFromCpu(address, size);
            return;
        }
        if (size == 4 && address == SRAM + 0x10000 && save.flash()) {
            save.command((int) value);
            return;
        }
        if (size == 4 && isIo(address)) {
            writeRegister(address, (int) value);
            return;
        }
        for (int i = 0; i < size; i++) writeByte(address + i, (int) (value >>> ((size - 1 - i) * 8)));
    }

    private int readByte(int address) {
        if (address >= 0 && address < rdram.length) return rdram[address] & 255;
        // Software probes the unpopulated Expansion Pak area by writing and reading it back.
        if (address >= rdram.length && address < 0x00800000) return 0;
        if (address >= SP && address < SP + sp.length) return sp[address - SP] & 255;
        if (address >= PIF_RAM && address < PIF_RAM + pifRam.length) return pifRam[address - PIF_RAM] & 255;
        if (address >= CART && address - CART < rom.length) return rom[address - CART] & 255;
        throw unmapped(address);
    }

    private void writeByte(int address, int value) {
        if (address >= 0 && address < rdram.length) rdram[address] = (byte) value;
        else if (address >= rdram.length && address < 0x00800000) return;
        else if (address >= SP && address < SP + sp.length) {
            int offset = address - SP;
            sp[offset] = (byte) value;
            rsp.invalidateInstructions(offset, 1);
        }
        else if (address >= PIF_RAM && address < PIF_RAM + pifRam.length) pifRam[address - PIF_RAM] = (byte) value;
        else if (address >= SRAM && address < SRAM + 0x20000) save.write(address - SRAM, value);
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
            case 0x04040008, 0x0404000c -> 0xff8; // DMA already completed.
            case 0x04040010 -> rsp.status();
            case 0x0404001c -> {
                int previous = semaphore;
                semaphore = 1;
                yield previous;
            }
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
            case 0x0404001c -> semaphore = 0;
            case 0x04080000 -> rsp.setPc(value);
            case 0x04400010 -> interrupts &= ~8; // VI_CURRENT acknowledges the interrupt.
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
                    rdp.copyFromCpu(siAddress, pifRam.length);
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
        if (length > rdram.length - dram) throw unmapped(address);
        if (address >= CART && toDram && address - CART <= rom.length - length) {
            System.arraycopy(rom, address - CART, rdram, dram, length);
        } else if (address >= SRAM && address < SRAM + 0x20000 && length <= save.size()) {
            int offset = address - SRAM;
            for (int i = 0; i < length; i++) {
                if (toDram) rdram[dram + i] = (byte) save.read(offset, i);
                else save.write(offset + i, rdram[dram + i]);
            }
        } else throw unmapped(address);
        if (toDram) rdp.copyFromCpu(dram, length);
        pi[0] = dram + length;
        pi[1] = address + length;
        pi[4] |= 8;
        interrupts |= 1 << 4;
    }

    private void signalAudio() { interrupts |= 1 << 2; }

    boolean interruptPending() {
        return (interrupts & interruptMask) != 0;
    }

    int idle(int budget) {
        int ticks = budget & ~1;
        boolean scanning = (vi[6] & 1023) != 0;
        if (scanning) ticks = Math.min(ticks, (ticksPerLine - lineTicks - 1) & ~1);
        // Only the CPU is idle. Keep running SP, and finish the delay slot before taking an IRQ.
        for (int i = 0; i < ticks && (rsp.status() & 1) == 0; i += 2) {
            if (rsp.step()) interrupts |= 1;
            if (rsp.step()) interrupts |= 1;
            if (interruptPending()) ticks = i + 2;
        }
        if (scanning) lineTicks += ticks;
        return ticks;
    }

    void tick() {
        if (rsp.step()) interrupts |= 1;
        // Approximate scanline timing at one Count tick per interpreter step.
        int halfLines = vi[6] & 1023;
        if (halfLines != 0 && ++lineTicks >= ticksPerLine) {
            lineTicks = 0;
            vi[4] += 2;
            if (vi[4] >= halfLines) vi[4] = 0;
            if (vi[4] == (vi[3] & 1023)) interrupts |= 8;
        }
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
            for (int i = 0; i < length;) {
                offset &= 4095;
                int chunk = Math.min(length - i, 4096 - offset);
                if (toSp) {
                    System.arraycopy(rdram, dram + i, sp, bank + offset, chunk);
                    rsp.invalidateInstructions(bank + offset, chunk);
                }
                else System.arraycopy(sp, bank + offset, rdram, dram + i, chunk);
                i += chunk;
                offset += chunk;
            }
            if (!toSp) rdp.copyFromCpu(dram, length);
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
