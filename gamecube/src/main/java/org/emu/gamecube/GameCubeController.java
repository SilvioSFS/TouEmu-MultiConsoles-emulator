// SPDX-License-Identifier: MIT
package org.emu.gamecube;

import org.emu.core.Input;

import java.util.EnumSet;

/**
 * Clean-room Nintendo GameCube controller port (Ports 1..4) implementing standard Joybus
 * button/stick/C-stick/analog-trigger/rumble state per public YAGCD SI specifications.
 */
public final class GameCubeController implements Input {
    public static final int STANDARD_CONTROLLER_ID = 0x0900_0000;
    public static final int CENTER = 128;

    private final EnumSet<Button> pressed = EnumSet.noneOf(Button.class);
    private boolean connected;
    private int stickX = CENTER;
    private int stickY = CENTER;
    private int cStickX = CENTER;
    private int cStickY = CENTER;
    private int triggerL;
    private int triggerR;
    private boolean rumble;

    public GameCubeController(boolean connected) {
        this.connected = connected;
    }

    public void reset() {
        pressed.clear();
        stickX = stickY = CENTER;
        cStickX = cStickY = CENTER;
        triggerL = triggerR = 0;
        rumble = false;
    }

    public boolean isConnected() { return connected; }
    public void setConnected(boolean connected) { this.connected = connected; }
    public boolean isRumbleActive() { return rumble; }
    public void setRumble(boolean rumble) { this.rumble = rumble; }

    @Override
    public void setPressed(Button button, boolean down) {
        if (button == null) return;
        if (down) pressed.add(button);
        else pressed.remove(button);
    }

    @Override
    public boolean isPressed(Button button) {
        return button != null && pressed.contains(button);
    }

    public void setMainStick(int x, int y) {
        this.stickX = clamp255(x);
        this.stickY = clamp255(y);
    }

    /** Normalized [-1.0, +1.0] (X right +, Y up +). */
    public void setMainStickNormalized(float x, float y) {
        setMainStick(CENTER + Math.round(x * 127.0f), CENTER + Math.round(y * 127.0f));
    }

    public void setCStick(int x, int y) {
        this.cStickX = clamp255(x);
        this.cStickY = clamp255(y);
    }

    public void setCStickNormalized(float x, float y) {
        setCStick(CENTER + Math.round(x * 127.0f), CENTER + Math.round(y * 127.0f));
    }

    public void setTriggers(int left, int right) {
        this.triggerL = clamp255(left);
        this.triggerR = clamp255(right);
    }

    public void setTriggersNormalized(float left, float right) {
        setTriggers(Math.round(Math.max(0.0f, Math.min(1.0f, left)) * 255.0f),
                Math.round(Math.max(0.0f, Math.min(1.0f, right)) * 255.0f));
    }

    public int stickX() { return stickX; }
    public int stickY() { return stickY; }
    public int cStickX() { return cStickX; }
    public int cStickY() { return cStickY; }
    public int triggerL() { return triggerL; }
    public int triggerR() { return triggerR; }

    public String describeLogicalButtons() {
        if (pressed.isEmpty()) return "(nenhum)";
        StringBuilder sb = new StringBuilder();
        for (Button b : pressed) {
            if (!sb.isEmpty()) sb.append(", ");
            sb.append(b.name());
        }
        return sb.toString();
    }

    public String describeAnalogs() {
        return String.format(java.util.Locale.ROOT,
                "Stick=(%d,%d) C=(%d,%d) L=%d R=%d%s",
                stickX, stickY, cStickX, cStickY, triggerL, triggerR,
                rumble ? " [RUMBLE]" : "");
    }

    /**
     * Encodes the 32-bit SI INBUFH word (high 32 bits of 64-bit Joybus poll response):
     *   Byte 0: 0, 0, 0, Start, Y, X, B, A
     *   Byte 1: 1, L, R, Z, D-Up, D-Down, D-Right, D-Left
     *   Byte 2: Main Stick X (0..255)
     *   Byte 3: Main Stick Y (0..255)
     */
    public int pollWordHigh() {
        int b0 = 0;
        if (isPressed(Button.A)) b0 |= 0x01;
        if (isPressed(Button.B)) b0 |= 0x02;
        if (isPressed(Button.X)) b0 |= 0x04;
        if (isPressed(Button.Y)) b0 |= 0x08;
        if (isPressed(Button.START)) b0 |= 0x10;

        int b1 = 0x80; // Bit 7 always 1 on standard GC controller
        if (isPressed(Button.LEFT)) b1 |= 0x01;
        if (isPressed(Button.RIGHT)) b1 |= 0x02;
        if (isPressed(Button.DOWN)) b1 |= 0x04;
        if (isPressed(Button.UP)) b1 |= 0x08;
        if (isPressed(Button.Z)) b1 |= 0x10;
        if (isPressed(Button.R) || triggerR >= 220) b1 |= 0x20;
        if (isPressed(Button.L) || triggerL >= 220) b1 |= 0x40;

        int effX = stickX;
        int effY = stickY;
        return (b0 << 24) | (b1 << 16) | (effX << 8) | effY;
    }

    /**
     * Encodes the 32-bit SI INBUFL word (low 32 bits of 64-bit Joybus poll response):
     *   Byte 4: C-Stick X (0..255)
     *   Byte 5: C-Stick Y (0..255)
     *   Byte 6: Analog Trigger L (0..255)
     *   Byte 7: Analog Trigger R (0..255)
     */
    public int pollWordLow() {
        int effCx = cStickX;
        int effCy = cStickY;
        if (effCx == CENTER && effCy == CENTER) {
            if (isPressed(Button.C_RIGHT)) effCx = 255;
            else if (isPressed(Button.C_LEFT)) effCx = 0;
            if (isPressed(Button.C_UP)) effCy = 255;
            else if (isPressed(Button.C_DOWN)) effCy = 0;
        }
        int effL = triggerL > 0 ? triggerL : (isPressed(Button.L) ? 255 : 0);
        int effR = triggerR > 0 ? triggerR : (isPressed(Button.R) ? 255 : 0);
        return (effCx << 24) | (effCy << 16) | (effL << 8) | effR;
    }

    private static int clamp255(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}
