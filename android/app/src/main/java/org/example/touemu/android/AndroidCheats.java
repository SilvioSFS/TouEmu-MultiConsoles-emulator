package org.example.touemu.android;

import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.ExperimentalConsole;
import org.example.touemu.core.Memory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Loads, saves, validates and applies cheat codes for all five consoles on Android:
 * GBA/GBC (GameShark/Action Replay/CodeBreaker via mGBA), NES (Game Genie via binjnes),
 * and DS/N64 (per-frame RAM writes matching desktop ExperimentalCheats).
 */
final class AndroidCheats {
    record RamPatch(int address, int width, int value, boolean littleEndian) {
        private static final Pattern PAIR = Pattern.compile("([0-9a-fA-F]{8})[ \\t]+([0-9a-fA-F]{4}|[0-9a-fA-F]{8})");

        static RamPatch parse(ConsoleType console, String text) {
            var pair = PAIR.matcher(text.strip());
            if (!pair.matches()) throw invalid(text);
            int command = Integer.parseUnsignedInt(pair.group(1), 16);
            int value = Integer.parseUnsignedInt(pair.group(2), 16);
            if (console == ConsoleType.NDS && pair.group(2).length() == 8) {
                int width = switch (command >>> 28) {
                    case 0 -> 4;
                    case 1 -> 2;
                    case 2 -> 1;
                    default -> throw invalid(text);
                };
                int address = command & 0x0fffffff;
                if (address >= 0x02000000 && address <= 0x02400000 - width && (address & (width - 1)) == 0) {
                    return new RamPatch(address, width, value, true);
                }
            } else if (console == ConsoleType.N64 && pair.group(2).length() == 4) {
                int width = switch (command >>> 24) {
                    case 0x80, 0xa0 -> 1;
                    case 0x81, 0xa1 -> 2;
                    default -> throw invalid(text);
                };
                int offset = command & 0x00ffffff;
                if (offset <= 0x00400000 - width && (offset & (width - 1)) == 0) {
                    return new RamPatch(0x80000000 | offset, width, value, false);
                }
            } else if (console == ConsoleType.GAMECUBE && pair.group(2).length() == 8) {
                int width = switch (command >>> 24) {
                    case 0x00 -> 1;
                    case 0x02 -> 2;
                    case 0x04 -> 4;
                    default -> throw invalid(text);
                };
                int offset = command & 0x01ffffff;
                if (offset <= 0x01800000 - width && (offset & (width - 1)) == 0) {
                    return new RamPatch(0x80000000 | offset, width, value, false);
                }
            } else if (console == ConsoleType.N3DS && pair.group(2).length() == 8) {
                int width = switch (command >>> 28) {
                    case 0 -> 4;
                    case 1 -> 2;
                    case 2 -> 1;
                    default -> throw invalid(text);
                };
                int address = command & 0x0fffffff;
                if (address >= 0x00100000 && address <= 0x1f000000 - width && (address & (width - 1)) == 0) {
                    return new RamPatch(address, width, value, true);
                }
            }
            throw invalid(text);
        }

        void apply(Memory bus) {
            for (int byteIndex = 0; byteIndex < width; byteIndex++) {
                int shift = 8 * (littleEndian ? byteIndex : width - 1 - byteIndex);
                bus.write8(address + byteIndex, (value >>> shift) & 255);
            }
        }

        private static IllegalArgumentException invalid(String text) {
            return new IllegalArgumentException("Código incompatível: " + text);
        }
    }

    private List<RamPatch> activeRamPatches = List.of();

    static List<String> parseLines(String rawText) {
        if (rawText == null || rawText.isBlank()) return List.of();
        List<String> lines = new ArrayList<>();
        for (String line : rawText.split("\\R")) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#") && !trimmed.startsWith("//")) {
                lines.add(trimmed);
            }
        }
        return lines;
    }

    static String readFile(Path file) {
        if (file == null || !Files.isRegularFile(file)) return "";
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    static void writeFile(Path file, String text) throws IOException {
        if (file == null) return;
        String clean = text == null ? "" : text.strip();
        if (clean.isEmpty()) {
            Files.deleteIfExists(file);
            return;
        }
        Files.createDirectories(file.getParent());
        Files.writeString(file, clean + "\n", StandardCharsets.UTF_8);
    }

    /** Validates and installs cheat codes onto the active console (throws IllegalArgumentException on bad syntax). */
    void applyTo(Console console, String rawText) {
        List<String> lines = parseLines(rawText);
        if (console instanceof ExperimentalConsole) {
            List<RamPatch> patches = new ArrayList<>(lines.size());
            for (String line : lines) {
                patches.add(RamPatch.parse(console.type(), line));
            }
            activeRamPatches = List.copyOf(patches);
        } else {
            activeRamPatches = List.of();
            console.setCheats(lines);
        }
    }

    void applyFramePatches(Console console) {
        if (activeRamPatches.isEmpty() || !(console instanceof ExperimentalConsole experimental)) return;
        for (RamPatch patch : activeRamPatches) {
            patch.apply(experimental);
        }
    }

    void clear() {
        activeRamPatches = List.of();
    }

    int activeRamPatchCount() {
        return activeRamPatches.size();
    }
}
