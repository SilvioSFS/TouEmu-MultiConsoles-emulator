// SPDX-License-Identifier: MIT
package org.emu.android;

import org.emu.core.Console;
import org.emu.core.ConsoleType;
import org.emu.core.Input;
import org.emu.core.LinkedConsole;
import org.emu.gamecube.GameCubeConsole;
import org.emu.nes.NesConsole;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Locale;

/**
 * Experimental lockstep TCP netplay client/host for Android, implementing the TouEmu TOUN rev 2
 * protocol for NES and GBA/GBC linked sessions.
 */
final class AndroidNetplay implements AutoCloseable {
    static final int DEFAULT_PORT = 27886;
    static final int MAX_DELAY = 12;
    static final int CHECK_INTERVAL = 60;
    private static final int MAGIC = 0x544F554E; // "TOUN"
    private static final int REVISION = 2;
    private static final int HASH_BYTES = 32;
    private static final int BUTTON_MASK = (1 << Input.Button.values().length) - 1;
    private static final String DEFAULT_VERSION = "1.0.0";
    private static volatile String appVersion = DEFAULT_VERSION;

    static void setAppVersion(String version) {
        if (version != null && !version.isBlank()) {
            appVersion = version.trim();
        }
    }

    static String appVersion() {
        return appVersion;
    }

    record Game(ConsoleType type, byte[] firstHash, byte[] secondHash, long calendar, long initialState) {}
    record Hello(boolean host, int requestedDelay, String version, String platform, Game game) {}
    record Frame(int number, int buttons, int stickX, int stickY, long state) {}

    private final Socket socket;
    private final DataInputStream in;
    private final DataOutputStream out;
    private final boolean host;
    private final int delay;
    private final ArrayDeque<Integer> localInputs = new ArrayDeque<>();
    private final ArrayDeque<Integer> remoteInputs = new ArrayDeque<>();
    private int frameNumber;
    private volatile boolean closed;

    private AndroidNetplay(Socket socket, DataInputStream in, DataOutputStream out, boolean host, int delay) {
        this.socket = socket;
        this.in = in;
        this.out = out;
        this.host = host;
        this.delay = delay;
        for (int i = 0; i < delay; i++) {
            localInputs.addLast(0);
            remoteInputs.addLast(0);
        }
    }

    static boolean supports(Console console) {
        return console instanceof NesConsole || console instanceof LinkedConsole || console instanceof GameCubeConsole;
    }

    static Game describe(Console console) {
        if (console instanceof LinkedConsole linked) {
            return new Game(linked.type(), linked.rom().sha256(), linked.secondRom().sha256(),
                    linked.netplayCalendar(), fingerprint(linked));
        }
        if (console instanceof NesConsole nes) {
            return new Game(ConsoleType.NES, nes.rom().sha256(), new byte[0], 0L, fingerprint(nes));
        }
        if (console instanceof GameCubeConsole gc) {
            return new Game(ConsoleType.GAMECUBE, gc.rom().sha256(), new byte[HASH_BYTES], 0L, fingerprint(gc));
        }
        throw new IllegalArgumentException("Netplay experimental disponível para NES, GameCube e cabo link GBA/GBC.");
    }

    static long fingerprint(Console console) {
        if (console instanceof LinkedConsole linked) {
            return linked.netplayFingerprint();
        }
        try {
            byte[] checksum = MessageDigest.getInstance("SHA-256").digest(console.captureState());
            return ByteBuffer.wrap(checksum).getLong();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponível.", e);
        }
    }

    static Hello localHello(boolean host, int delay, Game game) {
        String os = System.getProperty("os.name", "android").toLowerCase(Locale.ROOT);
        String platform = os + "/" + System.getProperty("os.arch", "arm64") + "/" + ByteOrder.nativeOrder();
        return new Hello(host, Math.max(0, Math.min(MAX_DELAY, delay)), appVersion, platform, game);
    }

    static AndroidNetplay host(int port, int delay, Game game, ServerSocket[] holder) throws IOException {
        try (ServerSocket server = new ServerSocket()) {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(port));
            server.setSoTimeout(30_000);
            if (holder != null && holder.length > 0) holder[0] = server;
            Socket client = server.accept();
            return handshake(client, localHello(true, delay, game));
        } finally {
            if (holder != null && holder.length > 0) holder[0] = null;
        }
    }

    static AndroidNetplay join(String hostAddress, int port, int delay, Game game) throws IOException {
        Socket client = new Socket();
        client.connect(new InetSocketAddress(hostAddress, port), 10_000);
        return handshake(client, localHello(false, delay, game));
    }

    private static AndroidNetplay handshake(Socket socket, Hello local) throws IOException {
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(10_000);
        var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
        var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        writeHello(out, local);
        out.flush();
        Hello remote = readHello(in);
        int negotiated = negotiate(local, remote);
        return new AndroidNetplay(socket, in, out, local.host(), negotiated);
    }

    boolean isHost() { return host; }
    int delay() { return delay; }

    /** Exchanges local input for the current frame and returns [player1Mask, player2Mask]. */
    int[] exchange(int localButtons, long stateHash) throws IOException {
        int masked = localButtons & BUTTON_MASK;
        localInputs.addLast(masked);
        writeFrame(out, new Frame(frameNumber, masked, 0, 0, stateHash));
        out.flush();
        Frame remote = readFrame(in);
        if (remote.number() != frameNumber) {
            throw new IOException("Dessincronização de quadro no netplay (" + remote.number() + " != " + frameNumber + ").");
        }
        if (frameNumber % CHECK_INTERVAL == 0 && stateHash != 0 && remote.state() != 0 && remote.state() != stateHash) {
            throw new IOException("Os dois aparelhos divergiram no quadro " + frameNumber + ".");
        }
        remoteInputs.addLast(remote.buttons());
        frameNumber++;
        int localDue = localInputs.removeFirst();
        int remoteDue = remoteInputs.removeFirst();
        return host ? new int[]{localDue, remoteDue} : new int[]{remoteDue, localDue};
    }

    static void writeHello(DataOutputStream out, Hello hello) throws IOException {
        out.writeInt(MAGIC);
        out.writeShort(REVISION);
        out.writeBoolean(hello.host());
        out.writeByte(hello.requestedDelay());
        out.writeUTF(hello.version());
        out.writeUTF(hello.platform());
        out.writeUTF(hello.game().type().name());
        out.write(hello.game().firstHash());
        if (hello.game().type() != ConsoleType.NES) {
            out.write(hello.game().secondHash());
        }
        out.writeLong(hello.game().calendar());
        out.writeLong(hello.game().initialState());
    }

    static Hello readHello(DataInputStream in) throws IOException {
        if (in.readInt() != MAGIC || in.readUnsignedShort() != REVISION) {
            throw new IOException("O outro lado usa um protocolo de netplay incompatível.");
        }
        boolean host = in.readBoolean();
        int delay = in.readUnsignedByte();
        if (delay > MAX_DELAY) throw new IOException("Atraso de entrada inválido.");
        String version = in.readUTF();
        String platform = in.readUTF();
        ConsoleType type = ConsoleType.valueOf(in.readUTF());
        byte[] first = new byte[HASH_BYTES];
        in.readFully(first);
        byte[] second = new byte[type == ConsoleType.NES ? 0 : HASH_BYTES];
        in.readFully(second);
        return new Hello(host, delay, version, platform, new Game(type, first, second, in.readLong(), in.readLong()));
    }

    static int negotiate(Hello local, Hello remote) throws IOException {
        if (local.host() == remote.host()) throw new IOException("A sala exige um anfitrião e um convidado.");
        if (!local.version().equals(remote.version())) throw new IOException("Versões do TouEmu diferentes.");
        if (!local.platform().equals(remote.platform())) {
            throw new IOException("Netplay exige o mesmo sistema e arquitetura nos dois lados.");
        }
        Game a = local.game(), b = remote.game();
        if (a.type() != b.type() || !Arrays.equals(a.firstHash(), b.firstHash())
                || !Arrays.equals(a.secondHash(), b.secondHash())) {
            throw new IOException("As ROMs são diferentes nos dois aparelhos.");
        }
        if (a.calendar() != b.calendar() || a.initialState() != b.initialState()) {
            throw new IOException("Estado inicial divergente entre os aparelhos.");
        }
        return local.host() ? local.requestedDelay() : remote.requestedDelay();
    }

    static void writeFrame(DataOutputStream out, Frame frame) throws IOException {
        out.writeInt(frame.number());
        out.writeInt(frame.buttons());
        out.writeByte(frame.stickX());
        out.writeByte(frame.stickY());
        out.writeLong(frame.state());
    }

    static Frame readFrame(DataInputStream in) throws IOException {
        int number = in.readInt();
        int buttons = in.readInt() & BUTTON_MASK;
        int sx = in.readByte();
        int sy = in.readByte();
        long state = in.readLong();
        return new Frame(number, buttons, sx, sy, state);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            socket.close();
        } catch (IOException ignored) { }
    }
}
