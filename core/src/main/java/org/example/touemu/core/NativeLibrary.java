package org.example.touemu.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class NativeLibrary {
    private NativeLibrary() {
    }

    /** Extracts a library packaged as a resource. Call once per library. */
    public static void load(String libraryName) throws IOException {
        String name = System.mapLibraryName(libraryName);
        if ("Dalvik".equals(System.getProperty("java.vm.name"))) {
            try {
                System.loadLibrary(libraryName);
                return;
            } catch (LinkageError e) {
                throw new IOException("Não foi possível iniciar " + name + ": " + e.getMessage(), e);
            }
        }
        try (var resource = NativeLibrary.class.getResourceAsStream("native/" + name)) {
            if (resource == null) {
                throw new IOException("Biblioteca nativa indisponível neste sistema: " + name);
            }
            Path library = Files.createTempFile("touemu-", "-" + name);
            library.toFile().deleteOnExit();
            try (var output = Files.newOutputStream(library)) {
                resource.transferTo(output);
            }
            System.load(library.toAbsolutePath().toString());
        } catch (LinkageError e) {
            throw new IOException("Não foi possível iniciar " + name + ": " + e.getMessage(), e);
        }
    }
}
