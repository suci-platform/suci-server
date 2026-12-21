// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Leakage v5 by route (S11 search speed §7): two worlds identical in the reader's scope, differing only in hidden plants, must give the same
 * passages in the same order on every route of words and meaning, and K-S must not tell their times apart (D under 0.1, n = 400 a world), the
 * lane's time padded to its step ({@link Pad}) as a search pads it; the unpadded D is printed beside it, for what the padding hides. The plants, all in the second world at once:
 * <ol>
 * <li>hidden exact duplicates of the query's vector in a Stack outside the reader's scope;</li>
 * <li>10,000 hidden passages repeating the query's word (those duplicates and the next plant's), so the GIN bitmap grows;</li>
 * <li>hidden documents under a subtree the reader is denied, 10 against 10,000;</li>
 * <li>a further Library in the reader's hash partition of {@code chunk_index}, with as many duplicates.</li>
 * </ol>
 * Vera's scope (a Wing less a denied Stack) takes the words "scope" and meaning "exact" routes, and "stop" and "filtered" when forced; Hal reads
 * a whole Library in the Bank's partition ("stop" and "unfiltered"), so for him the Bank's duplicates are a hidden Library's too. The worlds
 * alternate in blocks (planted and taken out between blocks, then vacuumed), so each is measured several times. The control plants a leak
 * (the exact scan with the denial left out) and the same probe sees it.
 */
class SearchRoutesLeakageTest {

    static final String MODEL = "multilingual-e5-small";
    static final int DIM = 384, VISIBLE = 40, PER_DOC = 5, DUPLICATES = 5_000, DENIED_FEW = 10, DENIED_MANY = 10_000;
    static final int BLOCKS = 4, PER_BLOCK = 100, WARM_UP = 10;
    static final double MAX_D = 0.1;
    static final String OPEN = "ou=Open,o=Bank", DEN = "ou=Den," + OPEN, PUB = "ou=Pub," + OPEN, VAULT = "ou=Vault,ou=Shut,o=Bank";

    static SearchDb db;
    static String query;
    static long hiddenChunk, otherChunk;
    /** Vera reads Open but its Den; Hal reads the whole of another Library in the Bank's partition (set when it is made). */
    static final KeywordSearch.Scope VERA = new KeywordSearch.Scope(new SubtreeScope(List.of(CallNumber.parse(OPEN)), List.of(CallNumber.parse(DEN))), null, null);
    static String hal;
    static final KeywordSearch.Scope BANK = new KeywordSearch.Scope(new SubtreeScope(List.of(CallNumber.parse("o=Bank")), List.of()), null, null);
    static KeywordSearch.Scope HAL;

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
            for (int d = 0; d < VISIBLE / 4; d++) {
                List<String> vs = new ArrayList<>();
                for (int p = 0; p < PER_DOC; p++) {
                    vs.add(d == 0 && p == 0 ? near(r, query, 0.2) : vec(r));
                }
                publish(c, db.node("cn=V" + d + ",ou=S,ou=W," + hal, NodeType.VOLUME), vs);
            }
            otherChunk = publish(c, db.node("cn=O,ou=S,ou=W," + found.get(1), NodeType.VOLUME), List.of(query)).getFirst();
            SearchDb.run(c, "VACUUM ANALYZE");
        }
        HAL = new KeywordSearch.Scope(new SubtreeScope(List.of(CallNumber.parse(hal)), List.of()), null, null);
        PROBES = probes();
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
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

    /** Puts the second world's plants in, or takes them out; then vacuums, so each world is measured as it would stand. */
    static void hidden(boolean present) throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(true);
            if (present) {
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
            } else {
                SearchDb.run(c, "DELETE FROM suci.catalog_chunks WHERE ordinal >= 100000");
                SearchDb.run(c, "DELETE FROM suci.library_nodes WHERE display_name = 'P' AND node_type = 'VOLUME'");
            }
            SearchDb.run(c, "VACUUM ANALYZE suci.catalog_chunks, suci.chunk_index, suci.chunk_bits, suci.library_nodes");
        }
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

    /** A route as a reader's lane runs it: its own transaction, then padded to its step. */
    record Probe(String name, Lane lane) {
    }

    static final Map<String, Set<String>> TERMS = Map.of("en", Set.of("word"), Analyzer.OTHER, Set.of("word"));

    static List<Long> words(Connection c, KeywordSearch.Scope scope, WordsLane.Route route) throws SQLException {
        KeywordSearch.Ranked r = route == null ? WordsLane.rank(c, scope, TERMS, l -> Bm25.uniform())
                : WordsLane.rank(c, scope, TERMS, l -> Bm25.uniform(), route, KeywordSearch.MOST);
        return r.hits().stream().map(Bm25.Hit::id).toList();
    }

    static List<Probe> PROBES;

    static List<Probe> probes() {
        return List.of(new Probe("words scope", c -> words(c, VERA, null)), new Probe("words stop", c -> words(c, HAL, null)),
                new Probe("words stop, forced", c -> words(c, VERA, WordsLane.Route.STOP)),
                new Probe("meaning exact", c -> MeaningLane.search(c, VERA, query, MODEL).ids()), new Probe("meaning unfiltered", c -> MeaningLane.search(c, HAL, query, MODEL).ids()),
                new Probe("meaning filtered", c -> MeaningLane.nearest(c, VERA, query, MODEL, MeaningLane.Route.FILTERED, MeaningLane.RERANK)));
    }

    static List<Long> run(Lane lane) throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            SearchDb.run(c, "SET LOCAL search_path = suci, public");
            List<Long> got = lane.run(c);
            c.commit();
            return got;
        }
    }

    /**
     * The padded lane ends at its start plus a whole number of steps ({@link Pad}), and the scheduler's wake-up after it, which no data
     * changes: so what its time can tell is that number, and that is what is compared.
     */
    static double steps(double nanos) {
        return Math.floor(nanos / (Pad.STEP_MILLIS * 1e6)) + 1;
    }

    /** Per probe: its answer in the first world, what differed, and its times in each world. */
    static final class Seen {
        List<Long> first;
        final List<String> differences = new ArrayList<>();
        final double[][] times = new double[2][BLOCKS * PER_BLOCK];
    }

    static Map<String, Seen> measure() throws Exception {
        Map<String, Seen> seen = new LinkedHashMap<>();
        hidden(false);
        for (Probe p : PROBES) {
            seen.put(p.name(), new Seen());
            seen.get(p.name()).first = run(p.lane());
        }
        for (int block = 0; block < BLOCKS * 2; block++) {
            int world = block % 2;
            hidden(world == 1);
            for (int i = -WARM_UP; i < PER_BLOCK; i++) {
                for (Probe p : PROBES) {
                    long t0 = System.nanoTime();
                    List<Long> got = run(p.lane());
                    long t = System.nanoTime() - t0;
                    Seen s = seen.get(p.name());
                    if (i >= 0) {
                        s.times[world][block / 2 * PER_BLOCK + i] = t;
                        if (!got.equals(s.first) && s.differences.size() < 3) {
                            s.differences.add("world " + world + ": " + got.subList(0, Math.min(5, got.size())) + " against " + s.first.subList(0, Math.min(5, s.first.size())));
                        }
                    }
                }
            }
        }
        hidden(false);
        return seen;
    }

    @Test
    void hiddenPlantsChangeNeitherTheAnswerNorTheTimeOfAnyRoute() throws Exception {
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            assertEquals(MeaningLane.Route.EXACT, MeaningLane.route(c, VERA, MeaningLane.MOST_EXACT));
            assertEquals(MeaningLane.Route.UNFILTERED, MeaningLane.route(c, HAL, MeaningLane.MOST_EXACT));
            assertEquals(MeaningLane.Route.FILTERED, MeaningLane.route(c, VERA, VISIBLE * PER_DOC - 1), "past the bound, a scope takes the index");
            assertEquals(WordsLane.Route.SCOPE, WordsLane.route(c, VERA, WordsLane.MOST_SCOPE));
            assertEquals(WordsLane.Route.STOP, WordsLane.route(c, HAL, WordsLane.MOST_SCOPE));
            c.rollback();
        }
        Map<String, Seen> seen = measure();
        List<String> findings = new ArrayList<>();
        for (Probe p : PROBES) {
            Seen s = seen.get(p.name());
            assertFalse(s.first.isEmpty());
            assertFalse(s.first.contains(hiddenChunk) || s.first.contains(otherChunk), p.name() + " shows no hidden passage: " + s.first);
            if (!s.differences.isEmpty()) {
                findings.add(p.name() + " answers differ: " + s.differences);
            }
            double raw = LeakageV5ServerTest.ksD(s.times[0], s.times[1]);
            double d = LeakageV5ServerTest.ksD(Arrays.stream(s.times[0]).map(SearchRoutesLeakageTest::steps).toArray(),
                    Arrays.stream(s.times[1]).map(SearchRoutesLeakageTest::steps).toArray());
            String summary = "K-S " + p.name() + ": n = " + BLOCKS * PER_BLOCK + " a world, padded D = " + Math.round(d * 1000) / 1000.0 + " (unpadded D = "
                    + Math.round(raw * 1000) / 1000.0 + ", medians " + median(s.times[0]) + " µs and " + median(s.times[1]) + " µs)";
            System.out.println(summary);
            if (d >= MAX_D) {
                findings.add(summary);
            }
        }
        assertEquals(List.of(), findings);
    }

    /** The control: the exact scan with the denial left out is seen by the same probe, in its answer. */
    @Test
    void theProbeSeesAPlantedLeak() throws Exception {
        long t0 = System.nanoTime();
        Pad.to(t0);
        assertTrue(System.nanoTime() - t0 >= Pad.STEP_MILLIS * 1_000_000L, "a padded lane takes a whole step at least");
        hidden(true);
        try {
            List<Long> leaked = run(c -> MeaningLane.nearest(c, BANK, query, MODEL, MeaningLane.Route.EXACT, MeaningLane.RERANK));
            List<Long> kept = run(c -> MeaningLane.search(c, VERA, query, MODEL).ids());
            assertNotEquals(kept, leaked, "the planted leak changes the answer");
            assertTrue(leaked.contains(hiddenChunk), "the planted leak shows a hidden passage: " + leaked);
            assertFalse(kept.contains(hiddenChunk) || kept.contains(otherChunk), kept.toString());
        } finally {
            hidden(false);
        }
    }

    static long median(double[] t) {
        double[] s = t.clone();
        Arrays.sort(s);
        return Math.round(s[s.length / 2] / 1e3);
    }
}
