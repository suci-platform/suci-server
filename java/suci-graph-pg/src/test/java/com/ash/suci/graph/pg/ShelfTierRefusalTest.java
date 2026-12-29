// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.bulk.LoadOptions;
import com.ash.suci.graph.pg.write.OutboxOnlyWriter;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * SHELF tier hardening (S13 §0): a SHELF graph placed at a node would be governed by that node's ACL, a grant by placement, so neither writer
 * creates or places one, nothing of a refused change reaches the outbox, and the bulk loader writes DOMAIN graphs only. (What the schema
 * refuses is {@code ShelvesSchemaTest}'s.)
 */
class ShelfTierRefusalTest {

    static final String SENTENCE = "Shelf graphs are not written: a Shelf's graph is its member Editions' own graphs.";
    static final Term.Iri G = new Term.Iri("urn:focus:5e1f0000-0000-4000-8000-000000000001/ca4d0000-0000-4000-8000-000000000001");
    static GraphTestDatabase db;

    @BeforeAll
    static void open() throws SQLException {
        db = GraphTestDatabase.create(2);
    }

    @AfterAll
    static void close() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void neitherWriterCreatesOrPlacesAShelfGraphAndNothingReachesTheOutbox() throws SQLException {
        Quad q = new Quad(G, new Term.Iri("http://ex.org/s"), new Term.Iri("http://ex.org/p"), Term.Literal.of("o"));
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            for (var w : List.<java.util.function.Consumer<List<GraphChange>>>of(ch -> new PgTransactionalWriter(db.ds).apply(c, ch),
                    ch -> new OutboxOnlyWriter(db.ds).apply(c, ch))) {
                GraphException e = assertThrows(GraphException.class, () -> w.accept(List.of(new GraphChange.CreateGraph("shelf-1", G, GraphTier.SHELF, List.of(q)))));
                assertEquals(GraphException.Kind.INVALID, e.kind());
                assertEquals(SENTENCE, e.getMessage());
            }
            GraphException e = assertThrows(GraphException.class, () -> PgTransactionalWriter.place(c, G, GraphTier.SHELF, CallNumber.parse("o=Bank")));
            assertEquals(SENTENCE, e.getMessage());
            assertEquals(0, count(c, "SELECT count(*) FROM graph_outbox"), "a refused change claims no position");
            assertEquals(0, count(c, "SELECT count(*) FROM rdf_graphs"));
            c.rollback();
        }
    }

    @Test
    void theBulkLoaderWritesDomainGraphsOnly() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new LoadOptions(false, 1, 1, "64MB", "64MB", "urn:kg:default", "SHELF", "o_Bank"));
        assertEquals("the bulk loader writes DOMAIN graphs only, not SHELF", e.getMessage());
        assertEquals("DOMAIN", LoadOptions.defaults().tier());
    }

    private static long count(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
