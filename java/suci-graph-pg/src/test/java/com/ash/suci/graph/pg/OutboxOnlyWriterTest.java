// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.write.OutboxOnlyWriter;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphPosition;
import com.ash.suci.graph.spi.GraphScope;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The writer for an external store (Sprint 12 foundation): in the caller's transaction it writes the graph's registry row and its outbox row,
 * and no terms and no statements; the registry alone is enough for the catalogue to expand a scope into the graph; the PostgreSQL writer's
 * checks still hold; and it never writes outside a transaction.
 */
class OutboxOnlyWriterTest {

    static final Term.Iri G = new Term.Iri("urn:kg:outbox");
    static final Term.Iri P = new Term.Iri("http://ex.org/p");
    static GraphTestDatabase db;
    static OutboxOnlyWriter writer;

    @BeforeAll
    static void open() throws SQLException {
        db = GraphTestDatabase.create();
        writer = new OutboxOnlyWriter(db.ds);
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void theRegistryAndTheOutboxAreWrittenAndNoStatements() throws SQLException {
        Quad q1 = new Quad(G, new Term.Iri("http://ex.org/a"), P, new Term.Literal("x", new Term.Iri("http://www.w3.org/2001/XMLSchema#string"), null));
        Quad q2 = new Quad(G, new Term.Iri("http://ex.org/b"), P, new Term.Iri("http://ex.org/c"));
        long terms = count("SELECT count(*) FROM rdf_terms");
        GraphPosition created;
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            GraphTestDatabase.domainKg(c, "outbox", CallNumber.parse("ou=Data,o=Bank"));
            PgTransactionalWriter.place(c, G, GraphTier.DOMAIN, CallNumber.parse("ou=Data,o=Bank"));
            created = writer.apply(c, List.of(new GraphChange.CreateGraph("ob-create", G, GraphTier.DOMAIN, List.of(q1))));
            writer.apply(c, List.of(new GraphChange.AddQuads("ob-add", List.of(q2)), new GraphChange.RemoveQuads("ob-remove", List.of(q1))));
            c.commit();
        }
        assertTrue(created.value() > 0, "the outbox position the change reached");
        assertEquals(List.of("CREATE_GRAPH", "ADD_QUADS", "REMOVE_QUADS"), strings("SELECT kind FROM graph_outbox WHERE graph_iri = '" + G.value()
                + "' ORDER BY position"));
        assertEquals(0, count("SELECT count(*) FROM rdf_quads"), "the statements live in the external store");
        assertTrue(count("SELECT count(*) FROM rdf_terms") - terms <= 1, "at most the graph's own name, which placing it records");
        assertEquals(1, count("SELECT count(*) FROM rdf_graphs WHERE iri = '" + G.value() + "' AND dropped_at IS NULL"));

        // the registry is what scope expansion reads: the graph is found under its node and not outside it
        Instant later = Instant.now().plusSeconds(3600);
        PgGraphScopes scopes = new PgGraphScopes(db.ds);
        assertEquals(Set.of(G), scopes.expand(new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("ou=Data,o=Bank")), List.of(), later, later), 10).graphs());
        assertEquals(Set.of(PgGraphScopes.NOTHING), scopes.expand(new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("ou=Other,o=Bank")), List.of(),
                later, later), 10).graphs());

        // a change id is applied once; a drop marks the registry row
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            writer.apply(c, List.of(new GraphChange.CreateGraph("ob-create", G, GraphTier.DOMAIN, List.of(q1)), new GraphChange.DropGraph("ob-drop", G, "test")));
            c.commit();
        }
        assertEquals(4, count("SELECT count(*) FROM graph_outbox WHERE graph_iri = '" + G.value() + "'"));
        assertEquals(1, count("SELECT count(*) FROM rdf_graphs WHERE iri = '" + G.value() + "' AND dropped_at IS NOT NULL"));
    }

    @Test
    void thePostgresWritersChecksStillHold() throws SQLException {
        Term.Iri missing = new Term.Iri("urn:kg:missing");
        Quad q = new Quad(missing, new Term.Iri("http://ex.org/a"), P, new Term.Iri("http://ex.org/b"));
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            assertThrows(GraphException.class, () -> writer.apply(c, List.of(new GraphChange.AddQuads("ob-missing", List.of(q)))),
                    "statements go to a graph that exists");
            c.rollback();
            Term.Iri reserved = new Term.Iri("urn:suci:graph:x");
            assertThrows(GraphException.class, () -> writer.apply(c, List.of(new GraphChange.DropGraph("ob-reserved", reserved, "x"))));
            c.rollback();
        }
        assertThrows(GraphException.class, () -> writer.apply(List.of(), GraphPosition.ZERO, 1), "only inside the catalogue's transaction");
    }

    private static long count(String sql) throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static List<String> strings(String sql) throws SQLException {
        List<String> out = new java.util.ArrayList<>();
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }
}
