package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.RomImage;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.function.Consumer;

final class GameLibrary {
    record Entry(String id, ConsoleType console, String name, Path path, String zipEntry,
                 boolean favorite, long playedMillis, Instant opened) {
        String consoleLabel() {
            return switch (console) {
                case NDS -> "Nintendo DS · experimental";
                case N64 -> "Nintendo 64 · experimental";
                case GAMECUBE -> "GameCube · experimental";
                case N3DS -> "Nintendo 3DS · experimental";
                default -> console.name();
            };
        }

        boolean matches(String query) {
            return (name + " " + console + " " + consoleLabel()).toLowerCase(Locale.ROOT)
                    .contains(query.strip().toLowerCase(Locale.ROOT));
        }
    }

    private final Path file;
    private Properties entries;

    GameLibrary(Path file) throws IOException {
        this.file = file;
        entries = file == null ? new Properties() : DesktopFiles.read(file);
    }

    void opened(RomImage rom) throws IOException {
        String prefix = GameFiles.identifier(rom) + ".";
        update(properties -> {
            properties.setProperty(prefix + "console", rom.type().name());
            properties.setProperty(prefix + "name", rom.fileName());
            properties.setProperty(prefix + "path", rom.path().toAbsolutePath().toString());
            properties.setProperty(prefix + "zip", rom.zipEntry().orElse(""));
            properties.setProperty(prefix + "opened", Long.toString(System.currentTimeMillis()));
        });
    }

    void played(String id, long millis) throws IOException {
        String key = id + ".time";
        if (millis > 0 && entries.getProperty(id + ".path") != null) {
            update(properties -> properties.setProperty(key, Long.toString(value(properties, key) + millis)));
        }
    }

    void favorite(Entry entry, boolean favorite) throws IOException {
        update(properties -> properties.setProperty(entry.id() + ".favorite", Boolean.toString(favorite)));
    }

    void refresh() throws IOException {
        if (file != null) {
            entries = DesktopFiles.read(file);
        }
    }

    List<Entry> recent() {
        var keys = new LinkedHashSet<String>();
        for (String key : entries.stringPropertyNames()) {
            if (key.endsWith(".path")) {
                keys.add(key.substring(0, key.length() - 5));
            }
        }
        return keys.stream().map(this::entry).filter(java.util.Objects::nonNull)
                .sorted(Comparator.comparing(Entry::opened).reversed().thenComparing(Entry::name)).toList();
    }

    private Entry entry(String id) {
        String prefix = id + ".";
        try {
            String zip = entries.getProperty(prefix + "zip", "");
            return new Entry(id, ConsoleType.valueOf(entries.getProperty(prefix + "console", "")),
                    entries.getProperty(prefix + "name", id), Path.of(entries.getProperty(prefix + "path")),
                    zip.isEmpty() ? null : zip, Boolean.parseBoolean(entries.getProperty(prefix + "favorite")),
                    value(entries, prefix + "time"), Instant.ofEpochMilli(value(entries, prefix + "opened")));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static long value(Properties properties, String key) {
        try {
            return Math.max(0, Long.parseLong(properties.getProperty(key, "0")));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void update(Consumer<Properties> change) throws IOException {
        if (file == null) {
            change.accept(entries);
        } else {
            entries = DesktopFiles.update(file, change);
        }
    }
}
