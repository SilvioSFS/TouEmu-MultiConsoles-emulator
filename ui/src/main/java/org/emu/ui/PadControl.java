// SPDX-License-Identifier: MIT
package org.emu.ui;

import java.util.Objects;

record PadControl(Kind kind, int index) {
    enum Kind {
        BUTTON, AXIS_POSITIVE, AXIS_NEGATIVE, HAT_UP, HAT_RIGHT, HAT_DOWN, HAT_LEFT
    }

    PadControl {
        Objects.requireNonNull(kind);
        if (index < 0) {
            throw new IllegalArgumentException("O índice do controle deve ser não negativo.");
        }
    }

    String label() {
        return switch (kind) {
            case BUTTON -> "Botão " + index;
            case AXIS_POSITIVE -> "Eixo " + index + " (+)";
            case AXIS_NEGATIVE -> "Eixo " + index + " (-)";
            case HAT_UP -> "Direcional " + index + " (cima)";
            case HAT_RIGHT -> "Direcional " + index + " (direita)";
            case HAT_DOWN -> "Direcional " + index + " (baixo)";
            case HAT_LEFT -> "Direcional " + index + " (esquerda)";
        };
    }
}
