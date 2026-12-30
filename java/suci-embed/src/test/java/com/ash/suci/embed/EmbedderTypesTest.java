// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * The seam's types (S15 §0, design §1): a pin names its model, its hash and its size; an embedder says how it is reached; facts and answers
 * are one shape for every kind and cannot be changed after the fact; Unavailable may carry the provider's Retry-After; the shared checks; and
 * the in-server embedder's own answers through the new seam (its parity is {@link OnnxParityTest}, unchanged).
 */
class EmbedderTypesTest {

    static final String SHA = "ca456c06b3a9505ddfd9131408916dd79290368331e7d76bb621f1cba6bc8665";

    @Test
    void aPinNamesItsModelItsHashAndItsSize() {
        Embedder.Pin p = new Embedder.Pin("multilingual-e5-small", SHA, 384);
        assertEquals("multilingual-e5-small", p.modelId());
        assertThrows(IllegalArgumentException.class, () -> new Embedder.Pin(" ", SHA, 384));
        assertThrows(IllegalArgumentException.class, () -> new Embedder.Pin(null, SHA, 384));
        assertThrows(IllegalArgumentException.class, () -> new Embedder.Pin("m", SHA.toUpperCase(java.util.Locale.ROOT), 384));
        assertThrows(IllegalArgumentException.class, () -> new Embedder.Pin("m", "abc", 384));
        assertThrows(IllegalArgumentException.class, () -> new Embedder.Pin("m", SHA, 0));
    }

    @Test
    void anEmbedderSaysHowItIsReached() {
        Embedder.Info i = new Embedder.Info("hosted", "bank-cloud", 32, true);
        assertEquals("bank-cloud", i.residency());
        assertThrows(IllegalArgumentException.class, () -> new Embedder.Info("hosted", "cloud", 32, true), "a residency class, nothing else");
        assertThrows(IllegalArgumentException.class, () -> new Embedder.Info("hosted", "local", 0, false));
    }

    @Test
    void factsAndAnswersAreOneShapeAndStayAsTheyWere() {
        Map<String, String> runtime = new HashMap<>(Map.of("protocol", "openai-embeddings/1", "endpointHost", "gw.bank.example", "revision", "1"));
        Embedder.Facts f = new Embedder.Facts("hosted", SHA, runtime);
        runtime.put("revision", "2");
        assertEquals("1", f.runtime().get("revision"), "a copy");
        assertThrows(UnsupportedOperationException.class, () -> f.runtime().put("x", "y"));
        assertEquals(List.of("endpointHost", "protocol", "revision"), List.copyOf(f.runtime().keySet()), "in name order, so a job's detail is stable");
        assertEquals(f.sha256(), f.modelSha256(), "the S11 name still answers");

        List<float[]> vectors = new ArrayList<>(List.of(new float[] {1f}));
        Embedder.Answer a = new Embedder.Answer(vectors, 0, 12, f);
        vectors.add(new float[] {1f});
        assertEquals(1, a.vectors().size(), "a copy");
        assertEquals(12, a.tokens());
        assertThrows(IllegalArgumentException.class, () -> new Embedder.Answer(List.of(), -1, 0, f));
        assertThrows(IllegalArgumentException.class, () -> new Embedder.Answer(List.of(), 0, -1, f));
        assertThrows(NullPointerException.class, () -> new Embedder.Answer(List.of(), 0, 0, null));
    }

    @Test
    void unavailableMayCarryRetryAfter() {
        assertNull(new Embedder.Unavailable("The provider is busy.").retryAfter());
        assertNull(new Embedder.Unavailable("The provider is busy.", new RuntimeException()).retryAfter());
        Embedder.Unavailable u = new Embedder.Unavailable("The provider answered HTTP 429.", Duration.ofSeconds(7));
        assertEquals(Duration.ofSeconds(7), u.retryAfter());
        assertEquals("The provider answered HTTP 429.", u.getMessage());
    }

    @Test
    void theSharedChecksRefuseWhatMustNeverBeStored() {
        float[] unit = {0.6f, 0.8f};
        Embedder.check(List.of(unit), 1, 2, "x");
        assertThrows(Embedder.Refused.class, () -> Embedder.check(List.of(unit), 2, 2, "x"), "a wrong count");
        assertThrows(Embedder.Refused.class, () -> Embedder.check(List.of(unit), 1, 3, "x"), "a wrong size");
        assertThrows(Embedder.Refused.class, () -> Embedder.check(List.of(new float[] {0.6f, 0.6f}), 1, 2, "x"), "not of length one");
        assertThrows(Embedder.Refused.class, () -> Embedder.check(List.of(new float[] {0f, 0f}), 1, 2, "x"), "a zero vector");
        assertThrows(Embedder.Refused.class, () -> Embedder.check(List.of(new float[] {Float.NaN, 1f}), 1, 2, "x"), "NaN");
    }

    @Test
    void theInServerEmbedderIsLocalAndAnswersThroughThePin() throws Exception {
        CountDownLatch failed = new CountDownLatch(1);
        Path none = Path.of("target", "no-models-here");
        OnnxEmbedder e = OnnxEmbedder.start(new OnnxEmbedder.Settings(none, Path.of("target", "c"), "n", 1, 1, Duration.ofSeconds(1)),
                () -> new OnnxEmbedder.Pin("multilingual-e5-small", SHA), new OnnxEmbedder.Outcome() {
                    @Override
                    public void loaded(Embedder.Facts facts, ModelFolder.Ready ready, long millis) {
                    }

                    @Override
                    public void failed(String sentence, Throwable cause) {
                        failed.countDown();
                    }
                });
        try {
            assertEquals(new Embedder.Info("in-server", "local", OnnxEmbedder.MAX_BATCH, false), e.info(), "nothing leaves this server");
            assertTrue(failed.await(30, TimeUnit.SECONDS));
            Embedder.Unavailable u = assertThrows(Embedder.Unavailable.class, () -> e.embed(List.of(new Embedder.Text("q", "x")), Embedder.Kind.QUERY,
                    new Embedder.Pin("multilingual-e5-small", SHA, 384)));
            assertTrue(u.getMessage().startsWith("The embedding model multilingual-e5-small was not loaded"), u.getMessage());
            assertNull(u.retryAfter());
            assertFalse(e.usable());
        } finally {
            e.close();
        }
        Embedder.Facts f = OnnxEmbedder.facts(SHA, "t".repeat(64), "1.32.0", "avx2");
        assertEquals("in-server", f.path());
        assertEquals(Map.of("tokenizerSha256", "t".repeat(64), "onnxruntime", "1.32.0", "graphOptimization", OnnxEmbedder.GRAPH_OPTIMIZATION,
                "intraOpThreads", "1", "pooling", OnnxEmbedder.POOLING, "cpuIsa", "avx2"), f.runtime(), "the facts the embed job records, as S11 did");
    }
}
