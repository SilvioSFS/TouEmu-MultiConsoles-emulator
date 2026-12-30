// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.BootRom;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * Pure-JDK ZIP reader for optional Nintendo DS BIOS/firmware archives (replaces the former
 * non-OSI junrar/UnRAR dependency). Reads only the requested DS components in memory without
 * extracting paths to disk, and shows a clear guidance message if only a legacy {@code .rar}
 * package is present.
 */
final class DsBiosArchive implements AutoCloseable {
    static final String NAME = "Nintendo DS Bios and Firmware.zip";
    static final String LEGACY_RAR_NAME = "Nintendo DS Bios and Firmware.rar";
    private static final List<String> ZIP_CANDIDATES = List.of(
            NAME, "ds_bios.zip", "nds_bios.zip"
    );

    private final Path directory;
    private Path resolvedZip;
    private ZipFile archive;

    DsBiosArchive(Path directory) {
        this.directory = directory;
    }

    Optional<BootRom> read(String name, int size) throws IOException {
        Path zipPath = resolveZipPath();
        if (zipPath == null) {
            Path legacyRar = directory.resolve(LEGACY_RAR_NAME);
            if (Files.isRegularFile(legacyRar)) {
                throw new IOException("Pacotes .rar não são suportados (sem dependência UnRAR). "
                        + "Extraia bios7.bin, bios9.bin e firmware.bin de " + LEGACY_RAR_NAME
                        + " na pasta selecionada ou compacte-os em " + NAME + ".");
            }
            return Optional.empty();
        }
        try {
            if (archive == null) {
                archive = new ZipFile(zipPath.toFile());
            }
            List<String> acceptedNames = acceptedEntryNames(name);
            List<? extends ZipEntry> matches = archive.stream()
                    .filter(e -> !e.isDirectory() && isRootEntry(e.getName()) && matchesAny(e.getName(), acceptedNames))
                    .limit(2)
                    .toList();
            if (matches.isEmpty()) return Optional.empty();
            if (matches.size() > 1) {
                throw new IOException("Entrada duplicada em " + zipPath.getFileName() + " — " + name);
            }
            ZipEntry entry = matches.get(0);
            long entrySize = entry.getSize();
            if (entrySize >= 0 && entrySize != size) {
                throw new IOException(name + " em " + zipPath.getFileName() + " tem tamanho inválido de "
                        + entrySize + " bytes. Esperado " + size + " bytes.");
            }
            byte[] data = new byte[size];
            try (InputStream in = archive.getInputStream(entry)) {
                int total = 0;
                while (total < size) {
                    int n = in.read(data, total, size - total);
                    if (n < 0) {
                        throw new IOException(name + " incompleto em " + zipPath.getFileName() + ".");
                    }
                    total += n;
                }
                if (in.read() != -1) {
                    throw new IOException(name + " em " + zipPath.getFileName()
                            + " excede o tamanho esperado de " + size + " bytes.");
                }
            }
            return Optional.of(BootRom.fromBytes(zipPath, data, size));
        } catch (ZipException e) {
            throw new IOException("Não foi possível ler " + name + " em " + zipPath.getFileName() + ". Confira o pacote ZIP.", e);
        }
    }

    private Path resolveZipPath() {
        if (resolvedZip != null) return resolvedZip;
        for (String candidate : ZIP_CANDIDATES) {
            Path p = directory.resolve(candidate);
            if (Files.isRegularFile(p)) {
                resolvedZip = p;
                return p;
            }
        }
        return null;
    }

    private static boolean isRootEntry(String entryName) {
        return !entryName.contains("/") && !entryName.contains("\\") && !entryName.contains("..");
    }

    private static List<String> acceptedEntryNames(String requested) {
        String low = requested.toLowerCase(Locale.ROOT);
        if (low.equals("biosnds7.rom") || low.equals("bios7.bin")) {
            return List.of("bios7.bin", "biosnds7.rom");
        }
        if (low.equals("biosnds9.rom") || low.equals("bios9.bin")) {
            return List.of("bios9.bin", "biosnds9.rom");
        }
        return List.of(low);
    }

    private static boolean matchesAny(String entryName, List<String> accepted) {
        String low = entryName.toLowerCase(Locale.ROOT);
        for (String candidate : accepted) {
            if (low.equals(candidate)) return true;
        }
        return false;
    }

    @Override
    public void close() throws IOException {
        if (archive != null) {
            archive.close();
            archive = null;
        }
    }
}
