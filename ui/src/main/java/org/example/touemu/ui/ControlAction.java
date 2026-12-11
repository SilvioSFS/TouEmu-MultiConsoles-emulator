package org.example.touemu.ui;

import org.example.touemu.core.Input.Button;

import java.util.EnumSet;
import java.util.Set;

enum ControlAction {
    UP("Cima", Button.UP), DOWN("Baixo", Button.DOWN), LEFT("Esquerda", Button.LEFT), RIGHT("Direita", Button.RIGHT),
    A("A", Button.A), B("B", Button.B), L("L", Button.L), R("R", Button.R),
    START("Start", Button.START), SELECT("Select", Button.SELECT),
    TURBO_A("Turbo A", null), TURBO_B("Turbo B", null),
    SAVE("Salvar estado", null), LOAD("Carregar estado", null), FAST("Avanço rápido", null),
    REWIND("Rebobinar", null), SCREENSHOT("Captura de tela", null), PAUSE("Pausar / retomar", null),
    MENU("Abrir / fechar menu", null), FULLSCREEN("Tela cheia", null);

    static final Set<ControlAction> SHORTCUTS = Set.copyOf(EnumSet.range(SAVE, FULLSCREEN));
    private final String label;
    private final Button button;

    ControlAction(String label, Button button) {
        this.label = label;
        this.button = button;
    }

    String label() { return label; }
    Button button() { return button; }
}
