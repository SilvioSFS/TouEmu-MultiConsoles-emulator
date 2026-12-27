package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.FrameStageMetrics;
import org.example.touemu.core.RomImage;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * Persists and loads "cenas problemáticas" (save state + short description + last 10 seconds of
 * per-frame stage timings + optional recorded inputs) in a user data directory outside the Git
 * repository ({@code ~/.emulador/cenas-problematicas/}).
 */
final class ProblematicSceneStore {
    static final String MANIFEST_FILE = "scene.properties";
    static final String STATE_FILE = "state.bin";
    static final String FRAMES_CSV_FILE = "last10s_frames.csv";
    static final String INPUTS_CSV_FILE = "inputs.csv";

    private static final DateTimeFormatter DIR_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)
            .withZone(ZoneId.systemDefault());

    record SceneBundle(
            Path directory,
            String description,
            ConsoleType consoleType,
            Path romPath,
            String romZipEntry,
            String romFileName,
            String romSha256,
            double nativeFrameRate,
            String rendererLabel,
            Instant capturedAt,
            byte[] stateBytes,
            int[] recordedInputMasks
    ) { }

    private final Path rootDir;

    ProblematicSceneStore() {
        this(defaultDirectory());
    }

    ProblematicSceneStore(Path rootDir) {
        this.rootDir = rootDir;
    }

    static Path defaultDirectory() {
        return DesktopFiles.directory().resolve("cenas-problematicas");
    }

    Path rootDirectory() {
        return rootDir;
    }

    /**
     * Saves a problematic scene bundle atomically into a timestamped subdirectory under {@link #rootDir}.
     */
    Path save(
            RomImage rom,
            double nativeFrameRate,
            String rendererLabel,
            String description,
            byte[] stateBytes,
            FrameStageMetrics.Snapshot last10s
    ) throws IOException {
        if (rom == null || stateBytes == null || stateBytes.length == 0) {
            throw new IOException("ROM ou save state ausente para gravar a cena problemática.");
        }
        String cleanDesc = (description == null || description.isBlank())
                ? "Cena marcada (" + rom.type().name() + ")"
                : description.trim();
        Instant now = Instant.now();
        String slug = slugify(cleanDesc);
        String folderName = DIR_STAMP.format(now) + "_" + rom.type().name().toLowerCase(Locale.ROOT) + "_" + slug;
        Path dir = rootDir.resolve(folderName);
        int suffix = 2;
        while (Files.exists(dir)) {
            dir = rootDir.resolve(folderName + "_" + (suffix++));
        }
        Files.createDirectories(dir);

        // 1. Save state
        Files.write(dir.resolve(STATE_FILE), stateBytes);

        // 2. Last 10s per-frame timings CSV
        FrameStageMetrics.Summary summary = FrameStageMetrics.summarize(last10s);
        try (BufferedWriter csv = Files.newBufferedWriter(dir.resolve(FRAMES_CSV_FILE), StandardCharsets.UTF_8)) {
            FrameStageMetrics.writeCsv(last10s, csv);
        }

        // 3. Optional recorded input masks from the captured window (can be replaced or used for replay)
        boolean anyInput = false;
        for (int mask : last10s.inputMasks()) {
            if (mask != 0) {
                anyInput = true;
                break;
            }
        }
        if (anyInput) {
            try (BufferedWriter inCsv = Files.newBufferedWriter(dir.resolve(INPUTS_CSV_FILE), StandardCharsets.UTF_8)) {
                inCsv.write("frame,button_mask\n");
                for (int i = 0; i < last10s.count(); i++) {
                    inCsv.write(i + "," + last10s.inputMasks()[i] + "\n");
                }
            }
        }

        // 4. Scene metadata & culprit summary
        Properties props = new Properties();
        props.setProperty("version", "1");
        props.setProperty("description", cleanDesc);
        props.setProperty("console", rom.type().name());
        props.setProperty("rom.path", rom.path() != null ? rom.path().toAbsolutePath().toString() : "");
        if (rom.zipEntry().isPresent() && !rom.zipEntry().get().isBlank()) {
            props.setProperty("rom.zipEntry", rom.zipEntry().get());
        }
        props.setProperty("rom.fileName", rom.fileName());
        props.setProperty("rom.sha256", HexFormat.of().formatHex(rom.sha256()));
        props.setProperty("nativeFrameRate", String.format(Locale.ROOT, "%.4f", nativeFrameRate));
        props.setProperty("renderer", rendererLabel != null ? rendererLabel : "desconhecido");
        props.setProperty("capturedAt", now.toString());
        props.setProperty("last10s.frames", Integer.toString(summary.frameCount()));
        props.setProperty("last10s.avgFps", String.format(Locale.ROOT, "%.2f", summary.avgFps()));
        props.setProperty("last10s.onePercentLowFps", String.format(Locale.ROOT, "%.2f", summary.onePercentLowFps()));
        props.setProperty("last10s.p99Ms", String.format(Locale.ROOT, "%.2f", summary.p99FrameMs()));
        props.setProperty("last10s.maxMs", String.format(Locale.ROOT, "%.2f", summary.maxFrameMs()));
        props.setProperty("last10s.spikesOver2x", Integer.toString(summary.spikesOver2xCount()));
        props.setProperty("last10s.culprit", summary.culprit().headline());
        props.setProperty("last10s.recommendation", summary.culprit().recommendation());

        try (BufferedWriter writer = Files.newBufferedWriter(dir.resolve(MANIFEST_FILE), StandardCharsets.UTF_8)) {
            props.store(writer, "TouEmu - Cena problematica (Marco 1)");
        }
        return dir;
    }

    /**
     * Loads a scene bundle from either its directory or its {@code scene.properties} file.
     */
    static SceneBundle load(Path path) throws IOException {
        Path dir = Files.isDirectory(path) ? path : path.getParent();
        if (dir == null || !Files.isDirectory(dir)) {
            throw new IOException("Pasta de cena inválida: " + path);
        }
        Path manifest = dir.resolve(MANIFEST_FILE);
        Path statePath = dir.resolve(STATE_FILE);
        if (!Files.isRegularFile(manifest)) {
            throw new IOException("Arquivo " + MANIFEST_FILE + " não encontrado em " + dir);
        }
        if (!Files.isRegularFile(statePath)) {
            throw new IOException("Arquivo " + STATE_FILE + " não encontrado em " + dir);
        }
        Properties props = new Properties();
        try (BufferedReader reader = Files.newBufferedReader(manifest, StandardCharsets.UTF_8)) {
            props.load(reader);
        }
        String consoleStr = props.getProperty("console", "").trim();
        ConsoleType consoleType;
        try {
            consoleType = ConsoleType.valueOf(consoleStr);
        } catch (IllegalArgumentException e) {
            throw new IOException("Console inválido no manifesto da cena: " + consoleStr, e);
        }
        String romPathStr = props.getProperty("rom.path", "").trim();
        Path romPath = romPathStr.isEmpty() ? null : Path.of(romPathStr);
        String zipEntry = props.getProperty("rom.zipEntry", "").trim();
        if (zipEntry.isEmpty()) zipEntry = null;
        String fileName = props.getProperty("rom.fileName", romPath != null ? romPath.getFileName().toString() : "desconhecida");
        String sha256 = props.getProperty("rom.sha256", "");
        String desc = props.getProperty("description", dir.getFileName().toString());
        double nativeRate = parseDouble(props.getProperty("nativeFrameRate"), 60.0);
        String renderer = props.getProperty("renderer", "desconhecido");
        Instant capturedAt;
        try {
            capturedAt = Instant.parse(props.getProperty("capturedAt", Instant.now().toString()));
        } catch (Exception ignored) {
            capturedAt = Instant.now();
        }

        byte[] stateBytes = Files.readAllBytes(statePath);
        int[] inputs = loadInputsIfPresent(dir.resolve(INPUTS_CSV_FILE));
        return new SceneBundle(dir, desc, consoleType, romPath, zipEntry, fileName, sha256,
                nativeRate, renderer, capturedAt, stateBytes, inputs);
    }

    private static int[] loadInputsIfPresent(Path inputsCsv) throws IOException {
        if (!Files.isRegularFile(inputsCsv)) {
            return new int[0];
        }
        List<Integer> masks = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(inputsCsv, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("frame")) continue;
                int comma = line.indexOf(',');
                String val = comma >= 0 ? line.substring(comma + 1).trim() : line;
                try {
                    masks.add(Integer.parseInt(val));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        int[] arr = new int[masks.size()];
        for (int i = 0; i < arr.length; i++) {
            arr[i] = masks.get(i);
        }
        return arr;
    }

    private static double parseDouble(String raw, double fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String slugify(String text) {
        String norm = text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
        norm = norm.replaceAll("^-+|-+$", "");
        if (norm.isEmpty()) return "cena";
        return norm.length() > 32 ? norm.substring(0, 32) : norm;
    }
}
