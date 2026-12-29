// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.graph.pg.PgGraphScopes;
import com.ash.suci.graph.pg.write.OutboxOnlyWriter;
import com.ash.suci.graph.spi.GraphCapabilities;
import com.ash.suci.graph.spi.GraphPosition;
import com.ash.suci.graph.spi.GraphProvider;
import com.ash.suci.graph.spi.GraphProviders;
import com.ash.suci.graph.spi.GraphReader;
import com.ash.suci.graph.spi.GraphStore;
import com.ash.suci.graph.spi.GraphWriter;
import com.ash.suci.graph.spi.TransactionalGraphWriter;
import com.ash.suci.query.ScopedGraphReader;
import com.ash.suci.query.ValuesScopeRewriter;
import java.nio.file.Path;
import java.util.function.Supplier;
import javax.sql.DataSource;

/**
 * The node's graph store (Sprint 9; it replaces the Dock's own): the provider named in {@code suci.yaml} ({@code graph.provider}), found
 * with {@link GraphProviders} (only the plugin {@code graph.plugin-sha256} pins, when set) and opened on first use, so a node starts even
 * while its store is unreachable (the Dock's graph step and a query retry or fail then, not the start). Everything that reads or writes the
 * graph goes through here, and so does the relay: one store instance per node (Sprint 12).
 *
 * <p><b>Writes.</b> The Dock's writer writes inside the caller's transaction (a step's own, never the lake's group commit), so a graph, its
 * outbox row and its step row commit together. For a store in the catalogue's own database that is the provider's writer. For an external
 * store ({@code sameTransactionAsCatalog} false) it is the {@link OutboxOnlyWriter}: the registry and the outbox only, and the relay
 * ({@link #relayWriter}) carries each change to the store. A {@link TransactionalGraphWriter} given to the server (tests) is used in place of
 * either.
 *
 * <p><b>Reads.</b> An external store is read only through a {@link ScopedGraphReader}: the catalogue expands each scope into graphs and
 * the plan is rewritten to them, so the store never sees a subtree rule.
 */
public final class GraphStores implements AutoCloseable {

    private final Supplier<TransactionalGraphWriter> given;
    private final SuciConfig.Graph config;
    private final DataSource catalog;
    private final Supplier<GraphStore> opener;
    // opened once, on first use, under this object's lock; the readers and writers built from it are kept beside it
    private GraphStore opened;
    private GraphReader reader;
    private TransactionalGraphWriter writer;

    public GraphStores(Supplier<TransactionalGraphWriter> given, SuciConfig.Graph config, DataSource catalog) {
        this(given, config, catalog, () -> {
            GraphProvider p = GraphProviders.named(config.provider(), config.pluginsDir() == null ? null : Path.of(config.pluginsDir()),
                    config.pluginSha256());
            return p.open(config.options(), catalog);
        });
    }

    /** With the store opened by {@code opener} (tests: a store that is not a provider's). */
    GraphStores(Supplier<TransactionalGraphWriter> given, SuciConfig.Graph config, DataSource catalog, Supplier<GraphStore> opener) {
        this.given = given;
        this.config = config;
        this.catalog = catalog;
        this.opener = opener;
    }

    /** The writer that writes inside the caller's transaction. */
    public TransactionalGraphWriter writer() {
        TransactionalGraphWriter w = given.get();
        if (w != null) {
            return w;
        }
        synchronized (this) {
            store();
            return writer;
        }
    }

    /** The reader; every call takes a scope, and the store reads nothing outside it. */
    public synchronized GraphReader reader() {
        store();
        return reader;
    }

    /** What the store can do: the compiler and the scope expansion adapt to it. */
    public GraphCapabilities capabilities() {
        return store().capabilities();
    }

    /**
     * The writer the graph outbox relay applies changes with: the external store's own, on this same store instance; null when the store is
     * in the catalogue's transaction (its changes are applied as they are written, and there is nothing to relay).
     */
    public synchronized GraphWriter relayWriter() {
        GraphStore s = store();
        return s.capabilities().sameTransactionAsCatalog() ? null : s.writer();
    }

    /**
     * The external store's own record of the outbox position it has applied (the relay cuts a batch at it, and a shred is confirmed against
     * it); null when the store is in the catalogue's transaction.
     */
    public synchronized GraphPosition relayPosition() {
        GraphStore s = store();
        return s.capabilities().sameTransactionAsCatalog() ? null : s.position();
    }

    /** Whether the store answers, and (an external store) keeps to the graphs a query names; a store that does not refuses every read. */
    public boolean healthy() {
        try {
            return store().healthy();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The configured provider's name. */
    public String provider() {
        return config.provider();
    }

    private synchronized GraphStore store() {
        if (opened == null) {
            GraphStore s = opener.get();
            GraphCapabilities caps = s.capabilities();
            if (caps.sameTransactionAsCatalog()) {
                if (!(s.writer() instanceof TransactionalGraphWriter t)) {
                    s.close();
                    throw new IllegalStateException("The graph provider '" + config.provider() + "' says it shares the catalogue's transaction "
                            + "but does not write inside it.");
                }
                writer = t;
                reader = s.reader();
            } else {
                writer = new OutboxOnlyWriter(catalog);
                // a store that declares property paths answers them over the scope it is given (the SPARQL plugin's FROM clauses)
                reader = new ScopedGraphReader(s.reader(), new PgGraphScopes(catalog)::expand, caps.maxScopeGraphs(),
                        new ValuesScopeRewriter(caps.propertyPaths()));
            }
            opened = s;
        }
        return opened;
    }

    @Override
    public synchronized void close() {
        if (opened != null) {
            opened.close();
            opened = null;
            reader = null;
            writer = null;
        }
    }
}
