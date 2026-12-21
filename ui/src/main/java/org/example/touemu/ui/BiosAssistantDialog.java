package org.example.touemu.ui;

import org.example.touemu.core.BootRom;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.gamecube.GameCubeFirmware;
import org.example.touemu.n3ds.N3dsFirmware;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Assistant dialog inspecting BIOS, firmware and key files across all consoles
 * (GBA, GBC, NES, DS, N64, GameCube and 3DS) with clear Portuguese diagnostics.
 */
final class BiosAssistantDialog {
    private BiosAssistantDialog() { }

    static void show(JFrame owner, BiosSettings biosSettings) {
        JDialog dialog = new JDialog(owner, UiText.text("Assistente de BIOS e chaves"), true);
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));

        JTextArea area = new JTextArea(buildReport(biosSettings), 22, 68);
        area.setEditable(false);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        root.add(new JScrollPane(area), BorderLayout.CENTER);

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JButton refresh = new JButton("Atualizar");
        refresh.addActionListener(e -> area.setText(buildReport(biosSettings)));
        JButton copy = new JButton("Copiar relatório");
        copy.addActionListener(e -> Toolkit.getDefaultToolkit().getSystemClipboard()
                .setContents(new StringSelection(area.getText()), null));
        JButton close = new JButton(UiText.text("Fechar"));
        close.addActionListener(e -> dialog.dispose());
        actions.add(refresh);
        actions.add(copy);
        actions.add(close);
        root.add(actions, BorderLayout.SOUTH);

        dialog.setContentPane(root);
        dialog.pack();
        dialog.setLocationRelativeTo(owner);
        dialog.setVisible(true);
    }

    static String buildReport(BiosSettings biosSettings) {
        StringBuilder sb = new StringBuilder();
        sb.append("TouEmu — Assistente de BIOS e chaves\n");
        sb.append("Nenhuma BIOS, chave ou ROM é incluída nos instaladores ou no repositório Git.\n\n");

        // GBA & GBC
        sb.append("[GBA]\n");
        sb.append("  ").append(inspectBootRom(biosSettings, ConsoleType.GBA, "gba_bios.bin", 16_384)).append("\n\n");

        sb.append("[GB / GBC]\n");
        sb.append("  ").append(inspectBootRom(biosSettings, ConsoleType.GBC, "gbc_bios.bin", 2_304)).append("\n\n");

        sb.append("[NES]\n");
        sb.append("  Não exige BIOS (inicializa diretamente pelo cartucho).\n\n");

        // DS
        sb.append("[Nintendo DS]\n");
        try {
            Path dsDir = biosSettings.firmwareDirectoryFor(ConsoleType.NDS);
            sb.append("  Pasta ativa: ").append(dsDir).append("\n");
            sb.append("  Arquivos esperados: bios7.bin (16 KiB), bios9.bin (4 KiB), firmware.bin (256 KiB) ou Nintendo DS Bios and Firmware.rar.\n");
            sb.append("  Status: ").append(describeFolderPresence(dsDir, List.of("bios7.bin", "biosnds7.rom", "nintendo ds bios and firmware.rar"))).append("\n\n");
        } catch (IOException e) {
            sb.append("  Erro: ").append(e.getMessage()).append("\n\n");
        }

        // N64
        sb.append("[Nintendo 64]\n");
        try {
            Path n64Dir = biosSettings.firmwareDirectoryFor(ConsoleType.N64);
            BootRom pif = BootRom.load(n64Dir.resolve("pif.rom"), 1984);
            sb.append("  Pasta ativa: ").append(n64Dir).append("\n");
            sb.append("  PIF ROM opcional (1.984 B): ").append(pif.status() == BootRom.Status.LOADED
                    ? "Aceito" : "Ausente (usando boot HLE padrão)").append("\n\n");
        } catch (IOException e) {
            sb.append("  Erro: ").append(e.getMessage()).append("\n\n");
        }

        // GameCube
        sb.append("[Nintendo GameCube · experimental]\n");
        try {
            Path gcDir = biosSettings.firmwareDirectoryFor(ConsoleType.GAMECUBE);
            GameCubeFirmware gc = GameCubeFirmware.inspect(gcDir);
            for (String line : gc.summary().split("\\R")) {
                sb.append("  ").append(line).append("\n");
            }
            sb.append("\n");
        } catch (IOException e) {
            sb.append("  Erro: ").append(e.getMessage()).append("\n\n");
        }

        // 3DS
        sb.append("[Nintendo 3DS · experimental]\n");
        try {
            Path ds3Dir = biosSettings.firmwareDirectoryFor(ConsoleType.N3DS);
            N3dsFirmware n3ds = N3dsFirmware.inspect(ds3Dir);
            for (String line : n3ds.summary().split("\\R")) {
                sb.append("  ").append(line).append("\n");
            }
        } catch (IOException e) {
            sb.append("  Erro: ").append(e.getMessage()).append("\n");
        }

        return sb.toString();
    }

    private static String inspectBootRom(BiosSettings biosSettings, ConsoleType type, String entryName, int expectedBytes) {
        try {
            Path path = biosSettings.pathFor(type);
            BootRom boot = BootRom.load(path, entryName, expectedBytes);
            return switch (boot.status()) {
                case LOADED -> "Aceito (" + path + ", " + expectedBytes + " bytes).";
                case MISSING -> "Ausente em " + path + " (esperado " + expectedBytes + " bytes; usa boot direto).";
                case INVALID_SIZE -> "Tamanho inválido em " + path + " (" + boot.actualBytes() + " bytes; esperado " + expectedBytes + ").";
                case INVALID_ARCHIVE -> "ZIP de BIOS inválido em " + path + ".";
                case INVALID_CONTENT -> "Arquivo inválido em " + path + ".";
                case NOT_REQUIRED -> "Dispensado.";
            };
        } catch (IOException e) {
            return "Erro ao verificar: " + e.getMessage();
        }
    }

    private static String describeFolderPresence(Path dir, List<String> markers) {
        if (dir == null || !Files.isDirectory(dir)) return "Pasta não encontrada.";
        try (var stream = Files.list(dir)) {
            List<String> names = stream.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString().toLowerCase())
                    .toList();
            boolean any = markers.stream().anyMatch(names::contains);
            return any ? "Arquivos de firmware detectados na pasta." : "Nenhum arquivo de BIOS do DS encontrado na pasta.";
        } catch (IOException e) {
            return "Erro ao listar pasta: " + e.getMessage();
        }
    }
}
