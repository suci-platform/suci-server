// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence.epoch;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.epoch.EpochClock;
import com.ash.suci.persistence.Epochs;
import com.ash.suci.persistence.PgOntologies;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import javax.sql.DataSource;

/**
 * The ontology bindings at a node <b>now</b>, cached by epoch (Sprint 10, §3): {@link PgOntologies#view} at the reading's database
 * {@code now()}, kept while the {@code ontology} epoch stands still and no node has moved ({@code library-card-scope}: a move changes which
 * bindings lie above a node), and until the next dated start or end of a binding at or above the node.
 */
public final class NowBindings {

    public static final Set<String> DEPENDS_ON = Set.of(Epochs.ONTOLOGY, Epochs.LIBRARY_CARD_SCOPE);

    static final String BOUNDARY = "SELECT min(v.t) FROM ontology_bindings b JOIN library_nodes n ON n.node_id = b.node_id, "
            + "LATERAL (VALUES (b.valid_from), (b.valid_to), (b.tx_from), (b.tx_to)) v(t) "
            + "WHERE n.ltree_path @> ?::ltree AND (b.tx_to IS NULL OR b.tx_to > ?) AND v.t > ?";

    private final PgOntologies ontologies;
    private final DataSource ds;
    private final EpochClock clock;
    final EpochCache<CallNumber, PgOntologies.View> views;

    public NowBindings(PgOntologies ontologies, DataSource ds, EpochClock clock, int maxEntries) {
        this.ontologies = ontologies;
        this.ds = ds;
        this.clock = clock;
        this.views = new EpochCache<>("ontology-bindings", clock, DEPENDS_ON, maxEntries);
    }

    /** The bindings at and above {@code node} now. */
    public PgOntologies.View view(CallNumber node) {
        return views.get(clock.read(), node, r -> new EpochCache.Computed<>(ontologies.view(node, r.dbNow(), r.dbNow()), boundary(node, r.dbNow())));
    }

    private Instant boundary(CallNumber node, Instant now) {
        OffsetDateTime t = now.atOffset(ZoneOffset.UTC);
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(BOUNDARY)) {
            ps.setString(1, node.ltree());
            ps.setObject(2, t);
            ps.setObject(3, t);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                OffsetDateTime b = rs.getObject(1, OffsetDateTime.class);
                return b == null ? null : b.toInstant();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read when ontology bindings next change: " + e.getMessage(), e);
        }
    }
}
