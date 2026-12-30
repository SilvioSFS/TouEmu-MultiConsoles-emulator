// SPDX-License-Identifier: MIT
package org.emu.core;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;

/** A validated cartridge or disc image, including its original header. */
public final class RomImage {
    private final ConsoleType type;
    private final Path path;
    private final String zipEntry;
    private final byte[] bytes;
    private final long contentSize;
    private final boolean streamed;
    private volatile byte[] sha256;

    // The loader hands over this array after it finishes reading the file.
    RomImage(ConsoleType type, Path path, String zipEntry, byte[] bytes) {
        this(type, path, zipEntry, bytes, bytes.length, false);
    }

    RomImage(ConsoleType type, Path path, String zipEntry, byte[] bytes, long contentSize, boolean streamed) {
        this.type = type;
        this.path = path;
        this.zipEntry = zipEntry;
        this.bytes = bytes;
        this.contentSize = contentSize;
        this.streamed = streamed;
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

    /** Full size of the image in bytes (may exceed bytes().length for large streamed 3DS/GameCube files). */
    public long contentSize() {
        return contentSize;
    }

    /** True when the image exceeds the in-memory limit and bytes() holds only the validated header slice. */
    public boolean isStreamed() {
        return streamed;
    }

    public byte[] bytes() {
        return bytes.clone();
    }

    /** Hash of the cartridge bytes (or header + full size for large streamed images). */
    public byte[] sha256() {
        byte[] cached = sha256;
        if (cached != null) {
            return cached.clone();
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(bytes);
            if (streamed) {
                md.update(ByteBuffer.allocate(8).putLong(contentSize).array());
            }
            byte[] computed = md.digest();
            sha256 = computed;
            return computed.clone();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponível no Java.", e);
        }
    }
}
