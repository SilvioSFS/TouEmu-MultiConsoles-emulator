package org.example.touemu.core;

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
import java.util.zip.CRC32;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

public final class RomLoader {
    private static final int KIB = 1024;
    private static final int MAX_ROM_BYTES = 128 * KIB * KIB;
    private static final int MAX_ZIP_ROM_BYTES = 64 * KIB * KIB;
    private static final int GBA_HEADER_BYTES = 0xC0;
    private static final int GB_HEADER_END = 0x150;
    private static final int NES_HEADER_BYTES = 16;
    private static final String INVALID_ZIP = "Arquivo .zip corrompido ou protegido por senha.";

    private RomLoader() {
    }

    public static RomImage load(Path path) throws IOException {
        Path source = path.toAbsolutePath();
        if (!Files.isRegularFile(source)) {
            throw new IOException("Arquivo de ROM ausente ou inválido.");
        }
        ConsoleType type = requireRomType(source.getFileName().toString());
        int headerSize = headerSize(type);
        long size = Files.size(source);
        if (size < headerSize) {
            throw new IOException("Cabeçalho de ROM truncado.");
        }
        if (size > MAX_ROM_BYTES) {
            throw new IOException("O arquivo de ROM excede o limite de 128 MiB.");
        }

        try (var input = new DataInputStream(Files.newInputStream(source))) {
            byte[] header = new byte[headerSize];
            input.readFully(header);
            validateHeader(type, header, size);

            byte[] rom = Arrays.copyOf(header, (int) size);
            input.readFully(rom, headerSize, rom.length - headerSize);
            if (input.read() != -1) {
                throw new IOException("O tamanho do arquivo de ROM mudou durante a leitura.");
            }
            return new RomImage(type, source, null, canonicalBytes(type, rom));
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
                if (!entry.isDirectory() && typeFromExtension(RomImage.baseName(name)) != null) {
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
        ConsoleType type = requireRomType(RomImage.baseName(entryName));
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
                throw new IOException("A ROM no arquivo .zip excede o limite de 64 MiB descompactados.");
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

        if (rom.length < headerSize(type)) {
            throw new IOException("Cabeçalho de ROM truncado.");
        }
        validateHeader(type, rom, rom.length);
        return new RomImage(type, source, entryName, canonicalBytes(type, rom));
    }

    private static String extensionOf(String name) {
        int separator = name.lastIndexOf('.');
        return separator < 0 ? "" : name.substring(separator).toLowerCase(Locale.ROOT);
    }

    private static ConsoleType typeFromExtension(String name) {
        return switch (extensionOf(name)) {
            case ".gba" -> ConsoleType.GBA;
            case ".gb", ".gbc" -> ConsoleType.GBC;
            case ".nes" -> ConsoleType.NES;
            case ".nds" -> ConsoleType.NDS;
            case ".z64", ".n64", ".v64" -> ConsoleType.N64;
            default -> null;
        };
    }

    private static ConsoleType requireRomType(String name) throws IOException {
        ConsoleType type = typeFromExtension(name);
        if (type == null) {
            throw new IOException("Use uma ROM com extensão .gba, .gb, .gbc, .nes, .nds, .z64, .n64 ou .v64.");
        }
        return type;
    }

    private static int headerSize(ConsoleType type) {
        return switch (type) {
            case GBA -> GBA_HEADER_BYTES;
            case GBC -> GB_HEADER_END;
            case NES -> NES_HEADER_BYTES;
            case NDS -> 0x160;
            case N64 -> 0x1000;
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
        }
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
