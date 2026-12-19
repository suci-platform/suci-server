// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.dock;

import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.graph.spi.GraphProvider;
import com.ash.suci.graph.spi.GraphProviders;
import com.ash.suci.graph.spi.GraphStore;
import com.ash.suci.graph.spi.TransactionalGraphWriter;
import java.nio.file.Path;
import java.util.function.Supplier;
import javax.sql.DataSource;

/**
 * The graph store the Dock writes Edition graphs to: a {@link TransactionalGraphWriter} given to the server, else the provider named in
 * {@code suci.yaml} ({@code graph.provider}), found with {@link GraphProviders} and opened on first use (a node starts even while its store
 * is unreachable; the graph step retries). The writer must write inside the caller's transaction (the step's own, never the lake's group
 * commit), so the graph, its outbox row and the step row commit together; a provider that cannot is refused, since a relay to an external
 * store is not built yet.
 */
public final class DockGraphStore implements AutoCloseable {

    private final Supplier<TransactionalGraphWriter> given;
    private final SuciConfig.Graph config;
    private final DataSource catalog;
    private GraphStore opened;

    public DockGraphStore(Supplier<TransactionalGraphWriter> given, SuciConfig.Graph config, DataSource catalog) {
        this.given = given;
        this.config = config;
        this.catalog = catalog;
    }

    public synchronized TransactionalGraphWriter writer() {
        TransactionalGraphWriter w = given.get();
        if (w != null) {
            return w;
        }
        if (opened == null) {
            GraphProvider p = GraphProviders.named(config.provider(), config.pluginsDir() == null ? null : Path.of(config.pluginsDir()));
            opened = p.open(config.options(), catalog);
        }
        if (opened.writer() instanceof TransactionalGraphWriter t) {
            return t;
        }
        throw new IllegalStateException("the graph provider '" + config.provider() + "' does not write inside the catalog's transaction, "
                + "which the Dock needs.");
    }

    @Override
    public synchronized void close() {
        if (opened != null) {
            opened.close();
            opened = null;
        }
    }
}
