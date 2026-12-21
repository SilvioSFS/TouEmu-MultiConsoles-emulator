package org.example.touemu.android;

import org.example.touemu.core.AppInfo;
import org.example.touemu.core.GraphicsQuality;
import org.example.touemu.core.PixelScaler;
import org.example.touemu.core.VisualGeneration;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

/**
 * Renders emulator frames onto a SurfaceView with full desktop display parity:
 * Pixel/Smooth/Scanlines/LCD/CRT filters, Native/4:3/Stretch aspect ratios, integer scaling,
 * GB/GBC palettes, N64 16:9 widescreen, DS layouts + screen swap, themed background and FPS HUD.
 */
final class GameSurface extends SurfaceView implements SurfaceHolder.Callback {
    enum Filter {
        PIXEL("Pixel perfeito"),
        SMOOTH("Suavizado"),
        SCANLINES("Scanlines"),
        LCD("Grade de LCD"),
        CRT("CRT");

        final String label;
        Filter(String label) { this.label = label; }
    }

    enum Aspect {
        NATIVE("Original"),
        FOUR_THREE("4:3"),
        STRETCH("Esticar");

        final String label;
        Aspect(String label) { this.label = label; }
    }

    enum Palette {
        ORIGINAL("Original"),
        GREEN("Verde clássico", 0x18260E, 0x536830, 0x8DAD43, 0xD0E878),
        GRAY("Cinza", 0x101010, 0x575757, 0xA7A7A7, 0xF5F5F5),
        AMBER("Âmbar", 0x271509, 0x694127, 0xB97738, 0xFFD47D);

        final String label;
        private final int[] colors;

        Palette(String label, int... colors) {
            this.label = label;
            this.colors = colors;
        }

        boolean isOriginal() { return colors.length == 0; }

        void applyTo(int[] pixels, int count) {
            if (colors.length == 0) return;
            for (int i = 0; i < count; i++) {
                int argb = pixels[i];
                int lum = (((argb >>> 16) & 255) * 54 + ((argb >>> 8) & 255) * 183 + (argb & 255) * 19) >>> 8;
                pixels[i] = 0xFF000000 | colors[lum >>> 6];
            }
        }
    }

    private final Paint bitmapPaint = new Paint();
    private final Paint overlayPaint = new Paint();
    private final Paint crtPaint = new Paint();
    private final Paint hudBgPaint = new Paint();
    private final Paint hudTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint welcomeTitlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint welcomeSloganPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint welcomeSubPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private volatile boolean ready;
    private volatile boolean hasFrame;
    private volatile boolean horizontal;
    private volatile Preview.Viewport touchArea;
    private volatile Preview.Point stylus;
    private volatile Filter filter = Filter.PIXEL;
    private volatile boolean disableHeavyFilters;
    private volatile Aspect aspect = Aspect.NATIVE;
    private volatile boolean integerScale;
    private volatile boolean n64Widescreen;
    private volatile GraphicsQuality.Settings quality;
    private Bitmap scaledBitmap;
    private int[] sourcePixels;
    private int[] scaledPixels;
    private volatile int backgroundColor = 0xFF14121B;
    private volatile int accentColor = 0xFFCAB8FF;
    private volatile VisualGeneration.Style visualStyle = VisualGeneration.Level.GBC_GBA.style();
    private volatile boolean reduceMotion;
    private volatile String hudText = "";
    private int pointer = -1;
    private int crtX, crtY, crtW, crtH;

    GameSurface(Context context) {
        super(context);
        getHolder().addCallback(this);
        setKeepScreenOn(true);
        hudBgPaint.setColor(0xB814121B);
        hudTextPaint.setColor(0xFFCAB8FF);
        float density = context.getResources().getDisplayMetrics().density;
        hudTextPaint.setTextSize(density * 12f);
        welcomeTitlePaint.setColor(0xFFF3EEFF);
        welcomeTitlePaint.setTextAlign(Paint.Align.CENTER);
        welcomeTitlePaint.setTextSize(density * 28f);
        welcomeSloganPaint.setColor(0xFFCAB8FF);
        welcomeSloganPaint.setTextAlign(Paint.Align.CENTER);
        welcomeSloganPaint.setTextSize(density * 15f);
        welcomeSubPaint.setColor(0xFFB5AACD);
        welcomeSubPaint.setTextAlign(Paint.Align.CENTER);
        welcomeSubPaint.setTextSize(density * 13f);
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        ready = true;
        if (!hasFrame) drawWelcome();
    }
    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        horizontal = width > height;
        clearTouch();
        if (!hasFrame) drawWelcome();
    }
    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        ready = false;
        clearTouch();
    }

    boolean horizontal() { return horizontal; }
    Preview.Point stylus() { return stylus; }

    void setDisplayOptions(Filter filter, boolean disableHeavyFilters, Aspect aspect,
                           boolean integerScale, boolean n64Widescreen) {
        this.filter = filter == null ? Filter.PIXEL : filter;
        this.disableHeavyFilters = disableHeavyFilters;
        this.aspect = aspect == null ? Aspect.NATIVE : aspect;
        this.integerScale = integerScale;
        this.n64Widescreen = n64Widescreen;
    }

    void setQuality(GraphicsQuality.Settings quality) {
        this.quality = quality;
    }

    void setThemeColors(int deskColor, int accentColor, VisualGeneration.Style style, boolean reduceMotion) {
        this.backgroundColor = deskColor;
        this.accentColor = accentColor;
        this.visualStyle = style == null ? VisualGeneration.FLAT_RETRO : style;
        this.reduceMotion = reduceMotion;
        hudTextPaint.setColor(accentColor);
        welcomeSloganPaint.setColor(accentColor);
        if (ready && !hasFrame) drawWelcome();
    }

    void drawWelcome() {
        if (!ready) return;
        SurfaceHolder holder = getHolder();
        Canvas canvas = holder.lockCanvas();
        if (canvas == null) return;
        try {
            int cw = canvas.getWidth();
            int ch = canvas.getHeight();
            canvas.drawColor(backgroundColor);
            VisualGeneration.Style v = visualStyle;
            if (v.depth() >= 0.75f) {
                int inset = Math.max(12, Math.min(cw, ch) / 16);
                int shift = v.depth() >= 0.90f && !reduceMotion ? 10 : 5;
                overlayPaint.setColor(Color.argb(36, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor)));
                canvas.drawRect(inset + shift, inset + shift, cw - inset + shift, ch - inset + shift, overlayPaint);
                overlayPaint.setColor(Color.argb(24, 255, 255, 255));
                canvas.drawRect(inset, inset, cw - inset, ch - inset, overlayPaint);
            }
            float cx = cw * 0.5f;
            float cy = ch * 0.5f;
            canvas.drawText(AppInfo.NAME, cx, cy - welcomeTitlePaint.getTextSize() * 0.7f, welcomeTitlePaint);
            canvas.drawText(AppInfo.SLOGAN, cx, cy + welcomeSloganPaint.getTextSize() * 0.4f, welcomeSloganPaint);
            canvas.drawText("GBA · GB/GBC · NES · DS · N64", cx, cy + welcomeSloganPaint.getTextSize() * 2.1f, welcomeSubPaint);
        } finally {
            holder.unlockCanvasAndPost(canvas);
        }
    }

    void setHudText(String text) {
        this.hudText = text == null ? "" : text;
    }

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

    private Bitmap applyPixelScaler(Bitmap srcBmp, int sw, int sh, GraphicsQuality.Settings q) {
        int count = sw * sh;
        if (sourcePixels == null || sourcePixels.length != count) sourcePixels = new int[count];
        srcBmp.getPixels(sourcePixels, 0, sw, 0, 0, sw, sh);
        GraphicsQuality.Upscaler2D up = q.upscaler2d();
        int outW = up == GraphicsQuality.Upscaler2D.NONE ? sw : sw * 2;
        int outH = up == GraphicsQuality.Upscaler2D.NONE ? sh : sh * 2;
        int outCount = outW * outH;
        if (scaledPixels == null || scaledPixels.length != outCount) scaledPixels = new int[outCount];
        if (scaledBitmap == null || scaledBitmap.getWidth() != outW || scaledBitmap.getHeight() != outH) {
            scaledBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        }
        if (up == GraphicsQuality.Upscaler2D.SCALE2X) {
            PixelScaler.scale2x(sourcePixels, sw, sh, scaledPixels);
        } else if (up == GraphicsQuality.Upscaler2D.EDGE_SMOOTH) {
            PixelScaler.edgeSmooth2x(sourcePixels, sw, sh, scaledPixels);
        } else {
            PixelScaler.antiAlias(sourcePixels, sw, sh, scaledPixels);
        }
        scaledBitmap.setPixels(scaledPixels, 0, outW, 0, 0, outW, outH);
        return scaledBitmap;
    }

    void drawFrame(Bitmap bitmap, Rect destination, boolean ds, boolean dsSingle, boolean dsInverted, boolean n64) {
        if (!ready) return;
        hasFrame = true;
        SurfaceHolder holder = getHolder();
        Canvas canvas = holder.lockCanvas();
        if (canvas == null) return;
        try {
            int cw = canvas.getWidth();
            int ch = canvas.getHeight();
            int sw = bitmap.getWidth();
            int sh = bitmap.getHeight();
            computeDestination(cw, ch, sw, sh, n64, destination);
            canvas.drawColor(backgroundColor);

            GraphicsQuality.Settings q = quality;
            boolean enhanced = q != null && q.hasEnhancements();
            Filter active;
            boolean bilinear;
            Bitmap toDraw = bitmap;
            if (enhanced) {
                active = disableHeavyFilters ? Filter.PIXEL : switch (q.overlay()) {
                    case NONE -> Filter.PIXEL;
                    case SCANLINES -> Filter.SCANLINES;
                    case LCD -> Filter.LCD;
                    case CRT -> Filter.CRT;
                };
                bilinear = q.bilinear() || active == Filter.CRT;
                if (!disableHeavyFilters && (q.upscaler2d() != GraphicsQuality.Upscaler2D.NONE || q.antiAliasing3d())) {
                    toDraw = applyPixelScaler(bitmap, sw, sh, q);
                }
            } else {
                active = disableHeavyFilters ? Filter.PIXEL : filter;
                bilinear = active == Filter.SMOOTH || active == Filter.CRT;
            }
            bitmapPaint.setFilterBitmap(bilinear);
            canvas.drawBitmap(toDraw, null, destination, bitmapPaint);
            drawFilterOverlay(canvas, active, destination, sw, sh);
            drawHud(canvas);

            touchArea = ds ? new Preview.Viewport(destination.left, destination.top,
                    destination.width(), destination.height(), sw > sh, dsSingle, dsInverted) : null;
        } finally {
            holder.unlockCanvasAndPost(canvas);
        }
    }

    private void computeDestination(int cw, int ch, int sw, int sh, boolean n64, Rect dst) {
        if (aspect == Aspect.STRETCH) {
            dst.set(0, 0, cw, ch);
            return;
        }
        float targetRatio;
        if (n64 && n64Widescreen) {
            targetRatio = 16f / 9f;
        } else if (aspect == Aspect.FOUR_THREE) {
            targetRatio = 4f / 3f;
        } else {
            targetRatio = (float) sw / sh;
        }
        int w;
        int h;
        GraphicsQuality.Settings q = quality;
        boolean useInteger = q != null && q.hasEnhancements() ? q.integerScale() : integerScale;
        if (useInteger && aspect == Aspect.NATIVE && !(n64 && n64Widescreen) && cw >= sw && ch >= sh) {
            int factor = Math.max(1, Math.min(cw / sw, ch / sh));
            w = sw * factor;
            h = sh * factor;
        } else {
            float canvasRatio = (float) cw / Math.max(1, ch);
            if (canvasRatio > targetRatio) {
                h = ch;
                w = Math.round(ch * targetRatio);
            } else {
                w = cw;
                h = Math.round(cw / targetRatio);
            }
        }
        int left = (cw - w) / 2;
        int top = (ch - h) / 2;
        dst.set(left, top, left + w, top + h);
    }

    private void drawFilterOverlay(Canvas canvas, Filter active, Rect dst, int sw, int sh) {
        if (active == Filter.SCANLINES || active == Filter.CRT) {
            overlayPaint.setColor(Color.argb(active == Filter.CRT ? 72 : 55, 0, 0, 0));
            float step = Math.max(2f, (float) dst.height() / Math.max(1, sh));
            for (float y = dst.top; y < dst.bottom; y += step) {
                canvas.drawRect(dst.left, y + step * 0.5f, dst.right, y + step, overlayPaint);
            }
        } else if (active == Filter.LCD) {
            overlayPaint.setColor(Color.argb(46, 0, 0, 0));
            float stepX = Math.max(2f, (float) dst.width() / Math.max(1, sw));
            float stepY = Math.max(2f, (float) dst.height() / Math.max(1, sh));
            if (stepX >= 2.5f && stepY >= 2.5f) {
                for (float x = dst.left; x < dst.right; x += stepX) {
                    canvas.drawLine(x, dst.top, x, dst.bottom, overlayPaint);
                }
                for (float y = dst.top; y < dst.bottom; y += stepY) {
                    canvas.drawLine(dst.left, y, dst.right, y, overlayPaint);
                }
            }
        }
        if (active == Filter.CRT && dst.width() > 0 && dst.height() > 0) {
            if (crtPaint.getShader() == null || crtX != dst.left || crtY != dst.top
                    || crtW != dst.width() || crtH != dst.height()) {
                crtX = dst.left;
                crtY = dst.top;
                crtW = dst.width();
                crtH = dst.height();
                float radius = Math.max(crtW, crtH) * 0.65f;
                crtPaint.setShader(new RadialGradient(
                        dst.exactCenterX(), dst.exactCenterY(), radius,
                        new int[]{0x00000000, 0x88000000},
                        new float[]{0.45f, 1.0f}, Shader.TileMode.CLAMP));
            }
            canvas.drawRect(dst, crtPaint);
        }
    }

    private void drawHud(Canvas canvas) {
        String text = hudText;
        if (text == null || text.isEmpty()) return;
        float pad = hudTextPaint.getTextSize() * 0.45f;
        float tw = hudTextPaint.measureText(text);
        float th = hudTextPaint.getTextSize();
        float left = canvas.getWidth() - tw - pad * 3f;
        float top = pad;
        canvas.drawRect(left, top, canvas.getWidth() - pad, top + th + pad * 1.5f, hudBgPaint);
        canvas.drawText(text, left + pad, top + th + pad * 0.2f, hudTextPaint);
    }
}
