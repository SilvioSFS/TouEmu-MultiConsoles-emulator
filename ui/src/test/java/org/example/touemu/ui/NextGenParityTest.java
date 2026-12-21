package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.Input;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gamecube.GameCubeConsole;
import org.example.touemu.gamecube.GameCubeController;
import org.example.touemu.n3ds.N3dsConsole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Marco 6 parity tests for Nintendo 3DS and Nintendo GameCube:
 * save states, rewind, cheats, controller profiles, ZIP library scanning,
 * console themes, and experimental 2-player TCP Netplay (GameCube).
 */
@Timeout(20)
class NextGenParityTest {
    @TempDir Path temp;

    @Test
    void n3dsSaveStateRewindAndSlotsRoundTripAndRejectCorruption() throws Exception {
        RomImage rom = writeRom("counter.3dsx", buildCounter3dsx());
        try (N3dsConsole console = new N3dsConsole(rom, temp)) {
            assertTrue(console.supportsSnapshots());

            // Advance 2 frames so counter in RAM changes, then capture state.
            console.runFrame();
            console.runFrame();
            int pcAtSnap = console.arm11(0).reg(15);
            int counterAtSnap = console.memory().read32(0x1400_0000);
            assertTrue(counterAtSnap > 0, "ARM11 counter should have incremented");

            byte[] snap = console.captureState();
            assertTrue(snap.length > 16);

            // Persist through GameFiles slot 1 and reload from disk.
            GameFiles files = new GameFiles(temp.resolve("states"));
            int[] thumb = new int[GameFiles.THUMBNAIL_WIDTH * GameFiles.THUMBNAIL_HEIGHT];
            Arrays.fill(thumb, 0xFF336699);
            files.save(rom, 1, thumb, snap);
            assertTrue(files.exists(rom, 1));
            byte[] loaded = files.load(rom, 1).data();
            assertArrayEquals(snap, loaded);

            // Mutate RAM + run further frames, then restore and verify exact state restoration.
            console.memory().write32(0x1400_0000, 0xDEAD_BEEF);
            console.runFrame();
            assertNotEquals(counterAtSnap, console.memory().read32(0x1400_0000));

            console.restoreState(loaded);
            assertEquals(pcAtSnap, console.arm11(0).reg(15));
            assertEquals(counterAtSnap, console.memory().read32(0x1400_0000));

            // Corruption detection via CRC32.
            byte[] corrupted = loaded.clone();
            corrupted[corrupted.length / 2] ^= 0x55;
            assertThrows(IllegalArgumentException.class, () -> console.restoreState(corrupted));

            // RewindHistory steps back across recorded frames.
            RewindHistory rewind = new RewindHistory(RewindHistory.DEFAULT_MIB);
            int beforeRewindRun = console.memory().read32(0x1400_0000);
            for (int f = 0; f < RewindHistory.LARGE_FRAME_INTERVAL + 3; f++) {
                rewind.beforeFrame(console);
                console.runFrame();
            }
            int afterRewindRun = console.memory().read32(0x1400_0000);
            assertTrue(afterRewindRun > beforeRewindRun);
            assertTrue(rewind.rewind(console));
            assertTrue(console.memory().read32(0x1400_0000) < afterRewindRun);
        }
    }

    @Test
    void gameCubeSaveStateRewindAndSlotsRoundTripAndRejectCorruption() throws Exception {
        RomImage rom = writeRom("counter.dol", buildCounterDol());
        try (GameCubeConsole console = new GameCubeConsole(rom, temp)) {
            assertTrue(console.supportsSnapshots());

            console.runFrame();
            console.runFrame();
            int r3AtSnap = console.cpu().gpr(3);
            int memAtSnap = console.memory().read32(0x8001_0000);
            assertTrue(memAtSnap > 0, "Gekko counter in MEM1 should have incremented");

            byte[] snap = console.captureState();
            GameFiles files = new GameFiles(temp.resolve("gc-states"));
            int[] thumb = new int[GameFiles.THUMBNAIL_WIDTH * GameFiles.THUMBNAIL_HEIGHT];
            Arrays.fill(thumb, 0xFF6A5ACD);
            files.save(rom, 2, thumb, snap);
            assertTrue(files.exists(rom, 2));
            byte[] loaded = files.load(rom, 2).data();
            assertArrayEquals(snap, loaded);

            console.memory().write32(0x8001_0000, 0x1122_3344);
            console.runFrame();
            assertNotEquals(memAtSnap, console.memory().read32(0x8001_0000));

            console.restoreState(loaded);
            assertEquals(r3AtSnap, console.cpu().gpr(3));
            assertEquals(memAtSnap, console.memory().read32(0x8001_0000));

            byte[] corrupted = loaded.clone();
            corrupted[corrupted.length - 1] ^= 0x1F;
            assertThrows(IllegalArgumentException.class, () -> console.restoreState(corrupted));

            // RewindHistory steps back cleanly.
            RewindHistory rewind = new RewindHistory(RewindHistory.DEFAULT_MIB);
            int initialVal = console.memory().read32(0x8001_0000);
            for (int f = 0; f < RewindHistory.LARGE_FRAME_INTERVAL + 3; f++) {
                rewind.beforeFrame(console);
                console.runFrame();
            }
            int laterVal = console.memory().read32(0x8001_0000);
            assertTrue(laterVal > initialVal);
            assertTrue(rewind.rewind(console));
            assertTrue(console.memory().read32(0x8001_0000) < laterVal);
        }
    }

    @Test
    void experimentalCheatsApplyToGameCubeAnd3dsMemory() throws Exception {
        // GameCube big-endian Gecko/AR cheats: 00 (8-bit), 02 (16-bit), 04 (32-bit)
        RomImage gcRom = writeRom("cheat.dol", buildCounterDol());
        try (GameCubeConsole gc = new GameCubeConsole(gcRom, temp)) {
            ExperimentalCheats.parse(ConsoleType.GAMECUBE, "00010100 00000063").apply(gc);
            ExperimentalCheats.parse(ConsoleType.GAMECUBE, "02010104 00001234").apply(gc);
            ExperimentalCheats.parse(ConsoleType.GAMECUBE, "04010108 CAFEBABE").apply(gc);
            assertEquals(0x63, gc.memory().read8(0x8001_0100));
            assertEquals(0x1234, gc.memory().read16(0x8001_0104));
            assertEquals(0xCAFE_BABE, gc.memory().read32(0x8001_0108));
            assertThrows(IllegalArgumentException.class,
                    () -> ExperimentalCheats.parse(ConsoleType.GAMECUBE, "DEADBEEF"));
        }

        // 3DS little-endian Gateway/AR cheats: 2 (8-bit), 1 (16-bit), 0 (32-bit) in 28-bit address space (Heap 0x08000000)
        RomImage n3dsRom = writeRom("cheat.3dsx", buildCounter3dsx());
        try (N3dsConsole n3ds = new N3dsConsole(n3dsRom, temp)) {
            ExperimentalCheats.parse(ConsoleType.N3DS, "28000100 0000007F").apply(n3ds);
            ExperimentalCheats.parse(ConsoleType.N3DS, "18000104 0000ABCD").apply(n3ds);
            ExperimentalCheats.parse(ConsoleType.N3DS, "08000108 12345678").apply(n3ds);
            assertEquals(0x7F, n3ds.memory().read8(0x0800_0100));
            assertEquals(0xABCD, n3ds.memory().read16(0x0800_0104));
            assertEquals(0x1234_5678, n3ds.memory().read32(0x0800_0108));
            assertThrows(IllegalArgumentException.class,
                    () -> ExperimentalCheats.parse(ConsoleType.N3DS, "99999999 00000001"));
        }
    }

    @Test
    void controllerProfilesZipLibraryAndThemesSupport3dsAndGameCube() throws Exception {
        // Default keyboard & standard Bluetooth gamepad profiles for 3DS & GameCube (4 players)
        InputBindings n3dsKeys = InputBindings.defaults(ConsoleType.N3DS, 1);
        assertNotNull(n3dsKeys.keys().get(ControlAction.X));
        assertNotNull(n3dsKeys.keys().get(ControlAction.Y));
        assertNotNull(n3dsKeys.keys().get(ControlAction.L));
        assertNotNull(n3dsKeys.keys().get(ControlAction.R));
        assertNotNull(n3dsKeys.standard().get(ControlAction.A));

        for (int p = 1; p <= 4; p++) {
            InputBindings gcKeys = InputBindings.defaults(ConsoleType.GAMECUBE, p);
            assertNotNull(gcKeys.standard().get(ControlAction.A));
            assertNotNull(gcKeys.standard().get(ControlAction.X));
            assertNotNull(gcKeys.standard().get(ControlAction.Y));
            assertNotNull(gcKeys.standard().get(ControlAction.Z));
            if (p <= 2) {
                assertNotNull(gcKeys.keys().get(ControlAction.A));
            }
        }

        // ZIP library loading for both 3DS and GameCube
        Path romsDir = temp.resolve("library-roms");
        Files.createDirectories(romsDir);
        Path zipPath = romsDir.resolve("nextgen-pack.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zip.putNextEntry(new ZipEntry("demo3ds.3dsx"));
            zip.write(buildCounter3dsx());
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("demogc.dol"));
            zip.write(buildCounterDol());
            zip.closeEntry();
        }
        List<String> entries = RomLoader.listZipEntries(zipPath);
        assertEquals(2, entries.size());
        RomImage zip3ds = RomLoader.loadZipEntry(zipPath, "demo3ds.3dsx");
        RomImage zipGc = RomLoader.loadZipEntry(zipPath, "demogc.dol");
        assertEquals(ConsoleType.N3DS, zip3ds.type());
        assertEquals(ConsoleType.GAMECUBE, zipGc.type());

        // Themes for 3DS and GameCube exist and carry expected visual generation tiers (Parte 3)
        var catalog = new ThemeFiles(temp.resolve("themes"));
        var prefs = new DesktopSettings(temp.resolve("prefs.properties"), msg -> fail(msg));
        var gcAppearance = catalog.selected(ConsoleType.GAMECUBE, prefs, msg -> fail(msg)).appearance(ConsoleType.GAMECUBE);
        var n3dsAppearance = catalog.selected(ConsoleType.N3DS, prefs, msg -> fail(msg)).appearance(ConsoleType.N3DS);
        assertTrue(n3dsAppearance.visual().generation() > gcAppearance.visual().generation());
    }

    @Test
    void gameCubeNetplayExchangesButtonsAndAnalogStickOverLoopbackTcp() throws Exception {
        RomImage rom = writeRom("online.dol", buildCounterDol());
        try (GameCubeConsole hostMachine = new GameCubeConsole(rom, temp);
             GameCubeConsole guestMachine = new GameCubeConsole(rom, temp)) {
            hostMachine.port(1).setConnected(true);
            hostMachine.port(2).setConnected(true);
            guestMachine.port(1).setConnected(true);
            guestMachine.port(2).setConnected(true);

            var pool = Executors.newSingleThreadExecutor();
            var hostAttempt = new NetplayTransport.Attempt();
            var guestAttempt = new NetplayTransport.Attempt();
            try {
                var hostHello = NetplayProtocol.localHello(true, 2, NetplayConsole.game(hostMachine));
                var guestHello = NetplayProtocol.localHello(false, 0, NetplayConsole.game(guestMachine));
                int port;
                try (var probe = new java.net.ServerSocket(0)) {
                    port = probe.getLocalPort();
                }
                int finalPort = port;
                var waiting = pool.submit(() -> hostAttempt.connect("", finalPort, hostHello));
                NetplayTransport guestTransport = null;
                for (int tries = 0; tries < 20 && guestTransport == null; tries++) {
                    try {
                        guestTransport = guestAttempt.connect("127.0.0.1", finalPort, guestHello);
                    } catch (IOException retry) {
                        Thread.sleep(25);
                    }
                }
                assertNotNull(guestTransport, "Guest should connect to host loopback socket");
                NetplayTransport hostTransport = waiting.get(5, TimeUnit.SECONDS);

                try (var host = new NetplayConsole(hostMachine, hostTransport);
                     var guest = new NetplayConsole(guestMachine, guestTransport)) {
                    GameCubeController hostIn = host.gameCubeInput();
                    GameCubeController guestIn = guest.gameCubeInput();
                    assertNotNull(hostIn);
                    assertNotNull(guestIn);

                    hostIn.setPressed(Input.Button.A, true);
                    hostIn.setMainStick(200, 60);
                    guestIn.setPressed(Input.Button.X, true);
                    guestIn.setMainStick(50, 210);

                    int hostFrames = 0;
                    int guestFrames = 0;
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while ((hostFrames < 66 || guestFrames < 66) && System.nanoTime() < deadline) {
                        if (hostFrames < 66 && host.advance()) hostFrames++;
                        if (guestFrames < 66 && guest.advance()) guestFrames++;
                    }
                    assertEquals(66, hostFrames);
                    assertEquals(66, guestFrames);

                    assertTrue(hostMachine.port(1).isPressed(Input.Button.A));
                    assertTrue(hostMachine.port(2).isPressed(Input.Button.X));
                    assertTrue(guestMachine.port(1).isPressed(Input.Button.A));
                    assertTrue(guestMachine.port(2).isPressed(Input.Button.X));
                    assertTrue(hostMachine.port(1).stickX() > 180);
                    assertTrue(hostMachine.port(1).stickY() < 80);
                    assertTrue(hostMachine.port(2).stickX() < 70);
                    assertTrue(hostMachine.port(2).stickY() > 190);
                    assertEquals(NetplayConsole.game(hostMachine).initialState(),
                            NetplayConsole.game(guestMachine).initialState());
                }
            } finally {
                hostAttempt.close();
                guestAttempt.close();
                pool.shutdownNow();
            }
        }
    }

    private RomImage writeRom(String name, byte[] bytes) throws IOException {
        Path path = temp.resolve(name);
        Files.write(path, bytes);
        return RomLoader.load(path);
    }

    /** Minimal valid .3dsx that increments a counter at 0x14000000 in an endless loop. */
    private static byte[] buildCounter3dsx() {
        // ARM11 code at 0x00100000:
        //  0x00: MOV r0, #0x14000000     -> 0xE3A00414
        //  0x04: LDR r1, [r0]            -> 0xE5901000
        //  0x08: ADD r1, r1, #1          -> 0xE2811001
        //  0x0C: STR r1, [r0]            -> 0xE5801000
        //  0x10: B 0x04 (-12 bytes)      -> 0xEAFFFFFB
        int[] words = {
                0xE3A00414,
                0xE5901000,
                0xE2811001,
                0xE5801000,
                0xEAFFFFFB
        };
        int headerSize = 0x20;
        int relocHdrSize = 0x08;
        int codeSize = words.length * 4;
        byte[] out = new byte[headerSize + 3 * relocHdrSize + codeSize];
        out[0] = '3'; out[1] = 'D'; out[2] = 'S'; out[3] = 'X';
        ByteBuffer buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort(4, (short) headerSize);
        buf.putShort(6, (short) relocHdrSize);
        buf.putInt(12, codeSize);
        int codeOff = headerSize + 3 * relocHdrSize;
        for (int i = 0; i < words.length; i++) {
            buf.putInt(codeOff + i * 4, words[i]);
        }
        return out;
    }

    /** Minimal valid GameCube .dol that increments a counter at MEM1 0x80010000 in an endless loop. */
    private static byte[] buildCounterDol() {
        // PowerPC Gekko code at 0x80003100:
        //  0x00: lis r4, 0x8001          -> 0x3C808001
        //  0x04: lwz r3, 0(r4)           -> 0x80640000
        //  0x08: addi r3, r3, 1          -> 0x38630001
        //  0x0C: stw r3, 0(r4)           -> 0x90640000
        //  0x10: b -12 (back to 0x04)    -> 0x4BFFFFF4
        int[] code = {
                0x3C808001,
                0x80640000,
                0x38630001,
                0x90640000,
                0x4BFFFFF4
        };
        ByteBuffer dol = ByteBuffer.allocate(0x100 + code.length * 4).order(ByteOrder.BIG_ENDIAN);
        dol.putInt(0x00, 0x100);          // text[0] file offset
        dol.putInt(0x48, 0x8000_3100);    // text[0] load address
        dol.putInt(0x90, code.length * 4);// text[0] size
        dol.putInt(0xE0, 0x8000_3100);    // entry point
        for (int i = 0; i < code.length; i++) {
            dol.putInt(0x100 + i * 4, code[i]);
        }
        return dol.array();
    }
}
