// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.ChunkIndexTest.edition;
import static com.ash.suci.persistence.ChunkIndexTest.event;
import static com.ash.suci.persistence.ChunkIndexTest.one;
import static com.ash.suci.persistence.ChunkIndexTest.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Passages' vectors: kept while an Edition is hidden and served again when it is shown, never served while it is hidden, and gone with their
 * passages, also when the passages are deleted while the vectors are being stored.
 */
class ChunkVectorsTest {

    static TestDatabase db;

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        try (Connection c = open()) {
            run(c, "INSERT INTO library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) VALUES ('o=Bank', 'o_Bank', ARRAY['o'], 'LIBRARY', 'Bank')");
            run(c, "INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
        }
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    static Connection open() throws SQLException {
        Connection c = db.raw();
        try (Statement st = c.createStatement()) {
            st.execute("SET search_path = suci");
        }
        return c;
    }

    static String volume(Connection c, String name) throws SQLException {
        return one(c, "INSERT INTO library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) VALUES ('cn=" + name + ",o=Bank', 'o_Bank.cn_" + name
                + "', ARRAY['o','cn'], 'VOLUME', 'V') RETURNING node_id::text");
    }

    static List<Float> unit(int axis) {
        Float[] v = new Float[384];
        java.util.Arrays.fill(v, 0f);
        v[axis] = 1f;
        return List.of(v);
    }

    static int store(Connection c, String card) throws SQLException {
        PgVectors.Model m = PgVectors.model(c);
        List<PgVectors.Passage> todo = PgVectors.missing(c, UUID.fromString(card), m);
        return PgVectors.store(c, m, todo, todo.stream().map(p -> unit(p.ordinal())).toList());
    }

    static String served(Connection c, String vol) throws SQLException {
        return one(c, "SELECT count(*) || ' ' || count(embedding) || ' ' || count(model_id) FROM chunk_index WHERE volume_node_id = '" + vol + "'");
    }

    /** The bits served for the document, and how many of them are not exactly its served vectors' signs. */
    static String bits(Connection c, String vol) throws SQLException {
        return one(c, "SELECT count(*) || ' ' || count(*) FILTER (WHERE i.chunk_id IS NULL OR b.bits <> binary_quantize(i.embedding)::bit(384) OR b.model_id <> i.model_id) "
                + "FROM chunk_bits b LEFT JOIN chunk_index i ON i.chunk_id = b.chunk_id WHERE b.volume_node_id = '" + vol + "'");
    }

    @Test
    void vectorsOutliveHidingAndAreServedOnlyWhileTheEditionIsShown() throws SQLException {
        try (Connection c = open()) {
            String vol = volume(c, "Hide"), card = edition(c, vol, null, null);
            PgVectors.Model m = PgVectors.model(c);
            event(c, card, "PUBLISHED");
            assertEquals(2, store(c, card));
            assertEquals("2 0 0", served(c, vol), "storing serves nothing by itself");
            PgVectors.Stored first = PgVectors.finish(c, UUID.fromString(card), UUID.fromString(vol), m);
            assertEquals("2 2 2", served(c, vol));
            assertEquals("2 0", bits(c, vol), "the bits are served with the vectors");
            assertEquals("2", one(c, "SELECT passages FROM chunk_index_documents WHERE volume_node_id = '" + vol + "'"));
            assertEquals(2, first.vectors());
            assertNotNull(first.sha256());
            event(c, card, "QUARANTINED");
            assertEquals("0 0 0", served(c, vol), "hidden in the same transaction");
            assertEquals("0 0", bits(c, vol), "the bits too");
            assertEquals("0", one(c, "SELECT passages FROM chunk_index_documents WHERE volume_node_id = '" + vol + "'"));
            assertEquals(first, PgVectors.finish(c, UUID.fromString(card), UUID.fromString(vol), m), "a job that ends now keeps the vectors");
            assertEquals("0 0 0", served(c, vol), "and serves none");
            event(c, card, "RELEASED");
            assertEquals("2 2 2", served(c, vol), "shown again with its vectors, nothing computed");
            assertEquals("2 0", bits(c, vol));
            assertEquals(List.of(), PgVectors.missing(c, UUID.fromString(card), m));

            String next = edition(c, vol, null, null);
            event(c, next, "PUBLISHED");
            assertEquals("2 0 0", served(c, vol), "the next Edition is found by its words until its own job is done");
            assertEquals("0 0", bits(c, vol), "and has no bits until then");
            PgVectors.finish(c, UUID.fromString(card), UUID.fromString(vol), m);
            assertEquals("2 0 0", served(c, vol), "a superseded Edition's late job serves nothing");
            run(c, "DELETE FROM catalog_chunks WHERE card_id = '" + card + "'");
            assertEquals(new PgVectors.Stored(0, 0, null), PgVectors.finish(c, UUID.fromString(card), UUID.fromString(vol), m), "a shred takes them");
            store(c, next);
            PgVectors.finish(c, UUID.fromString(next), UUID.fromString(vol), m);
            assertEquals("2 0", bits(c, vol));
            run(c, "DELETE FROM catalog_chunks WHERE card_id = '" + next + "'");
            assertEquals("0 0", bits(c, vol), "a shred takes the bits with the passages, before any refresh");
        }
    }

    @Test
    void passagesDeletedWhileTheirVectorsAreStoredLeaveNone() throws Exception {
        try (Connection job = open(); Connection shred = open()) {
            String left = "SELECT count(*) FROM chunk_vectors v JOIN catalog_chunks k USING (chunk_id) WHERE k.card_id = '";
            // the shred is first: the job waits for it, and then finds no passage
            String vol = volume(job, "ShredFirst"), card = edition(job, vol, null, null);
            event(job, card, "PUBLISHED");
            PgVectors.Model m = PgVectors.model(job);
            List<PgVectors.Passage> todo = PgVectors.missing(job, UUID.fromString(card), m);
            shred.setAutoCommit(false);
            run(shred, "DELETE FROM catalog_chunks WHERE card_id = '" + card + "'");
            CompletableFuture<Integer> storing = CompletableFuture.supplyAsync(() -> {
                try {
                    return PgVectors.store(job, m, todo, Collections.nCopies(2, unit(0)));
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
            Thread.sleep(300);
            assertFalse(storing.isDone(), "it waits for the shred");
            shred.commit();
            assertEquals(0, storing.get());

            // the job is first: the shred waits for it, and then deletes what it stored
            String vol2 = volume(job, "JobFirst"), card2 = edition(job, vol2, null, null);
            event(job, card2, "PUBLISHED");
            job.setAutoCommit(false);
            assertEquals(2, store(job, card2));
            CompletableFuture<Void> shredding = CompletableFuture.runAsync(() -> {
                try {
                    run(shred, "DELETE FROM catalog_chunks WHERE card_id = '" + card2 + "'");
                    shred.commit();
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
            Thread.sleep(300);
            assertFalse(shredding.isDone(), "it waits for the job");
            job.commit();
            shredding.get();
            assertEquals("0", one(job, left + card2 + "'"));
            assertEquals("0", one(job, "SELECT count(*) FROM chunk_vectors v WHERE NOT EXISTS (SELECT 1 FROM catalog_chunks k WHERE k.chunk_id = v.chunk_id)"));
        }
    }

    @Test
    void theModelsPartialIndexAnswersANearestSearch() throws SQLException {
        try (Connection c = open()) {
            String vol = volume(c, "Near"), card = edition(c, vol, null, null);
            event(c, card, "PUBLISHED");
            store(c, card);
            PgVectors.finish(c, UUID.fromString(card), UUID.fromString(vol), PgVectors.model(c));
            run(c, "SET enable_seqscan = off");
            String near = "SELECT chunk_id FROM chunk_index WHERE model_id = 'multilingual-e5-small' ORDER BY embedding::halfvec(384) <#> '" + unit(1)
                    + "'::halfvec(384) LIMIT 1";
            StringBuilder plan = new StringBuilder();
            try (Statement st = c.createStatement(); var rs = st.executeQuery("EXPLAIN " + near)) {
                while (rs.next()) {
                    plan.append(rs.getString(1)).append('\n');
                }
            }
            // S15: the model's own index is on the vector cast to its size; the same cast in the query is what lets the planner use it
            // (PostgreSQL names a partition's index after the cast's column, embedding_idx; older names said expr_idx)
            assertTrue(plan.toString().matches("(?s).*Index Scan using chunk_index_p\\d+_(expr|embedding)_idx\\d* .*"), plan.toString());
            assertEquals("1", one(c, "SELECT ordinal FROM catalog_chunks WHERE chunk_id = (" + near + ")"));
        }
    }
}
