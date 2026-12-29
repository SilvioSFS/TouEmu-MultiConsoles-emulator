package org.emu.ui;

import org.emu.core.NativeLibrary;
import org.emu.core.NativeVulkan;
import org.lwjgl.Version;
import org.lwjgl.system.Library;
import org.lwjgl.system.Platform;
import org.lwjgl.util.shaderc.Shaderc;

import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Headless installer smoke test ({@code TouEmu --smoke-test [--out ARQUIVO]}).
 * Verifies that platform native libraries ({@code touemu_mgba}, {@code touemu_nes},
 * {@code touemu_vk}, LWJGL core and LWJGL shaderc) and required third-party license
 * notices are packaged and load cleanly without requiring an X11/GPU display.
 */
final class SmokeTestRunner {
    private static final String[] REQUIRED_NOTICES = {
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
            "META-INF/licenses/junrar-UnRAR.txt"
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

        // 2. LWJGL core + shaderc native libraries for the host platform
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

        // 3. Required license & third-party notice resources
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
}
