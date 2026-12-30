// SPDX-License-Identifier: MIT
package org.emu.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Per-game compatibility and performance adjustment database loaded from bundled JSON
 * ({@code game-database.json}), using zero external dependencies so it works identically
 * in Maven desktop and Android Gradle builds.
 */
public final class GameDatabase {
    private static final String RESOURCE = "game-database.json";
    private static volatile List<Entry> cached;

    public record Entry(
            ConsoleType console,
            String gameId,
            String titleContains,
            String sha256,
            String name,
            int dsSaveCapacity,
            String n64SaveType,
            int recommendedFrameSkip,
            boolean preferNativeResolution,
            String notes
    ) {
        boolean matches(ConsoleType type, String id, String title, String hash) {
            if (console != null && type != console) return false;
            if (!sha256.isEmpty() && hash != null && sha256.equalsIgnoreCase(hash)) return true;
            if (!gameId.isEmpty() && id != null && gameId.equalsIgnoreCase(id.trim())) return true;
            if (!titleContains.isEmpty() && title != null
                    && title.toLowerCase(Locale.ROOT).contains(titleContains.toLowerCase(Locale.ROOT))) {
                return true;
            }
            return false;
        }
    }

    private GameDatabase() {
    }

    public static List<Entry> entries() {
        List<Entry> list = cached;
        if (list != null) return list;
        synchronized (GameDatabase.class) {
            if (cached != null) return cached;
            try (InputStream in = GameDatabase.class.getResourceAsStream(RESOURCE)) {
                if (in == null) {
                    cached = List.of();
                } else {
                    String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    cached = Collections.unmodifiableList(parseEntries(json));
                }
            } catch (IOException e) {
                cached = List.of();
            }
            return cached;
        }
    }

    public static Optional<Entry> lookup(ConsoleType console, String gameId, String title, String sha256) {
        for (Entry e : entries()) {
            if (e.matches(console, gameId, title, sha256)) {
                return Optional.of(e);
            }
        }
        return Optional.empty();
    }

    /** Convenience lookup for DS cartridge ROM bytes (extracts the 4-byte ASCII Game Code at offset 0x0C). */
    public static Optional<Entry> lookupDsRom(byte[] romBytes, String fileName) {
        String code = "";
        if (romBytes != null && romBytes.length >= 0x10) {
            code = new String(romBytes, 0x0C, 4, StandardCharsets.US_ASCII).trim();
        }
        return lookup(ConsoleType.NDS, code, fileName, null);
    }

    /** Parses a JSON array of flat objects without external libraries. */
    static List<Entry> parseEntries(String json) {
        List<Entry> out = new ArrayList<>();
        int n = json.length();
        int i = 0;
        while (i < n) {
            int objStart = json.indexOf('{', i);
            if (objStart < 0) break;
            int objEnd = findMatchingBrace(json, objStart);
            if (objEnd < 0) break;
            Map<String, String> fields = parseFlatObject(json.substring(objStart + 1, objEnd));
            Entry entry = toEntry(fields);
            if (entry != null) out.add(entry);
            i = objEnd + 1;
        }
        return out;
    }

    private static int findMatchingBrace(String s, int openIdx) {
        boolean inStr = false;
        boolean esc = false;
        int depth = 0;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
            } else if (c == '"') {
                inStr = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                if (--depth == 0) return i;
            }
        }
        return -1;
    }

    private static Map<String, String> parseFlatObject(String body) {
        Map<String, String> map = new HashMap<>();
        int i = 0;
        int n = body.length();
        while (i < n) {
            while (i < n && (Character.isWhitespace(body.charAt(i)) || body.charAt(i) == ',')) i++;
            if (i >= n || body.charAt(i) != '"') break;
            int[] next = new int[1];
            String key = readJsonString(body, i, next);
            i = next[0];
            while (i < n && Character.isWhitespace(body.charAt(i))) i++;
            if (i >= n || body.charAt(i) != ':') break;
            i++;
            while (i < n && Character.isWhitespace(body.charAt(i))) i++;
            if (i >= n) break;
            String val;
            if (body.charAt(i) == '"') {
                val = readJsonString(body, i, next);
                i = next[0];
            } else {
                int start = i;
                while (i < n && body.charAt(i) != ',' && !Character.isWhitespace(body.charAt(i))) i++;
                val = body.substring(start, i);
            }
            map.put(key, val);
        }
        return map;
    }

    private static String readJsonString(String s, int quoteStart, int[] endOut) {
        StringBuilder sb = new StringBuilder();
        int i = quoteStart + 1;
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') break;
            if (c == '\\' && i < s.length()) {
                char e = s.charAt(i++);
                switch (e) {
                    case '"', '\\', '/' -> sb.append(e);
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    default -> sb.append(e);
                }
            } else {
                sb.append(c);
            }
        }
        endOut[0] = i;
        return sb.toString();
    }

    private static Entry toEntry(Map<String, String> m) {
        String consoleStr = m.getOrDefault("console", "");
        if (consoleStr.isEmpty()) return null;
        ConsoleType console;
        try {
            console = ConsoleType.valueOf(consoleStr.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
        return new Entry(
                console,
                m.getOrDefault("gameId", ""),
                m.getOrDefault("titleContains", ""),
                m.getOrDefault("sha256", ""),
                m.getOrDefault("name", ""),
                parseInt(m.get("dsSaveCapacity"), 0),
                m.getOrDefault("n64SaveType", ""),
                parseInt(m.get("recommendedFrameSkip"), 0),
                "true".equalsIgnoreCase(m.getOrDefault("preferNativeResolution", "false")),
                m.getOrDefault("notes", "")
        );
    }

    private static int parseInt(String s, int fallback) {
        if (s == null || s.isEmpty()) return fallback;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
