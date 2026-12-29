// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.kit.Oracle;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.pg.query.SqlCompiler;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.plan.Expr;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphException;
import com.ash.suci.graph.spi.GraphReader;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.graph.spi.Solutions;
import com.ash.suci.query.SparqlParser;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The bounds of a graph query (Sprint 9 gate): a repeat stopped by the depth cap says so, a join may start a path from at most
 * {@link SqlCompiler#MAX_PATH_SEEDS} nodes, and a hidden graph or term costs the statement what a nonexistent one does, down to the plan:
 * the same nodes, and not one buffer of the quads read for a hidden graph.
 */
class PgGraphBoundsTest {

    static final String EX = "http://ex.org/";
    static final String P = "PREFIX ex: <" + EX + ">\n";

    static GraphTestDatabase db;
    static PgGraphReader reader;
    static GraphScope scope;

    static Term.Iri iri(String local) {
        return new Term.Iri(EX + local);
    }

    @BeforeAll
    static void load() throws Exception {
        db = GraphTestDatabase.create();
        reader = new PgGraphReader(db.ds);
        PgTransactionalWriter w = new PgTransactionalWriter(db.ds);
        Term.Iri chain = new Term.Iri("urn:kg:chain");
        Term.Iri many = new Term.Iri("urn:kg:many");
        Term.Iri secret = new Term.Iri("urn:kg:secret");
        List<Quad> c = new ArrayList<>();
        for (int k = 0; k < 12; k++) {
            c.add(new Quad(chain, iri("c" + k), iri("next"), iri("c" + (k + 1))));      // 12 steps: beyond the cap
        }
        for (int k = 0; k < 8; k++) {
            c.add(new Quad(chain, iri("s" + k), iri("short"), iri("s" + (k + 1))));     // exactly the cap
        }
        c.add(new Quad(chain, iri("r1"), iri("loop"), iri("r2")));
        c.add(new Quad(chain, iri("r2"), iri("loop"), iri("r3")));
        c.add(new Quad(chain, iri("r3"), iri("loop"), iri("r1")));
        List<Quad> m = new ArrayList<>();
        for (int k = 0; k <= SqlCompiler.MAX_PATH_SEEDS; k++) {
            m.add(new Quad(many, iri("m" + k), iri("many"), iri("t" + k)));
        }
        List<Quad> s = new ArrayList<>();
        for (int k = 0; k < 2000; k++) {
            s.add(new Quad(secret, iri("h" + k), iri("hidden"), iri("h" + (k + 1))));
        }
        try (Connection conn = db.ds.getConnection()) {
            conn.setAutoCommit(false);
            CallNumber data = CallNumber.parse("ou=Data,o=Bank");
            CallNumber closed = CallNumber.parse("ou=Secret,o=Bank");
            GraphTestDatabase.domainKg(conn, "chain", data);
            GraphTestDatabase.domainKg(conn, "many", data);
            GraphTestDatabase.domainKg(conn, "secret", closed);
            w.apply(conn, List.of(new GraphChange.CreateGraph("chain", chain, GraphTier.DOMAIN, c),
                    new GraphChange.CreateGraph("many", many, GraphTier.DOMAIN, m),
                    new GraphChange.CreateGraph("secret", secret, GraphTier.DOMAIN, s)));
            conn.commit();
        }
        try (Connection conn = db.ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("ANALYZE");
        }
        Instant later = Instant.now().plus(Duration.ofDays(1));
        scope = new GraphScope(new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("ou=Data,o=Bank")), List.of(), later, later), later, "bounds", null);
    }

    @AfterAll
    static void drop() throws Exception {
        if (db != null) {
            db.close();
        }
    }

    static Solutions select(String q, long rows) {
        return reader.select(SparqlParser.parse(P + q).plan(), scope, new QueryLimits(rows, Duration.ofSeconds(30)));
    }

    @Test
    void aRepeatStoppedByTheDepthCapIsMarkedTruncatedByDepth() {
        try (Solutions s = select("SELECT ?x WHERE { ex:c0 ex:next+ ?x }", 1000)) {
            assertEquals(SqlCompiler.MAX_PATH_DEPTH, Oracle.rows(s).size(), "c1 to c8");
            assertTrue(s.truncated());
            assertEquals(Solutions.Truncation.DEPTH, s.truncatedBy());
        }
        try (Solutions s = select("SELECT ?x ?y WHERE { ?x ex:next+ ?y }", 1000)) {
            Oracle.rows(s);
            assertEquals(Solutions.Truncation.DEPTH, s.truncatedBy(), "from anywhere too");
        }
        for (String whole : List.of("SELECT ?x WHERE { ex:s0 ex:short+ ?x }", "SELECT ?x WHERE { ex:s0 ex:short* ?x }",
                "SELECT ?x WHERE { ex:r1 ex:loop+ ?x }", "SELECT ?x WHERE { ex:c0 ex:next? ?x }", "SELECT ?x WHERE { ex:c5 ex:next+ ?x }")) {
            try (Solutions s = select(whole, 1000)) {
                Oracle.rows(s);
                assertFalse(s.truncated(), whole + ": nothing lies beyond the cap (a cycle reaches nothing new)");
                assertNull(s.truncatedBy());
            }
        }
        try (Solutions s = select("SELECT ?x WHERE { ex:c0 ex:next+ ?x }", 2)) {
            assertEquals(2, Oracle.rows(s).size());
            assertEquals(Solutions.Truncation.ROWS, s.truncatedBy(), "the row limit is the first reason given");
        }
    }

    @Test
    void anAskWhoseNoMayLieBeyondTheDepthCapSaysSo() {
        java.util.function.Function<String, GraphReader.Asked> ask = q -> reader.askBounded(SparqlParser.parse(P + q).plan(), scope,
                new QueryLimits(1, Duration.ofSeconds(30)));
        GraphReader.Asked far = ask.apply("ASK { ex:c0 ex:next+ ex:c12 }");
        assertFalse(far.yes(), "c12 is twelve steps away: beyond the cap");
        assertEquals(Solutions.Truncation.DEPTH, far.truncatedBy(), "a no that may be wrong says so");
        GraphReader.Asked near = ask.apply("ASK { ex:c0 ex:next+ ex:c3 }");
        assertTrue(near.yes());
        assertNull(near.truncatedBy(), "a yes is never cut");
        GraphReader.Asked whole = ask.apply("ASK { ex:s0 ex:short+ ex:nowhere }");
        assertFalse(whole.yes());
        assertNull(whole.truncatedBy(), "nothing lies beyond the cap: the no is complete");
        assertFalse(reader.ask(SparqlParser.parse(P + "ASK { ex:c0 ex:next+ ex:c12 }").plan(), scope, QueryLimits.DEFAULT));
    }

    @Test
    void aJoinMayStartAPathFromAtMostTheSeedCap() {
        GraphException e = assertThrows(GraphException.class, () -> select("SELECT ?x WHERE { ?s ex:many ?o . ?o ex:next* ?x }", 10));
        assertEquals(GraphException.Kind.UNSUPPORTED, e.kind());
        assertEquals("This path starts from too many nodes; narrow the query.", e.getMessage());
        assertEquals(GraphException.Kind.UNSUPPORTED, assertThrows(GraphException.class, () -> reader.ask(
                SparqlParser.parse(P + "ASK { ?s ex:many ?o . ?o ex:next* ?x }").plan(), scope, QueryLimits.DEFAULT)).kind());
        try (Solutions s = select("SELECT ?x WHERE { { SELECT ?o WHERE { ?s ex:many ?o } LIMIT 1 } ?o ex:next* ?x }", 10)) {
            assertEquals(1, Oracle.rows(s).size(), "one seed is fine");
        }
    }

    @Test
    void aPathRepeatsAtLeastOnce() {
        QueryPlan zero = new QueryPlan.Project(new QueryPlan.PathPattern(QueryPlan.DEFAULT_GRAPH, new Expr.Const(iri("c0")),
                new QueryPlan.Path.Repeat(new QueryPlan.Path.Link(iri("next")), 0, 0), new Expr.Var("x")), List.of("x"));
        GraphException e = assertThrows(GraphException.class, () -> reader.select(zero, scope, QueryLimits.DEFAULT));
        assertEquals("A repeated property path repeats at least once.", e.getMessage());
    }

    @Test
    void aZeroTimeLimitIsTheDefaultNotNoLimit() {
        try (Solutions s = reader.select(SparqlParser.parse(P + "SELECT ?x WHERE { ex:c0 ex:next ?x }").plan(), scope, new QueryLimits(10, Duration.ZERO))) {
            assertEquals(1, Oracle.rows(s).size());
            assertFalse(s.truncated());
        }
    }

    /** A hidden graph, a hidden term and their nonexistent twins: the same plan nodes, and no quad of the hidden graph read. */
    @Test
    void hiddenAndNonexistentHaveTheSamePlanAndAHiddenGraphIsNotRead() throws Exception {
        String[][] pairs = {
            {"SELECT ?s ?o WHERE { GRAPH <urn:kg:secret> { ?s ex:hidden ?o } }", "SELECT ?s ?o WHERE { GRAPH <urn:kg:nowhere> { ?s ex:hidden ?o } }"},
            {"SELECT ?s ?p ?o WHERE { GRAPH <urn:kg:secret> { ?s ?p ?o } }", "SELECT ?s ?p ?o WHERE { GRAPH <urn:kg:nowhere> { ?s ?p ?o } }"},
            {"SELECT ?x WHERE { GRAPH <urn:kg:secret> { ex:h0 ex:hidden+ ?x } }", "SELECT ?x WHERE { GRAPH <urn:kg:nowhere> { ex:h0 ex:hidden+ ?x } }"},
            {"SELECT ?x ?y WHERE { GRAPH <urn:kg:secret> { ?x ex:hidden/ex:hidden ?y } }",
                "SELECT ?x ?y WHERE { GRAPH <urn:kg:nowhere> { ?x ex:hidden/ex:hidden ?y } }"},
        };
        for (String[] pair : pairs) {
            List<String> hidden = explain(pair[0]);
            List<String> none = explain(pair[1]);
            assertEquals(shape(none), shape(hidden), pair[0]);
            assertNoQuadBuffers(hidden, pair[0]);
            assertNoQuadBuffers(none, pair[1]);
        }
        // a hidden term (only in the hidden graph) and one the dictionary lacks: the same statement, so the same plan nodes. What the nodes
        // then did differs (the hidden term's quads are found by the index, then dropped by the scope): that residue is what the opt-in
        // PgGraphTimingTest measures
        assertEquals(nodes(explain("SELECT ?p ?o WHERE { <urn:term:nowhere> ?p ?o }")), nodes(explain("SELECT ?p ?o WHERE { ex:h7 ?p ?o }")));
        assertEquals(nodes(explain("SELECT ?x WHERE { <urn:term:nowhere> ex:hidden* ?x }")), nodes(explain("SELECT ?x WHERE { ex:h7 ex:hidden* ?x }")));
    }

    static List<String> explain(String query) throws Exception {
        List<String> out = new ArrayList<>();
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                String sql = SqlCompiler.compile(c, SparqlParser.parse(P + query).plan(), scope, false, 101).sql();
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery("EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF, SUMMARY OFF) " + sql)) {
                    while (rs.next()) {
                        out.add(rs.getString(1));
                    }
                }
            } finally {
                c.rollback();
            }
        }
        return out;
    }

    /** The plan without its numbers, its buffer counts and the values in its conditions: the nodes and how they are joined. */
    static List<String> shape(List<String> plan) {
        List<String> out = new ArrayList<>();
        for (String line : plan) {
            if (line.trim().startsWith("Buffers:") || line.trim().startsWith("I/O Timings:")) {
                continue;
            }
            out.add(line.replaceAll("'[^']*'", "'…'").replaceAll("-?\\d+", "#"));
        }
        return out;
    }

    static int indent(String line) {
        int k = 0;
        while (k < line.length() && line.charAt(k) == ' ') {
            k++;
        }
        return k;
    }

    /** The plan's nodes and conditions alone, without what running them did. */
    static List<String> nodes(List<String> plan) {
        List<String> out = new ArrayList<>();
        for (String line : shape(plan)) {
            String t = line.trim();
            if (t.startsWith("Rows Removed by") || t.startsWith("Buckets:") || t.startsWith("Batches:") || t.startsWith("Heap Blocks:")) {
                continue;
            }
            out.add(line.replace(" (never executed)", "").replaceAll(" \\(actual [^)]*\\)", ""));
        }
        return out;
    }

    /** No node reading the quads used a buffer: a node that read none prints no Buffers line. */
    static void assertNoQuadBuffers(List<String> plan, String query) {
        for (int i = 0; i < plan.size(); i++) {
            if (!plan.get(i).contains(" on rdf_quads")) {
                continue;
            }
            int depth = indent(plan.get(i));
            // the node's own detail lines, indented under it (the plan's closing "Planning: Buffers" is not the node's)
            for (int j = i + 1; j < plan.size() && !plan.get(j).contains("->") && indent(plan.get(j)) > depth; j++) {
                assertFalse(plan.get(j).trim().startsWith("Buffers:"), query + " read quads:\n" + String.join("\n", plan));
            }
        }
    }
}
