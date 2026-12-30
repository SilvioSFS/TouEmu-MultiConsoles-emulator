// SPDX-License-Identifier: MIT
package org.emu.gamecube;

import org.emu.core.AsyncDiscReader;
import org.emu.core.DeveloperDiagnostics;
import org.emu.core.RomImage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Clean-room GameCube DVD Interface (DI 0xCC006000), memory-mapped disc stream reader with
 * background sequential prefetch (ISO/GCM, CISO, GCZ) and DOL executable loader per public YAGCD.
 */
public final class GameCubeDvd implements AutoCloseable {
    public record DolLoadResult(boolean loaded, int entryPoint, int bytesLoaded, String note) {}

    private final RomImage rom;
    private final GameCubeDisc disc;
    private AsyncDiscReader reader;
    private byte[] dmaScratch = new byte[65536];

    // DI hardware registers (0xCC006000..0xCC006024)
    private int disr;
    private int dicvr;
    private int dicmdbuf0;
    private int dicmdbuf1;
    private int dicmdbuf2;
    private int dimar;
    private int dilength;
    private int dicr;
    private int diimmbuf;
    private int dicfg = 1;
    private int dmaReadCount;
    private long totalBytesRead;
    private long lastReadOffset;
    private int lastReadLength;
    private String lastCommand = "(nenhum)";
    private final String[] recentReadRing = new String[8];
    private int recentReadCursor;
    private int recentReadCount;
    private int pendingTransferSlices;

    // DVD Audio Streaming (DI 0xE1/0xE2/0xE3/0xE4 + GC DTK 32-byte ADPCM blocks)
    private static final int[] DTK_COEF1 = { 0, 60, 115, 98 };
    private static final int[] DTK_COEF2 = { 0, 0, -52, -55 };
    private boolean audioStreamActive;
    private boolean audioBufferEnabled;
    private int audioBufferSize = 10; // default 10 sectors (32 KiB)
    private long audioStreamStartOffset;
    private long audioStreamCurOffset;
    private long audioStreamLength;
    private final byte[] audioStreamChunk = new byte[4096];
    private int audioStreamChunkPos;
    private int audioStreamChunkLen;
    private final short[] dtkBlockL = new short[28];
    private final short[] dtkBlockR = new short[28];
    private int dtkSampleIndex = 28;
    private int dtkHistL1, dtkHistL2;
    private int dtkHistR1, dtkHistR2;

    // CISO / GCZ metadata cached on demand
    private byte[] cisoMap;
    private int[] cisoPhysBlocks;
    private int cisoBlockSize;
    private int gczBlockSize;
    private long[] gczOffsets;
    private long gczDataStart;
    private int gczCachedBlockIdx = -1;
    private byte[] gczCachedBlockData;

    public GameCubeDvd(RomImage rom, GameCubeDisc disc) {
        this.rom = rom;
        this.disc = disc;
        reset();
    }

    public void reset() {
        disr = 0;
        dicvr = 0;
        dicmdbuf0 = dicmdbuf1 = dicmdbuf2 = 0;
        dimar = dilength = dicr = diimmbuf = 0;
        dicfg = 1;
        dmaReadCount = 0;
        totalBytesRead = 0;
        lastReadOffset = 0;
        lastReadLength = 0;
        lastCommand = "(nenhum)";
        Arrays.fill(recentReadRing, null);
        recentReadCursor = 0;
        recentReadCount = 0;
        pendingTransferSlices = 0;
        audioStreamActive = false;
        audioBufferEnabled = false;
        audioBufferSize = 10;
        audioStreamStartOffset = 0;
        audioStreamCurOffset = 0;
        audioStreamLength = 0;
        audioStreamChunkPos = 0;
        audioStreamChunkLen = 0;
        dtkSampleIndex = 28;
        dtkHistL1 = dtkHistL2 = 0;
        dtkHistR1 = dtkHistR2 = 0;
    }

    public boolean isAudioStreaming() { return audioStreamActive; }
    public boolean isAudioBufferEnabled() { return audioBufferEnabled; }
    public int audioBufferSize() { return audioBufferSize; }
    public long audioStreamStartOffset() { return audioStreamStartOffset; }
    public long audioStreamCurrentOffset() { return audioStreamCurOffset; }
    public long audioStreamLength() { return audioStreamLength; }

    public int dmaReadCount() { return dmaReadCount; }
    public long totalBytesRead() { return totalBytesRead; }
    public AsyncDiscReader asyncReader() { return reader; }

    public DeveloperDiagnostics.DvdStatus diagnosticStatus() {
        List<String> recent = new ArrayList<>(recentReadCount);
        int start = (recentReadCursor - recentReadCount + recentReadRing.length) % recentReadRing.length;
        for (int i = 0; i < recentReadCount; i++) {
            String s = recentReadRing[(start + i) % recentReadRing.length];
            if (s != null) recent.add(s);
        }
        return new DeveloperDiagnostics.DvdStatus(
                dmaReadCount, totalBytesRead, lastReadOffset, lastReadLength,
                lastCommand, disc.format().name(), recent);
    }

    private void recordDvdOp(String opSummary) {
        recentReadRing[recentReadCursor] = opSummary;
        recentReadCursor = (recentReadCursor + 1) % recentReadRing.length;
        if (recentReadCount < recentReadRing.length) recentReadCount++;
    }

    private AsyncDiscReader ensureReader() throws IOException {
        if (reader == null) {
            reader = new AsyncDiscReader(rom);
        }
        return reader;
    }

    @Override
    public void close() {
        if (reader != null) {
            reader.close();
            reader = null;
        }
    }

    /**
     * Loads the main DOL executable from the disc (or directly if the image is a raw .dol)
     * into MEM1 and initializes GameCube OS low-memory boot globals (0x80000000..0x800000FF).
     */
    public DolLoadResult bootIntoMemory(GameCubeMemory mem) throws IOException {
        // Initialize standard OS low-memory globals (YAGCD Memory Map)
        byte[] idBytes = disc.gameId().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        for (int i = 0; i < Math.min(6, idBytes.length); i++) mem.write8(0x8000_0000 + i, idBytes[i]);
        mem.write32(0x8000_001C, 0xC233_9F3D); // GameCube DVD magic
        mem.write32(0x8000_0020, 0x0D15_EA5E); // Boot magic
        mem.write32(0x8000_0024, 1);           // Version
        mem.write32(0x8000_0028, GameCubeMemory.MEM1_SIZE); // Physical memory size = 24 MiB
        mem.write32(0x8000_002C, 0x0000_0001); // Console type = retail
        mem.write32(0x8000_0030, 0x0000_0000); // ArenaLo = 0 so OSInit uses the DOL's own _ArenaLo symbol!
        int arenaHi = 0x8170_0000;
        mem.write32(0x8000_0034, arenaHi);     // ArenaHi
        mem.write32(0x8000_00F0, GameCubeMemory.MEM1_SIZE); // Simulated MEM1 size
        mem.write32(0x8000_00F8, 162_000_000); // Bus clock = 162 MHz
        mem.write32(0x8000_00FC, 486_000_000); // CPU clock = 486 MHz
        mem.write32(0x8000_00CC, disc.region() == GameCubeFirmware.Region.EUR ? 1 : 0); // VI TV mode

        if (disc.format() == GameCubeDisc.Format.RVZ) {
            return new DolLoadResult(false, 0, 0, disc.formatWarning());
        }
        // Load FST into upper MEM1 if present and small enough
        if (disc.fstOffset() > 0 && disc.fstSize() > 0 && disc.fstSize() <= 4 * 1024 * 1024) {
            int fstAddr = (arenaHi - (int) disc.fstSize()) & ~0x1F;
            byte[] fst = readDiscBytes(disc.fstOffset(), (int) disc.fstSize());
            mem.writeBytes(fstAddr, fst, 0, fst.length);
            mem.write32(0x8000_0038, fstAddr);
            mem.write32(0x8000_003C, (int) disc.fstSize());
            arenaHi = fstAddr;
            mem.write32(0x8000_0034, arenaHi);
        }

        // Load 8 KiB BI2 disc info block (disc offset 0x0440) right below FST and store pointer at 0x800000F4
        if (disc.format() != GameCubeDisc.Format.DOL) {
            byte[] bi2 = readDiscBytes(0x0440, 0x2000);
            if (bi2.length >= 0x20) {
                int bi2Addr = (arenaHi - 0x2000) & ~0x1F;
                mem.writeBytes(bi2Addr, bi2, 0, bi2.length);
                mem.write32(0x8000_00F4, bi2Addr);
                arenaHi = bi2Addr;
                mem.write32(0x8000_0034, arenaHi);
            }
        }

        if (disc.dolOffset() == 0 && disc.format() != GameCubeDisc.Format.DOL) {
            return new DolLoadResult(false, 0, 0, "Disco sem offset DOL válido (0x0).");
        }
        long dolOff = disc.format() == GameCubeDisc.Format.DOL ? 0 : disc.dolOffset();
        byte[] dolHeader = readDiscBytes(dolOff, 0x100);
        if (dolHeader.length < 0x100) {
            return new DolLoadResult(false, 0, 0, "Cabeçalho DOL truncado.");
        }
        ByteBuffer be = ByteBuffer.wrap(dolHeader).order(ByteOrder.BIG_ENDIAN);
        // Zero BSS FIRST because on retail GameCube DOLs (CodeWarrior linker), [bssAddr, bssAddr+bssSize)
        // spans across .sdata and .sdata2 (sections 7..17), which must be loaded ON TOP of the zeroed BSS!
        int bssAddr = be.getInt(0xD8);
        int bssSize = be.getInt(0xDC);
        if (bssSize > 0 && bssSize <= GameCubeMemory.MEM1_SIZE && bssAddr != 0) {
            mem.zeroRange(bssAddr, bssSize);
        }
        int totalBytes = 0;
        // 7 text sections (0..6) + 11 data sections (7..17)
        for (int i = 0; i < 18; i++) {
            int secFileOff = be.getInt(i * 4);
            int secAddr = be.getInt(0x48 + i * 4);
            int secSize = be.getInt(0x90 + i * 4);
            if (secSize <= 0 || secSize > GameCubeMemory.MEM1_SIZE) continue;
            byte[] secData = readDiscBytes(dolOff + Integer.toUnsignedLong(secFileOff), secSize);
            mem.writeBytes(secAddr, secData, 0, secData.length);
            totalBytes += secData.length;
        }
        int entry = be.getInt(0xE0);
        if (entry == 0) {
            return new DolLoadResult(false, 0, totalBytes, "Ponto de entrada DOL nulo.");
        }
        return new DolLoadResult(true, entry, totalBytes,
                "DOL carregado em 0x" + Integer.toHexString(entry) + " (" + totalBytes + " B).");
    }

    public int read32(int reg) {
        return switch (reg & 0x3F) {
            case 0x00 -> disr;
            case 0x04 -> dicvr;
            case 0x08 -> dicmdbuf0;
            case 0x0C -> dicmdbuf1;
            case 0x10 -> dicmdbuf2;
            case 0x14 -> dimar;
            case 0x18 -> dilength;
            case 0x1C -> dicr;
            case 0x20 -> diimmbuf;
            case 0x24 -> dicfg;
            default -> 0;
        };
    }

    public void write32(int reg, int value, GameCubeMemory mem) {
        switch (reg & 0x3F) {
            case 0x00 -> {
                // Writing 1 to bits 2, 4, 6 clears DEINT, TCINT, BRKINT
                disr = (disr & ~(value & 0x54)) & ~0x2A | (value & 0x2A);
                updatePiIrq(mem);
            }
            case 0x04 -> {
                dicvr = (dicvr & ~(value & 4)) & ~2 | (value & 2);
                updatePiIrq(mem);
            }
            case 0x08 -> dicmdbuf0 = value;
            case 0x0C -> dicmdbuf1 = value;
            case 0x10 -> dicmdbuf2 = value;
            case 0x14 -> dimar = value & 0x03FF_FFE0;
            case 0x18 -> dilength = value & 0xFFFF_FFE0;
            case 0x1C -> {
                dicr = value & 7;
                if ((dicr & 1) != 0) { // TSTART
                    executeCommand(mem);
                }
            }
            case 0x20 -> diimmbuf = value;
            default -> { }
        }
    }

    private void executeCommand(GameCubeMemory mem) {
        int cmd = (dicmdbuf0 >>> 24) & 0xFF;
        boolean dma = (dicr & 2) != 0;
        int readLen = 0;
        switch (cmd) {
            case 0xA8 -> { // Read Disc (DMA) or Read Disc ID (0xA8000040)
                boolean readDiscId = (dicmdbuf0 & 0xFF) == 0x40;
                long discOff = readDiscId ? 0L : (Integer.toUnsignedLong(dicmdbuf1) << 2);
                int len = readDiscId ? Math.min(dilength, 0x20) : Math.min(dilength, dicmdbuf2);
                int dstAddr = 0x8000_0000 | dimar;
                lastCommand = readDiscId ? "0xA8 ReadDiscID" : "0xA8 ReadDMA";
                lastReadOffset = discOff;
                lastReadLength = len;
                if (dma && len > 0) {
                    try {
                        readLen = readDiscIntoScratch(discOff, len);
                        if (readLen > 0) {
                            mem.writeBytes(dstAddr, dmaScratch, 0, readLen);
                            dimar += readLen;
                            dilength = Math.max(0, dilength - readLen);
                            dmaReadCount++;
                            totalBytesRead += readLen;
                            recordDvdOp(String.format(Locale.ROOT,
                                    "READ off=0x%08X len=%d B -> 0x%08X", discOff, readLen, dstAddr));
                        }
                    } catch (IOException ignored) {
                        disr |= 0x04; // DEINT
                        recordDvdOp(String.format(Locale.ROOT,
                                "READ ERRO off=0x%08X len=%d B", discOff, len));
                    }
                }
            }
            case 0xAB -> { // Seek -> trigger non-blocking background prefetch at target offset
                long seekOff = Integer.toUnsignedLong(dicmdbuf1) << 2;
                lastCommand = "0xAB Seek";
                lastReadOffset = seekOff;
                lastReadLength = 0;
                recordDvdOp(String.format(Locale.ROOT, "SEEK off=0x%08X", seekOff));
                try {
                    if (disc.format() == GameCubeDisc.Format.ISO_GCM
                            || disc.format() == GameCubeDisc.Format.NKIT_ISO) {
                        ensureReader().hintPrefetch(seekOff);
                    }
                } catch (IOException ignored) { }
            }
            case 0x12 -> { // Inquiry -> write standard GC DVD drive revision info
                lastCommand = "0x12 Inquiry";
                recordDvdOp("INQUIRY");
                if (dma && dilength >= 32) {
                    mem.write32(0x8000_0000 | dimar, 0x0000_0002);
                    mem.write32(0x8000_0000 | (dimar + 4), 0x2001_0608);
                    dimar += 32;
                    dilength = 0;
                }
            }
            case 0xE0 -> {
                lastCommand = "0xE0 RequestError";
                diimmbuf = 0; // Request Error -> No Error
            }
            case 0xE1 -> { // AudioStream (YAGCD §5.8.2: subcmd 0x00=Play/Start, 0x01=Stop)
                int sub = (dicmdbuf0 >>> 16) & 0xFF;
                if (sub == 0x00) {
                    long startOff = Integer.toUnsignedLong(dicmdbuf1) << 2;
                    long len = Integer.toUnsignedLong(dicmdbuf2);
                    if (startOff == 0L && len == 0L) {
                        stopAudioStream();
                        lastCommand = "0xE1 AudioStream(Stop)";
                        recordDvdOp("AUDIO_STREAM STOP");
                    } else {
                        startAudioStream(startOff, len);
                        lastCommand = "0xE1 AudioStream(Play)";
                        recordDvdOp(String.format(Locale.ROOT,
                                "AUDIO_STREAM PLAY off=0x%08X len=%d B", startOff, len));
                    }
                } else {
                    stopAudioStream();
                    lastCommand = "0xE1 AudioStream(Stop)";
                    recordDvdOp("AUDIO_STREAM STOP");
                }
            }
            case 0xE2 -> { // RequestAudioStatus (YAGCD §5.8.2: 0=status, 1=start>>2, 2=cur>>2, 3=len)
                int sub = (dicmdbuf0 >>> 16) & 0xFF;
                lastCommand = "0xE2 RequestAudioStatus";
                diimmbuf = switch (sub) {
                    case 0 -> audioStreamActive ? 1 : 0;
                    case 1 -> (int) (audioStreamStartOffset >>> 2);
                    case 2 -> (int) (audioStreamCurOffset >>> 2);
                    case 3 -> (int) audioStreamLength;
                    default -> 0;
                };
            }
            case 0xE3 -> { // StopMotor
                lastCommand = "0xE3 StopMotor";
                stopAudioStream();
                recordDvdOp("STOP_MOTOR");
            }
            case 0xE4 -> { // AudioBufferConfig
                lastCommand = "0xE4 AudioBufferConfig";
                audioBufferEnabled = ((dicmdbuf0 >>> 16) & 0xFF) != 0;
                int sz = dicmdbuf0 & 0x0F;
                audioBufferSize = sz == 0 ? 10 : sz;
                recordDvdOp(String.format(Locale.ROOT, "AUDIO_BUF_CFG en=%s sz=%d",
                        audioBufferEnabled, audioBufferSize));
            }
            default -> {
                lastCommand = String.format(Locale.ROOT, "0x%02X (desconhecido)", cmd);
                recordDvdOp(String.format(Locale.ROOT, "CMD 0x%02X buf1=0x%08X buf2=0x%08X",
                        cmd, dicmdbuf1, dicmdbuf2));
            }
        }
        boolean deferIrq = cmd == 0xA8 && dma && (disr & 0x08) != 0;
        if (deferIrq) {
            // Defer DI TCINT proportionally to transfer size (2..18 slices ≈ 2..20 ms) so
            // DVDReadAsync callers and OS threads finish post-submit state restoration
            // (e.g., JKRHeap::sCurrentHeap in Luigi's Mansion) before DI completion fires.
            pendingTransferSlices = Math.max(2, Math.min(18, 2 + (readLen >>> 14)));
            return;
        }
        dicr &= ~1;     // Clear TSTART
        disr |= 0x10;   // TCINT (transfer complete)
        updatePiIrq(mem);
    }

    /** Completes any deferred async DI DMA transfer interrupt once its slice latency elapses. */
    public void tickSlice(GameCubeMemory mem) {
        if (pendingTransferSlices <= 0) return;
        pendingTransferSlices--;
        if (pendingTransferSlices > 0) return;
        dicr &= ~1;     // Clear TSTART
        disr |= 0x10;   // TCINT (transfer complete)
        updatePiIrq(mem);
    }

    public boolean isInterruptActive() {
        return ((disr & 0x40) != 0 && (disr & 0x20) != 0)
                || ((disr & 0x10) != 0 && (disr & 0x08) != 0)
                || ((disr & 0x04) != 0 && (disr & 0x02) != 0)
                || ((dicvr & 0x04) != 0 && (dicvr & 0x02) != 0);
    }

    private void updatePiIrq(GameCubeMemory mem) {
        mem.setPiInterrupt(GameCubeMemory.PI_IRQ_DI, isInterruptActive());
    }

    private void startAudioStream(long startOffset, long length) {
        audioStreamStartOffset = startOffset & ~31L;
        audioStreamCurOffset = audioStreamStartOffset;
        audioStreamLength = length & ~31L;
        audioStreamActive = audioStreamLength >= 32L;
        audioStreamChunkPos = 0;
        audioStreamChunkLen = 0;
        dtkSampleIndex = 28;
        dtkHistL1 = dtkHistL2 = 0;
        dtkHistR1 = dtkHistR2 = 0;
        if (audioStreamActive) {
            try {
                if (disc.format() == GameCubeDisc.Format.ISO_GCM
                        || disc.format() == GameCubeDisc.Format.NKIT_ISO) {
                    ensureReader().hintPrefetch(audioStreamStartOffset);
                }
            } catch (IOException ignored) { }
        }
    }

    private void stopAudioStream() {
        audioStreamActive = false;
        audioStreamChunkPos = 0;
        audioStreamChunkLen = 0;
        dtkSampleIndex = 28;
    }

    /**
     * Decodes one stereo PCM16 frame from an active GameCube DVD DTK ADPCM audio stream
     * (32-byte frames -> 28 stereo samples per public YAGCD §5.8.5), with zero per-sample allocation.
     */
    public boolean readNextAudioStreamSample(short[] outStereoLR) {
        if (!audioStreamActive || outStereoLR == null || outStereoLR.length < 2) return false;
        if (dtkSampleIndex >= 28) {
            if (!decodeNextDtkBlock()) {
                return false;
            }
        }
        outStereoLR[0] = dtkBlockL[dtkSampleIndex];
        outStereoLR[1] = dtkBlockR[dtkSampleIndex];
        dtkSampleIndex++;
        return true;
    }

    private boolean decodeNextDtkBlock() {
        long end = audioStreamStartOffset + audioStreamLength;
        if (audioStreamCurOffset + 32L > end) {
            stopAudioStream();
            return false;
        }
        if (audioStreamChunkPos + 32 > audioStreamChunkLen) {
            int want = (int) Math.min(audioStreamChunk.length, end - audioStreamCurOffset);
            want &= ~31;
            if (want < 32) {
                stopAudioStream();
                return false;
            }
            try {
                int got = readDiscIntoBuffer(audioStreamCurOffset, audioStreamChunk, want);
                if (got < 32) {
                    stopAudioStream();
                    return false;
                }
                audioStreamChunkPos = 0;
                audioStreamChunkLen = got & ~31;
            } catch (IOException e) {
                stopAudioStream();
                return false;
            }
        }
        int base = audioStreamChunkPos;
        int hdrL = audioStreamChunk[base] & 0xFF;
        int hdrR = audioStreamChunk[base + 1] & 0xFF;
        int shiftL = Math.max(0, 12 - (hdrL & 0x0F));
        int shiftR = Math.max(0, 12 - (hdrR & 0x0F));
        int cL1 = DTK_COEF1[(hdrL >>> 4) & 3];
        int cL2 = DTK_COEF2[(hdrL >>> 4) & 3];
        int cR1 = DTK_COEF1[(hdrR >>> 4) & 3];
        int cR2 = DTK_COEF2[(hdrR >>> 4) & 3];
        int hL1 = dtkHistL1, hL2 = dtkHistL2;
        int hR1 = dtkHistR1, hR2 = dtkHistR2;
        for (int i = 0; i < 28; i++) {
            int b = audioStreamChunk[base + 4 + i] & 0xFF;
            int nibL = (b & 0x0F);
            if (nibL >= 8) nibL -= 16;
            int nibR = (b >>> 4) & 0x0F;
            if (nibR >= 8) nibR -= 16;
            int predL = (cL1 * hL1 + cL2 * hL2 + 32) >> 6;
            int predR = (cR1 * hR1 + cR2 * hR2 + 32) >> 6;
            int sL = clamp16((nibL << shiftL) + predL);
            int sR = clamp16((nibR << shiftR) + predR);
            dtkBlockL[i] = (short) sL;
            dtkBlockR[i] = (short) sR;
            hL2 = hL1; hL1 = sL;
            hR2 = hR1; hR1 = sR;
        }
        dtkHistL1 = hL1; dtkHistL2 = hL2;
        dtkHistR1 = hR1; dtkHistR2 = hR2;
        audioStreamChunkPos += 32;
        audioStreamCurOffset += 32L;
        dtkSampleIndex = 0;
        return true;
    }

    private static int clamp16(int v) {
        return v < -32768 ? -32768 : (v > 32767 ? 32767 : v);
    }

    private int readDiscIntoBuffer(long discOffset, byte[] dst, int length) throws IOException {
        if (length <= 0) return 0;
        if (disc.format() == GameCubeDisc.Format.ISO_GCM
                || disc.format() == GameCubeDisc.Format.NKIT_ISO
                || disc.format() == GameCubeDisc.Format.DOL) {
            int got = ensureReader().readInto(discOffset, dst, 0, length);
            if (got < 0) got = 0;
            if (got < length) {
                Arrays.fill(dst, got, length, (byte) 0);
            }
            return length;
        }
        byte[] chunk = readDiscBytes(discOffset, length);
        int n = Math.min(length, chunk.length);
        System.arraycopy(chunk, 0, dst, 0, n);
        if (n < length) Arrays.fill(dst, n, length, (byte) 0);
        return length;
    }

    private int readDiscIntoScratch(long discOffset, int length) throws IOException {
        if (length <= 0) return 0;
        if (dmaScratch.length < length) {
            dmaScratch = new byte[Math.max(length, dmaScratch.length * 2)];
        }
        return readDiscIntoBuffer(discOffset, dmaScratch, length);
    }

    public byte[] readDiscBytes(long discOffset, int length) throws IOException {
        if (length <= 0) return new byte[0];
        return switch (disc.format()) {
            case ISO_GCM, NKIT_ISO, DOL -> readRaw(discOffset, length);
            case CISO -> readCiso(discOffset, length);
            case GCZ -> readGcz(discOffset, length);
            case RVZ -> throw new IOException(disc.formatWarning());
        };
    }

    private byte[] readCiso(long discOffset, int length) throws IOException {
        if (cisoMap == null) {
            byte[] hdr = readRaw(0, 0x8000);
            if (hdr.length < 0x8000) return new byte[length];
            cisoBlockSize = ByteBuffer.wrap(hdr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            cisoMap = Arrays.copyOfRange(hdr, 8, 0x8000);
            cisoPhysBlocks = new int[cisoMap.length];
            int phys = 0;
            for (int i = 0; i < cisoMap.length; i++) {
                cisoPhysBlocks[i] = phys;
                if (cisoMap[i] == 1) phys++;
            }
        }
        if (cisoBlockSize <= 0) return new byte[length];
        byte[] out = new byte[length];
        int pos = 0;
        while (pos < length) {
            long off = discOffset + pos;
            int blockIdx = (int) (off / cisoBlockSize);
            int inBlock = (int) (off % cisoBlockSize);
            int chunk = Math.min(length - pos, cisoBlockSize - inBlock);
            if (blockIdx >= 0 && blockIdx < cisoMap.length && cisoMap[blockIdx] == 1) {
                long physOff = 0x8000L + (long) cisoPhysBlocks[blockIdx] * cisoBlockSize + inBlock;
                int got = ensureReader().readInto(physOff, out, pos, chunk);
                if (got < 0) break;
            }
            pos += chunk;
        }
        return out;
    }

    private byte[] readGcz(long discOffset, int length) throws IOException {
        if (gczOffsets == null) {
            byte[] hdr = readRaw(0, 32);
            if (hdr.length < 32) return new byte[length];
            ByteBuffer le = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
            gczBlockSize = le.getInt(24);
            int numBlocks = le.getInt(28);
            byte[] tbl = readRaw(32, numBlocks * 8);
            ByteBuffer tb = ByteBuffer.wrap(tbl).order(ByteOrder.LITTLE_ENDIAN);
            gczOffsets = new long[numBlocks];
            for (int i = 0; i < numBlocks; i++) gczOffsets[i] = tb.getLong(i * 8);
            gczDataStart = 32L + numBlocks * 12L;
        }
        if (gczBlockSize <= 0 || gczOffsets.length == 0) return new byte[length];
        byte[] out = new byte[length];
        int pos = 0;
        while (pos < length) {
            long off = discOffset + pos;
            int blockIdx = (int) (off / gczBlockSize);
            int inBlock = (int) (off % gczBlockSize);
            int chunk = Math.min(length - pos, gczBlockSize - inBlock);
            if (blockIdx >= 0 && blockIdx < gczOffsets.length) {
                byte[] dec;
                if (blockIdx == gczCachedBlockIdx && gczCachedBlockData != null) {
                    dec = gczCachedBlockData;
                } else {
                    long raw = gczOffsets[blockIdx];
                    boolean uncompressed = (raw & 0x8000_0000_0000_0000L) != 0;
                    long start = raw & 0x7FFF_FFFF_FFFF_FFFFL;
                    long end = blockIdx + 1 < gczOffsets.length
                            ? (gczOffsets[blockIdx + 1] & 0x7FFF_FFFF_FFFF_FFFFL)
                            : (rom.contentSize() - gczDataStart);
                    int compLen = (int) Math.max(0, Math.min(1024 * 1024, end - start));
                    byte[] rawBlock = readRaw(gczDataStart + start, compLen);
                    dec = uncompressed ? rawBlock : inflate(rawBlock, gczBlockSize);
                    gczCachedBlockIdx = blockIdx;
                    gczCachedBlockData = dec;
                }
                if (dec != null && inBlock < dec.length) {
                    System.arraycopy(dec, inBlock, out, pos, Math.min(chunk, dec.length - inBlock));
                }
            }
            pos += chunk;
        }
        return out;
    }

    private static byte[] inflate(byte[] compressed, int maxOut) {
        Inflater inf = new Inflater();
        try {
            inf.setInput(compressed);
            byte[] out = new byte[maxOut];
            int total = 0;
            while (!inf.finished() && total < maxOut) {
                int n = inf.inflate(out, total, maxOut - total);
                if (n <= 0) break;
                total += n;
            }
            return total > 0 ? Arrays.copyOf(out, total) : null;
        } catch (DataFormatException e) {
            return null;
        } finally {
            inf.end();
        }
    }

    private byte[] readRaw(long offset, int length) throws IOException {
        if (length <= 0) return new byte[0];
        return ensureReader().readBytes(offset, length);
    }
}
