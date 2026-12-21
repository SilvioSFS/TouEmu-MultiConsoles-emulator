package org.example.touemu.ui;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.VisualGeneration;
import org.example.touemu.ui.RetroTheme.Role;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontFormatException;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

final class ThemeFiles {
    private static final int ASSET_LIMIT = 1024 * 1024;
    private static final int FILE_LIMIT = 5 * 1024 * 1024;
    private static final Pattern FILE_NAME = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.json");
    private static final Pattern RGB = Pattern.compile("#[0-9a-fA-F]{6}");
    private static final JsonFactory JSON = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxDocumentLength(FILE_LIMIT)
                    .maxNestingDepth(2).maxNameLength(80).maxStringLength(1400_000).build())
            .build();

    private record Assets(byte[] fontTtf, byte[] logoPng, byte[] iconPng, Font font,
                          BufferedImage logo, BufferedImage icon) {
        private static final Assets BUILTIN = new Assets(null, null, null, null, null, null);
    }

    record Theme(String name, Map<Role, Color> colors, Assets assets, VisualGeneration.Style visual) {
        Theme(String name, Map<Role, Color> colors, Assets assets) {
            this(name, colors, assets, null);
        }

        Theme {
            colors = Map.copyOf(colors);
        }

        RetroTheme appearance(ConsoleType console) {
            return appearance(console, true);
        }

        RetroTheme appearance(ConsoleType console, boolean evolutionEnabled) {
            return new RetroTheme(console, colors, assets.font(), assets.logo(), assets.icon(), visual, evolutionEnabled);
        }

        Theme withColors(String editedName, Map<Role, Color> editedColors) throws IOException {
            return new Theme(checkedName(editedName), editedColors, assets, visual);
        }

        Theme withColorsAndVisual(String editedName, Map<Role, Color> editedColors,
                                  VisualGeneration.Style editedVisual) throws IOException {
            return new Theme(checkedName(editedName), editedColors, assets, editedVisual);
        }
    }

    record Entry(String id, Theme theme) { }

    static final Entry BUILTIN = new Entry("retro", new Theme("Retrô", Map.of(), Assets.BUILTIN, null));
    private static final List<String> BUNDLED = List.of("high-contrast", "nds", "n64", "gamecube", "n3ds");
    private final Path directory;

    ThemeFiles(Path directory) {
        this.directory = directory;
    }

    Theme selected(ConsoleType console, DesktopSettings settings, Consumer<String> warning) {
        if (console == null) {
            return BUILTIN.theme();
        }
        String id = selectedId(console, settings);
        try {
            if (BUNDLED.contains(id)) {
                return bundled(id).theme();
            }
            if (FILE_NAME.matcher(id + ".json").matches()) {
                return read(directory.resolve(id + ".json"));
            }
        } catch (IOException e) {
            warning.accept(e.getMessage());
        }
        return BUILTIN.theme();
    }

    static String selectedId(ConsoleType console, DesktopSettings settings) {
        String fallback = switch (console) {
            case NDS -> "nds";
            case N64 -> "n64";
            case GAMECUBE -> "gamecube";
            case N3DS -> "n3ds";
            default -> BUILTIN.id();
        };
        return settings.text(key(console), fallback);
    }

    private static Entry bundled(String id) throws IOException {
        try (var input = ThemeFiles.class.getResourceAsStream("themes/" + id + ".json")) {
            if (input == null) throw new IOException("Tema indisponível: " + id);
            return new Entry(id, read(input));
        }
    }

    static String key(ConsoleType console) {
        return "theme." + console.name();
    }

    List<Entry> entries(Consumer<String> warning) {
        List<Entry> themes = new ArrayList<>();
        themes.add(BUILTIN);
        for (String id : BUNDLED) {
            try {
                themes.add(bundled(id));
            } catch (IOException e) {
                warning.accept(e.getMessage());
            }
        }
        int customStart = themes.size();
        try (var files = Files.list(directory)) {
            for (Path path : files.filter(Files::isRegularFile).toList()) {
                String file = path.getFileName().toString();
                if (FILE_NAME.matcher(file).matches()) {
                    try {
                        themes.add(new Entry(file.substring(0, file.length() - 5), read(path)));
                    } catch (IOException e) {
                        warning.accept(e.getMessage());
                    }
                }
            }
        } catch (NoSuchFileException e) {
            // Themes are optional on the first run.
        } catch (IOException e) {
            warning.accept(e.getMessage());
        }
        themes.subList(customStart, themes.size()).sort(Comparator
                .comparing((Entry entry) -> entry.theme().name(), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(Entry::id));
        return themes;
    }

    Entry add(Theme theme) throws IOException {
        String id = UUID.randomUUID().toString();
        write(directory.resolve(id + ".json"), theme);
        return new Entry(id, theme);
    }

    static Theme read(Path path) throws IOException {
        try (var input = Files.newInputStream(path)) {
            return read(input);
        }
    }

    private static Theme read(InputStream input) throws IOException {
        byte[] data = input.readNBytes(FILE_LIMIT + 1);
        if (data.length > FILE_LIMIT) {
            throw new IOException("O arquivo de tema excede 5 MiB.");
        }
        try (var json = JSON.createParser(data)) {
            return readTheme(json);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IOException("O arquivo de tema contém JSON inválido.", e);
        }
    }

    private static Theme readTheme(JsonParser json) throws IOException {
        requireObject(json.nextToken());
        String name = "";
        EnumMap<Role, Color> colors = new EnumMap<>(Role.class);
        VisualGeneration.Style visual = null;
        byte[] fontTtf = null;
        byte[] logoPng = null;
        byte[] iconPng = null;
        while (json.nextToken() == JsonToken.FIELD_NAME) {
            String key = json.currentName();
            json.nextToken();
            switch (key) {
                case "name" -> name = readText(json);
                case "colors" -> readColors(json, colors);
                case "visual" -> visual = readVisual(json);
                case "fontTtf" -> fontTtf = readAsset(json);
                case "logoPng" -> logoPng = readAsset(json);
                case "iconPng" -> iconPng = readAsset(json);
                default -> throw new IOException("Campo de tema desconhecido: " + key);
            }
        }
        if (!json.hasToken(JsonToken.END_OBJECT) || json.nextToken() != null) {
            throw new IOException("O arquivo de tema contém JSON inválido.");
        }
        return new Theme(checkedName(name), colors, new Assets(fontTtf, logoPng, iconPng,
                readFont(fontTtf), readPng(logoPng, 512), readPng(iconPng, 256)), visual);
    }

    private static void requireObject(JsonToken token) throws IOException {
        if (token != JsonToken.START_OBJECT) {
            throw new IOException("O arquivo de tema contém JSON inválido.");
        }
    }

    private static String readText(JsonParser json) throws IOException {
        if (!json.hasToken(JsonToken.VALUE_STRING)) {
            throw new IOException("Campo de tema inválido: " + json.currentName());
        }
        return json.getText();
    }

    private static String checkedName(String name) throws IOException {
        String title = name.strip();
        if (title.isEmpty() || title.length() > 60 || title.chars().anyMatch(Character::isISOControl)) {
            throw new IOException("Digite um nome de tema de até 60 caracteres.");
        }
        return title;
    }

    private static void readColors(JsonParser json, EnumMap<Role, Color> colors) throws IOException {
        requireObject(json.currentToken());
        while (json.nextToken() == JsonToken.FIELD_NAME) {
            String key = json.currentName();
            json.nextToken();
            String value = readText(json);
            if (!RGB.matcher(value).matches()) {
                throw new IOException("Use uma cor no formato #RRGGBB para " + key + ".");
            }
            try {
                colors.put(Role.valueOf(key.toUpperCase(Locale.ROOT)), new Color(Integer.parseInt(value.substring(1), 16)));
            } catch (IllegalArgumentException e) {
                throw new IOException("Cor de tema desconhecida: " + key);
            }
        }
        if (!json.hasToken(JsonToken.END_OBJECT)) {
            throw new IOException("O arquivo de tema contém JSON inválido.");
        }
    }

    private static VisualGeneration.Style readVisual(JsonParser json) throws IOException {
        requireObject(json.currentToken());
        VisualGeneration.Style base = VisualGeneration.Level.GBC_GBA.style();
        Integer generation = null;
        Float pixelation = null, depth = null, bevel = null, shadow = null, gloss = null, animation = null;
        VisualGeneration.FontStyle fontStyle = null;
        while (json.nextToken() == JsonToken.FIELD_NAME) {
            String key = json.currentName();
            json.nextToken();
            switch (key) {
                case "generation" -> {
                    VisualGeneration.Level level;
                    if (json.hasToken(JsonToken.VALUE_NUMBER_INT)) {
                        int g = json.getIntValue();
                        if (g < 1 || g > 6) throw new IOException("Campo de tema inválido: generation");
                        level = VisualGeneration.levelFor(g);
                    } else if (json.hasToken(JsonToken.VALUE_STRING)) {
                        level = VisualGeneration.parseLevel(json.getText());
                        if (level == null) throw new IOException("Campo de tema inválido: generation");
                    } else {
                        throw new IOException("Campo de tema inválido: generation");
                    }
                    base = level.style();
                    generation = level.generation();
                }
                case "pixelation" -> pixelation = readUnitFloat(json, key);
                case "depth" -> depth = readUnitFloat(json, key);
                case "bevel" -> bevel = readUnitFloat(json, key);
                case "shadow" -> shadow = readUnitFloat(json, key);
                case "gloss" -> gloss = readUnitFloat(json, key);
                case "animation" -> animation = readUnitFloat(json, key);
                case "fontStyle" -> {
                    try {
                        fontStyle = VisualGeneration.FontStyle.valueOf(readText(json).trim().toUpperCase(Locale.ROOT));
                    } catch (IllegalArgumentException e) {
                        throw new IOException("Campo de tema inválido: fontStyle");
                    }
                }
                default -> throw new IOException("Campo de tema desconhecido: visual." + key);
            }
        }
        if (!json.hasToken(JsonToken.END_OBJECT)) {
            throw new IOException("O arquivo de tema contém JSON inválido.");
        }
        return new VisualGeneration.Style(
                generation != null ? generation : base.generation(),
                pixelation != null ? pixelation : base.pixelation(),
                depth != null ? depth : base.depth(),
                bevel != null ? bevel : base.bevel(),
                shadow != null ? shadow : base.shadow(),
                gloss != null ? gloss : base.gloss(),
                fontStyle != null ? fontStyle : base.fontStyle(),
                animation != null ? animation : base.animation()
        );
    }

    private static float readUnitFloat(JsonParser json, String key) throws IOException {
        if (!json.hasToken(JsonToken.VALUE_NUMBER_FLOAT) && !json.hasToken(JsonToken.VALUE_NUMBER_INT)) {
            throw new IOException("Campo de tema inválido: " + key);
        }
        float val = json.getFloatValue();
        if (Float.isNaN(val) || val < 0f || val > 1f) {
            throw new IOException("Campo de tema inválido: " + key);
        }
        return val;
    }

    private static byte[] readAsset(JsonParser json) throws IOException {
        if (!json.hasToken(JsonToken.VALUE_STRING)) {
            throw new IOException("Campo de tema inválido: " + json.currentName());
        }
        byte[] data = json.getBinaryValue();
        if (data.length == 0 || data.length > ASSET_LIMIT) {
            throw new IOException("Cada imagem ou fonte do tema deve ter até 1 MiB.");
        }
        return data;
    }

    private static Font readFont(byte[] data) throws IOException {
        if (data == null) {
            return null;
        }
        try {
            return Font.createFont(Font.TRUETYPE_FONT, new ByteArrayInputStream(data));
        } catch (FontFormatException e) {
            throw new IOException("Fonte TrueType do tema inválida.", e);
        }
    }

    private static BufferedImage readPng(byte[] data, int limit) throws IOException {
        if (data == null) {
            return null;
        }
        var reader = ImageIO.getImageReadersByFormatName("png").next();
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(data))) {
            reader.setInput(input, true, true);
            if (reader.getWidth(0) > limit || reader.getHeight(0) > limit) {
                throw new IOException("A imagem do tema excede " + limit + " × " + limit + " pixels.");
            }
            return reader.read(0);
        } finally {
            reader.dispose();
        }
    }

    static void write(Path path, Theme theme) throws IOException {
        DesktopFiles.replace(path, output -> {
            try (var json = JSON.createGenerator(output).useDefaultPrettyPrinter()) {
                json.writeStartObject();
                json.writeStringField("name", theme.name());
                json.writeObjectFieldStart("colors");
                for (Role role : Role.values()) {
                    Color color = theme.colors().get(role);
                    if (color != null) {
                        json.writeStringField(role.key(), hex(color));
                    }
                }
                json.writeEndObject();
                if (theme.visual() != null) {
                    VisualGeneration.Style v = theme.visual();
                    json.writeObjectFieldStart("visual");
                    json.writeNumberField("generation", v.generation());
                    json.writeNumberField("pixelation", Math.round(v.pixelation() * 100f) / 100.0);
                    json.writeNumberField("depth", Math.round(v.depth() * 100f) / 100.0);
                    json.writeNumberField("bevel", Math.round(v.bevel() * 100f) / 100.0);
                    json.writeNumberField("shadow", Math.round(v.shadow() * 100f) / 100.0);
                    json.writeNumberField("gloss", Math.round(v.gloss() * 100f) / 100.0);
                    json.writeStringField("fontStyle", v.fontStyle().name());
                    json.writeNumberField("animation", Math.round(v.animation() * 100f) / 100.0);
                    json.writeEndObject();
                }
                if (theme.assets().fontTtf() != null) {
                    json.writeBinaryField("fontTtf", theme.assets().fontTtf());
                }
                if (theme.assets().logoPng() != null) {
                    json.writeBinaryField("logoPng", theme.assets().logoPng());
                }
                if (theme.assets().iconPng() != null) {
                    json.writeBinaryField("iconPng", theme.assets().iconPng());
                }
                json.writeEndObject();
                json.writeRaw('\n');
            }
        });
    }

    static String hex(Color color) {
        return "#%06X".formatted(color.getRGB() & 0xFFFFFF);
    }
}
