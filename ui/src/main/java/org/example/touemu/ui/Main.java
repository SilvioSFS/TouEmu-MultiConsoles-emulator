package org.example.touemu.ui;

import javax.swing.SwingUtilities;
import java.awt.GraphicsEnvironment;
import java.nio.file.Path;

public final class Main {
    private static final String USAGE = "Uso: TouEmu [--bios-dir DIRETÓRIO] [ROM_OU_ZIP]";

    private Main() {
    }

    public static void main(String[] args) {
        String biosDirectory = null;
        Path rom = null;
        for (int index = 0; index < args.length; index++) {
            String argument = args[index];
            if (argument.equals("--help")) {
                System.out.println(USAGE);
                return;
            }
            if (argument.equals("--bios-dir") && index + 1 < args.length) {
                biosDirectory = args[++index];
            } else if (argument.startsWith("--") || rom != null) {
                System.err.println(USAGE);
                System.exit(2);
                return;
            } else {
                rom = Path.of(argument);
            }
        }

        if (GraphicsEnvironment.isHeadless()) {
            System.err.println("O TouEmu precisa de uma sessão gráfica para abrir a janela.");
            System.exit(1);
            return;
        }

        Path startupRom = rom;
        BiosSettings biosSettings = new BiosSettings(biosDirectory);
        SwingUtilities.invokeLater(() -> {
            var settings = new DesktopSettings(DesktopFiles.directory().resolve("desktop.properties"), System.err::println);
            UiText.use(settings.text("language", "pt"));
            EmulatorWindow window = new EmulatorWindow(biosSettings);
            window.setVisible(true);
            if (startupRom != null) {
                window.openRom(startupRom);
            }
        });
    }
}
