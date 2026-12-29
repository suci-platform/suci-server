// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.lens.LensConfiguration;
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
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.PGConnection;

/**
 * The Graph Lens at the scale this shared build machine allows (the 10M-vertex figures are the benchmark's): its memory per million
 * edges, its build time, its speed against SQL on two- and three-hop neighbourhoods (the answers compared byte for byte, a hub past the
 * explorer's row cap among them), and the memory ceiling: above {@code max-memory-mb} it disables itself and {@code /health} says so.
 */
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class LensScaleTest {

    static final int ENTITIES = 40_000, GRAPHS = 400, EDGES = 200_000, HUB = 6_000, PROBES = 24;
    static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void memorySpeedAndTheCeiling() throws Exception {
        String main = System.getenv("SUCI_TEST_DB_URL");
        // the main test server, not the relay's: the relay's container has a small memory ceiling, and this much data does not belong there
        String admin = main;
        Assumptions.assumeTrue(admin != null);
        String user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres"), pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        String name = "suci_lens_scale_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        String url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try {
            try (Connection c = DriverManager.getConnection(url, user, pw)) {
                SchemaFile.build(c);
            }
            try (HikariDataSource ds = Database.open(new SuciConfig.Database(url, user, pw, 8), "lens-scale")) {
                run(ds, url, user, pw);
            }
        } finally {
            try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            }
        }
    }

    private void run(HikariDataSource ds, String url, String user, String pw) throws Exception {
        Random rnd = new Random(42);
        PgDirectory dir = new PgDirectory(ds);
        CallNumber bank = CallNumber.parse("o=Bank");
        dir.add(bank, NodeType.LIBRARY, "Bank");
        List<CallNumber> wings = new ArrayList<>(), stacks = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            CallNumber wing = CallNumber.parse("ou=W" + w + ",o=Bank");
            dir.add(wing, NodeType.WING, "W" + w);
            wings.add(wing);
            for (int s = 0; s < 5; s++) {
                CallNumber stack = CallNumber.parse("ou=S" + s + "," + wing);
                dir.add(stack, NodeType.STACK, "S" + s);
                stacks.add(stack);
            }
        }
        long t0 = System.nanoTime();
        try (Connection c = ds.getConnection()) {
            PGConnection pg = c.unwrap(PGConnection.class);
            StringBuilder terms = new StringBuilder();
            for (int k = 0; k < ENTITIES; k++) {
                term(terms, entity(k));
            }
            for (int p = 0; p < 10; p++) {
                term(terms, "urn:s:p" + p);
            }
            pg.getCopyAPI().copyIn("COPY rdf_terms (term_id, kind, lexical, term_hash) FROM STDIN (FORMAT csv)", new StringReader(terms.toString()));
            // reference data of a Domain KG at each Stack: the database places a DOMAIN graph at its KG's node (a SHELF graph can no longer be
            // placed by hand, Sprint 13)
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO domain_kgs (slug, iri, display_name, node_id, created_by) "
                    + "SELECT ?, 'urn:kg:' || ?, ?, node_id, 'test' FROM library_nodes WHERE ltree_path = ?::ltree")) {
                for (int k = 0; k < stacks.size(); k++) {
                    ps.setString(1, "s" + k);
                    ps.setString(2, "s" + k);
                    ps.setString(3, "s" + k);
                    ps.setString(4, stacks.get(k).ltree());
                    ps.executeUpdate();
                }
            }
            StringBuilder graphs = new StringBuilder();
            for (int g = 0; g < GRAPHS; g++) {
                graphs.append("urn:kg:s").append(g % stacks.size()).append("/g").append(g).append(",DOMAIN\n");
            }
            pg.getCopyAPI().copyIn("COPY rdf_graphs (iri, tier) FROM STDIN (FORMAT csv)", new StringReader(graphs.toString()));
            long[] gid = new long[GRAPHS];
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT iri, graph_id FROM rdf_graphs")) {
                while (rs.next()) {
                    gid[Integer.parseInt(rs.getString(1).substring(rs.getString(1).indexOf("/g") + 2))] = rs.getLong(2);
                }
            }
            Set<String> seen = new HashSet<>();
            StringBuilder quads = new StringBuilder();
            long hubId = TermIds.id(new Term.Iri(entity(0))), p0 = TermIds.id(new Term.Iri("urn:s:p0"));
            for (int k = 1; k <= HUB; k++) {
                quads.append(gid[0]).append(',').append(hubId).append(',').append(p0).append(',').append(TermIds.id(new Term.Iri(entity(k)))).append('\n');
                seen.add(0 + " " + 0 + " 0 " + k);
            }
            int made = HUB;
            while (made < EDGES) {
                int s = 1 + rnd.nextInt(ENTITIES - 1), o = Math.floorMod(s + rnd.nextInt(60) - 30, ENTITIES), p = rnd.nextInt(10), g = rnd.nextInt(GRAPHS);
                if (seen.add(g + " " + s + " " + p + " " + o)) {
                    quads.append(gid[g]).append(',').append(TermIds.id(new Term.Iri(entity(s)))).append(',').append(TermIds.id(new Term.Iri("urn:s:p" + p)))
                            .append(',').append(TermIds.id(new Term.Iri(entity(o)))).append('\n');
                    made++;
                }
            }
            pg.getCopyAPI().copyIn("COPY rdf_quads (g, s, p, o) FROM STDIN (FORMAT csv)", new StringReader(quads.toString()));
            try (Statement st = c.createStatement()) {
                st.execute("ANALYZE rdf_terms");
                st.execute("ANALYZE rdf_quads");
                st.execute("ANALYZE rdf_graphs");
            }
        }
        long loadMs = (System.nanoTime() - t0) / 1_000_000;
        PgEpochClock clock = new PgEpochClock(ds, () -> {
            Properties p = new Properties();
            p.setProperty("user", user);
            p.setProperty("password", pw);
            p.setProperty("currentSchema", "suci");
            p.setProperty("ApplicationName", "suci-epochs-lens-scale");
            return DriverManager.getConnection(url, p);
        }).start();
        try (clock; VisibleNow visible = new VisibleNow(ds, clock, Duration.ofSeconds(30), Duration.ofMillis(100)).start()) {
            assertTrue(clock.awaitListening(15_000));
            long b0 = System.nanoTime();
            try (GraphLens lens = new GraphLens(ds, clock, visible, LensOptions.DEFAULTS).start()) {
                long until = System.currentTimeMillis() + 180_000;
                while (!lens.current() && System.currentTimeMillis() < until) {
                    Thread.sleep(50);
                }
                assertTrue(lens.current(), "the Lens built: " + lens.health());
                long buildMs = (System.nanoTime() - b0) / 1_000_000;
                long[] built = lens.lastBuild();
                double mbPerMillion = built[0] / (1024.0 * 1024.0) / (built[1] / 1e6);

                PgGraphReader reader = new PgGraphReader(ds);
                double[] lensMs = new double[PROBES], sqlMs = new double[PROBES];
                int answered = 0, cut = 0;
                for (int k = 0; k < PROBES; k++) {
                    List<CallNumber> allowed = k % 3 == 0 ? List.of(bank) : List.of(wings.get(rnd.nextInt(wings.size())), wings.get(rnd.nextInt(wings.size())));
                    List<CallNumber> denied = k % 4 == 1 ? List.of(stacks.get(rnd.nextInt(stacks.size()))) : List.of();
                    Instant now = Instant.now();
                    GraphScope scope = new GraphScope(new GraphScope.Rule.Subtrees(allowed, denied, now, now, EnumSet.allOf(GraphTier.class), null), now, "probe", null);
                    String root = k % 10 == 0 ? entity(0) : entity(1 + rnd.nextInt(ENTITIES - 1));
                    int hops = 2 + (k % 2);
                    Explorer.Source sql = GraphQueries.explorerSource(reader, scope);
                    Instant far = Instant.now().plusSeconds(600);
                    long a = System.nanoTime();
                    Optional<Explorer.Neighbourhood> viaLens = LensReads.run(lens, sql, ds, scope, Instant.now().plusSeconds(30),
                            src -> new Explorer(src, far, Instant::now).neighbourhood(root, hops, 500));
                    long b = System.nanoTime();
                    Explorer.Neighbourhood bySql = new Explorer(sql, far, Instant::now).neighbourhood(root, hops, 500);
                    long c = System.nanoTime();
                    assertTrue(viaLens.isPresent(), "a quiet Lens answers");
                    answered++;
                    cut += bySql.truncated() ? 1 : 0;
                    assertEquals(JSON.writeValueAsString(bySql), JSON.writeValueAsString(viaLens.get()), "root " + root + ", " + hops + " hops");
                    lensMs[k] = (b - a) / 1e6;
                    sqlMs[k] = (c - b) / 1e6;
                }
                Arrays.sort(lensMs);
                Arrays.sort(sqlMs);
                System.out.printf("lens scale: %d edges, %d IRIs, %d graphs loaded in %d ms; built in %d ms; %.1f MB off-heap = %.1f MB per million edges; "
                        + "%d probes answered by the Lens (%d cut), all equal to SQL; neighbourhood p50 Lens %.1f ms vs SQL %.1f ms (%.1fx), p90 %.1f vs %.1f ms%n",
                        built[1], ENTITIES + 10, GRAPHS, loadMs, buildMs, built[0] / (1024.0 * 1024.0), mbPerMillion, answered, cut,
                        lensMs[PROBES / 2], sqlMs[PROBES / 2], sqlMs[PROBES / 2] / lensMs[PROBES / 2], lensMs[PROBES * 9 / 10], sqlMs[PROBES * 9 / 10]);
                assertTrue(cut > 0, "some answers were cut, the hub's past the row cap among them");
            }

            // the ceiling: a Lens that would hold more than it may disables itself, holds nothing, answers nothing, and says why
            try (GraphLens small = new GraphLens(ds, clock, visible, LensOptions.DEFAULTS.withMaxMemoryMb(2)).start()) {
                long until = System.currentTimeMillis() + 60_000;
                while (small.state() != GraphLens.State.DISABLED_MEMORY && System.currentTimeMillis() < until) {
                    Thread.sleep(50);
                }
                Map<String, Object> health = LensConfiguration.health(small);
                System.out.println("lens ceiling: " + health);
                assertEquals("DISABLED_MEMORY", health.get("state"));
                assertTrue(String.valueOf(health.get("reason")).contains("above the ceiling of 2 MB"), String.valueOf(health));
                assertFalse(health.containsKey("edges"), "it holds nothing");
                Instant now = Instant.now();
                GraphScope scope = new GraphScope(new GraphScope.Rule.Subtrees(List.of(bank), List.of(), now, now, null, null), now, "probe", null);
                assertTrue(small.route(com.ash.suci.graph.lens.LensPlans.edges(List.of(new Term.Iri(entity(1))), true, 10), scope, null, 0).isEmpty());
            }
        }
    }

    static String entity(int k) {
        return "urn:s:e" + k;
    }

    private static void term(StringBuilder out, String iri) {
        Term.Iri t = new Term.Iri(iri);
        out.append(TermIds.id(t)).append(",1,").append(iri).append(",\\x").append(HexFormat.of().formatHex(TermIds.hash(t))).append('\n');
    }
}
