// SPDX-License-Identifier: MIT
package org.emu.core;

import java.util.concurrent.atomic.AtomicInteger;

/** Button state written by the frontend and read by the console. */
public final class InputState implements Input {
    private final AtomicInteger pressedButtons = new AtomicInteger();

    @Override
    public void setPressed(Button button, boolean pressed) {
        int bit = 1 << button.ordinal();
        pressedButtons.getAndUpdate(mask -> pressed ? mask | bit : mask & ~bit);
    }

    @Override
    public boolean isPressed(Button button) {
        return (pressedButtons.get() & (1 << button.ordinal())) != 0;
    }
}
