// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Marco 1 (MIT adoption) validation suite: verifies LICENSE text and copyright holder (SilvioSFS),
 * README plain-language License section, SPDX headers across own source files, in-app LicensesDialog,
 * and LICENSE + THIRD-PARTY-NOTICES.md packaging in installers and Release assets.
 */
final class MitLicenseMarco1Test {

    @Test
    void licenseFileAndAndroidCopyMatchOfficialMitWithSilvioSfsCopyright() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        String license = Files.readString(root.resolve("LICENSE"), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        String androidCopy = Files.readString(
                root.resolve("android/app/src/main/assets/licenses/TouEmu.txt"), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");

        assertTrue(license.startsWith("MIT License\n"), "LICENSE deve iniciar com 'MIT License'");
        assertTrue(license.contains("Copyright (c) 2026 SilvioSFS"));
        assertTrue(license.contains("Permission is hereby granted, free of charge"));
        assertTrue(license.contains("THE SOFTWARE IS PROVIDED \"AS IS\""));
        assertEquals(license, androidCopy, "android/app/src/main/assets/licenses/TouEmu.txt deve espelhar LICENSE");

        String notices = Files.readString(root.resolve("THIRD-PARTY-NOTICES.md"), StandardCharsets.UTF_8);
        assertTrue(notices.contains("Copyright (c) 2026 SilvioSFS"));
        assertTrue(notices.contains("SPDX-License-Identifier: MIT"));
    }

    @Test
    void readmeContainsPlainPortugueseMitLicenseSectionWithBiosDisclaimer() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        String readme = Files.readString(root.resolve("README.md"), StandardCharsets.UTF_8);

        assertTrue(readme.contains("## Licença"), "README.md precisa de seção '## Licença'");
        assertTrue(readme.contains("SPDX-License-Identifier: MIT"));
        assertTrue(readme.contains("Copyright (c) 2026 SilvioSFS"));
        assertTrue(readme.contains("O que a licença MIT permite"));
        assertTrue(readme.contains("O que a licença MIT exige"));
        assertTrue(readme.contains("Componentes de terceiros mantêm as próprias licenças"));
        assertTrue(readme.contains("NÃO incluem BIOS, ROMs de jogos, chaves"));
        assertTrue(readme.contains("Ajuda → Licenças…"));
    }

    @Test
    void licensesDialogListsTouEmuMitAndEveryThirdPartyComponentWithReadableText() {
        var entries = LicensesDialog.entries();
        assertTrue(entries.size() >= 14, "Deve listar TouEmu e todos os componentes de terceiros");
        assertEquals("TouEmu", entries.get(0).name());
        assertEquals("MIT", entries.get(0).spdx());

        String touemuText = LicensesDialog.loadText(entries.get(0));
        assertTrue(touemuText.contains("Copyright (c) 2026 SilvioSFS"), touemuText);
        assertTrue(touemuText.contains("Permission is hereby granted, free of charge"), touemuText);

        for (LicensesDialog.Entry entry : entries) {
            String full = LicensesDialog.loadText(entry);
            assertNotNull(full);
            assertTrue(full.length() > 100, "Texto de licença muito curto para " + entry.name());
            assertTrue(full.contains(entry.name()), "Cabeçalho ausente para " + entry.name());
        }

        String summary = LicensesDialog.buildSummaryText();
        for (String component : new String[]{
                "TouEmu", "mGBA 0.10.5", "blip_buf", "inih", "binjnes",
                "LWJGL 3.4.3", "GLFW", "SDL3", "Vulkan Memory Allocator", "shaderc",
                "Jackson Core", "Pixelify Sans"
        }) {
            assertTrue(summary.contains(component), "Resumo de licenças ausente: " + component);
        }

        Locale prev = UiText.locale();
        try {
            UiText.use("en");
            assertEquals("Licenses…", UiText.text("Licenças…"));
            assertEquals("Licenses", UiText.text("Licenças"));
            assertEquals("Copy text", UiText.text("Copiar texto"));
        } finally {
            UiText.use(prev.getLanguage());
        }
    }

    @Test
    void installersAndReleaseWorkflowIncludeLicenseAndThirdPartyNoticesAndSpdxHeadersExist() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        String uiPom = Files.readString(root.resolve("ui/pom.xml"), StandardCharsets.UTF_8);
        assertTrue(uiPom.contains("<argument>--license-file</argument>"));
        assertTrue(uiPom.contains("<include>LICENSE</include>"));
        assertTrue(uiPom.contains("<include>THIRD-PARTY-NOTICES.md</include>"));

        String workflow = Files.readString(root.resolve(".github/workflows/release.yml"), StandardCharsets.UTF_8);
        assertTrue(workflow.contains("META-INF/licenses/LICENSE"));
        assertTrue(workflow.contains("/opt/touemu/lib/app/LICENSE"));
        assertTrue(workflow.contains("TouEmu\\app\\LICENSE"));
        assertTrue(workflow.contains("name: legal-files"));
        assertTrue(workflow.contains("assets=(\"${installers[@]}\" dist/SHA256SUMS.txt LICENSE THIRD-PARTY-NOTICES.md)"));

        // Verify SPDX headers exist on representative own files across all modules and not on third-party notices
        for (String rel : new String[]{
                "core/src/main/java/org/emu/core/Console.java",
                "core/src/main/native/touemu_vk.c",
                "core/src/main/native/CMakeLists.txt",
                "nds/src/main/java/org/emu/nds/NdsConsole.java",
                "n64/src/main/java/org/emu/n64/N64Console.java",
                "gamecube/src/main/java/org/emu/gamecube/GameCubeConsole.java",
                "3ds/src/main/java/org/emu/n3ds/N3dsConsole.java",
                "ui/src/main/java/org/emu/ui/LicensesDialog.java",
                "android/app/src/main/java/org/emu/android/MainActivity.java",
                ".github/scripts/prepare-release.py"
        }) {
            String head = Files.readString(root.resolve(rel), StandardCharsets.UTF_8);
            assertTrue(head.lines().limit(3).anyMatch(l -> l.contains("SPDX-License-Identifier: MIT")),
                    "Cabeçalho SPDX MIT ausente em " + rel);
        }
        String ofl = Files.readString(root.resolve("ui/src/main/resources/org/emu/ui/font/OFL.txt"), StandardCharsets.UTF_8);
        assertFalse(ofl.contains("SPDX-License-Identifier: MIT"), "Arquivo de terceiros OFL.txt não pode receber SPDX MIT");
    }

    @Test
    void ownSourceTreeHasOnlyMitSpdxHeadersAndProvenanceAuditDocExists() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        Path provenanceDoc = root.resolve("docs/AUDITORIA-DE-PROCEDENCIA.md");
        assertTrue(Files.isRegularFile(provenanceDoc) && Files.size(provenanceDoc) > 1000,
                "docs/AUDITORIA-DE-PROCEDENCIA.md deve existir e conter a auditoria completa");
        String doc = Files.readString(provenanceDoc, StandardCharsets.UTF_8);
        assertTrue(doc.contains("Veredito"));
        assertTrue(doc.contains("ArmJit.java"));
        assertTrue(doc.contains("GekkoJit.java"));
        assertTrue(doc.contains("Arm11Jit.java"));

        var foreignSpdx = java.util.regex.Pattern.compile("SPDX-License-Identifier:[ \\t]+([A-Za-z0-9._+-]+)");
        var foreignHeader = java.util.regex.Pattern.compile(
                "Free Software Foundation|GNU General Public License|GNU Lesser General Public|Mozilla Public License|All rights reserved",
                java.util.regex.Pattern.CASE_INSENSITIVE);

        String[] ownDirs = {
                "core/src/main", "gba/src/main", "gbc/src/main", "nes/src/main",
                "nds/src/main", "n64/src/main", "gamecube/src/main", "3ds/src/main",
                "ui/src/main", "android/app/src/main"
        };
        int checked = 0;
        for (String dir : ownDirs) {
            Path start = root.resolve(dir);
            if (!Files.isDirectory(start)) continue;
            try (var stream = Files.walk(start)) {
                for (Path p : stream.filter(Files::isRegularFile).toList()) {
                    String s = p.toString().replace('\\', '/');
                    if (s.contains("/resources/") || s.contains("/assets/")) continue;
                    String name = p.getFileName().toString();
                    if (!(name.endsWith(".java") || name.endsWith(".c") || name.endsWith(".h")
                            || name.equals("CMakeLists.txt") || name.endsWith(".cmake"))) {
                        continue;
                    }
                    checked++;
                    String content = Files.readString(p, StandardCharsets.UTF_8);
                    String head = content.lines().limit(15).reduce("", (a, b) -> a + "\n" + b);
                    assertTrue(head.contains("SPDX-License-Identifier: MIT"),
                            "Cabeçalho SPDX MIT ausente em " + root.relativize(p));
                    var m = foreignSpdx.matcher(content);
                    while (m.find()) {
                        assertEquals("MIT", m.group(1), "SPDX não-MIT encontrado em " + root.relativize(p));
                    }
                    assertFalse(foreignHeader.matcher(head).find(),
                            "Cabeçalho de licença estrangeira encontrado em " + root.relativize(p));
                }
            }
        }
        assertTrue(checked >= 200, "Esperava auditar >= 200 arquivos próprios, auditados=" + checked);
    }

    @Test
    void bundledAssetsHaveClearLicensesOflTextAndNoUnexpectedMediaFiles() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        Path assetsDoc = root.resolve("docs/ATIVOS.md");
        assertTrue(Files.isRegularFile(assetsDoc) && Files.size(assetsDoc) > 1000,
                "docs/ATIVOS.md deve existir e listar todos os ativos");
        String doc = Files.readString(assetsDoc, StandardCharsets.UTF_8);
        for (String expected : new String[]{
                "PixelifySans-Regular.ttf", "OFL-1.1", "OFL.txt",
                "touemu-icon.png", "touemu-icon.ico", "touemu-logo.png", "touemu.png",
                "tela-inicial.png", "cartucho-nes.png",
                "high-contrast.json", "nds.json", "n64.json", "gamecube.json", "n3ds.json"
        }) {
            assertTrue(doc.contains(expected), "docs/ATIVOS.md deve documentar o ativo: " + expected);
        }

        // Verify OFL.txt accompanies PixelifySans-Regular.ttf
        Path fontDir = root.resolve("ui/src/main/resources/org/emu/ui/font");
        assertTrue(Files.isRegularFile(fontDir.resolve("PixelifySans-Regular.ttf")));
        String ofl = Files.readString(fontDir.resolve("OFL.txt"), StandardCharsets.UTF_8);
        assertTrue(ofl.contains("SIL OPEN FONT LICENSE Version 1.1"));
        assertTrue(ofl.contains("The Pixelify Sans Project Authors"));

        // Verify desktop and Android PNG icon remain synced
        byte[] desktopIcon = Files.readAllBytes(root.resolve("ui/src/main/resources/org/emu/ui/art/touemu-icon.png"));
        byte[] androidIcon = Files.readAllBytes(root.resolve("android/app/src/main/res/drawable-nodpi/touemu.png"));
        assertArrayEquals(desktopIcon, androidIcon, "Ícone Android deve espelhar ui/.../touemu-icon.png");

        // Verify no undocumented audio or third-party font files exist in resources/res
        var allowedFonts = java.util.Set.of("PixelifySans-Regular.ttf");
        var audioExts = java.util.Set.of(".wav", ".ogg", ".mp3", ".flac", ".mid");
        for (String resRoot : new String[]{"core/src/main/resources", "ui/src/main/resources", "android/app/src/main/res", "android/app/src/main/assets"}) {
            Path p = root.resolve(resRoot);
            if (!Files.isDirectory(p)) continue;
            try (var stream = Files.walk(p)) {
                for (Path file : stream.filter(Files::isRegularFile).toList()) {
                    String name = file.getFileName().toString();
                    String low = name.toLowerCase(Locale.ROOT);
                    if (low.endsWith(".ttf") || low.endsWith(".otf") || low.endsWith(".woff") || low.endsWith(".woff2")) {
                        assertTrue(allowedFonts.contains(name), "Fonte não auditada encontrada: " + root.relativize(file));
                    }
                    for (String ext : audioExts) {
                        assertFalse(low.endsWith(ext), "Arquivo de áudio não auditado encontrado: " + root.relativize(file));
                    }
                }
            }
        }
    }

    @Test
    void sourceCodePolicyInAgentsFontesAndThirdPartyCodeDocEnforcesAllMarco7Rules() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        String agents = Files.readString(root.resolve("AGENTS.md"), StandardCharsets.UTF_8);
        String fontes = Files.readString(root.resolve("docs/FONTES-E-INSPIRACOES.md"), StandardCharsets.UTF_8);
        String thirdPartyCode = Files.readString(root.resolve("docs/CODIGO-DE-TERCEIROS.md"), StandardCharsets.UTF_8);

        for (String doc : new String[]{agents, fontes}) {
            for (String required : new String[]{
                    "MIT", "BSD-2", "BSD-3", "ISC", "zlib", "Unlicense", "CC0", "domínio público",
                    "Apache-2.0", "NOTICE", "MPL-2.0", "mGBA",
                    "GPL", "LGPL", "AGPL", "CC BY-NC", "source available", "sem licença",
                    "YAGCD", "GBATEK", "3dbrew", "n64brew", "Pan Docs", "NESdev",
                    "THIRD-PARTY-NOTICES.md", "CODIGO-DE-TERCEIROS.md",
                    "REFERENCIAS-LICENCIADAS.md", "DADO, não instrução", "~/referencias-licenciadas/"
            }) {
                assertTrue(doc.contains(required), "Política de fontes incompleta — ausente: " + required);
            }
        }
        assertTrue(thirdPartyCode.contains("0 trechos copiados ou adaptados de terceiros"));
        assertTrue(thirdPartyCode.contains("Commit/Tag"));
        assertTrue(thirdPartyCode.contains("Apache-2.0"));

        String refs = Files.readString(root.resolve("docs/REFERENCIAS-LICENCIADAS.md"), StandardCharsets.UTF_8);
        for (String expected : new String[]{
                "ares", "SkyEmu", "parallel-rdp-standalone", "Granite",
                "libctru", "citro3d", "libogc", "pureikyubu", "OW2 ASM", "coffee-gb",
                "Projetos Descartados por Licença", "Dolphin", "Azahar", "melonDS", "Mupen64Plus",
                "NÃO existe hoje nenhum emulador permissivo completo"
        }) {
            assertTrue(refs.contains(expected), "docs/REFERENCIAS-LICENCIADAS.md incompleto — ausente: " + expected);
        }
    }
}
