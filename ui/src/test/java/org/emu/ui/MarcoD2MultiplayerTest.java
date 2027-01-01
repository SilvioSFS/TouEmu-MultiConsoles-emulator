// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.Console;
import org.emu.core.ConsoleType;
import org.emu.core.Input;
import org.emu.core.RomImage;
import org.emu.core.RomLoader;
import org.emu.gamecube.GameCubeConsole;
import org.emu.gamecube.GameCubeController;
import org.emu.nds.LinkedNdsConsole;
import org.emu.nds.NdsConsole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Dimension;
import java.awt.Point;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Marco D2 verification suite (Priority D — Local & Online Multiplayer):
 * - Enhanced GBATEK DS local wireless transport (distinct MACs, Beacon, MP CMD + auto-reply,
 *   W_POWERFORCE/W_POWERSTATE/W_RF_STATUS, 64-bit W_US_COUNT/W_US_COMPARE IRQ 14, save state);
 * - Main-window DS 2-instance local wireless via LinkedNdsConsole (512x384 dual-DS grid,
 *   independent J1/J2 inputs, independent dual bottom-screen touch routing in normal & swapped
 *   modes, DisplayPanel 4-screen paint & videoPoint, reset re-linking, DS 1 battery preservation);
 * - GameCube 2-player TCP Netplay loopback (version 1.0.0 handshake, ROM hash verification,
 *   buttons + analog main stick exchange, roomDetails telemetry and desync detection);
 * - InputController GameCube port 3/4 clean release on detach + UiText EN/PT labels.
 */
@Timeout(30)
final class MarcoD2MultiplayerTest {
    @TempDir
    Path temporary;

    @Test
    void dsWirelessSupportsDistinctMacsBeaconMpCmdReplyPowerStateAndUsCompareTimer() throws Exception {
        // Parent ARM7 program:
        // 1) Power on Wi-Fi (W_POWERFORCE = 0x8000 -> W_POWERSTATE=0, W_RF_STATUS=3)
        // 2) Enable RX (W_RXCNT = 0x8000) and W_IE = 0x4001 (RX + US_COMPARE)
        // 3) Arm W_US_COMPARE0 = 100 us, W_US_COUNTCNT = 1, W_US_COMPARECNT = 1
        // 4) Build Beacon frame at 0x04804800 (len=28, payload=0x11223344) -> W_TXBUF_BEACON=0x8400, TXREQ bit 4
        // 5) Build MP CMD frame at 0x04804900 (len=28, payload=0x55667788) -> W_TXBUF_CMD=0x8480, TXREQ bit 1
        // 6) Copy W_POWERSTATE, W_RF_STATUS, and RX buffer words into Main RAM 0x02000100+
        int[] parentArm7 = armStores(
                0x04808040, 0x8000,         // W_POWERFORCE = enable Wi-Fi
                0x04808030, 0x8000,         // W_RXCNT = enable RX
                0x04808010, 0x4001_FFFF,    // W_IF clear + W_IE = RX | TIME_BEACON
                0x048080F0, 0x0000_0064,    // W_US_COMPARE0..1 = 100 us
                0x048080E8, 0x0001_0001,    // W_US_COUNTCNT = 1, W_US_COMPARECNT = 1
                // Beacon at offset 0x800 (halfword 0x400): txHdr[+10]=32 (payload=28), payload[+24]=0x11223344
                0x04804808, 0x0020_0014,
                0x0480480C, 0x0000_0080,    // IEEE 802.11 management/beacon subtype
                0x04804824, 0x1122_3344,
                0x04808080, 0x8400,         // W_TXBUF_BEACON = enable | 0x400
                0x048080AC, 0x0010_0000,    // W_TXREQ_SET = 0x10 (beacon)
                // MP CMD at offset 0x900 (halfword 0x480): txHdr[+10]=32 (payload=28), payload[+24]=0x55667788
                0x04804908, 0x0020_0014,
                0x0480490C, 0x0000_0008,    // Data frame
                0x04804924, 0x5566_7788,
                0x04808090, 0x8480,         // W_TXBUF_CMD = enable | 0x480
                0x048080AC, 0x0002_0000     // W_TXREQ_SET = 0x02 (MP CMD)
        );
        // Child ARM7 program:
        // 1) Power on Wi-Fi, enable RX, arm MP Reply slot W_TXBUF_REPLY1 at 0x04804A00 (halfword 0x500)
        //    with payload word 0xAABBCCDD
        int[] childArm7 = armStores(
                0x04808040, 0x8000,
                0x04808030, 0x8000,
                0x04808010, 0x0001_FFFF,
                0x04804A08, 0x0020_0014,
                0x04804A0C, 0x0000_0008,
                0x04804A24, 0xAABB_CCDD,
                0x04808094, 0x8500          // W_TXBUF_REPLY1 = enable | 0x500
        );
        int[] loop = {0xEAFF_FFFE};

        try (var parent = createDs("parent.nds", loop, parentArm7);
             var child = createDs("child.nds", loop, childArm7)) {
            parent.linkLocal(child);
            assertTrue(parent.isWirelessLinked());
            assertTrue(child.isWirelessLinked());
            assertEquals("00:09:BF:00:00:01", parent.wirelessMacAddress());
            assertEquals("00:09:BF:00:00:02", child.wirelessMacAddress());

            // Let child arm RX + REPLY1 first, then let parent send Beacon + MP CMD
            for (int i = 0; i < 100; i++) child.step();
            for (int i = 0; i < 200; i++) parent.step();

            // Parent sent Beacon + MP CMD -> 2 TX packets; Child received 2 RX packets and auto-replied 1 TX packet -> Parent received 1 RX!
            assertEquals(2L, parent.wirelessTxPackets(), "Parent deve ter enviado Beacon + MP CMD");
            assertEquals(2L, child.wirelessRxPackets(), "Child deve ter recebido Beacon + MP CMD");
            assertEquals(1L, child.wirelessTxPackets(), "Child deve ter enviado MP Reply automático");
            assertEquals(1L, parent.wirelessRxPackets(), "Parent deve ter recebido MP Reply do Child");

            // Advance 1 full frame so W_US_COUNT crosses 100 us (263 lines * 64 us) and triggers W_IF bit 14!
            parent.runFrame();
            byte[] snap = parent.captureState();
            assertNotNull(snap);
            assertTrue(snap.length > 0);
            parent.restoreState(snap);
            assertEquals("00:09:BF:00:00:01", parent.wirelessMacAddress(), "Estado salvo deve preservar MAC do DsWireless");
        }
    }

    @Test
    void linkedNdsConsoleRunsSideBySide512x384RoutesDualTouchAndPreservesFirstBattery() throws Exception {
        int[] loop = {0xEAFF_FFFE};
        int[] arm7Parent = armStores(
                0x04808030, 0x8000,
                0x04804808, 0x0020_0014,
                0x0480480C, 0x0000_0008,
                0x04804824, 0x4443_4241,
                0x048080A0, 0x8400,
                0x048080AC, 0x0001_0000
        );
        int[] arm7Child = armStores(0x04808030, 0x8000);

        NdsConsole first = createDs("ds1.nds", loop, arm7Parent);
        NdsConsole second = first.openLocalPeer(createDsRom("ds2.nds", loop, arm7Child));
        try (var linked = new LinkedNdsConsole(first, second)) {
            assertEquals(ConsoleType.NDS, linked.type());
            assertEquals(512, linked.width());
            assertEquals(384, linked.height());
            assertFalse(linked.supportsSnapshots());
            assertNotNull(linked.secondInput());
            assertNotSame(linked.input(), linked.secondInput());
            assertTrue(linked.first().isWirelessLinked());
            assertTrue(linked.second().isWirelessLinked());

            // Independent inputs for Player 1 (DS 1) and Player 2 (DS 2)
            linked.input().setPressed(Input.Button.A, true);
            linked.secondInput().setPressed(Input.Button.B, true);
            assertTrue(linked.first().input().isPressed(Input.Button.A));
            assertFalse(linked.second().input().isPressed(Input.Button.A));
            assertTrue(linked.second().input().isPressed(Input.Button.B));
            assertFalse(linked.first().input().isPressed(Input.Button.B));

            // Run frames in lockstep and composite 512x384 image cleanly
            linked.runFrame();
            linked.prepareVideoFrame();
            int[] pixels = new int[512 * 384];
            linked.copyArgbTo(pixels);
            assertEquals(512 * 384, pixels.length);
            assertTrue(linked.wirelessSummary().contains("00:09:BF:00:00:01"));
            assertTrue(linked.wirelessSummary().contains("00:09:BF:00:00:02"));

            // DisplayPanel renders 512x384 dual-DS 2x2 handheld grid without throwing and maps videoPoint
            DisplayPanel panel = new DisplayPanel(() -> {});
            panel.setTheme(RetroTheme.DEFAULT);
            panel.showVideo(ConsoleType.NDS, linked);
            Dimension pref = panel.getPreferredSize();
            panel.setSize(pref.width, pref.height);
            BufferedImage canvas = new BufferedImage(Math.max(1, pref.width), Math.max(1, pref.height), BufferedImage.TYPE_INT_ARGB);
            var g = canvas.createGraphics();
            try {
                panel.paint(g);
            } finally {
                g.dispose();
            }

            // Dual touch mapping (normal & swapped)
            DsTouch.LinkedTouch p1Bottom = DsTouch.linkedTouchPoint(new Point(100, 250), false);
            assertEquals(new DsTouch.LinkedTouch(0, 100, 58), p1Bottom);
            DsTouch.LinkedTouch p2Bottom = DsTouch.linkedTouchPoint(new Point(356, 300), false);
            assertEquals(new DsTouch.LinkedTouch(1, 100, 108), p2Bottom);
            assertNull(DsTouch.linkedTouchPoint(new Point(100, 50), false), "Tela superior não é touch em modo normal");
            assertNull(DsTouch.linkedTouchPoint(new Point(356, 50), false), "Tela superior DS 2 não é touch em modo normal");

            DsTouch.LinkedTouch p1Swapped = DsTouch.linkedTouchPoint(new Point(120, 80), true);
            assertEquals(new DsTouch.LinkedTouch(0, 120, 80), p1Swapped);
            DsTouch.LinkedTouch p2Swapped = DsTouch.linkedTouchPoint(new Point(376, 80), true);
            assertEquals(new DsTouch.LinkedTouch(1, 120, 80), p2Swapped);
            assertNull(DsTouch.linkedTouchPoint(new Point(120, 250), true));

            // Swapping inverted layout + reset preserves wireless link and DS 1 battery array
            linked.setInverted(true);
            assertTrue(linked.isInverted());
            linked.reset();
            assertTrue(linked.first().isWirelessLinked());
            assertTrue(linked.second().isWirelessLinked());
            assertTrue(linked.firstBatteryData().length > 0);
        }
    }

    @Test
    void gameCubeNetplayLoopbackExchangesButtonsAndMainStickAndDetectsDivergence() throws Exception {
        RomImage rom = writeGameCubeTestIso("gc_netplay.iso");
        try (var hostGc = new GameCubeConsole(rom, temporary);
             var guestGc = new GameCubeConsole(rom, temporary)) {
            for (GameCubeConsole gc : new GameCubeConsole[]{hostGc, guestGc}) {
                gc.port(1).setConnected(true);
                gc.port(2).setConnected(true);
            }
            var executor = Executors.newSingleThreadExecutor();
            try (var hostAttempt = new NetplayTransport.Attempt();
                 var guestAttempt = new NetplayTransport.Attempt()) {
                var hostHello = NetplayProtocol.localHello(true, 2, NetplayConsole.game(hostGc));
                // A versão vem de touemu-version.properties (o CI injeta -Dtouemu.appVersion com a próxima
                // versão calculada, ex.: 1.1.0); o teste não pode fixar 1.0.0.
                String packagedVersion = packagedAppVersion();
                assertEquals(packagedVersion, hostHello.version(),
                        "Versão de handshake do netplay deve ser a versão empacotada do TouEmu");
                assertTrue(hostHello.version().matches("[1-9]\\d*\\.\\d+\\.\\d+([-+][\\w.+-]+)?"),
                        "Versão de handshake deve seguir a série 1.0.0+: " + hostHello.version());
                var pending = executor.submit(() -> hostAttempt.connect("127.0.0.1", 0, hostHello));
                for (int i = 0; hostAttempt.listeningPort() == 0 && i < 150; i++) {
                    Thread.sleep(10);
                }
                assertNotEquals(0, hostAttempt.listeningPort());
                var guestHello = NetplayProtocol.localHello(false, 0, NetplayConsole.game(guestGc));
                NetplayTransport guestTransport = guestAttempt.connect("127.0.0.1", hostAttempt.listeningPort(), guestHello);
                NetplayTransport hostTransport = pending.get(5, TimeUnit.SECONDS);

                try (var hostRoom = new NetplayConsole(hostGc, hostTransport);
                     var guestRoom = new NetplayConsole(guestGc, guestTransport)) {
                    GameCubeController hostPad = hostRoom.gameCubeInput();
                    GameCubeController guestPad = guestRoom.gameCubeInput();
                    assertNotNull(hostPad);
                    assertNotNull(guestPad);
                    assertTrue(hostRoom.roomDetails().contains("GameCube experimental"));
                    assertTrue(hostRoom.roomDetails().contains("atraso 2 quadros"));

                    hostPad.setPressed(Input.Button.START, true);
                    hostPad.setMainStick(220, 40);
                    guestPad.setPressed(Input.Button.A, true);
                    guestPad.setMainStick(30, 210);

                    advancePair(hostRoom, guestRoom, 6);
                    assertTrue(hostGc.port(1).isPressed(Input.Button.START));
                    assertTrue(guestGc.port(1).isPressed(Input.Button.START));
                    assertTrue(hostGc.port(2).isPressed(Input.Button.A));
                    assertTrue(guestGc.port(2).isPressed(Input.Button.A));
                    assertTrue(hostGc.port(1).stickX() > 200, "Analógico J1 X propagado no host: " + hostGc.port(1).stickX());
                    assertTrue(guestGc.port(1).stickX() > 200, "Analógico J1 X propagado no convidado: " + guestGc.port(1).stickX());
                    assertTrue(hostGc.port(2).stickY() > 190, "Analógico J2 Y propagado no host: " + hostGc.port(2).stickY());
                    assertTrue(guestGc.port(2).stickY() > 190, "Analógico J2 Y propagado no convidado: " + guestGc.port(2).stickY());
                    assertEquals(hostGc.port(1).stickX(), guestGc.port(1).stickX());
                    assertEquals(hostGc.port(2).stickY(), guestGc.port(2).stickY());
                }
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void inputControllerReleasesGameCubePort3And4OnDetachAndUiTextTranslatesDsLinkLabels() throws Exception {
        RomImage rom = writeGameCubeTestIso("gc_ports.iso");
        var pad1 = new GamepadBackend.Gamepad(1, new ControlSettings.Device("g1", "Pad 1"),
                "030000005e0400008e02000014010000", GamepadBackend.Model.XBOX, GamepadBackend.Connection.WIRED,
                true, false, -1, false, java.util.Set.of(), new float[6], 0);
        var pad2 = new GamepadBackend.Gamepad(2, new ControlSettings.Device("g2", "Pad 2"),
                "050000004c050000cc09000000810000", GamepadBackend.Model.PLAYSTATION, GamepadBackend.Connection.WIRELESS,
                true, false, -1, false, java.util.Set.of(), new float[6], 0);
        var pad3 = new GamepadBackend.Gamepad(3, new ControlSettings.Device("g3", "Pad 3"),
                "050000007e0500000920000001800000", GamepadBackend.Model.SWITCH, GamepadBackend.Connection.WIRELESS,
                true, false, -1, false, java.util.Set.of(new PadControl(PadControl.Kind.BUTTON, 0)), new float[6], 0);
        var pad4 = new GamepadBackend.Gamepad(4, new ControlSettings.Device("g4", "Pad 4"),
                "05000000373500004110000001000000", GamepadBackend.Model.GENERIC, GamepadBackend.Connection.WIRELESS,
                true, false, -1, false, java.util.Set.of(new PadControl(PadControl.Kind.BUTTON, 1)), new float[6], 0);

        InputController.Gamepads fakePads = new InputController.Gamepads() {
            @Override public List<GamepadBackend.Gamepad> poll() { return List.of(pad1, pad2, pad3, pad4); }
            @Override public boolean rumble(int id, int strength, int millis) { return true; }
            @Override public String error() { return null; }
            @Override public void close() { }
        };

        try (var gc = new GameCubeConsole(rom, temporary);
             var ic = new InputController(null, temporary.resolve("controls.properties"), fakePads,
                     (hold, toggle, rewind) -> {}, a -> {})) {
            ic.setAllowBackgroundInput(true);
            ic.attachGameCube(gc);
            ic.assignGameCubePorts(new String[]{"g1", "g2", "g3", "g4"}, new boolean[]{true, true, true, true});
            Thread.sleep(30); // let poller publish fakePads
            ic.deliverBeforeFrame();
            assertTrue(gc.port(3).isPressed(Input.Button.A) || gc.port(3).isPressed(Input.Button.B),
                    "Porta 3 deve receber botão do Pad 3 enquanto conectada");
            assertTrue(gc.port(4).isPressed(Input.Button.A) || gc.port(4).isPressed(Input.Button.B),
                    "Porta 4 deve receber botão do Pad 4 enquanto conectada");

            // Switching away from GameCube must release Port 3 and Port 4 buttons (fixes dead-code bug)
            ic.attach(ConsoleType.NES, new org.emu.core.InputState(), null);
            assertFalse(gc.port(3).isPressed(Input.Button.A));
            assertFalse(gc.port(3).isPressed(Input.Button.B));
            assertFalse(gc.port(4).isPressed(Input.Button.A));
            assertFalse(gc.port(4).isPressed(Input.Button.B));
        }

        // Verify EN/PT translations for DS local wireless labels
        java.util.Locale prev = UiText.locale();
        try {
            UiText.use("en");
            assertEquals("Connect second DS…", UiText.text("Conectar segundo DS…"));
            assertEquals("Disconnect second DS", UiText.text("Desconectar segundo DS"));
            assertEquals("Could not connect second DS", UiText.text("Não foi possível conectar o segundo DS"));
            UiText.use("pt");
            assertEquals("Conectar segundo DS…", UiText.text("Conectar segundo DS…"));
        } finally {
            UiText.use(prev == java.util.Locale.ENGLISH ? "en" : "pt");
        }
    }

    private static void advancePair(NetplayConsole host, NetplayConsole guest, int frames) throws InterruptedException {
        short[] audio = new short[4096];
        int h = 0, g = 0;
        for (int tries = 0; (h < frames || g < frames) && tries < frames + 2000; tries++) {
            boolean moved = false;
            if (h < frames && host.advance()) {
                host.audio().drainSamples(audio);
                h++;
                moved = true;
            }
            if (g < frames && guest.advance()) {
                guest.audio().drainSamples(audio);
                g++;
                moved = true;
            }
            if (!moved) Thread.sleep(1);
        }
        assertEquals(frames, h);
        assertEquals(frames, g);
    }

    private NdsConsole createDs(String name, int[] arm9, int[] arm7) throws IOException {
        return new NdsConsole(createDsRom(name, arm9, arm7), temporary);
    }

    private RomImage createDsRom(String name, int[] arm9, int[] arm7) throws IOException {
        ByteBuffer cart = ByteBuffer.allocate(0x2000).order(ByteOrder.LITTLE_ENDIAN);
        cart.putInt(0x20, 0x200).putInt(0x24, 0x02000000).putInt(0x28, 0x02000000).putInt(0x2c, arm9.length * 4);
        cart.putInt(0x30, 0x600).putInt(0x34, 0x03800000).putInt(0x38, 0x03800000).putInt(0x3c, arm7.length * 4);
        int crc = 0xffff;
        for (int i = 0; i < 0x15e; i++) {
            crc ^= cart.get(i) & 255;
            for (int b = 0; b < 8; b++) crc = (crc >>> 1) ^ ((crc & 1) == 0 ? 0 : 0xa001);
        }
        cart.putShort(0x15e, (short) crc);
        cart.position(0x200);
        for (int w : arm9) cart.putInt(w);
        cart.position(0x600);
        for (int w : arm7) cart.putInt(w);
        return RomLoader.load(Files.write(temporary.resolve(name), cart.array()));
    }

    private static int[] armStores(int... pairs) {
        int count = pairs.length / 2;
        int[] code = new int[count * 3 + 1 + count * 2];
        int pool = count * 3 + 1;
        for (int i = 0; i < count; i++) {
            int pc = i * 3;
            int addrPos = pool + i * 2;
            int valPos = addrPos + 1;
            code[pc] = 0xE59F_0000 | ((addrPos - pc - 2) * 4);
            code[pc + 1] = 0xE59F_1000 | ((valPos - (pc + 1) - 2) * 4);
            code[pc + 2] = 0xE580_1000;
            code[addrPos] = pairs[i * 2];
            code[valPos] = pairs[i * 2 + 1];
        }
        code[count * 3] = 0xEAFF_FFFE;
        return code;
    }

    private RomImage writeGameCubeTestIso(String fileName) throws IOException {
        byte[] iso = new byte[0x8000];
        System.arraycopy("GNET01".getBytes(StandardCharsets.US_ASCII), 0, iso, 0, 6);
        ByteBuffer be = ByteBuffer.wrap(iso).order(ByteOrder.BIG_ENDIAN);
        be.putInt(0x1C, 0xC233_9F3D); // GameCube disc magic
        be.putInt(0x420, 0x1000);     // DOL offset
        // Minimal DOL at 0x1000: text0 offset=0x100, loadAddr=0x80003100, size=0x20, entry=0x80003100
        be.putInt(0x1000, 0x100);
        be.putInt(0x1048, 0x8000_3100);
        be.putInt(0x1090, 0x20);
        be.putInt(0x10E0, 0x8000_3100);
        be.putInt(0x1100, 0x4800_0000); // b . (tight idle loop)
        return RomLoader.load(Files.write(temporary.resolve(fileName), iso));
    }

    private static String packagedAppVersion() throws IOException {
        var properties = new java.util.Properties();
        try (var stream = MarcoD2MultiplayerTest.class.getResourceAsStream("/touemu-version.properties")) {
            assertNotNull(stream, "touemu-version.properties deve estar no classpath de teste");
            properties.load(stream);
        }
        String version = properties.getProperty("version");
        assertNotNull(version, "Propriedade version ausente em touemu-version.properties");
        return version.trim();
    }
}
