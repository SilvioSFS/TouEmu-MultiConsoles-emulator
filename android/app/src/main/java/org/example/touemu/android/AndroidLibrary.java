package org.example.touemu.android;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.RomImage;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;

/**
 * Persistent ROM library for Android: tracks recents, favorites, playtime, console filter,
 * search and either SAF content URIs or private app-managed ROM paths.
 */
final class AndroidLibrary {
    record Entry(String id, ConsoleType console, String name, String source, String zipEntry,
                 boolean favorite, long playedMillis, Instant opened) {
        String consoleLabel() {
            return switch (console) {
                case NDS -> "Nintendo DS";
                case N64 -> "Nintendo 64";
                case GAMECUBE -> "GameCube · exp.";
                case N3DS -> "Nintendo 3DS · exp.";
                default -> console.name();
            };
        }

        boolean matches(String query, ConsoleType filter, boolean favoritesOnly) {
            if (favoritesOnly && !favorite) return false;
            if (filter != null && console != filter) return false;
            if (query == null || query.isBlank()) return true;
            String needle = query.strip().toLowerCase(Locale.ROOT);
            return (name + " " + console.name() + " " + consoleLabel()).toLowerCase(Locale.ROOT).contains(needle);
        }

        String formattedPlaytime() {
            long totalMinutes = playedMillis / 60_000L;
            long hours = totalMinutes / 60L;
            long minutes = totalMinutes % 60L;
            if (hours > 0) return hours + "h " + minutes + "min";
            if (minutes > 0) return minutes + " min";
            return "< 1 min";
        }
    }

    private final Path file;
    private final Properties props = new Properties();

    AndroidLibrary(Path file) {
        this.file = file;
        load();
    }

    private synchronized void load() {
        props.clear();
        if (file == null || !Files.isRegularFile(file)) return;
        try (InputStream in = Files.newInputStream(file)) {
            props.load(in);
        } catch (IOException ignored) {
            // Keep empty library if unreadable.
        }
    }

    private synchronized void save() throws IOException {
        if (file == null) return;
        Path parent = file.getParent();
        if (parent != null) Files.createDirectories(parent);
        Path tmp = Files.createTempFile(parent, ".touemu-library-", ".tmp");
        try {
            try (OutputStream out = Files.newOutputStream(tmp)) {
                props.store(out, "TouEmu Android ROM library");
            }
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    synchronized String recordOpened(RomImage rom, String displayName, String source, String zipEntry) throws IOException {
        String id = AndroidStateStore.identifier(rom);
        String prefix = id + ".";
        props.setProperty(prefix + "console", rom.type().name());
        props.setProperty(prefix + "name", displayName == null || displayName.isBlank() ? rom.fileName() : displayName);
        props.setProperty(prefix + "source", source);
        props.setProperty(prefix + "zip", zipEntry == null ? "" : zipEntry);
        props.setProperty(prefix + "opened", Long.toString(System.currentTimeMillis()));
        save();
        return id;
    }

    synchronized void addPlaytime(String id, long millis) throws IOException {
        if (id == null || millis <= 0 || props.getProperty(id + ".source") == null) return;
        String key = id + ".time";
        props.setProperty(key, Long.toString(parseLong(props.getProperty(key, "0")) + millis));
        save();
    }

    synchronized void setFavorite(String id, boolean favorite) throws IOException {
        if (id == null || props.getProperty(id + ".source") == null) return;
        props.setProperty(id + ".favorite", Boolean.toString(favorite));
        save();
    }

    synchronized void remove(String id) throws IOException {
        if (id == null) return;
        String prefix = id + ".";
        props.stringPropertyNames().stream()
                .filter(k -> k.startsWith(prefix))
                .toList()
                .forEach(props::remove);
        save();
    }

    synchronized List<Entry> recent() {
        var ids = new LinkedHashSet<String>();
        for (String key : props.stringPropertyNames()) {
            if (key.endsWith(".source")) {
                ids.add(key.substring(0, key.length() - 7));
            }
        }
        return ids.stream()
                .map(this::entry)
                .filter(Objects::nonNull)
                .sorted(Comparator.comparing(Entry::opened).reversed().thenComparing(Entry::name))
                .toList();
    }

    synchronized List<Entry> query(String query, ConsoleType filter, boolean favoritesOnly) {
        return recent().stream()
                .filter(e -> e.matches(query, filter, favoritesOnly))
                .toList();
    }

    private Entry entry(String id) {
        String prefix = id + ".";
        try {
            String source = props.getProperty(prefix + "source");
            if (source == null || source.isBlank()) return null;
            ConsoleType console = ConsoleType.valueOf(props.getProperty(prefix + "console", ""));
            String zip = props.getProperty(prefix + "zip", "");
            return new Entry(
                    id,
                    console,
                    props.getProperty(prefix + "name", id),
                    source,
                    zip.isEmpty() ? null : zip,
                    Boolean.parseBoolean(props.getProperty(prefix + "favorite")),
                    parseLong(props.getProperty(prefix + "time", "0")),
                    Instant.ofEpochMilli(parseLong(props.getProperty(prefix + "opened", "0"))));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static long parseLong(String text) {
        try {
            return Math.max(0L, Long.parseLong(text.trim()));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
