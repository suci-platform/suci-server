// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.bench;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.graph.lens.GraphLens;
import com.ash.suci.graph.lens.LensOptions;
import com.ash.suci.graph.lens.LensPlans;
import com.ash.suci.graph.model.GraphTier;
import com.ash.suci.graph.model.Quad;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.bulk.BulkLoader;
import com.ash.suci.graph.pg.bulk.LoadOptions;
import com.ash.suci.graph.pg.bulk.LoadReport;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.pg.write.PgTransactionalWriter;
import com.ash.suci.graph.plan.Expr;
import com.ash.suci.graph.plan.QueryPlan;
import com.ash.suci.graph.spi.GraphChange;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.graph.spi.Solutions;
import com.ash.suci.llm.Gateway;
import com.ash.suci.llm.LlmGateway;
import com.ash.suci.llm.LlmSettings;
import com.ash.suci.llm.Prompt;
import com.ash.suci.llm.provider.StubProvider;
import com.ash.suci.llm.spi.Completion;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.llm.store.LlmPolicies;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgFacts;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.persistence.epoch.PgEpochClock;
import com.ash.suci.persistence.epoch.VisibleNow;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * {@code suci-eval bench} (Sprint 10, §6): a synthetic bank KG in a database of its own, and what it costs to load it, to read it through SQL
 * and through the Graph Lens, to publish into it, to move an epoch between three nodes, to call the Tier 3 gateway (against the local stub)
 * and to query facts. The database and the scratch folder are removed at the end, and a disk guard stops the run if the disk fills.
 *
 * <p>Three nodes are three in-process epoch clocks, each with its own listener connection to the one database: that is the whole of what
 * a node does for epochs, so the figure is the propagation itself, without three servers' start-up and ports.
 *
 * <p>What a "hop" is: the explorer's read. Each hop is one {@link LensPlans#edges} read out of the frontier and one into it (at most 2,000 rows
 * each), the new IRIs becoming the next frontier (at most 2,000, in IRI order), so SQL and the Lens are asked the same questions and must
 * return the same nodes. "Path" is the anchored SPARQL path {@code <root> (p0|...|p9){1,3} ?x} (at most 1,000 rows): the Lens defers paths,
 * so it is measured on SQL only.
 */
public final class Bench {

    static final CallNumber BANK = CallNumber.parse("o=Bank");
    static final int READ_CAP = 2_000, FRONTIER_CAP = 2_000, PATH_CAP = 1_000;
    static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private final BenchConfig c;
    private final Gen gen;
    private final Path scratch;
    private final String dbName = "suci_bench_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private String url;
    private HikariDataSource ds;
    private final Map<String, Object> res = new LinkedHashMap<>();
    private final List<AutoCloseable> closers = new ArrayList<>();

    private Bench(BenchConfig c) {
        this.c = c;
        this.gen = new Gen(c);
        this.scratch = Path.of(c.scratch());
    }

    // -------------------------------------------------------------------------------------------------------------------------- command

    public static void main(String[] argv) throws Exception {
        Map<String, String> a = new HashMap<>();
        boolean small = false;
        for (int i = 0; i < argv.length; i++) {
            String k = argv[i];
            if (k.equals("--help") || k.equals("-h")) {
                System.out.println("""
                        suci-eval bench [--small] [--vertices N] [--quads N] [--editions N] [--wings N] [--stacks-per-wing N] [--principals N] [--probes N]
                          [--facts-cards N] [--publishes N] [--epoch-trials N] [--gateway-calls N] [--workers N] [--index-workers N] [--pool N]
                          [--lens-max-mb N] [--min-free-gb N] [--db-url JDBC] [--db-user U] [--db-password P] [--scratch DIR] [--out results.json] [--seed N]
                        Defaults: 10M vertices, 40M quads, 100k Editions, 1,000 Wings. Run under heavy.sh and nice (see suci-eval/bin/bench.sh).""");
                return;
            } else if (k.equals("--small")) {
                small = true;
            } else if (k.startsWith("--") && k.contains("=")) {
                a.put(k.substring(2, k.indexOf('=')), k.substring(k.indexOf('=') + 1));
            } else if (k.startsWith("--") && i + 1 < argv.length) {
                a.put(k.substring(2), argv[++i]);
            } else {
                throw new IllegalArgumentException("unknown argument " + k);
            }
        }
        BenchConfig cfg = (small ? BenchConfig.small() : BenchConfig.large()).with(a);
        Map<String, Object> r = run(cfg);
        System.out.println(JSON.writeValueAsString(r));
    }

    /** Runs everything at the scale given; writes the JSON to {@code out} when set, and returns it. */
    public static Map<String, Object> run(BenchConfig c) throws Exception {
        Bench b = new Bench(c);
        Runtime.getRuntime().addShutdownHook(new Thread(b::cleanup));
        Guard guard = new Guard(existing(b.scratch), c.minFreeGb(), b::cleanup);
        try {
            b.go();
        } finally {
            guard.close();
            b.cleanup();
        }
        if (c.out() != null) {
            Files.createDirectories(Path.of(c.out()).toAbsolutePath().getParent());
            JSON.writeValue(Path.of(c.out()).toFile(), b.res);
        }
        return b.res;
    }

    private static Path existing(Path p) {
        Path q = p.toAbsolutePath();
        while (q != null && !Files.exists(q)) {
            q = q.getParent();
        }
        return q == null ? Path.of("/") : q;
    }

    // ------------------------------------------------------------------------------------------------------------------------ the phases

    private void go() throws Exception {
        res.put("startedAt", Instant.now().toString());
        res.put("config", c.asMap());
        res.put("machineBefore", machine());
        Files.createDirectories(scratch);
        try (Connection a = DriverManager.getConnection(c.adminUrl(), c.user(), c.password()); Statement st = a.createStatement()) {
            st.execute("CREATE DATABASE " + dbName);
        }
        url = c.adminUrl().replaceFirst("/[^/?]*(\\?|$)", "/" + dbName + "$1");
        try (Connection k = DriverManager.getConnection(url, c.user(), c.password())) {
            SchemaFile.build(k);
        }
        ds = Database.open(new SuciConfig.Database(url, c.user(), c.password(), c.poolSize()), "bench");
        closers.add(ds);
        say("setup");
        setup();
        say("load");
        load();
        res.put("sizesAfterLoad", sizes());

        PgEpochClock[] clocks = new PgEpochClock[3];
        for (int n = 0; n < 3; n++) {
            clocks[n] = new PgEpochClock(ds, this::listener).start();
            closers.add(clocks[n]);
            if (!clocks[n].awaitListening(30_000)) {
                throw new IllegalStateException("the epoch listener of node " + n + " did not start");
            }
        }
        VisibleNow visible = new VisibleNow(ds, clocks[0], Duration.ofSeconds(30), Duration.ofMillis(100)).start();
        closers.add(visible);
        say("Lens build");
        lensBuild(clocks[0], visible);
        GraphLens lens = (GraphLens) closers.getLast();
        List<Principal> principals = principals();
        say("reads");
        reads(lens, principals);
        say("publish lag");
        publishLag(lens, visible);
        say("epochs");
        epochs(clocks);
        say("facts");
        facts(principals);
        say("gateway");
        gateway();
        res.put("sizesAtEnd", sizes());
        res.put("machineAfter", machine());
        res.put("finishedAt", Instant.now().toString());
    }

    private static void say(String phase) {
        System.err.println("bench " + Instant.now() + " " + phase);
    }

    private void setup() throws Exception {
        long t0 = System.nanoTime();
        PgDirectory dir = new PgDirectory(ds);
        dir.add(BANK, NodeType.LIBRARY, "Bank");
        try (Connection k = ds.getConnection(); Statement st = k.createStatement()) {
            st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'bench', '\\x00', '\\x00', 'LOCAL')");
            st.execute("CREATE TABLE bench_volumes (idx INT PRIMARY KEY, node_id UUID NOT NULL)");
            st.execute("INSERT INTO domain_kgs (slug, iri, display_name, node_id, created_by) SELECT 'risk', 'urn:kg:risk', 'risk', node_id, 'bench' "
                    + "FROM library_nodes WHERE call_number = 'o=Bank'");
        }
        for (int w = 0; w < c.wings(); w++) {
            dir.add(wing(w), NodeType.WING, "W" + w);
            for (int s = 0; s < c.stacksPerWing(); s++) {
                dir.add(stack(w, s), NodeType.STACK, "S" + s);
            }
        }
        int volumes = c.volumes();
        try (Connection k = ds.getConnection(); PreparedStatement ps = k.prepareStatement("INSERT INTO bench_volumes (idx, node_id) VALUES (?, ?)")) {
            for (int v = 0; v < volumes; v++) {
                int w = v % c.wings(), s = (v / c.wings()) % c.stacksPerWing(), n = v / (c.wings() * c.stacksPerWing());
                CallNumber vol = CallNumber.parse("cn=V" + n + "," + stack(w, s));
                ps.setInt(1, v);
                ps.setObject(2, dir.add(vol, NodeType.VOLUME, "V" + n).id());
                ps.addBatch();
                if (v % 1000 == 999) {
                    ps.executeBatch();
                }
            }
            ps.executeBatch();
        }
        long dirMs = (System.nanoTime() - t0) / 1_000_000;
        long t1 = System.nanoTime();
        int chunk = 5_000;
        for (int lo = 0; lo < c.editions(); lo += chunk) {
            int hi = Math.min(c.editions(), lo + chunk) - 1;
            try (Connection k = ds.getConnection(); PreparedStatement ps = k.prepareStatement(
                    "INSERT INTO catalog_cards (card_id, volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, protection, "
                            + "lake_format, lake_snapshot_ref, edition_graph_uri) SELECT md5('bench-card-' || i)::uuid, bv.node_id, (i / ?::int) + 1, 'bench:' || i, "
                            + "repeat('a', 64), '\\x00'::bytea, 'sk-test', '{}', 'NONE', 'delta', 's', 'urn:dn:bench:' || i FROM generate_series(?::int, ?::int) i "
                            + "JOIN bench_volumes bv ON bv.idx = i % ?::int ORDER BY i")) {
                ps.setInt(1, volumes);
                ps.setInt(2, lo);
                ps.setInt(3, hi);
                ps.setInt(4, volumes);
                ps.executeUpdate();
            }
        }
        long cardsMs = (System.nanoTime() - t1) / 1_000_000;
        long t2 = System.nanoTime();
        for (int lo = 1; lo <= c.editions(); lo += chunk) {
            try (Connection k = ds.getConnection(); PreparedStatement ps = k.prepareStatement(
                    "INSERT INTO edition_events (card_id, kind, actor) SELECT card_id, 'PUBLISHED', 'bench' FROM catalog_cards WHERE card_no BETWEEN ? AND ?")) {
                ps.setInt(1, lo);
                ps.setInt(2, lo + chunk - 1);
                ps.executeUpdate();
            }
        }
        long eventsMs = (System.nanoTime() - t2) / 1_000_000;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("directoryNodes", 1 + c.wings() + c.wings() * c.stacksPerWing() + volumes);
        m.put("directoryMs", dirMs);
        m.put("cards", c.editions());
        m.put("cardsMs", cardsMs);
        m.put("cardsPerSecond", Math.round(c.editions() * 1000.0 / Math.max(1, cardsMs)));
        m.put("publishedEventsMs", eventsMs);
        res.put("setup", m);
    }

    private void load() throws Exception {
        Guard.freeBytes(scratch);
        long t0 = System.nanoTime();
        Path nq = scratch.resolve("bench.nq");
        long written = gen.writeAll(nq);
        long genMs = (System.nanoTime() - t0) / 1_000_000;
        long bytes = Files.size(nq);
        LoadReport rep;
        try {
            LoadOptions opt = new LoadOptions(true, c.workers(), c.indexWorkers(), "512MB", "512MB", "urn:kg:default", "DOMAIN", null);
            rep = new BulkLoader(ds, opt).load(nq);
        } finally {
            Files.deleteIfExists(nq);
        }
        long t1 = System.nanoTime();
        try (Connection k = ds.getConnection(); Statement st = k.createStatement()) {
            // the bulk loader writes DOMAIN reference data of the risk KG; an Edition's graph belongs to its card, a slice to the KG and the card
            st.executeUpdate("UPDATE rdf_graphs g SET iri = cc.edition_graph_uri, tier = 'EDITION', kg_id = NULL, card_id = cc.card_id, ltree_path = n.ltree_path "
                    + "FROM catalog_cards cc JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE g.iri = '" + Gen.LOADED + "' || substring(cc.edition_dn FROM 7)");
            st.executeUpdate("UPDATE rdf_graphs g SET iri = 'urn:kg:risk/' || cc.card_id::text, tier = 'DOMAIN', kg_id = (SELECT kg_id FROM domain_kgs WHERE slug = 'risk'), "
                    + "card_id = cc.card_id, ltree_path = n.ltree_path FROM catalog_cards cc JOIN library_nodes n ON n.node_id = cc.volume_node_id "
                    + "WHERE substring(cc.edition_dn FROM 7)::bigint % 3 = 0 AND g.iri = '" + Gen.LOADED + "s' || (substring(cc.edition_dn FROM 7)::bigint / 3)");
            st.execute("ANALYZE rdf_graphs");
            st.execute("ANALYZE catalog_cards");
            st.execute("ANALYZE edition_events");
        }
        long fixMs = (System.nanoTime() - t1) / 1_000_000;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("nquadsGenerated", written);
        m.put("nquadsFileBytes", bytes);
        m.put("generateMs", genMs);
        m.put("quadsRead", rep.quadsRead());
        m.put("quadsAdded", rep.quadsAdded());
        m.put("termsAdded", rep.termsAdded());
        m.put("graphs", rep.graphs());
        m.put("collisionsRemapped", rep.collisionsRemapped());
        m.put("parseMs", rep.parse().toMillis());
        m.put("termsMs", rep.terms().toMillis());
        m.put("quadsMs", rep.quads().toMillis());
        m.put("indexesMs", rep.indexes().toMillis());
        m.put("analyzeMs", rep.analyze().toMillis());
        m.put("loadMs", rep.total().toMillis());
        m.put("quadsPerSecond", Math.round(rep.quadsPerSecond()));
        m.put("graphFixupMs", fixMs);
        res.put("load", m);
    }

    // ------------------------------------------------------------------------------------------------------------------------- the Lens

    private void lensBuild(PgEpochClock clock, VisibleNow visible) throws Exception {
        long rss0 = rssKb(), heap0 = heapMb();
        long t0 = System.nanoTime();
        LensOptions o = new LensOptions(c.lensMaxMb(), Duration.ofSeconds(2), Duration.ofMillis(100), 2, 0.05, 10_000, 1_000_000);
        GraphLens lens = new GraphLens(ds, clock, visible, o).start();
        long until = System.currentTimeMillis() + 3_600_000L;
        while ((!lens.current() || !visible.view().ready()) && System.currentTimeMillis() < until) {
            Thread.sleep(50);
        }
        if (!lens.current()) {
            throw new IllegalStateException("the Lens did not build: " + lens.health());
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        long[] built = lens.lastBuild();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("buildMs", ms);
        m.put("edges", built[1]);
        m.put("offHeapMb", Math.round(built[0] / 1048576.0));
        m.put("mbPerMillionEdges", Stats.round(built[0] / 1048576.0 / (built[1] / 1e6)));
        m.put("rssDeltaMb", (rssKb() - rss0) / 1024);
        m.put("heapDeltaMb", heapMb() - heap0);
        m.put("health", lens.health());
        res.put("lens", m);
        closers.add(lens);
    }

    // ---------------------------------------------------------------------------------------------------------------------------- readers

    /** A reader: the subtrees it holds, the Wings among them (for choosing roots), and what is denied. */
    record Principal(String name, List<CallNumber> allowed, List<CallNumber> denied, List<Integer> wings, boolean wide) {
        GraphScope scope() {
            Instant now = Instant.now();
            return new GraphScope(new GraphScope.Rule.Subtrees(allowed, denied, now, now, GraphScope.Rule.Subtrees.DEFAULT_TIERS, null), now, name, null);
        }
    }

    private List<Principal> principals() {
        List<Principal> out = new ArrayList<>();
        int[] sizes = {1, 5, 25, 100};
        for (int p = 0; p < c.principals(); p++) {
            Random r = new Random(c.seed() * 31 + p);
            List<CallNumber> allowed = new ArrayList<>();
            List<Integer> wings = new ArrayList<>();
            boolean wide;
            if (r.nextInt(10) == 0) {
                allowed.add(BANK);
                wide = true;
                for (int w = 0; w < c.wings(); w++) {
                    wings.add(w);
                }
            } else {
                int k = Math.min(c.wings(), sizes[r.nextInt(sizes.length)]);
                Set<Integer> held = new TreeSet<>();
                while (held.size() < k) {
                    held.add(r.nextInt(c.wings()));
                }
                held.forEach(w -> allowed.add(wing(w)));
                wings.addAll(held);
                wide = k >= 25;
            }
            List<CallNumber> denied = new ArrayList<>();
            if (r.nextInt(4) == 0) {
                denied.add(stack(wings.get(r.nextInt(wings.size())), r.nextInt(c.stacksPerWing())));
            }
            out.add(new Principal("bench-" + p, allowed, denied, wings, wide));
        }
        return out;
    }

    /** A root the reader's own Wing holds: the first subject of an Edition graph of its newest Edition of a random Volume there. */
    private String rootFor(Principal p, Random r) {
        int volumes = c.volumes(), w = p.wings().get(r.nextInt(p.wings().size()));
        int v = w + c.wings() * r.nextInt(Math.max(1, volumes / c.wings()));
        v = v % c.editions();
        int card = v + volumes * ((c.editions() - 1 - v) / volumes);
        return gen.root(card);
    }

    /** One neighbourhood read through {@code backend}; the nodes reached, the edges read, and whether anything was cut. */
    record Hood(Set<String> nodes, long edges, boolean truncated, boolean timedOut) {
    }

    interface Backend {
        /** The page for {@code plan}, or empty when this backend declines (the Lens). */
        Optional<Page> read(QueryPlan plan, GraphScope scope);
    }

    record Page(List<Map<String, Term>> rows, boolean truncated, boolean timedOut) {
    }

    private Optional<Hood> hood(Backend b, GraphScope scope, String root, int hops) {
        Set<String> seen = new HashSet<>();
        seen.add(root);
        List<String> frontier = List.of(root);
        long edges = 0;
        boolean cut = false, timedOut = false;
        for (int h = 0; h < hops && !frontier.isEmpty(); h++) {
            List<Term.Iri> nodes = frontier.stream().map(Term.Iri::new).toList();
            Set<String> next = new TreeSet<>();
            for (boolean out : new boolean[] {true, false}) {
                Optional<Page> pg = b.read(LensPlans.edges(nodes, out, READ_CAP), scope);
                if (pg.isEmpty()) {
                    return Optional.empty();
                }
                cut |= pg.get().truncated();
                timedOut |= pg.get().timedOut();
                edges += pg.get().rows().size();
                for (Map<String, Term> row : pg.get().rows()) {
                    if (row.get("x") instanceof Term.Iri x && seen.add(x.value())) {
                        next.add(x.value());
                    }
                }
            }
            frontier = next.stream().limit(FRONTIER_CAP).toList();
            if (next.size() > FRONTIER_CAP) {
                cut = true;
            }
        }
        return Optional.of(new Hood(seen, edges, cut, timedOut));
    }

    private void reads(GraphLens lens, List<Principal> principals) {
        PgGraphReader reader = new PgGraphReader(ds);
        QueryLimits limits = new QueryLimits(READ_CAP, Duration.ofSeconds(120));
        Backend sql = (plan, scope) -> {
            try (Solutions s = reader.select(plan, scope, limits)) {
                List<Map<String, Term>> rows = new ArrayList<>();
                while (s.hasNext()) {
                    rows.add(s.next());
                }
                return Optional.of(new Page(rows, s.truncated(), s.truncatedBy() == Solutions.Truncation.TIME));
            }
        };
        Backend viaLens = (plan, scope) -> lens.route(plan, scope, limits, 0).map(a -> new Page(a.rows(), a.truncated(), false));
        Map<String, Object> out = new LinkedHashMap<>();
        Random r = new Random(c.seed() + 7);
        List<Object[]> probes = new ArrayList<>();
        for (int k = 0; k < c.probes(); k++) {
            Principal p = principals.get(k % principals.size());
            probes.add(new Object[] {p, rootFor(p, r)});
        }
        for (int hops = 1; hops <= 3; hops++) {
            say(hops + "-hop reads");
            List<Double> first = new ArrayList<>(), warm = new ArrayList<>(), len = new ArrayList<>(), firstNarrow = new ArrayList<>(),
                    lensNarrow = new ArrayList<>(), warmNarrow = new ArrayList<>();
            long nodes = 0, edges = 0, cut = 0, timedOut = 0, declined = 0, mismatches = 0, errors = 0, answered = 0, empty = 0;
            long depthStart = System.nanoTime();
            for (Object[] pr : probes) {
                if ((System.nanoTime() - depthStart) / 1_000_000_000L > c.readBudgetSec()) {
                    break;
                }
                Principal p = (Principal) pr[0];
                String root = (String) pr[1];
                try {
                    long a = System.nanoTime();
                    Optional<Hood> h1 = hood(sql, p.scope(), root, hops);
                    long b = System.nanoTime();
                    hood(sql, p.scope(), root, hops);
                    long d = System.nanoTime();
                    Optional<Hood> h3 = hood(viaLens, p.scope(), root, hops);
                    long e = System.nanoTime();
                    first.add((b - a) / 1e6);
                    warm.add((d - b) / 1e6);
                    if (!p.wide()) {
                        firstNarrow.add((b - a) / 1e6);
                        warmNarrow.add((d - b) / 1e6);
                    }
                    nodes += h1.get().nodes().size();
                    edges += h1.get().edges();
                    cut += h1.get().truncated() ? 1 : 0;
                    empty += h1.get().nodes().size() == 1 ? 1 : 0;
                    if (h3.isEmpty()) {
                        declined++;
                    } else {
                        answered++;
                        len.add((e - d) / 1e6);
                        if (!p.wide()) {
                            lensNarrow.add((e - d) / 1e6);
                        }
                        Hood x = h1.get(), y = h3.get();
                        if (x.timedOut()) {
                            timedOut++;                 // SQL stopped at the read limit and answered in part: not comparable
                        } else if (!x.nodes().equals(y.nodes()) || x.edges() != y.edges() || x.truncated() != y.truncated()) {
                            mismatches++;
                        }
                    }
                } catch (RuntimeException ex) {
                    errors++;
                    System.err.println("bench: a " + hops + "-hop read failed: " + ex);
                }
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("probesPlanned", probes.size());
            m.put("probesRun", warm.size() + errors);
            m.put("meanNodesPerAnswer", Stats.round(nodes / (double) Math.max(1, warm.size())));
            m.put("meanEdgesRead", Stats.round(edges / (double) Math.max(1, warm.size())));
            m.put("rootAloneAnswers", empty);
            m.put("cutAnswers", cut);
            m.put("sqlFirstRun", Stats.of(first));
            m.put("sqlRepeat", Stats.of(warm));
            m.put("lens", Stats.of(len));
            m.put("sqlFirstRunNarrowReaders", Stats.of(firstNarrow));
            m.put("sqlRepeatNarrowReaders", Stats.of(warmNarrow));
            m.put("lensNarrowReaders", Stats.of(lensNarrow));
            m.put("lensAnswered", answered);
            m.put("lensDeclined", declined);
            m.put("sqlStoppedAtTimeLimit", timedOut);
            m.put("lensDiffersFromSql", mismatches);
            m.put("errors", errors);
            out.put(hops + "-hop", m);
        }
        say("path reads");
        // anchored path, SQL only
        QueryPlan.Path any = new QueryPlan.Path.Link(new Term.Iri("urn:b:p0"));
        for (int j = 1; j < Gen.PREDICATES; j++) {
            any = new QueryPlan.Path.Alternative(any, new QueryPlan.Path.Link(new Term.Iri("urn:b:p" + j)));
        }
        List<Double> path = new ArrayList<>();
        long pathRows = 0, pathCut = 0, pathErrors = 0;
        long pathStart = System.nanoTime();
        for (Object[] pr : probes) {
            if ((System.nanoTime() - pathStart) / 1_000_000_000L > c.readBudgetSec()) {
                break;
            }
            Principal p = (Principal) pr[0];
            QueryPlan plan = new QueryPlan.Slice(new QueryPlan.Distinct(new QueryPlan.Project(new QueryPlan.PathPattern(QueryPlan.DEFAULT_GRAPH,
                    new Expr.Const(new Term.Iri((String) pr[1])), new QueryPlan.Path.Repeat(any, 1, 3), new Expr.Var("x")), List.of("x"))), 0, PATH_CAP);
            try {
                long a = System.nanoTime();
                try (Solutions s = reader.select(plan, p.scope(), new QueryLimits(PATH_CAP, Duration.ofSeconds(120)))) {
                    long n = 0;
                    while (s.hasNext()) {
                        s.next();
                        n++;
                    }
                    pathRows += n;
                    pathCut += s.truncated() ? 1 : 0;
                }
                path.add((System.nanoTime() - a) / 1e6);
            } catch (RuntimeException ex) {
                pathErrors++;
                System.err.println("bench: a path read failed: " + ex);
            }
        }
        Map<String, Object> pm = new LinkedHashMap<>();
        pm.put("shape", "<root> (p0|..|p9){1,3} ?x, at most " + PATH_CAP + " rows");
        pm.put("sql", Stats.of(path));
        pm.put("lens", "declines: the Lens defers paths (SQL serves them)");
        pm.put("meanRows", Stats.round(pathRows / (double) Math.max(1, path.size())));
        pm.put("cutAnswers", pathCut);
        pm.put("errors", pathErrors);
        out.put("path", pm);
        out.put("principals", c.principals());
        out.put("narrowReadersAre", "readers holding fewer than 25 Wings");
        res.put("reads", out);
    }

    // ----------------------------------------------------------------------------------------------------------------- publish-to-Lens lag

    private void publishLag(GraphLens lens, VisibleNow visible) throws Exception {
        PgTransactionalWriter writer = new PgTransactionalWriter(ds);
        List<Double> lag = new ArrayList<>(), txMs = new ArrayList<>();
        Random r = new Random(c.seed() + 99);
        for (int k = 0; k < c.publishes(); k++) {
            String graph = "urn:dn:bench:pub:" + k;
            long a = System.nanoTime();
            try (Connection x = ds.getConnection()) {
                x.setAutoCommit(false);
                UUID card;
                try (PreparedStatement ps = x.prepareStatement("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, "
                        + "signed_manifest, protection, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, ?, ?, repeat('a', 64), '\\x00', 'sk-test', "
                        + "'{}', 'NONE', 'delta', 's', ? FROM bench_volumes WHERE idx = ? RETURNING card_id")) {
                    ps.setInt(1, 1000 + k);
                    ps.setString(2, "bench:pub:" + k);
                    ps.setString(3, graph);
                    ps.setInt(4, r.nextInt(c.volumes()));
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        card = (UUID) rs.getObject(1);
                    }
                }
                long centre = r.nextLong(Math.max(1, c.vertices() - Gen.WINDOW));
                List<Quad> quads = new ArrayList<>();
                Term.Iri g = new Term.Iri(graph);
                for (int q = 0; q < Math.min(300, gen.perGraph); q++) {
                    quads.add(new Quad(g, new Term.Iri(Gen.entity(centre + r.nextInt(Gen.WINDOW))), new Term.Iri("urn:b:p" + r.nextInt(Gen.PREDICATES)),
                            new Term.Iri(Gen.entity(centre + r.nextInt(Gen.WINDOW)))));
                }
                writer.apply(x, List.of(new GraphChange.CreateGraph("bench-pub:" + k, g, GraphTier.EDITION, quads)));
                try (PreparedStatement ps = x.prepareStatement("INSERT INTO edition_events (card_id, kind, actor) VALUES (?, 'PUBLISHED', 'bench')")) {
                    ps.setObject(1, card);
                    ps.executeUpdate();
                }
                x.commit();
            }
            long b = System.nanoTime();
            long head, pub;
            try (Connection x = ds.getConnection(); Statement st = x.createStatement(); ResultSet rs = st.executeQuery(
                    "SELECT COALESCE((SELECT max(position) FROM graph_outbox), 0), COALESCE((SELECT max(position) FROM publication_log), 0)")) {
                rs.next();
                head = rs.getLong(1);
                pub = rs.getLong(2);
            }
            long until = System.currentTimeMillis() + 120_000;
            while ((lens.applied() < head || visible.view().applied() < pub || !lens.current()) && System.currentTimeMillis() < until) {
                Thread.sleep(1);
            }
            lag.add((System.nanoTime() - b) / 1e6);
            txMs.add((b - a) / 1e6);
            Thread.sleep(20);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("publishTransaction", Stats.of(txMs));
        m.put("commitToLensAndVisibleNow", Stats.of(lag));
        m.put("note", "each publish adds a card, a 300-statement Edition graph and its PUBLISHED event in one transaction");
        res.put("publishLag", m);
    }

    // ----------------------------------------------------------------------------------------------------------------------- epochs

    private void epochs(PgEpochClock[] clocks) throws Exception {
        List<Double> reach = new ArrayList<>();
        long lost = 0;
        for (int t = 0; t < c.epochTrials(); t++) {
            CountDownLatch latch = new CountDownLatch(2);
            String name = "llm-policy";
            clocks[1].onBump(e -> {
                if (name.equals(e)) {
                    latch.countDown();
                }
            });
            clocks[2].onBump(e -> {
                if (name.equals(e)) {
                    latch.countDown();
                }
            });
            long a;
            try (Connection x = ds.getConnection()) {
                x.setAutoCommit(false);
                try (Statement st = x.createStatement()) {
                    // the way a real change bumps it: a statement on a table with an epoch trigger (it fires for no rows too)
                    st.execute("UPDATE llm_policies SET set_by = set_by WHERE false");
                }
                x.commit();
                a = System.nanoTime();
            }
            if (latch.await(10, TimeUnit.SECONDS)) {
                reach.add((System.nanoTime() - a) / 1e6);
            } else {
                lost++;
            }
            Thread.sleep(30);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("nodes", 3);
        m.put("commitToBothOtherNodes", Stats.of(reach));
        m.put("notReceivedWithin10s", lost);
        m.put("note", "three in-process epoch clocks with their own listener connections on one database; the figure is the listener path, "
                + "not three servers' start-up. A node that loses a notification still reads the epoch table every 250 ms.");
        res.put("epochPropagation", m);
    }

    // ------------------------------------------------------------------------------------------------------------------------- facts

    private void facts(List<Principal> principals) throws Exception {
        int cards = Math.min(c.factsCards(), c.editions());
        String[] currencies = {"EUR", "USD", "GBP", "CAD"};
        Random r = new Random(c.seed() + 5);
        long t0 = System.nanoTime();
        PgFacts facts = new PgFacts(ds);
        for (int lo = 0; lo < cards; lo += 200) {
            try (Connection x = ds.getConnection()) {
                x.setAutoCommit(false);
                for (int j = lo; j < Math.min(cards, lo + 200); j++) {
                    List<PgFacts.Row> rows = new ArrayList<>();
                    for (int o = 0; o < 10; o++) {
                        BigDecimal v = BigDecimal.valueOf(1 + r.nextInt(10_000_000));
                        String cur = currencies[r.nextInt(currencies.length)];
                        rows.add(new PgFacts.Row(1, o, "AMOUNT", null, "urn:b:concept" + r.nextInt(20), "=", v, null, cur + " " + v, null, null, cur, null, null,
                                "char=" + o * 20 + "," + (o * 20 + 10), null, "tier1/1", 0.99, null));
                    }
                    PgFacts.write(x, Gen.card(c.editions() - 1 - j), 1, rows);
                }
                x.commit();
            }
        }
        long loadMs = (System.nanoTime() - t0) / 1_000_000;
        try (Connection x = ds.getConnection(); Statement st = x.createStatement()) {
            st.execute("ANALYZE facts");
        }
        List<Double> byConcept = new ArrayList<>(), byValue = new ArrayList<>(), scoped = new ArrayList<>();
        long found = 0;
        for (int k = 0; k < Math.max(c.probes(), principals.size()); k++) {
            Principal p = principals.get(k % principals.size());
            Instant now = Instant.now();
            long a = System.nanoTime();
            found += facts.query(new PgFacts.Query(p.allowed(), p.denied(), "urn:b:concept" + r.nextInt(20), null, null, null, null, now, now, null, 100)).size();
            long b = System.nanoTime();
            found += facts.query(new PgFacts.Query(p.allowed(), p.denied(), null, currencies[r.nextInt(currencies.length)], "AMOUNT",
                    BigDecimal.valueOf(1_000_000), BigDecimal.valueOf(5_000_000), now, now, null, 100)).size();
            long d = System.nanoTime();
            found += facts.query(new PgFacts.Query(p.allowed(), p.denied(), null, null, null, null, null, now, now, null, 100)).size();
            long e = System.nanoTime();
            byConcept.add((b - a) / 1e6);
            byValue.add((d - b) / 1e6);
            scoped.add((e - d) / 1e6);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("factRows", cards * 10L);
        m.put("editionsWithFacts", cards);
        m.put("writeMs", loadMs);
        m.put("byConcept", Stats.of(byConcept));
        m.put("byCurrencyKindAndValueRange", Stats.of(byValue));
        m.put("everythingInScopeFirst100", Stats.of(scoped));
        m.put("rowsReturned", found);
        res.put("factsQuery", m);
    }

    // ----------------------------------------------------------------------------------------------------------------------- gateway

    private void gateway() throws Exception {
        UUID card;
        CallNumber at;
        try (Connection x = ds.getConnection(); Statement st = x.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT cc.card_id, n.call_number FROM catalog_cards cc JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE cc.edition_dn = 'bench:0'")) {
            rs.next();
            card = (UUID) rs.getObject(1);
            at = CallNumber.parse(rs.getString(2));
        }
        Jdbc.tx(ds, x -> {
            LlmPolicies.set(x, BANK, new LlmPolicies.Policy(true, LlmGateway.Residency.LOCAL, false, false), "bench", null);
            return null;
        });
        List<Long> inStub = new ArrayList<>();
        StubProvider plain = new StubProvider("inner", LlmGateway.Residency.LOCAL);
        StubProvider timed = new StubProvider("local", LlmGateway.Residency.LOCAL, req -> {
            long a = System.nanoTime();
            Completion done = plain.complete(req);
            inStub.add(System.nanoTime() - a);
            return done;
        });
        Map<String, String> p = new HashMap<>();
        p.put("suci.llm.providers", "local");
        p.put("suci.llm.provider.local.kind", "stub");
        p.put("suci.llm.provider.local.model", "stub-model");
        p.put("suci.llm.provider.local.residency", "local");
        p.put("suci.llm.provider.local.max-tokens", "256");
        LlmSettings settings = LlmSettings.from(p::get);
        Gateway g = new Gateway(ds, settings, Gateway.routes(settings, cfg -> timed, d -> { }));
        g.prompts().ensure(Prompt.FACTS, Prompt.FACTS_TEMPLATE, Prompt.FACTS_SCHEMA, "bench");
        String base = "The facility is capped at EUR 5,000,000 for Mueller GmbH; the fee is USD 1200; reference ";
        List<Double> total = new ArrayList<>(), over = new ArrayList<>(), stubOnly = new ArrayList<>(), replay = new ArrayList<>();
        long bad = 0, notReplayed = 0;
        for (int k = 0; k < c.gatewayCalls(); k++) {
            inStub.clear();
            long a = System.nanoTime();
            LlmGateway.Result res1 = g.extract(new LlmGateway.Request(card, at, "bench", Prompt.FACTS, base + k, Prompt.FACTS_SCHEMA));
            long b = System.nanoTime();
            bad += res1.status() == LlmGateway.Status.OK ? 0 : 1;
            long stub = inStub.stream().mapToLong(Long::longValue).sum();
            total.add((b - a) / 1e6);
            stubOnly.add(stub / 1e6);
            over.add(((b - a) - stub) / 1e6);
        }
        for (int k = 0; k < c.gatewayCalls(); k++) {
            long a = System.nanoTime();
            LlmGateway.Result res2 = g.extract(new LlmGateway.Request(card, at, "bench", Prompt.FACTS, base + k, Prompt.FACTS_SCHEMA));
            replay.add((System.nanoTime() - a) / 1e6);
            notReplayed += res2.replayed() ? 0 : 1;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("calls", c.gatewayCalls());
        m.put("notOk", bad);
        m.put("endToEnd", Stats.of(total));
        m.put("inStubProvider", Stats.of(stubOnly));
        m.put("gatewayOverhead", Stats.of(over));
        m.put("replayFromCache", Stats.of(replay));
        m.put("notReplayed", notReplayed);
        m.put("note", "Tier 3 against the local stub provider; overhead is end to end minus the time inside the provider: policy, budget "
                + "reservation, redaction, the llm_calls rows and the output checks");
        res.put("gateway", m);
    }

    // ----------------------------------------------------------------------------------------------------------------------- helpers

    private Connection listener() throws java.sql.SQLException {
        Properties p = new Properties();
        p.setProperty("user", c.user());
        p.setProperty("password", c.password());
        p.setProperty("currentSchema", "suci");
        p.setProperty("ApplicationName", "suci-bench-epochs");
        return DriverManager.getConnection(url, p);
    }

    private Map<String, Object> sizes() throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        try (Connection x = ds.getConnection(); Statement st = x.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT pg_database_size(current_database()), "
                        + "(SELECT COALESCE(sum(pg_total_relation_size(i.inhrelid)), 0) FROM pg_inherits i WHERE i.inhparent = 'rdf_quads'::regclass), "
                        + "(SELECT COALESCE(sum(pg_indexes_size(i.inhrelid)), 0) FROM pg_inherits i WHERE i.inhparent = 'rdf_quads'::regclass), "
                        + "pg_total_relation_size('rdf_terms'), pg_total_relation_size('catalog_cards'), (SELECT count(*) FROM rdf_graphs), "
                        + "(SELECT count(*) FROM rdf_terms)")) {
            rs.next();
            m.put("databaseBytes", rs.getLong(1));
            m.put("databaseGb", Stats.round(rs.getLong(1) / 1073741824.0));
            m.put("rdfQuadsTotalGb", Stats.round(rs.getLong(2) / 1073741824.0));
            m.put("rdfQuadsIndexesGb", Stats.round(rs.getLong(3) / 1073741824.0));
            m.put("rdfTermsGb", Stats.round(rs.getLong(4) / 1073741824.0));
            m.put("catalogCardsMb", rs.getLong(5) / 1048576);
            m.put("graphs", rs.getLong(6));
            m.put("terms", rs.getLong(7));
        }
        return m;
    }

    private Map<String, Object> machine() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cores", Runtime.getRuntime().availableProcessors());
        if (Files.isReadable(Path.of("/proc/meminfo"))) {
            try {
                m.put("loadAverage", Files.readString(Path.of("/proc/loadavg")).trim());
                for (String l : Files.readAllLines(Path.of("/proc/meminfo"))) {
                    if (l.startsWith("MemAvailable:")) {
                        m.put("memAvailableGb", Math.round(Long.parseLong(l.replaceAll("[^0-9]", "")) / 1048576.0));
                    }
                }
            } catch (IOException | RuntimeException e) {
                m.put("unreadable", e.toString());
            }
        } else {                                                     // no /proc (Windows, macOS): the JVM's own view of the machine
            java.lang.management.OperatingSystemMXBean os = java.lang.management.ManagementFactory.getOperatingSystemMXBean();
            double load = os.getSystemLoadAverage();                 // -1 where the system has none (Windows)
            m.put("loadAverage", load < 0 ? "unavailable" : String.valueOf(Stats.round(load)));
            if (os instanceof com.sun.management.OperatingSystemMXBean sun) {
                m.put("memAvailableGb", Math.round(sun.getFreeMemorySize() / 1073741824.0));
            }
        }
        m.put("diskFreeGb", Guard.freeBytes(existing(scratch)) / 1073741824L);
        m.put("jvmMaxHeapMb", Runtime.getRuntime().maxMemory() >> 20);
        return m;
    }

    private static long rssKb() {
        Path status = Path.of("/proc/self/status");
        if (!Files.isReadable(status)) {                             // no /proc (Windows, macOS): the heap and off-heap the JVM can see
            Runtime rt = Runtime.getRuntime();
            long direct = java.lang.management.ManagementFactory.getPlatformMXBeans(java.lang.management.BufferPoolMXBean.class).stream()
                    .mapToLong(java.lang.management.BufferPoolMXBean::getMemoryUsed).sum();
            return (rt.totalMemory() + Math.max(0, direct)) >> 10;
        }
        try (Stream<String> l = Files.lines(status)) {
            return l.filter(s -> s.startsWith("VmRSS:")).mapToLong(s -> Long.parseLong(s.replaceAll("[^0-9]", ""))).findFirst().orElse(0);
        } catch (IOException e) {
            return 0;
        }
    }

    private static long heapMb() {
        Runtime rt = Runtime.getRuntime();
        return (rt.totalMemory() - rt.freeMemory()) >> 20;
    }

    static CallNumber wing(int w) {
        return CallNumber.parse("ou=W" + w + ",o=Bank");
    }

    static CallNumber stack(int w, int s) {
        return CallNumber.parse("ou=S" + s + ",ou=W" + w + ",o=Bank");
    }

    /** Closes what was opened, drops the database and removes the scratch folder (also what the disk guard runs). Safe to run twice. */
    private synchronized void cleanup() {
        for (int i = closers.size() - 1; i >= 0; i--) {
            try {
                closers.get(i).close();
            } catch (Exception ignored) {
                // closing what may already be closed
            }
        }
        closers.clear();
        try (Connection a = DriverManager.getConnection(c.adminUrl(), c.user(), c.password()); Statement st = a.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + dbName + " WITH (FORCE)");
        } catch (Exception e) {
            System.err.println("bench: could not drop " + dbName + ": " + e);
        }
        try (Stream<Path> w = Files.walk(scratch)) {
            w.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException | RuntimeException ignored) {
            // nothing there
        }
    }
}
