package org.example.touemu.n3ds;

import org.example.touemu.core.AsyncDiscReader;
import org.example.touemu.core.RomImage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Clean-room Nintendo 3DS virtual filesystem supporting memory-mapped/prefetched RomFS
 * (per public 3dbrew RomFS layout), SDMC and in-memory SaveData archives for HLE fs:USER calls.
 */
public final class N3dsFileSystem implements AutoCloseable {
    public static final int ARCHIVE_ROMFS = 0x0000_0003;
    public static final int ARCHIVE_SAVEDATA = 0x0000_0004;
    public static final int ARCHIVE_SDMC = 0x0000_0009;

    private final Map<String, byte[]> romFsFiles = new LinkedHashMap<>();
    private final Map<String, byte[]> sdmcFiles = new LinkedHashMap<>();
    private final Map<String, byte[]> saveFiles = new LinkedHashMap<>();
    private byte[] rawRomFs = new byte[0];
    private RomImage streamedRom;
    private AsyncDiscReader streamedReader;
    private long streamedRomFsOffset;
    private long streamedRomFsSize;
    private byte[] streamedRomFsKey;
    private byte[] streamedRomFsIv;
    private long streamedRomFsLevel3Rel;

    public void reset() {
        romFsFiles.clear();
        sdmcFiles.clear();
        saveFiles.clear();
        rawRomFs = new byte[0];
        closeStreamedReader();
        streamedRom = null;
        streamedRomFsOffset = 0;
        streamedRomFsSize = 0;
        streamedRomFsKey = null;
        streamedRomFsIv = null;
        streamedRomFsLevel3Rel = 0;
    }

    @Override
    public void close() {
        closeStreamedReader();
    }

    private void closeStreamedReader() {
        if (streamedReader != null) {
            streamedReader.close();
            streamedReader = null;
        }
    }

    public AsyncDiscReader asyncRomFsReader() { return streamedReader; }

    /** Mounts a large NCCH RomFS via memory-mapped AsyncDiscReader with background prefetch. */
    public void mountStreamedRomFs(RomImage rom, long romFsAbsOff, long romFsSize) throws IOException {
        mountStreamedRomFs(rom, romFsAbsOff, romFsSize, null, null);
    }

    /**
     * Mounts a large NCCH RomFS (plaintext or AES-128-CTR encrypted) via memory-mapped
     * AsyncDiscReader with transparent on-the-fly CTR decryption when aesKey/baseIv are provided.
     */
    public void mountStreamedRomFs(RomImage rom, long romFsAbsOff, long romFsSize,
                                   byte[] aesKey, byte[] baseIv) throws IOException {
        romFsFiles.clear();
        rawRomFs = new byte[0];
        closeStreamedReader();
        streamedRom = null;
        streamedRomFsOffset = 0;
        streamedRomFsSize = 0;
        streamedRomFsKey = null;
        streamedRomFsIv = null;
        streamedRomFsLevel3Rel = 0;
        if (rom == null || romFsSize < 0x28) return;
        AsyncDiscReader reader = new AsyncDiscReader(rom);
        try {
            byte[] head = reader.readBytes(romFsAbsOff, (int) Math.min(0x2000, romFsSize));
            if (aesKey != null && baseIv != null) {
                head = N3dsKeys.decryptAesCtrAtOffset(aesKey, baseIv, 0L, head, 0, head.length);
            }
            long level3Rel = 0;
            if (head.length >= 0x60 && head[0] == 'I' && head[1] == 'V' && head[2] == 'F' && head[3] == 'C') {
                ByteBuffer le = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
                long masterHashSize = Integer.toUnsignedLong(le.getInt(0x08));
                int l3BlockLog2 = le.getInt(0x4C);
                long blockAlign = (l3BlockLog2 >= 9 && l3BlockLog2 <= 20) ? (1L << l3BlockLog2) : 0x1000L;
                long candidate = ((0x60L + masterHashSize) + (blockAlign - 1)) & ~(blockAlign - 1);
                if (candidate < romFsSize) {
                    byte[] l3 = reader.readBytes(romFsAbsOff + candidate, 0x28);
                    if (aesKey != null && baseIv != null) {
                        l3 = N3dsKeys.decryptAesCtrAtOffset(aesKey, baseIv, candidate, l3, 0, l3.length);
                    }
                    if (l3.length >= 4 && ByteBuffer.wrap(l3).order(ByteOrder.LITTLE_ENDIAN).getInt(0) == 0x28) {
                        level3Rel = candidate;
                    } else {
                        level3Rel = 0x1000L;
                    }
                }
            }
            streamedRom = rom;
            streamedReader = reader;
            streamedRomFsOffset = romFsAbsOff + level3Rel;
            streamedRomFsSize = Math.max(0L, romFsSize - level3Rel);
            streamedRomFsKey = aesKey == null ? null : aesKey.clone();
            streamedRomFsIv = baseIv == null ? null : baseIv.clone();
            streamedRomFsLevel3Rel = level3Rel;
            reader.hintPrefetch(streamedRomFsOffset);
        } catch (IOException | RuntimeException e) {
            reader.close();
            throw e;
        }
    }

    public boolean hasStreamedRomFs() { return streamedRom != null && streamedReader != null && streamedRomFsSize > 0; }
    public long romFsTotalSize() { return hasStreamedRomFs() ? streamedRomFsSize : rawRomFs.length; }

    public int readRomFsRange(long offset, byte[] dst, int dstOff, int len) {
        if (offset < 0 || len <= 0) return 0;
        if (hasStreamedRomFs()) {
            if (offset >= streamedRomFsSize) return 0;
            int avail = (int) Math.min(len, streamedRomFsSize - offset);
            try {
                int got = streamedReader.readInto(streamedRomFsOffset + offset, dst, dstOff, avail);
                if (got > 0 && streamedRomFsKey != null && streamedRomFsIv != null) {
                    byte[] dec = N3dsKeys.decryptAesCtrAtOffset(streamedRomFsKey, streamedRomFsIv,
                            streamedRomFsLevel3Rel + offset, dst, dstOff, got);
                    System.arraycopy(dec, 0, dst, dstOff, got);
                }
                return got;
            } catch (IOException e) {
                return 0;
            }
        }
        if (offset >= rawRomFs.length) return 0;
        int avail = (int) Math.min(len, rawRomFs.length - offset);
        System.arraycopy(rawRomFs, (int) offset, dst, dstOff, avail);
        return avail;
    }

    public void mountRawRomFs(byte[] data) {
        romFsFiles.clear();
        rawRomFs = data == null ? new byte[0] : data.clone();
        if (rawRomFs.length < 0x28) return;
        // Skip IVFC wrapper if present to find the Level 3 RomFS header (headerLength == 0x28).
        int base = 0;
        if (rawRomFs.length >= 0x1000 && rawRomFs[0] == 'I' && rawRomFs[1] == 'V'
                && rawRomFs[2] == 'F' && rawRomFs[3] == 'C') {
            base = 0x1000;
        }
        if (base + 0x28 > rawRomFs.length) return;
        ByteBuffer le = ByteBuffer.wrap(rawRomFs, base, rawRomFs.length - base).order(ByteOrder.LITTLE_ENDIAN);
        int headerLen = le.getInt(0);
        if (headerLen != 0x28) return;
        int dirMetaOff = le.getInt(0x0C);
        int dirMetaLen = le.getInt(0x10);
        int fileMetaOff = le.getInt(0x1C);
        int fileMetaLen = le.getInt(0x20);
        int dataOff = le.getInt(0x24);
        if (dirMetaOff < 0x28 || dirMetaLen < 24 || fileMetaOff < 0 || dataOff < 0
                || base + dirMetaOff + dirMetaLen > rawRomFs.length
                || base + fileMetaOff + fileMetaLen > rawRomFs.length) {
            return;
        }
        walkDir(base, dirMetaOff, dirMetaLen, fileMetaOff, dataOff, 0, "", new java.util.HashSet<>());
    }

    private void walkDir(int base, int dirMetaOff, int dirMetaLen, int fileMetaOff, int dataOff,
                         int dirEntryOff, String prefix, java.util.Set<Integer> visited) {
        if (dirEntryOff < 0 || dirEntryOff + 24 > dirMetaLen || !visited.add(dirEntryOff) || visited.size() > 4096) {
            return;
        }
        int pos = base + dirMetaOff + dirEntryOff;
        if (pos < 0 || pos + 24 > rawRomFs.length) return;
        ByteBuffer le = ByteBuffer.wrap(rawRomFs).order(ByteOrder.LITTLE_ENDIAN);
        int sibling = le.getInt(pos + 4);
        int childDir = le.getInt(pos + 8);
        int childFile = le.getInt(pos + 12);
        int nameBytes = le.getInt(pos + 20);
        String name = nameBytes > 0 && pos + 24 + nameBytes <= rawRomFs.length
                ? new String(rawRomFs, pos + 24, nameBytes, StandardCharsets.UTF_16LE) : "";
        String currentPath = name.isEmpty() ? prefix : (prefix + "/" + name);

        int f = childFile;
        int guard = 0;
        while (f != -1 && f >= 0 && guard++ < 4096) {
            int fpos = base + fileMetaOff + f;
            if (fpos + 32 > rawRomFs.length) break;
            int fSibling = le.getInt(fpos + 4);
            long fDataOff = le.getLong(fpos + 8);
            long fDataLen = le.getLong(fpos + 16);
            int fNameBytes = le.getInt(fpos + 28);
            String fName = fNameBytes > 0 && fpos + 32 + fNameBytes <= rawRomFs.length
                    ? new String(rawRomFs, fpos + 32, fNameBytes, StandardCharsets.UTF_16LE) : "";
            long abs = base + (long) dataOff + fDataOff;
            if (!fName.isEmpty() && abs >= 0 && fDataLen >= 0 && abs + fDataLen <= rawRomFs.length) {
                romFsFiles.put(normalize(currentPath + "/" + fName),
                        Arrays.copyOfRange(rawRomFs, (int) abs, (int) (abs + fDataLen)));
            }
            if (fSibling == f) break;
            f = fSibling;
        }
        if (childDir != -1 && childDir > 0) {
            walkDir(base, dirMetaOff, dirMetaLen, fileMetaOff, dataOff, childDir, currentPath, visited);
        }
        if (sibling != -1 && sibling > 0 && dirEntryOff != 0) {
            walkDir(base, dirMetaOff, dirMetaLen, fileMetaOff, dataOff, sibling, prefix, visited);
        }
    }

    public void putVirtualFile(int archiveId, String path, byte[] data) {
        mapFor(archiveId).put(normalize(path), data == null ? new byte[0] : data.clone());
    }

    public byte[] readFile(int archiveId, String path) {
        if (archiveId == ARCHIVE_ROMFS && (path == null || path.isEmpty() || path.equals("/"))) {
            return rawRomFs;
        }
        return mapFor(archiveId).get(normalize(path));
    }

    public int writeFile(int archiveId, String path, long offset, byte[] data) {
        if (archiveId == ARCHIVE_ROMFS) return -1;
        Map<String, byte[]> map = mapFor(archiveId);
        String key = normalize(path);
        byte[] existing = map.getOrDefault(key, new byte[0]);
        int end = (int) Math.min(Integer.MAX_VALUE, offset + data.length);
        byte[] out = existing.length >= end ? existing : Arrays.copyOf(existing, end);
        System.arraycopy(data, 0, out, (int) offset, data.length);
        map.put(key, out);
        return data.length;
    }

    public boolean deleteFile(int archiveId, String path) {
        if (archiveId == ARCHIVE_ROMFS) return false;
        return mapFor(archiveId).remove(normalize(path)) != null;
    }

    public int romFsFileCount() { return romFsFiles.size(); }
    public int saveFileCount() { return saveFiles.size(); }
    public byte[] rawRomFs() { return rawRomFs; }

    /** Serializes SaveData archive into a deterministic binary blob for .sav persistence. */
    public byte[] serializeSaveData() {
        return serializeSaveData(0);
    }

    /**
     * Serializes SaveData archive into a deterministic 3DSV binary blob, padded to
     * {@code minPaddedBytes} (e.g. the cartridge's ExHeader SaveDataSize) when > 0.
     */
    public byte[] serializeSaveData(int minPaddedBytes) {
        if (saveFiles.isEmpty() && minPaddedBytes <= 0) return new byte[0];
        int content = 8;
        for (var e : saveFiles.entrySet()) {
            content += 8 + e.getKey().getBytes(StandardCharsets.UTF_8).length + e.getValue().length;
        }
        int total = Math.max(content, minPaddedBytes);
        ByteBuffer out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN);
        out.put((byte) '3').put((byte) 'D').put((byte) 'S').put((byte) 'V');
        out.putInt(saveFiles.size());
        for (var e : saveFiles.entrySet()) {
            byte[] k = e.getKey().getBytes(StandardCharsets.UTF_8);
            byte[] v = e.getValue();
            out.putInt(k.length).put(k).putInt(v.length).put(v);
        }
        return out.array();
    }

    /** Restores SaveData archive from a persisted .sav blob. */
    public void restoreSaveData(byte[] blob) {
        saveFiles.clear();
        if (blob == null || blob.length < 8
                || blob[0] != '3' || blob[1] != 'D' || blob[2] != 'S' || blob[3] != 'V') {
            return;
        }
        ByteBuffer le = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN);
        int count = le.getInt(4);
        int pos = 8;
        for (int i = 0; i < count && pos + 8 <= blob.length; i++) {
            int kLen = le.getInt(pos);
            pos += 4;
            if (kLen < 0 || pos + kLen + 4 > blob.length) break;
            String key = new String(blob, pos, kLen, StandardCharsets.UTF_8);
            pos += kLen;
            int vLen = le.getInt(pos);
            pos += 4;
            if (vLen < 0 || pos + vLen > blob.length) break;
            saveFiles.put(normalize(key), Arrays.copyOfRange(blob, pos, pos + vLen));
            pos += vLen;
        }
    }

    private Map<String, byte[]> mapFor(int archiveId) {
        return switch (archiveId) {
            case ARCHIVE_ROMFS -> romFsFiles;
            case ARCHIVE_SAVEDATA -> saveFiles;
            default -> sdmcFiles;
        };
    }

    private static String normalize(String path) {
        if (path == null || path.isEmpty()) return "/";
        String p = path.replace('\\', '/');
        if (!p.startsWith("/")) p = "/" + p;
        return p;
    }
}
