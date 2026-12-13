package org.example.touemu.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

final class GameSurface extends SurfaceView implements SurfaceHolder.Callback {
    private volatile boolean ready;
    private volatile boolean horizontal;
    private volatile Preview.Viewport touchArea;
    private volatile Preview.Point stylus;
    private int pointer = -1;

    GameSurface(Context context) {
        super(context);
        getHolder().addCallback(this);
        setKeepScreenOn(true);
    }

    @Override public void surfaceCreated(SurfaceHolder holder) { ready = true; }
    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        horizontal = width > height;
        clearTouch();
    }
    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        ready = false;
        clearTouch();
    }

    boolean horizontal() { return horizontal; }
    Preview.Point stylus() { return stylus; }

    void clearTouch() {
        pointer = -1;
        stylus = null;
        touchArea = null;
    }

    @Override
    public boolean performClick() {
        super.performClick();
        stylus = null;
        return true;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        Preview.Viewport area = touchArea;
        if (area == null) return false;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) pointer = event.getPointerId(0);
        int index = event.findPointerIndex(pointer);
        if (index < 0 || action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP
                || (action == MotionEvent.ACTION_POINTER_UP && event.getActionIndex() == index)) {
            if (action == MotionEvent.ACTION_UP && stylus != null) performClick();
            pointer = -1;
            stylus = null;
        } else {
            stylus = area.stylus(event.getX(index), event.getY(index));
        }
        return true;
    }

    void drawFrame(Bitmap bitmap, Rect destination, boolean ds) {
        if (!ready) return;
        SurfaceHolder holder = getHolder();
        var canvas = holder.lockCanvas();
        if (canvas == null) return;
        try {
            var area = Preview.Viewport.fit(canvas.getWidth(), canvas.getHeight(), bitmap.getWidth(), bitmap.getHeight());
            destination.set(area.left(), area.top(), area.left() + area.width(), area.top() + area.height());
            canvas.drawColor(Color.BLACK);
            canvas.drawBitmap(bitmap, null, destination, null);
            touchArea = ds ? area : null;
        } finally {
            holder.unlockCanvasAndPost(canvas);
        }
    }
}
