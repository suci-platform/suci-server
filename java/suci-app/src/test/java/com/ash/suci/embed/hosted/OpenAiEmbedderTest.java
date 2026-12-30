// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed.hosted;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.search.FakeEmbeddingsServer;
import com.ash.suci.app.search.FakeEmbeddingsServer.Step;
import com.ash.suci.embed.Embedder;
import com.ash.suci.hosted.HostedHttp;
import com.ash.suci.hosted.HostedSettings;
import com.ash.suci.hosted.Secret;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The hosted embedder (S15 §1) against {@link FakeEmbeddingsServer} on the loopback address: what is sent and what never is, the vectors kept
 * (put back in order, scaled, rounded, checked against the model's size), retries with Retry-After, the key refused and never shown, a provider's
 * error body never shown, a redirect refused, the circuit, and the canary.
 */
class OpenAiEmbedderTest {

    static final int DIMS = 128;
    static final String KEY = "sk-hosted-embed-key-91c3";
    static final String IDENTITY = "{\"kind\":\"hosted\",\"protocol\":\"openai-embeddings/1\",\"family\":\"fake\",\"model\":\"fake-embed\",\"revision\":\"1\","
            + "\"dimensions\":128,\"sendDimensions\":true,\"maxInputChars\":128}";
    static final ObjectMapper JSON = new ObjectMapper();

    FakeEmbeddingsServer fake;
    final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-30T12:00:00Z"));
    final List<Duration> pauses = new CopyOnWriteArrayList<>();
    final List<String> said = new CopyOnWriteArrayList<>();
    final List<OpenAiEmbedder> open = new ArrayList<>();
    HostedIdentity identity;
    Embedder.Pin pin;

    @BeforeEach
    void start() throws Exception {
        fake = new FakeEmbeddingsServer(DIMS);
        identity = HostedIdentity.parse(IDENTITY);
        pin = new Embedder.Pin("fake-embed-1", identity.sha256(), DIMS);
    }

    @AfterEach
    void stop() {
        open.forEach(OpenAiEmbedder::close);
        fake.close();
    }

    OpenAiEmbedder embedder(String base, int maxBatch, int attempts) throws Exception {
        HostedSettings s = new HostedSettings(URI.create(base + OpenAiEmbedder.DEFAULT_PATH), "local", Secret.of(KEY), "Authorization", null, null, null,
                null);
        OpenAiEmbedder.Events events = new OpenAiEmbedder.Events() {
            @Override
            public void unauthorized(String sentence) {
                said.add("unauthorized: " + sentence);
            }

            @Override
            public void failed(String sentence) {
                said.add("failed: " + sentence);
            }

            @Override
            public void drifted(double least, String sentence) {
                said.add("drifted: " + sentence);
            }

            @Override
            public void verified(double least) {
                said.add("verified");
            }
        };
        OpenAiEmbedder e = new OpenAiEmbedder(HostedHttp.open(s, Duration.ofSeconds(2)), HostedHttp.open(s, Duration.ofSeconds(2)), identity,
                FakeEmbeddingsServer.canary(DIMS), new OpenAiEmbedder.Settings(maxBatch, 100_000, attempts, Duration.ofMillis(200), Duration.ofSeconds(5),
                        RateGate.Caps.DEFAULT), events, now::get, pauses::add);
        open.add(e);
        return e;
    }

    OpenAiEmbedder verified(int maxBatch, int attempts) throws Exception {
        OpenAiEmbedder e = embedder(fake.baseUrl(), maxBatch, attempts);
        assertTrue(e.verify() >= Canary.LEAST);
        fake.clear();
        return e;
    }

    static List<Embedder.Text> texts(String... t) {
        List<Embedder.Text> out = new ArrayList<>();
        for (int i = 0; i < t.length; i++) {
            out.add(new Embedder.Text("chunk-" + (9_000 + i), t[i]));
        }
        return out;
    }

    @Test
    void onlyTheModelTheInputTheFormatAndTheSizeAreSent() throws Exception {
        OpenAiEmbedder e = verified(2, 3);
        Embedder.Answer a = e.embed(texts("Capital ratio", "Liquidity", "x".repeat(200)), Embedder.Kind.PASSAGE, pin);
        assertEquals(2, fake.requests().size(), "at most two texts a request");
        for (FakeEmbeddingsServer.Request r : fake.requests()) {
            JsonNode body = JSON.readTree(r.body());
            List<String> fields = new ArrayList<>();
            for (Iterator<String> it = body.fieldNames(); it.hasNext();) {
                fields.add(it.next());
            }
            assertEquals(List.of("model", "input", "encoding_format", "dimensions"), fields, "nothing else, never user");
            assertEquals("fake-embed", body.get("model").asText());
            assertEquals("float", body.get("encoding_format").asText());
            assertEquals(DIMS, body.get("dimensions").asInt());
            assertFalse(r.all().contains("chunk-900"), "a text's id is never sent");
            assertEquals(List.of("Bearer " + KEY), r.headers().get("Authorization"));
        }
        assertEquals(List.of("Capital ratio", "Liquidity", "x".repeat(128)), fake.embedded(), "cut at maxInputChars");
        assertEquals(1, a.truncated());
        assertArrayEquals(FakeEmbeddingsServer.kept("Capital ratio", DIMS), a.vectors().get(0), "back in order, scaled, rounded");
        assertArrayEquals(FakeEmbeddingsServer.kept("Liquidity", DIMS), a.vectors().get(1));
        assertTrue(a.tokens() > 0, "the provider's count");
        assertEquals("hosted", a.facts().path());
        assertEquals(identity.sha256(), a.facts().sha256());
        assertEquals("127.0.0.1", a.facts().runtime().get("endpointHost"));
        assertEquals(new Embedder.Info("hosted", "local", 2, false), e.info());
    }

    @Test
    void busyAnswersAreTriedAgainAfterTheProvidersWait() throws Exception {
        OpenAiEmbedder e = verified(8, 3);
        fake.then(Step.busy(429, "2"), Step.busy(503, null));
        Embedder.Answer a = e.embed(texts("Large exposures"), Embedder.Kind.PASSAGE, pin);
        assertEquals(1, a.vectors().size());
        assertEquals(3, fake.requests().size());
        assertEquals(Duration.ofSeconds(2), pauses.get(0), "Retry-After honoured");
        assertTrue(pauses.get(1).compareTo(Duration.ofMillis(400)) >= 0 && pauses.get(1).compareTo(Duration.ofMillis(500)) <= 0, "then the back-off, doubled");
    }

    @Test
    void afterTheLastAttemptTheJobIsToldHowLongToWait() throws Exception {
        OpenAiEmbedder e = verified(8, 2);
        fake.then(Step.busy(429, "600"), Step.busy(429, "600"));
        Embedder.Unavailable u = assertThrows(Embedder.Unavailable.class, () -> e.embed(texts("a"), Embedder.Kind.PASSAGE, pin));
        assertEquals(Duration.ofSeconds(60), u.retryAfter(), "at most 60 s");
        assertEquals(List.of(Duration.ofSeconds(60)), pauses);
        assertTrue(said.stream().anyMatch(s -> s.startsWith("failed: ")));
    }

    @Test
    void aQueryHasOneAttemptAndNoPause() throws Exception {
        OpenAiEmbedder e = verified(8, 3);
        fake.then(Step.busy(503, "5"));
        Embedder.Unavailable u = assertThrows(Embedder.Unavailable.class, () -> e.embed(texts("q"), Embedder.Kind.QUERY, pin));
        assertEquals(Duration.ofSeconds(5), u.retryAfter());
        assertEquals(1, fake.requests().size());
        assertEquals(List.of(), pauses);
        assertEquals(1, e.embed(texts("q"), Embedder.Kind.QUERY, pin).vectors().size());
    }

    @Test
    void aRefusedKeyIsReportedOnceAndNothingIsSentForFiveMinutes() throws Exception {
        OpenAiEmbedder e = verified(8, 3);
        fake.then(Step.status(401));
        Embedder.Unavailable u = assertThrows(Embedder.Unavailable.class, () -> e.embed(texts("a"), Embedder.Kind.PASSAGE, pin));
        assertEquals(Duration.ofMinutes(5), u.retryAfter());
        assertEquals(1, fake.requests().size(), "never retried in a loop");
        assertThrows(Embedder.Unavailable.class, () -> e.embed(texts("a"), Embedder.Kind.PASSAGE, pin));
        assertThrows(Embedder.Unavailable.class, () -> e.embed(texts("q"), Embedder.Kind.QUERY, pin));
        assertEquals(1, fake.requests().size(), "nothing sent during the pause");
        assertEquals(1, said.stream().filter(s -> s.startsWith("unauthorized: ")).count(), "one report, not one per call");
        assertNotNull(e.problem());
        now.set(now.get().plus(Duration.ofMinutes(5)));
        assertEquals(1, e.embed(texts("a"), Embedder.Kind.PASSAGE, pin).vectors().size(), "asked again after the pause");
    }

    @Test
    void theKeyAndTheProvidersBodyAreInNoSentenceNoFactAndNoPrint() throws Exception {
        OpenAiEmbedder e = verified(8, 1);
        String passage = "Confidential passage about the Rates desk";
        List<String> seen = new ArrayList<>();
        for (Step s : List.of(Step.echo(), Step.status(401))) {
            now.set(now.get().plus(Duration.ofMinutes(6)));
            fake.then(s);
            RuntimeException x = assertThrows(RuntimeException.class, () -> e.embed(texts(passage), Embedder.Kind.PASSAGE, pin));
            for (Throwable t = x; t != null; t = t.getCause()) {
                seen.add(String.valueOf(t.getMessage()));
            }
        }
        seen.addAll(said);
        seen.add(e.info().toString());
        seen.add(String.valueOf(e.problem()));
        seen.add(e.identity().toString());
        now.set(now.get().plus(Duration.ofMinutes(6)));
        seen.add(e.embed(texts("ok"), Embedder.Kind.PASSAGE, pin).facts().toString());
        for (String s : seen) {
            assertFalse(s.contains(KEY), "the key is not in: " + s);
            assertFalse(s.contains(passage), "the input, echoed by the provider, is not in: " + s);
            assertFalse(s.contains("input too long"), "the provider's body is not in: " + s);
        }
        assertTrue(seen.getFirst().contains("HTTP 400"), seen.getFirst());
    }

    @Test
    void answersThatAreNotTheModelsAreRefusedAndNeverStored() throws Exception {
        OpenAiEmbedder e = verified(8, 3);
        for (Step s : List.of(Step.wrongCount(), Step.wrongSize(), Step.zero())) {
            fake.then(s);
            assertThrows(Embedder.Refused.class, () -> e.embed(texts("a", "b"), Embedder.Kind.PASSAGE, pin), s.what());
        }
        Embedder.Pin other = new Embedder.Pin("another", "b".repeat(64), DIMS);
        int before = fake.requests().size();
        assertThrows(Embedder.Refused.class, () -> e.embed(texts("a"), Embedder.Kind.PASSAGE, other));
        assertThrows(Embedder.Refused.class, () -> e.embed(texts("a"), Embedder.Kind.PASSAGE, new Embedder.Pin("x", identity.sha256(), 384)));
        assertEquals(before, fake.requests().size(), "another model's pin sends nothing");
    }

    @Test
    void aRedirectIsRefusedAndNothingGoesWhereItPoints() throws Exception {
        try (FakeEmbeddingsServer elsewhere = new FakeEmbeddingsServer(DIMS)) {
            OpenAiEmbedder e = verified(8, 3);
            fake.then(Step.redirect(elsewhere.baseUrl() + "/v1/embeddings"));
            assertThrows(Embedder.Refused.class, () -> e.embed(texts("a"), Embedder.Kind.PASSAGE, pin));
            assertEquals(List.of(), elsewhere.requests());
        }
    }

    @Test
    void fivePassageCallsFailingInARowPauseThePassagePath() throws Exception {
        OpenAiEmbedder e = verified(8, 1);
        for (int i = 0; i < 5; i++) {
            fake.then(Step.status(500));
            assertThrows(Embedder.Unavailable.class, () -> e.embed(texts("a"), Embedder.Kind.PASSAGE, pin));
        }
        Embedder.Unavailable open = assertThrows(Embedder.Unavailable.class, () -> e.embed(texts("a"), Embedder.Kind.PASSAGE, pin));
        assertEquals(Duration.ofSeconds(30), open.retryAfter());
        assertEquals(5, fake.requests().size(), "nothing sent while the circuit is open");
        assertEquals(1, e.embed(texts("q"), Embedder.Kind.QUERY, pin).vectors().size(), "queries are not held by the passages' circuit");
        now.set(now.get().plusSeconds(30));
        assertEquals(1, e.embed(texts("a"), Embedder.Kind.PASSAGE, pin).vectors().size());
    }

    @Test
    void aChangedModelBehindTheSameNameStopsTheEmbedder() throws Exception {
        OpenAiEmbedder e = embedder(fake.baseUrl(), 8, 3);
        assertThrows(Embedder.Unavailable.class, () -> e.embed(texts("q"), Embedder.Kind.QUERY, pin), "no query before the first check");
        assertEquals(List.of(), fake.requests());
        assertEquals(1, e.embed(texts("a"), Embedder.Kind.PASSAGE, pin).vectors().size(), "the passage path checks first");
        assertEquals(Canary.SENTENCES, fake.requests().getFirst().inputs());
        now.set(now.get().plus(Duration.ofHours(25)));
        fake.changeModel(true);
        fake.clear();
        Embedder.Unavailable u = assertThrows(Embedder.Unavailable.class, () -> e.embed(texts("a"), Embedder.Kind.PASSAGE, pin));
        assertTrue(u.getMessage().contains("canary"), u.getMessage());
        assertEquals(1, fake.requests().size(), "only the canary was sent; the passage was not");
        assertFalse(e.usable());
        assertTrue(said.stream().anyMatch(s -> s.startsWith("drifted: ")));
        fake.changeModel(false);
        assertThrows(Embedder.Unavailable.class, () -> e.embed(texts("q"), Embedder.Kind.QUERY, pin));
        assertThrows(Embedder.Unavailable.class, e::verify);
        assertEquals(1, fake.requests().size(), "stopped until the next start");
    }

    @Test
    void aProposalTakesTheCanaryTheEmbedderLaterChecks() throws Exception {
        HostedSettings s = new HostedSettings(URI.create(fake.baseUrl() + OpenAiEmbedder.DEFAULT_PATH), "local", Secret.of(KEY), "Authorization", null,
                null, null, null);
        List<float[]> taken = OpenAiEmbedder.takeCanary(s, identity, new OpenAiEmbedder.Settings(8, 100_000, 1, Duration.ofMillis(200),
                Duration.ofSeconds(5), RateGate.Caps.DEFAULT));
        List<float[]> want = FakeEmbeddingsServer.canary(DIMS);
        for (int k = 0; k < want.size(); k++) {
            assertArrayEquals(want.get(k), taken.get(k));
        }
        assertEquals(List.of(Canary.SENTENCES), fake.requests().stream().map(FakeEmbeddingsServer.Request::inputs).toList(), "the sentences and nothing else");
    }
}
