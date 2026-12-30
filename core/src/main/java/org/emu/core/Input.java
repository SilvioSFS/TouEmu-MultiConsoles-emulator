// SPDX-License-Identifier: MIT
package org.emu.core;

public interface Input {
    enum Button {
        UP, DOWN, LEFT, RIGHT, A, B, L, R, START, SELECT, X, Y, Z, C_UP, C_DOWN, C_LEFT, C_RIGHT
    }

    void setPressed(Button button, boolean pressed);

    boolean isPressed(Button button);
}
