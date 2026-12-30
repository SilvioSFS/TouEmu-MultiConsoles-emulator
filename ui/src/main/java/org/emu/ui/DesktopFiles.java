// SPDX-License-Identifier: MIT
package org.emu.ui;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Properties;
import java.util.function.Consumer;

final class DesktopFiles {
    @FunctionalInterface
    interface Writer {
        void write(OutputStream output) throws IOException;
    }

    static Path directory() {
        return Path.of(System.getProperty("user.home"), ".emulador");
    }

    static Properties read(Path path) throws IOException {
        var properties = new Properties();
        try (var reader = Files.newBufferedReader(path)) {
            properties.load(reader);
        } catch (NoSuchFileException ignored) {
            // First run.
        } catch (IllegalArgumentException e) {
            throw new IOException("Configuração inválida em " + path, e);
        }
        return properties;
    }

    static synchronized Properties update(Path path, Consumer<Properties> change) throws IOException {
        Path target = path.toAbsolutePath();
        Files.createDirectories(target.getParent());
        Path lock = target.resolveSibling(target.getFileName() + ".lock");
        try (var channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var held = channel.lock()) {
            Properties properties = read(target);
            change.accept(properties);
            store(target, properties);
            return properties;
        }
    }

    private static void store(Path path, Properties properties) throws IOException {
        replace(path, output -> {
            var writer = new java.io.OutputStreamWriter(output, java.nio.charset.StandardCharsets.UTF_8);
            properties.store(writer, "TouEmu");
            writer.flush();
        });
    }

    static void replace(Path path, Writer writer) throws IOException {
        Path target = path.toAbsolutePath();
        Files.createDirectories(target.getParent());
        Path pending = Files.createTempFile(target.getParent(), ".touemu-", ".tmp");
        try {
            try (var output = new java.io.BufferedOutputStream(Files.newOutputStream(pending))) {
                writer.write(output);
            }
            try {
                Files.move(pending, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(pending, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private DesktopFiles() { }
}
