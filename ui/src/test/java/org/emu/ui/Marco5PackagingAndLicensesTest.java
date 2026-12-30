// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.NativeLibrary;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Priority F & Marco 5 tests: live native core smoke test (GBA/GBC/NES + Vulkan probe + LWJGL),
 * idempotent NativeLibrary loading, platform-only native packaging hygiene, third-party license
 * notices parity (Linux/Windows/Android), CI smoke-test checks, and Vulkan SDK / BIOS repo guards.
 */
final class Marco5PackagingAndLicensesTest {

    @Test
    void smokeTestLoadsAllNativeLibrariesRunsGbaGbcNesAndChecksLicenseNotices(@TempDir Path temp) throws Exception {
        Path reportOut = temp.resolve("smoke.txt");
        int exit = SmokeTestRunner.runCli(reportOut);
        assertTrue(Files.isRegularFile(reportOut), "Smoke test must write output file when --out is given");
        String text = Files.readString(reportOut, StandardCharsets.UTF_8);
        assertEquals(0, exit, "Smoke test must succeed:\n" + text);
        assertTrue(text.contains("Native touemu_mgba"), text);
        assertTrue(text.contains("Native touemu_nes"), text);
        assertTrue(text.contains("Native touemu_vk"), text);
        assertTrue(text.contains("Core GBA (mGBA): OK (240x160"), text);
        assertTrue(text.contains("Core GBC (mGBA): OK (160x144"), text);
        assertTrue(text.contains("Core NES (binjnes): OK (256x240"), text);
        assertTrue(text.contains("LWJGL: OK"), text);
        assertTrue(text.contains("LWJGL shaderc: OK"), text);
        assertTrue(text.contains("LWJGL VMA: OK"), text);
        assertTrue(text.contains("PlatformNatives: OK"), text);
        assertTrue(text.contains("Licenses: 12/12"), text);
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
    void thirdPartyNoticesAndAndroidLicenseAssetsAreCompleteAndSynced() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        Path notices = root.resolve("THIRD-PARTY-NOTICES.md");
        assertTrue(Files.isRegularFile(notices), "THIRD-PARTY-NOTICES.md must exist at repository root");
        String content = Files.readString(notices, StandardCharsets.UTF_8);
        for (String expected : new String[]{
                "mGBA", "MPL-2.0", "blip_buf", "LGPL-2.1", "inih", "BSD-3-Clause",
                "binjnes", "MIT", "touemu_vk", "LWJGL", "SDL3", "GLFW", "VMA", "shaderc",
                "Jackson Core", "Apache", "Pixelify Sans", "OFL",
                "Linux", "Windows", "Android"
        }) {
            assertTrue(content.contains(expected), "THIRD-PARTY-NOTICES.md missing required entry: " + expected);
        }
        String uiPom = Files.readString(root.resolve("ui/pom.xml"), StandardCharsets.UTF_8);
        assertFalse(uiPom.contains("junrar"), "Dependência não-OSI junrar deve permanecer removida (Decisão 1.A)");

        Path androidLicenses = root.resolve("android/app/src/main/assets/licenses");
        for (String file : new String[]{
                "TouEmu.txt", "mGBA.txt", "blip_buf.txt", "inih.txt", "binjnes.txt", "THIRD-PARTY-NOTICES.md"
        }) {
            Path p = androidLicenses.resolve(file);
            assertTrue(Files.isRegularFile(p) && Files.size(p) > 200,
                    "Android license asset missing or empty: " + p);
        }
        String androidNotices = Files.readString(androidLicenses.resolve("THIRD-PARTY-NOTICES.md"), StandardCharsets.UTF_8);
        assertEquals(content, androidNotices, "Android THIRD-PARTY-NOTICES.md must stay synced with repository root");
    }

    @Test
    void workflowPackagingAndroidBuildAndRepoGuardsCoverAllPriorityFRequirements() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();

        // 1. GitHub Actions workflow checks: release rules, platform-only natives, Linux/Windows/Android smoke tests
        String workflow = Files.readString(root.resolve(".github/workflows/release.yml"), StandardCharsets.UTF_8);
        for (String token : new String[]{
                "pull_request:", "workflow_dispatch:", "dry_run:", "concurrency:", "contents: write",
                "SHA256SUMS.txt", "libvulkan1", "touemu_mgba.dll", "touemu_nes.dll", "touemu_vk.dll",
                "libtouemu_mgba.so", "libtouemu_nes.so", "libtouemu_vk.so",
                "Core GBA (mGBA): OK", "Core GBC (mGBA): OK", "Core NES (binjnes): OK", "PlatformNatives: OK",
                "aapt2", "llvm-nm", "dexdump", "KEYSTORE_BASE64", "KEYSTORE_PASSWORD", "KEY_ALIAS", "KEY_PASSWORD",
                "Java_org_emu_core_MgbaConsole_openCore", "Java_org_emu_nes_NesConsole_openCore",
                "Java_org_emu_core_NativeVulkan_nativeProbe"
        }) {
            assertTrue(workflow.contains(token), ".github/workflows/release.yml missing Priority F check: " + token);
        }
        assertFalse(workflow.contains("| grep -Fq"),
                "Workflow sob pipefail não deve usar pipe com grep -Fq (risco de SIGPIPE em llvm-nm/dpkg-deb)");
        assertFalse(workflow.contains("dexdump\" -f"),
                "dexdump sem -f garante a saída completa dos descritores de classe no smoke test Android");

        // 2. Android Gradle & ProGuard: release signing required, minify/shrink enabled, JNI keeps intact
        String gradle = Files.readString(root.resolve("android/app/build.gradle"), StandardCharsets.UTF_8);
        for (String token : new String[]{
                "targets 'touemu_mgba', 'touemu_nes', 'touemu_vk'",
                "minifyEnabled true", "shrinkResources true", "requireReleaseSigning", "debuggable false"
        }) {
            assertTrue(gradle.contains(token), "android/app/build.gradle missing required setting: " + token);
        }
        String proguard = Files.readString(root.resolve("android/app/proguard-rules.pro"), StandardCharsets.UTF_8);
        assertTrue(proguard.contains("org.emu.core.MgbaConsole"));
        assertTrue(proguard.contains("org.emu.core.NativeVulkan"));
        assertTrue(proguard.contains("org.emu.nes.NesConsole"));

        // 3. .gitignore blocks BIOS, ROMs, saves and Vulkan SDK binaries
        String gitignore = Files.readString(root.resolve(".gitignore"), StandardCharsets.UTF_8);
        for (String rule : new String[]{"/BIOS/", "/Vulkan/", "vulkansdk-*.tar.xz", "VulkanSDK-*.exe", "*.jfr", "*.hprof"}) {
            assertTrue(gitignore.contains(rule), ".gitignore missing rule: " + rule);
        }

        // 4. Vulkan Linux Mint & Windows installation/verification guide documented in INSTALADORES.md
        String installersDoc = Files.readString(root.resolve("docs/INSTALADORES.md"), StandardCharsets.UTF_8);
        assertTrue(installersDoc.contains("Linux Mint"), "docs/INSTALADORES.md must document Vulkan on Linux Mint");
        assertTrue(installersDoc.contains("vulkaninfo"), "docs/INSTALADORES.md must document vulkaninfo verification");
        assertTrue(installersDoc.contains("vulkan-1.dll"), "docs/INSTALADORES.md must document Vulkan on Windows");
    }
}
