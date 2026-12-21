package org.example.touemu.n3ds;

import org.example.touemu.core.RomImage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/**
 * Clean-room Nintendo 3DS executable loader for .3dsx (full section + relocation + embedded RomFS
 * support per 3dbrew 3DSX Format) and unencrypted/decrypted NCCH ExeFS .code (including BLZ
 * backwards-LZSS decompression per 3dbrew ExeFS specification).
 */
public final class N3dsLoader {
    public record LoadResult(boolean loaded, int entryPoint, int codeBytes, String note) {}

    private N3dsLoader() { }

    public static LoadResult load(RomImage rom, N3dsCartridge cartridge, N3dsKeys keys,
                                  N3dsMemory mem, N3dsFileSystem fs) throws IOException {
        return switch (cartridge.format()) {
            case THREEDSX -> load3dsx(rom, mem, fs);
            case NCCH, NCSD, CIA -> loadNcchCode(rom, cartridge, keys, mem, fs);
        };
    }

    private static LoadResult load3dsx(RomImage rom, N3dsMemory mem, N3dsFileSystem fs) throws IOException {
        byte[] data = readAllBounded(rom, 64 * 1024 * 1024);
        if (data.length < 0x20 || data[0] != '3' || data[1] != 'D' || data[2] != 'S' || data[3] != 'X') {
            return new LoadResult(false, 0, 0, "Cabeçalho 3DSX inválido.");
        }
        ByteBuffer le = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int headerSize = le.getShort(4) & 0xFFFF;
        int relocHeaderSize = le.getShort(6) & 0xFFFF;
        int codeSegSize = le.getInt(12);
        int rodataSegSize = le.getInt(16);
        int dataSegSize = le.getInt(20); // includes bss!
        int bssSize = le.getInt(24);
        int dataFileSize = Math.max(0, dataSegSize - bssSize);

        int relocPos = headerSize;
        if (relocPos + 3 * relocHeaderSize > data.length) {
            // Minimal synthetic 3DSX without relocation headers: load raw code right after header.
            int codeOff = Math.min(headerSize, data.length);
            int avail = Math.min(codeSegSize, data.length - codeOff);
            if (avail <= 0) return new LoadResult(false, 0, 0, "3DSX sem seção de código.");
            mem.writeBytes(N3dsMemory.CODE_BASE, data, codeOff, avail);
            return new LoadResult(true, N3dsMemory.CODE_BASE, avail, "3DSX carregado em 0x00100000 (" + avail + " B).");
        }

        int[] absCount = new int[3];
        int[] relCount = new int[3];
        for (int s = 0; s < 3; s++) {
            absCount[s] = le.getInt(relocPos + s * relocHeaderSize);
            relCount[s] = le.getInt(relocPos + s * relocHeaderSize + 4);
        }

        int pos = relocPos + 3 * relocHeaderSize;
        int codeAddr = N3dsMemory.CODE_BASE;
        int rodataAddr = alignPage(codeAddr + Math.max(N3dsMemory.PAGE_SIZE, codeSegSize));
        int dataAddr = alignPage(rodataAddr + rodataSegSize);

        int codeAvail = Math.max(0, Math.min(codeSegSize, data.length - pos));
        mem.writeBytes(codeAddr, data, pos, codeAvail);
        pos += codeSegSize;

        int roAvail = Math.max(0, Math.min(rodataSegSize, data.length - pos));
        if (roAvail > 0) mem.writeBytes(rodataAddr, data, pos, roAvail);
        pos += rodataSegSize;

        int dataAvail = Math.max(0, Math.min(dataFileSize, data.length - pos));
        if (dataAvail > 0) mem.writeBytes(dataAddr, data, pos, dataAvail);
        pos += dataFileSize;
        if (bssSize > 0) mem.zeroRange(dataAddr + dataFileSize, bssSize);

        // Apply 3DSX relocations if present in the file
        int[] segBases = {codeAddr, rodataAddr, dataAddr};
        for (int s = 0; s < 3; s++) {
            pos = applyRelocations(data, pos, absCount[s], segBases[s], segBases, false, mem);
            pos = applyRelocations(data, pos, relCount[s], segBases[s], segBases, true, mem);
        }

        // Extended 3DSX header (headerSize >= 0x2C): embedded RomFS offset
        if (headerSize >= 0x2C) {
            int romFsOffset = le.getInt(0x28);
            if (romFsOffset > 0 && romFsOffset < data.length) {
                fs.mountRawRomFs(Arrays.copyOfRange(data, romFsOffset, data.length));
            }
        }
        return new LoadResult(true, codeAddr, codeAvail,
                "3DSX carregado em 0x00100000 (code=" + codeAvail + " B, rodata=" + roAvail
                        + " B, data=" + dataAvail + " B, bss=" + bssSize + " B).");
    }

    private static int applyRelocations(byte[] file, int pos, int count, int segAddr,
                                        int[] segBases, boolean relative, N3dsMemory mem) {
        if (count <= 0 || pos + count * 4 > file.length) return pos;
        ByteBuffer le = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN);
        int cursor = segAddr;
        for (int i = 0; i < count; i++) {
            int skip = le.getShort(pos) & 0xFFFF;
            int patch = le.getShort(pos + 2) & 0xFFFF;
            pos += 4;
            cursor += skip * 4;
            for (int p = 0; p < patch; p++) {
                int word = mem.read32(cursor);
                int subType = word & 0xF;
                int offset = word >>> 4;
                int target = translate3dsxOffset(offset, segBases);
                int patched = relative ? (target - cursor) : target;
                if (subType == 0) {
                    mem.write32(cursor, patched);
                } else if (subType == 1) {
                    mem.write32(cursor, (patched & 0x7FFF_FFFF) | (word & 0x8000_0000));
                }
                cursor += 4;
            }
        }
        return pos;
    }

    private static int translate3dsxOffset(int offset, int[] segBases) {
        int codeSpan = segBases[1] - segBases[0];
        if (offset < codeSpan) return segBases[0] + offset;
        int roSpan = segBases[2] - segBases[1];
        if (offset < codeSpan + roSpan) return segBases[1] + (offset - codeSpan);
        return segBases[2] + (offset - codeSpan - roSpan);
    }

    private static LoadResult loadNcchCode(RomImage rom, N3dsCartridge cartridge, N3dsKeys keys,
                                           N3dsMemory mem, N3dsFileSystem fs) throws IOException {
        if (cartridge.cryptoStatus() == N3dsCartridge.CryptoStatus.KEYS_MISSING) {
            return new LoadResult(false, 0, 0, "NCCH cifrado aguardando aes_keys.txt.");
        }
        long ncchOffset = findNcchOffset(rom, cartridge.format());
        if (ncchOffset < 0) return new LoadResult(false, 0, 0, "Partição NCCH 0 não localizada.");
        byte[] ncch = readSlice(rom, ncchOffset, 0x600);
        if (ncch.length < 0x200) return new LoadResult(false, 0, 0, "Cabeçalho NCCH truncado.");
        ByteBuffer le = ByteBuffer.wrap(ncch).order(ByteOrder.LITTLE_ENDIAN);
        long partitionId = le.getLong(0x108);
        int exHeaderSize = le.getInt(0x180);
        int flags7 = ncch[0x18F] & 0xFF;
        boolean noCrypto = (flags7 & 0x04) != 0;
        boolean fixedKey = (flags7 & 0x01) != 0;
        long exeFsOff = Integer.toUnsignedLong(le.getInt(0x1A0)) * 0x200L;
        long exeFsSize = Integer.toUnsignedLong(le.getInt(0x1A4)) * 0x200L;
        long romFsOff = Integer.toUnsignedLong(le.getInt(0x1B0)) * 0x200L;
        long romFsSize = Integer.toUnsignedLong(le.getInt(0x1B4)) * 0x200L;

        int textAddr = N3dsMemory.CODE_BASE;
        int bssSize = 0;
        boolean codeCompressed = false;
        byte[] primaryKey = null;
        if (!noCrypto) {
            primaryKey = fixedKey ? N3dsKeys.fixedZeroKey()
                    : (keys == null ? null : keys.deriveNcchKey(0x2C, Arrays.copyOfRange(ncch, 0, 16)));
            if (primaryKey == null) return new LoadResult(false, 0, 0, "Chave primária NCCH ausente.");
        }
        if (exHeaderSize > 0 && ncch.length >= 0x240) {
            byte[] exh = noCrypto
                    ? Arrays.copyOfRange(ncch, 0x200, Math.min(ncch.length, 0x600))
                    : N3dsKeys.decryptAesCtr(primaryKey, N3dsKeys.ncchSectionIv(partitionId, 1),
                    ncch, 0x200, Math.min(0x400, ncch.length - 0x200));
            if (exh.length >= 0x40) {
                ByteBuffer exhLe = ByteBuffer.wrap(exh).order(ByteOrder.LITTLE_ENDIAN);
                codeCompressed = (exh[0x0D] & 1) != 0;
                int declaredText = exhLe.getInt(0x10);
                if (declaredText != 0) textAddr = declaredText;
                bssSize = Math.max(0, Math.min(32 * 1024 * 1024, exhLe.getInt(0x3C)));
            }
        }
        if (exeFsOff == 0 || exeFsSize < 0x200 || exeFsSize > 32 * 1024 * 1024) {
            return new LoadResult(false, 0, 0, "ExeFS ausente ou maior que o limite experimental.");
        }
        byte[] exeFs = readSlice(rom, ncchOffset + exeFsOff, (int) exeFsSize);
        if (!noCrypto) {
            exeFs = N3dsKeys.decryptAesCtr(primaryKey, N3dsKeys.ncchSectionIv(partitionId, 2), exeFs, 0, exeFs.length);
        }
        ByteBuffer ef = ByteBuffer.wrap(exeFs).order(ByteOrder.LITTLE_ENDIAN);
        byte[] code = null;
        for (int i = 0; i < 10; i++) {
            int base = i * 16;
            if (base + 16 > exeFs.length) break;
            String name = new String(exeFs, base, 8, StandardCharsets.US_ASCII).replace("\0", "").trim();
            int off = ef.getInt(base + 8);
            int size = ef.getInt(base + 12);
            if (".code".equals(name) && size > 0 && 0x200 + off + size <= exeFs.length) {
                code = Arrays.copyOfRange(exeFs, 0x200 + off, 0x200 + off + size);
                break;
            }
        }
        if (code == null) return new LoadResult(false, 0, 0, "Entrada .code não encontrada na ExeFS.");
        if (codeCompressed) {
            byte[] dec = decompressBlz(code);
            if (dec != null) code = dec;
        }
        mem.writeBytes(textAddr, code, 0, code.length);
        if (bssSize > 0) {
            mem.zeroRange(alignPage(textAddr + code.length), bssSize);
        }
        if (romFsOff > 0 && romFsSize > 0 && noCrypto) {
            if (romFsSize <= 16 * 1024 * 1024 && !rom.isStreamed()) {
                fs.mountRawRomFs(readSlice(rom, ncchOffset + romFsOff, (int) romFsSize));
            } else {
                fs.mountStreamedRomFs(rom, ncchOffset + romFsOff, romFsSize);
            }
        }
        return new LoadResult(true, textAddr, code.length,
                "NCCH .code carregado em 0x" + Integer.toHexString(textAddr) + " (" + code.length + " B).");
    }

    /** Clean-room backwards LZSS (BLZ) decompressor used by 3DS ExeFS .code binaries. */
    public static byte[] decompressBlz(byte[] src) {
        if (src == null || src.length < 8) return null;
        ByteBuffer le = ByteBuffer.wrap(src).order(ByteOrder.LITTLE_ENDIAN);
        int extraSize = le.getInt(src.length - 4);
        int sizes = le.getInt(src.length - 8);
        int top = sizes & 0xFF_FFFF;
        int bottom = (sizes >>> 24) & 0xFF;
        if (bottom < 8 || top > src.length || extraSize < 0 || src.length + extraSize > 64 * 1024 * 1024) {
            return null;
        }
        byte[] out = new byte[src.length + extraSize];
        int copyPrefix = src.length - top;
        if (copyPrefix > 0) System.arraycopy(src, 0, out, 0, copyPrefix);
        int inPos = src.length - bottom;
        int outPos = out.length;
        int stop = src.length - top;
        while (inPos > stop && outPos > stop) {
            int flags = src[--inPos] & 0xFF;
            for (int bit = 0; bit < 8 && inPos > stop && outPos > stop; bit++) {
                if ((flags & 0x80) == 0) {
                    out[--outPos] = src[--inPos];
                } else {
                    if (inPos < stop + 2) return null;
                    int b1 = src[--inPos] & 0xFF;
                    int b2 = src[--inPos] & 0xFF;
                    int len = ((b1 >>> 4) & 0xF) + 3;
                    int disp = (((b1 & 0xF) << 8) | b2) + 3;
                    for (int k = 0; k < len && outPos > stop; k++) {
                        int srcIdx = outPos + disp - 1;
                        out[--outPos] = srcIdx < out.length ? out[srcIdx] : 0;
                    }
                }
                flags <<= 1;
            }
        }
        return out;
    }

    private static long findNcchOffset(RomImage rom, N3dsCartridge.Format format) throws IOException {
        if (format == N3dsCartridge.Format.NCCH) return 0;
        byte[] head = readSlice(rom, 0, 0x200);
        ByteBuffer le = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        if (format == N3dsCartridge.Format.NCSD) {
            return Integer.toUnsignedLong(le.getInt(0x120)) * 0x200L;
        }
        if (format == N3dsCartridge.Format.CIA && head.length >= 0x20) {
            long hdr = align64(Integer.toUnsignedLong(le.getInt(0)));
            long cert = align64(Integer.toUnsignedLong(le.getInt(8)));
            long tik = align64(Integer.toUnsignedLong(le.getInt(12)));
            long tmd = align64(Integer.toUnsignedLong(le.getInt(16)));
            return hdr + cert + tik + tmd;
        }
        return -1;
    }

    private static byte[] readAllBounded(RomImage rom, int maxBytes) throws IOException {
        return readSlice(rom, 0, (int) Math.min(rom.contentSize(), maxBytes));
    }

    private static byte[] readSlice(RomImage rom, long offset, int length) throws IOException {
        if (length <= 0) return new byte[0];
        if (!rom.isStreamed()) {
            byte[] all = rom.bytes();
            if (offset >= all.length) return new byte[0];
            int avail = (int) Math.min(length, all.length - offset);
            return Arrays.copyOfRange(all, (int) offset, (int) offset + avail);
        }
        try (FileChannel ch = FileChannel.open(rom.path(), StandardOpenOption.READ)) {
            if (offset >= ch.size()) return new byte[0];
            int avail = (int) Math.min(length, ch.size() - offset);
            ByteBuffer buf = ByteBuffer.allocate(avail);
            ch.position(offset);
            while (buf.hasRemaining() && ch.read(buf) >= 0) { }
            return buf.array();
        }
    }

    private static int alignPage(int value) {
        return (value + N3dsMemory.PAGE_MASK) & ~N3dsMemory.PAGE_MASK;
    }

    private static long align64(long v) { return (v + 63L) & ~63L; }
}
