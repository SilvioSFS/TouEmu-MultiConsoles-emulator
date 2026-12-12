package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.Video;

import javax.swing.JButton;
import javax.swing.JPanel;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Point;
import java.awt.RadialGradientPaint;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;

import static org.example.touemu.ui.RetroTheme.Role.*;

final class DisplayPanel extends JPanel {
    enum Filter { PIXEL, SMOOTH, SCANLINES, LCD, CRT }
    enum Aspect { NATIVE, FOUR_THREE, STRETCH }
    enum Palette {
        ORIGINAL(), GREEN(0x18260E, 0x536830, 0x8DAD43, 0xD0E878),
        GRAY(0x101010, 0x575757, 0xA7A7A7, 0xF5F5F5),
        AMBER(0x271509, 0x694127, 0xB97738, 0xFFD47D);

        private final int[] colors;

        Palette(int... colors) {
            this.colors = colors;
        }

        int color(int argb) {
            int luminance = (((argb >>> 16) & 255) * 54 + ((argb >>> 8) & 255) * 183 + (argb & 255) * 19) >>> 8;
            return 0xFF000000 | colors[luminance >>> 6];
        }
    }
    private static final int SIDE = 20;
    private static final int TOP = 17;
    private static final int BOTTOM = 28;
    private static final int WELCOME_WIDTH = 520;
    private static final int WELCOME_HEIGHT = 366;
    private static final Color SCANLINE = new Color(0, 0, 0, 55);

    private final JButton openButton = new JButton("Abrir ROM");
    private RetroTheme theme = RetroTheme.DEFAULT;
    private BufferedImage image;
    private BufferedImage paletteImage;
    private ConsoleType consoleType;
    private int scale = 2;
    private boolean integerScale = true;
    private boolean fullscreen;
    private Filter filter = Filter.PIXEL;
    private Aspect aspect = Aspect.NATIVE;
    private Palette palette = Palette.ORIGINAL;

    DisplayPanel(Runnable openRom) {
        super(new GridBagLayout());
        setOpaque(false);
        getAccessibleContext().setAccessibleName("TouEmu · GBA · GBC · NES");
        theme.button(openButton);
        openButton.addActionListener(event -> openRom.run());

        GridBagConstraints buttonPosition = new GridBagConstraints();
        buttonPosition.insets = new Insets(132, 0, 0, 0);
        add(openButton, buttonPosition);
    }

    int scale() {
        return scale;
    }

    void setScale(int scale) {
        this.scale = scale;
        revalidate();
        repaint();
    }

    void setFilter(Filter filter) {
        this.filter = filter;
        repaint();
    }

    void setAspect(Aspect aspect) {
        this.aspect = aspect;
        revalidate();
        repaint();
    }

    void setIntegerScale(boolean integerScale) {
        this.integerScale = integerScale;
        repaint();
    }

    void setFullscreen(boolean fullscreen) {
        this.fullscreen = fullscreen;
        revalidate();
        repaint();
    }

    void setPalette(Palette palette) {
        this.palette = palette;
        updatePalette();
        repaint();
    }

    void setTheme(RetroTheme theme) {
        this.theme = theme;
        theme.button(openButton);
        repaint();
    }

    void showVideo(ConsoleType type, Video video) {
        consoleType = type;
        if (image == null || image.getWidth() != video.width() || image.getHeight() != video.height()) {
            image = new BufferedImage(video.width(), video.height(), BufferedImage.TYPE_INT_ARGB);
            revalidate();
        }
        if (openButton.isVisible()) {
            openButton.setVisible(false);
            getAccessibleContext().setAccessibleName("Tela do jogo");
        }
        video.copyArgbTo(((DataBufferInt) image.getRaster().getDataBuffer()).getData());
        updatePalette();
        repaint();
    }

    Point videoPoint(Point point) {
        if (image == null) return null;
        Dimension frame = fittedFrame();
        int width = frame.width - SIDE * 2;
        int height = frame.height - TOP - BOTTOM;
        int x = point.x - ((getWidth() - frame.width) / 2 + SIDE);
        int y = point.y - ((getHeight() - frame.height) / 2 + TOP);
        if (x < 0 || x >= width || y < 0 || y >= height) return null;
        return new Point(x * image.getWidth() / width, y * image.getHeight() / height);
    }

    private void updatePalette() {
        if (image == null || consoleType != ConsoleType.GBC || palette == Palette.ORIGINAL) {
            paletteImage = null;
            return;
        }
        if (paletteImage == null || paletteImage.getWidth() != image.getWidth()
                || paletteImage.getHeight() != image.getHeight()) {
            paletteImage = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_ARGB);
        }
        int[] nativePixels = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
        int[] previewPixels = ((DataBufferInt) paletteImage.getRaster().getDataBuffer()).getData();
        for (int i = 0; i < nativePixels.length; i++) {
            previewPixels[i] = palette.color(nativePixels[i]);
        }
    }

    BufferedImage copyFrame() {
        var copy = new BufferedImage(image.getWidth(), image.getHeight(), image.getType());
        copy.setData(image.getRaster());
        return copy;
    }

    @Override
    public Dimension getPreferredSize() {
        if (image == null) {
            return new Dimension(WELCOME_WIDTH, WELCOME_HEIGHT);
        }
        double baseWidth = aspect == Aspect.FOUR_THREE ? image.getHeight() * 4.0 / 3 : image.getWidth();
        return new Dimension((int) Math.round(baseWidth * scale) + SIDE * 2, image.getHeight() * scale + TOP + BOTTOM);
    }

    private Dimension fittedFrame() {
        Dimension frame = getPreferredSize();
        if (image == null || (!fullscreen && integerScale)) {
            return frame;
        }
        int availableWidth = Math.max(1, getWidth() - SIDE * 2);
        int availableHeight = Math.max(1, getHeight() - TOP - BOTTOM);
        if (aspect == Aspect.STRETCH && !integerScale) {
            return new Dimension(availableWidth + SIDE * 2, availableHeight + TOP + BOTTOM);
        }
        double baseWidth = aspect == Aspect.FOUR_THREE ? image.getHeight() * 4.0 / 3 : image.getWidth();
        double factor = Math.min(availableWidth / baseWidth, (double) availableHeight / image.getHeight());
        if (integerScale && factor >= 1) {
            factor = Math.floor(factor);
        }
        return new Dimension(Math.max(1, (int) Math.round(baseWidth * factor)) + SIDE * 2,
                Math.max(1, (int) Math.round(image.getHeight() * factor)) + TOP + BOTTOM);
    }

    @Override
    protected void paintComponent(Graphics graphics) {
        super.paintComponent(graphics);
        Graphics2D surface = (Graphics2D) graphics.create();
        try {
            Dimension frame = fittedFrame();
            int x = (getWidth() - frame.width) / 2;
            int y = (getHeight() - frame.height) / 2;
            paintBezel(surface, x, y, frame.width, frame.height);
            if (image == null) {
                paintWelcome(surface, x, y, frame.width, frame.height);
            } else {
                paintVideo(surface, x + SIDE, y + TOP, frame.width - SIDE * 2, frame.height - TOP - BOTTOM);
            }
        } finally {
            surface.dispose();
        }
    }

    private void paintBezel(Graphics2D surface, int x, int y, int width, int height) {
        surface.setColor(theme.color(FRAME));
        surface.fillRect(x + 2, y, width - 4, height);
        surface.fillRect(x, y + 2, width, height - 4);
        surface.setColor(theme.color(FRAME_LIGHT));
        surface.fillRect(x + 2, y, width - 4, 2);
        surface.fillRect(x, y + 2, 2, height - 4);
        surface.setColor(theme.color(EDGE));
        surface.fillRect(x + 2, y + height - 2, width - 4, 2);
        surface.fillRect(x + width - 2, y + 2, 2, height - 4);

        surface.setColor(theme.color(RECESS));
        surface.fillRect(x + SIDE - 4, y + TOP - 4, width - 2 * SIDE + 8, height - TOP - BOTTOM + 8);

        int bottom = y + height - 14;
        surface.setColor(theme.color(FRAME_ACCENT));
        surface.fillRect(x + SIDE, bottom, 6, 4);
        surface.fillRect(x + SIDE + 10, bottom + 1, 20, 2);
        surface.setColor(theme.color(RECESS));
        for (int slot = 0; slot < 4; slot++) {
            surface.fillRect(x + width - SIDE - 4 - slot * 7, bottom - 1, 4, 6);
        }
    }

    private void paintWelcome(Graphics2D surface, int x, int y, int width, int height) {
        surface.setColor(theme.color(WELCOME));
        surface.fillRect(x + SIDE, y + TOP, width - 2 * SIDE, height - TOP - BOTTOM);
        int centerX = x + width / 2;
        int centerY = y + height / 2;
        surface.setColor(theme.text(INK, WELCOME));
        BufferedImage logo = theme.logo();
        if (logo == null) {
            surface.setFont(theme.font(42));
            drawCentered(surface, "TouEmu", centerX, centerY - 29);
        } else {
            surface.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            double scale = Math.min(3, Math.min((width - 2 * SIDE - 24.0) / logo.getWidth(), 110.0 / logo.getHeight()));
            int logoWidth = Math.max(1, (int) (logo.getWidth() * scale));
            int logoHeight = Math.max(1, (int) (logo.getHeight() * scale));
            surface.drawImage(logo, centerX - logoWidth / 2, centerY - 18 - logoHeight,
                    logoWidth, logoHeight, null);
        }
        surface.setFont(theme.font(21));
        surface.setColor(theme.text(MUTED, WELCOME));
        drawCentered(surface, "GBA  ·  GBC  ·  NES", centerX, centerY + 14);
    }

    private void paintVideo(Graphics2D surface, int x, int y, int width, int height) {
        surface.setColor(Color.BLACK);
        surface.fillRect(x, y, width, height);
        surface.setRenderingHint(RenderingHints.KEY_INTERPOLATION, filter == Filter.SMOOTH || filter == Filter.CRT
                ? RenderingHints.VALUE_INTERPOLATION_BILINEAR
                : RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        surface.drawImage(paletteImage != null ? paletteImage : image, x, y, width, height, null);
        if ((filter == Filter.SCANLINES || filter == Filter.LCD || filter == Filter.CRT) && height >= 2 * image.getHeight()) {
            surface.setColor(SCANLINE);
            for (int row = 1; row <= image.getHeight(); row++) {
                surface.fillRect(x, y + row * height / image.getHeight() - 1, width, 1);
            }
        }
        if (filter == Filter.LCD && width >= 2 * image.getWidth()) {
            surface.setColor(SCANLINE);
            for (int column = 1; column <= image.getWidth(); column++) {
                surface.fillRect(x + column * width / image.getWidth() - 1, y, 1, height);
            }
        }
        if (filter == Filter.CRT) {
            surface.setPaint(new RadialGradientPaint(x + width / 2f, y + height / 2f, Math.max(width, height) * 0.64f,
                    new float[] {0.45f, 1f}, new Color[] {new Color(0, 0, 0, 0), new Color(0, 0, 0, 135)}));
            surface.fillRect(x, y, width, height);
        }
    }

    private static void drawCentered(Graphics2D surface, String text, int x, int baseline) {
        surface.drawString(text, x - surface.getFontMetrics().stringWidth(text) / 2, baseline);
    }

}
