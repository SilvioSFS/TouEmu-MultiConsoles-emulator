package org.example.touemu.n64;

/** Synchronous RDP command subset for solid fill rectangles in RDRAM. */
final class Rdp {
    private final byte[] ram;
    private int start, end, current, status;
    private int colorAddress, stride, bytes, color, cycleType;
    private int minX, minY, maxX, maxY;

    Rdp(byte[] ram) {
        this.ram = ram;
        reset();
    }

    void reset() {
        start = end = current = status = 0;
        colorAddress = stride = bytes = color = cycleType = 0;
        minX = minY = 0;
        maxX = maxY = 1024;
    }

    int read(int offset) {
        return switch (offset) {
            case 0 -> start;
            case 4 -> end;
            case 8 -> current;
            case 12 -> status;
            default -> 0;
        };
    }

    /** Returns whether the submitted commands contain a Full Sync. */
    boolean write(int offset, int value) {
        switch (offset) {
            case 0 -> current = start = value & 0x00fffff8;
            case 4 -> {
                end = value & 0x00fffff8;
                return execute();
            }
            case 12 -> {
                if ((value & 1) != 0) status &= ~1;
                if ((value & 2) != 0) status |= 1;
                if ((value & 4) != 0) status &= ~2;
                if ((value & 8) != 0) status |= 2;
                if ((status & 2) == 0) return execute();
            }
            default -> { }
        }
        return false;
    }

    private boolean execute() {
        if ((status & 2) != 0 || current >= end) return false;
        if ((status & 1) != 0 || end > ram.length) throw new UnsupportedOperationException("Origem RDP ainda indisponível.");
        boolean sync = false;
        while (current < end) {
            int first = word(current);
            int second = word(current + 4);
            switch ((first >>> 24) & 63) {
                case 0, 0x26, 0x27, 0x28 -> { }
                case 0x29 -> sync = true;
                case 0x2d -> {
                    minX = (first >>> 14) & 1023;
                    minY = (first >>> 2) & 1023;
                    maxX = (second >>> 14) & 1023;
                    maxY = (second >>> 2) & 1023;
                }
                case 0x2f -> cycleType = (first >>> 20) & 3;
                case 0x36 -> fill(first, second);
                case 0x37 -> color = second;
                case 0x3f -> setColorImage(first, second);
                default -> throw new UnsupportedOperationException(String.format("Comando RDP ainda indisponível: %02x", (first >>> 24) & 63));
            }
            current += 8;
        }
        return sync;
    }

    private void setColorImage(int first, int second) {
        int format = (first >>> 21) & 7;
        int size = (first >>> 19) & 3;
        if (format != 0 || size < 2) throw new UnsupportedOperationException("Formato RDP ainda indisponível.");
        colorAddress = second & 0x00fffff8;
        stride = (first & 1023) + 1;
        bytes = size == 2 ? 2 : 4;
    }

    private void fill(int first, int second) {
        if (bytes == 0 || cycleType != 3) throw new UnsupportedOperationException("Fill RDP requer Color Image e ciclo fill.");
        int right = Math.min(Math.min(maxX, stride), ((first >>> 14) & 1023) + 1);
        int bottom = Math.min(maxY, ((first >>> 2) & 1023) + 1);
        int left = Math.max(minX, (second >>> 14) & 1023);
        int top = Math.max(minY, (second >>> 2) & 1023);
        for (int y = top; y < bottom; y++) {
            int line = colorAddress + y * stride * bytes;
            for (int x = left; x < right; x++) {
                int address = line + x * bytes;
                if (address > ram.length - bytes) continue;
                int pixel = bytes == 4 || (address & 2) != 0 ? color : color >>> 16;
                for (int i = 0; i < bytes; i++) ram[address + i] = (byte) (pixel >>> ((bytes - 1 - i) * 8));
            }
        }
    }

    private int word(int address) {
        return ((ram[address] & 255) << 24) | ((ram[address + 1] & 255) << 16)
                | ((ram[address + 2] & 255) << 8) | (ram[address + 3] & 255);
    }
}
