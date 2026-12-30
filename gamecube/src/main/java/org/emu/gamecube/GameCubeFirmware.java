// SPDX-License-Identifier: MIT
package org.emu.gamecube;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Discovers and validates Nintendo GameCube IPL BIOS files (2 MiB / 2,097,152 bytes),
 * supporting both loose IPL.bin variants and direct in-memory loading from BIOS/GCN_BIOS.zip
 * (USA/IPL.bin, EUR/IPL.bin, JAP/IPL.bin).
 */
public final class GameCubeFirmware {
    public static final int IPL_BYTES = 2 * 1024 * 1024;
    public static final int DSP_ROM_BYTES = 8 * 1024;
    public static final int DSP_COEF_BYTES = 4 * 1024;

    public enum Region { USA, EUR, JAP }
    public enum Status { LOADED, MISSING, INVALID }

    public record Entry(Region region, Status status, String source, long size, String detail) {}

    private static final List<String> ARCHIVE_NAMES = List.of("gcn_bios.zip", "gamecube_bios.zip", "gc_bios.zip");

    private final Path directory;
    private final Map<Region, Entry> entries;
    private final Map<Region, byte[]> images;
    private final byte[] dspRom;
    private final byte[] dspCoef;

    private GameCubeFirmware(Path directory, Map<Region, Entry> entries, Map<Region, byte[]> images,
                             byte[] dspRom, byte[] dspCoef) {
        this.directory = directory;
        this.entries = Map.copyOf(entries);
        this.images = images;
        this.dspRom = dspRom;
        this.dspCoef = dspCoef;
    }

    public static GameCubeFirmware inspect(Path directory) {
        Map<Region, Entry> map = new EnumMap<>(Region.class);
        Map<Region, byte[]> data = new EnumMap<>(Region.class);
        byte[] dspRom = null;
        byte[] dspCoef = null;

        if (directory != null && Files.isDirectory(directory)) {
            scanLooseFiles(directory, map, data);
            scanZipArchives(directory, map, data);
            dspRom = readExactFile(directory, "dsp_rom.bin", DSP_ROM_BYTES);
            dspCoef = readExactFile(directory, "dsp_coef.bin", DSP_COEF_BYTES);
        }

        for (Region region : Region.values()) {
            map.putIfAbsent(region, new Entry(region, Status.MISSING, "", 0,
                    "Ausente (esperado IPL.bin de 2 MiB ou GCN_BIOS.zip -> " + region + "/IPL.bin; usando boot HLE)."));
        }
        return new GameCubeFirmware(directory, map, data, dspRom, dspCoef);
    }

    private static byte[] readExactFile(Path dir, String name, int expectedBytes) {
        Path p = dir.resolve(name);
        if (!Files.isRegularFile(p)) return null;
        try {
            if (Files.size(p) != expectedBytes) return null;
            return Files.readAllBytes(p);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static void scanLooseFiles(Path directory, Map<Region, Entry> map, Map<Region, byte[]> data) {
        try (var stream = Files.list(directory)) {
            for (Path file : stream.filter(Files::isRegularFile).toList()) {
                String lower = file.getFileName().toString().toLowerCase(Locale.ROOT);
                if (!lower.endsWith(".bin") && !lower.endsWith(".rom")) continue;
                if (!lower.contains("ipl") && !lower.contains("gcn") && !lower.contains("gc_bios")) continue;
                Region region = inferRegion(lower);
                try {
                    long size = Files.size(file);
                    if (size == IPL_BYTES) {
                        byte[] bytes = Files.readAllBytes(file);
                        if (region != null) {
                            map.put(region, new Entry(region, Status.LOADED, file.getFileName().toString(), size,
                                    "Aceito (" + file.getFileName() + ", 2 MiB)."));
                            data.put(region, bytes);
                        } else {
                            // Generic IPL.bin applies to USA unless region-specific exists.
                            map.putIfAbsent(Region.USA, new Entry(Region.USA, Status.LOADED, file.getFileName().toString(), size,
                                    "Aceito (" + file.getFileName() + ", 2 MiB)."));
                            data.putIfAbsent(Region.USA, bytes);
                        }
                    } else {
                        Region target = region != null ? region : Region.USA;
                        map.putIfAbsent(target, new Entry(target, Status.INVALID, file.getFileName().toString(), size,
                                "Tamanho inválido em " + file.getFileName() + " (" + size + " bytes; esperado 2.097.152 bytes)."));
                    }
                } catch (IOException e) {
                    Region target = region != null ? region : Region.USA;
                    map.putIfAbsent(target, new Entry(target, Status.INVALID, file.getFileName().toString(), 0,
                            "Erro ao ler " + file.getFileName() + ": " + e.getMessage()));
                }
            }
        } catch (IOException ignored) { }
    }

    private static void scanZipArchives(Path directory, Map<Region, Entry> map, Map<Region, byte[]> data) {
        try (var stream = Files.list(directory)) {
            for (Path file : stream.filter(Files::isRegularFile).toList()) {
                String lower = file.getFileName().toString().toLowerCase(Locale.ROOT);
                if (!ARCHIVE_NAMES.contains(lower)) continue;
                try (ZipFile zip = new ZipFile(file.toFile())) {
                    var entries = zip.entries();
                    while (entries.hasMoreElements()) {
                        ZipEntry ze = entries.nextElement();
                        if (ze.isDirectory()) continue;
                        String nameLower = ze.getName().toLowerCase(Locale.ROOT);
                        if (!nameLower.endsWith("ipl.bin")) continue;
                        Region region = inferRegion(nameLower);
                        if (region == null) region = Region.USA;
                        if (data.containsKey(region)) continue;
                        long size = ze.getSize();
                        if (size == IPL_BYTES) {
                            try (InputStream in = zip.getInputStream(ze)) {
                                byte[] bytes = in.readNBytes(IPL_BYTES + 1);
                                if (bytes.length == IPL_BYTES) {
                                    String src = file.getFileName() + " → " + ze.getName();
                                    map.put(region, new Entry(region, Status.LOADED, src, size,
                                            "Aceito (" + src + ", 2 MiB)."));
                                    data.put(region, bytes);
                                }
                            }
                        } else {
                            String src = file.getFileName() + " → " + ze.getName();
                            map.putIfAbsent(region, new Entry(region, Status.INVALID, src, size,
                                    "Tamanho inválido em " + src + " (" + size + " bytes; esperado 2.097.152 bytes)."));
                        }
                    }
                } catch (IOException e) {
                    map.putIfAbsent(Region.USA, new Entry(Region.USA, Status.INVALID, file.getFileName().toString(), 0,
                            "ZIP inválido (" + file.getFileName() + "): " + e.getMessage()));
                }
            }
        } catch (IOException ignored) { }
    }

    private static Region inferRegion(String lower) {
        if (lower.contains("eur") || lower.contains("pal")) return Region.EUR;
        if (lower.contains("jap") || lower.contains("jpn") || lower.contains("ntsc-j")) return Region.JAP;
        if (lower.contains("usa") || lower.contains("ntsc-u")) return Region.USA;
        return null;
    }

    public Path directory() { return directory; }
    public Entry entry(Region region) { return entries.get(region); }
    public boolean hasAnyIpl() { return !images.isEmpty(); }
    public boolean hasRegion(Region region) { return images.containsKey(region); }
    public boolean hasDspRoms() { return dspRom != null && dspCoef != null; }
    public byte[] dspRomBytes() { return dspRom == null ? null : dspRom.clone(); }
    public byte[] dspCoefBytes() { return dspCoef == null ? null : dspCoef.clone(); }

    public byte[] iplBytes(Region preferred) {
        byte[] exact = images.get(preferred);
        if (exact != null) return exact.clone();
        for (Region r : Region.values()) {
            byte[] fallback = images.get(r);
            if (fallback != null) return fallback.clone();
        }
        return null;
    }

    public String summary() {
        StringBuilder sb = new StringBuilder();
        sb.append("Pasta GameCube: ").append(directory == null ? "(não configurada)" : directory);
        for (Region r : Region.values()) {
            Entry e = entries.get(r);
            sb.append("\n• IPL ").append(r).append(": ").append(e.detail());
        }
        sb.append("\n• DSP ROM/Coef (dsp_rom.bin / dsp_coef.bin): ")
                .append(hasDspRoms() ? "Aceitos (8 KiB + 4 KiB · prontos para DSP LLE futuro)."
                        : "Opcional — ausente (usando áudio DSP HLE).");
        return sb.toString();
    }
}
