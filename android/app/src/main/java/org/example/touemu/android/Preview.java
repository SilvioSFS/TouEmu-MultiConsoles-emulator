package org.example.touemu.android;

import org.example.touemu.core.ExperimentalConsole;
import org.example.touemu.gamecube.GameCubeConsole;
import org.example.touemu.n3ds.N3dsConsole;
import org.example.touemu.n64.N64Console;
import org.example.touemu.nds.NdsConsole;

/** Applies Android touch, DS screen layout and N64 analog controls to the experimental consoles. */
final class Preview {
    enum DsLayoutMode { AUTO, VERTICAL, HORIZONTAL, SINGLE }

    record Point(int x, int y) {
        static final Point CENTER = new Point(0, 0);

        static Point stick(float x, float y) {
            double radius = Math.max(1, Math.hypot(x, y));
            return new Point((int) Math.round(80 * x / radius), (int) Math.round(-80 * y / radius));
        }
    }

    record Viewport(int left, int top, int width, int height, boolean horizontal, boolean single, boolean inverted) {
        Viewport(int left, int top, int width, int height, boolean horizontal) {
            this(left, top, width, height, horizontal, false, false);
        }

        static Viewport fit(int width, int height, int sourceWidth, int sourceHeight) {
            return fit(width, height, sourceWidth, sourceHeight, false, false);
        }

        static Viewport fit(int width, int height, int sourceWidth, int sourceHeight, boolean single, boolean inverted) {
            float scale = Math.min((float) width / sourceWidth, (float) height / sourceHeight);
            int w = Math.round(sourceWidth * scale);
            int h = Math.round(sourceHeight * scale);
            return new Viewport((width - w) / 2, (height - h) / 2, w, h, sourceWidth > sourceHeight, single, inverted);
        }

        /** Maps a touch coordinate into DS bottom-screen pixels (0..255, 0..191), or null outside. */
        Point stylus(float x, float y) {
            float u = x - left, v = y - top;
            if (u < 0 || v < 0 || u >= width || v >= height) return null;
            if (single) {
                // In SINGLE layout, touch is active only when the bottom screen is the displayed one (inverted).
                if (!inverted) return null;
                int px = Math.min(255, (int) (u * 256 / width));
                int py = Math.min(191, (int) (v * 192 / height));
                return new Point(px, py);
            }
            int px = (int) (u * (horizontal ? 512 : 256) / width);
            int py = (int) (v * (horizontal ? 192 : 384) / height);
            if (horizontal) {
                if (inverted) {
                    if (px >= 256) return null;
                } else {
                    px -= 256;
                    if (px < 0) return null;
                }
            } else {
                if (inverted) {
                    if (py >= 192) return null;
                } else {
                    py -= 192;
                    if (py < 0) return null;
                }
            }
            return px < 0 || py < 0 || px >= 256 || py >= 192 ? null : new Point(px, py);
        }
    }

    void applyInput(ExperimentalConsole console, Point stylus, Point stick, boolean horizontal) {
        applyInput(console, stylus, stick, horizontal, DsLayoutMode.AUTO, false);
    }

    void applyInput(ExperimentalConsole console, Point stylus, Point stick, boolean horizontal,
                    DsLayoutMode layoutMode, boolean swapScreens) {
        if (console instanceof NdsConsole ds) {
            NdsConsole.Layout layout = switch (layoutMode) {
                case AUTO -> horizontal ? NdsConsole.Layout.HORIZONTAL : NdsConsole.Layout.VERTICAL;
                case VERTICAL -> NdsConsole.Layout.VERTICAL;
                case HORIZONTAL -> NdsConsole.Layout.HORIZONTAL;
                case SINGLE -> NdsConsole.Layout.SINGLE;
            };
            ds.setLayout(layout, swapScreens);
            if (stylus == null) ds.setTouch(0, 0, false);
            else ds.setTouch(stylus.x(), stylus.y(), true);
        } else if (console instanceof N64Console n64) {
            n64.port(1).setStick(stick.x(), stick.y());
        } else if (console instanceof N3dsConsole n3ds) {
            n3ds.n3dsInput().setCirclePadNormalized(stick.x() / 80.0f, stick.y() / 80.0f);
            if (stylus == null) n3ds.n3dsInput().setTouch(0, 0, false);
            else n3ds.n3dsInput().setTouch(stylus.x() * 320 / 256, stylus.y() * 240 / 192, true);
        } else if (console instanceof GameCubeConsole gc) {
            gc.port(1).setMainStickNormalized(stick.x() / 80.0f, stick.y() / 80.0f);
        }
    }
}
