// SPDX-License-Identifier: MIT
package org.emu.nds;

import org.emu.core.BootRom;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;

/** All components come from the same folder, including an optional desktop archive. */
record DsFirmware(BootRom arm7, BootRom arm9, BootRom flash, String report) {
    private enum Part {
        ARM7("BIOS ARM7", 16384, "biosnds7.rom", "bios7", "biosnds7", "biosarm7", "arm7bios", "ndsbios7",
                "nds7bios", "ndsarm7bios", "ndsbiosarm7", "nintendodsbiosarm7", "nintendodsarm7bios", "dsbios7", "biosds7"),
        ARM9("BIOS ARM9", 4096, "biosnds9.rom", "bios9", "biosnds9", "biosarm9", "arm9bios", "ndsbios9",
                "nds9bios", "ndsarm9bios", "ndsbiosarm9", "nintendodsbiosarm9", "nintendodsarm9bios", "dsbios9", "biosds9"),
        FLASH("Firmware", 262144, "firmware.bin", "firmware", "ndsfirmware", "firmwarends", "dsfirmware", "nintendodsfirmware");

        final String label;
        final int size;
        final String archiveName;
        final List<String> names;

        Part(String label, int size, String archiveName, String... names) {
            this.label = label;
            this.size = size;
            this.archiveName = archiveName;
            this.names = List.of(names);
        }

        String preferred() { return names.get(0) + ".bin"; }

        int priority(String name) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!lower.endsWith(".bin") && !lower.endsWith(".rom")) return -1;
            String base = lower.substring(0, lower.length() - 4).replaceAll("[ ._()-]", "");
            int index = names.indexOf(base);
            if (index < 0) return -1;
            if (name.equals(preferred())) return 0;
            return 1 + index * 2 + (lower.endsWith(".rom") ? 1 : 0);
        }
    }

    private record Candidate(Path path, int priority) {}

    static DsFirmware load(Path directory, NdsConsole.FirmwareArchive archive) throws IOException {
        if (Files.isRegularFile(directory)) {
            throw new IOException("Selecione a pasta das BIOS do DS ou extraia os arquivos em uma pasta. "
                    + "Caminho recebido — " + directory);
        }
        List<Path> entries = new ArrayList<>();
        try (var children = Files.newDirectoryStream(directory)) {
            for (Path child : children) entries.add(child);
        } catch (NoSuchFileException missing) {
            // Direct boot without firmware is supported for some cartridges.
        } catch (IOException e) {
            throw new IOException("Não foi possível ler a pasta do DS em " + directory + ". " + e.getMessage(), e);
        }

        var found = new EnumMap<Part, BootRom>(Part.class);
        List<String> messages = new ArrayList<>();
        boolean complete = true;
        for (Part part : Part.values()) {
            BootRom rom = find(part, entries, messages);
            boolean archived = false;
            if (rom == null || rom.status() != BootRom.Status.LOADED) {
                try {
                    var entry = archive.read(part.archiveName, part.size);
                    archived = entry.isPresent();
                    rom = entry.orElse(rom);
                } catch (IOException e) {
                    messages.add(part.label + " — " + e.getMessage());
                }
            }
            if (rom == null) rom = BootRom.load(directory.resolve(part.preferred()), part.size);
            found.put(part, rom);
            Path name = rom.path().orElseThrow().getFileName();
            if (rom.status() == BootRom.Status.LOADED) {
                String source = archived ? name + " / " + part.archiveName : name.toString();
                messages.add(part.label + " — " + source + " aceito (" + part.size + " bytes).");
            } else {
                complete = false;
                if (rom.status() == BootRom.Status.MISSING) {
                    messages.add(part.label + " ausente. Procure " + name + " (" + part.size + " bytes).");
                }
            }
        }
        messages.add("Pasta do DS — " + directory);
        if (!complete) {
            messages.add("Confira a pasta de firmware do DS em Arquivo > BIOS.");
        }
        return new DsFirmware(found.get(Part.ARM7), found.get(Part.ARM9), found.get(Part.FLASH), String.join("\n", messages));
    }

    private static BootRom find(Part part, List<Path> directory, List<String> messages) throws IOException {
        BootRom rejected = null;
        List<Candidate> candidates = new ArrayList<>();
        for (Path path : directory) {
            int priority = part.priority(path.getFileName().toString());
            if (priority >= 0) candidates.add(new Candidate(path, priority));
        }
        candidates.sort(Comparator.comparingInt(Candidate::priority).thenComparing(c -> c.path().toString()));
        for (Candidate candidate : candidates) {
            Path path = candidate.path();
            BootRom rom = BootRom.load(path, part.size);
            if (rom.status() == BootRom.Status.LOADED) return rom;
            if (rom.status() == BootRom.Status.MISSING) continue;
            if (rejected == null) rejected = rom;
            String reason = rom.status() == BootRom.Status.INVALID_SIZE
                    ? "tamanho inválido de " + rom.actualBytes() + " bytes. Esperado " + part.size + " bytes."
                    : "o caminho não corresponde a um arquivo regular.";
            messages.add(part.label + " — " + path + " ignorado, " + reason);
        }
        return rejected;
    }
}
