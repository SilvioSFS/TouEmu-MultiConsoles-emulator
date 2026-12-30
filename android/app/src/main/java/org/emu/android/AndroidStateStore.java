// SPDX-License-Identifier: MIT
package org.emu.android;

import org.emu.core.RomImage;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteOrder;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * Persistent save-state slots (slot 0 = auto.state, slots 1..5 = manual slots) with 120x80 ARGB
 * thumbnails and SHA-256 integrity checks, mirroring desktop GameFiles.
 */
final class AndroidStateStore {
    static final int SLOT_COUNT = 5;
    static final int THUMBNAIL_WIDTH = 120;
    static final int THUMBNAIL_HEIGHT = 80;
    private static final int MAGIC = 0x54455331; // "TES1"
    private static final int MAX_STATE_BYTES = 64 * 1024 * 1024;
    private static final String VERSION = "android-1";
    private static final String PLATFORM = System.getProperty("os.name", "android") + "/"
            + System.getProperty("os.arch", "arm64") + "/" + ByteOrder.nativeOrder();

    record Slot(Instant timestamp, int[] thumbnail) {}
    record State(Slot slot, byte[] data) {}

    private final Path root;

    AndroidStateStore(Path root) {
        this.root = root;
    }

    static String identifier(RomImage rom) {
        return HexFormat.of().formatHex(rom.sha256());
    }

    Path gameDirectory(RomImage rom) {
        return root.resolve(identifier(rom));
    }

    Path cheatsPath(RomImage rom) {
        return gameDirectory(rom).resolve("cheats.txt");
    }

    Path slotPath(RomImage rom, int slot) {
        if (slot < 0 || slot > SLOT_COUNT) {
            throw new IllegalArgumentException("Slot inválido: " + slot);
        }
        return gameDirectory(rom).resolve(slot == 0 ? "auto.state" : "slot" + slot + ".state");
    }

    boolean exists(RomImage rom, int slot) {
        return Files.isRegularFile(slotPath(rom, slot));
    }

    void delete(RomImage rom, int slot) throws IOException {
        Files.deleteIfExists(slotPath(rom, slot));
    }

    void save(RomImage rom, int slot, int[] thumbnail, byte[] state) throws IOException {
        if (thumbnail == null || thumbnail.length != THUMBNAIL_WIDTH * THUMBNAIL_HEIGHT
                || state == null || state.length == 0 || state.length > MAX_STATE_BYTES) {
            throw new IOException("Tamanho inválido para o estado.");
        }
        Path target = slotPath(rom, slot);
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.getParent(), ".touemu-state-", ".tmp");
        try {
            try (var stream = new DataOutputStream(Files.newOutputStream(tmp))) {
                stream.writeInt(MAGIC);
                stream.writeUTF(VERSION);
                stream.writeUTF(PLATFORM);
                stream.write(rom.sha256());
                stream.writeLong(System.currentTimeMillis());
                for (int pixel : thumbnail) {
                    stream.writeInt(pixel);
                }
                stream.writeInt(state.length);
                stream.write(digest(state));
                stream.write(state);
            }
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    Slot preview(RomImage rom, int slot) throws IOException {
        try (var stream = new DataInputStream(new BufferedInputStream(Files.newInputStream(slotPath(rom, slot))))) {
            return readHeader(stream, rom);
        }
    }

    State load(RomImage rom, int slot) throws IOException {
        try (var stream = new DataInputStream(new BufferedInputStream(Files.newInputStream(slotPath(rom, slot))))) {
            Slot header = readHeader(stream, rom);
            int size = stream.readInt();
            if (size <= 0 || size > MAX_STATE_BYTES) {
                throw new IOException("Tamanho inválido para o estado.");
            }
            byte[] expected = stream.readNBytes(32);
            byte[] state = stream.readNBytes(size);
            if (state.length != size || stream.read() != -1 || !MessageDigest.isEqual(expected, digest(state))) {
                throw new IOException("Estado incompleto ou corrompido.");
            }
            return new State(header, state);
        }
    }

    /** Nearest-neighbor downscale to 120x80 ARGB thumbnail without any platform UI dependency. */
    static int[] scaleThumbnail(int[] source, int sourceWidth, int sourceHeight) {
        int[] thumb = new int[THUMBNAIL_WIDTH * THUMBNAIL_HEIGHT];
        if (source == null || sourceWidth <= 0 || sourceHeight <= 0 || source.length < sourceWidth * sourceHeight) {
            Arrays.fill(thumb, 0xFF000000);
            return thumb;
        }
        for (int y = 0; y < THUMBNAIL_HEIGHT; y++) {
            int sy = y * sourceHeight / THUMBNAIL_HEIGHT;
            int srcRow = sy * sourceWidth;
            int dstRow = y * THUMBNAIL_WIDTH;
            for (int x = 0; x < THUMBNAIL_WIDTH; x++) {
                int sx = x * sourceWidth / THUMBNAIL_WIDTH;
                thumb[dstRow + x] = source[srcRow + sx];
            }
        }
        return thumb;
    }

    private static Slot readHeader(DataInputStream stream, RomImage rom) throws IOException {
        if (stream.readInt() != MAGIC || !stream.readUTF().equals(VERSION) || !stream.readUTF().equals(PLATFORM)
                || !Arrays.equals(stream.readNBytes(32), rom.sha256())) {
            throw new IOException("Estado incompatível com a ROM, o aparelho ou a versão do TouEmu.");
        }
        Instant timestamp = Instant.ofEpochMilli(stream.readLong());
        int[] thumbnail = new int[THUMBNAIL_WIDTH * THUMBNAIL_HEIGHT];
        for (int i = 0; i < thumbnail.length; i++) {
            thumbnail[i] = stream.readInt();
        }
        return new Slot(timestamp, thumbnail);
    }

    private static byte[] digest(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
