// SPDX-License-Identifier: MIT
package org.emu.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

public final class NativeLibrary {
    private static final Set<String> LOADED = new HashSet<>();

    private NativeLibrary() {
    }

    /** Extracts and loads a library packaged as a resource (idempotent per library name). */
    public static synchronized void load(String libraryName) throws IOException {
        if (LOADED.contains(libraryName)) {
            return;
        }
        String name = System.mapLibraryName(libraryName);
        if ("Dalvik".equals(System.getProperty("java.vm.name"))) {
            try {
                System.loadLibrary(libraryName);
                LOADED.add(libraryName);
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
            LOADED.add(libraryName);
        } catch (LinkageError e) {
            throw new IOException("Não foi possível iniciar " + name + ": " + e.getMessage(), e);
        }
    }
}
