// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.junit.jupiter.api.Test;

import javax.swing.JMenu;
import javax.swing.JMenuItem;
import javax.swing.SwingUtilities;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpeedMenuTest {
    @Test
    void fastForwardStartsAudibleAndAllowsExplicitMuting() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            var audible = new AtomicBoolean();
            var menu = new SpeedMenu((speed, fastAudio, rewindMiB) -> audible.set(fastAudio));
            menu.setGameAvailable(true);
            menu.updateShortcuts(true, true, false);
            assertTrue(audible.get());
            JMenu audio = submenu(menu, "Áudio no avanço rápido");
            item(audio, "Mudo").doClick(0);
            assertFalse(audible.get());
            item(audio, "Acelerado").doClick(0);
            assertTrue(audible.get());
        });
    }

    @Test
    void advanceCanBeHeldOrToggledAndRewindTakesPriority() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            SpeedMenu menu = new SpeedMenu((speed, fastAudio, rewindMiB) -> { });
            menu.setGameAvailable(true);
            item(submenu(menu, "Taxa de avanço rápido"), "4×").doClick(0);

            menu.updateShortcuts(true, true, false);
            assertEquals(EmulationSpeed.FAST_4, menu.mode());
            menu.updateShortcuts(false, false, false);
            assertEquals(EmulationSpeed.NORMAL, menu.mode());

            item(submenu(menu, "Atalho de avanço rápido"), "Alternar").doClick(0);
            menu.updateShortcuts(true, true, false);
            menu.updateShortcuts(true, false, false);
            menu.updateShortcuts(false, false, false);
            assertEquals(EmulationSpeed.FAST_4, menu.mode());

            menu.updateShortcuts(false, false, true);
            assertEquals(EmulationSpeed.REWIND, menu.mode());
            item(submenu(menu, "Memória da rebobinagem"), "Desligada").doClick(0);
            assertEquals(EmulationSpeed.FAST_4, menu.mode());
            menu.updateShortcuts(true, true, false);
            assertEquals(EmulationSpeed.NORMAL, menu.mode());

            item(menu, "Câmera lenta (0,5×)").doClick(0);
            assertEquals(EmulationSpeed.SLOW, menu.mode());
            menu.clearModes();
            assertEquals(EmulationSpeed.NORMAL, menu.mode());
        });
    }

    private static JMenu submenu(JMenu menu, String label) {
        return (JMenu) item(menu, label);
    }

    private static JMenuItem item(JMenu menu, String label) {
        for (int i = 0; i < menu.getItemCount(); i++) {
            JMenuItem item = menu.getItem(i);
            if (item != null && label.equals(item.getText())) {
                return item;
            }
        }
        throw new AssertionError(label);
    }
}
