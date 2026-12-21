package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.GraphicsQuality;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.core.VisualGeneration;
import org.example.touemu.gamecube.GameCubeConsole;
import org.example.touemu.gamecube.GameCubeDisc;
import org.example.touemu.gamecube.GameCubeFirmware;
import org.example.touemu.n3ds.N3dsCartridge;
import org.example.touemu.n3ds.N3dsConsole;
import org.example.touemu.n3ds.N3dsFirmware;
import org.example.touemu.n3ds.N3dsKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class NextGenInfrastructureTest {
    @TempDir Path temp;

    @Test
    void n3dsFormatsZipDetectionCryptoAndFirmwareValidationWorkEndToEnd() throws Exception {
        // 1) .3dsx inside a .zip
        byte[] dsx = new byte[0x80];
        System.arraycopy("3DSX".getBytes(StandardCharsets.US_ASCII), 0, dsx, 0, 4);
        ByteBuffer.wrap(dsx).order(ByteOrder.LITTLE_ENDIAN).putShort(4, (short) 0x20).putInt(12, 0x40);
        Path zipPath = temp.resolve("demo.zip");
        try (var zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry("demo.3dsx"));
            zos.write(dsx);
        }
        var entries = RomLoader.listZipEntries(zipPath);
        assertEquals(1, entries.size());
        RomImage dsxRom = RomLoader.loadZipEntry(zipPath, entries.get(0));
        assertEquals(ConsoleType.N3DS, dsxRom.type());
        try (var console = new N3dsConsole(dsxRom, temp.resolve("bios-empty"))) {
            assertEquals(N3dsCartridge.Format.THREEDSX, console.cartridge().format());
            assertEquals(N3dsCartridge.CryptoStatus.NOT_ENCRYPTED, console.cartridge().cryptoStatus());
            console.runFrame();
            int[] px = new int[console.width() * console.height()];
            console.copyArgbTo(px);
            assertNotEquals(0, px[0]);
        }

        // 2) Encrypted NCCH (.cxi) decrypted via CTR KeyScrambler + aes_keys.txt
        String keyXHex = "0123456789ABCDEF0123456789ABCDEF";
        String genHex  = "1FF9E9AAC5FE0408024591DC5D52768A";
        Path biosDir = temp.resolve("bios-3ds");
        Files.createDirectories(biosDir);
        Files.writeString(biosDir.resolve("aes_keys.txt"),
                "generator=" + genHex + "\nslot0x2CKeyX=" + keyXHex + "\n");
        Files.write(biosDir.resolve("boot9.bin"), new byte[N3dsFirmware.BOOTROM_FULL_BYTES]);
        Files.write(biosDir.resolve("boot11.bin"), new byte[1234]); // invalid size

        N3dsFirmware fw = N3dsFirmware.inspect(biosDir);
        assertEquals(N3dsFirmware.Status.LOADED, fw.keysItem().status());
        assertEquals(N3dsFirmware.Status.LOADED, fw.boot9Item().status());
        assertEquals(N3dsFirmware.Status.INVALID, fw.boot11Item().status());
        assertTrue(fw.boot11Item().detail().contains("1234"));

        byte[] cxi = new byte[0x600];
        for (int i = 0; i < 16; i++) cxi[i] = (byte) (0xA0 + i); // KeyY in NCCH signature[0..15]
        System.arraycopy("NCCH".getBytes(StandardCharsets.US_ASCII), 0, cxi, 0x100, 4);
        long partId = 0x0004000000123400L;
        ByteBuffer le = ByteBuffer.wrap(cxi).order(ByteOrder.LITTLE_ENDIAN);
        le.putLong(0x108, partId);
        le.putLong(0x118, partId);
        System.arraycopy("CTR-P-TEST".getBytes(StandardCharsets.US_ASCII), 0, cxi, 0x150, 10);
        le.putInt(0x180, 0x400); // ExHeader present
        cxi[0x18F] = 0x00;       // Encrypted (NoCrypto=0, FixedKey=0)

        byte[] plainExHeader = new byte[0x400];
        System.arraycopy("TOU3DS01".getBytes(StandardCharsets.US_ASCII), 0, plainExHeader, 0, 8);
        byte[] normalKey = fw.keys().deriveNcchKey(0x2C, java.util.Arrays.copyOfRange(cxi, 0, 16));
        assertNotNull(normalKey);
        // AES-CTR is symmetric (encrypt == decrypt).
        byte[] encryptedExHeader = N3dsKeys.decryptAesCtr(normalKey, N3dsKeys.ncchSectionIv(partId, 1),
                plainExHeader, 0, plainExHeader.length);
        System.arraycopy(encryptedExHeader, 0, cxi, 0x200, 0x400);

        Path cxiPath = Files.write(temp.resolve("test.cxi"), cxi);
        RomImage cxiRom = RomLoader.load(cxiPath);
        assertEquals(ConsoleType.N3DS, cxiRom.type());
        try (var encWithoutKeys = new N3dsConsole(cxiRom, temp.resolve("no-keys"))) {
            assertEquals(N3dsCartridge.CryptoStatus.KEYS_MISSING, encWithoutKeys.cartridge().cryptoStatus());
        }
        try (var decWithKeys = new N3dsConsole(cxiRom, biosDir)) {
            assertEquals(N3dsCartridge.CryptoStatus.DECRYPTED_WITH_KEYS, decWithKeys.cartridge().cryptoStatus());
            assertEquals("TOU3DS01", decWithKeys.cartridge().appName());
            assertEquals("CTR-P-TEST", decWithKeys.cartridge().productCode());
        }

        // 3) .3ds (NCSD) and .cia detection
        byte[] ncsd = new byte[0x4000];
        System.arraycopy("NCSD".getBytes(StandardCharsets.US_ASCII), 0, ncsd, 0x100, 4);
        ByteBuffer.wrap(ncsd).order(ByteOrder.LITTLE_ENDIAN).putInt(0x120, 0x2000 / 0x200);
        System.arraycopy("NCCH".getBytes(StandardCharsets.US_ASCII), 0, ncsd, 0x2100, 4);
        ncsd[0x218F] = 0x04; // NoCrypto
        RomImage ncsdRom = RomLoader.load(Files.write(temp.resolve("cart.3ds"), ncsd));
        assertEquals(ConsoleType.N3DS, ncsdRom.type());
        assertEquals(N3dsCartridge.Format.NCSD, N3dsCartridge.parse(ncsdRom, N3dsKeys.empty()).format());

        byte[] cia = new byte[0x2300];
        ByteBuffer.wrap(cia).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0, 0x2020).putShort(4, (short) 0)
                .putInt(8, 0x40).putInt(12, 0x40).putInt(16, 0x40).putLong(24, 0x200);
        RomImage ciaRom = RomLoader.load(Files.write(temp.resolve("app.cia"), cia));
        assertEquals(ConsoleType.N3DS, ciaRom.type());

        // 4) 3ds.zip (boot9.bin + boot11.bin) automatic extraction of slot 0x2C..0x3F KeyX
        Path zipBiosDir = temp.resolve("bios-3ds-zip");
        Files.createDirectories(zipBiosDir);
        byte[] syntheticBoot9 = new byte[N3dsFirmware.BOOTROM_FULL_BYTES];
        byte[] keyXBytes = java.util.HexFormat.of().parseHex(keyXHex);
        System.arraycopy(keyXBytes, 0, syntheticBoot9, 0xD9D0, 16); // slot 0x2C..0x2F KeyX
        try (var zos = new ZipOutputStream(Files.newOutputStream(zipBiosDir.resolve("3ds.zip")))) {
            zos.putNextEntry(new ZipEntry("boot9.bin"));
            zos.write(syntheticBoot9);
            zos.putNextEntry(new ZipEntry("boot11.bin"));
            zos.write(new byte[N3dsFirmware.BOOTROM_FULL_BYTES]);
        }
        N3dsFirmware zipOnlyFw = N3dsFirmware.inspect(zipBiosDir);
        assertEquals(N3dsFirmware.Status.LOADED, zipOnlyFw.boot9Item().status());
        assertEquals(N3dsFirmware.Status.LOADED, zipOnlyFw.boot11Item().status());
        assertEquals(N3dsFirmware.Status.PARTIAL, zipOnlyFw.keysItem().status());
        assertTrue(zipOnlyFw.keys().hasSlotKeyX(0x2C));
        assertTrue(zipOnlyFw.boot9Item().detail().contains("3ds.zip → boot9.bin"));
        // Adding generator-only aes_keys.txt merges with boot9.bin's slot0x2CKeyX to decrypt CXI!
        Files.writeString(zipBiosDir.resolve("aes_keys.txt"), "generator=" + genHex + "\n");
        try (var decMerged = new N3dsConsole(cxiRom, zipBiosDir)) {
            assertEquals(N3dsCartridge.CryptoStatus.DECRYPTED_WITH_KEYS, decMerged.cartridge().cryptoStatus());
            assertEquals("TOU3DS01", decMerged.cartridge().appName());
        }
    }

    @Test
    void gameCubeIsoCisoGczRvzAndGcnBiosZipValidationWorkEndToEnd() throws Exception {
        byte[] gcm = buildSyntheticGameCubeBoot("GALE01", "Super Test Melee", 0x1000, 0x2000, 0x100);
        RomImage gcmRom = RomLoader.load(Files.write(temp.resolve("melee.gcm"), gcm));
        assertEquals(ConsoleType.GAMECUBE, gcmRom.type());
        GameCubeDisc parsedGcm = GameCubeDisc.parse(gcmRom);
        assertEquals(GameCubeDisc.Format.ISO_GCM, parsedGcm.format());
        assertEquals("GALE01", parsedGcm.gameId());
        assertEquals("Super Test Melee", parsedGcm.title());
        assertEquals(GameCubeFirmware.Region.USA, parsedGcm.region());
        assertEquals(0x1000, parsedGcm.dolOffset());

        // CISO container
        byte[] ciso = new byte[0x8500];
        System.arraycopy("CISO".getBytes(StandardCharsets.US_ASCII), 0, ciso, 0, 4);
        ByteBuffer.wrap(ciso).order(ByteOrder.LITTLE_ENDIAN).putInt(4, 32768);
        ciso[8] = 1;
        System.arraycopy(gcm, 0, ciso, 0x8000, gcm.length);
        RomImage cisoRom = RomLoader.load(Files.write(temp.resolve("disc.ciso"), ciso));
        assertEquals(GameCubeDisc.Format.CISO, GameCubeDisc.parse(cisoRom).format());
        assertEquals("GALE01", GameCubeDisc.parse(cisoRom).gameId());

        // GCZ container (zlib-compressed block 0)
        byte[] compressed = deflate(gcm);
        ByteArrayOutputStream gczOut = new ByteArrayOutputStream();
        ByteBuffer gczHdr = ByteBuffer.allocate(32 + 8 + 4).order(ByteOrder.LITTLE_ENDIAN);
        gczHdr.putInt(0, 0xB10BC001);
        gczHdr.putInt(4, 0); // GameCube subtype
        gczHdr.putLong(8, compressed.length);
        gczHdr.putLong(16, gcm.length);
        gczHdr.putInt(24, 32768);
        gczHdr.putInt(28, 1);
        gczHdr.putLong(32, 0L); // block 0 offset 0, compressed
        gczOut.write(gczHdr.array());
        gczOut.write(compressed);
        RomImage gczRom = RomLoader.load(Files.write(temp.resolve("disc.gcz"), gczOut.toByteArray()));
        GameCubeDisc parsedGcz = GameCubeDisc.parse(gczRom);
        assertEquals(GameCubeDisc.Format.GCZ, parsedGcz.format());
        assertEquals("GALE01", parsedGcz.gameId());

        // RVZ container (WIA/RVZ disc header at 0x58)
        byte[] rvz = new byte[0x200];
        rvz[0] = 'R'; rvz[1] = 'V'; rvz[2] = 'Z'; rvz[3] = 1;
        System.arraycopy(gcm, 0, rvz, 0x58, 0x80);
        RomImage rvzRom = RomLoader.load(Files.write(temp.resolve("disc.rvz"), rvz));
        GameCubeDisc parsedRvz = GameCubeDisc.parse(rvzRom);
        assertEquals(GameCubeDisc.Format.RVZ, parsedRvz.format());
        assertEquals("GALE01", parsedRvz.gameId());

        // GCN_BIOS.zip validation (USA + EUR valid 2 MiB, loose JAP invalid size)
        Path gcBiosDir = temp.resolve("bios-gc");
        Files.createDirectories(gcBiosDir);
        try (var zos = new ZipOutputStream(Files.newOutputStream(gcBiosDir.resolve("GCN_BIOS.zip")))) {
            zos.putNextEntry(new ZipEntry("USA/IPL.bin"));
            zos.write(new byte[GameCubeFirmware.IPL_BYTES]);
            zos.putNextEntry(new ZipEntry("EUR/IPL.bin"));
            zos.write(new byte[GameCubeFirmware.IPL_BYTES]);
        }
        Files.write(gcBiosDir.resolve("ipl_jap.bin"), new byte[1024]); // invalid size
        GameCubeFirmware fw = GameCubeFirmware.inspect(gcBiosDir);
        assertEquals(GameCubeFirmware.Status.LOADED, fw.entry(GameCubeFirmware.Region.USA).status());
        assertEquals(GameCubeFirmware.Status.LOADED, fw.entry(GameCubeFirmware.Region.EUR).status());
        assertEquals(GameCubeFirmware.Status.INVALID, fw.entry(GameCubeFirmware.Region.JAP).status());
        assertNotNull(fw.iplBytes(GameCubeFirmware.Region.USA));

        try (var console = new GameCubeConsole(gcmRom, gcBiosDir)) {
            console.runFrame();
            assertTrue(console.firmwareSummary().contains("GALE01"));
            assertTrue(console.firmwareSummary().contains("GCN_BIOS.zip"));
        }

        // Also check quality policy stays disabled & visual levels match Part 3
        assertFalse(GraphicsQuality.policyFor(ConsoleType.GAMECUBE).enabled());
        assertFalse(GraphicsQuality.policyFor(ConsoleType.N3DS).enabled());
        assertEquals(4, VisualGeneration.forConsole(ConsoleType.GAMECUBE).generation());
        assertEquals(6, VisualGeneration.forConsole(ConsoleType.N3DS).generation());
    }

    private static byte[] buildSyntheticGameCubeBoot(String gameId, String title, int dolOff, int fstOff, int fstSize) {
        byte[] buf = new byte[0x500];
        System.arraycopy(gameId.getBytes(StandardCharsets.US_ASCII), 0, buf, 0, Math.min(6, gameId.length()));
        ByteBuffer be = ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN);
        be.putInt(0x1C, 0xC2339F3D);
        byte[] t = title.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(t, 0, buf, 0x20, Math.min(64, t.length));
        be.putInt(0x420, dolOff);
        be.putInt(0x424, fstOff);
        be.putInt(0x428, fstSize);
        return buf;
    }

    private static byte[] deflate(byte[] input) {
        Deflater d = new Deflater();
        d.setInput(input);
        d.finish();
        byte[] out = new byte[input.length + 128];
        int len = d.deflate(out);
        d.end();
        return java.util.Arrays.copyOf(out, len);
    }
}
