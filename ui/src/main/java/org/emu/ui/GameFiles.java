// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.RomImage;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Properties;

final class GameFiles {
    static final int SLOT_COUNT = 5;
    static final int THUMBNAIL_WIDTH = 120;
    static final int THUMBNAIL_HEIGHT = 80;
    private static final int MAGIC = 0x54455331;
    private static final int MAX_STATE_BYTES = 64 * 1024 * 1024;
    private static final String PLATFORM = System.getProperty("os.name") + "/" + System.getProperty("os.arch")
            + "/" + ByteOrder.nativeOrder();
    private static final String VERSION = appVersion();

    record Slot(Instant timestamp, int[] thumbnail) { }
    record State(Slot slot, byte[] data) { }

    private final Path root;

    GameFiles(Path root) {
        this.root = root;
    }

    static String identifier(RomImage rom) {
        return HexFormat.of().formatHex(rom.sha256());
    }

    Path cheats(RomImage rom) {
        return root.resolve(identifier(rom)).resolve("cheats.txt");
    }

    private Path path(RomImage rom, int slot) {
        if (slot < 0 || slot > SLOT_COUNT) {
            throw new IllegalArgumentException("Slot inválido.");
        }
        return root.resolve(identifier(rom)).resolve(slot == 0 ? "auto.state" : "slot" + slot + ".state");
    }

    boolean exists(RomImage rom, int slot) {
        return Files.isRegularFile(path(rom, slot));
    }

    void save(RomImage rom, int slot, int[] thumbnail, byte[] state) throws IOException {
        if (thumbnail.length != THUMBNAIL_WIDTH * THUMBNAIL_HEIGHT || state.length == 0
                || state.length > MAX_STATE_BYTES) {
            throw new IOException("Tamanho inválido para o estado.");
        }
        DesktopFiles.replace(path(rom, slot), output -> {
            var stream = new DataOutputStream(output);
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
        });
    }

    private Slot readHeader(DataInputStream stream, RomImage rom) throws IOException {
        if (stream.readInt() != MAGIC || !stream.readUTF().equals(VERSION) || !stream.readUTF().equals(PLATFORM)
                || !Arrays.equals(stream.readNBytes(32), rom.sha256())) {
            throw new IOException("Estado incompatível com a ROM, o sistema ou a versão do TouEmu.");
        }
        Instant timestamp = Instant.ofEpochMilli(stream.readLong());
        int[] thumbnail = new int[THUMBNAIL_WIDTH * THUMBNAIL_HEIGHT];
        for (int i = 0; i < thumbnail.length; i++) {
            thumbnail[i] = stream.readInt();
        }
        return new Slot(timestamp, thumbnail);
    }

    Slot preview(RomImage rom, int slot) throws IOException {
        try (var stream = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(path(rom, slot))))) {
            return readHeader(stream, rom);
        }
    }

    State load(RomImage rom, int slot) throws IOException {
        try (var stream = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(path(rom, slot))))) {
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

    private static byte[] digest(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String appVersion() {
        try (var input = GameFiles.class.getResourceAsStream("/touemu-version.properties")) {
            var properties = new Properties();
            if (input != null) {
                properties.load(input);
            }
            return properties.getProperty("version", "desenvolvimento");
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
