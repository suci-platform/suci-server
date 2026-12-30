// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Closing the embedder while an embed is in flight (SIGTERM during ingest): the session is closed only after every lane has ended, never
 * under a running call, and left open when a call outlasts the wait. A stand-in session and a call that ignores interrupts, as
 * {@code OrtSession.run} does, take the model's place.
 */
class OnnxEmbedderCloseTest {

    /** A session stand-in that knows whether a call was still inside it when it was closed. */
    static final class StubSession implements AutoCloseable {
        final AtomicInteger inside = new AtomicInteger();
        final AtomicBoolean closed = new AtomicBoolean();
        volatile boolean closedUnderACall;

        @Override
        public void close() {
            closedUnderACall = inside.get() > 0;
            closed.set(true);
        }

        /** A model call: runs until {@code release}, deaf to interrupts, as a native call is. */
        String run(CountDownLatch entered, CountDownLatch release) {
            inside.incrementAndGet();
            entered.countDown();
            try {
                boolean interrupted = false;
                while (true) {
                    try {
                        if (release.await(30, TimeUnit.SECONDS)) {
                            break;
                        }
                    } catch (InterruptedException e) {
                        interrupted = true;          // a native call does not stop for it
                    }
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
                return "vector";
            } finally {
                inside.decrementAndGet();
            }
        }
    }

    @Test
    void theSessionIsClosedOnlyAfterTheCallInFlightHasEnded() throws Exception {
        EmbedLanes lanes = new EmbedLanes(1, 2);
        StubSession session = new StubSession();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        List<Callable<String>> work = List.of(() -> session.run(entered, release), () -> session.run(new CountDownLatch(1), release),
                () -> "queued behind them");
        CompletableFuture<List<String>> embed = CompletableFuture.supplyAsync(() -> lanes.passages(work));
        assertTrue(entered.await(10, TimeUnit.SECONDS), "an embed is in flight");

        CompletableFuture<Boolean> closing = CompletableFuture.supplyAsync(() -> OnnxEmbedder.closeAfter(lanes, Duration.ofSeconds(30), session));
        Thread.sleep(300);
        assertFalse(closing.isDone(), "close waits for the call");
        assertFalse(session.closed.get(), "the session is not closed under a running call");
        assertThrows(Embedder.Unavailable.class, () -> lanes.query(() -> "x", Duration.ofMillis(200)), "no new work once closing");

        release.countDown();
        assertTrue(closing.get(10, TimeUnit.SECONDS), "both lanes ended in time");
        assertTrue(session.closed.get());
        assertFalse(session.closedUnderACall, "closed only once no call was inside it");
        // the embed itself ends: its running calls answered, the work still queued cancelled, so its caller is never left waiting
        try {
            assertEquals(3, embed.get(10, TimeUnit.SECONDS).size());
        } catch (java.util.concurrent.ExecutionException e) {
            assertTrue(e.getCause() instanceof Embedder.Unavailable, String.valueOf(e.getCause()));
        }
    }

    @Test
    void aCallThatOutlastsTheWaitLeavesTheSessionOpen() throws Exception {
        EmbedLanes lanes = new EmbedLanes(1, 1);
        StubSession session = new StubSession();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        List<Callable<String>> work = List.of(() -> session.run(entered, release));
        CompletableFuture<List<String>> embed = CompletableFuture.supplyAsync(() -> lanes.passages(work));
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        try {
            assertFalse(OnnxEmbedder.closeAfter(lanes, Duration.ofMillis(300), session), "the lane did not end in time");
            assertFalse(session.closed.get(), "left open rather than freed under the call");
        } finally {
            release.countDown();
            embed.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void closingIdleLanesClosesTheSessionAtOnce() {
        StubSession session = new StubSession();
        assertTrue(OnnxEmbedder.closeAfter(new EmbedLanes(1, 1), Duration.ofSeconds(30), session));
        assertTrue(session.closed.get());
        assertTrue(OnnxEmbedder.closeAfter(new EmbedLanes(1, 1), Duration.ofSeconds(30), null), "no model loaded: nothing to close");
    }
}
