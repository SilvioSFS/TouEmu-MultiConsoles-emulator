// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.n3ds.N3dsConsole;
import org.emu.nds.LinkedNdsConsole;
import org.emu.nds.NdsConsole;

import java.awt.Cursor;
import java.awt.Point;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import javax.swing.SwingUtilities;

/** Uses the same scaled rectangles as DisplayPanel, excluding the hinge and bezel. */
final class DsTouch extends MouseAdapter {
    private final DisplayPanel display;
    private NdsConsole console;
    private LinkedNdsConsole linkedDs;
    private N3dsConsole n3dsConsole;
    private NdsConsole.Layout layout;
    private boolean swapped;

    record LinkedTouch(int peer, int x, int y) { }

    DsTouch(DisplayPanel display) {
        this.display = display;
        display.addMouseListener(this);
        display.addMouseMotionListener(this);
    }

    void attach(NdsConsole ds, NdsConsole.Layout layout, boolean swapped) {
        release();
        console = ds;
        linkedDs = null;
        n3dsConsole = null;
        this.layout = layout;
        this.swapped = swapped;
        if (ds != null) ds.setLayout(layout, swapped);
        display.setCursor(null);
    }

    void attachLinked(LinkedNdsConsole linked, boolean swapped) {
        release();
        console = null;
        linkedDs = linked;
        n3dsConsole = null;
        this.layout = NdsConsole.Layout.VERTICAL;
        this.swapped = swapped;
        if (linked != null) linked.setInverted(swapped);
        display.setCursor(null);
    }

    void attach3ds(N3dsConsole n3ds) {
        release();
        console = null;
        linkedDs = null;
        n3dsConsole = n3ds;
        display.setCursor(null);
    }

    void release() {
        if (console != null) console.setTouch(0, 0, false);
        if (linkedDs != null) {
            linkedDs.setTouchFirst(0, 0, false);
            linkedDs.setTouchSecond(0, 0, false);
        }
        if (n3dsConsole != null) n3dsConsole.n3dsInput().setTouch(0, 0, false);
    }

    @Override public void mouseMoved(MouseEvent event) { update(event, false); }
    @Override public void mousePressed(MouseEvent event) { update(event, SwingUtilities.isLeftMouseButton(event)); }
    @Override public void mouseDragged(MouseEvent event) { update(event, SwingUtilities.isLeftMouseButton(event)); }
    @Override public void mouseReleased(MouseEvent event) { release(); }
    @Override public void mouseExited(MouseEvent event) { release(); display.setCursor(null); }

    private void update(MouseEvent event, boolean down) {
        if (n3dsConsole != null) {
            Point pixel = display.videoPoint(event.getPoint());
            boolean touch = pixel != null && pixel.x >= 40 && pixel.x < 360 && pixel.y >= 240 && pixel.y < 480;
            display.setCursor(touch ? Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR) : null);
            if (touch && down) n3dsConsole.n3dsInput().setTouch(pixel.x - 40, pixel.y - 240, true);
            else release();
            return;
        }
        if (linkedDs != null) {
            Point pixel = display.videoPoint(event.getPoint());
            LinkedTouch touch = linkedTouchPoint(pixel, swapped);
            display.setCursor(touch != null ? Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR) : null);
            if (touch != null && down) {
                if (touch.peer() == 0) {
                    linkedDs.setTouchFirst(touch.x(), touch.y(), true);
                    linkedDs.setTouchSecond(0, 0, false);
                } else {
                    linkedDs.setTouchFirst(0, 0, false);
                    linkedDs.setTouchSecond(touch.x(), touch.y(), true);
                }
            } else {
                release();
            }
            return;
        }
        if (console == null) return;
        Point pixel = display.videoPoint(event.getPoint());
        Point touchPos = touchPoint(pixel, layout, swapped);
        display.setCursor(touchPos != null ? Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR) : null);
        if (touchPos != null && down) console.setTouch(touchPos.x, touchPos.y, true);
        else release();
    }

    static LinkedTouch linkedTouchPoint(Point pixel, boolean swapped) {
        if (pixel == null || pixel.x < 0 || pixel.x >= LinkedNdsConsole.WIDTH
                || pixel.y < 0 || pixel.y >= LinkedNdsConsole.HEIGHT) {
            return null;
        }
        int peer = pixel.x / LinkedNdsConsole.SINGLE_WIDTH;
        int screen = pixel.y / 192;
        if (screen != (swapped ? 0 : 1)) {
            return null;
        }
        return new LinkedTouch(peer, pixel.x % LinkedNdsConsole.SINGLE_WIDTH, pixel.y % 192);
    }

    static Point touchPoint(Point pixel, NdsConsole.Layout layout, boolean swapped) {
        if (pixel == null || !isTouchScreen(pixel, layout, swapped)) return null;
        return new Point(pixel.x % 256, pixel.y % 192);
    }

    static boolean isTouchScreen(Point pixel, NdsConsole.Layout layout, boolean swapped) {
        int screen = switch (layout) {
            case VERTICAL -> pixel.y / 192;
            case HORIZONTAL -> pixel.x / 256;
            case SINGLE -> 0;
        };
        return screen == (swapped ? 0 : 1);
    }
}
