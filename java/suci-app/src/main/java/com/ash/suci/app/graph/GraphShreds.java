// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.graph.spi.GraphPosition;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Whether a shred has reached the graph store (Sprint 12 gate). A shred drops the Edition's graphs inside its own transaction; with the
 * graph in PostgreSQL that is the drop itself. With an external store the shred writes DropGraph changes to {@code graph_outbox}, and the
 * relay carries them to the store later: the shred is confirmed only when the <b>store's own</b> recorded position (not the catalogue's
 * {@code graph_positions}, which a relay records after the store) is at or past the last of those DropGraphs. Until then the statements may
 * still be in the store. Thread-safe: no state of its own.
 */
public final class GraphShreds {

    private static final Logger LOG = LoggerFactory.getLogger(GraphShreds.class);

    /**
     * Every graph a shred of the key dropped (the Editions' graphs, their route slices and every registry row of their cards, as
     * PgEditionKeys lists them), as the DropGraph change ids the shred wrote ({@code drop-graph:<iri>}, unique in the outbox).
     */
    private static final String DROPS = "WITH g(iri) AS (SELECT cc.edition_graph_uri FROM catalog_cards cc WHERE cc.key_id = ? "
            + "UNION SELECT sl->>'graph' FROM saga_steps s CROSS JOIN LATERAL jsonb_array_elements(CASE WHEN jsonb_typeof(s.detail->'slices') = 'array' "
            + "THEN s.detail->'slices' ELSE '[]'::jsonb END) sl WHERE s.step = 'route' AND sl->>'graph' IS NOT NULL "
            + "AND s.card_id IN (SELECT card_id FROM catalog_cards WHERE key_id = ?) "
            + "UNION SELECT rg.iri FROM rdf_graphs rg WHERE rg.card_id IN (SELECT card_id FROM catalog_cards WHERE key_id = ?)) "
            + "SELECT max(o.position) FROM graph_outbox o WHERE o.kind = 'DROP_GRAPH' AND o.change_id IN (SELECT 'drop-graph:' || iri FROM g)";

    /** Where a shred stands in the graph store. {@code dropPosition} 0: it dropped nothing there; {@code storePosition} -1: not known. */
    public record Confirmation(boolean confirmed, long dropPosition, long storePosition) {
    }

    private final DataSource ds;
    private final Supplier<GraphPosition> storePosition;

    /** @param storePosition the store's own position (GraphStores::relayPosition); answering null: the store is in the catalogue's transaction */
    public GraphShreds(DataSource ds, Supplier<GraphPosition> storePosition) {
        this.ds = ds;
        this.storePosition = storePosition;
    }

    /** The shred of {@code keyId}; empty when the key was not destroyed. */
    public Optional<Confirmation> of(String keyId) {
        if (keyId == null) {
            return Optional.empty();
        }
        long drop;
        try (Connection c = ds.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM edition_keys WHERE key_id = ? AND state = 'DESTROYED'")) {
                ps.setString(1, keyId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(DROPS)) {
                ps.setString(1, keyId);
                ps.setString(2, keyId);
                ps.setString(3, keyId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    drop = rs.getLong(1);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("The shred's place in the graph outbox could not be read.", e);
        }
        GraphPosition store;
        try {
            store = storePosition.get();
        } catch (RuntimeException e) {
            // an unreachable store confirms nothing
            LOG.debug("graph shred: the store's position could not be read: {}", e.getMessage());
            return Optional.of(new Confirmation(drop == 0, drop, -1));
        }
        if (store == null) {
            return Optional.of(new Confirmation(true, drop, -1));    // dropped in the shred's own transaction
        }
        return Optional.of(new Confirmation(store.value() >= drop, drop, store.value()));
    }
}
