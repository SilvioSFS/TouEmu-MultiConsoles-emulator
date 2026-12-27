package org.example.touemu.n3ds;

import org.example.touemu.core.Input;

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
    private int prevPad;
    private long prevTick;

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
        prevPad = 0;
        prevTick = 0;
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

    /** Writes current Pad, Circle Pad, Touch, Accelerometer and Gyroscope entries into HID Shared Memory. */
    public void writeToHidSharedMem(N3dsMemory mem, long tick, Input digital) {
        int base = N3dsMemory.HID_SHARED_MEM;
        int pad = buildHidPadWord(digital);
        int padPressed = (pad ^ prevPad) & pad;
        int padReleased = (pad ^ prevPad) & prevPad;
        int idx = entryIndex & 7;
        entryIndex = (entryIndex + 1) & 7;

        // Pad + Circle Pad section (0x00..0xA7, entries at +0x28 stride 0x10 per 3dbrew)
        mem.write64(base + 0x00, tick);
        mem.write64(base + 0x08, prevTick);
        mem.write32(base + 0x10, idx);
        mem.write32(base + 0x14, 0);
        mem.write32(base + 0x1C, pad);
        mem.write16(base + 0x20, circleX);
        mem.write16(base + 0x22, circleY);
        int padEntry = base + 0x28 + idx * 0x10;
        mem.write32(padEntry + 0x00, pad);
        mem.write32(padEntry + 0x04, padPressed);
        mem.write32(padEntry + 0x08, padReleased);
        mem.write16(padEntry + 0x0C, circleX);
        mem.write16(padEntry + 0x0E, circleY);

        // Touchscreen section (0xA8..0x107, entries at +0xC8 stride 0x08)
        mem.write64(base + 0xA8, tick);
        mem.write64(base + 0xB0, prevTick);
        mem.write32(base + 0xB8, idx);
        int touchEntry = base + 0xC8 + idx * 0x08;
        mem.write16(touchEntry + 0x00, touching ? touchX : 0);
        mem.write16(touchEntry + 0x02, touching ? touchY : 0);
        mem.write32(touchEntry + 0x04, touching ? 1 : 0);

        // Accelerometer section (0x108..0x157, entries at +0x128 stride 0x06)
        mem.write64(base + 0x108, tick);
        mem.write64(base + 0x110, prevTick);
        mem.write32(base + 0x118, idx);
        int accEntry = base + 0x128 + idx * 0x06;
        mem.write16(accEntry + 0x00, accelEnabled ? accelX : 0);
        mem.write16(accEntry + 0x02, accelEnabled ? accelY : 0);
        mem.write16(accEntry + 0x04, accelEnabled ? accelZ : 0);

        // Gyroscope section (0x158..0x1FF, entries at +0x178 stride 0x06)
        mem.write64(base + 0x158, tick);
        mem.write64(base + 0x160, prevTick);
        mem.write32(base + 0x168, idx);
        int gyroEntry = base + 0x178 + idx * 0x06;
        mem.write16(gyroEntry + 0x00, gyroEnabled ? gyroX : 0);
        mem.write16(gyroEntry + 0x02, gyroEnabled ? gyroY : 0);
        mem.write16(gyroEntry + 0x04, gyroEnabled ? gyroZ : 0);

        prevPad = pad;
        prevTick = tick;
    }

    private static int clamp(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }
}
