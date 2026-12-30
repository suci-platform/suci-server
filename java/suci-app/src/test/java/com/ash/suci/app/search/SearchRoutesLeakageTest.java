// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.leakage.MachineShared;
import com.ash.suci.app.leakage.V7Timing;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.query.lexical.Analyzer;
import com.ash.suci.query.lexical.Bm25;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Leakage v5 by route (S11 search speed, R2 routes): two worlds identical in the reader's scope, differing only in hidden plants, must give the
 * same, non-empty passages in the same order on every route a carved reader can reach (the cover, words "scope", words "gin" (S12 GIN-first,
 * whose index scan reads the hidden plants' entries but not their rows), meaning "exact"), and the
 * time of each is judged by {@link V7Timing#judge} (the order-balanced paired shift within max(0.5 ms, 2%); FINDING fails, SHARED never
 * passes, gate mode decides). The index routes (words "stop", meaning "unfiltered") run only for a reader of every Library
 * whole, for whom nothing is hidden, and a test proves a carved reader never reaches them. Every probe runs under {@link PlanGuard}, and a
 * further test reads each statement's plan. The plants, all in the second world at once:
 * <ol>
 * <li>hidden exact duplicates of the query's vector in a Stack outside the reader's scope;</li>
 * <li>10,000 hidden passages repeating the query's word (those duplicates and the next plant's), so the GIN bitmap grows;</li>
 * <li>hidden documents under a subtree the reader is denied, 10 against 10,000;</li>
 * <li>a further Library in the reader's hash partition of {@code chunk_index}, with as many duplicates;</li>
 * <li>(S13 §4) a Shelf holding the reader's visible Stack gains the denied Stack and the Vault as members: the Shelf probes work out the
 * reader's visible members as search does and search them, so a hidden member must change neither their answer nor their time.</li>
 * </ol>
 * Vera's scope is a Wing less a denied Stack; Hal reads a whole Library in the Bank's partition but not the others, so for him the Bank's
 * duplicates are a hidden Library's. The worlds are two databases, the second a copy of the first with the plants added, sampled interleaved
 * (each probe in one, then the other, the order alternating), so load on the machine falls on both alike. The control plants a leak (the exact
 * scan with the denial left out) and the same probe sees it.
 */
class SearchRoutesLeakageTest {

    static final String MODEL = "multilingual-e5-small";
    static final int DIM = 384, VISIBLE = 40, PER_DOC = 5, DUPLICATES = 5_000, DENIED_FEW = 10, DENIED_MANY = 10_000;
    static final String OPEN = "ou=Open,o=Bank", DEN = "ou=Den," + OPEN, PUB = "ou=Pub," + OPEN, VAULT = "ou=Vault,ou=Shut,o=Bank";

    /** The two worlds: [0] as built, [1] a copy of it with the plants in. */
    static final SearchDb[] worlds = new SearchDb[2];
    static SearchDb db;
    static String query;
    static long hiddenChunk, otherChunk;
    /** Vera reads Open but its Den; Hal reads the whole of another Library in the Bank's partition (set when it is made). */
    static final KeywordSearch.Scope VERA = new KeywordSearch.Scope(new SubtreeScope(List.of(CallNumber.parse(OPEN)), List.of(CallNumber.parse(DEN))), null, null);
    static String hal, other;
    static final KeywordSearch.Scope BANK = new KeywordSearch.Scope(new SubtreeScope(List.of(CallNumber.parse("o=Bank")), List.of()), null, null);
    static KeywordSearch.Scope HAL, EVERYTHING;

    @BeforeAll
    static void build() throws Exception {
        db = SearchDb.create();
        UUID bank = db.node("o=Bank", NodeType.LIBRARY);
        for (String w : List.of(OPEN, "ou=Shut,o=Bank")) {
            db.node(w, NodeType.WING);
        }
        for (String s : List.of(PUB, DEN, VAULT)) {
            db.node(s, NodeType.STACK);
        }
        SplittableRandom r = new SplittableRandom(11);
        query = vec(r);
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(true);
            for (int d = 0; d < VISIBLE; d++) {
                List<String> vs = new ArrayList<>();
                for (int p = 0; p < PER_DOC; p++) {
                    vs.add(d == 0 && p == 0 ? near(r, query, 0.2) : vec(r));
                }
                publish(c, db.node("cn=V" + d + "," + PUB, NodeType.VOLUME), vs);
            }
            for (int d = 0; d < DENIED_FEW; d++) {                     // the few denied documents of the first world, as near as can be
                publish(c, db.node("cn=D" + d + "," + DEN, NodeType.VOLUME), List.of(query));
            }
            hiddenChunk = publish(c, db.node("cn=H," + VAULT, NodeType.VOLUME), List.of(query)).getFirst();
            // two more Libraries whose ids fall in the Bank's partition of chunk_index: Hal's, and one no prober reads
            int part = partition(c, bank);
            List<String> found = new ArrayList<>();
            for (int i = 0; found.size() < 2; i++) {
                assertTrue(i < 400, "no Library id fell in the Bank's partition");
                if (partition(c, db.node("o=L" + i, NodeType.LIBRARY)) == part) {
                    found.add("o=L" + i);
                    db.node("ou=W,o=L" + i, NodeType.WING);
                    db.node("ou=S,ou=W,o=L" + i, NodeType.STACK);
                }
            }
            hal = found.get(0);
            other = found.get(1);
            for (int d = 0; d < VISIBLE / 4; d++) {
                List<String> vs = new ArrayList<>();
                for (int p = 0; p < PER_DOC; p++) {
                    vs.add(d == 0 && p == 0 ? near(r, query, 0.2) : vec(r));
                }
                publish(c, db.node("cn=V" + d + ",ou=S,ou=W," + hal, NodeType.VOLUME), vs);
            }
            otherChunk = publish(c, db.node("cn=O,ou=S,ou=W," + found.get(1), NodeType.VOLUME), List.of(query)).getFirst();
            // S13 §4: a Shelf homed at the Bank holding Vera's visible Stack; the plants add members she cannot see
            SearchDb.run(c, "INSERT INTO principals (principal_id, kind, display_name) VALUES ('shelf-owner', 'USER', 'Owner') ON CONFLICT DO NOTHING");
            SearchDb.run(c, "INSERT INTO shelves (shelf_id, kind, home_node_id, owner, created_by) VALUES ('" + SHELF + "', 'SHELF', '" + bank
                    + "', 'shelf-owner', 'shelf-owner')");
            member(c, PUB);
            SearchDb.run(c, "VACUUM ANALYZE");
        }
        // both worlds are copies of the one built, row for row, the second with the plants added; each is vacuumed, so each stands as it would.
        // Both are copies (S13): the database written in has a physical history its copy lacks, and a probe that reads the catalogue
        // (reader_edition, for a Shelf's members) was faster in the copy whatever was planted
        SearchDb built = db;
        worlds[1] = built.copy();
        worlds[0] = db = built.copy();
        built.close();
        plant(worlds[1]);
        try (Connection c = worlds[0].ds.getConnection()) {
            c.setAutoCommit(true);
            SearchDb.run(c, "VACUUM ANALYZE suci.catalog_chunks, suci.chunk_index, suci.chunk_bits, suci.library_nodes");
        }
        HAL = new KeywordSearch.Scope(new SubtreeScope(List.of(CallNumber.parse(hal)), List.of()), null, null);
        try (Connection c = worlds[0].ds.getConnection()) {                // every Library there is (the search for the partition made many)
            List<CallNumber> all = new ArrayList<>();
            try (var rs = c.createStatement().executeQuery("SELECT call_number FROM suci.library_nodes WHERE node_type = 'LIBRARY'")) {
                while (rs.next()) {
                    all.add(CallNumber.parse(rs.getString(1)));
                }
            }
            EVERYTHING = new KeywordSearch.Scope(new SubtreeScope(all, List.of()), null, null);
        }
        PROBES = probes();
    }

    @AfterAll
    static void drop() throws SQLException {
        for (SearchDb w : worlds) {
            if (w != null) {
                w.close();
            }
        }
    }

    static int partition(Connection c, UUID library) throws SQLException {
        for (int i = 0; i < 16; i++) {
            if ("t".equals(SearchDb.one(c, "SELECT satisfies_hash_partition('suci.chunk_index'::regclass, 16, " + i + ", '" + library + "'::uuid)"))) {
                return i;
            }
        }
        throw new IllegalStateException("no partition");
    }

    /** A published Edition with one passage a vector; the search copy then holds them and their bits. Returns its passages. */
    static List<Long> publish(Connection c, UUID vol, List<String> vectors) throws SQLException {
        UUID card = db.publish(c, vol, "en", vectors.stream().map(v -> List.of("word")).toList());
        List<Long> chunks = SearchDb.longs(c, "SELECT chunk_id FROM suci.catalog_chunks WHERE card_id = '" + card + "' ORDER BY ordinal");
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO suci.chunk_vectors (chunk_id, model_id, embedding) VALUES (?, ?, ?::suci.halfvec)")) {
            for (int i = 0; i < chunks.size(); i++) {
                ps.setLong(1, chunks.get(i));
                ps.setString(2, MODEL);
                ps.setString(3, vectors.get(i));
                ps.addBatch();
            }
            ps.executeBatch();
        }
        SearchDb.run(c, "SELECT suci.chunk_index_refresh('" + vol + "')");
        return chunks;
    }

    static String vec(SplittableRandom r) {
        double[] v = new double[DIM];
        for (int i = 0; i < DIM; i++) {
            v[i] = r.nextDouble() * 2 - 1;
        }
        return text(v);
    }

    static String near(SplittableRandom r, String to, double noise) {
        double[] v = Arrays.stream(to.substring(1, to.length() - 1).split(",")).mapToDouble(Double::parseDouble).toArray();
        for (int i = 0; i < DIM; i++) {
            v[i] += noise * (r.nextDouble() * 2 - 1) / Math.sqrt(DIM);
        }
        return text(v);
    }

    static String text(double[] v) {
        double n = Math.sqrt(Arrays.stream(v).map(x -> x * x).sum());
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < v.length; i++) {
            b.append(i == 0 ? "" : ",").append(String.format(java.util.Locale.ROOT, "%.4f", v[i] / n));
        }
        return b.append(']').toString();
    }

    // ---------------------------------------------------------------------------------------------------------------------- the worlds

    /** Puts the plants into a world, then vacuums it. */
    /** The hidden INCLUDE rows the plants add to the Shelf (the denied Stack, the Vault): each read once, its node once (rule D's residual). */
    static final int SHELF_HIDDEN_INCLUDE_ROWS = 2;

    static void plant(SearchDb world) throws SQLException {
        try (Connection c = world.ds.getConnection()) {
            c.setAutoCommit(true);
            {
                // the Shelf's hidden members: the denied Stack (with the many documents planted below) and the Vault (with the duplicates);
                // SHELF_HIDDEN_INCLUDE_ROWS is their count, rule D's residual
                member(c, DEN);
                member(c, VAULT);
                for (long chunk : new long[] {hiddenChunk, otherChunk}) {
                    duplicate(c, chunk);
                }
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO suci.library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) "
                        + "VALUES (?, ?::suci.ltree, ?, 'VOLUME', 'P')")) {
                    for (int d = DENIED_FEW; d < DENIED_MANY; d++) {
                        CallNumber cn = CallNumber.parse("cn=P" + d + "," + DEN);
                        ps.setString(1, cn.toString());
                        ps.setString(2, cn.ltree());
                        ps.setArray(3, c.createArrayOf("text", cn.typesRootFirst().toArray()));
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
            }
            SearchDb.run(c, "VACUUM ANALYZE suci.catalog_chunks, suci.chunk_index, suci.chunk_bits, suci.library_nodes");
        }
    }

    /** The Shelf of the plants: STATIC, so its members are its INCLUDE rows. */
    static final UUID SHELF = UUID.fromString("5e1f0000-0000-4000-8000-00000000a11a");
    static final com.ash.suci.shelves.NodeScope VERA_READS = com.ash.suci.shelves.NodeScope.of(VERA.nodes().allowed(), VERA.nodes().denied());

    static void member(Connection c, String node) throws SQLException {
        SearchDb.run(c, "INSERT INTO shelf_members (shelf_id, node_id, effect, added_by, valid_from, tx_from) SELECT '" + SHELF + "', node_id, 'INCLUDE', "
                + "'shelf-owner', now() - interval '1 hour', now() - interval '1 hour' FROM library_nodes WHERE call_number = '" + node + "'");
    }

    /** Vera's search scope on the Shelf, as search works it out ({@code ShelfScopes.volumes}): her visible members, as documents. */
    static KeywordSearch.Scope onShelf(Connection c) throws SQLException {
        java.time.Instant now = java.time.Instant.now();
        String documents = com.ash.suci.shelves.MembershipSql.documents(new com.ash.suci.shelves.MembershipSql.Target(SHELF, null, "STATIC"),
                VERA_READS, com.ash.suci.shelves.NodeScope.NONE, now, now);
        List<CallNumber> docs = com.ash.suci.app.graph.ShelfScopes.volumes(c, documents, VERA.nodes(), ScopeDocs.MOST_KEYS);
        return new KeywordSearch.Scope(new SubtreeScope(docs, List.of()), null, null);
    }

    /** {@link #DUPLICATES} copies of a passage, each with the query's own vector, into the search copy and its bits, as its document's. */
    static void duplicate(Connection c, long chunk) throws SQLException {
        SearchDb.run(c, "INSERT INTO suci.catalog_chunks (card_id, card_no, ordinal, kind, lang, heading, span_ref, words, chunk_sha256, chunker_version, content, "
                + "content_enc, lex, lex_length) SELECT card_id, card_no, 100000 + g, kind, lang, heading, span_ref, words, chunk_sha256, chunker_version, content, "
                + "content_enc, lex, lex_length FROM suci.catalog_chunks, generate_series(1, " + DUPLICATES + ") g WHERE chunk_id = " + chunk);
        SearchDb.run(c, "INSERT INTO suci.chunk_index (chunk_id, library_id, volume_node_id, card_no, lang, lex, lex_length, window_to, model_id, embedding) "
                + "SELECT k.chunk_id, i.library_id, i.volume_node_id, i.card_no, i.lang, i.lex, i.lex_length, i.window_to, i.model_id, i.embedding "
                + "FROM suci.catalog_chunks k JOIN suci.chunk_index i ON i.chunk_id = " + chunk + " WHERE k.ordinal >= 100000 AND k.card_no = i.card_no");
        SearchDb.run(c, "INSERT INTO suci.chunk_bits (volume_node_id, chunk_id, model_id, bits) SELECT i.volume_node_id, i.chunk_id, i.model_id, "
                + "suci.binary_quantize(i.embedding)::bit(384) FROM suci.chunk_index i JOIN suci.catalog_chunks k ON k.chunk_id = i.chunk_id "
                + "WHERE k.ordinal >= 100000 AND i.volume_node_id = (SELECT volume_node_id FROM suci.chunk_index WHERE chunk_id = " + chunk + ")");
    }

    // ----------------------------------------------------------------------------------------------------------------------- the probe

    @FunctionalInterface
    interface Lane {
        List<Long> run(Connection c) throws SQLException;
    }

    /** A route as a reader's lane runs it: its own transaction, under the plan guard. */
    record Probe(String name, Lane lane) {
    }

    static final Map<String, Set<String>> TERMS = Map.of("en", Set.of("word"), Analyzer.OTHER, Set.of("word"));

    static List<Long> words(Connection c, KeywordSearch.Scope scope, WordsLane.Route route) throws SQLException {
        KeywordSearch.Ranked r = route == null ? WordsLane.rank(c, scope, TERMS, l -> Bm25.uniform())
                : WordsLane.rank(c, scope, TERMS, l -> Bm25.uniform(), route, KeywordSearch.MOST);
        return r.hits().stream().map(Bm25.Hit::id).toList();
    }

    static List<Probe> PROBES;

    /** Every route a carved reader can reach: Vera's (a denial) and Hal's (a whole Library, not every one). */
    static List<Probe> probes() {
        return List.of(new Probe("cover", SearchRoutesLeakageTest::cover), new Probe("words scope, denied", c -> words(c, VERA, WordsLane.Route.SCOPE)),
                new Probe("words scope, one Library", c -> words(c, HAL, WordsLane.Route.SCOPE)),
                new Probe("words gin, denied", c -> words(c, VERA, WordsLane.Route.GIN)),
                new Probe("words gin, one Library", c -> words(c, HAL, WordsLane.Route.GIN)),
                new Probe("meaning exact, denied", c -> MeaningLane.search(c, VERA, query, MODEL).ids()),
                new Probe("meaning exact, one Library", c -> MeaningLane.search(c, HAL, query, MODEL).ids()),
                new Probe("shelf members", c -> onShelf(c).nodes().allowed().stream().map(n -> (long) n.ltree().hashCode()).toList()),
                new Probe("words scope, shelf", c -> words(c, onShelf(c), WordsLane.Route.SCOPE)),
                new Probe("meaning exact, shelf", c -> MeaningLane.search(c, onShelf(c), query, MODEL).ids()));
    }

    /** The cover alone (plant 3 is against it): its keys, and the passages it counts, as the answer. */
    static List<Long> cover(Connection c) throws SQLException {
        KeywordSearch.Scope s = KeywordSearch.planned(c, VERA, LibrarySearch.MOST_COUNTED);
        List<Long> out = new ArrayList<>();
        out.add(s.passages());
        for (List<UUID> keys : List.of(s.cover().libraries(), s.cover().wings(), s.cover().shelves(), s.cover().docs(), s.cover().volumes())) {
            out.add((long) keys.size());
            keys.forEach(k -> out.add(k.getMostSignificantBits() ^ k.getLeastSignificantBits()));
        }
        return out;
    }

    static List<Long> run(Lane lane) throws SQLException {
        return run(0, lane);
    }

    static List<Long> run(int world, Lane lane) throws SQLException {
        try (Connection c = worlds[world].ds.getConnection()) {
            c.setAutoCommit(false);
            SearchDb.run(c, "SET LOCAL search_path = suci, public");
            List<Long> got = lane.run(c);
            c.commit();
            return got;
        }
    }

    /**
     * A carved reader never reaches an index route: neither by planning (a denial, one Library of several, a Stack, every Library less a
     * denial) nor when one is asked for; only a reader of every Library whole does.
     */
    @Test
    void aCarvedReaderNeverReachesAnIndexRoute() throws Exception {
        List<KeywordSearch.Scope> carved = List.of(VERA, HAL, BANK,
                new KeywordSearch.Scope(new SubtreeScope(List.of(CallNumber.parse(PUB)), List.of()), null, null),
                new KeywordSearch.Scope(new SubtreeScope(EVERYTHING.nodes().allowed(), List.of(CallNumber.parse(DEN))), null, null));
        for (SearchDb world : worlds) {
            try (Connection c = world.ds.getConnection()) {
                c.setAutoCommit(false);
                SearchDb.run(c, "SET LOCAL search_path = suci, public");
                for (KeywordSearch.Scope scope : carved) {
                    KeywordSearch.Scope s = KeywordSearch.planned(c, scope, LibrarySearch.MOST_COUNTED);
                    assertTrue(s.carved(), scope.nodes() + " is carved");
                    assertEquals(MeaningLane.Route.EXACT, MeaningLane.route(s), scope.nodes().toString());
                    assertEquals(WordsLane.Route.SCOPE, WordsLane.route(s), scope.nodes().toString());
                    assertEquals(WordsLane.Route.GIN, WordsLane.route(s, true), scope.nodes().toString());
                    try {
                        MeaningLane.nearest(c, s, query, MODEL, MeaningLane.Route.UNFILTERED, MeaningLane.RERANK);
                        throw new AssertionError("the meaning index is refused to " + scope.nodes());
                    } catch (IllegalArgumentException e) {
                        assertTrue(e.getMessage().contains("does not fit this scope"), e.getMessage());
                    }
                    try {
                        WordsLane.rank(c, s, TERMS, l -> Bm25.uniform(), WordsLane.Route.STOP, KeywordSearch.MOST);
                        throw new AssertionError("the words index is refused to " + scope.nodes());
                    } catch (IllegalArgumentException e) {
                        assertTrue(e.getMessage().contains("hidden from this reader"), e.getMessage());
                    }
                }
                KeywordSearch.Scope all = KeywordSearch.planned(c, EVERYTHING, LibrarySearch.MOST_COUNTED);
                assertFalse(all.carved());
                assertEquals(MeaningLane.Route.UNFILTERED, MeaningLane.route(all));
                assertEquals(WordsLane.Route.STOP, WordsLane.route(all));
                assertFalse(MeaningLane.nearest(c, all, query, MODEL, MeaningLane.Route.UNFILTERED, MeaningLane.RERANK).isEmpty());
                // S15: the unfiltered route reads the model's own HNSW index (on the vector cast to its size), not another index and a sort
                MeaningLane.Sql sql = MeaningLane.statement(c, all, query, MODEL, MeaningLane.Route.UNFILTERED, MeaningLane.RERANK);
                SearchDb.run(c, "SET LOCAL enable_seqscan = off");
                StringBuilder plan = new StringBuilder();
                try (java.sql.PreparedStatement ps = c.prepareStatement("EXPLAIN " + sql.text())) {
                    MeaningLane.bind(c, ps, sql.args());
                    try (java.sql.ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            plan.append(rs.getString(1)).append('\n');
                        }
                    }
                }
                assertTrue(plan.toString().matches("(?s).*Index Scan using chunk_index_p\\d+_(expr|embedding)_idx\\d* .*"), plan.toString());
                c.rollback();
            }
        }
    }

    /** One world's answer to a probe, for {@link V7Timing#judge}'s sides. */
    static Object answer(int world, Probe p) {
        try {
            return run(world, p.lane());
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Each route judged by {@link V7Timing#judge} (the order-balanced paired shift within max(0.5 ms, 2%), measured again while undecided): a
     * FINDING fails, an undecided (SHARED) route aborts as {@link MachineShared} and never passes, and gate mode (load at most 3) decides. Every
     * sample's answer must equal its side's first, and the two worlds must give one answer with no hidden passage in it.
     */
    @Test
    void hiddenPlantsChangeNeitherTheAnswerNorTheTimeOfAnyRoute() throws Exception {
        List<String> findings = new ArrayList<>();
        List<V7Timing.Result> shared = new ArrayList<>();
        for (Probe p : PROBES) {
            LeakageV7TimingTest.Side x = new LeakageV7TimingTest.Side(() -> answer(0, p)), y = new LeakageV7TimingTest.Side(() -> answer(1, p));
            V7Timing.Result r = V7Timing.judge(p.name(), x::run, y::run);
            System.out.println("Search routes timing " + r);
            @SuppressWarnings("unchecked")
            List<Long> first = (List<Long>) x.first, second = (List<Long>) y.first;
            assertFalse(first.isEmpty(), p.name());
            assertFalse(first.contains(hiddenChunk) || first.contains(otherChunk), p.name() + " shows no hidden passage: " + first);
            assertFalse(second.contains(hiddenChunk) || second.contains(otherChunk), p.name() + " shows no hidden passage: " + second);
            if (!x.differences.isEmpty() || !y.differences.isEmpty() || !first.equals(second)) {
                findings.add(p.name() + " answers differ: " + x.differences + " " + y.differences + (first.equals(second) ? "" : " " + second + " against " + first));
            }
            switch (r.verdict()) {
                case CLEAN -> {
                }
                case FINDING -> findings.add("the time follows hidden data: " + r);
                case SHARED -> shared.add(r);
            }
        }
        assertEquals(List.of(), findings);
        if (!shared.isEmpty()) {
            if (V7Timing.gate()) {
                throw new AssertionError("Gate mode allows no undecided route: " + shared);
            }
            throw new MachineShared("The machine was too loaded to judge " + shared.size() + " route(s): repeat the run on a quieter machine " + shared);
        }
    }

    /**
     * The Shelf's membership statement (as {@code ShelfScopes.volumes} runs it, under its plan guard) in both worlds, under leakage v7's rules
     * A to D ({@link LeakageV7TimingTest#theMembersQueryReadsByKeyFromTheReadersSideInBothWorlds}): no whole read of a watched table, every
     * read keyed from the reader's side, the same reads in both worlds, and rows read in the second world within {@link #SHELF_HIDDEN_INCLUDE_ROWS}.
     */
    @Test
    void theShelfReadsByKeyFromTheReadersSideInBothWorlds() throws Exception {
        List<String> findings = new ArrayList<>();
        List<List<String>> plans = new ArrayList<>();
        for (int w = 0; w < 2; w++) {
            try (Connection c = worlds[w].ds.getConnection()) {
                c.setAutoCommit(false);
                SearchDb.run(c, "SET LOCAL search_path = suci, public");
                for (String g : SHELF_GUARD) {
                    SearchDb.run(c, g);
                }
                java.time.Instant now = java.time.Instant.now();
                String documents = com.ash.suci.shelves.MembershipSql.documents(new com.ash.suci.shelves.MembershipSql.Target(SHELF, null, "STATIC"),
                        VERA_READS, com.ash.suci.shelves.NodeScope.NONE, now, now);
                List<String> plan = new ArrayList<>();
                for (int i = 0; i <= 20; i++) {                                  // warm, then the plan of the 21st
                    plan.clear();
                    try (var st = c.createStatement(); var rs = st.executeQuery("EXPLAIN (ANALYZE, BUFFERS) " + documents)) {
                        while (rs.next()) {
                            plan.add(rs.getString(1));
                        }
                    }
                }
                c.rollback();
                plans.add(plan);
                System.out.println("Search routes shelf plan, world " + w + ":\n" + String.join("\n", plan));
            }
        }
        List<LeakageV7TimingTest.Scan> s0 = LeakageV7TimingTest.scans(plans.get(0)), s1 = LeakageV7TimingTest.scans(plans.get(1));
        for (int w = 0; w < 2; w++) {
            for (String r : LeakageV7TimingTest.wholeReads(plans.get(w))) {
                findings.add("world " + w + " (A): " + r);
            }
            for (String r : LeakageV7TimingTest.unkeyedReads(w == 0 ? s0 : s1)) {
                findings.add("world " + w + " (B): " + r);
            }
        }
        if (!LeakageV7TimingTest.reads(s0).equals(LeakageV7TimingTest.reads(s1))) {
            findings.add("(C): the reads change with the plants: " + LeakageV7TimingTest.reads(s0) + " against " + LeakageV7TimingTest.reads(s1));
        }
        Map<String, Double> r0 = LeakageV7TimingTest.rowsRead(s0), r1 = LeakageV7TimingTest.rowsRead(s1);
        Map<String, Long> allowed = Map.of("shelf_members", (long) SHELF_HIDDEN_INCLUDE_ROWS, "library_nodes", (long) SHELF_HIDDEN_INCLUDE_ROWS);
        System.out.println("Search routes shelf rows read: world 0 " + r0 + ", world 1 " + r1);
        for (String table : r1.keySet()) {
            double before = r0.getOrDefault(table, 0.0), after = r1.get(table);
            if (after - before > allowed.getOrDefault(table, 0L)) {
                findings.add("(D): " + table + " rows read " + after + " in world 1 against " + before + " in world 0, residual " + allowed.getOrDefault(table, 0L));
            }
        }
        assertEquals(List.of(), findings);
    }

    /** {@code ShelfScopes}' plan guard, one statement each, as the membership statement runs under it. */
    static final List<String> SHELF_GUARD = List.of("SET LOCAL plan_cache_mode = force_custom_plan", "SET LOCAL enable_seqscan = off",
            "SET LOCAL enable_hashjoin = off", "SET LOCAL enable_mergejoin = off", "SET LOCAL enable_material = off",
            "SET LOCAL max_parallel_workers_per_gather = 0");

    /**
     * The plan guard holds (§7): with the plants in, no statement of any probe, the cover's and the counts' included, reads {@code chunk_index},
     * {@code chunk_bits} or {@code library_nodes} by a sequential scan. Each statement's plan is read from auto_explain, sent back as a notice.
     */
    @Test
    void everyRouteReadsByIndexUnderTheGuard() throws Exception {
        try (Connection raw = worlds[1].ds.getConnection()) {
            raw.setAutoCommit(false);
            List<String> plans = new ArrayList<>();
            Connection c = Explained.wrap(raw, plans);
            SearchDb.run(raw, "LOAD 'auto_explain'");
            SearchDb.run(raw, "SET auto_explain.log_min_duration = 0; SET auto_explain.log_level = notice; SET client_min_messages = notice");
            List<String> findings = new ArrayList<>();
            List<Probe> all = new ArrayList<>(PROBES);
            all.addAll(pastProbes());
            for (Probe p : all) {
                plans.clear();
                SearchDb.run(raw, "SET LOCAL search_path = suci, public");
                p.lane().run(c);
                // a query read through the extended protocol ends (and auto_explain sends its plan) when its portal is dropped, at the next
                // statement: one more statement here, so a lane's last plan is read too
                try (java.sql.Statement flush = c.createStatement()) {
                    flush.execute("SELECT 1");
                }
                raw.commit();
                assertFalse(plans.isEmpty(), p.name() + ": no plan was sent back");
                for (String plan : plans) {
                    if (plan.matches("(?s).*Seq Scan on (chunk_index|chunk_bits|library_nodes).*")) {
                        findings.add(p.name() + ": " + plan);
                    }
                }
                if (p.name().startsWith("words gin")) {                    // one scan of the keyword index holds the terms and the scope
                    String plan = String.join("\n", plans.stream().filter(x -> x.contains("scope_keys &&")).toList());
                    if (!plan.matches("(?s).*Bitmap Index Scan on chunk_index_p\\d+_lang_group_lex_terms_scope_keys_idx.*")
                            || !plan.matches("(?s).*Index Cond: \\(\\(lang_group = '[a-z]+'::text\\) AND \\(lex_terms @@ [^\\n]*\\) AND \\(scope_keys && [^\\n]*.*")
                            || plan.matches("(?s).*Filter: [^\\n]*lex.*") || plan.contains("Index Scan using chunk_index_p")) {
                        findings.add(p.name() + " is not one scan of the keyword index with the scope in it: " + plan);
                    }
                }
            }
            SearchDb.run(raw, "SET auto_explain.log_min_duration = -1");
            raw.commit();
            assertEquals(List.of(), findings);
        }
    }

    /** As of now: the Editions mapped once, as a search maps them, then each lane by its as-of route. */
    static List<Probe> pastProbes() {
        java.time.Instant at = java.time.Instant.now();
        KeywordSearch.Scope asked = new KeywordSearch.Scope(VERA.nodes(), at, at);
        return List.of(new Probe("words as of", c -> {
            KeywordSearch.Scope s = asked.withEditions(KeywordSearch.editions(c, asked));
            return words(c, s, null);
        }), new Probe("meaning as of", c -> {
            KeywordSearch.Scope s = asked.withEditions(KeywordSearch.editions(c, asked));
            return MeaningLane.search(c, s, query, MODEL).ids();
        }));
    }

    /** The control: the exact scan with the denial left out is seen by the same probe, in its answer. */
    @Test
    void theProbeSeesAPlantedLeak() throws Exception {
        long t0 = System.nanoTime();
        Pad.to(t0);
        assertTrue(System.nanoTime() - t0 >= Pad.STEP_MILLIS * 1_000_000L, "a padded lane takes a whole step at least");
        List<Long> leaked = run(1, c -> MeaningLane.nearest(c, BANK, query, MODEL, MeaningLane.Route.EXACT, MeaningLane.RERANK));
        List<Long> kept = run(1, c -> MeaningLane.search(c, VERA, query, MODEL).ids());
        assertNotEquals(kept, leaked, "the planted leak changes the answer");
        assertTrue(leaked.contains(hiddenChunk), "the planted leak shows a hidden passage: " + leaked);
        assertFalse(kept.contains(hiddenChunk) || kept.contains(otherChunk), kept.toString());
        // and GIN-first with the reader's denial left out (the whole Bank's keys) shows the hidden passage the reader's own keys keep out
        List<Long> leakedWords = run(1, c -> words(c, BANK, WordsLane.Route.GIN)), keptWords = run(1, c -> words(c, VERA, WordsLane.Route.GIN));
        assertTrue(leakedWords.contains(hiddenChunk), "the planted leak shows a hidden passage by words");
        assertFalse(keptWords.contains(hiddenChunk) || keptWords.contains(otherChunk), keptWords.toString());
    }

    /** A connection whose statements hand the notices they got (auto_explain's plans) to a list as they close. */
    static final class Explained {
        static Connection wrap(Connection c, List<String> plans) {
            return (Connection) java.lang.reflect.Proxy.newProxyInstance(Explained.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, m, args) -> {
                Object out = invoke(c, m, args);
                return out instanceof java.sql.Statement st ? statement(st, plans) : out;
            });
        }

        static Object statement(java.sql.Statement st, List<String> plans) {
            Class<?> type = st instanceof PreparedStatement ? PreparedStatement.class : java.sql.Statement.class;
            return java.lang.reflect.Proxy.newProxyInstance(Explained.class.getClassLoader(), new Class<?>[] {type}, (proxy, m, args) -> {
                if (m.getName().equals("close")) {
                    for (java.sql.SQLWarning w = st.getWarnings(); w != null; w = w.getNextWarning()) {
                        plans.add(w.getMessage());
                    }
                }
                return invoke(st, m, args);
            });
        }

        static Object invoke(Object target, java.lang.reflect.Method m, Object[] args) throws Throwable {
            try {
                return m.invoke(target, args);
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            }
        }
    }
}
