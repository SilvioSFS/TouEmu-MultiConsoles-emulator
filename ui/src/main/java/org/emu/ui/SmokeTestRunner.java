// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.Console;
import org.emu.core.NativeLibrary;
import org.emu.core.NativeVulkan;
import org.emu.core.RomImage;
import org.emu.core.RomLoader;
import org.emu.gba.GbaConsole;
import org.emu.gbc.GbcConsole;
import org.emu.nes.NesConsole;
import org.lwjgl.Version;
import org.lwjgl.system.Library;
import org.lwjgl.system.Platform;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.util.vma.Vma;

import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Collectors;

/**
 * Headless installer smoke test ({@code TouEmu --smoke-test [--out ARQUIVO]}).
 * Verifies that platform native libraries ({@code touemu_mgba}, {@code touemu_nes},
 * {@code touemu_vk}, LWJGL core, shaderc and VMA), live GBA/GBC/NES native emulation,
 * platform-only native packaging hygiene, and required third-party license notices are
 * packaged and load cleanly without requiring an X11/GPU display.
 */
final class SmokeTestRunner {
    private static final String[] REQUIRED_NOTICES = {
            "META-INF/licenses/LICENSE",
            "META-INF/THIRD-PARTY-NOTICES.md",
            "META-INF/licenses/mGBA.txt",
            "META-INF/licenses/blip_buf.txt",
            "META-INF/licenses/inih.txt",
            "META-INF/licenses/binjnes.txt",
            "META-INF/licenses/LWJGL.txt",
            "META-INF/licenses/GLFW.txt",
            "META-INF/licenses/SDL3.txt",
            "META-INF/licenses/VMA.txt",
            "META-INF/licenses/shaderc.txt",
            "META-INF/licenses/libffi.txt",
            "org/emu/ui/font/OFL.txt"
    };

    private SmokeTestRunner() { }

    record Result(boolean ok, String report) { }

    static int runCli(Path outFile) {
        Result result = execute();
        System.out.println(result.report());
        if (outFile != null) {
            try {
                Path parent = outFile.toAbsolutePath().getParent();
                if (parent != null) Files.createDirectories(parent);
                Files.writeString(outFile, result.report(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                System.err.println("Falha ao gravar relatório de smoke test em " + outFile + ": " + e.getMessage());
                return 1;
            }
        }
        return result.ok() ? 0 : 1;
    }

    static Result execute() {
        List<String> lines = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        String gcBeans = ManagementFactory.getGarbageCollectorMXBeans().stream()
                .map(GarbageCollectorMXBean::getName)
                .collect(Collectors.joining(", "));
        lines.add("TouEmu Smoke Test");
        lines.add("OS: " + System.getProperty("os.name") + " (" + System.getProperty("os.arch") + ")");
        lines.add("Java: " + System.getProperty("java.version") + " (" + System.getProperty("java.vendor") + ")");
        lines.add("MaxHeapMiB: " + (Runtime.getRuntime().maxMemory() / (1024L * 1024L)));
        lines.add("GC: " + gcBeans);
        lines.add("LWJGL memoryBackend: " + System.getProperty("org.lwjgl.system.memoryBackend", "(default)"));
        lines.add("sun.java2d.opengl: " + System.getProperty("sun.java2d.opengl", "(unset)"));
        lines.add("sun.java2d.xrender: " + System.getProperty("sun.java2d.xrender", "(unset)"));

        // 1. TouEmu C/JNI cores (mGBA, binjnes, Vulkan probe)
        checkNative(lines, failures, "touemu_mgba");
        checkNative(lines, failures, "touemu_nes");
        checkNative(lines, failures, "touemu_vk");
        try {
            NativeVulkan.Info vk = NativeVulkan.probe();
            lines.add("NativeVulkan.probe: " + vk.summary());
        } catch (Throwable t) {
            failures.add("NativeVulkan.probe falhou: " + t);
        }

        // 2. Live execution smoke check of GBA, GBC (mGBA) and NES (binjnes) native bridges
        checkNativeCoresExecute(lines, failures);

        // 3. LWJGL core + shaderc + VMA native libraries for the host platform
        try {
            Library.initialize();
            lines.add("LWJGL: OK (" + Version.getVersion() + ", " + Platform.get() + "/" + Platform.getArchitecture() + ")");
        } catch (Throwable t) {
            failures.add("LWJGL core falhou ao carregar: " + t);
        }
        try {
            long compiler = Shaderc.shaderc_compiler_initialize();
            if (compiler == 0L) {
                failures.add("LWJGL shaderc retornou compiler=0");
            } else {
                Shaderc.shaderc_compiler_release(compiler);
                lines.add("LWJGL shaderc: OK");
            }
        } catch (Throwable t) {
            failures.add("LWJGL shaderc falhou ao carregar: " + t);
        }
        try {
            // Triggers static initializer of LWJGL VMA native shared library cleanly (no VkDevice required)
            Class.forName(Vma.class.getName(), true, SmokeTestRunner.class.getClassLoader());
            lines.add("LWJGL VMA: OK");
        } catch (Throwable t) {
            failures.add("LWJGL VMA falhou ao carregar: " + t);
        }

        // 4. Platform-only native packaging check when running from a packaged JAR
        checkPackagedJarHygiene(lines, failures);

        // 5. Required license & third-party notice resources
        ClassLoader cl = SmokeTestRunner.class.getClassLoader();
        int noticesFound = 0;
        for (String notice : REQUIRED_NOTICES) {
            if (cl.getResource(notice) != null) {
                noticesFound++;
            } else {
                failures.add("Aviso/licença ausente no classpath: " + notice);
            }
        }
        lines.add("Licenses: " + noticesFound + "/" + REQUIRED_NOTICES.length);

        if (failures.isEmpty()) {
            lines.add("SMOKE_TEST_OK");
        } else {
            for (String f : failures) {
                lines.add("FAIL: " + f);
            }
            lines.add("SMOKE_TEST_FAILED");
        }
        return new Result(failures.isEmpty(), String.join(System.lineSeparator(), lines));
    }

    private static void checkNative(List<String> lines, List<String> failures, String libName) {
        try {
            NativeLibrary.load(libName);
            lines.add("Native " + libName + " (" + System.mapLibraryName(libName) + "): OK");
        } catch (Throwable t) {
            failures.add("Native " + libName + " falhou: " + t.getMessage());
        }
    }

    private static void checkNativeCoresExecute(List<String> lines, List<String> failures) {
        Path tmpDir = null;
        try {
            tmpDir = Files.createTempDirectory("touemu-smoke-");
            Path gbaFile = Files.write(tmpDir.resolve("smoke.gba"), syntheticGbaRom());
            Path gbcFile = Files.write(tmpDir.resolve("smoke.gbc"), syntheticGbcRom());
            Path nesFile = Files.write(tmpDir.resolve("smoke.nes"), syntheticNesRom());
            Path noBios = tmpDir.resolve("missing.bin");

            runCoreCheck(lines, failures, "Core GBA (mGBA)", () -> new GbaConsole(RomLoader.load(gbaFile), noBios), 240, 160);
            runCoreCheck(lines, failures, "Core GBC (mGBA)", () -> new GbcConsole(RomLoader.load(gbcFile), noBios), 160, 144);
            runCoreCheck(lines, failures, "Core NES (binjnes)", () -> new NesConsole(RomLoader.load(nesFile)), 256, 240);
        } catch (Throwable t) {
            failures.add("Falha ao preparar cartuchos sintéticos de smoke test: " + t.getMessage());
        } finally {
            if (tmpDir != null) {
                try (var walk = Files.walk(tmpDir)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (IOException ignored) { }
                    });
                } catch (IOException ignored) { }
            }
        }
    }

    @FunctionalInterface
    private interface ConsoleFactory {
        Console open() throws IOException;
    }

    private static void runCoreCheck(List<String> lines, List<String> failures, String label,
                                     ConsoleFactory factory, int expectedW, int expectedH) {
        try (Console console = factory.open()) {
            console.runFrame();
            console.runFrame();
            int w = console.video().width();
            int h = console.video().height();
            if (w != expectedW || h != expectedH) {
                failures.add(label + " resolução inesperada: " + w + "x" + h);
                return;
            }
            int[] pixels = new int[w * h];
            console.video().copyArgbTo(pixels);
            lines.add(label + ": OK (" + w + "x" + h + ", " + String.format(Locale.US, "%.2f", console.frameRate()) + " Hz)");
        } catch (Throwable t) {
            failures.add(label + " falhou ao executar quadro: " + t);
        }
    }

    private static void checkPackagedJarHygiene(List<String> lines, List<String> failures) {
        try {
            var cs = SmokeTestRunner.class.getProtectionDomain().getCodeSource();
            if (cs == null || cs.getLocation() == null) {
                lines.add("PlatformNatives: OK (classpath não-JAR)");
                return;
            }
            URI uri = cs.getLocation().toURI();
            Path loc = Path.of(uri);
            if (!Files.isRegularFile(loc) || !loc.getFileName().toString().endsWith(".jar")) {
                lines.add("PlatformNatives: OK (diretório de classes)");
                return;
            }
            Platform platform = Platform.get();
            List<String> foreign = new ArrayList<>();
            List<String> forbidden = new ArrayList<>();
            int platformNativeCount = 0;
            try (JarFile jar = new JarFile(loc.toFile())) {
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    String name = entries.nextElement().getName();
                    if (platform == Platform.LINUX && (name.startsWith("windows/") || name.startsWith("macos/") || name.endsWith(".dll"))) {
                        foreign.add(name);
                    } else if (platform == Platform.WINDOWS && (name.startsWith("linux/") || name.startsWith("macos/") || name.endsWith(".so"))) {
                        foreign.add(name);
                    }
                    if (name.startsWith("org/emu/core/native/") && (name.endsWith(".so") || name.endsWith(".dll"))) {
                        platformNativeCount++;
                    }
                    String low = name.toLowerCase(Locale.ROOT);
                    if (low.startsWith("bios/") || low.contains("/bios/") || low.contains("vulkansdk")
                            || low.endsWith("boot9.bin") || low.endsWith("aes_keys.txt") || low.endsWith("ipl.bin")) {
                        forbidden.add(name);
                    }
                }
            }
            if (!foreign.isEmpty()) {
                failures.add("Nativos de outra plataforma encontrados no JAR: " + foreign);
            }
            if (!forbidden.isEmpty()) {
                failures.add("Arquivos proibidos (BIOS/chaves/Vulkan SDK) encontrados no JAR: " + forbidden);
            }
            if (foreign.isEmpty() && forbidden.isEmpty()) {
                lines.add("PlatformNatives: OK (" + platform + ", coreNatives=" + platformNativeCount + ", foreign=0)");
            }
        } catch (Throwable t) {
            failures.add("Verificação de higiene do JAR falhou: " + t.getMessage());
        }
    }

    private static byte[] syntheticGbaRom() {
        ByteBuffer rom = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN);
        rom.putInt(0, 0xEA00002E); // B 0x080000C0
        rom.put(0xB2, (byte) 0x96);
        rom.put(0xBD, (byte) (-0x96 - 0x19));
        rom.putInt(0xC0, 0xEAFFFFFE); // B .
        return rom.array();
    }

    private static byte[] syntheticGbcRom() {
        byte[] image = new byte[32 * 1024];
        image[0x100] = (byte) 0xC3;
        image[0x101] = 0x50;
        image[0x102] = 0x01; // JP $0150
        image[0x143] = (byte) 0x80; // GBC compatible
        image[0x150] = 0x18;
        image[0x151] = (byte) 0xFE; // JR -2
        int checksum = 0;
        for (int i = 0x134; i <= 0x14C; i++) {
            checksum -= (image[i] & 0xFF) + 1;
        }
        image[0x14D] = (byte) checksum;
        return image;
    }

    private static byte[] syntheticNesRom() {
        ByteBuffer rom = ByteBuffer.allocate(16 + 32 * 1024).order(ByteOrder.LITTLE_ENDIAN);
        rom.put(new byte[] {'N', 'E', 'S', 0x1A, 2, 0}); // NROM, 32 KiB PRG + CHR RAM
        rom.position(16);
        rom.put((byte) 0x78); // SEI
        rom.put((byte) 0x4C); // JMP $8001
        rom.put((byte) 0x01);
        rom.put((byte) 0x80);
        rom.putShort(16 + 0x7FFC, (short) 0x8000); // RESET vector -> $8000
        return rom.array();
    }
}
