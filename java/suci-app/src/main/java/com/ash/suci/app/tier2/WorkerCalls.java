// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** How every client here calls an ML worker: a bounded number of calls at once, tried again after growing pauses, unless it was refused. */
final class WorkerCalls implements AutoCloseable {

    private final ManagedChannel channel;
    private final Semaphore slots;
    private final int attempts;
    private final Duration backoff;

    WorkerCalls(ManagedChannel channel, int concurrency, int attempts, Duration backoff) {
        this.channel = channel;
        this.slots = new Semaphore(concurrency, true);
        this.attempts = attempts;
        this.backoff = backoff;
    }

    <T> T call(Supplier<T> rpc) {
        StatusRuntimeException last = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                slots.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Tier2Client.Unavailable("interrupted while waiting for the worker", e);
            }
            try {
                return rpc.get();
            } catch (StatusRuntimeException e) {
                switch (e.getStatus().getCode()) {
                    case FAILED_PRECONDITION, INVALID_ARGUMENT, UNIMPLEMENTED, PERMISSION_DENIED, UNAUTHENTICATED ->
                        throw new Tier2Client.Refused("the ML worker refused the request: " + e.getStatus().getDescription());
                    default -> last = e;
                }
            } finally {
                slots.release();
            }
            if (attempt < attempts) {
                pause(attempt);
            }
        }
        throw new Tier2Client.Unavailable("the ML worker did not answer after " + attempts + " tries: " + last.getStatus().getCode(), last);
    }

    private void pause(int attempt) {
        try {
            Thread.sleep(Math.min(5_000L, backoff.toMillis() << Math.min(attempt - 1, 5)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Tier2Client.Unavailable("interrupted while waiting to ask the worker again", e);
        }
    }

    @Override
    public void close() {
        channel.shutdown();
        try {
            if (!channel.awaitTermination(5, TimeUnit.SECONDS)) {
                channel.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            channel.shutdownNow();
        }
    }
}
