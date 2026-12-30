// SPDX-License-Identifier: MIT
package org.emu.ui.gl;

import org.emu.core.CoreThreadPolicy;
import org.emu.core.GpuRendererConfig;
import org.emu.core.GraphicsBackend;
import org.lwjgl.PointerBuffer;
import org.lwjgl.egl.EGL;
import org.lwjgl.egl.EGL10;
import org.lwjgl.egl.EGL14;
import org.lwjgl.egl.EGL15;
import org.lwjgl.egl.EGLCapabilities;
import org.lwjgl.egl.EXTDeviceBase;
import org.lwjgl.egl.EXTPlatformBase;
import org.lwjgl.egl.EXTPlatformDevice;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GL41;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.sdl.SDLInit;
import org.lwjgl.sdl.SDLVideo;
import org.lwjgl.system.MemoryStack;

import java.nio.IntBuffer;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import javax.swing.SwingUtilities;

/**
 * Dedicated single-threaded offscreen OpenGL 3.3 Core context manager:
 * <ul>
 *   <li>Every {@code GlContext} owns a single dedicated daemon thread ({@code TouEmu-GL-N}) that
 *       creates the context, binds it current ONCE for its entire lifetime, executes all OpenGL
 *       commands via zero-allocation synchronous handoff ({@link #runSync}), and destroys it cleanly.</li>
 *   <li>No Swing EDT ({@code AWT-EventQueue-0}), {@code SwingWorker}, or emulation thread ever
 *       touches native OpenGL/EGL TLS directly — completely eliminating {@code No context is current}
 *       aborts, {@code EGL_BAD_ACCESS}, and conflicts with Java2D OpenGL ({@code sun.java2d.opengl=true})
 *       or {@code SdlGamepadManager}.</li>
 *   <li>On Linux uses Mesa EGL DRM ({@code eglQueryDevicesEXT} / {@code EGL_PLATFORM_DEVICE_EXT}
 *       with {@code EGL_PLATFORM_SURFACELESS_MESA} fallback) without touching X11/Wayland/SDL video.</li>
 * </ul>
 */
public final class GlContext implements AutoCloseable, GraphicsBackend.TimingSource {
    private enum Mode { SDL3, EGL }

    public static final boolean DEBUG_GL = Boolean.getBoolean("touemu.gl.debug");
    private static final AtomicInteger THREAD_SEQ = new AtomicInteger(1);
    private static final ThreadLocal<GlContext> CURRENT_ON_THREAD = new ThreadLocal<>();
    private static final int TIMER_QUERY_RING = 4;

    private final Thread glThread;
    private volatile Mode mode;
    private volatile long sdlWindow;
    private volatile long sdlContext;
    private volatile long eglDisplay;
    private volatile long eglConfig;
    private volatile long eglSurface;
    private volatile long eglContext;
    private volatile long sharedUploadEglContext;
    private Thread sharedUploadThread;
    private final java.util.concurrent.ArrayBlockingQueue<Runnable> sharedUploadQueue =
            new java.util.concurrent.ArrayBlockingQueue<>(64);
    private volatile boolean sharedUploadReady;
    private volatile boolean sharedUploadActive;
    private volatile GLCapabilities capabilities;
    private volatile String vendor = "";
    private volatile String renderer = "";
    private volatile String version = "";
    private volatile boolean programBinarySupported;
    private volatile boolean timerQuerySupported;
    private volatile boolean initReady;
    private volatile boolean initSuccess;
    private volatile boolean closed;

    // Per-frame GL profiling state (mutated exclusively on glThread)
    private final int[] timerQueries = new int[TIMER_QUERY_RING];
    private final boolean[] queryInFlight = new boolean[TIMER_QUERY_RING];
    private boolean timerQueriesCreated;
    private boolean timerQueryActive;
    private int timerWriteIdx;
    private int timerReadIdx;
    private long lastGpuRealNanos;
    private long frameTextureUploadNanos;
    private long frameShaderCompileNanos;
    private volatile long frameReadbackNanos;

    // Lock-free SPSC command ring for Dual-Core GPU execution + synchronous FIFO barrier
    private final Object submitLock = new Object();
    private final GlCommandQueue commandQueue = new GlCommandQueue(GlCommandQueue.DEFAULT_CAPACITY);
    private volatile boolean glParked;
    private volatile Thread waitingCaller;
    private volatile boolean syncDone;
    private volatile Throwable taskError;
    private volatile boolean shutdownRequested;
    private volatile GraphicsBackend.GpuError lastGlError;
    private volatile String activeOp = "IDLE";
    private long asyncCommandsSubmitted;
    private static final long SYNC_TIMEOUT_NANOS = 2_500_000_000L;
    private static final long EDT_SYNC_TIMEOUT_NANOS = 500_000_000L;
    private static final DateTimeFormatter ERR_TIME = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT);

    private GlContext() {
        this.glThread = new Thread(this::glThreadMain, "TouEmu-GL-" + THREAD_SEQ.getAndIncrement());
        this.glThread.setDaemon(true);
        CoreThreadPolicy.applyGpuPriority(this.glThread);
    }

    /**
     * Attempts to create a dedicated offscreen OpenGL 3.3 Core context on its own GL thread.
     * Returns {@code null} cleanly if OpenGL is disabled or unavailable on this system.
     */
    public static GlContext tryCreate() {
        if (!GpuRendererConfig.wantsOpenGl()) {
            return null;
        }
        GlContext ctx = new GlContext();
        ctx.glThread.start();
        long initDeadline = System.nanoTime() + 5_000_000_000L;
        synchronized (ctx) {
            while (!ctx.initReady) {
                long remMs = (initDeadline - System.nanoTime()) / 1_000_000L;
                if (remMs <= 0L) {
                    ctx.close();
                    GpuRendererConfig.reportOpenGlInfo(false, "", "", "", false);
                    return null;
                }
                try {
                    ctx.wait(Math.min(25L, remMs));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    ctx.close();
                    return null;
                }
            }
        }
        if (!ctx.initSuccess) {
            GpuRendererConfig.reportOpenGlInfo(false, "", "", "", false);
            return null;
        }
        GpuRendererConfig.reportOpenGlInfo(true, ctx.vendor, ctx.renderer, ctx.version, ctx.programBinarySupported);
        return ctx;
    }

    private void glThreadMain() {
        boolean ok = false;
        try {
            if (isLinux()) {
                ok = initEglOnGlThread();
            } else {
                ok = initSdl3OnGlThread();
            }
        } catch (Throwable ignored) {
            ok = false;
        }

        synchronized (this) {
            this.initSuccess = ok;
            this.initReady = true;
            this.notifyAll();
        }
        if (!ok) {
            return;
        }

        // Dedicated GL command loop: context stays permanently current on this thread until close()!
        int emptySpins = 0;
        while (!shutdownRequested || !commandQueue.isEmpty()) {
            Runnable task = commandQueue.poll();
            if (task == null) {
                if (shutdownRequested) break;
                if (++emptySpins <= 2) {
                    Thread.onSpinWait();
                    continue;
                }
                glParked = true;
                if (commandQueue.isEmpty() && !shutdownRequested) {
                    LockSupport.parkNanos(1_000_000L);
                }
                glParked = false;
                emptySpins = 0;
                continue;
            }
            emptySpins = 0;
            activeOp = "GL_TASK";
            try {
                task.run();
            } catch (Throwable t) {
                lastGlError = new GraphicsBackend.GpuError(
                        -1, t.getClass().getSimpleName(), "glThreadAsync: " + t.getMessage(),
                        ERR_TIME.format(LocalTime.now()), false, t instanceof OutOfMemoryError);
                if (DEBUG_GL) {
                    t.printStackTrace(System.err);
                }
            } finally {
                activeOp = "IDLE";
            }
        }

        destroyNativeOnGlThread();
    }

    /**
     * Submits a non-blocking OpenGL command onto the dedicated GPU thread (Dual-Core GPU mode).
     * Falls back to synchronous execution when dual-core GPU mode is disabled or when already on the GL thread.
     */
    public void submitAsync(Runnable task) {
        if (closed || shutdownRequested || task == null) return;
        if (Thread.currentThread() == glThread) {
            task.run();
            return;
        }
        if (!CoreThreadPolicy.isDualCoreGpuEnabled()) {
            runSync(task);
            return;
        }
        synchronized (submitLock) {
            if (closed || shutdownRequested) return;
            if (commandQueue.offerWithBackpressure(task, glThread)) {
                asyncCommandsSubmitted++;
                if (glParked) {
                    LockSupport.unpark(glThread);
                }
            }
        }
    }

    /** Blocks only until all previously submitted async GPU commands have completed in FIFO order. */
    public void drainAsync() {
        if (closed || Thread.currentThread() == glThread) return;
        runSync(() -> {});
    }

    public long asyncCommandsSubmitted() { return asyncCommandsSubmitted; }

    public GraphicsBackend.GpuError lastGlError() { return lastGlError; }

    public String queueLockStateSummary() {
        return String.format(Locale.ROOT,
                "GL thread=%s(%s), cmdQ=%d/%d(drop=%d), op=%s, parked=%s%s",
                glThread.getName(), glThread.getState(),
                commandQueue.approxSize(), commandQueue.capacity(), commandQueue.droppedOnTimeoutCount(),
                activeOp, glParked,
                lastGlError != null ? (", lastErr=" + lastGlError.formattedSummary()) : "");
    }

    /**
     * Executes {@code task} synchronously on this context's dedicated OpenGL thread where the
     * context is permanently current. Drains all preceding async commands in strict FIFO order.
     */
    public void runSync(Runnable task) {
        if (closed || task == null) return;
        if (Thread.currentThread() == glThread) {
            task.run();
            return;
        }
        synchronized (submitLock) {
            if (closed || shutdownRequested) return;
            taskError = null;
            syncDone = false;
            final Thread caller = Thread.currentThread();
            waitingCaller = caller;
            Runnable syncWrapper = () -> {
                try {
                    task.run();
                } catch (Throwable t) {
                    taskError = t;
                } finally {
                    syncDone = true;
                    waitingCaller = null;
                    LockSupport.unpark(caller);
                }
            };
            if (!commandQueue.offerWithBackpressure(syncWrapper, glThread)) {
                waitingCaller = null;
                return;
            }
            if (glParked) {
                LockSupport.unpark(glThread);
            }
            int waitSpins = 0;
            long timeoutNs = SwingUtilities.isEventDispatchThread() ? EDT_SYNC_TIMEOUT_NANOS : SYNC_TIMEOUT_NANOS;
            long deadline = System.nanoTime() + timeoutNs;
            while (!syncDone && !shutdownRequested && glThread.isAlive()) {
                if (System.nanoTime() >= deadline) {
                    lastGlError = new GraphicsBackend.GpuError(
                            -1, "GL_TIMEOUT", "runSync(timeout " + (timeoutNs / 1_000_000L) + "ms, op=" + activeOp + ")",
                            ERR_TIME.format(LocalTime.now()), false, false);
                    waitingCaller = null;
                    throw new IllegalStateException("Timeout aguardando thread OpenGL (" + activeOp + ")");
                }
                if (++waitSpins <= 8) {
                    Thread.onSpinWait();
                } else {
                    LockSupport.parkNanos(200_000L);
                }
            }
            Throwable err = taskError;
            taskError = null;
            if (err instanceof RuntimeException re) throw re;
            if (err instanceof Error e) throw e;
            if (err != null) throw new RuntimeException(err);
        }
    }

    /** Convenience synchronous helper returning a boolean result from the GL thread. */
    public boolean callSyncBoolean(BooleanSupplier task) {
        if (closed || task == null) return false;
        if (Thread.currentThread() == glThread) {
            return task.getAsBoolean();
        }
        boolean[] out = new boolean[1];
        runSync(() -> out[0] = task.getAsBoolean());
        return out[0];
    }

    /** Compatibility helper: returns true only when running on the owning GL thread. */
    public boolean makeCurrent() {
        return !closed && Thread.currentThread() == glThread;
    }

    /** No-op: context stays permanently bound to its dedicated GL thread. */
    public void releaseCurrent() {
    }

    public String vendor() { return vendor; }
    public String renderer() { return renderer; }
    public String version() { return version; }
    public boolean isProgramBinarySupported() { return programBinarySupported; }
    public boolean isTimerQuerySupported() { return timerQuerySupported; }
    public long currentReadbackNanos() { return frameReadbackNanos; }
    public String driverCacheKey() { return vendor + "|" + renderer + "|" + version; }

    /**
     * Checks OpenGL error ONLY when {@code -Dtouemu.gl.debug=true} is enabled; complete no-op on
     * normal execution paths so {@code glGetError()} never stalls the GL driver.
     */
    public static int checkErrorDebug(String site) {
        if (!DEBUG_GL) return 0;
        int err = GL11.glGetError();
        if (err != GL11.GL_NO_ERROR) {
            System.err.println("[TouEmu-GL-DEBUG] glGetError=0x" + Integer.toHexString(err) + " @ " + site);
        }
        return err;
    }

    /** Records CPU-side GL texture upload time on the active GL thread. */
    static void recordTextureUploadNanos(long nanos) {
        if (nanos <= 0L) return;
        GlContext cur = CURRENT_ON_THREAD.get();
        if (cur != null) cur.frameTextureUploadNanos += nanos;
    }

    /** Records CPU-side GL shader compile/link/binary-load time on the active GL thread. */
    static void recordShaderCompileNanos(long nanos) {
        if (nanos <= 0L) return;
        GlContext cur = CURRENT_ON_THREAD.get();
        if (cur != null) cur.frameShaderCompileNanos += nanos;
    }

    /** Records CPU-side GL framebuffer readback ({@code glReadPixels}/blit) time on the active GL thread. */
    static void recordFramebufferReadbackNanos(long nanos) {
        if (nanos <= 0L) return;
        GlContext cur = CURRENT_ON_THREAD.get();
        if (cur != null) cur.frameReadbackNanos += nanos;
    }

    /**
     * Starts per-frame OpenGL hardware timer query ({@code GL_TIME_ELAPSED}) and resets
     * per-frame GL counters without stalling the GPU pipeline.
     */
    public void beginFrameTiming() {
        if (closed) return;
        runSync(() -> {
            frameTextureUploadNanos = 0L;
            frameShaderCompileNanos = 0L;
            frameReadbackNanos = 0L;
            if (!timerQuerySupported) return;
            ensureTimerQueriesOnGlThread();
            pollCompletedQueriesOnGlThread();
            if (!timerQueryActive && !queryInFlight[timerWriteIdx]) {
                try {
                    GL15.glBeginQuery(GL33.GL_TIME_ELAPSED, timerQueries[timerWriteIdx]);
                    timerQueryActive = true;
                } catch (Throwable ignored) {
                    timerQuerySupported = false;
                }
            }
        });
    }

    /**
     * Ends the active {@code GL_TIME_ELAPSED} query (if any), polls completed GPU timer queries
     * non-blockingly, and copies {@code [gpuRealNs, textureUploadNs, shaderCompileNs, fbReadbackNs]}
     * into {@code out4} (zero allocations).
     */
    public void endFrameTiming(long[] out4) {
        if (out4 == null || out4.length < 4) return;
        if (closed) {
            out4[0] = out4[1] = out4[2] = out4[3] = 0L;
            return;
        }
        runSync(() -> {
            if (timerQuerySupported && timerQueryActive) {
                try {
                    GL15.glEndQuery(GL33.GL_TIME_ELAPSED);
                    queryInFlight[timerWriteIdx] = true;
                    timerWriteIdx = (timerWriteIdx + 1) % TIMER_QUERY_RING;
                } catch (Throwable ignored) {
                    timerQuerySupported = false;
                } finally {
                    timerQueryActive = false;
                }
            }
            if (timerQuerySupported) {
                pollCompletedQueriesOnGlThread();
            }
            out4[0] = lastGpuRealNanos;
            out4[1] = frameTextureUploadNanos;
            out4[2] = frameShaderCompileNanos;
            out4[3] = frameReadbackNanos;
            frameTextureUploadNanos = 0L;
            frameShaderCompileNanos = 0L;
            frameReadbackNanos = 0L;
        });
    }

    private void ensureTimerQueriesOnGlThread() {
        if (timerQueriesCreated) return;
        try {
            GL15.glGenQueries(timerQueries);
            timerQueriesCreated = true;
        } catch (Throwable ignored) {
            timerQuerySupported = false;
        }
    }

    private void pollCompletedQueriesOnGlThread() {
        if (!timerQueriesCreated) return;
        for (int i = 0; i < TIMER_QUERY_RING; i++) {
            if (!queryInFlight[timerReadIdx]) break;
            int id = timerQueries[timerReadIdx];
            if (GL15.glGetQueryObjecti(id, GL15.GL_QUERY_RESULT_AVAILABLE) == 0) {
                break;
            }
            long elapsed = GL33.glGetQueryObjectui64(id, GL15.GL_QUERY_RESULT);
            if (elapsed >= 0L) {
                lastGpuRealNanos = elapsed;
            }
            queryInFlight[timerReadIdx] = false;
            timerReadIdx = (timerReadIdx + 1) % TIMER_QUERY_RING;
        }
    }

    public boolean isSharedUploadContextActive() { return sharedUploadActive; }

    /**
     * Lazily creates a shared OpenGL 3.3 Core context on a low-priority background upload thread
     * ({@code TouEmu-GL-Upload}) sharing textures and buffer objects with the main context for
     * lock-free map texture/geometry streaming without {@code glFinish}.
     */
    public synchronized boolean ensureSharedUploadContext() {
        if (closed) return false;
        if (sharedUploadReady) return sharedUploadActive;
        sharedUploadReady = true;
        if (mode != Mode.EGL || eglDisplay == 0L || eglContext == 0L) {
            sharedUploadActive = false;
            return false;
        }
        boolean[] ok = new boolean[1];
        Object lock = new Object();
        boolean[] done = new boolean[1];
        sharedUploadThread = new Thread(() -> {
            long shareCtx = EGL10.EGL_NO_CONTEXT;
            long shareSurf = EGL10.EGL_NO_SURFACE;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                if (EGL14.eglBindAPI(EGL14.EGL_OPENGL_API)) {
                    IntBuffer ctxAttribs = stack.ints(
                            EGL15.EGL_CONTEXT_MAJOR_VERSION, 3,
                            EGL15.EGL_CONTEXT_MINOR_VERSION, 3,
                            EGL15.EGL_CONTEXT_OPENGL_PROFILE_MASK, EGL15.EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT,
                            EGL10.EGL_NONE
                    );
                    shareCtx = EGL10.eglCreateContext(eglDisplay, eglConfig, eglContext, ctxAttribs);
                    if (shareCtx != EGL10.EGL_NO_CONTEXT) {
                        boolean cur = EGL10.eglMakeCurrent(eglDisplay, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_SURFACE, shareCtx);
                        if (!cur && eglConfig != 0L) {
                            IntBuffer pbAttribs = stack.ints(EGL10.EGL_WIDTH, 16, EGL10.EGL_HEIGHT, 16, EGL10.EGL_NONE);
                            shareSurf = EGL10.eglCreatePbufferSurface(eglDisplay, eglConfig, pbAttribs);
                            cur = shareSurf != EGL10.EGL_NO_SURFACE
                                    && EGL10.eglMakeCurrent(eglDisplay, shareSurf, shareSurf, shareCtx);
                        }
                        if (cur) {
                            GL.createCapabilities();
                            sharedUploadEglContext = shareCtx;
                            ok[0] = true;
                        }
                    }
                }
            } catch (Throwable ignored) {
                ok[0] = false;
            }
            synchronized (lock) {
                sharedUploadActive = ok[0];
                done[0] = true;
                lock.notifyAll();
            }
            if (!ok[0]) {
                if (shareCtx != EGL10.EGL_NO_CONTEXT) {
                    try { EGL10.eglDestroyContext(eglDisplay, shareCtx); } catch (Throwable ignored) { }
                }
                if (shareSurf != EGL10.EGL_NO_SURFACE) {
                    try { EGL10.eglDestroySurface(eglDisplay, shareSurf); } catch (Throwable ignored) { }
                }
                return;
            }
            while (!shutdownRequested && !closed) {
                Runnable job;
                try {
                    job = sharedUploadQueue.take();
                } catch (InterruptedException e) {
                    if (shutdownRequested || closed) break;
                    continue;
                }
                try {
                    job.run();
                } catch (Throwable ignored) { }
            }
            try {
                EGL10.eglMakeCurrent(eglDisplay, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_CONTEXT);
                if (shareSurf != EGL10.EGL_NO_SURFACE) EGL10.eglDestroySurface(eglDisplay, shareSurf);
                if (shareCtx != EGL10.EGL_NO_CONTEXT) EGL10.eglDestroyContext(eglDisplay, shareCtx);
            } catch (Throwable ignored) { }
            sharedUploadEglContext = 0L;
        }, "TouEmu-GL-Upload-" + THREAD_SEQ.getAndIncrement());
        sharedUploadThread.setDaemon(true);
        sharedUploadThread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 2));
        sharedUploadThread.start();
        synchronized (lock) {
            long deadline = System.nanoTime() + 1_000_000_000L;
            while (!done[0] && System.nanoTime() < deadline) {
                try { lock.wait(25L); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
        }
        return sharedUploadActive;
    }

    /** Submits a non-blocking async texture/geometry upload task to the shared GL context (no glFinish). */
    public boolean submitSharedUpload(Runnable task) {
        if (closed || task == null || !sharedUploadActive) return false;
        return sharedUploadQueue.offer(task);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        shutdownRequested = true;
        if (sharedUploadThread != null) {
            sharedUploadThread.interrupt();
            try { sharedUploadThread.join(1000L); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        LockSupport.unpark(glThread);
        if (Thread.currentThread() != glThread) {
            try {
                glThread.join(2000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private boolean initSdl3OnGlThread() {
        long window = 0L;
        long glCtx = 0L;
        try {
            if (!SDLInit.SDL_InitSubSystem(SDLInit.SDL_INIT_VIDEO)) {
                return false;
            }
            SDLVideo.SDL_GL_SetAttribute(SDLVideo.SDL_GL_CONTEXT_MAJOR_VERSION, 3);
            SDLVideo.SDL_GL_SetAttribute(SDLVideo.SDL_GL_CONTEXT_MINOR_VERSION, 3);
            SDLVideo.SDL_GL_SetAttribute(SDLVideo.SDL_GL_CONTEXT_PROFILE_MASK, SDLVideo.SDL_GL_CONTEXT_PROFILE_CORE);
            SDLVideo.SDL_GL_SetAttribute(SDLVideo.SDL_GL_DOUBLEBUFFER, 0);
            window = SDLVideo.SDL_CreateWindow("TouEmu-GL", 16, 16,
                    SDLVideo.SDL_WINDOW_OPENGL | SDLVideo.SDL_WINDOW_HIDDEN);
            if (window == 0L) return false;
            glCtx = SDLVideo.SDL_GL_CreateContext(window);
            if (glCtx == 0L) {
                SDLVideo.SDL_DestroyWindow(window);
                return false;
            }
            if (!SDLVideo.SDL_GL_MakeCurrent(window, glCtx)) {
                SDLVideo.SDL_GL_DestroyContext(glCtx);
                SDLVideo.SDL_DestroyWindow(window);
                return false;
            }
            GLCapabilities caps = GL.createCapabilities();
            if (!caps.OpenGL33) {
                SDLVideo.SDL_GL_MakeCurrent(window, 0L);
                SDLVideo.SDL_GL_DestroyContext(glCtx);
                SDLVideo.SDL_DestroyWindow(window);
                return false;
            }
            finalizeOnGlThread(Mode.SDL3, window, glCtx, 0L, 0L, 0L, caps);
            return true;
        } catch (Throwable t) {
            if (glCtx != 0L) {
                try { SDLVideo.SDL_GL_DestroyContext(glCtx); } catch (Throwable ignored) { }
            }
            if (window != 0L) {
                try { SDLVideo.SDL_DestroyWindow(window); } catch (Throwable ignored) { }
            }
            return false;
        }
    }

    private boolean initEglOnGlThread() {
        long display = EGL10.EGL_NO_DISPLAY;
        long context = EGL10.EGL_NO_CONTEXT;
        long surface = EGL10.EGL_NO_SURFACE;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            EGLCapabilities clientCaps = EGL.getCapabilities();
            if (EGL.getFunctionProvider().getFunctionAddress("eglQueryDevicesEXT") != 0L
                    && EGL.getFunctionProvider().getFunctionAddress("eglGetPlatformDisplayEXT") != 0L) {
                try {
                    IntBuffer numDev = stack.mallocInt(1);
                    if (EXTDeviceBase.eglQueryDevicesEXT(null, numDev) && numDev.get(0) > 0) {
                        int count = Math.min(numDev.get(0), 8);
                        PointerBuffer devices = stack.mallocPointer(count);
                        if (EXTDeviceBase.eglQueryDevicesEXT(devices, numDev)) {
                            for (int i = 0; i < numDev.get(0); i++) {
                                long d = EXTPlatformBase.eglGetPlatformDisplayEXT(
                                        EXTPlatformDevice.EGL_PLATFORM_DEVICE_EXT, devices.get(i), (IntBuffer) null);
                                if (d != EGL10.EGL_NO_DISPLAY && initEglDisplay(d, stack)) {
                                    display = d;
                                    break;
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) { }
            }
            if (display == EGL10.EGL_NO_DISPLAY && clientCaps.EGL15) {
                try {
                    long d = EGL15.eglGetPlatformDisplay(0x31DD, EGL14.EGL_DEFAULT_DISPLAY, (PointerBuffer) null);
                    if (d != EGL10.EGL_NO_DISPLAY && initEglDisplay(d, stack)) {
                        display = d;
                    }
                } catch (Throwable ignored) { }
            }
            if (display == EGL10.EGL_NO_DISPLAY) {
                long d = EGL10.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
                if (d != EGL10.EGL_NO_DISPLAY && initEglDisplay(d, stack)) {
                    display = d;
                }
            }
            if (display == EGL10.EGL_NO_DISPLAY) return false;
            if (!EGL14.eglBindAPI(EGL14.EGL_OPENGL_API)) {
                EGL10.eglTerminate(display);
                return false;
            }
            IntBuffer cfgAttribs = stack.ints(
                    EGL10.EGL_SURFACE_TYPE, EGL10.EGL_PBUFFER_BIT,
                    EGL10.EGL_RED_SIZE, 8,
                    EGL10.EGL_GREEN_SIZE, 8,
                    EGL10.EGL_BLUE_SIZE, 8,
                    EGL10.EGL_ALPHA_SIZE, 8,
                    EGL10.EGL_DEPTH_SIZE, 24,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_BIT,
                    EGL10.EGL_NONE
            );
            PointerBuffer configs = stack.mallocPointer(1);
            IntBuffer numCfg = stack.mallocInt(1);
            long config = (EGL10.eglChooseConfig(display, cfgAttribs, configs, numCfg) && numCfg.get(0) > 0)
                    ? configs.get(0) : 0L;
            IntBuffer ctxAttribs = stack.ints(
                    EGL15.EGL_CONTEXT_MAJOR_VERSION, 3,
                    EGL15.EGL_CONTEXT_MINOR_VERSION, 3,
                    EGL15.EGL_CONTEXT_OPENGL_PROFILE_MASK, EGL15.EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT,
                    EGL10.EGL_NONE
            );
            context = EGL10.eglCreateContext(display, config, EGL10.EGL_NO_CONTEXT, ctxAttribs);
            if (context == EGL10.EGL_NO_CONTEXT) {
                EGL10.eglTerminate(display);
                return false;
            }
            if (!EGL10.eglMakeCurrent(display, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_SURFACE, context)) {
                if (config != 0L) {
                    IntBuffer pbAttribs = stack.ints(EGL10.EGL_WIDTH, 16, EGL10.EGL_HEIGHT, 16, EGL10.EGL_NONE);
                    surface = EGL10.eglCreatePbufferSurface(display, config, pbAttribs);
                }
                if (surface == EGL10.EGL_NO_SURFACE || !EGL10.eglMakeCurrent(display, surface, surface, context)) {
                    if (surface != EGL10.EGL_NO_SURFACE) EGL10.eglDestroySurface(display, surface);
                    EGL10.eglDestroyContext(display, context);
                    EGL10.eglTerminate(display);
                    return false;
                }
            }
            GLCapabilities caps = GL.createCapabilities();
            if (!caps.OpenGL33) {
                EGL10.eglMakeCurrent(display, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_CONTEXT);
                if (surface != EGL10.EGL_NO_SURFACE) EGL10.eglDestroySurface(display, surface);
                EGL10.eglDestroyContext(display, context);
                EGL10.eglTerminate(display);
                return false;
            }
            finalizeOnGlThread(Mode.EGL, 0L, 0L, display, surface, context, caps);
            this.eglConfig = config;
            return true;
        } catch (Throwable t) {
            if (display != EGL10.EGL_NO_DISPLAY) {
                try {
                    if (surface != EGL10.EGL_NO_SURFACE) EGL10.eglDestroySurface(display, surface);
                    if (context != EGL10.EGL_NO_CONTEXT) EGL10.eglDestroyContext(display, context);
                    EGL10.eglTerminate(display);
                } catch (Throwable ignored) { }
            }
            return false;
        }
    }

    private static boolean initEglDisplay(long display, MemoryStack stack) {
        IntBuffer major = stack.mallocInt(1);
        IntBuffer minor = stack.mallocInt(1);
        if (!EGL10.eglInitialize(display, major, minor)) return false;
        EGL.createDisplayCapabilities(display, major.get(0), minor.get(0));
        return true;
    }

    private void finalizeOnGlThread(Mode mode, long sdlWin, long sdlCtx,
                                    long eglDisp, long eglSurf, long eglCtx,
                                    GLCapabilities caps) {
        this.mode = mode;
        this.sdlWindow = sdlWin;
        this.sdlContext = sdlCtx;
        this.eglDisplay = eglDisp;
        this.eglSurface = eglSurf;
        this.eglContext = eglCtx;
        this.capabilities = caps;
        this.vendor = safeStr(GL11.glGetString(GL11.GL_VENDOR));
        this.renderer = safeStr(GL11.glGetString(GL11.GL_RENDERER));
        this.version = safeStr(GL11.glGetString(GL11.GL_VERSION));
        this.programBinarySupported = (caps.OpenGL41 || caps.GL_ARB_get_program_binary)
                && GL11.glGetInteger(GL41.GL_NUM_PROGRAM_BINARY_FORMATS) > 0;
        this.timerQuerySupported = caps.OpenGL33 || caps.GL_ARB_timer_query;
        CURRENT_ON_THREAD.set(this);
    }

    private void destroyNativeOnGlThread() {
        try {
            if (timerQueryActive) {
                try { GL15.glEndQuery(GL33.GL_TIME_ELAPSED); } catch (Throwable ignored) { }
                timerQueryActive = false;
            }
            if (timerQueriesCreated) {
                try { GL15.glDeleteQueries(timerQueries); } catch (Throwable ignored) { }
                timerQueriesCreated = false;
            }
            CURRENT_ON_THREAD.remove();
            if (mode == Mode.SDL3) {
                SDLVideo.SDL_GL_MakeCurrent(sdlWindow, 0L);
                SDLVideo.SDL_GL_DestroyContext(sdlContext);
                SDLVideo.SDL_DestroyWindow(sdlWindow);
            } else if (eglDisplay != EGL10.EGL_NO_DISPLAY) {
                EGL10.eglMakeCurrent(eglDisplay, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_CONTEXT);
                if (eglSurface != EGL10.EGL_NO_SURFACE) EGL10.eglDestroySurface(eglDisplay, eglSurface);
                if (eglContext != EGL10.EGL_NO_CONTEXT) EGL10.eglDestroyContext(eglDisplay, eglContext);
                EGL10.eglTerminate(eglDisplay);
            }
        } catch (Throwable ignored) { }
    }

    private static boolean isLinux() {
        return System.getProperty("os.name", "").toLowerCase().contains("linux");
    }

    private static String safeStr(String s) {
        return s == null ? "" : s;
    }
}
