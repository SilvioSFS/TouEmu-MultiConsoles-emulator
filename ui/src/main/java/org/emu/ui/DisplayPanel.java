// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.AppInfo;
import org.emu.core.ConsoleType;
import org.emu.core.GraphicsQuality;
import org.emu.core.PixelScaler;
import org.emu.core.Video;
import org.emu.core.VisualGeneration;

import javax.swing.JButton;
import javax.swing.JPanel;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.GradientPaint;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Point;
import java.awt.Polygon;
import java.awt.RadialGradientPaint;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;

import static org.emu.ui.RetroTheme.Role.*;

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
    private static final int DS_SIDE = 40;
    private static final int HINGE = 24;
    private static final int TOP = 17;
    private static final int BOTTOM = 28;
    private static final int WELCOME_WIDTH = 520;
    private static final int WELCOME_HEIGHT = 366;
    private static final Color SCANLINE = new Color(0, 0, 0, 55);
    private static final float[] CRT_FRACTIONS = {0.45f, 1f};
    private static final Color[] CRT_COLORS = {new Color(0, 0, 0, 0), new Color(0, 0, 0, 135)};

    private final JButton openButton = new JButton("Abrir ROM");
    private RetroTheme theme = RetroTheme.DEFAULT;
    private boolean reduceMotion;
    private BufferedImage image;
    private BufferedImage paletteImage;
    private BufferedImage enhancedImage;
    private GraphicsQuality.Settings quality;
    private RadialGradientPaint crtPaint;
    private int crtX, crtY, crtW, crtH;
    private ConsoleType consoleType;
    private int scale = 2;
    private boolean integerScale = true;
    private boolean fullscreen;
    private boolean n64Widescreen;
    private Filter filter = Filter.PIXEL;
    private boolean disableHeavyFilters;
    private Aspect aspect = Aspect.NATIVE;
    private Palette palette = Palette.ORIGINAL;

    DisplayPanel(Runnable openRom) {
        super(new GridBagLayout());
        setOpaque(false);
        getAccessibleContext().setAccessibleName(AppInfo.SLOGAN + " · GBA · GBC · NES · DS · N64 · GC · 3DS");
        theme.button(openButton);
        openButton.addActionListener(event -> openRom.run());

        GridBagConstraints buttonPosition = new GridBagConstraints();
        buttonPosition.insets = new Insets(152, 0, 0, 0);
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

    void setDisableHeavyFilters(boolean disabled) {
        if (this.disableHeavyFilters != disabled) {
            this.disableHeavyFilters = disabled;
            updateEnhancedImage();
            repaint();
        }
    }

    void setQuality(GraphicsQuality.Settings quality) {
        this.quality = quality;
        updateEnhancedImage();
        revalidate();
        repaint();
    }

    GraphicsQuality.Settings quality() {
        return quality;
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
        updateEnhancedImage();
        repaint();
    }

    void setTheme(RetroTheme theme) {
        this.theme = theme;
        theme.button(openButton);
        repaint();
    }

    void setReduceMotion(boolean reduceMotion) {
        this.reduceMotion = reduceMotion;
        repaint();
    }

    void showVideo(ConsoleType type, Video video) {
        prepareImage(type, video.width(), video.height());
        video.copyArgbTo(((DataBufferInt) image.getRaster().getDataBuffer()).getData());
        updatePalette();
        updateEnhancedImage();
        repaint();
    }

    void showPixels(ConsoleType type, int width, int height, int[] pixels) {
        prepareImage(type, width, height);
        int[] target = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
        System.arraycopy(pixels, 0, target, 0, Math.min(pixels.length, target.length));
        updatePalette();
        updateEnhancedImage();
        repaint();
    }

    private void prepareImage(ConsoleType type, int width, int height) {
        consoleType = type;
        if (image == null || image.getWidth() != width || image.getHeight() != height) {
            image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            revalidate();
        }
        if (openButton.isVisible()) {
            openButton.setVisible(false);
            getAccessibleContext().setAccessibleName("Tela do jogo");
        }
    }

    Point videoPoint(Point point) {
        if (image == null) return null;
        Dimension frame = fittedFrame();
        for (int i = 0; i < columns() * rows(); i++) {
            Rectangle screen = screenBounds(frame, i);
            if (screen.contains(point)) {
                int width = image.getWidth() / columns();
                int height = image.getHeight() / rows();
                return new Point(i % columns() * width + (point.x - screen.x) * width / screen.width,
                        i / columns() * height + (point.y - screen.y) * height / screen.height);
            }
        }
        return null;
    }

    private int columns() {
        return consoleType == ConsoleType.NDS && image.getWidth() == 512 ? 2 : 1;
    }

    private int rows() {
        return consoleType == ConsoleType.NDS && image.getHeight() == 384 ? 2 : 1;
    }

    private int side() {
        return consoleType == ConsoleType.NDS ? DS_SIDE : SIDE;
    }

    private int horizontalTrim() {
        return 2 * side() + (columns() - 1) * HINGE;
    }

    private int verticalTrim() {
        return TOP + BOTTOM + (rows() - 1) * HINGE;
    }

    // The hinge belongs only to the bezel. Rendering and touch share the same screen rectangles.
    private Rectangle screenBounds(Dimension frame, int index) {
        int width = Math.max(1, (frame.width - horizontalTrim()) / columns());
        int height = Math.max(1, (frame.height - verticalTrim()) / rows());
        return new Rectangle((getWidth() - frame.width) / 2 + side() + index % columns() * (width + HINGE),
                (getHeight() - frame.height) / 2 + TOP + index / columns() * (height + HINGE), width, height);
    }

    void setN64Widescreen(boolean enabled) {
        n64Widescreen = enabled;
        revalidate();
        repaint();
    }

    private double baseWidth() {
        if (consoleType == ConsoleType.N64 && n64Widescreen) return image.getHeight() * 16.0 / 9;
        // Each DS screen already has a 4:3 aspect ratio.
        return aspect == Aspect.FOUR_THREE && consoleType != ConsoleType.NDS
                ? image.getHeight() * 4.0 / 3 : image.getWidth();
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

    private void updateEnhancedImage() {
        if (image == null || disableHeavyFilters || quality == null || !quality.hasEnhancements()) {
            enhancedImage = null;
            return;
        }
        GraphicsQuality.Upscaler2D up = quality.upscaler2d();
        boolean aa = quality.antiAliasing3d();
        if (up == GraphicsQuality.Upscaler2D.NONE && !aa) {
            enhancedImage = null;
            return;
        }
        BufferedImage source = paletteImage != null ? paletteImage : image;
        int w = source.getWidth();
        int h = source.getHeight();
        int[] src = ((DataBufferInt) source.getRaster().getDataBuffer()).getData();
        int outW = up == GraphicsQuality.Upscaler2D.NONE ? w : w * 2;
        int outH = up == GraphicsQuality.Upscaler2D.NONE ? h : h * 2;
        if (enhancedImage == null || enhancedImage.getWidth() != outW || enhancedImage.getHeight() != outH) {
            enhancedImage = new BufferedImage(outW, outH, BufferedImage.TYPE_INT_ARGB);
        }
        int[] dst = ((DataBufferInt) enhancedImage.getRaster().getDataBuffer()).getData();
        if (up == GraphicsQuality.Upscaler2D.SCALE2X) {
            PixelScaler.scale2x(src, w, h, dst);
        } else if (up == GraphicsQuality.Upscaler2D.EDGE_SMOOTH) {
            PixelScaler.edgeSmooth2x(src, w, h, dst);
        } else {
            PixelScaler.antiAlias(src, w, h, dst);
        }
    }

    BufferedImage processedFrameForTest() {
        return enhancedImage != null ? enhancedImage : (paletteImage != null ? paletteImage : image);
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
        return new Dimension((int) Math.round(baseWidth() * scale) + horizontalTrim(),
                image.getHeight() * scale + verticalTrim());
    }

    private boolean effectiveIntegerScale() {
        return quality != null && quality.hasEnhancements() ? quality.integerScale() : integerScale;
    }

    private Dimension fittedFrame() {
        Dimension frame = getPreferredSize();
        if (image == null || getWidth() <= 0 || getHeight() <= 0) {
            return frame;
        }
        boolean useInteger = effectiveIntegerScale();
        boolean pixel2d = consoleType == ConsoleType.NES || consoleType == ConsoleType.GBC || consoleType == ConsoleType.GBA;
        int availableWidth = Math.max(1, getWidth() - horizontalTrim());
        int availableHeight = Math.max(1, getHeight() - verticalTrim());
        if (aspect == Aspect.STRETCH && !(useInteger && pixel2d) && !(consoleType == ConsoleType.N64 && n64Widescreen)) {
            return new Dimension(availableWidth + horizontalTrim(), availableHeight + verticalTrim());
        }
        double baseWidth = baseWidth();
        double factor = Math.min(availableWidth / baseWidth, (double) availableHeight / image.getHeight());
        if (useInteger && pixel2d && factor >= 1.0) {
            factor = Math.floor(factor);
        }
        return new Dimension(Math.max(1, (int) Math.round(baseWidth * factor)) + horizontalTrim(),
                Math.max(1, (int) Math.round(image.getHeight() * factor)) + verticalTrim());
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
                int count = columns() * rows();
                if (consoleType == ConsoleType.NDS) {
                    if (count == 4) {
                        paintDualHandheld(surface,
                                screenBounds(frame, 0), screenBounds(frame, 2),
                                screenBounds(frame, 1), screenBounds(frame, 3));
                    } else {
                        Rectangle first = screenBounds(frame, 0);
                        paintHandheld(surface, first, count == 2 ? screenBounds(frame, 1) : first);
                    }
                }
                for (int i = 0; i < count; i++) {
                    Rectangle screen = screenBounds(frame, i);
                    BufferedImage base = enhancedImage != null ? enhancedImage : (paletteImage != null ? paletteImage : image);
                    BufferedImage source = base;
                    if (count > 1) {
                        int w = base.getWidth() / columns(), h = base.getHeight() / rows();
                        source = base.getSubimage(i % columns() * w, i / columns() * h, w, h);
                    }
                    int nativeW = image.getWidth() / columns();
                    int nativeH = image.getHeight() / rows();
                    paintVideo(surface, source, nativeW, nativeH, screen.x, screen.y, screen.width, screen.height);
                }
            }
        } finally {
            surface.dispose();
        }
    }

    private void paintBezel(Graphics2D surface, int x, int y, int width, int height) {
        VisualGeneration.Style style = theme.visual();
        boolean evolve = theme.evolutionEnabled();
        Color frameColor = theme.color(FRAME);
        Color lightColor = theme.color(FRAME_LIGHT);
        Color edgeColor = theme.color(EDGE);

        if (!evolve || (style.pixelation() >= 0.9f && style.depth() < 0.05f && style.bevel() < 0.05f && style.shadow() < 0.05f)) {
            // Generation 1 (NES / flat retro): crisp hard pixel borders, no gradients or shadows.
            surface.setColor(frameColor);
            surface.fillRect(x, y, width, height);
            surface.setColor(edgeColor);
            surface.drawRect(x, y, width - 1, height - 1);
            surface.drawRect(x + 1, y + 1, width - 3, height - 3);
        } else {
            int radius = style.cornerRadius(16);
            boolean smooth = radius >= 4;
            if (smooth) {
                surface.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            }
            // Drop shadow layers for depth/shadow (GBC/GBA -> 3DS).
            if (style.shadow() > 0.08f) {
                int layers = style.depth() >= 0.75f ? 4 : style.shadow() >= 0.45f ? 3 : 2;
                int maxAlpha = Math.min(80, Math.round(style.shadow() * 72));
                for (int i = layers; i >= 1; i--) {
                    int alpha = maxAlpha / (i + 1);
                    surface.setColor(new Color(0, 0, 0, alpha));
                    int off = i * 2;
                    if (smooth) {
                        surface.fillRoundRect(x + off, y + off, width, height, radius + i, radius + i);
                    } else {
                        surface.fillRect(x + off, y + off, width, height);
                    }
                }
            }
            // 3DS real depth: soft frosted blur halo + parallax back plate (respects Reduce Motion).
            if (style.depth() >= 0.90f) {
                int shift = reduceMotion ? 2 : 5;
                int blurRings = reduceMotion ? 2 : 4;
                for (int ring = blurRings; ring >= 1; ring--) {
                    int spread = shift + ring * 3;
                    int alpha = Math.max(6, 26 - ring * 5);
                    surface.setColor(new Color(lightColor.getRed(), lightColor.getGreen(), lightColor.getBlue(), alpha));
                    surface.fillRoundRect(x - spread, y - spread, width + spread * 2, height + spread * 2,
                            radius + spread, radius + spread);
                }
                surface.setColor(new Color(lightColor.getRed(), lightColor.getGreen(), lightColor.getBlue(), 42));
                surface.fillRoundRect(x - shift, y - shift, width + shift * 2, height + shift * 2, radius + 6, radius + 6);
            }
            // Main bezel surface: flat pixel / low-poly faceted / rounded volumetric / glass layers.
            if (style.gloss() >= 0.50f || style.depth() >= 0.65f) {
                Color topTone = RetroTheme.blendColor(frameColor, lightColor, 0.25f * style.gloss());
                Color botTone = RetroTheme.blendColor(frameColor, edgeColor, 0.28f * style.depth());
                surface.setPaint(new GradientPaint(x, y, topTone, x, y + height, botTone));
                if (smooth) {
                    surface.fillRoundRect(x, y, width, height, radius, radius);
                } else {
                    surface.fillRect(x + 2, y, width - 4, height);
                    surface.fillRect(x, y + 2, width, height - 4);
                }
                // Glass / specular highlight band across upper section (GameCube / DS / 3DS).
                int glossAlpha = Math.min(82, Math.round(style.gloss() * 80));
                if (glossAlpha > 8) {
                    surface.setPaint(new GradientPaint(x, y, new Color(255, 255, 255, glossAlpha),
                            x, y + Math.max(12, height / 3), new Color(255, 255, 255, 0)));
                    if (smooth) {
                        surface.fillRoundRect(x + 2, y + 2, width - 4, Math.max(10, height / 3), Math.max(2, radius - 2), Math.max(2, radius - 2));
                    } else {
                        surface.fillRect(x + 2, y + 2, width - 4, Math.max(10, height / 3));
                    }
                }
                // Layered glass rim for DS / 3DS.
                if (style.depth() >= 0.78f) {
                    surface.setColor(new Color(255, 255, 255, 70));
                    surface.drawRoundRect(x + 1, y + 1, width - 3, height - 3, radius, radius);
                    surface.setColor(new Color(edgeColor.getRed(), edgeColor.getGreen(), edgeColor.getBlue(), 180));
                    surface.drawRoundRect(x, y, width - 1, height - 1, radius, radius);
                } else {
                    surface.setColor(edgeColor);
                    surface.drawRoundRect(x, y, width - 1, height - 1, radius, radius);
                }
            } else if (style.bevel() >= 0.65f) {
                // Generation 3 (N64): low-poly flat-shaded beveled facets.
                surface.setColor(frameColor);
                surface.fillRect(x, y, width, height);
                int b = 5;
                surface.setColor(lightColor);
                surface.fillPolygon(new Polygon(
                        new int[]{x, x + width, x + width - b, x + b},
                        new int[]{y, y, y + b, y + b}, 4));
                surface.fillPolygon(new Polygon(
                        new int[]{x, x + b, x + b, x},
                        new int[]{y, y + b, y + height - b, y + height}, 4));
                surface.setColor(edgeColor);
                surface.fillPolygon(new Polygon(
                        new int[]{x, x + b, x + width - b, x + width},
                        new int[]{y + height, y + height - b, y + height - b, y + height}, 4));
                surface.fillPolygon(new Polygon(
                        new int[]{x + width, x + width - b, x + width - b, x + width},
                        new int[]{y, y + b, y + height - b, y + height}, 4));
            } else {
                // Generation 2 (GBC/GBA): pixel frame with soft bevel highlight.
                surface.setColor(frameColor);
                surface.fillRect(x + 2, y, width - 4, height);
                surface.fillRect(x, y + 2, width, height - 4);
                surface.setColor(lightColor);
                surface.fillRect(x + 2, y, width - 4, 2);
                surface.fillRect(x, y + 2, 2, height - 4);
                surface.setColor(edgeColor);
                surface.fillRect(x + 2, y + height - 2, width - 4, 2);
                surface.fillRect(x + width - 2, y + 2, 2, height - 4);
            }
        }

        if (consoleType == ConsoleType.NDS) return;
        surface.setColor(theme.color(RECESS));
        surface.fillRect(x + SIDE - 4, y + TOP - 4, width - 2 * SIDE + 8, height - TOP - BOTTOM + 8);

        int bottom = y + height - 14;
        if (consoleType == ConsoleType.N64) {
            paintConsolePorts(surface, x, y, width, bottom);
            return;
        }
        surface.setColor(theme.color(FRAME_ACCENT));
        surface.fillRect(x + SIDE, bottom, 6, 4);
        surface.fillRect(x + SIDE + 10, bottom + 1, 20, 2);
        surface.setColor(theme.color(RECESS));
        for (int slot = 0; slot < 4; slot++) {
            surface.fillRect(x + width - SIDE - 4 - slot * 7, bottom - 1, 4, 6);
        }
    }

    private void paintDualHandheld(Graphics2D g, Rectangle top1, Rectangle bottom1, Rectangle top2, Rectangle bottom2) {
        g.setColor(theme.color(RECESS));
        for (Rectangle r : new Rectangle[]{top1, bottom1, top2, bottom2}) {
            g.fillRect(r.x - 5, r.y - 5, r.width + 10, r.height + 10);
        }
        // Horizontal hinge across both DS consoles
        int spanX = top1.x - DS_SIDE;
        int spanW = (top2.x + top2.width + DS_SIDE) - spanX;
        int hingeY = bottom1.y - HINGE / 2;
        g.fillRect(spanX, hingeY - 1, spanW, 3);
        for (Rectangle top : new Rectangle[]{top1, top2}) {
            int atLeft = top.x + 8;
            int atRight = top.x + top.width - 50;
            for (int at : new int[]{atLeft, atRight}) {
                g.setColor(theme.color(EDGE));
                g.fillRect(at, hingeY - 6, 42, 13);
                g.setColor(theme.color(FRAME));
                g.fillRect(at + 2, hingeY - 5, 38, 10);
                g.setColor(theme.color(FRAME_LIGHT));
                g.fillRect(at + 2, hingeY - 4, 38, 3);
            }
        }
        // Center divider between DS 1 (left) and DS 2 (right)
        int midX = top2.x - HINGE / 2;
        g.setColor(theme.color(EDGE));
        g.fillRect(midX - 1, top1.y - TOP, 3, (bottom1.y + bottom1.height + BOTTOM) - (top1.y - TOP));
        // Outer D-pad (left) and face buttons (right) + dual power LEDs
        int left = top1.x - DS_SIDE / 2;
        int right = top2.x + top2.width + DS_SIDE / 2;
        int center = bottom1.y + bottom1.height / 2;
        g.setColor(theme.color(RECESS));
        g.fillRect(left - 12, center - 4, 24, 8);
        g.fillRect(left - 4, center - 12, 8, 24);
        for (int i = -1; i <= 1; i += 2) {
            g.fillOval(right + 8 * i - 4, center - 4, 8, 8);
            g.fillOval(right - 4, center + 8 * i - 4, 8, 8);
        }
        g.setColor(theme.color(FRAME_ACCENT));
        g.fillRect(bottom1.x + bottom1.width - 12, bottom1.y + bottom1.height + 12, 12, 4);
        g.fillRect(bottom2.x + bottom2.width - 12, bottom2.y + bottom2.height + 12, 12, 4);
    }

    private void paintHandheld(Graphics2D g, Rectangle first, Rectangle last) {
        g.setColor(theme.color(RECESS));
        g.fillRect(first.x - 5, first.y - 5, first.width + 10, first.height + 10);
        if (columns() == 2 || rows() == 2) {
            g.fillRect(last.x - 5, last.y - 5, last.width + 10, last.height + 10);
            Graphics2D hinge = (Graphics2D) g.create();
            try {
                boolean stacked = rows() == 2;
                int length = stacked ? first.width + DS_SIDE * 2 : first.height + TOP + BOTTOM;
                if (stacked) {
                    hinge.translate(first.x - DS_SIDE, last.y - HINGE / 2);
                } else {
                    hinge.translate(last.x - HINGE / 2, first.y - TOP);
                    hinge.rotate(Math.PI / 2);
                }
                hinge.fillRect(0, -1, length, 3);
                for (int at : new int[]{12, length - 54}) {
                    hinge.setColor(theme.color(EDGE));
                    hinge.fillRect(at, -6, 42, 13);
                    hinge.setColor(theme.color(FRAME));
                    hinge.fillRect(at + 2, -5, 38, 10);
                    hinge.setColor(theme.color(FRAME_LIGHT));
                    hinge.fillRect(at + 2, -4, 38, 3);
                }
            } finally {
                hinge.dispose();
            }
        }
        int left = first.x - DS_SIDE / 2;
        int right = last.x + last.width + DS_SIDE / 2;
        int center = last.y + last.height / 2;
        if (rows() == 2) {
            for (int x : new int[]{left, right}) {
                for (int offset = -10; offset <= 10; offset += 5) {
                    g.fillRect(x - 6, first.y + first.height / 2 + offset, 12, 2);
                }
            }
        }
        g.fillRect(left - 12, center - 4, 24, 8);
        g.fillRect(left - 4, center - 12, 8, 24);
        for (int i = -1; i <= 1; i += 2) {
            g.fillOval(right + 8 * i - 4, center - 4, 8, 8);
            g.fillOval(right - 4, center + 8 * i - 4, 8, 8);
        }
        g.setColor(theme.color(FRAME_ACCENT));
        g.fillRect(last.x + last.width - 12, last.y + last.height + 12, 12, 4);
    }

    private void paintConsolePorts(Graphics2D g, int x, int y, int width, int bottom) {
        int center = x + width / 2;
        g.setColor(theme.color(EDGE));
        g.fillRoundRect(center - width / 5, y + 5, width * 2 / 5, 5, 4, 4);
        for (int i = 0; i < 4; i++) {
            int port = center - 54 + i * 36;
            g.setColor(theme.color(FRAME_LIGHT));
            g.fillOval(port - 8, bottom - 7, 16, 16);
            g.setColor(theme.color(RECESS));
            g.fillOval(port - 8, bottom - 8, 16, 16);
            g.setColor(theme.color(switch (i) {
                case 0 -> FRAME_ACCENT;
                case 1 -> ACCENT;
                case 2 -> BUTTON_EDGE;
                default -> WARNING;
            }));
            g.fillRect(port - 4, bottom - 2, 8, 4);
        }
    }

    private void paintWelcome(Graphics2D surface, int x, int y, int width, int height) {
        int wx = x + SIDE;
        int wy = y + TOP;
        int ww = width - 2 * SIDE;
        int wh = height - TOP - BOTTOM;
        VisualGeneration.Style style = theme.visual();
        boolean evolve = theme.evolutionEnabled();
        Color welcomeColor = theme.color(WELCOME);
        Color accent = theme.color(ACCENT);

        if (evolve && (style.depth() >= 0.55f || style.gloss() >= 0.50f)) {
            Color bot = RetroTheme.blendColor(welcomeColor, theme.color(EDGE), 0.35f * style.depth());
            surface.setPaint(new GradientPaint(wx, wy, welcomeColor, wx, wy + wh, bot));
            surface.fillRect(wx, wy, ww, wh);
            // Layered glass / frosted blur + parallax depth accents on DS & 3DS welcome screens.
            if (style.depth() >= 0.75f) {
                surface.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int layerOff = style.depth() >= 0.90f && !reduceMotion ? 10 : 6;
                if (style.depth() >= 0.90f) {
                    int blurPasses = reduceMotion ? 2 : 4;
                    for (int pass = blurPasses; pass >= 1; pass--) {
                        int pad = 12 - pass * 2;
                        int alpha = Math.max(6, 20 - pass * 3);
                        surface.setColor(new Color(accent.getRed(), accent.getGreen(), accent.getBlue(), alpha));
                        surface.fillRoundRect(wx + pad + layerOff / 2, wy + pad + layerOff / 2,
                                Math.max(8, ww - pad * 2), Math.max(8, wh - pad * 2), 18 + pass * 2, 18 + pass * 2);
                    }
                }
                surface.setColor(new Color(accent.getRed(), accent.getGreen(), accent.getBlue(), 24));
                surface.fillRoundRect(wx + 12 + layerOff, wy + 12 + layerOff, ww - 24, wh - 24, 18, 18);
                surface.setColor(new Color(255, 255, 255, 22));
                surface.fillRoundRect(wx + 12, wy + 12, ww - 24, wh - 24, 18, 18);
                surface.setColor(new Color(255, 255, 255, 48));
                surface.drawRoundRect(wx + 12, wy + 12, ww - 24, wh - 24, 18, 18);
            }
        } else {
            surface.setColor(welcomeColor);
            surface.fillRect(wx, wy, ww, wh);
            if (evolve && style.bevel() >= 0.65f) {
                // Subtle low-poly flat diagonal accent for N64 generation.
                surface.setColor(new Color(accent.getRed(), accent.getGreen(), accent.getBlue(), 18));
                surface.fillPolygon(new Polygon(
                        new int[]{wx, wx + ww, wx + ww},
                        new int[]{wy + wh, wy + wh - 72, wy + wh}, 3));
            }
        }
        surface.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                evolve && style.usesAntiAliasedText()
                        ? RenderingHints.VALUE_TEXT_ANTIALIAS_ON
                        : RenderingHints.VALUE_TEXT_ANTIALIAS_OFF);
        int centerX = x + width / 2;
        int centerY = y + height / 2;
        surface.setColor(theme.text(INK, WELCOME));
        BufferedImage logo = theme.logo();
        if (logo == null) {
            surface.setFont(theme.font(42));
            drawCentered(surface, AppInfo.NAME, centerX, centerY - 38);
        } else {
            surface.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            double scale = Math.min(3, Math.min((width - 2 * SIDE - 24.0) / logo.getWidth(), 102.0 / logo.getHeight()));
            int logoWidth = Math.max(1, (int) (logo.getWidth() * scale));
            int logoHeight = Math.max(1, (int) (logo.getHeight() * scale));
            surface.drawImage(logo, centerX - logoWidth / 2, centerY - 26 - logoHeight,
                    logoWidth, logoHeight, null);
        }
        surface.setFont(theme.font(18));
        surface.setColor(theme.text(INK, WELCOME));
        drawCentered(surface, AppInfo.SLOGAN, centerX, centerY + 2);
        surface.setFont(theme.font(17));
        surface.setColor(theme.text(MUTED, WELCOME));
        drawCentered(surface, "GBA · GBC · NES · DS · N64 · GC · 3DS", centerX, centerY + 26);
    }

    private void paintVideo(Graphics2D surface, BufferedImage source, int nativeW, int nativeH,
            int x, int y, int width, int height) {
        surface.setColor(Color.BLACK);
        surface.fillRect(x, y, width, height);
        boolean enhanced = quality != null && quality.hasEnhancements();
        Filter activeFilter;
        boolean bilinear;
        if (enhanced) {
            activeFilter = disableHeavyFilters ? Filter.PIXEL : switch (quality.overlay()) {
                case NONE -> Filter.PIXEL;
                case SCANLINES -> Filter.SCANLINES;
                case LCD -> Filter.LCD;
                case CRT -> Filter.CRT;
            };
            bilinear = quality.bilinear() || activeFilter == Filter.CRT;
        } else {
            activeFilter = disableHeavyFilters ? Filter.PIXEL : filter;
            bilinear = activeFilter == Filter.SMOOTH || activeFilter == Filter.CRT;
        }
        surface.setRenderingHint(RenderingHints.KEY_INTERPOLATION, bilinear
                ? RenderingHints.VALUE_INTERPOLATION_BILINEAR
                : RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        surface.drawImage(source, x, y, width, height, null);
        if ((activeFilter == Filter.SCANLINES || activeFilter == Filter.LCD || activeFilter == Filter.CRT) && height >= 2 * nativeH) {
            surface.setColor(SCANLINE);
            for (int row = 1; row <= nativeH; row++) {
                surface.fillRect(x, y + row * height / nativeH - 1, width, 1);
            }
        }
        if (activeFilter == Filter.LCD && width >= 2 * nativeW) {
            surface.setColor(SCANLINE);
            for (int column = 1; column <= nativeW; column++) {
                surface.fillRect(x + column * width / nativeW - 1, y, 1, height);
            }
        }
        if (activeFilter == Filter.CRT) {
            if (crtPaint == null || crtX != x || crtY != y || crtW != width || crtH != height) {
                crtX = x;
                crtY = y;
                crtW = width;
                crtH = height;
                crtPaint = new RadialGradientPaint(x + width / 2f, y + height / 2f, Math.max(width, height) * 0.64f,
                        CRT_FRACTIONS, CRT_COLORS);
            }
            surface.setPaint(crtPaint);
            surface.fillRect(x, y, width, height);
        }
    }

    private static void drawCentered(Graphics2D surface, String text, int x, int baseline) {
        surface.drawString(text, x - surface.getFontMetrics().stringWidth(text) / 2, baseline);
    }

}
