// SPDX-License-Identifier: MIT
package org.emu.n3ds;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Clean-room Nintendo 3DS AES-128-CTR key loader and CTR KeyScrambler per public 3dbrew specifications.
 * Never embeds proprietary keys; reads keys solely from user-supplied files in the external BIOS folder.
 */
public final class N3dsKeys {
    private static final BigInteger MASK_128 = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE);

    private final Map<Integer, byte[]> keyX = new HashMap<>();
    private final Map<Integer, byte[]> keyY = new HashMap<>();
    private final Map<Integer, byte[]> keyN = new HashMap<>();
    private final byte[] generator;
    private final List<String> warnings;

    private N3dsKeys(Map<Integer, byte[]> keyX, Map<Integer, byte[]> keyY, Map<Integer, byte[]> keyN,
                     byte[] generator, List<String> warnings) {
        this.keyX.putAll(keyX);
        this.keyY.putAll(keyY);
        this.keyN.putAll(keyN);
        this.generator = generator == null ? null : generator.clone();
        this.warnings = List.copyOf(warnings);
    }

    public static N3dsKeys empty() {
        return new N3dsKeys(Map.of(), Map.of(), Map.of(), null, List.of());
    }

    /**
     * Extracts retail non-console-unique AES KeyX slots (0x2C..0x3F) from a user-supplied
     * boot9.bin (64 KiB) or boot9_prot.bin (32 KiB) using the public 3dbrew protected table layout
     * (offset 0x59D0 relative to the protected half, i.e. 0xD9D0 in full 64 KiB boot9.bin).
     * Never embeds proprietary keys; all bytes come strictly from the user's local file.
     */
    public static N3dsKeys fromBoot9(byte[] boot9Bytes) {
        if (boot9Bytes == null) return empty();
        int protBase;
        if (boot9Bytes.length == N3dsFirmware.BOOTROM_FULL_BYTES) {
            protBase = 0x8000;
        } else if (boot9Bytes.length == N3dsFirmware.BOOTROM_PROT_BYTES) {
            protBase = 0x0000;
        } else {
            return empty();
        }
        int keyXBase = protBase + 0x59D0;
        if (keyXBase + 0x80 > boot9Bytes.length) return empty();
        Map<Integer, byte[]> kx = new HashMap<>();
        putIfNonZero(kx, boot9Bytes, keyXBase + 0x00, 0x2C, 0x2D, 0x2E, 0x2F);
        putIfNonZero(kx, boot9Bytes, keyXBase + 0x10, 0x30, 0x31, 0x32, 0x33);
        putIfNonZero(kx, boot9Bytes, keyXBase + 0x20, 0x34, 0x35, 0x36, 0x37);
        putIfNonZero(kx, boot9Bytes, keyXBase + 0x30, 0x38, 0x39, 0x3A, 0x3B);
        putIfNonZero(kx, boot9Bytes, keyXBase + 0x40, 0x3C);
        putIfNonZero(kx, boot9Bytes, keyXBase + 0x50, 0x3D);
        putIfNonZero(kx, boot9Bytes, keyXBase + 0x60, 0x3E);
        putIfNonZero(kx, boot9Bytes, keyXBase + 0x70, 0x3F);
        return new N3dsKeys(kx, Map.of(), Map.of(), null, List.of());
    }

    /**
     * Merges two key sets (for example boot9-extracted KeyX slots with aes_keys.txt),
     * with {@code override} taking precedence on overlapping slots or generator constant.
     */
    public static N3dsKeys merge(N3dsKeys base, N3dsKeys override) {
        if (base == null || (base.slotCount() == 0 && !base.hasGenerator())) {
            return override == null ? empty() : override;
        }
        if (override == null || (override.slotCount() == 0 && !override.hasGenerator())) {
            return base;
        }
        Map<Integer, byte[]> kx = new HashMap<>(base.keyX);
        kx.putAll(override.keyX);
        Map<Integer, byte[]> ky = new HashMap<>(base.keyY);
        ky.putAll(override.keyY);
        Map<Integer, byte[]> kn = new HashMap<>(base.keyN);
        kn.putAll(override.keyN);
        byte[] gen = override.generator != null ? override.generator : base.generator;
        List<String> warns = new ArrayList<>(base.warnings);
        warns.addAll(override.warnings);
        return new N3dsKeys(kx, ky, kn, gen, warns);
    }

    private static void putIfNonZero(Map<Integer, byte[]> target, byte[] data, int offset, int... slots) {
        boolean anyNonZero = false;
        for (int i = 0; i < 16; i++) {
            if (data[offset + i] != 0) {
                anyNonZero = true;
                break;
            }
        }
        if (!anyNonZero) return;
        byte[] slice = Arrays.copyOfRange(data, offset, offset + 16);
        for (int slot : slots) {
            target.put(slot, slice.clone());
        }
    }

    public static N3dsKeys parseFile(Path path) throws IOException {
        return parse(Files.readString(path, StandardCharsets.UTF_8));
    }

    public static N3dsKeys parse(String text) {
        Map<Integer, byte[]> kx = new HashMap<>();
        Map<Integer, byte[]> ky = new HashMap<>();
        Map<Integer, byte[]> kn = new HashMap<>();
        byte[] gen = null;
        List<String> warns = new ArrayList<>();
        String[] lines = text.split("\\r?\\n");
        String section = "aes";
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            int comment = raw.indexOf('#');
            if (comment >= 0) raw = raw.substring(0, comment);
            raw = raw.trim();
            if (raw.isEmpty()) continue;
            if (raw.startsWith(":")) {
                section = raw.substring(1).trim().toLowerCase(Locale.ROOT);
                continue;
            }
            if (!section.isEmpty() && !section.equals("aes") && !section.equals("common")) {
                // Skip non-AES sections (e.g. :RSA, :ECC) cleanly without false warnings.
                continue;
            }
            int eq = raw.indexOf('=');
            if (eq <= 0) {
                warns.add("Linha " + (i + 1) + " ignorada (esperado chave=valor): " + raw);
                continue;
            }
            String name = raw.substring(0, eq).trim();
            String val = raw.substring(eq + 1).trim();
            String lower = name.toLowerCase(Locale.ROOT);
            // Ignore known non-128-bit auxiliary fields (e.g. NFC phrase/seed) cleanly
            if (lower.startsWith("nfcsecret")) {
                continue;
            }
            byte[] bytes = parseHex16(val);
            if (bytes == null) {
                warns.add("Linha " + (i + 1) + ": chave '" + name + "' não tem 32 dígitos hexadecimais (128 bits).");
                continue;
            }
            if (lower.equals("generator") || lower.equals("generatorconstant")) {
                gen = bytes;
            } else if (lower.startsWith("slot0x") && lower.length() >= 11) {
                try {
                    int slot = Integer.parseInt(lower.substring(6, 8), 16);
                    String kind = lower.substring(8);
                    switch (kind) {
                        case "keyx" -> kx.put(slot, bytes);
                        case "keyy" -> ky.put(slot, bytes);
                        case "keyn", "key" -> kn.put(slot, bytes);
                        default -> warns.add("Linha " + (i + 1) + ": tipo de chave desconhecido (" + name + ").");
                    }
                } catch (NumberFormatException e) {
                    warns.add("Linha " + (i + 1) + ": slot inválido (" + name + ").");
                }
            }
        }
        return new N3dsKeys(kx, ky, kn, gen, warns);
    }

    public int slotCount() {
        var slots = new java.util.HashSet<Integer>();
        slots.addAll(keyX.keySet());
        slots.addAll(keyY.keySet());
        slots.addAll(keyN.keySet());
        return slots.size();
    }

    public boolean hasGenerator() { return generator != null; }
    public boolean hasSlotKeyX(int slot) { return keyX.containsKey(slot); }
    public boolean hasPrimaryNcchKeys() { return keyN.containsKey(0x2C) || (keyX.containsKey(0x2C) && generator != null); }
    public List<String> warnings() { return warnings; }

    /**
     * Derives a 128-bit CTR NormalKey using the public 3dbrew KeyScrambler formula:
     * NormalKey = ROL128((ROL128(KeyX, 2) ^ KeyY) + GeneratorConstant, 87).
     */
    public static byte[] scramble(byte[] keyXBytes, byte[] keyYBytes, byte[] generatorConst) {
        if (keyXBytes == null || keyYBytes == null || generatorConst == null
                || keyXBytes.length != 16 || keyYBytes.length != 16 || generatorConst.length != 16) {
            throw new IllegalArgumentException("Chaves AES-128 devem ter exatamente 16 bytes.");
        }
        BigInteger x = new BigInteger(1, keyXBytes);
        BigInteger y = new BigInteger(1, keyYBytes);
        BigInteger c = new BigInteger(1, generatorConst);
        BigInteger step1 = rol128(x, 2).xor(y);
        BigInteger step2 = step1.add(c).and(MASK_128);
        BigInteger normal = rol128(step2, 87);
        return toBytes16(normal);
    }

    public byte[] deriveNcchKey(int slot, byte[] keyYOverride) {
        // Per 3dbrew NCCH crypto, when a cartridge supplies its per-title KeyY (NCCH signature[0..15]),
        // NormalKey MUST be scrambled with (slot KeyX, cartridge KeyY, generatorConstant) rather than
        // returning a static boot9 KeyN default.
        if (keyYOverride != null) {
            byte[] x = keyX.get(slot);
            if (x != null && generator != null) {
                return scramble(x, keyYOverride, generator);
            }
            return null;
        }
        byte[] direct = keyN.get(slot);
        if (direct != null) return direct.clone();
        byte[] x = keyX.get(slot);
        byte[] y = keyY.get(slot);
        if (x == null || y == null || generator == null) return null;
        return scramble(x, y, generator);
    }

    /** Derives the 9.6+ SeedCrypto KeyY: first 16 bytes of SHA-256(ncchKeyY || seed16). */
    public static byte[] deriveSeedKeyY(byte[] ncchKeyY, byte[] seed16) {
        if (ncchKeyY == null || seed16 == null || ncchKeyY.length != 16 || seed16.length != 16) return null;
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            md.update(ncchKeyY);
            md.update(seed16);
            return Arrays.copyOf(md.digest(), 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            return null;
        }
    }

    /**
     * Builds the 16-byte NCCH section IV per 3dbrew (NCCH v0/v2):
     * Partition ID in big-endian (bytes 0..7) + section type (byte 8: 1=ExHeader, 2=ExeFS, 3=RomFS).
     */
    public static byte[] ncchSectionIv(long partitionId, int sectionType) {
        byte[] iv = new byte[16];
        for (int i = 0; i < 8; i++) {
            iv[i] = (byte) (partitionId >>> (56 - i * 8));
        }
        iv[8] = (byte) sectionType;
        return iv;
    }

    /** Adds a 128-bit AES block delta (byteOffset >>> 4) to a big-endian 16-byte CTR IV. */
    public static byte[] addCtrBlocks(byte[] baseIv16, long blockDelta) {
        if (blockDelta == 0) return baseIv16.clone();
        BigInteger iv = new BigInteger(1, baseIv16);
        BigInteger next = iv.add(BigInteger.valueOf(blockDelta)).and(MASK_128);
        return toBytes16(next);
    }

    /** Decrypts AES-128-CTR starting at an arbitrary byte offset inside an NCCH section (handles unaligned offsets). */
    public static byte[] decryptAesCtrAtOffset(byte[] normalKey, byte[] baseIv16, long sectionByteOffset,
                                               byte[] input, int offset, int length) throws IOException {
        if (length <= 0) return new byte[0];
        long blockDelta = sectionByteOffset >>> 4;
        int skip = (int) (sectionByteOffset & 15L);
        byte[] iv = addCtrBlocks(baseIv16, blockDelta);
        try {
            Cipher cipher = Cipher.getInstance("AES/CTR/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(normalKey, "AES"), new IvParameterSpec(iv));
            if (skip == 0) {
                return cipher.doFinal(input, offset, length);
            }
            byte[] padded = new byte[skip + length];
            System.arraycopy(input, offset, padded, skip, length);
            byte[] dec = cipher.doFinal(padded);
            return Arrays.copyOfRange(dec, skip, skip + length);
        } catch (GeneralSecurityException e) {
            throw new IOException("Falha ao decifrar conteúdo AES-128-CTR do 3DS: " + e.getMessage(), e);
        }
    }

    public static byte[] decryptAesCtr(byte[] normalKey, byte[] iv16, byte[] input, int offset, int length)
            throws IOException {
        try {
            Cipher cipher = Cipher.getInstance("AES/CTR/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(normalKey, "AES"), new IvParameterSpec(iv16));
            return cipher.doFinal(input, offset, length);
        } catch (GeneralSecurityException e) {
            throw new IOException("Falha ao decifrar conteúdo AES-128-CTR do 3DS: " + e.getMessage(), e);
        }
    }

    private static BigInteger rol128(BigInteger value, int bits) {
        int shift = bits & 127;
        return value.shiftLeft(shift).or(value.shiftRight(128 - shift)).and(MASK_128);
    }

    private static byte[] toBytes16(BigInteger value) {
        byte[] raw = value.toByteArray();
        byte[] out = new byte[16];
        int copyLen = Math.min(16, raw.length);
        System.arraycopy(raw, raw.length - copyLen, out, 16 - copyLen, copyLen);
        return out;
    }

    private static byte[] parseHex16(String hex) {
        if (hex.length() != 32) return null;
        byte[] out = new byte[16];
        for (int i = 0; i < 16; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    public static byte[] fixedZeroKey() {
        return new byte[16];
    }

    @Override
    public String toString() {
        return "N3dsKeys[slots=" + slotCount() + ", generator=" + (generator != null) + "]";
    }
}
