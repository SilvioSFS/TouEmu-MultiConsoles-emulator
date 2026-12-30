// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.BootRom;
import org.emu.core.ConsoleType;
import org.emu.gamecube.GameCubeFirmware;
import org.emu.n3ds.N3dsFirmware;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Friendly BIOS/firmware/keys assistant for TouEmu:
 * - Shows expected folder, required files and which files were found/missing/invalid in simple Portuguese;
 * - Provides a direct "Selecionar pasta da BIOS…" action button;
 * - Can open automatically on the first run of a console that requires BIOS/keys when they are missing,
 *   without ever showing a "BIOS carregada" success popup when everything is already ready.
 */
final class BiosAssistantDialog {
    private BiosAssistantDialog() { }

    enum FileState { FOUND, MISSING, INVALID }

    record FileEntry(String name, boolean required, FileState state, String detail) { }

    record ConsoleBiosCheck(
            ConsoleType consoleType,
            Path expectedFolder,
            List<FileEntry> files,
            boolean needsAttention,
            String plainWarning
    ) { }

    static String firstRunDismissKey(ConsoleType type) {
        return "bios.assistant.dismissed." + type.name();
    }

    /** Inspects expected folder and required/optional BIOS/firmware files for a single console. */
    static ConsoleBiosCheck inspectConsole(BiosSettings biosSettings, ConsoleType type) {
        List<FileEntry> entries = new ArrayList<>();
        Path folder;
        try {
            folder = biosSettings.expectedDirectory(type);
        } catch (IOException e) {
            return new ConsoleBiosCheck(type, Path.of("BIOS").toAbsolutePath(),
                    List.of(new FileEntry("BIOS/", true, FileState.INVALID, e.getMessage())),
                    true, "Não foi possível localizar a pasta BIOS: " + e.getMessage());
        }

        switch (type) {
            case NES -> {
                return new ConsoleBiosCheck(type, folder, List.of(), false, "");
            }
            case GBA -> {
                FileEntry entry = inspectSingleBootRom(biosSettings, ConsoleType.GBA, "gba_bios.bin (16 KiB)", "gba_bios.bin", 16_384, false);
                entries.add(entry);
                boolean warn = entry.state() == FileState.INVALID;
                String msg = warn ? "A BIOS do GBA está inválida: " + entry.detail() : "";
                return new ConsoleBiosCheck(type, folder, List.copyOf(entries), warn, msg);
            }
            case GBC -> {
                FileEntry entry = inspectSingleBootRom(biosSettings, ConsoleType.GBC, "gbc_bios.bin (2.304 B)", "gbc_bios.bin", 2_304, false);
                entries.add(entry);
                boolean warn = entry.state() == FileState.INVALID;
                String msg = warn ? "A boot ROM do GBC está inválida: " + entry.detail() : "";
                return new ConsoleBiosCheck(type, folder, List.copyOf(entries), warn, msg);
            }
            case N64 -> {
                FileState state;
                String detail;
                try {
                    BootRom pif = BootRom.load(folder.resolve("pif.rom"), 1984);
                    state = pif.status() == BootRom.Status.LOADED ? FileState.FOUND
                            : pif.status() == BootRom.Status.MISSING ? FileState.MISSING : FileState.INVALID;
                    detail = state == FileState.FOUND ? "Encontrado (1.984 B)"
                            : state == FileState.MISSING ? "Opcional — ausente (usando inicialização interna HLE)"
                            : "Tamanho inválido (" + pif.actualBytes() + " B; esperado 1.984 B)";
                } catch (IOException e) {
                    state = FileState.INVALID;
                    detail = "Erro ao ler pif.rom: " + e.getMessage();
                }
                entries.add(new FileEntry("pif.rom (opcional, 1.984 B)", false, state, detail));
                boolean warn = state == FileState.INVALID;
                return new ConsoleBiosCheck(type, folder, List.copyOf(entries), warn,
                        warn ? "PIF ROM do N64 inválida; o console usará a inicialização interna." : "");
            }
            case NDS -> {
                List<String> names = listLowerFileNames(folder);
                boolean hasZip = hasAny(names, "nintendo ds bios and firmware.zip", "ds_bios.zip", "nds_bios.zip");
                boolean hasLegacyRar = names.contains("nintendo ds bios and firmware.rar");
                boolean hasB7 = hasAny(names, "bios7.bin", "biosnds7.rom") || hasZip;
                boolean hasB9 = hasAny(names, "bios9.bin", "biosnds9.rom") || hasZip;
                boolean hasFw = hasAny(names, "firmware.bin") || hasZip;
                String missingHint = hasLegacyRar
                        ? "Ausente — extraia do .rar ou compacte em .zip (pacotes .rar não são suportados)"
                        : "Ausente";
                entries.add(new FileEntry("bios7.bin (16 KiB)", true,
                        hasB7 ? FileState.FOUND : FileState.MISSING,
                        hasB7 ? (hasZip && !hasAny(names, "bios7.bin", "biosnds7.rom") ? "Via pacote ZIP do DS" : "Encontrado") : missingHint));
                entries.add(new FileEntry("bios9.bin (4 KiB)", true,
                        hasB9 ? FileState.FOUND : FileState.MISSING,
                        hasB9 ? (hasZip && !hasAny(names, "bios9.bin", "biosnds9.rom") ? "Via pacote ZIP do DS" : "Encontrado") : missingHint));
                entries.add(new FileEntry("firmware.bin (256 KiB)", true,
                        hasFw ? FileState.FOUND : FileState.MISSING,
                        hasFw ? (hasZip && !hasAny(names, "firmware.bin") ? "Via pacote ZIP do DS" : "Encontrado") : missingHint));
                boolean missing = !(hasB7 && hasB9 && hasFw);
                String warn = missing
                        ? (hasLegacyRar
                        ? "Pacotes .rar não são suportados: extraia bios7.bin, bios9.bin e firmware.bin em " + folder + " (ou compacte em .zip)."
                        : "Faltam arquivos de BIOS/firmware do Nintendo DS em " + folder + ".")
                        : "";
                return new ConsoleBiosCheck(type, folder, List.copyOf(entries), missing, warn);
            }
            case GAMECUBE -> {
                GameCubeFirmware gc = GameCubeFirmware.inspect(folder);
                boolean hasIpl = gc.hasAnyIpl();
                boolean hasDsp = gc.hasDspRoms();
                boolean anyInvalid = java.util.Arrays.stream(GameCubeFirmware.Region.values())
                        .anyMatch(r -> gc.entry(r).status() == GameCubeFirmware.Status.INVALID);
                entries.add(new FileEntry("IPL.bin (USA/EUR/JAP ou GCN_BIOS.zip)", true,
                        hasIpl ? FileState.FOUND : anyInvalid ? FileState.INVALID : FileState.MISSING,
                        hasIpl ? "Encontrado" : anyInvalid ? "Arquivo IPL inválido" : "Ausente (HLE básico sem menu IPL)"));
                entries.add(new FileEntry("dsp_rom.bin + dsp_coef.bin (opcional)", false,
                        hasDsp ? FileState.FOUND : FileState.MISSING,
                        hasDsp ? "Encontrado" : "Opcional — ausente (usa DSP HLE)"));
                boolean warn = !hasIpl;
                String msg = warn
                        ? "BIOS do GameCube (IPL.bin / GCN_BIOS.zip) ausente em " + folder + "."
                        : "";
                return new ConsoleBiosCheck(type, folder, List.copyOf(entries), warn, msg);
            }
            case N3DS -> {
                N3dsFirmware n3ds = N3dsFirmware.inspect(folder);
                FileState b9 = mapN3dsStatus(n3ds.boot9Item().status());
                FileState keys = mapN3dsStatus(n3ds.keysItem().status());
                FileState font = mapN3dsStatus(n3ds.sharedFontItem().status());
                entries.add(new FileEntry("boot9.bin (ou 3ds.zip)", true, b9,
                        b9 == FileState.FOUND ? "Encontrado" : n3ds.boot9Item().detail()));
                entries.add(new FileEntry("aes_keys.txt", true, keys,
                        keys == FileState.FOUND ? "Encontrado" : n3ds.keysItem().detail()));
                entries.add(new FileEntry("shared_font.bin (ou CTRPF-SP.zip)", true, font,
                        font == FileState.FOUND ? "Encontrado" : n3ds.sharedFontItem().detail()));
                boolean missing = b9 != FileState.FOUND || keys != FileState.FOUND || font != FileState.FOUND;
                String msg = missing
                        ? "Faltam arquivos de BIOS/chaves do Nintendo 3DS em " + folder + "."
                        : "";
                return new ConsoleBiosCheck(type, folder, List.copyOf(entries), missing, msg);
            }
        }
        return new ConsoleBiosCheck(type, folder, List.of(), false, "");
    }

    static boolean shouldPromptFirstRun(BiosSettings biosSettings, DesktopSettings settings, ConsoleType type) {
        if (type == null || (type != ConsoleType.NDS && type != ConsoleType.GAMECUBE && type != ConsoleType.N3DS)) {
            return false;
        }
        if (settings != null && settings.flag(firstRunDismissKey(type), false)) {
            return false;
        }
        return inspectConsole(biosSettings, type).needsAttention();
    }

    /**
     * Opens the friendly first-run BIOS assistant for a console that needs BIOS/keys.
     * Returns {@code true} if the user selected a new BIOS folder (caller should reload the ROM).
     */
    static boolean showFirstRunIfNeeded(JFrame owner, BiosSettings biosSettings, DesktopSettings settings,
                                        ConsoleType type) {
        if (!shouldPromptFirstRun(biosSettings, settings, type)) {
            return false;
        }
        return showForConsole(owner, biosSettings, settings, type, true);
    }

    static void show(JFrame owner, BiosSettings biosSettings) {
        show(owner, biosSettings, null);
    }

    static void show(JFrame owner, BiosSettings biosSettings, Runnable onFolderChanged) {
        JDialog dialog = new JDialog(owner, UiText.text("Assistente de BIOS e chaves"), true);
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));

        JTextArea area = new JTextArea(buildReport(biosSettings), 22, 70);
        area.setEditable(false);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        root.add(new JScrollPane(area), BorderLayout.CENTER);

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JButton selectFolder = new JButton(UiText.text("Selecionar pasta da BIOS…"));
        selectFolder.addActionListener(e -> {
            Path chosen = chooseBiosFolder(dialog, biosSettings, ConsoleType.NDS);
            if (chosen != null) {
                try {
                    biosSettings.selectSharedFolder(chosen);
                    area.setText(buildReport(biosSettings));
                    if (onFolderChanged != null) onFolderChanged.run();
                } catch (IOException ex) {
                    JOptionPane.showMessageDialog(dialog, ex.getMessage(),
                            UiText.text("Não foi possível salvar a pasta da BIOS"), JOptionPane.ERROR_MESSAGE);
                }
            }
        });
        JButton refresh = new JButton(UiText.text("Atualizar"));
        refresh.addActionListener(e -> area.setText(buildReport(biosSettings)));
        JButton copy = new JButton(UiText.text("Copiar relatório"));
        copy.addActionListener(e -> Toolkit.getDefaultToolkit().getSystemClipboard()
                .setContents(new StringSelection(area.getText()), null));
        JButton close = new JButton(UiText.text("Fechar"));
        close.addActionListener(e -> dialog.dispose());
        actions.add(selectFolder);
        actions.add(refresh);
        actions.add(copy);
        actions.add(close);
        root.add(actions, BorderLayout.SOUTH);

        dialog.setContentPane(root);
        dialog.pack();
        dialog.setLocationRelativeTo(owner);
        dialog.setVisible(true);
    }

    static boolean showForConsole(JFrame owner, BiosSettings biosSettings, DesktopSettings settings,
                                  ConsoleType type, boolean firstRun) {
        final boolean[] folderChanged = {false};
        JDialog dialog = new JDialog(owner, UiText.text("Assistente de BIOS e chaves") + " — " + type.displayName(), true);
        JPanel root = new JPanel(new BorderLayout(8, 10));
        root.setBorder(BorderFactory.createEmptyBorder(14, 16, 12, 16));

        JLabel intro = new JLabel(UiText.text(
                "Para rodar jogos de " + type.displayName() + " com maior compatibilidade, coloque os arquivos abaixo na pasta BIOS:"));
        root.add(intro, BorderLayout.NORTH);

        JTextArea area = new JTextArea(formatConsoleChecklist(inspectConsole(biosSettings, type)), 12, 64);
        area.setEditable(false);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        root.add(new JScrollPane(area), BorderLayout.CENTER);

        JPanel south = new JPanel(new BorderLayout(8, 6));
        JCheckBox dontShowAgain = new JCheckBox(UiText.text("Não mostrar novamente para este console"),
                settings != null && settings.flag(firstRunDismissKey(type), false));
        if (firstRun && settings != null) {
            south.add(dontShowAgain, BorderLayout.WEST);
        }

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JButton selectFolder = new JButton(UiText.text("Selecionar pasta da BIOS…"));
        selectFolder.addActionListener(e -> {
            Path chosen = chooseBiosFolder(dialog, biosSettings, type);
            if (chosen != null) {
                try {
                    if (type.experimental()) {
                        biosSettings.select(type, chosen);
                    } else {
                        biosSettings.selectSharedFolder(chosen);
                    }
                    folderChanged[0] = true;
                    ConsoleBiosCheck refreshed = inspectConsole(biosSettings, type);
                    area.setText(formatConsoleChecklist(refreshed));
                    if (!refreshed.needsAttention()) {
                        dialog.dispose();
                    }
                } catch (IOException ex) {
                    JOptionPane.showMessageDialog(dialog, ex.getMessage(),
                            UiText.text("Não foi possível salvar a pasta da BIOS"), JOptionPane.ERROR_MESSAGE);
                }
            }
        });
        JButton continueBtn = new JButton(UiText.text(firstRun ? "Continuar mesmo assim" : "Fechar"));
        continueBtn.addActionListener(e -> dialog.dispose());
        actions.add(selectFolder);
        actions.add(continueBtn);
        south.add(actions, BorderLayout.EAST);
        root.add(south, BorderLayout.SOUTH);

        dialog.setContentPane(root);
        dialog.pack();
        dialog.setLocationRelativeTo(owner);
        dialog.setVisible(true);

        if (firstRun && settings != null && dontShowAgain.isSelected()) {
            settings.set(firstRunDismissKey(type), true);
        }
        return folderChanged[0];
    }

    static String formatConsoleChecklist(ConsoleBiosCheck check) {
        StringBuilder sb = new StringBuilder();
        sb.append("Console: ").append(consoleLabel(check.consoleType())).append("\n");
        sb.append("Pasta esperada: ").append(check.expectedFolder()).append("\n\n");
        sb.append("Arquivos necessários e encontrados:\n");
        if (check.files().isEmpty()) {
            sb.append("  • Este console não precisa de arquivos de BIOS.\n");
        } else {
            for (FileEntry file : check.files()) {
                String icon = switch (file.state()) {
                    case FOUND -> "[✓ Encontrado]";
                    case MISSING -> file.required() ? "[✗ Ausente]" : "[○ Opcional]";
                    case INVALID -> "[⚠ Inválido]";
                };
                sb.append("  ").append(icon).append(' ').append(file.name())
                        .append(" — ").append(file.detail()).append('\n');
            }
        }
        if (check.needsAttention()) {
            sb.append("\nDica: clique em \"Selecionar pasta da BIOS…\" para apontar a pasta onde você salvou seus arquivos.");
        }
        return sb.toString();
    }

    static String buildReport(BiosSettings biosSettings) {
        StringBuilder sb = new StringBuilder();
        sb.append("TouEmu — Assistente de BIOS e chaves\n");
        sb.append("Nenhuma BIOS, chave ou ROM é incluída nos instaladores ou no repositório Git.\n\n");
        for (ConsoleType type : ConsoleType.values()) {
            ConsoleBiosCheck check = inspectConsole(biosSettings, type);
            sb.append("[").append(consoleLabel(type)).append("]\n");
            if (type == ConsoleType.NES) {
                sb.append("  Não exige BIOS (inicializa diretamente pelo cartucho).\n\n");
                continue;
            }
            sb.append("  Pasta esperada: ").append(check.expectedFolder()).append("\n");
            for (FileEntry f : check.files()) {
                String badge = switch (f.state()) {
                    case FOUND -> "Encontrado";
                    case MISSING -> f.required() ? "Ausente" : "Opcional (ausente)";
                    case INVALID -> "Inválido";
                };
                sb.append("  - ").append(f.name()).append(": ").append(badge);
                if (!f.detail().isBlank() && !f.detail().equalsIgnoreCase(badge)) {
                    sb.append(" — ").append(f.detail());
                }
                sb.append("\n");
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    private static String consoleLabel(ConsoleType type) {
        return switch (type) {
            case GBA -> "Game Boy Advance (GBA)";
            case GBC -> "Game Boy / Color (GB/GBC)";
            case NES -> "Nintendo Entertainment System (NES)";
            case NDS -> "Nintendo DS";
            case N64 -> "Nintendo 64";
            case GAMECUBE -> "Nintendo GameCube";
            case N3DS -> "Nintendo 3DS";
        };
    }

    private static Path chooseBiosFolder(JDialog parent, BiosSettings biosSettings, ConsoleType type) {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle(UiText.text("Selecionar pasta da BIOS"));
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        try {
            Path current = biosSettings.expectedDirectory(type);
            if (current != null && Files.isDirectory(current)) {
                chooser.setCurrentDirectory(current.toFile());
            } else if (current != null && current.getParent() != null && Files.isDirectory(current.getParent())) {
                chooser.setCurrentDirectory(current.getParent().toFile());
            }
        } catch (IOException ignored) { }
        return chooser.showOpenDialog(parent) == JFileChooser.APPROVE_OPTION
                ? chooser.getSelectedFile().toPath()
                : null;
    }

    private static FileEntry inspectSingleBootRom(BiosSettings biosSettings, ConsoleType type,
                                                  String label, String entryName, int expectedBytes, boolean required) {
        try {
            Path path = biosSettings.pathFor(type);
            BootRom boot = BootRom.load(path, entryName, expectedBytes);
            return switch (boot.status()) {
                case LOADED -> new FileEntry(label, required, FileState.FOUND, path.getFileName().toString());
                case MISSING -> new FileEntry(label, required, FileState.MISSING, "Opcional — usa inicialização direta");
                case INVALID_SIZE -> new FileEntry(label, required, FileState.INVALID,
                        "Tamanho " + boot.actualBytes() + " B (esperado " + expectedBytes + " B)");
                case INVALID_ARCHIVE -> new FileEntry(label, required, FileState.INVALID, "ZIP de BIOS inválido");
                case INVALID_CONTENT -> new FileEntry(label, required, FileState.INVALID, "Arquivo inválido");
                case NOT_REQUIRED -> new FileEntry(label, required, FileState.FOUND, "Dispensado");
            };
        } catch (IOException e) {
            return new FileEntry(label, required, FileState.INVALID, e.getMessage());
        }
    }

    private static List<String> listLowerFileNames(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) return List.of();
        try (var stream = Files.list(dir)) {
            return stream.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString().toLowerCase(Locale.ROOT))
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static FileState mapN3dsStatus(N3dsFirmware.Status status) {
        return switch (status) {
            case LOADED -> FileState.FOUND;
            case INVALID -> FileState.INVALID;
            case PARTIAL, MISSING -> FileState.MISSING;
        };
    }

    private static boolean hasAny(List<String> names, String... targets) {
        for (String t : targets) {
            if (names.contains(t)) return true;
        }
        return false;
    }
}
