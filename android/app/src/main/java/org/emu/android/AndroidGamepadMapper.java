// SPDX-License-Identifier: MIT
package org.emu.android;

import org.emu.core.ConsoleType;
import org.emu.core.Input.Button;

/**
 * Normalizes Android MotionEvent axes, analog triggers (resting at 0 or -1), D-pad hat values,
 * configurable dead zones per stick, and per-model face-button layouts (Xbox, PlayStation,
 * Switch Pro, 8BitDo, GameSir Nova Lite 4 modes and generic Bluetooth controllers).
 */
final class AndroidGamepadMapper {
    static final float TRIGGER_THRESHOLD = 0.35f;
    static final float AXIS_THRESHOLD = 0.50f;
    static final double LEFT_STICK_DEADZONE = 0.20;
    static final double RIGHT_STICK_DEADZONE = 0.20;

    record MotionResult(int buttonMask, Preview.Point stick, Preview.Point rightStick,
                        float leftTrigger, float rightTrigger) {
        MotionResult(int buttonMask, Preview.Point stick) {
            this(buttonMask, stick, Preview.Point.CENTER, 0f, 0f);
        }
    }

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
        return mapMotion(type, hatX, hatY, leftX, leftY, rightX, rightY, leftTrigger, rightTrigger,
                LEFT_STICK_DEADZONE, RIGHT_STICK_DEADZONE, TRIGGER_THRESHOLD);
    }

    static MotionResult mapMotion(ConsoleType type, float hatX, float hatY,
                                  float leftX, float leftY,
                                  float rightX, float rightY,
                                  float leftTrigger, float rightTrigger,
                                  double deadZoneLeft, double deadZoneRight, float triggerThreshold) {
        int mask = direction(hatX, Button.LEFT, Button.RIGHT, AXIS_THRESHOLD)
                | direction(hatY, Button.UP, Button.DOWN, AXIS_THRESHOLD);
        float trig = Math.max(0.05f, Math.min(0.95f, triggerThreshold));
        float lt = clamp01(leftTrigger);
        float rt = clamp01(rightTrigger);
        if (lt >= trig) {
            mask |= bit(type == ConsoleType.N64 ? Button.Z : Button.L);
        }
        if (rt >= trig) {
            mask |= bit(Button.R);
        }
        double dzLeft = Math.max(0.0, Math.min(0.80, deadZoneLeft));
        double dzRight = Math.max(0.0, Math.min(0.80, deadZoneRight));
        float digitalLeftThreshold = (float) Math.max(AXIS_THRESHOLD, dzLeft + 0.15);
        float digitalRightThreshold = (float) Math.max(AXIS_THRESHOLD, dzRight + 0.15);
        Preview.Point stick = Preview.Point.CENTER;
        Preview.Point rightStick = Preview.Point.CENTER;
        if (type == ConsoleType.N64) {
            stick = Math.hypot(leftX, leftY) < dzLeft
                    ? Preview.Point.CENTER
                    : Preview.Point.stick(leftX, leftY);
            mask |= direction(rightX, Button.C_LEFT, Button.C_RIGHT, digitalRightThreshold)
                    | direction(rightY, Button.C_UP, Button.C_DOWN, digitalRightThreshold);
        } else if (type == ConsoleType.GAMECUBE || type == ConsoleType.N3DS) {
            stick = Math.hypot(leftX, leftY) < dzLeft
                    ? Preview.Point.CENTER
                    : Preview.Point.stick(leftX, leftY);
            rightStick = Math.hypot(rightX, rightY) < dzRight
                    ? Preview.Point.CENTER
                    : Preview.Point.stick(rightX, rightY);
        } else {
            if (Math.hypot(leftX, leftY) >= dzLeft) {
                mask |= direction(leftX, Button.LEFT, Button.RIGHT, digitalLeftThreshold)
                        | direction(leftY, Button.UP, Button.DOWN, digitalLeftThreshold);
            }
        }
        return new MotionResult(mask, stick, rightStick, lt, rt);
    }

    static int direction(float value, Button negative, Button positive) {
        return direction(value, negative, positive, AXIS_THRESHOLD);
    }

    static int direction(float value, Button negative, Button positive, float threshold) {
        if (value < -threshold) return bit(negative);
        if (value > threshold) return bit(positive);
        return 0;
    }

    static int bit(Button button) {
        return 1 << button.ordinal();
    }

    private static float clamp01(float value) {
        return Math.max(0f, Math.min(1f, value));
    }
}
