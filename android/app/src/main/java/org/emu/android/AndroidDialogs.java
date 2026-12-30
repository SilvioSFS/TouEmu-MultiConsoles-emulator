// SPDX-License-Identifier: MIT
package org.emu.android;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.emu.core.Audio;
import org.emu.core.AppInfo;
import org.emu.core.ConsoleType;
import org.emu.core.GraphicsQuality;
import org.emu.core.Input;
import org.emu.core.NativeVulkan;
import org.emu.n3ds.Pica200Gpu;
import org.emu.n64.N64Console;
import org.emu.n64.N64Controller;

import java.io.IOException;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;

/**
 * Modular Material AlertDialog screens for Android, providing full desktop menu parity:
 * File/Library/BIOS, Emulation/SaveStates/Cheats/Speed/Multiplayer/Netplay, Controls/Diagnostics/Wizard,
 * Audio, Display/Capture/DS/N64, Performance, Per-console Themes and Language.
 */
final class AndroidDialogs {
    private static final DateTimeFormatter SLOT_TIME =
            DateTimeFormatter.ofPattern("dd/MM HH:mm:ss", Locale.ROOT).withZone(ZoneId.systemDefault());

    private final MainActivity activity;
    private final GameSession game;
    private final AndroidGamepadRegistry pads;

    AndroidDialogs(MainActivity activity, GameSession game, AndroidGamepadRegistry pads) {
        this.activity = activity;
        this.game = game;
        this.pads = pads;
    }

    void showMainMenu() {
        String[] sections = {
                AndroidText.text("Arquivo") + " (ROM, Biblioteca, Recentes, BIOS)",
                AndroidText.text("Emulação") + " (Pausa, Reset, Estados, Trapaças, Velocidade, Multiplayer)",
                AndroidText.text("Controles") + " (Diagnóstico, Mapear, Jogadores 1–4, Zonas mortas, Vibração)",
                AndroidText.text("Áudio") + " (Volume, Mudo, Taxa, Canais)",
                AndroidText.text("Tela") + " (Filtros, Proporção, Captura, DS, N64)",
                AndroidText.text("Preferências") + " (Desempenho, Estado automático, Temas, Idioma)",
                AndroidText.text("Licenças"),
                AndroidText.text("Sobre")
        };
        new AlertDialog.Builder(activity)
                .setTitle("TouEmu · " + AndroidText.text("Menu"))
                .setItems(sections, (d, which) -> {
                    switch (which) {
                        case 0 -> showFileMenu();
                        case 1 -> showEmulationMenu();
                        case 2 -> showControlsMenu();
                        case 3 -> showAudioMenu();
                        case 4 -> showDisplayMenu();
                        case 5 -> showPreferencesMenu();
                        case 6 -> showLicensesDialog();
                        case 7 -> showAboutDialog();
                    }
                })
                .setNegativeButton(AndroidText.text("Fechar"), null)
                .show();
    }

    // --- 1. Arquivo (ROM, Biblioteca, Recentes, BIOS) ---

    void showFileMenu() {
        String[] items = {
                AndroidText.text("Abrir ROM") + "…",
                AndroidText.text("Biblioteca") + "…",
                AndroidText.text("Recentes") + "…",
                AndroidText.text("BIOS e Firmware") + "…"
        };
        new AlertDialog.Builder(activity)
                .setTitle(AndroidText.text("Arquivo"))
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0 -> activity.launchRomPicker();
                        case 1 -> showLibraryDialog("", null, false);
                        case 2 -> showRecentsDialog();
                        case 3 -> showBiosMenu();
                    }
                })
                .setNegativeButton(AndroidText.text("Fechar"), null)
                .show();
    }

    void showRecentsDialog() {
        List<AndroidLibrary.Entry> recents = game.library.recent();
        if (recents.isEmpty()) {
            toast("Nenhuma ROM aberta recentemente.");
            return;
        }
        int limit = Math.min(12, recents.size());
        String[] labels = new String[limit];
        for (int i = 0; i < limit; i++) {
            AndroidLibrary.Entry e = recents.get(i);
            labels[i] = (e.favorite() ? "★ " : "") + e.name() + " [" + e.console().name() + " · " + e.formattedPlaytime() + "]";
        }
        new AlertDialog.Builder(activity)
                .setTitle(AndroidText.text("Recentes"))
                .setItems(labels, (d, which) -> game.openLibraryEntry(recents.get(which)))
                .setNegativeButton(AndroidText.text("Fechar"), null)
                .show();
    }

    void showLibraryDialog(String initialQuery, ConsoleType filter, boolean favoritesOnly) {
        LinearLayout root = verticalLayout(12);
        EditText search = new EditText(activity);
        search.setHint("Buscar por nome ou console…");
        search.setText(initialQuery);
        root.addView(search);

        LinearLayout filterRow = new LinearLayout(activity);
        Button consoleBtn = new Button(activity);
        consoleBtn.setText("Console: " + (filter == null ? "Todos" : filter.name()));
        Button favBtn = new Button(activity);
        favBtn.setText(favoritesOnly ? "★ Favoritos" : "☆ Todos");
        Button applyBtn = new Button(activity);
        applyBtn.setText("Filtrar");
        filterRow.addView(consoleBtn);
        filterRow.addView(favBtn);
        filterRow.addView(applyBtn);
        root.addView(filterRow);

        List<AndroidLibrary.Entry> list = game.library.query(initialQuery, filter, favoritesOnly);
        ScrollView scroll = new ScrollView(activity);
        LinearLayout itemsBox = verticalLayout(4);
        if (list.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("Nenhum jogo encontrado na biblioteca.\nAbra ROMs para adicioná-las automaticamente.");
            itemsBox.addView(empty);
        } else {
            for (AndroidLibrary.Entry e : list) {
                LinearLayout row = new LinearLayout(activity);
                row.setGravity(Gravity.CENTER_VERTICAL);
                Button play = new Button(activity);
                play.setAllCaps(false);
                play.setText((e.favorite() ? "★ " : "") + e.name() + "\n" + e.consoleLabel() + " · " + e.formattedPlaytime());
                Button star = new Button(activity);
                star.setText(e.favorite() ? "★" : "☆");
                row.addView(play, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
                row.addView(star);
                itemsBox.addView(row);
                play.setTag(e);
                star.setTag(e);
            }
        }
        scroll.addView(itemsBox);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(300)));

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(AndroidText.text("Biblioteca") + " (" + list.size() + ")")
                .setView(root)
                .setNegativeButton(AndroidText.text("Fechar"), null)
                .create();

        for (int i = 0; i < itemsBox.getChildCount(); i++) {
            if (itemsBox.getChildAt(i) instanceof LinearLayout row && row.getChildCount() == 2) {
                AndroidLibrary.Entry e = (AndroidLibrary.Entry) row.getChildAt(0).getTag();
                row.getChildAt(0).setOnClickListener(v -> {
                    dialog.dismiss();
                    game.openLibraryEntry(e);
                });
                row.getChildAt(1).setOnClickListener(v -> {
                    try {
                        game.library.setFavorite(e.id(), !e.favorite());
                    } catch (IOException ignored) { }
                    dialog.dismiss();
                    showLibraryDialog(search.getText().toString(), filter, favoritesOnly);
                });
            }
        }
        consoleBtn.setOnClickListener(v -> {
            ConsoleType[] types = ConsoleType.values();
            String[] names = new String[types.length + 1];
            names[0] = "Todos";
            for (int i = 0; i < types.length; i++) names[i + 1] = types[i].name();
            new AlertDialog.Builder(activity).setTitle("Filtrar console").setItems(names, (d2, idx) -> {
                dialog.dismiss();
                showLibraryDialog(search.getText().toString(), idx == 0 ? null : types[idx - 1], favoritesOnly);
            }).show();
        });
        favBtn.setOnClickListener(v -> {
            dialog.dismiss();
            showLibraryDialog(search.getText().toString(), filter, !favoritesOnly);
        });
        applyBtn.setOnClickListener(v -> {
            dialog.dismiss();
            showLibraryDialog(search.getText().toString(), filter, favoritesOnly);
        });
        dialog.show();
    }

    void showBiosMenu() {
        String[] items = {
                "Importar BIOS do GBA (16 KiB)…",
                "Importar Boot ROM do GBC (2.304 B)…",
                "Importar BIOS/Firmware do DS (.bin ou .zip)…",
                "Importar PIF ROM do N64 (1.984 B)…",
                "Importar BIOS do GameCube (IPL.bin ou GCN_BIOS.zip)…",
                "Importar Chaves/BootROM do 3DS (aes_keys.txt, boot9/11.bin)…",
                "Ver relatório de BIOS / Firmware…"
        };
        new AlertDialog.Builder(activity)
                .setTitle(AndroidText.text("BIOS e Firmware"))
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0 -> activity.launchBiosPicker(ConsoleType.GBA);
                        case 1 -> activity.launchBiosPicker(ConsoleType.GBC);
                        case 2 -> activity.launchBiosPicker(ConsoleType.NDS);
                        case 3 -> activity.launchBiosPicker(ConsoleType.N64);
                        case 4 -> activity.launchBiosPicker(ConsoleType.GAMECUBE);
                        case 5 -> activity.launchBiosPicker(ConsoleType.N3DS);
                        case 6 -> new AlertDialog.Builder(activity)
                                .setTitle("Relatório de BIOS / Firmware")
                                .setMessage(game.biosReport())
                                .setPositiveButton(AndroidText.text("Fechar"), null)
                                .show();
                    }
                })
                .setNegativeButton(AndroidText.text("Fechar"), null)
                .show();
    }

    // --- 2. Emulação (Pausa, Reset, Save States, Cheats, Velocidade/Rewind, Turbo, Multiplayer, Netplay) ---

    void showEmulationMenu() {
        String[] items = {
                game.isPaused() ? AndroidText.text("Continuar") : AndroidText.text("Pausar"),
                AndroidText.text("Resetar"),
                AndroidText.text("Salvar estado rápido"),
                AndroidText.text("Carregar estado rápido"),
                AndroidText.text("Estados salvos (5 slots)") + "…",
                AndroidText.text("Códigos de trapaça") + "…",
                AndroidText.text("Velocidade e Rewind") + " (" + game.currentSpeed().label() + ")…",
                "Turbo A/B (A=" + (game.isTurboA() ? "ON" : "OFF") + ", B=" + (game.isTurboB() ? "ON" : "OFF") + ")…",
                AndroidText.text("Multiplayer local") + "…",
                AndroidText.text("Netplay experimental") + (game.isNetplayActive() ? " [ATIVO]" : "") + "…"
        };
        new AlertDialog.Builder(activity)
                .setTitle(AndroidText.text("Emulação"))
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0 -> game.setPaused(!game.isPaused());
                        case 1 -> game.reset();
                        case 2 -> game.quickSave();
                        case 3 -> game.quickLoad();
                        case 4 -> showSavedStatesDialog();
                        case 5 -> showCheatsDialog();
                        case 6 -> showSpeedAndRewindDialog();
                        case 7 -> showTurboDialog();
                        case 8 -> showMultiplayerMenu();
                        case 9 -> showNetplayMenu();
                    }
                })
                .setNegativeButton(AndroidText.text("Fechar"), null)
                .show();
    }

    void showSavedStatesDialog() {
        if (!game.supportsSnapshots()) {
            toast("Abra uma ROM (fora de link/netplay) para usar estados salvos.");
            return;
        }
        game.inspectSlots(slots -> activity.runOnUiThread(() -> {
            ScrollView scroll = new ScrollView(activity);
            LinearLayout box = verticalLayout(10);
            AlertDialog[] holder = new AlertDialog[1];
            for (int i = 0; i < AndroidStateStore.SLOT_COUNT; i++) {
                int slotNumber = i + 1;
                AndroidStateStore.Slot info = slots[i];
                LinearLayout row = new LinearLayout(activity);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(4), dp(6), dp(4), dp(6));

                ImageView thumb = new ImageView(activity);
                if (info != null && info.thumbnail() != null) {
                    Bitmap bmp = Bitmap.createBitmap(info.thumbnail(),
                            AndroidStateStore.THUMBNAIL_WIDTH, AndroidStateStore.THUMBNAIL_HEIGHT,
                            Bitmap.Config.ARGB_8888);
                    thumb.setImageBitmap(bmp);
                } else {
                    thumb.setBackgroundColor(Color.DKGRAY);
                }
                row.addView(thumb, new LinearLayout.LayoutParams(dp(72), dp(48)));

                TextView label = new TextView(activity);
                label.setPadding(dp(8), 0, dp(8), 0);
                label.setText(info == null
                        ? "Slot " + slotNumber + "\n(vazio)"
                        : "Slot " + slotNumber + "\n" + SLOT_TIME.format(info.timestamp()));
                row.addView(label, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));

                Button saveBtn = new Button(activity);
                saveBtn.setText(AndroidText.text("Salvar"));
                saveBtn.setOnClickListener(v -> {
                    game.saveSlot(slotNumber);
                    if (holder[0] != null) holder[0].dismiss();
                });
                Button loadBtn = new Button(activity);
                loadBtn.setText(AndroidText.text("Carregar"));
                loadBtn.setEnabled(info != null);
                loadBtn.setOnClickListener(v -> {
                    game.loadSlot(slotNumber);
                    if (holder[0] != null) holder[0].dismiss();
                });
                row.addView(saveBtn);
                row.addView(loadBtn);
                box.addView(row);
            }
            scroll.addView(box);
            holder[0] = new AlertDialog.Builder(activity)
                    .setTitle(AndroidText.text("Estados salvos (5 slots)"))
                    .setView(scroll)
                    .setNegativeButton(AndroidText.text("Fechar"), null)
                    .show();
        }));
    }

    void showCheatsDialog() {
        if (!game.hasConsole()) {
            toast("Abra uma ROM antes de configurar trapaças.");
            return;
        }
        game.readCheats(existing -> activity.runOnUiThread(() -> {
            LinearLayout root = verticalLayout(12);
            TextView hint = new TextView(activity);
            ConsoleType t = game.activeType();
            hint.setText(switch (t) {
                case GBA -> "Um código por linha (GameShark / CodeBreaker, ex.: 02000000 0063)";
                case GBC -> "Um código por linha (GameShark / Game Genie, ex.: 016300C0)";
                case NES -> "Um código Game Genie por linha (6 ou 8 letras)";
                case NDS -> "Um código RAM por linha (ex.: 22000000 00000063)";
                case N64 -> "Um código RAM por linha (ex.: 80000100 0063)";
                case GAMECUBE -> "Um código Gecko/AR por linha (ex.: 04000100 00000063)";
                case N3DS -> "Um código Gateway/AR por linha (ex.: 00100100 00000063)";
            });
            EditText editor = new EditText(activity);
            editor.setMinLines(5);
            editor.setGravity(Gravity.TOP | Gravity.START);
            editor.setTypeface(Typeface.MONOSPACE);
            editor.setText(existing);
            root.addView(hint);
            root.addView(editor);
            new AlertDialog.Builder(activity)
                    .setTitle(AndroidText.text("Códigos de trapaça") + " (" + t + ")")
                    .setView(root)
                    .setPositiveButton("Aplicar", (d, w) -> game.updateCheats(editor.getText().toString()))
                    .setNeutralButton("Limpar", (d, w) -> game.updateCheats(""))
                    .setNegativeButton(AndroidText.text("Cancelar"), null)
                    .show();
        }));
    }

    void showSpeedAndRewindDialog() {
        AndroidSpeed[] options = {
                AndroidSpeed.SLOW, AndroidSpeed.NORMAL, AndroidSpeed.FAST_2,
                AndroidSpeed.FAST_4, AndroidSpeed.FAST_8, AndroidSpeed.UNLIMITED
        };
        String[] labels = new String[options.length + 2];
        for (int i = 0; i < options.length; i++) {
            labels[i] = (game.currentSpeed() == options[i] ? "● " : "○ ") + options[i].label();
        }
        int mib = game.settings.number("rewind.mib", AndroidRewind.DEFAULT_MIB, 0, 64);
        labels[options.length] = "Memória do Rewind: " + (mib == 0 ? "Desligado" : mib + " MiB");
        labels[options.length + 1] = game.currentSpeed() == AndroidSpeed.REWIND ? "Parar Rewind" : "Iniciar Rewind";

        new AlertDialog.Builder(activity)
                .setTitle(AndroidText.text("Velocidade e Rewind"))
                .setItems(labels, (d, which) -> {
                    if (which < options.length) {
                        game.setSpeed(options[which]);
                    } else if (which == options.length) {
                        int[] budgets = {0, 16, 32, 64};
                        String[] bLabels = {"Desligado (0 MiB)", "16 MiB", "32 MiB (padrão)", "64 MiB"};
                        new AlertDialog.Builder(activity)
                                .setTitle("Memória do Rewind")
                                .setItems(bLabels, (d2, bIdx) -> game.setRewindLimit(budgets[bIdx]))
                                .show();
                    } else {
                        game.setRewinding(game.currentSpeed() != AndroidSpeed.REWIND);
                    }
                })
                .setNegativeButton(AndroidText.text("Fechar"), null)
                .show();
    }

    void showTurboDialog() {
        boolean[] checked = {game.isTurboA(), game.isTurboB()};
        new AlertDialog.Builder(activity)
                .setTitle("Botões Turbo (12 Hz)")
                .setMultiChoiceItems(new String[]{"Turbo A", "Turbo B"}, checked, (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("OK", (d, w) -> game.setTurbo(checked[0], checked[1]))
                .setNegativeButton(AndroidText.text("Cancelar"), null)
                .show();
    }

    void showMultiplayerMenu() {
        String[] items = {
                AndroidText.text("Atribuir jogadores (1–4)") + "…",
                "Abrir 2º cartucho (Cabo Link GBA/GBC ou DS sem fio)…",
                "Encerrar cabo link / 2º DS"
        };
        new AlertDialog.Builder(activity)
                .setTitle(AndroidText.text("Multiplayer local"))
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0 -> showPlayerAssignmentDialog();
                        case 1 -> activity.launchLinkRomPicker();
                        case 2 -> game.disconnectLink();
                    }
                })
                .setNegativeButton(AndroidText.text("Fechar"), null)
                .show();
    }

    void showNetplayMenu() {
        String[] items = {
                "Criar sala (Anfitrião)…",
                "Entrar por IP…",
                "Sair da sala"
        };
        new AlertDialog.Builder(activity)
                .setTitle(AndroidText.text("Netplay experimental"))
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0 -> showHostNetplayDialog();
                        case 1 -> showJoinNetplayDialog();
                        case 2 -> game.leaveNetplay();
                    }
                })
                .setNegativeButton(AndroidText.text("Fechar"), null)
                .show();
    }

    private void showHostNetplayDialog() {
        LinearLayout root = verticalLayout(12);
        EditText portInput = new EditText(activity);
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        portInput.setHint("Porta TCP");
        portInput.setText(Integer.toString(AndroidNetplay.DEFAULT_PORT));
        EditText delayInput = new EditText(activity);
        delayInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        delayInput.setHint("Atraso em quadros (0–12)");
        delayInput.setText("2");
        root.addView(labeled("Porta TCP:", portInput));
        root.addView(labeled("Atraso (quadros):", delayInput));
        new AlertDialog.Builder(activity)
                .setTitle("Criar sala de Netplay")
                .setView(root)
                .setPositiveButton("Criar", (d, w) -> {
                    int port = parseIntOr(portInput.getText().toString(), AndroidNetplay.DEFAULT_PORT);
                    int delay = parseIntOr(delayInput.getText().toString(), 2);
                    game.hostNetplay(port, delay);
                })
                .setNegativeButton(AndroidText.text("Cancelar"), null)
                .show();
    }

    private void showJoinNetplayDialog() {
        LinearLayout root = verticalLayout(12);
        EditText ipInput = new EditText(activity);
        ipInput.setHint("Ex.: 192.168.0.10");
        ipInput.setText(game.settings.text("netplay.lastIp", ""));
        EditText portInput = new EditText(activity);
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        portInput.setText(Integer.toString(AndroidNetplay.DEFAULT_PORT));
        root.addView(labeled("Endereço IP:", ipInput));
        root.addView(labeled("Porta TCP:", portInput));
        new AlertDialog.Builder(activity)
                .setTitle("Entrar em sala de Netplay")
                .setView(root)
                .setPositiveButton("Conectar", (d, w) -> {
                    String ip = ipInput.getText().toString().trim();
                    int port = parseIntOr(portInput.getText().toString(), AndroidNetplay.DEFAULT_PORT);
                    game.settings.set("netplay.lastIp", ip);
                    game.joinNetplay(ip, port, 2);
                })
                .setNegativeButton(AndroidText.text("Cancelar"), null)
                .show();
    }

    // --- 3. Controles (Diagnóstico, Mapear controle, Jogadores 1–4, Zonas mortas, Vibração, Toque) ---

    void showControlsMenu() {
        String[] items = {
                AndroidText.text("Diagnóstico do controle") + " (tempo real + copiar)…",
                AndroidText.text("Mapear controle") + " (assistente passo a passo)…",
                AndroidText.text("Atribuir jogadores (1–4)") + "…",
                "Zonas mortas, gatilhos e vibração…",
                "Controles virtuais na tela…"
        };
        new AlertDialog.Builder(activity)
                .setTitle(AndroidText.text("Controles"))
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0 -> showGamepadDiagnosticsDialog();
                        case 1 -> pickDeviceForWizard();
                        case 2 -> showPlayerAssignmentDialog();
                        case 3 -> showAnalogAndVibrationDialog();
                        case 4 -> showTouchOverlaySettingsDialog();
                    }
                })
                .setNegativeButton(AndroidText.text("Fechar"), null)
                .show();
    }

    void showGamepadDiagnosticsDialog() {
        activity.refreshConnectedGamepads();
        ScrollView scroll = new ScrollView(activity);
        TextView report = new TextView(activity);
        report.setTypeface(Typeface.MONOSPACE);
        report.setPadding(dp(12), dp(12), dp(12), dp(12));
        report.setTextSize(12);
        report.setText(pads.diagnosticReport(game.activeType()));
        scroll.addView(report);

        Handler handler = new Handler(Looper.getMainLooper());
        Runnable[] ticker = new Runnable[1];
        ticker[0] = () -> {
            activity.refreshConnectedGamepads();
            report.setText(pads.diagnosticReport(game.activeType()));
            handler.postDelayed(ticker[0], 120);
        };

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(AndroidText.text("Diagnóstico do controle"))
                .setView(scroll)
                .setPositiveButton(AndroidText.text("Copiar relatório"), (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("TouEmu Controles", pads.diagnosticReport(game.activeType())));
                        toast("Relatório copiado para a área de transferência.");
                    }
                })
                .setNegativeButton(AndroidText.text("Fechar"), null)
                .create();
        dialog.setOnDismissListener(d -> handler.removeCallbacks(ticker[0]));
        dialog.show();
        handler.postDelayed(ticker[0], 120);
    }

    void pickDeviceForWizard() {
        activity.refreshConnectedGamepads();
        List<AndroidGamepadRegistry.DeviceInfo> devices = pads.connectedDevices();
        if (devices.isEmpty()) {
            toast("Conecte um controle Bluetooth/USB e pressione qualquer botão primeiro.");
            return;
        }
        if (devices.size() == 1) {
            showMappingWizardDialog(devices.get(0));
            return;
        }
        String[] labels = new String[devices.size()];
        for (int i = 0; i < devices.size(); i++) {
            AndroidGamepadRegistry.DeviceInfo d = devices.get(i);
            labels[i] = d.name + " [" + d.kind.label + " · J" + d.player + "]";
        }
        new AlertDialog.Builder(activity)
                .setTitle("Escolher controle para mapear")
                .setItems(labels, (dlg, idx) -> showMappingWizardDialog(devices.get(idx)))
                .setNegativeButton(AndroidText.text("Cancelar"), null)
                .show();
    }

    void showMappingWizardDialog(AndroidGamepadRegistry.DeviceInfo target) {
        ConsoleType active = game.activeType();
        List<Input.Button> steps = AndroidGamepadRegistry.wizardSteps(active);
        EnumMap<Input.Button, Integer> mapping = new EnumMap<>(Input.Button.class);
        int[] index = {0};

        TextView prompt = new TextView(activity);
        prompt.setPadding(dp(16), dp(16), dp(16), dp(16));
        prompt.setTextSize(15);
        Runnable updatePrompt = () -> {
            if (index[0] >= steps.size()) {
                prompt.setText("Mapeamento concluído para " + target.name + "!\nToque em Salvar.");
            } else {
                Input.Button b = steps.get(index[0]);
                prompt.setText("Controle: " + target.name + " (" + target.kind.label + ")\n\n"
                        + "Passo " + (index[0] + 1) + " de " + steps.size() + ":\n"
                        + "Pressione o botão físico para: " + b.name() + "\n\n"
                        + "(ou toque em Pular para deixar padrão)");
            }
        };
        updatePrompt.run();

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(AndroidText.text("Mapear controle"))
                .setView(prompt)
                .setPositiveButton(AndroidText.text("Salvar"), (d, w) -> {
                    pads.setCustomMapping(target.descriptor, mapping);
                    toast("Perfil salvo para " + target.name);
                })
                .setNeutralButton("Restaurar padrão", (d, w) -> {
                    pads.clearCustomMapping(target.descriptor);
                    toast("Mapeamento restaurado para padrão.");
                })
                .setNegativeButton("Pular / Cancelar", null)
                .create();

        dialog.setOnKeyListener((d, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN || keyCode == KeyEvent.KEYCODE_BACK) return false;
            if (index[0] < steps.size()) {
                mapping.put(steps.get(index[0]), keyCode);
                index[0]++;
                updatePrompt.run();
                if (index[0] >= steps.size()) {
                    pads.setCustomMapping(target.descriptor, mapping);
                    toast("Perfil salvo para " + target.name);
                    dialog.dismiss();
                }
                return true;
            }
            return false;
        });
        dialog.show();
    }

    void showPlayerAssignmentDialog() {
        activity.refreshConnectedGamepads();
        List<AndroidGamepadRegistry.DeviceInfo> devices = pads.connectedDevices();
        if (devices.isEmpty()) {
            toast("Nenhum controle conectado.");
            return;
        }
        String[] labels = new String[devices.size()];
        for (int i = 0; i < devices.size(); i++) {
            AndroidGamepadRegistry.DeviceInfo d = devices.get(i);
            labels[i] = d.name + " [" + d.kind.label + "] → " + (d.player > 0 ? "Jogador " + d.player : "Desativado");
        }
        new AlertDialog.Builder(activity)
                .setTitle(AndroidText.text("Atribuir jogadores (1–4)"))
                .setItems(labels, (dlg, idx) -> {
                    AndroidGamepadRegistry.DeviceInfo chosen = devices.get(idx);
                    String[] slots = {"Jogador 1", "Jogador 2", "Jogador 3", "Jogador 4", "Não atribuído"};
                    new AlertDialog.Builder(activity)
                            .setTitle(chosen.name)
                            .setItems(slots, (d2, pIdx) -> {
                                pads.assignPlayer(chosen.descriptor, pIdx < 4 ? pIdx + 1 : 0);
                                toast(chosen.name + " → " + slots[pIdx]);
                            })
                            .show();
                })
                .setNegativeButton(AndroidText.text("Fechar"), null)
                .show();
    }

    private void showAnalogAndVibrationDialog() {
        LinearLayout root = verticalLayout(12);
        int dzL = game.settings.number("controls.deadZoneLeft", 20, 0, 50);
        int dzR = game.settings.number("controls.deadZoneRight", 20, 0, 50);
        int trig = game.settings.number("controls.triggerThreshold", 35, 10, 80);
        int vib = game.settings.number("controls.vibrationIntensity", 100, 0, 100);

        SeekBar sbL = seekRow(root, "Zona morta esquerdo", dzL, 50, "%");
        SeekBar sbR = seekRow(root, "Zona morta direito", dzR, 50, "%");
        SeekBar sbT = seekRow(root, "Limiar gatilhos LT/RT", trig, 80, "%");
        SeekBar sbV = seekRow(root, "Intensidade da vibração", vib, 100, "%");

        new AlertDialog.Builder(activity)
                .setTitle("Analógicos, gatilhos e vibração")
                .setView(root)
                .setPositiveButton(AndroidText.text("Salvar"), (d, w) -> {
                    game.settings.set("controls.deadZoneLeft", sbL.getProgress());
                    game.settings.set("controls.deadZoneRight", sbR.getProgress());
                    game.settings.set("controls.triggerThreshold", Math.max(10, sbT.getProgress()));
                    game.settings.set("controls.vibrationIntensity", sbV.getProgress());
                    toast("Configurações de controle salvas.");
                })
                .setNegativeButton(AndroidText.text("Cancelar"), null)
                .show();
    }

    private void showTouchOverlaySettingsDialog() {
        LinearLayout root = verticalLayout(12);
        CheckBox hideWithPad = new CheckBox(activity);
        hideWithPad.setText("Ocultar controles na tela quando um gamepad estiver conectado");
        hideWithPad.setChecked(game.settings.flag("controls.hideTouchWithGamepad", false));
        root.addView(hideWithPad);
        int opacity = game.settings.number("controls.touchOpacity", 100, 20, 100);
        SeekBar sbOp = seekRow(root, "Opacidade dos botões virtuais", opacity, 100, "%");
        new AlertDialog.Builder(activity)
                .setTitle("Controles virtuais na tela")
                .setView(root)
                .setPositiveButton(AndroidText.text("Salvar"), (d, w) -> {
                    game.settings.set("controls.hideTouchWithGamepad", hideWithPad.isChecked());
                    game.settings.set("controls.touchOpacity", Math.max(20, sbOp.getProgress()));
                    activity.applyTouchOverlayPreferences();
                })
                .setNegativeButton(AndroidText.text("Cancelar"), null)
                .show();
    }

    // --- 4. Áudio ---

    void showAudioMenu() {
        LinearLayout root = verticalLayout(12);
        CheckBox muted = new CheckBox(activity);
        muted.setText("Mudo");
        muted.setChecked(game.settings.flag("audio.muted", false));
        root.addView(muted);

        int vol = game.settings.number("audio.volume", 100, 0, 100);
        SeekBar sbVol = seekRow(root, "Volume", vol, 100, "%");

        int currentRate = game.settings.number("audio.sampleRate", Audio.DEFAULT_SAMPLE_RATE, 44_100, 48_000);
        CheckBox rate48 = new CheckBox(activity);
        rate48.setText("Usar 48.000 Hz (desmarcado = 44.100 Hz)");
        rate48.setChecked(currentRate == 48_000);
        root.addView(rate48);

        Button tracksBtn = new Button(activity);
        tracksBtn.setText("Canais de áudio do console…");
        tracksBtn.setEnabled(!game.activeAudioTracks().isEmpty());
        tracksBtn.setOnClickListener(v -> showAudioTracksDialog());
        root.addView(tracksBtn);

        new AlertDialog.Builder(activity)
                .setTitle(AndroidText.text("Áudio"))
                .setView(root)
                .setPositiveButton(AndroidText.text("Salvar"), (d, w) -> {
                    game.settings.set("audio.muted", muted.isChecked());
                    game.settings.set("audio.volume", sbVol.getProgress());
                    game.settings.set("audio.sampleRate", rate48.isChecked() ? 48_000 : 44_100);
                    game.refreshSettingsLive();
                })
                .setNegativeButton(AndroidText.text("Cancelar"), null)
                .show();
    }

    private void showAudioTracksDialog() {
        List<Audio.Track> tracks = game.activeAudioTracks();
        if (tracks.isEmpty()) return;
        String[] names = new String[tracks.size()];
        boolean[] enabled = new boolean[tracks.size()];
        for (int i = 0; i < tracks.size(); i++) {
            names[i] = tracks.get(i).name();
            enabled[i] = game.settings.flag("audio.track." + names[i], true);
        }
        new AlertDialog.Builder(activity)
                .setTitle("Canais de áudio")
                .setMultiChoiceItems(names, enabled, (d, which, isChecked) -> enabled[which] = isChecked)
                .setPositiveButton("Aplicar", (d, w) -> {
                    for (int i = 0; i < tracks.size(); i++) {
                        game.settings.set("audio.track." + names[i], enabled[i]);
                    }
                    game.refreshSettingsLive();
                })
                .setNegativeButton(AndroidText.text("Cancelar"), null)
                .show();
    }

    // --- 5. Tela (Captura, Filtros, Proporção, Paleta GB/GBC, Telas DS, N64) ---

    void showDisplayMenu() {
        GraphicsQuality.Policy qPolicy = game.qualityPolicyForActive();
        String qualityLabel = !game.hasConsole()
                ? "Qualidade gráfica (abra uma ROM)"
                : qPolicy.enabled()
                ? "Qualidade gráfica: " + game.activeQuality().preset().label() + "…"
                : "Qualidade gráfica (indisponível: experimental)";
        String[] items = {
                "Capturar imagem (PNG)",
                game.isRecording() ? "Encerrar gravação atual" : "Gravar vídeo (AVI)",
                "Gravar áudio (WAV)",
                qualityLabel,
                "Filtro: " + game.settings.option("display.filter", GameSurface.Filter.PIXEL).label,
                "Proporção: " + game.settings.option("display.aspect", GameSurface.Aspect.NATIVE).label,
                "Escala inteira: " + (game.settings.flag("display.integer", false) ? "Ligada" : "Desligada"),
                "Paleta GB/GBC: " + game.settings.option("display.palette", GameSurface.Palette.ORIGINAL).label,
                "Telas do Nintendo DS…",
                "Vídeo e acessórios do Nintendo 64…",
                "3D estereoscópico (3DS): " + game.settings.option("n3ds.stereo3d", Pica200Gpu.Stereo3DMode.OFF).label()
        };
        new AlertDialog.Builder(activity)
                .setTitle(AndroidText.text("Tela"))
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0 -> game.saveScreenshot();
                        case 1 -> {
                            if (game.isRecording()) game.stopRecording();
                            else game.startRecording(AndroidMediaCapture.Kind.VIDEO);
                        }
                        case 2 -> game.startRecording(AndroidMediaCapture.Kind.AUDIO);
                        case 3 -> showGraphicsQualityDialog();
                        case 4 -> pickFilter();
                        case 5 -> pickAspect();
                        case 6 -> {
                            game.settings.set("display.integer", !game.settings.flag("display.integer", false));
                            game.refreshSettingsLive();
                        }
                        case 7 -> pickGbPalette();
                        case 8 -> showDsScreenMenu();
                        case 9 -> showN64Menu();
                        case 10 -> pickN3dsStereo3D();
                    }
                })
                .setNegativeButton(AndroidText.text("Fechar"), null)
                .show();
    }

    private void pickN3dsStereo3D() {
        Pica200Gpu.Stereo3DMode[] modes = Pica200Gpu.Stereo3DMode.values();
        Pica200Gpu.Stereo3DMode current = game.settings.option("n3ds.stereo3d", Pica200Gpu.Stereo3DMode.OFF);
        String[] labels = new String[modes.length];
        for (int i = 0; i < modes.length; i++) {
            labels[i] = (modes[i] == current ? "● " : "   ") + modes[i].label();
        }
        new AlertDialog.Builder(activity)
                .setTitle("3D estereoscópico (Nintendo 3DS)")
                .setItems(labels, (d, which) -> game.setN3dsStereo3D(modes[which]))
                .setNegativeButton(AndroidText.text("Fechar"), null)
                .show();
    }

    private void showGraphicsQualityDialog() {
        if (!game.hasConsole()) {
            toast("Abra uma ROM de um console estável (GBA, GBC ou NES) para ajustar a qualidade gráfica.");
            return;
        }
        ConsoleType type = game.activeType();
        GraphicsQuality.Policy policy = game.qualityPolicyForActive();
        if (!policy.enabled()) {
            new AlertDialog.Builder(activity)
                    .setTitle("Qualidade gráfica indisponível")
                    .setMessage(policy.disabledReason())
                    .setPositiveButton(AndroidText.text("Fechar"), null)
                    .show();
            return;
        }
        GraphicsQuality.Settings cur = game.activeQuality();
        boolean hasGameOverride = game.hasGameQualityOverride();
        String[] presetItems = {
                "Original — " + GraphicsQuality.Preset.ORIGINAL.description(),
                "Melhorada — " + GraphicsQuality.Preset.ENHANCED.description(),
                "Alta — " + GraphicsQuality.Preset.HIGH.description(),
                "Ajustes avançados…"
        };
        new AlertDialog.Builder(activity)
                .setTitle("Qualidade gráfica (" + type + ")")
                .setItems(presetItems, (d, which) -> {
                    if (which < 3) {
                        GraphicsQuality.Preset chosen = GraphicsQuality.Preset.values()[which];
                        GraphicsQuality.Settings s = GraphicsQuality.forPreset(chosen, type, true)
                                .withAutoDowngrade(cur.autoDowngrade());
                        game.saveQuality(s, hasGameOverride, false);
                        toast("Qualidade gráfica: " + chosen.label());
                    } else {
                        showAdvancedQualityDialog(type, policy, cur, hasGameOverride);
                    }
                })
                .setNegativeButton(AndroidText.text("Fechar"), null)
                .show();
    }

    private void showAdvancedQualityDialog(ConsoleType type, GraphicsQuality.Policy policy,
            GraphicsQuality.Settings cur, boolean hasGameOverride) {
        LinearLayout root = verticalLayout(12);
        TextView warn = new TextView(activity);
        warn.setText(GraphicsQuality.PERFORMANCE_WARNING);
        root.addView(warn);

        CheckBox bilinear = new CheckBox(activity);
        bilinear.setText("Filtro bilinear");
        bilinear.setChecked(cur.bilinear());

        CheckBox intScale = new CheckBox(activity);
        intScale.setText("Escala inteira");
        intScale.setChecked(cur.integerScale());

        CheckBox scale2x = new CheckBox(activity);
        scale2x.setText("Ampliação de pixel art: Scale2x / EPX");
        scale2x.setChecked(cur.upscaler2d() == GraphicsQuality.Upscaler2D.SCALE2X);

        CheckBox edgeSmooth = new CheckBox(activity);
        edgeSmooth.setText("Ampliação suavizada de bordas 2×");
        edgeSmooth.setChecked(cur.upscaler2d() == GraphicsQuality.Upscaler2D.EDGE_SMOOTH);

        scale2x.setOnCheckedChangeListener((b, c) -> { if (c) edgeSmooth.setChecked(false); });
        edgeSmooth.setOnCheckedChangeListener((b, c) -> { if (c) scale2x.setChecked(false); });

        CheckBox res2x = new CheckBox(activity);
        res2x.setText("Resolução interna 2× (3D)");
        res2x.setChecked(cur.internalScale3d() >= 2);

        CheckBox tex3d = new CheckBox(activity);
        tex3d.setText("Filtragem de texturas 3D");
        tex3d.setChecked(cur.textureFiltering3d());

        CheckBox aa3d = new CheckBox(activity);
        aa3d.setText("Suavização de bordas (AA)");
        aa3d.setChecked(cur.antiAliasing3d());

        if (policy.mode() == GraphicsQuality.Mode.TWO_D) {
            root.addView(scale2x);
            root.addView(edgeSmooth);
            root.addView(bilinear);
            root.addView(intScale);
        } else {
            root.addView(res2x);
            root.addView(tex3d);
            root.addView(aa3d);
            root.addView(bilinear);
        }

        CheckBox autoDown = new CheckBox(activity);
        autoDown.setText("Reduzir qualidade automaticamente quando o FPS cair");
        autoDown.setChecked(cur.autoDowngrade());
        root.addView(autoDown);

        CheckBox perGame = new CheckBox(activity);
        perGame.setText("Salvar apenas para este jogo");
        perGame.setChecked(hasGameOverride);
        root.addView(perGame);

        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle("Ajustes avançados — " + type)
                .setView(root)
                .setPositiveButton(AndroidText.text("Salvar"), (d, w) -> {
                    GraphicsQuality.Upscaler2D up = edgeSmooth.isChecked()
                            ? GraphicsQuality.Upscaler2D.EDGE_SMOOTH
                            : scale2x.isChecked() ? GraphicsQuality.Upscaler2D.SCALE2X
                            : GraphicsQuality.Upscaler2D.NONE;
                    GraphicsQuality.Preset p = (up == GraphicsQuality.Upscaler2D.NONE && !bilinear.isChecked()
                            && cur.overlay() == GraphicsQuality.Overlay.NONE && !res2x.isChecked()
                            && !tex3d.isChecked() && !aa3d.isChecked())
                            ? GraphicsQuality.Preset.ORIGINAL
                            : (up == GraphicsQuality.Upscaler2D.EDGE_SMOOTH || aa3d.isChecked() || res2x.isChecked())
                            ? GraphicsQuality.Preset.HIGH
                            : GraphicsQuality.Preset.ENHANCED;
                    GraphicsQuality.Settings next = new GraphicsQuality.Settings(
                            p, up, bilinear.isChecked(), intScale.isChecked(), cur.overlay(),
                            res2x.isChecked() ? 2 : 1, tex3d.isChecked(), aa3d.isChecked(),
                            cur.widescreenN64(), autoDown.isChecked());
                    game.saveQuality(next, perGame.isChecked(), false);
                    toast("Qualidade gráfica aplicada.");
                })
                .setNegativeButton(AndroidText.text("Cancelar"), null);
        if (hasGameOverride) {
            builder.setNeutralButton("Padrão do console", (d, w) -> {
                game.saveQuality(cur, false, true);
                toast("Usando qualidade padrão do console.");
            });
        }
        builder.show();
    }

    private void pickFilter() {
        GameSurface.Filter[] values = GameSurface.Filter.values();
        String[] labels = new String[values.length];
        for (int i = 0; i < values.length; i++) labels[i] = values[i].label;
        new AlertDialog.Builder(activity).setTitle("Filtro").setItems(labels, (d, i) -> {
            game.settings.set("display.filter", values[i]);
            game.refreshSettingsLive();
        }).show();
    }

    private void pickAspect() {
        GameSurface.Aspect[] values = GameSurface.Aspect.values();
        String[] labels = new String[values.length];
        for (int i = 0; i < values.length; i++) labels[i] = values[i].label;
        new AlertDialog.Builder(activity).setTitle("Proporção").setItems(labels, (d, i) -> {
            game.settings.set("display.aspect", values[i]);
            game.refreshSettingsLive();
        }).show();
    }

    private void pickGbPalette() {
        GameSurface.Palette[] values = GameSurface.Palette.values();
        String[] labels = new String[values.length];
        for (int i = 0; i < values.length; i++) labels[i] = values[i].label;
        new AlertDialog.Builder(activity).setTitle("Paleta GB/GBC").setItems(labels, (d, i) -> {
            game.settings.set("display.palette", values[i]);
            game.refreshSettingsLive();
        }).show();
    }

    private void showDsScreenMenu() {
        Preview.DsLayoutMode cur = game.settings.option("nds.layout", Preview.DsLayoutMode.AUTO);
        boolean swap = game.settings.flag("nds.swapScreens", false);
        String[] items = {
                "Disposição: Automática (conforme orientação)" + (cur == Preview.DsLayoutMode.AUTO ? " ✓" : ""),
                "Disposição: Vertical" + (cur == Preview.DsLayoutMode.VERTICAL ? " ✓" : ""),
                "Disposição: Horizontal" + (cur == Preview.DsLayoutMode.HORIZONTAL ? " ✓" : ""),
                "Disposição: Uma tela" + (cur == Preview.DsLayoutMode.SINGLE ? " ✓" : ""),
                "Inverter telas: " + (swap ? "Ligado" : "Desligado")
        };
        new AlertDialog.Builder(activity).setTitle("Telas do Nintendo DS").setItems(items, (d, which) -> {
            switch (which) {
                case 0 -> game.settings.set("nds.layout", Preview.DsLayoutMode.AUTO);
                case 1 -> game.settings.set("nds.layout", Preview.DsLayoutMode.VERTICAL);
                case 2 -> game.settings.set("nds.layout", Preview.DsLayoutMode.HORIZONTAL);
                case 3 -> game.settings.set("nds.layout", Preview.DsLayoutMode.SINGLE);
                case 4 -> game.settings.set("nds.swapScreens", !swap);
            }
            game.refreshSettingsLive();
        }).show();
    }

    private void showN64Menu() {
        N64Console.Resolution curRes = game.settings.option("n64.resolution", N64Console.Resolution.NATIVE);
        boolean wide = game.settings.flag("n64.wide", false);
        String[] items = {
                "Resolução 3D: 320 × 240 (leve)" + (curRes == N64Console.Resolution.NATIVE ? " ✓" : ""),
                "Resolução 3D: 640 × 480 (exigente)" + (curRes == N64Console.Resolution.DOUBLE ? " ✓" : ""),
                "Tela larga 16:9: " + (wide ? "Ligada" : "Desligada"),
                "Acessórios das portas 1–4 (Controller Pak / Rumble Pak)…"
        };
        new AlertDialog.Builder(activity).setTitle("Nintendo 64").setItems(items, (d, which) -> {
            switch (which) {
                case 0 -> {
                    game.settings.set("n64.resolution", N64Console.Resolution.NATIVE);
                    game.refreshSettingsLive();
                }
                case 1 -> {
                    game.settings.set("n64.resolution", N64Console.Resolution.DOUBLE);
                    game.refreshSettingsLive();
                }
                case 2 -> {
                    game.settings.set("n64.wide", !wide);
                    game.refreshSettingsLive();
                }
                case 3 -> showN64AccessoriesDialog();
            }
        }).show();
    }

    private void showN64AccessoriesDialog() {
        String[] ports = new String[4];
        for (int p = 1; p <= 4; p++) {
            N64Controller.Accessory a = game.settings.option("n64.accessory." + p, N64Controller.Accessory.NONE);
            ports[p - 1] = "Porta " + p + ": " + a.name();
        }
        new AlertDialog.Builder(activity).setTitle("Acessórios do N64").setItems(ports, (d, idx) -> {
            int port = idx + 1;
            N64Controller.Accessory[] accs = N64Controller.Accessory.values();
            String[] aNames = {"Nenhum", "Controller Pak", "Rumble Pak"};
            new AlertDialog.Builder(activity).setTitle("Porta " + port).setItems(aNames, (d2, aIdx) -> {
                game.settings.set("n64.accessory." + port, accs[aIdx]);
                game.refreshSettingsLive();
            }).show();
        }).show();
    }

    // --- 6. Preferências (Desempenho, Estado automático, Saves DS/N64, Temas, Idioma) ---

    void showPreferencesMenu() {
        String[] items = {
                AndroidText.text("Desempenho") + " (Modo desempenho, Pular quadros, FPS/ms)…",
                "Estado automático: " + (game.settings.flag("auto.state", false) ? "Ligado" : "Desligado"),
                "Pausar ao perder foco: " + (game.settings.flag("pauseOnBlur", true) ? "Ligado" : "Desligado"),
                "Memória de novos cartuchos do N64: " + game.settings.option("n64.saveType", N64Console.SaveType.AUTO).name(),
                "Memória de novos cartuchos do DS…",
                AndroidText.text("Temas por console") + "…",
                "Evolução visual: " + (game.settings.flag("visual.evolution", true) ? "Ligada" : "Desligada"),
                "Reduzir movimento: " + (game.settings.flag("visual.reduceMotion", false) ? "Ligado" : "Desligado"),
                AndroidText.text("Idioma") + ": " + ("en".equals(AndroidText.language()) ? "English" : "Português")
        };
        new AlertDialog.Builder(activity)
                .setTitle(AndroidText.text("Preferências"))
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0 -> showPerformanceDialog();
                        case 1 -> {
                            boolean next = !game.settings.flag("auto.state", false);
                            game.settings.set("auto.state", next);
                            toast("Estado automático: " + (next ? "Ligado" : "Desligado"));
                        }
                        case 2 -> {
                            boolean next = !game.settings.flag("pauseOnBlur", true);
                            game.settings.set("pauseOnBlur", next);
                            toast("Pausar ao perder foco: " + (next ? "Ligado" : "Desligado"));
                        }
                        case 3 -> pickN64SaveType();
                        case 4 -> pickDsSaveCapacity();
                        case 5 -> showThemesDialog();
                        case 6 -> {
                            boolean next = !game.settings.flag("visual.evolution", true);
                            game.settings.set("visual.evolution", next);
                            activity.applyTheme();
                            toast("Evolução visual: " + (next ? "Ligada" : "Desligada"));
                        }
                        case 7 -> {
                            boolean next = !game.settings.flag("visual.reduceMotion", false);
                            game.settings.set("visual.reduceMotion", next);
                            activity.applyTheme();
                            toast("Reduzir movimento: " + (next ? "Ligado" : "Desligado"));
                        }
                        case 8 -> pickLanguage();
                    }
                })
                .setNegativeButton(AndroidText.text("Fechar"), null)
                .show();
    }

    void showPerformanceDialog() {
        LinearLayout root = verticalLayout(12);
        CheckBox perfMode = new CheckBox(activity);
        perfMode.setText("Modo desempenho (força 320×240 no N64, sem filtros pesados e pula 1 quadro)");
        perfMode.setChecked(game.settings.flag("performance.mode", false));

        CheckBox noHeavy = new CheckBox(activity);
        noHeavy.setText("Desativar filtros pesados (Scanlines/LCD/CRT)");
        noHeavy.setChecked(game.settings.flag("performance.disableHeavyFilters", false));

        CheckBox showMetrics = new CheckBox(activity);
        showMetrics.setText("Mostrar indicador FPS · % · ms na tela");
        showMetrics.setChecked(game.settings.flag("performance.showMetrics", false));

        int skip = game.settings.number("performance.frameSkip", 0, 0, 2);
        SeekBar sbSkip = seekRow(root, "Pular quadros de vídeo (0–2)", skip, 2, "");
        root.addView(perfMode);
        root.addView(noHeavy);
        root.addView(showMetrics);

        new AlertDialog.Builder(activity)
                .setTitle(AndroidText.text("Desempenho"))
                .setView(root)
                .setPositiveButton(AndroidText.text("Salvar"), (d, w) -> {
                    game.settings.set("performance.mode", perfMode.isChecked());
                    game.settings.set("performance.disableHeavyFilters", noHeavy.isChecked());
                    game.settings.set("performance.showMetrics", showMetrics.isChecked());
                    game.settings.set("performance.frameSkip", sbSkip.getProgress());
                    game.refreshSettingsLive();
                })
                .setNegativeButton(AndroidText.text("Cancelar"), null)
                .show();
    }

    private void pickN64SaveType() {
        N64Console.SaveType[] types = N64Console.SaveType.values();
        String[] labels = {"Automática", "SRAM 32 KiB", "EEPROM 4 Kbit", "EEPROM 16 Kbit", "FlashRAM 128 KiB"};
        new AlertDialog.Builder(activity).setTitle("Memória de novos cartuchos do N64").setItems(labels, (d, i) -> {
            game.settings.set("n64.saveType", types[i]);
            toast("Memória N64: " + labels[i] + " (vale para novos jogos).");
        }).show();
    }

    private void pickDsSaveCapacity() {
        int[] caps = {0, 512, 8192, 32768, 65536, 262144, 524288, 1048576};
        String[] labels = {"Automática", "EEPROM 512 B", "EEPROM 8 KiB", "EEPROM 32 KiB",
                "EEPROM 64 KiB", "Flash 256 KiB", "Flash 512 KiB", "Flash 1 MiB"};
        new AlertDialog.Builder(activity).setTitle("Memória de novos cartuchos do DS").setItems(labels, (d, i) -> {
            game.settings.set("nds.saveBytes", caps[i]);
            toast("Memória DS: " + labels[i] + " (vale para novos jogos).");
        }).show();
    }

    private void showThemesDialog() {
        ConsoleType[] consoles = ConsoleType.values();
        String[] labels = new String[consoles.length];
        for (int i = 0; i < consoles.length; i++) {
            AndroidTheme.Preset p = game.settings.option(AndroidTheme.keyFor(consoles[i]), AndroidTheme.Preset.DEFAULT);
            labels[i] = consoles[i].name() + ": " + p.label;
        }
        new AlertDialog.Builder(activity).setTitle(AndroidText.text("Temas por console")).setItems(labels, (d, cIdx) -> {
            ConsoleType target = consoles[cIdx];
            AndroidTheme.Preset[] presets = AndroidTheme.Preset.values();
            String[] pNames = new String[presets.length];
            for (int i = 0; i < presets.length; i++) pNames[i] = presets[i].label;
            new AlertDialog.Builder(activity).setTitle("Tema de " + target.name()).setItems(pNames, (d2, pIdx) -> {
                game.settings.set(AndroidTheme.keyFor(target), presets[pIdx]);
                game.refreshSettingsLive();
                activity.applyTheme();
            }).show();
        }).show();
    }

    private void pickLanguage() {
        String[] names = {"Português", "English"};
        String[] codes = {"pt", "en"};
        new AlertDialog.Builder(activity).setTitle(AndroidText.text("Idioma")).setItems(names, (d, i) -> {
            game.settings.set("language", codes[i]);
            AndroidText.use(codes[i]);
            activity.refreshUiLabels();
            toast("Idioma: " + names[i]);
        }).show();
    }

    void showAboutDialog() {
        String vkSummary;
        try {
            vkSummary = NativeVulkan.probe().summary();
        } catch (Throwable t) {
            vkSummary = "Vulkan indisponível (" + t.getMessage() + ")";
        }
        new AlertDialog.Builder(activity)
                .setTitle(AppInfo.NAME)
                .setMessage(AppInfo.SLOGAN + "\n"
                        + "Copyright (c) 2026 SilvioSFS · Licença MIT (SPDX: MIT)\n\n"
                        + "GBA, GB/GBC, NES, Nintendo DS, Nintendo 64, GameCube e Nintendo 3DS.\n\n"
                        + "Sonda nativa Vulkan: " + vkSummary + "\n\n"
                        + "Componentes de terceiros mantêm as próprias licenças (mGBA 0.10.5 MPL-2.0, "
                        + "blip_buf LGPL-2.1, inih BSD-3-Clause, binjnes MIT).\n"
                        + "O TouEmu não inclui BIOS, ROMs, chaves nem firmwares proprietários.")
                .setNeutralButton(AndroidText.text("Licenças"), (d, w) -> showLicensesDialog())
                .setPositiveButton(AndroidText.text("Fechar"), null)
                .show();
    }

    void showLicensesDialog() {
        String[] labels = {
                "TouEmu (MIT — Copyright (c) 2026 SilvioSFS)",
                "Avisos de Terceiros (THIRD-PARTY-NOTICES.md)",
                "mGBA 0.10.5 (MPL-2.0)",
                "blip_buf (LGPL-2.1)",
                "inih (BSD-3-Clause)",
                "binjnes (MIT)"
        };
        String[] assetFiles = {
                "licenses/TouEmu.txt",
                "licenses/THIRD-PARTY-NOTICES.md",
                "licenses/mGBA.txt",
                "licenses/blip_buf.txt",
                "licenses/inih.txt",
                "licenses/binjnes.txt"
        };
        new AlertDialog.Builder(activity)
                .setTitle(AndroidText.text("Licenças"))
                .setItems(labels, (d, which) -> showLicenseAsset(labels[which], assetFiles[which]))
                .setPositiveButton(AndroidText.text("Fechar"), null)
                .show();
    }

    private void showLicenseAsset(String title, String assetPath) {
        String noticesText;
        try (var in = activity.getAssets().open(assetPath)) {
            noticesText = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            noticesText = "Não foi possível ler assets/" + assetPath + ": " + e.getMessage();
        }
        ScrollView scroll = new ScrollView(activity);
        TextView tv = new TextView(activity);
        tv.setText(noticesText);
        tv.setTextSize(12f);
        int pad = dp(12);
        tv.setPadding(pad, pad, pad, pad);
        scroll.addView(tv);
        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(scroll)
                .setPositiveButton(AndroidText.text("Fechar"), null)
                .show();
    }

    // --- UI Helpers ---

    private LinearLayout verticalLayout(int padDp) {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int p = dp(padDp);
        layout.setPadding(p, p, p, p);
        return layout;
    }

    private LinearLayout labeled(String title, EditText input) {
        LinearLayout row = verticalLayout(2);
        TextView tv = new TextView(activity);
        tv.setText(title);
        row.addView(tv);
        row.addView(input);
        return row;
    }

    private SeekBar seekRow(LinearLayout parent, String label, int current, int max, String suffix) {
        TextView tv = new TextView(activity);
        tv.setText(label + ": " + current + suffix);
        SeekBar bar = new SeekBar(activity);
        bar.setMax(max);
        bar.setProgress(Math.max(0, Math.min(max, current)));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                tv.setText(label + ": " + progress + suffix);
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) { }
            @Override public void onStopTrackingTouch(SeekBar seekBar) { }
        });
        parent.addView(tv);
        parent.addView(bar);
        return bar;
    }

    private int dp(int value) {
        return Math.round(activity.getResources().getDisplayMetrics().density * value);
    }

    private static int parseIntOr(String text, int fallback) {
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private void toast(String msg) {
        Toast.makeText(activity.getApplicationContext(), msg, Toast.LENGTH_SHORT).show();
    }
}
