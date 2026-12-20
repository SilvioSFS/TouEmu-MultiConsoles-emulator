package org.example.touemu.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.hardware.input.InputManager;
import android.os.Bundle;
import android.util.SparseIntArray;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.Input.Button;

import java.util.List;

public final class MainActivity extends Activity implements InputManager.InputDeviceListener, GameSession.Listener {
    private static final int OPEN_ROM = 1;
    private final SparseIntArray keys = new SparseIntArray();
    private final SparseIntArray axes = new SparseIntArray();
    private int touch;
    private int accessible;
    private GameSession game;
    private GameSurface surface;
    private LinearLayout controls;
    private ConsoleType type;
    private VirtualStick analog;
    private Preview.Point physicalStick = Preview.Point.CENTER;
    private int stickDevice = -1;
    private InputManager inputManager;
    private android.widget.Button open;
    private TextView status;
    private boolean closing;
    private boolean choosingEntry;
    private boolean active;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        var root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(30, 28, 42));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });

        var toolbar = new LinearLayout(this);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        open = new android.widget.Button(this);
        open.setText(R.string.open_rom);
        open.setOnClickListener(view -> {
            var picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            picker.addCategory(Intent.CATEGORY_OPENABLE);
            picker.setType("*/*");
            startActivityForResult(picker, OPEN_ROM);
        });
        toolbar.addView(open);
        status = new TextView(this);
        status.setText(R.string.consoles);
        status.setTextColor(Color.WHITE);
        status.setMaxLines(2);
        toolbar.addView(status, new LinearLayout.LayoutParams(0, dp(48), 1));
        status.setGravity(Gravity.CENTER_VERTICAL);
        var about = new android.widget.Button(this);
        about.setText(R.string.about);
        about.setOnClickListener(view -> new AlertDialog.Builder(this).setTitle("TouEmu")
                .setMessage("TouEmu e binjnes usam licença MIT. mGBA 0.10.5 usa MPL 2.0.\n\n"
                        + "Fontes do mGBA: https://github.com/mgba-emu/mgba/tree/0.10.5\n"
                        + "Fontes do binjnes: https://github.com/binji/binjnes/tree/e2f5871a28ff189daa82b70be9324a42e2aaf9fd")
                .setPositiveButton("Fechar", null).show());
        toolbar.addView(about);
        root.addView(toolbar);

        surface = new GameSurface(this);
        root.addView(surface, new LinearLayout.LayoutParams(-1, 0, 1));
        controls = new LinearLayout(this);
        root.addView(controls, new LinearLayout.LayoutParams(-1, -2));
        configureControls();
        setContentView(root);

        inputManager = getSystemService(InputManager.class);
        inputManager.registerInputDeviceListener(this, null);
        game = new GameSession(surface, getContentResolver(), getCacheDir().toPath(), getFilesDir().toPath(), this);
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
            analog.setOnChange(this::publishStick);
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
        game.playing(active && hasWindowFocus() && !choosingEntry);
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
        if (requestCode == OPEN_ROM && result == RESULT_OK && data != null && data.getData() != null) {
            open.setEnabled(false);
            game.open(data.getData());
        }
    }

    @Override
    public void chooseEntry(List<String> entries) {
        runOnUiThread(() -> {
            if (closing) return;
            choosingEntry = true;
            updatePlaying();
            var dialog = new AlertDialog.Builder(this).setTitle("Escolher ROM do ZIP")
                    .setItems(entries.toArray(String[]::new), (window, position) ->
                            game.selectEntry(entries.get(position)))
                    .setNegativeButton("Cancelar", (window, which) -> cancelArchive())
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
            open.setEnabled(true);
        }
    }

    @Override
    public void opened(String title, ConsoleType console) {
        runOnUiThread(() -> {
            if (closing) return;
            clearInputs();
            type = console;
            configureControls();
            open.setEnabled(true);
            status.setTextSize(type.experimental() ? 12 : 14);
            status.setText(switch (type) {
                case NDS -> getString(R.string.ds_title, title);
                case N64 -> getString(R.string.n64_title, title);
                default -> title;
            });
        });
    }

    @Override
    public void failed(String error) {
        runOnUiThread(() -> {
            if (closing) return;
            open.setEnabled(true);
            new AlertDialog.Builder(this).setTitle("Falha na emulação")
                    .setMessage(error).setPositiveButton("Fechar", null).show();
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
    public boolean dispatchKeyEvent(KeyEvent event) {
        Button mapped = switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_UP -> Button.UP;
            case KeyEvent.KEYCODE_DPAD_DOWN -> Button.DOWN;
            case KeyEvent.KEYCODE_DPAD_LEFT -> Button.LEFT;
            case KeyEvent.KEYCODE_DPAD_RIGHT -> Button.RIGHT;
            case KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_1 -> Button.A;
            case KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_2 -> Button.B;
            case KeyEvent.KEYCODE_BUTTON_X -> type == ConsoleType.NDS ? Button.X : null;
            case KeyEvent.KEYCODE_BUTTON_Y -> type == ConsoleType.NDS ? Button.Y : null;
            case KeyEvent.KEYCODE_BUTTON_L2 -> type == ConsoleType.N64 ? Button.Z : Button.L;
            case KeyEvent.KEYCODE_BUTTON_R2 -> Button.R;
            case KeyEvent.KEYCODE_BUTTON_Z -> type == ConsoleType.N64 ? Button.Z : null;
            case KeyEvent.KEYCODE_BUTTON_L1 -> Button.L;
            case KeyEvent.KEYCODE_BUTTON_R1 -> Button.R;
            case KeyEvent.KEYCODE_BUTTON_START -> Button.START;
            case KeyEvent.KEYCODE_BUTTON_SELECT -> Button.SELECT;
            default -> null;
        };
        if (!choosingEntry && mapped != null && game != null
                && (event.isFromSource(InputDevice.SOURCE_GAMEPAD) || event.isFromSource(InputDevice.SOURCE_DPAD)
                || event.isFromSource(InputDevice.SOURCE_JOYSTICK))) {
            int id = event.getDeviceId();
            int mask = keys.get(id);
            if (event.getAction() == KeyEvent.ACTION_DOWN) mask |= bit(mapped);
            if (event.getAction() == KeyEvent.ACTION_UP) mask &= ~bit(mapped);
            keys.put(id, mask);
            publishButtons();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (!choosingEntry && game != null && event.isFromSource(InputDevice.SOURCE_JOYSTICK)
                && event.getAction() == MotionEvent.ACTION_MOVE) {
            InputDevice device = event.getDevice();
            float leftTrigger = Math.max(
                    triggerAxis(event, device, MotionEvent.AXIS_LTRIGGER),
                    triggerAxis(event, device, MotionEvent.AXIS_BRAKE));
            float rightTrigger = Math.max(
                    triggerAxis(event, device, MotionEvent.AXIS_RTRIGGER),
                    triggerAxis(event, device, MotionEvent.AXIS_GAS));
            float rightX = axisOrFallback(event, device, MotionEvent.AXIS_Z, MotionEvent.AXIS_RX);
            float rightY = axisOrFallback(event, device, MotionEvent.AXIS_RZ, MotionEvent.AXIS_RY);
            AndroidGamepadMapper.MotionResult mapped = AndroidGamepadMapper.mapMotion(
                    type,
                    event.getAxisValue(MotionEvent.AXIS_HAT_X),
                    event.getAxisValue(MotionEvent.AXIS_HAT_Y),
                    event.getAxisValue(MotionEvent.AXIS_X),
                    event.getAxisValue(MotionEvent.AXIS_Y),
                    rightX, rightY, leftTrigger, rightTrigger);
            if (type == ConsoleType.N64) {
                stickDevice = event.getDeviceId();
                physicalStick = mapped.stick();
                publishStick();
            }
            axes.put(event.getDeviceId(), mapped.buttonMask());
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
        if (range == null) {
            return 0f;
        }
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
        int mask = touch | accessible;
        for (int i = 0; i < keys.size(); i++) mask |= keys.valueAt(i);
        for (int i = 0; i < axes.size(); i++) mask |= axes.valueAt(i);
        game.buttons(mask);
    }

    private void publishStick() {
        game.stick(analog != null && analog.isPressed() ? analog.position() : physicalStick);
    }

    private void clearInputs() {
        touch = 0;
        accessible = 0;
        keys.clear();
        axes.clear();
        surface.clearTouch();
        stickDevice = -1;
        physicalStick = Preview.Point.CENTER;
        if (analog != null) analog.release();
        publishStick();
        publishButtons();
    }

    @Override public void onInputDeviceAdded(int id) { }
    @Override public void onInputDeviceChanged(int id) { onInputDeviceRemoved(id); }
    @Override public void onInputDeviceRemoved(int id) {
        keys.delete(id);
        axes.delete(id);
        if (id == stickDevice) {
            physicalStick = Preview.Point.CENTER;
            stickDevice = -1;
            publishStick();
        }
        publishButtons();
    }
}
