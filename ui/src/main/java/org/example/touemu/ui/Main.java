package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;

import javax.swing.SwingUtilities;
import java.awt.GraphicsEnvironment;
import java.nio.file.Path;
import java.util.Locale;

public final class Main {
    private static final String USAGE = "Uso: TouEmu [--bios-dir DIRETÓRIO] [ROM_OU_ZIP]" + System.lineSeparator()
            + "     TouEmu --benchmark [--frames N] [--warmup N] [--bios-dir DIRETÓRIO] ROM_OU_ZIP" + System.lineSeparator()
            + "     TouEmu --accuracy [--console CONSOLE] [--frames N] [--bios-dir DIRETÓRIO] PASTA_OU_ROM";

    private Main() {
    }

    public static void main(String[] args) {
        String biosDirectory = null;
        Path rom = null;
        boolean benchmark = false;
        boolean accuracy = false;
        ConsoleType consoleFilter = null;
        int warmupFrames = Benchmark.DEFAULT_WARMUP_FRAMES;
        int measuredFrames = Benchmark.DEFAULT_MEASURED_FRAMES;
        int accuracyMaxFrames = AccuracySuite.DEFAULT_MAX_FRAMES;
        for (int index = 0; index < args.length; index++) {
            String argument = args[index];
            if (argument.equals("--help")) {
                System.out.println(USAGE);
                return;
            }
            if (argument.equals("--bios-dir") && index + 1 < args.length) {
                biosDirectory = args[++index];
            } else if (argument.equals("--benchmark")) {
                benchmark = true;
            } else if (argument.equals("--accuracy")) {
                accuracy = true;
            } else if (argument.equals("--console") && index + 1 < args.length) {
                consoleFilter = parseConsole(args[++index]);
            } else if (argument.equals("--warmup") && index + 1 < args.length) {
                warmupFrames = count(args[++index]);
            } else if (argument.equals("--frames") && index + 1 < args.length) {
                int n = count(args[++index]);
                measuredFrames = n;
                accuracyMaxFrames = n;
            } else if (argument.startsWith("--") || rom != null) {
                System.err.println(USAGE);
                System.exit(2);
                return;
            } else {
                rom = Path.of(argument);
            }
        }

        if (benchmark && accuracy) {
            System.err.println(USAGE);
            System.exit(2);
            return;
        }

        if (benchmark) {
            if (rom == null || measuredFrames == 0) {
                System.err.println(USAGE);
                System.exit(2);
                return;
            }
            System.exit(Benchmark.run(rom, biosDirectory, warmupFrames, measuredFrames));
            return;
        }

        if (accuracy) {
            if (rom == null || accuracyMaxFrames == 0) {
                System.err.println(USAGE);
                System.exit(2);
                return;
            }
            System.exit(AccuracySuite.runCli(rom, biosDirectory, consoleFilter, accuracyMaxFrames));
            return;
        }

        if (GraphicsEnvironment.isHeadless()) {
            System.err.println("O TouEmu precisa de uma sessão gráfica para abrir a janela.");
            System.exit(1);
            return;
        }
        // Enable hardware-accelerated Java2D OpenGL texture pipeline on Linux when not overridden by the user.
        if (System.getProperty("sun.java2d.opengl") == null
                && System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) {
            System.setProperty("sun.java2d.opengl", "true");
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

    private static ConsoleType parseConsole(String value) {
        String norm = value.trim().toUpperCase(Locale.ROOT);
        if (norm.equals("3DS")) return ConsoleType.N3DS;
        if (norm.equals("DS")) return ConsoleType.NDS;
        if (norm.equals("GC")) return ConsoleType.GAMECUBE;
        if (norm.equals("GB")) return ConsoleType.GBC;
        try {
            return ConsoleType.valueOf(norm);
        } catch (IllegalArgumentException e) {
            System.err.println("Console inválido para --console: " + value);
            System.exit(2);
            return null;
        }
    }

    private static int count(String value) {
        if (!value.matches("\\d+") || value.length() > 9) {
            System.err.println(USAGE);
            System.exit(2);
        }
        return Integer.parseInt(value);
    }
}
