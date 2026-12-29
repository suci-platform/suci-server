// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.write.OutboxOnlyWriter;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphCapabilities;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphPosition;
import com.ash.suci.graph.spi.GraphReader;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.GraphStore;
import com.ash.suci.graph.spi.GraphWriter;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.graph.spi.Solutions;
import com.ash.suci.graph.spi.TransactionalGraphWriter;
import com.ash.suci.query.ScopedGraphReader;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The node's one graph store (Sprint 12 foundation): an external store is opened once and shared by the Dock's writer, the query surface and
 * the relay; the Dock writes the registry and the outbox only; reads go through the scoped reader; a store in the catalogue's transaction keeps
 * its own writer and reader and leaves the relay nothing to do.
 */
class GraphStoresExternalTest {

    private static final SuciConfig.Graph CONFIG = new SuciConfig.Graph("fake", null, Map.of());

    @Test
    void anExternalStoreIsOpenedOnceAndSharedByTheDockTheQueriesAndTheRelay() {
        AtomicInteger opened = new AtomicInteger();
        FakeStore store = new FakeStore(false);
        try (GraphStores stores = new GraphStores(() -> null, CONFIG, null, () -> {
            opened.incrementAndGet();
            return store;
        })) {
            assertInstanceOf(OutboxOnlyWriter.class, stores.writer(), "the registry and the outbox; the relay carries the change");
            assertInstanceOf(ScopedGraphReader.class, stores.reader(), "never the plugin's reader itself");
            assertSame(store.writer, stores.relayWriter(), "the relay applies with the same store's writer");
            assertSame(stores.writer(), stores.writer());
            assertSame(stores.reader(), stores.reader());
            assertEquals(1, opened.get(), "one store instance per node");
        }
        assertEquals(1, store.closed.get());
    }

    @Test
    void aStoreInTheCatalogueTransactionKeepsItsOwnWriterAndLeavesTheRelayNothing() {
        FakeStore store = new FakeStore(true);
        try (GraphStores stores = new GraphStores(() -> null, CONFIG, null, () -> store)) {
            assertSame(store.writer, stores.writer());
            assertSame(store.reader, stores.reader());
            assertNull(stores.relayWriter());
        }
    }

    @Test
    void aWriterGivenToTheServerWinsAndOpensNothing() {
        TransactionalGraphWriter given = new FakeStore(true).writer;
        try (GraphStores stores = new GraphStores(() -> given, CONFIG, null, () -> {
            throw new AssertionError("not opened");
        })) {
            assertSame(given, stores.writer());
        }
    }

    @Test
    void aStoreThatClaimsTheCatalogueTransactionButCannotWriteInItIsRefused() {
        FakeStore store = new FakeStore(true) {
            @Override
            public GraphWriter writer() {
                return (changes, upTo, token) -> upTo;
            }
        };
        try (GraphStores stores = new GraphStores(() -> null, CONFIG, null, () -> store)) {
            assertThrows(IllegalStateException.class, stores::writer);
            assertEquals(1, store.closed.get(), "the store it opened is closed again");
        }
    }

    /** A store with no data: what GraphStores builds around it is the subject here. */
    private static class FakeStore implements GraphStore {
        final boolean sameTransaction;
        final AtomicInteger closed = new AtomicInteger();
        final TransactionalGraphWriter writer = new TransactionalGraphWriter() {
            @Override
            public GraphPosition apply(Connection c, List<GraphChange> changes) {
                return GraphPosition.ZERO;
            }

            @Override
            public GraphPosition apply(List<GraphChange> changes, GraphPosition upTo, long fencingToken) {
                return upTo;
            }
        };
        final GraphReader reader = new GraphReader() {
            @Override
            public Solutions select(QueryPlan plan, GraphScope scope, QueryLimits limits) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean ask(QueryPlan plan, GraphScope scope, QueryLimits limits) {
                return false;
            }

            @Override
            public Stream<Quad> graph(Term.Iri graph, GraphScope scope) {
                return Stream.empty();
            }
        };

        FakeStore(boolean sameTransaction) {
            this.sameTransaction = sameTransaction;
        }

        @Override
        public String provider() {
            return "fake";
        }

        @Override
        public GraphCapabilities capabilities() {
            return new GraphCapabilities(sameTransaction, false, false, 0, false, 2_000, Set.of());
        }

        @Override
        public GraphReader reader() {
            return reader;
        }

        @Override
        public GraphWriter writer() {
            return writer;
        }

        @Override
        public GraphPosition position() {
            return GraphPosition.ZERO;
        }

        @Override
        public void clear(String confirm) {
        }

        @Override
        public boolean healthy() {
            return true;
        }

        @Override
        public void close() {
            closed.incrementAndGet();
        }
    }
}
