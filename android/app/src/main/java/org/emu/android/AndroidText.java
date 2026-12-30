// SPDX-License-Identifier: MIT
package org.emu.android;

import java.util.Map;

/** Minimal PT-BR / EN string translation mirroring desktop UiText. */
final class AndroidText {
    private static volatile String language = "pt";

    private static final Map<String, String> EN = Map.ofEntries(
            Map.entry("Abrir ROM", "Open ROM"),
            Map.entry("Menu", "Menu"),
            Map.entry("Pausar", "Pause"),
            Map.entry("Continuar", "Resume"),
            Map.entry("Resetar", "Reset"),
            Map.entry("Arquivo", "File"),
            Map.entry("Biblioteca", "Library"),
            Map.entry("Recentes", "Recents"),
            Map.entry("BIOS e Firmware", "BIOS & Firmware"),
            Map.entry("Emulação", "Emulation"),
            Map.entry("Salvar estado rápido", "Quick save"),
            Map.entry("Carregar estado rápido", "Quick load"),
            Map.entry("Estados salvos (5 slots)", "Saved states (5 slots)"),
            Map.entry("Códigos de trapaça", "Cheat codes"),
            Map.entry("Velocidade e Rewind", "Speed & Rewind"),
            Map.entry("Multiplayer local", "Local multiplayer"),
            Map.entry("Netplay experimental", "Experimental netplay"),
            Map.entry("Controles", "Controls"),
            Map.entry("Diagnóstico do controle", "Controller diagnostics"),
            Map.entry("Mapear controle", "Map controller"),
            Map.entry("Atribuir jogadores (1–4)", "Assign players (1–4)"),
            Map.entry("Áudio", "Audio"),
            Map.entry("Tela", "Display"),
            Map.entry("Desempenho", "Performance"),
            Map.entry("Preferências", "Preferences"),
            Map.entry("Temas por console", "Per-console themes"),
            Map.entry("Idioma", "Language"),
            Map.entry("Licenças", "Licenses"),
            Map.entry("Sobre", "About"),
            Map.entry("Fechar", "Close"),
            Map.entry("Cancelar", "Cancel"),
            Map.entry("Salvar", "Save"),
            Map.entry("Carregar", "Load"),
            Map.entry("Copiar relatório", "Copy report")
    );

    private AndroidText() {}

    static void use(String code) {
        language = "en".equalsIgnoreCase(code) ? "en" : "pt";
    }

    static String language() {
        return language;
    }

    static String text(String portuguese) {
        return "en".equals(language) ? EN.getOrDefault(portuguese, portuguese) : portuguese;
    }
}
