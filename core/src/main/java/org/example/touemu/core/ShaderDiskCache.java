package org.example.touemu.core;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Persistent disk cache for generated GLSL shaders and compiled OpenGL program binaries
 * ({@code GL_ARB_get_program_binary} / GL 4.1+), plus an asynchronous background worker pool
 * so shader generation and disk persistence never stall the emulation loop.
 */
public final class ShaderDiskCache {
    private static final int MAGIC = 0x544F5348; // "TOSH"
    private static final int FORMAT_VERSION = 1;

    public record BinaryEntry(int format, byte[] bytes) { }

    private static final ExecutorService ASYNC_POOL = Executors.newFixedThreadPool(
            Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors() / 2)),
            r -> {
                Thread t = new Thread(r, "touemu-shader-async");
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            });

    private final Path directory;
    private final String driverKey;
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicInteger saved = new AtomicInteger();

    public ShaderDiskCache(Path directory, String driverKey) {
        this.directory = directory;
        this.driverKey = driverKey == null ? "generic" : driverKey;
        try {
            Files.createDirectories(directory);
        } catch (IOException ignored) { }
    }

    public static Path defaultDirectory() {
        String custom = System.getProperty("touemu.shaderCacheDir");
        if (custom != null && !custom.isBlank()) {
            return Path.of(custom);
        }
        String home = System.getProperty("user.home", ".");
        return Path.of(home, ".emulador", "shader-cache");
    }

    public static void submitAsync(Runnable task) {
        ASYNC_POOL.execute(task);
    }

    public Path directory() { return directory; }
    public long hits() { return hits.get(); }
    public long misses() { return misses.get(); }
    public int savedCount() { return saved.get(); }

    public String computeHash(String consoleId, String shaderKey, String source) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(consoleId.getBytes(StandardCharsets.UTF_8));
            md.update((byte) '|');
            md.update(shaderKey.getBytes(StandardCharsets.UTF_8));
            md.update((byte) '|');
            md.update(driverKey.getBytes(StandardCharsets.UTF_8));
            md.update((byte) '|');
            md.update(source.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest(), 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    /** Loads a previously saved compiled GL program binary from disk, or null on miss/corruption. */
    public BinaryEntry loadBinary(String consoleId, String shaderKey, String source) {
        String hash = computeHash(consoleId, shaderKey, source);
        Path file = directory.resolve(consoleId + "_" + hash + ".shbin");
        if (!Files.isRegularFile(file)) {
            misses.incrementAndGet();
            return null;
        }
        try (DataInputStream in = new DataInputStream(Files.newInputStream(file))) {
            int magic = in.readInt();
            int ver = in.readInt();
            if (magic != MAGIC || ver != FORMAT_VERSION) {
                misses.incrementAndGet();
                return null;
            }
            int fmt = in.readInt();
            int len = in.readInt();
            if (len <= 0 || len > 16 * 1024 * 1024) {
                misses.incrementAndGet();
                return null;
            }
            byte[] data = in.readNBytes(len);
            if (data.length != len) {
                misses.incrementAndGet();
                return null;
            }
            hits.incrementAndGet();
            return new BinaryEntry(fmt, data);
        } catch (IOException e) {
            misses.incrementAndGet();
            return null;
        }
    }

    /** Persists a compiled GL program binary asynchronously to disk using an atomic rename. */
    public void saveBinaryAsync(String consoleId, String shaderKey, String source, int format, byte[] binary) {
        if (binary == null || binary.length == 0) return;
        byte[] copy = binary.clone();
        String hash = computeHash(consoleId, shaderKey, source);
        submitAsync(() -> saveBinaryNow(consoleId, hash, format, copy));
    }

    /** Persists a compiled GL program binary synchronously (used in unit tests). */
    public void saveBinarySync(String consoleId, String shaderKey, String source, int format, byte[] binary) {
        if (binary == null || binary.length == 0) return;
        String hash = computeHash(consoleId, shaderKey, source);
        saveBinaryNow(consoleId, hash, format, binary);
    }

    /** Persists generated GLSL source text so specialized shaders are inspectable and warm across sessions. */
    public void saveSourceAsync(String consoleId, String shaderKey, String source) {
        if (source == null || source.isEmpty()) return;
        String hash = computeHash(consoleId, shaderKey, source);
        Path file = directory.resolve(consoleId + "_" + hash + ".glsl");
        if (Files.isRegularFile(file)) return;
        submitAsync(() -> {
            try {
                Files.createDirectories(directory);
                Path tmp = directory.resolve(consoleId + "_" + hash + ".glsl.tmp");
                Files.writeString(tmp, source, StandardCharsets.UTF_8);
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException ignored) { }
        });
    }

    private void saveBinaryNow(String consoleId, String hash, int format, byte[] binary) {
        try {
            Files.createDirectories(directory);
            Path target = directory.resolve(consoleId + "_" + hash + ".shbin");
            Path tmp = directory.resolve(consoleId + "_" + hash + ".shbin.tmp");
            try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(tmp))) {
                out.writeInt(MAGIC);
                out.writeInt(FORMAT_VERSION);
                out.writeInt(format);
                out.writeInt(binary.length);
                out.write(binary);
            }
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            saved.incrementAndGet();
        } catch (IOException ignored) { }
    }
}
