package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.Input;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;
import java.util.Properties;

final class NetplayProtocol {
    private static final int MAGIC = 0x544F554E;
    private static final int REVISION = 2;
    private static final int HASH_BYTES = 32;
    private static final int BUTTON_MASK = (1 << Input.Button.values().length) - 1;
    static final int MAX_DELAY = 12;
    static final int CHECK_INTERVAL = 60;

    record Game(ConsoleType type, byte[] firstHash, byte[] secondHash, long calendar, long initialState) { }

    record Hello(boolean host, int requestedDelay, String version, String platform, Game game) { }

    record Frame(int number, int buttons, int stickX, int stickY, long state) { }

    static Hello localHello(boolean host, int delay, Game game) throws IOException {
        Properties properties = new Properties();
        try (var stream = NetplayProtocol.class.getResourceAsStream("/touemu-version.properties")) {
            if (stream == null) {
                throw new IOException("A versão do TouEmu está ausente. Abra o JAR empacotado para usar o netplay.");
            }
            properties.load(stream);
        }
        String version = properties.getProperty("version");
        if (version == null || version.isBlank() || version.contains("${")) {
            throw new IOException("Não foi possível identificar a versão do TouEmu.");
        }
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        if (os.startsWith("windows")) {
            os = "windows";
        }
        String platform = os + "/" + System.getProperty("os.arch") + "/" + ByteOrder.nativeOrder();
        return new Hello(host, delay, version, platform, game);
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
        if (delay > MAX_DELAY) {
            throw new IOException("A sala anunciou um atraso de entrada inválido.");
        }
        String version = in.readUTF();
        String platform = in.readUTF();
        ConsoleType type;
        try {
            type = ConsoleType.valueOf(in.readUTF());
        } catch (IllegalArgumentException e) {
            throw new IOException("O outro lado anunciou um console desconhecido.", e);
        }
        byte[] first = new byte[HASH_BYTES];
        in.readFully(first);
        byte[] second = new byte[type == ConsoleType.NES ? 0 : HASH_BYTES];
        in.readFully(second);
        return new Hello(host, delay, version, platform, new Game(type, first, second, in.readLong(), in.readLong()));
    }

    static int negotiate(Hello local, Hello remote) throws IOException {
        if (local.host() == remote.host()) {
            throw new IOException("A sala exige um anfitrião e um convidado.");
        }
        if (!local.version().equals(remote.version())) {
            throw new IOException("As versões do TouEmu são diferentes. Abra a mesma versão nos dois lados.");
        }
        if (!local.platform().equals(remote.platform())) {
            throw new IOException("O netplay experimental exige o mesmo sistema e arquitetura nos dois lados.");
        }
        Game a = local.game();
        Game b = remote.game();
        if (a.type() != b.type() || !Arrays.equals(a.firstHash(), b.firstHash())
                || !Arrays.equals(a.secondHash(), b.secondHash())) {
            throw new IOException("As ROMs são diferentes. Abra os mesmos cartuchos na mesma ordem nos dois lados.");
        }
        if (a.calendar() != b.calendar()) {
            throw new IOException("O calendário nativo do GBA divergiu. Use o mesmo fuso horário nos dois computadores.");
        }
        if (a.initialState() != b.initialState()) {
            throw new IOException("Os núcleos produziram estados iniciais diferentes. A partida foi recusada.");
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

    static Frame readFrame(DataInputStream in, int expectedNumber) throws IOException {
        int number = in.readInt();
        int buttons = in.readInt();
        int stickX = in.readByte();
        int stickY = in.readByte();
        long state = in.readLong();
        if (number != expectedNumber || (buttons & ~BUTTON_MASK) != 0
                || stickX < -80 || stickX > 80 || stickY < -80 || stickY > 80
                || (number % CHECK_INTERVAL != 0 && state != 0)) {
            throw new IOException("A sala recebeu uma entrada fora da sequência ou inválida.");
        }
        return new Frame(number, buttons, stickX, stickY, state);
    }

    private NetplayProtocol() { }
}
