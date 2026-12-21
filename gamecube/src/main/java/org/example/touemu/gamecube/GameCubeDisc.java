package org.example.touemu.gamecube;

import org.example.touemu.core.RomImage;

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
    public enum Format { ISO_GCM, CISO, GCZ, RVZ, DOL }

    private static final int GC_MAGIC = 0xC2339F3D;
    private static final int GCZ_MAGIC = 0xB10BC001;

    private final Format format;
    private final String gameId;
    private final String title;
    private final GameCubeFirmware.Region region;
    private final long discSize;
    private final long dolOffset;
    private final long fstOffset;
    private final long fstSize;

    private GameCubeDisc(Format format, String gameId, String title, GameCubeFirmware.Region region,
                         long discSize, long dolOffset, long fstOffset, long fstSize) {
        this.format = format;
        this.gameId = gameId;
        this.title = title;
        this.region = region;
        this.discSize = discSize;
        this.dolOffset = dolOffset;
        this.fstOffset = fstOffset;
        this.fstSize = fstSize;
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
            return parseBootHeader(Format.ISO_GCM, head, 0, rom.contentSize());
        }
        if (isLikelyDolHeader(head)) {
            return new GameCubeDisc(Format.DOL, "DOL001", rom.fileName(), GameCubeFirmware.Region.USA,
                    rom.contentSize(), 0, 0, 0);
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
        // Block 0 is mapped at map[0] (offset 8); if present, raw disc header begins at 0x8000.
        if (head[8] == 1 && rom.contentSize() >= 0x8440) {
            byte[] boot = readSlice(rom, 0x8000, 0x440);
            if (boot.length >= 0x40 && ByteBuffer.wrap(boot, 0x1C, 4).order(ByteOrder.BIG_ENDIAN).getInt() == GC_MAGIC) {
                return parseBootHeader(Format.CISO, boot, 0, rom.contentSize());
            }
        }
        return new GameCubeDisc(Format.CISO, "CISO", rom.fileName(), GameCubeFirmware.Region.USA,
                rom.contentSize(), 0, 0, 0);
    }

    private static GameCubeDisc parseGcz(RomImage rom, byte[] head) throws IOException {
        ByteBuffer le = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        int blockSize = le.getInt(24);
        int numBlocks = le.getInt(28);
        if (blockSize > 0 && numBlocks > 0) {
            long offsetsPos = 32L;
            long hashesPos = offsetsPos + numBlocks * 8L;
            long dataStart = hashesPos + numBlocks * 4L;
            if (dataStart < rom.contentSize() && offsetsPos + 8 <= head.length) {
                long raw0 = le.getLong((int) offsetsPos);
                boolean uncompressed = (raw0 & 0x8000000000000000L) != 0;
                long off0 = raw0 & 0x7FFFFFFFFFFFFFFFL;
                long compLen = numBlocks > 1 && offsetsPos + 16 <= head.length
                        ? (le.getLong((int) (offsetsPos + 8)) & 0x7FFFFFFFFFFFFFFFL) - off0
                        : Math.min(blockSize, rom.contentSize() - dataStart);
                if (compLen > 0 && compLen <= 1024 * 1024) {
                    byte[] block = readSlice(rom, dataStart + off0, (int) compLen);
                    byte[] boot = uncompressed ? block : inflate(block, Math.min(blockSize, 0x1000));
                    if (boot != null && boot.length >= 0x40
                            && ByteBuffer.wrap(boot, 0x1C, 4).order(ByteOrder.BIG_ENDIAN).getInt() == GC_MAGIC) {
                        return parseBootHeader(Format.GCZ, boot, 0, rom.contentSize());
                    }
                }
            }
        }
        return new GameCubeDisc(Format.GCZ, "GCZ", rom.fileName(), GameCubeFirmware.Region.USA,
                rom.contentSize(), 0, 0, 0);
    }

    private static GameCubeDisc parseRvz(RomImage rom, byte[] head) throws IOException {
        // Per public WIA/RVZ format: 128-byte GameCube disc header is stored uncompressed inside the WIA disc struct at offset 0x58.
        if (head.length >= 0xD8 && ByteBuffer.wrap(head, 0x58 + 0x1C, 4).order(ByteOrder.BIG_ENDIAN).getInt() == GC_MAGIC) {
            return parseBootHeader(Format.RVZ, head, 0x58, rom.contentSize());
        }
        return new GameCubeDisc(Format.RVZ, "RVZ", rom.fileName(), GameCubeFirmware.Region.USA,
                rom.contentSize(), 0, 0, 0);
    }

    private static GameCubeDisc parseBootHeader(Format format, byte[] buf, int off, long discSize) {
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
                title.isEmpty() ? id : title, region, discSize, dolOff, fstOff, fstSize);
    }

    private static byte[] inflate(byte[] compressed, int maxOut) {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            byte[] out = new byte[maxOut];
            int count = inflater.inflate(out);
            return count > 0 ? Arrays.copyOf(out, count) : null;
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
}
