package org.example.touemu.ui;

import org.example.touemu.core.Audio;
import org.example.touemu.core.BootRom;
import org.example.touemu.core.Console;
import org.example.touemu.core.Input;
import org.example.touemu.core.InputState;
import org.example.touemu.core.LinkedConsole;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.Video;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;

/** Applies the same ordered inputs to both emulators, one frame at a time. */
final class NetplayConsole implements Console {
    private final Console machine;
    private final NetplayTransport transport;
    private final Input localInput = new InputState();
    private final ArrayDeque<NetplayProtocol.Frame> sent = new ArrayDeque<>();
    private int frame;
    private boolean submitted;

    NetplayConsole(Console machine, NetplayTransport transport) {
        this.machine = machine;
        this.transport = transport;
    }

    static NetplayProtocol.Game game(Console machine) {
        if (machine instanceof LinkedConsole link) {
            return new NetplayProtocol.Game(machine.type(), machine.rom().sha256(), link.secondRom().sha256(),
                    link.netplayCalendar(), fingerprint(machine));
        }
        return new NetplayProtocol.Game(machine.type(), machine.rom().sha256(), new byte[0], 0, fingerprint(machine));
    }

    private static long fingerprint(Console machine) {
        if (machine instanceof LinkedConsole link) {
            return link.netplayFingerprint();
        }
        try {
            byte[] checksum = MessageDigest.getInstance("SHA-256").digest(machine.captureState());
            return ByteBuffer.wrap(checksum).getLong();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponível no Java.", e);
        }
    }

    boolean advance() {
        transport.checkConnection();
        if (!submitted) {
            long state = frame % NetplayProtocol.CHECK_INTERVAL == 0 ? fingerprint(machine) : 0;
            var packet = new NetplayProtocol.Frame(frame, buttonMask(localInput), state);
            transport.enqueue(packet);
            sent.addLast(packet);
            submitted = true;
        }

        int local = 0;
        int remote = 0;
        if (frame >= transport.delay()) {
            NetplayProtocol.Frame received = transport.poll();
            if (received == null) {
                return false;
            }
            NetplayProtocol.Frame packet = sent.removeFirst();
            if (received.number() != packet.number() || received.state() != packet.state()) {
                transport.close();
                throw new IllegalStateException("Os estados divergiram no quadro " + packet.number()
                        + ". A partida foi interrompida para evitar que os jogos continuem desencontrados.");
            }
            local = packet.buttons();
            remote = received.buttons();
        }

        setButtons(machine.input(), transport.host() ? local : remote);
        setButtons(machine.secondInput(), transport.host() ? remote : local);
        machine.runFrame();
        ++frame;
        submitted = false;
        return true;
    }

    private static int buttonMask(Input input) {
        int mask = 0;
        for (Input.Button button : java.util.EnumSet.range(Input.Button.UP, Input.Button.SELECT)) {
            if (input.isPressed(button)) {
                mask |= 1 << button.ordinal();
            }
        }
        return mask;
    }

    private static void setButtons(Input input, int mask) {
        for (Input.Button button : java.util.EnumSet.range(Input.Button.UP, Input.Button.SELECT)) {
            input.setPressed(button, (mask & (1 << button.ordinal())) != 0);
        }
    }

    String roomStatus() {
        return "Online experimental · J" + (transport.host() ? "1" : "2");
    }

    String roomDetails() {
        return "Jogador remoto " + transport.peer() + " · atraso " + transport.delay() + " quadros";
    }

    @Override
    public RomImage rom() {
        return machine.rom();
    }

    RomImage secondRom() {
        return machine instanceof LinkedConsole link ? link.secondRom() : null;
    }

    @Override
    public BootRom bootRom() {
        return machine.bootRom();
    }

    @Override
    public Input input() {
        return localInput;
    }

    @Override
    public Video video() {
        return machine.video();
    }

    @Override
    public Audio audio() {
        return machine.audio();
    }

    @Override
    public double frameRate() {
        return machine.frameRate();
    }

    @Override
    public boolean supportsSnapshots() {
        return false;
    }

    @Override
    public byte[] captureState() {
        throw new UnsupportedOperationException("Estados em memória estão indisponíveis durante o netplay.");
    }

    @Override
    public void restoreState(byte[] snapshot) {
        throw new UnsupportedOperationException("Estados em memória estão indisponíveis durante o netplay.");
    }

    @Override
    public void reset() {
        throw new UnsupportedOperationException("Encerre a sala para reiniciar o jogo.");
    }

    void disconnect() {
        transport.close();
    }

    @Override
    public void close() {
        disconnect();
        machine.close();
    }
}
