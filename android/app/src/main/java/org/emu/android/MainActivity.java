// SPDX-License-Identifier: MIT
package org.emu.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.Configuration;
import android.hardware.BatteryState;
import android.hardware.input.InputManager;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.util.SparseIntArray;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.emu.core.ConsoleType;
import org.emu.core.Input.Button;

import java.util.List;

public final class MainActivity extends Activity implements InputManager.InputDeviceListener, GameSession.Listener {
    private static final int OPEN_ROM = 1;
    private static final int OPEN_LINK_ROM = 2;
    private static final int OPEN_BIOS = 3;

    private final SparseIntArray keys = new SparseIntArray();
    private final SparseIntArray axes = new SparseIntArray();
    private final Preview.Point[] physicalSticks = {
            Preview.Point.CENTER, Preview.Point.CENTER, Preview.Point.CENTER, Preview.Point.CENTER
    };
    private final Preview.Point[] physicalCSticks = {
            Preview.Point.CENTER, Preview.Point.CENTER, Preview.Point.CENTER, Preview.Point.CENTER
    };
    private final float[] physicalLeftTriggers = new float[4];
    private final float[] physicalRightTriggers = new float[4];
    private int touch;
    private int accessible;

    private LinearLayout root;
    private LinearLayout toolbar;
    private GameSession game;
    private GameSurface surface;
    private LinearLayout controls;
    private ConsoleType type;
    private VirtualStick analog;
    private InputManager inputManager;
    private AndroidGamepadRegistry pads;
    private AndroidDialogs dialogs;
    private ConsoleType pendingBiosType;

    private android.widget.Button openBtn;
    private android.widget.Button menuBtn;
    private android.widget.Button pauseBtn;
    private android.widget.Button ffBtn;
    private android.widget.Button rewindBtn;
    private TextView status;

    private boolean closing;
    private boolean choosingEntry;
    private boolean active;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            var info = getPackageManager().getPackageInfo(
                    getPackageName(), android.content.pm.PackageManager.PackageInfoFlags.of(0));
            AndroidNetplay.setAppVersion(info.versionName);
        } catch (Exception ignored) { }
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });

        toolbar = new LinearLayout(this);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setPadding(dp(4), dp(2), dp(4), dp(2));

        openBtn = compactButton(R.string.open_rom);
        openBtn.setOnClickListener(v -> launchRomPicker());
        toolbar.addView(openBtn);

        menuBtn = compactButton(R.string.menu);
        menuBtn.setOnClickListener(v -> dialogs.showMainMenu());
        toolbar.addView(menuBtn);

        pauseBtn = compactButtonText("⏸");
        pauseBtn.setContentDescription("Pausar ou continuar");
        pauseBtn.setOnClickListener(v -> {
            if (game != null && game.hasConsole()) game.setPaused(!game.isPaused());
        });
        toolbar.addView(pauseBtn);

        ffBtn = compactButtonText("⏩");
        ffBtn.setContentDescription("Avanço rápido");
        ffBtn.setOnClickListener(v -> {
            if (game != null && game.hasConsole()) game.toggleFastForward();
        });
        toolbar.addView(ffBtn);

        rewindBtn = compactButtonText("⏪");
        rewindBtn.setContentDescription("Rebobinar (segure)");
        rewindBtn.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                v.setPressed(true);
                if (game != null) game.setRewinding(true);
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                v.setPressed(false);
                if (game != null) game.setRewinding(false);
                if (action == MotionEvent.ACTION_UP) v.performClick();
                return true;
            }
            return false;
        });
        toolbar.addView(rewindBtn);

        status = new TextView(this);
        status.setText(R.string.slogan);
        status.setMaxLines(2);
        status.setTextSize(12);
        status.setPadding(dp(6), 0, dp(4), 0);
        status.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.addView(status, new LinearLayout.LayoutParams(0, dp(44), 1));

        root.addView(toolbar);

        surface = new GameSurface(this);
        root.addView(surface, new LinearLayout.LayoutParams(-1, 0, 1));
        controls = new LinearLayout(this);
        root.addView(controls, new LinearLayout.LayoutParams(-1, -2));

        pads = new AndroidGamepadRegistry(getFilesDir().toPath().resolve("gamepads.properties"));
        game = new GameSession(surface, getContentResolver(), getCacheDir().toPath(), getFilesDir().toPath(), this);
        dialogs = new AndroidDialogs(this, game, pads);

        configureControls();
        applyTheme();
        refreshUiLabels();
        setContentView(root);

        inputManager = getSystemService(InputManager.class);
        inputManager.registerInputDeviceListener(this, null);
        refreshConnectedGamepads();
        applyTouchOverlayPreferences();
    }

    private android.widget.Button compactButton(int resId) {
        return compactButtonText(getString(resId));
    }

    private android.widget.Button compactButtonText(String label) {
        var btn = new android.widget.Button(this);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        btn.setPadding(dp(8), dp(2), dp(8), dp(2));
        btn.setTextSize(13);
        return btn;
    }

    void launchRomPicker() {
        var picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        picker.setType("*/*");
        startActivityForResult(picker, OPEN_ROM);
    }

    void launchLinkRomPicker() {
        var picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.setType("*/*");
        startActivityForResult(picker, OPEN_LINK_ROM);
    }

    void launchBiosPicker(ConsoleType targetType) {
        pendingBiosType = targetType;
        var picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.setType("*/*");
        startActivityForResult(picker, OPEN_BIOS);
    }

    void applyTheme() {
        AndroidTheme.Palette palette = AndroidTheme.resolve(type, game == null ? null : game.settings);
        var style = AndroidTheme.styleFor(type, game == null ? null : game.settings);
        boolean reduceMotion = game != null && game.settings.flag("visual.reduceMotion", false);
        root.setBackgroundColor(palette.desk());
        toolbar.setBackgroundColor(palette.shell());
        controls.setBackgroundColor(palette.panel());
        status.setTextColor(palette.ink());
        surface.setThemeColors(palette.desk(), palette.accent(), style, reduceMotion);
    }

    void refreshUiLabels() {
        openBtn.setText(AndroidText.text("Abrir ROM").equals("Open ROM") ? "Open" : "Abrir");
        menuBtn.setText(AndroidText.text("Menu"));
        updateToolbarStates();
    }

    void applyTouchOverlayPreferences() {
        if (game == null) return;
        boolean hide = game.settings.flag("controls.hideTouchWithGamepad", false) && pads.hasConnectedGamepad();
        controls.setVisibility(hide ? View.GONE : View.VISIBLE);
        int opacity = game.settings.number("controls.touchOpacity", 100, 20, 100);
        controls.setAlpha(opacity / 100f);
    }

    private void updateToolbarStates() {
        if (game == null) return;
        pauseBtn.setText(game.isPaused() ? "▶" : "⏸");
        ffBtn.setAlpha(game.currentSpeed().isFast() ? 1.0f : 0.72f);
        rewindBtn.setEnabled(game.supportsSnapshots());
    }

    private void configureControls() {
        controls.removeAllViews();
        controls.setMotionEventSplittingEnabled(true);
        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.VERTICAL);
        buttons.setMotionEventSplittingEnabled(true);
        analog = null;
        if (type == ConsoleType.N64) {
            analog = new VirtualStick(this);
            analog.setOnChange(this::publishSticks);
            controls.addView(analog, new LinearLayout.LayoutParams(dp(96), dp(144)));
            buttons.addView(row(new String[]{"L", "▲", "R", "Start", "Z"},
                    Button.L, Button.UP, Button.R, Button.START, Button.Z));
            buttons.addView(row(new String[]{"◀", "▼", "▶", "B", "A"},
                    Button.LEFT, Button.DOWN, Button.RIGHT, Button.B, Button.A));
            buttons.addView(row(new String[]{"C◀", "C▲", "C▼", "C▶"},
                    Button.C_LEFT, Button.C_UP, Button.C_DOWN, Button.C_RIGHT));
        } else if (type == ConsoleType.NDS) {
            buttons.addView(row(new String[]{"L", "▲", "R", "Start", "Select", "X"},
                    Button.L, Button.UP, Button.R, Button.START, Button.SELECT, Button.X));
            buttons.addView(row(new String[]{"◀", "▼", "▶", "B", "A", "Y"},
                    Button.LEFT, Button.DOWN, Button.RIGHT, Button.B, Button.A, Button.Y));
        } else {
            buttons.addView(row(new String[]{"L", "▲", "R", "Start", "Select"},
                    Button.L, Button.UP, Button.R, Button.START, Button.SELECT));
            buttons.addView(row(new String[]{"◀", "▼", "▶", "B", "A"},
                    Button.LEFT, Button.DOWN, Button.RIGHT, Button.B, Button.A));
        }
        controls.addView(buttons, new LinearLayout.LayoutParams(0, -2, 1));
        applyTouchOverlayPreferences();
    }

    private LinearLayout row(String[] names, Button... actions) {
        var row = new LinearLayout(this);
        row.setMotionEventSplittingEnabled(true);
        for (int i = 0; i < actions.length; i++) {
            var button = new TouchButton(bit(actions[i]));
            button.setText(names[i]);
            if (type != null && type.experimental()) button.setTextSize(13);
            button.setContentDescription(switch (actions[i]) {
                case UP -> "Cima";
                case DOWN -> "Baixo";
                case LEFT -> "Esquerda";
                case RIGHT -> "Direita";
                default -> names[i];
            });
            button.setPadding(0, 0, 0, 0);
            button.setMinWidth(0);
            button.setAllCaps(false);
            int mask = bit(actions[i]);
            button.setOnTouchListener((view, event) -> {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    touch |= mask;
                    view.setPressed(true);
                    publishButtons();
                } else if (event.getActionMasked() == MotionEvent.ACTION_UP
                        || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                    if (event.getActionMasked() == MotionEvent.ACTION_UP && view.isPressed()) {
                        view.performClick();
                    }
                    touch &= ~mask;
                    view.setPressed(false);
                    publishButtons();
                }
                return true;
            });
            row.addView(button, new LinearLayout.LayoutParams(0, dp(48), 1));
        }
        return row;
    }

    private final class TouchButton extends android.widget.Button {
        private final int mask;

        TouchButton(int mask) {
            super(MainActivity.this);
            this.mask = mask;
        }

        @Override
        public boolean performClick() {
            super.performClick();
            if (!isPressed() && !closing) {
                accessible |= mask;
                publishButtons();
                postDelayed(() -> {
                    if (!closing) {
                        accessible &= ~mask;
                        publishButtons();
                    }
                }, 80);
            }
            return true;
        }
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    @Override
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        clearInputs();
    }

    @Override
    protected void onResume() {
        super.onResume();
        active = true;
        refreshConnectedGamepads();
        updatePlaying();
    }

    @Override
    protected void onPause() {
        active = false;
        updatePlaying();
        clearInputs();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        closing = true;
        inputManager.unregisterInputDeviceListener(this);
        game.close();
        super.onDestroy();
    }

    private void updatePlaying() {
        boolean pauseOnBlur = game == null || game.settings.flag("pauseOnBlur", true);
        boolean focusedOk = !pauseOnBlur || hasWindowFocus();
        game.playing(active && focusedOk && !choosingEntry);
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (game != null && !closing) {
            updatePlaying();
            if (!focused) clearInputs();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int result, Intent data) {
        super.onActivityResult(requestCode, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        var uri = data.getData();
        if (requestCode == OPEN_ROM) {
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) { }
            openBtn.setEnabled(false);
            game.open(uri);
        } else if (requestCode == OPEN_LINK_ROM) {
            game.openLink(uri);
        } else if (requestCode == OPEN_BIOS && pendingBiosType != null) {
            game.importBios(pendingBiosType, uri);
            pendingBiosType = null;
        }
    }

    // --- GameSession.Listener callbacks ---

    @Override
    public void chooseEntry(List<String> entries, boolean forLink) {
        runOnUiThread(() -> {
            if (closing) return;
            choosingEntry = true;
            updatePlaying();
            var dialog = new AlertDialog.Builder(this)
                    .setTitle(forLink ? "Escolher 2ª ROM do ZIP" : "Escolher ROM do ZIP")
                    .setItems(entries.toArray(String[]::new), (window, position) ->
                            game.selectEntry(entries.get(position)))
                    .setNegativeButton(AndroidText.text("Cancelar"), (window, which) -> cancelArchive())
                    .setOnCancelListener(window -> cancelArchive())
                    .create();
            dialog.setOnDismissListener(window -> {
                choosingEntry = false;
                if (!closing) updatePlaying();
            });
            dialog.show();
        });
    }

    private void cancelArchive() {
        if (!closing) {
            game.selectEntry(null);
            openBtn.setEnabled(true);
        }
    }

    @Override
    public void opened(String title, ConsoleType console, boolean linked) {
        runOnUiThread(() -> {
            if (closing) return;
            clearInputs();
            type = console;
            configureControls();
            applyTheme();
            openBtn.setEnabled(true);
            status.setText((linked ? "[Link] " : "") + switch (type) {
                case NDS -> getString(R.string.ds_title, title);
                case N64 -> getString(R.string.n64_title, title);
                case GAMECUBE -> "GC · " + title;
                case N3DS -> "3DS · " + title;
                default -> title;
            });
            updateToolbarStates();
        });
    }

    @Override
    public void failed(String error) {
        runOnUiThread(() -> {
            if (closing) return;
            openBtn.setEnabled(true);
            new AlertDialog.Builder(this).setTitle("Falha na emulação")
                    .setMessage(error).setPositiveButton(AndroidText.text("Fechar"), null).show();
        });
    }

    @Override
    public void notice(String message) {
        runOnUiThread(() -> {
            if (!closing) Toast.makeText(getApplicationContext(), message, Toast.LENGTH_SHORT).show();
        });
    }

    @Override
    public void saveFailed(String error) {
        runOnUiThread(() -> Toast.makeText(getApplicationContext(),
                getString(R.string.save_failed, error), Toast.LENGTH_LONG).show());
    }

    @Override
    public void audioUnavailable() {
        runOnUiThread(() -> {
            if (!closing) status.setText(getString(R.string.audio_unavailable, status.getText()));
        });
    }

    @Override
    public void stateChanged() {
        runOnUiThread(() -> {
            if (!closing) updateToolbarStates();
        });
    }

    @Override
    public void rumbleChanged(boolean activeRumble) {
        int intensity = game == null ? 100 : game.settings.number("controls.vibrationIntensity", 100, 0, 100);
        if (intensity <= 0) return;
        int amplitude = Math.max(1, Math.min(255, Math.round(255f * intensity / 100f)));
        boolean vibratedController = false;
        for (AndroidGamepadRegistry.DeviceInfo info : pads.connectedDevices()) {
            if (info.player != 1) continue;
            InputDevice device = InputDevice.getDevice(info.deviceId);
            if (device != null) {
                VibratorManager vm = device.getVibratorManager();
                Vibrator vib = vm == null ? null : vm.getDefaultVibrator();
                if (vib != null && vib.hasVibrator()) {
                    if (activeRumble) {
                        vib.vibrate(VibrationEffect.createOneShot(180, amplitude));
                    } else {
                        vib.cancel();
                    }
                    vibratedController = true;
                }
            }
        }
        if (!vibratedController) {
            VibratorManager sysVm = getSystemService(VibratorManager.class);
            Vibrator vib = sysVm == null ? null : sysVm.getDefaultVibrator();
            if (vib != null && vib.hasVibrator()) {
                if (activeRumble) vib.vibrate(VibrationEffect.createOneShot(120, amplitude));
                else vib.cancel();
            }
        }
    }

    // --- Gamepad Discovery, Hot-Plug, KeyEvent & MotionEvent ---

    void refreshConnectedGamepads() {
        if (inputManager == null) return;
        for (int id : inputManager.getInputDeviceIds()) {
            registerIfGamepad(id, false);
        }
        applyTouchOverlayPreferences();
    }

    private void registerIfGamepad(int deviceId, boolean allowAutoWizard) {
        InputDevice device = InputDevice.getDevice(deviceId);
        if (device == null || device.isVirtual()) return;
        int sources = device.getSources();
        boolean isPad = (sources & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (sources & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        if (!isPad) return;
        int battery = readBatteryPercent(device);
        String conn = device.isExternal() ? "Externo (Bluetooth/USB)" : "Integrado";
        AndroidGamepadRegistry.DeviceInfo info = pads.register(
                deviceId, device.getDescriptor(), device.getName(),
                device.getVendorId(), device.getProductId(), conn, battery);
        if (allowAutoWizard && pads.needsAutoWizard(info) && !closing && active) {
            runOnUiThread(() -> {
                if (!closing) {
                    Toast.makeText(getApplicationContext(),
                            "Controle genérico detectado (" + info.name + "). Abrindo assistente de mapeamento…",
                            Toast.LENGTH_SHORT).show();
                    dialogs.showMappingWizardDialog(info);
                }
            });
        }
    }

    private static int readBatteryPercent(InputDevice device) {
        BatteryState state = device.getBatteryState();
        if (state == null || !state.isPresent()) return -1;
        float cap = state.getCapacity();
        if (Float.isNaN(cap) || cap < 0f) return -1;
        return Math.max(0, Math.min(100, Math.round(cap * 100f)));
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        boolean fromPad = event.isFromSource(InputDevice.SOURCE_GAMEPAD)
                || event.isFromSource(InputDevice.SOURCE_DPAD)
                || event.isFromSource(InputDevice.SOURCE_JOYSTICK);
        if (!choosingEntry && fromPad && game != null) {
            int id = event.getDeviceId();
            if (pads.byDeviceId(id) == null) registerIfGamepad(id, true);
            Button mapped = pads.mapKey(id, type, event.getKeyCode());
            if (mapped != null) {
                int mask = keys.get(id);
                if (event.getAction() == KeyEvent.ACTION_DOWN) mask |= bit(mapped);
                if (event.getAction() == KeyEvent.ACTION_UP) mask &= ~bit(mapped);
                keys.put(id, mask);
                publishButtons();
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (!choosingEntry && game != null && event.isFromSource(InputDevice.SOURCE_JOYSTICK)
                && event.getAction() == MotionEvent.ACTION_MOVE) {
            int id = event.getDeviceId();
            if (pads.byDeviceId(id) == null) registerIfGamepad(id, true);
            InputDevice device = event.getDevice();
            float hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X);
            float hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
            float leftX = event.getAxisValue(MotionEvent.AXIS_X);
            float leftY = event.getAxisValue(MotionEvent.AXIS_Y);
            float rightX = axisOrFallback(event, device, MotionEvent.AXIS_Z, MotionEvent.AXIS_RX);
            float rightY = axisOrFallback(event, device, MotionEvent.AXIS_RZ, MotionEvent.AXIS_RY);
            float leftTrigger = Math.max(
                    triggerAxis(event, device, MotionEvent.AXIS_LTRIGGER),
                    triggerAxis(event, device, MotionEvent.AXIS_BRAKE));
            float rightTrigger = Math.max(
                    triggerAxis(event, device, MotionEvent.AXIS_RTRIGGER),
                    triggerAxis(event, device, MotionEvent.AXIS_GAS));
            double dzL = game.settings.number("controls.deadZoneLeft", 20, 0, 50) / 100.0;
            double dzR = game.settings.number("controls.deadZoneRight", 20, 0, 50) / 100.0;
            float trig = game.settings.number("controls.triggerThreshold", 35, 10, 80) / 100f;

            AndroidGamepadMapper.MotionResult mapped = AndroidGamepadMapper.mapMotion(
                    type, hatX, hatY, leftX, leftY, rightX, rightY, leftTrigger, rightTrigger, dzL, dzR, trig);
            int playerIdx = Math.max(0, Math.min(3, pads.playerForDevice(id) - 1));
            if (type == ConsoleType.N64 || type == ConsoleType.GAMECUBE || type == ConsoleType.N3DS) {
                physicalSticks[playerIdx] = mapped.stick();
                physicalCSticks[playerIdx] = mapped.rightStick();
                physicalLeftTriggers[playerIdx] = mapped.leftTrigger();
                physicalRightTriggers[playerIdx] = mapped.rightTrigger();
                publishSticks();
            }
            axes.put(id, mapped.buttonMask());
            pads.updateMotionDiagnostics(id, hatX, hatY, leftX, leftY, rightX, rightY,
                    leftTrigger, rightTrigger, keys.get(id) | mapped.buttonMask());
            publishButtons();
            return true;
        }
        return super.onGenericMotionEvent(event);
    }

    private static float triggerAxis(MotionEvent event, InputDevice device, int axis) {
        if (device == null) {
            return AndroidGamepadMapper.normalizeTrigger(event.getAxisValue(axis), 0f, 1f);
        }
        InputDevice.MotionRange range = device.getMotionRange(axis, event.getSource());
        if (range == null) return 0f;
        return AndroidGamepadMapper.normalizeTrigger(event.getAxisValue(axis), range.getMin(), range.getMax());
    }

    private static float axisOrFallback(MotionEvent event, InputDevice device, int primary, int fallback) {
        float primaryValue = event.getAxisValue(primary);
        if (device == null || device.getMotionRange(primary, event.getSource()) != null
                || Math.abs(primaryValue) > 0.01f) {
            return primaryValue;
        }
        return event.getAxisValue(fallback);
    }

    private static int bit(Button button) {
        return AndroidGamepadMapper.bit(button);
    }

    private void publishButtons() {
        int[] masks = new int[4];
        masks[0] = touch | accessible;
        for (int i = 0; i < keys.size(); i++) {
            int p = Math.max(0, Math.min(3, pads.playerForDevice(keys.keyAt(i)) - 1));
            masks[p] |= keys.valueAt(i);
        }
        for (int i = 0; i < axes.size(); i++) {
            int p = Math.max(0, Math.min(3, pads.playerForDevice(axes.keyAt(i)) - 1));
            masks[p] |= axes.valueAt(i);
        }
        for (int p = 0; p < 4; p++) {
            game.setPlayerButtons(p, masks[p]);
        }
    }

    private void publishSticks() {
        game.setPlayerStick(0, analog != null && analog.isPressed() ? analog.position() : physicalSticks[0]);
        game.setPlayerAnalogExtras(0, physicalCSticks[0], physicalLeftTriggers[0], physicalRightTriggers[0]);
        for (int p = 1; p < 4; p++) {
            game.setPlayerStick(p, physicalSticks[p]);
            game.setPlayerAnalogExtras(p, physicalCSticks[p], physicalLeftTriggers[p], physicalRightTriggers[p]);
        }
    }

    private void clearInputs() {
        touch = 0;
        accessible = 0;
        keys.clear();
        axes.clear();
        surface.clearTouch();
        for (int p = 0; p < 4; p++) {
            physicalSticks[p] = Preview.Point.CENTER;
            physicalCSticks[p] = Preview.Point.CENTER;
            physicalLeftTriggers[p] = 0f;
            physicalRightTriggers[p] = 0f;
        }
        if (analog != null) analog.release();
        publishSticks();
        publishButtons();
    }

    @Override
    public void onInputDeviceAdded(int id) {
        registerIfGamepad(id, true);
        applyTouchOverlayPreferences();
    }

    @Override
    public void onInputDeviceChanged(int id) {
        onInputDeviceRemoved(id);
        registerIfGamepad(id, false);
        applyTouchOverlayPreferences();
    }

    @Override
    public void onInputDeviceRemoved(int id) {
        AndroidGamepadRegistry.DeviceInfo removed = pads.byDeviceId(id);
        int playerIdx = removed == null ? -1 : removed.player - 1;
        pads.unregister(id);
        keys.delete(id);
        axes.delete(id);
        if (playerIdx >= 0 && playerIdx < 4) {
            physicalSticks[playerIdx] = Preview.Point.CENTER;
            physicalCSticks[playerIdx] = Preview.Point.CENTER;
            physicalLeftTriggers[playerIdx] = 0f;
            physicalRightTriggers[playerIdx] = 0f;
            publishSticks();
        }
        publishButtons();
        applyTouchOverlayPreferences();
    }
}
