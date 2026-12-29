// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.write;

import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphPosition;
import com.ash.suci.graph.spi.TransactionalGraphWriter;
import java.sql.Connection;
import java.util.List;
import javax.sql.DataSource;

/**
 * The Dock's writer when the graph lives in an external store (Sprint 12): a provider whose capabilities say it is not in the catalogue's
 * transaction ({@code sameTransactionAsCatalog} false). Inside the caller's transaction it writes what the catalogue keeps of every graph
 * and nothing more: the graph's registry row ({@code rdf_graphs}: its tier, its place in the Directory, its Edition, its Domain KG, whether it
 * was dropped), which scope expansion reads, and its {@code graph_outbox} row, which the relay carries to the store. No terms and no
 * statements are written here.
 *
 * <p>The checks are the PostgreSQL writer's own (an Edition graph is written once, a graph is created before statements are added to it,
 * reserved IRIs are refused, a change id is applied once), so a change the external store would refuse is refused before it is committed.
 * The non-transactional form is refused: the relay, not this writer, applies changes to the store.
 */
public final class OutboxOnlyWriter implements TransactionalGraphWriter {

    private final PgTransactionalWriter registry;

    public OutboxOnlyWriter(DataSource catalog) {
        this.registry = new PgTransactionalWriter(catalog, true);
    }

    @Override
    public GraphPosition apply(Connection c, List<GraphChange> changes) {
        return registry.apply(c, changes);
    }

    @Override
    public GraphPosition apply(List<GraphChange> changes, GraphPosition upTo, long fencingToken) {
        throw new GraphException(GraphException.Kind.UNSUPPORTED, "The outbox writer writes only inside the catalogue's transaction.");
    }
}
