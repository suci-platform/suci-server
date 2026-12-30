// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.app.leakage.LeakageV9Recorder;
import com.ash.suci.app.leakage.V9;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Leakage v9, the {@code routes} family: PlanGuard's plan shape at 384 and at 1024 (S15 §7). Each size is a database of its own whose model
 * in use has that size (the seeded {@code multilingual-e5-small} at 384; a file model {@code routes-1024}, approved as {@code search.model.add}
 * approves one, at 1024), holding a reader's visible Stack, a Stack denied to her with exact copies of the query's vector, and a Library she
 * cannot read with more. At each size:
 * <ul>
 * <li>the unfiltered route (a reader of every Library whole) reads the model's own HNSW index, the one on {@code embedding::halfvec(N)} for
 * that model, and no other index with a sort;</li>
 * <li>the exact route a carved reader takes, under the plan guard, scans neither {@code chunk_index}, {@code chunk_bits} nor
 * {@code library_nodes} sequentially, and compares {@code varbit <~> bit} with no cast on the stored bits (a cast would defeat the bits'
 * index and read every row);</li>
 * <li>and the carved answer holds no hidden passage, where the same scan with the denial left out (the control) does.</li>
 * </ul>
 */
@ExtendWith(LeakageV9Recorder.class)
@V9(family = "routes")
class LeakageV9PlanShapeTest {

    record World(SearchDb db, String model, int dims, String query, List<Long> hidden) {
    }

    static final String OPEN = "ou=Open,o=Bank", PUB = "ou=Pub," + OPEN, DEN = "ou=Den," + OPEN;
    static final KeywordSearch.Scope CARVED = new KeywordSearch.Scope(new SubtreeScope(List.of(CallNumber.parse(OPEN)), List.of(CallNumber.parse(DEN))), null, null);
    static final KeywordSearch.Scope LEAKED = new KeywordSearch.Scope(new SubtreeScope(List.of(CallNumber.parse(OPEN)), List.of()), null, null);
    static final KeywordSearch.Scope EVERYTHING = new KeywordSearch.Scope(new SubtreeScope(List.of(CallNumber.parse("o=Bank"), CallNumber.parse("o=Vault")),
            List.of()), null, null);
    static final Pattern MODEL_INDEX = Pattern.compile("Index Scan using (chunk_index_p\\d+_(?:expr|embedding)_idx\\d*) ");   // PostgreSQL names it after the cast's column
    static World small, large;

    @BeforeAll
    static void build() throws Exception {
        small = world("multilingual-e5-small", 384);
        large = world("routes-1024", 1024);
    }

    @AfterAll
    static void drop() throws SQLException {
        for (World w : new World[] {small, large}) {
            if (w != null) {
                w.db().close();
            }
        }
    }

    /** A database whose model in use has {@code dims} dimensions, with the plants. */
    static World world(String model, int dims) throws Exception {
        SearchDb db = SearchDb.create();
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(true);
            if (dims != 384) {
                SearchDb.run(c, "INSERT INTO suci.embed_models (model_id, sha256, dimensions, licence, added_by) VALUES ('" + model + "', repeat('b', 64), "
                        + dims + ", 'test', 'test')");
                SearchDb.run(c, "SELECT suci.embed_model_index('" + model + "')");
                SearchDb.run(c, "UPDATE suci.embed_model_in_use SET model_id = '" + model + "'");
            }
            db.node("o=Bank", NodeType.LIBRARY);
            db.node(OPEN, NodeType.WING);
            db.node(PUB, NodeType.STACK);
            db.node(DEN, NodeType.STACK);
            db.node("o=Vault", NodeType.LIBRARY);
            db.node("ou=Box,o=Vault", NodeType.WING);
            db.node("ou=Gold,ou=Box,o=Vault", NodeType.STACK);
            SplittableRandom r = new SplittableRandom(dims);
            String query = vec(r, dims);
            for (int d = 0; d < 30; d++) {
                List<String> vs = new ArrayList<>();
                for (int p = 0; p < 4; p++) {
                    vs.add(vec(r, dims));
                }
                publish(db, c, db.node("cn=V" + d + "," + PUB, NodeType.VOLUME), model, vs);
            }
            List<Long> hidden = publish(db, c, db.node("cn=H," + DEN, NodeType.VOLUME), model, List.of(query, query));     // both looked for (review L8)
            for (int d = 0; d < 10; d++) {
                publish(db, c, db.node("cn=G" + d + ",ou=Gold,ou=Box,o=Vault", NodeType.VOLUME), model, List.of(query, vec(r, dims)));
            }
            SearchDb.run(c, "VACUUM ANALYZE");
            return new World(db, model, dims, query, hidden);
        }
    }

    static List<Long> publish(SearchDb db, Connection c, UUID vol, String model, List<String> vectors) throws SQLException {
        UUID card = db.publish(c, vol, "en", vectors.stream().map(v -> List.of("word")).toList());
        List<Long> chunks = SearchDb.longs(c, "SELECT chunk_id FROM suci.catalog_chunks WHERE card_id = '" + card + "' ORDER BY ordinal");
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO suci.chunk_vectors (chunk_id, model_id, embedding) VALUES (?, ?, ?::suci.halfvec)")) {
            for (int i = 0; i < chunks.size(); i++) {
                ps.setLong(1, chunks.get(i));
                ps.setString(2, model);
                ps.setString(3, vectors.get(i));
                ps.addBatch();
            }
            ps.executeBatch();
        }
        SearchDb.run(c, "SELECT suci.chunk_index_refresh('" + vol + "')");
        return chunks;
    }

    static String vec(SplittableRandom r, int dims) {
        double[] v = new double[dims];
        for (int i = 0; i < dims; i++) {
            v[i] = r.nextDouble() * 2 - 1;
        }
        return SearchRoutesLeakageTest.text(v);
    }

    static String explain(Connection c, String verbose, MeaningLane.Sql sql) throws SQLException {
        StringBuilder plan = new StringBuilder();
        try (PreparedStatement ps = c.prepareStatement("EXPLAIN " + verbose + sql.text())) {
            MeaningLane.bind(c, ps, sql.args());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    plan.append(rs.getString(1)).append('\n');
                }
            }
        }
        return plan.toString();
    }

    /** The unfiltered route reads the model's own index: on the vector cast to the model's size, for the model's rows. */
    static void unfilteredReadsTheModelsOwnIndex(World w) throws Exception {
        try (Connection c = w.db().ds.getConnection()) {
            c.setAutoCommit(false);
            SearchDb.run(c, "SET LOCAL search_path = suci, public");
            KeywordSearch.Scope all = KeywordSearch.planned(c, EVERYTHING, LibrarySearch.MOST_COUNTED);
            assertFalse(all.carved(), "a reader of every Library whole");
            assertEquals(MeaningLane.Route.UNFILTERED, MeaningLane.route(all));
            MeaningLane.Sql sql = MeaningLane.statement(c, all, w.query(), w.model(), MeaningLane.Route.UNFILTERED, MeaningLane.RERANK);
            assertTrue(sql.text().contains("::halfvec(" + w.dims() + ")"), "the statement casts to the model's size: " + sql.text());
            SearchDb.run(c, "SET LOCAL enable_seqscan = off; SET LOCAL enable_bitmapscan = off; SET LOCAL enable_sort = off");
            String plan = explain(c, "", sql);
            Matcher m = MODEL_INDEX.matcher(plan);
            assertTrue(m.find(), w.dims() + ": the unfiltered route reads an HNSW index on the cast vector: " + plan);
            String def = SearchDb.one(c, "SELECT indexdef FROM pg_indexes WHERE indexname = '" + m.group(1) + "'");
            assertTrue(def.contains("halfvec(" + w.dims() + ")") && def.contains("'" + w.model() + "'") && def.contains("hnsw"),
                    w.dims() + ": the index read is the model's own: " + def);
            c.rollback();
        }
    }

    /** The exact route under the plan guard: no sequential scan, no cast on the stored bits, and a carved answer without the hidden passage. */
    static void exactUnderTheGuardScansNothingAndCastsNothing(World w) throws Exception {
        try (Connection c = w.db().ds.getConnection()) {
            c.setAutoCommit(false);
            SearchDb.run(c, "SET LOCAL search_path = suci, public");
            KeywordSearch.Scope s = KeywordSearch.planned(c, CARVED, LibrarySearch.MOST_COUNTED);
            assertTrue(s.carved());
            assertEquals(MeaningLane.Route.EXACT, MeaningLane.route(s));
            MeaningLane.Sql sql = MeaningLane.statement(c, s, w.query(), w.model(), MeaningLane.Route.EXACT, MeaningLane.RERANK);
            List<String> findings = new ArrayList<>();
            if (!sql.text().contains("b.bits <~> binary_quantize(")) {
                findings.add("the statement does not compare the stored bits as they are: " + sql.text());
            }
            if (sql.text().matches("(?s).*b\\.bits\\s*::.*") || sql.text().matches("(?s).*CAST\\s*\\(\\s*b\\.bits.*")) {
                findings.add("the statement casts the stored bits: " + sql.text());
            }
            PlanGuard.apply(c, true);
            String plan = explain(c, "(VERBOSE) ", sql);
            if (plan.matches("(?s).*Seq Scan on (suci\\.)?(chunk_index|chunk_bits|library_nodes).*")) {
                findings.add(w.dims() + ": a sequential scan under the guard: " + plan);
            }
            if (plan.matches("(?s).*\\(?b\\.bits\\)?\\s*::\\s*(bit|varbit|bit varying).*")) {
                findings.add(w.dims() + ": the plan casts the stored bits: " + plan);
            }
            // keyed by the bits' own index: an index scan, or a bitmap index scan of it (either is a keyed read, never a scan)
            if (!plan.matches("(?s).*Index (Only )?Scan using \\S*chunk_bits\\S* .*") && !plan.matches("(?s).*Bitmap Index Scan on \\S*chunk_bits\\S* .*")) {
                findings.add(w.dims() + ": the bits are not read by their index: " + plan);
            }
            c.rollback();
            List<Long> kept = run(w, CARVED);
            if (kept.isEmpty()) {
                findings.add(w.dims() + ": the carved answer is empty, so it shows nothing either way");
            }
            if (kept.stream().anyMatch(w.hidden()::contains)) {
                findings.add(w.dims() + ": the carved answer holds a hidden passage");
            }
            assertEquals(List.of(), findings);
        }
    }

    /**
     * The as-of route (review L8): under the guard as of now, no sequential scan of {@code chunk_index}, {@code chunk_bits} or
     * {@code library_nodes}, the statement compares the vectors with no cast to a size, and the carved answer as of now holds neither hidden
     * passage.
     */
    static void asOfUnderTheGuard(World w) throws Exception {
        java.time.Instant at = java.time.Instant.now();
        KeywordSearch.Scope asked = new KeywordSearch.Scope(CARVED.nodes(), at, at);
        List<String> findings = new ArrayList<>();
        try (Connection c = w.db().ds.getConnection()) {
            c.setAutoCommit(false);
            SearchDb.run(c, "SET LOCAL search_path = suci, public");
            KeywordSearch.Scope s = asked.withEditions(KeywordSearch.editions(c, asked));
            assertEquals(MeaningLane.Route.AS_OF, MeaningLane.route(asked));
            MeaningLane.Sql sql = MeaningLane.statement(c, s, w.query(), w.model(), MeaningLane.Route.AS_OF, MeaningLane.RERANK);
            if (sql.text().contains("::halfvec(")) {
                findings.add(w.dims() + ": the as-of statement casts the vectors to a size: " + sql.text());
            }
            PlanGuard.apply(c, false);
            String plan = explain(c, "(VERBOSE) ", sql);
            if (plan.matches("(?s).*Seq Scan on (suci\\.)?(chunk_index|chunk_bits|library_nodes).*")) {
                findings.add(w.dims() + ": a sequential scan under the guard as of now: " + plan);
            }
            c.rollback();
            c.setAutoCommit(false);
            SearchDb.run(c, "SET LOCAL search_path = suci, public");
            List<Long> kept = MeaningLane.nearest(c, asked, w.query(), w.model(), MeaningLane.Route.AS_OF, MeaningLane.RERANK);
            c.rollback();
            if (kept.isEmpty()) {
                findings.add(w.dims() + ": the as-of answer is empty, so it shows nothing either way");
            }
            if (kept.stream().anyMatch(w.hidden()::contains)) {
                findings.add(w.dims() + ": the carved answer as of now holds a hidden passage");
            }
        }
        assertEquals(List.of(), findings);
    }

    @Test
    void theAsOfRouteUnderTheGuardAt384() throws Exception {
        asOfUnderTheGuard(small);
    }

    @Test
    void theAsOfRouteUnderTheGuardAt1024() throws Exception {
        asOfUnderTheGuard(large);
    }

    static List<Long> run(World w, KeywordSearch.Scope scope) throws SQLException {
        try (Connection c = w.db().ds.getConnection()) {
            c.setAutoCommit(false);
            SearchDb.run(c, "SET LOCAL search_path = suci, public");
            KeywordSearch.Scope s = KeywordSearch.planned(c, scope, LibrarySearch.MOST_COUNTED);
            List<Long> out = MeaningLane.nearest(c, s, w.query(), w.model(), MeaningLane.Route.EXACT, MeaningLane.RERANK);
            c.rollback();
            return out;
        }
    }

    @Test
    void theUnfilteredRouteReadsTheModelsOwnIndexAt384() throws Exception {
        unfilteredReadsTheModelsOwnIndex(small);
    }

    @Test
    void theUnfilteredRouteReadsTheModelsOwnIndexAt1024() throws Exception {
        unfilteredReadsTheModelsOwnIndex(large);
    }

    @Test
    void theExactRouteUnderTheGuardScansAndCastsNothingAt384() throws Exception {
        exactUnderTheGuardScansNothingAndCastsNothing(small);
    }

    @Test
    void theExactRouteUnderTheGuardScansAndCastsNothingAt1024() throws Exception {
        exactUnderTheGuardScansNothingAndCastsNothing(large);
    }

    /** The control: the exact scan with the denial left out shows the hidden passage, at both sizes, to the same check. */
    @Test
    @V9(control = true)
    void theSameCheckSeesTheDenialLeftOut() throws Exception {
        for (World w : new World[] {small, large}) {
            assertTrue(run(w, LEAKED).containsAll(w.hidden()), w.dims() + ": the planted leak shows both hidden passages");
        }
    }
}
