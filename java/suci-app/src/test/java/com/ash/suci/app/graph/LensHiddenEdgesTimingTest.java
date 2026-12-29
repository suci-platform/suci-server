// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.graph.lens.GraphLens;
import com.ash.suci.graph.lens.LensOptions;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.model.TermIds;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.persistence.epoch.PgEpochClock;
import com.ash.suci.persistence.epoch.VisibleNow;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.PGConnection;

/**
 * What a visible anchor costs through the Lens does not grow with its edges in graphs the reader cannot see (Sprint 10, §4). Two anchors
 * with the same visible neighbourhood, one of them also the subject of {@link #HIDDEN} statements in hidden graphs: pooled K-S over 600
 * two-hop neighbourhoods a side, interleaved, the Lens on; fails at p ≤ 0.01 with D ≥ 0.1. The Lens reads only the graph runs the reader
 * may read, so the hidden statements are skipped by one binary search, never read.
 *
 * <p>1M hidden statements: about 60 MB of PostgreSQL and 20 MB of Lens on a machine with tens of GB free, a scale the shared build machine
 * takes without strain (the 10M figures are the benchmark's).
 */
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LensHiddenEdgesTimingTest {

    static final int HIDDEN = 1_000_000, PREDICATES = 1_000, FAN = 20, SECOND = 3;
    static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void aVisibleAnchorWithAMillionHiddenEdgesTakesTheSameTime() throws Exception {
        String main = System.getenv("SUCI_TEST_DB_URL");
        // the main test server, not the relay's: the relay's container has a small memory ceiling, and this much data does not belong there
        String admin = main;
        Assumptions.assumeTrue(admin != null);
        String user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres"), pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        String name = "suci_lens_hidden_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        String url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try {
            try (Connection c = DriverManager.getConnection(url, user, pw)) {
                SchemaFile.build(c);
            }
            try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, user, pw, 8), "lens-hidden")) {
                run(ds, url, user, pw);
            }
        } finally {
            try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            }
        }
    }

    private void run(HikariDataSource ds, String url, String user, String pw) throws Exception {
        PgDirectory dir = new PgDirectory(ds);
        CallNumber bank = CallNumber.parse("o=Bank"), open = CallNumber.parse("ou=Open,o=Bank"), closed = CallNumber.parse("ou=Closed,o=Bank");
        dir.add(bank, NodeType.LIBRARY, "Bank");
        dir.add(open, NodeType.WING, "Open");
        dir.add(closed, NodeType.WING, "Closed");
        String p = "urn:t:next";
        try (Connection c = ds.getConnection()) {
            PGConnection pg = c.unwrap(PGConnection.class);
            StringBuilder terms = new StringBuilder();
            term(terms, p);
            for (String root : List.of("a", "b")) {
                term(terms, "urn:t:" + root);
                for (int k = 0; k < FAN; k++) {
                    term(terms, "urn:t:" + root + k);
                    for (int j = 0; j < SECOND; j++) {
                        term(terms, "urn:t:" + root + k + "-" + j);
                    }
                }
            }
            for (int k = 0; k < PREDICATES; k++) {
                term(terms, "urn:h:p" + k);
            }
            for (int k = 0; k < HIDDEN / PREDICATES; k++) {
                term(terms, "urn:h:o" + k);
            }
            pg.getCopyAPI().copyIn("COPY rdf_terms (term_id, kind, lexical, term_hash) FROM STDIN (FORMAT csv)", new StringReader(terms.toString()));
            // reference data of a Domain KG at each Wing: the database places a DOMAIN graph at its KG's node (a SHELF graph can no longer be
            // placed by hand, Sprint 13)
            try (Statement st = c.createStatement()) {
                st.execute("INSERT INTO domain_kgs (slug, iri, display_name, node_id, created_by) SELECT lower(display_name), 'urn:kg:' || lower(display_name), "
                        + "display_name, node_id, 'test' FROM library_nodes WHERE node_type = 'WING'");
            }
            StringBuilder graphs = new StringBuilder("urn:kg:open/g,DOMAIN\n");
            for (int g = 0; g < 4; g++) {
                graphs.append("urn:kg:closed/g").append(g).append(",DOMAIN\n");
            }
            pg.getCopyAPI().copyIn("COPY rdf_graphs (iri, tier) FROM STDIN (FORMAT csv)", new StringReader(graphs.toString()));
            long openId = 0;
            long[] closedId = new long[4];
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT iri, graph_id FROM rdf_graphs")) {
                while (rs.next()) {
                    if (rs.getString(1).equals("urn:kg:open/g")) {
                        openId = rs.getLong(2);
                    } else {
                        closedId[rs.getString(1).charAt(rs.getString(1).length() - 1) - '0'] = rs.getLong(2);
                    }
                }
            }
            long pid = id(p);
            StringBuilder quads = new StringBuilder();
            for (String root : List.of("a", "b")) {
                for (int k = 0; k < FAN; k++) {
                    quad(quads, openId, id("urn:t:" + root), pid, id("urn:t:" + root + k));
                    for (int j = 0; j < SECOND; j++) {
                        quad(quads, openId, id("urn:t:" + root + k), pid, id("urn:t:" + root + k + "-" + j));
                    }
                }
            }
            pg.getCopyAPI().copyIn("COPY rdf_quads (g, s, p, o) FROM STDIN (FORMAT csv)", new StringReader(quads.toString()));
            long a = id("urn:t:a");
            long[] hp = new long[PREDICATES];
            for (int k = 0; k < PREDICATES; k++) {
                hp[k] = id("urn:h:p" + k);
            }
            for (int g = 0; g < 4; g++) {
                // the hidden statements of "a": a quarter in each closed graph, written a graph at a time
                StringBuilder hidden = new StringBuilder();
                for (int o = g; o < HIDDEN / PREDICATES; o += 4) {
                    long oid = id("urn:h:o" + o);
                    for (int k = 0; k < PREDICATES; k++) {
                        quad(hidden, closedId[g], a, hp[k], oid);
                    }
                }
                pg.getCopyAPI().copyIn("COPY rdf_quads (g, s, p, o) FROM STDIN (FORMAT csv)", new StringReader(hidden.toString()));
            }
            try (Statement st = c.createStatement()) {
                st.execute("ANALYZE rdf_terms");
                st.execute("ANALYZE rdf_quads");
                st.execute("ANALYZE rdf_graphs");
            }
        }
        PgEpochClock clock = new PgEpochClock(ds, () -> {
            Properties pr = new Properties();
            pr.setProperty("user", user);
            pr.setProperty("password", pw);
            pr.setProperty("currentSchema", "suci");
            pr.setProperty("ApplicationName", "suci-epochs-lens-hidden");
            return DriverManager.getConnection(url, pr);
        }).start();
        try (clock; VisibleNow visible = new VisibleNow(ds, clock, Duration.ofSeconds(30), Duration.ofMillis(100)).start();
                GraphLens lens = new GraphLens(ds, clock, visible, LensOptions.DEFAULTS).start()) {
            assertTrue(clock.awaitListening(15_000));
            long until = System.currentTimeMillis() + 180_000;
            while (!lens.current() && System.currentTimeMillis() < until) {
                Thread.sleep(50);
            }
            assertTrue(lens.current(), "the Lens built: " + lens.health());
            assertTrue(lens.lastBuild()[1] >= HIDDEN, "the hidden statements are in the Lens: " + lens.health());

            PgGraphReader reader = new PgGraphReader(ds);
            int timed = GraphLeakageServerTest.TIMED, warm = GraphLeakageServerTest.WARM_UP;
            double[] h = new double[timed], v = new double[timed];
            int[] answered = new int[2];
            String[] shape = new String[2];
            for (int i = -warm; i < timed; i++) {
                boolean hiddenFirst = (i & 1) == 0;
                for (int side = 0; side < 2; side++) {
                    boolean withHidden = hiddenFirst == (side == 0);
                    long t0 = System.nanoTime();
                    Optional<Explorer.Neighbourhood> n = neighbourhood(lens, reader, ds, open, withHidden ? "urn:t:a" : "urn:t:b");
                    long d = System.nanoTime() - t0;
                    if (i >= 0) {
                        (withHidden ? h : v)[i] = d;
                        answered[withHidden ? 0 : 1] += n.isPresent() ? 1 : 0;
                    }
                    if (n.isPresent()) {
                        shape[withHidden ? 0 : 1] = n.get().nodes().size() + " nodes, " + n.get().edges().size() + " edges";
                    }
                }
            }
            assertEquals(shape[0], shape[1], "the two anchors look the same to the reader");
            double d = GraphLeakageServerTest.ksD(h, v), pv = GraphLeakageServerTest.ksPValue(h, v);
            double[] hs = h.clone(), vs = v.clone();
            Arrays.sort(hs);
            Arrays.sort(vs);
            String summary = "K-S visible anchor with " + HIDDEN + " hidden edges vs none, Lens on: n = " + timed + " a side, D = " + d + ", p = " + pv
                    + ", medians " + hs[timed / 2] / 1e3 + " µs and " + vs[timed / 2] / 1e3 + " µs; answered by the Lens " + answered[0] + " and " + answered[1]
                    + "; " + shape[0];
            System.out.println(summary);
            assertTrue(answered[0] >= timed * 9 / 10 && answered[1] >= timed * 9 / 10, "the Lens answered both: " + summary);
            assertTrue(pv > 0.01 || d < GraphLeakageServerTest.MAX_D, "the two can be told apart by time: " + summary);
        }
    }

    private static Optional<Explorer.Neighbourhood> neighbourhood(GraphLens lens, PgGraphReader reader, HikariDataSource ds, CallNumber open, String root) {
        Instant now = Instant.now();
        GraphScope scope = new GraphScope(new GraphScope.Rule.Subtrees(List.of(open), List.of(), now, now, EnumSet.allOf(GraphTier.class), null), now, "probe", null);
        Explorer.Source sql = GraphQueries.explorerSource(reader, scope);
        Instant deadline = now.plusSeconds(20);
        return LensReads.run(lens, sql, ds, scope, deadline, src -> new Explorer(src, deadline, Instant::now).neighbourhood(root, 2, 500));
    }

    private static long id(String iri) {
        return TermIds.id(new Term.Iri(iri));
    }

    private static void quad(StringBuilder out, long g, long s, long p, long o) {
        out.append(g).append(',').append(s).append(',').append(p).append(',').append(o).append('\n');
    }

    private static void term(StringBuilder out, String iri) {
        Term.Iri t = new Term.Iri(iri);
        out.append(TermIds.id(t)).append(",1,").append(iri).append(",\\x").append(HexFormat.of().formatHex(TermIds.hash(t))).append('\n');
    }
}
