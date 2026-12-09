package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.Video;

import javax.imageio.ImageIO;
import javax.swing.JButton;
import javax.swing.JPanel;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.IOException;

final class DisplayPanel extends JPanel {
    private static final int SIDE = 20;
    private static final int TOP = 17;
    private static final int BOTTOM = 28;
    private static final int WELCOME_WIDTH = 520;
    private static final int WELCOME_HEIGHT = 366;
    private static final Color RECESS = new Color(0x14121B);
    private static final Color START_SCREEN = new Color(0x191624);
    private static final Color SCANLINE = new Color(0, 0, 0, 55);
    private static final Bezel GBA = new Bezel(new Color(0x50436E), new Color(0x736493), new Color(0xC5A7FF));
    private static final Bezel GBC = new Bezel(new Color(0x344D4B), new Color(0x5D7771), new Color(0xB5E2AF));
    private static final Bezel NES = new Bezel(new Color(0x494951), new Color(0x73737D), new Color(0xF28C88));
    private static final Bezel WELCOME = new Bezel(RetroTheme.SHELL, new Color(0x655B78), RetroTheme.ACCENT);

    private final BufferedImage logo = loadLogo();
    private final JButton openButton = new JButton("Abrir ROM");
    private BufferedImage image;
    private Bezel bezel = WELCOME;
    private int scale = 2;
    private boolean scanlines;
    private boolean smoothFilter;

    DisplayPanel(Runnable openRom) {
        super(new GridBagLayout());
        setOpaque(false);
        getAccessibleContext().setAccessibleName("TouEmu · GBA · GBC · NES");
        RetroTheme.button(openButton);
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

    void setScanlines(boolean scanlines) {
        this.scanlines = scanlines;
        repaint();
    }

    void setSmoothFilter(boolean smoothFilter) {
        this.smoothFilter = smoothFilter;
        repaint();
    }

    void showVideo(ConsoleType type, Video video) {
        bezel = switch (type) {
            case GBA -> GBA;
            case GBC -> GBC;
            case NES -> NES;
        };
        if (image == null || image.getWidth() != video.width() || image.getHeight() != video.height()) {
            image = new BufferedImage(video.width(), video.height(), BufferedImage.TYPE_INT_ARGB);
            revalidate();
        }
        if (openButton.isVisible()) {
            openButton.setVisible(false);
            getAccessibleContext().setAccessibleName("Tela do jogo");
        }
        video.copyArgbTo(((DataBufferInt) image.getRaster().getDataBuffer()).getData());
        repaint();
    }

    @Override
    public Dimension getPreferredSize() {
        if (image == null) {
            return new Dimension(WELCOME_WIDTH, WELCOME_HEIGHT);
        }
        return new Dimension(image.getWidth() * scale + SIDE * 2, image.getHeight() * scale + TOP + BOTTOM);
    }

    @Override
    protected void paintComponent(Graphics graphics) {
        super.paintComponent(graphics);
        Graphics2D surface = (Graphics2D) graphics.create();
        try {
            Dimension frame = getPreferredSize();
            int x = (getWidth() - frame.width) / 2;
            int y = (getHeight() - frame.height) / 2;
            paintBezel(surface, x, y, frame.width, frame.height);
            if (image == null) {
                paintWelcome(surface, x, y, frame.width, frame.height);
            } else {
                paintVideo(surface, x + SIDE, y + TOP);
            }
        } finally {
            surface.dispose();
        }
    }

    private void paintBezel(Graphics2D surface, int x, int y, int width, int height) {
        surface.setColor(bezel.face());
        surface.fillRect(x + 2, y, width - 4, height);
        surface.fillRect(x, y + 2, width, height - 4);
        surface.setColor(bezel.highlight());
        surface.fillRect(x + 2, y, width - 4, 2);
        surface.fillRect(x, y + 2, 2, height - 4);
        surface.setColor(RetroTheme.EDGE);
        surface.fillRect(x + 2, y + height - 2, width - 4, 2);
        surface.fillRect(x + width - 2, y + 2, 2, height - 4);

        surface.setColor(RECESS);
        surface.fillRect(x + SIDE - 4, y + TOP - 4, width - 2 * SIDE + 8, height - TOP - BOTTOM + 8);

        int bottom = y + height - 14;
        surface.setColor(bezel.accent());
        surface.fillRect(x + SIDE, bottom, 6, 4);
        surface.fillRect(x + SIDE + 10, bottom + 1, 20, 2);
        surface.setColor(RECESS);
        for (int slot = 0; slot < 4; slot++) {
            surface.fillRect(x + width - SIDE - 4 - slot * 7, bottom - 1, 4, 6);
        }
    }

    private void paintWelcome(Graphics2D surface, int x, int y, int width, int height) {
        surface.setColor(START_SCREEN);
        surface.fillRect(x + SIDE, y + TOP, width - 2 * SIDE, height - TOP - BOTTOM);
        int centerX = x + width / 2;
        int centerY = y + height / 2;
        surface.setColor(RetroTheme.INK);
        if (logo == null) {
            surface.setFont(RetroTheme.font(42));
            drawCentered(surface, "TouEmu", centerX, centerY - 29);
        } else {
            surface.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            int logoWidth = logo.getWidth() * 3;
            int logoHeight = logo.getHeight() * 3;
            surface.drawImage(logo, centerX - logoWidth / 2, centerY - 18 - logoHeight,
                    logoWidth, logoHeight, null);
        }
        surface.setFont(RetroTheme.font(21));
        surface.setColor(RetroTheme.MUTED);
        drawCentered(surface, "GBA  ·  GBC  ·  NES", centerX, centerY + 14);
    }

    private void paintVideo(Graphics2D surface, int x, int y) {
        int width = image.getWidth() * scale;
        int height = image.getHeight() * scale;
        surface.setColor(Color.BLACK);
        surface.fillRect(x, y, width, height);
        surface.setRenderingHint(RenderingHints.KEY_INTERPOLATION, smoothFilter
                ? RenderingHints.VALUE_INTERPOLATION_BILINEAR
                : RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        surface.drawImage(image, x, y, width, height, null);
        if (scanlines) {
            surface.setColor(SCANLINE);
            int spacing = Math.max(2, scale);
            for (int row = spacing - 1; row < height; row += spacing) {
                surface.fillRect(x, y + row, width, 1);
            }
        }
    }

    private static void drawCentered(Graphics2D surface, String text, int x, int baseline) {
        surface.drawString(text, x - surface.getFontMetrics().stringWidth(text) / 2, baseline);
    }

    private static BufferedImage loadLogo() {
        try (var stream = DisplayPanel.class.getResourceAsStream("art/touemu-logo.png")) {
            return stream == null ? null : ImageIO.read(stream);
        } catch (IOException e) {
            return null;
        }
    }

    private record Bezel(Color face, Color highlight, Color accent) { }
}
