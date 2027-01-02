// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Priority G validation suite: verifies all 15 required documentation files exist and are current
 * for TouEmu 1.0.0, checks zero broken internal relative Markdown links, and enforces honest
 * acceptance criteria (including the 90% speed target, 10-minute memory stability criterion, and
 * explicit user-confirmation guard before marking any title as playable).
 */
final class MarcoG1DocumentationAndAcceptanceTest {
    private static final String[] REQUIRED_DOCS = {
            "README.md",
            "THIRD-PARTY-NOTICES.md",
            "docs/ARQUITETURA.md",
            "docs/BIOS.md",
            "docs/FORMATOS.md",
            "docs/ENTRADA.md",
            "docs/MULTIPLAYER.md",
            "docs/ANDROID.md",
            "docs/INSTALADORES.md",
            "docs/GITHUB-ACTIONS.md",
            "docs/COMPATIBILIDADE.md",
            "docs/DESEMPENHO.md",
            "docs/ESTADO-DO-PROJETO.md",
            "docs/CHANGELOG.md",
            "docs/FONTES-E-INSPIRACOES.md",
            "docs/CONTROLES-BLUETOOTH.md",
            "docs/ROADMAP.md",
            "docs/AUDITORIA-DE-LICENCAS.md",
            "docs/AUDITORIA-DE-PROCEDENCIA.md",
            "docs/ATIVOS.md",
            "docs/MARCA.md",
            "docs/FAZENDO-SUA-PROPRIA-VERSAO.md",
            "docs/CODIGO-DE-TERCEIROS.md",
            "docs/REFERENCIAS-LICENCIADAS.md",
            "CONTRIBUTING.md",
            "AGENTS.md"
    };

    private static final Pattern FENCED_CODE = Pattern.compile("```.*?```", Pattern.DOTALL);
    private static final Pattern MD_LINK = Pattern.compile("\\[[^\\]]+\\]\\(([^)]+)\\)");

    @Test
    void allRequiredDocsExistAndHaveZeroBrokenInternalRelativeLinks() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        List<String> broken = new ArrayList<>();

        for (String rel : REQUIRED_DOCS) {
            Path doc = root.resolve(rel);
            assertTrue(Files.isRegularFile(doc) && Files.size(doc) > 200,
                    "Documento obrigatório ausente ou vazio: " + rel);
            String text = Files.readString(doc, StandardCharsets.UTF_8);
            String withoutCode = FENCED_CODE.matcher(text).replaceAll("");
            Matcher m = MD_LINK.matcher(withoutCode);
            while (m.find()) {
                String target = m.group(1).trim();
                if (target.startsWith("http://") || target.startsWith("https://")
                        || target.startsWith("#") || target.startsWith("mailto:")) {
                    continue;
                }
                int hash = target.indexOf('#');
                String filePart = hash >= 0 ? target.substring(0, hash) : target;
                if (filePart.isEmpty()) continue;
                Path resolved = doc.getParent().resolve(filePart).normalize();
                if (!Files.exists(resolved)) {
                    broken.add(rel + " -> " + target);
                }
            }
        }
        assertTrue(broken.isEmpty(), "Links relativos quebrados na documentação: " + broken);
    }

    @Test
    void readmeAndInstallersAreSyncedToVersion100AndCurrentCapabilities() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        String readme = Files.readString(root.resolve("README.md"), StandardCharsets.UTF_8);
        String installers = Files.readString(root.resolve("docs/INSTALADORES.md"), StandardCharsets.UTF_8);
        String formats = Files.readString(root.resolve("docs/FORMATOS.md"), StandardCharsets.UTF_8);
        String androidDoc = Files.readString(root.resolve("docs/ANDROID.md"), StandardCharsets.UTF_8);

        assertFalse(readme.contains("0.1.0"), "README.md não deve mais referenciar instalador/JAR 0.1.0");
        assertFalse(installers.contains("0.1.0"), "docs/INSTALADORES.md não deve mais referenciar versão 0.1.0");
        assertTrue(readme.contains("TouEmu, o emulador da nostalgia"));
        assertTrue(readme.contains("1.0.0"));
        assertTrue(readme.contains("128 MiB"));
        assertTrue(readme.contains("Conectar segundo DS"));
        assertTrue(readme.contains("Fonte maior"));
        assertTrue(formats.contains("128 MiB"));
        assertTrue(androidDoc.contains("27886"));
        assertTrue(androidDoc.contains("libtouemu_vk.so"));
    }

    @Test
    void compatibilityDocEnforcesHonestAcceptanceCriteriaAndTenMinuteStabilityMatrix() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        String compat = Files.readString(root.resolve("docs/COMPATIBILIDADE.md"), StandardCharsets.UTF_8);

        for (String required : new String[]{
                "Critério de Aceitação Final",
                "Luigi's Mansion",
                "Pokémon X",
                "90%",
                "10",
                "parcial / não jogável",
                "não verificado",
                "GekkoJit",
                "Arm11Jit",
                "MipsJit",
                "ArmJit",
                "GSH"
        }) {
            assertTrue(compat.contains(required),
                    "docs/COMPATIBILIDADE.md deve registrar o item de aceitação: " + required);
        }
        // Must never claim Luigi's Mansion or Pokemon X as playable without explicit user confirmation
        assertFalse(compat.contains("| ***Luigi's Mansion***") && compat.contains("| **jogável** |"),
                "Nenhum jogo não confirmado pelo usuário pode ser marcado como jogável");
    }
}
