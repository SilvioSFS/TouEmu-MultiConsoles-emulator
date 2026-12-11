package org.example.touemu.core;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;

/** A validated cartridge image, including its original header. */
public final class RomImage {
    private final ConsoleType type;
    private final Path path;
    private final String zipEntry;
    private final byte[] bytes;
    private volatile byte[] sha256;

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

    /** Hash of the cartridge bytes, irrespective of the filename or archive. */
    public byte[] sha256() {
        byte[] cached = sha256;
        if (cached != null) {
            return cached.clone();
        }
        try {
            byte[] computed = MessageDigest.getInstance("SHA-256").digest(bytes);
            sha256 = computed;
            return computed.clone();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponível no Java.", e);
        }
    }
}
