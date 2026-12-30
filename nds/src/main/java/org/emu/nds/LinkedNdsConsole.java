// SPDX-License-Identifier: MIT
package org.emu.nds;

import org.emu.core.Audio;
import org.emu.core.BootRom;
import org.emu.core.Console;
import org.emu.core.Input;
import org.emu.core.RomImage;
import org.emu.core.Video;

import java.io.IOException;

/**
 * Two {@link NdsConsole} instances running side by side in one emulation loop with local
 * in-process wireless transport ({@link DsWireless}).
 * <p>
 * Renders as a {@code 512 x 384} composite image (left column = DS 1 top/bottom screens,
 * right column = DS 2 top/bottom screens), matching the 2x2 handheld grid of {@code DisplayPanel}
 * and allowing independent touch input on both bottom screens.
 */
public final class LinkedNdsConsole implements Console, Video {
    public static final int SINGLE_WIDTH = 256;
    public static final int SINGLE_HEIGHT = 384;
    public static final int WIDTH = SINGLE_WIDTH * 2;
    public static final int HEIGHT = SINGLE_HEIGHT;

    private final NdsConsole first;
    private final NdsConsole second;
    private final int[] firstPixels = new int[SINGLE_WIDTH * SINGLE_HEIGHT];
    private final int[] secondPixels = new int[SINGLE_WIDTH * SINGLE_HEIGHT];
    private final short[] discardedAudio = new short[4096];
    private boolean inverted;

    /** Takes ownership of both DS consoles, links them locally, and configures vertical screen pairs. */
    public LinkedNdsConsole(NdsConsole first, NdsConsole second) {
        if (first == null || second == null || first == second) {
            throw new IllegalArgumentException("A conexão local do DS exige dois consoles distintos.");
        }
        this.first = first;
        this.second = second;
        this.first.setLayout(NdsConsole.Layout.VERTICAL, false);
        this.second.setLayout(NdsConsole.Layout.VERTICAL, false);
        this.first.linkLocal(this.second);
    }

    public NdsConsole first() {
        return first;
    }

    public NdsConsole second() {
        return second;
    }

    @Override
    public RomImage rom() {
        return first.rom();
    }

    public RomImage secondRom() {
        return second.rom();
    }

    @Override
    public BootRom bootRom() {
        return first.bootRom();
    }

    public BootRom bios7() {
        return first.bios7();
    }

    public BootRom firmware() {
        return first.firmware();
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

    public void setInverted(boolean inverted) {
        this.inverted = inverted;
        first.setLayout(NdsConsole.Layout.VERTICAL, inverted);
        second.setLayout(NdsConsole.Layout.VERTICAL, inverted);
    }

    public boolean isInverted() {
        return inverted;
    }

    public void setTouchFirst(int x, int y, boolean pressed) {
        first.setTouch(x, y, pressed);
    }

    public void setTouchSecond(int x, int y, boolean pressed) {
        second.setTouch(x, y, pressed);
    }

    public byte[] firstBatteryData() {
        return first.batteryData();
    }

    public void storeFirstBattery(byte[] data) throws IOException {
        first.store(data);
    }

    public String wirelessSummary() {
        return "Sem fio local DS · J1 MAC " + first.wirelessMacAddress()
                + " (TX " + first.wirelessTxPackets() + " / RX " + first.wirelessRxPackets() + ")"
                + " ↔ J2 MAC " + second.wirelessMacAddress()
                + " (TX " + second.wirelessTxPackets() + " / RX " + second.wirelessRxPackets() + ")";
    }

    @Override
    public int width() {
        return WIDTH;
    }

    @Override
    public int height() {
        return HEIGHT;
    }

    public void prepareVideoFrame() {
        first.prepareVideoFrame();
        second.prepareVideoFrame();
    }

    @Override
    public void copyArgbTo(int[] destination) {
        first.copyArgbTo(firstPixels);
        second.copyArgbTo(secondPixels);
        for (int row = 0; row < HEIGHT; row++) {
            int dstRow = row * WIDTH;
            int srcRow = row * SINGLE_WIDTH;
            System.arraycopy(firstPixels, srcRow, destination, dstRow, SINGLE_WIDTH);
            System.arraycopy(secondPixels, srcRow, destination, dstRow + SINGLE_WIDTH, SINGLE_WIDTH);
        }
    }

    @Override
    public double frameRate() {
        return first.frameRate();
    }

    @Override
    public long effectiveCycleCount() {
        return first.effectiveCycleCount();
    }

    @Override
    public void runFrame() {
        first.runFrame();
        second.runFrame();
        while (second.audio().drainSamples(discardedAudio) > 0) {
            // Plays the first player's audio mix cleanly without double-buffer overlap.
        }
    }

    @Override
    public boolean supportsSnapshots() {
        return false;
    }

    @Override
    public byte[] captureState() {
        throw new UnsupportedOperationException("Estados em memória estão indisponíveis durante a conexão local de dois DS.");
    }

    @Override
    public void restoreState(byte[] snapshot) {
        throw new UnsupportedOperationException("Estados em memória estão indisponíveis durante a conexão local de dois DS.");
    }

    @Override
    public void reset() {
        first.reset();
        second.reset();
        first.setLayout(NdsConsole.Layout.VERTICAL, inverted);
        second.setLayout(NdsConsole.Layout.VERTICAL, inverted);
        first.linkLocal(second);
    }

    @Override
    public void close() {
        try {
            first.close();
        } finally {
            second.close();
        }
    }
}
