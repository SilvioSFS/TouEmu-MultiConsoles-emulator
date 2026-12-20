package org.example.touemu.n64;

import org.example.touemu.core.Input;
import org.example.touemu.core.InputState;
import org.example.touemu.core.StateCodec;

import java.util.Arrays;

/** A controller port and its locally selected Joybus accessory. */
public final class N64Controller implements Input {
    public enum Accessory { NONE, CONTROLLER_PAK, RUMBLE_PAK }

    static final int PAK_SIZE = 32 * 1024;
    private static final Button[] BUTTONS = {Button.A, Button.B, Button.Z, Button.START,
            Button.UP, Button.DOWN, Button.LEFT, Button.RIGHT, null, null, Button.L, Button.R,
            Button.C_UP, Button.C_DOWN, Button.C_LEFT, Button.C_RIGHT};
    private final InputState buttons = new InputState();
    private final byte[] pak = new byte[PAK_SIZE];
    private volatile Accessory accessory = Accessory.NONE;
    private volatile boolean connected;
    private volatile boolean rumbling;
    private volatile int stick;

    @Override public void setPressed(Button button, boolean pressed) { buttons.setPressed(button, pressed); }
    @Override public boolean isPressed(Button button) { return buttons.isPressed(button); }

    public void setStick(int x, int y) {
        stick = (Math.max(-80, Math.min(80, x)) << 8) | (Math.max(-80, Math.min(80, y)) & 255);
    }

    public void setConnected(boolean connected) {
        this.connected = connected;
        if (!connected) rumbling = false;
    }

    public boolean connected() { return connected; }
    public boolean rumbling() { return rumbling; }
    public Accessory accessory() { return accessory; }
    public int stickX() { return (byte) (stick >>> 8); }
    public int stickY() { return (byte) stick; }

    public void setAccessory(Accessory accessory) {
        this.accessory = java.util.Objects.requireNonNull(accessory);
        rumbling = false;
    }

    void stopRumble() { rumbling = false; }

    void copyPak(byte[] destination, int offset) {
        System.arraycopy(pak, 0, destination, offset, pak.length);
    }

    void restorePak(byte[] source, int offset) {
        System.arraycopy(source, offset, pak, 0, pak.length);
    }

    boolean execute(byte[] ram, int command, int tx, int reply, int rx) {
        if (!connected) return false;
        return switch (ram[command] & 255) {
            case 0, 255 -> {
                if (tx != 1 || rx != 3) yield false;
                ram[reply] = 5;
                ram[reply + 1] = 0;
                ram[reply + 2] = (byte) (accessory == Accessory.NONE ? 2 : 1);
                yield true;
            }
            case 1 -> {
                if (tx != 1 || rx != 4) yield false;
                int pressed = 0;
                for (int bit = 0; bit < BUTTONS.length; bit++) {
                    if (BUTTONS[bit] != null && isPressed(BUTTONS[bit])) pressed |= 0x8000 >>> bit;
                }
                ram[reply] = (byte) (pressed >>> 8);
                ram[reply + 1] = (byte) pressed;
                int position = stick;
                ram[reply + 2] = (byte) (position >> 8);
                ram[reply + 3] = (byte) position;
                yield true;
            }
            case 2 -> tx == 3 && rx == 33 && readPak(ram, command, reply);
            case 3 -> tx == 35 && rx == 1 && writePak(ram, command, reply);
            default -> false;
        };
    }

    private boolean readPak(byte[] ram, int command, int reply) {
        int address = address(ram, command);
        if (address < 0 || accessory == Accessory.NONE) return false;
        if (accessory == Accessory.CONTROLLER_PAK && address < pak.length) {
            System.arraycopy(pak, address, ram, reply, 32);
        } else {
            byte fill = (byte) (accessory == Accessory.RUMBLE_PAK && address >= 0x8000 && address < 0x9000 ? 0x80 : 0);
            Arrays.fill(ram, reply, reply + 32, fill);
        }
        ram[reply + 32] = crc(ram, reply);
        return true;
    }

    private boolean writePak(byte[] ram, int command, int reply) {
        int address = address(ram, command);
        if (address < 0 || accessory == Accessory.NONE) return false;
        int payload = command + 3;
        if (accessory == Accessory.CONTROLLER_PAK && address < pak.length) {
            System.arraycopy(ram, payload, pak, address, 32);
        } else if (accessory == Accessory.RUMBLE_PAK && address == 0xc000) {
            rumbling = ram[payload] != 0;
        }
        ram[reply] = crc(ram, payload);
        return true;
    }

    private static int address(byte[] ram, int command) {
        int encoded = ((ram[command + 1] & 255) << 8) | (ram[command + 2] & 255);
        int address = encoded & 0xffe0;
        int remainder = 0;
        for (int bit = 15; bit >= 0; bit--) {
            int feedback = (remainder & 16) == 0 ? 0 : 0x15;
            remainder = ((remainder << 1) & 31) ^ feedback ^ ((address >>> bit) & 1);
        }
        return (encoded & 31) == remainder ? address : -1;
    }

    private static byte crc(byte[] bytes, int start) {
        int value = 0;
        for (int i = start; i < start + 32; i++) {
            value ^= bytes[i] & 255;
            for (int bit = 0; bit < 8; bit++) {
                int feedback = (value & 128) == 0 ? 0 : 0x85;
                value = ((value << 1) & 255) ^ feedback;
            }
        }
        return (byte) value;
    }

    void saveState(StateCodec.Writer out) {
        out.writeSparseBytes(pak);
        out.writeBoolean(rumbling);
    }

    void loadState(StateCodec.Reader in) {
        in.readSparseBytes(pak);
        boolean savedRumble = in.readBoolean();
        rumbling = connected && accessory == Accessory.RUMBLE_PAK && savedRumble;
    }
}
