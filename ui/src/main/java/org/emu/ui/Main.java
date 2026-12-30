// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.ConsoleType;

import javax.swing.SwingUtilities;
import java.awt.GraphicsEnvironment;
import java.nio.file.Path;
import java.util.Locale;

public final class Main {
    private static final String USAGE = "Uso: TouEmu [--bios-dir DIRETÓRIO] [--diag-jfr] [ROM_OU_ZIP]" + System.lineSeparator()
            + "     TouEmu --benchmark [--frames N] [--warmup N] [--csv ARQUIVO] [--out ARQUIVO] [--bios-dir DIRETÓRIO] ROM_OU_ZIP" + System.lineSeparator()
            + "     TouEmu --benchmark-scene PASTA_CENA [--rom ROM] [--frames N] [--warmup N] [--csv ARQUIVO] [--out ARQUIVO] [--bios-dir DIRETÓRIO]" + System.lineSeparator()
            + "     TouEmu --accuracy [--console CONSOLE] [--frames N] [--bios-dir DIRETÓRIO] PASTA_OU_ROM" + System.lineSeparator()
            + "     TouEmu --smoke-test [--out ARQUIVO]";

    private Main() {
    }

    public static void main(String[] args) {
        if (Runtime.version().feature() >= 25 && System.getProperty("org.lwjgl.system.memoryBackend") == null) {
            System.setProperty("org.lwjgl.system.memoryBackend", "ffm");
        }
        String biosDirectory = null;
        Path rom = null;
        Path sceneDir = null;
        Path romOverride = null;
        Path csvOut = null;
        Path textOut = null;
        boolean benchmark = false;
        boolean benchmarkScene = false;
        boolean accuracy = false;
        boolean smokeTest = false;
        boolean warmupExplicit = false;
        boolean framesExplicit = false;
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
            } else if (argument.equals("--benchmark-scene") && index + 1 < args.length) {
                benchmarkScene = true;
                sceneDir = Path.of(args[++index]);
            } else if (argument.equals("--rom") && index + 1 < args.length) {
                romOverride = Path.of(args[++index]);
            } else if (argument.equals("--csv") && index + 1 < args.length) {
                csvOut = Path.of(args[++index]);
            } else if (argument.equals("--out") && index + 1 < args.length) {
                textOut = Path.of(args[++index]);
            } else if (argument.equals("--accuracy")) {
                accuracy = true;
            } else if (argument.equals("--smoke-test")) {
                smokeTest = true;
            } else if (argument.equals("--diag-jfr")) {
                System.setProperty("touemu.diag.jfr", "true");
            } else if (argument.equals("--console") && index + 1 < args.length) {
                consoleFilter = parseConsole(args[++index]);
            } else if (argument.equals("--warmup") && index + 1 < args.length) {
                warmupFrames = count(args[++index]);
                warmupExplicit = true;
            } else if (argument.equals("--frames") && index + 1 < args.length) {
                int n = count(args[++index]);
                measuredFrames = n;
                accuracyMaxFrames = n;
                framesExplicit = true;
            } else if (argument.startsWith("--") || rom != null) {
                System.err.println(USAGE);
                System.exit(2);
                return;
            } else {
                rom = Path.of(argument);
            }
        }

        int modes = (benchmark ? 1 : 0) + (benchmarkScene ? 1 : 0) + (accuracy ? 1 : 0) + (smokeTest ? 1 : 0);
        if (modes > 1) {
            System.err.println(USAGE);
            System.exit(2);
            return;
        }

        if (smokeTest) {
            System.exit(SmokeTestRunner.runCli(textOut));
            return;
        }

        if (benchmarkScene) {
            int sceneWarmup = warmupExplicit ? warmupFrames : SceneBenchmark.DEFAULT_SCENE_WARMUP;
            int sceneFrames = framesExplicit ? measuredFrames : SceneBenchmark.DEFAULT_SCENE_FRAMES;
            if (sceneDir == null || sceneFrames == 0) {
                System.err.println(USAGE);
                System.exit(2);
                return;
            }
            System.exit(SceneBenchmark.runCli(sceneDir, romOverride != null ? romOverride : rom,
                    biosDirectory, sceneWarmup, sceneFrames, csvOut, textOut));
            return;
        }

        if (benchmark) {
            if (rom == null || measuredFrames == 0) {
                System.err.println(USAGE);
                System.exit(2);
                return;
            }
            System.exit(Benchmark.run(rom, biosDirectory, warmupFrames, measuredFrames, csvOut, textOut));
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
        // Linux keeps Java2D's default XRender pipeline to avoid GLX/Mesa/Wayland contention with LWJGL EGL/Vulkan.
        // Users can still opt in explicitly via -Dsun.java2d.opengl=true if desired.

        Path startupRom = rom;
        BiosSettings biosSettings = new BiosSettings(biosDirectory);
        Thread.setDefaultUncaughtExceptionHandler((t, ex) -> {
            System.err.println("[TouEmu uncaught em " + t.getName() + "] " + ex);
            ex.printStackTrace(System.err);
        });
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
