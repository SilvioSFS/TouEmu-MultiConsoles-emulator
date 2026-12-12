package org.example.touemu.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

final class GameSurface extends SurfaceView implements SurfaceHolder.Callback {
    private volatile boolean ready;

    GameSurface(Context context) {
        super(context);
        getHolder().addCallback(this);
        setKeepScreenOn(true);
    }

    @Override public void surfaceCreated(SurfaceHolder holder) { ready = true; }
    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }
    @Override public void surfaceDestroyed(SurfaceHolder holder) { ready = false; }

    void drawFrame(Bitmap bitmap, Rect destination) {
        if (!ready) return;
        SurfaceHolder holder = getHolder();
        var canvas = holder.lockCanvas();
        if (canvas == null) return;
        try {
            int width = canvas.getWidth();
            int height = canvas.getHeight();
            float scale = Math.min((float) width / bitmap.getWidth(), (float) height / bitmap.getHeight());
            int outputWidth = Math.round(bitmap.getWidth() * scale);
            int outputHeight = Math.round(bitmap.getHeight() * scale);
            int left = (width - outputWidth) / 2;
            int top = (height - outputHeight) / 2;
            destination.set(left, top, left + outputWidth, top + outputHeight);
            canvas.drawColor(Color.BLACK);
            canvas.drawBitmap(bitmap, null, destination, null);
        } finally {
            holder.unlockCanvasAndPost(canvas);
        }
    }
}
