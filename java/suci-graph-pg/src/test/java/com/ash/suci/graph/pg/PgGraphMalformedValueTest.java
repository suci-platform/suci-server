// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.graph.kit.Oracle;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.query.SparqlParser;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A stored literal that looks like a number or a date-time but is not one (2024-02-30, year 0000, 1e999) must never make a query fail,
 * and a hidden graph holding such values must not change a reader's answer: a failure, or a different answer, would tell the reader the
 * hidden value is there. Each answer over the visible graph is compared with Jena's over that graph alone.
 */
class PgGraphMalformedValueTest {

    static final String EX = "http://ex.org/";
    static final String XSD = "http://www.w3.org/2001/XMLSchema#";
    static final Instant LATER = Instant.parse("2100-01-01T00:00:00Z");
    static GraphTestDatabase db;
    static PgGraphReader reader;
    static List<Quad> visible = new ArrayList<>();

    static Quad q(Term.Iri g, String s, String p, String lexical, String type) {
        return new Quad(g, new Term.Iri(EX + s), new Term.Iri(EX + p), new Term.Literal(lexical, new Term.Iri(XSD + type), null));
    }

    @BeforeAll
    static void build() throws Exception {
        db = GraphTestDatabase.create();
        reader = new PgGraphReader(db.ds);
        CatalogFixture fx = new CatalogFixture(db.ds);
        CallNumber lib = CallNumber.parse("o=Bank");
        CallNumber open = lib.child("ou", "Open");
        CallNumber hidden = lib.child("ou", "Hidden");
        fx.node(lib, NodeType.LIBRARY);
        fx.node(open, NodeType.WING);
        fx.node(hidden, NodeType.WING);
        fx.node(open.child("ou", "Desk"), NodeType.STACK);
        String vol = fx.node(open.child("ou", "Desk").child("cn", "Held"), NodeType.VOLUME);
        Term.Iri seen = new Term.Iri("urn:kg:seen");
        Term.Iri secret = new Term.Iri("urn:kg:secret");
        visible.addAll(List.of(q(seen, "a", "when", "2020-06-01T00:00:00Z", "dateTime"), q(seen, "b", "when", "1999-01-01T00:00:00+01:00", "dateTime"),
                q(seen, "a", "v", "3", "integer"), q(seen, "b", "v", "2.5e0", "double"), q(seen, "c", "v", "0", "integer")));
        List<Quad> bad = List.of(q(secret, "x1", "when", "2024-02-30T10:00:00Z", "dateTime"), q(secret, "x2", "when", "0000-01-01T00:00:00Z", "dateTime"),
                q(secret, "x3", "when", "2024-13-45T99:99:99Z", "dateTime"), q(secret, "x4", "v", "1e999", "double"),
                q(secret, "x5", "v", "1e39", "float"), q(secret, "x6", "v", "1e-999", "double"));
        CatalogFixture.Card held = fx.card(vol, 1, Instant.parse("2026-01-01T00:00:00Z"), null, null);
        fx.event(held, "QUARANTINED", Instant.parse("2026-01-01T01:00:00Z"));               // in the open subtree, but held: hidden
        Term.Iri heldGraph = new Term.Iri(held.graphIri);
        List<Quad> heldBad = bad.stream().map(x -> new Quad(heldGraph, x.subject(), x.predicate(), x.object())).toList();
        PgTransactionalWriter w = new PgTransactionalWriter(db.ds);
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            GraphTestDatabase.domainKg(c, "seen", open);                                    // a DOMAIN graph needs its KG (0.18.0)
            GraphTestDatabase.domainKg(c, "secret", hidden);
            PgTransactionalWriter.place(c, seen, GraphTier.DOMAIN, open);
            PgTransactionalWriter.place(c, secret, GraphTier.DOMAIN, hidden);
            w.apply(c, List.of(new GraphChange.CreateGraph("seen", seen, GraphTier.DOMAIN, visible),
                    new GraphChange.CreateGraph("secret", secret, GraphTier.DOMAIN, bad),
                    new GraphChange.CreateGraph("held", heldGraph, GraphTier.EDITION, heldBad)));
            c.commit();
        }
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("ANALYZE");
        }
    }

    @AfterAll
    static void drop() throws Exception {
        if (db != null) {
            db.close();
        }
    }

    static final String P = "PREFIX ex: <" + EX + ">\nPREFIX xsd: <" + XSD + ">\n";
    static final List<String> QUERIES = List.of(
            "SELECT ?s WHERE { ?s ex:when ?d FILTER(?d > \"2000-01-01T00:00:00Z\"^^xsd:dateTime) }",
            "SELECT ?s ?d WHERE { ?s ex:when ?d } ORDER BY ?d",
            "SELECT ?s WHERE { ?s ex:v ?v FILTER(?v > 1) }",
            "SELECT ?s WHERE { ?s ex:v ?v FILTER(?v) }",
            "SELECT ?s ?v WHERE { ?s ex:v ?v } ORDER BY DESC(?v)",
            "SELECT ?s WHERE { ?s ?p ?o FILTER(?o = ?o) }");

    @Test
    void aHiddenMalformedValueChangesNothingAReaderSees() {
        Oracle oracle = new Oracle(visible);
        GraphScope reader1 = new GraphScope(new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("ou=Open,o=Bank")), List.of(), LATER, LATER), LATER,
                "reader", null);
        GraphScope wholeBankDenied = new GraphScope(new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("o=Bank")),
                List.of(CallNumber.parse("ou=Hidden,o=Bank")), LATER, LATER), LATER, "reader", null);
        for (GraphScope scope : List.of(reader1, wholeBankDenied)) {
            for (String query : QUERIES) {
                List<Map<String, Term>> expected = oracle.select(P + query);
                List<Map<String, Term>> actual = Oracle.rows(reader.select(SparqlParser.parse(P + query).plan(), scope, QueryLimits.DEFAULT));
                boolean ordered = query.contains("ORDER BY");
                assertEquals(Oracle.normal(expected, !ordered), Oracle.normal(actual, !ordered), query);
            }
            assertTrue(reader.ask(SparqlParser.parse(P + "ASK { ?s ex:v ?v FILTER(?v > 2) }").plan(), scope, QueryLimits.DEFAULT));
        }
    }

    @Test
    void malformedValuesInScopeAreErrorsNotFailures() {
        GraphScope all = new GraphScope(new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("o=Bank")), List.of(), LATER, LATER), LATER, "auditor", null);
        List<Map<String, Term>> after = Oracle.rows(reader.select(SparqlParser.parse(P + QUERIES.get(0)).plan(), all, QueryLimits.DEFAULT));
        assertEquals(List.of(EX + "a"), after.stream().map(m -> ((Term.Iri) m.get("s")).value()).toList(), "only the real date-time compares");
        assertEquals(5, Oracle.rows(reader.select(SparqlParser.parse(P + QUERIES.get(1)).plan(), all, QueryLimits.DEFAULT)).size(),
                "ordering answers every row it may see, the malformed ones among them (the held Edition's are not)");
        List<Map<String, Term>> big = Oracle.rows(reader.select(SparqlParser.parse(P + QUERIES.get(2)).plan(), all, QueryLimits.DEFAULT));
        assertEquals(List.of(EX + "a", EX + "b"), big.stream().map(m -> ((Term.Iri) m.get("s")).value()).sorted().toList(),
                "an out-of-range number is an error, not a match and not a failure");
    }

    @Test
    void theNonThrowingCastsAnswerNullForWhatIsNotAValue() throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT suci_try_timestamptz('2024-13-45T99:99:99Z') IS NULL, suci_try_timestamptz('0000-01-01T00:00:00Z') IS NULL, "
                        + "suci_try_timestamptz('2024-02-30T10:00:00Z') IS NULL, suci_try_float8('1e999') IS NULL, suci_try_float8('1e-999') IS NULL, "
                        + "suci_try_float4('1e39') IS NULL, suci_try_numeric(repeat('9', 200000)) IS NULL, "
                        + "suci_try_timestamptz('2020-06-01T00:00:00Z') = '2020-06-01T00:00:00Z'::timestamptz, suci_try_float8('INF') = 'Infinity'::float8, "
                        + "suci_try_numeric('12.50') = 12.5")) {
            rs.next();
            for (int k = 1; k <= 10; k++) {
                assertTrue(rs.getBoolean(k), "column " + k);
            }
        }
    }
}
