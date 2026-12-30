// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The CPU the model may use on this node, in two lanes counted apart (S11 §6): readers' queries have threads of their own that passages can
 * never take, and passages have a fixed pool. Thread priorities do nothing on Linux, so the reservation by count is the mechanism. Every call
 * runs on a platform thread (a JNI call would pin a virtual thread's carrier).
 */
public final class EmbedLanes implements AutoCloseable {

    private final ExecutorService queries;
    private final Semaphore queryPermits;
    private final ExecutorService passages;
    private final int queryThreads, passageThreads;

    public EmbedLanes(int queryThreads, int passageThreads) {
        if (queryThreads < 1 || passageThreads < 1) {
            throw new IllegalArgumentException("each lane needs at least one thread");
        }
        this.queryThreads = queryThreads;
        this.passageThreads = passageThreads;
        this.queries = Executors.newFixedThreadPool(queryThreads, named("suci-embed-query"));
        this.queryPermits = new Semaphore(queryThreads);
        this.passages = Executors.newFixedThreadPool(passageThreads, named("suci-embed-passage"));
    }

    public int queryThreads() {
        return queryThreads;
    }

    public int passageThreads() {
        return passageThreads;
    }

    /** One query's work on a query thread, waiting at most {@code patience} for a free one and for the answer; else Unavailable. */
    public <T> T query(Callable<T> work, Duration patience) {
        long deadline = System.nanoTime() + patience.toNanos();
        try {
            if (!queryPermits.tryAcquire(patience.toNanos(), TimeUnit.NANOSECONDS)) {
                throw new Embedder.Unavailable("every query thread of the embedder is busy");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Embedder.Unavailable("the query was interrupted while it waited for the embedder", e);
        }
        Future<T> f;
        try {
            f = queries.submit(() -> {
                try {
                    return work.call();
                } finally {
                    queryPermits.release();
                }
            });
        } catch (RuntimeException e) {
            queryPermits.release();
            throw new Embedder.Unavailable("the embedder is closed", e);
        }
        try {
            return f.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            throw new Embedder.Unavailable("the embedder did not answer the query within " + patience.toMillis() + " ms");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Embedder.Unavailable("the query was interrupted while it waited for the embedder", e);
        } catch (ExecutionException e) {
            throw unwrap(e);
        } catch (java.util.concurrent.CancellationException e) {
            throw new Embedder.Unavailable("the embedder is closed", e);
        }
    }

    /** Each item's work on the passage pool, the answers in order; the pool is shared by every job on this node. */
    public <T> List<T> passages(List<? extends Callable<T>> work) {
        List<Future<T>> fs = new ArrayList<>(work.size());
        try {
            for (Callable<T> w : work) {
                fs.add(passages.submit(w));
            }
            List<T> out = new ArrayList<>(work.size());
            for (Future<T> f : fs) {
                out.add(f.get());
            }
            return out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Embedder.Unavailable("the passages were interrupted while they waited for the embedder", e);
        } catch (ExecutionException e) {
            throw unwrap(e);
        } catch (java.util.concurrent.RejectedExecutionException | java.util.concurrent.CancellationException e) {
            throw new Embedder.Unavailable("the embedder is closed", e);
        } finally {
            for (Future<T> f : fs) {
                f.cancel(false);
            }
        }
    }

    private static RuntimeException unwrap(ExecutionException e) {
        Throwable c = e.getCause();
        if (c instanceof RuntimeException r) {
            return r;
        }
        return new Embedder.Unavailable("the embedder failed: " + c, c);
    }

    private static ThreadFactory named(String prefix) {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = Thread.ofPlatform().name(prefix + "-" + n.incrementAndGet()).daemon(true).unstarted(r);
            return t;
        };
    }

    /** {@link #close(Duration)} with 30 s to wait. */
    @Override
    public void close() {
        close(Duration.ofSeconds(30));
    }

    /**
     * Stops both lanes: no new work, the work still queued cancelled (its waiters get Unavailable), then waits, at most {@code wait} for both
     * together, for the work already running to end. True when both lanes have ended, so no thread is inside the model any more; false when
     * one is still running (a model call cannot be interrupted, only waited for).
     */
    public boolean close(Duration wait) {
        long deadline = System.nanoTime() + wait.toNanos();
        for (ExecutorService pool : List.of(queries, passages)) {
            for (Runnable dropped : pool.shutdownNow()) {
                if (dropped instanceof Future<?> f) {
                    f.cancel(false);
                }
            }
        }
        try {
            for (ExecutorService pool : List.of(queries, passages)) {
                if (!pool.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                    return false;
                }
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return queries.isTerminated() && passages.isTerminated();
        }
    }
}
