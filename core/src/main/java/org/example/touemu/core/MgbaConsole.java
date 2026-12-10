package org.example.touemu.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

public abstract class MgbaConsole implements Console, Video {
    // mGBA uses the same key bits for GBA and GB. GB ignores the shoulder buttons.
    private static final Input.Button[] KEYS = {
            Input.Button.A, Input.Button.B, Input.Button.SELECT, Input.Button.START, Input.Button.RIGHT,
            Input.Button.LEFT, Input.Button.UP, Input.Button.DOWN, Input.Button.R, Input.Button.L
    };
    private static boolean libraryLoaded;

    private final Input input = new InputState();
    private final RomImage rom;
    private final BootRom bootRom;
    private final int width;
    private final int height;
    private final int[] pixels;
    private final double frameRate;
    private long handle;

    protected MgbaConsole(RomImage rom, ConsoleType type, Path biosPath, String biosEntry, int biosSize)
            throws IOException {
        if (rom.type() != type) {
            throw new IllegalArgumentException("Cartucho incompatível com o console " + type + ".");
        }
        this.rom = rom;
        boolean gba = type == ConsoleType.GBA;
        width = gba ? 240 : 160;
        height = gba ? 160 : 144;
        pixels = new int[width * height];
        BootRom selected = BootRom.load(biosPath, biosEntry, biosSize);

        loadLibrary();
        handle = openCore(gba, rom.bytes());
        if (handle == 0) {
            throw new IOException("O núcleo mGBA não conseguiu abrir o cartucho.");
        }
        try {
            byte[] bios = selected.bytes().orElse(null);
            bootRom = bios == null || loadBios(handle, bios) ? selected : selected.rejectedByCore();
            reset();
            frameRate = coreFrameRate(handle);
        } catch (IOException | RuntimeException | Error e) {
            close();
            throw e;
        }
    }

    @Override
    public final RomImage rom() {
        return rom;
    }

    @Override
    public final BootRom bootRom() {
        return bootRom;
    }

    @Override
    public final Video video() {
        return this;
    }

    @Override
    public final Input input() {
        return input;
    }

    @Override
    public final int width() {
        return width;
    }

    @Override
    public final int height() {
        return height;
    }

    @Override
    public final void copyArgbTo(int[] destination) {
        System.arraycopy(pixels, 0, destination, 0, pixels.length);
    }

    @Override
    public final double frameRate() {
        return frameRate;
    }

    @Override
    public final void reset() {
        resetCore(openHandle());
        Arrays.fill(pixels, 0xFF000000);
    }

    @Override
    public final void runFrame() {
        int keys = 0;
        for (int bit = 0; bit < KEYS.length; bit++) {
            if (input.isPressed(KEYS[bit])) {
                keys |= 1 << bit;
            }
        }
        runCoreFrame(openHandle(), keys, pixels);
    }

    @Override
    public final void close() {
        if (handle != 0) {
            closeCore(handle);
            handle = 0;
        }
    }

    private long openHandle() {
        if (handle == 0) {
            throw new IllegalStateException("O cartucho já foi fechado.");
        }
        return handle;
    }

    private static synchronized void loadLibrary() throws IOException {
        if (libraryLoaded) {
            return;
        }
        String name = System.mapLibraryName("touemu_mgba");
        try (var resource = MgbaConsole.class.getResourceAsStream("native/" + name)) {
            if (resource == null) {
                throw new IOException("O núcleo mGBA não está disponível para este sistema.");
            }
            Path library = Files.createTempFile("touemu-", "-" + name);
            library.toFile().deleteOnExit();
            try (var output = Files.newOutputStream(library)) {
                resource.transferTo(output);
            }
            System.load(library.toAbsolutePath().toString());
            libraryLoaded = true;
        } catch (LinkageError e) {
            throw new IOException("Não foi possível iniciar o núcleo mGBA: " + e.getMessage(), e);
        }
    }

    private static native long openCore(boolean gba, byte[] rom);

    private static native boolean loadBios(long handle, byte[] bios) throws IOException;

    private static native void resetCore(long handle);

    private static native double coreFrameRate(long handle);

    private static native void runCoreFrame(long handle, int keys, int[] pixels);

    private static native void closeCore(long handle);
}
