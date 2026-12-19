// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import com.ash.suci.ml.v1.EntitiesRequest;
import com.ash.suci.ml.v1.EntitiesResponse;
import com.ash.suci.ml.v1.ExtractGrpc;
import com.ash.suci.ml.v1.InfoRequest;
import com.ash.suci.ml.v1.InfoResponse;
import com.ash.suci.ml.v1.Passage;
import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * The gRPC client of the ML worker's {@code Extract} service. Every call has a deadline; a call that the worker could not answer now
 * (unavailable, deadline, overloaded) is tried again after a growing pause, up to {@code attempts}, and then reported as
 * {@link Unavailable}, which the Dock's own retry takes over. A refusal that no retry changes (a pinned model that is not the one running, a
 * request the worker finds malformed) is {@link Refused}. At most {@code concurrency} calls are in flight from this node, whatever the
 * Dock's own worker count.
 */
public final class Tier2Client implements AutoCloseable {

    /** The worker cannot be reached or did not answer in time: the step is tried again later. */
    public static final class Unavailable extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Unavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The worker refused the request, and asking again will not change it: the Edition's acquisition fails. */
    public static final class Refused extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Refused(String message) {
            super(message);
        }
    }

    private final ManagedChannel channel;
    private final ExtractGrpc.ExtractBlockingStub stub;
    private final Semaphore slots;
    private final java.time.Duration deadline;
    private final int attempts;
    private final java.time.Duration backoff;

    public Tier2Client(ManagedChannel channel, int concurrency, java.time.Duration deadline, int attempts, java.time.Duration backoff) {
        this.channel = channel;
        this.stub = ExtractGrpc.newBlockingStub(channel);
        this.slots = new Semaphore(concurrency, true);
        this.deadline = deadline;
        this.attempts = attempts;
        this.backoff = backoff;
    }

    /** To {@code host:port}, in plain text. */
    public static Tier2Client connect(Tier2Settings s) {
        return new Tier2Client(NettyChannelBuilder.forTarget(s.endpoint()).usePlaintext().build(), s.concurrency(), s.deadline(), s.attempts(),
                s.backoff());
    }

    public InfoResponse info() {
        return call(() -> stub.withDeadlineAfter(deadline.toMillis(), TimeUnit.MILLISECONDS).info(InfoRequest.getDefaultInstance()));
    }

    /** The entities of each passage, in order ({@code results} of the answer). {@code modelSha256}: the pin (empty: none). */
    public EntitiesResponse entities(List<Passage> passages, List<String> labels, double threshold, String modelSha256) {
        EntitiesRequest req = EntitiesRequest.newBuilder().addAllPassages(passages).addAllLabels(labels).setThreshold((float) threshold)
                .setModelSha256(modelSha256 == null ? "" : modelSha256).build();
        EntitiesResponse r = call(() -> stub.withDeadlineAfter(deadline.toMillis(), TimeUnit.MILLISECONDS).entities(req));
        if (r.getResultsCount() != passages.size()) {
            throw new Unavailable("the worker answered " + r.getResultsCount() + " passages for " + passages.size(), null);
        }
        return r;
    }

    private <T> T call(java.util.function.Supplier<T> rpc) {
        StatusRuntimeException last = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                slots.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Unavailable("interrupted while waiting for the worker", e);
            }
            try {
                return rpc.get();
            } catch (StatusRuntimeException e) {
                switch (e.getStatus().getCode()) {
                    case FAILED_PRECONDITION, INVALID_ARGUMENT, UNIMPLEMENTED, PERMISSION_DENIED, UNAUTHENTICATED ->
                        throw new Refused("the ML worker refused the request: " + e.getStatus().getDescription());
                    default -> last = e;
                }
            } finally {
                slots.release();
            }
            if (attempt < attempts) {
                pause(attempt);
            }
        }
        throw new Unavailable("the ML worker did not answer after " + attempts + " tries: " + last.getStatus().getCode(), last);
    }

    private void pause(int attempt) {
        try {
            Thread.sleep(Math.min(5_000L, backoff.toMillis() << Math.min(attempt - 1, 5)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable("interrupted while waiting to ask the worker again", e);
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
