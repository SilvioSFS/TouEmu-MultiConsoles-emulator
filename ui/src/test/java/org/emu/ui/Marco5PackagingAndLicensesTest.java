package org.emu.ui;

import org.emu.core.NativeLibrary;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Marco 5 tests: native library smoke test, idempotent NativeLibrary loading,
 * platform-only LWJGL packaging hygiene, and third-party license notices (Linux/Windows/Android).
 */
final class Marco5PackagingAndLicensesTest {

    @Test
    void smokeTestLoadsAllNativeLibrariesAndLicenseNotices(@TempDir Path temp) throws Exception {
        Path reportOut = temp.resolve("smoke.txt");
        int exit = SmokeTestRunner.runCli(reportOut);
        assertTrue(Files.isRegularFile(reportOut), "Smoke test must write output file when --out is given");
        String text = Files.readString(reportOut, StandardCharsets.UTF_8);
        assertEquals(0, exit, "Smoke test must succeed:\n" + text);
        assertTrue(text.contains("Native touemu_mgba"), text);
        assertTrue(text.contains("Native touemu_nes"), text);
        assertTrue(text.contains("Native touemu_vk"), text);
        assertTrue(text.contains("LWJGL: OK"), text);
        assertTrue(text.contains("LWJGL shaderc: OK"), text);
        assertTrue(text.contains("SMOKE_TEST_OK"), text);
    }

    @Test
    void nativeLibraryLoadIsIdempotentAcrossRepeatedCalls() {
        assertDoesNotThrow(() -> {
            NativeLibrary.load("touemu_mgba");
            NativeLibrary.load("touemu_mgba");
            NativeLibrary.load("touemu_nes");
            NativeLibrary.load("touemu_nes");
            NativeLibrary.load("touemu_vk");
            NativeLibrary.load("touemu_vk");
        });
    }

    @Test
    void thirdPartyNoticesAndAndroidLicenseAssetsAreComplete() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        Path notices = root.resolve("THIRD-PARTY-NOTICES.md");
        assertTrue(Files.isRegularFile(notices), "THIRD-PARTY-NOTICES.md must exist at repository root");
        String content = Files.readString(notices, StandardCharsets.UTF_8);
        for (String expected : new String[]{
                "mGBA", "MPL-2.0", "blip_buf", "LGPL-2.1", "inih", "BSD-3-Clause",
                "binjnes", "MIT", "LWJGL", "SDL3", "GLFW", "VMA", "shaderc",
                "junrar", "UnRAR", "Jackson Core", "Apache", "SLF4J", "Pixelify Sans", "OFL",
                "Linux", "Windows", "Android"
        }) {
            assertTrue(content.contains(expected), "THIRD-PARTY-NOTICES.md missing required entry: " + expected);
        }

        Path androidLicenses = root.resolve("android/app/src/main/assets/licenses");
        for (String file : new String[]{
                "TouEmu.txt", "mGBA.txt", "blip_buf.txt", "inih.txt", "binjnes.txt", "THIRD-PARTY-NOTICES.md"
        }) {
            Path p = androidLicenses.resolve(file);
            assertTrue(Files.isRegularFile(p) && Files.size(p) > 200,
                    "Android license asset missing or empty: " + p);
        }
    }
}
