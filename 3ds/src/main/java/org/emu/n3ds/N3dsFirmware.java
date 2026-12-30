// SPDX-License-Identifier: MIT
package org.emu.n3ds;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Discovers and validates user-supplied Nintendo 3DS BootROMs and keys from the external BIOS
 * directory (both loose files and .zip archives such as 3ds.zip), automatically extracting
 * retail KeyX slots (0x2C..0x3F) from boot9.bin in memory when present.
 */
public final class N3dsFirmware {
    public static final int BOOTROM_FULL_BYTES = 65_536;
    public static final int BOOTROM_PROT_BYTES = 32_768;

    private static final String SHA256_BOOT9_FULL_RETAIL =
            "2F88744FEED717856386400A44BBA4B9CA62E76A32C715D4F309C399BF28166F";
    private static final String SHA256_BOOT9_PROT_RETAIL =
            "7331F7EDECE3DD33F2AB4BD0B3A5D607229FD19212C10B734CEDCAF78C1A7B98";
    private static final String SHA256_BOOT11_FULL_RETAIL =
            "74DAACE1F8067B66CC81FC307A3FDB509CBEDC32F903AEBE906144DEA7A07512";

    public enum Status { LOADED, PARTIAL, MISSING, INVALID }

    public record Item(String label, Path path, Status status, String detail) {}

    private record Candidate(Path container, String entryName, byte[] data, String displayOrigin) {}

    private static final List<String> KEY_NAMES = List.of("aes_keys.txt", "keys.txt", "3ds_aes_keys.txt");
    private static final List<String> BOOT9_NAMES = List.of("boot9.bin", "boot9_prot.bin");
    private static final List<String> BOOT11_NAMES = List.of("boot11.bin", "boot11_prot.bin");
    private static final List<String> SEEDDB_NAMES = List.of("seeddb.bin");
    private static final List<String> SHARED_FONT_NAMES = List.of("shared_font.bin", "sharedfont.bin");

    private final Path directory;
    private final N3dsKeys keys;
    private final Item keysItem;
    private final Item boot9Item;
    private final Item boot11Item;
    private final Item seedDbItem;
    private final Item sharedFontItem;
    private final byte[] boot9Bytes;
    private final byte[] boot11Bytes;
    private final byte[] sharedFontBytes;

    private N3dsFirmware(Path directory, N3dsKeys keys, Item keysItem, Item boot9Item, Item boot11Item,
                         Item seedDbItem, Item sharedFontItem, byte[] boot9Bytes, byte[] boot11Bytes,
                         byte[] sharedFontBytes) {
        this.directory = directory;
        this.keys = keys;
        this.keysItem = keysItem;
        this.boot9Item = boot9Item;
        this.boot11Item = boot11Item;
        this.seedDbItem = seedDbItem;
        this.sharedFontItem = sharedFontItem;
        this.boot9Bytes = boot9Bytes;
        this.boot11Bytes = boot11Bytes;
        this.sharedFontBytes = sharedFontBytes;
    }

    public static N3dsFirmware inspect(Path directory) {
        Candidate boot9Cand = findFirst(directory, BOOT9_NAMES, BOOTROM_FULL_BYTES + 1024);
        byte[] boot9Raw = null;
        N3dsKeys boot9Keys = N3dsKeys.empty();
        Item boot9;
        if (boot9Cand == null) {
            boot9 = new Item("BootROM ARM9 (boot9.bin)", null, Status.MISSING,
                    "Opcional — ausente (esperado 64 KiB ou 32 KiB, solto ou em 3ds.zip).");
        } else if (boot9Cand.data.length == BOOTROM_FULL_BYTES || boot9Cand.data.length == BOOTROM_PROT_BYTES) {
            boot9Raw = boot9Cand.data;
            boot9Keys = N3dsKeys.fromBoot9(boot9Raw);
            String hashTag = identifyBoot9Hash(boot9Raw);
            String keyNote = boot9Keys.slotCount() > 0
                    ? " · " + boot9Keys.slotCount() + " slots KeyX (0x2C..0x3F) extraídos"
                    : "";
            boot9 = new Item("BootROM ARM9 (boot9.bin)", boot9Cand.container, Status.LOADED,
                    "Aceito (" + boot9Cand.displayOrigin + ", " + (boot9Raw.length / 1024) + " KiB"
                            + hashTag + keyNote + ").");
        } else {
            boot9 = new Item("BootROM ARM9 (boot9.bin)", boot9Cand.container, Status.INVALID,
                    "Tamanho inválido em " + boot9Cand.displayOrigin + " (" + boot9Cand.data.length
                            + " bytes; esperado 65.536 ou 32.768 bytes).");
        }

        Candidate boot11Cand = findFirst(directory, BOOT11_NAMES, BOOTROM_FULL_BYTES + 1024);
        byte[] boot11Raw = null;
        Item boot11;
        if (boot11Cand == null) {
            boot11 = new Item("BootROM ARM11 (boot11.bin)", null, Status.MISSING,
                    "Opcional — ausente (esperado 64 KiB ou 32 KiB, solto ou em 3ds.zip).");
        } else if (boot11Cand.data.length == BOOTROM_FULL_BYTES || boot11Cand.data.length == BOOTROM_PROT_BYTES) {
            boot11Raw = boot11Cand.data;
            String hashTag = identifyBoot11Hash(boot11Raw);
            boot11 = new Item("BootROM ARM11 (boot11.bin)", boot11Cand.container, Status.LOADED,
                    "Aceito (" + boot11Cand.displayOrigin + ", " + (boot11Raw.length / 1024) + " KiB"
                            + hashTag + ").");
        } else {
            boot11 = new Item("BootROM ARM11 (boot11.bin)", boot11Cand.container, Status.INVALID,
                    "Tamanho inválido em " + boot11Cand.displayOrigin + " (" + boot11Cand.data.length
                            + " bytes; esperado 65.536 ou 32.768 bytes).");
        }

        N3dsKeys fileKeys = N3dsKeys.empty();
        Candidate keyCand = findFirst(directory, KEY_NAMES, 512 * 1024);
        N3dsKeys mergedKeys;
        Item keysItem;
        if (keyCand == null) {
            mergedKeys = boot9Keys;
            if (boot9Keys.slotCount() > 0) {
                keysItem = new Item("Chaves AES", boot9Cand.container, Status.PARTIAL,
                        "Parcial — " + boot9Keys.slotCount() + " slots KeyX (0x2C..0x3F) extraídos do boot9.bin; "
                                + "para jogos 3DS cifrados falta aes_keys.txt com generator e chaves 7.x/9.x "
                                + "(homebrews .3dsx e ROMs decifradas abrem sem ele).");
            } else {
                keysItem = new Item("Chaves AES (aes_keys.txt)", null, Status.MISSING,
                        "Ausente — necessário apenas para jogos 3DS cifrados; homebrews .3dsx e ROMs decifradas abrem sem chaves.");
            }
        } else {
            fileKeys = N3dsKeys.parse(new String(keyCand.data, StandardCharsets.UTF_8));
            mergedKeys = N3dsKeys.merge(boot9Keys, fileKeys);
            if (fileKeys.slotCount() == 0 && !fileKeys.hasGenerator()) {
                keysItem = new Item("Chaves AES", keyCand.container, Status.INVALID,
                        "Nenhuma chave válida encontrada em " + keyCand.displayOrigin + ".");
            } else {
                String extra = fileKeys.warnings().isEmpty() ? ""
                        : " (" + fileKeys.warnings().size() + " aviso(s))";
                String boot9Bonus = boot9Keys.slotCount() > 0 ? " + boot9" : "";
                keysItem = new Item("Chaves AES", keyCand.container, Status.LOADED,
                        "Aceito (" + keyCand.displayOrigin + boot9Bonus + ", " + mergedKeys.slotCount()
                                + " slot(s), generator=" + (mergedKeys.hasGenerator() ? "sim" : "não") + ")" + extra + ".");
            }
        }

        Item seedDb = inspectSeedDb(directory);
        Candidate fontCand = findFirst(directory, SHARED_FONT_NAMES, 4 * 1024 * 1024);
        byte[] fontRaw = null;
        Item sharedFont;
        if (fontCand == null) {
            sharedFont = new Item("Fonte Compartilhada (shared_font.bin)", null, Status.MISSING,
                    "Opcional — ausente (usando fonte HLE embutida).");
        } else if (fontCand.data.length >= 0x100 && fontCand.data.length <= 4 * 1024 * 1024) {
            fontRaw = fontCand.data;
            sharedFont = new Item("Fonte Compartilhada (shared_font.bin)", fontCand.container, Status.LOADED,
                    "Aceito (" + fontCand.displayOrigin + ", " + (fontRaw.length / 1024) + " KiB).");
        } else {
            sharedFont = new Item("Fonte Compartilhada (shared_font.bin)", fontCand.container, Status.INVALID,
                    "Tamanho inválido em " + fontCand.displayOrigin + " (" + fontCand.data.length + " bytes).");
        }
        return new N3dsFirmware(directory, mergedKeys, keysItem, boot9, boot11, seedDb, sharedFont,
                boot9Raw, boot11Raw, fontRaw);
    }

    private static Item inspectSeedDb(Path directory) {
        Candidate cand = findFirst(directory, SEEDDB_NAMES, 8 * 1024 * 1024);
        if (cand == null) {
            return new Item("SeedDB (seeddb.bin)", null, Status.MISSING,
                    "Opcional — necessário apenas para títulos 9.6+ com seed.");
        }
        int size = cand.data.length;
        if (size >= 16 && ((size - 16) % 32) == 0) {
            int count = (size - 16) / 32;
            return new Item("SeedDB (seeddb.bin)", cand.container, Status.LOADED,
                    "Aceito (" + cand.displayOrigin + ", " + count + " entrada(s)).");
        }
        return new Item("SeedDB (seeddb.bin)", cand.container, Status.INVALID,
                "Tamanho inválido em " + cand.displayOrigin + " (" + size + " bytes; esperado 16 + N×32 bytes).");
    }

    private static Candidate findFirst(Path directory, List<String> names, int maxBytes) {
        if (directory == null || !Files.isDirectory(directory)) return null;
        List<Path> files;
        try (var stream = Files.list(directory)) {
            files = stream.filter(Files::isRegularFile).toList();
        } catch (IOException ignored) {
            return null;
        }
        // 1) Loose files take precedence over archives.
        for (String expected : names) {
            for (Path p : files) {
                if (p.getFileName().toString().toLowerCase(Locale.ROOT).equals(expected)) {
                    byte[] data = readBounded(p, maxBytes);
                    if (data != null) {
                        return new Candidate(p, null, data, p.getFileName().toString());
                    }
                }
            }
        }
        // 2) Search ZIP archives in the same folder (prioritizing 3ds*.zip / boot*.zip / key*.zip).
        List<Path> zips = new ArrayList<>();
        for (Path p : files) {
            if (p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip")) {
                zips.add(p);
            }
        }
        zips.sort(Comparator.comparingInt((Path p) -> zipPriority(p.getFileName().toString()))
                .thenComparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)));
        for (Path zipPath : zips) {
            Candidate hit = searchZip(zipPath, names, maxBytes);
            if (hit != null) return hit;
        }
        return null;
    }

    private static int zipPriority(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.equals("3ds.zip") || lower.contains("3ds")) return 0;
        if (lower.contains("boot9") || lower.contains("boot11") || lower.contains("key")) return 1;
        return 2;
    }

    private static Candidate searchZip(Path zipPath, List<String> names, int maxBytes) {
        try (ZipFile zip = new ZipFile(zipPath.toFile())) {
            for (String expected : names) {
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (entry.isDirectory()) continue;
                    String rawName = entry.getName();
                    if (rawName.startsWith("__MACOSX/") || rawName.contains("/._")) continue;
                    String base = baseName(rawName).toLowerCase(Locale.ROOT);
                    if (!base.equals(expected)) continue;
                    long declared = entry.getSize();
                    if (declared > maxBytes) continue;
                    try (InputStream in = zip.getInputStream(entry)) {
                        byte[] data = in.readNBytes(maxBytes + 1);
                        if (data.length <= maxBytes) {
                            return new Candidate(zipPath, rawName, data,
                                    zipPath.getFileName() + " → " + rawName);
                        }
                    }
                }
            }
        } catch (IOException ignored) {
            // Skip unreadable archives gracefully.
        }
        return null;
    }

    private static byte[] readBounded(Path path, int maxBytes) {
        try {
            long size = Files.size(path);
            if (size > maxBytes) return new byte[(int) Math.min(size, maxBytes + 1)];
            return Files.readAllBytes(path);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static String baseName(String entryName) {
        int slash = Math.max(entryName.lastIndexOf('/'), entryName.lastIndexOf('\\'));
        return slash >= 0 ? entryName.substring(slash + 1) : entryName;
    }

    private static String identifyBoot9Hash(byte[] data) {
        String sha = sha256Hex(data);
        if (SHA256_BOOT9_FULL_RETAIL.equals(sha) || SHA256_BOOT9_PROT_RETAIL.equals(sha)) {
            return " · retail verificado";
        }
        return "";
    }

    private static String identifyBoot11Hash(byte[] data) {
        String sha = sha256Hex(data);
        if (SHA256_BOOT11_FULL_RETAIL.equals(sha)) {
            return " · retail verificado";
        }
        return "";
    }

    private static String sha256Hex(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            return HexFormat.of().withUpperCase().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            return "";
        }
    }

    public Path directory() { return directory; }
    public N3dsKeys keys() { return keys; }
    public Item keysItem() { return keysItem; }
    public Item boot9Item() { return boot9Item; }
    public Item boot11Item() { return boot11Item; }
    public Item seedDbItem() { return seedDbItem; }
    public Item sharedFontItem() { return sharedFontItem; }
    public boolean hasAnyAsset() {
        return boot9Item.status() == Status.LOADED || boot11Item.status() == Status.LOADED
                || keysItem.status() == Status.LOADED || seedDbItem.status() == Status.LOADED
                || sharedFontItem.status() == Status.LOADED;
    }
    public byte[] boot9Bytes() { return boot9Bytes == null ? null : boot9Bytes.clone(); }
    public byte[] boot11Bytes() { return boot11Bytes == null ? null : boot11Bytes.clone(); }
    public byte[] sharedFontBytes() { return sharedFontBytes == null ? null : sharedFontBytes.clone(); }

    public String summary() {
        return "Pasta 3DS: " + (directory == null ? "(não configurada)" : directory) + "\n"
                + "• " + keysItem.label() + ": " + keysItem.detail() + "\n"
                + "• " + boot9Item.label() + ": " + boot9Item.detail() + "\n"
                + "• " + boot11Item.label() + ": " + boot11Item.detail() + "\n"
                + "• " + seedDbItem.label() + ": " + seedDbItem.detail() + "\n"
                + "• " + sharedFontItem.label() + ": " + sharedFontItem.detail();
    }
}
