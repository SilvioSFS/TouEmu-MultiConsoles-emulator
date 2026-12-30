// SPDX-License-Identifier: MIT
package org.emu.core;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

public final class RomLoader {
    private static final int KIB = 1024;
    private static final int MAX_ROM_BYTES = 128 * KIB * KIB;
    private static final long MAX_STREAMED_BYTES = 4L * KIB * KIB * KIB;
    private static final int STREAMED_HEADER_BYTES = 64 * KIB;
    private static final int MAX_ZIP_ROM_BYTES = 128 * KIB * KIB;
    private static final int GBA_HEADER_BYTES = 0xC0;
    private static final int GB_HEADER_END = 0x150;
    private static final int NES_HEADER_BYTES = 16;
    private static final int COPIER_PREFIX = 512;
    private static final int PROBE_BYTES = COPIER_PREFIX + 0x1000;
    private static final Map<String, ConsoleType> TYPES = Map.ofEntries(
            Map.entry(".gba", ConsoleType.GBA), Map.entry(".agb", ConsoleType.GBA),
            Map.entry(".gb", ConsoleType.GBC), Map.entry(".gbc", ConsoleType.GBC),
            Map.entry(".dmg", ConsoleType.GBC), Map.entry(".sgb", ConsoleType.GBC), Map.entry(".cgb", ConsoleType.GBC),
            Map.entry(".nes", ConsoleType.NES), Map.entry(".ines", ConsoleType.NES),
            Map.entry(".nds", ConsoleType.NDS), Map.entry(".srl", ConsoleType.NDS),
            Map.entry(".z64", ConsoleType.N64), Map.entry(".n64", ConsoleType.N64),
            Map.entry(".v64", ConsoleType.N64), Map.entry(".u64", ConsoleType.N64),
            Map.entry(".3ds", ConsoleType.N3DS), Map.entry(".cci", ConsoleType.N3DS),
            Map.entry(".cia", ConsoleType.N3DS), Map.entry(".cxi", ConsoleType.N3DS),
            Map.entry(".3dsx", ConsoleType.N3DS),
            Map.entry(".iso", ConsoleType.GAMECUBE), Map.entry(".gcm", ConsoleType.GAMECUBE),
            Map.entry(".ciso", ConsoleType.GAMECUBE), Map.entry(".gcz", ConsoleType.GAMECUBE),
            Map.entry(".rvz", ConsoleType.GAMECUBE), Map.entry(".dol", ConsoleType.GAMECUBE));
    private static final List<String> GENERIC = List.of(".bin", ".rom");
    private static final String INVALID_ZIP = "Arquivo .zip corrompido ou protegido por senha.";

    private RomLoader() {
    }

    public static RomImage load(Path path) throws IOException {
        Path source = path.toAbsolutePath();
        if (!Files.isRegularFile(source)) {
            throw new IOException("Arquivo de ROM ausente ou inválido.");
        }
        ConsoleType expected = expectedType(source.getFileName().toString());
        long size = Files.size(source);
        boolean canStream = expected == ConsoleType.N3DS || expected == ConsoleType.GAMECUBE;
        if (size > (canStream ? MAX_STREAMED_BYTES : MAX_ROM_BYTES)) {
            throw new IOException(canStream
                    ? "O arquivo excede o limite de 4 GiB."
                    : "O arquivo de ROM excede o limite de 128 MiB.");
        }

        try (var input = new DataInputStream(Files.newInputStream(source))) {
            int probeLen = (int) Math.min(size, size > MAX_ROM_BYTES ? STREAMED_HEADER_BYTES : PROBE_BYTES);
            byte[] header = new byte[probeLen];
            input.readFully(header);
            Format format = detect(expected, header, size);
            if (size > MAX_ROM_BYTES) {
                byte[] slice = format.offset() == 0 ? header : Arrays.copyOfRange(header, format.offset(), header.length);
                return new RomImage(format.type(), source, null, slice, size - format.offset(), true);
            }

            byte[] rom = Arrays.copyOfRange(header, format.offset(), (int) size);
            int copied = header.length - format.offset();
            input.readFully(rom, copied, rom.length - copied);
            if (input.read() != -1) {
                throw new IOException("O tamanho do arquivo de ROM mudou durante a leitura.");
            }
            return new RomImage(format.type(), source, null, canonicalBytes(format.type(), rom));
        } catch (EOFException exception) {
            throw new IOException("O tamanho do arquivo de ROM mudou durante a leitura.", exception);
        }
    }

    public static boolean isZip(Path path) {
        Path name = path.getFileName();
        return name != null && extensionOf(name.toString()).equals(".zip");
    }

    public static List<String> listZipEntries(Path path) throws IOException {
        List<String> names = new ArrayList<>();
        var seen = new HashSet<String>();
        try (var zip = new ZipFile(path.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                if (entry.isDirectory()) continue;
                String ext = extensionOf(RomImage.baseName(name));
                if (GENERIC.contains(ext)) {
                    if (entry.getSize() < NES_HEADER_BYTES || entry.getSize() > MAX_ZIP_ROM_BYTES) continue;
                    try (var input = zip.getInputStream(entry)) {
                        byte[] header = input.readNBytes(PROBE_BYTES);
                        if (probeGeneric(header, entry.getSize()) == null) continue;
                    }
                }
                if (TYPES.containsKey(ext) || GENERIC.contains(ext)) {
                    if (!seen.add(name)) {
                        throw new IOException("O arquivo .zip contém entradas de ROM com o mesmo caminho.");
                    }
                    names.add(name);
                }
            }
        } catch (ZipException | EOFException e) {
            throw new IOException(INVALID_ZIP, e);
        }
        if (names.isEmpty()) {
            throw new IOException("Nenhuma ROM compatível encontrada no arquivo .zip");
        }
        return List.copyOf(names);
    }

    public static RomImage loadZipEntry(Path path, String entryName) throws IOException {
        Path source = path.toAbsolutePath();
        ConsoleType expected = expectedType(RomImage.baseName(entryName));
        byte[] rom;
        try (var zip = new ZipFile(source.toFile())) {
            var entries = zip.stream().filter(entry -> entry.getName().equals(entryName)).limit(2)
                    .collect(java.util.stream.Collectors.toList());
            if (entries.isEmpty() || entries.get(0).isDirectory()) {
                throw new IOException("A ROM selecionada não está mais no arquivo .zip.");
            }
            if (entries.size() != 1) {
                throw new IOException("O arquivo .zip contém entradas de ROM com o mesmo caminho.");
            }

            var entry = entries.get(0);
            long size = entry.getSize();
            if (size > MAX_ZIP_ROM_BYTES) {
                throw new IOException("A ROM no arquivo .zip excede o limite de 128 MiB descompactados (extraia imagens grandes de disco/3DS antes de abrir).");
            }
            if (size < 0) {
                throw new ZipException("Tamanho descompactado ausente.");
            }
            rom = new byte[(int) size];
            try (var input = new DataInputStream(zip.getInputStream(entry))) {
                input.readFully(rom);
                if (input.read() != -1) {
                    throw new ZipException("Tamanho descompactado divergente.");
                }
            }
            var crc = new CRC32();
            crc.update(rom);
            if (crc.getValue() != entry.getCrc()) {
                throw new ZipException("CRC inválido.");
            }
        } catch (ZipException | EOFException e) {
            throw new IOException(INVALID_ZIP, e);
        }

        Format format = detect(expected, rom, rom.length);
        if (format.offset() != 0) rom = Arrays.copyOfRange(rom, format.offset(), rom.length);
        return new RomImage(format.type(), source, entryName, canonicalBytes(format.type(), rom));
    }

    private static String extensionOf(String name) {
        int separator = name.lastIndexOf('.');
        return separator < 0 ? "" : name.substring(separator).toLowerCase(Locale.ROOT);
    }

    public static List<String> extensions() {
        var extensions = new ArrayList<>(TYPES.keySet());
        extensions.addAll(GENERIC);
        extensions.add(".zip");
        extensions.sort(String::compareTo);
        return List.copyOf(extensions);
    }

    private static ConsoleType expectedType(String name) throws IOException {
        String ext = extensionOf(name);
        if (GENERIC.contains(ext)) return null;
        ConsoleType type = TYPES.get(ext);
        if (type == null) throw new IOException("Extensão de ROM incompatível. Formatos aceitos " + String.join(", ", extensions()));
        return type;
    }

    private record Format(ConsoleType type, int offset) {}

    private static Format detect(ConsoleType expected, byte[] header, long size) throws IOException {
        if (expected == null) {
            Format format = probeGeneric(header, size);
            if (format == null) throw new IOException("Nenhum cabeçalho de cartucho reconhecido no arquivo binário.");
            return format;
        }
        if (size < headerSize(expected)) throw new IOException("Cabeçalho de ROM truncado.");
        try {
            validateHeader(expected, header, size);
            return new Format(expected, 0);
        } catch (IOException original) {
            if (size < COPIER_PREFIX + headerSize(expected)) throw original;
            try {
                validateHeader(expected, withoutPrefix(header), size - COPIER_PREFIX);
                return new Format(expected, COPIER_PREFIX);
            } catch (IOException invalidPrefix) {
                throw original;
            }
        }
    }

    private static byte[] withoutPrefix(byte[] header) {
        return Arrays.copyOfRange(header, COPIER_PREFIX, Math.min(header.length, PROBE_BYTES));
    }

    private static Format probeGeneric(byte[] header, long size) {
        // Strong signatures first. Only consider a copier prefix if the original header fails.
        var candidates = List.of(ConsoleType.N3DS, ConsoleType.GAMECUBE, ConsoleType.N64,
                ConsoleType.NES, ConsoleType.NDS, ConsoleType.GBA, ConsoleType.GBC);
        for (int offset : new int[]{0, COPIER_PREFIX}) {
            if (header.length < offset + NES_HEADER_BYTES) break;
            byte[] bytes = offset == 0 ? header : withoutPrefix(header);
            for (ConsoleType type : candidates) {
                if (bytes.length < headerSize(type)) continue;
                try {
                    validateHeader(type, bytes, size - offset);
                    return new Format(type, offset);
                } catch (IOException invalid) {
                    // Try the next header without changing the original bytes.
                }
            }
        }
        return null;
    }

    private static int headerSize(ConsoleType type) {
        return switch (type) {
            case GBA -> GBA_HEADER_BYTES;
            case GBC -> GB_HEADER_END;
            case NES -> NES_HEADER_BYTES;
            case NDS -> 0x160;
            case N64 -> 0x1000;
            case GAMECUBE -> 0x40;
            case N3DS -> 0x20;
        };
    }

    private static void validateHeader(ConsoleType type, byte[] header, long size) throws IOException {
        switch (type) {
            case GBA -> validateGba(header);
            case GBC -> validateGb(header, size);
            case NES -> validateNes(header, size);
            case NDS -> validateNds(header, size);
            case N64 -> {
                if ((size & 3) != 0) {
                    throw new IOException("A ROM N64 deve conter palavras completas de 4 bytes.");
                }
                n64SwapMask(header);
            }
            case GAMECUBE -> validateGameCube(header, size);
            case N3DS -> validateN3ds(header, size);
        }
    }

    private static void validateGameCube(byte[] header, long size) throws IOException {
        if (header.length >= 0x20 && header[0] == 'C' && header[1] == 'I' && header[2] == 'S' && header[3] == 'O') {
            int blockSize = ByteBuffer.wrap(header, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if (blockSize < 32 * KIB || (blockSize & (blockSize - 1)) != 0 || size < 0x8000) {
                throw new IOException("Cabeçalho CISO de GameCube inválido.");
            }
            return;
        }
        if (header.length >= 0x20 && ByteBuffer.wrap(header, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() == 0xB10BC001) {
            int subType = ByteBuffer.wrap(header, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if (subType != 0) {
                throw new IOException("Imagem GCZ não corresponde a um disco de GameCube (subtipo " + subType + ").");
            }
            return;
        }
        if (header.length >= 0x20 && header[0] == 'R' && header[1] == 'V' && header[2] == 'Z' && header[3] == 1) {
            if (size < 0x100) {
                throw new IOException("Arquivo RVZ de GameCube truncado.");
            }
            return;
        }
        if (header.length >= 0x20 && ByteBuffer.wrap(header, 0x1C, 4).order(ByteOrder.BIG_ENDIAN).getInt() == 0xC2339F3D) {
            return;
        }
        if (header.length >= 0x100) {
            ByteBuffer be = ByteBuffer.wrap(header, 0, 0x100).order(ByteOrder.BIG_ENDIAN);
            int entry = be.getInt(0xE0);
            if ((entry & 0xFE00_0000) == 0x8000_0000) {
                boolean hasSec = false;
                for (int i = 0; i < 18; i++) {
                    int off = be.getInt(i * 4);
                    int addr = be.getInt(0x48 + i * 4);
                    int sz = be.getInt(0x90 + i * 4);
                    if (sz == 0) continue;
                    if (off >= 0x100 && sz > 0 && off + (long) sz <= size && (addr & 0xFE00_0000) == 0x8000_0000) {
                        hasSec = true;
                    } else {
                        hasSec = false;
                        break;
                    }
                }
                if (hasSec) return;
            }
        }
        throw new IOException("Cabeçalho de disco GameCube inválido (esperado ISO/GCM, CISO, GCZ, RVZ ou DOL).");
    }

    private static void validateN3ds(byte[] header, long size) throws IOException {
        if (header.length >= 0x20 && header[0] == '3' && header[1] == 'D' && header[2] == 'S' && header[3] == 'X') {
            int hdrSize = Short.toUnsignedInt(ByteBuffer.wrap(header, 4, 2).order(ByteOrder.LITTLE_ENDIAN).getShort());
            if (hdrSize < 0x20 || hdrSize > size) {
                throw new IOException("Cabeçalho 3DSX inválido.");
            }
            return;
        }
        if (header.length >= 0x200 && header[0x100] == 'N' && header[0x101] == 'C'
                && header[0x102] == 'S' && header[0x103] == 'D') {
            return;
        }
        if (header.length >= 0x200 && header[0x100] == 'N' && header[0x101] == 'C'
                && header[0x102] == 'C' && header[0x103] == 'H') {
            return;
        }
        if (header.length >= 0x20) {
            ByteBuffer le = ByteBuffer.wrap(header, 0, 0x20).order(ByteOrder.LITTLE_ENDIAN);
            int hdrSize = le.getInt(0);
            int type = Short.toUnsignedInt(le.getShort(4));
            long certSize = Integer.toUnsignedLong(le.getInt(8));
            long tikSize = Integer.toUnsignedLong(le.getInt(12));
            long tmdSize = Integer.toUnsignedLong(le.getInt(16));
            long contentSize = le.getLong(24);
            if (hdrSize == 0x2020 && type == 0 && certSize > 0 && tikSize > 0 && tmdSize > 0 && contentSize > 0
                    && align64(hdrSize) + align64(certSize) + align64(tikSize) + align64(tmdSize) <= size) {
                return;
            }
        }
        throw new IOException("Cabeçalho Nintendo 3DS inválido (esperado 3DS/CCI, CXI, CIA ou 3DSX).");
    }

    private static long align64(long value) {
        return (value + 63L) & ~63L;
    }

    private static void validateNds(byte[] header, long size) throws IOException {
        int crc = 0xFFFF;
        for (int offset = 0; offset < 0x15E; offset++) {
            crc ^= Byte.toUnsignedInt(header[offset]);
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc >>> 1) ^ ((crc & 1) == 0 ? 0 : 0xA001);
            }
        }
        ByteBuffer data = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        if (crc != Short.toUnsignedInt(data.getShort(0x15E))) {
            throw new IOException("CRC do cabeçalho NDS inválido.");
        }
        for (int section : new int[]{0x20, 0x30}) {
            long offset = Integer.toUnsignedLong(data.getInt(section));
            long length = Integer.toUnsignedLong(data.getInt(section + 12));
            if (offset < headerSize(ConsoleType.NDS) || length == 0 || offset + length > size) {
                throw new IOException("Seção " + (section == 0x20 ? "ARM9" : "ARM7") + " fora da ROM NDS.");
            }
        }
    }

    private static int n64SwapMask(byte[] header) throws IOException {
        return switch (ByteBuffer.wrap(header).getInt()) {
            case 0x80371240 -> 0;
            case 0x37804012 -> 1;
            case 0x12408037 -> 2;
            case 0x40123780 -> 3;
            default -> throw new IOException("Cabeçalho N64 inválido.");
        };
    }

    private static byte[] canonicalBytes(ConsoleType type, byte[] rom) throws IOException {
        if (type == ConsoleType.N64) {
            int mask = n64SwapMask(rom);
            if (mask != 0) {
                for (int i = 0; i < rom.length; i++) {
                    int other = i ^ mask;
                    if (i < other) {
                        byte value = rom[i];
                        rom[i] = rom[other];
                        rom[other] = value;
                    }
                }
            }
        }
        return rom;
    }

    private static void validateGba(byte[] header) throws IOException {
        int checksum = -0x19;
        for (int offset = 0xA0; offset <= 0xBC; offset++) {
            checksum -= Byte.toUnsignedInt(header[offset]);
        }
        if (Byte.toUnsignedInt(header[0xB2]) != 0x96 || header[0xBD] != (byte) checksum) {
            throw new IOException("Cabeçalho GBA inválido.");
        }
    }

    private static void validateGb(byte[] header, long size) throws IOException {
        int checksum = 0;
        for (int offset = 0x134; offset <= 0x14C; offset++) {
            checksum -= Byte.toUnsignedInt(header[offset]) + 1;
        }
        if (header[0x14D] != (byte) checksum) {
            throw new IOException("Checksum do cabeçalho GB/GBC inválido.");
        }

        int sizeCode = Byte.toUnsignedInt(header[0x148]);
        int expectedSize = switch (sizeCode) {
            case 0, 1, 2, 3, 4, 5, 6, 7, 8 -> (32 * KIB) << sizeCode;
            case 0x52 -> 72 * 16 * KIB;
            case 0x53 -> 80 * 16 * KIB;
            case 0x54 -> 96 * 16 * KIB;
            default -> throw new IOException("Código de tamanho GB/GBC inválido.");
        };
        if (size < expectedSize) {
            throw new IOException("A ROM GB/GBC está truncada segundo o tamanho no cabeçalho.");
        }
    }

    private static void validateNes(byte[] header, long size) throws IOException {
        if (header[0] != 'N' || header[1] != 'E' || header[2] != 'S' || header[3] != 0x1A) {
            throw new IOException("Assinatura iNES/NES 2.0 inválida.");
        }
        boolean nes2 = (header[7] & 0x0C) == 0x08;
        int sizeHighBits = nes2 ? Byte.toUnsignedInt(header[9]) : 0;
        long prgSize = nesRegionSize(Byte.toUnsignedInt(header[4]), sizeHighBits & 0x0F, 16 * KIB);
        long chrSize = nesRegionSize(Byte.toUnsignedInt(header[5]), sizeHighBits >>> 4, 8 * KIB);
        int trainerSize = (header[6] & 0x04) == 0 ? 0 : 512;
        if (prgSize == 0) {
            throw new IOException("O cabeçalho NES não declara ROM de programa (PRG).");
        }
        if (size < NES_HEADER_BYTES + trainerSize + prgSize + chrSize) {
            throw new IOException("A ROM NES está truncada segundo os tamanhos no cabeçalho.");
        }
    }

    private static long nesRegionSize(int low, int high, int unitBytes) throws IOException {
        if (high != 0x0F) {
            return ((high << 8) | low) * (long) unitBytes;
        }

        // NES 2.0 can encode a byte count as an exponent and an odd multiplier.
        int exponent = low >>> 2;
        if (exponent > 27) {
            throw new IOException("O cabeçalho NES 2.0 declara tamanho acima de 128 MiB.");
        }
        int multiplier = 2 * (low & 0x03) + 1;
        return (1L << exponent) * multiplier;
    }
}
