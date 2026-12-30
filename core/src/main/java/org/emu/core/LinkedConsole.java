// SPDX-License-Identifier: MIT
package org.emu.core;

import java.util.Arrays;

/** Two mGBA instances joined by an in-process cable, owned by one emulation loop. */
public final class LinkedConsole implements Console, Video {
    private static final int VIDEO_GAP = 4;
    private final MgbaConsole first;
    private final MgbaConsole second;
    private final int[] firstPixels;
    private final int[] secondPixels;
    private final short[] discardedAudio = new short[4096];
    private long link;

    /** Takes ownership of both consoles after the cable has been connected. */
    public LinkedConsole(MgbaConsole first, MgbaConsole second) {
        if (first == second || first.type() != second.type()) {
            throw new IllegalArgumentException("O cabo link exige dois cartuchos do mesmo console.");
        }
        this.first = first;
        this.second = second;
        firstPixels = new int[first.width() * first.height()];
        secondPixels = new int[second.width() * second.height()];
        link = first.connect(second);
    }

    @Override
    public RomImage rom() {
        return first.rom();
    }

    public RomImage secondRom() {
        return second.rom();
    }

    public long netplayCalendar() {
        return first.netplayCalendar();
    }

    public long netplayFingerprint() {
        if (link == 0) {
            throw new IllegalStateException("O cabo link está desconectado.");
        }
        return first.netplayFingerprint(link, second);
    }

    @Override
    public BootRom bootRom() {
        return first.bootRom();
    }

    @Override
    public Input input() {
        return first.input();
    }

    @Override
    public Input secondInput() {
        return second.input();
    }

    @Override
    public Audio audio() {
        return first.audio();
    }

    @Override
    public Video video() {
        return this;
    }

    @Override
    public int width() {
        return first.width() + VIDEO_GAP + second.width();
    }

    @Override
    public int height() {
        return first.height();
    }

    @Override
    public void copyArgbTo(int[] destination) {
        first.copyArgbTo(firstPixels);
        second.copyArgbTo(secondPixels);
        for (int row = 0; row < height(); row++) {
            int offset = row * width();
            System.arraycopy(firstPixels, row * first.width(), destination, offset, first.width());
            Arrays.fill(destination, offset + first.width(), offset + first.width() + VIDEO_GAP, 0xFF000000);
            System.arraycopy(secondPixels, row * second.width(), destination,
                    offset + first.width() + VIDEO_GAP, second.width());
        }
    }

    @Override
    public double frameRate() {
        return first.frameRate();
    }

    @Override
    public void runFrame() {
        if (link == 0) {
            throw new IllegalStateException("O cabo link está desconectado.");
        }
        first.runFrameWith(link, second);
        while (second.drainSamples(discardedAudio) > 0) {
            // The desktop plays the first player's mix.
        }
    }

    @Override
    public boolean rumbleActive() {
        return first.rumbleActive();
    }

    @Override
    public boolean supportsSnapshots() {
        return false;
    }

    @Override
    public byte[] captureState() {
        throw new UnsupportedOperationException("Estados em memória estão indisponíveis durante o cabo link.");
    }

    @Override
    public void restoreState(byte[] snapshot) {
        throw new UnsupportedOperationException("Estados em memória estão indisponíveis durante o cabo link.");
    }

    @Override
    public void reset() {
        disconnect();
        first.reset();
        second.reset();
        link = first.connect(second);
    }

    private void disconnect() {
        if (link != 0) {
            MgbaConsole.closeLink(link);
            link = 0;
        }
    }

    @Override
    public void close() {
        disconnect();
        try {
            first.close();
        } finally {
            second.close();
        }
    }
}
