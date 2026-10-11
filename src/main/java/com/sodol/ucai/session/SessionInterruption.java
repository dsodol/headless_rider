package com.sodol.ucai.session;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicLong;

/** Cancels admitted native work without waiting for the command or persistence queues. */
public final class SessionInterruption implements AutoCloseable {
    public interface Action { void run() throws Exception; }
    private final AtomicLong generation = new AtomicLong();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override public Thread newThread(Runnable action) {
            Thread thread = new Thread(action, "ucai-interrupt");
            thread.setDaemon(true);
            return thread;
        }
    });
    private CompletableFuture<Void> pending;

    public long generation() { return generation.get(); }
    public boolean cancelled(long stamp) { return stamp != generation.get(); }
    public void check(long stamp) {
        if (cancelled(stamp)) throw new CancellationException("Interrupted");
    }
    public synchronized boolean isStopping() { return pending != null && !pending.isDone(); }

    /** Invalidate queued work before dispatching the independent native cancellation. */
    public synchronized CompletableFuture<Void> interrupt(final Action action) {
        if (isStopping()) return pending;
        generation.incrementAndGet();
        final CompletableFuture<Void> result = new CompletableFuture<>();
        pending = result;
        worker.execute(new Runnable() {
            @Override public void run() {
                try { action.run(); result.complete(null); }
                catch (Exception error) { result.completeExceptionally(error); }
            }
        });
        return result;
    }

    /** Stop waiting for storage or a native reply; the pending durable write itself is retained. */
    public <T> T await(java.util.concurrent.Future<T> future, long stamp, long timeoutMillis) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        for (;;) {
            check(stamp);
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new java.util.concurrent.TimeoutException("Native operation timed out");
            try {
                return future.get(Math.min(remaining, java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(100)),
                        java.util.concurrent.TimeUnit.NANOSECONDS);
            } catch (java.util.concurrent.TimeoutException waiting) {
                // Poll cancellation without cancelling a journal write or replaying native input.
            }
        }
    }

    /** Closing the session must flush the final interrupt observations before releasing its input lease. */
    public synchronized CompletableFuture<Void> settled() {
        return pending == null ? CompletableFuture.completedFuture(null) : pending.copy();
    }

    @Override public void close() { worker.shutdown(); }
}
