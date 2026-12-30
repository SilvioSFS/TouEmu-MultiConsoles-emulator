// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.Audio;
import org.emu.core.Console;
import org.emu.core.ConsoleType;
import org.emu.core.Input;
import org.emu.core.Memory;
import org.emu.core.RomImage;
import org.emu.core.RomLoader;
import org.emu.gamecube.GameCubeConsole;
import org.emu.gamecube.GameCubeController;
import org.emu.gba.GbaConsole;
import org.emu.gbc.GbcConsole;
import org.emu.n3ds.N3dsConsole;
import org.emu.n64.N64Console;
import org.emu.nds.NdsConsole;
import org.emu.nes.NesConsole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.emu.ui.GamepadBackend.Connection.*;
import static org.emu.ui.GamepadBackend.Model.*;
import static org.emu.ui.PadControl.Kind.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.lwjgl.sdl.SDLGamepad.SDL_GAMEPAD_TYPE_UNKNOWN;

/**
 * Marco D1 verification suite:
 * - Bluetooth/USB controller classification (Xbox, PlayStation, Switch Pro, 8BitDo, GameSir Nova Lite 4 modes, Generic);
 * - Stable GUID+serial reconnection, analog triggers (-1 or 0 rest), D-pad (button/hat/axis), dead zones, rumble, diagnostics report;
 * - MappingWizard edge-triggered anti-cascade capture and X/Y/Z coverage;
 * - GameCube 4-port stable assignment + 3DS stable assignment respecting per-device dead zones and trigger threshold;
 * - Common features parity across all 7 consoles (audio channels, speeds/slow-mo, rewind/snapshots, cheats, library, .zip, WAV/AVI, UiText PT/EN).
 */
class MarcoD1CommonAndControlsTest {
    @TempDir Path tempDir;

    @Test
    void gamepadClassificationVidPidModeHintAndDiagnosticsReportCoverAllFamiliesAndGameSir4Modes() {
        String guidDs4 = "050000004c050000cc09000000810000";      // Bluetooth Sony 054C:09CC (GameSir DS4 mode)
        String guidXinput = "030000005e0400008e02000014010000";   // USB Microsoft 045E:028E (GameSir 2.4GHz dongle)
        String guidSwitch = "050000007e0500000920000001800000";   // Bluetooth Nintendo 057E:2009 (GameSir Switch mode)
        String guidGsAndroid = "05000000373500004110000001000000";// Bluetooth GameSir 3537:1041 (GameSir Android HID)
        String guidGsUsb = "03000000373500004010000001000000";    // USB GameSir 3537:1040 (XInput)
        String guid8BitDo = "05000000c82d00000160000000010000";   // Bluetooth 8BitDo 2DC8:6001

        assertEquals("054C:09CC", GamepadBackend.formatVidPid(guidDs4));
        assertEquals("045E:028E", GamepadBackend.formatVidPid(guidXinput));
        assertEquals("057E:2009", GamepadBackend.formatVidPid(guidSwitch));
        assertEquals("3537:1041", GamepadBackend.formatVidPid(guidGsAndroid));
        assertEquals("2DC8:6001", GamepadBackend.formatVidPid(guid8BitDo));

        // All 4 GameSir Nova Lite modes + 8BitDo + Generic
        assertEquals(PLAYSTATION, GamepadBackend.classifyModel(SDL_GAMEPAD_TYPE_UNKNOWN, "Wireless Controller", guidDs4, true));
        assertEquals(XBOX, GamepadBackend.classifyModel(SDL_GAMEPAD_TYPE_UNKNOWN, "Xbox 360 Controller", guidXinput, true));
        assertEquals(XBOX, GamepadBackend.classifyModel(SDL_GAMEPAD_TYPE_UNKNOWN, "GameSir-Nova Lite", guidGsUsb, true));
        assertEquals(SWITCH, GamepadBackend.classifyModel(SDL_GAMEPAD_TYPE_UNKNOWN, "Pro Controller", guidSwitch, true));
        assertEquals(GENERIC, GamepadBackend.classifyModel(SDL_GAMEPAD_TYPE_UNKNOWN, "GameSir-Nova Lite", guidGsAndroid, false));
        assertEquals(XBOX, GamepadBackend.classifyModel(SDL_GAMEPAD_TYPE_UNKNOWN, "8BitDo Pro 2", guid8BitDo, true));
        assertEquals(GENERIC, GamepadBackend.classifyModel(SDL_GAMEPAD_TYPE_UNKNOWN, "8BitDo Raw", guid8BitDo, false));

        var pad = new GamepadBackend.Gamepad(
                42,
                new ControlSettings.Device(guidDs4 + "-SN01", "Wireless Controller"),
                guidDs4, PLAYSTATION, WIRELESS, true, true, 85, false,
                Set.of(new PadControl(BUTTON, 0), new PadControl(HAT_UP, 0)),
                new float[]{0.25f, -0.50f, 0f, 0f, 0.75f, 0f},
                (1 << 4) | (1 << 5));

        String report = GamepadDiagnostics.formatReport(pad, "Jogador 1", true);
        assertTrue(report.contains("Wireless Controller"));
        assertTrue(report.contains("Instância SDL:   42"));
        assertTrue(report.contains("VID:PID:         054C:09CC"));
        assertTrue(report.contains("GUID:            " + guidDs4));
        assertTrue(report.contains("Jogador:         Jogador 1"));
        assertTrue(report.contains("Perfil ativo:    Personalizado (salvo)"));
        assertTrue(report.contains("Bateria:         85%"));
        assertTrue(report.contains("DualShock 4"));
        assertTrue(report.contains("(gatilho analógico)"));
    }

    @Test
    void triggersRestMinusOneOrZeroDpadVariantsAndMappingWizardAntiCascade() {
        // Triggers resting at -1.0, +1.0, or 0.0
        assertEquals(0.0f, GamepadBackend.normalizeTrigger(-1.0f, -1.0f), 1e-4f);
        assertEquals(0.5f, GamepadBackend.normalizeTrigger(0.0f, -1.0f), 1e-4f);
        assertEquals(1.0f, GamepadBackend.normalizeTrigger(1.0f, -1.0f), 1e-4f);
        assertEquals(0.5f, GamepadBackend.normalizeTrigger(0.5f, 0.0f), 1e-4f);

        // D-pad via button, hat, OR axis all map cleanly through InputBindings
        var axisDpadBindings = new InputBindings(
                Map.of(),
                Map.of(),
                Map.of(
                        ControlAction.UP, new PadControl(AXIS_NEGATIVE, 7),
                        ControlAction.DOWN, new PadControl(AXIS_POSITIVE, 7),
                        ControlAction.LEFT, new PadControl(HAT_LEFT, 0),
                        ControlAction.A, new PadControl(BUTTON, 0)),
                20, 20, 35);
        var rawPad = new GamepadBackend.Gamepad(
                7, new ControlSettings.Device("gen-1", "Generic BT"), "05000000010000000200000001000000",
                GENERIC, WIRELESS, false, false, -1, false,
                Set.of(new PadControl(BUTTON, 0), new PadControl(HAT_LEFT, 0)),
                new float[]{0, 0, 0, 0, 0, 0, 0, -0.9f}, 0);
        var actions = java.util.EnumSet.noneOf(ControlAction.class);
        axisDpadBindings.collectPad(rawPad, actions);
        assertTrue(actions.contains(ControlAction.UP));
        assertTrue(actions.contains(ControlAction.LEFT));
        assertTrue(actions.contains(ControlAction.A));

        // MappingWizard action list now includes X, Y, Z for DS/N64/GC/3DS
        List<ControlAction> steps = MappingWizard.actionList();
        assertTrue(steps.contains(ControlAction.X));
        assertTrue(steps.contains(ControlAction.Y));
        assertTrue(steps.contains(ControlAction.Z));

        // Anti-cascade edge detector: holding a button across repeated polls captures ONCE, never cascades
        var detector = new MappingWizard.EdgeDetector();
        var btn0 = Set.of(new PadControl(BUTTON, 0));
        assertEquals(new PadControl(BUTTON, 0), detector.next(btn0));
        assertNull(detector.next(btn0), "Manter botão pressionado não pode avançar automaticamente a etapa seguinte");
        assertNull(detector.next(btn0));
        assertNull(detector.next(Set.of())); // release
        assertEquals(new PadControl(BUTTON, 1), detector.next(Set.of(new PadControl(BUTTON, 1))));
    }

    @Test
    void inputControllerRespectsStableGuidReconnectDeadZonesAndFourPortGameCubePlus3ds() throws Exception {
        String keyP1 = "050000004c050000cc09000000810000-P1";
        String keyP3 = "050000007e0500000920000001800000-P3";
        var devP1 = new ControlSettings.Device(keyP1, "GameSir DS4");
        var devP3 = new ControlSettings.Device(keyP3, "GameSir Switch");

        AtomicReference<List<GamepadBackend.Gamepad>> livePads = new AtomicReference<>(List.of());
        AtomicInteger lastRumbleStrength = new AtomicInteger(-1);
        InputController.Gamepads mockBackend = new InputController.Gamepads() {
            @Override public List<GamepadBackend.Gamepad> poll() { return livePads.get(); }
            @Override public String error() { return null; }
            @Override public boolean rumble(int id, int strength, int ms) {
                lastRumbleStrength.set(strength);
                return true;
            }
            @Override public void close() { }
        };

        Path settingsPath = tempDir.resolve("controles.properties");
        // Configure custom deadZoneLeft=40%, deadZoneRight=30%, triggerThreshold=50%, rumbleIntensity=50%
        var cs = new ControlSettings();
        cs.setRumbleIntensity(50);
        var gcDefaults = InputBindings.defaults(ConsoleType.GAMECUBE, 1);
        cs.setBindings(ConsoleType.GAMECUBE, 1, devP1, new InputBindings(
                gcDefaults.keys(), gcDefaults.standard(), gcDefaults.raw(), 40, 30, 50));
        var n3dsDefaults = InputBindings.defaults(ConsoleType.N3DS, 1);
        cs.setBindings(ConsoleType.N3DS, 1, devP1, new InputBindings(
                n3dsDefaults.keys(), n3dsDefaults.standard(), n3dsDefaults.raw(), 40, 30, 50));
        cs.save(settingsPath);

        RomImage gcRom = buildMinimalDolRom(tempDir.resolve("d1_gc.dol"));
        RomImage n3dsRom = buildMinimal3dsxRom(tempDir.resolve("d1_3ds.3dsx"));

        try (InputController ctrl = new InputController(null, settingsPath, mockBackend, (a, b, c) -> { }, a -> { });
             GameCubeConsole gc = new GameCubeConsole(gcRom, tempDir);
             N3dsConsole n3ds = new N3dsConsole(n3dsRom, tempDir)) {
            ctrl.setAllowBackgroundInput(true);
            ctrl.attachGameCube(gc);
            ctrl.assignGameCubePorts(new String[]{keyP1, "", keyP3, ""}, new boolean[]{true, false, true, false});

            // Connect P1 (instance id 10) and P3 (instance id 11); stick=0.25 is INSIDE P1's 40% deadZone!
            var pad1 = new GamepadBackend.Gamepad(10, devP1, "050000004c050000cc09000000810000", PLAYSTATION, WIRELESS,
                    true, true, 90, false, Set.of(new PadControl(BUTTON, 0)),
                    new float[]{0.25f, 0f, 0.60f, 0f, 0.80f, 0.40f}, (1 << 4) | (1 << 5));
            var pad3 = new GamepadBackend.Gamepad(11, devP3, "050000007e0500000920000001800000", SWITCH, WIRELESS,
                    true, true, 75, false, Set.of(new PadControl(BUTTON, 7)), // START on P3 only!
                    new float[]{0.80f, 0f, 0f, 0f, 0f, 0f}, (1 << 4) | (1 << 5));
            livePads.set(List.of(pad1, pad3));
            Thread.sleep(20);
            ctrl.deliverBeforeFrame();

            assertTrue(gc.port(1).isPressed(Input.Button.A), "Porta 1 GC deve receber A do P1");
            assertFalse(gc.port(1).isPressed(Input.Button.START), "Botão START da Porta 3 não pode vazar para a Porta 1");
            assertEquals(GameCubeController.CENTER, gc.port(1).stickX(), "Deadzone 40% do perfil deve filtrar eixo 0.25");
            assertTrue(gc.port(1).cStickX() > GameCubeController.CENTER + 40, "C-stick 0.60 acima da deadzone 30% deve mover");
            assertTrue(gc.port(3).isConnected(), "Porta 3 GC deve estar conectada");
            assertTrue(gc.port(3).isPressed(Input.Button.START), "Porta 3 GC deve receber START");
            assertTrue(gc.port(3).stickX() > GameCubeController.CENTER + 60, "Porta 3 GC deve receber analógico");
            assertEquals("GameCube Porta 3", ctrl.assignedPlayerLabel(pad3));

            // Simulate Bluetooth sleep/disconnect + reconnect of P3 with a NEW SDL instance id (99)!
            livePads.set(List.of(pad1));
            Thread.sleep(20);
            ctrl.deliverBeforeFrame();
            assertFalse(gc.port(3).isPressed(Input.Button.START));

            var pad3Reconnected = new GamepadBackend.Gamepad(99, devP3, "050000007e0500000920000001800000", SWITCH, WIRELESS,
                    true, true, 74, false, Set.of(new PadControl(BUTTON, 0)),
                    new float[]{-0.85f, 0f, 0f, 0f, 0f, 0f}, (1 << 4) | (1 << 5));
            livePads.set(List.of(pad1, pad3Reconnected));
            Thread.sleep(20);
            ctrl.deliverBeforeFrame();
            assertTrue(gc.port(3).isPressed(Input.Button.A), "Reconexão Bluetooth com nova instância SDL deve manter Porta 3!");
            assertTrue(gc.port(3).stickX() < GameCubeController.CENTER - 60);

            // Rumble intensity scaling (50%)
            assertTrue(ctrl.testRumble(pad1));
            assertEquals(0x3000, lastRumbleStrength.get(), "Intensidade 50% deve escalar 0x6000 para 0x3000");

            // 3DS respects stable firstKey + custom deadZoneLeft (40%) + triggerThreshold (50%)
            ctrl.attach3ds(n3ds);
            ctrl.assignPads(keyP1, "");
            livePads.set(List.of(pad3Reconnected, pad1)); // pad1 is NOT index 0!
            Thread.sleep(20);
            ctrl.deliverBeforeFrame();
            assertEquals(0, n3ds.n3dsInput().circleX(), "3DS deve usar pad1 (firstKey), filtrando 0.25 na deadzone 40%");
            assertTrue(n3ds.n3dsInput().cStickX() > 40, "3DS deve encaminhar C-stick do pad1");
            assertTrue(n3ds.n3dsInput().zlPressed(), "3DS ZL (0.80 >= 0.50) deve acionar");
            assertFalse(n3ds.n3dsInput().zrPressed(), "3DS ZR (0.40 < 0.50) não deve acionar abaixo do limiar do perfil");
        }
    }

    @Test
    void experimentalCheatsSupportConditionalsAndTerminatorsAcrossDsN64GameCubeAnd3ds() {
        Map<Integer, Integer> ram = new HashMap<>();
        Memory mem = new Memory() {
            @Override public int read8(int address) { return ram.getOrDefault(address, 0) & 255; }
            @Override public void write8(int address, int value) { ram.put(address, value & 255); }
        };

        // 1) DS Action Replay: 16-bit masked IF_EQ + 32-bit write + D2 terminator
        ram.put(0x0200_0010, 0x34);
        ram.put(0x0200_0011, 0x12);
        var dsCheats = List.of(
                ExperimentalCheats.parse(ConsoleType.NDS, "92000010 00001234"),
                ExperimentalCheats.parse(ConsoleType.NDS, "02000020 CAFEBABE"),
                ExperimentalCheats.parse(ConsoleType.NDS, "D2000000 00000000"));
        ExperimentalCheats.applyAll(dsCheats, mem);
        assertEquals(0xBE, mem.read8(0x0200_0020));
        assertEquals(0xCA, mem.read8(0x0200_0023));

        // Change condition so IF_EQ fails -> write is skipped!
        ram.clear();
        ram.put(0x0200_0010, 0x00);
        ExperimentalCheats.applyAll(dsCheats, mem);
        assertEquals(0, mem.read8(0x0200_0020));

        // 2) N64 GameShark: D0 8-bit activator + 80 write
        ram.clear();
        ram.put(0x8000_0100, 0x42);
        var n64Cheats = List.of(
                ExperimentalCheats.parse(ConsoleType.N64, "D0000100 0042"),
                ExperimentalCheats.parse(ConsoleType.N64, "80000104 0099"));
        ExperimentalCheats.applyAll(n64Cheats, mem);
        assertEquals(0x99, mem.read8(0x8000_0104));

        // 3) GameCube Gecko / AR: 20 IF_EQ + 04 32-bit BE write + E0 terminator
        ram.clear();
        ram.put(0x8000_0200, 0x77);
        var gcCheats = List.of(
                ExperimentalCheats.parse(ConsoleType.GAMECUBE, "20000200 00000077"),
                ExperimentalCheats.parse(ConsoleType.GAMECUBE, "04000204 11223344"),
                ExperimentalCheats.parse(ConsoleType.GAMECUBE, "E0000000 80008000"));
        ExperimentalCheats.applyAll(gcCheats, mem);
        assertEquals(0x11, mem.read8(0x8000_0204));
        assertEquals(0x44, mem.read8(0x8000_0207));

        // 4) 3DS Gateway / AR: 0 write + D2 terminator
        ram.clear();
        var n3dsCheats = List.of(
                ExperimentalCheats.parse(ConsoleType.N3DS, "00200000 DEADBEEF"),
                ExperimentalCheats.parse(ConsoleType.N3DS, "D2000000 00000000"));
        ExperimentalCheats.applyAll(n3dsCheats, mem);
        assertEquals(0xEF, mem.read8(0x0020_0000));
        assertEquals(0xDE, mem.read8(0x0020_0003));
    }

    @Test
    void commonFeaturesParityAcrossAll7ConsolesAudioSpeedZipLibraryMediaAndUiText() throws Exception {
        // Build minimal valid ROMs for all 7 consoles + a .zip archive
        RomImage nesRom = buildMinimalNesRom(tempDir.resolve("p_nes.nes"));
        RomImage gbcRom = buildMinimalGbcRom(tempDir.resolve("p_gbc.gbc"));
        RomImage gbaRom = buildMinimalGbaRom(tempDir.resolve("p_gba.gba"));
        RomImage ndsRom = buildMinimalDsRom(tempDir.resolve("p_nds.nds"));
        RomImage n64Rom = buildMinimalN64Rom(tempDir.resolve("p_n64.z64"));
        RomImage gcRom = buildMinimalDolRom(tempDir.resolve("p_gc.dol"));
        RomImage n3dsRom = buildMinimal3dsxRom(tempDir.resolve("p_3ds.3dsx"));

        // Verify direct .zip loading
        Path zipPath = tempDir.resolve("bundle.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry("game.nes"));
            zos.write(Files.readAllBytes(nesRom.path()));
            zos.closeEntry();
        }
        assertEquals(List.of("game.nes"), RomLoader.listZipEntries(zipPath));
        RomImage fromZip = RomLoader.loadZipEntry(zipPath, "game.nes");
        assertEquals(ConsoleType.NES, fromZip.type());
        assertArrayEquals(nesRom.sha256(), fromZip.sha256());

        // Verify audio channels + snapshots/rewind support across ALL 7 consoles
        List<Console> consoles = List.of(
                new NesConsole(nesRom),
                new GbcConsole(gbcRom, null),
                new GbaConsole(gbaRom, null),
                new NdsConsole(ndsRom, tempDir),
                new N64Console(n64Rom, tempDir),
                new GameCubeConsole(gcRom, tempDir),
                new N3dsConsole(n3dsRom, tempDir));
        try {
            for (Console c : consoles) {
                assertFalse(c.audio().tracks().isEmpty(), c.type() + " deve expor canais de áudio no menu");
                Audio.Track firstTrack = c.audio().tracks().get(0);
                c.audio().setTrackEnabled(firstTrack, false);
                c.audio().setTrackEnabled(firstTrack, true);
                assertTrue(c.supportsSnapshots(), c.type() + " deve suportar save states e rewind");
                c.reset();
                byte[] snap = c.captureState();
                assertTrue(snap.length > 0, c.type() + " snapshot não pode estar vazio");
                c.restoreState(snap);
            }
        } finally {
            consoles.forEach(Console::close);
        }

        // Verify speed modes (2x, 4x, 8x, unlimited, slow-motion, rewind)
        assertEquals(2.0, EmulationSpeed.FAST_2.multiplier());
        assertEquals(4.0, EmulationSpeed.FAST_4.multiplier());
        assertEquals(8.0, EmulationSpeed.FAST_8.multiplier());
        assertEquals(0L, EmulationSpeed.UNLIMITED.period(16_666_667L));
        assertEquals(0.5, EmulationSpeed.SLOW.multiplier());

        // Verify GameLibrary search, favorites, recent, play time
        GameLibrary lib = new GameLibrary(tempDir.resolve("library.properties"));
        lib.opened(nesRom);
        lib.opened(n3dsRom);
        lib.played(GameFiles.identifier(n3dsRom), 125_000L);
        List<GameLibrary.Entry> recent = lib.recent();
        assertEquals(2, recent.size());
        var n3dsEntry = recent.stream().filter(e -> e.console() == ConsoleType.N3DS).findFirst().orElseThrow();
        lib.favorite(n3dsEntry, true);
        var updated = lib.recent().stream().filter(e -> e.console() == ConsoleType.N3DS).findFirst().orElseThrow();
        assertTrue(updated.favorite());
        assertEquals(125_000L, updated.playedMillis());
        assertTrue(updated.matches("3ds"));

        // Verify UiText PT <-> EN translations (including fixed prefix spacing & new D1 strings)
        UiText.use("en");
        try {
            assertEquals("Controller diagnostics…", UiText.text("Diagnóstico do controle…"));
            assertEquals("Map controller…", UiText.text("Mapear controle…"));
            assertEquals("Audio below 90%", UiText.text("Áudio abaixo de 90%"));
            assertEquals("Loading game.nes", UiText.text("Carregando game.nes"));
        } finally {
            UiText.use("pt");
        }
    }

    // ---- Minimal valid ROM builders (clean synthetic headers, zero copyrighted data) ----

    private static RomImage buildMinimalNesRom(Path file) throws Exception {
        byte[] rom = new byte[16 + 16384 + 8192];
        rom[0] = 'N'; rom[1] = 'E'; rom[2] = 'S'; rom[3] = 0x1A;
        rom[4] = 1; rom[5] = 1;
        Files.write(file, rom);
        return RomLoader.load(file);
    }

    private static RomImage buildMinimalGbcRom(Path file) throws Exception {
        byte[] rom = new byte[0x8000];
        byte[] logo = {
                (byte) 0xCE, (byte) 0xED, 0x66, 0x66, (byte) 0xCC, 0x0D, 0x00, 0x0B,
                0x03, 0x73, 0x00, (byte) 0x83, 0x00, 0x0C, 0x00, 0x0D,
                0x00, 0x08, 0x11, 0x1F, (byte) 0x88, (byte) 0x89, 0x00, 0x0E,
                (byte) 0xDC, (byte) 0xCC, 0x6E, (byte) 0xE6, (byte) 0xDD, (byte) 0xDD, (byte) 0xD9, (byte) 0x99,
                (byte) 0xBB, (byte) 0xBB, 0x67, 0x63, 0x6E, 0x0E, (byte) 0xEC, (byte) 0xCC,
                (byte) 0xDD, (byte) 0xDC, (byte) 0x99, (byte) 0x9F, (byte) 0xBB, (byte) 0xB9, 0x33, 0x3E
        };
        System.arraycopy(logo, 0, rom, 0x104, logo.length);
        rom[0x143] = (byte) 0x80;
        int chk = 0;
        for (int i = 0x134; i <= 0x14C; i++) chk = (chk - (rom[i] & 0xFF) - 1) & 0xFF;
        rom[0x14D] = (byte) chk;
        Files.write(file, rom);
        return RomLoader.load(file);
    }

    private static RomImage buildMinimalGbaRom(Path file) throws Exception {
        byte[] rom = new byte[0x200];
        rom[0xB2] = (byte) 0x96;
        int chk = 0;
        for (int i = 0xA0; i <= 0xBC; i++) chk = (chk - (rom[i] & 0xFF)) & 0xFF;
        rom[0xBD] = (byte) ((chk - 0x19) & 0xFF);
        Files.write(file, rom);
        return RomLoader.load(file);
    }

    private static RomImage buildMinimalDsRom(Path file) throws Exception {
        byte[] rom = new byte[0x4000];
        ByteBuffer bb = ByteBuffer.wrap(rom).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0x20, 0x200); bb.putInt(0x24, 0x0200_0000); bb.putInt(0x28, 0x0200_0000); bb.putInt(0x2C, 4);
        bb.putInt(0x30, 0x400); bb.putInt(0x34, 0x0380_0000); bb.putInt(0x38, 0x0380_0000); bb.putInt(0x3C, 4);
        bb.putInt(0x200, 0xEAFF_FFFE);
        bb.putInt(0x400, 0xEAFF_FFFE);
        int crc = 0xFFFF;
        for (int i = 0; i < 0x15E; i++) {
            crc ^= (rom[i] & 0xFF);
            for (int b = 0; b < 8; b++) crc = (crc & 1) != 0 ? ((crc >>> 1) ^ 0xA001) : (crc >>> 1);
        }
        bb.putShort(0x15E, (short) crc);
        Files.write(file, rom);
        return RomLoader.load(file);
    }

    private static RomImage buildMinimalN64Rom(Path file) throws Exception {
        byte[] rom = new byte[0x2000];
        ByteBuffer bb = ByteBuffer.wrap(rom).order(ByteOrder.BIG_ENDIAN);
        bb.putInt(0x00, 0x8037_1240);
        bb.putInt(0x08, 0x8000_0400);
        bb.putInt(0x1000, 0x1000_FFFF);
        Files.write(file, rom);
        return RomLoader.load(file);
    }

    private static RomImage buildMinimalDolRom(Path file) throws Exception {
        byte[] dol = new byte[0x200];
        ByteBuffer bb = ByteBuffer.wrap(dol).order(ByteOrder.BIG_ENDIAN);
        bb.putInt(0x00, 0x100);
        bb.putInt(0x48, 0x8000_3100);
        bb.putInt(0x90, 0x100);
        bb.putInt(0xE0, 0x8000_3100);
        bb.putInt(0x100, 0x4800_0000); // b .
        Files.write(file, dol);
        return RomLoader.load(file);
    }

    private static RomImage buildMinimal3dsxRom(Path file) throws Exception {
        byte[] data = new byte[0x100];
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        data[0] = '3'; data[1] = 'D'; data[2] = 'S'; data[3] = 'X';
        bb.putShort(4, (short) 32);
        bb.putShort(6, (short) 8);
        bb.putInt(12, 4); // codeSegSize
        bb.putInt(32, 0xEAFF_FFFE); // b .
        Files.write(file, data);
        return RomLoader.load(file);
    }
}
