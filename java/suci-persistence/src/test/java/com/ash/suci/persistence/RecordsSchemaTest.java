// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.persistence.RecordsWorld.LIMITS;
import static com.ash.suci.persistence.RecordsWorld.PROCEDURE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Schema 0.29.0 (Sprint 17 foundation): the version, who holds each new permission, the role that reads no content, tables that hold no text,
 * the certificate's guard, the S17 tasks, the Hold Shelf's REVIEW reason, the seeded workflow, and what a shred takes from the new tables.
 */
class RecordsSchemaTest {

    static RecordsWorld w;

    @BeforeAll
    static void build() throws SQLException {
        w = new RecordsWorld();
    }

    @AfterAll
    static void drop() throws SQLException {
        if (w != null) {
            w.close();
        }
    }

    @Test
    void theSchemaIsVersion0300() throws SQLException {
        // S17's 0.29.0 tables, kept in S18's 0.30.0 (principal_passwords.demo)
        assertEquals("0.30.0", SchemaFile.VERSION);
        assertEquals(List.of("0.30.0"), w.strings("SELECT version FROM schema_info"));
    }

    /** The permission matrix of §0: every new permission and exactly the roles that hold it, system-admin with all of them. */
    @Test
    void eachNewPermissionIsHeldByExactlyItsRoles() throws SQLException {
        Map<String, List<String>> expected = new TreeMap<>(Map.of(
                "wall.cross.approve", List.of("compliance-officer", "system-admin"),
                "breakglass.request", List.of("admin", "auditor", "system-admin"),
                "breakglass.approve", List.of("compliance-officer", "system-admin"),
                "breakglass.review", List.of("compliance-officer", "system-admin"),
                "dsar.manage", List.of("privacy-officer", "system-admin"),
                "erasure.propose", List.of("privacy-officer", "system-admin"),
                "disposition.decide", List.of("compliance-officer", "system-admin"),
                "workflow.manage", List.of("admin", "system-admin")));
        Map<String, List<String>> found = new TreeMap<>();
        for (String p : expected.keySet()) {
            found.put(p, w.strings("SELECT role_id FROM role_permissions WHERE permission = '" + p + "' ORDER BY role_id"));
        }
        assertEquals(expected, found);
        assertEquals(List.of("AUDIT"), w.strings("SELECT area FROM permissions WHERE permission = 'breakglass.review'"));
        // R1's records permissions stay where they were
        assertEquals(List.of("admin", "system-admin"), w.strings("SELECT role_id FROM role_permissions WHERE permission = 'wall.manage' ORDER BY 1"));
        assertEquals(List.of("compliance-officer", "system-admin"), w.strings("SELECT role_id FROM role_permissions WHERE permission = 'hold.manage' ORDER BY 1"));
        assertEquals(List.of("key-custodian", "system-admin"), w.strings("SELECT role_id FROM role_permissions WHERE permission = 'keys.manage' ORDER BY 1"));
    }

    @Test
    void thePrivacyOfficerIsAPlatformRoleThatReadsNoContentAndAnAgentHoldsNoRecordsRight() throws SQLException {
        assertEquals(List.of("PLATFORM|true"), w.strings("SELECT level || '|' || built_in FROM roles WHERE role_id = 'privacy-officer'"));
        assertEquals(List.of("dsar.manage", "erasure.propose"), w.strings("SELECT permission FROM role_permissions WHERE role_id = 'privacy-officer' ORDER BY 1"));
        assertEquals(List.of(), w.strings("SELECT permission FROM role_permissions WHERE role_id = 'agent' AND permission IN ('wall.manage', "
                + "'wall.cross.approve', 'breakglass.request', 'breakglass.approve', 'breakglass.review', 'hold.manage', 'retention.manage', "
                + "'disposition.decide', 'keys.manage', 'dsar.manage', 'erasure.propose', 'workflow.manage')"),
                "an agent never approves, crosses, breaks the glass, holds or destroys");
        assertEquals(List.of(), w.strings("SELECT role_id || ' ' || permission FROM role_permissions WHERE permission LIKE 'content.%' "
                + "AND role_id IN ('privacy-officer', 'compliance-officer', 'auditor', 'key-custodian')"), "the records roles read no content");
    }

    /** No S17 table has a column that could hold a title, passage text or a content hash in the clear: sealed columns end in _enc. */
    @Test
    void theNewTablesHoldNoTextInTheClear() throws SQLException {
        String tables = "'walls','wall_states','wall_nodes','wall_insiders','wall_crossings','break_glass_grants','legal_matters','matter_scopes',"
                + "'matter_custodians','retention_schedules','retention_bindings','retention_events','destruction_certificates','disposition_items',"
                + "'dsar_cases','dsar_hits','erasure_requests','erasure_request_cards','workflow_definitions','workflow_bindings','workflow_runs',"
                + "'workflow_approvals'";
        assertEquals(22, Integer.parseInt(w.one("SELECT count(*) FROM information_schema.tables WHERE table_schema = 'suci' AND table_name IN (" + tables + ")")));
        assertEquals(List.of(), w.strings("SELECT table_name || '.' || column_name FROM information_schema.columns WHERE table_schema = 'suci' "
                + "AND table_name IN (" + tables + ") AND column_name ~ '(title|text|passage|content|snippet|excerpt|subject|reason|note|name)' "
                + "AND column_name !~ '_enc$' ORDER BY 1"));
    }

    @Test
    void aCertificateHoldsOnlyWhatACertificateMay() throws SQLException {
        String hex = "ab".repeat(32);
        for (String ok : List.of("{\"v\":1}", "{\"v\":1,\"basis\":\"SCHEDULE\",\"schedule\":{\"code\":\"RS-7Y\",\"version\":1,\"citation\":\"SEC 17a-4(b)(4)\"},"
                + "\"removed\":{\"chunks\":12,\"facts\":0},\"limits\":\"Backups keep what they hold.\",\"at\":\"2026-12-30T10:00:00Z\"}",
                "{\"v\":1,\"basis\":\"ERASURE\",\"erasure\":{\"requestId\":\"" + UUID.randomUUID() + "\",\"basis\":\"ORDER\"},\"keyId\":\"k-AbC_d-123\"}")) {
            assertEquals("t", w.one("SELECT certificate_body_ok('" + ok + "')"), ok);
        }
        for (String bad : List.of("[1]", "not json", "{\"title\":\"Limits\"}", "{\"v\":1,\"schedule\":{\"name\":\"Market Risk Limits\"}}",
                "{\"v\":1,\"limits\":\"" + hex + "\"}",
                "{\"v\":1,\"v\":1}", "{\"v\":1,\"schedule\":{\"code\":\"RS\",\"code\":\"RS2\"}}", "{\"v\":1,\"callNumber\":5}",
                "{\"v\":1,\"removed\":{\"chunks\":-1}}", "{\"v\":1,\"removed\":{\"chunks\":1.5}}", "{\"v\":1,\"removed\":{\"passages\":1}}",
                "{\"v\":1,\"extra\":1}", "{\"v\":2}", "{\"v\":1,\"basis\":\"OTHER\"}", "{\"v\":1,\"limits\":\"" + "x".repeat(301) + "\"}")) {
            assertEquals("f", w.one("SELECT certificate_body_ok('" + bad + "')"), bad);
        }
        UUID card = w.card(PROCEDURE, 1, null);
        assertEquals("42501", w.state(RecordsWorld.certificateSql(card)), "only after the Edition's key is destroyed");
        String shred = RecordsWorld.shreddedSql(card);
        assertEquals("23514", w.state(shred, "INSERT INTO destruction_certificates (card_id, body, body_sha256, signature, signing_key_id) VALUES ('" + card
                + "', '{\"v\":1,\"cardId\":\"" + card + "\"}', repeat('0', 64), '\\x00', 'sk-test')"), "the stored hash is the body's");
        assertEquals("23514", w.state(shred, "INSERT INTO destruction_certificates (card_id, body, body_sha256, signature, signing_key_id) SELECT '" + card
                + "', b, encode(sha256(convert_to(b, 'UTF8')), 'hex'), '\\x00', 'sk-test' FROM (SELECT '{\"v\":1,\"cardId\":\"" + UUID.randomUUID()
                + "\"}'::text AS b) x"), "and names its own card");
        assertEquals("23514", w.state(shred, "INSERT INTO destruction_certificates (card_id, body, body_sha256, signature, signing_key_id) SELECT '" + card
                + "', b, encode(sha256(convert_to(b, 'UTF8')), 'hex'), '\\x00', 'sk-test' FROM (SELECT '{\"v\":1,\"cardId\":\"" + card
                + "\",\"callNumber\":\"Market Risk Limits Policy\"}'::text AS b) x"), "a Call Number is the card's Call Number and nothing else");
        // nor a hash-like string: the body check leaves callNumber to this comparison (B1 of the records review)
        for (String other : List.of("\"callNumber\":\"cn=x " + "QUJD".repeat(11) + "\"", "\"edition\":2", "\"keyId\":\"another\"")) {
            assertEquals("23514", w.state(shred, "INSERT INTO destruction_certificates (card_id, body, body_sha256, signature, signing_key_id) SELECT '" + card
                    + "', b, encode(sha256(convert_to(b, 'UTF8')), 'hex'), '\\x00', 'sk-test' FROM (SELECT '{\"v\":1,\"cardId\":\"" + card + "\"," + other
                    + "}'::text AS b) x"), other);
        }
        w.inRollback(shred, RecordsWorld.certificateSql(card));
    }

    @Test
    void theRecordsTasksAreAboutASubjectAndNeverARipplesColumns() throws SQLException {
        UUID card = w.card(LIMITS, 1, null);
        String node = w.node(LIMITS);
        String subject = UUID.randomUUID().toString();
        w.inRollback("INSERT INTO tasks (kind, node_id, card_id, subject_id, by_permission) VALUES ('review.step', '" + node + "', '" + card + "', '" + subject
                        + "', 'content.curate')",
                "INSERT INTO tasks (kind, subject_id, assignee_principal) VALUES ('hold.notice', '" + subject + "', 'desk')",
                "INSERT INTO tasks (kind, subject_id, by_permission) VALUES ('breakglass.review', '" + subject + "', 'breakglass.review')",
                "INSERT INTO tasks (kind, node_id, card_id, subject_id, assignee_principal) VALUES ('dsar.review', '" + node + "', '" + card + "', '" + subject
                        + "', 'desk')");
        assertEquals("23514", w.state("INSERT INTO tasks (kind, node_id, card_id, by_permission) VALUES ('review.step', '" + node + "', '" + card
                + "', 'content.curate')"), "a records task names its subject");
        assertEquals("23514", w.state("INSERT INTO tasks (kind, node_id, subject_id, assignee_principal) VALUES ('hold.notice', '" + node + "', '" + subject
                + "', 'desk')"), "a hold notice names no document");
        assertEquals("23514", w.state("INSERT INTO tasks (kind, node_id, subject_id, by_permission) VALUES ('review.step', '" + node + "', '" + subject
                + "', 'content.curate')"), "a review step names its Edition");
        assertEquals("23505", w.state("INSERT INTO tasks (kind, subject_id, assignee_principal) VALUES ('hold.notice', '" + subject + "', 'desk')",
                "INSERT INTO tasks (kind, subject_id, assignee_principal) VALUES ('hold.notice', '" + subject + "', 'desk')"), "one open task per subject and assignee");
        assertEquals("23514", w.state("INSERT INTO tasks (kind, subject_id, assignee_principal) VALUES ('review', '" + subject + "', 'desk')"));
    }

    @Test
    void theHoldShelfHoldsForReviewAndTheBuiltInWorkflowIsSeeded() throws SQLException {
        UUID card = w.card(LIMITS, 2, null);
        w.inRollback("INSERT INTO hold_shelf (card_id, reason, report_sha256) VALUES ('" + card + "', 'REVIEW', repeat('b', 64))");
        assertEquals(List.of("1|2|suci"), w.strings("SELECT version || '|' || jsonb_array_length(steps) || '|' || created_by FROM workflow_definitions "
                + "WHERE code = 'review-approve'"));
        assertEquals(List.of("t"), w.strings("SELECT sha256 = encode(sha256(convert_to(steps::text, 'UTF8')), 'hex') FROM workflow_definitions WHERE code = 'review-approve'"));
        assertEquals("23514", w.state("INSERT INTO workflow_definitions (code, version, steps, sha256, created_by) SELECT 'bad', 1, s, "
                + "encode(sha256(convert_to(s::text, 'UTF8')), 'hex'), 'officer' FROM (SELECT '[{\"permission\":\"no.such\",\"people\":1}]'::jsonb AS s) x"),
                "a step names a permission of the schema");
    }

    @Test
    void aShredTakesTheDsarHitsAndTheNotesAndKeepsTheProof() throws SQLException {
        UUID card = w.card(PROCEDURE, 2, null);
        String schedule = w.schedule("RS-SHRED");
        String item = w.one("INSERT INTO disposition_items (card_id, schedule_id, schedule_version, due_on) VALUES ('" + card + "', '" + schedule
                + "', 1, current_date) RETURNING item_id");
        w.exec("UPDATE disposition_items SET decision = 'DESTROY', decided_by = 'decider', decided_at = now(), note_enc = '\\x01', key_enc = '\\x02' WHERE item_id = '"
                + item + "'");
        assertEquals("42501", w.state("UPDATE disposition_items SET note_enc = NULL, key_enc = NULL WHERE item_id = '" + item + "'"),
                "a note is emptied only by a shred");
        String subject = UUID.randomUUID().toString();
        w.exec("INSERT INTO tasks (kind, node_id, card_id, subject_id, by_permission) SELECT 'disposition.review', node_id, '" + card + "', '" + subject
                + "', 'disposition.decide' FROM library_nodes WHERE call_number = '" + PROCEDURE + "'");
        w.exec("INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + card + "', 'SHREDDED', 'custodian')");
        assertTrue(Integer.parseInt(w.one("SELECT records_forget(ARRAY['" + card + "']::uuid[])")) >= 2);
        assertEquals(List.of("t"), w.strings("SELECT note_enc IS NULL AND key_enc IS NULL FROM disposition_items WHERE item_id = '" + item + "'"),
                "the item stays as the proof, without its note");
        assertEquals(List.of("DISMISSED|SHREDDED"), w.strings("SELECT state || '|' || closed_why FROM tasks WHERE card_id = '" + card + "'"));
        assertEquals("0", w.one("SELECT records_forget(ARRAY['" + card + "']::uuid[])"), "a second shred finds nothing");
        assertFalse(w.strings("SELECT partition_key FROM work_queue WHERE kind = 'shred-vacuum' AND partition_key = 'disposition_items'").isEmpty(),
                "the emptied rows' old versions are vacuumed");
    }
}
