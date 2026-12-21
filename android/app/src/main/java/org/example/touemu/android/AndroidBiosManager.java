package org.example.touemu.android;

import org.example.touemu.core.BootRom;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.gamecube.GameCubeFirmware;
import org.example.touemu.n3ds.N3dsFirmware;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Manages imported BIOS and firmware files inside the app's private storage for GBA, GBC, DS and N64,
 * including automatic extraction of DS BIOS/firmware ZIP archives.
 */
final class AndroidBiosManager {
    static final int GBA_BIOS_BYTES = 16_384;
    static final int GBC_BIOS_BYTES = 2_304;
    static final int DS_BIOS9_BYTES = 4_096;
    static final int DS_BIOS7_BYTES = 16_384;
    static final int DS_FIRMWARE_BYTES = 262_144;
    static final int N64_PIF_BYTES = 1_984;

    private final Path root;

    AndroidBiosManager(Path root) {
        this.root = root;
    }

    Path gbaPath() { return root.resolve("gba_bios.bin"); }
    Path gbcPath() { return root.resolve("gbc_bios.bin"); }
    Path dsDirectory() { return root.resolve("nds"); }
    Path n64Directory() { return root.resolve("n64"); }
    Path gameCubeDirectory() { return root.resolve("gamecube"); }
    Path n3dsDirectory() { return root.resolve("n3ds"); }

    Path optionalPathFor(ConsoleType type) {
        return switch (type) {
            case GBA -> Files.isRegularFile(gbaPath()) ? gbaPath() : null;
            case GBC -> Files.isRegularFile(gbcPath()) ? gbcPath() : null;
            case NDS -> dsDirectory();
            case N64 -> n64Directory();
            case GAMECUBE -> gameCubeDirectory();
            case N3DS -> n3dsDirectory();
            case NES -> null;
        };
    }

    /** Imports a single BIOS file or (for DS/GameCube/3DS) a ZIP/keys bundle. */
    String importFile(ConsoleType type, Path source, String fileName) throws IOException {
        String lower = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        return switch (type) {
            case GBA -> copyValidated(source, gbaPath(), GBA_BIOS_BYTES, "BIOS do GBA");
            case GBC -> copyValidated(source, gbcPath(), GBC_BIOS_BYTES, "Boot ROM do GBC");
            case N64 -> copyValidated(source, n64Directory().resolve("pif.rom"), N64_PIF_BYTES, "PIF ROM do N64");
            case NDS -> importDsFile(source, lower);
            case GAMECUBE -> importGameCubeFile(source, lower);
            case N3DS -> importN3dsFile(source, lower);
            case NES -> "NES não usa BIOS externa.";
        };
    }

    private String importGameCubeFile(Path source, String lowerName) throws IOException {
        Files.createDirectories(gameCubeDirectory());
        if (lowerName.endsWith(".zip")) {
            Files.copy(source, gameCubeDirectory().resolve("GCN_BIOS.zip"), StandardCopyOption.REPLACE_EXISTING);
            GameCubeFirmware fw = GameCubeFirmware.inspect(gameCubeDirectory());
            if (!fw.hasAnyIpl()) {
                Files.deleteIfExists(gameCubeDirectory().resolve("GCN_BIOS.zip"));
                throw new IOException("Nenhum IPL.bin de 2 MiB encontrado no ZIP do GameCube.");
            }
            return "GCN_BIOS.zip importado para o GameCube.";
        }
        return copyValidated(source, gameCubeDirectory().resolve(lowerName.isEmpty() ? "IPL.bin" : lowerName),
                GameCubeFirmware.IPL_BYTES, "IPL do GameCube");
    }

    private String importN3dsFile(Path source, String lowerName) throws IOException {
        Files.createDirectories(n3dsDirectory());
        if (lowerName.endsWith(".zip")) {
            Path dest = n3dsDirectory().resolve("3ds.zip");
            Files.copy(source, dest, StandardCopyOption.REPLACE_EXISTING);
            N3dsFirmware fw = N3dsFirmware.inspect(n3dsDirectory());
            if (!fw.hasAnyAsset()) {
                Files.deleteIfExists(dest);
                throw new IOException("Nenhum boot9.bin, boot11.bin, aes_keys.txt ou seeddb.bin válido encontrado no ZIP do 3DS.");
            }
            return "Pacote 3ds.zip importado para o Nintendo 3DS.";
        }
        String target = lowerName.endsWith(".txt") ? "aes_keys.txt"
                : lowerName.contains("boot9") ? "boot9.bin"
                : lowerName.contains("boot11") ? "boot11.bin"
                : lowerName.contains("seeddb") ? "seeddb.bin" : lowerName;
        if (target.isEmpty()) throw new IOException("Arquivo 3DS não reconhecido (use 3ds.zip, aes_keys.txt, boot9.bin, boot11.bin ou seeddb.bin).");
        Files.copy(source, n3dsDirectory().resolve(target), StandardCopyOption.REPLACE_EXISTING);
        return "Importado para o 3DS: " + target;
    }

    private String importDsFile(Path source, String lowerName) throws IOException {
        Files.createDirectories(dsDirectory());
        if (lowerName.endsWith(".zip")) {
            int imported = 0;
            StringBuilder found = new StringBuilder();
            try (ZipFile zip = new ZipFile(source.toFile())) {
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (entry.isDirectory()) continue;
                    String target = dsTargetName(entry.getName(), entry.getSize());
                    if (target == null) continue;
                    try (InputStream in = zip.getInputStream(entry)) {
                        Files.copy(in, dsDirectory().resolve(target), StandardCopyOption.REPLACE_EXISTING);
                    }
                    if (imported++ > 0) found.append(", ");
                    found.append(target);
                }
            }
            if (imported == 0) {
                throw new IOException("Nenhum arquivo de BIOS/firmware do DS (4 KiB, 16 KiB ou 256 KiB) encontrado no ZIP.");
            }
            return "Importado para o DS: " + found;
        }
        long size = Files.size(source);
        String target = dsTargetName(lowerName, size);
        if (target == null) {
            throw new IOException("Arquivo do DS não reconhecido (" + size
                    + " bytes). Use bios9.bin (4 KiB), bios7.bin (16 KiB), firmware.bin (256 KiB) ou um .zip.");
        }
        Files.copy(source, dsDirectory().resolve(target), StandardCopyOption.REPLACE_EXISTING);
        return "Importado para o DS: " + target + " (" + size + " bytes).";
    }

    static String dsTargetName(String rawName, long size) {
        String name = rawName == null ? "" : rawName.toLowerCase(Locale.ROOT);
        if (size == DS_BIOS9_BYTES || name.contains("bios9") || name.contains("nds9")) {
            return size == DS_BIOS9_BYTES ? "bios9.bin" : null;
        }
        if (size == DS_BIOS7_BYTES || name.contains("bios7") || name.contains("nds7")) {
            return size == DS_BIOS7_BYTES ? "bios7.bin" : null;
        }
        if (size == DS_FIRMWARE_BYTES || name.contains("firmware")) {
            return size == DS_FIRMWARE_BYTES ? "firmware.bin" : null;
        }
        return null;
    }

    private String copyValidated(Path source, Path target, int expectedBytes, String label) throws IOException {
        long size = Files.size(source);
        if (size != expectedBytes) {
            throw new IOException(label + " precisa ter " + expectedBytes + " bytes (selecionado: " + size + " bytes).");
        }
        Files.createDirectories(target.getParent());
        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        return label + " importada (" + expectedBytes + " bytes).";
    }

    void clear(ConsoleType type) throws IOException {
        switch (type) {
            case GBA -> Files.deleteIfExists(gbaPath());
            case GBC -> Files.deleteIfExists(gbcPath());
            case N64 -> Files.deleteIfExists(n64Directory().resolve("pif.rom"));
            case NDS -> {
                Files.deleteIfExists(dsDirectory().resolve("bios9.bin"));
                Files.deleteIfExists(dsDirectory().resolve("bios7.bin"));
                Files.deleteIfExists(dsDirectory().resolve("firmware.bin"));
            }
            case GAMECUBE -> Files.deleteIfExists(gameCubeDirectory().resolve("GCN_BIOS.zip"));
            case N3DS -> {
                Files.deleteIfExists(n3dsDirectory().resolve("3ds.zip"));
                Files.deleteIfExists(n3dsDirectory().resolve("aes_keys.txt"));
                Files.deleteIfExists(n3dsDirectory().resolve("boot9.bin"));
                Files.deleteIfExists(n3dsDirectory().resolve("boot11.bin"));
                Files.deleteIfExists(n3dsDirectory().resolve("seeddb.bin"));
            }
            case NES -> { }
        }
    }

    String statusReport() {
        return "GBA BIOS (16 KiB): " + describe(gbaPath(), GBA_BIOS_BYTES) + "\n"
                + "GBC Boot ROM (2.304 B): " + describe(gbcPath(), GBC_BIOS_BYTES) + "\n"
                + "DS BIOS ARM9 (4 KiB): " + describe(dsDirectory().resolve("bios9.bin"), DS_BIOS9_BYTES) + "\n"
                + "DS BIOS ARM7 (16 KiB): " + describe(dsDirectory().resolve("bios7.bin"), DS_BIOS7_BYTES) + "\n"
                + "DS Firmware (256 KiB): " + describe(dsDirectory().resolve("firmware.bin"), DS_FIRMWARE_BYTES) + "\n"
                + "N64 PIF ROM (1.984 B): " + describe(n64Directory().resolve("pif.rom"), N64_PIF_BYTES) + "\n\n"
                + GameCubeFirmware.inspect(gameCubeDirectory()).summary() + "\n\n"
                + N3dsFirmware.inspect(n3dsDirectory()).summary();
    }

    private static String describe(Path path, int expectedBytes) {
        try {
            BootRom boot = BootRom.load(path, expectedBytes);
            return switch (boot.status()) {
                case LOADED -> "carregada";
                case MISSING -> "ausente (inicialização direta/HLE)";
                case INVALID_SIZE -> "tamanho inválido (" + boot.actualBytes() + " B)";
                default -> "inválida";
            };
        } catch (IOException e) {
            return "erro de leitura (" + e.getMessage() + ")";
        }
    }
}
