// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.Input.Button;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Set;

final class TurboButtons {
    private static final long HALF_PERIOD_NANOS = 41_666_667L;
    private final EnumMap<ControlAction, Long> heldSince = new EnumMap<>(ControlAction.class);

    EnumSet<Button> buttons(Set<ControlAction> actions, long now) {
        EnumSet<Button> buttons = EnumSet.noneOf(Button.class);
        for (ControlAction action : actions) {
            if (action.button() != null) {
                buttons.add(action.button());
            }
        }
        pulse(ControlAction.TURBO_A, Button.A, actions, now, buttons);
        pulse(ControlAction.TURBO_B, Button.B, actions, now, buttons);
        return buttons;
    }

    private void pulse(ControlAction action, Button button, Set<ControlAction> actions, long now,
                       EnumSet<Button> buttons) {
        if (actions.contains(action)) {
            long start = heldSince.computeIfAbsent(action, key -> now);
            if ((now - start) / HALF_PERIOD_NANOS % 2 == 0) {
                buttons.add(button);
            }
        } else {
            heldSince.remove(action);
        }
    }
}
