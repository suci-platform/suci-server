// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.ChunkIndexTest.edition;
import static com.ash.suci.persistence.ChunkIndexTest.event;
import static com.ash.suci.persistence.ChunkIndexTest.one;
import static com.ash.suci.persistence.ChunkIndexTest.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Schema 0.27.0 (Sprint 15 foundation): embedding models of either kind (a file, or a hosted model pinned by its identity and its canary), the
 * one model in use as a row, vectors with no size in the table but always their model's, bits as long as the model's vectors (Hamming distance
 * with no cast), one HNSW index per model on the vector cast to its size, a switch that serves the new model's vectors and bits, embedding
 * policies (none means local) and the daily usage counts. Each test works in a transaction it rolls back, so the seeded model stays in use.
 */
class HostedEmbeddingSchemaTest {

    static TestDatabase db;
    static final String E5 = "multilingual-e5-small";
    static final String IDENTITY_512 = "{\"kind\":\"hosted\",\"protocol\":\"openai-embeddings/1\",\"family\":\"azure-openai\","
            + "\"model\":\"text-embedding-3-small\",\"revision\":\"1\",\"dimensions\":512}";

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        try (Connection c = open()) {
            run(c, "INSERT INTO library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) VALUES ('o=Bank', 'o_Bank', ARRAY['o'], 'LIBRARY', 'Bank')");
            run(c, "INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
            run(c, "INSERT INTO principals (principal_id, kind, display_name) VALUES ('u1', 'USER', 'U1')");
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

    /** The statement's SQLSTATE inside {@code c}'s transaction, undone either way ("ok" when it ran). */
    static String state(Connection c, String sql) throws SQLException {
        Savepoint sp = c.setSavepoint();
        try (Statement st = c.createStatement()) {
            st.execute(sql);
            return "ok";
        } catch (SQLException e) {
            return e.getSQLState() + " " + e.getMessage();
        } finally {
            c.rollback(sp);
        }
    }

    static String code(Connection c, String sql) throws SQLException {
        return state(c, sql).split(" ", 2)[0];
    }

    /** A hosted model row of {@code dims} dimensions whose identity says {@code identityDims}, with a canary of {@code canary} vectors. */
    static String hosted(String id, char sha, int dims, int identityDims, int canary) {
        return "INSERT INTO embed_models (model_id, kind, sha256, identity, canary, dimensions, licence, added_by) VALUES ('" + id + "', 'hosted', repeat('"
                + sha + "', 64), jsonb_set('" + IDENTITY_512 + "'::jsonb, '{dimensions}', to_jsonb(" + identityDims + ")), (SELECT jsonb_agg(jsonb_build_object("
                + "'sentence', g, 'vector', '[]'::jsonb)) FROM generate_series(1, " + canary + ") g), " + dims + ", 'provider terms', 'u1')";
    }

    static String type(Connection c, String table, String column) throws SQLException {
        return one(c, "SELECT format_type(atttypid, atttypmod) FROM pg_attribute WHERE attrelid = 'suci." + table + "'::regclass AND attname = '" + column + "'");
    }

    /** A unit vector along {@code axis} in {@code dims} dimensions, as PostgreSQL reads it. */
    static String unit(int dims, int axis) {
        List<String> v = new ArrayList<>(dims);
        for (int i = 0; i < dims; i++) {
            v.add(i == axis ? "1" : "0");
        }
        return "[" + String.join(",", v) + "]";
    }

    /** A published Edition of two passages in a new document; its chunk ids. */
    static List<Long> passages(Connection c, String name) throws SQLException {
        String vol = ChunkVectorsTest.volume(c, name), card = edition(c, vol, null, null);
        event(c, card, "PUBLISHED");
        List<Long> out = new ArrayList<>();
        for (String id : one(c, "SELECT string_agg(chunk_id::text, ',' ORDER BY ordinal) FROM catalog_chunks WHERE card_id = '" + card + "'").split(",")) {
            out.add(Long.parseLong(id));
        }
        return out;
    }

    @Test
    void theVersionIsTheBuildsOwn() throws SQLException {
        assertEquals("0.27.0", SchemaFile.VERSION);
        try (Connection c = open()) {
            assertEquals(SchemaFile.VERSION, one(c, "SELECT version FROM schema_info"));
        }
    }

    @Test
    void theSeededModelIsAFileModelAndTheOneInUse() throws SQLException {
        try (Connection c = open()) {
            c.setAutoCommit(false);
            assertEquals("file 384 true true", one(c, "SELECT kind || ' ' || dimensions || ' ' || (identity IS NULL) || ' ' || (canary IS NULL) FROM embed_models "
                    + "WHERE model_id = '" + E5 + "'"));
            assertEquals(E5, one(c, "SELECT embed_model_used()"));
            assertEquals("1", one(c, "SELECT count(*) FROM embed_model_in_use"));
            assertEquals("23514", code(c, "INSERT INTO embed_model_in_use (singleton, model_id) VALUES (false, '" + E5 + "')"), "one row only");
            assertEquals("23505", code(c, "INSERT INTO embed_model_in_use (model_id) VALUES ('" + E5 + "')"), "one row only");
            assertEquals("23503", code(c, "UPDATE embed_model_in_use SET model_id = 'absent'"), "only a model that is there");
            c.rollback();
        }
    }

    @Test
    void whatAModelRowMayBe() throws SQLException {
        try (Connection c = open()) {
            c.setAutoCommit(false);
            String file = "INSERT INTO embed_models (model_id, sha256, dimensions, licence, added_by) VALUES ";
            assertEquals("ok", state(c, file + "('f-128', repeat('1', 64), 128, 'MIT', 'u1')"));
            assertEquals("ok", state(c, file + "('f-2000', repeat('1', 64), 2000, 'MIT', 'u1')"));
            assertEquals("23514", code(c, file + "('f-127', repeat('1', 64), 127, 'MIT', 'u1')"), "128 to 2000 dimensions");
            assertEquals("23514", code(c, file + "('f-2001', repeat('1', 64), 2001, 'MIT', 'u1')"), "128 to 2000 dimensions");
            assertEquals("23514", code(c, file + "('two words', repeat('1', 64), 384, 'MIT', 'u1')"), "an id is a name: it is written into statements");
            assertEquals("23514", code(c, file + "('x''y', repeat('1', 64), 384, 'MIT', 'u1')"));
            assertEquals("23505", code(c, file + "('e5-again', 'ca456c06b3a9505ddfd9131408916dd79290368331e7d76bb621f1cba6bc8665', 384, 'MIT', 'u1')"),
                    "one model, one row");
            assertEquals("ok", state(c, hosted("te3-small-512", 'd', 512, 512, 8)));
            assertEquals("23514", code(c, hosted("te3-mismatch", 'd', 512, 1024, 8)), "the identity says the model's size");
            assertEquals("23514", code(c, hosted("te3-canary7", 'd', 512, 512, 7)), "eight canary vectors");
            assertEquals("23514", code(c, "INSERT INTO embed_models (model_id, kind, sha256, dimensions, licence, added_by) VALUES ('h-no-id', 'hosted', "
                    + "repeat('e', 64), 512, 'x', 'u1')"), "a hosted model has an identity");
            assertEquals("23514", code(c, "INSERT INTO embed_models (model_id, kind, sha256, identity, dimensions, licence, added_by) VALUES ('h-no-canary', "
                    + "'hosted', repeat('e', 64), '" + IDENTITY_512 + "', 512, 'x', 'u1')"), "and a canary");
            assertEquals("23514", code(c, "INSERT INTO embed_models (model_id, kind, sha256, identity, dimensions, licence, added_by) VALUES ('f-id', 'file', "
                    + "repeat('e', 64), '" + IDENTITY_512 + "', 512, 'x', 'u1')"), "a file model is pinned by its file, not an identity");
            assertEquals("23514", code(c, "INSERT INTO embed_models (model_id, sha256, canary, dimensions, licence, added_by) VALUES ('f-canary', repeat('e', 64), "
                    + "'{\"not\":\"a list\"}', 512, 'x', 'u1')"));
            assertEquals("23514", code(c, "INSERT INTO embed_models (model_id, kind, sha256, dimensions, licence, added_by) VALUES ('k', 'remote', "
                    + "repeat('e', 64), 512, 'x', 'u1')"), "file or hosted");
            c.rollback();
        }
    }

    /** L1, L2: what a model row pins never changes, and the model in use is switched, never removed. */
    @Test
    void aModelIsNeverRepinnedAndTheModelInUseNeverRemoved() throws SQLException {
        try (Connection c = open()) {
            c.setAutoCommit(false);
            String where = " WHERE model_id = '" + E5 + "'";
            for (String set : List.of("dimensions = 512", "sha256 = repeat('f', 64)", "kind = 'hosted'", "model_id = 'renamed'",
                    "identity = '" + IDENTITY_512 + "'", "canary = '[]'")) {
                String refused = state(c, "UPDATE embed_models SET " + set + where);
                // a BEFORE row trigger runs before the table's checks, so each is refused by the pin, in its words
                assertTrue(refused.startsWith("42501 ") && refused.contains("never changed in what it pins"), set + ": " + refused);
            }
            assertEquals("ok", state(c, "UPDATE embed_models SET licence = 'MIT (see suci-ml)', model_card_id = NULL" + where), "its card and licence may change");
            assertEquals("42501", code(c, "DELETE FROM embed_model_in_use"));
            assertEquals("42501", code(c, "TRUNCATE embed_model_in_use"));
            assertEquals("ok", state(c, "UPDATE embed_model_in_use SET since = now()"), "changed, as a switch does");
            assertEquals(E5, one(c, "SELECT embed_model_used()"));
            c.rollback();
        }
    }

    @Test
    void eachModelHasItsOwnIndexOnTheVectorCastToItsSize() throws SQLException {
        try (Connection c = open()) {
            c.setAutoCommit(false);
            String seeded = one(c, "SELECT embed_model_index_name('" + E5 + "')");
            assertEquals("chunk_index_multilingual_e5_small_005d4258", seeded);
            String def = one(c, "SELECT indexdef FROM pg_indexes WHERE schemaname = 'suci' AND indexname = '" + seeded + "'");
            assertTrue(def.contains("USING hnsw") && def.contains("halfvec(384)") && def.contains("halfvec_ip_ops") && def.contains("model_id = '" + E5 + "'"), def);
            assertEquals("0", one(c, "SELECT count(*) FROM pg_indexes WHERE schemaname = 'suci' AND tablename = 'chunk_index' AND indexdef LIKE '%hnsw%' "
                    + "AND indexname <> '" + seeded + "'"), "one per model, and one model");

            run(c, hosted("te3-small-512", 'd', 512, 512, 8));
            String name = one(c, "SELECT embed_model_index('te3-small-512')");
            assertEquals(one(c, "SELECT embed_model_index_name('te3-small-512')"), name);
            assertEquals(name, one(c, "SELECT embed_model_index('te3-small-512')"), "asked again: the same index, not a second");
            def = one(c, "SELECT indexdef FROM pg_indexes WHERE schemaname = 'suci' AND indexname = '" + name + "'");
            assertTrue(def.contains("halfvec(512)") && def.contains("model_id = 'te3-small-512'"), def);
            assertEquals("P0002", code(c, "SELECT embed_model_index('absent')"));
            c.rollback();
        }
    }

    @Test
    void aVectorIsAlwaysItsModelsSize() throws SQLException {
        try (Connection c = open()) {
            assertEquals("halfvec", type(c, "chunk_vectors", "embedding"), "no size in the tables: the model says it");
            assertEquals("halfvec", type(c, "chunk_index", "embedding"));
            assertEquals("bit varying", type(c, "chunk_bits", "bits"));
            List<Long> p = passages(c, "Size");
            c.setAutoCommit(false);
            String insert = "INSERT INTO chunk_vectors (chunk_id, model_id, embedding) VALUES (";
            assertEquals("ok", state(c, insert + p.get(0) + ", '" + E5 + "', '" + unit(384, 0) + "')"));
            String refused = state(c, insert + p.get(0) + ", '" + E5 + "', '" + unit(128, 0) + "')");
            assertTrue(refused.startsWith("23514 ") && refused.contains("a vector of 128 dimensions is not one of the model " + E5 + ", which has 384"), refused);
            run(c, "INSERT INTO embed_models (model_id, sha256, dimensions, licence, added_by) VALUES ('f-128', repeat('1', 64), 128, 'MIT', 'u1')");
            assertEquals("ok", state(c, insert + p.get(1) + ", 'f-128', '" + unit(128, 1) + "')"), "beside the other model's, under its own");
            assertEquals("23514", code(c, insert + p.get(1) + ", 'f-128', '" + unit(384, 1) + "')"));
            run(c, insert + p.get(0) + ", '" + E5 + "', '" + unit(384, 0) + "')");
            assertEquals("23514", code(c, "UPDATE chunk_vectors SET embedding = '" + unit(128, 0) + "' WHERE chunk_id = " + p.get(0)), "nor changed to another size");
            assertEquals("23514", code(c, "UPDATE chunk_vectors SET model_id = 'f-128' WHERE chunk_id = " + p.get(0)), "nor moved to another model");
            assertEquals("23503", code(c, insert + p.get(1) + ", 'absent', '" + unit(128, 1) + "')"), "a model that is not there: the foreign key's refusal");
            c.rollback();
        }
    }

    @Test
    void theBitsAreAsLongAsTheVectorsAndHammingNeedsNoCast() throws SQLException {
        try (Connection c = open()) {
            String vol = ChunkVectorsTest.volume(c, "Bits"), card = edition(c, vol, null, null);
            event(c, card, "PUBLISHED");
            c.setAutoCommit(false);
            assertEquals(2, ChunkVectorsTest.store(c, card));
            PgVectors.finish(c, UUID.fromString(card), UUID.fromString(vol), PgVectors.model(c));
            assertEquals("2 384", one(c, "SELECT count(*) || ' ' || min(length(bits)) FROM chunk_bits WHERE volume_node_id = '" + vol + "'"));
            String nearest = "SELECT k.ordinal FROM chunk_bits b JOIN catalog_chunks k ON k.chunk_id = b.chunk_id WHERE b.volume_node_id = '" + vol
                    + "' AND b.model_id = '" + E5 + "' ORDER BY b.bits <~> binary_quantize('" + unit(384, 1) + "'::halfvec), b.chunk_id LIMIT 1";
            assertEquals("1", one(c, nearest), "varbit <~> bit with no cast, nearest first");
            c.rollback();
        }
    }

    @Test
    void aSwitchServesTheNewModelsVectorsAndBits() throws SQLException {
        try (Connection c = open()) {
            String vol = ChunkVectorsTest.volume(c, "Switch"), card = edition(c, vol, null, null);
            event(c, card, "PUBLISHED");
            c.setAutoCommit(false);
            ChunkVectorsTest.store(c, card);
            PgVectors.finish(c, UUID.fromString(card), UUID.fromString(vol), PgVectors.model(c));
            run(c, hosted("te3-small-512", 'd', 512, 512, 8));
            run(c, "SELECT embed_model_index('te3-small-512')");
            run(c, "INSERT INTO chunk_vectors (chunk_id, model_id, embedding) SELECT chunk_id, 'te3-small-512', ('" + unit(512, 0) + "')::halfvec "
                    + "FROM catalog_chunks WHERE card_id = '" + card + "'");
            assertEquals(E5 + " 384", one(c, "SELECT string_agg(DISTINCT model_id || ' ' || vector_dims(embedding), ',') FROM chunk_index "
                    + "WHERE volume_node_id = '" + vol + "'"), "written beside: readers still see the model in use");
            run(c, "UPDATE embed_model_in_use SET model_id = 'te3-small-512', since = now()");
            assertEquals("te3-small-512", one(c, "SELECT embed_model_used()"));
            assertEquals("te3-small-512", PgVectors.model(c).id());
            assertEquals("hosted", PgVectors.model(c).kind());
            run(c, "SELECT chunk_index_refresh('" + vol + "')");
            assertEquals("te3-small-512 512", one(c, "SELECT string_agg(DISTINCT model_id || ' ' || vector_dims(embedding), ',') FROM chunk_index "
                    + "WHERE volume_node_id = '" + vol + "'"), "the refresh serves the model now in use");
            assertEquals("te3-small-512 512", one(c, "SELECT string_agg(DISTINCT model_id || ' ' || length(bits), ',') FROM chunk_bits "
                    + "WHERE volume_node_id = '" + vol + "'"), "and its bits");
            assertEquals("2", one(c, "SELECT count(*) FROM chunk_vectors v JOIN catalog_chunks k USING (chunk_id) WHERE k.card_id = '" + card + "' AND v.model_id = '"
                    + E5 + "'"), "the old model's vectors stay, so going back sends nothing");
            c.rollback();
        }
    }

    @Test
    void embeddingPoliciesAndUsage() throws SQLException {
        try (Connection c = open()) {
            c.setAutoCommit(false);
            run(c, "INSERT INTO embed_policies (scope_path, set_by) VALUES ('o_Bank', 'u1')");
            assertEquals("local false", one(c, "SELECT max_residency || ' ' || locked FROM embed_policies WHERE scope_path = 'o_Bank'"), "local unless widened");
            assertEquals("23505", code(c, "INSERT INTO embed_policies (scope_path, max_residency, set_by) VALUES ('o_Bank', 'bank-cloud', 'u1')"),
                    "one current policy a node");
            assertEquals("23514", code(c, "INSERT INTO embed_policies (scope_path, max_residency, set_by) VALUES ('o_Bank.x', 'cloud', 'u1')"));
            assertEquals("ok", state(c, "INSERT INTO embed_policies (scope_path, max_residency, locked, set_by) VALUES ('o_Bank.y', 'bank-cloud', true, 'u1')"),
                    "a lock caps what lies below at its own residency");
            assertEquals("ok", state(c, "INSERT INTO embed_usage (day, model_id, kind, requests, texts, tokens, failures) VALUES (current_date, '" + E5
                    + "', 'PASSAGE', 1, 32, 4000, 0)"));
            assertEquals("23514", code(c, "INSERT INTO embed_usage (day, model_id, kind) VALUES (current_date, '" + E5 + "', 'OTHER')"));
            assertEquals("23514", code(c, "INSERT INTO embed_usage (day, model_id, kind, tokens) VALUES (current_date, '" + E5 + "', 'QUERY', -1)"));
            assertEquals("23503", code(c, "INSERT INTO embed_usage (day, model_id, kind) VALUES (current_date, 'absent', 'QUERY')"));
            c.rollback();
        }
    }

    @Test
    void aHostedEmbeddingCardHasNoFilesAndNamesTheIdentitysHash() throws SQLException {
        try (Connection c = open()) {
            c.setAutoCommit(false);
            assertEquals("ok", state(c, "INSERT INTO model_cards (model, version, kind, lock_entry, lock_entry_sha256, model_sha256, intended_use, "
                    + "out_of_scope_use, limits, training_data, risk_tier, owner, monitoring, human_oversight, card, card_sha256, created_by) VALUES ('te3-small-512', 1, "
                    + "'EMBED', '{\"role\":\"embed\",\"runtime\":{\"provider\":\"azure-openai\",\"model\":\"text-embedding-3-small\"}}', repeat('a', 64), "
                    + "repeat('d', 64), 'i', 'o', 'l', 't', 'LOW', 'u1', 'm', 'h', '{}', repeat('b', 64), 'u1')"));
            c.rollback();
        }
    }
}
