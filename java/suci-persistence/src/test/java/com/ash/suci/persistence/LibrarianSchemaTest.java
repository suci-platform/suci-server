// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
 * Schema 0.26.0 (Sprint 14 foundation): the Librarian's answers, which are append-only except that their sealed text is forgotten, once, with
 * why; the passages they were given; the permission librarian.ask (readers, writers, curators; never the agent role); a Librarian call that
 * keeps hashes only; the purpose of language-model policies and budgets (ANSWER local only); model cards' usages; the shred rule (a shred
 * forgets the sealed text of every answer given a passage of the card, and keeps every hash); retention, never under six months; room visits.
 */
class LibrarianSchemaTest {

    static TestDatabase db;
    static final String SHELF = "5e1f0000-0000-4000-8000-0000000000a1";
    static final String CARD = "ca4d0000-0000-4000-8000-0000000000a1", OTHER = "ca4d0000-0000-4000-8000-0000000000a2",
            THIRD = "ca4d0000-0000-4000-8000-0000000000a3";
    static final String CALL = "ca110000-0000-4000-8000-0000000000a1";
    static final byte[] MASTER = com.ash.suci.core.keys.Envelope.newKey();
    static final String H1 = "1".repeat(64), H2 = "2".repeat(64), H3 = "3".repeat(64), H4 = "4".repeat(64);

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        PgDirectory dir = new PgDirectory(db.ds);
        dir.add(CallNumber.parse("o=Bank"), NodeType.LIBRARY, "Bank");
        dir.add(CallNumber.parse("ou=Risk,o=Bank"), NodeType.WING, "Risk");
        dir.add(CallNumber.parse("ou=S,ou=Risk,o=Bank"), NodeType.STACK, "S");
        dir.add(CallNumber.parse("cn=V,ou=S,ou=Risk,o=Bank"), NodeType.VOLUME, "V");
        dir.add(CallNumber.parse("cn=W,ou=S,ou=Risk,o=Bank"), NodeType.VOLUME, "W");
        dir.add(CallNumber.parse("cn=X,ou=S,ou=Risk,o=Bank"), NodeType.VOLUME, "X");
        exec("INSERT INTO principals (principal_id, kind, display_name) VALUES ('u1', 'USER', 'U1'), ('u2', 'USER', 'U2'), ('svc', 'SERVICE', 'Svc'), "
                + "('team', 'GROUP', 'Team')");
        exec("INSERT INTO principals (principal_id, kind, display_name, sponsor) VALUES ('bot', 'AGENT', 'Bot', 'u1')");
        // an agent given the reader role at a node holds librarian.ask through it (Fable B3, L4)
        exec("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) SELECT 'bot', 'reader', ltree_path, now(), 'u1' "
                + "FROM library_nodes WHERE call_number = 'ou=Risk,o=Bank'");
        exec("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
        card(CARD, "cn=V,ou=S,ou=Risk,o=Bank");
        card(OTHER, "cn=W,ou=S,ou=Risk,o=Bank");
        card(THIRD, "cn=X,ou=S,ou=Risk,o=Bank");
        exec("INSERT INTO shelves (shelf_id, kind, home_node_id, owner, created_by) SELECT '" + SHELF + "', 'SHELF', node_id, 'u1', 'u1' FROM library_nodes "
                + "WHERE call_number = 'ou=Risk,o=Bank'");
        exec("INSERT INTO llm_prompts (prompt_id, version, template, template_sha256, output_schema, created_by) VALUES ('librarian', 1, 't', '" + H1
                + "', '{}', 'test')");
        exec("INSERT INTO model_cards (model_card_id, model, version, kind, lock_entry, lock_entry_sha256, intended_use, out_of_scope_use, limits, "
                + "training_data, risk_tier, owner, monitoring, human_oversight, card, card_sha256, created_by, languages, usages) VALUES "
                + "('c0de0000-0000-4000-8000-0000000000a1', 'librarian-m', 1, 'LLM', '{}', repeat('a', 64), 'i', 'o', 'l', 't', 'LOW', 'u1', 'm', 'h', "
                + "'{}', repeat('c', 64), 'u1', ARRAY['en'], ARRAY['EXTRACT', 'ANSWER'])");
        exec("INSERT INTO llm_calls (call_id, principal, provider, model, prompt_id, prompt_version, prompt_sha256, schema_sha256, request_sha256, "
                + "response_sha256, residency, status, answer_id) VALUES ('" + CALL + "', 'u1', 'local', 'librarian-m', 'librarian', 1, '" + H1 + "', '" + H2
                + "', '" + H3 + "', '" + H4 + "', 'local', 'OK', 'a0000000-0000-4000-8000-0000000000a1')");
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
    }

    @Test
    void readersWritersAndCuratorsAskTheLibrarianAndAgentsDoNot() throws SQLException {
        assertEquals(List.of("CONTENT"), strings("SELECT area FROM permissions WHERE permission = 'librarian.ask'"));
        assertEquals(List.of("curator", "reader", "system-admin", "writer"),
                strings("SELECT role_id FROM role_permissions WHERE permission = 'librarian.ask' ORDER BY 1"));
        assertEquals(List.of(), strings("SELECT permission FROM role_permissions WHERE role_id = 'agent' AND permission = 'librarian.ask'"),
                "the agent role never asks the Librarian (owner decision 3)");
        assertEquals(List.of("content.read", "edition.compare", "shelf.create"), strings("SELECT permission FROM role_permissions WHERE role_id = 'agent' ORDER BY 1"),
                "and gains nothing else (edition.compare: S16, cut by the agent's intersection)");
        for (String role : List.of("auditor", "compliance-officer", "examiner", "admin", "model-validator", "key-custodian", "provisioner")) {
            assertEquals(List.of(), strings("SELECT 1 FROM role_permissions WHERE role_id = '" + role + "' AND permission = 'librarian.ask'"), role);
        }
    }

    @Test
    void onlyAPersonAsksEvenAnAgentHoldingReader() throws SQLException {
        assertEquals(List.of("librarian.ask"), strings("SELECT DISTINCT rp.permission FROM role_assignments a JOIN role_permissions rp ON rp.role_id = "
                + "a.role_id WHERE a.principal_id = 'bot' AND rp.permission = 'librarian.ask'"), "the agent holds the permission through reader");
        for (String who : List.of("bot", "svc", "team")) {
            String sql = "INSERT INTO librarian_answers (answer_id, ask_key, principal, shelf_id, shelf_version, valid_at, known_at, question_mac, "
                    + "question_key_id, search_request, result) VALUES (gen_random_uuid(), 'agent-" + who + "', '" + who + "', '" + SHELF + "', 1, now(), "
                    + "now(), '" + H1 + "', 'ring-1/librarian-question/1', '{}', 'NO_SUPPORT')";
            assertEquals("42501", state(sql), who);
            assertTrue(message(sql).contains("only a person asks the Librarian"), who);
        }
        inRollback("INSERT INTO librarian_answers (answer_id, ask_key, principal, shelf_id, shelf_version, valid_at, known_at, question_mac, "
                + "question_key_id, search_request, result) VALUES (gen_random_uuid(), 'agent-person', 'u2', '" + SHELF + "', 1, now(), now(), '" + H1
                + "', 'ring-1/librarian-question/1', '{}', 'NO_SUPPORT')");
    }

    @Test
    void anAnswerIsAppendOnlyAndOnlyItsSealedTextIsForgottenOnceWithWhy() throws SQLException {
        String id = answer("append", "ANSWERED", true, List.of(THIRD));
        String where = " WHERE answer_id = '" + id + "'";
        assertEquals("42501", state("UPDATE librarian_answers SET result = 'FAILED'" + where), "never altered");
        assertEquals("42501", state("UPDATE librarian_answers SET question_mac = '" + H4 + "'" + where), "nor its hashes");
        assertEquals("42501", state("DELETE FROM librarian_answers" + where), "never deleted");
        assertEquals("42501", state("UPDATE librarian_answers SET question_enc = '\\x0102'" + where), "sealed text is only forgotten, never rewritten");
        assertEquals("42501", state("UPDATE librarian_answers SET question_enc = NULL, response_enc = NULL, key_enc = NULL" + where), "forgetting says why");
        assertEquals("23514", state("UPDATE librarian_answers SET question_enc = NULL, purged = 'EXPIRED', purged_at = now()" + where),
                "all of it or none");
        assertTrue(message("UPDATE librarian_answer_passages SET used = false" + where).contains("only loses its hash"));
        assertTrue(message("DELETE FROM librarian_answer_passages" + where).contains("never deleted"));
        assertTrue(message("TRUNCATE librarian_answers CASCADE").contains("append-only"));
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("UPDATE librarian_answers SET question_enc = NULL, response_enc = NULL, key_enc = NULL, purged = 'EXPIRED', purged_at = now()" + where);
            assertEquals("42501", state(c, "UPDATE librarian_answers SET purged = 'SHREDDED'" + where), "forgotten once");
            assertEquals("42501", state(c, "UPDATE librarian_answers SET key_enc = '\\x01'" + where), "and never sealed again");
            c.rollback();
        }
    }

    @Test
    void anAnsweredResultNamesItsCallItsCardAndItsHashes() throws SQLException {
        String insert = "INSERT INTO librarian_answers (answer_id, ask_key, principal, shelf_id, shelf_version, valid_at, known_at, question_mac, question_key_id, "
                + "question_enc, key_enc, search_request, result, call_id, prompt_id, prompt_version, prompt_sha256, schema_sha256, model, "
                + "request_sha256, response_sha256, answer_sha256, model_card_id) VALUES (gen_random_uuid(), ";
        String ok = "'u1', '" + SHELF + "', 1, now(), now(), '" + H1 + "', 'ring-1/librarian-question/1', '\\x01', '\\x02', '{}', ";
        String called = ", '" + CALL + "', 'librarian', 1, '" + H1 + "', '" + H2 + "', 'librarian-m', '" + H3 + "', '" + H4 + "', '" + H1
                + "', 'c0de0000-0000-4000-8000-0000000000a1')";
        inRollback(insert + "'k-ok', " + ok + "'ANSWERED'" + called);
        assertEquals("23514", state(insert + "'k-1', " + ok + "'ANSWERED', NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)"),
                "an answer was made by a model call");
        assertEquals("23514", state(insert + "'k-2', " + ok + "'ANSWERED'" + called.replace("'c0de0000-0000-4000-8000-0000000000a1')", "NULL)")),
                "under a model card");
        assertEquals("23514", state(insert + "'k-3', " + ok + "'MAYBE'" + called), "a known result");
        assertEquals("23514", state(insert + "'k-4', 'u1', '" + SHELF + "', 1, now(), now(), 'abc', 'ring-1/librarian-question/1', NULL, NULL, '{}', 'NO_SUPPORT'"
                + ", NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)"), "a question's hash is 64 hex digits");
        assertEquals("23514", state(insert + "'k-5', 'u1', '" + SHELF + "', 1, now(), now(), '" + H1 + "', 'ring-1/librarian-question/1', '\\x01', NULL, '{}', 'NO_SUPPORT'"
                + ", NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)"), "sealed text comes with its wrapped key");
        assertEquals("23514", state(insert + "'k-6', 'u1', '" + SHELF + "', 0, now(), now(), '" + H1 + "', 'ring-1/librarian-question/1', NULL, NULL, '{}', 'NO_SUPPORT'"
                + ", NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)"), "a Shelf version is counted from 1");
        inRollback(insert + "'k-7', 'u1', '" + SHELF + "', 1, now(), now(), '" + H1 + "', 'ring-1/librarian-question/1', '\\x01', '\\x02', '{}', 'NO_SUPPORT'"
                + ", NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)");
        String once = answer("once", "NO_SUPPORT", false, List.of());
        assertNotNull(once);
        assertEquals("23505", state("INSERT INTO librarian_answers (answer_id, ask_key, principal, shelf_id, shelf_version, valid_at, known_at, "
                + "question_mac, question_key_id, search_request, result) VALUES (gen_random_uuid(), 'once', 'u1', '" + SHELF + "', 1, now(), now(), '" + H1
                + "', 'ring-1/librarian-question/1', '{}', 'NO_SUPPORT')"), "one answer per asker and ask key");
        inRollback("INSERT INTO librarian_answers (answer_id, ask_key, principal, shelf_id, shelf_version, valid_at, known_at, question_mac, question_key_id, "
                + "search_request, result) VALUES (gen_random_uuid(), 'once', 'u2', '" + SHELF + "', 1, now(), now(), '" + H1 + "', 'ring-1/librarian-question/1', '{}', 'NO_SUPPORT')");
        String passage = "INSERT INTO librarian_answer_passages (answer_id, rank, card_id, ordinal, chunk_sha256, used) VALUES ('" + once + "', ";
        assertEquals("23514", state(passage + "0, '" + THIRD + "', 0, '" + H1 + "', true)"), "passage 1 is the first");
        assertEquals("23514", state(passage + "1, '" + THIRD + "', 0, 'nope', true)"), "a passage's hash is 64 hex digits");
        assertEquals("23503", state(passage + "1, 'ca4d0000-0000-4000-8000-0000000000ff', 0, '" + H1 + "', true)"), "a passage is of a real Edition");
    }

    @Test
    void aLibrarianCallKeepsHashesOnlyAndNeverACard() throws SQLException {
        String call = "INSERT INTO llm_calls (principal, provider, model, prompt_id, prompt_version, prompt_sha256, schema_sha256, request_sha256, "
                + "residency, status, answer_id, ";
        String values = ") VALUES ('u1', 'local', 'm', 'librarian', 1, '" + H1 + "', '" + H2 + "', '" + H3 + "', 'local', 'OK', gen_random_uuid(), ";
        assertEquals("23514", state(call + "card_id" + values + "'" + CARD + "')"), "an answer call is not an Edition's");
        assertEquals("23514", state(call + "prompt_text" + values + "'the prompt')"), "no prompt text");
        assertEquals("23514", state(call + "response_enc" + values + "'\\x01')"), "no sealed answer either");
        assertEquals("23514", state(call + "cache_key" + values + "'" + H4 + "')"), "never in the replay cache");
        inRollback(call + "response_sha256" + values + "'" + H4 + "')");
    }

    @Test
    void policiesAndBudgetsHaveAPurposeAndTheLibrarianIsLocalOnly() throws SQLException {
        String node = "(SELECT ltree_path FROM library_nodes WHERE call_number = 'ou=Risk,o=Bank')";
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("INSERT INTO llm_policies (scope_path, set_by) SELECT " + node + ", 'u1'");
            assertEquals(List.of("EXTRACT|false"), strings(c, "SELECT purpose || '|' || enabled FROM llm_policies WHERE scope_path = " + node),
                    "a policy is EXTRACT and off unless it says otherwise");
            st.execute("INSERT INTO llm_policies (scope_path, purpose, set_by) SELECT " + node + ", 'ANSWER', 'u1'");
            assertEquals("23505", state(c, "INSERT INTO llm_policies (scope_path, purpose, set_by) SELECT " + node + ", 'ANSWER', 'u1'"),
                    "one current policy per node and purpose");
            assertEquals("23514", state(c, "INSERT INTO llm_policies (scope_path, purpose, set_by) SELECT " + node + ", 'OTHER', 'u1'"));
            c.rollback();
        }
        String answer = "INSERT INTO llm_policies (scope_path, purpose, enabled, max_residency, queue_after_publish, set_by) SELECT " + node + ", 'ANSWER', ";
        assertEquals("23514", state(answer + "true, 'bank-cloud', false, 'u1'"), "the Librarian uses only a local model (owner decision 2)");
        assertEquals("23514", state(answer + "true, 'external', false, 'u1'"));
        assertEquals("23514", state(answer + "true, 'local', true, 'u1'"), "and has no after-publish queue");
        inRollback(answer + "true, 'local', false, 'u1'");
        inRollback("INSERT INTO llm_policies (scope_path, enabled, max_residency, set_by) SELECT " + node + ", true, 'bank-cloud', 'u1'");
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("INSERT INTO llm_budgets (scope_path, period, max_tokens, set_by) VALUES ('', 'DAY', 1000, 'u1')");
            st.execute("INSERT INTO llm_budgets (scope_path, purpose, period, max_tokens, set_by) VALUES ('', 'ANSWER', 'DAY', 1000, 'u1')");
            assertEquals(List.of("ANSWER", "EXTRACT"), strings(c, "SELECT purpose FROM llm_budgets WHERE scope_path = '' ORDER BY 1"),
                    "a budget is EXTRACT unless it says ANSWER");
            assertEquals("23505", state(c, "INSERT INTO llm_budgets (scope_path, purpose, period, max_tokens, set_by) VALUES ('', 'ANSWER', 'DAY', 9, 'u1')"),
                    "one current budget per node, purpose and period");
            c.rollback();
        }
    }

    @Test
    void anLlmCardListsItsUsagesAndAnotherKindMayNot() throws SQLException {
        String card = "INSERT INTO model_cards (model, version, kind, lock_entry, lock_entry_sha256, intended_use, out_of_scope_use, limits, training_data, "
                + "risk_tier, owner, monitoring, human_oversight, card, card_sha256, created_by, languages, usages) VALUES ('usage-m', 1, ";
        String tail = ", '{}', repeat('a', 64), 'i', 'o', 'l', 't', 'LOW', 'u1', 'm', 'h', '{}', repeat('d', 64), 'u1', ";
        inRollback(card + "'LLM'" + tail + "ARRAY['en'], ARRAY['ANSWER'])");
        inRollback(card + "'LLM'" + tail + "ARRAY['en'], NULL)");
        for (String bad : List.of("ARRAY['answer']", "ARRAY['ANSWER', 'ANSWER']", "ARRAY['ANSWER', NULL]", "ARRAY[]::text[]",
                "ARRAY['EXTRACT', 'ANSWER', 'EXTRACT']", "ARRAY[['ANSWER']]")) {
            assertEquals("23514", state(card + "'LLM'" + tail + "ARRAY['en'], " + bad + ")"), bad);
        }
        assertEquals("23514", state(card + "'EMBED'" + tail + "NULL, ARRAY['ANSWER'])"), "only an LLM card lists usages");
        assertEquals(List.of("c0de0000-0000-4000-8000-0000000000a1"), strings("SELECT model_card_id FROM model_cards WHERE 'ANSWER' = ANY (usages)"));
        assertEquals("42501", state("UPDATE model_cards SET usages = ARRAY['EXTRACT'] WHERE model = 'librarian-m'"), "part of the card, never altered");
    }

    @Test
    void aShredForgetsTheSealedTextOfEveryAnswerThatUsedTheCardAndKeepsTheHashes() throws SQLException {
        String both = answer("shred-both", "ANSWERED", true, List.of(OTHER, CARD));
        String unused = answer("shred-unused", "POLICY", false, List.of(CARD));
        String other = answer("shred-other", "ANSWERED", true, List.of(OTHER));
        String hashes = "SELECT question_mac || response_sha256 || answer_sha256 FROM librarian_answers WHERE answer_id = '";
        String before = strings(hashes + both + "'").getFirst();
        String vacuums = "SELECT count(*) FROM work_queue WHERE kind = 'shred-vacuum' AND payload->>'table' = 'librarian_answers'";
        long asked = Long.parseLong(strings(vacuums).getFirst());
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            PgEditionKeys.eraseDerived(c, List.of(UUID.fromString(CARD)));
            c.commit();
        }
        for (String id : List.of(both, unused)) {
            assertEquals(List.of("t|t|t|SHREDDED|t"), strings("SELECT (question_enc IS NULL)::text::char || '|' || (response_enc IS NULL)::text::char || '|' "
                    + "|| (key_enc IS NULL)::text::char || '|' || purged || '|' || (purged_at IS NOT NULL)::text::char FROM librarian_answers WHERE answer_id = '"
                    + id + "'"), "an answer given a passage of the card, used or not, forgets its text: " + id);
        }
        assertEquals(List.of(before), strings(hashes + both + "'"), "every hash stays");
        assertEquals(List.of(String.valueOf(asked + 1)), strings(vacuums), "one vacuum asked for the dead row versions that still hold the text (Fable L1)");
        assertTrue(PgShredVacuum.run(db.ds) >= 1, "and the shred vacuum answers it");
        assertEquals(List.of("0"), strings(vacuums + " AND state = 'READY'"), "vacuumed: the dead row versions are gone");
        assertEquals(List.of("2"), strings("SELECT count(*) FROM librarian_answer_passages WHERE answer_id = '" + both + "'"), "and the passages' ids and hashes");
        assertEquals(List.of("f|f|f"), strings("SELECT (question_enc IS NULL)::text::char || '|' || (response_enc IS NULL)::text::char || '|' "
                + "|| (key_enc IS NULL)::text::char FROM librarian_answers WHERE answer_id = '" + other + "'"), "an answer that never saw the card keeps its text");
        try (Connection c = db.ds.getConnection()) {
            c.setAutoCommit(false);
            PgEditionKeys.eraseDerived(c, List.of(UUID.fromString(CARD)));
            c.commit();
        }
        assertEquals(List.of("SHREDDED"), strings("SELECT purged FROM librarian_answers WHERE answer_id = '" + both + "'"), "a second erase changes nothing");
    }

    /**
     * The shred itself (Fable L5, as far as the store goes): a key destroyed through PgEditionKeys, as the approved key.shred change does,
     * forgets the sealed text of an answer given a passage of its Edition in the same transaction. Leakage v8 does it again through the API.
     */
    @Test
    void destroyingAnEditionsKeyForgetsTheAnswersThatQuotedIt() throws SQLException {
        PgEditionKeys keys = new PgEditionKeys(db.ds, (provider, ref) -> new com.ash.suci.core.keys.LocalMasterKey(ref, MASTER));
        keys.addRing("lib-ring", "LOCAL", "lib-ring.key", CallNumber.parse("o=Bank"), "setup");
        CallNumber volume = CallNumber.parse("cn=Sealed,ou=S,ou=Risk,o=Bank");
        new PgDirectory(db.ds).add(volume, NodeType.VOLUME, "Sealed");
        com.ash.suci.core.keys.EditionKey key = keys.newEditionKey(volume);
        String sealed = strings("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, "
                + "protection, key_id, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, 1, 'v=1," + volume + "', repeat('a', 64), '\\x00', "
                + "'sk-test', '{}', 'ENVELOPE', '" + key.keyId() + "', 'delta', 's', 'urn:dn:sealed' FROM library_nodes WHERE call_number = '" + volume
                + "' RETURNING card_id").getFirst();
        String id = answer("shred-real", "ANSWERED", true, List.of(sealed));
        keys.destroy(key.keyId(), "custodian", ShredApproval.of(db.ds, key.keyId()));
        assertEquals(List.of("SHREDDED|t"), strings("SELECT purged || '|' || (question_enc IS NULL AND response_enc IS NULL AND key_enc IS NULL)::text::char "
                + "FROM librarian_answers WHERE answer_id = '" + id + "'"));
        assertEquals(List.of(H2), strings("SELECT question_mac FROM librarian_answers WHERE answer_id = '" + id + "'"), "its MAC stays");
        assertEquals(List.of("t"), strings("SELECT (chunk_sha256 IS NULL)::text::char FROM librarian_answer_passages WHERE answer_id = '" + id + "'"),
                "leakage v11 ruling 5: the shredded passage's hash, a fingerprint of its text, goes too");
        assertEquals(List.of("1"), strings("SELECT count(*) FROM librarian_answer_passages WHERE answer_id = '" + id + "'"), "the row stays: it names the answer");
        assertTrue(Long.parseLong(strings("SELECT count(*) FROM work_queue WHERE kind = 'shred-vacuum' AND payload->>'table' = 'librarian_answer_passages'")
                .getFirst()) >= 1, "and a vacuum is asked for its old row versions");
    }

    /**
     * Leakage v11 ruling 5: a passage's row only ever loses its hash, and only once its Edition is shredded; nothing else of it changes, and it
     * is never deleted.
     */
    @Test
    void anAnswersPassageOnlyLosesItsHashOnceItsEditionIsShredded() throws SQLException {
        CallNumber volume = CallNumber.parse("cn=Forget,ou=S,ou=Risk,o=Bank");
        new PgDirectory(db.ds).add(volume, NodeType.VOLUME, "Forget");
        String forget = "ca4d0000-0000-4000-8000-0000000000f1";
        card(forget, volume.toString());
        String id = answer("forget-hash", "ANSWERED", true, List.of(forget));
        String where = " WHERE answer_id = '" + id + "'";
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            assertEquals("42501", state(c, "UPDATE librarian_answer_passages SET chunk_sha256 = NULL" + where), "not while the Edition stands");
            st.execute("INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + forget + "', 'SHREDDED', 'custodian')");
            assertEquals("42501", state(c, "UPDATE librarian_answer_passages SET chunk_sha256 = '" + H1 + "'" + where), "never another hash");
            assertEquals("42501", state(c, "UPDATE librarian_answer_passages SET chunk_sha256 = NULL, used = false" + where), "nothing else with it");
            assertEquals("42501", state(c, "DELETE FROM librarian_answer_passages" + where), "never deleted, shredded or not");
            assertEquals(List.of("1"), strings(c, "SELECT librarian_forget(ARRAY['" + forget + "']::uuid[])"), "the answer's text is forgotten");
            assertEquals(List.of("t"), strings(c, "SELECT (chunk_sha256 IS NULL)::text::char FROM librarian_answer_passages" + where), "and the hash");
            assertEquals("23514", state(c, "INSERT INTO librarian_answer_passages (answer_id, rank, card_id, ordinal, chunk_sha256, used) VALUES ('" + id
                    + "', 9, '" + forget + "', 9, 'not-a-hash', true)"), "a hash, when there is one, is SHA-256 hex");
            c.rollback();
        }
    }

    @Test
    void retentionForgetsOnlyPastTheCutoffAndNeverUnderSixMonths() throws SQLException {
        String old = answer("expire-old", "NO_SUPPORT", false, List.of(THIRD));
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            // an answer recorded long ago (inserted afresh: an answer's time is never altered)
            st.execute("INSERT INTO librarian_answers (answer_id, ask_key, principal, shelf_id, shelf_version, valid_at, known_at, question_mac, question_key_id, "
                    + "question_enc, key_enc, search_request, result, at) VALUES ('a0000000-0000-4000-8000-0000000000e1', 'expire-ancient', 'u2', '" + SHELF
                    + "', 1, now() - interval '500 days', now() - interval '500 days', '" + H1 + "', 'ring-1/librarian-question/1', '\\x01', '\\x02', '{}', 'NO_SUPPORT', "
                    + "now() - interval '500 days')");
            assertEquals("22023", state(c, "SELECT librarian_expire(now() - interval '100 days', 10)"), "kept at least six months");
            assertEquals("22023", state(c, "SELECT librarian_expire(now() - interval '400 days', 0)"));
            assertEquals("22023", state(c, "SELECT librarian_expire(now() - interval '182 days', 10)"), "the edge: 182 days is too short");
            java.sql.Savepoint edge = c.setSavepoint();
            assertEquals(List.of("1"), strings(c, "SELECT librarian_expire(now() - interval '184 days', 10)"), "184 days is allowed");
            c.rollback(edge);
            assertEquals(List.of("1"), strings(c, "SELECT librarian_expire(now() - interval '400 days', 10)"));
            assertEquals(List.of("EXPIRED|t"), strings(c, "SELECT purged || '|' || (question_enc IS NULL AND key_enc IS NULL)::text::char "
                    + "FROM librarian_answers WHERE answer_id = 'a0000000-0000-4000-8000-0000000000e1'"));
            assertEquals(List.of("0"), strings(c, "SELECT librarian_expire(now() - interval '400 days', 10)"), "forgotten once");
            assertEquals(List.of("f"), strings(c, "SELECT (question_enc IS NULL)::text::char FROM librarian_answers WHERE answer_id = '" + old + "'"),
                    "a recent answer keeps its text");
            c.rollback();
        }
    }

    @Test
    void aReaderVisitsARoomOnceAndTheVisitMoves() throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("INSERT INTO room_visits (principal, shelf_id, last_at) VALUES ('u2', '" + SHELF + "', now() - interval '1 day')");
            assertEquals("23505", state(c, "INSERT INTO room_visits (principal, shelf_id) VALUES ('u2', '" + SHELF + "')"));
            st.execute("INSERT INTO room_visits (principal, shelf_id) VALUES ('u2', '" + SHELF + "') ON CONFLICT (principal, shelf_id) "
                    + "DO UPDATE SET last_at = excluded.last_at");
            assertEquals(List.of("t"), strings(c, "SELECT (last_at > now() - interval '1 hour')::text::char FROM room_visits WHERE principal = 'u2'"));
            assertEquals("23503", state(c, "INSERT INTO room_visits (principal, shelf_id) VALUES ('u2', gen_random_uuid())"), "a real Shelf");
            c.rollback();
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------- helpers

    /** A committed answer by u1 with sealed text (and an answer's hashes when {@code answered}), given passages of {@code cards} in order. */
    private static String answer(String askKey, String result, boolean answered, List<String> cards) throws SQLException {
        String id = UUID.randomUUID().toString();
        String called = answered ? "'" + CALL + "', 'librarian', 1, '" + H1 + "', '" + H2 + "', 'librarian-m', '" + H3 + "', '" + H4 + "', '\\x03', '" + H1
                + "', 'c0de0000-0000-4000-8000-0000000000a1'" : "NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL";
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("INSERT INTO librarian_answers (answer_id, ask_key, principal, shelf_id, shelf_version, valid_at, known_at, question_mac, question_key_id, "
                    + "question_enc, key_enc, search_request, result, call_id, prompt_id, prompt_version, prompt_sha256, schema_sha256, model, request_sha256, "
                    + "response_sha256, response_enc, answer_sha256, model_card_id) VALUES ('" + id + "', '" + askKey + "', 'u1', '" + SHELF + "', 1, now(), "
                    + "now(), '" + H2 + "', 'ring-1/librarian-question/1', '\\x01', '\\x02', '{\"modes\":[\"words\",\"meaning\",\"concepts\"],\"limit\":12}', '" + result + "', " + called + ")");
            for (int i = 0; i < cards.size(); i++) {
                st.execute("INSERT INTO librarian_answer_passages (answer_id, rank, card_id, ordinal, chunk_sha256, used) VALUES ('" + id + "', " + (i + 1)
                        + ", '" + cards.get(i) + "', " + i + ", '" + H3 + "', " + !"POLICY".equals(result) + ")");
            }
            c.commit();
        }
        return id;
    }

    private static void card(String id, String volume) throws SQLException {
        exec("INSERT INTO catalog_cards (card_id, volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, protection, "
                + "lake_format, lake_snapshot_ref, edition_graph_uri) SELECT '" + id + "', node_id, 1, 'v=1," + volume + "', repeat('a', 64), '\\x00', 'sk-test', "
                + "'{}', 'NONE', 'delta', 's', 'urn:dn:" + id + "' FROM library_nodes WHERE call_number = '" + volume + "'");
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
