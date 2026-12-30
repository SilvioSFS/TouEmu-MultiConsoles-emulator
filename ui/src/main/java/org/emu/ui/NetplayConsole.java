// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.Audio;
import org.emu.core.BootRom;
import org.emu.core.Console;
import org.emu.core.ExperimentalConsole;
import org.emu.core.Input;
import org.emu.core.InputState;
import org.emu.core.LinkedConsole;
import org.emu.core.RomImage;
import org.emu.core.Video;
import org.emu.gamecube.GameCubeConsole;
import org.emu.gamecube.GameCubeController;
import org.emu.n64.N64Console;
import org.emu.n64.N64Controller;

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
    private int waitingFrames;
    private boolean submitted;

    NetplayConsole(Console machine, NetplayTransport transport) {
        this.machine = machine;
        this.transport = transport;
        if (machine instanceof N64Console) {
            var controller = new N64Controller();
            controller.setConnected(true);
            localInput = controller;
        } else if (machine instanceof GameCubeConsole) {
            localInput = new GameCubeController(true);
        } else {
            localInput = new InputState();
        }
    }

    static NetplayProtocol.Game game(Console machine) {
        if (machine instanceof LinkedConsole link) {
            return new NetplayProtocol.Game(machine.type(), machine.rom().sha256(), link.secondRom().sha256(),
                    link.netplayCalendar(), fingerprint(machine));
        }
        if (machine instanceof N64Console || machine instanceof GameCubeConsole) {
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
                } else if (machine instanceof GameCubeConsole gc) {
                    for (int port = 1; port <= 4; port++) {
                        digest.update((byte) (gc.port(port).isConnected() ? 1 : 0));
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
                waitingFrames++;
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

        if (machine instanceof N64Console || machine instanceof GameCubeConsole) {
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
        if (input instanceof N64Controller controller) {
            controller.setStick(x, y);
        } else if (input instanceof GameCubeController controller) {
            controller.setMainStick(
                    GameCubeController.CENTER + Math.round(x * 127.0f / 80.0f),
                    GameCubeController.CENTER + Math.round(y * 127.0f / 80.0f));
        }
    }

    private static int stickX(Input input) {
        if (input instanceof N64Controller controller) return controller.stickX();
        if (input instanceof GameCubeController controller) {
            return Math.max(-80, Math.min(80, Math.round((controller.stickX() - GameCubeController.CENTER) * 80.0f / 127.0f)));
        }
        return 0;
    }

    private static int stickY(Input input) {
        if (input instanceof N64Controller controller) return controller.stickY();
        if (input instanceof GameCubeController controller) {
            return Math.max(-80, Math.min(80, Math.round((controller.stickY() - GameCubeController.CENTER) * 80.0f / 127.0f)));
        }
        return 0;
    }

    String roomStatus() {
        return "Online experimental · J" + (transport.host() ? "1" : "2");
    }

    int currentFrame() {
        return frame;
    }

    int waitingFrames() {
        return waitingFrames;
    }

    String roomDetails() {
        String details = "Jogador remoto " + transport.peer() + " · atraso " + transport.delay() + " quadros";
        if (waitingFrames > 0) {
            details += " · esperas rede: " + waitingFrames;
        }
        if (machine instanceof N64Console) {
            return details + " · N64 experimental: verificação visual/save, sem rollback";
        }
        if (machine instanceof GameCubeConsole) {
            return details + " · GameCube experimental: verificação visual/save, sem rollback";
        }
        return details;
    }

    N64Console n64Machine() {
        return machine instanceof N64Console n64 ? n64 : null;
    }

    N64Controller n64Input() {
        return localInput instanceof N64Controller controller ? controller : null;
    }

    GameCubeController gameCubeInput() {
        return localInput instanceof GameCubeController controller ? controller : null;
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
