// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.ConsoleType;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.EnumMap;
import java.util.Map;
import java.util.Properties;

final class BiosSettings {
    private final Path home = Path.of(System.getProperty("user.home")).toAbsolutePath();
    private final Path config = home.resolve(".emulador/config.properties");
    private final Map<ConsoleType, Path> sessionDirectories = new EnumMap<>(ConsoleType.class);

    BiosSettings(String directoryOverride) {
        if (directoryOverride != null) {
            Path directory = resolve(directoryOverride, Path.of("").toAbsolutePath());
            sessionDirectories.put(ConsoleType.GBA, directory);
            sessionDirectories.put(ConsoleType.GBC, directory);
            sessionDirectories.put(ConsoleType.NDS, directory);
            sessionDirectories.put(ConsoleType.N64, directory);
            sessionDirectories.put(ConsoleType.GAMECUBE, directory);
            sessionDirectories.put(ConsoleType.N3DS, directory);
        }
    }

    synchronized Path firmwareDirectoryFor(ConsoleType type) throws IOException {
        if (!type.experimental()) throw new IllegalArgumentException("O console não usa uma pasta de firmware.");
        Path override = sessionDirectories.get(type);
        if (override != null) return override;
        String configured = readProperties().getProperty(key(type));
        if (configured != null && !configured.isBlank()) return resolve(configured, config.getParent());
        String launcher = System.getProperty("jpackage.app-path");
        if (launcher != null && !launcher.isBlank()) {
            Path executable = Path.of(launcher).toAbsolutePath();
            Path install = executable.getParent();
            // Linux installs bin/TouEmu, Windows installs TouEmu.exe at the root.
            if (executable.endsWith("bin/TouEmu")) install = install.getParent();
            return install.resolve("BIOS");
        }
        try {
            var source = BiosSettings.class.getProtectionDomain().getCodeSource();
            return directoryForCode(Path.of(source.getLocation().toURI()));
        } catch (URISyntaxException e) {
            throw new IOException("Não foi possível localizar a pasta BIOS do TouEmu.", e);
        }
    }

    static Path directoryForCode(Path code) {
        Path parent = code.toAbsolutePath().getParent();
        if (parent != null && parent.endsWith("ui/target")) return parent.resolve("../../BIOS").normalize();
        if (parent != null && code.toString().endsWith(".jar")) return parent.resolve("BIOS");
        return Path.of("BIOS").toAbsolutePath();
    }

    synchronized Path pathFor(ConsoleType type) throws IOException {
        Path sessionDirectory = sessionDirectories.get(type);
        if (sessionDirectory != null) {
            return findInDirectory(sessionDirectory, type);
        }
        String configured = readProperties().getProperty(key(type));
        if (configured != null && !configured.isBlank()) {
            return resolve(configured, config.getParent());
        }
        Path userPath = findInDirectory(config.getParent().resolve("bios"), type);
        if (mayExist(userPath)) {
            return userPath;
        }
        Path localPath = findInDirectory(Path.of("BIOS").toAbsolutePath(), type);
        return mayExist(localPath) ? localPath : userPath;
    }

    private static Path findInDirectory(Path directory, ConsoleType type) {
        Path archive = directory.resolve(switch (type) {
            case GBA -> "gba_bios.zip";
            case GBC -> "GBC Bios (gbc_bios.bin).zip";
            default -> throw new IllegalArgumentException("O console não usa este tipo de BIOS.");
        });
        return mayExist(archive) ? archive : directory.resolve(defaultFilename(type));
    }

    private static boolean mayExist(Path path) {
        return !Files.notExists(path);
    }

    synchronized Path expectedDirectory(ConsoleType type) throws IOException {
        if (type == ConsoleType.NES) {
            return firmwareDirectoryFor(ConsoleType.NDS);
        }
        if (type.experimental()) {
            return firmwareDirectoryFor(type);
        }
        Path p = pathFor(type);
        return p.getParent() != null ? p.getParent() : p;
    }

    /**
     * Points every firmware-folder console (DS, N64, GameCube, 3DS) to {@code folder} and also
     * binds GBA/GBC when matching BIOS files are present inside that same folder.
     */
    synchronized void selectSharedFolder(Path folder) throws IOException {
        Path normalized = resolve(folder.toString(), Path.of("").toAbsolutePath());
        for (ConsoleType type : new ConsoleType[]{ConsoleType.NDS, ConsoleType.N64, ConsoleType.GAMECUBE, ConsoleType.N3DS}) {
            select(type, normalized);
        }
        for (ConsoleType type : new ConsoleType[]{ConsoleType.GBA, ConsoleType.GBC}) {
            Path candidate = findInDirectory(normalized, type);
            if (Files.isRegularFile(candidate)) {
                select(type, candidate);
            }
        }
    }

    synchronized void select(ConsoleType type, Path path) throws IOException {
        Properties properties = readProperties();
        properties.setProperty(key(type), resolve(path.toString(), Path.of("").toAbsolutePath()).toString());

        Files.createDirectories(config.getParent());
        Path temporary = Files.createTempFile(config.getParent(), "config-", ".properties");
        try {
            try (var writer = Files.newBufferedWriter(temporary)) {
                properties.store(writer, "TouEmu");
            }
            try {
                Files.move(temporary, config, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, config, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
        sessionDirectories.remove(type);
    }

    private Properties readProperties() throws IOException {
        Properties properties = new Properties();
        try (var reader = Files.newBufferedReader(config)) {
            properties.load(reader);
        } catch (NoSuchFileException e) {
            return properties;
        } catch (IllegalArgumentException e) {
            throw new IOException("Configuração de BIOS inválida em " + config, e);
        }
        return properties;
    }

    private Path resolve(String value, Path base) {
        if (value.equals("~")) {
            return home;
        }
        if (value.startsWith("~/") || value.startsWith("~" + home.getFileSystem().getSeparator())) {
            return Path.of(home + value.substring(1)).normalize();
        }
        return base.resolve(value).normalize();
    }

    private static String key(ConsoleType type) {
        return switch (type) {
            case GBA -> "bios.gba";
            case GBC -> "bios.gbc";
            case NDS -> "firmware.nds.directory";
            case N64 -> "firmware.n64.directory";
            case GAMECUBE -> "firmware.gamecube.directory";
            case N3DS -> "firmware.n3ds.directory";
            default -> throw new IllegalArgumentException("O console não usa este tipo de BIOS.");
        };
    }

    private static String defaultFilename(ConsoleType type) {
        return switch (type) {
            case GBA -> "gba_bios.bin";
            case GBC -> "gbc_bios.bin";
            default -> throw new IllegalArgumentException("O console não usa este tipo de BIOS.");
        };
    }
}
