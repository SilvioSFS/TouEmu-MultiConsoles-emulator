package org.example.touemu.ui;

import com.github.junrar.Archive;
import com.github.junrar.ArchiveOptions;
import com.github.junrar.exception.RarException;
import org.example.touemu.core.BootRom;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.BufferOverflowException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/** Read only the requested DS components, without extracting archive paths to disk. */
final class DsBiosArchive implements AutoCloseable {
    static final String NAME = "Nintendo DS Bios and Firmware.rar";
    private final Path path;
    private Archive archive;

    DsBiosArchive(Path directory) {
        path = directory.resolve(NAME);
    }

    Optional<BootRom> read(String name, int size) throws IOException {
        if (!Files.isRegularFile(path)) return Optional.empty();
        try {
            if (archive == null) {
                var options = ArchiveOptions.builder().maxDictionarySize(8 * 1024 * 1024).build();
                archive = new Archive(path.toFile(), options);
            }
            if (archive.getMainHeader() == null || archive.isPasswordProtected() || archive.getMainHeader().isMultiVolume()) {
                throw new IOException("Extraia os arquivos de " + NAME + " na pasta selecionada.");
            }
            var matches = archive.getFileHeaders().stream()
                    .filter(h -> !h.isDirectory() && name.equalsIgnoreCase(h.getFileName()))
                    .limit(2).toList();
            if (matches.isEmpty()) return Optional.empty();
            var entry = matches.get(0);
            if (matches.size() > 1 || entry.isSplitBefore() || entry.isSplitAfter()) {
                throw new IOException("Entrada duplicada ou dividida em " + NAME + " — " + name);
            }
            if (entry.getFullUnpackSize() != size) {
                throw new IOException(name + " em " + NAME + " tem tamanho inválido de "
                        + entry.getFullUnpackSize() + " bytes. Esperado " + size + " bytes.");
            }
            ByteBuffer buffer = ByteBuffer.allocate(size);
            archive.extractFile(entry, new OutputStream() {
                @Override public void write(int b) { buffer.put((byte) b); }
                @Override public void write(byte[] b, int off, int len) { buffer.put(b, off, len); }
            });
            if (buffer.hasRemaining()) throw new IOException(name + " incompleto em " + NAME + ".");
            return Optional.of(BootRom.fromBytes(path, buffer.array(), size));
        } catch (RarException | BufferOverflowException e) {
            throw new IOException("Não foi possível ler " + name + " em " + NAME + ". Confira o pacote.", e);
        }
    }

    @Override public void close() throws IOException {
        if (archive != null) archive.close();
    }
}
