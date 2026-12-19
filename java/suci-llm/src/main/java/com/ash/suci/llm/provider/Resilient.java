// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.provider;

import com.ash.suci.llm.spi.Completion;
import com.ash.suci.llm.spi.CompletionRequest;
import com.ash.suci.llm.spi.LlmProvider;
import com.ash.suci.llm.spi.ProviderException;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Around one provider: a semaphore (at most {@code concurrency} calls in flight from this node), up to {@code attempts} tries with
 * exponential backoff and full jitter, Retry-After honoured (capped by the request timeout), and a circuit breaker. After
 * {@code breakerFailures} failures in a row the breaker opens: calls fail at once, without a network call, until {@code breakerOpen} has
 * passed; then one call is let through, and its result closes or reopens it.
 */
public final class Resilient {

    /** The outcome of the tries: the answer and how many tries it took. */
    public record Answer(Completion completion, int attempts) {
    }

    /** Every try failed (or the breaker is open): the last failure and how many tries were made. */
    public static final class Failed extends Exception {
        private static final long serialVersionUID = 1L;
        private final transient ProviderException last;
        private final int attempts;

        Failed(ProviderException last, int attempts) {
            super(last.getMessage(), last);
            this.last = last;
            this.attempts = attempts;
        }

        public ProviderException last() {
            return last;
        }

        public int attempts() {
            return attempts;
        }
    }

    /** How the tries wait; a test passes one that does not sleep. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(Duration d) throws InterruptedException;
    }

    private final LlmProvider provider;
    private final Semaphore slots;
    private final int attempts;
    private final Duration backoff;
    private final Duration maxWait;
    private final int breakerFailures;
    private final long breakerOpenNanos;
    private final Sleeper sleeper;
    private final LongSupplier nanos;
    private final Duration slotWait;
    private int failures;
    private long openUntil;
    private boolean trial;

    public Resilient(LlmProvider provider, int concurrency, int attempts, Duration backoff, Duration maxWait, int breakerFailures, Duration breakerOpen,
            Sleeper sleeper, LongSupplier nanos) {
        this.provider = provider;
        this.slots = new Semaphore(concurrency, true);
        this.attempts = attempts;
        this.backoff = backoff;
        this.maxWait = maxWait;
        this.breakerFailures = breakerFailures;
        this.breakerOpenNanos = breakerOpen.toNanos();
        this.sleeper = sleeper == null ? d -> Thread.sleep(d.toMillis()) : sleeper;
        this.nanos = nanos == null ? System::nanoTime : nanos;
        this.slotWait = maxWait;
    }

    public LlmProvider provider() {
        return provider;
    }

    public Answer call(CompletionRequest request) throws Failed {
        ProviderException last = null;
        int tried = 0;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            if (!admit()) {
                throw new Failed(last != null ? last : new ProviderException(ProviderException.Kind.UNAVAILABLE,
                        "The provider " + provider.info().name() + " is failing; its circuit breaker is open."), tried);
            }
            boolean got;
            try {
                got = slots.tryAcquire(slotWait.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Failed(new ProviderException(ProviderException.Kind.UNAVAILABLE, "The call was interrupted."), tried);
            }
            if (!got) {
                abandon();
                throw new Failed(new ProviderException(ProviderException.Kind.TIMEOUT,
                        "The provider " + provider.info().name() + " has too many calls in flight."), tried);
            }
            tried++;
            try {
                Completion c = provider.complete(request);
                release(true);
                return new Answer(c, tried);
            } catch (ProviderException e) {
                last = e;
                release(!e.retryable());              // a rejected request says nothing about the provider's health
                if (!e.retryable()) {
                    throw new Failed(e, tried);
                }
            } catch (RuntimeException e) {
                last = new ProviderException(ProviderException.Kind.UNAVAILABLE, "The provider " + provider.info().name() + " failed.", null, e);
                release(false);
            } finally {
                slots.release();
            }
            if (attempt < attempts) {
                pause(attempt, last);
            }
        }
        throw new Failed(last, tried);
    }

    private synchronized boolean admit() {
        if (failures < breakerFailures) {
            return true;
        }
        long now = nanos.getAsLong();
        if (now - openUntil >= 0 && !trial) {
            trial = true;                             // half open: one call decides
            return true;
        }
        return false;
    }

    private synchronized void abandon() {
        trial = false;                                // a full node is not a failing provider
    }

    private synchronized void release(boolean ok) {
        trial = false;
        if (ok) {
            failures = 0;
            return;
        }
        failures++;
        if (failures >= breakerFailures) {
            openUntil = nanos.getAsLong() + breakerOpenNanos;
        }
    }

    /** Whether the breaker is open now (for health). */
    public synchronized boolean open() {
        return failures >= breakerFailures && nanos.getAsLong() - openUntil < 0;
    }

    private void pause(int attempt, ProviderException last) throws Failed {
        long cap = backoff.toMillis() << Math.min(attempt - 1, 10);
        long wait = ThreadLocalRandom.current().nextLong(cap + 1);
        if (last != null && last.retryAfter().isPresent()) {
            wait = Math.max(wait, last.retryAfter().get().toMillis());
        }
        if (wait > maxWait.toMillis()) {
            // the provider asks for a longer pause than a request may take: give up now rather than hold the reservation
            throw new Failed(last, attempt);
        }
        try {
            sleeper.sleep(Duration.ofMillis(wait));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Failed(last, attempt);
        }
    }
}
