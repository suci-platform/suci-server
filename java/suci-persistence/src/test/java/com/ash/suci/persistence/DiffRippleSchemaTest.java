// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Schema 0.28.0 (Sprint 16 foundation): Semantic Diff and Impact Ripple. The diff tables hold references only (no column that could hold text,
 * a value or a label, and the references of each section's shape); a finished diff never changes; a Volume names at most one owner, a person or
 * a group; a ripple runs once per Edition, from an earlier Edition of its Volume, and a finished run never changes; tasks are about documents,
 * belong to people or groups, hold references only, are closed once with a sealed note, and are never deleted; a notice is seen once; a shred
 * takes the card's diffs and notices and empties its tasks, and nothing refers to a shredded Edition afterwards; the permissions
 * edition.compare, task.work and ripple.oversee.
 */
class DiffRippleSchemaTest {

    static TestDatabase db;
    static final String V1 = "ca4d0000-0000-4000-8000-000000000a01", V2 = "ca4d0000-0000-4000-8000-000000000a02",
            W1 = "ca4d0000-0000-4000-8000-000000000b01", X1 = "ca4d0000-0000-4000-8000-000000000c01",
            Y1 = "ca4d0000-0000-4000-8000-000000000d01", Y2 = "ca4d0000-0000-4000-8000-000000000d02", Z1 = "ca4d0000-0000-4000-8000-000000000e01";
    static final String SHELF = "5e1f0000-0000-4000-8000-000000000a16";
    static final String H1 = "1".repeat(64), H2 = "2".repeat(64), H3 = "3".repeat(64);
    static final String COUNTS = "{\"NUMBERS\":{\"ADDED\":0,\"REMOVED\":0,\"CHANGED\":1,\"MOVED\":0,\"EXTRACTOR\":0},"
            + "\"TRIPLES\":{\"ADDED\":0,\"REMOVED\":0,\"CHANGED\":0,\"MOVED\":0,\"EXTRACTOR\":0},\"TEXT\":{\"ADDED\":0,\"REMOVED\":0,\"CHANGED\":0,\"MOVED\":0,\"EXTRACTOR\":0}}";
    static String diffV, run, nodeV, nodeW, nodeX, nodeY, nodeZ, stack;

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        PgDirectory dir = new PgDirectory(db.ds);
        dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
        dir.add(CallNumber.parse("ou=Risk,o=Bank"), NodeType.WING, "Risk");
        dir.add(CallNumber.parse("ou=S,ou=Risk,o=Bank"), NodeType.STACK, "S");
        for (String v : List.of("V", "W", "X", "Y", "Z")) {
            dir.add(CallNumber.parse("cn=" + v + ",ou=S,ou=Risk,o=Bank"), NodeType.VOLUME, v);
        }
        nodeV = node("V");
        nodeW = node("W");
        nodeX = node("X");
        nodeY = node("Y");
        nodeZ = node("Z");
        stack = strings("SELECT node_id FROM library_nodes WHERE call_number = 'ou=S,ou=Risk,o=Bank'").getFirst();
        exec("INSERT INTO principals (principal_id, kind, display_name) VALUES ('u1', 'USER', 'U1'), ('u2', 'USER', 'U2'), ('team', 'GROUP', 'Team'), "
                + "('svc', 'SERVICE', 'Svc')");
        exec("INSERT INTO principals (principal_id, kind, display_name, sponsor) VALUES ('bot', 'AGENT', 'Bot', 'u1')");
        exec("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
        card(V1, "V", 1);
        card(V2, "V", 2);
        card(W1, "W", 1);
        card(X1, "X", 1);
        card(Y1, "Y", 1);
        card(Y2, "Y", 2);
        card(Z1, "Z", 1);
        exec("INSERT INTO shelves (shelf_id, kind, home_node_id, owner, created_by) SELECT '" + SHELF + "', 'SHELF', node_id, 'u1', 'u1' FROM library_nodes "
                + "WHERE call_number = 'ou=Risk,o=Bank'");
        diffV = doneDiff(V1, V2, "semantic-diff-1");
        run = doneRun(V2, V1, diffV);
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void theVersionIsTheBuildsOwn() throws SQLException {
        assertEquals("0.28.0", SchemaFile.VERSION);
        assertEquals(List.of(SchemaFile.VERSION), strings("SELECT version FROM schema_info"));
    }

    @Test
    void everyRoleThatReadsComparesWritersAndCuratorsWorkTasksAndComplianceOversees() throws SQLException {
        assertEquals(List.of("CONTENT|edition.compare", "AUDIT|ripple.oversee", "CONTENT|task.work"),
                strings("SELECT area || '|' || permission FROM permissions WHERE permission IN ('edition.compare', 'task.work', 'ripple.oversee') ORDER BY permission"));
        assertEquals(List.of("agent", "curator", "examiner", "reader", "system-admin", "writer"),
                strings("SELECT role_id FROM role_permissions WHERE permission = 'edition.compare' ORDER BY 1"), "every role that reads, the agent role too");
        assertEquals(List.of(), strings("SELECT role_id FROM role_permissions rp WHERE permission = 'edition.compare' AND NOT EXISTS (SELECT 1 FROM role_permissions r "
                + "WHERE r.role_id = rp.role_id AND r.permission = 'content.read')"), "and only roles that read");
        assertEquals(List.of("curator", "system-admin", "writer"), strings("SELECT role_id FROM role_permissions WHERE permission = 'task.work' ORDER BY 1"));
        assertEquals(List.of("compliance-officer", "system-admin"), strings("SELECT role_id FROM role_permissions WHERE permission = 'ripple.oversee' ORDER BY 1"),
                "no content role sees what a boundary withheld");
        assertEquals(List.of(), strings("SELECT permission FROM permissions WHERE permission LIKE 'volume.owner%'"),
                "naming an owner is a curator's act at the Volume, not a permission of its own");
    }

    /** Ruling 1: the diff tables have no column that could hold text, a value or a label; their few text columns are names or hashes. */
    @Test
    void theDiffTablesHaveNoColumnThatCouldHoldText() throws SQLException {
        assertEquals(List.of("edition_diff_items.a_quad|_int8", "edition_diff_items.a_sha256|text", "edition_diff_items.b_quad|_int8",
                "edition_diff_items.b_sha256|text", "edition_diff_items.cause|text", "edition_diff_items.kind|text", "edition_diff_items.section|text",
                "edition_diffs.algo|text", "edition_diffs.counts|jsonb", "edition_diffs.diff_sha256|text", "edition_diffs.readings_a|text",
                "edition_diffs.readings_b|text", "edition_diffs.state|text"),
                strings("SELECT table_name || '.' || column_name || '|' || udt_name FROM information_schema.columns WHERE table_schema = 'suci' "
                        + "AND table_name IN ('edition_diffs', 'edition_diff_items') AND udt_name NOT IN ('uuid', 'int2', 'int4', 'int8', 'bool', 'timestamptz') "
                        + "ORDER BY (table_name || '.' || column_name || '|' || udt_name) COLLATE \"C\""));
        assertEquals(List.of("answer_notices.state|text", "ripple_runs.state|text"),
                strings("SELECT table_name || '.' || column_name || '|' || udt_name FROM information_schema.columns WHERE table_schema = 'suci' "
                        + "AND table_name IN ('ripple_runs', 'answer_notices') AND udt_name NOT IN ('uuid', 'int2', 'int4', 'int8', 'bool', 'timestamptz') "
                        + "ORDER BY (table_name || '.' || column_name || '|' || udt_name) COLLATE \"C\""), "runs and notices: ids, counts and states");
        String item = "INSERT INTO edition_diff_items (diff_id, section, ordinal, kind, a_tier, a_ordinal, a_sha256, a_quad, b_tier, b_ordinal, b_sha256, b_quad) "
                + "VALUES ('" + diffV + "', ";
        for (String text : List.of("'VaR EUR 12m'", "'" + "a".repeat(64).toUpperCase() + "'", "'" + H1 + " '")) {
            assertEquals("23514", state(item + "'TEXT', 90, 'ADDED', NULL, NULL, NULL, NULL, NULL, 0, " + text + ", NULL)"), "a hash, never text: " + text);
        }
        String insert = "INSERT INTO edition_diffs (volume_node_id, card_a, card_b, algo, state, readings_a, readings_b, diff_sha256, counts, computed_at) "
                + "VALUES ('" + nodeV + "', '" + V1 + "', '" + V2 + "', 'counts-only', 'DONE', '" + H2 + "', '" + H2 + "', '" + H1 + "', ";
        for (String counts : List.of("'{\"NUMBERS\":{\"CHANGED\":\"VaR 12m\"}}'", "'{\"NUMBERS\":{\"VaR\":1}}'", "'{\"Limits\":{\"ADDED\":1}}'",
                "'{\"TEXT\":{\"ADDED\":-1}}'", "'{\"TEXT\":{\"ADDED\":1.5}}'", "'[1]'", "'{\"TEXT\":3}'")) {
            assertEquals("23514", state(insert + counts + ", now())"), "counts are numbers only: " + counts);
        }
        inRollback(insert + "'" + COUNTS + "', now())");
    }

    @Test
    void anItemsReferencesAreOfItsSectionsShape() throws SQLException {
        String d = "INSERT INTO edition_diff_items (diff_id, section, ordinal, kind, cause, under, a_tier, a_ordinal, a_sha256, a_quad, b_tier, b_ordinal, b_sha256, "
                + "b_quad) VALUES ('" + diffV + "', ";
        inRollback(d + "'NUMBERS', 10, 'CHANGED', 'CONTENT', NULL, 1, 0, NULL, NULL, 1, 0, NULL, NULL)");
        inRollback(d + "'NUMBERS', 11, 'CHANGED', 'EXTRACTOR', 0, 2, 0, NULL, NULL, 2, 1, NULL, NULL)");
        inRollback(d + "'TRIPLES', 10, 'REMOVED', 'CONTENT', NULL, NULL, NULL, NULL, ARRAY[1,2,3,4], NULL, NULL, NULL, NULL)");
        inRollback(d + "'TEXT', 10, 'MOVED', 'CONTENT', NULL, NULL, 0, '" + H1 + "', NULL, NULL, 4, '" + H1 + "', NULL)");
        for (String bad : List.of(
                "'NUMBERS', 12, 'CHANGED', 'CONTENT', NULL, 1, 0, '" + H1 + "', NULL, 1, 0, NULL, NULL)",            // a hash on a fact
                "'NUMBERS', 12, 'ADDED', 'CONTENT', NULL, 1, 0, NULL, NULL, 1, 0, NULL, NULL)",                       // an addition with side a
                "'NUMBERS', 12, 'REMOVED', 'CONTENT', NULL, NULL, NULL, NULL, NULL, 1, 0, NULL, NULL)",               // a removal with side b only
                "'NUMBERS', 12, 'CHANGED', 'CONTENT', NULL, 1, NULL, NULL, NULL, 1, 0, NULL, NULL)",                  // half a fact key
                "'NUMBERS', 12, 'MOVED', 'CONTENT', NULL, 1, 0, NULL, NULL, 1, 0, NULL, NULL)",                       // only passages move
                "'NUMBERS', 12, 'CHANGED', 'CONTENT', 12, 1, 0, NULL, NULL, 1, 0, NULL, NULL)",                       // under itself
                "'TRIPLES', 12, 'REMOVED', 'CONTENT', NULL, NULL, NULL, NULL, ARRAY[1,2,3], NULL, NULL, NULL, NULL)", // three ids
                "'TRIPLES', 12, 'REMOVED', 'CONTENT', NULL, NULL, NULL, NULL, ARRAY[1,2,NULL,4], NULL, NULL, NULL, NULL)",
                "'TRIPLES', 12, 'REMOVED', 'CONTENT', 0, NULL, NULL, NULL, ARRAY[1,2,3,4], NULL, NULL, NULL, NULL)",   // under: numbers only
                "'TEXT', 12, 'ADDED', 'CONTENT', NULL, NULL, NULL, NULL, NULL, NULL, 4, NULL, NULL)",                  // a passage without its hash
                "'TEXT', 12, 'MOVED', 'CONTENT', NULL, NULL, 0, '" + H1 + "', NULL, NULL, 4, '" + H2 + "', NULL)",    // a move changes no hash
                "'TEXT', 12, 'CHANGED', 'CONTENT', NULL, NULL, 0, '" + H1 + "', NULL, NULL, 0, '" + H1 + "', NULL)",  // a change does
                "'TEXT', 12, 'CHANGED', 'EXTRACTOR', NULL, NULL, 0, '" + H1 + "', NULL, NULL, 0, '" + H2 + "', NULL)")) {
            assertEquals("23514", state(d + bad), bad);
        }
        exec(d + "'NUMBERS', 0, 'CHANGED', 'CONTENT', NULL, 1, 0, NULL, NULL, 1, 0, NULL, NULL) ON CONFLICT DO NOTHING");
        assertTrue(message("UPDATE edition_diff_items SET b_ordinal = 3 WHERE diff_id = '" + diffV + "'").contains("append-only"), "items never change");
    }

    @Test
    void aDiffComparesTwoEditionsOfItsOwnVolumeAndAFinishedOneNeverChanges() throws SQLException {
        String insert = "INSERT INTO edition_diffs (volume_node_id, card_a, card_b, algo) VALUES ('" + nodeV + "', ";
        assertEquals("23514", state(insert + "'" + V1 + "', '" + X1 + "', 'pair-test')"), "another Volume's Edition");
        assertEquals("23514", state(insert + "'" + V1 + "', '" + V1 + "', 'pair-test')"), "one Edition twice");
        assertEquals("23505", state(insert + "'" + V1 + "', '" + V2 + "', 'semantic-diff-1')"), "one diff per pair and algorithm");
        assertEquals("23514", state(insert + "'" + V1 + "', '" + V2 + "', 'Semantic Diff')"), "an algorithm is a name");
        assertEquals("23514", state(insert + "'" + V2 + "', '" + V1 + "', 'later-first')"), "the earlier Edition first; the other way is its mirror");
        assertEquals("23514", state("INSERT INTO edition_diffs (volume_node_id, card_a, card_b, algo, state, computed_at) VALUES ('" + nodeV + "', '" + V1
                + "', '" + V2 + "', 'done-test', 'DONE', now())"), "DONE has its hash and counts");
        assertEquals("23514", state("INSERT INTO edition_diffs (volume_node_id, card_a, card_b, algo, coarse) VALUES ('" + nodeV + "', '" + V1 + "', '" + V2
                + "', 'coarse-test', true)"), "only a finished diff is coarse");
        String where = " WHERE diff_id = '" + diffV + "'";
        assertEquals("42501", state("UPDATE edition_diffs SET coarse = true" + where), "a finished diff never changes");
        assertEquals("42501", state("UPDATE edition_diffs SET card_b = '" + W1 + "'" + where));
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute(insert + "'" + V1 + "', '" + V2 + "', 'retry-test')");
            st.execute("UPDATE edition_diffs SET state = 'FAILED', computed_at = now() WHERE algo = 'retry-test'");
            st.execute("UPDATE edition_diffs SET state = 'PENDING', computed_at = NULL WHERE algo = 'retry-test'");     // tried again
            assertEquals("23514", state(c, "UPDATE edition_diffs SET state = 'DONE', computed_at = now(), diff_sha256 = '" + H2 + "', counts = '" + COUNTS
                    + "' WHERE algo = 'retry-test'"), "a finished diff says what each side's readings were");
            st.execute("UPDATE edition_diffs SET state = 'DONE', computed_at = now(), diff_sha256 = '" + H2 + "', counts = '" + COUNTS + "', readings_a = '" + H3
                    + "', readings_b = '" + H3 + "' WHERE algo = 'retry-test'");
            assertEquals("42501", state(c, "UPDATE edition_diffs SET diff_sha256 = '" + H3 + "' WHERE algo = 'retry-test'"));
            c.rollback();
        }
    }

    @Test
    void aVolumeNamesOneOwnerAPersonOrAGroup() throws SQLException {
        String insert = "INSERT INTO volume_owners (node_id, principal_id, group_id, set_by, change_id) VALUES (";
        assertEquals("23514", state(insert + "'" + stack + "', 'u1', NULL, 'u2', gen_random_uuid())"), "only a Volume");
        assertEquals("23514", state(insert + "'" + nodeW + "', 'bot', NULL, 'u2', gen_random_uuid())"), "never an agent");
        assertEquals("23514", state(insert + "'" + nodeW + "', 'team', NULL, 'u2', gen_random_uuid())"), "a group as a group");
        assertEquals("23514", state(insert + "'" + nodeW + "', 'u1', 'team', 'u2', gen_random_uuid())"), "one of the two");
        assertEquals("23514", state(insert + "'" + nodeW + "', NULL, NULL, 'u2', gen_random_uuid())"));
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute(insert + "'" + nodeW + "', NULL, 'team', 'u2', gen_random_uuid())");
            assertEquals("23505", state(c, insert + "'" + nodeW + "', 'u1', NULL, 'u2', gen_random_uuid())"), "one current owner");
            assertEquals("42501", state(c, "UPDATE volume_owners SET group_id = NULL, principal_id = 'u1' WHERE node_id = '" + nodeW + "'"), "closed, never rewritten");
            assertEquals("42501", state(c, "DELETE FROM volume_owners WHERE node_id = '" + nodeW + "'"));
            c.rollback();
        }
    }

    @Test
    void aRippleRunsOncePerEditionFromAnEarlierOneAndAFinishedRunNeverChanges() throws SQLException {
        String insert = "INSERT INTO ripple_runs (card_id, previous_card_id, log_position) VALUES (";
        assertEquals("23514", state(insert + "'" + V1 + "', '" + V2 + "', 1)"), "from an earlier Edition");
        assertEquals("23514", state(insert + "'" + Y2 + "', '" + V1 + "', 1)"), "of the same Volume");
        assertEquals("23505", state(insert + "'" + V2 + "', '" + V1 + "', 2)"), "one run per Edition");
        assertEquals("23514", state("INSERT INTO ripple_runs (card_id, previous_card_id, diff_id, log_position) VALUES ('" + Y2 + "', '" + Y1 + "', '" + diffV
                + "', 1)"), "its diff is its own pair's");
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            String other = strings(c, "INSERT INTO edition_diffs (volume_node_id, card_a, card_b, algo) VALUES ('" + nodeY + "', '" + Y1 + "', '" + Y2
                    + "', 'other-pair') RETURNING diff_id").getFirst();
            assertEquals("42501", state(c, "UPDATE ripple_runs SET diff_id = '" + other + "' WHERE run_id = '" + run + "'"), "a finished run's diff is never replaced");
            c.rollback();
        }
        assertEquals("23514", state("INSERT INTO ripple_runs (card_id, previous_card_id, log_position, state, started_at, withheld) VALUES ('" + Y2 + "', '" + Y1
                + "', 1, 'RUNNING', now(), 3)"), "only a finished run has counted what it withheld");
        String where = " WHERE run_id = '" + run + "'";
        assertEquals("42501", state("UPDATE ripple_runs SET withheld = withheld + 1" + where), "a finished run never changes");
        assertEquals("42501", state("UPDATE ripple_runs SET log_position = 9" + where));
        assertTrue(message("DELETE FROM ripple_runs" + where).contains("append-only"), "never deleted");
        inRollback("UPDATE ripple_runs SET diff_id = NULL" + where);                    // what a shred does
    }

    @Test
    void aTaskIsAboutADocumentForAPersonOrAGroupWithReferencesOnly() throws SQLException {
        String insert = "INSERT INTO tasks (kind, node_id, source_volume, shelf_id, assignee_principal, assignee_group, by_permission, source_run, source_card, "
                + "dependent_card, detail) VALUES (";
        String tail = ", '" + run + "', '" + V2 + "', '" + W1 + "', '" + detail(diffV) + "')";
        inRollback(insert + "'ripple.quote', '" + nodeW + "', '" + nodeV + "', NULL, 'u1', NULL, NULL" + tail);
        inRollback(insert + "'ripple.citation', '" + nodeW + "', '" + nodeV + "', NULL, NULL, 'team', NULL" + tail);
        inRollback(insert + "'ripple.quote', '" + nodeW + "', '" + nodeV + "', NULL, NULL, NULL, 'content.curate'" + tail);
        inRollback(insert + "'ripple.pin', '" + nodeV + "', '" + nodeV + "', '" + SHELF + "', NULL, NULL, NULL" + tail);
        assertEquals("23514", state(insert + "'ripple.pin', '" + nodeV + "', '" + nodeV + "', '" + SHELF + "', 'u1', NULL, NULL" + tail),
                "a pin task has no assignee: it is read through its Shelf's editors");
        assertEquals("23514", state(insert + "'ripple.quote', '" + nodeW + "', '" + nodeV + "', NULL, NULL, NULL, NULL" + tail), "another task has one");
        assertEquals("23514", state(insert + "'ripple.quote', '" + nodeW + "', '" + nodeV + "', NULL, 'u1', NULL, NULL, '" + run + "', '" + V1 + "', '" + W1
                + "', '" + detail(diffV) + "')"), "its source is its run's Edition");
        assertEquals("23514", state(insert + "'ripple.quote', '" + nodeW + "', '" + nodeV + "', NULL, 'u1', NULL, NULL, '" + run + "', '" + V2 + "', NULL, '"
                + detail(diffV) + "')"), "it names the dependent Edition");
        assertEquals("23514", state(insert + "'ripple.quote', '" + nodeW + "', '" + nodeV + "', NULL, 'bot', NULL, NULL" + tail), "an agent owns no task");
        assertEquals("23514", state(insert + "'ripple.quote', '" + nodeW + "', '" + nodeV + "', NULL, 'svc', NULL, NULL" + tail));
        assertEquals("23514", state(insert + "'ripple.quote', '" + stack + "', '" + nodeV + "', NULL, 'u1', NULL, NULL" + tail), "a task is about a document");
        assertEquals("23514", state(insert + "'ripple.quote', '" + nodeW + "', '" + nodeV + "', NULL, 'u1', 'team', NULL" + tail), "one assignee");
        assertEquals("23514", state(insert + "'ripple.pin', '" + nodeV + "', '" + nodeV + "', NULL, NULL, NULL, NULL" + tail), "a pin names its Shelf");
        assertEquals("23514", state(insert + "'review', '" + nodeW + "', '" + nodeV + "', NULL, 'u1', NULL, NULL" + tail), "S16 owns the ripple kinds only");
        assertEquals("23514", state(insert + "'ripple.quote', '" + nodeW + "', '" + nodeV + "', NULL, 'u1', NULL, NULL, '" + run + "', '" + V2 + "', '" + W1 + "', NULL)"),
                "a ripple task has its references");
        for (String text : List.of("{\"value\":\"EUR 12m\"}", "{\"label\":\"Value at Risk\"}", "{\"VaR limit\":1}", "{\"items\":[{\"text\":\"the limit is\"}]}",
                "{\"concept\":\"urn:concept:var\"}", "[1,2]", "{\"ordinal\":12.5}", "{\"ccy\":\"EUR\"}",
                "{\"rule\":\"BASEL_III\"}")) {
            assertEquals("23514", state(insert + "'ripple.quote', '" + nodeW + "', '" + nodeV + "', NULL, 'u1', NULL, NULL, '" + run + "', '" + V2 + "', '" + W1
                    + "', '" + text + "')"), "references only: " + text);
        }
    }

    @Test
    void oneOpenTaskPerDocumentSourceAndKindIsReplacedThenClosedOnceAndNeverDeleted() throws SQLException {
        String insert = "INSERT INTO tasks (kind, node_id, source_volume, assignee_principal, source_run, source_card, dependent_card, detail) VALUES ("
                + "'ripple.quote', '" + nodeW + "', '" + nodeV + "', 'u1', '" + run + "', '" + V2 + "', '" + W1 + "', '" + detail(diffV) + "') RETURNING task_id";
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            String id = strings(c, insert).getFirst();
            String where = " WHERE task_id = '" + id + "'";
            assertEquals("23505", state(c, insert), "one open task per document, source Volume and kind");
            st.execute("UPDATE tasks SET detail = '" + detail(diffV).replace("\"ordinal\":0,\"section\"", "\"ordinal\":1,\"section\"") + "', replaced_at = now()" + where);
            assertEquals("42501", state(c, "UPDATE tasks SET node_id = '" + nodeX + "'" + where), "what a task is about never changes");
            assertEquals("23514", state(c, "UPDATE tasks SET state = 'DONE', closed_at = now(), closed_why = 'PERSON', closed_by = 'u1'" + where),
                    "closing takes a sealed note");
            assertEquals("23514", state(c, "UPDATE tasks SET state = 'DONE', closed_at = now(), closed_why = 'PERSON', closed_by = 'u1', note_enc = '\\x01'" + where),
                    "sealed under its own key");
            st.execute("UPDATE tasks SET state = 'DONE', closed_at = now(), closed_why = 'PERSON', closed_by = 'u1', note_enc = '\\x01', key_enc = '\\x02'" + where);
            assertEquals("42501", state(c, "UPDATE tasks SET state = 'OPEN', closed_at = NULL, closed_why = NULL, closed_by = NULL, note_enc = NULL, key_enc = NULL"
                    + where), "closed once");
            assertEquals("42501", state(c, "UPDATE tasks SET note_enc = '\\x03'" + where), "its note never rewritten");
            assertEquals("42501", state(c, "UPDATE tasks SET detail = '{}'" + where));
            assertEquals("42501", state(c, "DELETE FROM tasks" + where), "never deleted");
            strings(c, insert);                                                     // a closed task leaves room for a new open one
            c.rollback();
        }
        assertTrue(message("TRUNCATE tasks").contains("append-only"));
    }

    @Test
    void aNoticeIsSeenOnce() throws SQLException {
        String answer = answer("notice-once");
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("INSERT INTO answer_notices (answer_id, run_id) VALUES ('" + answer + "', '" + run + "')");
            String where = " WHERE answer_id = '" + answer + "'";
            assertEquals("23514", state(c, "UPDATE answer_notices SET state = 'SEEN'" + where), "with when");
            st.execute("UPDATE answer_notices SET state = 'SEEN', seen_at = now()" + where);
            assertEquals("42501", state(c, "UPDATE answer_notices SET state = 'NEW', seen_at = NULL" + where), "once");
            assertEquals("42501", state(c, "UPDATE answer_notices SET seen_at = now() + interval '1 day'" + where));
            c.rollback();
        }
    }

    /** S16 §0: a shred of a card deletes every diff it is in with its items, empties the tasks it started, and deletes its ripples' notices. */
    @Test
    void aShredTakesTheCardsDiffsAndNoticesAndEmptiesItsTasks() throws SQLException {
        String diffY = doneDiff(Y1, Y2, "semantic-diff-1");
        exec("INSERT INTO edition_diff_items (diff_id, section, ordinal, kind, a_ordinal, a_sha256) VALUES ('" + diffY + "', 'TEXT', 0, 'REMOVED', 0, '" + H3 + "')");
        String runY = doneRun(Y2, Y1, diffY);
        String cols = "INSERT INTO tasks (kind, node_id, source_volume, assignee_principal, source_run, source_card, dependent_card, detail) VALUES (";
        String open = strings(cols + "'ripple.quote', '" + nodeZ + "', '" + nodeY + "', 'u1', '" + runY + "', '" + Y2 + "', '" + Z1 + "', '" + detail(diffY)
                + "') RETURNING task_id").getFirst();
        String closed = strings("INSERT INTO tasks (kind, node_id, source_volume, assignee_group, source_run, source_card, dependent_card, detail, state, closed_at, "
                + "closed_why, closed_by, note_enc, key_enc) VALUES ('ripple.citation', '" + nodeZ + "', '" + nodeY + "', 'team', '" + runY + "', '" + Y2 + "', '" + Z1
                + "', '" + detail(diffY) + "', 'DONE', now(), 'PERSON', 'u2', '\\x01', '\\x02') RETURNING task_id").getFirst();
        String dependent = strings(cols + "'ripple.quote', '" + nodeY + "', '" + nodeV + "', 'u1', '" + run + "', '" + V2 + "', '" + Y2 + "', '" + detail(diffV)
                + "') RETURNING task_id").getFirst();
        String other = strings(cols + "'ripple.citation', '" + nodeW + "', '" + nodeV + "', 'u1', '" + run + "', '" + V2 + "', '" + W1 + "', '" + detail(diffV)
                + "') RETURNING task_id").getFirst();
        String answer = answer("shred-notice"), kept = answer("kept-notice");
        exec("INSERT INTO answer_notices (answer_id, run_id) VALUES ('" + answer + "', '" + runY + "'), ('" + kept + "', '" + run + "')");
        String vacuums = "SELECT count(*) FROM work_queue WHERE kind = 'shred-vacuum' AND state = 'READY' AND payload->>'table' = ";
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            PgEditionKeys.eraseDerived(c, List.of(UUID.fromString(Y2)));
            c.commit();
        }
        assertEquals(List.of("0"), strings("SELECT count(*) FROM edition_diffs WHERE card_a = '" + Y2 + "' OR card_b = '" + Y2 + "'"), "its diffs are gone");
        assertEquals(List.of("0"), strings("SELECT count(*) FROM edition_diff_items WHERE diff_id = '" + diffY + "'"), "with their items");
        assertEquals(List.of("t|DONE"), strings("SELECT (diff_id IS NULL)::text::char || '|' || state FROM ripple_runs WHERE run_id = '" + runY + "'"),
                "the run keeps its ids and loses its diff");
        assertEquals(List.of("DISMISSED|SHREDDED|t|t"), strings("SELECT state || '|' || closed_why || '|' || (detail IS NULL)::text::char || '|' "
                + "|| (shredded_at IS NOT NULL)::text::char FROM tasks WHERE task_id = '" + open + "'"), "an open task is dismissed and emptied");
        assertEquals(List.of("DONE|PERSON|t|t|t"), strings("SELECT state || '|' || closed_why || '|' || (detail IS NULL)::text::char || '|' "
                + "|| (note_enc IS NULL AND key_enc IS NULL)::text::char || '|' || (shredded_at IS NOT NULL)::text::char FROM tasks WHERE task_id = '" + closed + "'"),
                "a closed task keeps how it closed and loses its references and note");
        assertEquals(List.of("DISMISSED|SHREDDED|t"), strings("SELECT state || '|' || closed_why || '|' || (detail IS NULL)::text::char FROM tasks WHERE task_id = '"
                + dependent + "'"), "a task whose references are in the shredded Edition, as the dependent, is emptied too (Fable B2)");
        assertEquals(List.of("0"), strings("SELECT count(*) FROM answer_notices WHERE run_id = '" + runY + "'"), "its notices are gone");
        assertEquals(List.of("1"), strings("SELECT count(*) FROM answer_notices WHERE answer_id = '" + kept + "'"), "another Edition's notice stays");
        assertEquals(List.of("OPEN|f"), strings("SELECT state || '|' || (detail IS NULL)::text::char FROM tasks WHERE task_id = '" + other + "'"),
                "another Edition's task stays");
        assertEquals(List.of("1"), strings("SELECT count(*) FROM edition_diffs WHERE diff_id = '" + diffV + "'"), "and its diff");
        for (String table : List.of("tasks", "answer_notices", "edition_diffs", "edition_diff_items")) {
            assertEquals(List.of("1"), strings(vacuums + "'" + table + "'"), "a vacuum asked for " + table);
        }
        assertTrue(PgShredVacuum.run(db.ds) >= 1, "and the shred vacuum answers it");
        assertEquals(List.of("0"), strings(vacuums + "'tasks'"));
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            PgEditionKeys.eraseDerived(c, List.of(UUID.fromString(Y2)));
            c.commit();
        }
        assertEquals(List.of("0"), strings(vacuums + "'tasks'"), "a second erase changes nothing");
    }

    /** S16 review L1: a job that read an Edition before its shred cannot write its diff, a task's references or a notice after it. */
    @Test
    void nothingIsWrittenAboutAShreddedEdition() throws SQLException {
        String answer = answer("after-shred");
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + X1 + "', 'SHREDDED', 'custodian'), ('" + V1 + "', 'SHREDDED', 'custodian')");
            assertEquals("42501", state(c, "INSERT INTO edition_diffs (volume_node_id, card_a, card_b, algo) VALUES ('" + nodeV + "', '" + V1 + "', '" + V2
                    + "', 'after-shred')"), "no new diff of a shredded Edition");
            String task = "INSERT INTO tasks (kind, node_id, source_volume, assignee_principal, source_run, source_card, dependent_card, detail) VALUES ('ripple.quote', '";
            assertEquals("42501", state(c, task + nodeX + "', '" + nodeV + "', 'u1', '" + run + "', '" + V2 + "', '" + X1 + "', '" + detail(diffV) + "')"),
                    "no task referring to a shredded dependent");
            assertEquals("42501", state(c, task + nodeW + "', '" + nodeV + "', 'u1', '" + run + "', '" + V2 + "', '" + W1 + "', '" + detail(diffV) + "')"),
                    "nor to a run from a shredded Edition");
            assertEquals("42501", state(c, "INSERT INTO answer_notices (answer_id, run_id) VALUES ('" + answer + "', '" + run + "')"),
                    "no notice of a run from a shredded Edition");
            c.rollback();
        }
        exec("INSERT INTO answer_notices (answer_id, run_id) VALUES ('" + answer + "', '" + run + "')");      // the shred rolled back: allowed
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("DELETE FROM answer_notices WHERE answer_id = '" + answer + "'");
        }
    }

    private static String detail(String diff) {
        return "{\"diff\":\"" + diff + "\",\"facts\":[{\"card\":\"" + W1 + "\",\"ordinal\":0,\"tier\":2}],\"items\":[{\"ordinal\":0,\"section\":\"NUMBERS\"}],"
                + "\"quads\":[[1,2,3,4]]}";
    }

    private static String doneDiff(String a, String b, String algo) throws SQLException {
        return strings("INSERT INTO edition_diffs (volume_node_id, card_a, card_b, algo, state, readings_a, readings_b, diff_sha256, counts, computed_at) SELECT "
                + "volume_node_id, '" + a + "', '" + b + "', '" + algo + "', 'DONE', diff_readings('" + a + "'), diff_readings('" + b + "'), '" + H1 + "', '" + COUNTS
                + "', now() FROM catalog_cards WHERE card_id = '" + a + "' RETURNING diff_id")
                .getFirst();
    }

    private static String doneRun(String card, String previous, String diff) throws SQLException {
        return strings("INSERT INTO ripple_runs (card_id, previous_card_id, diff_id, log_position, state, started_at, finished_at) VALUES ('" + card + "', '"
                + previous + "', '" + diff + "', 1, 'DONE', now(), now()) RETURNING run_id").getFirst();
    }

    private static String answer(String askKey) throws SQLException {
        return strings("INSERT INTO librarian_answers (answer_id, ask_key, principal, shelf_id, shelf_version, valid_at, known_at, question_mac, question_key_id, "
                + "search_request, result) VALUES (gen_random_uuid(), '" + askKey + "', 'u1', '" + SHELF + "', 1, now(), now(), '" + H2
                + "', 'ring-1/librarian-question/1', '{}', 'NO_SUPPORT') RETURNING answer_id").getFirst();
    }

    private static String node(String volume) throws SQLException {
        return strings("SELECT node_id FROM library_nodes WHERE call_number = 'cn=" + volume + ",ou=S,ou=Risk,o=Bank'").getFirst();
    }

    private static void card(String id, String volume, int version) throws SQLException {
        String call = "cn=" + volume + ",ou=S,ou=Risk,o=Bank";
        exec("INSERT INTO catalog_cards (card_id, volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, protection, "
                + "lake_format, lake_snapshot_ref, edition_graph_uri) SELECT '" + id + "', node_id, " + version + ", 'v=" + version + "," + call + "', repeat('a', 64), "
                + "'\\x00', 'sk-test', '{}', 'NONE', 'delta', 's', 'urn:dn:" + id + "' FROM library_nodes WHERE call_number = '" + call + "'");
    }

    /** Runs {@code sql} in a transaction that is rolled back: it must succeed. */
    private static void inRollback(String sql) throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute(sql);
            c.rollback();
        }
    }

    private static String state(String sql) throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                return state(c, sql);
            } finally {
                c.rollback();
            }
        }
    }

    /** The SQLSTATE {@code sql} fails with, inside the caller's transaction (kept usable by a savepoint). */
    private static String state(Connection c, String sql) throws SQLException {
        java.sql.Savepoint sp = c.setSavepoint();
        try (Statement st = c.createStatement()) {
            SQLException e = assertThrows(SQLException.class, () -> st.execute(sql), sql);
            return e.getSQLState();
        } finally {
            c.rollback(sp);
        }
    }

    private static String message(String sql) throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            try {
                return assertThrows(SQLException.class, () -> st.execute(sql), sql).getMessage();
            } finally {
                c.rollback();
            }
        }
    }

    private static void exec(String sql) throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static List<String> strings(String sql) throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            return strings(c, sql);
        }
    }

    private static List<String> strings(Connection c, String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }
}
