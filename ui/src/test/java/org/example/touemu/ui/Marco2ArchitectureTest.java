package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.EventScheduler;
import org.example.touemu.core.FrameTripleBuffer;
import org.example.touemu.core.GameDatabase;
import org.example.touemu.core.GraphicsQuality;
import org.example.touemu.core.HardwareProfile;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.n3ds.N3dsMemory;
import org.example.touemu.nds.NdsConsole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class Marco2ArchitectureTest {
    @TempDir Path temp;

    @Test
    void tripleBufferPublishesAndAcquiresWithoutLockingOrReallocating() {
        FrameTripleBuffer tb = new FrameTripleBuffer();
        assertNull(tb.acquire());
        assertFalse(tb.hasNewFrame());

        FrameTripleBuffer.Slot w1 = tb.beginWrite(4, 4);
        w1.pixels[0] = 0xFF112233;
        tb.publish(ConsoleType.NDS, 60, false);
        assertTrue(tb.hasNewFrame());

        // Publish a second frame before consumer acquires (drops stale middle frame without blocking)
        FrameTripleBuffer.Slot w2 = tb.beginWrite(4, 4);
        assertNotSame(w1, w2);
        w2.pixels[0] = 0xFF445566;
        tb.publish(ConsoleType.NDS, 59, true);

        FrameTripleBuffer.Slot r1 = tb.acquire();
        assertNotNull(r1);
        assertEquals(0xFF445566, r1.pixels[0]);
        assertEquals(59, r1.fps);
        assertTrue(r1.rumbleActive);
        assertFalse(tb.hasNewFrame());

        // Subsequent acquire returns the same stable consumer slot until a newer frame is published
        FrameTripleBuffer.Slot r2 = tb.acquire();
        assertSame(r1, r2);
    }

    @Test
    void eventSchedulerOrdersReschedulesAndCancelsWithoutAllocations() {
        EventScheduler sched = new EventScheduler(16);
        assertTrue(sched.isEmpty());
        assertEquals(Long.MAX_VALUE, sched.nextTimestamp());

        sched.schedule(2, 500);
        sched.schedule(1, 100);
        sched.schedule(3, 300);
        sched.schedule(4, 200);
        // Reschedule event 2 earlier and cancel event 3
        sched.schedule(2, 50);
        sched.cancel(3);

        assertEquals(50, sched.nextTimestamp());
        assertEquals(40, sched.cyclesUntilNext(10, 1000));

        List<String> log = new ArrayList<>();
        int count = sched.dispatchDue(150, (id, ts) -> log.add(id + "@" + ts));
        assertEquals(2, count);
        assertEquals(List.of("2@50", "1@100"), log);
        assertEquals(200, sched.nextTimestamp());
        assertFalse(sched.isScheduled(3));
        assertTrue(sched.isScheduled(4));
    }

    @Test
    void hardwareProfileClassifiesDesktopAndAndroidTiers() {
        HardwareProfile.Spec high = HardwareProfile.classify(8, 16.0, false);
        assertEquals(HardwareProfile.Tier.HIGH, high.tier());
        assertEquals(GraphicsQuality.Preset.ENHANCED, high.defaultQualityPreset());
        assertFalse(high.defaultAdaptiveFrameSkip());

        HardwareProfile.Spec med = HardwareProfile.classify(4, 15.6, false);
        assertEquals(HardwareProfile.Tier.MEDIUM, med.tier());
        assertTrue(med.defaultAdaptiveFrameSkip());

        HardwareProfile.Spec lowAndroid = HardwareProfile.classify(4, 4.0, true);
        assertEquals(HardwareProfile.Tier.LOW, lowAndroid.tier());
        assertFalse(lowAndroid.defaultN64DoubleResolution());

        HardwareProfile.Spec host = HardwareProfile.detect();
        assertTrue(host.logicalCores() >= 1);
        assertFalse(host.summary().isBlank());
    }

    @Test
    void gameDatabaseResolvesPerGameFixesIncludingMetroidDsFlashAndN64Saves() throws Exception {
        assertFalse(GameDatabase.entries().isEmpty());

        var mph = GameDatabase.lookup(ConsoleType.NDS, "AMHE", "Metroid Prime - Hunters (USA).nds", null);
        assertTrue(mph.isPresent());
        assertEquals(262_144, mph.get().dsSaveCapacity());

        var oot = GameDatabase.lookup(ConsoleType.N64, "CZLE", null, null);
        assertTrue(oot.isPresent());
        assertEquals("SRAM", oot.get().n64SaveType());

        var lm = GameDatabase.lookup(ConsoleType.GAMECUBE, "GLME01", null, null);
        assertTrue(lm.isPresent());
        assertEquals(1, lm.get().recommendedFrameSkip());

        var pkx = GameDatabase.lookup(ConsoleType.N3DS, "CTR-P-EKJA", null, null);
        assertTrue(pkx.isPresent());

        // Verify NdsConsole picks up 256 KiB FLASH automatically for game code AMHE and handles Slot-2/unmapped bus safely
        byte[] dsRom = buildMinimalDsRom("AMHE");
        RomImage rom = RomLoader.load(Files.write(temp.resolve("mph_synth.nds"), dsRom));
        try (NdsConsole ds = new NdsConsole(rom, temp.resolve("no-bios"))) {
            assertEquals(262_144, ds.batteryData().length, "AMHE must receive 256 KiB FLASH from GameDatabase");
            // GBA Slot-2 RAM (0x0A000000) returns open-bus 0xFF; unmapped high address (0xA0022C78) returns 0 without crashing
            assertEquals(0xFF, ds.read8(0x0A00_0000));
            assertEquals(0x00, ds.read8(0xA002_2C78));
            assertDoesNotThrow(() -> ds.write8(0x0A00_0000, 0x55));
            assertDoesNotThrow(() -> ds.write8(0xA002_2C78, 0x55));
        }
    }

    @Test
    void n3dsTwoLevelPageTableReadsWritesAndUnmapsCleanly() {
        N3dsMemory mem = new N3dsMemory();
        int initialPages = mem.mappedPageCount();
        mem.write32(0x0800_1234, 0xCAFE_BABE);
        assertEquals(0xCAFE_BABE, mem.read32(0x0800_1234));
        assertTrue(mem.isMapped(0x0800_1234));
        assertEquals(initialPages + 1, mem.mappedPageCount());

        // Cross-page unaligned read/write across 4 KiB boundary
        mem.write32(0x0800_1FFE, 0x1122_3344);
        assertEquals(0x1122_3344, mem.read32(0x0800_1FFE));

        mem.unmapRange(0x0800_1000, 0x2000);
        assertFalse(mem.isMapped(0x0800_1234));
        assertEquals(0, mem.read32(0x0800_1234));
    }

    private static byte[] buildMinimalDsRom(String gameCode) {
        byte[] rom = new byte[0x8000];
        System.arraycopy(gameCode.getBytes(StandardCharsets.US_ASCII), 0, rom, 0x0C, 4);
        ByteBuffer hdr = ByteBuffer.wrap(rom).order(ByteOrder.LITTLE_ENDIAN);
        // ARM9 binary at 0x4000, entry/ram 0x02000000, size 16 bytes (infinite branch)
        hdr.putInt(0x20, 0x4000);
        hdr.putInt(0x24, 0x0200_0000);
        hdr.putInt(0x28, 0x0200_0000);
        hdr.putInt(0x2C, 16);
        hdr.putInt(0x4000, 0xEAFF_FFFE);
        // ARM7 binary at 0x4100, entry/ram 0x02380000, size 16 bytes
        hdr.putInt(0x30, 0x4100);
        hdr.putInt(0x34, 0x0238_0000);
        hdr.putInt(0x38, 0x0238_0000);
        hdr.putInt(0x3C, 16);
        hdr.putInt(0x4100, 0xEAFF_FFFE);
        // Header CRC16-Modbus over bytes 0x000..0x15D stored at 0x15E
        int crc = 0xFFFF;
        for (int i = 0; i < 0x15E; i++) {
            crc ^= rom[i] & 0xFF;
            for (int b = 0; b < 8; b++) crc = (crc & 1) != 0 ? (crc >>> 1) ^ 0xA001 : (crc >>> 1);
        }
        hdr.putShort(0x15E, (short) crc);
        return rom;
    }
}
