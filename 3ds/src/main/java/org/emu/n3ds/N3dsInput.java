// SPDX-License-Identifier: MIT
package org.emu.n3ds;

import org.emu.core.Input;

/**
 * Clean-room Nintendo 3DS HID + IR:USER input state (digital buttons, Circle Pad, New 3DS
 * C-stick + ZL/ZR, bottom 320×240 touchscreen, and optional accelerometer/gyroscope) per
 * public 3dbrew HID Shared Memory specifications.
 */
public final class N3dsInput {
    public static final int CIRCLE_MAX = 156;
    public static final int CSTICK_MAX = 127;

    private int circleX;
    private int circleY;
    private int cStickX;
    private int cStickY;
    private boolean zlPressed;
    private boolean zrPressed;

    private int touchX;
    private int touchY;
    private boolean touching;

    private boolean accelEnabled;
    private int accelX = 0;
    private int accelY = -512; // Neutral 1g downward gravity in 3DS accelerometer units
    private int accelZ = 0;

    private boolean gyroEnabled;
    private int gyroX;
    private int gyroY;
    private int gyroZ;

    private int entryIndex;
    private int lastWrittenIndex;
    private int prevPad;
    private int prevCircleX;
    private int prevCircleY;
    private int prevTouchX;
    private int prevTouchY;
    private boolean prevTouching;
    private long index0Tick;
    private long prevIndex0Tick;
    private boolean hasWrittenOnce;
    private long hidWriteCount;
    private int lastWrittenPadWord;

    public void reset() {
        circleX = circleY = 0;
        cStickX = cStickY = 0;
        zlPressed = zrPressed = false;
        touchX = touchY = 0;
        touching = false;
        accelEnabled = false;
        accelX = 0;
        accelY = -512;
        accelZ = 0;
        gyroEnabled = false;
        gyroX = gyroY = gyroZ = 0;
        entryIndex = 0;
        lastWrittenIndex = 0;
        prevPad = 0;
        prevCircleX = prevCircleY = 0;
        prevTouchX = prevTouchY = 0;
        prevTouching = false;
        index0Tick = 0;
        prevIndex0Tick = 0;
        hasWrittenOnce = false;
        hidWriteCount = 0;
        lastWrittenPadWord = 0;
    }

    public long hidWriteCount() { return hidWriteCount; }
    public int lastWrittenPadWord() { return lastWrittenPadWord; }
    public int lastWrittenIndex() { return lastWrittenIndex; }

    /** Returns true if any pad, Circle Pad, C-stick, or touchscreen input changed since the last HID write. */
    public boolean hasInputStateChanged(Input digital) {
        if (!hasWrittenOnce) return true;
        int pad = digital != null ? buildHidPadWord(digital) : 0;
        if (pad != lastWrittenPadWord) return true;
        if (circleX != prevCircleX || circleY != prevCircleY) return true;
        if (touching != prevTouching) return true;
        return touching && (touchX != prevTouchX || touchY != prevTouchY);
    }

    public String describeAnalogs() {
        return String.format(java.util.Locale.ROOT,
                "Circle=(%d,%d) CStick=(%d,%d) Touch=%s",
                circleX, circleY, cStickX, cStickY,
                touching ? ("(" + touchX + "," + touchY + ")") : "não");
    }

    public static String decodeHidPadWord(int pad) {
        StringBuilder sb = new StringBuilder();
        if ((pad & (1 << 0)) != 0) sb.append("A ");
        if ((pad & (1 << 1)) != 0) sb.append("B ");
        if ((pad & (1 << 2)) != 0) sb.append("SELECT ");
        if ((pad & (1 << 3)) != 0) sb.append("START ");
        if ((pad & (1 << 4)) != 0) sb.append("RIGHT ");
        if ((pad & (1 << 5)) != 0) sb.append("LEFT ");
        if ((pad & (1 << 6)) != 0) sb.append("UP ");
        if ((pad & (1 << 7)) != 0) sb.append("DOWN ");
        if ((pad & (1 << 8)) != 0) sb.append("R ");
        if ((pad & (1 << 9)) != 0) sb.append("L ");
        if ((pad & (1 << 10)) != 0) sb.append("X ");
        if ((pad & (1 << 11)) != 0) sb.append("Y ");
        if ((pad & (1 << 14)) != 0) sb.append("ZL ");
        if ((pad & (1 << 15)) != 0) sb.append("ZR ");
        if ((pad & (1 << 20)) != 0) sb.append("TOUCH ");
        if ((pad & (1 << 28)) != 0) sb.append("CPAD_R ");
        if ((pad & (1 << 29)) != 0) sb.append("CPAD_L ");
        if ((pad & (1 << 30)) != 0) sb.append("CPAD_U ");
        if ((pad & (1 << 31)) != 0) sb.append("CPAD_D ");
        String btns = sb.length() == 0 ? "(nenhum)" : sb.toString().trim();
        return String.format(java.util.Locale.ROOT, "botões=[%s] [pad=0x%08X]", btns, pad);
    }

    public void setCirclePad(int x, int y) {
        this.circleX = clamp(x, -CIRCLE_MAX, CIRCLE_MAX);
        this.circleY = clamp(y, -CIRCLE_MAX, CIRCLE_MAX);
    }

    /** Normalized [-1.0, +1.0] convenience setter for gamepads (Y positive = up). */
    public void setCirclePadNormalized(float x, float y) {
        setCirclePad(Math.round(x * CIRCLE_MAX), Math.round(y * CIRCLE_MAX));
    }

    public void setCStick(int x, int y) {
        this.cStickX = clamp(x, -CSTICK_MAX, CSTICK_MAX);
        this.cStickY = clamp(y, -CSTICK_MAX, CSTICK_MAX);
    }

    public void setCStickNormalized(float x, float y) {
        setCStick(Math.round(x * CSTICK_MAX), Math.round(y * CSTICK_MAX));
    }

    public void setZl(boolean pressed) { this.zlPressed = pressed; }
    public void setZr(boolean pressed) { this.zrPressed = pressed; }

    public void setTouch(int x, int y, boolean pressed) {
        this.touching = pressed;
        if (pressed) {
            this.touchX = clamp(x, 0, 319);
            this.touchY = clamp(y, 0, 239);
        }
    }

    public void setAccelerometerEnabled(boolean enabled) { this.accelEnabled = enabled; }
    public void setAccelerometer(int x, int y, int z) {
        this.accelX = clamp(x, -2048, 2047);
        this.accelY = clamp(y, -2048, 2047);
        this.accelZ = clamp(z, -2048, 2047);
    }

    public void setGyroscopeEnabled(boolean enabled) { this.gyroEnabled = enabled; }
    public void setGyroscope(int x, int y, int z) {
        this.gyroX = clamp(x, -32768, 32767);
        this.gyroY = clamp(y, -32768, 32767);
        this.gyroZ = clamp(z, -32768, 32767);
    }

    public int circleX() { return circleX; }
    public int circleY() { return circleY; }
    public int cStickX() { return cStickX; }
    public int cStickY() { return cStickY; }
    public boolean zlPressed() { return zlPressed; }
    public boolean zrPressed() { return zrPressed; }
    public int touchX() { return touchX; }
    public int touchY() { return touchY; }
    public boolean isTouching() { return touching; }
    public boolean isAccelerometerEnabled() { return accelEnabled; }
    public boolean isGyroscopeEnabled() { return gyroEnabled; }

    /** Computes the 3DS HID pad bitmask from digital buttons + Circle Pad directions. */
    public int buildHidPadWord(Input digital) {
        int mask = 0;
        if (digital.isPressed(Input.Button.A)) mask |= 1 << 0;
        if (digital.isPressed(Input.Button.B)) mask |= 1 << 1;
        if (digital.isPressed(Input.Button.SELECT)) mask |= 1 << 2;
        if (digital.isPressed(Input.Button.START)) mask |= 1 << 3;
        if (digital.isPressed(Input.Button.RIGHT)) mask |= 1 << 4;
        if (digital.isPressed(Input.Button.LEFT)) mask |= 1 << 5;
        if (digital.isPressed(Input.Button.UP)) mask |= 1 << 6;
        if (digital.isPressed(Input.Button.DOWN)) mask |= 1 << 7;
        if (digital.isPressed(Input.Button.R)) mask |= 1 << 8;
        if (digital.isPressed(Input.Button.L)) mask |= 1 << 9;
        if (digital.isPressed(Input.Button.X)) mask |= 1 << 10;
        if (digital.isPressed(Input.Button.Y)) mask |= 1 << 11;
        if (zlPressed || digital.isPressed(Input.Button.Z)) mask |= 1 << 14;
        if (zrPressed) mask |= 1 << 15;
        if (touching) mask |= 1 << 20;
        // C-stick digital directions (bits 24..27) + Circle Pad digital directions (bits 28..31)
        int effCx = cStickX != 0 ? cStickX
                : ((digital.isPressed(Input.Button.C_RIGHT) ? CSTICK_MAX : 0)
                - (digital.isPressed(Input.Button.C_LEFT) ? CSTICK_MAX : 0));
        int effCy = cStickY != 0 ? cStickY
                : ((digital.isPressed(Input.Button.C_UP) ? CSTICK_MAX : 0)
                - (digital.isPressed(Input.Button.C_DOWN) ? CSTICK_MAX : 0));
        if (effCx > 40) mask |= 1 << 24;
        if (effCx < -40) mask |= 1 << 25;
        if (effCy > 40) mask |= 1 << 26;
        if (effCy < -40) mask |= 1 << 27;
        if (circleX > 40) mask |= 1 << 28;
        if (circleX < -40) mask |= 1 << 29;
        if (circleY > 40) mask |= 1 << 30;
        if (circleY < -40) mask |= 1 << 31;
        return mask;
    }

    /** Writes current Pad, Circle Pad, Touch, Accelerometer and Gyroscope entries into default HID Shared Memory. */
    public void writeToHidSharedMem(N3dsMemory mem, long tick, Input digital) {
        writeToHidSharedMem(mem, N3dsMemory.HID_SHARED_MEM, tick, digital);
    }

    /**
     * Writes current Pad, Circle Pad, Touch, Accelerometer and Gyroscope entries into HID Shared Memory
     * at {@code base} per 3dbrew HID Shared Memory layout: entry payloads are written before publishing the
     * updated ring index (+0x10/+0xB8/+0x118/+0x168) and index-0 tick timestamps (+0x00/+0x08).
     */
    public void writeToHidSharedMem(N3dsMemory mem, int base, long tick, Input digital) {
        int pad = digital != null ? buildHidPadWord(digital) : 0;
        int padPressed = (pad ^ prevPad) & pad;
        int padReleased = (pad ^ prevPad) & prevPad;
        int idx = entryIndex & 7;
        entryIndex = (entryIndex + 1) & 7;

        if (idx == 0) {
            prevIndex0Tick = hasWrittenOnce ? index0Tick : 0L;
            index0Tick = tick;
        }

        // 1) Write entry payloads BEFORE publishing the new ring index (atomic reader consistency)
        int padEntry = base + 0x28 + idx * 0x10;
        mem.write32(padEntry + 0x00, pad);
        mem.write32(padEntry + 0x04, padPressed);
        mem.write32(padEntry + 0x08, padReleased);
        mem.write16(padEntry + 0x0C, circleX);
        mem.write16(padEntry + 0x0E, circleY);
        mem.write32(base + 0x1C, pad);
        mem.write16(base + 0x20, circleX);
        mem.write16(base + 0x22, circleY);

        int touchEntry = base + 0xC8 + idx * 0x08;
        mem.write16(touchEntry + 0x00, touching ? touchX : 0);
        mem.write16(touchEntry + 0x02, touching ? touchY : 0);
        mem.write32(touchEntry + 0x04, touching ? 1 : 0);

        int accEntry = base + 0x128 + idx * 0x06;
        mem.write16(accEntry + 0x00, accelEnabled ? accelX : 0);
        mem.write16(accEntry + 0x02, accelEnabled ? accelY : 0);
        mem.write16(accEntry + 0x04, accelEnabled ? accelZ : 0);

        int gyroEntry = base + 0x178 + idx * 0x06;
        mem.write16(gyroEntry + 0x00, gyroEnabled ? gyroX : 0);
        mem.write16(gyroEntry + 0x02, gyroEnabled ? gyroY : 0);
        mem.write16(gyroEntry + 0x04, gyroEnabled ? gyroZ : 0);

        // 2) Publish consistent tick-count (updated on index 0 per 3dbrew) and last-updated ring index (0..7)
        mem.write64(base + 0x00, index0Tick);
        mem.write64(base + 0x08, prevIndex0Tick);
        mem.write32(base + 0x10, idx);
        mem.write32(base + 0x14, 0);

        mem.write64(base + 0xA8, index0Tick);
        mem.write64(base + 0xB0, prevIndex0Tick);
        mem.write32(base + 0xB8, idx);

        mem.write64(base + 0x108, index0Tick);
        mem.write64(base + 0x110, prevIndex0Tick);
        mem.write32(base + 0x118, idx);

        mem.write64(base + 0x158, index0Tick);
        mem.write64(base + 0x160, prevIndex0Tick);
        mem.write32(base + 0x168, idx);

        prevPad = pad;
        prevCircleX = circleX;
        prevCircleY = circleY;
        prevTouchX = touchX;
        prevTouchY = touchY;
        prevTouching = touching;
        lastWrittenPadWord = pad;
        lastWrittenIndex = idx;
        hasWrittenOnce = true;
        hidWriteCount++;
    }

    private static int clamp(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }
}
