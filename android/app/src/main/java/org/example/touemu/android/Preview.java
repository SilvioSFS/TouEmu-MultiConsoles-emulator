package org.example.touemu.android;

import org.example.touemu.core.ExperimentalConsole;
import org.example.touemu.n64.N64Console;
import org.example.touemu.nds.NdsConsole;

/** The experimental cores expose instruction steps, not complete hardware frames. */
final class Preview {
    static final int RATE = 30;
    private static final int STEPS = 256;
    private int audioRemainder;

    record Point(int x, int y) {
        static final Point CENTER = new Point(0, 0);

        static Point stick(float x, float y) {
            double radius = Math.max(1, Math.hypot(x, y));
            return new Point((int) Math.round(80 * x / radius), (int) Math.round(-80 * y / radius));
        }
    }

    record Viewport(int left, int top, int width, int height, boolean horizontal) {
        static Viewport fit(int width, int height, int sourceWidth, int sourceHeight) {
            float scale = Math.min((float) width / sourceWidth, (float) height / sourceHeight);
            int w = Math.round(sourceWidth * scale);
            int h = Math.round(sourceHeight * scale);
            return new Viewport((width - w) / 2, (height - h) / 2, w, h, sourceWidth > sourceHeight);
        }

        // Only the lower physical screen accepts the stylus, on the right in landscape.
        Point stylus(float x, float y) {
            float u = x - left, v = y - top;
            if (u < 0 || v < 0 || u >= width || v >= height) return null;
            int px = (int) (u * (horizontal ? 512 : 256) / width);
            int py = (int) (v * (horizontal ? 192 : 384) / height);
            if (horizontal) px -= 256;
            else py -= 192;
            return px < 0 || py < 0 ? null : new Point(px, py);
        }
    }

    void advance(ExperimentalConsole console, Point stylus, Point stick, boolean horizontal) {
        if (console instanceof NdsConsole ds) {
            ds.setLayout(horizontal ? NdsConsole.Layout.HORIZONTAL : NdsConsole.Layout.VERTICAL, false);
            if (stylus == null) ds.setTouch(0, 0, false);
            else ds.setTouch(stylus.x(), stylus.y(), true);
            for (int i = 0; i < STEPS; i++) ds.step();
        } else if (console instanceof N64Console n64) {
            n64.port(1).setStick(stick.x(), stick.y());
            n64.advancePreview(false);
        }
        audioRemainder += console.audio().sampleRate();
        console.audio().advance(audioRemainder / RATE);
        audioRemainder %= RATE;
    }
}
