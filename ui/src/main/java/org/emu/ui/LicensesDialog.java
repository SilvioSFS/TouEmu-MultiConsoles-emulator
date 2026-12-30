// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.AppInfo;

import javax.swing.BorderFactory;
import javax.swing.DefaultListCellRenderer;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTextArea;
import javax.swing.ListSelectionModel;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * In-app license viewer ({@code Ajuda → Licenças…}) listing TouEmu (MIT) and every bundled
 * third-party component with its SPDX license identifier and full embedded license notice.
 */
final class LicensesDialog {
    record Entry(String name, String spdx, String role, String resourcePath, String fallbackNotice) {
        String label() {
            return name + " (" + spdx + ")";
        }
    }

    private static final List<Entry> ENTRIES = List.of(
            new Entry("TouEmu", "MIT",
                    "Emulador principal, núcleos DS/N64/GameCube/3DS, ponte Vulkan (touemu_vk) e interface",
                    "META-INF/licenses/LICENSE",
                    "MIT License — Copyright (c) 2026 SilvioSFS"),
            new Entry("Avisos de Terceiros (Resumo completo)", "Várias",
                    "Inventário completo por plataforma (Linux, Windows e Android) e obrigações legais",
                    "META-INF/THIRD-PARTY-NOTICES.md",
                    "Consulte THIRD-PARTY-NOTICES.md na pasta de instalação ou no repositório."),
            new Entry("mGBA 0.10.5", "MPL-2.0",
                    "Núcleo nativo de Game Boy Advance e Game Boy / Color (biblioteca nativa touemu_mgba)",
                    "META-INF/licenses/mGBA.txt",
                    "Mozilla Public License Version 2.0 — https://github.com/mgba-emu/mgba/tree/0.10.5"),
            new Entry("blip_buf", "LGPL-2.1",
                    "Síntese/band-limiting de áudio embutida no mGBA 0.10.5 (touemu_mgba)",
                    "META-INF/licenses/blip_buf.txt",
                    "GNU Lesser General Public License Version 2.1 — Copyright (C) 2003–2009 Shay Green"),
            new Entry("inih", "BSD-3-Clause",
                    "Leitor INI embutido no mGBA 0.10.5 (touemu_mgba)",
                    "META-INF/licenses/inih.txt",
                    "BSD-3-Clause — Copyright (c) 2009 Ben Hoyt"),
            new Entry("binjnes", "MIT",
                    "Núcleo nativo de Nintendo Entertainment System (biblioteca nativa touemu_nes)",
                    "META-INF/licenses/binjnes.txt",
                    "MIT License — Copyright 2021 Ben Smith — https://github.com/binji/binjnes"),
            new Entry("LWJGL 3.4.3", "BSD-3-Clause",
                    "Bindings OpenGL, Vulkan, GLFW, SDL3, VMA e shaderc (somente desktop)",
                    "META-INF/licenses/LWJGL.txt",
                    "BSD-3-Clause — Lightweight Java Game Library (https://www.lwjgl.org/)"),
            new Entry("GLFW", "Zlib",
                    "Contextos OpenGL/Vulkan offscreen e janela Vulkan direta (via LWJGL, somente desktop)",
                    "META-INF/licenses/GLFW.txt",
                    "zlib/libpng License — GLFW"),
            new Entry("SDL3", "Zlib",
                    "Leitura de controles/gamepads USB e Bluetooth (via LWJGL, somente desktop)",
                    "META-INF/licenses/SDL3.txt",
                    "zlib License — Simple DirectMedia Layer (https://libsdl.org/)"),
            new Entry("Vulkan Memory Allocator (VMA)", "MIT",
                    "Gerenciamento de memória GPU Vulkan (via LWJGL, somente desktop)",
                    "META-INF/licenses/VMA.txt",
                    "MIT License — Advanced Micro Devices, Inc."),
            new Entry("shaderc / glslang / SPIRV-Tools", "Apache-2.0",
                    "Compilação GLSL 450 → SPIR-V em processo (via LWJGL, somente desktop)",
                    "META-INF/licenses/shaderc.txt",
                    "Apache License 2.0 (com glslang sob BSD-3-Clause/MIT) — Google LLC & Khronos Group"),
            new Entry("libffi", "MIT",
                    "Interface de chamadas estrangeiras nativa (via LWJGL, somente desktop)",
                    "META-INF/licenses/libffi.txt",
                    "MIT License — libffi"),
            new Entry("liburing", "MIT",
                    "I/O assíncrono Linux (via LWJGL, somente Linux)",
                    "META-INF/licenses/liburing.txt",
                    "MIT License — Copyright 2020 Jens Axboe"),
            new Entry("Jackson Core 2.21.6", "Apache-2.0",
                    "Leitura e escrita de temas em JSON (inclui FastDoubleParser e Schubfach sob MIT; somente desktop)",
                    "META-INF/LICENSE",
                    "Apache License 2.0 — FasterXML Jackson Core (https://github.com/FasterXML/jackson-core)\n"
                            + "Subcomponentes embutidos: FastDoubleParser (MIT) e Schubfach (MIT)."),
            new Entry("Pixelify Sans", "OFL-1.1",
                    "Fonte tipográfica retrô da interface desktop",
                    "org/emu/ui/font/OFL.txt",
                    "SIL Open Font License Version 1.1 — Pixelify Sans Project Authors"),
            new Entry("Runtime Java (Eclipse Temurin OpenJDK)", "GPL-2.0-with-classpath-exception",
                    "Runtime JRE embarcado nos instaladores .deb e .exe pelo jpackage (ver pasta runtime/legal/)",
                    null,
                    "GNU General Public License Version 2.0 with the Classpath Exception\n\n"
                            + "Os instaladores desktop (.deb e .exe) embarcam um runtime mínimo Eclipse Temurin "
                            + "OpenJDK gerado pelo jpackage. Os avisos integrais do OpenJDK ficam na pasta "
                            + "runtime/legal/ da instalação. Graças à Classpath Exception, o código próprio do "
                            + "TouEmu permanece sob licença MIT.")
    );

    private LicensesDialog() { }

    static List<Entry> entries() {
        return ENTRIES;
    }

    static String loadText(Entry entry) {
        StringBuilder header = new StringBuilder();
        header.append(entry.name()).append(" — ").append(entry.spdx()).append('\n');
        header.append(entry.role()).append('\n');
        header.append("========================================================================\n\n");

        if (entry.resourcePath() != null) {
            String body = readClasspathResource(entry.resourcePath());
            if (body != null && !body.isBlank()) {
                return header.append(body).toString();
            }
        }
        return header.append(entry.fallbackNotice()).toString();
    }

    static String buildSummaryText() {
        StringBuilder sb = new StringBuilder();
        sb.append(AppInfo.NAME).append(" — ").append(AppInfo.SLOGAN).append('\n');
        sb.append("Código próprio sob Licença MIT (SPDX: MIT, Copyright (c) 2026 SilvioSFS).\n");
        sb.append("Nenhuma ROM, BIOS, chave ou firmware proprietário é incluído neste aplicativo.\n\n");
        for (Entry e : ENTRIES) {
            sb.append("- ").append(e.name()).append(" [").append(e.spdx()).append("]: ").append(e.role()).append('\n');
        }
        return sb.toString();
    }

    static void show(JFrame owner) {
        JDialog dialog = new JDialog(owner, UiText.text("Licenças"), true);
        JPanel root = new JPanel(new BorderLayout(10, 10));
        root.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));

        JLabel intro = new JLabel("<html><b>" + AppInfo.NAME + "</b> — Licença MIT (Copyright © 2026 SilvioSFS). "
                + "Componentes de terceiros mantêm suas próprias licenças. "
                + "Nenhuma BIOS, ROM, chave ou firmware é incluído no aplicativo.</html>");
        root.add(intro, BorderLayout.NORTH);

        JList<Entry> list = new JList<>(ENTRIES.toArray(Entry[]::new));
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setCellRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> l, Object value, int index,
                                                          boolean isSelected, boolean cellHasFocus) {
                super.getListCellRendererComponent(l, value, index, isSelected, cellHasFocus);
                if (value instanceof Entry e) {
                    setText(e.label());
                }
                return this;
            }
        });

        JTextArea textArea = new JTextArea(24, 72);
        textArea.setEditable(false);
        textArea.setLineWrap(true);
        textArea.setWrapStyleWord(true);
        textArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));

        list.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                Entry selected = list.getSelectedValue();
                if (selected != null) {
                    textArea.setText(loadText(selected));
                    textArea.setCaretPosition(0);
                }
            }
        });
        list.setSelectedIndex(0);

        JScrollPane leftScroll = new JScrollPane(list);
        leftScroll.setPreferredSize(new Dimension(280, 420));
        JScrollPane rightScroll = new JScrollPane(textArea);
        rightScroll.setPreferredSize(new Dimension(560, 420));

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftScroll, rightScroll);
        split.setDividerLocation(290);
        split.setResizeWeight(0.32);
        root.add(split, BorderLayout.CENTER);

        JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JLabel copied = new JLabel("");
        JButton copyBtn = new JButton(UiText.text("Copiar texto"));
        copyBtn.addActionListener(e -> {
            String content = textArea.getText();
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(content), null);
            copied.setText(UiText.text("Texto copiado para a área de transferência."));
        });
        JButton closeBtn = new JButton(UiText.text("Fechar"));
        closeBtn.addActionListener(e -> dialog.dispose());
        footer.add(copied);
        footer.add(copyBtn);
        footer.add(closeBtn);
        root.add(footer, BorderLayout.SOUTH);

        dialog.setContentPane(root);
        dialog.pack();
        dialog.setMinimumSize(new Dimension(700, 460));
        dialog.setLocationRelativeTo(owner);
        dialog.setVisible(true);
    }

    private static String readClasspathResource(String resourcePath) {
        ClassLoader cl = LicensesDialog.class.getClassLoader();
        try (InputStream in = cl.getResourceAsStream(resourcePath)) {
            if (in == null) return null;
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }
}
