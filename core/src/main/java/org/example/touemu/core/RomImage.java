package org.example.touemu.core;

import java.nio.file.Path;
import java.util.Optional;

/** A validated cartridge image, including its original header. */
public final class RomImage {
    private final ConsoleType type;
    private final Path path;
    private final String zipEntry;
    private final byte[] bytes;

    // The loader hands over this array after it finishes reading the file.
    RomImage(ConsoleType type, Path path, String zipEntry, byte[] bytes) {
        this.type = type;
        this.path = path;
        this.zipEntry = zipEntry;
        this.bytes = bytes;
    }

    public ConsoleType type() {
        return type;
    }

    public Path path() {
        return path;
    }

    public String fileName() {
        return zipEntry == null ? path.getFileName().toString() : baseName(zipEntry);
    }

    public Optional<String> zipEntry() {
        return Optional.ofNullable(zipEntry);
    }

    static String baseName(String name) {
        return name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
    }

    public int size() {
        return bytes.length;
    }

    public byte[] bytes() {
        return bytes.clone();
    }
}
