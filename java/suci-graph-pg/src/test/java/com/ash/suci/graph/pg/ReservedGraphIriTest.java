// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@code urn:suci:graph:} names Sūci's own markers (the default graph, the empty scope): the writer, the placement and the schema all
 * refuse a stored graph named so, which would otherwise be read as a marker.
 */
class ReservedGraphIriTest {

    static final String SENTENCE = "Graph IRIs that start with urn:suci:graph: are reserved.";

    @Test
    void noStoredGraphTakesAReservedIri() throws Exception {
        try (GraphTestDatabase db = GraphTestDatabase.create(); Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            PgTransactionalWriter w = new PgTransactionalWriter(db.ds);
            for (Term.Iri g : List.of((Term.Iri) QueryPlan.DEFAULT_GRAPH.value(), PgGraphScopes.NOTHING, new Term.Iri("urn:suci:graph:x"))) {
                Quad q = new Quad(g, new Term.Iri("http://ex.org/a"), new Term.Iri("http://ex.org/p"), new Term.Iri("http://ex.org/b"));
                for (GraphChange ch : List.<GraphChange>of(new GraphChange.CreateGraph("r1-" + g.value(), g, GraphTier.SHELF, List.of(q)),
                        new GraphChange.AddQuads("r2-" + g.value(), List.of(q)))) {
                    GraphException e = assertThrows(GraphException.class, () -> w.apply(c, List.of(ch)));
                    assertEquals(GraphException.Kind.INVALID, e.kind());
                    assertEquals(SENTENCE, e.getMessage());
                }
                assertEquals(SENTENCE, assertThrows(GraphException.class,
                        () -> PgTransactionalWriter.place(c, g, GraphTier.SHELF, CallNumber.parse("o=Bank"))).getMessage());
            }
            c.rollback();
            // and the schema, for any writer that goes round both
            try (Statement st = c.createStatement()) {
                SQLException e = assertThrows(SQLException.class,
                        () -> st.execute("INSERT INTO rdf_graphs (iri, tier) VALUES ('urn:suci:graph:default', 'SHELF')"));
                assertEquals("23514", e.getSQLState(), e.getMessage());
            }
            c.rollback();
        }
    }
}
