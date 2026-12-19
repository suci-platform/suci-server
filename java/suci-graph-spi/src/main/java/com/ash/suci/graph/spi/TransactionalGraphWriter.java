// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.spi;

import java.sql.Connection;
import java.util.List;

/**
 * A writer whose store is the Card Catalog's own database (the PostgreSQL provider): it applies changes on the caller's connection, inside
 * the caller's transaction, so the graph, its {@code graph_outbox} row and the Dock's step row commit or roll back together. No lease and
 * no fencing token are needed: the transaction is the fence. It neither commits nor rolls back {@code c}.
 *
 * <p>Changes already applied (by {@code changeId}) are skipped. Returns the outbox position the changes reached; a reader that must see
 * its own writes waits for it after the commit.
 */
public interface TransactionalGraphWriter extends GraphWriter {

    GraphPosition apply(Connection c, List<GraphChange> changes);
}
