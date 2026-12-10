package org.example.touemu.core;

public interface Input {
    enum Button {
        UP, DOWN, LEFT, RIGHT, A, B, L, R, START, SELECT
    }

    void setPressed(Button button, boolean pressed);

    boolean isPressed(Button button);
}
