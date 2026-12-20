// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.graph.lens.GraphLens;
import com.ash.suci.graph.lens.LensOptions;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgDock;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.persistence.epoch.PgEpochClock;
import com.ash.suci.persistence.epoch.VisibleNow;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;

/**
 * A random graph world for the Graph Lens tests, in a database of its own on the relay's PostgreSQL (the outbox cursor waits for the
 * server-wide snapshot horizon, which another build's long transaction on the shared server would hold back): a Directory of wings, stacks
 * and volumes; Editions with their graphs, Domain KG slices, mention slices, KG reference graphs and a Shelf graph; IRIs whose order in
 * UTF-16 and in code points differ; literals, types, labels and blank nodes the Lens must leave out. Everything is written through the
 * graph store's own writer, so the outbox sees it as the server would.
 */
final class LensWorld implements AutoCloseable {

    static final CallNumber BANK = CallNumber.parse("o=Bank");
    static final String TYPE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";
    static final String LABEL = "http://www.w3.org/2000/01/rdf-schema#label";

    final String admin, user, password, name, url;
    final HikariDataSource ds;
    final PgEpochClock clock;
    final VisibleNow visible;
    final PgTransactionalWriter writer;
    final PgGraphReader reader;
    final List<CallNumber> nodes = new ArrayList<>();
    final List<UUID> volumes = new ArrayList<>();
    final List<String> entities = new ArrayList<>();
    final Random rnd;
    final Map<UUID, Integer> versions = new HashMap<>();
    final List<UUID> cards = new ArrayList<>();
    final List<UUID> quarantined = new ArrayList<>();
    final Map<UUID, List<String>> cardGraphs = new HashMap<>();
    final List<String> referenceGraphs = new ArrayList<>();
    GraphLens lens;
    long changes;

    LensWorld(long seed, int stacks, int volumesPerStack, int entityCount) throws Exception {
        rnd = new Random(seed);
        String main = System.getenv("SUCI_TEST_DB_URL");
        admin = System.getenv().getOrDefault("SUCI_TEST_RELAY_DB_URL", main);
        Assumptions.assumeTrue(admin != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        password = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_lens_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, password)) {
            SchemaFile.build(c);
        }
        ds = Database.open(new SuciConfig.Database(url, user, password, 12), "lens");
        writer = new PgTransactionalWriter(ds);
        reader = new PgGraphReader(ds);
        PgDirectory dir = new PgDirectory(ds);
        dir.add(BANK, NodeType.LIBRARY, "Bank");
        nodes.add(BANK);
        List<CallNumber> wings = new ArrayList<>();
        for (int w = 0; w < 3; w++) {
            CallNumber wing = CallNumber.parse("ou=W" + w + ",o=Bank");
            dir.add(wing, NodeType.WING, "W" + w);
            wings.add(wing);
            nodes.add(wing);
        }
        for (int s = 0; s < stacks; s++) {
            CallNumber stack = CallNumber.parse("ou=S" + s + "," + wings.get(s % wings.size()));
            dir.add(stack, NodeType.STACK, "S" + s);
            nodes.add(stack);
            for (int v = 0; v < volumesPerStack; v++) {
                CallNumber vol = CallNumber.parse("cn=V" + s + "-" + v + "," + stack);
                volumes.add(dir.add(vol, NodeType.VOLUME, "V" + s + "-" + v).id());
                nodes.add(vol);
            }
        }
        sql("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
        kg("risk", "ou=W0,o=Bank");
        kg("ops", "ou=S1,ou=W1,o=Bank");
        // IRIs whose order differs between UTF-16 units and code points: the Lens must sort as SQL's COLLATE "C" does
        String[] marks = {"", "é", "ﬀ", "😀", "Z", "a"};
        for (int k = 0; k < entityCount; k++) {
            entities.add("urn:e:" + marks[k % marks.length] + Integer.toString(k, 36));
        }
        clock = new PgEpochClock(ds, this::listener).start();
        visible = new VisibleNow(ds, clock, Duration.ofSeconds(30), Duration.ofMillis(100)).start();
        if (!clock.awaitListening(15_000)) {
            throw new IllegalStateException("the epoch listener did not start");
        }
    }

    GraphLens startLens(LensOptions options) {
        lens = new GraphLens(ds, clock, visible, options).start();
        return lens;
    }

    /** Waits until the Lens is ready and has applied everything committed (and VisibleNow too). */
    boolean awaitCurrent(long millis) throws Exception {
        long until = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < until) {
            long head, pub;
            try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                    "SELECT COALESCE((SELECT max(position) FROM graph_outbox), 0), COALESCE((SELECT max(position) FROM publication_log), 0)")) {
                rs.next();
                head = rs.getLong(1);
                pub = rs.getLong(2);
            }
            if (lens.current() && lens.applied() >= head && visible.view().ready() && visible.view().applied() >= pub) {
                return true;
            }
            Thread.sleep(50);
        }
        return false;
    }

    private void kg(String slug, String node) throws SQLException {
        sql("INSERT INTO domain_kgs (slug, iri, display_name, node_id, created_by) SELECT '" + slug + "', 'urn:kg:" + slug + "', '" + slug
                + "', node_id, 'setup' FROM library_nodes WHERE call_number = '" + node + "'");
    }

    // ------------------------------------------------------------------------------------------------------------------------- seed

    /** Cards for every volume, KG reference graphs and a Shelf graph. */
    void seed(int cardsPerVolume, int edgesPerGraph) throws Exception {
        for (UUID vol : volumes) {
            for (int k = 0; k < cardsPerVolume; k++) {
                publish(vol, edgesPerGraph, rnd.nextInt(8) != 0);
            }
        }
        for (String g : List.of("urn:kg:risk", "urn:kg:risk/reference", "urn:kg:ops/reference")) {
            create(g, GraphTier.DOMAIN, edgesPerGraph * 2);
            referenceGraphs.add(g);
        }
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            PgTransactionalWriter.place(c, new Term.Iri("urn:focus:shelf-1"), GraphTier.SHELF, nodes.get(4));
            c.commit();
        }
        create("urn:focus:shelf-1", GraphTier.SHELF, edgesPerGraph);
    }

    /** A new Edition of {@code vol}: its card, its graph, often a Domain KG slice and a mentions slice; published or held back. */
    UUID publish(UUID vol, int edges, boolean publish) throws Exception {
        int version = versions.merge(vol, 1, Integer::sum);
        String graph = "urn:dn:v=" + version + ",vol=" + vol;
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            UUID card;
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, "
                    + "signing_key_id, signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri) VALUES (?, ?, ?, repeat('a', 64), "
                    + "'\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', ?) RETURNING card_id")) {
                ps.setObject(1, vol);
                ps.setInt(2, version);
                ps.setString(3, "v=" + version + "," + vol);
                ps.setString(4, graph);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    card = (UUID) rs.getObject(1);
                }
            }
            List<GraphChange> ch = new ArrayList<>();
            List<String> graphs = new ArrayList<>();
            ch.add(new GraphChange.CreateGraph("ed:" + card, new Term.Iri(graph), GraphTier.EDITION, quads(graph, edges)));
            graphs.add(graph);
            if (rnd.nextInt(3) != 0) {
                String slice = (rnd.nextBoolean() ? "urn:kg:risk/" : "urn:kg:ops/") + card;
                ch.add(new GraphChange.CreateGraph("sl:" + card, new Term.Iri(slice), GraphTier.DOMAIN, quads(slice, edges / 2)));
                graphs.add(slice);
            }
            if (rnd.nextInt(3) == 0) {
                String m = "urn:kg:mentions/" + card;
                ch.add(new GraphChange.CreateGraph("mn:" + card, new Term.Iri(m), GraphTier.DOMAIN, quads(m, edges / 3)));
                graphs.add(m);
            }
            writer.apply(c, ch);
            if (publish) {
                event(c, card, "PUBLISHED");
            }
            c.commit();
            cards.add(card);
            cardGraphs.put(card, graphs);
            changes++;
            return card;
        }
    }

    private void create(String graph, GraphTier tier, int edges) throws Exception {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            writer.apply(c, List.of(new GraphChange.CreateGraph("cr:" + graph + ":" + UUID.randomUUID(), new Term.Iri(graph), tier, quads(graph, edges))));
            c.commit();
        }
    }

    /** Random statements: object edges with locality (so neighbourhoods overlap), types, labels, literals and blank nodes. */
    List<Quad> quads(String graph, int edges) {
        Term.Iri g = new Term.Iri(graph);
        Set<Quad> out = new LinkedHashSet<>();
        int centre = rnd.nextInt(entities.size());
        for (int k = 0; k < edges; k++) {
            Term.Iri s = entity(centre), o = entity(centre);
            int kind = rnd.nextInt(20);
            if (kind == 0) {
                out.add(new Quad(g, s, new Term.Iri(TYPE), new Term.Iri("urn:t:" + (char) ('A' + rnd.nextInt(3)))));
            } else if (kind == 1) {
                out.add(new Quad(g, s, new Term.Iri(LABEL), Term.Literal.of("label " + s.value().length())));
            } else if (kind == 2) {
                out.add(new Quad(g, s, new Term.Iri("urn:p:lit"), Term.Literal.of("v" + rnd.nextInt(100))));
            } else if (kind == 3) {
                out.add(new Quad(g, new Term.BlankNode("b" + rnd.nextInt(5)), new Term.Iri("urn:p:0"), o));
            } else if (kind == 4) {
                // a hub: a neighbourhood that reaches it is crowded, so its leaves are grouped by type (LOD)
                out.add(new Quad(g, new Term.Iri(entities.getFirst()), new Term.Iri("urn:p:hub"), new Term.Iri(entities.get(rnd.nextInt(entities.size())))));
            } else {
                out.add(new Quad(g, s, new Term.Iri("urn:p:" + rnd.nextInt(6)), o));
            }
        }
        return new ArrayList<>(out);
    }

    private Term.Iri entity(int centre) {
        int span = rnd.nextInt(10) == 0 ? entities.size() : Math.min(entities.size(), 40);
        return new Term.Iri(entities.get(Math.floorMod(centre + rnd.nextInt(span) - span / 2, entities.size())));
    }

    // ---------------------------------------------------------------------------------------------------------------------- mutate

    /** One random change of graphs, publication or windows, as ingest, holds, shreds and window changes make them. */
    String mutate(int edges) throws Exception {
        UUID vol = volumes.get(rnd.nextInt(volumes.size()));
        int what = rnd.nextInt(11);
        changes++;
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            String did;
            switch (what) {
                case 0, 1 -> {
                    c.rollback();
                    publish(vol, edges, rnd.nextInt(5) != 0);
                    return "publish";
                }
                case 2 -> {
                    UUID card = pick();
                    event(c, card, "QUARANTINED");
                    quarantined.add(card);
                    did = "quarantine";
                }
                case 3 -> {
                    if (quarantined.isEmpty()) {
                        c.rollback();
                        return "none";
                    }
                    PgDock.released(c, quarantined.remove(rnd.nextInt(quarantined.size())), "test", "{}");
                    did = "release";
                }
                case 4 -> {
                    UUID card = pick();
                    event(c, card, rnd.nextBoolean() ? "HELD" : "SUPERSEDED");
                    did = "hold";
                }
                case 5 -> {
                    UUID card = pick();
                    event(c, card, "SHREDDED");
                    List<GraphChange> drops = new ArrayList<>();
                    for (String g : cardGraphs.getOrDefault(card, List.of())) {
                        drops.add(new GraphChange.DropGraph("drop:" + g + ":" + UUID.randomUUID(), new Term.Iri(g), "shred"));
                    }
                    if (!drops.isEmpty()) {
                        writer.apply(c, drops);
                    }
                    cards.remove(card);
                    did = "shred";
                }
                case 6, 7 -> {
                    try (PreparedStatement ps = c.prepareStatement("UPDATE volume_windows SET tx_to = now() WHERE volume_node_id = ? AND tx_to IS NULL")) {
                        ps.setObject(1, vol);
                        ps.executeUpdate();
                    }
                    Instant soon = Instant.now().plusMillis(300 + rnd.nextInt(1500));
                    Instant effective = null, expires = null;
                    switch (rnd.nextInt(4)) {
                        case 0 -> expires = soon;
                        case 1 -> effective = soon;
                        case 2 -> expires = Instant.now().minusSeconds(1);
                        default -> {
                        }
                    }
                    try (PreparedStatement ps = c.prepareStatement("INSERT INTO volume_windows (volume_node_id, effective_at, expires_at, set_by) VALUES (?, ?, ?, 'test')")) {
                        ps.setObject(1, vol);
                        ps.setObject(2, ts(effective));
                        ps.setObject(3, ts(expires));
                        ps.executeUpdate();
                    }
                    did = "window";
                }
                case 8, 9 -> {
                    String g = referenceGraphs.get(rnd.nextInt(referenceGraphs.size()));
                    List<Quad> q = quads(g, Math.max(2, edges / 3));
                    writer.apply(c, List.of(rnd.nextBoolean() ? new GraphChange.AddQuads("add:" + UUID.randomUUID(), q)
                            : new GraphChange.RemoveQuads("rm:" + UUID.randomUUID(), existing(c, g))));
                    did = "reference";
                }
                default -> {
                    String g = referenceGraphs.get(rnd.nextInt(referenceGraphs.size()));
                    writer.apply(c, List.of(new GraphChange.DropGraph("drop:" + g + ":" + UUID.randomUUID(), new Term.Iri(g), "test")));
                    writer.apply(c, List.of(new GraphChange.CreateGraph("re:" + g + ":" + UUID.randomUUID(), new Term.Iri(g), GraphTier.DOMAIN,
                            quads(g, edges))));
                    did = "recreate";
                }
            }
            c.commit();
            return did;
        }
    }

    /** Some statements of a graph as they stand, to retire. */
    private List<Quad> existing(Connection c, String graph) throws SQLException {
        List<Quad> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT ts.lexical, tp.lexical, tob.lexical FROM rdf_quads q JOIN rdf_graphs g ON g.graph_id = q.g "
                + "JOIN rdf_terms ts ON ts.term_id = q.s JOIN rdf_terms tp ON tp.term_id = q.p JOIN rdf_terms tob ON tob.term_id = q.o "
                + "WHERE g.iri = ? AND q.tx_to IS NULL AND ts.kind = 1 AND tob.kind = 1 ORDER BY random() LIMIT 5")) {
            ps.setString(1, graph);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Quad(new Term.Iri(graph), new Term.Iri(rs.getString(1)), new Term.Iri(rs.getString(2)), new Term.Iri(rs.getString(3))));
                }
            }
        }
        if (out.isEmpty()) {
            out.add(new Quad(new Term.Iri(graph), new Term.Iri("urn:e:none"), new Term.Iri("urn:p:0"), new Term.Iri("urn:e:none")));
        }
        return out;
    }

    private UUID pick() {
        return cards.get(rnd.nextInt(cards.size()));
    }

    static void event(Connection c, UUID card, String kind) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO edition_events (card_id, kind, actor) VALUES (?, ?, 'test')")) {
            ps.setObject(1, card);
            ps.setString(2, kind);
            ps.executeUpdate();
        }
    }

    static OffsetDateTime ts(Instant t) {
        return t == null ? null : t.atOffset(ZoneOffset.UTC);
    }

    // ----------------------------------------------------------------------------------------------------------------------- scopes

    /**
     * A random reader's scope, now: one to three allowed subtrees, some denied inside them, sometimes an agent's (its own card met with its
     * human's), sometimes narrowed to tiers or KGs.
     */
    GraphScope scope(Random r) {
        SubtreeScope s = randomCard(r);
        if (r.nextInt(4) == 0) {
            s = SubtreeScope.intersect(s, randomCard(r));               // an agent reads no more than the person behind it
        }
        if (s.allowed().isEmpty()) {
            s = new SubtreeScope(List.of(BANK), List.of());
        }
        Instant now = Instant.now();
        Set<GraphTier> tiers = switch (r.nextInt(6)) {
            case 0 -> EnumSet.of(GraphTier.EDITION);
            case 1 -> EnumSet.of(GraphTier.DOMAIN);
            case 2 -> EnumSet.allOf(GraphTier.class);
            default -> null;
        };
        Set<Term.Iri> kgs = switch (r.nextInt(6)) {
            case 0 -> Set.of(new Term.Iri("urn:kg:risk"));
            case 1 -> Set.of(new Term.Iri("urn:kg:mentions"), new Term.Iri("urn:kg:ops"));
            default -> null;
        };
        GraphScope.Rule.Subtrees rule = new GraphScope.Rule.Subtrees(s.allowed(), s.denied(), now, now, tiers, kgs);
        return new GraphScope(rule, now, "probe", null);
    }

    private SubtreeScope randomCard(Random r) {
        List<CallNumber> allowed = new ArrayList<>(), denied = new ArrayList<>();
        int n = 1 + r.nextInt(3);
        for (int k = 0; k < n; k++) {
            allowed.add(r.nextInt(5) == 0 ? BANK : nodes.get(r.nextInt(nodes.size())));
        }
        int d = r.nextInt(3);
        for (int k = 0; k < d; k++) {
            denied.add(nodes.get(1 + r.nextInt(nodes.size() - 1)));
        }
        return new SubtreeScope(allowed, denied);
    }

    // -------------------------------------------------------------------------------------------------------------------------- SQL

    void sql(String statement) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(statement);
        }
    }

    Connection listener() throws SQLException {
        Properties p = new Properties();
        p.setProperty("user", user);
        p.setProperty("password", password);
        p.setProperty("socketTimeout", "30");
        p.setProperty("currentSchema", "suci");
        p.setProperty("ApplicationName", "suci-epochs-lens");
        return DriverManager.getConnection(url, p);
    }

    /** True when a time boundary of what readers see lies in (from, to]: an answer computed on either side may differ for that reason. */
    boolean boundaryBetween(Instant from, Instant to) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM ("
                + "SELECT effective_at t FROM volume_windows UNION ALL SELECT expires_at FROM volume_windows "
                + "UNION ALL SELECT effective_at FROM catalog_cards UNION ALL SELECT expires_at FROM catalog_cards"
                + ") b WHERE t > ? AND t <= ?)")) {
            ps.setObject(1, ts(from.minusMillis(50)));
            ps.setObject(2, ts(to.plusMillis(50)));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    @Override
    public void close() throws SQLException {
        if (lens != null) {
            lens.close();
        }
        visible.close();
        clock.close();
        ds.close();
        try (Connection c = DriverManager.getConnection(admin, user, password); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }
}
