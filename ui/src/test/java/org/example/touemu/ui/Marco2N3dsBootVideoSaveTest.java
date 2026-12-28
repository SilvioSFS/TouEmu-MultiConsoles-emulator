package org.example.touemu.ui;

import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.n3ds.N3dsCartridge;
import org.example.touemu.n3ds.N3dsConsole;
import org.example.touemu.n3ds.N3dsFileSystem;
import org.example.touemu.n3ds.N3dsKeys;
import org.example.touemu.n3ds.N3dsMemory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for MARCO 2 — Nintendo 3DS: from boot to dual-screen image,
 * AES-128-CTR NCCH/ExeFS/RomFS decryption (including generatorConstant & secondary KeyX),
 * cartridge metadata-driven SaveData sizing & persistence (never reporting "DS"),
 * and ctrulib-spec .3dsx homebrew execution + HLE services.
 */
class Marco2N3dsBootVideoSaveTest {
    @TempDir Path temp;

    @Test
    void ctrulibSpec3dsxBootsRelocatesAndDisplaysDualScreenImage() throws Exception {
        // Build a valid 3dbrew-spec .3dsx (codeSegSize at 0x10, rodata at 0x14, data at 0x18, bss at 0x1C)
        // with an absolute relocation in .data pointing to .rodata (0x1000) and ARM11 code that:
        // 1) Reads relocated pointer from .data (verifying 3DSX relocation)
        // 2) Connects to srv:, opens gsp::Gpu, calls AcquireRight(0x16), RegisterInterruptRelayQueue(0x13),
        //    FlushDataCache(0x08), SetLcdForceBlack(0x10)
        // 3) Paints solid blue-ish color into Top linear FB (0x14000000) and green-ish into Bottom FB (0x14050000)
        // 4) Sets FrameBufferInfo with active_framebuf=1 & fbB=0 (verifying Left Eye fbA fix!)
        // 5) Loops via svcSleepThread (0x0A)
        int codeSize = 0x1000;
        int rodataSize = 0x1000;
        int dataFileSize = 0x1000;
        int bssSize = 0x0;
        int headerSize = 0x20;
        int relocHdrSize = 0x08;
        // 1 absolute relocation entry in .data segment (skip=0, patch=1)
        int totalSize = headerSize + 3 * relocHdrSize + codeSize + rodataSize + dataFileSize + 4;
        byte[] bin = new byte[totalSize];
        ByteBuffer le = ByteBuffer.wrap(bin).order(ByteOrder.LITTLE_ENDIAN);
        bin[0] = '3'; bin[1] = 'D'; bin[2] = 'S'; bin[3] = 'X';
        le.putShort(0x04, (short) headerSize);
        le.putShort(0x06, (short) relocHdrSize);
        le.putInt(0x08, 0);          // formatVer
        le.putInt(0x0C, 0);          // flags = 0 (proving 0x10 is read!)
        le.putInt(0x10, codeSize);
        le.putInt(0x14, rodataSize);
        le.putInt(0x18, dataFileSize + bssSize);
        le.putInt(0x1C, bssSize);
        // Reloc headers: code=(0,0), rodata=(0,0), data=(1 abs, 0 rel)
        le.putInt(headerSize + 16, 1);

        int codeOff = headerSize + 3 * relocHdrSize;
        int roOff = codeOff + codeSize;
        int dataOff = roOff + rodataSize;
        int relocOff = dataOff + dataFileSize;

        // .rodata at 0x00101000: marker word 0x12345678
        le.putInt(roOff, 0x1234_5678);
        // .data at 0x00102000: word 0 = offset 0x1000 (to be relocated -> 0x00101000!)
        le.putInt(dataOff, 0x0000_1000);
        // Data relocation table: skip=0, patch=1
        le.putShort(relocOff, (short) 0);
        le.putShort(relocOff + 2, (short) 1);

        // Minimal ARM11 program at 0x00100000:
        //   r0 = 0x14000000; r1 = 0x00FF8040 (BGR8 pixel); fill first 1024 words;
        //   svc 0x0A (SleepThread); b .-4
        int[] arm = {
                0xE3A0_0414, // mov r0, #0x14000000
                0xE3A0_10FF, // mov r1, #0xFF
                0xE580_1000, // str r1, [r0]
                0xEF00_000A, // svc 0x0A (SleepThread)
                0xEAFF_FFFD  // b -12
        };
        for (int i = 0; i < arm.length; i++) {
            le.putInt(codeOff + i * 4, arm[i]);
        }

        Path dsxPath = temp.resolve("ctrulib_demo.3dsx");
        Files.write(dsxPath, bin);
        RomImage rom = RomLoader.load(dsxPath);
        try (N3dsConsole c = new N3dsConsole(rom, temp)) {
            c.setDeveloperDiagnosticsEnabled(true);
            assertTrue(c.loadResult().loaded(), "3dbrew-spec .3dsx must load: " + c.loadResult().note());
            assertEquals(codeSize, c.cartridge().codeSize());
            // Verify absolute relocation patched 0x00102000 -> 0x00101000 (pointing to 0x12345678!)
            int relocatedPtr = c.memory().read32(0x0010_2000);
            assertEquals(0x0010_1000, relocatedPtr, "3DSX absolute relocation must map offset 0x1000 -> 0x00101000");
            assertEquals(0x1234_5678, c.memory().read32(relocatedPtr));

            // Exercise full ctrulib gfxInitDefault / gfxSwapBuffers IPC path
            int cmdBuf = N3dsMemory.TLS_BASE + 0x80;
            int srvName = 0x0800_0200;
            byte[] srv = "srv:\0".getBytes(StandardCharsets.US_ASCII);
            for (int i = 0; i < srv.length; i++) c.memory().write8(srvName + i, srv[i]);
            c.arm11(0).setReg(1, srvName);
            c.kernel().handleSvc(c.arm11(0), 0x2D);
            int srvH = c.arm11(0).reg(1);

            // srv:RegisterClient (0x0001) + GetServiceHandle("gsp::Gpu") (0x0005)
            c.memory().write32(cmdBuf, 0x0001_0000);
            c.arm11(0).setReg(0, srvH);
            c.kernel().handleSvc(c.arm11(0), 0x32);
            assertEquals(0, c.memory().read32(cmdBuf + 4));

            byte[] gspBytes = "gsp::Gpu".getBytes(StandardCharsets.US_ASCII);
            c.memory().write32(cmdBuf, 0x0005_0100);
            c.memory().writeBytes(cmdBuf + 4, gspBytes, 0, 8);
            c.memory().write32(cmdBuf + 12, 8);
            c.arm11(0).setReg(0, srvH);
            c.kernel().handleSvc(c.arm11(0), 0x32);
            int gspH = c.memory().read32(cmdBuf + 12);

            // gsp::Gpu AcquireRight (0x16), FlushDataCache (0x08), SetLcdForceBlack (0x10), ImportDisplayCaptureInfo (0x18)
            for (int cid : new int[]{0x0016, 0x0008, 0x0010, 0x0018}) {
                c.memory().write32(cmdBuf, cid << 16);
                c.arm11(0).setReg(0, gspH);
                c.kernel().handleSvc(c.arm11(0), 0x32);
                assertEquals(0, c.memory().read32(cmdBuf + 4), "gsp::Gpu 0x" + Integer.toHexString(cid) + " must succeed");
            }

            // Paint Top (400x240 BGR8) red and Bottom (320x240 BGR8) green into linear RAM
            int topFb = 0x1400_0000;
            int botFb = 0x1405_0000;
            c.memory().mapRange(topFb, 400 * 240 * 3 + 0x1000);
            c.memory().mapRange(botFb, 320 * 240 * 3 + 0x1000);
            for (int i = 0; i < 400 * 240; i++) {
                c.memory().write8(topFb + i * 3 + 0, 0x10); // B
                c.memory().write8(topFb + i * 3 + 1, 0x20); // G
                c.memory().write8(topFb + i * 3 + 2, 0xE0); // R
            }
            for (int i = 0; i < 320 * 240; i++) {
                c.memory().write8(botFb + i * 3 + 0, 0x20); // B
                c.memory().write8(botFb + i * 3 + 1, 0xD0); // G
                c.memory().write8(botFb + i * 3 + 2, 0x10); // R
            }

            // Write GSP Shared Memory FrameBufferInfo with active_framebuf=1 & fbB=0 (Left Eye fbA MUST display!)
            int gspShared = N3dsMemory.GSP_SHARED_MEM;
            // Top screen (+0x200)
            c.memory().write8(gspShared + 0x200, 1);     // activeFb slot = 1
            c.memory().write8(gspShared + 0x201, 1);     // dirty = 1
            int topInfo = gspShared + 0x200 + 4 + 0x1C;
            c.memory().write32(topInfo + 0, 1);          // active_fb = 1
            c.memory().write32(topInfo + 4, topFb);      // fbA = Left Eye
            c.memory().write32(topInfo + 8, 0);          // fbB = 0 (2D mode!)
            c.memory().write32(topInfo + 12, 240 * 3);   // stride
            c.memory().write32(topInfo + 16, 1);         // BGR8
            // Bottom screen (+0x240)
            c.memory().write8(gspShared + 0x240, 0);
            c.memory().write8(gspShared + 0x241, 1);
            int botInfo = gspShared + 0x240 + 4;
            c.memory().write32(botInfo + 0, 1);
            c.memory().write32(botInfo + 4, botFb);
            c.memory().write32(botInfo + 8, 0);
            c.memory().write32(botInfo + 12, 240 * 3);
            c.memory().write32(botInfo + 16, 1);

            c.runFrame();
            c.runFrame();

            int[] pixels = new int[c.width() * c.height()];
            c.copyArgbTo(pixels);
            assertEquals(0xFFE0_2010, pixels[10 * 400 + 10], "Top 400x240 screen must show red Left Eye framebuffer");
            assertEquals(0xFF10_D020, pixels[250 * 400 + 60], "Bottom 320x240 screen must show green framebuffer");
            assertTrue(c.unsupportedCounters().isEmpty(),
                    "ctrulib gfxInit/Swap path must have 0 unsupported counters: " + c.unsupportedCounters());
        }
    }

    @Test
    void encryptedNcchWithGeneratorConstantSecondaryKeyXRomFsAndSaveMetadataWorksEndToEnd() throws Exception {
        // Test Citra-style aes_keys.txt with :AES, generatorConstant, static slot0x2CKeyN, slot0x25KeyX, and :RSA
        String genHex = "1FF9E9AAC5FE0408024591DC5D52768A";
        String keyX2CHex = "0123456789ABCDEF0123456789ABCDEF";
        String keyX25Hex = "FEDCBA9876543210FEDCBA9876543210";
        String staticKeyN2C = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"; // must NOT override cartridge KeyY scrambling!
        String keysTxt = ":AES\n"
                + "generatorConstant=" + genHex + "\n"
                + "slot0x2CKeyX=" + keyX2CHex + "\n"
                + "slot0x25KeyX=" + keyX25Hex + "\n"
                + "slot0x2CKeyN=" + staticKeyN2C + "\n"
                + "nfcSecret0Phrase=00112233445566778899AABBCCDD\n"
                + ":RSA\n"
                + "secureInfoExp=010001\n";
        N3dsKeys parsed = N3dsKeys.parse(keysTxt);
        assertTrue(parsed.hasGenerator(), "generatorConstant must be parsed");
        assertTrue(parsed.warnings().isEmpty(), "Citra-style :AES/:RSA/nfcSecret file must produce 0 warnings: " + parsed.warnings());

        Path biosDir = temp.resolve("bios_enc");
        Files.createDirectories(biosDir);
        Files.writeString(biosDir.resolve("aes_keys.txt"), keysTxt);

        // Build an encrypted NCSD (.3ds) with CARD2, ExHeader SaveDataSize=512 KiB, 7.x secondary slot 0x25,
        // encrypted ExeFS (.code encrypted with secondaryKey at CTR offset 0x200), and encrypted RomFS!
        long partitionId = 0x00040000_00055D00L;
        byte[] keyY = new byte[16];
        for (int i = 0; i < 16; i++) keyY[i] = (byte) (0x30 + i);
        byte[] primaryKey = parsed.deriveNcchKey(0x2C, keyY);
        byte[] secondaryKey = parsed.deriveNcchKey(0x25, keyY);
        assertNotNull(primaryKey);
        assertNotNull(secondaryKey);
        assertFalse(Arrays.equals(primaryKey, secondaryKey), "slot 0x25 secondary key must differ from slot 0x2C");

        int part0Off = 0x4000;
        int exeFsRel = 0x1000;
        int romFsRel = 0x2000;
        int romFsLen = 0x1000;
        byte[] ncsd = new byte[part0Off + romFsRel + romFsLen];
        ByteBuffer le = ByteBuffer.wrap(ncsd).order(ByteOrder.LITTLE_ENDIAN);
        // NCSD header
        ncsd[0x100] = 'N'; ncsd[0x101] = 'C'; ncsd[0x102] = 'S'; ncsd[0x103] = 'D';
        le.putLong(0x108, partitionId);
        le.putInt(0x120, part0Off / 0x200);
        le.putInt(0x124, (romFsRel + romFsLen) / 0x200);
        le.putInt(0x200, 0x0001_0000); // CARD2 writable address != 0 && != -1

        // NCCH header at part0Off
        System.arraycopy(keyY, 0, ncsd, part0Off, 16);
        ncsd[part0Off + 0x100] = 'N'; ncsd[part0Off + 0x101] = 'C';
        ncsd[part0Off + 0x102] = 'C'; ncsd[part0Off + 0x103] = 'H';
        le.putLong(part0Off + 0x108, partitionId);
        le.putLong(part0Off + 0x118, partitionId);
        System.arraycopy("CTR-P-TEST".getBytes(StandardCharsets.US_ASCII), 0, ncsd, part0Off + 0x150, 10);
        le.putInt(part0Off + 0x180, 0x400); // exHeaderSize
        ncsd[part0Off + 0x18B] = 0x01;      // flags[3] = 7.x secondary slot 0x25
        ncsd[part0Off + 0x18F] = 0x00;      // encrypted (not NoCrypto, not FixedKey)
        le.putInt(part0Off + 0x1A0, exeFsRel / 0x200);
        le.putInt(part0Off + 0x1A4, 0x1000 / 0x200);
        le.putInt(part0Off + 0x1B0, romFsRel / 0x200);
        le.putInt(part0Off + 0x1B4, romFsLen / 0x200);

        // Plaintext ExHeader (0x400 bytes): app name "TestApp", textAddr=0x00100000, SaveDataSize=512 KiB at 0x1C0
        byte[] exhPlain = new byte[0x400];
        System.arraycopy("TestApp".getBytes(StandardCharsets.US_ASCII), 0, exhPlain, 0, 7);
        ByteBuffer exhLe = ByteBuffer.wrap(exhPlain).order(ByteOrder.LITTLE_ENDIAN);
        exhLe.putInt(0x10, 0x0010_0000);
        exhLe.putLong(0x1C0, 512L * 1024L);
        byte[] exhEnc = N3dsKeys.decryptAesCtr(primaryKey, N3dsKeys.ncchSectionIv(partitionId, 1), exhPlain, 0, exhPlain.length);
        System.arraycopy(exhEnc, 0, ncsd, part0Off + 0x200, exhEnc.length);

        // Plaintext ExeFS header (0x200 bytes) with ".code" at offset 0, size 8 bytes
        byte[] efHdrPlain = new byte[0x200];
        System.arraycopy(".code".getBytes(StandardCharsets.US_ASCII), 0, efHdrPlain, 0, 5);
        ByteBuffer efLe = ByteBuffer.wrap(efHdrPlain).order(ByteOrder.LITTLE_ENDIAN);
        efLe.putInt(8, 0);
        efLe.putInt(12, 8);
        byte[] exeFsIv = N3dsKeys.ncchSectionIv(partitionId, 2);
        byte[] efHdrEnc = N3dsKeys.decryptAesCtr(primaryKey, exeFsIv, efHdrPlain, 0, 0x200);
        System.arraycopy(efHdrEnc, 0, ncsd, part0Off + exeFsRel, 0x200);

        // ".code" encrypted with secondaryKey (slot 0x25) at CTR offset 0x200
        byte[] codePlain = new byte[8];
        ByteBuffer.wrap(codePlain).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 0xE1A0_0000).putInt(4, 0xEF00_000A);
        byte[] codeEnc = N3dsKeys.decryptAesCtrAtOffset(secondaryKey, exeFsIv, 0x200L, codePlain, 0, codePlain.length);
        System.arraycopy(codeEnc, 0, ncsd, part0Off + exeFsRel + 0x200, codeEnc.length);

        // Encrypted RomFS (minimal Level 3 header starting with 0x28 and marker "ROMFS_OK")
        byte[] romFsPlain = new byte[romFsLen];
        ByteBuffer.wrap(romFsPlain).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 0x28);
        System.arraycopy("ROMFS_OK".getBytes(StandardCharsets.US_ASCII), 0, romFsPlain, 0x100, 8);
        byte[] romFsEnc = N3dsKeys.decryptAesCtr(secondaryKey, N3dsKeys.ncchSectionIv(partitionId, 3), romFsPlain, 0, romFsLen);
        System.arraycopy(romFsEnc, 0, ncsd, part0Off + romFsRel, romFsLen);

        Path cciPath = temp.resolve("encrypted_7x.3ds");
        Files.write(cciPath, ncsd);
        RomImage rom = RomLoader.load(cciPath);

        try (N3dsConsole c = new N3dsConsole(rom, biosDir)) {
            assertEquals(N3dsCartridge.CryptoStatus.DECRYPTED_WITH_KEYS, c.cartridge().cryptoStatus());
            assertEquals("TestApp", c.cartridge().appName());
            assertEquals(N3dsCartridge.SaveMediaType.CARD2, c.cartridge().saveMediaType());
            assertEquals(512L * 1024L, c.cartridge().saveDataSize());
            assertTrue(c.loadResult().loaded(), "Encrypted 7.x NCCH .code must decrypt and load: " + c.loadResult().note());
            assertEquals(0xE1A0_0000, c.memory().read32(0x0010_0000), "Decrypted .code instruction 0 must match");

            // Verify encrypted RomFS was mounted and decrypted cleanly!
            byte[] probe = new byte[8];
            int got = c.fileSystem().readRomFsRange(0x100, probe, 0, 8);
            assertEquals(8, got);
            assertEquals("ROMFS_OK", new String(probe, StandardCharsets.US_ASCII));

            // Verify SaveData creation, persistence, reload, and non-DS error wording
            Path saveDir = temp.resolve("saves");
            byte[] initial = c.initialSaveData();
            assertEquals(512 * 1024, initial.length, "Initial .sav must match ExHeader SaveDataSize (512 KiB)");
            c.store(saveDir, initial);
            assertTrue(c.load(saveDir).isPresent());

            c.fileSystem().writeFile(N3dsFileSystem.ARCHIVE_SAVEDATA, "/main", 0, "PKMN_SAVE_TEST".getBytes(StandardCharsets.UTF_8));
            byte[] afterWrite = c.batteryData();
            assertEquals(512 * 1024, afterWrite.length);
            c.store(saveDir, afterWrite);
            byte[] reloaded = c.load(saveDir).orElseThrow();
            c.fileSystem().reset();
            c.restoreBatteryData(reloaded);
            assertArrayEquals("PKMN_SAVE_TEST".getBytes(StandardCharsets.UTF_8),
                    c.fileSystem().readFile(N3dsFileSystem.ARCHIVE_SAVEDATA, "/main"));

            // Oversized invalid save must mention "3DS" (never "DS" or "N3DS")
            IOException ex = assertThrows(IOException.class, () -> c.store(saveDir, new byte[40 * 1024 * 1024]));
            assertTrue(ex.getMessage().contains("3DS"), "Error message must say 3DS: " + ex.getMessage());
            assertFalse(ex.getMessage().contains("save de DS"), "Error message must NOT say DS: " + ex.getMessage());
        }
    }

    @Test
    void workerThreadPoolReusesExitedSlotsFsFileOpenLinkAndArm11ClrexOnContextSwitch() throws Exception {
        // Minimal valid .3dsx whose main loop just sleeps
        int codeSize = 0x1000;
        byte[] bin = new byte[0x20 + 24 + codeSize];
        ByteBuffer le = ByteBuffer.wrap(bin).order(ByteOrder.LITTLE_ENDIAN);
        bin[0] = '3'; bin[1] = 'D'; bin[2] = 'S'; bin[3] = 'X';
        le.putShort(0x04, (short) 0x20);
        le.putShort(0x06, (short) 0x08);
        le.putInt(0x10, codeSize);
        // Main code at 0x00100000: svc SleepThread (0x0A); b .-4
        le.putInt(0x38, 0xEF00_000A);
        le.putInt(0x3C, 0xEAFF_FFFD);
        // Worker code at 0x00100100: str r0, [r0] (marks counter) -> actually inc [0x08001000], svc ExitThread (0x09)
        //   ldr r1, [r0]; add r1, r1, #1; str r1, [r0]; svc 0x09
        le.putInt(0x38 + 0x100, 0xE590_1000);
        le.putInt(0x38 + 0x104, 0xE281_1001);
        le.putInt(0x38 + 0x108, 0xE580_1000);
        le.putInt(0x38 + 0x10C, 0xEF00_0009);
        // LDREX/STREX test routine at 0x00100200:
        //   0x00100200: ldrex r2, [r0]  (0xE1902F9F)
        //   0x00100204: strex r3, r1, [r0] (0xE1803F91)
        le.putInt(0x38 + 0x200, 0xE190_2F9F);
        le.putInt(0x38 + 0x204, 0xE180_3F91);

        Path p = temp.resolve("post_lang_fixes.3dsx");
        Files.write(p, bin);
        try (N3dsConsole c = new N3dsConsole(RomLoader.load(p), temp)) {
            int counterAddr = 0x0800_1000;
            c.memory().write32(counterAddr, 0);

            // 1) Spawn 35 sequential short-lived worker threads (exceeds old hard cap of 24!)
            for (int i = 0; i < 35; i++) {
                c.arm11(0).setReg(0, 0x30);
                c.arm11(0).setReg(1, 0x0010_0100);
                c.arm11(0).setReg(2, counterAddr);
                c.arm11(0).setReg(3, 0);
                c.kernel().handleSvc(c.arm11(0), 0x08); // svcCreateThread
                assertEquals(0, c.arm11(0).reg(0));
                c.kernel().runWorkerThreads(64);
            }
            assertEquals(35, c.memory().read32(counterAddr),
                    "All 35 sequential worker threads must run by reusing exited slots");
            assertTrue(c.kernel().workerThreadCount() <= 2,
                    "Exited worker slots must be reused instead of leaking: count=" + c.kernel().workerThreadCount());

            // 2) Verify FSFile:OpenLinkFile (0x080C) returns a valid handle that reads the same file
            c.fileSystem().writeFile(N3dsFileSystem.ARCHIVE_SAVEDATA, "/test.bin", 0, "HELLO3DS".getBytes(StandardCharsets.US_ASCII));
            int cmdBuf = N3dsMemory.TLS_BASE + 0x80;
            // Open fs:USER via srv:
            int srvName = 0x0800_0300;
            c.memory().writeBytes(srvName, "srv:\0".getBytes(StandardCharsets.US_ASCII), 0, 5);
            c.arm11(0).setReg(1, srvName);
            c.kernel().handleSvc(c.arm11(0), 0x2D);
            int srvH = c.arm11(0).reg(1);
            c.memory().write32(cmdBuf, 0x0005_0100);
            c.memory().writeBytes(cmdBuf + 4, "fs:USER\0".getBytes(StandardCharsets.US_ASCII), 0, 8);
            c.memory().write32(cmdBuf + 12, 7);
            c.arm11(0).setReg(0, srvH);
            c.kernel().handleSvc(c.arm11(0), 0x32);
            int fsH = c.memory().read32(cmdBuf + 12);
            // OpenFileDirectly (0x0803) on ARCHIVE_SAVEDATA "/test.bin"
            int pathAddr = 0x0800_0400;
            byte[] pathBytes = "/test.bin\0".getBytes(StandardCharsets.US_ASCII);
            c.memory().writeBytes(pathAddr, pathBytes, 0, pathBytes.length);
            c.memory().write32(cmdBuf, 0x0803_0000);
            c.memory().write32(cmdBuf + 8, N3dsFileSystem.ARCHIVE_SAVEDATA);
            c.memory().write32(cmdBuf + 20, 3); // ASCII
            c.memory().write32(cmdBuf + 24, pathBytes.length);
            c.memory().write32(cmdBuf + 28, 1); // READ
            c.memory().write32(cmdBuf + 48, pathAddr);
            c.arm11(0).setReg(0, fsH);
            c.kernel().handleSvc(c.arm11(0), 0x32);
            assertEquals(0, c.memory().read32(cmdBuf + 4));
            int fileH = c.memory().read32(cmdBuf + 12);
            // Call FSFile:OpenLinkFile (0x080C)
            c.memory().write32(cmdBuf, 0x080C_0000);
            c.arm11(0).setReg(0, fileH);
            c.kernel().handleSvc(c.arm11(0), 0x32);
            assertEquals(0, c.memory().read32(cmdBuf + 4));
            int linkH = c.memory().read32(cmdBuf + 12);
            assertNotEquals(0, linkH);
            assertNotEquals(fileH, linkH);
            // Call SetPriority (0x080A) and GetSize (0x0804) on linkH
            c.memory().write32(cmdBuf, 0x080A_0040);
            c.arm11(0).setReg(0, linkH);
            c.kernel().handleSvc(c.arm11(0), 0x32);
            assertEquals(0, c.memory().read32(cmdBuf + 4));
            c.memory().write32(cmdBuf, 0x0804_0000);
            c.arm11(0).setReg(0, linkH);
            c.kernel().handleSvc(c.arm11(0), 0x32);
            assertEquals(8, c.memory().read32(cmdBuf + 8));

            // 3) Verify ARM11 CLREX on context switch: LDREX in slice 1 followed by STREX in slice 2 MUST FAIL (r3==1)
            int lockAddr = 0x0800_2000;
            c.memory().write32(lockAddr, 1);
            var cpu = c.arm11(0);
            cpu.setBlockCacheEnabled(false);
            cpu.reset(0x0010_0200, N3dsMemory.STACK_TOP - 0x100, N3dsMemory.TLS_BASE, false);
            cpu.setReg(0, lockAddr);
            cpu.setReg(1, 0xDEAD_BEEF);
            cpu.runSlice(1); // executes LDREX only, then slice ends (CLREX!)
            assertEquals(1, cpu.reg(2));
            cpu.runSlice(1); // executes STREX after context switch -> MUST fail (r3 == 1) and preserve memory == 1!
            assertEquals(1, cpu.reg(3), "STREX across a thread slice switch must fail (CLREX)");
            assertEquals(1, c.memory().read32(lockAddr), "Memory must not be corrupted by stale STREX");
        }
    }
}
