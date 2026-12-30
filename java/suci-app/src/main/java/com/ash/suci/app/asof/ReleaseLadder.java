// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.asof;

import java.util.concurrent.locks.LockSupport;

/**
 * Fixed release times for an answer whose cost may follow hidden data (Fable's leakage v8 ruling 4; S14 §5, "padded to fixed buckets if it
 * fails"): an answer is released at its start plus the smallest step at least as long as the work took, the steps being {@code first × 2^k}
 * for k = 0 to 9 (by default 50 ms to 25,600 ms, above the 20 s statement budget). What remains is which step an answer reaches, at most
 * log2(10) ≈ 3.3 bits, and nothing below the first step; an answer past the last step is released at once. The time the work really took is
 * never shown: the caller waits here and writes it nowhere a reader can see.
 *
 * <p>Thread-safe: immutable.
 */
public final class ReleaseLadder {

    /** The steps: first, 2 × first, ..., 512 × first. */
    public static final int STEPS = 10;
    /** The first step by default ({@code suci.asof.ticks.pad-first-ms}). */
    public static final long DEFAULT_FIRST_MS = 50;

    private final long firstNanos;

    public ReleaseLadder(long firstMs) {
        if (firstMs < 1 || firstMs > 60_000) {
            throw new IllegalArgumentException("The first step of the release ladder must be between 1 and 60000 ms: " + firstMs);
        }
        this.firstNanos = firstMs * 1_000_000L;
    }

    /** The step an answer whose work took {@code elapsedNanos} is released at, from its start; past the last step, the elapsed time itself. */
    public long releaseAfterNanos(long elapsedNanos) {
        for (int k = 0; k < STEPS; k++) {
            long step = firstNanos << k;
            if (step >= elapsedNanos) {
                return step;
            }
        }
        return elapsedNanos;
    }

    /** The last step, in nanoseconds. */
    public long lastNanos() {
        return firstNanos << (STEPS - 1);
    }

    /**
     * Waits until {@code startNanos} ({@link System#nanoTime()} at the answer's start) plus the step its work reached. An interrupt (shutdown)
     * ends the wait and keeps the thread's interrupt flag.
     */
    public void awaitRelease(long startNanos) {
        long deadline = startNanos + releaseAfterNanos(System.nanoTime() - startNanos);
        for (long left = deadline - System.nanoTime(); left > 0; left = deadline - System.nanoTime()) {
            LockSupport.parkNanos(left);
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
        }
    }
}
