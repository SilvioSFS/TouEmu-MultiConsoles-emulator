// SPDX-License-Identifier: MIT
package org.emu.ui.gl;

import org.emu.core.ShaderDiskCache;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL41;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Supplier;

/**
 * OpenGL 3.3 Core shader compiler, program cache, binary disk cache ({@link ShaderDiskCache}),
 * and non-blocking asynchronous specialization queue (pairs with an uber-shader for stutter-free
 * first-time rendering).
 */
public final class GlShaderLibrary implements AutoCloseable {
    public record PredictableVariant(String key, Supplier<String> fragSourceSupplier) { }

    private record PendingProgram(String consoleId, String key, String vertSrc, String fragSrc,
                                  ShaderDiskCache.BinaryEntry diskBinary) { }

    private final GlContext context;
    private final ShaderDiskCache diskCache;
    private final String defaultConsoleId;
    private final Map<String, Integer> programs = new HashMap<>();
    private final Map<Integer, Map<String, Integer>> uniformLocations = new HashMap<>();
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final Queue<PendingProgram> readyToLink = new ConcurrentLinkedQueue<>();
    private int compiledFromSource;
    private int loadedFromDiskBinary;

    public GlShaderLibrary(GlContext context, ShaderDiskCache diskCache) {
        this(context, diskCache, "generic");
    }

    public GlShaderLibrary(GlContext context, String defaultConsoleId) {
        this(context, new ShaderDiskCache(ShaderDiskCache.defaultDirectory(), context.driverCacheKey()), defaultConsoleId);
    }

    public GlShaderLibrary(GlContext context, ShaderDiskCache diskCache, String defaultConsoleId) {
        this.context = context;
        this.diskCache = diskCache;
        this.defaultConsoleId = defaultConsoleId;
    }

    public int compiledFromSource() { return compiledFromSource; }
    public int loadedFromDiskBinary() { return loadedFromDiskBinary; }
    public int compiledCount() { return compiledFromSource; }
    public int diskCacheHits() { return loadedFromDiskBinary; }
    public int cachedProgramCount() { return programs.size(); }

    /**
     * Returns the cached OpenGL uniform location for {@code (program, name)}, eliminating repeated
     * {@code glGetUniformLocation} driver lookups in hot draw loops.
     */
    public int uniformLocation(int program, String name) {
        if (program <= 0) return -1;
        Map<String, Integer> map = uniformLocations.get(program);
        if (map == null) {
            map = new HashMap<>(32);
            uniformLocations.put(program, map);
        }
        Integer loc = map.get(name);
        if (loc != null) return loc;
        int resolved = GL20.glGetUniformLocation(program, name);
        map.put(name, resolved);
        return resolved;
    }

    /** Compiles or loads a program with optional GLSL 330 Core geometry shader stage (e.g. PICA200). */
    public int compileOrLoadWithGeometry(String consoleId, String key, String vertSrc, String geomSrc, String fragSrc) {
        String fullKey = consoleId + ":" + key;
        Integer existing = programs.get(fullKey);
        if (existing != null) return existing;
        String combined = vertSrc + "\n//---GEOM---\n" + (geomSrc == null ? "" : geomSrc) + "\n//---FRAG---\n" + fragSrc;
        ShaderDiskCache.BinaryEntry bin = context.isProgramBinarySupported() && diskCache != null
                ? diskCache.loadBinary(consoleId, key, combined)
                : null;
        int prog = buildProgramWithGeometry(consoleId, key, vertSrc, geomSrc, fragSrc, combined, bin);
        if (prog != 0) {
            programs.put(fullKey, prog);
        }
        return prog;
    }

    /**
     * Zero-allocation fast-path lookup for an already linked specialized shader program.
     * Drains at most one ready async shader when pending; returns 0 on cache miss.
     */
    public int lookupCached(String consoleId, String key) {
        if (!readyToLink.isEmpty()) {
            drainOnePending();
        }
        Integer existing = programs.get(consoleId + ":" + key);
        return existing != null ? existing : 0;
    }

    public int lookupCached(String key) {
        return lookupCached(defaultConsoleId, key);
    }

    /**
     * Queues predictable shader variants asynchronously on the low-priority shader worker pool
     * upon game open so disk binaries and common GLSL pipelines are ready before gameplay hits them.
     */
    public void precompilePredictableAsync(String consoleId, String vertSrc, List<PredictableVariant> variants) {
        if (variants == null || variants.isEmpty()) return;
        for (PredictableVariant v : variants) {
            String fullKey = consoleId + ":" + v.key();
            if (programs.containsKey(fullKey) || !inFlight.add(fullKey)) continue;
            ShaderDiskCache.submitAsync(() -> {
                try {
                    String fragSrc = v.fragSourceSupplier().get();
                    String combined = vertSrc + "\n//---FRAG---\n" + fragSrc;
                    ShaderDiskCache.BinaryEntry bin = context.isProgramBinarySupported() && diskCache != null
                            ? diskCache.loadBinary(consoleId, v.key(), combined)
                            : null;
                    readyToLink.add(new PendingProgram(consoleId, v.key(), vertSrc, fragSrc, bin));
                } catch (Throwable t) {
                    inFlight.remove(fullKey);
                }
            });
        }
    }

    public int compileOrLoad(String key, String vertSrc, String fragSrc) {
        return getOrCompileSync(defaultConsoleId, key, vertSrc, fragSrc);
    }

    public int getSpecializedOrUber(String key, int uberProgram, String vertSrc, Supplier<String> fragSourceSupplier) {
        return getSpecializedOrFallback(defaultConsoleId, key, uberProgram, vertSrc, fragSourceSupplier);
    }

    /**
     * Gets or synchronously compiles/loads a GLSL program (used for uber-shaders and base shaders).
     * Returns 0 on failure.
     */
    public int getOrCompileSync(String consoleId, String key, String vertSrc, String fragSrc) {
        String fullKey = consoleId + ":" + key;
        Integer existing = programs.get(fullKey);
        if (existing != null) return existing;

        String combined = vertSrc + "\n//---FRAG---\n" + fragSrc;
        ShaderDiskCache.BinaryEntry bin = context.isProgramBinarySupported() && diskCache != null
                ? diskCache.loadBinary(consoleId, key, combined)
                : null;
        int prog = buildProgram(consoleId, key, vertSrc, fragSrc, combined, bin);
        if (prog != 0) {
            programs.put(fullKey, prog);
        }
        return prog;
    }

    /**
     * Non-blocking specialized shader lookup:
     * <ul>
     *   <li>If already compiled in GPU memory, returns its program ID immediately.</li>
     *   <li>Otherwise schedules GLSL generation + disk binary lookup asynchronously on
     *       {@link ShaderDiskCache#submitAsync} and returns {@code fallbackProgram} (uber-shader)
     *       immediately so the current frame has zero compilation stutter.</li>
     * </ul>
     */
    public int getSpecializedOrFallback(String consoleId, String key, int fallbackProgram,
                                        String vertSrc, Supplier<String> fragSourceSupplier) {
        String fullKey = consoleId + ":" + key;
        Integer existing = programs.get(fullKey);
        if (existing != null) return existing;

        // Drain at most 1 ready async shader per lookup to avoid frame-time spikes
        drainOnePending();
        existing = programs.get(fullKey);
        if (existing != null) return existing;

        if (inFlight.add(fullKey)) {
            ShaderDiskCache.submitAsync(() -> {
                try {
                    String fragSrc = fragSourceSupplier.get();
                    String combined = vertSrc + "\n//---FRAG---\n" + fragSrc;
                    ShaderDiskCache.BinaryEntry bin = context.isProgramBinarySupported() && diskCache != null
                            ? diskCache.loadBinary(consoleId, key, combined)
                            : null;
                    if (diskCache != null) {
                        diskCache.saveSourceAsync(consoleId, key, fragSrc);
                    }
                    readyToLink.add(new PendingProgram(consoleId, key, vertSrc, fragSrc, bin));
                } catch (Throwable t) {
                    inFlight.remove(fullKey);
                }
            });
        }
        return fallbackProgram;
    }

    /** Links at most one pending async shader on the active GL thread. */
    public void drainOnePending() {
        PendingProgram p = readyToLink.poll();
        if (p == null) return;
        String fullKey = p.consoleId + ":" + p.key;
        try {
            if (!programs.containsKey(fullKey)) {
                String combined = p.vertSrc + "\n//---FRAG---\n" + p.fragSrc;
                int prog = buildProgram(p.consoleId, p.key, p.vertSrc, p.fragSrc, combined, p.diskBinary);
                if (prog != 0) {
                    programs.put(fullKey, prog);
                }
            }
        } finally {
            inFlight.remove(fullKey);
        }
    }

    private int buildProgram(String consoleId, String key, String vertSrc, String fragSrc,
                             String combined, ShaderDiskCache.BinaryEntry bin) {
        long t0 = System.nanoTime();
        try {
            return buildProgramInternal(consoleId, key, vertSrc, fragSrc, combined, bin);
        } finally {
            GlContext.recordShaderCompileNanos(System.nanoTime() - t0);
        }
    }

    private int buildProgramInternal(String consoleId, String key, String vertSrc, String fragSrc,
                                     String combined, ShaderDiskCache.BinaryEntry bin) {
        if (bin != null && context.isProgramBinarySupported()) {
            int prog = GL20.glCreateProgram();
            ByteBuffer buf = BufferUtils.createByteBuffer(bin.bytes().length);
            buf.put(bin.bytes()).flip();
            GL41.glProgramBinary(prog, bin.format(), buf);
            if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == GL11.GL_TRUE) {
                loadedFromDiskBinary++;
                return prog;
            }
            GL20.glDeleteProgram(prog);
        }
        int vs = compileStage(GL20.GL_VERTEX_SHADER, vertSrc);
        if (vs == 0) return 0;
        int fs = compileStage(GL20.GL_FRAGMENT_SHADER, fragSrc);
        if (fs == 0) {
            GL20.glDeleteShader(vs);
            return 0;
        }
        int prog = GL20.glCreateProgram();
        GL20.glAttachShader(prog, vs);
        GL20.glAttachShader(prog, fs);
        if (context.isProgramBinarySupported()) {
            GL41.glProgramParameteri(prog, GL41.GL_PROGRAM_BINARY_RETRIEVABLE_HINT, GL11.GL_TRUE);
        }
        GL20.glLinkProgram(prog);
        GL20.glDeleteShader(vs);
        GL20.glDeleteShader(fs);
        if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) != GL11.GL_TRUE) {
            GL20.glDeleteProgram(prog);
            return 0;
        }
        compiledFromSource++;
        if (context.isProgramBinarySupported() && diskCache != null) {
            int len = GL20.glGetProgrami(prog, GL41.GL_PROGRAM_BINARY_LENGTH);
            if (len > 0 && len <= 16 * 1024 * 1024) {
                ByteBuffer buf = BufferUtils.createByteBuffer(len);
                int[] outLen = new int[1];
                int[] outFmt = new int[1];
                GL41.glGetProgramBinary(prog, outLen, outFmt, buf);
                if (outLen[0] > 0) {
                    byte[] bytes = new byte[outLen[0]];
                    buf.get(bytes);
                    diskCache.saveBinaryAsync(consoleId, key, combined, outFmt[0], bytes);
                }
            }
        }
        return prog;
    }

    private static int compileStage(int type, String src) {
        int shader = GL20.glCreateShader(type);
        GL20.glShaderSource(shader, src);
        GL20.glCompileShader(shader);
        if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) != GL11.GL_TRUE) {
            GL20.glDeleteShader(shader);
            return 0;
        }
        return shader;
    }

    private int buildProgramWithGeometry(String consoleId, String key, String vertSrc, String geomSrc,
                                         String fragSrc, String combined, ShaderDiskCache.BinaryEntry bin) {
        long t0 = System.nanoTime();
        try {
            if (bin != null && context.isProgramBinarySupported()) {
                int prog = GL20.glCreateProgram();
                ByteBuffer buf = BufferUtils.createByteBuffer(bin.bytes().length);
                buf.put(bin.bytes()).flip();
                GL41.glProgramBinary(prog, bin.format(), buf);
                if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == GL11.GL_TRUE) {
                    loadedFromDiskBinary++;
                    return prog;
                }
                GL20.glDeleteProgram(prog);
            }
            int vs = compileStage(GL20.GL_VERTEX_SHADER, vertSrc);
            if (vs == 0) return 0;
            int gs = (geomSrc != null && !geomSrc.isBlank()) ? compileStage(GL32.GL_GEOMETRY_SHADER, geomSrc) : 0;
            if (geomSrc != null && !geomSrc.isBlank() && gs == 0) {
                GL20.glDeleteShader(vs);
                return 0;
            }
            int fs = compileStage(GL20.GL_FRAGMENT_SHADER, fragSrc);
            if (fs == 0) {
                GL20.glDeleteShader(vs);
                if (gs != 0) GL20.glDeleteShader(gs);
                return 0;
            }
            int prog = GL20.glCreateProgram();
            GL20.glAttachShader(prog, vs);
            if (gs != 0) GL20.glAttachShader(prog, gs);
            GL20.glAttachShader(prog, fs);
            if (context.isProgramBinarySupported()) {
                GL41.glProgramParameteri(prog, GL41.GL_PROGRAM_BINARY_RETRIEVABLE_HINT, GL11.GL_TRUE);
            }
            GL20.glLinkProgram(prog);
            GL20.glDeleteShader(vs);
            if (gs != 0) GL20.glDeleteShader(gs);
            GL20.glDeleteShader(fs);
            if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) != GL11.GL_TRUE) {
                GL20.glDeleteProgram(prog);
                return 0;
            }
            compiledFromSource++;
            if (context.isProgramBinarySupported() && diskCache != null) {
                int len = GL20.glGetProgrami(prog, GL41.GL_PROGRAM_BINARY_LENGTH);
                if (len > 0 && len <= 16 * 1024 * 1024) {
                    ByteBuffer buf = BufferUtils.createByteBuffer(len);
                    int[] outLen = new int[1];
                    int[] outFmt = new int[1];
                    GL41.glGetProgramBinary(prog, outLen, outFmt, buf);
                    if (outLen[0] > 0) {
                        byte[] bytes = new byte[outLen[0]];
                        buf.get(bytes);
                        diskCache.saveBinaryAsync(consoleId, key, combined, outFmt[0], bytes);
                    }
                }
            }
            return prog;
        } finally {
            GlContext.recordShaderCompileNanos(System.nanoTime() - t0);
        }
    }

    @Override
    public void close() {
        for (int prog : programs.values()) {
            if (prog != 0) GL20.glDeleteProgram(prog);
        }
        programs.clear();
        uniformLocations.clear();
        readyToLink.clear();
        inFlight.clear();
    }
}
