// SPDX-License-Identifier: MIT
package org.emu.android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

final class VirtualStick extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Runnable changed = () -> {};
    private Preview.Point position = Preview.Point.CENTER;
    private int pointer = -1;

    VirtualStick(Context context) {
        super(context);
        setContentDescription("Analógico do N64");
    }

    void setOnChange(Runnable changed) { this.changed = changed; }

    Preview.Point position() { return position; }

    void release() {
        pointer = -1;
        setPressed(false);
        position = Preview.Point.CENTER;
        changed.run();
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        float radius = Math.min(getWidth(), getHeight()) * 0.45f;
        float x = getWidth() / 2f, y = getHeight() / 2f;
        paint.setColor(0xff686e80);
        canvas.drawCircle(x, y, radius, paint);
        paint.setColor(0xff343445);
        canvas.drawCircle(x, y, radius * 0.94f, paint);
        paint.setColor(isPressed() ? 0xff69e2ff : 0xffcab8ff);
        canvas.drawCircle(x + position.x() * radius / 120f, y - position.y() * radius / 120f,
                radius / 3, paint);
    }

    @Override public boolean performClick() {
        super.performClick();
        release();
        return true;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            pointer = event.getPointerId(0);
            setPressed(true);
        }
        int index = event.findPointerIndex(pointer);
        if (action == MotionEvent.ACTION_UP && index >= 0) {
            performClick();
        } else if (index < 0 || action == MotionEvent.ACTION_CANCEL
                || (action == MotionEvent.ACTION_POINTER_UP && event.getActionIndex() == index)) {
            release();
        } else {
            float range = Math.min(getWidth(), getHeight()) * 0.3f;
            position = Preview.Point.stick((event.getX(index) - getWidth() / 2f) / range,
                    (event.getY(index) - getHeight() / 2f) / range);
            changed.run();
            invalidate();
        }
        return true;
    }
}
