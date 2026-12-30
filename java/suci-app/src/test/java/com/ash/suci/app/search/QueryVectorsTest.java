// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.embed.Embedder;
import com.ash.suci.persistence.PgVectors;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** A query's vector through the seam (S11 §5), against a stand-in embedder: the format PostgreSQL reads, and a pause after a failure. */
class QueryVectorsTest {

    static final PgVectors.Model MODEL = new PgVectors.Model("multilingual-e5-small", "a".repeat(64), 3);

    static final class Fake implements Embedder {
        final AtomicInteger calls = new AtomicInteger();
        volatile boolean down, usable = true;
        Kind kind;

        @Override
        public Answer embed(List<Text> texts, Kind kind, Pin pin) {
            calls.incrementAndGet();
            this.kind = kind;
            if (down) {
                throw new Unavailable("The embedding model is still loading.");
            }
            return new Answer(List.of(new float[] {0.6f, 0.0f, 0.8f}), 0, 0, new Facts("in-server", pin.sha256(), java.util.Map.of()));
        }

        @Override
        public Info info() {
            return new Info("in-server", "local", 1, false);
        }

        @Override
        public boolean usable() {
            return usable;
        }

        @Override
        public void close() {
        }
    }

    @Test
    void aQueryIsEmbeddedAsAQueryAndWrittenAsPostgreSqlReadsIt() {
        Fake e = new Fake();
        QueryVectors q = new QueryVectors(e, false);
        assertTrue(q.on());
        assertEquals(Optional.of("[0.6, 0.0, 0.8]"), q.of("limits", MODEL));
        assertEquals(Embedder.Kind.QUERY, e.kind);
        e.usable = false;
        assertFalse(q.on(), "a model that failed to load: words alone");
    }

    @Test
    void afterAFailureTheEmbedderIsLeftAloneForAWhile() {
        Fake e = new Fake();
        e.down = true;
        QueryVectors q = new QueryVectors(e, false);
        assertEquals(Optional.empty(), q.of("limits", MODEL));
        e.down = false;
        assertEquals(Optional.empty(), q.of("limits", MODEL));
        assertEquals(1, e.calls.get(), "not asked again during the pause");
    }

    @Test
    void offMeansNoEmbedder() {
        EmbedSettings off = EmbedSettings.from(java.util.Map.of("suci.search.embed.mode", "off")::get);
        QueryVectors q = new QueryVectors(new NodeEmbedders(off, null, null, null, null, new EmbedStatus("off"), null, false, "n"));
        assertFalse(q.on());
        assertEquals(Optional.empty(), q.of("x", MODEL));
        q.close();
    }
}
