package org.example.touemu.ui;

import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.Input;
import org.example.touemu.core.LinkedConsole;
import org.example.touemu.core.MgbaConsole;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gba.GbaConsole;
import org.example.touemu.gbc.GbcConsole;
import org.example.touemu.nes.NesConsole;
import org.example.touemu.n64.N64Console;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class NetplayTest {
    @TempDir
    Path temporary;

    @Test
    void protocolVerifiesTheRoomParametersAndRejectsUnorderedFrames() throws Exception {
        byte[] first = new byte[32];
        byte[] second = new byte[32];
        second[0] = 1;
        var game = new NetplayProtocol.Game(ConsoleType.GBC, first, second, 0, 123);
        var host = new NetplayProtocol.Hello(true, 5, "0.1.0", "linux/amd64", game);
        var guest = new NetplayProtocol.Hello(false, 0, "0.1.0", "linux/amd64", game);
        var bytes = new ByteArrayOutputStream();
        int allButtons = 3 | (1 << Input.Button.C_RIGHT.ordinal());
        try (var wire = new DataOutputStream(bytes)) {
            NetplayProtocol.writeHello(wire, host);
            NetplayProtocol.writeFrame(wire, new NetplayProtocol.Frame(0, allButtons, -80, 79, 123));
            NetplayProtocol.writeFrame(wire, new NetplayProtocol.Frame(2, 0, 0, 0, 0));
        }
        try (var wire = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            assertEquals(5, NetplayProtocol.negotiate(guest, NetplayProtocol.readHello(wire)));
            assertEquals(new NetplayProtocol.Frame(0, allButtons, -80, 79, 123), NetplayProtocol.readFrame(wire, 0));
            assertThrows(IOException.class, () -> NetplayProtocol.readFrame(wire, 1));
        }
        var swapped = new NetplayProtocol.Game(ConsoleType.GBC, second, first, 0, 123);
        var divergent = new NetplayProtocol.Game(ConsoleType.GBC, first, second, 0, 456);
        var otherCalendar = new NetplayProtocol.Game(ConsoleType.GBC, first, second, 1, 123);
        assertThrows(IOException.class, () -> NetplayProtocol.negotiate(host, withGame(guest, swapped)));
        assertThrows(IOException.class, () -> NetplayProtocol.negotiate(host, withGame(guest, divergent)));
        assertThrows(IOException.class, () -> NetplayProtocol.negotiate(host, withGame(guest, otherCalendar)));
        assertThrows(IOException.class, () -> NetplayProtocol.negotiate(host,
                new NetplayProtocol.Hello(false, 0, "0.2.0", guest.platform(), game)));
        assertThrows(IOException.class, () -> NetplayProtocol.negotiate(host,
                new NetplayProtocol.Hello(false, 0, guest.version(), "windows/amd64", game)));
    }

    @Test
    void n64PeersExchangeAnalogAxesAndAllControllerButtons() throws Exception {
        byte[] image = new byte[4096];
        var cart = java.nio.ByteBuffer.wrap(image);
        cart.putInt(0, 0x80371240).put(0x3e, (byte) 'E').putInt(0x40, 0x1000ffff);
        RomImage rom = writeRom("online.z64", image);
        try (var hostMachine = new N64Console(rom, temporary);
             var guestMachine = new N64Console(rom, temporary)) {
            for (N64Console machine : new N64Console[] {hostMachine, guestMachine}) {
                machine.port(1).setConnected(true);
                machine.port(2).setConnected(true);
            }
            try (var room = openRoom(hostMachine, guestMachine, 2)) {
                var hostInput = (org.example.touemu.n64.N64Controller) room.host().input();
                var guestInput = (org.example.touemu.n64.N64Controller) room.guest().input();
                hostInput.setPressed(Input.Button.C_RIGHT, true);
                hostInput.setStick(31, -27);
                guestInput.setPressed(Input.Button.A, true);
                guestInput.setStick(-45, 67);
                advanceTogether(room, 128);
                assertTrue(hostMachine.port(1).isPressed(Input.Button.C_RIGHT));
                assertEquals(31, hostMachine.port(1).stickX());
                assertEquals(-27, hostMachine.port(1).stickY());
                assertTrue(hostMachine.port(2).isPressed(Input.Button.A));
                assertEquals(-45, hostMachine.port(2).stickX());
                assertEquals(67, hostMachine.port(2).stickY());
                assertEquals(NetplayConsole.game(hostMachine).initialState(), NetplayConsole.game(guestMachine).initialState());
            }
        }
    }

    @Test
    void nesPeersApplyInputsAtTheNegotiatedFrameAndDetectDivergence() throws Exception {
        RomImage rom = writeRom("net.nes", LocalMultiplayerTest.twoPlayerNes());
        try (var hostMachine = new NesConsole(rom); var guestMachine = new NesConsole(rom);
             var room = openRoom(hostMachine, guestMachine, 3)) {
            room.host().input().setPressed(Input.Button.A, true);
            room.guest().input().setPressed(Input.Button.B, true);
            for (int i = 0; i < 3; ++i) {
                assertTrue(room.host().advance());
                assertTrue(room.guest().advance());
                assertFalse(hostMachine.input().isPressed(Input.Button.A));
                assertFalse(guestMachine.secondInput().isPressed(Input.Button.B));
            }
            advanceTogether(room, 128);
            for (Console machine : new Console[] {hostMachine, guestMachine}) {
                assertTrue(machine.input().isPressed(Input.Button.A));
                assertTrue(machine.secondInput().isPressed(Input.Button.B));
                assertFalse(machine.secondInput().isPressed(Input.Button.A));
            }
            assertEquals(NetplayConsole.game(hostMachine).initialState(), NetplayConsole.game(guestMachine).initialState());

            // Deliberately run a private frame on the host, so the next comparison must stop the room.
            hostMachine.runFrame();
            IllegalStateException mismatch = assertThrows(IllegalStateException.class,
                    () -> advanceTogether(room, NetplayProtocol.CHECK_INTERVAL + 4));
            assertTrue(mismatch.getMessage().contains("divergiram"), mismatch.getMessage());
        }
    }

    @Test
    void gbaAndGbcReplicateBothLinkedCartridgesOverTcp() throws Exception {
        for (boolean gba : new boolean[] {true, false}) {
            RomImage first = gba ? writeRom("first.gba", LocalMultiplayerTest.gbaLinkImage(true, 0x1234, 0x4567))
                    : writeRom("first.gbc", LocalMultiplayerTest.gbcLinkImage(5, true));
            RomImage second = gba ? writeRom("second.gba", LocalMultiplayerTest.gbaLinkImage(false, 0x4567, 0x1234))
                    : writeRom("second.gbc", LocalMultiplayerTest.gbcLinkImage(25, false));
            try (var hostMachine = linked(first, second);
                 var guestMachine = linked(first, second);
                 var room = openRoom(hostMachine, guestMachine, 2)) {
                room.host().input().setPressed(Input.Button.START, true);
                room.guest().input().setPressed(Input.Button.B, true);
                advanceTogether(room, 125);
                assertEquals(hostMachine.netplayFingerprint(), guestMachine.netplayFingerprint());
                assertTrue(guestMachine.input().isPressed(Input.Button.START));
                assertTrue(hostMachine.secondInput().isPressed(Input.Button.B));
                int[] hostPixels = new int[hostMachine.width() * hostMachine.height()];
                int[] guestPixels = new int[guestMachine.width() * guestMachine.height()];
                hostMachine.copyArgbTo(hostPixels);
                guestMachine.copyArgbTo(guestPixels);
                assertArrayEquals(hostPixels, guestPixels);
                assertEquals(gba ? 0xFFFF0000 : 0xFFCE0000, hostPixels[0]);
            }
        }
    }

    @Test
    void closingThePendingRoomReleasesTheListener() throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try (var attempt = new NetplayTransport.Attempt()) {
            byte[] hash = new byte[32];
            var game = new NetplayProtocol.Game(ConsoleType.NES, hash, new byte[0], 0, 0);
            var hello = NetplayProtocol.localHello(true, 3, game);
            var waiting = executor.submit(() -> attempt.connect("127.0.0.1", 0, hello));
            waitForListener(attempt);
            attempt.close();
            ExecutionException error = assertThrows(ExecutionException.class, () -> waiting.get(2, TimeUnit.SECONDS));
            assertInstanceOf(IOException.class, error.getCause());
        } finally {
            executor.shutdownNow();
        }
    }

    private static LinkedConsole linked(RomImage first, RomImage second) throws IOException {
        MgbaConsole a = mgba(first);
        MgbaConsole b = null;
        try {
            b = mgba(second);
            a.useFixedClockForNetplay();
            b.useFixedClockForNetplay();
            return new LinkedConsole(a, b);
        } catch (IOException | RuntimeException | Error e) {
            a.close();
            if (b != null) {
                b.close();
            }
            throw e;
        }
    }

    private static MgbaConsole mgba(RomImage rom) throws IOException {
        return rom.type() == ConsoleType.GBA ? new GbaConsole(rom, null) : new GbcConsole(rom, null);
    }

    private RomImage writeRom(String name, byte[] bytes) throws IOException {
        return RomLoader.load(Files.write(temporary.resolve(name), bytes));
    }

    private static NetplayProtocol.Hello withGame(NetplayProtocol.Hello hello, NetplayProtocol.Game game) {
        return new NetplayProtocol.Hello(hello.host(), hello.requestedDelay(), hello.version(), hello.platform(), game);
    }

    private static void waitForListener(NetplayTransport.Attempt attempt) throws InterruptedException {
        for (int i = 0; attempt.listeningPort() == 0 && i < 150; ++i) {
            Thread.sleep(10);
        }
        assertNotEquals(0, attempt.listeningPort(), "Não abriu a porta de loopback");
    }

    private static Room openRoom(Console hostMachine, Console guestMachine, int delay) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try (var hostAttempt = new NetplayTransport.Attempt(); var guestAttempt = new NetplayTransport.Attempt()) {
            var hello = NetplayProtocol.localHello(true, delay, NetplayConsole.game(hostMachine));
            var pending = executor.submit(() -> hostAttempt.connect("127.0.0.1", 0, hello));
            waitForListener(hostAttempt);
            var guestHello = NetplayProtocol.localHello(false, 0, NetplayConsole.game(guestMachine));
            NetplayTransport guest = guestAttempt.connect("127.0.0.1", hostAttempt.listeningPort(), guestHello);
            try {
                NetplayTransport host = pending.get(3, TimeUnit.SECONDS);
                assertEquals(delay, host.delay());
                assertEquals(delay, guest.delay());
                return new Room(new NetplayConsole(hostMachine, host), new NetplayConsole(guestMachine, guest));
            } catch (Exception | AssertionError e) {
                guest.close();
                throw e;
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private static void advanceTogether(Room room, int count) throws InterruptedException {
        short[] audio = new short[4096];
        int host = 0;
        int guest = 0;
        for (int attempts = 0; (host < count || guest < count) && attempts < count + 4_000; ++attempts) {
            boolean moved = false;
            if (host < count && room.host().advance()) {
                room.host().audio().drainSamples(audio);
                ++host;
                moved = true;
            }
            if (guest < count && room.guest().advance()) {
                room.guest().audio().drainSamples(audio);
                ++guest;
                moved = true;
            }
            if (!moved) {
                Thread.sleep(1);
            }
        }
        assertEquals(count, host);
        assertEquals(count, guest);
    }

    private record Room(NetplayConsole host, NetplayConsole guest) implements AutoCloseable {
        @Override
        public void close() {
            host.close();
            guest.close();
        }
    }
}
