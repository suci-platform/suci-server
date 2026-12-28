// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The two lanes (S11 §6), with a stand-in for the session: queries are served while every passage thread is busy; passages never take a query thread. */
class EmbedLanesTest {

    @Test
    void queriesAreServedWhileEveryPassageThreadIsBusy() throws Exception {
        try (EmbedLanes lanes = new EmbedLanes(2, 3)) {
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger running = new AtomicInteger();
            List<Callable<String>> slow = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                slow.add(() -> {
                    running.incrementAndGet();
                    release.await(30, TimeUnit.SECONDS);
                    running.decrementAndGet();
                    return Thread.currentThread().getName();
                });
            }
            Thread job = Thread.ofPlatform().start(() -> lanes.passages(slow));
            while (running.get() < 3) {
                Thread.sleep(5);
            }
            Thread.sleep(50);
            assertEquals(3, running.get(), "passages use their own pool of 3 and no more");
            long t0 = System.nanoTime();
            String on = lanes.query(() -> Thread.currentThread().getName(), Duration.ofSeconds(3));
            assertTrue(on.startsWith("suci-embed-query-"), on);
            assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(1), "a query does not wait for passages");
            release.countDown();
            job.join();
        }
    }

    @Test
    void aQueryWaitsAtMostItsPatienceForAThread() throws Exception {
        try (EmbedLanes lanes = new EmbedLanes(1, 1)) {
            CountDownLatch release = new CountDownLatch(1);
            Thread busy = Thread.ofPlatform().start(() -> lanes.query(() -> release.await(30, TimeUnit.SECONDS), Duration.ofSeconds(30)));
            Thread.sleep(100);
            long t0 = System.nanoTime();
            assertThrows(Embedder.Unavailable.class, () -> lanes.query(() -> "x", Duration.ofMillis(200)));
            assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(2));
            release.countDown();
            busy.join();
            assertEquals("x", lanes.query(() -> "x", Duration.ofSeconds(1)));
        }
    }

    @Test
    void passagesComeBackInOrderOnPlatformThreads() {
        try (EmbedLanes lanes = new EmbedLanes(1, 4)) {
            List<Callable<Integer>> work = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                int n = i;
                work.add(() -> {
                    assertTrue(!Thread.currentThread().isVirtual());
                    return n;
                });
            }
            List<Integer> out = lanes.passages(work);
            for (int i = 0; i < 50; i++) {
                assertEquals(i, out.get(i));
            }
        }
    }

    @Test
    void anUnloadedEmbedderIsUnavailableWithItsSentence() throws Exception {
        java.nio.file.Path none = java.nio.file.Path.of("target", "no-models-here");
        Embedder.Unavailable u = assertThrows(Embedder.Unavailable.class, () -> OnnxEmbedder.open(new OnnxEmbedder.Settings(none, java.nio.file.Path.of("target", "c"),
                "n", 1, 1, Duration.ofSeconds(1)), new OnnxEmbedder.Pin("multilingual-e5-small", Fixtures.PIN)));
        assertEquals("The embedding model multilingual-e5-small was not loaded: the folder " + none.resolve("multilingual-e5-small") + " does not exist.", u.getMessage());
    }
}
