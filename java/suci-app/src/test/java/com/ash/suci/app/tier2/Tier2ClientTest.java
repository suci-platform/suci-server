// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.tier2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.ml.v1.Passage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class Tier2ClientTest {

    static Tier2Client client(FakeExtractServer s, int concurrency, Duration deadline, int attempts) {
        return new Tier2Client(io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder.forAddress("127.0.0.1", s.port()).usePlaintext().build(),
                concurrency, deadline, attempts, Duration.ofMillis(10));
    }

    static List<Passage> one(String text) {
        return List.of(Passage.newBuilder().setId("0").setText(text).build());
    }

    @Test
    void anUnavailableWorkerIsAskedAgainAndThenAnswers() throws Exception {
        try (FakeExtractServer s = new FakeExtractServer().start(0); Tier2Client c = client(s, 2, Duration.ofSeconds(5), 4)) {
            s.failNext.set(2);
            var r = c.entities(one("Deutsche Bank AG is in Frankfurt."), List.of("organisation", "location"), 0.5, "");
            assertEquals(2, r.getResults(0).getEntitiesCount());
            assertEquals(3, s.calls.get(), "two failures, then the answer");
        }
    }

    @Test
    void aWorkerThatStaysDownIsReportedUnavailableAfterTheTries() throws Exception {
        try (FakeExtractServer s = new FakeExtractServer().start(0); Tier2Client c = client(s, 2, Duration.ofSeconds(5), 3)) {
            s.failNext.set(100);
            var e = assertThrows(Tier2Client.Unavailable.class, () -> c.entities(one("x"), List.of("person"), 0.5, ""));
            assertTrue(e.getMessage().contains("3 tries"), e.getMessage());
            assertEquals(3, s.calls.get());
        }
    }

    @Test
    void aDeadlineThatPassesIsUnavailableNotRefused() throws Exception {
        try (FakeExtractServer s = new FakeExtractServer().start(0); Tier2Client c = client(s, 2, Duration.ofMillis(150), 2)) {
            s.delayMillis = 600;
            assertThrows(Tier2Client.Unavailable.class, () -> c.entities(one("x"), List.of("person"), 0.5, ""));
        }
    }

    @Test
    void aPinnedModelThatIsNotTheOneRunningIsRefusedAtOnce() throws Exception {
        try (FakeExtractServer s = new FakeExtractServer().start(0); Tier2Client c = client(s, 2, Duration.ofSeconds(5), 3)) {
            var e = assertThrows(Tier2Client.Refused.class, () -> c.entities(one("x"), List.of("person"), 0.5, "c".repeat(64)));
            assertTrue(e.getMessage().contains("not the pinned model"), e.getMessage());
            assertEquals(1, s.calls.get(), "a refusal is not asked again");
        }
    }

    @Test
    void noMoreCallsAreInFlightThanTheLimit() throws Exception {
        try (FakeExtractServer s = new FakeExtractServer().start(0); Tier2Client c = client(s, 2, Duration.ofSeconds(10), 1);
                ExecutorService pool = Executors.newFixedThreadPool(8)) {
            s.delayMillis = 80;
            List<Future<?>> all = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                all.add(pool.submit(() -> c.entities(one("Frankfurt"), List.of("location"), 0.5, "")));
            }
            for (Future<?> f : all) {
                f.get();
            }
            assertEquals(2, s.maxInFlight.get(), "the limit is reached and never passed");
        }
    }

    @Test
    void infoNamesTheRuntime() throws Exception {
        try (FakeExtractServer s = new FakeExtractServer().start(0); Tier2Client c = client(s, 1, Duration.ofSeconds(5), 1)) {
            var i = c.info();
            assertEquals(FakeExtractServer.MODEL, i.getRuntime().getModelSha256());
            assertEquals(384, i.getMaxTokens());
        }
    }
}
