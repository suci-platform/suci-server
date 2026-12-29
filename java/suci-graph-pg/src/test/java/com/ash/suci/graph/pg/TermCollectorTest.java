// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.spi.GraphChange;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Dictionary terms after a graph is dropped (S8 gate, Sprint 9): a literal only the dropped graph used is gone, whatever another graph
 * still uses stays, and a writer reusing a term while the collector runs never ends up with a statement whose term was removed.
 */
class TermCollectorTest {

    static final String EX = "http://ex.org/";
    static final CallNumber AT = CallNumber.parse("ou=W,o=Bank");
    static GraphTestDatabase db;
    static PgTransactionalWriter writer;

    @BeforeAll
    static void open() throws SQLException {
        db = GraphTestDatabase.create(6);
        writer = new PgTransactionalWriter(db.ds);
        CatalogFixture fx = new CatalogFixture(db.ds);
        fx.node(CallNumber.parse("o=Bank"), NodeType.LIBRARY);
        fx.node(AT, NodeType.WING);
        try (Connection c = db.ds.getConnection()) {
            GraphTestDatabase.domainKg(c, "w", AT);         // reference data of a Domain KG: the writer writes no Shelf graphs (Sprint 13)
        }
    }

    @AfterAll
    static void close() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    static Quad q(Term.Iri g, String s, String p, Term o) {
        return new Quad(g, new Term.Iri(EX + s), new Term.Iri(EX + p), o);
    }

    static void create(Connection c, String id, Term.Iri g, List<Quad> quads) throws SQLException {
        PgTransactionalWriter.place(c, g, GraphTier.DOMAIN, AT);
        writer.apply(c, List.of(new GraphChange.CreateGraph(id, g, GraphTier.DOMAIN, quads)));
    }

    static void inTx(SqlWork w) throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            w.run(c);
            c.commit();
        }
    }

    interface SqlWork {
        void run(Connection c) throws SQLException;
    }

    static boolean term(String lexical) throws SQLException {
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT 1 FROM rdf_terms WHERE lexical = ?")) {
            ps.setString(1, lexical);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Statements whose subject, predicate or object is not in the dictionary: always none. */
    static int dangling() throws SQLException {
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM rdf_quads q WHERE NOT EXISTS "
                + "(SELECT 1 FROM rdf_terms t WHERE t.term_id = q.s) OR NOT EXISTS (SELECT 1 FROM rdf_terms t WHERE t.term_id = q.p) "
                + "OR NOT EXISTS (SELECT 1 FROM rdf_terms t WHERE t.term_id = q.o)"); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        }
    }

    @Test
    void droppingAGraphRemovesTheTermsOnlyItUsedAndKeepsTheRest() throws SQLException {
        Term.Iri a = new Term.Iri("urn:kg:w/collect-a"), b = new Term.Iri("urn:kg:w/collect-b");
        Term.Iri privateType = new Term.Iri(EX + "PrivateDatatype");
        inTx(c -> {
            create(c, "collect-a", a, List.of(q(a, "doc", "says", Term.Literal.of("the secret only A holds")),
                    q(a, "doc", "says", Term.Literal.of("said by both")),
                    q(a, "doc", "onlyInA", new Term.Literal("42", privateType, null)),
                    q(a, "doc", "lang", new Term.Literal("nur in A", Term.Literal.LANG_STRING, "de")),
                    new Quad(a, new Term.Iri(EX + "doc"), new Term.Iri(EX + "with"), new Term.BlankNode("b0"))));
            create(c, "collect-b", b, List.of(q(b, "doc", "says", Term.Literal.of("said by both"))));
        });
        assertTrue(term("the secret only A holds") && term(EX + "onlyInA") && term(privateType.value()));

        inTx(c -> writer.apply(c, List.of(new GraphChange.DropGraph("collect-drop-a", a, "shredded"))));

        assertFalse(term("the secret only A holds"), "a literal only the dropped graph used is gone");
        assertFalse(term("nur in A"));
        assertFalse(term("42"), "a typed literal too");
        assertFalse(term(EX + "onlyInA"), "and a predicate only it used");
        assertFalse(term(privateType.value()), "and the datatype only its literal named");
        assertTrue(term("said by both"), "a literal another graph states stays");
        assertTrue(term(EX + "doc") && term(EX + "says"), "terms another graph uses stay");
        assertTrue(term(Term.Literal.XSD_STRING.value()), "a datatype other literals name stays");
        assertTrue(term(b.value()), "a live graph's IRI stays");
        try (Connection c = db.ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM rdf_terms WHERE kind = 2");
                ResultSet rs = ps.executeQuery()) {
            rs.next();
            assertEquals(0, rs.getInt(1), "the dropped graph's blank node is gone");
        }
        assertEquals(0, dangling());
    }

    @Test
    void theDropsOfOneChangeListAreCollectedTogether() throws SQLException {
        Term.Iri x = new Term.Iri("urn:kg:w/together-x"), y = new Term.Iri("urn:kg:w/together-y");
        inTx(c -> {
            create(c, "together-x", x, List.of(q(x, "doc", "quotes", Term.Literal.of("held by two graphs shredded together"))));
            create(c, "together-y", y, List.of(q(y, "doc", "quotes", Term.Literal.of("held by two graphs shredded together"))));
        });
        inTx(c -> writer.apply(c, List.of(new GraphChange.DropGraph("together-drop-x", x, "shredded"),
                new GraphChange.DropGraph("together-drop-y", y, "shredded"))));
        assertFalse(term("held by two graphs shredded together"), "used by both dropped graphs and nothing else: gone");
        assertEquals(0, dangling());
    }

    @Test
    void aTermStillInRetiredHistoryStays() throws SQLException {
        Term.Iri h = new Term.Iri("urn:kg:w/collect-history"), x = new Term.Iri("urn:kg:w/collect-x");
        inTx(c -> {
            create(c, "collect-h", h, List.of(q(h, "doc", "said", Term.Literal.of("said once, then retired"))));
            create(c, "collect-x", x, List.of(q(x, "doc", "said", Term.Literal.of("said once, then retired"))));
        });
        inTx(c -> writer.apply(c, List.of(new GraphChange.RemoveQuads("collect-h-retire", List.of(q(h, "doc", "said",
                Term.Literal.of("said once, then retired")))))));
        inTx(c -> writer.apply(c, List.of(new GraphChange.DropGraph("collect-x-drop", x, "test"))));
        assertTrue(term("said once, then retired"), "graph h still holds it in its history, read as of earlier times");
    }

    /**
     * A writer reuses a term the collector is about to remove: whichever goes first, the statement lands with its term in the dictionary.
     * First the writer holds the term (uncommitted) and the drop waits for it; then the drop holds the lock (uncommitted) and the writer
     * waits, and inserts the term again once the drop commits.
     */
    @Test
    void aWriterReusingATermWhileItsOnlyGraphIsDroppedNeverLosesIt() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // 1: the writer first
            Term.Iri old1 = new Term.Iri("urn:kg:w/race-old-1"), new1 = new Term.Iri("urn:kg:w/race-new-1");
            inTx(c -> create(c, "race-old-1", old1, List.of(q(old1, "doc", "quotes", Term.Literal.of("reused while dropped, one")))));
            try (Connection w = db.ds.getConnection()) {
                w.setAutoCommit(false);
                create(w, "race-new-1", new1, List.of(q(new1, "doc", "quotes", Term.Literal.of("reused while dropped, one"))));
                Future<?> drop = pool.submit(() -> {
                    inTx(c -> writer.apply(c, List.of(new GraphChange.DropGraph("race-drop-1", old1, "test"))));
                    return null;
                });
                try {
                    drop.get(700, TimeUnit.MILLISECONDS);
                    throw new AssertionError("the drop did not wait for the writer");
                } catch (TimeoutException expected) {
                    // the collector waits for the writer in flight
                }
                w.commit();
                drop.get(30, TimeUnit.SECONDS);
            }
            assertTrue(term("reused while dropped, one"), "the writer's statement uses it, so it stays");

            // 2: the drop first
            Term.Iri old2 = new Term.Iri("urn:kg:w/race-old-2"), new2 = new Term.Iri("urn:kg:w/race-new-2");
            inTx(c -> create(c, "race-old-2", old2, List.of(q(old2, "doc", "quotes", Term.Literal.of("reused while dropped, two")))));
            try (Connection d = db.ds.getConnection()) {
                d.setAutoCommit(false);
                writer.apply(d, List.of(new GraphChange.DropGraph("race-drop-2", old2, "test")));
                Future<?> write = pool.submit(() -> {
                    inTx(c -> create(c, "race-new-2", new2, List.of(q(new2, "doc", "quotes", Term.Literal.of("reused while dropped, two")))));
                    return null;
                });
                try {
                    write.get(700, TimeUnit.MILLISECONDS);
                    throw new AssertionError("the writer did not wait for the collector");
                } catch (TimeoutException expected) {
                    // the writer waits until the collector commits
                }
                d.commit();
                write.get(30, TimeUnit.SECONDS);
            }
            assertTrue(term("reused while dropped, two"), "the writer inserted it again after the collector removed it");
            assertEquals(0, dangling());
        } finally {
            pool.shutdownNow();
        }
    }
}
