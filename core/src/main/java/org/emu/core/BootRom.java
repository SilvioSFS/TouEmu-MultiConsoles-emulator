// SPDX-License-Identifier: MIT
package org.emu.core;

import java.io.EOFException;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Optional;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

public final class BootRom {
    public enum Status {
        LOADED, MISSING, INVALID_SIZE, INVALID_ARCHIVE, INVALID_CONTENT, NOT_REQUIRED
    }

    private final Status status;
    private final Path path;
    private final byte[] bytes;
    private final long actualBytes;
    private final int expectedBytes;

    private BootRom(Status status, Path path, byte[] bytes, long actualBytes, int expectedBytes) {
        this.status = status;
        this.path = path;
        this.bytes = bytes;
        this.actualBytes = actualBytes;
        this.expectedBytes = expectedBytes;
    }

    /** Bytes decoded by a platform-specific archive reader. */
    public static BootRom fromBytes(Path source, byte[] bytes, int expectedBytes) {
        if (bytes.length != expectedBytes) {
            return new BootRom(Status.INVALID_SIZE, source, null, bytes.length, expectedBytes);
        }
        return new BootRom(Status.LOADED, source, bytes.clone(), bytes.length, expectedBytes);
    }

    public static BootRom load(Path path, int expectedBytes) throws IOException {
        try {
            if (!Files.readAttributes(path, BasicFileAttributes.class).isRegularFile()) {
                return new BootRom(Status.INVALID_CONTENT, path, null, -1, expectedBytes);
            }
            try (var file = Files.newByteChannel(path)) {
                long size = file.size();
                if (size != expectedBytes) {
                    return new BootRom(Status.INVALID_SIZE, path, null, size, expectedBytes);
                }

                var input = Channels.newInputStream(file);
                byte[] bytes = input.readNBytes(expectedBytes);
                if (bytes.length != expectedBytes) {
                    return new BootRom(Status.INVALID_SIZE, path, null, bytes.length, expectedBytes);
                }
                if (input.read() != -1) {
                    long grownSize = file.size();
                    if (grownSize <= expectedBytes) {
                        throw new IOException("O tamanho da BIOS mudou durante a leitura: " + path);
                    }
                    return new BootRom(Status.INVALID_SIZE, path, null, grownSize, expectedBytes);
                }
                return new BootRom(Status.LOADED, path, bytes, bytes.length, expectedBytes);
            }
        } catch (NoSuchFileException e) {
            return new BootRom(Status.MISSING, path, null, -1, expectedBytes);
        }
    }

    public static BootRom load(Path path, String entryName, int expectedBytes) throws IOException {
        if (!path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip")) {
            return load(path, expectedBytes);
        }

        try {
            if (!Files.readAttributes(path, BasicFileAttributes.class).isRegularFile()) {
                return new BootRom(Status.INVALID_ARCHIVE, path, null, -1, expectedBytes);
            }
            return loadArchive(path, entryName, expectedBytes);
        } catch (NoSuchFileException e) {
            return new BootRom(Status.MISSING, path, null, -1, expectedBytes);
        } catch (ZipException | EOFException e) {
            return new BootRom(Status.INVALID_ARCHIVE, path, null, -1, expectedBytes);
        }
    }

    private static BootRom loadArchive(Path path, String entryName, int expectedBytes) throws IOException {
        try (var zip = new ZipFile(path.toFile())) {
            var matches = zip.stream()
                    .filter(entry -> !entry.isDirectory() && hasFilename(entry, entryName))
                    .limit(2)
                    .collect(java.util.stream.Collectors.toList());
            if (matches.size() != 1) {
                return new BootRom(Status.INVALID_ARCHIVE, path, null, -1, expectedBytes);
            }

            ZipEntry entry = matches.get(0);
            if (entry.getSize() != expectedBytes) {
                return new BootRom(Status.INVALID_SIZE, path, null, entry.getSize(), expectedBytes);
            }
            try (var input = zip.getInputStream(entry)) {
                byte[] bytes = input.readNBytes(expectedBytes + 1);
                CRC32 crc = new CRC32();
                crc.update(bytes);
                if (bytes.length != expectedBytes || crc.getValue() != entry.getCrc()) {
                    return new BootRom(Status.INVALID_ARCHIVE, path, null, -1, expectedBytes);
                }
                return new BootRom(Status.LOADED, path, bytes, bytes.length, expectedBytes);
            }
        }
    }

    private static boolean hasFilename(ZipEntry entry, String filename) {
        String name = entry.getName();
        return name.substring(name.lastIndexOf('/') + 1).equalsIgnoreCase(filename);
    }

    BootRom rejectedByCore() {
        return new BootRom(Status.INVALID_CONTENT, path, null, actualBytes, expectedBytes);
    }

    public static BootRom notRequired() {
        return new BootRom(Status.NOT_REQUIRED, null, null, -1, -1);
    }

    public Status status() {
        return status;
    }

    public Optional<Path> path() {
        return Optional.ofNullable(path);
    }

    public Optional<byte[]> bytes() {
        return bytes == null ? Optional.empty() : Optional.of(bytes.clone());
    }

    public long actualBytes() {
        return actualBytes;
    }

    public int expectedBytes() {
        return expectedBytes;
    }
}
