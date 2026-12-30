// SPDX-License-Identifier: MIT
package org.emu.nes;

import java.util.Locale;

record GameGenie(int address, int value, int compare) {
    private static final String ALPHABET = "APZLGITYEOXUKSVN";

    static GameGenie decode(String code) {
        String text = code.strip().toUpperCase(Locale.ROOT);
        if (text.length() != 6 && text.length() != 8) {
            throw new IllegalArgumentException("Use 6 ou 8 letras para Game Genie: " + code);
        }
        int[] n = text.chars().map(ALPHABET::indexOf).toArray();
        for (int digit : n) {
            if (digit < 0) {
                throw new IllegalArgumentException("Código Game Genie inválido: " + code);
            }
        }
        int address = 0x8000 | ((n[3] & 7) << 12) | ((n[5] & 7) << 8) | ((n[4] & 8) << 8)
                | ((n[2] & 7) << 4) | ((n[1] & 8) << 4) | (n[4] & 7) | (n[3] & 8);
        boolean hasCompare = n.length == 8;
        int value = ((n[1] & 7) << 4) | ((n[0] & 8) << 4) | (n[0] & 7) | (n[hasCompare ? 7 : 5] & 8);
        int compare = hasCompare ? ((n[7] & 7) << 4) | ((n[6] & 8) << 4) | (n[6] & 7) | (n[5] & 8) : -1;
        return new GameGenie(address, value, compare);
    }
}
