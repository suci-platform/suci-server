// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed.hosted;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.embed.Embedder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The canary's comparison and storage, the rate gate's reserved fifth for queries, and the owner's signed allowance for an external embedder. */
class CanaryAndRateGateTest {

    static List<float[]> vectors(int dims, double tilt) {
        List<float[]> out = new ArrayList<>();
        for (int k = 0; k < 8; k++) {
            float[] v = new float[dims];
            v[k] = 1;
            v[(k + 1) % dims] = (float) tilt;
            out.add(v);
        }
        return out;
    }

    @Test
    void theCanaryRoundTripsAndToleratesOnlyTheSmallestDrift() {
        List<float[]> stored = vectors(128, 0);
        List<float[]> back = Canary.parse(Canary.json(stored), 128);
        for (int k = 0; k < 8; k++) {
            assertArrayEquals(stored.get(k), back.get(k));
        }
        assertEquals(1.0, Canary.least(stored, stored), 1e-12);
        assertTrue(Canary.least(stored, vectors(128, 0.01)) >= Canary.LEAST, "a tiny wobble of a hosted model passes");
        assertTrue(Canary.least(stored, vectors(128, 0.2)) < Canary.LEAST, "a changed model does not");
        assertEquals(-1, Canary.least(stored, vectors(256, 0)), "another size is never the same model");
        assertEquals(-1, Canary.least(stored, stored.subList(0, 7)));
        assertThrows(IllegalArgumentException.class, () -> Canary.parse(Canary.json(stored), 256));
        assertThrows(IllegalArgumentException.class, () -> Canary.parse("[[1]]", 1));
        assertThrows(IllegalArgumentException.class, () -> Canary.parse(null, 128));
        assertEquals(8, Canary.SENTENCES.size());
    }

    @Test
    void passagesNeverTakeTheFifthKeptForQueries() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-30T10:00:00Z"));
        RateGate g = new RateGate(new RateGate.Caps(10, 1_000, 0), now::get);
        for (int i = 0; i < 8; i++) {
            g.take(Embedder.Kind.PASSAGE, 10);
        }
        Embedder.Unavailable full = assertThrows(Embedder.Unavailable.class, () -> g.take(Embedder.Kind.PASSAGE, 10));
        assertEquals(Duration.ofMinutes(1), full.retryAfter(), "the wait is until the minute opens again");
        g.take(Embedder.Kind.QUERY, 10);
        g.take(Embedder.Kind.QUERY, 10);
        assertThrows(Embedder.Unavailable.class, () -> g.take(Embedder.Kind.QUERY, 10), "the cap itself holds for queries too");
        now.set(now.get().plusSeconds(60));
        g.take(Embedder.Kind.PASSAGE, 10);
    }

    @Test
    void tokensAreCappedAndSettledWithTheProvidersCount() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-30T23:50:00Z"));
        InstantSource clock = now::get;
        RateGate g = new RateGate(new RateGate.Caps(1_000, 100, 150), clock);
        g.take(Embedder.Kind.PASSAGE, 80);
        assertThrows(Embedder.Unavailable.class, () -> g.take(Embedder.Kind.PASSAGE, 1));
        g.settle(80, 40);
        g.take(Embedder.Kind.PASSAGE, 40);
        assertThrows(Embedder.Refused.class, () -> g.take(Embedder.Kind.PASSAGE, 81), "one request larger than the share can never pass");
        now.set(now.get().plusSeconds(61));
        g.take(Embedder.Kind.PASSAGE, 40);
        Embedder.Unavailable day = assertThrows(Embedder.Unavailable.class, () -> g.take(Embedder.Kind.PASSAGE, 1));
        assertNotNull(day.retryAfter());
        assertEquals(Duration.ofSeconds(10 * 60 - 61), day.retryAfter(), "the wait is until the UTC day turns");
        assertEquals(4, RateGate.estimate(10, 1));
        assertEquals(3, RateGate.estimate(0, 3), "at least one token a text");
    }

    @TempDir
    Path dir;

    @Test
    void anExternalEmbedderNeedsTheOwnersSignatureOverItsHostResidencyAndIdentity() throws Exception {
        KeyPair owner = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Path pub = Files.writeString(dir.resolve("owner.pem"), "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder().encodeToString(owner.getPublic()
                .getEncoded()) + "\n-----END PUBLIC KEY-----\n", StandardCharsets.US_ASCII);
        String sha = "a".repeat(64), other = "b".repeat(64);
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(owner.getPrivate());
        s.update(EmbedAllowance.statement("api.example.com", "external", sha).getBytes(StandardCharsets.UTF_8));
        String sig = Base64.getEncoder().encodeToString(s.sign());

        assertNull(EmbedAllowance.refusal(true, sig, pub, "api.example.com", "external", sha));
        assertNull(EmbedAllowance.refusal(true, "bm90LWEtc2lnbmF0dXJl, " + sig, pub, "api.example.com", "external", sha), "one of several is enough");
        for (String refusal : new String[] {
            EmbedAllowance.refusal(false, sig, pub, "api.example.com", "external", sha),
            EmbedAllowance.refusal(true, null, pub, "api.example.com", "external", sha),
            EmbedAllowance.refusal(true, sig, pub, "other.example.com", "external", sha),
            EmbedAllowance.refusal(true, sig, pub, "api.example.com", "external", other),
            EmbedAllowance.refusal(true, sig, dir.resolve("missing.pem"), "api.example.com", "external", sha)}) {
            assertNotNull(refusal);
            assertTrue(refusal.endsWith(".") && !refusal.contains(sig), refusal);
        }
    }
}
