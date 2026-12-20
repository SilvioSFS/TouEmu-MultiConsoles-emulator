package org.example.touemu.android;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.Input.Button;

/**
 * Normalizes Android MotionEvent axes, analog triggers (resting at 0 or -1) and D-pad hat values
 * for Xbox, PlayStation, Switch Pro, 8BitDo, GameSir Nova Lite and generic Bluetooth controllers.
 */
final class AndroidGamepadMapper {
    static final float TRIGGER_THRESHOLD = 0.35f;
    static final float AXIS_THRESHOLD = 0.50f;
    static final double LEFT_STICK_DEADZONE = 0.20;

    record MotionResult(int buttonMask, Preview.Point stick) {}

    private AndroidGamepadMapper() {}

    /**
     * Converts a raw trigger axis reading into [0, 1], handling controllers whose triggers rest
     * at -1 (range [-1, 1]) as well as standard [0, 1] triggers.
     */
    static float normalizeTrigger(float value, float min, float max) {
        if (max > min && min <= -0.9f) {
            return clamp01((value - min) / (max - min));
        }
        return clamp01(value);
    }

    static MotionResult mapMotion(ConsoleType type, float hatX, float hatY,
                                  float leftX, float leftY,
                                  float rightX, float rightY,
                                  float leftTrigger, float rightTrigger) {
        int mask = direction(hatX, Button.LEFT, Button.RIGHT)
                | direction(hatY, Button.UP, Button.DOWN);
        if (leftTrigger >= TRIGGER_THRESHOLD) {
            mask |= bit(type == ConsoleType.N64 ? Button.Z : Button.L);
        }
        if (rightTrigger >= TRIGGER_THRESHOLD) {
            mask |= bit(Button.R);
        }
        Preview.Point stick = Preview.Point.CENTER;
        if (type == ConsoleType.N64) {
            stick = Math.hypot(leftX, leftY) < LEFT_STICK_DEADZONE
                    ? Preview.Point.CENTER
                    : Preview.Point.stick(leftX, leftY);
            mask |= direction(rightX, Button.C_LEFT, Button.C_RIGHT)
                    | direction(rightY, Button.C_UP, Button.C_DOWN);
        } else {
            mask |= direction(leftX, Button.LEFT, Button.RIGHT)
                    | direction(leftY, Button.UP, Button.DOWN);
        }
        return new MotionResult(mask, stick);
    }

    static int direction(float value, Button negative, Button positive) {
        if (value < -AXIS_THRESHOLD) return bit(negative);
        if (value > AXIS_THRESHOLD) return bit(positive);
        return 0;
    }

    static int bit(Button button) {
        return 1 << button.ordinal();
    }

    private static float clamp01(float value) {
        return Math.max(0f, Math.min(1f, value));
    }
}
