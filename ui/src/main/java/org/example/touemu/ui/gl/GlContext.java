package org.example.touemu.ui.gl;

import org.example.touemu.core.GpuRendererConfig;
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
import org.lwjgl.opengl.GL41;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.sdl.SDLInit;
import org.lwjgl.sdl.SDLVideo;
import org.lwjgl.system.MemoryStack;

import java.nio.IntBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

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
public final class GlContext implements AutoCloseable {
    private enum Mode { SDL3, EGL }

    private static final AtomicInteger THREAD_SEQ = new AtomicInteger(1);

    private final Thread glThread;
    private volatile Mode mode;
    private volatile long sdlWindow;
    private volatile long sdlContext;
    private volatile long eglDisplay;
    private volatile long eglSurface;
    private volatile long eglContext;
    private volatile GLCapabilities capabilities;
    private volatile String vendor = "";
    private volatile String renderer = "";
    private volatile String version = "";
    private volatile boolean programBinarySupported;
    private volatile boolean initReady;
    private volatile boolean initSuccess;
    private volatile boolean closed;

    // Zero-allocation single-slot handoff mailbox (protected by submitLock for multi-caller safety)
    private final Object submitLock = new Object();
    private volatile Runnable pendingTask;
    private volatile Thread waitingCaller;
    private volatile Throwable taskError;
    private volatile boolean shutdownRequested;

    private GlContext() {
        this.glThread = new Thread(this::glThreadMain, "TouEmu-GL-" + THREAD_SEQ.getAndIncrement());
        this.glThread.setDaemon(true);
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
        synchronized (ctx) {
            while (!ctx.initReady) {
                try {
                    ctx.wait();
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
        while (!shutdownRequested) {
            Runnable task = pendingTask;
            if (task == null) {
                LockSupport.park();
                continue;
            }
            Throwable err = null;
            try {
                task.run();
            } catch (Throwable t) {
                err = t;
            }
            taskError = err;
            pendingTask = null;
            Thread caller = waitingCaller;
            waitingCaller = null;
            if (caller != null) {
                LockSupport.unpark(caller);
            }
        }

        destroyNativeOnGlThread();
    }

    /**
     * Executes {@code task} synchronously on this context's dedicated OpenGL thread where the
     * context is permanently current. If called from the GL thread itself, runs inline immediately.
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
            waitingCaller = Thread.currentThread();
            pendingTask = task;
            LockSupport.unpark(glThread);
            while (pendingTask != null && !shutdownRequested && glThread.isAlive()) {
                LockSupport.parkNanos(1_000_000L);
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
    public String driverCacheKey() { return vendor + "|" + renderer + "|" + version; }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        shutdownRequested = true;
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
    }

    private void destroyNativeOnGlThread() {
        try {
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
