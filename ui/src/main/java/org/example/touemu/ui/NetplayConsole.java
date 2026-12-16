package org.example.touemu.ui;

import org.example.touemu.core.Audio;
import org.example.touemu.core.BootRom;
import org.example.touemu.core.Console;
import org.example.touemu.core.ExperimentalConsole;
import org.example.touemu.core.Input;
import org.example.touemu.core.InputState;
import org.example.touemu.core.LinkedConsole;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.Video;
import org.example.touemu.n64.N64Console;
import org.example.touemu.n64.N64Controller;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;

/** Applies the same ordered inputs to both emulators, one frame at a time. */
final class NetplayConsole implements Console {
    private final Console machine;
    private final NetplayTransport transport;
    private final Input localInput;
    private final ArrayDeque<NetplayProtocol.Frame> sent = new ArrayDeque<>();
    private int frame;
    private boolean submitted;

    NetplayConsole(Console machine, NetplayTransport transport) {
        this.machine = machine;
        this.transport = transport;
        if (machine instanceof N64Console) {
            var controller = new N64Controller();
            controller.setConnected(true);
            localInput = controller;
        } else {
            localInput = new InputState();
        }
    }

    static NetplayProtocol.Game game(Console machine) {
        if (machine instanceof LinkedConsole link) {
            return new NetplayProtocol.Game(machine.type(), machine.rom().sha256(), link.secondRom().sha256(),
                    link.netplayCalendar(), fingerprint(machine));
        }
        if (machine instanceof N64Console) {
            return new NetplayProtocol.Game(machine.type(), machine.rom().sha256(), new byte[32], 0, fingerprint(machine));
        }
        return new NetplayProtocol.Game(machine.type(), machine.rom().sha256(), new byte[0], 0, fingerprint(machine));
    }

    private static long fingerprint(Console machine) {
        if (machine instanceof LinkedConsole link) {
            return link.netplayFingerprint();
        }
        try {
            if (machine instanceof ExperimentalConsole experimental) {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                Video video = machine.video();
                digest.update(ByteBuffer.allocate(8).putInt(video.width()).putInt(video.height()).array());
                int[] pixels = new int[video.width() * video.height()];
                video.copyArgbTo(pixels);
                ByteBuffer encoded = ByteBuffer.allocate(pixels.length * Integer.BYTES);
                for (int pixel : pixels) encoded.putInt(pixel);
                digest.update(encoded.array());
                digest.update(experimental.batteryData());
                if (machine instanceof N64Console n64) {
                    for (int port = 1; port <= 4; port++) {
                        digest.update((byte) n64.port(port).accessory().ordinal());
                        digest.update((byte) (n64.port(port).connected() ? 1 : 0));
                    }
                }
                return ByteBuffer.wrap(digest.digest()).getLong();
            }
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
            var packet = new NetplayProtocol.Frame(frame, buttonMask(localInput), stickX(localInput), stickY(localInput), state);
            transport.enqueue(packet);
            sent.addLast(packet);
            submitted = true;
        }

        int local = 0;
        int remote = 0;
        int localX = 0, localY = 0, remoteX = 0, remoteY = 0;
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
            localX = packet.stickX();
            localY = packet.stickY();
            remoteX = received.stickX();
            remoteY = received.stickY();
        }

        if (machine instanceof N64Console) {
            if (transport.host()) {
                setInput(machine.input(), local, localX, localY);
                setInput(machine.secondInput(), remote, remoteX, remoteY);
            } else {
                setInput(machine.input(), remote, remoteX, remoteY);
                setInput(machine.secondInput(), local, localX, localY);
            }
        } else {
            setButtons(machine.input(), transport.host() ? local : remote);
            setButtons(machine.secondInput(), transport.host() ? remote : local);
        }
        machine.runFrame();
        ++frame;
        submitted = false;
        return true;
    }

    private static int buttonMask(Input input) {
        int mask = 0;
        for (Input.Button button : Input.Button.values()) {
            if (input.isPressed(button)) {
                mask |= 1 << button.ordinal();
            }
        }
        return mask;
    }

    private static void setButtons(Input input, int mask) {
        setInput(input, mask, 0, 0);
    }

    private static void setInput(Input input, int mask, int x, int y) {
        if (input == null) return;
        for (Input.Button button : Input.Button.values()) {
            input.setPressed(button, (mask & (1 << button.ordinal())) != 0);
        }
        if (input instanceof N64Controller controller) controller.setStick(x, y);
    }

    private static int stickX(Input input) {
        return input instanceof N64Controller controller ? controller.stickX() : 0;
    }

    private static int stickY(Input input) {
        return input instanceof N64Controller controller ? controller.stickY() : 0;
    }

    String roomStatus() {
        return "Online experimental · J" + (transport.host() ? "1" : "2");
    }

    String roomDetails() {
        String details = "Jogador remoto " + transport.peer() + " · atraso " + transport.delay() + " quadros";
        return machine instanceof N64Console
                ? details + " · N64 experimental: verificação visual/save, sem rollback"
                : details;
    }

    N64Console n64Machine() {
        return machine instanceof N64Console n64 ? n64 : null;
    }

    N64Controller n64Input() {
        return localInput instanceof N64Controller controller ? controller : null;
    }

    byte[] batteryData() {
        return machine instanceof ExperimentalConsole experimental ? experimental.batteryData() : null;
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
