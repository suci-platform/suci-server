// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.embed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.hosted.Residencies;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * What every {@link Embedder} keeps, whichever kind it is (S15, one abstraction): extend it with a usable embedder and the pin of the model it
 * runs. One unit vector of the pinned size per text, in order; facts that name the pinned model and the embedder's path; another model or
 * another size refused, never answered; counts that are not negative; a well-formed {@link Embedder.Info}. The hosted embedder's test runs it
 * against its fake server; {@link ToyEmbedderContractTest} proves the kit itself.
 */
abstract class EmbedderContract {

    /** A usable embedder, made for one test and closed after it. */
    protected abstract Embedder embedder();

    /** The model it runs. */
    protected abstract Embedder.Pin pin();

    private Embedder embedder;

    @BeforeEach
    void open() {
        embedder = embedder();
    }

    @AfterEach
    void close() {
        embedder.close();
    }

    static List<Embedder.Text> texts(int n) {
        List<Embedder.Text> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            out.add(new Embedder.Text(String.valueOf(i), "Liquidity coverage is reviewed each quarter, item " + i + "."));
        }
        return out;
    }

    @Test
    void oneUnitVectorOfThePinnedSizePerTextInOrder() {
        for (Embedder.Kind kind : Embedder.Kind.values()) {
            List<Embedder.Text> in = texts(3);
            Embedder.Answer a = embedder.embed(in, kind, pin());
            assertEquals(3, a.vectors().size(), kind.name());
            Embedder.check(a.vectors(), 3, pin().dimensions(), "the embedder under test");
            Embedder.Answer again = embedder.embed(List.of(in.get(1)), kind, pin());
            double cosine = 0;
            for (int d = 0; d < pin().dimensions(); d++) {
                cosine += (double) a.vectors().get(1)[d] * again.vectors().getFirst()[d];
            }
            assertTrue(cosine > 0.999, kind + ": the second vector is the second text's, alone or in a batch: " + cosine);
        }
    }

    @Test
    void theFactsNameThePinnedModelAndThePath() {
        Embedder.Answer a = embedder.embed(texts(1), Embedder.Kind.PASSAGE, pin());
        assertEquals(pin().sha256(), a.facts().sha256());
        assertEquals(embedder.info().path(), a.facts().path());
        assertNotNull(a.facts().runtime());
        assertTrue(a.truncated() >= 0 && a.tokens() >= 0);
    }

    @Test
    void anotherModelOrAnotherSizeIsRefusedNeverAnswered() {
        Embedder.Pin other = new Embedder.Pin(pin().modelId(), pin().sha256().startsWith("0") ? "1".repeat(64) : "0".repeat(64), pin().dimensions());
        assertThrows(Embedder.Refused.class, () -> embedder.embed(texts(1), Embedder.Kind.QUERY, other));
        Embedder.Pin bigger = new Embedder.Pin(pin().modelId(), pin().sha256(), pin().dimensions() + 1);
        assertThrows(Embedder.Refused.class, () -> embedder.embed(texts(1), Embedder.Kind.QUERY, bigger));
    }

    @Test
    void itSaysHowItIsReached() {
        Embedder.Info info = embedder.info();
        assertTrue(Residencies.ALL.contains(info.residency()), info.residency());
        assertTrue(info.maxBatch() >= 1);
        assertTrue(List.of("in-server", "worker", "hosted").contains(info.path()), info.path());
        assertTrue(embedder.usable());
        assertEquals(Math.min(info.maxBatch(), 8), embedder.embed(texts(Math.min(info.maxBatch(), 8)), Embedder.Kind.PASSAGE, pin()).vectors().size());
    }
}
