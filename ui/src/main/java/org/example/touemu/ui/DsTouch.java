package org.example.touemu.ui;

import org.example.touemu.nds.NdsConsole;

import java.awt.Cursor;
import java.awt.Point;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import javax.swing.SwingUtilities;

/** Uses the same scaled rectangles as DisplayPanel, excluding the hinge and bezel. */
final class DsTouch extends MouseAdapter {
    private final DisplayPanel display;
    private NdsConsole console;
    private NdsConsole.Layout layout;
    private boolean swapped;

    DsTouch(DisplayPanel display) {
        this.display = display;
        display.addMouseListener(this);
        display.addMouseMotionListener(this);
    }

    void attach(NdsConsole ds, NdsConsole.Layout layout, boolean swapped) {
        release();
        console = ds;
        this.layout = layout;
        this.swapped = swapped;
        if (ds != null) ds.setLayout(layout, swapped);
        display.setCursor(null);
    }

    void release() {
        if (console != null) console.setTouch(0, 0, false);
    }

    @Override public void mouseMoved(MouseEvent event) { update(event, false); }
    @Override public void mousePressed(MouseEvent event) { update(event, SwingUtilities.isLeftMouseButton(event)); }
    @Override public void mouseDragged(MouseEvent event) { update(event, SwingUtilities.isLeftMouseButton(event)); }
    @Override public void mouseReleased(MouseEvent event) { release(); }
    @Override public void mouseExited(MouseEvent event) { release(); display.setCursor(null); }

    private void update(MouseEvent event, boolean down) {
        if (console == null) return;
        Point pixel = display.videoPoint(event.getPoint());
        boolean touch = pixel != null && isTouchScreen(pixel, layout, swapped);
        display.setCursor(touch ? Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR) : null);
        if (touch && down) console.setTouch(pixel.x % 256, pixel.y % 192, true);
        else release();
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
