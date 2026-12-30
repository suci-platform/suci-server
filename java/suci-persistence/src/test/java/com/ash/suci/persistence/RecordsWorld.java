// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * A small bank for the S17 schema tests (schema 0.29.0): the Test Strategy's Market Risk and Credit desks under a Risk Wing, an Ops Wing, the
 * people who sit in the three seats of a destruction, a privacy officer, a desk group, and two agents. One fresh database per test class.
 */
final class RecordsWorld implements AutoCloseable {

    static final CallNumber BANK = CallNumber.parse("o=Bank");
    static final CallNumber RISK = CallNumber.parse("ou=Risk,o=Bank");
    static final CallNumber MARKET = CallNumber.parse("ou=Market Risk,ou=Risk,o=Bank");
    static final CallNumber LIMITS = CallNumber.parse("cn=Market Risk Limits Policy,ou=Market Risk,ou=Risk,o=Bank");
    static final CallNumber CREDIT = CallNumber.parse("ou=Credit,ou=Risk,o=Bank");
    static final CallNumber PROCEDURE = CallNumber.parse("cn=Credit Procedure,ou=Credit,ou=Risk,o=Bank");
    static final CallNumber OPS = CallNumber.parse("ou=Ops,o=Bank");
    static final CallNumber DESK = CallNumber.parse("ou=Desk,ou=Ops,o=Bank");
    static final CallNumber RUNBOOK = CallNumber.parse("cn=Runbook,ou=Desk,ou=Ops,o=Bank");
    /** A Volume that is never made: what a reader asking for a missing node asks for. */
    static final CallNumber NOWHERE = CallNumber.parse("cn=No Such Policy,ou=Market Risk,ou=Risk,o=Bank");

    final TestDatabase db;

    RecordsWorld() throws SQLException {
        db = TestDatabase.create();
        PgDirectory dir = new PgDirectory(db.ds);
        dir.add(BANK, NodeType.LIBRARY, "Bank");
        dir.add(RISK, NodeType.WING, "Risk");
        dir.add(MARKET, NodeType.STACK, "Market Risk");
        dir.add(LIMITS, NodeType.VOLUME, "Limits");
        dir.add(CREDIT, NodeType.STACK, "Credit");
        dir.add(PROCEDURE, NodeType.VOLUME, "Procedure");
        dir.add(OPS, NodeType.WING, "Ops");
        dir.add(DESK, NodeType.STACK, "Desk");
        dir.add(RUNBOOK, NodeType.VOLUME, "Runbook");
        exec("INSERT INTO principals (principal_id, kind, display_name) VALUES ('analyst', 'USER', 'Credit analyst'), ('desk', 'USER', 'Rates desk'), "
                + "('desk2', 'USER', 'Rates desk 2'), ('crosser', 'USER', 'Crosser'), ('officer', 'USER', 'Compliance'), ('decider', 'USER', 'Decider'), "
                + "('approver', 'USER', 'Approver'), ('custodian', 'USER', 'Key custodian'), ('legal', 'USER', 'Legal'), ('legal2', 'USER', 'Legal 2'), "
                + "('privacy', 'USER', 'Privacy'), ('root', 'USER', 'System admin'), ('curator', 'USER', 'Market curator'), "
                + "('desks', 'GROUP', 'Rates desks'), ('svc', 'SERVICE', 'Service')");
        exec("INSERT INTO principals (principal_id, kind, display_name, sponsor) VALUES ('deskbot', 'AGENT', 'Desk bot', 'desk'), "
                + "('analystbot', 'AGENT', 'Analyst bot', 'analyst'), ('deciderbot', 'AGENT', 'Decider bot', 'decider')");
        exec("INSERT INTO group_members (group_id, member_id, valid_from, tx_from) VALUES ('desks', 'desk2', now() - interval '1 day', now() - interval '1 day')");
        exec("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
    }

    @Override
    public void close() throws SQLException {
        db.close();
    }

    /** An Edition of {@code volume}, protection NONE unless a key is given. */
    UUID card(CallNumber volume, int version, String keyId) throws SQLException {
        return UUID.fromString(one("INSERT INTO catalog_cards (volume_node_id, version_num, edition_dn, sha256, signature, signing_key_id, signed_manifest, "
                + "protection, key_id, lake_format, lake_snapshot_ref, edition_graph_uri) SELECT node_id, " + version + ", 'v=" + version + "," + volume
                + "', repeat('a', 64), '\\x00', 'sk-test', '{}', " + (keyId == null ? "'NONE', NULL" : "'ENVELOPE', '" + keyId + "'")
                + ", 'delta', 's', 'urn:dn:" + UUID.randomUUID() + "' FROM library_nodes WHERE call_number = '" + volume + "' RETURNING card_id"));
    }

    String node(CallNumber cn) throws SQLException {
        return one("SELECT node_id FROM library_nodes WHERE call_number = '" + cn + "'");
    }

    /** An approved administrative change of {@code kind}, proposed by {@code by}, about {@code subject} (or nobody), decided by a third person. */
    String change(String kind, String by, String subject) throws SQLException {
        String decider = java.util.stream.Stream.of("legal2", "approver", "officer").filter(d -> !d.equals(by) && !d.equals(subject)).findFirst().orElseThrow();
        return changeDecidedBy(kind, by, subject, decider);
    }

    /** An approved administrative change of {@code kind}, proposed by {@code by}, about {@code subject}, decided by {@code decider}. */
    String changeDecidedBy(String kind, String by, String subject, String decider) throws SQLException {
        return one("INSERT INTO admin_changes (kind, payload, proposed_by, reason, subject_principal, state, decided_by, decided_at) VALUES ('" + kind
                + "', '{}', '" + by + "', 'r', " + (subject == null ? "NULL" : "'" + subject + "'") + ", 'APPROVED', '" + decider + "', now()) RETURNING change_id");
    }

    /** A change of {@code kind} still waiting for its second person. */
    String proposed(String kind, String by, String subject) throws SQLException {
        return one("INSERT INTO admin_changes (kind, payload, proposed_by, reason, subject_principal) VALUES ('" + kind + "', '{}', '" + by + "', 'r', "
                + (subject == null ? "NULL" : "'" + subject + "'") + ") RETURNING change_id");
    }

    /** Records an Edition as shredded, as key.shred does (cards_shredded then holds for it). */
    void shredded(UUID card) throws SQLException {
        exec(shreddedSql(card));
    }

    static String shreddedSql(UUID card) {
        return "INSERT INTO edition_events (card_id, kind, actor) VALUES ('" + card + "', 'SHREDDED', 'custodian')";
    }

    /** Opens a matter with one scope; its id. */
    String matter(String code, String kind, String column, String ref) throws SQLException {
        String m = one("INSERT INTO legal_matters (code, title_enc, key_enc, opened_by) VALUES ('" + code + "', '\\x01', '\\x02', 'legal') RETURNING matter_id");
        exec("INSERT INTO matter_scopes (matter_id, kind, " + column + ", added_by) VALUES ('" + m + "', '" + kind + "', '" + ref + "', 'legal')");
        return m;
    }

    void release(String matter) throws SQLException {
        exec("UPDATE legal_matters SET state = 'RELEASED', released_at = now(), released_by = 'legal2', change_id = '" + change("matter.release", "legal", null)
                + "' WHERE matter_id = '" + matter + "'");
    }

    boolean held(UUID card) throws SQLException {
        return "t".equals(one("SELECT card_held('" + card + "')"));
    }

    /** A retention schedule, version 1; its id. */
    String schedule(String code) throws SQLException {
        return one("INSERT INTO retention_schedules (version, code, period, trigger, action, citation, set_by, change_id) VALUES (1, '" + code
                + "', 'P7Y', 'SUPERSEDED', 'REVIEW', 'SEC 17a-4(b)(4)', 'officer', '" + change("retention.schedule.set", "officer", null) + "') RETURNING schedule_id");
    }

    /** A disposition item for {@code card}, decided DESTROY by {@code decider} and approved by {@code approver}: APPROVED. Its id. */
    String approvedItem(UUID card, String schedule, String decider, String approver) throws SQLException {
        String item = one("INSERT INTO disposition_items (card_id, schedule_id, schedule_version, due_on) VALUES ('" + card + "', '" + schedule + "', 1, "
                + "current_date) RETURNING item_id");
        exec("UPDATE disposition_items SET decision = 'DESTROY', decided_by = '" + decider + "', decided_at = now() WHERE item_id = '" + item + "'");
        exec("UPDATE disposition_items SET state = 'APPROVED', approved_by = '" + approver + "', approved_at = now(), change_id = '"
                + changeDecidedBy("disposition.approve", decider, null, approver) + "' WHERE item_id = '" + item + "'");
        return item;
    }

    /** SQL that writes a certificate for {@code card}, already shredded (a body of what a certificate may hold), and returns its id. */
    static String certificateSql(UUID card) {
        String body = "{\"v\":1,\"cardId\":\"" + card + "\",\"edition\":1,\"keyId\":\"k\",\"removed\":{\"chunks\":3,\"facts\":0},\"at\":\"2026-12-30T10:00:00Z\"}";
        return "INSERT INTO destruction_certificates (card_id, body, body_sha256, signature, signing_key_id) SELECT '" + card + "', b, "
                + "encode(sha256(convert_to(b, 'UTF8')), 'hex'), '\\x00', 'sk-test' FROM (SELECT '" + body + "'::text AS b) x RETURNING certificate_id";
    }

    /** An erasure request by {@code proposer}, approved by {@code approver}, naming {@code card}; its id. */
    String approvedErasure(UUID card, String proposer, String approver) throws SQLException {
        String r = one("INSERT INTO erasure_requests (basis, proposed_by) VALUES ('ORDER', '" + proposer + "') RETURNING request_id");
        exec("INSERT INTO erasure_request_cards (request_id, card_id) VALUES ('" + r + "', '" + card + "')");
        exec("UPDATE erasure_requests SET state = 'APPROVED', approved_by = '" + approver + "', approved_at = now(), change_id = '"
                + changeDecidedBy("erasure.approve", proposer, null, approver) + "' WHERE request_id = '" + r + "'");
        return r;
    }

    // ---------------------------------------------------------------------------------------------------------------------------- SQL

    void exec(String sql) throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    String one(String sql) throws SQLException {
        List<String> all = strings(sql);
        return all.isEmpty() ? null : all.getFirst();
    }

    List<String> strings(String sql) throws SQLException {
        try (Connection c = db.ds.getConnection()) {
            return strings(c, sql);
        }
    }

    static List<String> strings(Connection c, String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    /** Runs {@code sql} in a transaction that is rolled back: it must succeed. */
    void inRollback(String... sql) throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            try {
                for (String s : sql) {
                    st.execute(s);
                }
            } finally {
                c.rollback();
            }
        }
    }

    /** The SQLSTATE the last of {@code sql} fails with, the others run first, all in one transaction that is rolled back. */
    String state(String... sql) throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            try {
                for (int i = 0; i < sql.length - 1; i++) {
                    st.execute(sql[i]);
                }
                String last = sql[sql.length - 1];
                return assertThrows(SQLException.class, () -> st.execute(last), last).getSQLState();
            } finally {
                c.rollback();
            }
        }
    }

    /** The message the last of {@code sql} fails with (as {@link #state}). */
    String message(String... sql) throws SQLException {
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            try {
                for (int i = 0; i < sql.length - 1; i++) {
                    st.execute(sql[i]);
                }
                String last = sql[sql.length - 1];
                return assertThrows(SQLException.class, () -> st.execute(last), last).getMessage();
            } finally {
                c.rollback();
            }
        }
    }
}
