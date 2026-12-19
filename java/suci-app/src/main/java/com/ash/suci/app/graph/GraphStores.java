// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.graph.spi.GraphCapabilities;
import com.ash.suci.graph.spi.GraphProvider;
import com.ash.suci.graph.spi.GraphProviders;
import com.ash.suci.graph.spi.GraphReader;
import com.ash.suci.graph.spi.GraphStore;
import com.ash.suci.graph.spi.TransactionalGraphWriter;
import java.nio.file.Path;
import java.util.function.Supplier;
import javax.sql.DataSource;

/**
 * The node's graph store (Sprint 9; it replaces the Dock's own): the provider named in {@code suci.yaml} ({@code graph.provider}), found
 * with {@link GraphProviders} and opened on first use, so a node starts even while its store is unreachable (the Dock's graph step and a
 * query retry or fail then, not the start). Everything that reads or writes the graph goes through here: the Dock writes, the query
 * surface reads, and both see the same {@link #capabilities()}.
 *
 * <p>The writer must write inside the caller's transaction (a step's own, never the lake's group commit), so a graph, its outbox row and
 * its step row commit together; a provider that cannot is refused, since a relay to an external store is not built yet. A
 * {@link TransactionalGraphWriter} given to the server (tests) is used in place of the provider's.
 */
public final class GraphStores implements AutoCloseable {

    private final Supplier<TransactionalGraphWriter> given;
    private final SuciConfig.Graph config;
    private final DataSource catalog;
    private GraphStore opened;

    public GraphStores(Supplier<TransactionalGraphWriter> given, SuciConfig.Graph config, DataSource catalog) {
        this.given = given;
        this.config = config;
        this.catalog = catalog;
    }

    /** The writer that writes inside the caller's transaction. */
    public TransactionalGraphWriter writer() {
        TransactionalGraphWriter w = given.get();
        if (w != null) {
            return w;
        }
        if (store().writer() instanceof TransactionalGraphWriter t) {
            return t;
        }
        throw new IllegalStateException("the graph provider '" + config.provider() + "' does not write inside the catalog's transaction, "
                + "which the Dock needs.");
    }

    /** The reader; every call takes a scope, and the provider restricts every pattern to it. */
    public GraphReader reader() {
        return store().reader();
    }

    /** What the store can do: the compiler and the scope expansion adapt to it. */
    public GraphCapabilities capabilities() {
        return store().capabilities();
    }

    /** The configured provider's name. */
    public String provider() {
        return config.provider();
    }

    private synchronized GraphStore store() {
        if (opened == null) {
            GraphProvider p = GraphProviders.named(config.provider(), config.pluginsDir() == null ? null : Path.of(config.pluginsDir()));
            opened = p.open(config.options(), catalog);
        }
        return opened;
    }

    @Override
    public synchronized void close() {
        if (opened != null) {
            opened.close();
            opened = null;
        }
    }
}
