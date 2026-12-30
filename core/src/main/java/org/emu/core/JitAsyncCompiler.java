// SPDX-License-Identifier: MIT
package org.emu.core;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Clean-room single-thread low-priority background compiler queue for dynamic JVM bytecode JIT
 * blocks (pure Java 17, Android-safe).
 *
 * <p>Respects TouEmu's 4-core CPU budget ({@link CoreThreadPolicy#applyBackgroundPriority(Thread)}):
 * spawns at most 1 daemon thread lazily on first compile submission, uses a bounded queue so
 * bursty scenes never cause unbounded memory growth or stall the emulation thread, and shuts down
 * cleanly on {@link #close()}.</p>
 */
public final class JitAsyncCompiler implements AutoCloseable {
    public static final int DEFAULT_QUEUE_CAPACITY = 256;

    private final String workerName;
    private final ArrayBlockingQueue<Runnable> queue;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicLong completedTasks = new AtomicLong();
    private final AtomicLong droppedTasks = new AtomicLong();
    private final Object idleMonitor = new Object();
    private volatile boolean asyncEnabled;
    private volatile boolean closed;
    private volatile Thread worker;
    private volatile String lastCompileThreadName = "";

    public JitAsyncCompiler(String consoleTag) {
        this(consoleTag, DEFAULT_QUEUE_CAPACITY, resolveDefaultAsync());
    }

    public JitAsyncCompiler(String consoleTag, int queueCapacity, boolean asyncEnabled) {
        this.workerName = "TouEmu-JIT-" + (consoleTag == null || consoleTag.isBlank() ? "Worker" : consoleTag);
        this.queue = new ArrayBlockingQueue<>(Math.max(8, queueCapacity));
        this.asyncEnabled = asyncEnabled;
    }

    public static boolean resolveDefaultAsync() {
        String prop = System.getProperty("touemu.jit.async");
        if (prop == null || prop.isBlank()) {
            return true;
        }
        return Boolean.parseBoolean(prop.trim());
    }

    public boolean isAsyncEnabled() { return asyncEnabled; }
    public void setAsyncEnabled(boolean enabled) { this.asyncEnabled = enabled; }
    public int queuedCount() { return queue.size(); }
    public int inFlightCount() { return inFlight.get(); }
    public long completedTaskCount() { return completedTasks.get(); }
    public long droppedTaskCount() { return droppedTasks.get(); }
    public String workerName() { return workerName; }
    public String lastCompileThreadName() { return lastCompileThreadName; }

    /**
     * Enqueues a compilation task without ever blocking the emulation thread.
     *
     * @return {@code true} if accepted (or executed synchronously when async is disabled);
     *         {@code false} if the bounded queue is full or the compiler is closed.
     */
    public boolean trySubmit(Runnable task) {
        if (task == null || closed) return false;
        if (!asyncEnabled) {
            lastCompileThreadName = Thread.currentThread().getName();
            try {
                task.run();
            } finally {
                completedTasks.incrementAndGet();
            }
            return true;
        }
        ensureWorkerStarted();
        inFlight.incrementAndGet();
        if (queue.offer(task)) {
            return true;
        }
        inFlight.decrementAndGet();
        droppedTasks.incrementAndGet();
        return false;
    }

    /**
     * Waits up to {@code timeoutMs} for all currently queued/in-flight compilations to complete.
     * Used only for deterministic unit tests or one-time cold bootstrap catch-up.
     */
    public boolean awaitIdle(long timeoutMs) {
        if (!asyncEnabled || inFlight.get() <= 0) return true;
        long deadline = System.nanoTime() + Math.max(1L, timeoutMs) * 1_000_000L;
        synchronized (idleMonitor) {
            while (inFlight.get() > 0 && !closed) {
                long remNs = deadline - System.nanoTime();
                if (remNs <= 0L) return false;
                try {
                    long ms = remNs / 1_000_000L;
                    int ns = (int) (remNs % 1_000_000L);
                    idleMonitor.wait(ms, ns);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return inFlight.get() <= 0;
    }

    /** Discards all queued (not yet started) compilation tasks, e.g. on reset/loadState. */
    public void clearPending() {
        int removed = 0;
        while (queue.poll() != null) {
            removed++;
        }
        if (removed > 0) {
            int cur = inFlight.addAndGet(-removed);
            if (cur <= 0) {
                synchronized (idleMonitor) {
                    idleMonitor.notifyAll();
                }
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        clearPending();
        Thread t = worker;
        if (t != null) {
            t.interrupt();
        }
        synchronized (idleMonitor) {
            idleMonitor.notifyAll();
        }
    }

    private void ensureWorkerStarted() {
        if (worker != null || closed) return;
        synchronized (this) {
            if (worker != null || closed) return;
            Thread t = new Thread(this::workerLoop, workerName);
            t.setDaemon(true);
            CoreThreadPolicy.applyBackgroundPriority(t);
            worker = t;
            t.start();
        }
    }

    private void workerLoop() {
        while (!closed) {
            Runnable task;
            try {
                task = queue.poll(500L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                if (closed) break;
                continue;
            }
            if (task == null) continue;
            try {
                lastCompileThreadName = Thread.currentThread().getName();
                task.run();
            } catch (Throwable ignored) {
                // Compilation failures are non-fatal; the block stays on Tier 1 interpreter.
            } finally {
                completedTasks.incrementAndGet();
                if (inFlight.decrementAndGet() <= 0) {
                    synchronized (idleMonitor) {
                        idleMonitor.notifyAll();
                    }
                }
            }
        }
    }
}
