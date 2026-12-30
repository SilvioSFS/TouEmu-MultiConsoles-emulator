// SPDX-License-Identifier: MIT
package org.emu.gamecube;

import org.emu.core.RomImage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Clean-room Nintendo GameCube disc container parser supporting ISO/GCM, CISO, GCZ (zlib) and RVZ.
 * Works both on in-memory RomImages (homebrew/.zip) and streamed 1.35 GiB disc images on disk.
 */
public final class GameCubeDisc {
    public enum Format { ISO_GCM, NKIT_ISO, CISO, GCZ, RVZ, DOL }

    private static final int GC_MAGIC = 0xC2339F3D;
    private static final int GCZ_MAGIC = 0xB10BC001;
    private static final int NKIT_MAGIC = 0x4E4B4954; // "NKIT" at offset 0x0200

    private final Format format;
    private final String gameId;
    private final String title;
    private final GameCubeFirmware.Region region;
    private final long discSize;
    private final long dolOffset;
    private final long fstOffset;
    private final long fstSize;
    private final long nkitOriginalSize;
    private final String formatWarning;

    private GameCubeDisc(Format format, String gameId, String title, GameCubeFirmware.Region region,
                         long discSize, long dolOffset, long fstOffset, long fstSize,
                         long nkitOriginalSize, String formatWarning) {
        this.format = format;
        this.gameId = gameId;
        this.title = title;
        this.region = region;
        this.discSize = discSize;
        this.dolOffset = dolOffset;
        this.fstOffset = fstOffset;
        this.fstSize = fstSize;
        this.nkitOriginalSize = nkitOriginalSize;
        this.formatWarning = formatWarning == null ? "" : formatWarning;
    }

    public static GameCubeDisc parse(RomImage rom) throws IOException {
        byte[] head = readSlice(rom, 0, (int) Math.min(rom.contentSize(), 0x10000));
        if (head.length < 0x40) throw new IOException("Imagem GameCube truncada.");

        if (head[0] == 'C' && head[1] == 'I' && head[2] == 'S' && head[3] == 'O') {
            return parseCiso(rom, head);
        }
        if (ByteBuffer.wrap(head, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() == GCZ_MAGIC) {
            return parseGcz(rom, head);
        }
        if (head[0] == 'R' && head[1] == 'V' && head[2] == 'Z' && head[3] == 1) {
            return parseRvz(rom, head);
        }
        if (ByteBuffer.wrap(head, 0x1C, 4).order(ByteOrder.BIG_ENDIAN).getInt() == GC_MAGIC) {
            boolean isNkit = head.length >= 0x214
                    && ByteBuffer.wrap(head, 0x200, 4).order(ByteOrder.BIG_ENDIAN).getInt() == NKIT_MAGIC;
            if (isNkit) {
                long origSize = Integer.toUnsignedLong(ByteBuffer.wrap(head, 0x210, 4).order(ByteOrder.BIG_ENDIAN).getInt());
                String warn = "Aviso: imagem reduzida .nkit.iso detectada (layout compactado sem padding original; "
                        + "tamanho original " + (origSize / (1024 * 1024)) + " MiB). "
                        + "A leitura usa os offsets FST/DOL reescritos pelo NKit; para fidelidade total de disco, use .iso, .gcm, .ciso ou .gcz.";
                return parseBootHeader(Format.NKIT_ISO, head, 0, rom.contentSize(), origSize, warn);
            }
            return parseBootHeader(Format.ISO_GCM, head, 0, rom.contentSize(), 0L, "");
        }
        if (isLikelyDolHeader(head)) {
            return new GameCubeDisc(Format.DOL, "DOL001", rom.fileName(), GameCubeFirmware.Region.USA,
                    rom.contentSize(), 0, 0, 0, 0L, "");
        }
        throw new IOException("Formato de disco GameCube não reconhecido.");
    }

    public static boolean isLikelyDolHeader(byte[] head) {
        if (head == null || head.length < 0x100) return false;
        ByteBuffer be = ByteBuffer.wrap(head).order(ByteOrder.BIG_ENDIAN);
        int entry = be.getInt(0xE0);
        if ((entry & 0xFE00_0000) != 0x8000_0000) return false;
        int validSections = 0;
        for (int i = 0; i < 18; i++) {
            int off = be.getInt(i * 4);
            int addr = be.getInt(0x48 + i * 4);
            int size = be.getInt(0x90 + i * 4);
            if (size == 0) continue;
            if (off < 0x100 || size < 0 || size > GameCubeMemory.MEM1_SIZE) return false;
            if ((addr & 0xFE00_0000) != 0x8000_0000) return false;
            validSections++;
        }
        return validSections > 0;
    }

    private static GameCubeDisc parseCiso(RomImage rom, byte[] head) throws IOException {
        if (head.length < 0x8000) throw new IOException("Cabeçalho CISO truncado.");
        int blockSize = ByteBuffer.wrap(head, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        int lastMapped = -1;
        for (int i = 0; i < 0x7FF8; i++) {
            if (head[8 + i] == 1) lastMapped = i;
        }
        long logicalSize = (blockSize > 0 && lastMapped >= 0)
                ? (long) (lastMapped + 1) * blockSize
                : rom.contentSize();
        // Block 0 is mapped at map[0] (offset 8); if present, raw disc header begins at 0x8000.
        if (head[8] == 1 && rom.contentSize() >= 0x8040) {
            int toRead = (int) Math.min(0x440, rom.contentSize() - 0x8000);
            byte[] boot = readSlice(rom, 0x8000, toRead);
            if (boot.length >= 0x40 && ByteBuffer.wrap(boot, 0x1C, 4).order(ByteOrder.BIG_ENDIAN).getInt() == GC_MAGIC) {
                return parseBootHeader(Format.CISO, boot, 0, logicalSize, 0L, "");
            }
        }
        return new GameCubeDisc(Format.CISO, "CISO", rom.fileName(), GameCubeFirmware.Region.USA,
                logicalSize, 0, 0, 0, 0L, "");
    }

    private static GameCubeDisc parseGcz(RomImage rom, byte[] head) throws IOException {
        ByteBuffer le = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        long compressedSize = le.getLong(8);
        long uncompressedSize = le.getLong(16);
        int blockSize = le.getInt(24);
        int numBlocks = le.getInt(28);
        long logicalSize = uncompressedSize > 0 ? uncompressedSize : rom.contentSize();
        if (blockSize > 0 && numBlocks > 0) {
            long offsetsPos = 32L;
            long hashesPos = offsetsPos + numBlocks * 8L;
            long dataStart = hashesPos + numBlocks * 4L;
            if (dataStart < rom.contentSize() && offsetsPos + 8 <= head.length) {
                long raw0 = le.getLong((int) offsetsPos);
                boolean uncompressed = (raw0 & 0x8000000000000000L) != 0;
                long off0 = raw0 & 0x7FFFFFFFFFFFFFFFL;
                long nextOff = (numBlocks > 1 && offsetsPos + 16 <= head.length)
                        ? (le.getLong((int) (offsetsPos + 8)) & 0x7FFFFFFFFFFFFFFFL)
                        : (compressedSize > 0 ? compressedSize : (rom.contentSize() - dataStart));
                long compLen = Math.min(nextOff - off0, rom.contentSize() - (dataStart + off0));
                if (compLen > 0 && compLen <= 1024 * 1024) {
                    byte[] block = readSlice(rom, dataStart + off0, (int) compLen);
                    byte[] boot = uncompressed ? block : inflate(block, Math.min(Math.max(blockSize, 0x1000), 65536));
                    if (boot != null && boot.length >= 0x40
                            && ByteBuffer.wrap(boot, 0x1C, 4).order(ByteOrder.BIG_ENDIAN).getInt() == GC_MAGIC) {
                        return parseBootHeader(Format.GCZ, boot, 0, logicalSize, 0L, "");
                    }
                }
            }
        }
        return new GameCubeDisc(Format.GCZ, "GCZ", rom.fileName(), GameCubeFirmware.Region.USA,
                logicalSize, 0, 0, 0, 0L, "");
    }

    private static GameCubeDisc parseRvz(RomImage rom, byte[] head) throws IOException {
        String rvzWarn = "Formato .rvz (compressão Zstandard/RVZPack) ainda não é suportado para execução direta. "
                + "Converta a imagem para .iso, .gcm, .ciso ou .gcz.";
        // Per public WIA/RVZ format: 128-byte GameCube disc header is stored uncompressed inside the WIA disc struct at offset 0x58.
        if (head.length >= 0xD8 && ByteBuffer.wrap(head, 0x58 + 0x1C, 4).order(ByteOrder.BIG_ENDIAN).getInt() == GC_MAGIC) {
            return parseBootHeader(Format.RVZ, head, 0x58, rom.contentSize(), 0L, rvzWarn);
        }
        return new GameCubeDisc(Format.RVZ, "RVZ", rom.fileName(), GameCubeFirmware.Region.USA,
                rom.contentSize(), 0, 0, 0, 0L, rvzWarn);
    }

    private static GameCubeDisc parseBootHeader(Format format, byte[] buf, int off, long discSize,
                                                long nkitOriginalSize, String formatWarning) {
        String id = cleanAscii(buf, off, 6);
        String title = buf.length >= off + 0x60 ? cleanAscii(buf, off + 0x20, 64) : "";
        char regionCode = id.length() >= 4 ? id.charAt(3) : 'E';
        GameCubeFirmware.Region region = switch (regionCode) {
            case 'P', 'D', 'F', 'I', 'S', 'U', 'X', 'Y' -> GameCubeFirmware.Region.EUR;
            case 'J' -> GameCubeFirmware.Region.JAP;
            default -> GameCubeFirmware.Region.USA;
        };
        long dolOff = 0, fstOff = 0, fstSize = 0;
        if (buf.length >= off + 0x430) {
            ByteBuffer be = ByteBuffer.wrap(buf, off, 0x430).order(ByteOrder.BIG_ENDIAN);
            dolOff = Integer.toUnsignedLong(be.getInt(0x420));
            fstOff = Integer.toUnsignedLong(be.getInt(0x424));
            fstSize = Integer.toUnsignedLong(be.getInt(0x428));
        }
        return new GameCubeDisc(format, id.isEmpty() ? format.name() : id,
                title.isEmpty() ? id : title, region, discSize, dolOff, fstOff, fstSize,
                nkitOriginalSize, formatWarning);
    }

    private static byte[] inflate(byte[] compressed, int maxOut) {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            byte[] out = new byte[maxOut];
            int total = 0;
            while (!inflater.finished() && total < maxOut) {
                int n = inflater.inflate(out, total, maxOut - total);
                if (n <= 0) break;
                total += n;
            }
            return total > 0 ? Arrays.copyOf(out, total) : null;
        } catch (DataFormatException e) {
            return null;
        } finally {
            inflater.end();
        }
    }

    private static byte[] readSlice(RomImage rom, long offset, int length) throws IOException {
        if (length <= 0) return new byte[0];
        if (!rom.isStreamed()) {
            byte[] all = rom.bytes();
            if (offset >= all.length) return new byte[0];
            int avail = (int) Math.min(length, all.length - offset);
            return Arrays.copyOfRange(all, (int) offset, (int) offset + avail);
        }
        try (FileChannel channel = FileChannel.open(rom.path(), StandardOpenOption.READ)) {
            if (offset >= channel.size()) return new byte[0];
            int avail = (int) Math.min(length, channel.size() - offset);
            ByteBuffer buf = ByteBuffer.allocate(avail);
            channel.position(offset);
            while (buf.hasRemaining() && channel.read(buf) >= 0) { }
            return buf.array();
        }
    }

    private static String cleanAscii(byte[] data, int off, int len) {
        int end = Math.min(data.length, off + len);
        int actual = off;
        while (actual < end && data[actual] >= 0x20 && data[actual] < 0x7F) actual++;
        return new String(data, off, actual - off, StandardCharsets.US_ASCII).trim();
    }

    public Format format() { return format; }
    public String gameId() { return gameId; }
    public String title() { return title; }
    public GameCubeFirmware.Region region() { return region; }
    public long discSize() { return discSize; }
    public long dolOffset() { return dolOffset; }
    public long fstOffset() { return fstOffset; }
    public long fstSize() { return fstSize; }
    public boolean isNkitReduced() { return format == Format.NKIT_ISO; }
    public long nkitOriginalSize() { return nkitOriginalSize; }
    public String formatWarning() { return formatWarning; }
}
