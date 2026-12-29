// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.graph.kit.Oracle;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.pg.query.SqlCompiler;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.query.SparqlParser;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * At a modest size (200,000 quads in 200 graphs), a two-hop query is answered with an index lookup per hop and no sequential scan of
 * the quads; the load and query times are printed for the record.
 */
class PgGraphExplainTest {

    static final String EX = "http://ex.org/";

    @Test
    void eachHopIsAnIndexLookup() throws Exception {
        try (GraphTestDatabase db = GraphTestDatabase.create()) {
            PgTransactionalWriter w = new PgTransactionalWriter(db.ds);
            Random r = new Random(7);
            Term.Iri link = new Term.Iri(EX + "link");
            Term.Iri type = new Term.Iri(EX + "type");
            int subjects = 50_000;
            int graphs = 200;
            long t0 = System.nanoTime();
            try (Connection c = db.ds.getConnection()) {
                c.setAutoCommit(false);
                GraphTestDatabase.domainKg(c, "big", CallNumber.parse("ou=Big,o=Bank"));
                for (int g = 0; g < graphs; g++) {
                    Term.Iri gi = new Term.Iri("urn:kg:big/" + g);
                    List<Quad> qs = new ArrayList<>();
                    for (int s = g * (subjects / graphs); s < (g + 1) * (subjects / graphs); s++) {
                        Term.Iri si = new Term.Iri(EX + "n" + s);
                        qs.add(new Quad(gi, si, type, new Term.Iri(EX + "T" + (s % 10))));
                        for (int k = 0; k < 3; k++) {
                            qs.add(new Quad(gi, si, link, new Term.Iri(EX + "n" + r.nextInt(subjects))));
                        }
                    }
                    PgTransactionalWriter.place(c, gi, GraphTier.DOMAIN, CallNumber.parse("ou=Big,o=Bank"));
                    w.apply(c, List.of(new GraphChange.CreateGraph("big-" + g, gi, GraphTier.DOMAIN, qs)));
                    if (g % 20 == 19) {
                        c.commit();
                    }
                }
                c.commit();
            }
            long loaded = System.nanoTime();
            long quads;
            try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
                st.execute("ANALYZE rdf_quads, rdf_terms, rdf_graphs");
                try (ResultSet rs = st.executeQuery("SELECT count(*) FROM rdf_quads")) {
                    rs.next();
                    quads = rs.getLong(1);
                }
            }
            assertTrue(quads > 199_900, "about 200,000 distinct quads (a repeated random link counts once): " + quads);
            Instant later = Instant.now().plusSeconds(86_400);
            GraphScope scope = new GraphScope(new GraphScope.Rule.Subtrees(List.of(CallNumber.parse("o=Bank")), List.of(), later, later), later, "x", null);
            String query = "PREFIX ex: <" + EX + "> SELECT ?b ?c WHERE { ex:n17 ex:link ?b . ?b ex:link ?c }";
            QueryPlan plan = SparqlParser.parse(query).plan();
            String explained;
            try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
                String sql = SqlCompiler.compile(c, plan, scope, false, 10_001).sql();
                StringBuilder sb = new StringBuilder();
                try (ResultSet rs = st.executeQuery("EXPLAIN (ANALYZE, COSTS OFF, TIMING OFF, SUMMARY ON) " + sql)) {
                    while (rs.next()) {
                        sb.append(rs.getString(1)).append('\n');
                    }
                }
                explained = sb.toString();
            }
            PgGraphReader reader = new PgGraphReader(db.ds);
            int rows = Oracle.rows(reader.select(plan, scope, QueryLimits.DEFAULT)).size();
            int runs = 20;
            long q0 = System.nanoTime();
            for (int i = 0; i < runs; i++) {
                Oracle.rows(reader.select(plan, scope, QueryLimits.DEFAULT));
            }
            long q1 = System.nanoTime();
            System.out.printf("[graph-explain] loaded %,d quads in %.1f s (%,.0f quads/s through the transactional writer)%n", quads,
                    (loaded - t0) / 1e9, quads / ((loaded - t0) / 1e9));
            System.out.printf("[graph-explain] two-hop query: %d rows, %.2f ms per call end to end (mean of %d, warm)%n", rows,
                    (q1 - q0) / 1e6 / runs, runs);
            System.out.println("[graph-explain] plan:\n" + explained);
            assertTrue(rows > 0, "the query finds something");
            assertFalse(explained.matches("(?s).*Seq Scan on rdf_quads.*"), "no sequential scan of the quads:\n" + explained);
            assertTrue(explained.matches("(?s).*Index (Only )?Scan using rdf_quads_p\\d+_(s_p_o|spo)\\w* on rdf_quads.*")
                    || explained.matches("(?s).*Index (Only )?Scan using \\S+ on rdf_quads_p\\d+.*"), "hops are index lookups:\n" + explained);
        }
    }
}
