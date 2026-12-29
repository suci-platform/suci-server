// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Schema 0.24.0 (Sprint 12 foundation): the kinds of {@code publication_log} that are not an Edition's, each written by the changing
 * transaction; retention through {@code publication_log_prune} only, as a prefix; model cards that only move forward and never change; exam runs
 * that finish once; the {@code model-validator} role, which reads no content.
 */
class FeedSchemaTest {

    static TestDatabase db;

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        exec("INSERT INTO library_nodes (call_number, ltree_path, rdn_types, node_type, display_name) VALUES ('o=Bank', 'o_Bank', ARRAY['o'], 'LIBRARY', 'Bank')");
        exec("INSERT INTO principals (principal_id, kind, display_name) VALUES ('u1', 'USER', 'U1'), ('u2', 'USER', 'U2')");
        exec("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void theVersionIsTheBuildsOwn() throws SQLException {
        assertEquals(List.of(SchemaFile.VERSION), strings("SELECT version FROM schema_info"));
        assertEquals("0.24.0", SchemaFile.VERSION);
    }

    @Test
    void aModelValidatorApprovesAndExaminesButReadsNothing() throws SQLException {
        assertEquals(List.of("exam.run", "model.approve"), strings("SELECT permission FROM role_permissions WHERE role_id = 'model-validator' ORDER BY 1"));
        assertEquals(List.of("PLATFORM"), strings("SELECT level FROM roles WHERE role_id = 'model-validator'"));
        assertTrue(strings("SELECT permission FROM role_permissions WHERE role_id = 'compliance-officer'").contains("exam.run"));
        assertTrue(strings("SELECT permission FROM role_permissions WHERE role_id = 'admin'").contains("feed.manage"));
        assertEquals(List.of("exam.run", "feed.manage", "model.approve"), strings("SELECT permission FROM role_permissions WHERE role_id = 'system-admin' "
                + "AND permission IN ('model.approve', 'exam.run', 'feed.manage') ORDER BY 1"), "system-admin holds every permission");
    }

    @Test
    void governanceChangesAreLoggedByTheChangingTransaction() throws SQLException {
        long head = head();
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("INSERT INTO library_acl_history (node_id, principal_id, permission, effect, valid_from, granted_by) "
                    + "SELECT node_id, 'u1', 'READ', 'ALLOW', now(), 'u2' FROM library_nodes WHERE call_number = 'o=Bank'");
            st.execute("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) VALUES ('u1', 'reader', 'o_Bank', now(), 'u2'), "
                    + "('u1', 'curator', 'o_Bank', now(), 'u2'), ('u2', 'auditor', '', now(), 'u1')");
            st.execute("INSERT INTO ontology_editions (version_iri, ontology_iri, version, title, linkml, owl, shacl, linkml_sha256, owl_sha256, shacl_sha256, "
                    + "bundle_sha256, signature, signing_key_id, signed_manifest, published_by) VALUES ('http://ex.org/o/1', 'http://ex.org/o', '1', 'O', '', '', '', "
                    + "repeat('a', 64), repeat('a', 64), repeat('a', 64), repeat('a', 64), '\\x00', 'sk-test', '{}', 'u1')");
            assertEquals(head + 4, head(c), "inside the transaction");
            c.rollback();
        }
        assertEquals(head, head(), "and gone with it");
        exec("INSERT INTO library_acl_history (node_id, principal_id, permission, effect, valid_from, granted_by) "
                + "SELECT node_id, 'u1', 'READ', 'ALLOW', now(), 'u2' FROM library_nodes WHERE call_number = 'o=Bank'");
        exec("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) VALUES ('u1', 'reader', 'o_Bank', now(), 'u2'), "
                + "('u1', 'curator', 'o_Bank', now(), 'u2'), ('u2', 'auditor', '', now(), 'u1')");
        assertEquals(List.of("ACL_CHANGED node", "ROLE_CHANGED node", "ROLE_CHANGED installation"),
                strings("SELECT kind || CASE WHEN node_id IS NULL THEN ' installation' ELSE ' node' END FROM publication_log WHERE position > " + head
                        + " ORDER BY position"), "one row per node a statement touches; a role over the installation names no node");
        assertThrows(SQLException.class, () -> exec("INSERT INTO publication_log (kind) VALUES ('PUBLISHED')"), "an Edition kind names its document");
        assertThrows(SQLException.class, () -> exec("INSERT INTO publication_log (kind) VALUES ('MODEL_CARD_APPROVED')"), "and a card kind its subject");
        assertThrows(SQLException.class, () -> exec("INSERT INTO publication_log (kind, subject) VALUES ('ACL_CHANGED', 'x')"));
    }

    @Test
    void aModelCardOnlyMovesForwardAndItsApprovalIsLoggedOnce() throws SQLException {
        exec("INSERT INTO model_cards (model, version, kind, lock_entry, lock_entry_sha256, model_sha256, intended_use, out_of_scope_use, limits, "
                + "training_data, risk_tier, owner, monitoring, human_oversight, card, card_sha256, created_by) VALUES ('e5', 1, 'EMBED', '{}', repeat('a', 64), "
                + "repeat('c', 64), 'i', 'o', 'l', 't', 'LOW', 'u1', 'm', 'h', '{}', repeat('b', 64), 'u1')");
        exec("INSERT INTO admin_changes (change_id, kind, payload, proposed_by, reason) VALUES ('00000000-0000-0000-0000-0000000000c1', "
                + "'model.card.approve', '{}', 'u1', 'r')");
        assertThrows(SQLException.class, () -> exec("UPDATE model_cards SET state = 'APPROVED'"), "a draft is proposed first");
        exec("UPDATE model_cards SET state = 'PROPOSED', proposed_by = 'u1', proposed_at = now()");
        assertThrows(SQLException.class, () -> exec("UPDATE model_cards SET state = 'APPROVED', approved_by = 'u1', approved_at = now(), "
                + "approve_change_id = '00000000-0000-0000-0000-0000000000c1'"), "never by who proposed it");
        long head = head();
        exec("UPDATE model_cards SET state = 'APPROVED', approved_by = 'u2', approved_at = now(), approve_change_id = '00000000-0000-0000-0000-0000000000c1'");
        assertEquals(List.of("MODEL_CARD_APPROVED"), strings("SELECT kind FROM publication_log WHERE position > " + head));
        assertEquals(List.of("e5"), strings("SELECT model FROM model_cards WHERE state = 'APPROVED' AND model_sha256 = repeat('c', 64)"));
        assertThrows(SQLException.class, () -> exec("UPDATE model_cards SET limits = 'none'"), "a card's content never changes");
        assertThrows(SQLException.class, () -> exec("UPDATE model_cards SET approved_by = 'u1'"), "nor who approved it");
        assertThrows(SQLException.class, () -> exec("UPDATE model_cards SET state = 'PROPOSED'"), "nor does it go back");
        assertThrows(SQLException.class, () -> exec("DELETE FROM model_cards"));
        assertThrows(SQLException.class, () -> exec("TRUNCATE model_cards CASCADE"));
        exec("UPDATE model_cards SET state = 'RETIRED', retired_by = 'u2', retired_at = now()");
        assertEquals(List.of("MODEL_CARD_APPROVED"), strings("SELECT kind FROM publication_log WHERE position > " + head), "retiring is not approving");
    }

    @Test
    void anExamRunFinishesOnceAndIsLoggedThen() throws SQLException {
        long head = head();
        exec("INSERT INTO exam_runs (run_id, exam_id, exam_version, exam_kind, exam_sha256, corpus_sha256, started_by) VALUES "
                + "('00000000-0000-0000-0000-0000000000e1', 'leak', '1', 'LEAKAGE', repeat('a', 64), repeat('b', 64), 'u1')");
        exec("UPDATE exam_runs SET state = 'RUNNING', started_at = now()");
        assertEquals(List.of(), strings("SELECT kind FROM publication_log WHERE position > " + head), "not finished yet");
        assertThrows(SQLException.class, () -> exec("UPDATE exam_runs SET state = 'PASSED', finished_at = now()"), "a pass carries its signed report");
        assertThrows(SQLException.class, () -> exec("UPDATE exam_runs SET exam_version = '2'"), "what a run tests never changes");
        exec("UPDATE exam_runs SET state = 'PASSED', finished_at = now(), report = '{}', report_sha256 = repeat('c', 64), signature = '\\x00', "
                + "signing_key_id = 'sk-test'");
        assertEquals(List.of("EXAM_COMPLETED 00000000-0000-0000-0000-0000000000e1"),
                strings("SELECT kind || ' ' || subject FROM publication_log WHERE position > " + head));
        assertThrows(SQLException.class, () -> exec("UPDATE exam_runs SET state = 'FAILED'"), "a finished run never changes");
        assertThrows(SQLException.class, () -> exec("DELETE FROM exam_runs"));
    }

    @Test
    void theLogIsPrunedOnlyThroughItsFunctionAndOnlyAsAPrefix() throws SQLException {
        // a database of its own: the prefix must be this test's rows alone
        try (TestDatabase own = TestDatabase.create(); Connection c = own.ds.getConnection(); Statement st = c.createStatement()) {
            // three old rows with a new one between them: only the prefix before the new one goes
            st.execute("INSERT INTO publication_log (kind, subject, at) VALUES ('ONTOLOGY_PUBLISHED', 'a', now() - interval '40 days'), "
                    + "('ONTOLOGY_PUBLISHED', 'b', now() - interval '40 days'), ('ONTOLOGY_PUBLISHED', 'c', now()), "
                    + "('ONTOLOGY_PUBLISHED', 'd', now() - interval '40 days')");
            assertThrows(SQLException.class, () -> st.execute("DELETE FROM publication_log WHERE subject = 'a'"), "never by hand");
            assertThrows(SQLException.class, () -> st.execute("SELECT publication_log_prune(interval '1 hour', 100)"), "at least a day is kept");
            assertThrows(SQLException.class, () -> st.execute("SET suci.log_prune = 'x'; DELETE FROM publication_log WHERE subject = 'a'"));
            try (ResultSet rs = st.executeQuery("SELECT publication_log_prune(interval '35 days', 1000)")) {
                rs.next();
                assertEquals(2, rs.getInt(1));
            }
            List<String> left = new ArrayList<>();
            try (ResultSet rs = st.executeQuery("SELECT subject FROM publication_log ORDER BY position")) {
                while (rs.next()) {
                    left.add(rs.getString(1));
                }
            }
            assertEquals(List.of("c", "d"), left, "d is old but after c: pruning it would open a gap");
            assertThrows(SQLException.class, () -> st.execute("UPDATE publication_log SET subject = 'x' WHERE subject = 'c'"));
        }
    }

    @Test
    void theModelsEpochFollowsTheCards() throws SQLException {
        assertEquals(List.of("models"), strings("SELECT cache_name FROM cache_epochs WHERE cache_name = 'models'"));
        assertEquals(java.util.Set.of("models"), Epochs.bumpedBy("model_cards"));
    }

    private static long head() throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            return head(c);
        }
    }

    private static long head(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT COALESCE(max(position), 0) FROM publication_log")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void exec(String sql) throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static List<String> strings(String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }
}
