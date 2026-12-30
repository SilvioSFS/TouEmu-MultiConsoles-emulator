// SPDX-License-Identifier: MIT
package org.emu.n64;

import java.util.Map;

/**
 * Clean-room N64 cartridge save-type detector based on public n64brew specifications:
 * 1) Advanced Homebrew ROM Header (0x3C..0x3D == "ED", high nibble of 0x3F).
 * 2) Standard 2-character commercial Game ID at 0x3C..0x3D (with category 'N' or 'C' at 0x3B).
 * Falls back to 32 KiB SRAM when unknown.
 */
public final class N64SaveDetector {
    private static final Map<String, N64Console.SaveType> GAME_IDS = Map.ofEntries(
            // EEPROM 4 Kbit (512 B)
            Map.entry("SM", N64Console.SaveType.EEPROM_4K), // Super Mario 64
            Map.entry("KT", N64Console.SaveType.EEPROM_4K), // Mario Kart 64
            Map.entry("FX", N64Console.SaveType.EEPROM_4K), // Star Fox 64 / Lylat Wars
            Map.entry("GE", N64Console.SaveType.EEPROM_4K), // GoldenEye 007
            Map.entry("BK", N64Console.SaveType.EEPROM_4K), // Banjo-Kazooie
            Map.entry("WR", N64Console.SaveType.EEPROM_4K), // Wave Race 64
            Map.entry("PW", N64Console.SaveType.EEPROM_4K), // Pilotwings 64
            Map.entry("DY", N64Console.SaveType.EEPROM_4K), // Diddy Kong Racing
            Map.entry("CL", N64Console.SaveType.EEPROM_4K), // Mario Party
            Map.entry("MW", N64Console.SaveType.EEPROM_4K), // Mario Party 2
            Map.entry("K4", N64Console.SaveType.EEPROM_4K), // Kirby 64: The Crystal Shards
            Map.entry("DM", N64Console.SaveType.EEPROM_4K), // Dr. Mario 64
            Map.entry("RS", N64Console.SaveType.EEPROM_4K), // Star Wars: Rogue Squadron
            Map.entry("SW", N64Console.SaveType.EEPROM_4K), // Star Wars: Shadows of the Empire
            Map.entry("BC", N64Console.SaveType.EEPROM_4K), // Blast Corps
            Map.entry("BM", N64Console.SaveType.EEPROM_4K), // Bomberman 64
            Map.entry("BD", N64Console.SaveType.EEPROM_4K), // Bomberman Hero
            Map.entry("CR", N64Console.SaveType.EEPROM_4K), // Cruis'n USA
            Map.entry("CW", N64Console.SaveType.EEPROM_4K), // Cruis'n World
            Map.entry("MU", N64Console.SaveType.EEPROM_4K), // Mischief Makers
            Map.entry("MI", N64Console.SaveType.EEPROM_4K), // Mission: Impossible

            // EEPROM 16 Kbit (2 KiB)
            Map.entry("DO", N64Console.SaveType.EEPROM_16K), // Donkey Kong 64
            Map.entry("B7", N64Console.SaveType.EEPROM_16K), // Banjo-Tooie
            Map.entry("PD", N64Console.SaveType.EEPROM_16K), // Perfect Dark
            Map.entry("FU", N64Console.SaveType.EEPROM_16K), // Conker's Bad Fur Day
            Map.entry("YS", N64Console.SaveType.EEPROM_16K), // Yoshi's Story
            Map.entry("MV", N64Console.SaveType.EEPROM_16K), // Mario Party 3
            Map.entry("M8", N64Console.SaveType.EEPROM_16K), // Mario Tennis
            Map.entry("EP", N64Console.SaveType.EEPROM_16K), // Star Wars Episode I: Racer
            Map.entry("MX", N64Console.SaveType.EEPROM_16K), // Excitebike 64

            // SRAM 256 Kbit (32 KiB)
            Map.entry("ZL", N64Console.SaveType.SRAM), // The Legend of Zelda: Ocarina of Time
            Map.entry("AL", N64Console.SaveType.SRAM), // Super Smash Bros.
            Map.entry("FZ", N64Console.SaveType.SRAM), // F-Zero X
            Map.entry("TE", N64Console.SaveType.SRAM), // 1080° Snowboarding
            Map.entry("MF", N64Console.SaveType.SRAM), // Mario Golf
            Map.entry("OB", N64Console.SaveType.SRAM), // Ogre Battle 64
            Map.entry("RE", N64Console.SaveType.SRAM), // Resident Evil 2
            Map.entry("YW", N64Console.SaveType.SRAM), // Harvest Moon 64
            Map.entry("PN", N64Console.SaveType.SRAM), // Pokémon Puzzle League
            Map.entry("RI", N64Console.SaveType.SRAM), // The New Tetris

            // FlashRAM 1 Mbit (128 KiB)
            Map.entry("ZS", N64Console.SaveType.FLASHRAM), // The Legend of Zelda: Majora's Mask
            Map.entry("MQ", N64Console.SaveType.FLASHRAM), // Paper Mario
            Map.entry("PO", N64Console.SaveType.FLASHRAM), // Pokémon Stadium
            Map.entry("P3", N64Console.SaveType.FLASHRAM), // Pokémon Stadium 2
            Map.entry("PF", N64Console.SaveType.FLASHRAM), // Pokémon Snap
            Map.entry("JF", N64Console.SaveType.FLASHRAM), // Jet Force Gemini
            Map.entry("DJ", N64Console.SaveType.FLASHRAM), // StarCraft 64
            Map.entry("CC", N64Console.SaveType.FLASHRAM), // Command & Conquer
            Map.entry("AF", N64Console.SaveType.FLASHRAM), // Doubutsu no Mori (Animal Forest)
            Map.entry("M6", N64Console.SaveType.FLASHRAM)  // Mega Man 64
    );

    private N64SaveDetector() { }

    public static N64Console.SaveType detect(byte[] rom) {
        if (rom == null || rom.length < 0x40) return N64Console.SaveType.SRAM;
        int c0 = rom[0x3c] & 0xff;
        int c1 = rom[0x3d] & 0xff;
        // n64brew Advanced Homebrew ROM Header: "ED" at 0x3C..0x3D, save type in high nibble of 0x3F.
        if (c0 == 'E' && c1 == 'D') {
            return switch ((rom[0x3f] >>> 4) & 0x0f) {
                case 1 -> N64Console.SaveType.EEPROM_4K;
                case 2 -> N64Console.SaveType.EEPROM_16K;
                case 5 -> N64Console.SaveType.FLASHRAM;
                default -> N64Console.SaveType.SRAM;
            };
        }
        int category = rom[0x3b] & 0xff;
        if (category == 'N' || category == 'C') {
            String gameId = new String(new char[]{(char) c0, (char) c1});
            N64Console.SaveType mapped = GAME_IDS.get(gameId);
            if (mapped != null) return mapped;
        }
        return N64Console.SaveType.SRAM;
    }
}
