// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.ConsoleType;

import java.awt.Dimension;
import java.awt.Rectangle;

/**
 * Optional control-hint text per console and remembered window-size clamping helpers
 * (Priority E — Visual & UX).
 */
final class ControlHints {
    static final int MIN_WINDOW_WIDTH = 380;
    static final int MIN_WINDOW_HEIGHT = 320;

    private ControlHints() { }

    static String forConsole(ConsoleType type, boolean linkedDs) {
        if (type == null) {
            return UiText.text("Dicas: Abrir ROM Ctrl+O · Tela cheia F11 · Configurar controles no menu Controles");
        }
        String raw = switch (type) {
            case NES -> "Controles NES: Setas = D-Pad · Z = A · X = B · Shift = Select · Enter = Start · Espaço = Pausar · F11 = Tela cheia";
            case GBC -> "Controles GB/GBC: Setas = D-Pad · Z = A · X = B · Shift = Select · Enter = Start · Espaço = Pausar · F11 = Tela cheia";
            case GBA -> "Controles GBA: Setas = D-Pad · Z = A · X = B · A/S = L/R · Enter = Start · Espaço = Pausar · F11 = Tela cheia";
            case NDS -> linkedDs
                    ? "Controles DS (2 instâncias): J1/J2 em Atribuir controles · Toque independente com o mouse nas duas telas inferiores · Ctrl+Shift+I = Inverter"
                    : "Controles DS: Setas = D-Pad · Z/X/C/V = A/B/X/Y · A/S = L/R · Mouse = Toque na tela inferior · Ctrl+Shift+I = Inverter telas";
            case N64 -> "Controles N64: Setas/Analógico = Stick · Z = A · X = B · C = Z-Trigger · Enter = Start · 4 portas em Multiplayer local";
            case GAMECUBE -> "Controles GameCube: Stick/Setas = Analógico · Z/X = A/B · C/V = X/Y · A/S = L/R · Enter = Start · 4 portas em Multiplayer local";
            case N3DS -> "Controles 3DS: Analógico/Setas = Circle Pad · Z/X/C/V = A/B/X/Y · A/S = L/R · Mouse = Tela inferior · F11 = Tela cheia";
        };
        return UiText.text(raw);
    }

    /** Clamps remembered window dimensions safely inside the current monitor work area. */
    static Dimension clampWindowSize(int savedWidth, int savedHeight, Rectangle workArea) {
        if (workArea == null || workArea.width <= 0 || workArea.height <= 0) {
            return new Dimension(Math.max(MIN_WINDOW_WIDTH, savedWidth), Math.max(MIN_WINDOW_HEIGHT, savedHeight));
        }
        int maxW = Math.max(MIN_WINDOW_WIDTH, workArea.width);
        int maxH = Math.max(MIN_WINDOW_HEIGHT, workArea.height);
        int w = Math.max(Math.min(MIN_WINDOW_WIDTH, maxW), Math.min(savedWidth, maxW));
        int h = Math.max(Math.min(MIN_WINDOW_HEIGHT, maxH), Math.min(savedHeight, maxH));
        return new Dimension(w, h);
    }
}
